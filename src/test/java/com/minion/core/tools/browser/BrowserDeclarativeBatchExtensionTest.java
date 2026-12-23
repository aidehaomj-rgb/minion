package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionStatus;
import com.minion.core.agent.ActionLedger;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/** 声明式浏览器批次（BrowserFlow / BrowserFlowRunner / BrowserBatchRunner）P2 扩展离线替身测试：不弹 Chrome、不碰焦点。 */
public class BrowserDeclarativeBatchExtensionTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private interface Responder { ToolResult reply(String action, JsonObject args, int callNo); }

    private static final class FakeActionTool extends BrowserActionTool {
        final List<String> actionsRun = new ArrayList<String>();
        final List<JsonObject> argsSeen = new ArrayList<JsonObject>();
        final Set<String> readOnlyActions = new HashSet<String>();
        Responder responder;

        FakeActionTool(Workspace ws, Config cfg) {
            super((BrowserManager) null, ws, new BrowserTabHandle(),
                    new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)));
            readOnlyActions.add("ax_snapshot");
            readOnlyActions.add("verify_state");
        }

        @Override public boolean isReadOnly(JsonObject args) {
            return args != null && args.has("action") && readOnlyActions.contains(args.get("action").getAsString());
        }

        @Override public ToolResult execute(JsonObject args) {
            String a = args.has("action") ? args.get("action").getAsString() : "";
            actionsRun.add(a); argsSeen.add(args.deepCopy());
            if (responder != null) return responder.reply(a, args, actionsRun.size());
            return ToolResult.success("{\"ok\":true,\"text\":\"默认成功\"}");
        }

        int countOf(String action) {
            int n = 0; for (String a : actionsRun) if (action.equals(a)) n++; return n;
        }
    }

    private FakeActionTool newTool() throws Exception {
        Path root = tmp.getRoot().toPath();
        Path ws = root.resolve("ws-" + System.nanoTime()); Files.createDirectories(ws);
        return new FakeActionTool(new Workspace(ws.toString()), Config.load(root.resolve("cfg-" + System.nanoTime())));
    }

    private static JsonObject parse(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static BrowserFlow flowOf(String jsonSteps) {
        BrowserFlow f = BrowserFlow.of("fext", "扩展流程");
        f.steps = com.google.gson.JsonParser.parseString(jsonSteps).getAsJsonArray();
        return f;
    }

    @Test public void legacyFlowUnchangedAndExtFieldsBlockedWithoutFlagWithZeroCalls() throws Exception {
        FakeActionTool tool = newTool();
        tool.responder = (a, args, n) -> ToolResult.success("{\"pageVersion\":\"v7\",\"text\":\"ok\"}");
        BrowserFlow legacy = flowOf("[{\"name\":\"snap\",\"action\":\"ax_snapshot\"},{\"action\":\"type\",\"value\":\"pv=${snap.pageVersion}\"}]");
        assertEquals(BrowserFlow.problems(legacy).toString(), 0, BrowserFlow.problems(legacy).size());
        JsonObject legacyReport = new BrowserFlowRunner(tool, null, tool.workspaceOf()).run(legacy, null);
        assertEquals("completed", legacyReport.get("status").getAsString());
        assertEquals("pv=v7", tool.argsSeen.get(1).get("value").getAsString());
        assertFalse(legacyReport.getAsJsonArray("steps").get(0).getAsJsonObject().has("actionId"));

        FakeActionTool tool2 = newTool();
        BrowserFlow ext = flowOf("[{\"id\":\"a\",\"action\":\"submit_order\",\"expect\":{\"textContains\":\"好\"}}]");
        assertEquals(BrowserFlow.problems(ext).toString(), 0, BrowserFlow.problems(ext).size());
        JsonObject rep = new BrowserFlowRunner(tool2, null, tool2.workspaceOf()).run(ext, null);
        assertEquals("failed", rep.get("status").getAsString());
        assertEquals("BATCH_EXTENSION_DISABLED", rep.get("failureClass").getAsString());
        assertEquals(0, tool2.actionsRun.size());
    }

    @Test public void stepRefsAndExpectProbeAndOutputsAndP0LedgerWork() throws Exception {
        FakeActionTool tool = newTool();
        tool.responder = (a, args, n) -> {
            if ("ax_snapshot".equals(a)) return ToolResult.success("{\"meta\":{\"orderId\":\"SO-77\"},\"url\":\"http://oa.local/form\",\"text\":\"表单页\"}");
            if ("verify_state".equals(a)) return ToolResult.success("{\"text\":\"最终态\",\"enabled\":true}");
            return ToolResult.success("{\"url\":\"http://oa.local/saved\",\"text\":\"已保存\"}");
        };
        BrowserFlow flow = flowOf("["
                + "{\"id\":\"s0\",\"name\":\"read1\",\"action\":\"ax_snapshot\"},"
                + "{\"id\":\"s1\",\"action\":\"submit_order\",\"text\":\"${step.s0.meta.orderId}\",\"expect\":{\"urlContains\":\"oa.local/saved\",\"textContains\":\"已保存\"}},"
                + "{\"id\":\"s2\",\"action\":\"verify_state\",\"expect\":{\"readbackTool\":\"BrowserAction\",\"readbackArgs\":{\"action\":\"verify_state\"},\"textEquals\":\"最终态\",\"enabled\":true}}"
                + "]");
        assertEquals(BrowserFlow.problems(flow).toString(), 0, BrowserFlow.problems(flow).size());
        flow.outputs.put("fromStepRoot", "${step.s0.meta.orderId}");

        Path dir = tmp.newFolder("bl").toPath();
        String sid = "browser-test-sid";
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(dir, sid), sid, true, null);
        BrowserFlowRunner runner = new BrowserFlowRunner(tool, null, tool.workspaceOf())
                .extendedSchema(() -> true).bindLedger(ledger, sid, 1L);
        JsonObject report = runner.run(flow, null);
        assertEquals(report.toString(), "completed", report.get("status").getAsString());
        assertEquals("SO-77", tool.argsSeen.get(1).get("text").getAsString());
        assertEquals("SO-77", report.getAsJsonObject("outputs").get("fromStepRoot").getAsString());
        JsonArray steps = report.getAsJsonArray("steps");
        assertEquals(3, steps.size());
        for (int i = 0; i < 3; i++) {
            JsonObject r = steps.get(i).getAsJsonObject();
            assertTrue(r.get("actionId").getAsString().length() == 36);
            assertTrue(r.has("sendStatus") && r.has("actionStatus") && r.has("readback"));
            if (i == 1) { // 非幂等写步骤必须进 P0 账本；只读步骤不进非幂等账本
                com.minion.core.action.ActionEvent ev = ledger.latest(sid, r.get("actionId").getAsString());
                assertNotNull(ev);
                assertEquals(r.get("actionStatus").getAsString(), ev.getStatus().getWire());
            }
        }
        assertTrue(tool.actionsRun.contains("verify_state"));
    }

    @Test public void expectFailureStopsWritesAndReceiptAndLedgerCarryActionStatusAndFailureClass() throws Exception {
        FakeActionTool tool = newTool();
        tool.responder = (a, args, n) -> {
            if ("submit_order".equals(a)) return ToolResult.success("{\"url\":\"http://oa.local/form\",\"text\":\"业务拒绝\"}");
            return ToolResult.success("{\"url\":\"http://oa.local/ok\",\"text\":\"ok\"}");
        };
        BrowserFlow flow = flowOf("["
                + "{\"id\":\"a\",\"action\":\"fill_field\",\"expect\":{\"textContains\":\"ok\"}},"
                + "{\"id\":\"b\",\"action\":\"submit_order\",\"expect\":{\"textContains\":\"提交成功\"}},"
                + "{\"id\":\"c\",\"action\":\"fill_field\"}]");
        Path dir = tmp.newFolder("bl2").toPath();
        String sid = "browser-test-fail";
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(dir, sid), sid, true, null);
        JsonObject report = new BrowserFlowRunner(tool, null, tool.workspaceOf())
                .extendedSchema(() -> true).bindLedger(ledger, sid, 1L).run(flow, null);

        assertEquals("failed", report.get("status").getAsString());
        assertEquals("ASSERTION_FAILED", report.get("failureClass").getAsString());
        assertEquals(1, report.getAsJsonArray("notExecuted").size());
        JsonArray steps = report.getAsJsonArray("steps");
        assertEquals(3, steps.size());
        JsonObject failed = steps.get(1).getAsJsonObject();
        assertEquals("ASSERTION_FAILED", failed.get("failureClass").getAsString());
        assertEquals("sent", failed.get("sendStatus").getAsString());   // 动作已发，只是断言失败
        assertEquals("observed", failed.get("actionStatus").getAsString());
        assertEquals(ActionStatus.OBSERVED.getWire(), ledger.latest(sid, failed.get("actionId").getAsString()).getStatus().getWire());

        JsonObject skipped = steps.get(2).getAsJsonObject();
        assertEquals("not_executed", skipped.get("status").getAsString());
        assertEquals("not_sent", skipped.get("sendStatus").getAsString());
        assertEquals("not_sent", ledger.latest(sid, skipped.get("actionId").getAsString()).getStatus().getWire());
        assertEquals("写步骤 c 完全未调用", 1, tool.countOf("fill_field"));
        assertEquals(1, tool.countOf("submit_order"));
        assertEquals("扩展失败路径不额外发起截图调用", 0, tool.countOf("screenshot"));
    }

    @Test public void preflightReferenceAndSchemaErrorsRejectWithZeroToolCalls() throws Exception {
        FakeActionTool tool = newTool();
        BrowserFlowRunner runner = new BrowserFlowRunner(tool, null, tool.workspaceOf()).extendedSchema(() -> true);

        JsonObject r1 = runner.run(flowOf("[{\"id\":\"a\",\"action\":\"fill_field\",\"value\":\"${step.b.v}\"},"
                + "{\"id\":\"b\",\"action\":\"fill_field\"}]"), null);
        assertEquals("REFERENCE_FORWARD_OR_CYCLE", r1.get("failureClass").getAsString());
        assertTrue(r1.get("noSideEffect").getAsBoolean());

        assertEquals("REFERENCE_NOT_FOUND", runner.run(flowOf("[{\"action\":\"fill_field\",\"value\":\"${step.ghost.v}\"}]"), null)
                .get("failureClass").getAsString());
        assertEquals("REFERENCE_INVALID", runner.run(flowOf("[{\"action\":\"fill_field\",\"value\":\"${step.a.x\"}]"), null)
                .get("failureClass").getAsString());
        assertEquals("BATCH_SCHEMA_INVALID", runner.run(flowOf("[{\"id\":\"x\",\"action\":\"fill_field\"},"
                + "{\"id\":\"x\",\"action\":\"fill_field\"}]"), null).get("failureClass").getAsString());
        assertEquals("BATCH_SCHEMA_INVALID", runner.run(flowOf("[{\"action\":\"fill_field\",\"expect\":{\"enabled\":\"true\"}}]"), null)
                .get("failureClass").getAsString());
        assertEquals("BATCH_SCHEMA_INVALID", runner.run(flowOf("[{\"action\":\"fill_field\",\"onError\":\"retry\"}]"), null)
                .get("failureClass").getAsString());
        assertEquals(0, tool.actionsRun.size());

        // 非只读 readbackTool 预检拒绝
        BrowserFlow badProbe = flowOf("[{\"action\":\"fill_field\",\"expect\":{\"readbackTool\":\"BrowserAction\","
                + "\"readbackArgs\":{\"action\":\"submit_order\"},\"textContains\":\"x\"}}]");
        JsonObject pr = runner.run(badProbe, null);
        assertEquals("BATCH_SCHEMA_INVALID", pr.get("failureClass").getAsString());
        assertEquals(0, tool.actionsRun.size());
    }

    @Test public void browserBatchRunnerKeepsStepReceiptsAndNeverRetriesAssertionFailure() throws Exception {
        FakeActionTool tool = newTool();
        tool.responder = (a, args, n) -> ToolResult.success("{\"text\":\"不对\",\"url\":\"http://x\"}");
        BrowserFlow flow = BrowserFlow.of("bext", "批量扩展流程");
        flow.steps = flowOf("[{\"id\":\"a\",\"action\":\"submit_order\",\"expect\":{\"textContains\":\"提交成功\"}}]").steps;
        assertEquals(BrowserFlow.problems(flow).toString(), 0, BrowserFlow.problems(flow).size());

        Path root = tmp.getRoot().toPath();
        Path csv = root.resolve("in.csv");
        Files.write(csv, "列1\n值1\n".getBytes(StandardCharsets.UTF_8));
        BrowserBatchInput input = BrowserBatchInput.read(csv, null, flow, 10);
        BrowserBatchState state = BrowserBatchState.create(root.resolve("batches"), "batch-p2-test", flow,
                BrowserBatchInput.digestOf("d"), input, root.resolve("out.csv").toString());
        Path ledgerDir = root.resolve("ledger");
        String sid = "batch-state-sid";
        ActionLedger ledger = new ActionLedger(ActionLedger.defaultLedgerFile(ledgerDir, sid), sid, true, null);

        // retries=2 也绝不在断言失败后自动重跑（行做过部分写，重做即重复提交）
        BrowserBatchRunner runner = new BrowserBatchRunner(tool, null, tool.workspaceOf(), 60000L, 2)
                .bindLedger(ledger, sid, 1L).extendedSchema(() -> true);
        runner.run(state, flow, input, null, new BrowserBatchRunner.Watch() {
            @Override public boolean cancelled() { return false; }
            @Override public void progressed(BrowserBatchState s) { }
        });

        assertEquals(1, state.rows.get(0).attempts);
        assertEquals(BrowserBatchState.ROW_FAILED, state.rows.get(0).status);
        assertEquals(1, tool.countOf("submit_order"));
        assertNotNull(state.rows.get(0).stepReceipts);
        JsonObject stepReceipt = state.rows.get(0).stepReceipts.get(0).getAsJsonObject();
        assertEquals("ASSERTION_FAILED", stepReceipt.get("failureClass").getAsString());
        assertEquals(36, stepReceipt.get("actionId").getAsString().length());
        // 重新从磁盘加载断点，stepReceipts 仍在
        BrowserBatchState loaded = BrowserBatchState.load(root.resolve("batches"), "batch-p2-test", false);
        assertNotNull(loaded.rows.get(0).stepReceipts);
        assertEquals("ASSERTION_FAILED", loaded.rows.get(0).stepReceipts.get(0).getAsJsonObject().get("failureClass").getAsString());
    }
}
