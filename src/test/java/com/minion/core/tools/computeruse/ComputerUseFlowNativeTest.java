package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.ToolResult;
import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

import static org.junit.Assert.*;

public class ComputerUseFlowNativeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Process notepad;
    @After public void cleanup() { if (notepad != null) ProcessCleanup.terminate(notepad); }

    @Test public void chineseTextCanBeWrittenSavedAndReadBack() throws Exception {
        Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
        Assume.assumeTrue(!"false".equalsIgnoreCase(System.getProperty("minion.nativeTests")));
        Assume.assumeFalse(GraphicsEnvironment.isHeadless());
        Assume.assumeTrue(Win32Gui.available());
        File file = tmp.newFile("flow.txt");
        Files.write(file.toPath(), new byte[0]);
        notepad = new ProcessBuilder("notepad.exe", file.getAbsolutePath()).start();
        long pid = ProcessCleanup.pidOf(notepad);
        Win32Gui.WindowInfo target = null;
        long findEnd = System.currentTimeMillis() + 15000;
        while (target == null && System.currentTimeMillis() < findEnd) {
            for (Win32Gui.WindowInfo candidate : Win32Gui.visibleWindows()) if (candidate.pid == pid && candidate.w > 100) target = candidate;
            if (target == null) Thread.sleep(150);
        }
        assertNotNull(target);
        ComputerUseSession session = new ComputerUseSession();
        WindowTool window = new WindowTool(session, new UiaBridge());
        JsonObject treeArgs = new JsonObject(); treeArgs.addProperty("action", "ui_tree");
        treeArgs.addProperty("hwnd", Long.toString(com.sun.jna.Pointer.nativeValue(target.hwnd)));
        ToolResult tree = null;
        long end = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < end) {
            tree = window.execute(treeArgs);
            if (tree.ok) break;
            Thread.sleep(200);
        }
        assertNotNull(tree); assertTrue(tree.output, tree.ok);
        WindowTool.Entry editor = null;
        for (WindowTool.Entry entry : window.tree().entries)
            if (entry.control != null && "Edit".equalsIgnoreCase(entry.control.className)) { editor = entry; break; }
        assertNotNull(editor);
        JsonObject set = new JsonObject(); set.addProperty("action", "ui_set_value");
        set.addProperty("observationId", window.tree().observationId); set.addProperty("ref", editor.ref);
        set.addProperty("value", "中文😀 第一行\r\n第二行");
        ToolResult written = window.execute(set);
        assertTrue(written.output, written.ok);
        // 记事本的窗口刚出来时标题是「无标题 - 记事本」，加载完文件才改成文件名：上面找到窗口时记下的标题这时已经不对了，按句柄取现在的
        Win32Gui.WindowInfo titled = Win32Gui.topLevelWindow(com.sun.jna.Pointer.nativeValue(target.hwnd));
        JsonObject activate = new JsonObject(); activate.addProperty("action", "activate");
        activate.addProperty("title", titled != null ? titled.title : target.title);
        ToolResult activated = window.execute(activate);
        assertTrue(activated.output, activated.ok);
        String inputTarget = session.inputTarget().id;
        JsonObject save = new JsonObject(); save.addProperty("action", "pressKey"); save.addProperty("key", "ctrl+s");
        save.addProperty("inputTargetId", inputTarget);
        ToolResult saved = new KeyboardTool(new AwtClipboard(), 120, session).execute(save);
        assertTrue(saved.output, saved.ok);
        end = System.currentTimeMillis() + 5000;
        String text = "";
        while (System.currentTimeMillis() < end) {
            text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            if (text.contains("中文")) break;
            Thread.sleep(100);
        }
        assertTrue(text, text.contains("中文😀 第一行"));
        assertTrue(text, text.contains("第二行"));
    }
}
