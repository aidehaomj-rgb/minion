package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.context.ContextTool;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.*;

/** P1-5 会话级 token 与工具成本账本测试（默认关 cost.ledger.enabled=false）。 */
public class SessionCostLedgerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private final List<AgentLoop> loops = new ArrayList<AgentLoop>();
    private final java.util.Map<AgentLoop, Config> loopConfigs = new java.util.IdentityHashMap<AgentLoop, Config>();

    @After public void tearDown() {
        for (AgentLoop l : loops) try { l.shutdown(); } catch (RuntimeException ignored) { }
    }

    private static Usage reported(int in, int out, int reason, int cacheHit, boolean cacheReported) {
        Usage u = new Usage();
        u.inputTokens = in; u.outputTokens = out; u.reasoningTokens = reason;
        u.cacheHitTokens = cacheHit; u.cacheReported = cacheReported; u.estimated = false;
        u.totalTokens = in + out;
        return u;
    }

    private static JsonObject statusArgs() {
        JsonObject o = new JsonObject(); o.addProperty("action", "status"); return o;
    }

    private AgentLoop newLoop(String folder) throws Exception {
        Path root = tmp.newFolder(folder).toPath();
        Workspace ws = new Workspace(root.toString());
        Config loopCfg = Config.load(root.resolve("cfg"));
        ConfirmGate gate = new ConfirmGate(loopCfg, new FakeConfirmUi(com.minion.core.tools.confirm.ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(), new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, ws, Session.create(ws.workDir(), "fake"));
        loops.add(loop);
        loopConfigs.put(loop, loopCfg);
        return loop;
    }

    @Test public void reportedAndEstimatedUsageNeverMixedInTotals() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        s.costLedger().recordUsage(reported(100, 20, 5, 30, true));
        s.costLedger().recordUsage(reported(50, 10, 0, 0, false));
        Usage est = Usage.estimate(new ArrayList<Message>(), "估算输出");
        est.inputTokens = 77; est.outputTokens = 9;
        s.costLedger().recordUsage(est);

        JsonObject j = s.costLedger().toJson(0);
        assertEquals(3, j.get("requests").getAsLong());
        assertEquals(2, j.get("reportedRequests").getAsLong());
        assertEquals(1, j.get("estimatedOnlyRequests").getAsLong());
        assertEquals(150, j.get("apiInputTokens").getAsLong());
        assertEquals(30, j.get("apiOutputTokens").getAsLong());
        assertEquals(5, j.get("apiReasoningTokens").getAsLong());
        assertEquals(77, j.get("estimatedInputTokens").getAsLong());
        assertEquals(30, j.get("cacheHitTokens").getAsLong());
        assertEquals("session_memory_only", j.get("scope").getAsString());
        assertFalse(j.get("overBudget").getAsBoolean());
    }

    @Test public void appendLiveProductionHookCountsToolCharsAndUtf8Bytes() throws Exception {
        AgentLoop loop = newLoop("ws-append");
        // 开关默认关闭：零分配、零记账（P2-1）
        loop.appendLive(Message.toolResult("t0", "Bash", "off-stage", true));
        assertNull(loop.session.existingCostLedger());
        loopConfigs.get(loop).set("cost.ledger.enabled", "true");
        loop.appendLive(Message.toolResult("t1", "Bash", "ab中", true));
        JsonObject j = loop.session.costLedger().toJson(0);
        assertEquals(3, j.get("toolResultChars").getAsLong());
        assertEquals(5, j.get("toolResultBytes").getAsLong());
        // 开关关闭的 ContextTool 即便内部有账本累计也不暴露 costLedger
        Config cfg = Config.load(tmp.newFolder("default-cfg").toPath());
        ContextTool tool = new ContextTool(loop.session, 10000, cfg);
        ToolResult r = tool.execute(statusArgs());
        assertFalse(r.output.contains("costLedger"));
        assertFalse(r.output.trim().startsWith("{"));
    }

    @Test public void compactionsCountAndPositiveSavedTokensOnly() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        s.costLedger().recordCompaction(1000, 400);
        s.costLedger().recordCompaction(500, 700);
        s.costLedger().recordCompaction(600, 600);
        JsonObject j = s.costLedger().toJson(0);
        assertEquals(3, j.get("compactions").getAsLong());
        assertEquals(600, j.get("compactionSavedTokens").getAsLong());
    }

    @Test public void overBudgetOnlyMarksFlagAndNeverBlocksSubsequentAccounting() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        s.costLedger().recordUsage(reported(600, 20, 0, 0, false));
        assertTrue(s.costLedger().toJson(500).get("overBudget").getAsBoolean());
        s.costLedger().recordToolResult("继续工具结果");
        s.costLedger().recordUsage(reported(10, 5, 0, 0, false));
        JsonObject j = s.costLedger().toJson(500);
        assertEquals(2, j.get("requests").getAsLong());
        assertEquals(6, j.get("toolResultChars").getAsLong());
        assertEquals(18, j.get("toolResultBytes").getAsLong());
        assertTrue(j.get("overBudget").getAsBoolean());
        assertFalse("阈值为 0 时不开启预算提醒", s.costLedger().toJson(0).get("overBudget").getAsBoolean());
    }

    @Test public void contextToolDefaultOffStatusByteIdenticalAndSchemaUnchanged() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        s.costLedger().recordUsage(reported(123, 45, 0, 0, false));
        Config c1 = Config.load(tmp.newFolder("c1").toPath());
        Config c2 = Config.load(tmp.newFolder("c2").toPath());
        assertFalse(c1.costLedgerEnabled());
        ToolResult r1 = new ContextTool(s, 10000, c1).execute(statusArgs());
        ToolResult r2 = new ContextTool(s, 10000, c2).execute(statusArgs());
        assertTrue(r1.ok);
        assertEquals(r2.output, r1.output);
        assertFalse(r1.output.contains("costLedger"));
        ContextTool ct = new ContextTool(s, 10000, c1);
        String expectedSchema = com.minion.core.tools.SchemaGenerator.objectSchema("上下文统计",
                new String[]{"action", "limit", "outputMode", "readMode"}, new String[]{"action"}).toString();
        assertEquals(expectedSchema, ct.schema().toString());
        assertFalse(ct.description().contains("costLedger"));
    }

    @Test public void contextToolEnabledReturnsJsonWithCostLedgerSubobject() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        s.costLedger().recordUsage(reported(150, 30, 0, 40, true));
        s.costLedger().recordToolResult("12345");
        Config cfg = Config.load(tmp.newFolder("on-cfg").toPath());
        cfg.set("cost.ledger.enabled", "true");
        cfg.set("cost.ledger.token.warn", "100");
        ContextTool ct = new ContextTool(s, 10000, cfg);
        ToolResult r = ct.execute(statusArgs());
        assertTrue(r.output, r.ok);
        assertTrue(r.output.trim().startsWith("{"));
        JsonObject j = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue(j.has("costLedger"));
        assertTrue(j.get("summary").getAsString().contains("会话: "));
        JsonObject c = j.getAsJsonObject("costLedger");
        assertEquals(1, c.get("requests").getAsLong());
        assertEquals(150, c.get("apiInputTokens").getAsLong());
        assertEquals(5, c.get("toolResultChars").getAsLong());
        assertTrue(c.get("overBudget").getAsBoolean());
    }

    @Test public void twoSessionsLedgersAreIndependent() throws Exception {
        Session s1 = Session.create(tmp.getRoot().toString(), "s1");
        Session s2 = Session.create(tmp.getRoot().toString(), "s2");
        assertSame(s1.costLedger(), s1.costLedger());
        s1.costLedger().recordUsage(reported(10, 2, 0, 0, false));
        s1.costLedger().recordToolResult("hello");
        JsonObject j1 = s1.costLedger().toJson(0), j2 = s2.costLedger().toJson(0);
        assertEquals(1, j1.get("requests").getAsLong());
        assertEquals(0, j2.get("requests").getAsLong());
        assertEquals(0, j2.get("toolResultChars").getAsLong());
    }

    @Test public void fourPlaceDefaultsConsistentAndFlagsWired() throws Exception {
        Properties tpl = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/config.properties")) { assertNotNull(in); tpl.load(in); }
        Properties preset = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/replica-offline.properties")) { assertNotNull(in); preset.load(in); }
        assertEquals("false", tpl.getProperty("cost.ledger.enabled"));
        assertEquals("false", preset.getProperty("cost.ledger.enabled"));
        assertEquals("0", tpl.getProperty("cost.ledger.token.warn"));
        assertEquals("0", preset.getProperty("cost.ledger.token.warn"));
        Config c = Config.load(tmp.newFolder("fresh").toPath());
        assertFalse(c.costLedgerEnabled());
        assertEquals(0L, c.costLedgerTokenWarn());
        assertTrue(FeatureFlags.known("cost.ledger.enabled"));
        assertTrue(FeatureFlags.wired("cost.ledger.enabled"));
        assertTrue(FeatureFlags.wired("cost.ledger.token.warn"));
    }

    @Test public void ledgerSerializationContainsNumbersOnlyAndNoSecretText() throws Exception {
        Session s = Session.create(tmp.getRoot().toString(), "t");
        s.costLedger().recordToolResult("密码SECRET-不应入账本 abc");
        s.costLedger().recordUsage(reported(42, 7, 1, 3, true));
        String json = s.costLedger().toJson(100).toString();
        assertFalse(json.contains("SECRET"));
        assertFalse(json.contains("不应"));
        for (int i = 0; i < json.length(); i++) assertTrue("只允许 ASCII 键名与数字值: " + json.charAt(i), json.charAt(i) < 128);
    }
}
