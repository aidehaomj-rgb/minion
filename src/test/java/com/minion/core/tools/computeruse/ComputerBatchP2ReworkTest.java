package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.sun.jna.Pointer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.Rectangle;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** P2-5 / P2-6 桌面返工：显式 reobserve=false、跨窗绑定口径、CancelGate 接真实 Esc 中断与 P2-6 提示。 */
public class ComputerBatchP2ReworkTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final long HANDLE_A = 0x1234L;
    private static final long HANDLE_B = 0x5678L;
    private static final Pointer HWND_A = new Pointer(HANDLE_A);
    private static final String ROOT = "C\t1\t0\t42.1\t批次窗口\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE_A;

    private static String editLine(int ref, String rid, String aid, String name, long childHwnd) {
        return "C\t" + ref + "\t1\t" + rid + "\t" + name + "\t50004\tEdit\t" + aid + "\tEdit\t250\t" + (200 + ref * 40)
                + "\t200\t30\tTrue\tFalse\tValue,\t" + childHwnd;
    }

    private static final class FakeBridge implements UiaClient {
        String treeText;
        final Map<Long, String> store = new LinkedHashMap<Long, String>();
        final List<UiaBridge.Request> valueWrites = new ArrayList<UiaBridge.Request>();
        FakeBridge(String treeText) { this.treeText = treeText; }
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            if ("tree".equals(request.op)) return UiaBridge.parse(treeText);
            if ("setValue".equals(request.op)) {
                valueWrites.add(request);
                store.put(6801L, request.value);
                return UiaBridge.parse("R\tsetValue\nZ\n");
            }
            return UiaBridge.parse("R\t" + request.op + "\nZ\n");
        }
    }

    private static final class RealWindowFixture {
        final ComputerUseSession session = new ComputerUseSession();
        final FakeBridge bridge;
        final WindowTool windowTool;
        final ComputerBatch batch;

        RealWindowFixture() {
            bridge = new FakeBridge(ROOT + "\n" + editLine(2, "42.5", "note1", "业务备注", 6801L) + "\nS\t9\t0\nZ\n");
            session.setForegroundFingerprint(() -> "fg");
            session.setStepSettleSleeper(ms -> { });
            windowTool = new WindowTool(session, bridge, (x, y) -> { });
            final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND_A, "批次窗口 - 测试", 4242, 200, 100, 800, 600);
            windowTool.windows = t -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
            windowTool.byHandle = h -> h == HANDLE_A ? target : null;
            windowTool.foreground = () -> target;
            windowTool.menu = h -> new ArrayList<Win32Gui.MenuItem>();
            windowTool.scale = () -> 1.0;
            windowTool.windowClass = h -> "Edit";
            windowTool.belongsToRoot = (c, r) -> true;
            windowTool.isWindow = h -> true;
            windowTool.isHung = h -> false;
            windowTool.isIconic = h -> false;
            windowTool.foregroundFingerprint = () -> "fg";
            windowTool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
            windowTool.windowStyle = h -> 0;
            windowTool.text = new WindowTool.ControlText() {
                @Override public boolean set(Pointer hwnd, String value) { bridge.store.put(Pointer.nativeValue(hwnd), value); return true; }
                @Override public String get(Pointer hwnd) { return bridge.store.get(Pointer.nativeValue(hwnd)); }
            };
            windowTool.setIntegrityPeer(new DesktopIntegrityClassifier.IntegrityPeer() {
                @Override public DesktopIntegrityClassifier.TokenState targetElevation(int pid) { return DesktopIntegrityClassifier.TokenState.NOT_ELEVATED; }
                @Override public DesktopIntegrityClassifier.TokenState selfElevation() { return DesktopIntegrityClassifier.TokenState.NOT_ELEVATED; }
            });
            Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
            tools.put("Window", windowTool);
            batch = new ComputerBatch(tools, session, hwnd -> true, (hwnd, ms) -> true, 50, 50);
        }

        String uiTree() {
            JsonObject t = new JsonObject();
            t.addProperty("action", "ui_tree"); t.addProperty("hwnd", "0x1234");
            ToolResult r = windowTool.execute(t);
            assertTrue(r.output, r.ok);
            return windowTool.tree().observationId;
        }

        ToolResult runWithReobserve(com.google.gson.JsonElement reobserveValue) {
            JsonObject step = new JsonObject(); step.addProperty("tool", "Window");
            JsonObject a = new JsonObject(); a.addProperty("action", "ui_set_value"); a.addProperty("ref", "@c2");
            a.addProperty("observationId", uiTree());
            session.invalidate();   // 让观察过期，触发「重观察」或「严格拒写」分叉
            a.addProperty("background", true); a.addProperty("value", "新值");
            if (reobserveValue != null) a.add("reobserve", reobserveValue);
            step.add("args", a);
            JsonObject req = new JsonObject(); req.add("steps", new JsonArray());
            req.getAsJsonArray("steps").add(step);
            return batch.execute(req);
        }
    }

    private static JsonObject obj(ToolResult r) { return JsonParser.parseString(r.output).getAsJsonObject(); }

    @Test public void explicitReobserveFalseIsRespectedAndDefaultStillReobserves() {
        RealWindowFixture explicitFalse = new RealWindowFixture();
        assertFalse(explicitFalse.runWithReobserve(new com.google.gson.JsonPrimitive(false)).ok);
        assertEquals("显式 reobserve=false 过期观察必须严格拒写，不自动换绑写值",
                0, explicitFalse.bridge.valueWrites.size());

        RealWindowFixture stringFalse = new RealWindowFixture();
        assertFalse(stringFalse.runWithReobserve(new com.google.gson.JsonPrimitive("false")).ok);
        assertEquals(0, stringFalse.bridge.valueWrites.size());

        RealWindowFixture arrayValue = new RealWindowFixture();
        assertFalse(arrayValue.runWithReobserve(JsonParser.parseString("[true]")).ok);
        assertEquals("非布尔原语不被覆盖成 true，按 fail-closed 不自动重绑", 0, arrayValue.bridge.valueWrites.size());

        RealWindowFixture byDefault = new RealWindowFixture();
        ToolResult ok = byDefault.runWithReobserve(null);
        assertTrue(ok.output, ok.ok);
        assertTrue(obj(ok).toString().contains("reobserved=true"));
        assertEquals(1, byDefault.bridge.valueWrites.size());
        JsonObject t = new JsonObject(); t.addProperty("action", "ui_tree"); t.addProperty("hwnd", "0x1234");
        String listed = byDefault.windowTool.execute(t).output;
        assertTrue("ui_tree 尾部提示包含 reobserve 说明: " + listed, listed.contains("reobserve=true"));
    }

    @Test public void crossWindowStepsWithoutTopLevelHwndRunAndExplicitTopHwndStillBinds() {
        final boolean[] crossed = {false};
        ComputerUseSession session = new ComputerUseSession();
        session.setForegroundFingerprint(() -> "fg");
        ComputerUseSession.Observation obsA = session.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, HANDLE_A, 111, "窗口A");
        final String obsIdA = obsA.id;
        final List<String> executedObs = new ArrayList<String>();
        Tool fakeWindow = new Tool() {
            @Override public String name() { return "Window"; }
            @Override public String description() { return "fake window"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return false; }
            @Override public ToolResult execute(JsonObject args) {
                executedObs.add(ToolArgumentsHolder.obs(args));
                if (!crossed[0]) {
                    crossed[0] = true;
                    // 模拟跨窗流程：写完 A 后系统产生了窗口 B 的最新观察
                    session.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, HANDLE_B, 222, "窗口B");
                }
                return ToolResult.success("写入成功");
            }
        };
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        tools.put("Window", fakeWindow);
        ComputerBatch batch = new ComputerBatch(tools, session, hwnd -> true, (hwnd, ms) -> true, 50, 50);

        ToolResult free = batch.execute(crossRequest(obsIdA, null));
        assertTrue("未传顶层 hwnd 时跨窗合法写不得被 BATCH_BINDING_REJECTED 误停: " + free.output, free.ok);
        assertEquals(2, executedObs.size());
        assertTrue(free.output.contains("P2-6") || obj(free).has("hint"));

        ComputerUseSession session2 = new ComputerUseSession();
        session2.setForegroundFingerprint(() -> "fg");
        final String obsIdA2 = session2.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, HANDLE_A, 111, "窗口A").id;
        final int[] writes2 = {0};
        Tool fakeWindow2 = new Tool() {
            @Override public String name() { return "Window"; }
            @Override public String description() { return "fake window"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isReadOnly(JsonObject args) { return false; }
            @Override public ToolResult execute(JsonObject args) {
                writes2[0]++;
                if (writes2[0] == 1)
                    session2.observeWindow(new Rectangle(0, 0, 100, 100), 1.0, HANDLE_B, 222, "窗口B");
                return ToolResult.success("写入成功");
            }
        };
        Map<String, Tool> tools2 = new LinkedHashMap<String, Tool>();
        tools2.put("Window", fakeWindow2);
        ComputerBatch batch2 = new ComputerBatch(tools2, session2, hwnd -> true, (hwnd, ms) -> true, 50, 50);
        ToolResult bound = batch2.execute(crossRequest(obsIdA2, "0x" + Long.toHexString(HANDLE_A)));
        assertFalse(bound.ok);
        assertTrue(bound.output, bound.output.contains("BATCH_BINDING_REJECTED"));
        assertEquals("显式顶层 hwnd=A 后写 B 必须拒发，只执行了第 1 步", 1, writes2[0]);
    }

    private static final class ToolArgumentsHolder {
        static String obs(JsonObject args) { return args.get("observationId").getAsString(); }
    }

    private static JsonObject crossRequest(String obsIdA, String topHwnd) {
        JsonObject s1 = new JsonObject(); s1.addProperty("tool", "Window");
        JsonObject a1 = new JsonObject(); a1.addProperty("action", "ui_set_value"); a1.addProperty("ref", "@c1");
        a1.addProperty("observationId", obsIdA); a1.addProperty("background", true); a1.addProperty("value", "A");
        s1.add("args", a1);
        JsonObject s2 = new JsonObject(); s2.addProperty("tool", "Window");
        JsonObject a2 = new JsonObject(); a2.addProperty("action", "ui_set_value"); a2.addProperty("ref", "@c1");
        a2.addProperty("observationId", "$latestObservation"); a2.addProperty("background", true); a2.addProperty("value", "B");
        s2.add("args", a2);
        JsonArray steps = new JsonArray(); steps.add(s1); steps.add(s2);
        JsonObject req = new JsonObject(); req.add("steps", steps);
        if (topHwnd != null) req.addProperty("hwnd", topHwnd);
        return req;
    }

    @Test public void cancelGateTriggeredByRealEscInterruptBlocksWritesUntilNextUserTurn() throws Exception {
        Path root = tmp.newFolder("cancel-ws").toPath();
        Workspace ws = new Workspace(root.toString());
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")), new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        FakeLlmClient fake = new FakeLlmClient();
        RealWindowFixture f = new RealWindowFixture();
        f.session.cancelGate().reset();
        ComputerControl control = new ComputerControl(f.session, gate);
        ToolRegistry registry = new ToolRegistry();
        registry.register(f.windowTool);
        registry.register(control);
        AgentLoop loop = new AgentLoop(fake, registry, new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, ws, Session.create(ws.workDir(), "fake"));
        try {
            assertFalse(f.session.cancelGate().isCancelled());
            loop.interrupt();   // 真实 Esc / 用户停止中断路径 -> ComputerControl.emergencyStop -> stopExecution
            assertTrue("真实 Esc 中断必须立即置位桌面 CancelGate", f.session.cancelGate().isCancelled());

            String obs = f.uiTree();
            JsonObject step = new JsonObject(); step.addProperty("tool", "Window");
            JsonObject a = new JsonObject(); a.addProperty("action", "ui_set_value"); a.addProperty("ref", "@c2");
            a.addProperty("observationId", obs); a.addProperty("background", true); a.addProperty("value", "x");
            step.add("args", a);
            JsonObject req = new JsonObject(); req.add("steps", new JsonArray()); req.getAsJsonArray("steps").add(step);
            ToolResult batchOut = f.batch.execute(req);
            assertFalse(batchOut.ok);
            assertEquals("cancelled", obj(batchOut).get("status").getAsString());
            ToolResult windowOut = f.windowTool.execute(a.deepCopy());
            assertFalse(windowOut.ok);
            assertEquals(0, f.bridge.valueWrites.size());

            // 同回合内再跑新批次不会盲目复位取消闸
            assertEquals("cancelled", obj(f.batch.execute(req)).get("status").getAsString());
            assertTrue(f.session.cancelGate().isCancelled());

            // 用户发起新一轮真实用户回合：明确的新指令恢复语义复位 CancelGate，不把桌面永久禁死
            fake.addTurn("收到新任务，我来处理。");
            loop.runUserTurn("新的任务：先读一下窗口", null);
            assertFalse("新用户回合开始后应复位上一轮 Esc 的 CancelGate", f.session.cancelGate().isCancelled());
        } finally {
            loop.shutdown();
        }
    }
}
