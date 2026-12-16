package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import java.awt.GraphicsEnvironment;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;

/**
 * W12 验收（开发说明原话）：Windows 原生测试——对 notepad.exe（记事本）执行 ui_tree 发现编辑区与菜单控件并安全完成定位。
 * <p>会真的启动一个记事本窗口，只在 Windows 且有桌面时运行；没有记事本或起不了窗口时跳过。
 * -Dminion.nativeTests=false 可以整体关掉。全程不移动鼠标、不发按键：点击由只记录坐标的替身接住，
 * 写值走 UIA 的 ValuePattern 或 WM_SETTEXT，都不需要焦点。
 */
public class ComputerUseUiaNativeTest {
    private Process notepad;
    private Win32Gui.WindowInfo window;

    @After public void closeNotepad() {
        if (notepad != null) {
            ProcessCleanup.terminate(notepad);   // 写过内容，直接结束：不给“是否保存”对话框留机会
            notepad = null;
        }
    }

    private void notepadOnDesktop() throws Exception {
        Assume.assumeTrue("只在 Windows 上运行", System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
        Assume.assumeTrue("显式关闭原生测试：-Dminion.nativeTests=false",
                !"false".equalsIgnoreCase(System.getProperty("minion.nativeTests")));
        Assume.assumeTrue(Win32Gui.available());
        Assume.assumeFalse("没有桌面会话", GraphicsEnvironment.isHeadless());
        Assume.assumeTrue("没有可用的 Windows PowerShell（UIA 桥依赖它）", UiaBridge.powershellPath().endsWith("powershell.exe"));
        try {
            notepad = new ProcessBuilder("notepad.exe").redirectErrorStream(true).start();
        } catch (java.io.IOException missing) {
            Assume.assumeTrue("这台机器没有 notepad.exe", false);
        }
        long pid = ProcessCleanup.pidOf(notepad);
        long until = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < until) {
            for (Win32Gui.WindowInfo w : Win32Gui.visibleWindows())
                if (w.pid == pid && !w.title.isEmpty() && w.w > 100) window = w;
            if (window != null) {
                // 新起的记事本不一定在最前面：它的窗口被别的窗口压住时（2026-12-17 一遍全量里是「Chrome Legacy Window」），
                // 编辑区中心点的命中检查就会失败——产品是对的，控件确实被挡住了。这几项用例要的只是“这个窗口没有被挡”，
                // 所以把它置顶：不抢前台、不动位置大小（能力补齐 WP10；以前登记的“全量里偶发红”就是这个原因）
                assertTrue("记事本窗口置顶失败", Win32Gui.alwaysOnTop(window, true));
                return;
            }
            Thread.sleep(200);
        }
        Assume.assumeTrue("桌面不可交互，记事本窗口没有出现", window != null);
    }

    private final List<int[]> clicks = new ArrayList<int[]>();
    private final ComputerUseSession session = new ComputerUseSession();
    private final WindowTool tool = new WindowTool(session, new UiaBridge(), new WindowTool.Clicker() {
        @Override public void click(int x, int y) { clicks.add(new int[] {x, y}); }
    });

    private JsonObject uiTree() {
        JsonObject o = new JsonObject();
        o.addProperty("action", "ui_tree");
        o.addProperty("hwnd", Long.toString(Pointer.nativeValue(window.hwnd)));
        return o;
    }

