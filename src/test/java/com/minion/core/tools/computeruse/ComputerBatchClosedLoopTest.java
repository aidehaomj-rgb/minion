package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** B2.2 ComputerBatch 观察绑定、同 hwnd 过期重观察唯一重绑定、跨窗拒绝与批次取消闸（全部假桥/假点击器/假 settler）。 */
public class ComputerBatchClosedLoopTest {
    private static final long HANDLE_A = 0x1234L;
    private static final Pointer HWND_A = new Pointer(HANDLE_A);
    private static final String ROOT = "C\t1\t0\t42.1\t批次窗口\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE_A;

    private static String editLine(int ref, String rid, String aid, String name, long childHwnd) {
        return "C\t" + ref + "\t1\t" + rid + "\t" + name + "\t50004\tEdit\t" + aid + "\tEdit\t250\t" + (200 + ref * 40)
                + "\t200\t30\tTrue\tFalse\tValue,\t" + childHwnd;
    }

    private static final class FakeBridge implements UiaClient {
        String treeText;
        final Map<Long, String> store;
        final List<UiaBridge.Request> valueWrites = new ArrayList<UiaBridge.Request>();
        FakeBridge(Map<Long, String> store) { this.store = store; }
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            if ("tree".equals(request.op)) return UiaBridge.parse(treeText);
            if ("setValue".equals(request.op)) {
                valueWrites.add(request);
                for (String line : treeText.split("\n")) {
                    if (!line.startsWith("C\t")) continue;
                    String[] f = line.split("\t", -1);
                    if (f.length >= 17 && f[3].equals(request.runtimeId) && !f[3].isEmpty()) {
                        try { store.put(Long.parseLong(f[16]), request.value); } catch (NumberFormatException ignored) { }
                    }
                }
                return UiaBridge.parse("R\tsetValue\nZ\n");
            }
            return UiaBridge.parse("R\t" + request.op + "\nZ\n");
        }
    }

    private final class Fixture {
        final ComputerUseSession session = new ComputerUseSession();
        final FakeBridge bridge;
        final Map<Long, String> winTexts = new LinkedHashMap<Long, String>();
        final WindowTool windowTool;
        final ComputerBatch batch;
        final List<ActionEvent> batchEvents = new ArrayList<ActionEvent>();
        final List<int[]> clicks = new ArrayList<int[]>();
        final long[] liveHwnd = {HANDLE_A};

        Fixture(String treeControls) {
            bridge = new FakeBridge(winTexts);
            bridge.treeText = ROOT + "\n" + treeControls + "\nS\t9\t0\nZ\n";
            session.setForegroundFingerprint(() -> "fg");
            session.setStepSettleSleeper(ms -> { });
            windowTool = new WindowTool(session, bridge, (x, y) -> clicks.add(new int[]{x, y}));
            final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND_A, "批次窗口 - 测试", 4242, 200, 100, 800, 600);
            windowTool.windows = t -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
            windowTool.byHandle = h -> h == HANDLE_A ? target : null;
            windowTool.foreground = () -> target;
            windowTool.menu = h -> new ArrayList<Win32Gui.MenuItem>();
            windowTool.scale = () -> 1.0;
            windowTool.windowClass = h -> "Edit";
            windowTool.belongsToRoot = (c, r) -> true;
            windowTool.isWindow = h -> Pointer.nativeValue(h) == HANDLE_A && liveHwnd[0] == HANDLE_A || Pointer.nativeValue(h) != HANDLE_A;
            windowTool.isHung = h -> false;
            windowTool.isIconic = h -> false;
            windowTool.foregroundFingerprint = () -> "fg";
            windowTool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
            windowTool.windowStyle = h -> 0;
            windowTool.text = new WindowTool.ControlText() {
                @Override public boolean set(Pointer hwnd, String value) { winTexts.put(Pointer.nativeValue(hwnd), value); return true; }
                @Override public String get(Pointer hwnd) { return winTexts.get(Pointer.nativeValue(hwnd)); }
            };
            windowTool.setIntegrityPeer(new DesktopIntegrityClassifier.IntegrityPeer() {
                @Override public DesktopIntegrityClassifier.TokenState targetElevation(int pid) { return DesktopIntegrityClassifier.TokenState.NOT_ELEVATED; }
                @Override public DesktopIntegrityClassifier.TokenState selfElevation() { return DesktopIntegrityClassifier.TokenState.NOT_ELEVATED; }
            });
            Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
            tools.put("Window", windowTool);
            tools.put("Screen", new FakeReadTool());
            batch = new ComputerBatch(tools, session, hwnd -> true, (hwnd, ms) -> true, 50, 50);
            batch.setActionEventListener(batchEvents::add);
        }

        String uiTree() {
            JsonObject t = new JsonObject();
            t.addProperty("action", "ui_tree"); t.addProperty("hwnd", "0x1234");
            ToolResult r = windowTool.execute(t);
            assertTrue(r.output, r.ok);
            return windowTool.tree().observationId;
        }

        ToolResult runBatch(String... stepSpecs) {
            JsonArray steps = new JsonArray();
            for (String spec : stepSpecs) {
                String[] parts = spec.split("\\|", -1);
                JsonObject step = new JsonObject(); step.addProperty("tool", "Window");
                JsonObject a = new JsonObject(); a.addProperty("action", parts[0]); a.addProperty("ref", parts[1]);
                a.addProperty("observationId", parts[2]); a.addProperty("background", true);
                if (parts.length > 3) a.addProperty("value", parts[3]);
                step.add("args", a); steps.add(step);
            }
            JsonObject req = new JsonObject(); req.add("steps", steps);
            return batch.execute(req);
        }
    }

    private static final class FakeReadTool implements Tool {
        @Override public String name() { return "Screen"; }
        @Override public String description() { return "fake"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return true; }
        @Override public ToolResult execute(JsonObject args) { return ToolResult.success("ok"); }
    }

    private static JsonObject obj(ToolResult r) { return JsonParser.parseString(r.output).getAsJsonObject(); }

    @Test public void staleRefAndConsumedObservationRebindOnceByUniqueIdentityOnSameHwnd() {
        Fixture f = new Fixture(editLine(2, "42.5", "note1", "业务备注", 6801L));
        String obs = f.uiTree();
        // 两步引用同一个 @c2 与同一个 observationId：第一步 setValue 后 observation 被消费作废，第二步触发同 hwnd 重观察重绑定
        ToolResult out = f.runBatch("ui_set_value|@c2|" + obs + "|第一版", "ui_set_value|@c2|" + obs + "|第二版");
        assertTrue(out.output, out.ok);
        JsonObject report = obj(out);
        assertEquals("completed", report.get("status").getAsString());
        JsonArray rows = report.getAsJsonArray("steps");
        assertEquals(2, rows.size());
        assertTrue(rows.get(1).getAsJsonObject().get("output").getAsString().contains("reobserved=true"));
        assertEquals("两步各写一次，无重复写", 2, f.bridge.valueWrites.size());
        assertEquals("第二版", f.winTexts.get(6801L));
        assertTrue("没有物理点击回退", f.clicks.isEmpty());
        assertEquals(0, f.session.closedLoopMetrics().coordinateFallbackCount());
    }

    @Test public void ambiguousReobserveRejectsNotSentAndStopsRemainingSteps() {
        // 两个空 runtimeId、空 automationId、同名同类同 class 的候选 → 名称兜底匹配出 2 个 → 歧义拒写
        String ambiguous = editLine(2, "", "", "重复字段", 6801L) + "\n" + editLine(3, "", "", "重复字段", 6802L)
                + "\n" + editLine(4, "42.9", "uniqueOther", "另一字段", 6803L);
        Fixture f = new Fixture(ambiguous);
        String obs = f.uiTree();
        ToolResult out = f.runBatch("ui_set_value|@c4|" + obs + "|first", "ui_set_value|@c2|" + obs + "|ambiguousWrite",
                "ui_set_value|@c4|" + obs + "|third");
        assertFalse(out.ok);
        JsonObject report = obj(out);
        assertEquals("failed", report.get("status").getAsString());
        JsonArray rows = report.getAsJsonArray("steps");
        assertEquals(3, rows.size());
        JsonObject step2 = rows.get(1).getAsJsonObject();
        assertFalse(step2.get("ok").getAsBoolean());
        assertTrue(step2.get("noSideEffect").getAsBoolean());
        assertTrue("步骤结果带候选数与重观察原因：" + step2, step2.get("output").getAsString().contains("候选数=2"));
        assertEquals("not_executed", rows.get(2).getAsJsonObject().get("status").getAsString());
        assertEquals("歧义步骤绝不写值", 1, f.bridge.valueWrites.size());
        assertTrue(f.clicks.isEmpty());
        assertEquals(0, f.session.closedLoopMetrics().coordinateFallbackCount());
    }

    @Test public void batchCrossWindowHwndOrInvalidWindowIsRejectedBeforeToolCall() {
        Fixture f = new Fixture(editLine(2, "42.5", "note1", "业务备注", 6801L));
        String obs = f.uiTree();
        // 步骤显式 hwnd 与批次绑定 hwnd 不一致
        JsonObject step1 = new JsonObject(); step1.addProperty("tool", "Window");
        JsonObject a1 = new JsonObject(); a1.addProperty("action", "ui_set_value"); a1.addProperty("ref", "@c2");
        a1.addProperty("observationId", obs); a1.addProperty("background", true); a1.addProperty("hwnd", "0x9999"); a1.addProperty("value", "bad");
        step1.add("args", a1);
        JsonArray steps = new JsonArray(); steps.add(step1);
        JsonObject req = new JsonObject(); req.add("steps", steps);
        req.addProperty("hwnd", "0x1234");
        ToolResult cross = f.batch.execute(req);
        assertFalse(cross.ok);
        JsonObject row0 = obj(cross).getAsJsonArray("steps").get(0).getAsJsonObject();
        assertTrue(row0.get("noSideEffect").getAsBoolean());
        assertTrue(row0.get("output").getAsString().contains("批次窗口绑定保护"));
        assertEquals("跨窗口步骤没进入 WindowTool 派发", 0, f.bridge.valueWrites.size());

        // 批次绑定 hwnd 有效但执行中目标窗口 IsWindow 失效（重观察阶段拒绝）
        Fixture g = new Fixture(editLine(2, "42.5", "note1", "业务备注", 6801L));
        String obsG = g.uiTree();
        g.liveHwnd[0] = 0L;   // IsWindow=false（预检在重观察入口即拦截）
        // 造出 observationId 与 tree 不一致触发重观察：手动把 windowTool 的 observation 消费掉
        g.session.invalidate();
        ToolResult dead = g.runBatch("ui_set_value|@c2|" + obsG + "|x");
        assertFalse(dead.ok);
        assertEquals(0, g.bridge.valueWrites.size());
        assertEquals(0, g.session.closedLoopMetrics().coordinateFallbackCount());
    }

    @Test public void cancelGateBeforeBatchStopsAllStepsWithZeroBridgeWrites() {
        Fixture f = new Fixture(editLine(2, "42.5", "note1", "业务备注", 6801L));
        String obs = f.uiTree();
        f.session.cancelGate().cancel();
        ToolResult out = f.runBatch("ui_set_value|@c2|" + obs + "|x", "ui_set_value|@c2|" + obs + "|y");
        assertFalse(out.ok);
        JsonObject report = obj(out);
        assertEquals("cancelled", report.get("status").getAsString());
        JsonArray rows = report.getAsJsonArray("steps");
        assertTrue(rows.get(0).getAsJsonObject().get("noSideEffect").getAsBoolean());
        assertEquals("not_executed", rows.get(1).getAsJsonObject().get("status").getAsString());
        assertEquals(0, f.bridge.valueWrites.size());
        assertEquals(0, f.session.closedLoopMetrics().coordinateFallbackCount());
        assertTrue(!f.batchEvents.isEmpty());
        assertEquals(ActionStatus.NOT_SENT, f.batchEvents.get(0).getStatus());
        assertEquals("not_sent", f.batchEvents.get(0).getAttributes().get("readback"));
        f.session.cancelGate().reset();
    }
}
