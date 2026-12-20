package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** W12：Window 的原生控件通道。桥给的是写好的脚本输出（行格式与真实脚本一致，数据取自开发机 200% 缩放上的记事本），
 *  窗口、缩放、鼠标都是替身：不碰真实桌面。 */
public class WindowToolUiaTest {
    private static final Pointer HWND = new Pointer(0x1234);
    private static final long HANDLE = 0x1234;
    // C: ref, depth, runtimeId, name, typeId, typeName, automationId, className, x, y, w, h, enabled, offscreen, patterns, hwnd
    private static final String ROOT = "C\t1\t0\t42.1\t业务系统\t50032\tWindow\t\tNotepad\t200\t100\t800\t600\tTrue\tFalse\t\t" + HANDLE;
    private static final String EDIT = "C\t2\t1\t42.2\t\t50033\tPane\t15\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678";
    private static final String BUTTON = "C\t3\t1\t42.3\t确定\t50000\tButton\tok\tButton\t250\t320\t160\t80\tTrue\tFalse\tInvoke,\t5679";
    private static final String DISABLED = "C\t4\t1\t42.4\t保存\t50000\tButton\tx\tButton\t0\t0\t0\t0\tFalse\tTrue\t\t5670";
    private static final String VALUE_EDIT = "C\t5\t1\t42.5\t备注\t50004\tEdit\t\tEdit\t250\t420\t400\t100\tTrue\tFalse\tValue,\t0";
    private static final String TREE = ROOT + "\n" + EDIT + "\n" + BUTTON + "\n" + DISABLED + "\n" + VALUE_EDIT + "\nS\t5\t0\nZ\n";
    private static final String EDIT_LOCATED = "T\t0\t1\t42.2\t\t50033\tPane\t15\tEdit\t250\t200\t400\t100\tTrue\tFalse\t\t5678\n";

    /** 假桥：记下请求，按 op 回一份写好的结果。 */
    private static final class FakeBridge implements UiaClient {
        final List<UiaBridge.Request> requests = new ArrayList<UiaBridge.Request>();
        String tree = TREE, locate = EDIT_LOCATED + "H\t1\t450\t250\t\tControlType.Pane\t15\tEdit\nZ\n", invoke, setValue;
        String locateError;

        @Override public UiaBridge.Result run(UiaBridge.Request request, long timeoutMillis) {
            requests.add(request);
            if ("tree".equals(request.op)) return UiaBridge.parse(tree);
            if ("locate".equals(request.op)) return UiaBridge.parse(locateError != null ? "E\t" + locateError + "\nZ\n" : locate);
            if ("invoke".equals(request.op)) return UiaBridge.parse(invoke);
            return UiaBridge.parse(setValue);
        }
    }

    /** 只记录坐标、不动真实鼠标的点击替身；可以让它抛异常。 */
    private static final class RecordingClicker implements WindowTool.Clicker {
        final List<int[]> clicks = new ArrayList<int[]>();
        RuntimeException failure;

        @Override public void click(int x, int y) {
            if (failure != null) throw failure;
            clicks.add(new int[] {x, y});
        }
    }

    private final ComputerUseSession session = new ComputerUseSession();
    private final FakeBridge bridge = new FakeBridge();
    private final RecordingClicker clicker = new RecordingClicker();
    private final List<Win32Gui.MenuItem> menu = new ArrayList<Win32Gui.MenuItem>();
    private final List<String> written = new ArrayList<String>();
    private final AtomicInteger belongsCalls = new AtomicInteger();
    private boolean pointBelongs = true;
    private WindowTool tool;

