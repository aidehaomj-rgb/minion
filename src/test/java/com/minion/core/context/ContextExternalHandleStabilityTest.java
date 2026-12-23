package com.minion.core.context;

import com.google.gson.JsonObject;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** P1-2：外置句柄按内容幂等；live 预算投影进 memo（同一段历史不反复落盘、wire 里的句柄不变）。 */
public class ContextExternalHandleStabilityTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static int fileCount(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return 0;
        int n = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path ignored : ds) n++;
        }
        return n;
    }

    private static String text(String marker, int chars) {
        StringBuilder sb = new StringBuilder(chars + 32);
        sb.append("HEAD_").append(marker).append('\n');
        int i = 0;
        while (sb.length() < chars) sb.append(i++ % 2 == 0 ? "0123456789abcdef" : "工具输出数据行，包含中文与换行测试。\n");
        sb.append("\nTAIL_").append(marker);
        return sb.toString();
    }

    private static String readAll(ExternalToolResultStore store, String sessionId, String handle) {
        StringBuilder back = new StringBuilder();
        int offset = 0;
        while (true) {
            ExternalToolResultStore.ReadResult seg = store.read(sessionId, handle, offset, 3072);
            assertTrue(seg.errorCategory + ":" + seg.message, seg.ok);
            back.append(seg.content);
            if (!seg.hasMore) break;
            offset = seg.nextOffset;
        }
        return back.toString();
    }

    private static List<String> toolHandles(List<Message> wire) {
        List<String> handles = new ArrayList<String>();
        for (Message m : wire) {
            if (m.role != Message.Role.TOOL) continue;
            JsonObject meta = ToolBudgetPolicy.parseReceipt(m.content);
            assertNotNull("大结果应带截断回执", meta);
            handles.add(meta.get("handle").getAsString());
        }
        return handles;
    }

    @Test public void externalizeIsIdempotentPerSessionAndContent() throws Exception {
        Path root = temp.newFolder().toPath();
        ExternalToolResultStore a = new ExternalToolResultStore(root, "sess-A");
        String same = text("SAME", 9000);
        ExternalToolResultStore.ExternalResult first = a.externalize("sess-A", same, "Read");
        ExternalToolResultStore.ExternalResult second = a.externalize("sess-A", same, "Read");
        assertTrue(first.message, first.ok && second.ok);
        assertTrue("句柄是 32 位十六进制: " + first.handle, first.handle.matches("[0-9a-f]{32}"));
        assertEquals("同一段原文重复外置得到同一个句柄", first.handle, second.handle);
        assertEquals("同一段原文只落一份盘（正文 + 元数据）", 2, fileCount(a.sessionDir()));
        assertEquals(same, readAll(a, "sess-A", first.handle));

        ExternalToolResultStore.ExternalResult other = a.externalize("sess-A", text("OTHER", 9000), "Read");
        assertTrue(other.message, other.ok);
        assertNotEquals("内容不同句柄不同", first.handle, other.handle);

        ExternalToolResultStore b = new ExternalToolResultStore(root, "sess-B");
        ExternalToolResultStore.ExternalResult foreign = b.externalize("sess-B", same, "Read");
        assertTrue(foreign.message, foreign.ok);
        assertNotEquals("句柄按会话派生，同一段原文换个会话也不是同一个句柄", first.handle, foreign.handle);
        assertEquals(4, fileCount(a.sessionDir()));
        assertFalse("别的会话读不到本会话的句柄", b.read("sess-B", first.handle, 0, 100).ok);
        assertEquals(0, b.read("sess-B", first.handle, 0, 100).content.length());
    }

    @Test public void truncatedExternalizationSharesOneStoredCopyAndIsFlagged() throws Exception {
        Path root = temp.newFolder().toPath();
        ExternalToolResultStore small = new ExternalToolResultStore(root, "sess-C", 65536L, 16, 0L);
        String prefix = text("TRUNC", 70000);
        ExternalToolResultStore.ExternalResult t1 = small.externalize("sess-C", prefix, "Bash");
        ExternalToolResultStore.ExternalResult t2 = small.externalize("sess-C", prefix + "EXTRA_TAIL_DIFFERENT", "Bash");
        assertTrue(t1.message, t1.ok && t2.ok);
        assertTrue("超过单文件上限要标 storedTruncated", t1.storedTruncated && t2.storedTruncated);
        assertEquals("落盘内容相同就共用同一份", t1.handle, t2.handle);
        assertEquals(t1.totalChars, t2.totalChars);
        assertTrue(t1.totalChars < prefix.length());
        assertEquals("读回总长度等于落盘长度", t1.totalChars, small.read("sess-C", t1.handle, 0, 1).totalChars);
        assertEquals(2, fileCount(small.sessionDir()));
    }

    @Test public void liveBudgetProjectionIsMemoizedAndKeepsHandlesAcrossCallsAndAppends() throws Exception {
        Path root = temp.newFolder().toPath();
        com.minion.core.config.SessionContextConfig cfg = new com.minion.core.config.SessionContextConfig();
        cfg.toolBudgetEnabled = true;
        cfg.toolSingleMaxChars = 2000;
        cfg.toolBatchMaxChars = 8000;
        ContextManager cm = new ContextManager(200000, 0.8, 24, null, 0);
        cm.applySessionContextConfig(cfg);
        cm.configureLayeredSession("sess-stable", null, root);
        cm.setExternalReadbackAvailable(true);   // 这段上下文有模型可调用的读回入口（界面装配由 AgentLoop 绑定）；没有入口时默认不外置，见 HeadlessToolBudgetWithoutReadbackTest

        List<Message> history = new ArrayList<Message>();
        history.add(Message.realUser("任务"));
        Message call = Message.assistant("调用工具");
        List<ToolCall> calls = new ArrayList<ToolCall>();
        String[] originals = new String[3];
        for (int i = 0; i < 3; i++) {
            ToolCall tc = new ToolCall(); tc.id = "s-" + i; tc.name = "Bash"; tc.arguments = "{}";
            calls.add(tc);
            originals[i] = text("BIG" + i, 9000);
        }
        call.toolCalls = calls;
        history.add(call);
        for (int i = 0; i < 3; i++) history.add(Message.toolResult("s-" + i, "Bash", originals[i], true));

        int computations = cm.projectionComputations();
        List<String> firstHandles = null;
        for (int k = 0; k < 4; k++) {
            List<String> handles = toolHandles(cm.prepareForRequest(history));
            assertEquals(3, handles.size());
            for (String h : handles) assertTrue("句柄不应为空", h.matches("[0-9a-f]{32}"));
            if (firstHandles == null) firstHandles = handles;
            else assertEquals("同一轮多次取投影，wire 里的句柄不变", firstHandles, handles);
        }
        assertEquals("同一份历史只算一次投影", computations + 1, cm.projectionComputations());
        Path dir = cm.externalToolResultStore().sessionDir();
        assertEquals("每段原文只落一份盘", 6, fileCount(dir));

        history.add(Message.assistant("完成"));
        assertEquals("历史追加后旧结果的句柄不变", firstHandles, toolHandles(cm.prepareForRequest(history)));
        assertEquals("历史追加不重新落盘", 6, fileCount(dir));
        cm.estimate(history);
        cm.shouldCompress(history);
        assertEquals("估算与压缩判断复用同一份投影", 6, fileCount(dir));
    }
}
