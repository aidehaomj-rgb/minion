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
        boolean iconic, visible = true, valid = true;
        Pointer foreground = new Pointer(0x1000);
        final Pointer target = new Pointer(TARGET);

        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("IsIconic".equals(name)) return iconic;
            if ("IsWindowVisible".equals(name)) return visible;
            if ("IsWindow".equals(name)) return valid;
            if ("GetForegroundWindow".equals(name)) return foreground;
            if ("ShowWindow".equals(name)) { calls.add("ShowWindow " + args[1]); return Boolean.TRUE; }
            if ("SetForegroundWindow".equals(name)) { calls.add("SetForegroundWindow " + Pointer.nativeValue((Pointer) args[0])); return Boolean.TRUE; }
            if ("GetCurrentThreadId".equals(name)) return 7;
            if ("GetWindowThreadProcessId".equals(name)) { ((IntByReference) args[1]).setValue(42); return args[0] != null && Pointer.nativeValue((Pointer) args[0]) == TARGET ? 12 : 11; }
            if ("AttachThreadInput".equals(name)) { calls.add("AttachThreadInput " + args[2]); return Boolean.TRUE; }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return 0;
            return null;
        }
    }

    private static Win32Gui.User32Lib user32(InvocationHandler f) {
        return (Win32Gui.User32Lib) Proxy.newProxyInstance(Win32Gui.User32Lib.class.getClassLoader(),
                new Class<?>[]{Win32Gui.User32Lib.class}, f);
    }

    private static Win32Gui.Kernel32Lib kernel32(InvocationHandler f) {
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

    /** 可编程替身：假死 / 无效句柄 / 提层失败 / 线程号 / 绑定与解绑抛异常都能控制 */
    private static final class Scripted implements InvocationHandler {
        final List<String> calls = new ArrayList<String>();
        final Pointer target = new Pointer(TARGET);
        Pointer fg = new Pointer(0x1000);
        boolean valid = true, hungTarget, hungFg, iconic, visible = true, bring = true, foreground = true;
        boolean failSecondAttach, failFirstDetach;
        int thisThread = 7, fgThread = 11, targetThread = 12, trueAttaches, falseAttaches;

        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("IsWindow".equals(name)) { calls.add("IsWindow"); return valid; }
            if ("IsHungAppWindow".equals(name)) {
                Pointer p = (Pointer) args[0];
                calls.add("IsHungAppWindow " + Pointer.nativeValue(p));
                return p.equals(target) ? hungTarget : hungFg;
            }
            if ("IsIconic".equals(name)) return iconic;
            if ("IsWindowVisible".equals(name)) return visible;
            if ("GetForegroundWindow".equals(name)) { calls.add("GetForegroundWindow"); return fg; }
            if ("GetCurrentThreadId".equals(name)) return thisThread;
            if ("GetWindowThreadProcessId".equals(name)) {
                ((IntByReference) args[1]).setValue(42);
                return ((Pointer) args[0]).equals(target) ? targetThread : fgThread;
            }
            if ("AttachThreadInput".equals(name)) {
                int from = (Integer) args[0], to = (Integer) args[1];
                boolean on = Boolean.TRUE.equals(args[2]);
                calls.add("AttachThreadInput " + from + "->" + to + " " + on);
                if (on) {
                    trueAttaches++;
                    if (failSecondAttach && trueAttaches == 2) throw new IllegalStateException("attach boom");
                } else {
                    falseAttaches++;
                    if (failFirstDetach && falseAttaches == 1) throw new IllegalStateException("detach boom");
                }
                return Boolean.TRUE;
            }
            if ("ShowWindow".equals(name)) { calls.add("ShowWindow " + args[1]); return Boolean.TRUE; }
            if ("BringWindowToTop".equals(name)) { calls.add("BringWindowToTop " + Pointer.nativeValue((Pointer) args[0])); return bring; }
            if ("SetForegroundWindow".equals(name)) { calls.add("SetForegroundWindow " + Pointer.nativeValue((Pointer) args[0])); return foreground; }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return 0;
            return null;
        }

        boolean sideEffectCalled() {
            for (String one : calls)
                if (one.startsWith("AttachThreadInput") || one.startsWith("ShowWindow") || one.startsWith("BringWindowToTop")
                        || one.startsWith("SetForegroundWindow")) return true;
            return false;
        }
    }

    private static Win32Gui.WindowInfo window(Scripted f) { return new Win32Gui.WindowInfo(f.target, "业务系统", 1, 0, 0, 1920, 1040); }

    @Test public void hungTargetWindowFailsFastBeforeAttachAndShowWindow() {
        Scripted hung = new Scripted();
        hung.hungTarget = true;
        assertEquals(Win32Gui.ActivateStatus.HUNG, Win32Gui.activateWithStatus(window(hung), user32(hung), kernel32(hung)));
        assertFalse(Win32Gui.activate(window(hung), user32(hung), kernel32(hung)));
        assertFalse("假死窗口即使不在前台也不能做任何副作用调用", hung.sideEffectCalled());
        Scripted already = new Scripted();
        already.hungTarget = true; already.hungFg = true; already.fg = already.target; // 目标已在前台也假死
        assertEquals("目标已在前台但假死也必须失败，不能走 ALREADY_FOREGROUND 早退",
                Win32Gui.ActivateStatus.HUNG, Win32Gui.activateWithStatus(window(already), user32(already), kernel32(already)));
        assertFalse("假死检查必须在 GetForegroundWindow 之前完成：" + already.calls,
                already.calls.contains("GetForegroundWindow"));
        assertFalse(already.sideEffectCalled());
        Scripted iconicHung = new Scripted();
        iconicHung.hungTarget = true; iconicHung.iconic = true;
        assertEquals(Win32Gui.ActivateStatus.HUNG, Win32Gui.activateWithStatus(window(iconicHung), user32(iconicHung), kernel32(iconicHung)));
        assertFalse("最小化且假死也不能调 ShowWindow(SW_RESTORE)", iconicHung.sideEffectCalled());
    }

    @Test public void hungForegroundWindowSkipsAttachButStillActivatesHealthyTarget() {
        Scripted f = new Scripted();
        f.hungFg = true;
        assertEquals(Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(f), user32(f), kernel32(f)));
        assertEquals("前台窗口假死时不能 AttachThreadInput 到它", 0, f.trueAttaches);
        assertTrue(f.calls.contains("BringWindowToTop " + TARGET));
        assertTrue(f.calls.contains("SetForegroundWindow " + TARGET));
    }

    @Test public void invalidOrNullWindowFailsFast() {
        Scripted f = new Scripted();
        assertEquals(Win32Gui.ActivateStatus.INVALID_WINDOW, Win32Gui.activateWithStatus(null, user32(f), kernel32(f)));
        assertTrue(f.calls.isEmpty());
        assertEquals(Win32Gui.ActivateStatus.INVALID_WINDOW,
                Win32Gui.activateWithStatus(new Win32Gui.WindowInfo(null, "无句柄", 1, 0, 0, 1, 1), user32(f), kernel32(f)));
        assertTrue("空句柄不应调用任何 Win32 副作用", f.calls.isEmpty());
        Scripted gone = new Scripted();
        gone.valid = false;
        assertEquals(Win32Gui.ActivateStatus.INVALID_WINDOW, Win32Gui.activateWithStatus(window(gone), user32(gone), kernel32(gone)));
        assertFalse("已关闭窗口不能继续激活", gone.sideEffectCalled());
        assertFalse("安全包装遇空句柄返回 false 不抛", Win32Gui.isHung(null));
    }

    @Test public void bringWindowToTopRunsBeforeSetForegroundAndFailureIsNonFatal() {
        Scripted f = new Scripted();
        f.iconic = true;
        assertEquals(Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(f), user32(f), kernel32(f)));
        int show = f.calls.indexOf("ShowWindow " + SW_RESTORE);
        int bring = f.calls.indexOf("BringWindowToTop " + TARGET);
        int set = f.calls.indexOf("SetForegroundWindow " + TARGET);
        assertTrue("ShowWindow 要在 BringWindowToTop 之前", show >= 0 && bring > show);
        assertTrue("BringWindowToTop 要在 SetForegroundWindow 之前", set > bring);
        Scripted bringFails = new Scripted();
        bringFails.bring = false;
        assertEquals("提层失败不致命：SetForegroundWindow 成功仍算 OK",
                Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(bringFails), user32(bringFails), kernel32(bringFails)));
        Scripted setFails = new Scripted();
        setFails.foreground = false;
        assertEquals("提层成功不能冒充前台激活成功",
                Win32Gui.ActivateStatus.FOREGROUND_LOCKED, Win32Gui.activateWithStatus(window(setFails), user32(setFails), kernel32(setFails)));
        assertFalse(Win32Gui.activate(window(setFails), user32(setFails), kernel32(setFails)));
    }

    @Test public void sameThreadSkipsSelfAttachAndSecondAttachFailureStillDetachesFirst() {
        Scripted thisIsFg = new Scripted();
        thisIsFg.thisThread = 11;
        assertEquals(Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(thisIsFg), user32(thisIsFg), kernel32(thisIsFg)));
        for (String call : thisIsFg.calls) assertFalse("同线程不能自绑定：" + call, call.equals("AttachThreadInput 11->11 true"));
        assertEquals("只剩 target 绑定一次", 1, thisIsFg.trueAttaches);
        assertEquals(1, thisIsFg.falseAttaches);
        Scripted targetIsFg = new Scripted();
        targetIsFg.targetThread = 11;
        assertEquals(Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(targetIsFg), user32(targetIsFg), kernel32(targetIsFg)));
        assertEquals(1, targetIsFg.trueAttaches);
        assertEquals(1, targetIsFg.falseAttaches);
        Scripted sameThreadTarget = new Scripted();
        sameThreadTarget.thisThread = 12; sameThreadTarget.targetThread = 12; sameThreadTarget.fgThread = 11;
        assertEquals(Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(sameThreadTarget), user32(sameThreadTarget), kernel32(sameThreadTarget)));
        assertEquals("targetThread == thisThread 不能把同一对线程绑定两次", 1, sameThreadTarget.trueAttaches);
        assertEquals(1, sameThreadTarget.falseAttaches);
        Scripted secondFails = new Scripted();
        secondFails.failSecondAttach = true;
        try {
            Win32Gui.activateWithStatus(window(secondFails), user32(secondFails), kernel32(secondFails));
            fail("第二次绑定抛出的异常应照常传出");
        } catch (IllegalStateException expected) {
            assertEquals("attach boom", expected.getMessage());
        }
        assertTrue("第一次绑定成功后即便第二次绑定抛异常也要成对解绑：" + secondFails.calls,
                secondFails.calls.contains("AttachThreadInput 7->11 false"));
        Scripted detachFails = new Scripted();
        detachFails.failFirstDetach = true;
        assertEquals(Win32Gui.ActivateStatus.OK, Win32Gui.activateWithStatus(window(detachFails), user32(detachFails), kernel32(detachFails)));
        assertEquals("第一条解绑抛异常时第二条解绑仍要执行", 2, detachFails.falseAttaches);
    }
}
