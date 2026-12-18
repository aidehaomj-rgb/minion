package com.minion.core.tools.browser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * minion 自己启动的那个 Chrome 的窗口（{@link BrowserWindow}）不靠真窗口的那一段：系统调用换成替身，
 * 盯着的是——窗口一出来就放到 minion 主窗口后面、Chrome 抢走的前台还给 minion、前台还不回去就把 Chrome 放回最前面、
 * 窗口出来前后各有上限、用户要看这个窗口时看守收手、「放回前面」只做一次而且只对确实是放到后面的窗口、本地库不可用时什么都不做。
 * 真窗口上的表现没有自动化用例。
 */
public class BrowserWindowTest {
    /** 假的系统：记下放窗口 / 提到前面 / 激活的调用；窗口由用例决定什么时候“出来” */
    private static final class FakeNative implements BrowserWindow.Native {
        final List<Long> windows = Collections.synchronizedList(new ArrayList<Long>());
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        /** Chrome 的进程号；0 = 拿不到（这时要退回去数 minion 直接起出来的 chrome.exe） */
        volatile long pid = 4321;
        volatile Set<Long> children = Collections.<Long>emptySet();
        volatile long foreground;
        volatile boolean available = true;
        /** true = 系统不把前台给 minion（chrome 留在前台） */
        volatile boolean refuseActivate;
        final AtomicInteger asked = new AtomicInteger();

        @Override public boolean available() { return available; }
        @Override public long pidOf(Process chrome) { return pid; }
        @Override public Set<Long> childChromePids() { return children; }
        @Override public List<Long> visibleWindows(long pid) {
            asked.incrementAndGet();
            synchronized (windows) { return new ArrayList<Long>(windows); }
        }
        @Override public boolean placeBehind(long hwnd, long front) { calls.add("behind " + hwnd + " " + front); return true; }
        @Override public boolean bringToTop(long hwnd) { calls.add("front " + hwnd); foreground = hwnd; return true; }
        @Override public long foreground() { return foreground; }
        @Override public boolean activate(long hwnd) {
            calls.add("activate " + hwnd);
            if (refuseActivate) return false;
            foreground = hwnd;
            return true;
        }

        int count(String kind) {
            int n = 0;
            synchronized (calls) { for (String call : calls) if (call.startsWith(kind)) n++; }
            return n;
        }
    }

    /** 一直活着的进程替身（输出流是空的：读输出的线程立刻读到结尾） */
    private static final class Alive extends Process {
        volatile boolean alive = true;
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { if (alive) throw new IllegalThreadStateException("还在跑"); return 0; }
        @Override public boolean isAlive() { return alive; }
        @Override public void destroy() { alive = false; }
    }

