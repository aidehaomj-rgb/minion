package com.minion.core.context;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 项目记忆的语义精排（memory.llmRecall.enabled，默认关；2026-12-14 能力补齐 WP6）。
 *
 * <p>词法召回只能找到和问题有字面重叠的记忆：记忆是英文、问题是中文，或者只是换了说法，就一条都找不到。
 * 这里把候选池放宽——词法 top {@value #LEXICAL_TOP} 条排在最前，再从「现在真正能注入的已核验条目」里按新的在前
 * 补齐到 {@value #MAX_POOL} 条（和词法召回过同一套 Scope / 核验 / 冲突 / 退休 / 来源过滤），交给审查角色的模型按相关度挑，
 * 最多留 {@value #KEEP} 条。所以词法零命中也能形成候选；池子是空的就不发请求。
 *
 * <p>那次侧路请求走 {@link LlmClient#quickComplete}：整次墙钟超时（默认 {@value #DEFAULT_TIMEOUT_MS} 毫秒）、
 * 输出上限（默认 {@value #DEFAULT_MAX_TOKENS} token），不进侧路通道的限流等待——到点就放弃，限流也逃不出预算。
 *
 * <p>降级：没拿到可用的结论（超时、限流、网络错误、输出不是编号数组）时，有词法结果就保留词法结果（和开关关着时
 * 一样取前 {@value #KEEP} 条），没有就返回空，不阻断主对话。模型回空数组算「一条都不相关」的结论，同样保留词法结果。
 *
 * <p>同一个会话里避免反复等待：
 * <ul>
 *   <li>任务级缓存：同一个任务、同一版要求、同一个问题、同一批候选，直接沿用上一次挑出的条目，不再问模型；</li>
 *   <li>会话失败退避：连续没拿到结论时下一次先不问（第一次 1 分钟，逐次翻倍，封顶 10 分钟），期间直接用词法结果；
 *       成功一次就复位。被用户中断（停止）不算失败。</li>
 * </ul>
 * 每个会话（{@code AgentLoop}）一个实例。缓存有界，只记条目编号，不记记忆正文。
 */
public final class MemoryRecallReranker {

    /** 候选池里排在最前面的词法结果条数（= {@link MemoryRecall#RERANK_POOL}） */
    public static final int LEXICAL_TOP = MemoryRecall.RERANK_POOL;
    /** 最后留下的条数上限（= {@link MemoryRecall#RERANK_KEEP}） */
    public static final int KEEP = MemoryRecall.RERANK_KEEP;
    /** 候选池总上限：词法 top 8 + 补齐的已核验条目 */
    public static final int MAX_POOL = 20;
    /** 一次精排请求的整次墙钟超时（memory.llmRecall.timeoutMs 的出厂值） */
    public static final long DEFAULT_TIMEOUT_MS = 5000;
    /** 一次精排请求的输出上限（memory.llmRecall.maxTokens 的出厂值） */
    public static final int DEFAULT_MAX_TOKENS = 256;
    /** 提示词的开头；调用方（和接线测试）靠它认出精排请求 */
    public static final String PROMPT_HEAD = "下面是可能与当前任务相关的项目记忆（每行一条，行首是编号；排在前面的是按关键词找到的，其余是最近核验的）";
    static final String SYSTEM = "你是记忆检索助手。判断下面的记忆和任务是否相关，只输出 JSON 数组：元素是相关记忆的编号（整数），"
            + "按相关度从高到低排列，至多 " + KEEP + " 条，不要其他文字；没有相关的就输出 []。";
    /** 任务级缓存最多记多少组「问题 + 候选 → 挑中的条目」 */
    static final int CACHE_ENTRIES = 32;
    static final long BACKOFF_FIRST_MS = 60 * 1000L, BACKOFF_MAX_MS = 10 * 60 * 1000L;
    private static final int QUERY_CHARS = 300;

    /**
     * 一次精排的结果。source：model = 模型挑的；cache = 沿用同一任务上一次的结论；lexical = 没有模型结论、给的词法结果
     * （reason 说明原因：no_model / empty_pool / single_candidate / backoff / none_relevant / timeout / rate_limit / network /
     * auth / error / malformed / interrupted）。
     */
    public static final class Outcome {
        public final List<ProjectMemoryStore.Entry> hits;
        public final String source;
        public final String reason;
        public final int lexicalCount, poolCount;
        public final long elapsedMs;

        Outcome(List<ProjectMemoryStore.Entry> hits, String source, String reason, int lexicalCount, int poolCount, long elapsedMs) {
            this.hits = hits;
            this.source = source;
            this.reason = reason;
            this.lexicalCount = lexicalCount;
            this.poolCount = poolCount;
            this.elapsedMs = elapsedMs;
        }

        /** 只有条数和原因代码，不带记忆正文 */
        public String summary() {
            return "记忆精排：词法 " + lexicalCount + " 条，候选池 " + poolCount + " 条，注入 " + hits.size() + " 条，来源 " + source
                    + (reason == null ? "" : "（" + reason + "）") + "，耗时 " + elapsedMs + " 毫秒";
        }
    }

    private final LinkedHashMap<String, List<String>> cache = new LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, List<String>> eldest) {
            return size() > CACHE_ENTRIES;
        }
    };
    private int failures;
    private long backoffUntilMs;
    private volatile long timeoutMs = DEFAULT_TIMEOUT_MS;
    private volatile int maxTokens = DEFAULT_MAX_TOKENS;
    private LongSupplier clock = System::currentTimeMillis;

    /** 一次精排请求的整次墙钟超时与输出上限（memory.llmRecall.timeoutMs / maxTokens） */
    public void configure(long timeoutMs, int maxTokens) {
        this.timeoutMs = Math.max(1L, timeoutMs);
        this.maxTokens = Math.max(1, maxTokens);
    }

    void clockForTest(LongSupplier clock) { this.clock = clock; }

    /**
     * @param llm    审查角色的客户端（null = 只给词法结果，不发请求）
     * @param store  当前项目的记忆库
     * @param queries 词法召回用的查询
     * @param scope  当前的任务 / 版本 / 路径；null = 不带任务条件
     * @param query  给模型看的任务描述
     * @param shown  已经在请求别处展示过、不必再注入的条目编号（新对话开头的已核验索引）；null = 没有
     */
    public Outcome rerank(LlmClient llm, ProjectMemoryStore store, MemoryRecallQuery queries,
                          ProjectMemoryStore.Scope scope, String query, Set<String> shown) throws IOException {
        long started = System.nanoTime();
        ProjectMemoryStore.Scope effective = scope == null ? new ProjectMemoryStore.Scope() : scope;
        List<ProjectMemoryStore.Entry> lexical = store.recall(queries, LEXICAL_TOP, effective, shown);
        Map<String, ProjectMemoryStore.Entry> pool = new LinkedHashMap<String, ProjectMemoryStore.Entry>();
        Set<String> texts = new HashSet<String>();
        Set<String> exclude = shown == null ? new HashSet<String>() : new HashSet<String>(shown);
        for (ProjectMemoryStore.Entry e : lexical) {
            if (e == null || e.id == null || exclude.contains(e.id)) continue;
            exclude.add(e.id);
            if (texts.add(LocalMemoryIndex.normalize(e.text).trim())) pool.put(e.id, e);
        }
        int lexicalInPool = pool.size();
        if (pool.size() < MAX_POOL) {
            try {
                for (ProjectMemoryStore.Entry e : store.verifiedPool(MAX_POOL - pool.size(), effective, exclude))
                    if (texts.add(LocalMemoryIndex.normalize(e.text).trim())) pool.put(e.id, e);
            } catch (IOException fillFailed) {   // 补不成候选不影响词法结果
                DiagnosticLog.warn("memory", "记忆精排补候选未成功，这次只排词法结果");
            }
        }
        int lexicalCount = lexical.size(), poolCount = pool.size();
        List<ProjectMemoryStore.Entry> fallback = new ArrayList<ProjectMemoryStore.Entry>(lexical.subList(0, Math.min(KEEP, lexical.size())));

        if (llm == null) return outcome(fallback, "lexical", "no_model", lexicalCount, poolCount, started);
        if (pool.isEmpty()) return outcome(fallback, "lexical", "empty_pool", lexicalCount, poolCount, started);
        // 池子里只有一条、而且它本来就是词法结果：排不排都一样，不浪费一次请求
        if (poolCount == 1 && lexicalInPool == 1) return outcome(fallback, "lexical", "single_candidate", lexicalCount, poolCount, started);

        List<String> ids = new ArrayList<String>(pool.keySet());
        String key = cacheKey(effective, query, ids);
        List<String> remembered = remembered(key);
        if (remembered != null)
            return outcome(remembered.isEmpty() ? fallback : entries(remembered, pool), "cache", remembered.isEmpty() ? "none_relevant" : null,
                    lexicalCount, poolCount, started);
        if (backingOff()) return outcome(fallback, "lexical", "backoff", lexicalCount, poolCount, started);

        List<String> headers = new ArrayList<String>();
        for (ProjectMemoryStore.Entry e : pool.values()) headers.add(AutoDreamExtractor.header(e));
        String answer;
        try {
            answer = llm.quickComplete(request(headers, query), SYSTEM, maxTokens, timeoutMs);
        } catch (LlmException e) {
            boolean interrupted = Thread.currentThread().isInterrupted();
            if (!interrupted) failed();
            return outcome(fallback, "lexical", interrupted ? "interrupted" : code(e), lexicalCount, poolCount, started);
        } catch (Exception e) {
            boolean interrupted = Thread.currentThread().isInterrupted();
            if (!interrupted) failed();   // 其它异常
            return outcome(fallback, "lexical", interrupted ? "interrupted" : "error", lexicalCount, poolCount, started);
        }
        List<String> picked = parse(answer, ids);
        if (picked == null) {
            failed();
            return outcome(fallback, "lexical", "malformed", lexicalCount, poolCount, started);
        }
        succeeded();
        remember(key, picked);
        if (picked.isEmpty()) return outcome(fallback, "lexical", "none_relevant", lexicalCount, poolCount, started);
        return outcome(entries(picked, pool), "model", null, lexicalCount, poolCount, started);
    }

    private static List<Message> request(List<String> headers, String query) {
        StringBuilder sb = new StringBuilder(PROMPT_HEAD).append("。按与任务的相关度从高到低重新排列，只保留确实相关的，至多 ")
                .append(KEEP).append(" 条。\n");
        for (int i = 0; i < headers.size(); i++) sb.append(i + 1).append(". ").append(headers.get(i)).append('\n');
        String task = query == null ? "" : query;
        int cut = task.length();
        if (cut > QUERY_CHARS) {
            cut = QUERY_CHARS;
            if (Character.isHighSurrogate(task.charAt(cut - 1))) cut--;   // 不把一个字符（代理对）切成两半
        }
        sb.append("\n任务：").append(task, 0, cut);
        List<Message> messages = new ArrayList<Message>();
        messages.add(Message.user(sb.toString()));
        return messages;
    }

    /** 这些原因是「没拿到结论」：记告警；其余（没给模型、池子是空的、模型判断都不相关……）只是信息 */
    private static final Set<String> FAILURES = new HashSet<String>(java.util.Arrays.asList(
            "backoff", "timeout", "rate_limit", "network", "auth", "error", "malformed"));

    private static Outcome outcome(List<ProjectMemoryStore.Entry> hits, String source, String reason, int lexicalCount,
                                   int poolCount, long started) {
        Outcome out = new Outcome(hits, source, reason, lexicalCount, poolCount, (System.nanoTime() - started) / 1000000);
        if (FAILURES.contains(reason)) DiagnosticLog.warn("memory", out.summary());
        else DiagnosticLog.info("memory", out.summary());
        return out;
    }

    /**
     * 模型的回答 → 挑中的条目编号（按它给的顺序，最多 {@value #KEEP} 条；重复、越界、不是整数的编号忽略）。
     * 空数组 = 一条都不相关，返回空表；不是编号数组、或者数组里一个能用的编号都没有，返回 null（没拿到结论）。
     */
    static List<String> parse(String answer, List<String> ids) {
        if (answer == null) return null;
        String json = answer.trim();
        int l = json.indexOf('['), r = json.lastIndexOf(']');
        if (l < 0 || r <= l) return null;
        JsonArray array;
        try { array = JsonParser.parseString(json.substring(l, r + 1)).getAsJsonArray(); }
        catch (RuntimeException malformed) { return null; }
        List<String> picked = new ArrayList<String>();
        boolean usable = false;
        for (JsonElement e : array) {
            int index;
            try { index = e.getAsInt(); }
            catch (RuntimeException notANumber) { continue; }
            if (index < 1 || index > ids.size()) continue;
            usable = true;
            String id = ids.get(index - 1);
            if (picked.size() < KEEP && !picked.contains(id)) picked.add(id);
        }
        return !usable && array.size() > 0 ? null : picked;
    }

    /** 原因代码；限流 / 过载的判法与侧路通道（SideQuery.isRateLimit）一致 */
    private static String code(LlmException e) {
        if (e.type == LlmException.Type.RATE_LIMIT || e.httpCode == 529
                || (e.getMessage() != null && e.getMessage().contains("overloaded_error"))) return "rate_limit";
        switch (e.type) {
            case TIMEOUT: return "timeout";
            case NETWORK: return "network";
            case AUTH: return "auth";
            default: return "error";
        }
    }

    private static List<ProjectMemoryStore.Entry> entries(List<String> ids, Map<String, ProjectMemoryStore.Entry> pool) {
        List<ProjectMemoryStore.Entry> out = new ArrayList<ProjectMemoryStore.Entry>();
        for (String id : ids) {
            ProjectMemoryStore.Entry e = pool.get(id);
            if (e != null) out.add(e);
        }
        return out;
    }

    /** 同一个任务、同一版要求、同一路径条件、同一个问题、同一批候选（按顺序）才算同一个问题 */
    private static String cacheKey(ProjectMemoryStore.Scope scope, String query, List<String> ids) {
        StringBuilder sb = new StringBuilder();
        sb.append(scope.taskId).append('\n').append(scope.revision).append('\n').append(scope.path).append('\n')
                .append(query).append('\n');
        for (String id : ids) sb.append(id).append(',');
        return sb.toString();
    }

    private List<String> remembered(String key) {
        synchronized (cache) {
            return cache.get(key);   // 访问顺序 LinkedHashMap：命中会移到最新
        }
    }

    private void remember(String key, List<String> picked) {
        synchronized (cache) { cache.put(key, new ArrayList<String>(picked)); }
    }

    private boolean backingOff() {
        synchronized (cache) { return clock.getAsLong() < backoffUntilMs; }
    }

    private void failed() {
        synchronized (cache) {
            failures = Math.min(failures + 1, 16);
            backoffUntilMs = clock.getAsLong() + Math.min(BACKOFF_FIRST_MS << (failures - 1), BACKOFF_MAX_MS);
        }
    }

    private void succeeded() {
        synchronized (cache) { failures = 0; backoffUntilMs = 0; }
    }
}
