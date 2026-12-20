package com.minion.core.tools.computeruse;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * ScreenTool 的窗口截图激活分支：按 ActivateStatus 给出明确失败信息，假死 / 失效窗口不进入延迟与截图；
 * activate 参数走 ToolArguments.bool，传 null / 字符串 / 对象不抛类型异常。Win32 调用由钩子注入。
 */
public class ScreenToolActivateTest {
    private static final long HANDLE = 0x3333L;
    private static final Pointer HWND = new Pointer(HANDLE);

    private static Win32Gui.WindowInfo window() {
        return new Win32Gui.WindowInfo(HWND, "业务系统", 4242, 0, 0, 1, 1);
    }

    private static JsonObject screenshotArgs() {
        JsonObject o = new JsonObject();
        o.addProperty("action", "screenshot");
        o.addProperty("hwnd", "0x3333");
        return o;
    }

    private ScreenTool tool(Win32Gui.ActivateStatus status, AtomicInteger activatorCalls) {
        ScreenTool tool = new ScreenTool(new ComputerUseConfig());
        tool.byHandle = handle -> handle == HANDLE ? window() : null;
        tool.activator = w -> {
            activatorCalls.incrementAndGet();
            return status;
        };
        return tool;
    }

    @Test public void hungWindowActivationFailsClearlyWithoutCapturing() {
        AtomicInteger calls = new AtomicInteger();
        JsonObject args = screenshotArgs();
        args.addProperty("activate", true);
        ToolResult result = tool(Win32Gui.ActivateStatus.HUNG, calls).execute(args);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("假死") || result.output.contains("无响应"));
        assertTrue(result.output, result.output.contains("未继续截图"));
        assertEquals(1, calls.get());
        assertNull("激活失败不能返回截图", result.images);
    }

    @Test public void invalidWindowActivationFailsClearlyWithoutCapturing() {
        AtomicInteger calls = new AtomicInteger();
        JsonObject args = screenshotArgs();
        args.addProperty("activate", true);
        ToolResult result = tool(Win32Gui.ActivateStatus.INVALID_WINDOW, calls).execute(args);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("窗口已关闭或句柄失效"));
        assertTrue(result.output, result.output.contains("未继续截图"));
        assertEquals(1, calls.get());
        assertNull(result.images);
    }

    @Test public void foregroundLockedKeepsTheGenericActivationFailureMessage() {
        AtomicInteger calls = new AtomicInteger();
        JsonObject args = screenshotArgs();
        args.addProperty("activate", true);
        ToolResult result = tool(Win32Gui.ActivateStatus.FOREGROUND_LOCKED, calls).execute(args);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("目标窗口激活失败，未继续截图"));
        assertNull(result.images);
    }

    @Test public void oddActivateArgumentTypesDoNotThrowTypeExceptions() {
        AtomicInteger calls = new AtomicInteger();
        JsonObject nullActivate = screenshotArgs();
        nullActivate.add("activate", JsonNull.INSTANCE);
        JsonObject stringFalse = screenshotArgs();
        stringFalse.addProperty("activate", "false");
        JsonObject objectActivate = screenshotArgs();
        objectActivate.add("activate", new JsonObject());
        JsonObject arrayActivate = screenshotArgs();
        arrayActivate.add("activate", new com.google.gson.JsonArray());
        ScreenTool tool = tool(Win32Gui.ActivateStatus.FOREGROUND_LOCKED, calls);
        for (JsonObject args : new JsonObject[]{nullActivate, stringFalse, objectActivate, arrayActivate}) {
            assertTrue("这些值都按 false 处理", tool.isReadOnly(args));
        }
        for (JsonObject args : new JsonObject[]{nullActivate, stringFalse, objectActivate, arrayActivate}) {
            ToolResult result = tool.execute(args);
            assertFalse("非法类型按 false 处理，不走激活分支也不抛类型异常：" + result.output,
                    result.output.contains("UnsupportedOperationException") || result.output.contains("激活失败"));
        }
        assertEquals("activate 按 false 处理时不调用激活", 0, calls.get());
    }

    @Test public void activateTrueOnInvalidHwndStillFailsBeforeActivation() {
        AtomicInteger calls = new AtomicInteger();
        ScreenTool tool = tool(Win32Gui.ActivateStatus.OK, calls);
        JsonObject args = screenshotArgs();
        args.addProperty("hwnd", "0xdeadbeef");
        args.addProperty("activate", true);
        ToolResult result = tool.execute(args);
        assertFalse(result.ok);
        assertTrue(result.output, result.output.contains("有效的顶层窗口"));
        assertEquals(0, calls.get());
    }
}
