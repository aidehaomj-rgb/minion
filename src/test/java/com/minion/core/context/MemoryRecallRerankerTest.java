package com.minion.core.context;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP6：项目记忆的语义精排（memory.llmRecall.enabled，默认关）。
 *
 * <p>候选池 = 词法 top 8 + 补齐的已核验条目（总共不超过 20 条，词法零命中也能形成候选，空池不请求）；
 * 精排是一次带整次墙钟超时的短调用，限流不等；没拿到结论就保留词法结果；任务级缓存和会话失败退避避免反复等待。
 * 模型都是脚本化的桩，真实客户端只连本测试自己起的本地假服务，不连任何真实模型。
 */
public class MemoryRecallRerankerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final Pattern NUMBERED = Pattern.compile("(?m)^(\\d+)\\. (.*(?:[0-9a-f-]{36})\\.md.*)$");

    /** 脚本化的审查角色：只走 quickComplete（精排用的短调用），记下每次请求；回答由脚本按提示词给 */
    private static final class Reviewer implements LlmClient {
        final List<String> prompts = new ArrayList<String>(), systems = new ArrayList<String>();
        final List<Integer> tokenCaps = new ArrayList<Integer>();
        final List<Long> deadlines = new ArrayList<Long>();
        Function<String, String> script = prompt -> "[]";
        LlmException failure;
        /** 回答之前先做的事（模拟「请求做到一半线程被中断」） */
        Runnable beforeAnswer = () -> { };
        @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis)
                throws LlmException {
            prompts.add(messages.get(messages.size() - 1).content);
            systems.add(systemPrompt);
            tokenCaps.add(maxTokens);
            deadlines.add(timeoutMillis);
            beforeAnswer.run();
            if (failure != null) throw failure;
            return script.apply(prompts.get(prompts.size() - 1));
        }
        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            fail("精排不该走普通侧路通道（那条路没有整次超时，限流会等）");
            return null;
        }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) throws LlmException {
            throw new UnsupportedOperationException();
        }
    }

    /** 不覆写 quickComplete 的客户端：completeChat 一直挂着，考默认的限时等待会不会到点放弃 */
    private static final class Hanging implements LlmClient {
        final CountDownLatch release = new CountDownLatch(1);
        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            return "[]";
        }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) throws LlmException {
            throw new UnsupportedOperationException();
        }
    }

    private final MemoryRecallReranker reranker = new MemoryRecallReranker();
    private final Reviewer review = new Reviewer();

    private ProjectMemoryStore store() throws IOException { return new ProjectMemoryStore(tmp.newFolder().toPath()); }

    private static ProjectMemoryStore.Entry verified(ProjectMemoryStore store, String text) throws IOException {
        ProjectMemoryStore.Entry e = store.remember("project", text, "用户确认");
        store.setVerified(e.id, true);
        return e;
    }

    private static MemoryRecallQuery query(String text) { return MemoryRecallQuery.from(text); }

    private static List<String> ids(List<ProjectMemoryStore.Entry> hits) {
        List<String> out = new ArrayList<String>();
        for (ProjectMemoryStore.Entry e : hits) out.add(e.id);
        return out;
    }

    private static <T> List<T> first(List<T> list, int n) { return new ArrayList<T>(list.subList(0, Math.min(n, list.size()))); }

    /** 提示词里带编号的行，按先后取出每行是哪一条（行里 <编号>.md 的那一串） */
    private static List<String> linesOf(String prompt) {
        List<String> out = new ArrayList<String>();
        Matcher m = NUMBERED.matcher(prompt);
        while (m.find()) out.add(m.group(2).replaceFirst("^.*?([0-9a-f-]{36})\\.md.*$", "$1"));
        return out;
    }

    /** 这一条排在提示词的第几行 */
    private static int lineOf(String prompt, String id) {
        return linesOf(prompt).indexOf(id) + 1;
    }

    private MemoryRecallReranker.Outcome rerank(ProjectMemoryStore store, ProjectMemoryStore.Scope scope, String text,
                                                Set<String> shown) throws IOException {
        return reranker.rerank(review, store, query(text), scope, text, shown);
    }

    // ==================== 候选池 ====================

    /** 词法找到的 8 条排在最前，再从现在能注入的已核验条目里按新的在前补齐到 20 条；模型只看这 20 行 */
    @Test public void thePoolKeepsTheLexicalTopEightAndFillsUpToTwentyWithTheNewestVerifiedEntries() throws Exception {
        ProjectMemoryStore store = store();
        List<ProjectMemoryStore.Entry> all = new ArrayList<ProjectMemoryStore.Entry>();
        for (int i = 0; i < 30; i++) all.add(verified(store, "数据库约定第 " + i + " 条：备份在凌晨执行，还原前先停服务"));
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> lexical = store.recall(query("数据库约定的备份和还原"), 8, scope);
        assertEquals(8, lexical.size());
        List<String> newest = ids(store.list());
        List<String> fill = new ArrayList<String>(newest);
        fill.removeAll(ids(lexical));
        review.script = prompt -> "[1,2,3]";

        MemoryRecallReranker.Outcome out = rerank(store, scope, "数据库约定的备份和还原", null);

        assertEquals(8, out.lexicalCount);
        assertEquals(20, out.poolCount);
        assertEquals("model", out.source);
        assertEquals("按模型给的编号顺序，最多 3 条", ids(first(lexical, 3)), ids(out.hits));
        List<String> lines = linesOf(review.prompts.get(0));
        assertEquals("一共 20 行，没有重复", 20, new HashSet<String>(lines).size());
        assertEquals(20, lines.size());
        assertEquals("前 8 行是词法结果，顺序不变", ids(lexical), lines.subList(0, 8));
        assertEquals("其余 12 行是最近核验的、词法没找到的条目，新的在前", first(fill, 12), lines.subList(8, 20));
        assertTrue("每一行都是库里真实存在的条目", ids(all).containsAll(lines));
    }

    /** 记忆是英文、问题是中文：词法一条都找不到，补齐的候选让模型把对的那条挑出来（旧实现在这里什么都不会注入） */
    @Test public void crossLanguageMemoriesAreFoundByTheModelEvenWithoutLexicalOverlap() throws Exception {
        ProjectMemoryStore store = store();
        ProjectMemoryStore.Entry english = verified(store,
                "Deploy convention: stop the service before replacing the jar, then check the startup log");
        verified(store, "周报约定：周报固定周五下午提交");
        verified(store, "数据库约定：备份在凌晨两点执行");
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        String question = "部署替换包之前要先做什么";
        assertTrue("前提：这个词法找不到任何一条", store.recall(query(question), 8, scope).isEmpty());
        review.script = prompt -> "[" + lineOf(prompt, english.id) + "]";

        MemoryRecallReranker.Outcome out = rerank(store, scope, question, null);

        assertEquals(0, out.lexicalCount);
        assertEquals("词法零命中也有 3 条候选", 3, out.poolCount);
        assertEquals("model", out.source);
        assertEquals(Collections.singletonList(english.id), ids(out.hits));
    }

    /** 补齐的候选和词法召回过同一套过滤：待核验、已关闭、被替代、互相冲突、来源变了、属于别的任务的，都不进候选池 */
    @Test public void fillCandidatesPassTheSameScopeVerificationConflictRetirementAndSourceFiltersAsLexicalRecall() throws Exception {
        Path project = tmp.newFolder("scoped").toPath();
        ProjectMemoryStore store = new ProjectMemoryStore(project);
        store.remember("project", "待核验的说法：打印机在三楼", "用户随口说的");
        ProjectMemoryStore.Entry plain = verified(store, "评审约定：合并前要有两人复核");
        ProjectMemoryStore.Entry disabled = verified(store, "年假约定：请假提前一周登记");
        store.setDisabled(disabled.id, true);
        ProjectMemoryStore.Entry old = verified(store, "周报旧约定：周报周一提交");
        ProjectMemoryStore.Details supersedes = new ProjectMemoryStore.Details();
        supersedes.supersedes = Collections.singletonList(old.id);
        ProjectMemoryStore.Entry newer = store.remember("project", "周报新约定：周报周五提交", "用户更正", supersedes);
        store.setVerified(newer.id, true);
        store.forget(newer.id);
        ProjectMemoryStore.Entry a = verified(store, "构建采用甲方案");
        ProjectMemoryStore.Details conflicts = new ProjectMemoryStore.Details();
        conflicts.conflicts = Collections.singletonList(a.id);
        ProjectMemoryStore.Entry b = store.remember("decision", "构建采用乙方案", "另一份证据", conflicts);
        store.setVerified(b.id, true);
        Path source = project.resolve("资料/deploy.txt");
        Files.createDirectories(source.getParent());
        Files.write(source, "甲环境".getBytes(StandardCharsets.UTF_8));
        ProjectMemoryStore.Details bound = new ProjectMemoryStore.Details();
        bound.sourcePaths = Collections.singletonList("资料/deploy.txt");
        ProjectMemoryStore.Entry stale = store.remember("decision", "环境约定：部署到甲环境", "复核文件", bound);
        store.setVerified(stale.id, true);
        Files.write(source, "乙环境".getBytes(StandardCharsets.UTF_8));
        ProjectMemoryStore.Details taskOnly = new ProjectMemoryStore.Details();
        taskOnly.conditions = new ProjectMemoryStore.Conditions();
        taskOnly.conditions.taskId = "task-a";
        ProjectMemoryStore.Entry taskScoped = store.remember("decision", "模块约定：接口只用中文命名", "人工确认", taskOnly);
        store.setVerified(taskScoped.id, true);
        String question = "打印机的墨盒在哪里买";
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        assertTrue(store.recall(query(question), 8, scope).isEmpty());
        review.script = prompt -> "[1]";

        MemoryRecallReranker.Outcome out = rerank(store, scope, question, null);

        assertEquals("不带任务条件：只有那一条普适的、现在还能用的条目", 1, out.poolCount);
        assertEquals(Collections.singletonList(plain.id), linesOf(review.prompts.get(0)));
        assertEquals(Collections.singletonList(plain.id), ids(out.hits));

        scope.taskId = "task-a";
        review.script = prompt -> "[" + lineOf(prompt, taskScoped.id) + "]";
        MemoryRecallReranker.Outcome inTask = rerank(store, scope, question, null);
        assertEquals("任务对上了，限定在这个任务里的条目才成为候选", 2, inTask.poolCount);
        assertEquals(Collections.singletonList(taskScoped.id), ids(inTask.hits));

        ProjectMemoryStore.Scope otherTask = new ProjectMemoryStore.Scope();
        otherTask.taskId = "task-b";
        review.script = prompt -> "[1]";
        MemoryRecallReranker.Outcome elsewhere = rerank(store, otherTask, question, null);
        assertFalse("换了任务，上一份结论不会带过来", ids(elsewhere.hits).contains(taskScoped.id));
        assertEquals(Collections.singletonList(plain.id), ids(elsewhere.hits));
        assertEquals(3, review.prompts.size());
    }

    /** 空池不请求：没有记忆、只有待核验的、全都展示过了、只有一条词法结果——一次请求都不发 */
    @Test public void anEmptyPoolOrASingleCandidateMakesNoRequest() throws Exception {
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        MemoryRecallReranker.Outcome out = rerank(store(), scope, "部署约定是什么", null);
        assertEquals("empty_pool", out.reason);
        assertTrue(out.hits.isEmpty());

        ProjectMemoryStore pending = store();
        pending.remember("project", "部署约定：先停服务再替换 jar", "用户说的");
        assertEquals("empty_pool", rerank(pending, scope, "部署约定是什么", null).reason);

        ProjectMemoryStore store = store();
        ProjectMemoryStore.Entry only = verified(store, "部署约定：先停服务再替换 jar");
        out = rerank(store, scope, "部署约定是什么", null);
        assertEquals("池子里只有一条、它本来就是词法结果：排不排都一样", "single_candidate", out.reason);
        assertEquals(Collections.singletonList(only.id), ids(out.hits));

        verified(store, "周报约定：周报固定周五下午提交");
        verified(store, "数据库约定：备份在凌晨两点执行");
        verified(store, "评审约定：合并前要有两人复核");
        List<ProjectMemoryStore.Entry> lexical = store.recall(query("部署周报数据库评审的约定"), 8, scope);
        Set<String> shown = new HashSet<String>(ids(lexical));
        shown.remove(lexical.get(0).id);
        review.script = prompt -> "[1,2,3]";
        out = rerank(store, scope, "部署周报数据库评审的约定", shown);
        assertEquals("别处已经展示过的条目不进候选池，剩下的那一条本来就是词法结果", "single_candidate", out.reason);
        assertEquals("词法兜底同样排除展示过的条目，不重复注入",Collections.singletonList(lexical.get(0).id),ids(out.hits));
        assertTrue(review.prompts.isEmpty());

        review.script = prompt -> "[3,2,1]";
        MemoryRecallReranker.Outcome full = rerank(store, scope, "部署周报数据库评审的约定", null);
        assertEquals("model", full.source);
        assertEquals(lexical.size(), linesOf(review.prompts.get(0)).size());
        assertEquals(1, review.prompts.size());
    }

    /** 没有模型（审查角色不可用）就不请求，给词法结果的前 3 条——和开关关着时一样 */
    @Test public void withoutAModelTheLexicalTopThreeAreGivenAndNothingIsRequested() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> lexical = store.recall(query("部署周报数据库评审的约定"), 8, scope);
        assertEquals(4, lexical.size());

        MemoryRecallReranker.Outcome out = reranker.rerank(null, store, query("部署周报数据库评审的约定"), scope, "部署周报数据库评审的约定", null);

        assertEquals("no_model", out.reason);
        assertEquals(ids(first(lexical, 3)), ids(out.hits));
        assertTrue(review.prompts.isEmpty());
    }

    // ==================== 模型的回答 ====================

    /** 不是编号数组、越界编号：都没拿到结论，保留词法结果的前 3 条 */
    @Test public void malformedAnswersKeepTheLexicalResult() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> expected = first(store.recall(query("部署周报数据库评审的约定"), 3, scope), 3);
        assertEquals(3, expected.size());
        List<String> bad = Arrays.asList("不是数组", "{}", "[a, b]", "[99]", "", "null", "[0, -1]");
        for (String answer : bad) {
            review.script = prompt -> answer;
            // 每次用一个全新的精排器：没拿到结论会进入会话退避，不能用同一个实例连着试
            MemoryRecallReranker.Outcome out = new MemoryRecallReranker().rerank(review, store, query("部署周报数据库评审的约定"),
                    scope, "部署周报数据库评审的约定", null);
            assertEquals(answer, "malformed", out.reason);
            assertEquals(answer, ids(expected), ids(out.hits));
        }
        review.script = prompt -> "{\"pick\":[1,2]}";
        MemoryRecallReranker.Outcome wrapped = new MemoryRecallReranker().rerank(review, store, query("部署周报数据库评审的约定"),
                scope, "部署周报数据库评审的约定", null);
        assertEquals("数组包在对象里也认", "model", wrapped.source);
        assertEquals(Arrays.asList(expected.get(0).id, expected.get(1).id), ids(wrapped.hits));
        assertEquals(bad.size() + 1, review.prompts.size());
    }

    /** 空数组 = 模型判断一条都不相关：有词法结果就保留，没有就返回空；这是个结论，会被缓存 */
    @Test public void anEmptyArrayMeansNothingIsRelevantAndKeepsTheLexicalResult() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> expected = first(store.recall(query("部署周报数据库评审的约定"), 3, scope), 3);
        assertEquals(3, expected.size());

        MemoryRecallReranker.Outcome out = rerank(store, scope, "部署周报数据库评审的约定", null);

        assertEquals("none_relevant", out.reason);
        assertEquals(ids(expected), ids(out.hits));
        assertEquals("同一个结论不重复问", "cache", rerank(store, scope, "部署周报数据库评审的约定", null).source);
        assertEquals(1, review.prompts.size());

        MemoryRecallReranker.Outcome nothing = rerank(store, scope, "打印机的墨盒在哪里买", null);
        assertEquals("词法零命中、模型说都不相关：返回空", 0, nothing.hits.size());
        assertEquals(2, review.prompts.size());
    }

    /** 重复、越界、不是整数的编号忽略，按模型给的顺序最多 3 条 */
    @Test public void duplicateOutOfRangeAndNonNumberIdsAreIgnoredAndAtMostThreeAreKept() throws Exception {
        ProjectMemoryStore store = store();
        for (int i = 0; i < 5; i++) verified(store, "约定第 " + i + " 条：合并前要看一遍改动");
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> lexical = store.recall(query("约定 合并前 看改动"), 8, scope);
        assertEquals(5, lexical.size());
        final List<String>[] seen = new List[1];
        review.script = prompt -> {
            seen[0] = linesOf(prompt);
            return "[2,2,1,1,3,3,4,5,\"x\",99,0,-1]";
        };

        MemoryRecallReranker.Outcome out = rerank(store, scope, "约定 合并前 看改动", null);

        assertEquals(Arrays.asList(seen[0].get(1), seen[0].get(0), seen[0].get(2)), ids(out.hits));
        assertEquals(3, out.hits.size());
    }

    // ==================== 超时、限流 ====================

    /** 整次墙钟超时：底层请求还没回，到点就放弃，保留词法结果，不阻断 */
    @Test(timeout = 20000) public void aTimeoutGivesUpAtTheDeadlineAndKeepsTheLexicalResult() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> expected = first(store.recall(query("部署周报数据库评审的约定"), 3, scope), 3);
        Hanging hanging = new Hanging();
        reranker.configure(300, 256);
        try {
            MemoryRecallReranker.Outcome out = reranker.rerank(hanging, store, query("部署周报数据库评审的约定"), scope,
                    "部署周报数据库评审的约定", null);
            assertEquals("timeout", out.reason);
            assertEquals("lexical", out.source);
            assertEquals(ids(expected), ids(out.hits));
            assertEquals("精排返回时那次请求还挂着：是到点放弃的，不是等它回来的", 1, hanging.release.getCount());
        } finally { hanging.release.countDown(); }

        // 客户端直接报错时按类别记原因代码（每种都用全新的精排器：上一种失败已经让这个会话进入退避）
        String[] reasons = {"timeout", "network", "auth", "error", "error"};
        LlmException[] raised = {
                new LlmException(LlmException.Type.TIMEOUT, "预算化短问答超时", false),
                new LlmException(LlmException.Type.NETWORK, "连不上", false),
                new LlmException(LlmException.Type.AUTH, "认证失败", false, 401, ""),
                new LlmException(LlmException.Type.OTHER, "协议不合法", false),
                null};
        for (int i = 0; i < raised.length; i++) {
            review.failure = raised[i];
            review.script = i == raised.length - 1 ? prompt -> { throw new IllegalStateException("boom"); } : prompt -> "[]";
            MemoryRecallReranker.Outcome failed = new MemoryRecallReranker().rerank(review, store, query("部署周报数据库评审的约定"),
                    scope, "部署周报数据库评审的约定", null);
            assertEquals(reasons[i], failed.reason);
            assertEquals(ids(expected), ids(failed.hits));
        }
    }

    /** 限流不等待：立刻保留词法结果并进入退避；真实网络实现收到 429 也只发一次请求，不按 Retry-After 等 */
    @Test public void aRateLimitIsNotWaitedOn() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> expected = first(store.recall(query("部署周报数据库评审的约定"), 3, scope), 3);
        review.failure = new LlmException(LlmException.Type.RATE_LIMIT, "限流", true, 429, "{\"error\":\"slow down\"}", 120000);
        MemoryRecallReranker.Outcome out = rerank(store, scope, "部署周报数据库评审的约定", null);
        assertEquals("rate_limit", out.reason);
        assertEquals(ids(expected), ids(out.hits));
        assertEquals("backoff", rerank(store, scope, "部署周报数据库评审的约定", null).reason);
        assertEquals(1, review.prompts.size());
        review.failure = new LlmException(LlmException.Type.OTHER, "过载", true, 529, "overloaded_error");
        assertEquals("529 过载也算限流", "rate_limit", new MemoryRecallReranker().rerank(review, store, query("部署周报数据库评审的约定"),
                scope, "部署周报数据库评审的约定", null).reason);
        review.failure = new LlmException(LlmException.Type.OTHER, "服务端过载 overloaded_error", true, 503, "");
        assertEquals("除了 529，类型是限流、或响应里写着 overloaded_error 的也算限流（与侧路通道同一套判法）", "rate_limit",
                new MemoryRecallReranker().rerank(review, store, query("部署周报数据库评审的约定"), scope,
                        "部署周报数据库评审的约定", null).reason);

        MockWebServer server = new MockWebServer();
        server.start();
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "not-a-real-key", "synthetic-model", true, "high", "deepseek");
        try {
            server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"error\":\"slow down\"}").setHeader("Retry-After", "120"));
            MemoryRecallReranker.Outcome real = new MemoryRecallReranker().rerank(client, store, query("部署周报数据库评审的约定"),
                    scope, "部署周报数据库评审的约定", null);
            assertEquals("rate_limit", real.reason);
            assertEquals("只发一次，不重试、不等待", 1, server.getRequestCount());
            assertEquals(ids(expected), ids(real.hits));
        } finally { client.close(); server.shutdown(); }
    }

    /** 真实网络实现：一次非流式短请求，max_tokens 是配置的上限，不带工具；模型回的编号顺序就是注入顺序 */
    @Test public void theRealClientSendsOneSmallNonStreamingRequestAndFollowsTheAnsweredOrder() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> lexical = store.recall(query("部署周报数据库评审的约定"), 8, scope);
        MockWebServer server = new MockWebServer();
        server.start();
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "not-a-real-key", "synthetic-model", true, "high", "deepseek");
        try {
            server.enqueue(new MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"[2,1]\"}}]}"));
            MemoryRecallReranker.Outcome out = new MemoryRecallReranker().rerank(client, store, query("部署周报数据库评审的约定"),
                    scope, "部署周报数据库评审的约定", null);
            assertEquals("model", out.source);
            assertEquals(Arrays.asList(lexical.get(1).id, lexical.get(0).id), ids(out.hits));
            assertEquals(1, server.getRequestCount());
            RecordedRequest request = server.takeRequest();
            JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
            assertFalse(body.get("stream").getAsBoolean());
            assertEquals(256, body.get("max_tokens").getAsInt());
            assertFalse(body.has("tools"));
        } finally { client.close(); server.shutdown(); }
    }

    // ==================== 请求的样子 ====================

    /** 一次预算化短调用：默认 5000 毫秒 / 256 token，配置能改；提示词是编号行 + 任务，任务最多 300 字 */
    @Test public void theRequestIsOneBoundedShortCallWithNumberedLinesAndACappedTask() throws Exception {
        ProjectMemoryStore store = store();
        for (int i = 0; i < 25; i++) verified(store, "发布约定第 " + i + " 条：发布前先跑回归");
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        StringBuilder longTask = new StringBuilder("回归");
        for (int i = 0; i < 400; i++) longTask.append("要多跑几遍").append(i);
        String task = longTask.toString();

        MemoryRecallReranker.Outcome out = rerank(store, scope, task, null);

        assertEquals(20, out.poolCount);
        assertEquals(Integer.valueOf(256), review.tokenCaps.get(0));
        assertEquals(Long.valueOf(5000), review.deadlines.get(0));
        String prompt = review.prompts.get(0);
        assertTrue(prompt, prompt.startsWith(MemoryRecallReranker.PROMPT_HEAD));
        assertEquals("至多 20 行", 20, linesOf(prompt).size());
        assertTrue(prompt, prompt.endsWith("\n任务：" + task.substring(0, 300)));
        assertFalse(prompt, prompt.contains(task.substring(300, 600)));
        assertTrue(review.systems.get(0), review.systems.get(0).contains("JSON 数组") && review.systems.get(0).contains("[]"));
        assertTrue("记忆正文只给首行摘要，不整段倒给模型", prompt.length() < 20 * 400 + 1000);

        reranker.configure(2500, 128);
        rerank(store, scope, "另一个问题", null);
        assertEquals(Integer.valueOf(128), review.tokenCaps.get(1));
        assertEquals(Long.valueOf(2500), review.deadlines.get(1));
        reranker.configure(0, 0);
        rerank(store, scope, "再一个问题", null);
        assertTrue("超时至少 1 毫秒、token 至少 1", review.deadlines.get(2) >= 1 && review.tokenCaps.get(2) >= 1);
    }

    /** 任务描述超过 300 字时截断；截断处正好是一个表情（代理对）的中间：整个字符一起让出去，不留半个 */
    @Test public void aTaskIsCutBeforeASurrogatePairSoNoHalfCharacterReachesTheModel() throws Exception {
        ProjectMemoryStore store = store();
        verified(store, "部署约定：先停服务再替换 jar");
        verified(store, "周报约定：周报固定周五下午提交");
        StringBuilder task = new StringBuilder();
        for (int i = 0; i < 299; i++) task.append('甲');
        task.appendCodePoint(0x1F600);                     // 第 300、301 个字符是一个表情
        for (int i = 0; i < 40; i++) task.append('乙');
        assertEquals(341, task.length());

        rerank(store, new ProjectMemoryStore.Scope(), task.toString(), null);

        String prompt = review.prompts.get(0);
        assertTrue(prompt, prompt.endsWith("\n任务：" + task.substring(0, 299)));
        assertFalse("截断处不能留下半个字符", Character.isHighSurrogate(prompt.charAt(prompt.length() - 1)));
    }

    /** 诊断摘要只有条数和原因代码，不带记忆正文 */
    @Test public void theSummaryCarriesCountsAndReasonCodesButNoMemoryText() throws Exception {
        ProjectMemoryStore store = store();
        ProjectMemoryStore.Entry e = verified(store, "部署约定：先停服务再替换 jar");
        verified(store, "周报约定：周报固定周五下午提交");
        review.failure = new LlmException(LlmException.Type.TIMEOUT, "超时", false);
        MemoryRecallReranker.Outcome out = rerank(store, new ProjectMemoryStore.Scope(), "打印机的墨盒在哪里买", null);

        String summary = out.summary();
        assertTrue(summary, summary.contains("词法 0 条") && summary.contains("候选池 2 条") && summary.contains("注入 0 条")
                && summary.contains("lexical") && summary.contains("timeout") && summary.contains("耗时"));
        assertFalse(summary, summary.contains(e.text) || summary.contains(e.id));
    }

    // ==================== 缓存与退避 ====================

    /** 同一个任务、同一版要求、同一个问题、同一批候选：沿用上一次的结论，不再问模型；任何一样变了就重新问 */
    @Test public void theSameTaskQuestionAndCandidatesReuseTheEarlierDecision() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        scope.taskId = "task-1";
        scope.revision = 3;
        review.script = prompt -> "[2,1]";

        MemoryRecallReranker.Outcome firstDecision = rerank(store, scope, "部署周报数据库评审的约定", null);
        MemoryRecallReranker.Outcome again = rerank(store, scope, "部署周报数据库评审的约定", null);

        assertEquals("model", firstDecision.source);
        assertEquals("cache", again.source);
        assertEquals(ids(firstDecision.hits), ids(again.hits));
        assertEquals("自动续接的回合用的是同一句要求：不重复请求", 1, review.prompts.size());

        assertEquals("model", rerank(store, scope, "约定都写在哪里", null).source);
        scope.revision = 4;
        assertEquals("要求改了版本：重新问", "model", rerank(store, scope, "部署周报数据库评审的约定", null).source);
        verified(store, "新约定：每次发布前跑一遍回归");
        assertEquals("候选变了：重新问", "model", rerank(store, scope, "部署周报数据库评审的约定", null).source);
        scope.taskId = "task-2";
        assertEquals("换了任务：重新问", "model", rerank(store, scope, "部署周报数据库评审的约定", null).source);
        assertEquals(5, review.prompts.size());
    }

    /** 上一次挑中的条目后来被关掉 / 取消核验：即使模型照旧回同一个编号，也不会被注入 */
    @Test public void aPickedEntryThatNoLongerAppliesIsNeverInjected() throws Exception {
        ProjectMemoryStore store = store();
        ProjectMemoryStore.Entry deployment = verified(store, "部署约定：先停服务再替换 jar，最后看启动日志");
        verified(store, "周报约定：周报固定周五下午提交");
        verified(store, "数据库约定：备份在凌晨两点执行");
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        review.script = prompt -> "[" + lineOf(prompt, deployment.id) + "]";
        assertEquals(Collections.singletonList(deployment.id), ids(rerank(store, scope, "部署和周报的约定", null).hits));

        store.setDisabled(deployment.id, true);
        review.script = prompt -> "[1]";
        MemoryRecallReranker.Outcome out = rerank(store, scope, "部署和周报的约定", null);

        assertEquals("model", out.source);
        assertEquals("条目关掉之后不在候选池里，模型的第 1 行已经换成别的条目", 1, out.hits.size());
        assertNotEquals(deployment.id, out.hits.get(0).id);
        assertEquals(2, review.prompts.size());

        store.setDisabled(deployment.id, false);
        out = rerank(store, scope, "部署和周报的约定", null);
        assertFalse("重新启用之后还要重新核验，核验之前照样不注入", ids(out.hits).contains(deployment.id));
        assertEquals("候选和上一次一样：沿用缓存里的结论，不再问", "cache", out.source);
        assertEquals(2, review.prompts.size());
    }

    /** 会话失败退避：第一次失败后 1 分钟内不再问，再失败逐次翻倍（封顶 10 分钟）；成功一次就复位；被用户中断不算失败 */
    @Test public void failuresBackOffSoTheConversationStopsWaitingUntilAModelAnswersAgain() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        AtomicLong now = new AtomicLong(1000000L);
        reranker.clockForTest(now::get);
        review.failure = new LlmException(LlmException.Type.TIMEOUT, "超时", false);

        assertEquals("timeout", rerank(store, scope, "第一个问题", null).reason);
        assertEquals(1, review.prompts.size());
        assertEquals("backoff", rerank(store, scope, "第二个问题", null).reason);
        now.addAndGet(59999L);
        assertEquals("backoff", rerank(store, scope, "第三个问题", null).reason);
        assertEquals("退避期间一次请求都不发", 1, review.prompts.size());
        now.addAndGet(1L);
        assertEquals("满 60 秒再试一次", "timeout", rerank(store, scope, "第四个问题", null).reason);
        now.addAndGet(60000L);
        assertEquals("第二次失败退避 120 秒：才过 60 秒，仍然不问", "backoff", rerank(store, scope, "第五个问题", null).reason);
        now.addAndGet(60000L);
        review.failure = null;
        review.script = prompt -> "[1]";
        assertEquals("又满 120 秒：这次模型答了", "model", rerank(store, scope, "第六个问题", null).source);
        assertEquals("成功一次就复位：紧接着的下一个问题照常问", "model", rerank(store, scope, "第七个问题", null).source);
        assertEquals(4, review.prompts.size());

        // 请求做到一半线程被中断（限时等待的实现就是这么报的：补回中断标志、按超时抛出）——不算模型故障
        review.failure = new LlmException(LlmException.Type.TIMEOUT, "预算化短问答被中断", false);
        review.beforeAnswer = () -> Thread.currentThread().interrupt();
        MemoryRecallReranker.Outcome stopped;
        try { stopped = rerank(store, scope, "第八个问题", null); }
        finally { assertTrue("中断标志留给外层处理", Thread.interrupted()); }
        assertEquals("interrupted", stopped.reason);
        review.beforeAnswer = () -> { };
        review.failure = null;
        assertEquals("用户按了停止不算模型故障：下一次照常问", "model", rerank(store, scope, "第九个问题", null).source);
        assertEquals(6, review.prompts.size());

        // 不是 LlmException 的异常也一样：请求做到一半线程被中断，不算模型故障
        review.script = prompt -> { throw new IllegalStateException("boom"); };
        review.beforeAnswer = () -> Thread.currentThread().interrupt();
        MemoryRecallReranker.Outcome stoppedToo;
        try { stoppedToo = rerank(store, scope, "第八个问题之二", null); }
        finally { assertTrue("中断标志留给外层处理", Thread.interrupted()); }
        assertEquals("interrupted", stoppedToo.reason);
        review.beforeAnswer = () -> { };
        review.script = prompt -> "[1]";
        assertEquals("model", rerank(store, scope, "第九个问题之二", null).source);
        assertEquals(8, review.prompts.size());

        review.script = prompt -> "不是数组";
        assertEquals("malformed", rerank(store, scope, "第十个问题", null).reason);
        assertEquals("模型一直不按格式回答也算没拿到结论：退避", "backoff", rerank(store, scope, "第十一个问题", null).reason);
        assertEquals(9, review.prompts.size());
        now.addAndGet(60000L);
        assertEquals("成功那次把连败计数清零了：重新从 60 秒起算", "malformed", rerank(store, scope, "第十二个问题", null).reason);
        now.addAndGet(60000L);
        assertEquals("第二次失败退避 120 秒：才过 60 秒", "backoff", rerank(store, scope, "第十三个问题", null).reason);
        now.addAndGet(60000L);
        assertEquals("malformed", rerank(store, scope, "第十四个问题", null).reason);
        assertEquals(11, review.prompts.size());

        // 连续失败的退避逐次翻倍，封顶 10 分钟
        AtomicLong t = new AtomicLong(0L);
        MemoryRecallReranker capped = new MemoryRecallReranker();
        capped.clockForTest(t::get);
        Reviewer down = new Reviewer();
        down.failure = new LlmException(LlmException.Type.TIMEOUT, "超时", false);
        long[] waits = {60000L, 120000L, 240000L, 480000L, 600000L, 600000L};
        for (long wait : waits) {
            assertEquals("timeout", capped.rerank(down, store, query("封顶的问题"), new ProjectMemoryStore.Scope(), "封顶的问题", null).reason);
            t.addAndGet(wait - 1);
            assertEquals("退避 " + wait + " 毫秒：差 1 毫秒也不问", "backoff",
                    capped.rerank(down, store, query("封顶的问题"), new ProjectMemoryStore.Scope(), "封顶的问题", null).reason);
            t.addAndGet(1);
        }
        assertEquals(waits.length, down.prompts.size());
    }

    /** 缓存有界：记满之后最旧的被挤掉（只留最近 32 组） */
    @Test public void theCacheIsBounded() throws Exception {
        ProjectMemoryStore store = store();
        for (String text : new String[]{"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交",
                "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"})
            verified(store, text);
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        review.script = prompt -> "[1]";
        for (int i = 0; i <= MemoryRecallReranker.CACHE_ENTRIES; i++) rerank(store, scope, "问题 " + i, null);
        assertEquals(MemoryRecallReranker.CACHE_ENTRIES + 1, review.prompts.size());
        assertEquals("最旧的「问题 0」已经被挤出去：重新问", "model", rerank(store, scope, "问题 0", null).source);
        assertEquals("最新的「问题 32」还在缓存里", "cache", rerank(store, scope, "问题 " + MemoryRecallReranker.CACHE_ENTRIES, null).source);
        assertEquals(MemoryRecallReranker.CACHE_ENTRIES + 2, review.prompts.size());
    }
}
