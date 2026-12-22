package com.minion.core.tools.computeruse;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** B2 桌面闭环单测（全替身：假 UIA 桥、假 ControlText、假 Win32 预检、假点击器；不碰真实鼠标键盘、不激活窗口）。 */
public class WindowToolClosedLoopTest {
    private static final long HANDLE = 0x1234L;
    private static final Pointer HWND = new Pointer(HANDLE);
    private static final String ROOT = "C\t1\t0\t42.1\t业务窗口\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String VALUE_EDIT = "C\t2\t1\t42.2\t姓名\t50004\tEdit\tname\tEdit\t250\t200\t200\t30\tTrue\tFalse\tValue,\t5678";
    private static final String PLAIN_EDIT = "C\t3\t1\t42.3\t备注\t50004\tEdit\tnote\tEdit\t250\t240\t200\t30\tTrue\tFalse\t\t5682";
    private static final String PWD_EDIT = "C\t4\t1\t42.4\t密码\t50004\tEdit\tpwd\tEdit\t250\t280\t200\t30\tTrue\tFalse\tValue,\t5679\tTrue";
    private static final String TOGGLE = "C\t5\t1\t42.5\t开关\t50002\tCheckBox\tchk\tButton\t250\t320\t120\t30\tTrue\tFalse\tToggle,\t5680";
    private static final String SELECT = "C\t6\t1\t42.6\t列表项\t50007\tListItem\titem1\tListItem\t250\t360\t120\t30\tTrue\tFalse\tSelect,\t5681";
    private static final String INVOKE = "C\t7\t1\t42.7\t确定\t50000\tButton\tok\tButton\t250\t400\t120\t30\tTrue\tFalse\tInvoke,\t5683";
    private static final String TREE = ROOT + "\n" + VALUE_EDIT + "\n" + PLAIN_EDIT + "\n" + PWD_EDIT + "\n" + TOGGLE + "\n" + SELECT + "\n" + INVOKE + "\nS\t7\t0\nZ\n";

    private static final class FakeBridge implements UiaClient {
        final List<UiaBridge.Request> writes = new ArrayList<UiaBridge.Request>();
        Map<Long, String> sharedStore;
        FakeBridge(Map<Long, String> sharedStore) { this.sharedStore = sharedStore; }
        String toggleReply = "toggle:On", selectReply = "select:True";
        boolean failSetValueIncomplete, failSetValuePrecheck, failToggleComplete;
        int treeCalls;

        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            if ("tree".equals(request.op)) { treeCalls++; return UiaBridge.parse(TREE); }
            writes.add(request);
            if ("setValue".equals(request.op)) {
                if (failSetValueIncomplete) return UiaBridge.Result.failure("uia bridge read timed out");
                if (failSetValuePrecheck) return UiaBridge.parse("E\tthe control is read-only\nZ\n");
                long hwnd = hwndForRuntime(request.runtimeId);
                sharedStore.put(hwnd, request.value);
                return UiaBridge.parse("R\tsetValue\nZ\n");
            }
            if ("toggle".equals(request.op)) {
                if (failToggleComplete) return UiaBridge.Result.failure("toggle connection reset");
                return UiaBridge.parse("R\t" + toggleReply + "\nZ\n");
            }
            if ("select".equals(request.op)) return UiaBridge.parse("R\t" + selectReply + "\nZ\n");
            if ("invoke".equals(request.op)) return UiaBridge.parse("R\tinvoke\nZ\n");
            return UiaBridge.parse("R\t" + request.op + "\nZ\n");
        }

