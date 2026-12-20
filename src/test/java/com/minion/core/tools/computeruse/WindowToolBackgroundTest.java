package com.minion.core.tools.computeruse;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P2-1 后台静默控件操作：不切前台、不动鼠标、不回退物理点击；观察绑定目标窗口而不是前台指纹；
 * 最小化 / 假死 / 失效 / 越权句柄 / 非标量参数全部先拒绝；严格派发 Pattern / 编辑框 WM_SETTEXT；
 * 审计按目标窗口进程策略、waiting_user/uncertain/急停 100% 阻断。
 */
public class WindowToolBackgroundTest {
    private static final Pointer HWND = new Pointer(0x1234);
    private static final long HANDLE = 0x1234;
    private static final String ROOT = "C\t1\t0\t42.1\t业务系统\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String EDIT = "C\t2\t1\t42.2\t\t50033\tPane\t15\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678";
    private static final String BUTTON = "C\t3\t1\t42.3\t确定\t50000\tButton\tok\tButton\t250\t320\t160\t80\tTrue\tFalse\tInvoke,\t5679";
    private static final String PATTERN = "C\t4\t1\t42.4\t选项\t50000\tCheckBox\topt\tCheckBox\t250\t420\t160\t40\tTrue\tFalse\tToggle,Select,Expand,Scroll,\t5680";
    private static final String DISABLED = "C\t5\t1\t42.5\t保存\t50000\tButton\tx\tButton\t0\t0\t0\t0\tFalse\tTrue\t\t5670";
    private static final String NO_INVOKE = "C\t6\t1\t42.6\t面板\t50033\tPane\t\tEdit\t250\t500\t400\t100\tTrue\tFalse\t\t5671";
    private static final String TREE = ROOT + "\n" + EDIT + "\n" + BUTTON + "\n" + PATTERN + "\n" + DISABLED + "\n" + NO_INVOKE + "\nS\t6\t0\nZ\n";
    private static final String EDIT_LOCATED = "T\t0\t1\t42.2\t\t50033\tPane\t15\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678\n"
            + "H\t1\t450\t250\t\tControlType.Pane\t15\tEdit\nZ\n";

