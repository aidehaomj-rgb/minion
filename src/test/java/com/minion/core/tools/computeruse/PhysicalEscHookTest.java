package com.minion.core.tools.computeruse;

import org.junit.Test;

import static org.junit.Assert.*;

public class PhysicalEscHookTest {
    @Test public void onlyRealEscapeKeyDownTriggers() {
        assertTrue(PhysicalEscHook.physicalEscape(0x100, 0x1B, 0));
        assertTrue(PhysicalEscHook.physicalEscape(0x104, 0x1B, 0));
        assertFalse("SendInput 的 Esc 不能反噬自身", PhysicalEscHook.physicalEscape(0x100, 0x1B, 0x10));
        assertFalse("松开不重复停止", PhysicalEscHook.physicalEscape(0x101, 0x1B, 0));
        assertFalse(PhysicalEscHook.physicalEscape(0x100, 0x0D, 0));
    }

    @Test public void nativeHookInstallsAndUninstalls() throws Exception {
        if (!System.getProperty("os.name", "").toLowerCase().startsWith("windows")) return;
        PhysicalEscHook hook = new PhysicalEscHook(() -> { });
        assertTrue(hook.start());
        long end = System.currentTimeMillis() + 3000;
        while (!hook.installed() && hook.running() && System.currentTimeMillis() < end) Thread.sleep(20);
        assertTrue("Win32 低级键盘钩子的安装/消息循环可用", hook.installed());
        hook.close();
        end = System.currentTimeMillis() + 3000;
        while (hook.installed() && System.currentTimeMillis() < end) Thread.sleep(20);
        assertFalse(hook.installed());
    }

    @Test public void syntheticEscapeDoesNotInvokeTheEmergencyStop() throws Exception {
        if (!System.getProperty("os.name", "").toLowerCase().startsWith("windows") || java.awt.GraphicsEnvironment.isHeadless()) return;
        final java.util.concurrent.atomic.AtomicInteger stopped = new java.util.concurrent.atomic.AtomicInteger();
        PhysicalEscHook hook = new PhysicalEscHook(stopped::incrementAndGet);
        assertTrue(hook.start());
        long end = System.currentTimeMillis() + 3000;
        while (!hook.installed() && hook.running() && System.currentTimeMillis() < end) Thread.sleep(20);
        assertTrue(hook.installed());
        java.awt.Robot robot = new java.awt.Robot();
        robot.keyPress(java.awt.event.KeyEvent.VK_ESCAPE); robot.keyRelease(java.awt.event.KeyEvent.VK_ESCAPE);
        Thread.sleep(300);
        assertEquals("SendInput 产生的是注入事件，不能触发自急停", 0, stopped.get());
        hook.close();
    }

    @Test public void nonWindowsOrUnavailableNativeFailsClosed() {
        PhysicalEscHook hook = new PhysicalEscHook(() -> { throw new AssertionError("未安装钩子不能触发"); });
        if (!System.getProperty("os.name", "").toLowerCase().startsWith("windows")) assertFalse(hook.start());
        hook.close();
        assertFalse(hook.running());
    }
}
