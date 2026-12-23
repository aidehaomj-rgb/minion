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

    private static String rep(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    @Test public void chainedTopLevelQuantifiersRejectedAsRegexUnsafeBeforeAnyStepRuns() throws Exception {
        // 先断言预检口径：旧实现放行这些写法，第一条断言就红，后面的 check 不会真去跑多项式匹配
        String[] chained = {".*.*.*.*X", ".*.*.*.*.*.*.*.*X", "a*a*a*a*a*b", "a*b*c*d*e", "\\d+-\\d+-\\d+-\\d+",
                ".*.*.*X", "a*a*a*X"};
        for (String p : chained) {
            assertFalse("顶层连续独立量词应判不安全: " + p, BatchExpectation.isSafeRegex(p));
            JsonObject ex = new JsonObject(); ex.addProperty("valueMatches", p);
            try {
                BatchExpectation.validate(ex);
                fail("预检应拒绝 " + p);
            } catch (BatchStepException e) {
                assertEquals("REGEX_UNSAFE", e.code);
                assertTrue(e.getMessage(), e.getMessage().contains("可变量词数超过安全上限 2"));
            }
            // check 路径同样拒绝；给短输入，万一将来上限被放宽也不会把测试线程挂死
            JsonObject expect = new JsonObject(); expect.addProperty("valueMatches", p); expect.addProperty("field", "value");
            BatchExpectation.Result r = BatchExpectation.check(expect, ToolResult.success("{\"value\":\"" + rep('a', 30) + "\"}"), null);
            assertFalse(p, r.ok);
            assertEquals(p, "REGEX_UNSAFE", r.failureClass);
        }
        // 可变量词上限 2：正好 2 个照常通过，第 3 个拒绝（3×512 实测要十几秒，所以不取 3）
        assertTrue(BatchExpectation.isSafeRegex("a*b*c"));
        assertTrue(BatchExpectation.isSafeRegex(".*.*X"));
        assertFalse(BatchExpectation.isSafeRegex("a*b*c*d"));
        assertFalse(BatchExpectation.isSafeRegex(".*.*.*X"));
        assertTrue(BatchExpectation.isSafeRegex("a{2,}b{2,}c"));
        // 定长 {n} / {n,n} 不重试、不计入；{m,n}、{n,} 计入
        assertTrue(BatchExpectation.isSafeRegex("^\\d{4}-\\d{2}-\\d{2}$"));
        assertTrue(BatchExpectation.isSafeRegex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$"));
        assertTrue(BatchExpectation.isSafeRegex("a{2,2}b{2,2}c{2,2}"));
        assertTrue(BatchExpectation.isSafeRegex("^\\d{4}-\\d{2}-\\d{2}X*$"));
        assertFalse(BatchExpectation.isSafeRegex("^\\d{4}-\\d{2}-\\d{2}X*Y*Z*$"));
        assertFalse(BatchExpectation.isSafeRegex("a{2,3}b{2,3}c{2,3}"));
        assertFalse(BatchExpectation.isSafeRegex("a{2,}b{2,}c+"));

        // 量词很少的业务正则不受影响
        String[] fine = {".*按钮.*", ".*提交成功.*", "^abc-\\d{2}$", "https?://.*", "订单号[:：]\\s*\\d+"};
        for (String p : fine) {
            assertTrue("业务正则应通过: " + p, BatchExpectation.isSafeRegex(p));
            JsonObject ex = new JsonObject(); ex.addProperty("valueMatches", p);
            BatchExpectation.validate(ex);
        }
        JsonObject biz = new JsonObject(); biz.addProperty("valueMatches", ".*按钮.*"); biz.addProperty("field", "value");
        assertTrue(BatchExpectation.check(biz, ToolResult.success("{\"value\":\"页面已加载，【确定】按钮可用\"}"), null).ok);

        // 匹配输入上限 512：命中点落在前 512 个字符内才算，再靠后按断言不满足报告（旧上限 2000 时会判通过）
        JsonObject needle = new JsonObject(); needle.addProperty("valueMatches", "X"); needle.addProperty("field", "value");
        assertTrue(BatchExpectation.check(needle, ToolResult.success("{\"value\":\"" + rep('a', 511) + "X\"}"), null).ok);
        BatchExpectation.Result far = BatchExpectation.check(needle, ToolResult.success("{\"value\":\"" + rep('a', 512) + "X\"}"), null);
        assertFalse(far.ok);
        assertEquals("ASSERTION_FAILED", far.failureClass);

        // 经 ComputerBatch 预检：整批拒绝、noSideEffect、连前面合法的那一步也不执行
        final int[] executed = {0};
        Tool counting = new Tool() {
            @Override public String name() { return "Window"; }
            @Override public String description() { return "stub"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public ToolResult execute(JsonObject args) { executed[0]++; return ToolResult.success("{\"value\":\"OK\"}"); }
        };
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        tools.put("Window", counting);
        ComputerBatch b = batch(tools);
        b.setExtendedSchemaEnabled(() -> true);
        JsonObject bad = clickStep("click");
        JsonObject badExpect = new JsonObject(); badExpect.addProperty("valueMatches", ".*.*.*.*X");
        bad.add("expect", badExpect);
        ToolResult pre = b.execute(runArgs(clickStep("click"), bad));
        assertFalse(pre.ok);
        JsonObject report = JsonParser.parseString(pre.output).getAsJsonObject();
        assertEquals("REGEX_UNSAFE", report.get("failureClass").getAsString());
        assertTrue(report.get("noSideEffect").getAsBoolean());
        assertEquals("not_executed", report.getAsJsonArray("steps").get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("not_executed", report.getAsJsonArray("steps").get(1).getAsJsonObject().get("status").getAsString());
        assertEquals("量词超限的批次一步都不执行", 0, executed[0]);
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