    private static void eventually(String what, long timeoutMs, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(10);
        }
        fail("等不到：" + what);
    }

    /** 窗口一出来就放到 minion 主窗口后面（位置大小不动）；Chrome 刚抢走的前台还给 minion；之后再看守一小会儿，免得它启动途中又跑到前面 */
    @Test public void theWindowIsPutBehindTheMainWindowAsSoonAsItAppears() throws Exception {
        FakeNative win = new FakeNative();
        BrowserWindow browser = new BrowserWindow(win, 5000, 300, 10);
        browser.putBehind(new Alive(), () -> 77L);
        assertFalse("窗口还没出来：不算放到后面", browser.behind());
        Thread.sleep(60);
        assertTrue("窗口没出来之前什么都不动", win.calls.isEmpty());
        assertTrue("一直在找窗口", win.asked.get() >= 2);

        win.windows.add(500L);
        win.foreground = 500L;
        eventually("放到后面", 3000, () -> browser.behind());
        assertTrue(win.calls.toString(), win.calls.contains("behind 500 77"));
        eventually("前台还给 minion", 3000, () -> win.calls.contains("activate 77"));
        assertEquals("minion 又是前台", 77L, win.foreground);
        Thread.sleep(450);
        int placed = win.count("behind");
        Thread.sleep(120);
        assertEquals("看守期过后不再动它", placed, win.count("behind"));
        assertTrue("看守期里多压了几次（实际次数 " + placed + "）", placed >= 2);
        assertEquals("只还一次前台", 1, win.count("activate"));
    }

    /** 拿不到 Chrome 的进程句柄（反射不到）：退回去认 minion 直接起出来的 chrome.exe */
    @Test public void withoutAProcessHandleItFallsBackToTheChromeProcessesMinionStarted() throws Exception {
        FakeNative win = new FakeNative();
        win.pid = 0;
        win.children = new HashSet<Long>(Arrays.asList(900L));
        win.windows.add(500L);
        BrowserWindow browser = new BrowserWindow(win, 5000, 60, 10);
        browser.putBehind(new Alive(), () -> 77L);
        eventually("靠子进程号也找到了窗口", 3000, () -> browser.behind());
        assertTrue(win.calls.toString(), win.calls.contains("behind 500 77"));
    }

    /** 面板说「被盖住就不出画面」：把我们放到后面的窗口放回前面，只做一次；之后再卡住也不动（不和用户点回 minion 打架） */
    @Test public void bringingItBackHappensOnceAndOnlyForAWindowWePlaced() throws Exception {
        FakeNative win = new FakeNative();
        BrowserWindow browser = new BrowserWindow(win, 5000, 40, 10);
        assertFalse("没放过窗口：没什么可放回去的", browser.bringToFront());

        win.windows.add(500L);
        browser.putBehind(new Alive(), () -> 77L);
        eventually("放到后面", 3000, () -> browser.behind());
        assertTrue(browser.bringToFront());
        assertTrue(win.calls.toString(), win.calls.contains("front 500"));
        assertFalse("做过一次之后不算“放到后面的”了", browser.behind());
        assertFalse("第二次不做", browser.bringToFront());
        assertEquals(1, win.count("front"));
    }

    /** 窗口一直不出来（启动慢 / 起不来 / 无头）：等满上限就放弃，什么都不动 */
    @Test public void whenNoWindowEverAppearsItGivesUpQuietly() throws Exception {
        FakeNative win = new FakeNative();
        BrowserWindow browser = new BrowserWindow(win, 150, 300, 10);
        browser.putBehind(new Alive(), () -> 77L);
        Thread.sleep(300);
        assertFalse(browser.behind());
        assertTrue(win.calls.isEmpty());
    }

    /** 主窗口句柄还拿不到（0）：不动 Chrome；之后拿到了才放 */
    @Test public void withoutAMainWindowHandleNothingIsMoved() throws Exception {
        FakeNative win = new FakeNative();
        BrowserWindow browser = new BrowserWindow(win, 5000, 500, 10);
        AtomicLong main = new AtomicLong(0);
        win.windows.add(500L);
        browser.putBehind(new Alive(), main::get);
        Thread.sleep(80);
        assertTrue("主窗口句柄是 0：没动", win.calls.isEmpty());
        main.set(77L);
        eventually("句柄有了：放", 3000, () -> browser.behind());
    }

    /** 本地库加载不了（非 Windows）：全部是空操作 */
    @Test public void whenTheNativeLayerIsUnavailableNothingHappens() throws Exception {
        FakeNative win = new FakeNative();
        win.available = false;
        win.windows.add(500L);
        BrowserWindow browser = new BrowserWindow(win, 5000, 50, 10);
        browser.putBehind(new Alive(), () -> 77L);
        Thread.sleep(50);
        assertTrue(win.calls.isEmpty());
        assertEquals("连找都不找", 0, win.asked.get());
        assertFalse(browser.behind());
        assertFalse(browser.bringToFront());
    }

    /** 换了一个 Chrome：上一个的窗口不再是「我们放到后面的」，不会再被放回前面 */
    @Test public void aNewLaunchForgetsThePreviousWindow() throws Exception {
        FakeNative win = new FakeNative();
        BrowserWindow browser = new BrowserWindow(win, 5000, 40, 10);
        win.windows.add(500L);
        browser.putBehind(new Alive(), () -> 77L);
        eventually("放到后面", 3000, () -> browser.behind());
        browser.forget();
        assertFalse(browser.behind());
        assertFalse(browser.bringToFront());
    }

    /** Chrome 抢到了前台、可是系统不把前台还给 minion（或者 minion 自己最小化着）：不能把 Chrome 留在看不见的地方占着键盘——
     *  放回最前面、从此不管（看守期里也不再压回去） */
    @Test public void whenTheForegroundCannotBeGivenBackTheWindowIsLeftInFront() throws Exception {
        FakeNative win = new FakeNative();
        win.windows.add(500L);
        win.foreground = 500L;
        win.refuseActivate = true;
        BrowserWindow browser = new BrowserWindow(win, 5000, 2000, 10);
        browser.putBehind(new Alive(), () -> 77L);
        eventually("放回最前面", 3000, () -> win.calls.contains("front 500"));
        assertFalse("不算放到后面的", browser.behind());
        assertEquals("Chrome 还在前台，看得见", 500L, win.foreground);
        Thread.sleep(150);
        assertEquals("收手了：看守期里不再压", 1, win.count("behind"));
        assertEquals("试过还一次前台", 1, win.count("activate"));
        assertEquals("放回前面只一次", 1, win.count("front"));
    }

    /** 看守期里用户要看这个窗口（面板的「显示窗口」让它放回前面）：放回之后看守线程收手，不再压回去、不再抢前台 */
    @Test public void bringingItBackDuringTheGuardPeriodStopsTheGuard() throws Exception {
        FakeNative win = new FakeNative();
        win.windows.add(500L);
        BrowserWindow browser = new BrowserWindow(win, 5000, 2000, 10);
        browser.putBehind(new Alive(), () -> 77L);
        eventually("放到后面", 3000, () -> browser.behind());
        assertTrue(browser.bringToFront());
        Thread.sleep(150);
        int placed = win.count("behind"), activations = win.count("activate");
        Thread.sleep(200);
        assertEquals("放回前面之后看守不再压", placed, win.count("behind"));
        assertEquals("也不再抢前台", activations, win.count("activate"));
        assertEquals("Chrome 留在前台", 500L, win.foreground);
    }

    /** 没有主窗口可垫（命令行、旧版界面没登记过）：根本不去找 Chrome 的窗口 */
    @Test public void withoutAMainWindowNothingIsTouched() throws Exception {
        FakeNative win = new FakeNative();
        win.windows.add(500L);
        BrowserWindow browser = new BrowserWindow(win, 5000, 50, 10);
        browser.putBehind(new Alive(), null);
        Thread.sleep(50);
        assertEquals("连找都不找", 0, win.asked.get());
        assertTrue(win.calls.isEmpty());
        assertFalse(browser.behind());
    }
}