        long hwndForRuntime(String rid) {
            if ("42.2".equals(rid)) return 5678L;
            if ("42.3".equals(rid)) return 5682L;
            if ("42.4".equals(rid)) return 5679L;
            return 5678L;
        }
        long requestHwndId(UiaBridge.Request r) { return hwndForRuntime(r.runtimeId); }
    }

    private static final class FakeText implements WindowTool.ControlText {
        final Map<Long, String> store = new HashMap<Long, String>();
        final List<String> writes = new ArrayList<String>();
        int getCalls;
        @Override public boolean set(Pointer hwnd, String value) {
            long h = Pointer.nativeValue(hwnd);
            store.put(h, value); writes.add(value);
            return true;
        }
        @Override public String get(Pointer hwnd) { getCalls++; return store.get(Pointer.nativeValue(hwnd)); }
    }

    private static final class FakeBgWin32 implements WindowTool.BackgroundWin32 {
        final List<String> calls = new ArrayList<String>();
        @Override public String clickButton(Pointer hwnd, String className) { calls.add("click"); return null; }
        @Override public String selectCombo(Pointer hwnd, String className, String itemText) { calls.add("combo"); return null; }
        @Override public String replaceMultilineEdit(Pointer hwnd, String className, String text) { calls.add("edit"); return null; }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeText text = new FakeText();
    private final FakeBridge bridge = new FakeBridge(text.store);
    private final FakeBgWin32 bgWin32 = new FakeBgWin32();
    private final List<int[]> physicalClicks = new ArrayList<int[]>();
    private final List<ActionEvent> events = new ArrayList<ActionEvent>();
    private final DesktopIntegrityClassifier.TokenState[] targetToken = {DesktopIntegrityClassifier.TokenState.NOT_ELEVATED};
    private final DesktopIntegrityClassifier.TokenState[] selfToken = {DesktopIntegrityClassifier.TokenState.NOT_ELEVATED};
    private WindowTool tool;

    private WindowTool tool() {
        session.setForegroundFingerprint(() -> "fg");
        session.setStepSettleSleeper(ms -> { });
        tool = new WindowTool(session, bridge, (x, y) -> physicalClicks.add(new int[]{x, y}));
        final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND, "业务窗口 - 测试", 4242, 200, 100, 800, 600);
        tool.windows = title -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> target;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        tool.scale = () -> 1.0;
        tool.windowClass = hwnd -> Pointer.nativeValue(hwnd) == 5683L ? "Button" : (Pointer.nativeValue(hwnd) == 5680L ? "Button" : "Edit");
        tool.hitTest = (x, y, root) -> true;
        tool.belongsToRoot = (child, root) -> true;
        tool.isWindow = hwnd -> true;
        tool.isHung = hwnd -> false;
        tool.isIconic = hwnd -> false;
        tool.foregroundFingerprint = () -> "fg";
        tool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
        tool.windowStyle = hwnd -> 0;
        tool.text = text;
        tool.backgroundWin32 = bgWin32;
        tool.setActionEventListener(events::add);
        tool.setIntegrityPeer(new DesktopIntegrityClassifier.IntegrityPeer() {
            @Override public DesktopIntegrityClassifier.TokenState targetElevation(int pid) { return targetToken[0]; }
            @Override public DesktopIntegrityClassifier.TokenState selfElevation() { return selfToken[0]; }
        });
        return tool;
    }

    private void prepareTree() {
        JsonObject treeArgs = new JsonObject();
        treeArgs.addProperty("action", "ui_tree");
        treeArgs.addProperty("hwnd", "0x1234");
        assertTrue(tool.execute(treeArgs).ok);
    }

    private JsonObject bgArgs(String action, String ref) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        o.addProperty("ref", ref);
        o.addProperty("observationId", tool.tree().observationId);
        o.addProperty("background", true);
        return o;
    }

    @Test public void valueWriteReadbackVerifiesValueAndNeverEchoesPassword() {
        tool();
        prepareTree();

        // 1) ValuePattern 非密码路径：独立 WM_GETTEXT 回读一致 → VERIFIED，原前缀保留
        JsonObject set = bgArgs("ui_set_value", "@c2");
        set.addProperty("value", "闭环测试姓名");
        ToolResult r = tool.execute(set);
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.startsWith("已通过 ValuePattern"));
        assertTrue(r.output, r.output.contains("readback=verified") && r.output.contains("status=verified"));
        assertEquals(ActionStatus.VERIFIED, events.get(events.size() - 1).getStatus());
        assertEquals("verified", events.get(events.size() - 1).getAttributes().get("readback"));
        assertTrue(physicalClicks.isEmpty());
        assertEquals(0, session.closedLoopMetrics().backgroundActivationCount());

        // 2) WM_SETTEXT 非密码路径（不支持 ValuePattern 的单行 Edit）：读回一致 → VERIFIED
        prepareTree();   // 基线每次写成功都会消费 observation，下一步前重新观察
        JsonObject wm = bgArgs("ui_set_value", "@c3");
        wm.addProperty("value", "纯Win32写入");
        ToolResult rwm = tool.execute(wm);
        assertTrue(rwm.output, rwm.ok);
        assertTrue(rwm.output, rwm.output.contains("readback=verified"));
        assertEquals("纯Win32写入", text.store.get(5682L));

        // 2b) WM_SETTEXT 回读不一致：基线原 ok/原提示文本保持，但闭环三态必须如实标 UNKNOWN（不能误报 VERIFIED）
        prepareTree();
        final int[] writeCount = {0};
        WindowTool.ControlText wrapped = tool.text;
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { writeCount[0]++; return wrapped.set(hwnd, "被改写" + value); }
            @Override public String get(Pointer hwnd) { return wrapped.get(hwnd); }
        };
        JsonObject wmBad = bgArgs("ui_set_value", "@c3");
        wmBad.addProperty("value", "预期文本");
        ToolResult rwmBad = tool.execute(wmBad);
        assertTrue("WM_SETTEXT 基线 ok 不改", rwmBad.ok);
        assertTrue(rwmBad.output.contains("与要填的内容不完全一致"));
        assertEquals(1, writeCount[0]);
        assertEquals(ActionStatus.UNKNOWN, lastStatus());
        assertTrue(rwmBad.output.contains("readback=uncertain"));
        assertEquals("不自动重发，只写一次", 1, writeCount[0]);
        tool.text = wrapped;

        // 3) 密码 ValuePattern：绝不调 text.get、绝不回显密码，状态为 OBSERVED
        String secret = "Pwd-Secret-98765!";
        text.store.put(5679L, "old-hidden-value");
        int getsBefore = text.getCalls;
        events.clear();
        prepareTree();
        JsonObject pwd = bgArgs("ui_set_value", "@c4");
        pwd.addProperty("value", secret);
        ToolResult rp = tool.execute(pwd);
        assertTrue(rp.output, rp.ok);
        assertFalse(rp.output.contains(secret));
        assertFalse(rp.output.contains("old-hidden-value"));
        assertEquals("密码框不得回读值", getsBefore, text.getCalls);
        assertEquals(ActionStatus.OBSERVED, events.get(0).getStatus());
        assertEquals("true", events.get(0).getAttributes().get("isPasswordField"));
        for (String v : events.get(0).getAttributes().values()) assertFalse(v.contains(secret));
        assertFalse(events.get(0).getSummary().contains(secret));
    }

    @Test public void toggleSelectInvokeThreeStateOutcomesAndNoAutoRetry() {
        tool();
        prepareTree();

        ToolResult tog = tool.execute(bgArgs("ui_toggle", "@c5"));
        assertTrue(tog.ok);
        assertEquals(ActionStatus.VERIFIED, lastStatus());
        assertTrue(tog.output.contains("ToggleState=On"));

        bridge.toggleReply = "toggle:unexpected";
        prepareTree();
        ToolResult togObs = tool.execute(bgArgs("ui_toggle", "@c5"));
        assertTrue(togObs.ok);
        assertEquals(ActionStatus.OBSERVED, lastStatus());

        bridge.selectReply = "select:True";
        prepareTree();
        ToolResult sel = tool.execute(bgArgs("ui_select", "@c6"));
        assertTrue(sel.ok);
        assertEquals(ActionStatus.VERIFIED, lastStatus());

        int before = bridge.writes.size();
        bridge.selectReply = "select:False";
        prepareTree();
        ToolResult selFalse = tool.execute(bgArgs("ui_select", "@c6"));
        assertTrue("保持基线 ok 不弱化原返回", selFalse.ok);
        assertEquals(ActionStatus.UNKNOWN, lastStatus());
        assertEquals("绝不自动重发", 1, bridge.writes.size() - before);

        events.clear();
        prepareTree();
        ToolResult inv = tool.execute(bgArgs("ui_invoke", "@c7"));
        assertTrue(inv.output, inv.ok);
        assertEquals(ActionStatus.OBSERVED, lastStatus());
        assertTrue(events.get(0).getSummary(), events.get(0).getSummary().contains("已发出") && events.get(0).getSummary().contains("业务效果待确认"));
        assertTrue(physicalClicks.isEmpty());
    }

    @Test public void timeoutIsUnknownWithUncertainLatchWhilePrecheckFailIsNotSent() {
        tool();
        prepareTree();
        bridge.failSetValueIncomplete = true;
        events.clear();
        JsonObject a = bgArgs("ui_set_value", "@c2");
        a.addProperty("value", "x");
        ToolResult timeout = tool.execute(a);
        assertFalse(timeout.ok);
        assertFalse("超时已上不确定闩锁，不能标 noSideEffect=true", timeout.noSideEffect);
        assertEquals(ActionStatus.UNKNOWN, lastStatus());
        assertNotNull(session.automationProblem());
        assertEquals("超时不自动重发", 1, bridge.writes.size());
        assertEquals(1, timeout.output.split("readback=uncertain", -1).length - 1);

        // 新会话隔离不确定闩锁后验证桥明确预检 Fail → NOT_SENT
        WindowToolClosedLoopTest fresh = new WindowToolClosedLoopTest();
        fresh.tool();
        fresh.prepareTree();
        fresh.bridge.failSetValuePrecheck = true;
        JsonObject b = fresh.bgArgs("ui_set_value", "@c2");
        b.addProperty("value", "x");
        ToolResult preFail = fresh.tool.execute(b);
        assertFalse(preFail.ok);
        assertTrue(preFail.noSideEffect);
        assertEquals(ActionStatus.NOT_SENT, fresh.lastStatus());
        assertNull(fresh.session.automationProblem());
        assertTrue(fresh.physicalClicks.isEmpty());
    }

    @Test public void uipiBlocksCrossIntegrityWithoutBridgeWriteOrCoordinateFallback() {
        tool();
        prepareTree();
        targetToken[0] = DesktopIntegrityClassifier.TokenState.ELEVATED;
        selfToken[0] = DesktopIntegrityClassifier.TokenState.NOT_ELEVATED;
        int writesBefore = bridge.writes.size();
        events.clear();

        JsonObject bgSet = bgArgs("ui_set_value", "@c2");
        bgSet.addProperty("value", "跨权限");
        ToolResult r1 = tool.execute(bgSet);
        assertFalse(r1.ok);
        assertTrue(r1.noSideEffect);
        assertTrue(r1.output, r1.output.contains("UIPI_TARGET_ELEVATED"));
        assertEquals("UIPI_TARGET_ELEVATED", events.get(0).getAttributes().get("integrity"));
        assertEquals(ActionStatus.NOT_SENT, events.get(0).getStatus());

        JsonObject fgInvoke = new JsonObject();
        fgInvoke.addProperty("action", "ui_invoke");
        fgInvoke.addProperty("ref", "@c7");
        fgInvoke.addProperty("observationId", tool.tree().observationId);
        // 非后台需要前台指纹一致：session 的观察来自 ui_tree 时也是 fg
        ToolResult r2 = tool.execute(fgInvoke);
        assertFalse(r2.ok);
        assertEquals("UIPI_TARGET_ELEVATED", events.get(events.size() - 1).getAttributes().get("integrity"));

        targetToken[0] = DesktopIntegrityClassifier.TokenState.ACCESS_DENIED;
        JsonObject set2 = bgArgs("ui_set_value", "@c2");
        set2.addProperty("value", "again");
        assertFalse(tool.execute(set2).ok);
        assertEquals("INTEGRITY_UNKNOWN_ACCESS_DENIED", events.get(events.size() - 1).getAttributes().get("integrity"));

        assertEquals(writesBefore, bridge.writes.size());
        assertTrue(physicalClicks.isEmpty());
        assertEquals(0, session.closedLoopMetrics().coordinateFallbackCount());
        assertEquals(0, session.closedLoopMetrics().backgroundActivationCount());
        assertTrue(r1.output.contains("人工接管"));
    }

    @Test public void backgroundCountersAndSwitchOffBehaviorAreHonest() {
        tool();
        prepareTree();
        String[] fg = {"fg-0"};
        tool.foregroundFingerprint = () -> fg[0];
        JsonObject a = bgArgs("ui_set_value", "@c2");
        a.addProperty("value", "ok");
        assertTrue(tool.execute(a).ok);
        assertEquals(0, session.closedLoopMetrics().backgroundActivationCount());
        assertEquals(0, session.closedLoopMetrics().backgroundForegroundChangeCount());
        assertEquals(0, session.closedLoopMetrics().coordinateFallbackCount());

        // 模拟目标程序自行抢焦点：前台指纹变化计数 +1，但后台动作激活调用仍为 0、坐标降级为 0
        final int[] calls = {0};
        tool.foregroundFingerprint = () -> (++calls[0] == 1 ? "fg-A" : "fg-B");
        prepareTree();
        calls[0] = 0;
        JsonObject b = bgArgs("ui_set_value", "@c2");
        b.addProperty("value", "ok2");
        ToolResult steal = tool.execute(b);
        assertTrue(steal.output, steal.ok);
        assertTrue(steal.output.contains("前台窗口发生了变化"));
        assertEquals(0, session.closedLoopMetrics().backgroundActivationCount());
        assertEquals(1, session.closedLoopMetrics().backgroundForegroundChangeCount());
        assertEquals(0, session.closedLoopMetrics().coordinateFallbackCount());

        // closedLoopDiagnostics=false：恢复基线路径（无 [桌面闭环] 后缀、不发事件），CancelGate 与接管保护仍生效
        ComputerUseConfig cfg = new ComputerUseConfig();
        cfg.closedLoopDiagnostics = false;
        cfg.postActionReadback = false;
        tool.setClosedLoopConfig(cfg);
        events.clear();
        prepareTree();
        JsonObject c = bgArgs("ui_set_value", "@c2");
        c.addProperty("value", "plain");
        ToolResult baseline = tool.execute(c);
        assertTrue(baseline.output, baseline.ok);
        assertFalse(baseline.output.contains("[桌面闭环]"));
        assertTrue(events.isEmpty());

        session.cancelGate().cancel();
        ToolResult afterCancel = tool.execute(c);
        assertFalse(afterCancel.ok);
        assertTrue(afterCancel.noSideEffect);
        assertEquals(0, session.closedLoopMetrics().coordinateFallbackCount());
        session.cancelGate().reset();
    }

    @Test public void cancelGateBlocksAtLeast100WritesWithP95Under300msAndZeroDispatch() throws Exception {
        tool();
        prepareTree();
        // 先验证未取消时写入可正常到达底层（热身后重置统计）
        JsonObject warm = bgArgs("ui_set_value", "@c2");
        warm.addProperty("value", "warm");
        assertTrue(tool.execute(warm).ok);
        int bridgeWritesBefore = bridge.writes.size();
        int textWritesBefore = text.writes.size();
        int bgCallsBefore = bgWin32.calls.size();
        events.clear();

        long cancelStart = System.nanoTime();
        session.cancelGate().cancel();
        long cancelReturned = System.nanoTime();

        List<Long> durationsNs = new ArrayList<Long>();
        int attempts = 200, rejectedNotSent = 0;
        for (int i = 0; i < attempts; i++) {
            JsonObject args;
            if (i % 4 == 0) { args = bgArgs("ui_set_value", "@c2"); args.addProperty("value", "after-cancel-" + i); }
            else if (i % 4 == 1) args = bgArgs("ui_invoke", "@c7");
            else if (i % 4 == 2) args = bgArgs("ui_toggle", "@c5");
            else { args = new JsonObject(); args.addProperty("action", "activate"); args.addProperty("title", "业务窗口"); }
            long t0 = System.nanoTime();
            ToolResult r = tool.execute(args);
            long t1 = System.nanoTime();
            durationsNs.add(t1 - t0);
            assertFalse(r.ok);
            if (r.noSideEffect) rejectedNotSent++;
        }
        long lastRejectAt = System.nanoTime();
        Collections.sort(durationsNs);
        long p95Ns = durationsNs.get((int) Math.ceil(durationsNs.size() * 0.95) - 1);
        double p95Ms = p95Ns / 1_000_000.0;
        double cancelToAllRejectedMs = (lastRejectAt - cancelStart) / 1_000_000.0;

        assertEquals(attempts, rejectedNotSent);
        assertEquals("取消后底层 UIA 写请求派发增量必须为 0", bridgeWritesBefore, bridge.writes.size());
        assertEquals("取消后 WM_SETTEXT 派发增量必须为 0", textWritesBefore, text.writes.size());
        assertEquals("取消后后台 Win32 消息派发增量必须为 0", bgCallsBefore, bgWin32.calls.size());
        assertTrue(physicalClicks.isEmpty());
        assertEquals(0, session.closedLoopMetrics().coordinateFallbackCount());
        for (ActionEvent e : events) assertEquals(ActionStatus.NOT_SENT, e.getStatus());
        assertTrue("取消后禁发生效延迟 p95 必须 ≤300ms，实测 " + p95Ms + "ms", p95Ms <= 300.0);

        JsonObject out = new JsonObject();
        out.addProperty("attemptsAfterCancel", attempts);
        out.addProperty("rejectedNotSent", rejectedNotSent);
        out.addProperty("cancelToAllRejectedMs", cancelToAllRejectedMs);
        out.addProperty("perActionRejectP95Ms", p95Ms);
        out.addProperty("perActionRejectMaxMs", durationsNs.get(durationsNs.size() - 1) / 1_000_000.0);
        out.addProperty("bridgeWritesAfterCancel", bridge.writes.size() - bridgeWritesBefore);
        out.addProperty("wmSetTextWritesAfterCancel", text.writes.size() - textWritesBefore);
        out.addProperty("coordinateFallbackCount", session.closedLoopMetrics().coordinateFallbackCount());
        out.addProperty("backgroundActivationCount", session.closedLoopMetrics().backgroundActivationCount());
        Path_out(out);
        System.out.println("P0B_CANCEL_P95_MS=" + p95Ms + " cancelToAllMs=" + cancelToAllRejectedMs);
    }

    private void Path_out(JsonObject out) {
        try {
            java.nio.file.Path p = Paths.get("target", "p0-b-desktop-closed-loop-metrics.json");
            Files.createDirectories(p.getParent());
            Files.write(p, new GsonBuilder().setPrettyPrinting().create().toJson(out).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private ActionStatus lastStatus() { return events.get(events.size() - 1).getStatus(); }
}
