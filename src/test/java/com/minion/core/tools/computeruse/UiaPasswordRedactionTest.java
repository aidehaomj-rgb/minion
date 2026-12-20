package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** M3：UIA IsPassword / Win32 ES_PASSWORD 密码控件脱敏；树标记 [password]，任何回读 / 审计 / hostFacts / 批次输出都不泄露值。 */
public class UiaPasswordRedactionTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final long HANDLE = 0x1234L;
    private static final Pointer HWND = new Pointer(HANDLE);
    private static final String ROOT = "C\t1\t0\t42.1\t登录\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String PASSWORD = "C\t2\t1\t42.2\t密码\t50004\tEdit\tpwd\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678\tTrue";
    private static final String PLAIN_EDIT = "C\t3\t1\t42.3\t备注\t50004\tEdit\tnote\tEdit\t250\t320\t400\t100\tTrue\tFalse\t\t5679";
    private static final String TREE = ROOT + "\n" + PASSWORD + "\n" + PLAIN_EDIT + "\nS\t3\t0\nZ\n";
    private static final String SECRET = "SuperSecret!123";

    private static final class FakeBridge implements UiaClient {
        String tree = TREE;
        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            if ("tree".equals(request.op)) return UiaBridge.parse(tree);
            return UiaBridge.parse("R\t" + request.op + ":done\nZ\n");
        }
    }

    private static final class FakeText implements WindowTool.ControlText {
        final List<String> writes = new ArrayList<String>();
        int getCalls;
        String stored = SECRET;
        @Override public boolean set(Pointer hwnd, String value) { writes.add(value); stored = value; return true; }
        @Override public String get(Pointer hwnd) { getCalls++; return stored; }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeBridge bridge = new FakeBridge();
    private final FakeText text = new FakeText();
    private final List<int[]> clicks = new ArrayList<int[]>();
    private final int[] style = {0};
    private final boolean[] hovered = {false};
    private WindowTool tool;

    private WindowTool tool() {
        session.setForegroundFingerprint(() -> "fg");
        tool = new WindowTool(session, bridge, (x, y) -> clicks.add(new int[] {x, y}));
        final Win32Gui.WindowInfo target = new Win32Gui.WindowInfo(HWND, "登录 - 业务系统", 4242, 200, 100, 800, 600);
        tool.windows = title -> new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target));
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> target;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>();
        tool.scale = () -> 1.0;
        tool.windowClass = hwnd -> Pointer.nativeValue(hwnd) == 5678L || Pointer.nativeValue(hwnd) == 5679L ? "Edit" : "Button";
        tool.hitTest = (x, y, root) -> true;
        tool.belongsToRoot = (child, root) -> true;
        tool.isWindow = hwnd -> true;
        tool.isHung = hwnd -> false;
        tool.isIconic = hwnd -> false;
        tool.foregroundFingerprint = () -> "fg";
        tool.modalDialogs = w -> new ArrayList<Win32Gui.WindowInfo>();
        tool.windowStyle = hwnd -> style[0];
        tool.text = text;
        return tool;
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    @Test public void uiaBridgeParsesPasswordFlagAndScriptChecksIsPassword() {
        UiaBridge.Result r = UiaBridge.parse(TREE);
        assertTrue("第 2 个控件的第 18 字段是密码标记", r.controls.get(1).password);
        assertFalse("老格式 17 字段默认不是密码", UiaBridge.parse(ROOT + "\nS\t1\t0\nZ\n").controls.get(0).password);
        assertFalse("非密码控件标记为 false", r.controls.get(2).password);
        String script = UiaBridge.script();
        assertTrue("遍历控件树时检查 UIA IsPassword", script.contains("IsPassword"));
        assertTrue(script.matches("[\\x00-\\x7F]+"));
        assertTrue("脚本长度=" + script.length(), script.length() <= 11000);
        String daemon = UiaBridge.daemonScript();
        assertTrue("常驻脚本长度=" + daemon.length(), daemon.length() <= 11000);
        assertTrue(daemon.contains("IsPassword"));
        int wrapper = daemon.indexOf("function Invoke-MinionRequest {\ntry {\nAdd-Type -AssemblyName UIAutomationClient");
        assertTrue("常驻 wrappers 必须切在顶层 try，不能被 IsPass 里的 try 截断", wrapper > 0);
        assertTrue("Invoke-MinionRequest 定义必须在 IsPass 之后且包住完整顶层 try",
                wrapper > daemon.indexOf("function IsPass($c) { try {") && wrapper < daemon.indexOf("try {\nAdd-Type -AssemblyName UIAutomationClient"));
    }

    @Test public void uiTreeMarksPasswordControlWithoutExposingAnyValue() {
        tool();
        JsonObject tree = args("ui_tree");
        tree.addProperty("hwnd", "0x1234");
        ToolResult result = tool.execute(tree);
        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("@c2 Edit 「密码」 [password]"));
        assertTrue("非密码控件不标 [password]: " + result.output,
                !result.output.contains("@c3 Edit 「备注」 [password]"));
        assertFalse(result.output, result.output.contains(SECRET));
    }

    @Test public void passwordSetValueNeverReadsBackTheSecretValue() {
        tool();
        JsonObject tree = args("ui_tree");
        tree.addProperty("hwnd", "0x1234");
        assertTrue(tool.execute(tree).ok);
        JsonObject set = args("ui_set_value");
        set.addProperty("ref", "@c2");
        set.addProperty("observationId", tool.tree().observationId);
        set.addProperty("value", SECRET);
        ToolResult result = tool.execute(set);
        assertTrue(result.output, result.ok);
        assertEquals("写入本身允许", Arrays.asList(SECRET), text.writes);
        assertEquals("密码控件绝不调用 WM_GETTEXT 回读", 0, text.getCalls);
        assertFalse("返回文案不得泄露密码值", result.output.contains(SECRET));
        assertTrue(result.output, result.output.contains("[password]") && result.output.contains("不回读"));
    }

    @Test public void win32PasswordStyleAlsoBlocksReadbackEvenWhenUiaFlagMissed() {
        style[0] = 0x0020;   // ES_PASSWORD
        tool();
        JsonObject tree = args("ui_tree");
        tree.addProperty("hwnd", "0x1234");
        assertTrue(tool.execute(tree).ok);
        JsonObject set = args("ui_set_value");
        set.addProperty("ref", "@c3");   // UIA 标记为 false，但 Win32 样式是密码框
        set.addProperty("observationId", tool.tree().observationId);
        set.addProperty("value", SECRET);
        ToolResult result = tool.execute(set);
        assertTrue(result.output, result.ok);
        assertEquals(0, text.getCalls);
        assertFalse(result.output, result.output.contains(SECRET));
        assertTrue(result.output, result.output.contains("[password]"));
    }

    @Test public void auditHostFactsAndBatchOutputsNeverContainThePassword() throws Exception {
        DiagnosticLog.initialize(tmp.getRoot().toPath());
        tool();
        JsonObject tree = args("ui_tree");
        tree.addProperty("hwnd", "0x1234");
        assertTrue(tool.execute(tree).ok);
        ComputerUseConfig config = new ComputerUseConfig();
        ComputerUseAuditor audited = new ComputerUseAuditor(tool, config, session);
        JsonObject set = args("ui_set_value");
        set.addProperty("ref", "@c2");
        set.addProperty("observationId", tool.tree().observationId);
        set.addProperty("value", SECRET);
        ToolResult directed = audited.execute(set);
        assertTrue(directed.output, directed.ok);
        assertFalse(directed.output, directed.output.contains(SECRET));
        StringBuilder logs = new StringBuilder();
        for (String line : DiagnosticLog.tail(80)) logs.append(line).append('\n');
        assertFalse("审计日志不得出现密码值", logs.toString().contains(SECRET));
        assertTrue(logs.toString(), logs.toString().contains("redacted"));
        ComputerControl control = new ComputerControl(session, null);
        assertFalse("子 Agent hostFacts 不得出现密码值", control.hostFacts().toString().contains(SECRET));

        JsonObject treeAgain = args("ui_tree");
        treeAgain.addProperty("hwnd", "0x1234");
        assertTrue(tool.execute(treeAgain).ok);
        Map<String, Tool> tools = new LinkedHashMap<String, Tool>();
        tools.put("Window", new ComputerUseAuditor(tool, config, session));
        ComputerBatch batch = new ComputerBatch(tools, session, timeout -> true, 1);
        JsonObject step = new JsonObject();
        step.addProperty("tool", "Window");
        JsonObject stepArgs = args("ui_set_value");
        stepArgs.addProperty("ref", "@c2");
        stepArgs.addProperty("observationId", tool.tree().observationId);
        stepArgs.addProperty("value", SECRET);
        step.add("args", stepArgs);
        com.google.gson.JsonArray steps = new com.google.gson.JsonArray();
        steps.add(step);
        JsonObject batchArgs = new JsonObject();
        batchArgs.add("steps", steps);
        ToolResult batchResult = batch.execute(batchArgs);
        assertTrue(batchResult.output, batchResult.ok);
        assertFalse("ComputerBatch 输出不得泄露密码值", batchResult.output.contains(SECRET));
        assertTrue(batchResult.output, batchResult.output.contains("[password]") || batchResult.output.contains("不回读"));
    }
}