    private static final class FakeBridge implements UiaClient {
        final List<UiaBridge.Request> requests = new ArrayList<UiaBridge.Request>();
        Runnable onAction;
        String tree = TREE;

        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            requests.add(request);
            if ("tree".equals(request.op)) return UiaBridge.parse(tree);
            if ("locate".equals(request.op)) return UiaBridge.parse(EDIT_LOCATED);
            if (onAction != null) onAction.run();
            return UiaBridge.parse("R\t" + request.op + ":done\nZ\n");
        }
    }

    private static final class RecordingClicker implements WindowTool.Clicker {
        final List<int[]> clicks = new ArrayList<int[]>();
        @Override public void click(int x, int y) { clicks.add(new int[] {x, y}); }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeBridge bridge = new FakeBridge();
    private final RecordingClicker clicker = new RecordingClicker();
    private final List<String> written = new ArrayList<String>();
    private final List<Win32Gui.MenuItem> menu = new ArrayList<Win32Gui.MenuItem>();
    private final boolean[] windowAlive = {true};
    private final boolean[] hung = {false};
    private final boolean[] iconic = {false};
    private final boolean[] rootOwned = {true};
    private final String[] fg = {"fg-A"};
    private WindowTool tool;

    private static Win32Gui.WindowInfo window(long handle, String title) {
        return new Win32Gui.WindowInfo(new Pointer(handle), title, 4242, 200, 100, 800, 600);
    }

    private WindowTool tool() {
        session.setForegroundFingerprint(() -> fg[0]);
        tool = new WindowTool(session, bridge, clicker);
        final Win32Gui.WindowInfo target = window(HANDLE, "业务系统 - 记账");
        tool.windows = title -> title != null && target.title.contains(title)
                ? new ArrayList<Win32Gui.WindowInfo>(Arrays.asList(target)) : new ArrayList<Win32Gui.WindowInfo>();
        tool.byHandle = handle -> handle == HANDLE ? target : null;
        tool.foreground = () -> window(0x9999L, "别的窗口");
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>(menu);
        tool.scale = () -> 1.0;
        tool.windowClass = hwnd -> hwnd.equals(new Pointer(5678)) || hwnd.equals(new Pointer(5671)) ? "Edit" : "Button";
        tool.hitTest = (x, y, root) -> true;
        tool.belongsToRoot = (child, root) -> rootOwned[0];
        tool.isWindow = hwnd -> windowAlive[0];
        tool.isHung = hwnd -> hung[0];
        tool.isIconic = hwnd -> iconic[0];
        tool.foregroundFingerprint = () -> fg[0];
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { written.add(value); return true; }
            @Override public String get(Pointer hwnd) { return written.isEmpty() ? "" : written.get(written.size() - 1); }
        };
        return tool;
    }

    private static JsonObject arg(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    private static JsonObject treeArgs() {
        JsonObject o = arg("ui_tree");
        o.addProperty("title", "业务系统");
        return o;
    }

    private ToolResult tree() {
        ToolResult listed = tool.execute(treeArgs());
        assertTrue(listed.output, listed.ok);
        return listed;
    }

    private JsonObject action(String action, String ref, boolean background) {
        JsonObject o = arg(action);
        o.addProperty("ref", ref);
        o.addProperty("observationId", tool.tree().observationId);
        if (background) o.addProperty("background", true);
        return o;
    }

    private static JsonObject withValue(JsonObject o, String value) {
        o.addProperty("value", value);
        return o;
    }

    @Test public void backgroundTreeBindsTargetAndAllowsForegroundChangeForWmSetText() {
        tool();
        ToolResult listed = tree();
        assertTrue("目标窗口不在前台时头部提示可后台静默操作：" + listed.output,
                listed.output.contains("状态=后台窗口（可用 background=true 静默操作支持 Pattern/Edit 的控件）"));
        assertEquals("观察绑定的是目标窗口句柄", HANDLE, session.observation(tool.tree().observationId).targetHandle);
        assertEquals("业务系统 - 记账", session.observation(tool.tree().observationId).targetTitle);
        fg[0] = "fg-B";   // 用户切窗 / 点击确认卡：前台指纹已经变了
        ToolResult r = tool.execute(withValue(action("ui_set_value", "@c2", true), "后台写入"));
        assertTrue("后台静默按目标窗口观察核验，不要求前台指纹一致：" + r.output, r.ok);
        assertEquals(Arrays.asList("后台写入"), written);
        assertEquals("只调了 ui_tree，没有再调一次桥", 1, bridge.requests.size());
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void backgroundInvokeWithoutInvokePatternNeverFallsBackToPhysicalClick() {
        tool();
        tree();
        ToolResult rejected = tool.execute(action("ui_invoke", "@c6", true));
        assertFalse(rejected.output, rejected.ok);
        assertTrue(rejected.output, rejected.noSideEffect);
        assertTrue(rejected.output, rejected.output.contains("不支持 InvokePattern"));
        assertTrue("绝不回退物理点击", clicker.clicks.isEmpty());
        assertEquals("没有调桥的 invoke", 1, bridge.requests.size());

        tree();
        ToolResult invoked = tool.execute(action("ui_invoke", "@c3", true));
        assertTrue(invoked.output, invoked.ok);
        assertEquals("invoke", bridge.requests.get(bridge.requests.size() - 1).op);
        assertTrue(invoked.output, invoked.output.contains("后台静默"));
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void backgroundRejectsClickControlMenuItemsLayoutWritesAndPhysicalInput() {
        menu.add(new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true));
        tool();
        tree();
        ToolResult click = tool.execute(action("click_control", "@c3", true));
        assertFalse(click.ok);
        assertTrue(click.noSideEffect);
        assertTrue(click.output, click.output.contains("click_control"));
        assertTrue("不得移动鼠标点击", clicker.clicks.isEmpty());
        assertEquals("没有调桥的 locate", 1, bridge.requests.size());

        ToolResult menuSet = tool.execute(withValue(action("ui_set_value", "@c7", true), "x"));
        assertFalse(menuSet.ok);
        assertTrue(menuSet.noSideEffect);
        assertTrue(menuSet.output, menuSet.output.contains("菜单项"));
        assertTrue(written.isEmpty());

        for (String layout : new String[] {"activate", "maximize", "restore", "minimize", "move", "resize", "alwaysOnTop", "close"}) {
            JsonObject args = arg(layout);
            args.addProperty("title", "业务系统");
            args.addProperty("background", true);
            ToolResult r = tool.execute(args);
            assertFalse(layout, r.ok);
            assertTrue(layout, r.noSideEffect);
        }

        JsonObject mouse = arg("click");
        mouse.addProperty("background", true);
        ToolResult m = new MouseTool(new ComputerUseConfig(), session).execute(mouse);
        assertFalse(m.ok);
        assertTrue(m.noSideEffect);
        JsonObject keyboard = arg("type");
        keyboard.addProperty("text", "x");
        keyboard.addProperty("background", true);
        ToolResult k = new KeyboardTool(new AwtClipboard(), 120, session).execute(keyboard);
        assertFalse(k.ok);
        assertTrue(k.noSideEffect);
    }

    @Test public void backgroundPreflightRejectsClosedHungAndMinimizedWindowsBeforeDispatch() {
        tool();
        tree();
        windowAlive[0] = false;
        ToolResult closed = tool.execute(withValue(action("ui_set_value", "@c2", true), "x"));
        assertFalse(closed.ok);
        assertTrue(closed.noSideEffect);
        assertTrue(closed.output, closed.output.contains("IsWindow"));

        windowAlive[0] = true;
        hung[0] = true;
        ToolResult hang = tool.execute(withValue(action("ui_set_value", "@c2", true), "x"));
        assertFalse(hang.ok);
        assertTrue(hang.noSideEffect);
        assertTrue(hang.output, hang.output.contains("无响应") || hang.output.contains("假死"));

        hung[0] = false;
        iconic[0] = true;
        ToolResult iconicResult = tool.execute(withValue(action("ui_set_value", "@c2", true), "x"));
        assertFalse(iconicResult.ok);
        assertTrue(iconicResult.noSideEffect);
        assertTrue(iconicResult.output, iconicResult.output.contains("最小化"));
        assertTrue("预检拒绝时不写入", written.isEmpty());
        assertEquals("预检拒绝时不调桥", 1, bridge.requests.size());
    }

    @Test public void wmSetTextRequiresRootOwnership() {
        tool();
        tree();
        rootOwned[0] = false;
        ToolResult rejected = tool.execute(withValue(action("ui_set_value", "@c2", true), "越权写入"));
        assertFalse(rejected.ok);
        assertTrue(rejected.noSideEffect);
        assertTrue(rejected.output, rejected.output.contains("GA_ROOT") || rejected.output.contains("不属于目标窗口"));
        assertTrue("归属核验失败绝不写", written.isEmpty());

        rootOwned[0] = true;
        ToolResult allowed = tool.execute(withValue(action("ui_set_value", "@c2", true), "归属正确"));
        assertTrue(allowed.output, allowed.ok);
        assertEquals(Arrays.asList("归属正确"), written);
    }

    @Test public void backgroundRejectsObservationBoundToAnotherHandle() throws Exception {
        tool();
        tree();
        WindowTool.Tree current = tool.tree();
        WindowTool.Tree mismatched = new WindowTool.Tree(current.observationId, current.title, current.pid,
                new Pointer(0x9999L), current.entries, current.uiaCount, current.truncated, current.menuCount,
                current.factor, current.coordsTrusted, current.pruned, current.refsCarried, current.maxRef,
                current.allByKey, current.visibleByKey, current.partialView, current.backgroundWindow);
        java.lang.reflect.Field field = WindowTool.class.getDeclaredField("tree");
        field.setAccessible(true);
        field.set(tool, mismatched);
        ToolResult rejected = tool.execute(withValue(action("ui_set_value", "@c2", true), "x"));
        assertFalse(rejected.ok);
        assertTrue(rejected.noSideEffect);
        assertTrue(rejected.output, rejected.output.contains("不一致"));
        assertTrue(written.isEmpty());
        assertEquals("句柄不一致时不调桥", 1, bridge.requests.size());
    }

    @Test public void backgroundScrollUsesScrollPatternAndValidatesDirectionAmount() {
        tool();
        tree();
        JsonObject scroll = action("ui_scroll", "@c4", true);
        scroll.addProperty("direction", "down");
        scroll.addProperty("amount", 4);
        ToolResult ok = tool.execute(scroll);
        assertTrue(ok.output, ok.ok);
        UiaBridge.Request sent = bridge.requests.get(bridge.requests.size() - 1);
        assertEquals("scroll", sent.op);
        assertEquals("down:4", sent.value);
        assertTrue(ok.output, ok.output.contains("scroll:done"));

        tree();
        JsonObject bad = action("ui_scroll", "@c4", true);
        bad.addProperty("direction", "sideways");
        ToolResult rejected = tool.execute(bad);
        assertFalse(rejected.ok);
        assertTrue(rejected.noSideEffect);
        assertTrue(rejected.output, rejected.output.contains("direction"));
        assertTrue(UiaBridge.script().contains("ScrollPattern"));
        String daemon = UiaBridge.daemonScript();
        assertTrue("常驻脚本长度=" + daemon.length(), daemon.length() <= 11000);
        assertTrue(daemon.matches("[\\x00-\\x7F]+"));
    }

    @Test public void backgroundHintsWhenTheTargetProgramStealsForeground() {
        tool();
        tree();
        bridge.onAction = () -> fg[0] = "fg-stolen";
        JsonObject args = action("ui_toggle", "@c4", true);
        ToolResult r = tool.execute(args);
        assertTrue(r.output, r.ok);
        assertTrue("执行前后前台指纹变化要如实提示：" + r.output, r.output.contains("前台窗口发生了变化"));
    }

    @Test public void riskDetailCoversAllPatternActionsAndBackgroundPrefixAndTargetTitle() {
        tool();
        tree();
        String[][] expected = {
                {"ui_toggle", "切换窗口里的控件 @c4"},
                {"ui_select", "选中窗口里的控件 @c4"},
                {"ui_expand", "展开窗口里的控件 @c4"},
                {"ui_collapse", "折叠窗口里的控件 @c4"},
                {"ui_scroll", "滚动窗口里的控件 @c4"}
        };
        for (String[] pair : expected) {
            JsonObject foreground = action(pair[0], "@c4", false);
            assertEquals(pair[1], tool.riskDetail(foreground));
            JsonObject background = action(pair[0], "@c4", true);
            String detail = tool.riskDetail(background);
            assertNotNull(pair[0], detail);
            assertTrue(detail, detail.startsWith("【后台静默】" + pair[1]));
            assertTrue(detail, detail.contains("业务系统 - 记账"));
        }
    }

    @Test public void nonPrimitiveBackgroundArgumentsFailClosedEverywhere() {
        tool();
        tree();
        for (String actionName : new String[] {"ui_tree", "ui_set_value", "click_control"}) {
            JsonObject args = arg(actionName);
            args.addProperty("title", "业务系统");
            args.addProperty("ref", "@c2");
            args.addProperty("observationId", tool.tree().observationId);
            args.addProperty("value", "x");
            JsonArray array = new JsonArray();
            array.add(true);
            args.add("background", array);
            ToolResult r = tool.execute(args);
            assertFalse(actionName, r.ok);
            assertTrue(actionName, r.noSideEffect);
            assertTrue(r.output, r.output.contains("background"));
        }
        assertTrue(written.isEmpty());
        assertTrue(clicker.clicks.isEmpty());
        assertEquals("非法 background 在入口拒绝，不调桥也不建树", 1, bridge.requests.size());
    }
}
