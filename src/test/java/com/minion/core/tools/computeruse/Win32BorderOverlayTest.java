package com.minion.core.tools.computeruse;

import com.sun.jna.Pointer;
import org.junit.Test;

import java.awt.Frame;
import java.awt.Rectangle;
import java.awt.Window;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * P2-2 Win32BorderOverlay：样式加固、零抢焦显示、截屏排除 / Win7 短暂隐藏、内部浮窗过滤、颜色、
 * 250ms 跟踪 / 30s 租约、异常降级与进程级清理。全部用 BorderSurface / NativePeer 替身，零真实弹窗。
 */
public class Win32BorderOverlayTest {
    private static final AtomicLong NEXT_HANDLE = new AtomicLong(0xB000L);

    private static final class FakeSurface implements Win32BorderOverlay.BorderSurface {
        final long[] handles;
        int createCalls, disposeCalls;
        boolean throwOnCreate;
        final Map<Integer, Integer> colors = new LinkedHashMap<Integer, Integer>();
        final Map<Integer, String> labels = new LinkedHashMap<Integer, String>();
        final Map<Integer, Rectangle> bounds = new LinkedHashMap<Integer, Rectangle>();

        FakeSurface(long[] handles) { this.handles = handles; }

        @Override public long[] create(int count) {
            createCalls++;
            if (throwOnCreate) throw new IllegalStateException("simulated AWT failure");
            long[] out = new long[count];
            for (int i = 0; i < count; i++) out[i] = handles[i];
            return out;
        }
        @Override public void setColor(int index, int rgb) { colors.put(index, rgb); }
        @Override public void setLabel(int index, String text) { labels.put(index, text); }
        @Override public void setBounds(int index, int x, int y, int w, int h) {
            bounds.put(index, new Rectangle(x, y, w, h));
        }
        @Override public void dispose() { disposeCalls++; }
    }

    private static final class FakePeer implements Win32BorderOverlay.NativePeer {
        final List<long[]> styles = new ArrayList<long[]>();
        final List<int[]> alphas = new ArrayList<int[]>();
        final List<int[]> affinities = new ArrayList<int[]>();
        final List<long[]> shows = new ArrayList<long[]>();
        final List<Long> hides = new ArrayList<Long>();
        boolean affinityResult = true;
        Rectangle currentBounds;
        Rectangle screen = new Rectangle(0, 0, 1920, 1080);

        @Override public void setWindowExStyle(long hwnd, long exStyle) {
            styles.add(new long[] {hwnd, exStyle});
        }
        @Override public void setLayeredAlpha(long hwnd, int flags, int alpha) {
            alphas.add(new int[] {(int) hwnd, flags, alpha});
        }
        @Override public boolean setDisplayAffinity(long hwnd, int affinity) {
            affinities.add(new int[] {(int) hwnd, affinity});
            return affinityResult;
        }
        @Override public void showNoActivate(long hwnd, int x, int y, int w, int h, int flags) {
            shows.add(new long[] {hwnd, x, y, w, h, flags});
        }
        @Override public void hide(long hwnd) { hides.add(hwnd); }
        @Override public Rectangle windowBounds(long hwnd) { return currentBounds; }
        @Override public Rectangle screenBounds() { return screen; }
    }

    private static long[] nextHandles() {
        long base = NEXT_HANDLE.getAndAdd(0x100L);
        return new long[] {base, base + 1, base + 2, base + 3, base + 4};
    }

    private static int flags(long[] show) { return (int) show[5]; }

