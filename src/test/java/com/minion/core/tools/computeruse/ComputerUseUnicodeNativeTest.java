package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import java.awt.GraphicsEnvironment;
import java.util.Locale;

import static org.junit.Assert.*;

/** 只操作本测试启动的记事本，验证真实 SendInput Unicode 消息链。 */
public class ComputerUseUnicodeNativeTest {
    private Process notepad;

    @After public void cleanup() {
        if (notepad != null) { ProcessCleanup.terminate(notepad); notepad = null; }
    }

    @Test public void chineseAndSurrogatePairsReachTheTargetWithoutUsingClipboard() throws Exception {
        Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
        Assume.assumeFalse(GraphicsEnvironment.isHeadless());
        Assume.assumeTrue(Win32Gui.available());
        notepad = new ProcessBuilder("notepad.exe").start();
        long pid = ProcessCleanup.pidOf(notepad);
        Win32Gui.WindowInfo window = null;
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline && window == null) {
            for (Win32Gui.WindowInfo candidate : Win32Gui.visibleWindows())
                if (candidate.pid == pid && candidate.w > 100) window = candidate;
            if (window == null) Thread.sleep(100);
        }
        assertNotNull("测试记事本窗口未出现", window);
        ComputerUseSession session = new ComputerUseSession();
        WindowTool windows = new WindowTool(session, new UiaBridge());
        JsonObject activate = new JsonObject(); activate.addProperty("action", "activate"); activate.addProperty("title", window.title);
        ToolResult activated = windows.execute(activate);
        assertTrue(activated.output, activated.ok);
        final int[] clipboardCalls = {0};
        ClipboardAccess clipboard = new ClipboardAccess() {
            @Override public String readText() { clipboardCalls[0]++; return null; }
            @Override public void writeText(String text) { clipboardCalls[0]++; }
        };
        KeyboardTool keyboard = new KeyboardTool(clipboard, 120, session);
        String text = "中文Minion\n第二行😀";
        JsonObject type = new JsonObject(); type.addProperty("action", "type"); type.addProperty("text", text);
        type.addProperty("inputTargetId", session.inputTarget().id);
        ToolResult typed = keyboard.execute(type);
        assertTrue(typed.output, typed.ok);
        assertEquals("原生路径不得读写剪贴板", 0, clipboardCalls[0]);
        JsonObject tree = new JsonObject(); tree.addProperty("action", "ui_tree");
        tree.addProperty("hwnd", Long.toString(Pointer.nativeValue(window.hwnd)));
        ToolResult listed = windows.execute(tree);
        assertTrue(listed.output, listed.ok);
        UiaBridge.Control editor = null;
        for (WindowTool.Entry entry : windows.tree().entries)
            if (entry.control != null && "Edit".equalsIgnoreCase(entry.control.className)) { editor = entry.control; break; }
        assertNotNull("找不到记事本编辑区", editor);
        Assume.assumeTrue("当前记事本编辑区没有 Win32 HWND，跳过 WM_GETTEXT 回读", editor.hwnd != 0);
        String actual = Win32Gui.controlText(new Pointer(editor.hwnd));
        assertEquals(text.replace("\n", "\r\n"), actual);
    }
}
