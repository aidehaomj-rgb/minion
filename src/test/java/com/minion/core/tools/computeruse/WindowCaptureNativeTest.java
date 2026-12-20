package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ProcessCleanup;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.util.Locale;

import static org.junit.Assert.*;

public class WindowCaptureNativeTest {
    private Process notepad;
    @After public void cleanup() { if (notepad != null) ProcessCleanup.terminate(notepad); }

    @Test public void printWindowOrFallbackProducesAUsableObservation() throws Exception {
        Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
        Assume.assumeTrue(!"false".equalsIgnoreCase(System.getProperty("minion.nativeTests")));
        Assume.assumeFalse(GraphicsEnvironment.isHeadless());
        Assume.assumeTrue(Win32Gui.available());
        // 窗口矩形跟着本进程的 DPI 感知走：图形环境还没初始化的进程里是逻辑像素，而截出来的是物理像素。全量里排在前面的用例已经把它
        // 初始化过了，单独跑这个类时没有——先取一次默认屏幕设备把两边放到同一种像素上（只动夹具，断言不变）
        GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
        notepad = new ProcessBuilder("notepad.exe").start();
        long pid = ProcessCleanup.pidOf(notepad);
        Win32Gui.WindowInfo window = null;
        long end = System.currentTimeMillis() + 15000;
        while (window == null && System.currentTimeMillis() < end) {
            for (Win32Gui.WindowInfo candidate : Win32Gui.visibleWindows()) if (candidate.pid == pid && candidate.w > 100) window = candidate;
            if (window == null) Thread.sleep(150);
        }
        Assume.assumeTrue("记事本没有出现", window != null);
        JsonObject args = new JsonObject(); args.addProperty("action", "screenshot");
        args.addProperty("hwnd", Long.toString(Pointer.nativeValue(window.hwnd))); args.addProperty("activate", true);
        ToolResult result = new ScreenTool(new ComputerUseConfig()).execute(args);
        assertTrue(result.output, result.ok);
        assertEquals(1, result.images.size());
        assertTrue(result.output.contains("observationId="));
        assertTrue(result.output.contains("PrintWindow") || result.output.contains("屏幕区域兜底"));
        BufferedImage direct = Win32WindowCapture.capture(window.hwnd);
        if (direct != null) {
            assertEquals(window.w, direct.getWidth()); assertEquals(window.h, direct.getHeight());
            assertFalse(Win32WindowCapture.mostlyBlack(direct));
        }
    }

    @Test public void blackFrameDetectionDoesNotRejectEveryDarkPixel() {
        BufferedImage black = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        assertTrue(Win32WindowCapture.mostlyBlack(black));
        black.setRGB(5, 5, 0x202020);
        assertFalse(Win32WindowCapture.mostlyBlack(black));
    }
}
