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

        // live prepareForRequest 接线：显式开与显式关（回退）行为验证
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

        // 2.4.35 起两开关默认开：显式设 false 验证回退关闭态
        ContextManager liveOff = new ContextManager(100000, 0.8, 20, null, 0);
        applyExplicitOff(liveOff);
        assertFalse(liveOff.toolBudgetLiveEnabled());
        assertFalse(liveOff.layeredCompactionEnabled());
    }

    private static void applyExplicitOff(ContextManager cm) {
        com.minion.core.config.SessionContextConfig off = new com.minion.core.config.SessionContextConfig();
        off.toolBudgetEnabled = false;
        off.layeredCompactionEnabled = false;
        cm.applySessionContextConfig(off);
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

    private static List<ToolBudgetPolicy.ToolOutputItem> pairOf(String text) {
        List<ToolBudgetPolicy.ToolOutputItem> items = new ArrayList<ToolBudgetPolicy.ToolOutputItem>();
        items.add(new ToolBudgetPolicy.ToolOutputItem("pair-0", "Bash", text, true, null));
        items.add(new ToolBudgetPolicy.ToolOutputItem("pair-1", "Bash", text, true, null));
        return items;
    }

    /** 两条相同的长输出：超单条上限会外置，批次上限平分到每条。 */
    private static ToolBudgetPolicy.BudgetedBatch applyPair(ExternalToolResultStore store, List<ToolBudgetPolicy.ToolOutputItem> items, int batchMaxChars) {
        ToolBudgetPolicy p = new ToolBudgetPolicy();
        p.enabled = true; p.singleMaxChars = 512; p.batchMaxChars = batchMaxChars;
        return p.apply(items, store, "estimated");
    }

    /** 不带读回提示的完整回执（元数据本身）的长度：第一次出现完整形态回执时每条分到的刚好是它。 */
    private static int bareReceiptLength(ExternalToolResultStore store, List<ToolBudgetPolicy.ToolOutputItem> items) {
        for (int cap = 512; cap <= 1200; cap++) {
            String c = applyPair(store, items, cap).contents.get(0);
            JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
            if (meta != null && meta.has("originalEstimatedTokens")) return c.length();
        }
        throw new AssertionError("夹具要能找到第一次出现完整回执的批次上限");
    }

    /** 预览被预算挤窄时（没有预览、只剩开头或结尾一两个字符），带句柄的回执只要放得下读回提示，就要写明怎么读回。
     *  批次上限逐档扫过保底回执上下的宽度。返回：没有预览 / 只剩开头 / 只剩结尾 / 头尾都有 各出现几次（都带提示），放得下却缺提示几次。 */
    private int[] sweepNarrowReceipts(ExternalToolResultStore store, String text) {
        List<ToolBudgetPolicy.ToolOutputItem> items = pairOf(text);
        int bare = bareReceiptLength(store, items);
        int hint = ToolBudgetPolicy.READBACK_REST.length();
        int noTail = 0, headOnly = 0, tailOnly = 0, bothEnds = 0, missing = 0;
        for (int cap = 2 * bare - 60; cap <= 2 * (bare + hint) + 60; cap += 2) {   // 偶数上限：每条分到 cap / 2
            for (String c : applyPair(store, items, cap).contents) {
                JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
                if (meta == null || !meta.has("originalEstimatedTokens")) continue;   // 只看完整形态的回执
                assertFalse("窄预览的回执不能丢句柄", meta.get("handle").getAsString().isEmpty());
                assertTrue("窄预览的回执确有省略", meta.get("omitted").getAsLong() > 0);
                String body = c.substring(c.indexOf(ToolBudgetPolicy.META_END) + ToolBudgetPolicy.META_END.length() + 1);
                if (!body.contains("read_tool_result")) {
                    if (cap / 2 >= bare + hint) missing++;   // 放得下「元数据 + 读回提示」却没带
                    continue;
                }
                boolean head = body.indexOf('§') >= 0;
                boolean tail = body.indexOf('Ω') >= 0 || body.indexOf('¤') >= 0 || body.indexOf('\uD83D') >= 0;
                String omitted = !tail ? "后面省略" : head ? "中间省略" : "前面省略";
                assertTrue("省略的位置写错: " + body, body.contains(omitted));
                if (!head && !tail) noTail++; else if (head && !tail) headOnly++; else if (!head) tailOnly++; else bothEnds++;
            }
        }
        return new int[]{noTail, headOnly, tailOnly, bothEnds, missing};
    }

    @Test public void narrowPreviewReceiptWithAHandleStillTellsHowToReadBack() throws Exception {
        ExternalToolResultStore store = new ExternalToolResultStore(temp.newFolder().toPath(), "sess-narrow");
        String body = "§" + repeat("Ω", 9000);
        int[] plain = sweepNarrowReceipts(store, body + "¤");             // 结尾是普通字符
        int[] paired = sweepNarrowReceipts(store, body + "\uD83D\uDE00"); // 结尾是代理对：很窄的尾巴会被整体让掉，只剩开头
        String shapes = " 普通结尾 没有预览 " + plain[0] + " / 只剩结尾 " + plain[2] + " 头尾都有 " + plain[3]
                + "；代理对结尾 没有预览 " + paired[0] + " / 只剩开头 " + paired[1];
        assertEquals("普通结尾：放得下读回提示却没带的回执（处）:" + shapes, 0, plain[4]);
        assertEquals("代理对结尾：放得下读回提示却没带的回执（处）:" + shapes, 0, paired[4]);
        assertTrue("夹具要真的落到带提示的、没有预览的回执:" + shapes, plain[0] > 0 && paired[0] > 0);
        assertTrue("夹具要真的落到带提示的、只剩结尾的回执:" + shapes, plain[2] > 0 && paired[2] == 0);
        assertTrue("夹具要真的落到带提示的、只剩开头一个字符的回执:" + shapes, paired[1] > 0 && plain[1] == 0);
    }

    /** 保底回执带着读回提示变长后，预算紧到放不下它的条目逐级精简：先去掉读回提示（字段一个不少），再减字段。 */
    @Test public void tightBatchDropsTheReadbackHintBeforeItDropsAnyField() throws Exception {
        ExternalToolResultStore store = new ExternalToolResultStore(temp.newFolder().toPath(), "sess-tight-chain");
        List<ToolBudgetPolicy.ToolOutputItem> items = pairOf("§" + repeat("Ω", 9000) + "¤");
        int hint = ToolBudgetPolicy.READBACK_REST.length();
        int base = -1;   // 带读回提示的保底回执刚好放得下的偶数批次上限
        for (int cap = 512; cap <= 1200 && base < 0; cap += 2) {
            String c = applyPair(store, items, cap).contents.get(0);
            JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
            if (meta != null && meta.has("originalEstimatedTokens") && c.contains("read_tool_result")) base = cap;
        }
        assertTrue("夹具要能找到保底回执刚好放得下的批次上限", base > 0);

        // 差一点放不下：去掉的是读回提示，字段一个不少
        for (int cap : new int[]{base - 2, base - hint}) {
            String c = applyPair(store, items, cap).contents.get(0);
            JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
            assertTrue("提示放不下时字段一个不少: " + c, meta.has("originalEstimatedTokens"));
            assertTrue(meta.has("errorCategory") && meta.has("budgetScope") && meta.has("tokenSource"));
            assertFalse(meta.get("handle").getAsString().isEmpty());
            assertFalse("这一级放不下提示，就不带: " + c, c.contains("read_tool_result"));
            assertTrue("不超分到的字符: " + c.length() + " > " + cap / 2, c.length() <= cap / 2);
        }

        // 再往下才轮到减字段：定位字段还在，句柄还在
        String slimmed = applyPair(store, items, base - 2 * hint - 40).contents.get(0);
        JsonObject slimMeta = ToolBudgetPolicy.parseReceipt(slimmed);
        assertTrue("减字段时 errorCategory 等定位字段先留着: " + slimmed, slimMeta.has("errorCategory") && slimMeta.has("budgetScope"));
        assertFalse(slimMeta.get("handle").getAsString().isEmpty());
        assertTrue(slimmed.length() <= (base - 2 * hint - 40) / 2);
    }

    /** token 上限卡在保底回执附近：读回提示放不下就先去掉提示，不让它把本来放得下的回执顶成超限。 */
    @Test public void tokenCapNearTheFloorReceiptDropsTheHintInsteadOfBustingTheCap() throws Exception {
        ExternalToolResultStore store = new ExternalToolResultStore(temp.newFolder().toPath(), "sess-token-tight");
        List<ToolBudgetPolicy.ToolOutputItem> items = pairOf("§" + repeat("Ω", 9000) + "¤");
        String scope = repeat("s", 1000);   // 把回执元数据撑到 token 上限可能落在的量级
        int hintTokens = TokenCounter.estimate(ToolBudgetPolicy.READBACK_REST);
        int withHint = 0, bare = 0;
        // 下限从「不带说明字段的回执放得下」起：再低的区间紧凑回执本来就不看 token 上限，不在这条测试的范围内
        for (int t = 316; t <= 460; t += 2) {
            ToolBudgetPolicy p = new ToolBudgetPolicy();
            p.enabled = true; p.singleMaxChars = 2000; p.batchMaxChars = 3000; p.singleMaxTokens = t; p.batchMaxTokens = 2 * t;
            ToolBudgetPolicy.BudgetedBatch batch = p.apply(items, store, "estimated", scope);
            assertTrue("整批 token " + batch.estimatedTokens + " 超过上限 " + p.effectiveBatchMaxTokens(),
                    batch.estimatedTokens <= p.effectiveBatchMaxTokens());
            for (String c : batch.contents) {
                JsonObject meta = ToolBudgetPolicy.parseReceipt(c);
                assertNotNull(meta);
                assertFalse("token 上限再紧，放得下的句柄不能丢", meta.get("handle").getAsString().isEmpty());
                assertTrue("单条 token " + TokenCounter.estimate(c) + " 超过上限 " + t + ": " + c, TokenCounter.estimate(c) <= t);
                if (c.contains("read_tool_result")) withHint++;
                else if (meta.has("originalEstimatedTokens")) {
                    bare++;
                    assertTrue("完整回执去掉读回提示只能是因为放不下: " + TokenCounter.estimate(c) + " + " + hintTokens + " 对上限 " + t,
                            TokenCounter.estimate(c) + hintTokens > t);
                }
            }
        }
        assertTrue("夹具要真的扫到带读回提示的回执", withHint > 0);
        assertTrue("夹具要真的扫到因放不下而去掉提示的完整回执", bare > 0);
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