    private WindowTool tool(double scale, Win32Gui.WindowInfo... found) {
        tool = new WindowTool(session, bridge, clicker);
        // 不指定窗口时给一个与 scale 配套的：UIA 的窗口矩形是物理 200,100 800x600，本进程看到的应当是它换算后的样子
        final Win32Gui.WindowInfo[] listed = found.length == 0 ? new Win32Gui.WindowInfo[] {window(scale)} : found;
        tool.windows = title -> {
            List<Win32Gui.WindowInfo> out = new ArrayList<Win32Gui.WindowInfo>();
            for (Win32Gui.WindowInfo w : listed) if (w.title.contains(title)) out.add(w);
            return out;
        };
        tool.byHandle = handle -> handle == HANDLE ? window(scale) : null;
        tool.scale = () -> scale;
        tool.menu = hwnd -> new ArrayList<Win32Gui.MenuItem>(menu);
        tool.windowClass = hwnd -> hwnd.equals(new Pointer(5678)) ? "Edit" : "?";
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { written.add(value); return true; }
            @Override public String get(Pointer hwnd) { return written.isEmpty() ? "" : written.get(written.size() - 1); }
        };
        tool.hitTest = (x, y, root) -> { belongsCalls.incrementAndGet(); return pointBelongs; };
        tool.belongsToRoot = (child, root) -> true;
        return tool;
    }

    /** UIA 给的窗口矩形是物理 200,100 800x600；本进程在给定缩放下看到的就是它换算后的样子（scale=2 → 逻辑 100,50 400x300）。 */
    private static Win32Gui.WindowInfo window(double scale) {
        int[] r = DpiMapper.rectToLogical(200, 100, 800, 600, scale);
        return new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, r[0], r[1], r[2], r[3]);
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

    private JsonObject action(String action, String ref) {
        JsonObject o = arg(action);
        o.addProperty("ref", ref);
        o.addProperty("observationId", tool.tree().observationId);
        return o;
    }

    private static JsonObject withValue(JsonObject o, String value) {
        o.addProperty("value", value);
        return o;
    }

    // ---- ui_tree ----

    @Test public void uiTreeListsControlsInLogicalPixelsAndStartsAFreshObservation() {
        tool(2.0);
        ToolResult r = tool.execute(treeArgs());
        assertTrue(r.output, r.ok);
        String out = r.output;
        assertTrue(out, out.contains("控件树：窗口「业务系统 - 记账」 pid=4242 hwnd=0x1234"));
        assertTrue(out, out.contains("UIA 控件 5 个 | observationId=obs-"));
        assertTrue("根窗口在深度 0，物理 200,100 800x600 → 逻辑 100,50 400x300", out.contains("\n@c1 Window 「业务系统」 类=Notepad 矩形=100,50 400x300\n"));
        assertTrue("子控件缩进一层；物理 250,200 400x100 → 逻辑 125,100 200x50", out.contains("\n  @c2 Pane 「」 类=Edit 自动化ID=15 矩形=125,100 200x50\n"));
        assertTrue(r.output, r.output.contains("@c3 Button 「确定」 类=Button 自动化ID=ok 矩形=125,160 80x40 可调用"));
        assertTrue(out, out.contains("@c4 Button 「保存」 类=Button 自动化ID=x 矩形=0,0 0x0 禁用 离屏"));
        assertTrue(out, out.contains("@c5 Edit 「备注」 类=Edit 矩形=125,210 200x50 可填值"));
        assertTrue(out, out.contains("UIA 给的物理像素已按 dpiScale=2.00 换算"));
        assertFalse("菜单栏 seam 是空的：不该出现菜单行", out.contains("菜单栏"));
        assertEquals("观察立即生效：Mouse 带这个 id 就是屏幕坐标", tool.tree().observationId, session.observation(tool.tree().observationId).id);
        assertTrue(tool.tree().coordsTrusted);
        assertEquals("tree", bridge.requests.get(0).op);
        assertEquals(HANDLE, bridge.requests.get(0).hwnd);
        assertEquals("默认深度 6、上限 300", 6, bridge.requests.get(0).depth);
        assertEquals(300, bridge.requests.get(0).maxControls);
    }

    @Test public void theSameTreeIsScaledByOnePoint25AtOneHundredTwentyFivePercent() {
        // UIA 窗口宽 800 ÷ 本进程看到的 640 = 1.25，与 screenScale 一致：坐标可信
        tool(1.25);
        ToolResult r = tool.execute(treeArgs());
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("\n@c1 Window 「业务系统」 类=Notepad 矩形=160,80 640x480\n"));
        assertTrue("物理 250,200 400x100 → 逻辑 200,160 320x80", r.output.contains("类=Edit 自动化ID=15 矩形=200,160 320x80"));
        assertTrue(r.output, r.output.contains("dpiScale=1.25"));
        assertTrue(tool.tree().coordsTrusted);
    }

    @Test public void theSameTreeIsScaledByOnePoint5AtOneHundredFiftyPercent() {
        tool(1.5);
        ToolResult r = tool.execute(treeArgs());
        assertTrue(r.output, r.ok);
        assertTrue("四条边各自取整：200→133，100→67，1000→667，700→467", r.output.contains("\n@c1 Window 「业务系统」 类=Notepad 矩形=133,67 534x400\n"));
        assertTrue(r.output.contains("类=Edit 自动化ID=15 矩形=167,133 266x67"));
        assertTrue(r.output, r.output.contains("dpiScale=1.50"));
        assertTrue(tool.tree().coordsTrusted);
    }

    @Test public void depthAndMaxControlsAreClampedAndPassedThrough() {
        tool(1.0);
        JsonObject a = treeArgs();
        a.addProperty("depth", 99);
        a.addProperty("maxControls", 5000);
        tool.execute(a);
        assertEquals(12, bridge.requests.get(0).depth);
        assertEquals("规格里的上限：300 个", 300, bridge.requests.get(0).maxControls);
    }

    @Test public void theWindowCanBeChosenByHandleOrDefaultsToTheForegroundWindow() {
        tool(1.0);
        JsonObject byHandle = arg("ui_tree");
        byHandle.addProperty("hwnd", "0x1234");
        assertTrue(tool.execute(byHandle).ok);
        byHandle.addProperty("hwnd", String.valueOf(HANDLE));
        assertTrue(tool.execute(byHandle).ok);
        tool.foreground = () -> window(1.0);
        assertTrue("不给 title / hwnd 就取前台窗口", tool.execute(arg("ui_tree")).ok);
        assertEquals(3, bridge.requests.size());
        JsonObject bogus = arg("ui_tree");
        bogus.addProperty("hwnd", "0xdeadbeef");
        ToolResult r = tool.execute(bogus);
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("不是顶层窗口的句柄"));
        JsonObject junk = arg("ui_tree");
        junk.addProperty("hwnd", "abc");
        assertTrue(tool.execute(junk).output.contains("窗口句柄"));
        tool.foreground = () -> null;
        ToolResult none = tool.execute(arg("ui_tree"));
        assertFalse(none.ok);
        assertTrue(none.output, none.output.contains("当前没有前台窗口"));
        assertEquals("句柄不合法或没有前台窗口时不去跑桥", 3, bridge.requests.size());
    }

    @Test public void ambiguousTitlesAndMissingWindowsAreRejectedBeforeRunningTheBridge() {
        tool(1.0, window(1.0), new Win32Gui.WindowInfo(new Pointer(0x9999), "业务系统 - 查询", 1, 0, 0, 10, 10));
        ToolResult r = tool.execute(treeArgs());
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("拒绝猜测"));
        assertTrue("两个候选都带句柄，好让模型改用 hwnd", r.output.contains("hwnd=0x1234") && r.output.contains("hwnd=0x9999"));
        assertTrue(bridge.requests.isEmpty());
        WindowTool t = tool(1.0);
        JsonObject missingTitle = treeArgs();
        missingTitle.addProperty("title", "根本不存在的窗口标题");
        ToolResult none = t.execute(missingTitle);
        assertFalse(none.ok);
        assertTrue(none.output.contains("未找到标题包含"));
        assertTrue(bridge.requests.isEmpty());
    }

    @Test public void menuBarItemsAreAppendedOnlyWhenUaDoesNotShowTheMenu() {
        menu.add(new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true));
        menu.add(new Win32Gui.MenuItem(1, "编辑(E)", 157, 76, 53, 19, false));
        tool(1.0);
        ToolResult r = tool.execute(treeArgs());
        assertTrue(r.output, r.output.contains("| 菜单栏 2 项"));
        assertTrue(r.output, r.output.contains("\n  @c6 MenuItem 「文件(F)」 菜单栏 矩形=104,76 53x19\n"));
        assertTrue(r.output, r.output.contains("@c7 MenuItem 「编辑(E)」 菜单栏 矩形=157,76 53x19 禁用"));
        assertEquals(7, tool.tree().entries.size());
        // UIA 自己列出了菜单（Win7 上的样子）：不再重复补
        bridge.tree = ROOT + "\n" + EDIT + "\n" + BUTTON + "\n" + DISABLED + "\n"
                + "C\t5\t1\t42.5\t文件(F)\t50011\tMenuItem\t\t\t0\t0\t10\t10\tTrue\tFalse\tExpand,\t0\nS\t5\t0\nZ\n";
        r = tool.execute(treeArgs());
        assertTrue(r.output, r.ok);
        assertFalse(r.output, r.output.contains("菜单栏"));
        assertEquals(5, tool.tree().entries.size());
    }

    // ---- 坐标可信度 ----

    @Test public void whenTheTwoCoordinateSystemsDisagreeCoordinateClicksAreRefused() {
        // UIA 报的窗口宽是 800，本进程看到的也是 800：两套坐标一样；但系统说缩放是 2.0 → 对不上
        tool(2.0, new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, 100, 50, 800, 600));
        ToolResult tree = tool.execute(treeArgs());
        assertTrue(tree.output, tree.output.contains("对不上"));
        assertFalse(tool.tree().coordsTrusted);
        ToolResult r = tool.execute(action("click_control", "@c2"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("没有通过校准"));
        assertEquals("拒绝点坐标时连定位都不做", 1, bridge.requests.size());
        assertTrue(clicker.clicks.isEmpty());
        // 按 Pattern 的操作不依赖坐标，照常可用
        bridge.invoke = "R\tinvoke\nZ\n";
        assertTrue(tool.execute(treeArgs()).ok);
        assertTrue("ui_invoke 走 InvokePattern，不受坐标不可信影响", tool.execute(action("ui_invoke", "@c3")).ok);
        assertEquals("invoke", bridge.requests.get(2).op);
    }

    @Test public void aMinimizedWindowCannotBeCalibratedSoItCannotBeClicked() {
        // 最小化的窗口在本进程里只剩标题栏那么宽：没法拿它的宽度去比
        tool(1.0, new Win32Gui.WindowInfo(HWND, "业务系统 - 记账", 4242, -32000, -32000, 40, 28));
        ToolResult r = tool.execute(treeArgs());
        assertTrue(r.output, r.output.contains("没有经过校准"));
        assertFalse(tool.tree().coordsTrusted);
        assertFalse(tool.execute(action("click_control", "@c2")).ok);
        assertTrue(clicker.clicks.isEmpty());
    }

    // ---- click_control ----

    @Test public void clickControlReverifiesTheControlConvertsItsCenterAndClicksOnce() {
        tool(2.0);
        assertTrue(tool.execute(treeArgs()).ok);
        ToolResult r = tool.execute(action("click_control", "@c2"));
        assertTrue(r.output, r.ok);
        assertEquals("locate", bridge.requests.get(1).op);
        assertEquals("带的是树里记下的身份，脚本据此再核对一次", "42.2", bridge.requests.get(1).runtimeId);
        assertEquals("15", bridge.requests.get(1).automationId);
        assertEquals("Edit", bridge.requests.get(1).className);
        assertEquals(HANDLE, bridge.requests.get(1).hwnd);
        assertArrayEquals("物理中心 450,250 → 逻辑 225,125", new int[] {225, 125}, clicker.clicks.get(0));
        assertEquals(1, clicker.clicks.size());
        assertTrue(r.output, r.output.contains("已点击 @c2「」 屏幕坐标 225,125（控件矩形 125,100 200x50）"));
        assertEquals("换算后的点还要落回它自己的窗口里才算数", 1, belongsCalls.get());
        ToolResult again = tool.execute(action("click_control", "@c2"));
        assertFalse("点过之后观察作废，不能连点两次", again.ok);
        assertTrue(again.output, again.output.contains("Window(action=ui_tree)"));
        assertEquals(1, clicker.clicks.size());
    }

    @Test public void clickAcceptsRefsWithOrWithoutTheAtSign() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        JsonObject a = action("click_control", "c2");
        a.addProperty("ref", "c2");
        assertTrue(tool.execute(a).ok);
        assertEquals(1, clicker.clicks.size());
    }

    @Test public void aCoveredControlIsNotClicked() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        bridge.locate = EDIT_LOCATED + "H\t0\t450\t250\t确认删除吗\tControlType.Window\t\t#32770\nZ\n";
        ToolResult r = tool.execute(action("click_control", "@c2"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("点不到它（那里现在是「确认删除吗」 Window）"));
        assertTrue("提示怎么补救", r.output.contains("action=activate"));
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void anOffscreenControlIsNotClicked() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        bridge.locate = "T\t0\t1\t42.2\t\t50033\tPane\t15\tEdit\t0\t0\t0\t0\tTrue\tTrue\t\t5678\nH\t0\t0\t0\t\toffscreen\t\t\nZ\n";
        ToolResult r = tool.execute(action("click_control", "@c2"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("控件不在屏幕上"));
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void aConvertedPointOutsideItsOwnWindowIsNeverClicked() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        pointBelongs = false;
        ToolResult r = tool.execute(action("click_control", "@c2"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("不在它所在的窗口里"));
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void aDisabledControlIsLeftAlone() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        for (String op : new String[] {"click_control", "ui_invoke"}) {
            ToolResult r = tool.execute(action(op, "@c4"));
            assertFalse(r.ok);
            assertTrue(r.output, r.output.contains("禁用"));
        }
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void aClickingFailureIsReportedAndStillUsesUpTheObservation() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        clicker.failure = new IllegalStateException("robot unavailable");
        ToolResult r = tool.execute(action("click_control", "@c2"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("robot unavailable"));
        assertTrue(clicker.clicks.isEmpty());
        assertNotNull("失败也算用过：不能再拿同一份树点第二次", session.validate(session.observation(tool.tree().observationId)));
    }

    // ---- ui_invoke ----

    @Test public void uiInvokeUsesThePatternWhenTheControlHasOne() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        bridge.invoke = "R\tinvoke\nZ\n";
        ToolResult r = tool.execute(action("ui_invoke", "@c3"));
        assertTrue(r.output, r.ok);
        assertEquals("invoke", bridge.requests.get(1).op);
        assertEquals("42.3", bridge.requests.get(1).runtimeId);
        assertTrue(r.output, r.output.contains("已通过 InvokePattern 调用 @c3「确定」"));
        assertTrue("走 Pattern 不会动鼠标", clicker.clicks.isEmpty());
    }

    @Test public void uiInvokeFallsBackToClickingTheCentreWhenThereIsNoPattern() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        ToolResult r = tool.execute(action("ui_invoke", "@c2"));
        assertTrue(r.output, r.ok);
        assertEquals("先定位", "locate", bridge.requests.get(1).op);
        assertEquals(1, clicker.clicks.size());
        assertTrue(r.output, r.output.contains("不支持 InvokePattern，改为点击中心"));
    }

    @Test public void aFailedPatternInvocationIsReportedNotRetriedWithTheMouse() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        bridge.invoke = "E\tno InvokePattern: use click_control\nZ\n";
        ToolResult r = tool.execute(action("ui_invoke", "@c3"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("no InvokePattern"));
        assertTrue("失败就明确失败，不偷偷改用鼠标", clicker.clicks.isEmpty());
    }

    // ---- ui_set_value ----

    @Test public void uiSetValueUsesValuePatternWhenAvailable() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        bridge.setValue = "R\tsetValue\nZ\n";
        ToolResult r = tool.execute(withValue(action("ui_set_value", "@c5"), "张三"));
        assertTrue(r.output, r.ok);
        assertEquals("setValue", bridge.requests.get(1).op);
        assertEquals("42.5", bridge.requests.get(1).runtimeId);
        assertEquals("张三", bridge.requests.get(1).value);
        assertTrue(r.output, r.output.contains("已通过 ValuePattern 给 @c5「备注」（Edit）填入 2 个字符"));
        assertTrue(written.isEmpty());
    }

    @Test public void uiSetValueWritesStraightIntoAnEditBoxWhenThereIsNoPattern() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        ToolResult r = tool.execute(withValue(action("ui_set_value", "@c2"), "minion 测试\r\n第二行"));
        assertTrue(r.output, r.ok);
        assertEquals(Arrays.asList("minion 测试\r\n第二行"), written);
        assertEquals("没有 Pattern 就不用麻烦桥", 1, bridge.requests.size());
        assertTrue(r.output, r.output.contains("已直接写入 @c2「」（Edit），当前值=「minion 测试\r\n第二行」。"));
    }

    @Test public void aReadBackThatDiffersFromTheRequestIsFlagged() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { return true; }
            @Override public String get(Pointer hwnd) { return "被程序改写过了"; }
        };
        ToolResult r = tool.execute(withValue(action("ui_set_value", "@c2"), "原始输入"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("当前值=「被程序改写过了」（与要填的内容不完全一致，请复核）"));
    }

    @Test public void aWriteTheControlDoesNotAcceptIsAnError() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        tool.text = new WindowTool.ControlText() {
            @Override public boolean set(Pointer hwnd, String value) { return false; }
            @Override public String get(Pointer hwnd) { return ""; }
        };
        ToolResult r = tool.execute(withValue(action("ui_set_value", "@c2"), "x"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("写入 @c2「」 失败"));
    }

    @Test public void uiSetValueRefusesAnythingThatIsNeitherValuePatternNorAnEditBox() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        ToolResult r = tool.execute(withValue(action("ui_set_value", "@c3"), "x"));
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("既不支持 ValuePattern，也不是编辑框"));
        assertTrue(written.isEmpty());
        assertEquals(1, bridge.requests.size());
    }

    @Test public void uiSetValueValidatesItsInputAndTheControlIdentity() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        assertTrue(tool.execute(action("ui_set_value", "@c2")).output.contains("需要 value"));
        assertTrue(tool.execute(withValue(action("ui_set_value", "@c2"), "a\0b")).output.contains("空字符"));
        char[] big = new char[UiaBridge.VALUE_LIMIT + 1];
        Arrays.fill(big, 'x');
        assertTrue(tool.execute(withValue(action("ui_set_value", "@c2"), new String(big))).output.contains("太长"));
        assertTrue("参数不合法时不写", written.isEmpty());
        // 控件的窗口类名变了（旧树）：不写
        tool.windowClass = hwnd -> "Button";
        ToolResult changed = tool.execute(withValue(action("ui_set_value", "@c2"), "x"));
        assertFalse(changed.ok);
        assertTrue(changed.output, changed.output.contains("已变化（窗口类名不同）"));
        assertTrue(written.isEmpty());
    }

    // ---- 菜单项 ----

    @Test public void menuItemsAreClickedAtTheirCentreAfterBeingReRead() {
        menu.add(new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true));
        menu.add(new Win32Gui.MenuItem(1, "编辑(E)", 157, 76, 53, 19, false));
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        ToolResult r = tool.execute(action("click_control", "@c6"));
        assertTrue(r.output, r.ok);
        assertArrayEquals("菜单栏坐标本来就是逻辑坐标，直接用", new int[] {130, 85}, clicker.clicks.get(0));
        assertEquals("菜单项不走桥", 1, bridge.requests.size());
        assertTrue(r.output, r.output.contains("已点击 @c6「文件(F)」 屏幕坐标 130,85"));
        // 菜单变了（换了文字或被移走）：不点
        assertTrue(tool.execute(treeArgs()).ok);
        menu.set(0, new Win32Gui.MenuItem(0, "File(F)", 104, 76, 53, 19, true));
        ToolResult changed = tool.execute(action("click_control", "@c6"));
        assertFalse(changed.ok);
        assertTrue(changed.output, changed.output.contains("菜单项已变化"));
        // 菜单项被别的窗口盖住：先把菜单恢复成 ui_tree 时读到的样子，再读一次新的树
        menu.set(0, new Win32Gui.MenuItem(0, "文件(F)", 104, 76, 53, 19, true));
        assertTrue(tool.execute(treeArgs()).ok);
        pointBelongs = false;
        ToolResult covered = tool.execute(action("click_control", "@c6"));
        assertFalse(covered.ok);
        assertTrue(covered.output, covered.output.contains("被别的窗口挡住"));
        assertEquals(1, clicker.clicks.size());
        assertTrue("菜单项不能当输入框用", tool.execute(action("ui_set_value", "@c6")).output.contains("是菜单项，不能设置值"));
    }

    // ---- 没有有效观察时什么都不做 ----

    @Test public void controlActionsNeedTheObservationOfTheLatestTree() {
        tool(1.0);
        JsonObject noId = arg("click_control");
        noId.addProperty("ref", "@c2");
        assertTrue(tool.execute(noId).output.contains("需要 observationId"));
        JsonObject noRef = arg("ui_invoke");
        noRef.addProperty("observationId", "obs-1");
        assertTrue(tool.execute(noRef).output.contains("需要 ref"));
        assertTrue("还没 ui_tree 就什么都不做", bridge.requests.isEmpty());
        assertTrue(tool.execute(treeArgs()).ok);
        JsonObject stale = arg("click_control");
        stale.addProperty("ref", "@c2");
        stale.addProperty("observationId", "obs-0");
        ToolResult r = tool.execute(stale);
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("没有对应的控件树"));
        assertTrue(tool.execute(action("click_control", "@c99")).output.contains("不在这次控件树里"));
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void anythingThatInvalidatesTheObservationAlsoInvalidatesTheTree() {
        tool(1.0);
        assertTrue(tool.execute(treeArgs()).ok);
        String id = tool.tree().observationId;
        // 另一次截图（新的观察）把这份观察顶掉
        session.observe(new java.awt.Rectangle(0, 0, 10, 10), 1.0);
        JsonObject a = arg("click_control");
        a.addProperty("ref", "@c2");
        a.addProperty("observationId", id);
        ToolResult r = tool.execute(a);
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("observationId"));
        assertTrue(clicker.clicks.isEmpty());
    }

    // ---- 桥失败 ----

    @Test public void bridgeFailuresBecomeActionableMessagesAndNeverClick() {
        tool(1.0);
        bridge.tree = "E\twindow not found: invalid handle or the window was closed\nZ\n";
        ToolResult gone = tool.execute(treeArgs());
        assertFalse(gone.ok);
        assertTrue(gone.output, gone.output.contains("窗口已不存在"));
        assertNull("失败的 ui_tree 不留树", tool.tree());
        bridge.tree = ROOT;   // 没有结尾标记：脚本没跑完
        ToolResult half = tool.execute(treeArgs());
        assertFalse(half.ok);
        assertTrue(half.output, half.output.contains("没有正常返回") && half.output.contains("Windows PowerShell"));
        bridge.tree = TREE;
        assertTrue(tool.execute(treeArgs()).ok);
        bridge.locateError = "control changed: class";
        ToolResult changed = tool.execute(action("click_control", "@c2"));
        assertFalse(changed.ok);
        assertTrue(changed.output, changed.output.contains("控件已变化（control changed: class）"));
        bridge.locateError = "control not found: the window changed since ui_tree";
        assertFalse(tool.execute(action("click_control", "@c2")).ok);
        bridge.locateError = "boom";
        ToolResult raw = tool.execute(action("click_control", "@c2"));
        assertTrue(raw.output, raw.output.contains("UIA 桥报错：boom"));
        assertTrue(clicker.clicks.isEmpty());
    }

    @Test public void aBridgeThatDiesOrTimesOutIsReportedAsSuch() {
        UiaBridge dead = new UiaBridge("Z:\\definitely\\missing\\powershell.exe");
        UiaBridge.Result r = dead.run(UiaBridge.Request.tree(1L, 6, 300), 5000);
        assertFalse(r.complete);
        assertTrue(r.error, r.error.contains("无法启动 Windows PowerShell"));
        // 进程起得来但永远不结束：超时后要收掉它，不能挂住调用方
        UiaBridge stuck = new UiaBridge(UiaBridge.powershellPath());
        stuck.scriptOverride = "Start-Sleep -Seconds 120";
        long start = System.currentTimeMillis();
        UiaBridge.Result slow = stuck.run(UiaBridge.Request.tree(1L, 6, 300), 3000);
        assertFalse(slow.complete);
        assertTrue(slow.error, slow.error.contains("超时"));
        assertTrue("超时后及时返回", System.currentTimeMillis() - start < 60000);
    }

    // ---- 分类 ----

    @Test public void theNewActionsAreHighRiskWhileListingAndTheTreeAreReadOnly() {
        WindowTool t = tool(1.0, new Win32Gui.WindowInfo[0]);
        for (String risky : new String[] {"click_control", "ui_invoke", "ui_set_value", "close", "move"})
            assertTrue(risky, t.isHighRisk(arg(risky)));
        for (String safe : new String[] {"list", "ui_tree", "activate", "maximize"})
            assertFalse(safe, t.isHighRisk(arg(safe)));
        assertTrue(t.isReadOnly(arg("list")));
        assertTrue("ui_tree 只读：计划回合和意图守卫放行", t.isReadOnly(arg("ui_tree")));
        for (String writes : new String[] {"click_control", "ui_invoke", "ui_set_value", "activate", "close"})
            assertFalse(writes, t.isReadOnly(arg(writes)));
        JsonObject click = arg("click_control");
        click.addProperty("ref", "@c3");
        assertEquals("点击窗口里的控件 @c3", t.riskDetail(click));
        JsonObject invoke = arg("ui_invoke");
        invoke.addProperty("ref", "@c3");
        assertEquals("调用窗口里的控件 @c3", t.riskDetail(invoke));
        JsonObject set = arg("ui_set_value");
        set.addProperty("ref", "@c3");
        assertEquals("给窗口里的控件 @c3 填入文本", t.riskDetail(set));
        assertTrue(t.description().contains("action=ui_tree") && t.description().contains("click_control"));
        JsonObject props = t.schema().getAsJsonObject("properties");
        for (String k : new String[] {"ref", "observationId", "value", "title", "hwnd"}) assertTrue(k, props.has(k));
        for (String k : new String[] {"depth", "maxControls", "x"})
            assertEquals(k, "integer", props.getAsJsonObject(k).get("type").getAsString());
    }

    // ---- 与审计包装器配合 ----

    @Test public void theAuditorKeepsTheObservationUiTreeProducedButStillInvalidatesAfterOtherActions() throws Exception {
        tool(1.0);
        Tool audited = new ComputerUseAuditor(tool, new ComputerUseConfig(), session);
        assertTrue(audited.execute(treeArgs()).ok);
        String id = tool.tree().observationId;
        assertNull("ui_tree 之后的观察必须还有效，否则 click_control 永远用不了", session.validate(session.observation(id)));
        JsonObject click = arg("click_control");
        click.addProperty("ref", "@c2");
        click.addProperty("observationId", id);
        assertTrue(audited.execute(click).ok);
        assertEquals(1, clicker.clicks.size());
        assertNotNull("点击之后观察照旧作废", session.validate(session.observation(id)));
        assertTrue(audited.isReadOnly(treeArgs()));
        assertFalse(audited.isReadOnly(click));
        assertTrue(audited.isHighRisk(click));
    }

    @Test public void aFailedUiTreeStillInvalidatesTheOldObservation() throws Exception {
        tool(1.0);
        String before = session.observe(new java.awt.Rectangle(0, 0, 10, 10), 1.0).id;
        bridge.tree = "E\tboom\nZ\n";
        ComputerUseAuditor audited = new ComputerUseAuditor(tool, new ComputerUseConfig(), session);
        assertFalse(audited.execute(treeArgs()).ok);
        assertNotNull("失败的 ui_tree 什么都没产出：旧观察照旧作废，保守处理", session.validate(session.observation(before)));
    }

    @Test public void pruningIsOptInAndNeverRenumbersTheRemainingRefs() {
        tool(2);
        // 被剪的目标换成真正的无名无交互布局容器；传统 Win32 编辑框（Pane + Edit + 空名 + 无 Pattern）不能被误剪
        bridge.tree = ROOT + "\n" + EDIT + "\n" + BUTTON + "\n"
                + "C\t4\t1\t42.4\t\t50033\tPane\t\t\t250\t500\t400\t100\tTrue\tFalse\t\t0\nS\t4\t0\nZ\n";
        JsonObject args = treeArgs(); args.addProperty("prune", true);
        ToolResult result = tool.execute(args);
        assertTrue(result.output, result.ok);
        assertTrue("传统 Win32 编辑框不能被剪枝误剪", result.output.contains("@c2 Pane 「」 类=Edit"));
        assertFalse("真正的无名无交互 Pane 被剪掉", result.output.contains("@c4 "));
        assertTrue("原引用保持不变", result.output.contains("@c3 "));
        assertTrue("头部说明显示数量 / 总数 / 已剪枝数量", result.output.contains("prune=true 显示 3 / 共 4 个，已剪枝 1 个"));
        assertNotNull(tool.tree().find("@c2"));
        assertNotNull(tool.tree().find("@c3"));
        assertEquals("保持原编号不重排", "@c2", tool.tree().find("@c2").ref);
        assertEquals("保持原编号不重排", "@c3", tool.tree().find("@c3").ref);
        assertNull(tool.tree().find("@c4"));
    }

    @Test public void thePluginSharesOneSessionBetweenScreenMouseAndWindow() {
        com.minion.core.tools.plugin.ComputerUsePlugin plugin =
                new com.minion.core.tools.plugin.ComputerUsePlugin(new ComputerUseConfig(), () -> { });
        List<Tool> tools = plugin.createTools(new com.minion.core.tools.plugin.ToolContext(null, null, null, null));
        List<String> names = new ArrayList<String>();
        for (Tool t : tools) names.add(t.name());
        assertEquals(Arrays.asList("Screen", "Mouse", "Keyboard", "Clipboard", "Window", "ComputerControl", "ComputerBatch", "LaunchApp"), names);
        Tool window = tools.get(4);
        assertTrue(window.isHighRisk(arg("click_control")));
        assertTrue(window.isReadOnly(arg("ui_tree")));
        assertTrue(tools.get(0).isReadOnly(arg("screenshot")));
        assertEquals(8, plugin.createTools(new com.minion.core.tools.plugin.ToolContext(null, null, null, null)).size());
    }
}