    @Test public void showAppliesHardenedNoActivateStylesAndNeverUsesWdaMonitor() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        final AtomicLong clock = new AtomicLong(1000);
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, clock::get, false);
        try {
            overlay.show(0x2001L, new Rectangle(100, 100, 400, 300), false);
            assertTrue(overlay.visible());
            assertFalse(overlay.background());
            assertTrue("WDA_EXCLUDEFROMCAPTURE 成功", overlay.captureExcluded());
            assertEquals(1, surface.createCalls);
            assertEquals(5, peer.styles.size());
            for (long[] style : peer.styles) {
                long ex = style[1];
                assertTrue("WS_EX_NOACTIVATE", (ex & Win32BorderOverlay.WS_EX_NOACTIVATE) != 0);
                assertTrue("WS_EX_TOOLWINDOW", (ex & Win32BorderOverlay.WS_EX_TOOLWINDOW) != 0);
                assertTrue("WS_EX_TRANSPARENT", (ex & Win32BorderOverlay.WS_EX_TRANSPARENT) != 0);
                assertTrue("WS_EX_LAYERED", (ex & Win32BorderOverlay.WS_EX_LAYERED) != 0);
            }
            assertEquals(5, peer.alphas.size());
            for (int[] alpha : peer.alphas) {
                assertEquals(Win32BorderOverlay.LWA_ALPHA, alpha[1]);
                assertEquals(225, alpha[2]);
            }
            assertEquals(5, peer.affinities.size());
            for (int[] affinity : peer.affinities) {
                assertEquals("只尝试 WDA_EXCLUDEFROMCAPTURE，绝不回退 WDA_MONITOR",
                        Win32BorderOverlay.WDA_EXCLUDEFROMCAPTURE, affinity[1]);
                assertNotEquals("绝不能传 WDA_MONITOR(0x01)", 0x01, affinity[1]);
            }
            assertEquals(5, peer.shows.size());
            for (long[] show : peer.shows) {
                assertTrue("SWP_NOACTIVATE", (flags(show) & Win32BorderOverlay.SWP_NOACTIVATE) != 0);
                assertTrue("SWP_SHOWWINDOW", (flags(show) & Win32BorderOverlay.SWP_SHOWWINDOW) != 0);
            }
            assertEquals("顶边 4px 外扩", new Rectangle(96, 96, 408, 4), surface.bounds.get(0));
            assertEquals(new Rectangle(96, 400, 408, 4), surface.bounds.get(1));
            assertEquals(new Rectangle(96, 100, 4, 300), surface.bounds.get(2));
            assertEquals(new Rectangle(500, 100, 4, 300), surface.bounds.get(3));
            assertEquals("顶部居中标签条", new Rectangle(150, 74, 300, 22), surface.bounds.get(4));
            for (int i = 0; i < 5; i++) assertEquals(Win32BorderOverlay.COLOR_FOREGROUND, (int) surface.colors.get(i));
            assertEquals(Win32BorderOverlay.LABEL_FOREGROUND, surface.labels.get(4));
            for (long handle : handles) assertTrue("内部浮窗已登记", Win32Gui.isInternalOverlay(new Pointer(handle)));
            assertEquals("显示不调 surface 的可见 / 抢焦接口（替身里根本没有这些方法）", 1, surface.createCalls);
        } finally {
            overlay.hide();
        }
    }

    @Test public void backgroundModeUsesCyanColorAndLabelAndCanSwitchBack() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        try {
            overlay.show(0x2002L, new Rectangle(100, 100, 400, 300), true);
            assertTrue(overlay.background());
            assertEquals(Win32BorderOverlay.COLOR_BACKGROUND, (int) surface.colors.get(0));
            assertEquals(Win32BorderOverlay.COLOR_BACKGROUND, (int) surface.colors.get(4));
            assertEquals(Win32BorderOverlay.LABEL_BACKGROUND, surface.labels.get(4));
            overlay.show(0x2002L, new Rectangle(100, 100, 400, 300), false);
            assertFalse(overlay.background());
            assertEquals(Win32BorderOverlay.COLOR_FOREGROUND, (int) surface.colors.get(0));
            assertEquals(Win32BorderOverlay.LABEL_FOREGROUND, surface.labels.get(4));
            assertEquals("同一个显示周期不重建窗口", 1, surface.createCalls);
        } finally {
            overlay.hide();
        }
    }

    @Test public void hideIsIdempotentUnregistersAndDisposesOnce() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        overlay.show(0x2003L, new Rectangle(100, 100, 400, 300), false);
        for (long handle : handles) assertTrue(Win32Gui.isInternalOverlay(new Pointer(handle)));
        overlay.hide();
        overlay.hide();
        assertFalse(overlay.visible());
        assertEquals("重复销毁只析构一次", 1, surface.disposeCalls);
        for (long handle : handles) assertFalse(Win32Gui.isInternalOverlay(new Pointer(handle)));
    }

    @Test public void win7FallbackHidesForCaptureAndRestoresWithoutWdaMonitor() throws Exception {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        peer.affinityResult = false;
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        try {
            overlay.show(0x2004L, new Rectangle(100, 100, 400, 300), false);
            assertFalse(overlay.captureExcluded());
            assertEquals(5, peer.shows.size());
            Closeable first = overlay.suspendForCapture();
            assertEquals("Win7 / 旧 Win10 截屏前短暂 SW_HIDE 全部 5 个窗口", 5, peer.hides.size());
            assertEquals(5, peer.shows.size());
            Closeable second = overlay.suspendForCapture();
            assertEquals("嵌套暂停不重复隐藏", 5, peer.hides.size());
            first.close();
            assertEquals("还有一层暂停未恢复", 5, peer.shows.size());
            second.close();
            assertEquals("最后一层恢复显示（SWP_NOACTIVATE）", 10, peer.shows.size());
            second.close();
            assertEquals("重复关闭幂等", 10, peer.shows.size());
        } finally {
            overlay.hide();
        }
    }

    @Test public void captureExcludedPathDoesNotHideOrFlicker() throws Exception {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        try {
            overlay.show(0x2005L, new Rectangle(100, 100, 400, 300), false);
            assertTrue(overlay.captureExcluded());
            Closeable suspended = overlay.suspendForCapture();
            assertTrue("Win10 2004+ 由系统截屏排除，不隐藏不闪烁", peer.hides.isEmpty());
            suspended.close();
            assertEquals(5, peer.shows.size());
        } finally {
            overlay.hide();
        }
    }

    @Test public void trackerUpdatesMovedWindowAndHidesOnCloseMinimizedOrExpiredLease() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        final AtomicLong clock = new AtomicLong(1000);
        peer.currentBounds = new Rectangle(100, 100, 400, 300);
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, clock::get, false);
        try {
            overlay.show(0x2006L, null, false);
            assertEquals(5, peer.shows.size());
            peer.currentBounds = new Rectangle(200, 200, 400, 300);
            overlay.tick();
            assertTrue(overlay.visible());
            assertEquals("窗口移动后同步重画 5 个窗口", 10, peer.shows.size());
            assertEquals("新位置顶边", 196L, peer.shows.get(5)[1]);
            assertEquals(196L, peer.shows.get(5)[2]);

            peer.currentBounds = null;   // 关闭 / 最小化
            overlay.tick();
            assertFalse("目标关闭或最小化后自动隐藏", overlay.visible());
            assertEquals(1, surface.disposeCalls);
            for (long handle : handles) assertFalse(Win32Gui.isInternalOverlay(new Pointer(handle)));

            peer.currentBounds = new Rectangle(100, 100, 400, 300);
            clock.set(5000);
            overlay.show(0x2006L, null, false);
            assertTrue(overlay.visible());
            clock.set(5000 + Win32BorderOverlay.LEASE_MS + 1);
            overlay.tick();
            assertFalse("30s 活动租约到期自动隐藏", overlay.visible());
        } finally {
            overlay.hide();
        }
    }

    @Test public void internalOverlaysAreFilteredFromTopLevelAndForegroundLookups() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        Win32Gui.WindowInfo fake = new Win32Gui.WindowInfo(new Pointer(handles[0]), "Minion 操控中", 99, 0, 0, 10, 10);
        try {
            overlay.show(0x2007L, new Rectangle(100, 100, 400, 300), false);
            Pointer h = new Pointer(handles[0]);
            assertTrue(Win32Gui.isInternalOverlay(h));
            assertNull("topLevelWindow 过滤内部浮窗", Win32Gui.topLevelWindow(h, ignored -> fake));
            assertNull("foregroundWindow 过滤内部浮窗", Win32Gui.foregroundWindow(h, ignored -> fake));
            java.util.List<Win32Gui.WindowInfo> raw = new java.util.ArrayList<Win32Gui.WindowInfo>();
            raw.add(fake);
            assertTrue("visibleWindows 过滤内部浮窗", Win32Gui.filterInternalOverlays(raw).isEmpty());
        } finally {
            overlay.hide();
        }
        Pointer h = new Pointer(handles[0]);
        assertFalse(Win32Gui.isInternalOverlay(h));
        assertSame(fake, Win32Gui.topLevelWindow(h, ignored -> fake));
        assertSame(fake, Win32Gui.foregroundWindow(h, ignored -> fake));
    }

    @Test public void environmentGatingAndFailuresDegradeToNoopWithoutThrowing() {
        FakeSurface surface = new FakeSurface(nextHandles());
        FakePeer peer = new FakePeer();
        assertSame(DesktopOverlay.NOOP, Win32BorderOverlay.create(true, "Windows 11", false, surface, peer));
        assertSame(DesktopOverlay.NOOP, Win32BorderOverlay.create(false, "Linux", false, surface, peer));
        assertSame(DesktopOverlay.NOOP, Win32BorderOverlay.create(false, "Windows 11", true, surface, peer));

        long[] handles = nextHandles();
        FakeSurface throwing = new FakeSurface(handles);
        throwing.throwOnCreate = true;
        Win32BorderOverlay overlay = new Win32BorderOverlay(throwing, peer, () -> 1000L, false);
        overlay.show(0x2008L, new Rectangle(100, 100, 400, 300), false);   // 不抛异常
        assertFalse(overlay.visible());
        assertEquals(1, throwing.createCalls);
        overlay.show(0x2008L, new Rectangle(100, 100, 400, 300), false);   // 已降级：不再尝试
        assertEquals(1, throwing.createCalls);
        overlay.hide();   // 幂等、不抛
    }

    @Test public void processLevelCleanupHidesAndUnregistersActiveOverlays() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        overlay.show(0x2009L, new Rectangle(100, 100, 400, 300), false);
        assertTrue(overlay.visible());
        for (long handle : handles) assertTrue(Win32Gui.isInternalOverlay(new Pointer(handle)));
        Win32BorderOverlay.cleanupAllForProcess();
        assertFalse("进程级兜底清理隐藏边框", overlay.visible());
        assertEquals(1, surface.disposeCalls);
        for (long handle : handles) assertFalse(Win32Gui.isInternalOverlay(new Pointer(handle)));
    }

    @Test public void secondShowReAddsOverlayToLiveSoProcessCleanupStillFindsIt() {
        long[] handles = nextHandles();
        FakeSurface surface = new FakeSurface(handles);
        FakePeer peer = new FakePeer();
        Win32BorderOverlay overlay = new Win32BorderOverlay(surface, peer, () -> 1000L, false);
        overlay.show(0x2009L, new Rectangle(0, 0, 100, 100), false);
        overlay.hide();
        assertFalse(overlay.visible());
        assertEquals(1, surface.disposeCalls);
        overlay.show(0x2009L, new Rectangle(0, 0, 100, 100), true);
        assertTrue("第二轮 show 后再次可见", overlay.visible());
        // 首轮 hide 移除了 LIVE；第二轮 show 必须重新登记，否则进程退出兜底扫不到
        Win32BorderOverlay.cleanupAllForProcess();
        assertFalse("进程级兜底能清理第二轮边框", overlay.visible());
        assertEquals(2, surface.disposeCalls);
        for (long handle : handles) assertFalse(Win32Gui.isInternalOverlay(new Pointer(handle)));
    }

    @Test public void interruptedThreadDisposeStillRunsOnEdtAndRestoresInterruptFlag() throws Exception {
        org.junit.Assume.assumeFalse("无图形环境不创建 AWT 窗口", java.awt.GraphicsEnvironment.isHeadless());
        final java.util.concurrent.atomic.AtomicInteger disposed = new java.util.concurrent.atomic.AtomicInteger();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean onEdt = new AtomicBoolean(false);
        final Window[] holder = new Window[1];
        javax.swing.SwingUtilities.invokeAndWait(new Runnable() {
            @Override public void run() {
                holder[0] = new Window((Frame) null) {
                    @Override public void dispose() {
                        disposed.incrementAndGet();
                        onEdt.set(javax.swing.SwingUtilities.isEventDispatchThread());
                        done.countDown();
                        super.dispose();
                    }
                };
            }
        });
        final Win32BorderOverlay.AwtBorderSurface surface = new Win32BorderOverlay.AwtBorderSurface();
        surface.windows.add(holder[0]);
        surface.labels.add(null);
        Thread.currentThread().interrupt();
        try {
            try {
                surface.dispose();
            } catch (Throwable unexpected) {
                fail("dispose 在中断线程上不得抛异常: " + unexpected);
            }
            boolean preserved = Thread.interrupted();
            assertTrue("dispose 在中断线程上必须立即返回、不抛 InterruptedException，且保留中断标志", preserved);
            assertTrue("销毁任务仍要投递到 EDT 执行", done.await(5, TimeUnit.SECONDS));
            javax.swing.SwingUtilities.invokeAndWait(new Runnable() { @Override public void run() { } });
            assertEquals(1, disposed.get());
            assertTrue("window.dispose 必须发生在 EDT", onEdt.get());
            assertTrue("销毁完成后窗口列表清空", surface.windows.isEmpty() && surface.labels.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void partialAwtCreateFailureDisposesAlreadyCreatedWindows() throws Exception {
        org.junit.Assume.assumeFalse("无图形环境不创建 AWT 窗口", java.awt.GraphicsEnvironment.isHeadless());
        final java.util.concurrent.atomic.AtomicInteger created = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger disposed = new java.util.concurrent.atomic.AtomicInteger();
        Win32BorderOverlay.AwtBorderSurface surface = new Win32BorderOverlay.AwtBorderSurface() {
            @Override Window allocateWindow() {
                int index = created.getAndIncrement();
                if (index == 2) throw new IllegalStateException("boom on window 3");
                return new Window((Frame) null) {
                    @Override public void dispose() {
                        disposed.incrementAndGet();
                        super.dispose();
                    }
                };
            }
        };
        try {
            surface.create(5);
            fail("第 3 个窗口创建失败应抛出");
        } catch (RuntimeException expected) {
            assertTrue(String.valueOf(expected.getMessage()), String.valueOf(expected.getMessage()).contains("boom on window 3"));
        }
        assertEquals("前两个已建窗口都要销毁", 2, disposed.get());
        assertTrue("失败后不残留窗口引用", surface.windows.isEmpty() && surface.labels.isEmpty());
    }
}
