package com.minion.core.context;

import com.google.gson.JsonObject;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** P1-B 单次/批次预算、截断回执元数据、外置授权分段读回与跨会话/跨工作区拒绝。 */
public class ContextToolBudgetTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static String mixedText(String head, String tail, int approxChars) {
        StringBuilder sb = new StringBuilder(approxChars + 100);
        sb.append(head).append('\n');
        int i = 0;
        while (sb.length() < approxChars - tail.length() - 16) {
            sb.append(i % 2 == 0 ? "0123456789abcdef" : "工具输出数据行，包含中文与换行测试。\n");
            i++;
        }
        sb.append('\n').append(tail);
        return sb.toString();
    }

    @Test public void singleAndBatchBudgetsCharAndTokenBoundedWithCompleteReceiptMetadata() throws Exception {
        Path root = temp.newFolder().toPath();
        com.minion.core.config.SessionContextConfig cfg = new com.minion.core.config.SessionContextConfig();
        cfg.toolBudgetEnabled = true;
        cfg.toolSingleMaxChars = 3000;
        cfg.toolBatchMaxChars = 9000;
        cfg.toolSingleMaxTokens = 850;
        cfg.toolBatchMaxTokens = 2300;
        cfg.toolExternalizeEnabled = true;
        ContextManager cm = new ContextManager(100000, 0.8, 20, null, 0);
        cm.applySessionContextConfig(cfg);
        cm.configureLayeredSession("sess-budget", null, root);
        cm.setExternalReadbackAvailable(true);   // 这段上下文有模型可调用的读回入口（界面装配由 AgentLoop 绑定）；没有入口时默认不外置，见 HeadlessToolBudgetWithoutReadbackTest

        List<ToolBudgetPolicy.ToolOutputItem> items = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
        List<String> originals = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            String text = mixedText("HEAD_ITEM_" + i + "_TOKEN", "TAIL_ITEM_" + i + "_END", 22000);
            originals.add(text);
            items.add(new ToolBudgetPolicy.ToolOutputItem("tc-" + i, "Bash", text, true, null));
        }
        String errText = mixedText("ERR_BEGIN_TOKEN_XYZ", "ERR_TAIL_TOKEN_QQQ", 15000);
        originals.add(errText);
        items.add(new ToolBudgetPolicy.ToolOutputItem("tc-err", "Bash", errText, false, null));

        ToolBudgetPolicy.BudgetedBatch batch = cm.budgetToolBatch(items, "estimated");
        int sumChars = 0, sumTokens = 0;
        for (int i = 0; i < batch.contents.size(); i++) {
            String c = batch.contents.get(i);
            sumChars += c.length();
            int tok = TokenCounter.estimate(c);
            sumTokens += tok;
            assertTrue("single char budget: " + c.length(), c.length() <= cm.toolBudgetPolicy().effectiveSingleMaxChars());
            assertTrue("single token budget: " + tok, tok <= cm.toolBudgetPolicy().effectiveSingleMaxTokens());
            JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
            assertNotNull("expected truncation metadata on item " + i, meta);
            assertTrue(meta.get("omitted").getAsLong() > 0);
            assertTrue(meta.has("offset") && meta.has("nextOffset"));
            assertTrue(meta.get("nextOffset").getAsInt() >= meta.get("offset").getAsInt());
            assertTrue(meta.get("handle").getAsString().length() >= 16);
            assertTrue(meta.has("errorCategory"));
            assertEquals("estimated", meta.get("tokenSource").getAsString());
            if (i == 5) assertEquals("TOOL_ERROR", meta.get("errorCategory").getAsString());
            else assertTrue(meta.get("errorCategory").isJsonNull());
        }
        assertEquals(sumChars, batch.totalChars);
        assertEquals(sumTokens, batch.estimatedTokens);
        assertTrue("batch chars " + sumChars, sumChars <= cm.toolBudgetPolicy().effectiveBatchMaxChars());
        assertTrue("batch tokens " + sumTokens, sumTokens <= cm.toolBudgetPolicy().effectiveBatchMaxTokens());

        // 预算后的消息副本接口：原始 durable 消息不被修改
        List<Message> toolMsgs = new ArrayList<Message>();
        for (int i = 0; i < 3; i++) toolMsgs.add(Message.toolResult("m-" + i, "Read", originals.get(i), true));
        List<Message> budgeted = cm.budgetToolResultMessages(toolMsgs);
        assertEquals(originals.get(0), toolMsgs.get(0).content);
        for (Message m : budgeted) assertTrue(m.content.length() <= 3000);

        // tokenSource 区分估算与 provider usage 校准
        assertEquals("estimated", cm.tokenSourceForBudget());
        cm.observeInputTokens(java.util.Collections.singletonList(Message.user("hi")), 500);
        assertEquals("provider_usage_calibrated", cm.tokenSourceForBudget());

        // live prepareForRequest 接线：默认关与显式开行为验证
        ContextManager live = new ContextManager(100000, 0.8, 20, null, 0);
        live.applySessionContextConfig(cfg);
        live.configureLayeredSession("sess-budget", null, root);
        live.setExternalReadbackAvailable(true);
        List<Message> hist = new ArrayList<Message>();
        Message a = Message.assistant("调用工具");
        List<ToolCall> calls = new ArrayList<ToolCall>();
        for (int i = 0; i < 3; i++) { ToolCall tc = new ToolCall(); tc.id = "h-" + i; tc.name = "Bash"; tc.arguments = "{}"; calls.add(tc); }
        a.toolCalls = calls;
        hist.add(a);
        for (int i = 0; i < 3; i++) hist.add(Message.toolResult("h-" + i, "Bash", originals.get(i), true));
        List<Message> projected = live.prepareForRequest(hist);
        int liveSum = 0;
        for (Message m : projected) if (m.role == Message.Role.TOOL) { liveSum += m.content.length(); assertTrue(m.content.length() <= 3000); }
        assertTrue(liveSum <= 9000);
        assertEquals(originals.get(0), hist.get(1).content);

        ContextManager liveOff = new ContextManager(100000, 0.8, 20, null, 0);
        SessionContextConfigDefault(liveOff);
        assertFalse(liveOff.toolBudgetLiveEnabled());
        assertFalse(liveOff.layeredCompactionEnabled());
    }

    private static void SessionContextConfigDefault(ContextManager cm) {
        cm.applySessionContextConfig(new com.minion.core.config.SessionContextConfig());
    }

    @Test public void externalizedSegmentReadbackExactAndCrossDomainZeroSuccess() throws Exception {
        Path root = temp.newFolder().toPath();
        ExternalToolResultStore sA = new ExternalToolResultStore(root, "sess-A");
        ExternalToolResultStore sB = new ExternalToolResultStore(root, "sess-B");
        List<String> originals = new ArrayList<String>();
        List<String> handles = new ArrayList<String>();
        for (int i = 0; i < 30; i++) {
            String text = "句柄原文头" + i + "🎬" + mixedText("H" + i, "T" + i, 12000 + i * 37) + "🎬尾" + i;
            originals.add(text);
            ExternalToolResultStore.ExternalResult ext = sA.externalize("sess-A", text, "Read");
            assertTrue(ext.message, ext.ok);
            handles.add(ext.handle);
        }
        for (int i = 0; i < 10; i++) sB.externalize("sess-B", "B原文" + i, "Read");

        int totalSegments = 0;
        for (int i = 0; i < handles.size(); i++) {
            String handle = handles.get(i);
            StringBuilder back = new StringBuilder();
            int offset = 0;
            while (true) {
                ExternalToolResultStore.ReadResult r = sA.read("sess-A", handle, offset, 137 + (i % 7) * 311);
                assertTrue(r.errorCategory, r.ok);
                assertEquals(offset, r.offset);
                assertEquals(offset, back.length());
                back.append(r.content);
                totalSegments++;
                if (!r.hasMore) break;
                assertTrue(r.nextOffset > offset);
                offset = r.nextOffset;
            }
            assertEquals(originals.get(i), back.toString());
        }
        assertTrue("expected many segments read back", totalSegments > 300);

        // 跨会话读取（两种调用姿势）与跨工作区句柄读取全部拒绝且 0 内容泄露
        int crossSuccess = 0;
        for (String handle : handles) {
            ExternalToolResultStore.ReadResult r1 = sB.read("sess-B", handle, 0, 100000);
            if (r1.ok || !r1.content.isEmpty() || r1.totalChars != 0) crossSuccess++;
            ExternalToolResultStore.ReadResult r2 = sA.read("sess-B", handle, 0, 100000);
            if (r2.ok || !r2.content.isEmpty() || r2.totalChars != 0) crossSuccess++;
        }
        ExternalToolResultStore otherWorkspaceStore = new ExternalToolResultStore(temp.newFolder().toPath(), "sess-A");
        for (String handle : handles) {
            ExternalToolResultStore.ReadResult r3 = otherWorkspaceStore.read("sess-A", handle, 0, 100000);
            if (r3.ok || !r3.content.isEmpty()) crossSuccess++;
        }
        assertEquals(0, crossSuccess);

        // 路径穿越与非法句柄拒绝
        for (String bad : new String[]{"..", "../" + handles.get(0), "..\\..\\x", handles.get(0) + ".txt", "", "a/b"}) {
            assertFalse("must reject handle " + bad, sA.read("sess-A", bad, 0, 100).ok);
        }

        // ContextManager 公开读回接口的跨 session 拒绝
        ContextManager cm = new ContextManager(100000, 0.8, 20, null, 0);
        cm.configureLayeredSession("sess-A", null, root);
        assertTrue(cm.readToolResultSegment("sess-A", handles.get(0), 0, 1000).ok);
        assertFalse(cm.readToolResultSegment("sess-B", handles.get(0), 0, 1000).ok);
        assertFalse(cm.readToolResultSegment("sess-B", handles.get(0), 0, 1000).content.length() > 0);

        // 磁盘有界：maxFiles 淘汰、maxFileBytes 截断与按会话清理
        ExternalToolResultStore tiny = new ExternalToolResultStore(root, "sess-disk", 65536L, 16, 3600000L);
        for (int i = 0; i < 40; i++) tiny.externalize("sess-disk", "tiny-" + i + "-payload", "Read");
        int txtCount = 0;
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(tiny.sessionDir(), "*.txt")) {
            for (Path p : ds) txtCount++;
        }
        assertTrue("per-session file cap must evict oldest: " + txtCount, txtCount <= 16);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 200000; i++) big.append('b');
        ExternalToolResultStore.ExternalResult capExt = tiny.externalize("sess-disk", big.toString(), "Read");
        assertTrue(capExt.ok && capExt.storedTruncated);
        ExternalToolResultStore.ReadResult capped = tiny.read("sess-disk", capExt.handle, 0, 200000);
        assertTrue(capped.ok);
        assertEquals(capped.content, big.substring(0, capped.content.length()));
        // 保留期清理显式接口（不阻塞写入热路径）
        ExternalToolResultStore shortKeep = new ExternalToolResultStore(root, "sess-ttl", 65536L, 16, 1L);
        shortKeep.externalize("sess-ttl", "will-expire", "Read");
        Thread.sleep(30L);
        assertTrue(shortKeep.cleanupExpiredRetention() >= 1);
        assertTrue(sA.read("sess-A", handles.get(0), 0, 100).ok);

        // sess-disk 清理不影响 sess-A 文件
        tiny.cleanupSession();
        assertTrue(sA.read("sess-A", handles.get(0), 0, 100).ok);
    }

    @Test public void backgroundDeltaProjectionOnlyCarriesIncrementAndLatestCursor() {
        ContextManager cm = new ContextManager(100000, 0.8, 20, null, 0);
        cm.configureLayeredSession("sess-proj", null, temp.getRoot().toPath());
        cm.setExternalReadbackAvailable(true);
        StringBuilder fullLog = new StringBuilder();
        long cursor = 0;
        String prevContent = null;
        for (int round = 0; round < 15; round++) {
            String piece = "BG_CHUNK_" + round + "_" + repeat("x", 800) + "\n";
            fullLog.append(piece);
            long next = fullLog.length();
            String delta = fullLog.substring((int) cursor, (int) next);
            cursor = next;
            Message m = cm.projectBackgroundOutput("tc-bg-" + round, "run-42", delta, "", cursor, 0L, "running", true);
            assertEquals(Message.Role.TOOL, m.role);
            assertEquals("tc-bg-" + round, m.toolCallId);
            assertTrue(m.content.contains("\"deltaOnly\":true"));
            assertTrue(m.content.contains("\"stdoutCursor\":" + next));
            assertTrue(m.content.contains("BG_CHUNK_" + round + "_"));
            if (prevContent != null) assertFalse("must not resend earlier history chunks", m.content.contains("BG_CHUNK_" + (round - 1) + "_"));
            prevContent = m.content;
        }

        // 单轮超大增量也不撑爆预算，并带溢出句柄与 omitted/nextOffset
        String bigDelta = repeat("z", 50000);
        Message big = cm.projectBackgroundOutput("tc-big", "run-42", bigDelta, "", 999999L, 0L, "running", false);
        assertTrue(big.content.length() < 12000);
        assertTrue(big.content.contains("\"stdoutCursor\":999999"));
        JsonObject head = com.google.gson.JsonParser.parseString(big.content.substring(0, big.content.indexOf('\n'))).getAsJsonObject();
        assertTrue(head.get("omitted").getAsLong() > 0);
        assertTrue(head.has("nextOffset") && head.has("overflowHandle"));
        String handle = head.get("overflowHandle").getAsString();
        assertTrue(cm.readToolResultSegment("sess-proj", handle, 0, 200000).ok);
    }

    /** 外置超过单文件上限被截断时，回执的 totalChars 按实际落盘长度算（原文长度另记 originalChars）并标 storedTruncated。 */
    @Test public void truncatedExternalizationReportsTheStoredLengthAndFlagInTheReceipt() throws Exception {
        Path root = temp.newFolder().toPath();
        String original = mixedText("CUT_HEAD_TOKEN", "CUT_TAIL_TOKEN", 90000);
        ExternalToolResultStore small = new ExternalToolResultStore(root, "sess-cut", 65536L, 16, 0L);
        ExternalToolResultStore.ExternalResult ext = small.externalize("sess-cut", original, "Bash");
        assertTrue(ext.message, ext.ok);
        assertTrue(ext.storedTruncated);
        ToolBudgetPolicy p = new ToolBudgetPolicy();
        p.enabled = true; p.singleMaxChars = 2000; p.batchMaxChars = 8000;
        List<ToolBudgetPolicy.ToolOutputItem> items = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
        items.add(new ToolBudgetPolicy.ToolOutputItem("cut-1", "Bash", original, true, null));
        ToolBudgetPolicy.BudgetedBatch batch = p.apply(items, small, "estimated");
        JsonObject meta = ToolBudgetPolicy.parseReceipt(batch.contents.get(0));
        assertNotNull(meta);
        assertTrue("回执要标明落盘时已截断", meta.has("storedTruncated") && meta.get("storedTruncated").getAsBoolean());
        assertEquals(ext.totalChars, meta.get("totalChars").getAsInt());
        assertEquals(original.length(), meta.get("originalChars").getAsInt());
        assertTrue(meta.get("totalChars").getAsInt() < original.length());
        assertTrue(meta.get("omitted").getAsLong() > 0 && meta.get("omitted").getAsLong() <= ext.totalChars);
        assertTrue("回执文本要说明截断", batch.contents.get(0).contains("原文 " + original.length() + " 字符"));
        String handle = meta.get("handle").getAsString();
        assertFalse(handle.isEmpty());

        // 按 offset 读回的总长度与回执 totalChars 一致：模型不会读到一半提前遇到 EOF
        int offset = 0, read = 0;
        while (true) {
            ExternalToolResultStore.ReadResult seg = small.read("sess-cut", handle, offset, 30000);
            assertTrue(seg.errorCategory, seg.ok);
            read += seg.content.length();
            if (!seg.hasMore) break;
            offset = seg.nextOffset;
        }
        assertEquals(meta.get("totalChars").getAsInt(), read);
        assertEquals(read, ext.totalChars);

        ToolBudgetPolicy.Receipt receipt = batch.receipts.get(0);
        assertTrue(receipt.truncated);
        assertEquals(ext.totalChars, receipt.totalChars);
        assertEquals(original.length(), receipt.originalChars);
        assertTrue(receipt.storedTruncated);
        assertTrue(receipt.toJson().get("storedTruncated").getAsBoolean());
        assertEquals(ext.totalChars, receipt.toJson().get("totalChars").getAsInt());

        // 没被截断的外置：totalChars 就是原文长度，不标 storedTruncated
        String fits = mixedText("FIT_HEAD", "FIT_TAIL", 9000);
        List<ToolBudgetPolicy.ToolOutputItem> plain = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
        plain.add(new ToolBudgetPolicy.ToolOutputItem("fit-1", "Bash", fits, true, null));
        ToolBudgetPolicy.BudgetedBatch ok = p.apply(plain, small, "estimated");
        JsonObject plainMeta = ToolBudgetPolicy.parseReceipt(ok.contents.get(0));
        assertEquals(fits.length(), plainMeta.get("totalChars").getAsInt());
        assertFalse(plainMeta.has("storedTruncated"));
        assertFalse(ok.receipts.get(0).storedTruncated);
        assertEquals(fits.length(), ok.receipts.get(0).totalChars);
    }

    /** batchCap 极小、工具数多时，不带正文的回执随分配到的字符数逐级精简，任何配置下整批字符数都不超上限。 */
    @Test public void tinyBatchBudgetKeepsTheWholeBatchWithinTheCapAndKeepsHandlesWhereTheyFit() throws Exception {
        Path root = temp.newFolder().toPath();
        ExternalToolResultStore store = new ExternalToolResultStore(root, "sess-tiny");
        for (int n : new int[]{2, 5, 12, 40}) {
            for (boolean withStore : new boolean[]{true, false}) {
                ToolBudgetPolicy p = new ToolBudgetPolicy();
                p.enabled = true; p.singleMaxChars = 512; p.batchMaxChars = 512; p.tier = "small";
                List<ToolBudgetPolicy.ToolOutputItem> items = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
                for (int i = 0; i < n; i++)
                    items.add(new ToolBudgetPolicy.ToolOutputItem("tiny-" + i, "Bash", mixedText("TINY_HEAD_" + i, "TINY_TAIL_" + i, 9000), true, null));
                ToolBudgetPolicy.BudgetedBatch batch = p.apply(items, withStore ? store : null, "estimated");
                long sum = 0;
                int handles = 0;
                for (int i = 0; i < n; i++) {
                    String c = batch.contents.get(i);
                    sum += c.length();
                    assertTrue("n=" + n + " 单条不超单次上限: " + c.length(), c.length() <= p.effectiveSingleMaxChars());
                    JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
                    if (meta != null && meta.has("handle") && !meta.get("handle").getAsString().isEmpty()) {
                        handles++;
                        ExternalToolResultStore.ReadResult probe = store.read("sess-tiny", meta.get("handle").getAsString(), 0, 10);
                        assertTrue("回执给的句柄要读得回: " + probe.message, probe.ok);
                    }
                }
                assertEquals(batch.totalChars, sum);
                assertTrue("n=" + n + " store=" + withStore + " 整批 " + sum + " 超过上限 " + p.effectiveBatchMaxChars(),
                        sum <= p.effectiveBatchMaxChars());
                if (withStore && n <= 5) assertEquals("n=" + n + " 放得下的句柄不能丢", n, handles);
                if (!withStore) assertEquals("没有外置存储就不该有句柄", 0, handles);
            }
        }
    }

    private static String repeat(String s, int times) {
        StringBuilder sb = new StringBuilder(s.length() * times);
        for (int i = 0; i < times; i++) sb.append(s);
        return sb.toString();
    }
}
