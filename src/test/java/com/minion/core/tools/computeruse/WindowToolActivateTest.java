package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.*;

/**
 * WindowTool 的 activate 分支按 Win32Gui.ActivateStatus 区分失败：假死 / 失效 / 不支持 / 前台锁定文案明确，
 * 假死与失效等「窗口不可用」状态返回 noSideEffect 且绝不签发 inputTargetId。Win32 调用由 activator 替身注入。
 */
public class WindowToolActivateTest {
    private static final Pointer HWND = new Pointer(0x2222);

    private static Win32Gui.WindowInfo window() {
        return new Win32Gui.WindowInfo(HWND, "业务系统", 4242, 10, 10, 800, 600);
    }

    private static JsonObject activateArgs() {
        JsonObject o = new JsonObject();
        o.addProperty("action", "activate");
        o.addProperty("title", "业务系统");
        return o;
    }

    private WindowTool tool(Win32Gui.ActivateStatus status, ComputerUseSession session) {
        WindowTool tool = new WindowTool(session, new UiaBridge(), new WindowTool.Clicker() {
            @Override public void click(int x, int y) { }
        });
        tool.windows = title -> Collections.singletonList(window());
        tool.activator = w -> status;
        return tool;
    }

    @Test public void okActivationBindsAndReturnsInputTargetId() {
        ComputerUseSession session = new ComputerUseSession();
        ToolResult result = tool(Win32Gui.ActivateStatus.OK, session).execute(activateArgs());
        assertTrue(result.output, result.ok);
        assertTrue(result.output, result.output.contains("已激活窗口：业务系统"));
        assertTrue(result.output, result.output.contains("inputTargetId=input-"));
        assertEquals("成功激活会签发 inputTargetId", session.currentInputTargetId(), inputIdOf(result.output));
    }

    private static String inputIdOf(String output) {
        int at = output.indexOf("inputTargetId=");
        assertTrue(output, at >= 0);
        int end = output.indexOf('；', at);
        return output.substring(at + "inputTargetId=".length(), end < 0 ? output.length() : end);
    }

    @Test public void hungWindowActivationFailsWithoutSigningInputTarget() {
        ComputerUseSession session = new ComputerUseSession();
        String before = session.currentInputTargetId();
        ToolResult result = tool(Win32Gui.ActivateStatus.HUNG, session).execute(activateArgs());
        assertFalse(result.ok);
        assertTrue("假死要明确报无响应/假死：" + result.output, result.output.contains("无响应") || result.output.contains("假死"));
        assertTrue("假死未执行激活，应无副作用", result.noSideEffect);
        assertFalse("不能签发 inputTargetId", result.output.contains("inputTargetId="));
        assertEquals(before, session.currentInputTargetId());
    }

    @Test public void invalidAndUnavailableWindowsFailWithoutSideEffects() {
        ToolResult invalid = tool(Win32Gui.ActivateStatus.INVALID_WINDOW, new ComputerUseSession()).execute(activateArgs());
        assertFalse(invalid.ok);
        assertTrue(invalid.output, invalid.output.contains("窗口已关闭或句柄失效"));
        assertTrue(invalid.noSideEffect);
        assertFalse(invalid.output.contains("inputTargetId="));
        ToolResult unavailable = tool(Win32Gui.ActivateStatus.UNAVAILABLE, new ComputerUseSession()).execute(activateArgs());
        assertFalse(unavailable.ok);
        assertTrue(unavailable.output, unavailable.output.contains("不支持 Win32 窗口控制"));
        assertTrue(unavailable.noSideEffect);
        assertFalse(unavailable.output.contains("inputTargetId="));
    }

    @Test public void foregroundLockedIsAnOrdinaryFailureThatDoesNotSignInputTarget() {
        ComputerUseSession session = new ComputerUseSession();
        String before = session.currentInputTargetId();
        ToolResult result = tool(Win32Gui.ActivateStatus.FOREGROUND_LOCKED, session).execute(activateArgs());
        assertFalse(result.ok);
        assertTrue("前台锁定文案要说明可重试/点任务栏：" + result.output, result.output.contains("前台锁定"));
        assertFalse("前台锁定不是 noSideEffect 语义，但同样不能签发 inputTargetId", result.output.contains("inputTargetId="));
        assertEquals(before, session.currentInputTargetId());
    }
}
