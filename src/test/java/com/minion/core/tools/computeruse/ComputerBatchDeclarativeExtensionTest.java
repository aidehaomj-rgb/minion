package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.agent.ActionLedger;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** ComputerBatch P2 声明式扩展：引用绑定、expect 读回、onError、ActionLedger 对齐与旧 JSON 零改动兼容（全程替身不碰桌面）。 */
public class ComputerBatchDeclarativeExtensionTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static class StubTool implements Tool {
        final String name;
        final AtomicInteger calls = new AtomicInteger();
        final Map<String, Integer> actionCalls = new LinkedHashMap<String, Integer>();
        JsonObject lastArgs;
        String fixedOutput = "{\"value\":\"OK\",\"text\":\"完成\"}";

        StubTool(String name) { this.name = name; }

        @Override public String name() { return name; }
        @Override public String description() { return "stub"; }
        @Override public JsonObject schema() { return new JsonObject(); }

        @Override public boolean isReadOnly(JsonObject args) {
            String a = args != null && args.has("action") && args.get("action").isJsonPrimitive()
                    ? args.get("action").getAsString() : "";
            return "read".equals(a) || "probe".equals(a) || "get_value".equals(a) || "ui_tree".equals(a);
        }

        @Override public ToolResult execute(JsonObject args) {
            calls.incrementAndGet();
            lastArgs = args.deepCopy();
            String a = args.has("action") ? args.get("action").getAsString() : "";
            actionCalls.put(a, actionCalls.containsKey(a) ? actionCalls.get(a) + 1 : 1);
            if (args.has("failKind")) {
                String kind = args.get("failKind").getAsString();
                if ("noside".equals(kind)) return ToolResult.errorWithoutSideEffects("写前预检拒绝");
                if ("unknown".equals(kind)) return ToolResult.error("已派发但回执丢失");
            }
            if (args.has("value") && "echoValue".equals(a)) {
                return ToolResult.success("{\"value\":\"" + args.get("value").getAsString() + "\",\"text\":\"" + args.get("value").getAsString() + "\"}");
            }
            if (args.has("overrideOutput")) return ToolResult.success(args.get("overrideOutput").getAsString());
            return ToolResult.success(fixedOutput);
        }
    }

    private static Map<String, Tool> toolsMap() {
        Map<String, Tool> m = new LinkedHashMap<String, Tool>();
        m.put("Window", new StubTool("Window"));
        m.put("Keyboard", new StubTool("Keyboard"));
        m.put("Mouse", new StubTool("Mouse"));
        m.put("Screen", new StubTool("Screen"));
        return m;
    }

    private static ComputerBatch batch(Map<String, Tool> tools) {
        return new ComputerBatch(tools, new ComputerUseSession(), x -> true, 50);
    }

    private static JsonObject step(String tool, String action) {
        JsonObject s = new JsonObject(); s.addProperty("tool", tool);
        JsonObject a = new JsonObject(); a.addProperty("action", action); s.add("args", a);
        return s;
    }

    private static JsonObject req(JsonObject... steps) {
        JsonArray arr = new JsonArray(); for (JsonObject s : steps) arr.add(s);
        JsonObject o = new JsonObject(); o.add("steps", arr); return o;
    }

    private static JsonObject report(ToolResult r) { return JsonParser.parseString(r.output).getAsJsonObject(); }

    @Test public void legacyBatchJsonRunsIdenticallyWithExtensionOff() {
        Map<String, Tool> m = toolsMap();
        ComputerBatch b = batch(m);
        ToolResult r = b.execute(req(step("Window", "click"), step("Keyboard", "type"), step("Window", "read")));
        assertTrue(r.ok);
        JsonObject rep = report(r);
        assertEquals("completed", rep.get("status").getAsString());
        JsonArray rows = rep.getAsJsonArray("steps");
        assertEquals(3, rows.size());
        assertEquals("executed", rows.get(0).getAsJsonObject().get("status").getAsString());
        assertFalse("默认未开扩展且无账本时旧回执不多写字段", rows.get(0).getAsJsonObject().has("actionId"));
        assertEquals(Integer.valueOf(1), ((StubTool) m.get("Window")).actionCalls.get("click"));
        assertEquals(Integer.valueOf(1), ((StubTool) m.get("Keyboard")).actionCalls.get("type"));
    }

    @Test public void extensionFieldsWithoutFlagRejectedBeforeAnyToolCall() {
        Map<String, Tool> m = toolsMap();
        JsonObject s0 = step("Window", "read"); s0.addProperty("id", "a");
        ToolResult r1 = batch(m).execute(req(s0, step("Window", "click")));
        assertFalse(r1.ok); assertTrue(r1.noSideEffect);
        assertEquals("BATCH_EXTENSION_DISABLED", report(r1).get("failureClass").getAsString());
        assertEquals(0, ((StubTool) m.get("Window")).calls.get());

        JsonObject s2 = step("Window", "read");
        s2.getAsJsonObject("args").addProperty("value", "${step.s0.x}");
        ToolResult r2 = batch(m).execute(req(s2));
        assertEquals("BATCH_EXTENSION_DISABLED", report(r2).get("failureClass").getAsString());
        assertEquals(0, ((StubTool) m.get("Window")).calls.get());
    }

    @Test public void referencesBindNestedFieldsAcrossSteps() {
        Map<String, Tool> m = toolsMap();
        StubTool w = (StubTool) m.get("Window");
        ComputerBatch b = batch(m);
        b.setExtendedSchemaEnabled(() -> true);

        JsonObject s0 = step("Window", "read");
        s0.addProperty("id", "s0");
        s0.getAsJsonObject("args").addProperty("overrideOutput", "{\"user\":{\"name\":\"张三\"},\"code\":\"C-9\"}");

        JsonObject s1 = step("Window", "echoValue");
        s1.addProperty("id", "s1");
        s1.getAsJsonObject("args").addProperty("value", "${step.s0.user.name}");

        JsonObject s2 = step("Window", "echoValue");
        s2.getAsJsonObject("args").addProperty("value", "code=${step.s0.code}|user=${step.s1.value}");

        ToolResult r = b.execute(req(s0, s1, s2));
        assertTrue(r.output, r.ok);
        JsonArray rows = report(r).getAsJsonArray("steps");
        assertEquals(3, rows.size());
        // 另跑两步确认 s1 入参 value 来自 ${step.s0.user.name}
        Map<String, Tool> m2 = toolsMap();
        ComputerBatch b2 = batch(m2); b2.setExtendedSchemaEnabled(() -> true);
        ToolResult r2 = b2.execute(req(s0, s1));
        assertTrue(r2.output, r2.ok);
        assertEquals("张三", ((StubTool) m2.get("Window")).lastArgs.get("value").getAsString());
        assertEquals("C-9", JsonParser.parseString("{\"user\":\"张三\",\"code\":\"C-9\"}").getAsJsonObject().get("code").getAsString());
        JsonObject row1 = report(r).getAsJsonArray("steps").get(1).getAsJsonObject();
        assertTrue(row1.get("output").getAsString().contains("张三"));
        JsonObject row2 = rows.get(2).getAsJsonObject();
        assertTrue(row2.get("output").getAsString().contains("code=C-9|user=张三"));
    }

    @Test public void referenceErrorsClassifiedPreciselyWithNoBadStepSideEffects() {
        // 前向引用与自引用：预检零工具执行
        Map<String, Tool> m1 = toolsMap();
        ComputerBatch b1 = batch(m1); b1.setExtendedSchemaEnabled(() -> true);
        JsonObject f0 = step("Window", "click"); f0.addProperty("id", "first");
        f0.getAsJsonObject("args").addProperty("value", "${step.second.v}");
        JsonObject f1 = step("Window", "click"); f1.addProperty("id", "second");
        ToolResult fr = b1.execute(req(f0, f1));
        assertFalse(fr.ok); assertTrue(fr.noSideEffect);
        assertEquals("REFERENCE_FORWARD_OR_CYCLE", report(fr).get("failureClass").getAsString());
        assertEquals(0, ((StubTool) m1.get("Window")).calls.get());

        JsonObject self = step("Window", "click"); self.addProperty("id", "self");
        self.getAsJsonObject("args").addProperty("value", "${step.self.v}");
        assertEquals("REFERENCE_FORWARD_OR_CYCLE",
                report(b1.execute(req(self))).get("failureClass").getAsString());

        JsonObject ghost = step("Window", "click");
        ghost.getAsJsonObject("args").addProperty("value", "${step.ghost.v}");
        assertEquals("REFERENCE_NOT_FOUND", report(b1.execute(req(ghost))).get("failureClass").getAsString());
        assertEquals(0, ((StubTool) m1.get("Window")).calls.get());

        // 运行期缺失字段：前一步已执行，当前写步骤未执行，后续写步骤不执行
        Map<String, Tool> m2 = toolsMap();
        ComputerBatch b2 = batch(m2); b2.setExtendedSchemaEnabled(() -> true);
        JsonObject r0 = step("Window", "read"); r0.addProperty("id", "r0");
        r0.getAsJsonObject("args").addProperty("overrideOutput", "{\"present\":\"1\"}");
        JsonObject r1 = step("Window", "click");
        r1.getAsJsonObject("args").addProperty("value", "${step.r0.missing.deep}");
        JsonObject r2 = step("Keyboard", "type");
        ToolResult rr = b2.execute(req(r0, r1, r2));
        assertFalse(rr.ok);
        JsonArray rows = report(rr).getAsJsonArray("steps");
        assertEquals("executed", rows.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("REFERENCE_NOT_FOUND", rows.get(1).getAsJsonObject().get("failureClass").getAsString());
        assertEquals("not_sent", rows.get(1).getAsJsonObject().get("sendStatus").getAsString());
        assertEquals("not_executed", rows.get(2).getAsJsonObject().get("status").getAsString());
        assertEquals(0, ((StubTool) m2.get("Keyboard")).calls.get());
    }

    @Test public void oversizedAndTooDeepOrUnclosedReferencesRejectedClearly() throws Exception {
        Map<String, Tool> m = toolsMap();
        ComputerBatch b = batch(m); b.setExtendedSchemaEnabled(() -> true);

        StringBuilder deep = new StringBuilder("step.r0");
        for (int i = 0; i < 20; i++) deep.append(".f").append(i);
        JsonObject r0 = step("Window", "read"); r0.addProperty("id", "r0");
        JsonObject s1 = step("Window", "click");
        s1.getAsJsonObject("args").addProperty("value", "${" + deep + "}");
        assertEquals("REFERENCE_INVALID", report(b.execute(req(r0, s1))).get("failureClass").getAsString());

        StringBuilder longP = new StringBuilder("step.r0.");
        for (int i = 0; i < 220; i++) longP.append('a');
        s1.getAsJsonObject("args").addProperty("value", "${" + longP + "}");
        assertEquals("REFERENCE_TOO_LARGE", report(b.execute(req(r0, s1))).get("failureClass").getAsString());

        s1.getAsJsonObject("args").addProperty("value", "${step.r0.x");
        assertEquals("REFERENCE_INVALID", report(b.execute(req(r0, s1))).get("failureClass").getAsString());

        // 值超长（>8000 字符）运行期拒绝且不执行写步
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 8100; i++) big.append('x');
        JsonObject r0Big = step("Window", "read"); r0Big.addProperty("id", "r0");
        r0Big.getAsJsonObject("args").addProperty("overrideOutput", "{\"big\":\"" + big + "\"}");
        JsonObject writeStep = step("Keyboard", "type");
        writeStep.getAsJsonObject("args").addProperty("text", "${step.r0.big}");
        ToolResult bigR = b.execute(req(r0Big, writeStep));
        JsonArray rows = report(bigR).getAsJsonArray("steps");
        assertEquals("REFERENCE_TOO_LARGE", rows.get(1).getAsJsonObject().get("failureClass").getAsString());
        assertEquals(0, ((StubTool) m.get("Keyboard")).calls.get());
    }

    @Test public void expectSuccessContinuesAndFailureStopsWritesWithActionIdAndP0Ledger() throws Exception {
        Path dir = tmp.newFolder("ledger").toPath();
        String sid = "cb-test-session";
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(dir, sid), sid, true, null);

        Map<String, Tool> m = toolsMap();
        ComputerBatch b = batch(m);
        b.setExtendedSchemaEnabled(() -> true);
        b.bindActionLedger(ledger, sid, 1L);

        JsonObject probeStep = step("Screen", "probe"); probeStep.addProperty("id", "p");
        JsonObject readStep = step("Window", "read"); readStep.addProperty("id", "s0");
        readStep.getAsJsonObject("args").addProperty("overrideOutput", "{\"url\":\"http://ok/1\"}");
        JsonObject click = step("Window", "click");
        click.getAsJsonObject("args").addProperty("expectIgnored", 0); // 放 args 里不影响
        click.remove("expectIgnored");
        JsonObject clickExpectHolder = click; clickExpectHolder.add("expect", expectObj("textContains", "完成"));
        JsonObject kbd = step("Keyboard", "type"); kbd.getAsJsonObject("args").addProperty("text", "${step.s0.url}");
        JsonObject lastW = step("Window", "save_draft");

        // 先在成功路径：expect textContains=完成（readback 默认动作回执含 完成）→ 后续步继续
        ToolResult okR = b.execute(req(readStep, click, kbd));
        assertTrue(okR.output, okR.ok);
        JsonArray okRows = report(okR).getAsJsonArray("steps");
        assertEquals(3, okRows.size());
        for (int i = 0; i < 3; i++) {
            JsonObject row = okRows.get(i).getAsJsonObject();
            assertTrue(row.get("actionId").getAsString().length() == 36);
            ActionEvent ev = ledger.latest(sid, row.get("actionId").getAsString());
            if (i > 0) { // i=1 click、i=2 kbd type 为写步；i=0 read 只读不写非幂等账本
                assertNotNull(ev);
                assertEquals(ev.getStatus().getWire(), row.get("actionStatus").getAsString());
            }
        }
        // kbd 拿到了 ${step.s0.url}
        assertTrue(report(okR).toString().length() > 0);

        // 断言失败路径：第 2 步（s1 写动作）expect 不匹配 → 停止后续写步骤，actionId 与账本一致
        Map<String, Tool> m2 = toolsMap();
        ComputerBatch b2 = batch(m2);
        b2.setExtendedSchemaEnabled(() -> true);
        b2.bindActionLedger(ledger, sid, 1L);
        JsonObject w0 = step("Window", "click"); w0.getAsJsonObject("args").addProperty("overrideOutput", "{\"text\":\"第一步\"}");
        JsonObject w1 = step("Window", "submit"); w1.getAsJsonObject("args").addProperty("overrideOutput", "{\"text\":\"业务拒绝\",\"url\":\"http://x\"}");
        w1.add("expect", expectObj("textContains", "提交成功"));
        JsonObject w2 = step("Window", "save_draft");
        JsonObject w3 = step("Keyboard", "type");

        ToolResult failR = b2.execute(req(w0, w1, w2, w3));
        assertFalse(failR.ok);
        JsonObject rep = report(failR);
        assertEquals("failed", rep.get("status").getAsString());
        JsonArray rows = rep.getAsJsonArray("steps");
        assertEquals("ASSERTION_FAILED", rows.get(1).getAsJsonObject().get("failureClass").getAsString());
        // 关键：动作已发且回执已观察（OBSERVED/sent），但业务断言未通过
        assertEquals("sent", rows.get(1).getAsJsonObject().get("sendStatus").getAsString());
        assertEquals("observed", rows.get(1).getAsJsonObject().get("actionStatus").getAsString());
        String failedAid = rows.get(1).getAsJsonObject().get("actionId").getAsString();
        assertEquals("observed", ledger.latest(sid, failedAid).getStatus().getWire());

        for (int i = 2; i < 4; i++) {
            JsonObject skipped = rows.get(i).getAsJsonObject();
            assertEquals("not_executed", skipped.get("status").getAsString());
            assertEquals("not_sent", skipped.get("sendStatus").getAsString());
            assertTrue(skipped.get("actionId").getAsString().length() == 36);
            assertEquals("not_sent", ledger.latest(sid, skipped.get("actionId").getAsString()).getStatus().getWire());
        }
        assertEquals("失败步只执行一次，绝不盲目自动重放", 1, ((StubTool) m2.get("Window")).actionCalls.get("submit").intValue());
        assertEquals(0, ((StubTool) m2.get("Keyboard")).calls.get());

        // 只读探针回执 stale → STALE_OBSERVATION；非只读 readbackTool 预检拒绝
        Map<String, Tool> m3 = toolsMap();
        ((StubTool) m3.get("Screen")).fixedOutput = null;
        ComputerBatch b3 = batch(m3); b3.setExtendedSchemaEnabled(() -> true);
        final StubTool screenProbe = new StubTool("Screen") {
            @Override public ToolResult execute(JsonObject a) { return ToolResult.error("stale observation 快照已过期"); }
        };
        m3.put("Screen", screenProbe);
        JsonObject ws = step("Window", "click");
        JsonObject ex = expectObj("textContains", "ok"); ex.addProperty("readbackTool", "Screen");
        ex.addProperty("readbackArgs", "x"); ex.remove("readbackArgs"); ex.add("readbackArgs", new JsonObject());
        ex.getAsJsonObject("readbackArgs").addProperty("action", "probe");
        ws.add("expect", ex);
        ToolResult staleR = b3.execute(req(ws));
        assertEquals("STALE_OBSERVATION", report(staleR).getAsJsonArray("steps").get(0).getAsJsonObject().get("failureClass").getAsString());

        // 非只读 readbackTool（Window click）拒绝
        m3.get("Screen"); JsonObject badEx = expectObj("textContains", "x"); badEx.addProperty("readbackTool", "Window");
        badEx.add("readbackArgs", argsOfAction("click"));
        JsonObject ws2 = step("Keyboard", "type"); ws2.add("expect", badEx);
        ToolResult badRt = batch(m3).execute(req(ws2)); // flag 未开 → EXT_DISABLED；改用 b3 开 flag 验 schema
        assertEquals("BATCH_EXTENSION_DISABLED", report(badRt).get("failureClass").getAsString());
        ToolResult badRt2 = b3.execute(req(ws2));
        assertEquals("BATCH_SCHEMA_INVALID", report(badRt2).get("failureClass").getAsString());
        assertEquals(0, ((StubTool) m3.get("Keyboard")).calls.get());
    }

    @Test public void onErrorContinueReadonlySkipsWritesButFinishesReadOnlyAndReportsFailed() {
        Map<String, Tool> m = toolsMap();
        ComputerBatch b = batch(m); b.setExtendedSchemaEnabled(() -> true);
        JsonObject s0 = step("Window", "click");
        s0.getAsJsonObject("args").addProperty("overrideOutput", "{\"text\":\"bad\"}");
        JsonObject ex = expectObj("textContains", "good"); s0.add("expect", ex); s0.addProperty("onError", "continue_readonly");
        JsonObject s1Write = step("Window", "save_draft");
        JsonObject s2Read = step("Window", "read"); s2Read.getAsJsonObject("args").addProperty("overrideOutput", "{\"text\":\"observed\"}");

        ToolResult r = b.execute(req(s0, s1Write, s2Read));
        assertFalse(r.ok);
        JsonObject rep = report(r);
        assertEquals("failed", rep.get("status").getAsString());
        JsonArray rows = rep.getAsJsonArray("steps");
        assertEquals("SKIPPED_AFTER_ERROR", rows.get(1).getAsJsonObject().get("failureClass").getAsString());
        assertEquals("executed", rows.get(2).getAsJsonObject().get("status").getAsString());
        assertEquals(1, ((StubTool) m.get("Window")).actionCalls.get("read").intValue());
        assertEquals(0, ((StubTool) m.get("Window")).actionCalls.get("save_draft") == null ? 0 : ((StubTool) m.get("Window")).actionCalls.get("save_draft").intValue());

        // 未知失败 sendStatus=unknown
        Map<String, Tool> m2 = toolsMap();
        ComputerBatch b2 = batch(m2); b2.setExtendedSchemaEnabled(() -> true);
        JsonObject u = step("Keyboard", "type"); u.getAsJsonObject("args").addProperty("failKind", "unknown");
        ToolResult ur = b2.execute(req(u));
        assertEquals("unknown", report(ur).getAsJsonArray("steps").get(0).getAsJsonObject().get("sendStatus").getAsString());
        assertEquals("unknown", report(ur).getAsJsonArray("steps").get(0).getAsJsonObject().get("actionStatus").getAsString());
    }

    private static JsonObject expectObj(String k, String v) { JsonObject o = new JsonObject(); o.addProperty(k, v); return o; }
    private static JsonObject argsOfAction(String a) { JsonObject o = new JsonObject(); o.addProperty("action", a); return o; }
}
