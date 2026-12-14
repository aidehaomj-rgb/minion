package com.minion.core.context;

import com.google.gson.JsonObject;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** §6.2 记忆索引双上限 + 召回选择（SideQuery/回退）验收 */
public class MemoryIndexAndRecallTest {
    @org.junit.Rule public org.junit.rules.TemporaryFolder tmp = new org.junit.rules.TemporaryFolder();

    // ==================== 读文件：编码与截断 ====================

    /** 记事本 ANSI 保存的 MEMORY.md 是 GBK：以前按 UTF-8 硬解成整篇替换字符，进了每轮请求的 system 前缀 */
    @Test public void gbkIndexFileIsDecodedInsteadOfTurningIntoReplacementCharacters() throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("minion-memindex-");
        java.nio.file.Path file = root.resolve(".minion/memory/MEMORY.md");
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.write(file, "# 记忆索引\n- decision: 规范.md 周五提交周报".getBytes(java.nio.charset.Charset.forName("GBK")));
        String text = MemoryIndex.loadBounded(root);
        assertTrue(text, text.contains("周五提交周报"));
        assertFalse(text, text.contains("\uFFFD"));
    }

    /** 25KB 截断处切在多字节字符中间时，去掉末尾不完整的那半个字符 */
    @Test public void truncationDoesNotSplitAMultibyteCharacter() {
        byte[] text = "ab中文".getBytes(java.nio.charset.StandardCharsets.UTF_8);   // 1 1 3 3
        org.junit.Assert.assertEquals(2, MemoryIndex.trimToCharacterBoundary(java.util.Arrays.copyOf(text, 3)).length);      // 切在“中”的第 1 字节后 → 回退到 "ab"
        org.junit.Assert.assertEquals(2, MemoryIndex.trimToCharacterBoundary(java.util.Arrays.copyOf(text, 4)).length);      // 切在“中”的第 2 字节后 → 回退到 "ab"
        org.junit.Assert.assertEquals(5, MemoryIndex.trimToCharacterBoundary(java.util.Arrays.copyOf(text, 5)).length);      // 正好是完整字符“中”
        org.junit.Assert.assertEquals(5, MemoryIndex.trimToCharacterBoundary(java.util.Arrays.copyOf(text, 6)).length);      // 切在“文”的第 1 字节后
        org.junit.Assert.assertSame(text, MemoryIndex.trimToCharacterBoundary(text));                                        // 没截断就原样返回
    }

    // ==================== 索引双上限 ====================

    @Test public void indexCapsAtLinesAndBytes() {
        List<String> lines = new ArrayList<String>();
        for (int i = 0; i < 300; i++) lines.add("- 行 " + i);
        StringBuilder warn = new StringBuilder();
        String idx = MemoryIndex.render(lines, warn);
        long lineCount = idx.chars().filter(c -> c == '\n').count();
        assertTrue(lineCount <= MemoryIndex.MAX_LINES + 2);   // 头部 2 行 + 条目 ≤200
        assertTrue(idx.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MemoryIndex.MAX_BYTES);
        assertTrue(warn.length() > 0);   // 超限警告

        // 少量行无警告
        StringBuilder noWarn = new StringBuilder();
        MemoryIndex.render(Arrays.asList("- a", "- b"), noWarn);
        assertEquals(0, noWarn.length());
    }

    /** 超长单行不能绕过：行数少但字节超 → 字节截断在换行处且不撕多字节 */
    @Test public void longSingleLineTruncatedByBytes() {
        List<String> lines = new ArrayList<String>();
        StringBuilder huge = new StringBuilder("- 长行");
        for (int i = 0; i < 30000; i++) huge.append('字');
        lines.add(huge.toString());
        lines.add("- 第二行");
        StringBuilder warn = new StringBuilder();
        String idx = MemoryIndex.render(lines, warn);
        assertTrue(idx.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MemoryIndex.MAX_BYTES);
        assertTrue(warn.length() > 0);
        assertFalse(idx.endsWith("\uFFFD"));   // 不以替换符收尾（未撕开多字节）
    }

    @Test public void lineFormatterClipsLongDescriptions() {
        String long1 = MemoryIndex.line("fact", "memory/a.md", "短描述");
        assertTrue(long1.startsWith("- fact | memory/a.md | 短描述"));
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < 500; i++) d.append('描');
        String clipped = MemoryIndex.line("fact", "p", d.toString());
        assertTrue(clipped.length() < 150);
        assertTrue(clipped.endsWith("…"));
    }

    // ==================== 召回选择 ====================

    /** SideQuery 可用：JSON 数组选择、排除 MEMORY.md 与已展示、上限 5 */
    @Test public void recallViaSideQuerySelection() {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "[\"- fact | memory/deploy.md | 部署步骤\", \"- fact | memory/api.md | 接口约定\"]";
        List<String> headers = Arrays.asList(
                "- fact | memory/deploy.md | 部署步骤",
                "- fact | memory/api.md | 接口约定",
                "- idx | MEMORY.md | 索引",
                "- fact | memory/old.md | 已展示");
        List<String> picked = MemoryRecall.select(llm, headers, "部署问题", Arrays.asList("memory/old.md"));
        assertEquals(2, picked.size());
        assertTrue(picked.get(0).contains("deploy.md"));
        // 输出里的 MEMORY.md/old 候选已被过滤，不可能被选中
    }

    /** SideQuery 失败/畸形 → 回退关键词（现状口径），仍上限 5 */
    @Test public void recallFallsBackToKeywordOnFailure() {
        LlmClient broken = new LlmClient() {
            public String completeChat(List<Message> m, String s) throws LlmException { throw new LlmException(LlmException.Type.OTHER, "挂了", true, 500, "", 0); }
            public void streamChat(List<Message> m, List<JsonObject> t, StreamHandler h) throws LlmException { throw new UnsupportedOperationException(); }
        };
        List<String> headers = new ArrayList<String>();
        for (int i = 0; i < 8; i++) headers.add("- fact | memory/db" + i + ".md | 数据库连接配置");
        headers.add("- fact | memory/web.md | 前端构建");
        List<String> picked = MemoryRecall.select(broken, headers, "数据库 连接 配置 怎么改", null);
        assertEquals(MemoryRecall.MAX_SELECT, picked.size());
        assertTrue(picked.get(0).contains("db"));
        // 无匹配词 → 空
        assertTrue(MemoryRecall.select(null, headers, "完全无关词", null).isEmpty());
    }

    /** W16 精排：模型回的是编号，按它给的顺序取，最多 3 条（候选池、超时、缓存和降级的细节见 MemoryRecallRerankerTest） */
    @Test public void rerankFollowsTheModelsOrderAndCapsAtThree() throws Exception {
        ProjectMemoryStore store = verifiedStore();
        MemoryRecallQuery q = MemoryRecallQuery.from("部署 周报 数据库 评审 约定");
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> lexical = store.recall(q, MemoryRecall.RERANK_POOL, scope);
        assertEquals("四条都是词法结果，候选池就是它们", 4, lexical.size());
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "```json\n[3,1,4,2]\n```";
        MemoryRecallReranker.Outcome out = new MemoryRecallReranker().rerank(llm, store, q, scope, "部署 周报 数据库 评审 约定", null);
        assertEquals("model", out.source);
        assertEquals(4, out.poolCount);
        assertEquals(Arrays.asList(lexical.get(2).id, lexical.get(0).id, lexical.get(3).id), ids(out.hits));
        assertEquals(MemoryRecall.RERANK_KEEP, out.hits.size());
        String prompt = llm.completeChatRequests.get(0);
        assertTrue(prompt, prompt.contains("\n1. project | "));
        assertTrue(prompt, prompt.contains("\n4. project | "));
        assertTrue(prompt, prompt.contains("\n任务：部署 周报 数据库 评审 约定"));
    }

    /** 模型一条没挑、回的不是编号、侧路失败、没给模型、只有一条：都保留词法结果（和开关关着时一样是前 3 条） */
    @Test public void rerankFallsBackToTheLexicalResultWhenTheModelDoesNotDecide() throws Exception {
        ProjectMemoryStore store = verifiedStore();
        MemoryRecallQuery q = MemoryRecallQuery.from("约定");
        ProjectMemoryStore.Scope scope = new ProjectMemoryStore.Scope();
        List<ProjectMemoryStore.Entry> lexical = store.recall(q, 3, scope);
        assertEquals(3, lexical.size());
        for (String answer : new String[]{"[]", "[9,-1,\"x\"]", "不是数组", "{}"}) {
            FakeLlmClient llm = new FakeLlmClient();
            llm.compressResult = answer;
            MemoryRecallReranker.Outcome out = new MemoryRecallReranker().rerank(llm, store, q, scope, "约定", null);
            assertEquals(answer, ids(lexical), ids(out.hits));
            assertEquals(answer, "lexical", out.source);
        }
        assertEquals("没有模型", ids(lexical), ids(new MemoryRecallReranker().rerank(null, store, q, scope, "约定", null).hits));
        LlmClient broken = new LlmClient() {
            public String completeChat(List<Message> m, String s) throws LlmException { throw new LlmException(LlmException.Type.OTHER, "挂了", true, 500, "", 0); }
            public void streamChat(List<Message> m, List<JsonObject> t, StreamHandler h) throws LlmException { throw new UnsupportedOperationException(); }
        };
        MemoryRecallReranker.Outcome failed = new MemoryRecallReranker().rerank(broken, store, q, scope, "约定", null);
        assertEquals("侧路失败", ids(lexical), ids(failed.hits));
        assertEquals("error", failed.reason);
        ProjectMemoryStore single = new ProjectMemoryStore(tmp.newFolder().toPath());
        ProjectMemoryStore.Entry only = single.remember("project", "部署约定：先停服务再替换 jar", "用户明确要求");
        single.setVerified(only.id, true);
        MemoryRecallReranker.Outcome one = new MemoryRecallReranker().rerank(new FakeLlmClient(), single, MemoryRecallQuery.from("部署约定"), scope, "部署约定", null);
        assertEquals("只有一条候选、又本来就是词法结果：不请求", java.util.Collections.singletonList(only.id), ids(one.hits));
        assertEquals("single_candidate", one.reason);
    }

    private static List<String> ids(List<ProjectMemoryStore.Entry> hits) {
        List<String> out = new ArrayList<String>();
        for (ProjectMemoryStore.Entry e : hits) out.add(e.id);
        return out;
    }

    /** 四条已核验的项目记忆，互不相干 */
    private ProjectMemoryStore verifiedStore() throws Exception {
        ProjectMemoryStore store = new ProjectMemoryStore(tmp.newFolder().toPath());
        String[] texts = {"部署约定：先停服务再替换 jar", "周报约定：周报固定周五下午提交", "数据库约定：备份在凌晨两点执行", "评审约定：合并前要有两人复核"};
        for (String text : texts) {
            ProjectMemoryStore.Entry e = store.remember("project", text, "用户明确要求");
            store.setVerified(e.id, true);
        }
        return store;
    }
}