    private JsonObject control(String action, String ref) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        o.addProperty("ref", ref);
        o.addProperty("observationId", tool.tree().observationId);
        return o;
    }

    private static WindowTool.Entry editorOf(WindowTool.Tree t) {
        for (WindowTool.Entry e : t.entries)
            if (e.control != null && "Edit".equalsIgnoreCase(e.control.className)) return e;
        return null;
    }

    private static List<WindowTool.Entry> menuOf(WindowTool.Tree t) {
        List<WindowTool.Entry> out = new ArrayList<WindowTool.Entry>();
        for (WindowTool.Entry e : t.entries) if ("MenuItem".equals(e.type())) out.add(e);
        return out;
    }

    /** 点或矩形是否落在窗口里（允许 DPI 换算带来的 2 像素舍入）。 */
    private static boolean inside(Win32Gui.WindowInfo w, int x, int y, int width, int height) {
        return x >= w.x - 2 && y >= w.y - 2 && x + width <= w.x + w.w + 2 && y + height <= w.y + w.h + 2;
    }

    private String lastOutput;

    private WindowTool.Tree readTree() {
        ToolResult r = tool.execute(uiTree());
        assertTrue("ui_tree 失败: " + r.output, r.ok);
        assertTrue(r.output, r.output.startsWith("控件树：窗口「"));
        lastOutput = r.output;
        return tool.tree();
    }

    @Test public void notepadTreeListsTheEditorAndTheMenuThenLocatesTheEditorWithoutClicking() throws Exception {
        notepadOnDesktop();
        WindowTool.Tree t = readTree();
        String out = lastOutput;
        WindowTool.Entry editor = editorOf(t);
        assertNotNull("ui_tree 没有列出编辑区: " + out, editor);
        List<WindowTool.Entry> menu = menuOf(t);
        assertTrue("ui_tree 没有列出菜单控件: " + out, menu.size() >= 3);
        assertTrue(out, out.contains(editor.ref + " ") && out.contains("类=Edit"));
        for (WindowTool.Entry item : menu) assertTrue(out, out.contains(item.ref + " MenuItem"));
        assertTrue("控件编号是连续的 @c1..@cN", t.entries.size() == menu.size() + t.uiaCount);

        Win32Gui.WindowInfo current = Win32Gui.topLevelWindow(t.handle);
        assertNotNull(current);
        WindowTool.Entry root = t.entries.get(0);
        assertEquals("UIA 报的窗口标题应与本进程读到的一致：脚本经自建 UTF-8 writer 输出，全程中文不乱码",
                window.title, root.control.name);
        assertEquals(50032, root.control.typeId);
        assertTrue("UIA 的窗口宽度与本进程看到的对不上，坐标不可信: " + out, t.coordsTrusted);
        int[] er = editor.rect;
        assertTrue("换算后编辑区矩形 " + er[0] + "," + er[1] + " " + er[2] + "x" + er[3] + " 应落在窗口矩形 "
                + current.x + "," + current.y + " " + current.w + "x" + current.h + " 里", inside(current, er[0], er[1], er[2], er[3]));
        assertTrue(er[2] > 50 && er[3] > 50);
        for (WindowTool.Entry item : menu) {
            int[] mr = item.rect;
            assertTrue("菜单项矩形应落在窗口里: " + item.ref + " " + mr[0] + "," + mr[1] + " " + mr[2] + "x" + mr[3],
                    inside(current, mr[0], mr[1], mr[2], mr[3]));
            assertTrue("菜单栏在窗口上部", mr[1] < current.y + current.h / 2);
        }

        // 安全完成定位：重新找到编辑区、算中心点、做命中检查，最后把换算后的屏幕坐标交给点击替身（不真点）
        ToolResult located = tool.execute(control("click_control", editor.ref));
        assertTrue("定位编辑区失败: " + located.output, located.ok);
        assertEquals(1, clicks.size());
        int[] p = clicks.get(0);
        assertTrue("换算后的点击位置 " + p[0] + "," + p[1] + " 应落在编辑区 " + er[0] + "," + er[1] + " " + er[2] + "x" + er[3] + " 里",
                p[0] >= er[0] && p[0] < er[0] + er[2] && p[1] >= er[1] && p[1] < er[1] + er[3]);
        assertTrue("且真的在记事本窗口上（WindowFromPoint），不是别的窗口",
                Win32Gui.pointBelongsTo(p[0], p[1], new Pointer(t.handle)));
        assertTrue(located.output, located.output.contains("屏幕坐标 " + p[0] + "," + p[1]));
        assertTrue("定位过一次之后观察作废", tool.execute(control("click_control", editor.ref)).output.contains("Window(action=ui_tree)"));

        // 菜单项的定位走 Win32 直读，不需要 PowerShell
        t = readTree();
        WindowTool.Entry item = menuOf(t).get(0);
        ToolResult menuLocated = tool.execute(control("click_control", item.ref));
        assertTrue("定位菜单项失败: " + menuLocated.output, menuLocated.ok);
        int[] mp = clicks.get(1);
        assertTrue(Win32Gui.pointBelongsTo(mp[0], mp[1], new Pointer(t.handle)));
        assertTrue(menuLocated.output, menuLocated.output.contains("已点击 " + item.ref + "「" + item.name() + "」"));
        assertEquals(2, clicks.size());
    }

    @Test public void uiSetValueReachesTheRealEditorAndReadsBack() throws Exception {
        notepadOnDesktop();
        WindowTool.Tree t = readTree();
        WindowTool.Entry editor = editorOf(t);
        assertNotNull(editor);
        String value = "minion uia 测试\r\n第二行 second line";
        JsonObject set = control("ui_set_value", editor.ref);
        set.addProperty("value", value);
        ToolResult r = tool.execute(set);
        assertTrue("ui_set_value 失败: " + r.output, r.ok);
        // 不看工具自己的回读：直接向记事本的编辑区控件要文字
        Pointer edit = Win32Gui.childWindow(new Pointer(t.handle), null, "Edit");
        assertNotNull("按类名找不到记事本的编辑区子窗口", edit);
        String text = Win32Gui.controlText(edit);
        assertTrue("编辑区里读到的是「" + text + "」", text.contains("minion uia 测试") && text.contains("second line"));
        assertTrue("读回的必须与写入的完全一样：多一个字符都说明字符串没有正确结尾（早期版本在这里读回了一串乱码）",
                value.equals(text) || value.replace("\r\n", "\n").equals(text));
        assertTrue(r.output, r.output.contains("当前值=「") || r.output.contains("ValuePattern"));
        assertTrue("再对同一棵树操作应当被拒：观察已经用掉", !tool.execute(control("click_control", editor.ref)).ok);
    }

    @Test public void aStaleRefIsRefusedBeforeAnythingReachesNotepad() throws Exception {
        notepadOnDesktop();
        readTree();
        JsonObject forged = new JsonObject();
        forged.addProperty("action", "ui_set_value");
        forged.addProperty("ref", "@c1");
        forged.addProperty("observationId", "obs-" + System.nanoTime());
        forged.addProperty("value", "不该被写进去");
        ToolResult r = tool.execute(forged);
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("没有对应的控件树"));
        Pointer edit = Win32Gui.childWindow(window.hwnd, null, "Edit");
        if (edit != null) assertFalse(Win32Gui.controlText(edit).contains("不该被写进去"));
    }

    @Test public void theBridgeItselfRejectsAControlWhoseIdentityNoLongerMatches() throws Exception {
        notepadOnDesktop();
        WindowTool.Tree t = readTree();
        WindowTool.Entry editor = editorOf(t);
        assertNotNull(editor);
        UiaBridge bridge = new UiaBridge();
        UiaBridge.Result exact = bridge.run(UiaBridge.Request.act("locate", t.handle, copy(editor.control), null), 30000);
        assertTrue("原样的身份应当定位成功: " + exact.error, exact.complete && exact.error == null);
        assertTrue(exact.inside);
        // 自动化 ID 为空的控件（顶层窗口就是）：空值经环境变量传过去不能被当成“变了”
        WindowTool.Entry root = t.entries.get(0);
        assertEquals("", root.control.automationId);
        UiaBridge.Result rootExact = bridge.run(UiaBridge.Request.act("locate", t.handle, copy(root.control), null), 30000);
        assertTrue("自动化 ID 为空的控件定位失败: " + rootExact.error, rootExact.complete && rootExact.error == null);
        assertTrue(rootExact.inside);
        // 每组只改一项：类名 / 类型 / 自动化 ID
        String[] classes = {"Button", null, null};
        int[] types = {0, 50000, 0};
        String[] ids = {null, null, "no-such-id"};
        for (int i = 0; i < classes.length; i++) {
            UiaBridge.Control suspect = copy(editor.control);
            if (classes[i] != null) suspect.className = classes[i];
            if (types[i] != 0) suspect.typeId = types[i];
            if (ids[i] != null) suspect.automationId = ids[i];
            UiaBridge.Result r = bridge.run(UiaBridge.Request.act("locate", t.handle, suspect, null), 30000);
            assertTrue("第 " + i + " 种不符没有报错就返回了", r.complete);
            assertTrue("身份不符的控件要在动手之前被脚本自己拒掉（第 " + i + " 种）: " + r.error,
                    r.error != null && r.error.startsWith("control changed"));
            assertFalse(r.inside);
        }
        UiaBridge.Control ghost = copy(editor.control);
        ghost.runtimeId = "42.99999999";
        UiaBridge.Result missing = bridge.run(UiaBridge.Request.act("invoke", t.handle, ghost, null), 30000);
        assertTrue("找不到的控件: " + missing.error, missing.complete && missing.error != null
                && missing.error.startsWith("control not found"));
    }

    private static UiaBridge.Control copy(UiaBridge.Control c) {
        UiaBridge.Control n = new UiaBridge.Control();
        n.ref = c.ref; n.depth = c.depth; n.runtimeId = c.runtimeId; n.name = c.name; n.typeId = c.typeId;
        n.controlType = c.controlType; n.automationId = c.automationId; n.className = c.className;
        n.x = c.x; n.y = c.y; n.w = c.w; n.h = c.h; n.enabled = c.enabled; n.offscreen = c.offscreen;
        n.patterns = c.patterns; n.hwnd = c.hwnd;
        return n;
    }

    @Test public void theScaleOnThisMachineIsTheOneNotepadsTwoRectanglesAgreeOn() throws Exception {
        notepadOnDesktop();
        WindowTool.Tree t = readTree();
        UiaBridge.Result raw = new UiaBridge().run(UiaBridge.Request.tree(t.handle, 6, 300), 30000);
        assertTrue(raw.complete && raw.error == null);
        assertFalse(raw.controls.isEmpty());
        double measured = raw.controls.get(0).w / (double) window.w;
        assertEquals("UIA 的物理宽度 ÷ 本进程的逻辑宽度 = screenScale", Win32Gui.screenScale(), measured, 0.02);
        assertTrue("100% 的机器上两者都是 1.0；这台开发机是 200%", measured >= 0.99 && measured <= 8.0);
    }
}
