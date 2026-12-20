package com.minion.core.tools.computeruse;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * activate() 只在窗口最小化时才还原（2026-12-20 对标修复）。对已经最大化的窗口，SW_RESTORE 是「还原」：
 * 窗口缩回没最大化时的大小，界面猛跳，之前截图里的坐标也作废。user32 / kernel32 都是只记录调用的替身，不碰真实窗口。
 */
public class Win32GuiActivateTest {
    private static final int SW_SHOW = 5, SW_RESTORE = 9;
    private static final long TARGET = 0x2000;

    private static final class Fake implements InvocationHandler {
        final List<String> calls = new ArrayList<String>();
        boolean iconic, visible = true;
        Pointer foreground = new Pointer(0x1000);
        final Pointer target = new Pointer(TARGET);

        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("IsIconic".equals(name)) return iconic;
            if ("IsWindowVisible".equals(name)) return visible;
            if ("GetForegroundWindow".equals(name)) return foreground;
            if ("ShowWindow".equals(name)) { calls.add("ShowWindow " + args[1]); return Boolean.TRUE; }
            if ("SetForegroundWindow".equals(name)) { calls.add("SetForegroundWindow " + Pointer.nativeValue((Pointer) args[0])); return Boolean.TRUE; }
            if ("GetCurrentThreadId".equals(name)) return 7;
            if ("GetWindowThreadProcessId".equals(name)) { ((IntByReference) args[1]).setValue(42); return 11; }
            if ("AttachThreadInput".equals(name)) { calls.add("AttachThreadInput " + args[2]); return Boolean.TRUE; }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return 0;
            return null;
        }
    }

    private static Win32Gui.User32Lib user32(Fake f) {
        return (Win32Gui.User32Lib) Proxy.newProxyInstance(Win32Gui.User32Lib.class.getClassLoader(),
                new Class<?>[]{Win32Gui.User32Lib.class}, f);
    }

    private static Win32Gui.Kernel32Lib kernel32(Fake f) {
        return (Win32Gui.Kernel32Lib) Proxy.newProxyInstance(Win32Gui.Kernel32Lib.class.getClassLoader(),
                new Class<?>[]{Win32Gui.Kernel32Lib.class}, f);
    }

    private static Win32Gui.WindowInfo window(Fake f) { return new Win32Gui.WindowInfo(f.target, "业务系统", 1, 0, 0, 1920, 1040); }

    private static List<String> shown(Fake f) {
        List<String> out = new ArrayList<String>();
        for (String call : f.calls) if (call.startsWith("ShowWindow")) out.add(call);
        return out;
    }

    private static int count(Fake f, String call) {
        int out = 0;
        for (String one : f.calls) if (one.equals(call)) out++;
        return out;
    }

    @Test public void aMaximizedWindowIsBroughtForwardWithoutBeingRestoredToASmallWindow() {
        Fake f = new Fake();   // 最大化着：没有最小化、看得见
        assertTrue(Win32Gui.activate(window(f), user32(f), kernel32(f)));
        assertEquals("最大化 / 普通大小的窗口不能被 ShowWindow 改大小", Arrays.<String>asList(), shown(f));
        assertTrue(f.calls.contains("SetForegroundWindow " + TARGET));
    }

    @Test public void aMinimizedWindowIsRestoredBeforeItIsActivated() {
        Fake f = new Fake();
        f.iconic = true;
        assertTrue(Win32Gui.activate(window(f), user32(f), kernel32(f)));
        assertEquals(Arrays.asList("ShowWindow " + SW_RESTORE), shown(f));
    }

    @Test public void aHiddenWindowIsShownAsItIs() {
        Fake f = new Fake();
        f.visible = false;
        assertTrue(Win32Gui.activate(window(f), user32(f), kernel32(f)));
        assertEquals("隐藏的窗口显示出来就行，不是还原", Arrays.asList("ShowWindow " + SW_SHOW), shown(f));
    }

    @Test public void theWindowAlreadyInFrontIsLeftAloneAndQueuesAreDetachedAsOftenAsAttached() {
        Fake front = new Fake();
        front.foreground = front.target;
        assertTrue(Win32Gui.activate(window(front), user32(front), kernel32(front)));
        assertEquals("已经在前台的窗口什么都不用做", Arrays.<String>asList(), front.calls);
        Fake other = new Fake();
        assertTrue(Win32Gui.activate(window(other), user32(other), kernel32(other)));
        assertEquals("输入队列绑定了两次就要解绑两次", 2, count(other, "AttachThreadInput true"));
        assertEquals(2, count(other, "AttachThreadInput false"));
    }
}
