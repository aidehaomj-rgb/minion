package com.minion.core.p2;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ActionLedger;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.computeruse.ComputerBatch;
import com.minion.core.tools.computeruse.ComputerUseSession;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Kimi P2 批次子包独立回归：默认关闭基线等价、动态 session/revision、ReDoS、引用与 stale/探针边界。 */
public class BatchStepP2KimiTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class StubTool implements Tool {
        private final String name;
        private final boolean readOnlyDefault;
        StubTool(String name, boolean readOnlyDefault) { this.name = name; this.readOnlyDefault = readOnlyDefault; }
        @Override public String name() { return name; }
        @Override public String description() { return "stub"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return readOnlyDefault; }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success("{\"value\":\"OK\",\"text\":\"完成\"}"); }
    }

    private static Map<String, Tool> desktopTools() {
        Map<String, Tool> m = new LinkedHashMap<String, Tool>();
        m.put("Window", new StubTool("Window", false));
        m.put("Screen", new StubTool("Screen", true));
        return m;
    }

    private static ComputerBatch batch(Map<String, Tool> tools) {
        return new ComputerBatch(tools, new ComputerUseSession(), x -> true, 50);
    }

    private static JsonObject clickStep(String action) {
        JsonObject s = new JsonObject(); s.addProperty("tool", "Window");
        JsonObject a = new JsonObject(); a.addProperty("action", action); s.add("args", a);
        return s;
    }

    private static JsonObject runArgs(JsonObject... steps) {
        JsonArray arr = new JsonArray(); for (JsonObject s : steps) arr.add(s);
        JsonObject o = new JsonObject(); o.add("steps", arr); return o;
    }

    private static Set<String> keySet(JsonObject o) { return o.entrySet().stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()); }

    @Test public void extOffBoundLedgerMatchesUnboundBaselineEventsAndRowKeys() throws Exception {
        Path dir = tmp.newFolder("ledger-off").toPath();
        String sid = "kimi-sid-off";
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(dir, sid), sid, true, null);
        try {
            Map<String, Tool> tools = desktopTools();
            ComputerBatch bound = batch(tools);
            bound.bindActionLedger(ledger, sid, 7L);
            bound.setExtendedSchemaEnabled(() -> false);

            Map<String, Tool> baseTools = desktopTools();
            ComputerBatch baseline = batch(baseTools);

            ToolResult br = bound.execute(runArgs(clickStep("click"), clickStep("read")));
            ToolResult baseR = baseline.execute(runArgs(clickStep("click"), clickStep("read")));
            assertTrue(br.output, br.ok);
            assertTrue(baseR.ok);

            JsonObject brep = JsonParser.parseString(br.output).getAsJsonObject();
            JsonObject baserep = JsonParser.parseString(baseR.output).getAsJsonObject();
            assertEquals(keySet(baserep), keySet(brep));
            JsonArray brows = brep.getAsJsonArray("steps");
            JsonArray baserows = baserep.getAsJsonArray("steps");
            for (int i = 0; i < baserows.size(); i++) {
                JsonObject row = brows.get(i).getAsJsonObject();
                assertEquals(keySet(baserows.get(i).getAsJsonObject()), keySet(row));
                assertFalse(row.has("actionId"));
                assertFalse(row.has("actionStatus"));
                assertFalse(row.has("sendStatus"));
                assertFalse(row.has("readback"));
            }
            assertEquals("ext=false 即使绑了非空账本也零批次账本事件", 0, ledger.eventsForSession(sid).size());
        } finally {
            // ActionLedger 无 close，文件句柄随写关闭
        }
    }

    @Test public void extOnStillRecordsLedgerAndMetaFields() throws Exception {
        Path dir = tmp.newFolder("ledger-on").toPath();
        String sid = "kimi-sid-on";
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(dir, sid), sid, true, null);
        ComputerBatch b = batch(desktopTools());
        b.bindActionLedger(ledger, sid, 1L);
        b.setExtendedSchemaEnabled(() -> true);
        ToolResult r = b.execute(runArgs(clickStep("click")));
        assertTrue(r.output, r.ok);
        JsonObject row = JsonParser.parseString(r.output).getAsJsonObject().getAsJsonArray("steps").get(0).getAsJsonObject();
        assertTrue(row.has("actionId"));
        assertTrue(row.has("actionStatus"));
        assertTrue(row.has("sendStatus"));
        assertTrue(ledger.eventsForSession(sid).size() > 0);
    }

    @Test public void ledgerBridgeReadsLiveSessionRevisionAndLedgerSuppliers() throws Exception {
        Path dir = tmp.newFolder("dyn-scope").toPath();
        ActionLedger l1 = new ActionLedger(ActionLedger.defaultLedgerFile(dir, "s1"), "s1", true, null);
        ActionLedger l2 = new ActionLedger(ActionLedger.defaultLedgerFile(dir, "s2"), "s2", true, null);
        AtomicReference<String> sid = new AtomicReference<String>("s1");
        AtomicLong rev = new AtomicLong(1L);
        AtomicReference<ActionLedger> curLedger = new AtomicReference<ActionLedger>(l1);
        BatchStepLedger bridge = new BatchStepLedger(curLedger::get, sid::get, rev::get);

        assertTrue(bridge.beforeWrite("act-1", "Window", new JsonObject()));
        sid.set("s2"); rev.set(9L); curLedger.set(l2);
        assertTrue(bridge.beforeWrite("act-2", "Window", new JsonObject()));

        assertNotNull(l1.latest("s1", "act-1"));
        assertEquals(1L, l1.latest("s1", "act-1").getTaskRevision());
        assertEquals("s1", l1.latest("s1", "act-1").getSessionId());
        assertNull("新会话动作绝不写回旧会话账本", l1.latest("s1", "act-2"));
        assertNotNull(l2.latest("s2", "act-2"));
        assertEquals(9L, l2.latest("s2", "act-2").getTaskRevision());
        assertEquals("s2", l2.latest("s2", "act-2").getSessionId());
        assertEquals(1, l1.latestByActionId("s1").size());
        assertEquals(1, l2.latestByActionId("s2").size());

        BatchStepSupport.LedgerScope fallback = BatchStepSupport.dynamicScope(l1, "fallback-sid", 4L);
        assertEquals("fallback-sid", fallback.sessionId());
        assertEquals(4L, fallback.revision());
    }

    @Test public void regexRedosPatternsRejectedFastWithExplicitClassification() throws Exception {
        String[] bad = {"(a+)+$", "(a*)*", "(?:.*){20}", "(a|a)*", "((a)*)+", "(a+)+", "(a+){2,}" };
        for (String p : bad) {
            assertFalse("应判不安全: " + p, BatchExpectation.isSafeRegex(p));
            JsonObject ex = new JsonObject(); ex.addProperty("valueMatches", p);
            try {
                BatchExpectation.validate(ex);
                fail("validate 应拒绝 " + p);
            } catch (BatchStepException e) {
                assertEquals("REGEX_UNSAFE", e.code);
            }
        }
        assertTrue(BatchExpectation.isSafeRegex("^abc-\\d{2}$"));
        assertTrue(BatchExpectation.isSafeRegex("https?://.*"));

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4000; i++) sb.append('a');
        JsonObject direct = new JsonObject();
        direct.addProperty("valueMatches", "(a+)+$");
        direct.addProperty("field", "value");
        JsonObject out = new JsonObject(); out.addProperty("value", sb.toString());
        ToolResult last = ToolResult.success(out.toString());
        long t0 = System.nanoTime();
        BatchExpectation.Result r = BatchExpectation.check(direct, last, null);
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        assertFalse(r.ok);
        assertEquals("REGEX_UNSAFE", r.failureClass);
        assertTrue("必须在 200ms 内快速失败，实际 " + ms + "ms", ms < 200L);

        // 经 ComputerBatch 预检也不挂线程、一步不执行
        ComputerBatch b = batch(desktopTools());
        b.setExtendedSchemaEnabled(() -> true);
        JsonObject s = clickStep("click");
        JsonObject expect = new JsonObject(); expect.addProperty("valueMatches", "(a+)+$");
        s.add("expect", expect);
        long t1 = System.nanoTime();
        ToolResult pre = b.execute(runArgs(s));
        long ms2 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
        assertFalse(pre.ok);
        assertEquals("REGEX_UNSAFE", JsonParser.parseString(pre.output).getAsJsonObject().get("failureClass").getAsString());
        assertTrue(ms2 < 200L);
    }

    @Test public void unclosedTemplateBeforeValidReferenceIsCaught() {
        Map<String, Integer> order = new HashMap<String, Integer>(); order.put("s0", 0);
        try {
            BatchReferenceResolver.checkString("前段未闭合 ${oops 后段合法 ${step.s0.value}", order, 1);
            fail("合法引用之前的未闭合 ${ 不应漏检");
        } catch (BatchStepException e) {
            assertEquals("REFERENCE_INVALID", e.code);
        }
        // 闭合的非 step 模板与合法引用不受影响
        BatchReferenceResolver.checkString("literal ${other} and ${step.s0.value}", order, 1);
        BatchReferenceResolver.checkString("plain text without templates", order, 1);
    }

    @Test public void looksStaleUsesExplicitCodesNotReobserveSubstring() {
        assertFalse(BatchExpectation.looksStale("{\"ok\":true,\"hint\":\"可选 reobserve 刷新观察\"}"));
        assertFalse(BatchExpectation.looksStale("可选 reobserve 操作"));
        assertFalse(BatchExpectation.looksStale("{\"failureClass\":\"ACTION_FAILED\",\"message\":\"普通失败\"}"));
        assertTrue(BatchExpectation.looksStale("{\"failureClass\":\"STALE_OBSERVATION\"}"));
        assertTrue(BatchExpectation.looksStale("{\"stale\":true}"));
        assertTrue(BatchExpectation.looksStale("{\"errorCode\":\"OBSERVATION_STALE\"}"));
        assertTrue(BatchExpectation.looksStale("stale observation 快照已过期"));
        assertFalse(BatchExpectation.looksStale("reobserve"));
    }

    @Test public void computerBatchReadbackToolCaseInsensitiveAndListsSupportedNames() {
        Map<String, Tool> m = desktopTools();
        ComputerBatch b = batch(m);
        b.setExtendedSchemaEnabled(() -> true);
        JsonObject s = clickStep("read");
        JsonObject expect = new JsonObject();
        expect.addProperty("readbackTool", "sCrEeN");
        expect.addProperty("textContains", "完成");
        s.add("expect", expect);
        ToolResult r = b.execute(runArgs(s));
        assertTrue(r.output, r.ok);

        JsonObject bad = clickStep("read");
        JsonObject badEx = new JsonObject();
        badEx.addProperty("readbackTool", "NoSuchProbeTool");
        badEx.addProperty("textContains", "完成");
        bad.add("expect", badEx);
        ToolResult pre = b.execute(runArgs(bad));
        assertFalse(pre.ok);
        String err = JsonParser.parseString(pre.output).getAsJsonObject().get("error").getAsString();
        assertTrue(err.contains("Window"));
        assertTrue(err.contains("Screen"));
    }
}
