package com.minion.core.tools.computeruse;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.win32.StdCallLibrary;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Label;
import java.awt.Rectangle;
import java.awt.Window;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import javax.swing.SwingUtilities;

/**
 * P2-2 桌面操控边框提示：4 条 4px 无边框 AWT 细条 + 顶部居中非抢焦标签条（5 个独立 Window），
 * 原生 JNA 样式加固：WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TRANSPARENT | WS_EX_LAYERED + LWA_ALPHA；
 * 尝试 SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE)，失败绝不回退 WDA_MONITOR；
 * 用 SetWindowPos(..., SWP_NOACTIVATE | SWP_SHOWWINDOW) 显示，永不 toFront / requestFocus。
 *
 * <p>Headless / 非 Windows / -Dminion.overlay.disabled=true / 任意 AWT 或 JNA 异常自动静默降级为 NOOP。
 * 显示态 250ms 轻量跟踪目标窗口矩形（关闭 / 最小化自动隐藏），30s 活动租约看门狗防异常卡屏。</p>
 */
public final class Win32BorderOverlay implements DesktopOverlay {
    public static final int COLOR_FOREGROUND = 0xF59E0B;   // 琥珀橙：前台物理操控
    public static final int COLOR_BACKGROUND = 0x0EA5E9;   // 青蓝：后台静默操控
    static final String LABEL_FOREGROUND = "Minion 操控中 · 按 Esc 急停";
    static final String LABEL_BACKGROUND = "Minion 后台操控中 · 按 Esc 急停";
    static final int WINDOW_COUNT = 5, LABEL_INDEX = 4;
    static final long LEASE_MS = 30000L;
    static final long TRACK_INTERVAL_MS = 250L;
    static final int ALPHA = 225;
    static final int LWA_ALPHA = 0x00000002;
    static final int SWP_NOACTIVATE = 0x0010, SWP_SHOWWINDOW = 0x0040;
    static final long WS_EX_NOACTIVATE = 0x08000000L;
    static final long WS_EX_TOOLWINDOW = 0x00000080L;
    static final long WS_EX_TRANSPARENT = 0x00000020L;
    static final long WS_EX_LAYERED = 0x00080000L;
    static final long WINDOW_EX_STYLE = WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TRANSPARENT | WS_EX_LAYERED;
    static final int WDA_EXCLUDEFROMCAPTURE = 0x00000011;
    static final int GWL_EXSTYLE = -20;
    static final int SHOW_HIDE = 0;

    /** 包内替身：真正创建 / 摆放 AWT 窗口（单测换成记录器，零真实弹窗）。 */
    interface BorderSurface {
        long[] create(int count);
        void setColor(int index, int rgb);
        void setLabel(int index, String text);
        void setBounds(int index, int x, int y, int w, int h);
        void dispose();
    }

    /** 包内替身：JNA / 系统调用（单测换成记录器，不碰真实桌面）。 */
    interface NativePeer {
        void setWindowExStyle(long hwnd, long exStyle);
        void setLayeredAlpha(long hwnd, int flags, int alpha);
        boolean setDisplayAffinity(long hwnd, int affinity);
        void showNoActivate(long hwnd, int x, int y, int w, int h, int flags);
        void hide(long hwnd);
        Rectangle windowBounds(long hwnd);
        Rectangle screenBounds();
    }

    private static final Set<Win32BorderOverlay> LIVE =
            Collections.newSetFromMap(new ConcurrentHashMap<Win32BorderOverlay, Boolean>());
    private static volatile boolean shutdownHookInstalled;

    private final BorderSurface surface;
    private final NativePeer peer;
    private final java.util.function.LongSupplier clock;
    private final boolean autoTick;

    private volatile boolean visible, background, captureExcluded;
    private boolean disabled, degraded, created;
    private long[] handles;
    private long targetHwnd;
    private Rectangle targetBounds;
    private DesktopOverlayGeometry.Layout layout;
    private long leaseUntil;
    private int suspendDepth;
    private Thread tracker;

    static boolean environmentDisabled(boolean headless, String osName, boolean disabledProperty) {
        return headless || disabledProperty || osName == null
                || !osName.toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** 真实入口：环境不满足或构造失败时降级 NOOP，绝不影响业务执行。 */
    public static DesktopOverlay create() {
        return create(GraphicsEnvironment.isHeadless(), System.getProperty("os.name", ""),
                Boolean.getBoolean("minion.overlay.disabled"), null, null);
    }

    static DesktopOverlay create(boolean headless, String osName, boolean disabledProperty,
                                 BorderSurface surface, NativePeer peer) {
        if (environmentDisabled(headless, osName, disabledProperty)) return DesktopOverlay.NOOP;
        try {
            Win32BorderOverlay overlay = new Win32BorderOverlay(
                    surface == null ? new AwtBorderSurface() : surface,
                    peer == null ? new JnaNativePeer() : peer,
                    System::currentTimeMillis, true);
            ensureShutdownHook();
            return overlay;
        } catch (Throwable unavailable) {
            return DesktopOverlay.NOOP;
        }
    }

    Win32BorderOverlay(BorderSurface surface, NativePeer peer, java.util.function.LongSupplier clock, boolean autoTick) {
        this.surface = surface;
        this.peer = peer;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.autoTick = autoTick;
        LIVE.add(this);
    }

    private static void ensureShutdownHook() {
        if (shutdownHookInstalled) return;
        synchronized (Win32BorderOverlay.class) {
            if (shutdownHookInstalled) return;
            shutdownHookInstalled = true;
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                    @Override public void run() { cleanupAllForProcess(); }
                }, "minion-overlay-cleanup"));
            } catch (Throwable ignored) { }
        }
    }

    /** 进程级兜底清理（JVM ShutdownHook 与单测直接调用）。 */
    static void cleanupAllForProcess() {
        for (Win32BorderOverlay overlay : new ArrayList<Win32BorderOverlay>(LIVE)) {
            try { overlay.hide(); } catch (Throwable ignored) { }
        }
    }

    @Override public synchronized void show(long hwnd, Rectangle bounds, boolean background) {
        if (disabled || degraded) return;
        try {
            if (hwnd <= 0) { hide(); return; }
            Rectangle target = bounds == null ? peer.windowBounds(hwnd) : new Rectangle(bounds);
            if (target == null || target.width <= 0 || target.height <= 0) { hide(); return; }
            if (!created) {
                handles = surface.create(WINDOW_COUNT);
                if (handles == null || handles.length < WINDOW_COUNT)
                    throw new IllegalStateException("边框窗口创建数量不足");
                created = true;
                LIVE.add(this);   // 首轮 hide() 会移除；后续轮重建成功后必须重新登记，退出兜底才扫得到
                for (long h : handles) {
                    // 第 0 帧即合规：隐藏态先加固样式，再登记内部浮窗，最后用 SWP_NOACTIVATE 显示
                    peer.setWindowExStyle(h, WINDOW_EX_STYLE);
                    peer.setLayeredAlpha(h, LWA_ALPHA, ALPHA);
                }
                boolean excluded = true;
                for (long h : handles) {
                    // 只尝试 WDA_EXCLUDEFROMCAPTURE；失败（Win7 / 旧 Win10）绝不回退 WDA_MONITOR（0x01，会黑条污染截图）
                    if (!peer.setDisplayAffinity(h, WDA_EXCLUDEFROMCAPTURE)) excluded = false;
                }
                for (long h : handles) Win32Gui.registerInternalOverlay(h);
                captureExcluded = excluded;
            }
            this.targetHwnd = hwnd;
            this.targetBounds = new Rectangle(target);
            this.background = background;
            this.leaseUntil = clock.getAsLong() + LEASE_MS;
            DesktopOverlayGeometry.Layout computed = DesktopOverlayGeometry.compute(target, peer.screenBounds());
            if (!computed.visible) { hide(); return; }
            applyMode(background);
            layout = computed;
            visible = true;
            showLayout(computed, true);
            startTracker();
        } catch (Throwable failure) {
            degrade();
        }
    }

    private void applyMode(boolean background) {
        int rgb = background ? COLOR_BACKGROUND : COLOR_FOREGROUND;
        String label = background ? LABEL_BACKGROUND : LABEL_FOREGROUND;
        for (int i = 0; i < WINDOW_COUNT; i++) surface.setColor(i, rgb);
        surface.setLabel(LABEL_INDEX, label);
    }

    private void showLayout(DesktopOverlayGeometry.Layout computed, boolean show) {
        Rectangle[] rects = computed.windows();
        for (int i = 0; i < rects.length; i++) {
            Rectangle r = rects[i];
            if (r == null || r.width <= 0 || r.height <= 0) {
                if (handles != null && i < handles.length) peer.hide(handles[i]);
                continue;
            }
            surface.setBounds(i, r.x, r.y, r.width, r.height);
            if (show)
                peer.showNoActivate(handles[i], r.x, r.y, r.width, r.height, SWP_NOACTIVATE | SWP_SHOWWINDOW);
        }
    }

    @Override public synchronized void hide() {
        boolean hadCreated = created;
        created = false;
        visible = false;
        suspendDepth = 0;
        leaseUntil = 0;
        layout = null;
        targetBounds = null;
        stopTracker();
        long[] old = handles;
        handles = null;
        if (hadCreated) {
            if (old != null) for (long h : old) Win32Gui.unregisterInternalOverlay(h);
            try { surface.dispose(); } catch (Throwable ignored) { }
        }
        LIVE.remove(this);
    }

    private void degrade() {
        disabled = true;
        degraded = true;
        try { hide(); } catch (Throwable ignored) { }
    }

    /** 30s 活动租约 + 250ms 轻量跟踪（关闭 / 最小化自动隐藏，窗口移动同步更新边框）。 */
    synchronized void tick() {
        if (!visible || disabled || degraded) return;
        try {
            if (clock.getAsLong() > leaseUntil) { hide(); return; }
            Rectangle now = peer.windowBounds(targetHwnd);
            if (now == null || now.width <= 0 || now.height <= 0) { hide(); return; }
            if (targetBounds == null || !targetBounds.equals(now)) update(now);
        } catch (Throwable failure) {
            degrade();
        }
    }

    private void update(Rectangle target) {
        targetBounds = new Rectangle(target);
        DesktopOverlayGeometry.Layout computed = DesktopOverlayGeometry.compute(target, peer.screenBounds());
        if (!computed.visible) { hide(); return; }
        layout = computed;
        showLayout(computed, suspendDepth == 0);
    }

    private void startTracker() {
        if (!autoTick) return;
        if (tracker != null && tracker.isAlive()) return;
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try { Thread.sleep(TRACK_INTERVAL_MS); }
                    catch (InterruptedException stopped) { return; }
                    synchronized (Win32BorderOverlay.this) { if (!visible || disabled || degraded) return; }
                    tick();
                }
            }
        }, "minion-overlay-tracker");
        thread.setDaemon(true);
        tracker = thread;
        thread.start();
    }

    private void stopTracker() {
        Thread current = tracker;
        tracker = null;
        if (current != null && current != Thread.currentThread()) current.interrupt();
    }

    @Override public synchronized Closeable suspendForCapture() {
        if (!visible || disabled || degraded) return NOOP_CLOSE;
        if (captureExcluded) return NOOP_CLOSE;
        suspendDepth++;
        if (suspendDepth == 1 && handles != null) {
            for (long h : handles) {
                try { peer.hide(h); } catch (Throwable ignored) { }
            }
        }
        final boolean[] closed = {false};
        return new Closeable() {
            @Override public void close() { restoreAfterSuspend(closed); }
        };
    }

    private synchronized void restoreAfterSuspend(boolean[] closed) {
        if (closed[0]) return;
        closed[0] = true;
        if (suspendDepth > 0) suspendDepth--;
        if (suspendDepth == 0 && visible && !disabled && !degraded && layout != null)
            showLayout(layout, true);
    }

    @Override public boolean visible() { return visible; }
    @Override public boolean background() { return background; }
    @Override public boolean captureExcluded() { return captureExcluded; }

    // ==================== 生产实现 ====================

    /** 生产 AWT 窗口面：EDT 创建无边框 UTILITY 窗口，不抢焦、不显示（显示交给 NativePeer 的 SWP_NOACTIVATE）。
     *  刻意不调用 AWT setVisible(true)：避免与原生 SWP_SHOWWINDOW 双路径叠加时在 Win7/旧 Win10 上出现抢焦或首帧不重绘；
     *  真机 Win7/Win10 必须实测边框/标签是否在仅 SWP_NOACTIVATE|SWP_SHOWWINDOW 下可见与重绘（P3-7 未实测项）。 */
    static class AwtBorderSurface implements BorderSurface {
        final List<Window> windows = new ArrayList<Window>();
        final List<Label> labels = new ArrayList<Label>();

        Window allocateWindow() { return new Window((java.awt.Frame) null); }

        /** EDT 销毁派发：中断线程上 invokeAndWait 会立刻抛 InterruptedException，必须恢复中断标志并回退 invokeLater，保证销毁仍执行。 */
        static void disposeOnEdt(final Runnable work) {
            if (work == null) return;
            if (SwingUtilities.isEventDispatchThread()) { work.run(); return; }
            try {
                SwingUtilities.invokeAndWait(work);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                try { SwingUtilities.invokeLater(work); } catch (Throwable ignored) { }
            } catch (java.lang.reflect.InvocationTargetException ignored) { }
        }

        private static <T> T onEdt(final Callable<T> work) {
            try {
                if (SwingUtilities.isEventDispatchThread()) return work.call();
                final Object[] result = new Object[1];
                final Throwable[] failure = new Throwable[1];
                SwingUtilities.invokeAndWait(new Runnable() {
                    @Override public void run() {
                        try { result[0] = work.call(); }
                        catch (Throwable t) { failure[0] = t; }
                    }
                });
                if (failure[0] != null) throw new RuntimeException(failure[0]);
                @SuppressWarnings("unchecked") T value = (T) result[0];
                return value;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override public long[] create(final int count) {
            return onEdt(new Callable<long[]>() {
                @Override public long[] call() {
                    try {
                        long[] out = new long[count];
                        for (int i = 0; i < count; i++) {
                            Window window = allocateWindow();
                            boolean isLabel = i == count - 1;
                            Label label = null;
                            windows.add(window);
                            labels.add(label);
                            window.setFocusableWindowState(false);
                            window.setAlwaysOnTop(true);
                            try { window.setType(Window.Type.UTILITY); } catch (Throwable ignored) { }
                            if (isLabel) {
                                window.setLayout(new BorderLayout());
                                label = new Label("", Label.CENTER);
                                label.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
                                label.setForeground(Color.BLACK);
                                window.add(label, BorderLayout.CENTER);
                                labels.set(i, label);
                            }
                            window.addNotify();
                            Pointer pointer = Native.getComponentPointer(window);
                            if (pointer == null) throw new IllegalStateException("拿不到 AWT 窗口句柄");
                            out[i] = Pointer.nativeValue(pointer);
                        }
                        return out;
                    } catch (Throwable failure) {
                        // 部分窗口已建好时不能泄漏：先全部销毁再抛出，由 overlay 降级为 NOOP
                        for (Window window : new ArrayList<Window>(windows)) {
                            try { window.dispose(); } catch (Throwable ignored) { }
                        }
                        windows.clear();
                        labels.clear();
                        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
                        if (failure instanceof Error) throw (Error) failure;
                        throw new RuntimeException(failure);
                    }
                }
            });
        }

        @Override public void setColor(final int index, final int rgb) {
            onEdt(new Callable<Void>() {
                @Override public Void call() {
                    Window window = windows.get(index);
                    Label label = labels.get(index);
                    Color color = new Color(rgb);
                    window.setBackground(color);
                    if (label != null) label.setBackground(color);
                    return null;
                }
            });
        }

        @Override public void setLabel(final int index, final String text) {
            onEdt(new Callable<Void>() {
                @Override public Void call() {
                    Label label = labels.get(index);
                    if (label != null) label.setText(text == null ? "" : text);
                    return null;
                }
            });
        }

        @Override public void setBounds(final int index, final int x, final int y, final int w, final int h) {
            onEdt(new Callable<Void>() {
                @Override public Void call() {
                    Window window = windows.get(index);
                    window.setBounds(x, y, Math.max(1, w), Math.max(1, h));
                    window.validate();
                    return null;
                }
            });
        }

        @Override public void dispose() {
            disposeOnEdt(new Runnable() {
                @Override public void run() {
                    for (Window window : new ArrayList<Window>(windows)) {
                        try { window.dispose(); } catch (Throwable ignored) { }
                    }
                    windows.clear();
                    labels.clear();
                }
            });
        }
    }

    /** 生产 JNA 面：用 user32 做样式加固、层透明、截屏排除、SWP_NOACTIVATE 显示与目标窗口查询。 */
    static final class JnaNativePeer implements NativePeer {
        interface OverlayUser32 extends StdCallLibrary {
            int GetWindowLongW(Pointer hwnd, int index);
            int SetWindowLongW(Pointer hwnd, int index, int value);
            long GetWindowLongPtrW(Pointer hwnd, int index);
            long SetWindowLongPtrW(Pointer hwnd, int index, long value);
            boolean SetLayeredWindowAttributes(Pointer hwnd, int crKey, byte bAlpha, int flags);
            boolean SetWindowDisplayAffinity(Pointer hwnd, int affinity);
            boolean SetWindowPos(Pointer hwnd, Pointer insertAfter, int x, int y, int cx, int cy, int flags);
            boolean ShowWindow(Pointer hwnd, int cmd);
            boolean IsWindow(Pointer hwnd);
            boolean IsIconic(Pointer hwnd);
            boolean GetWindowRect(Pointer hwnd, Win32Gui.RECT rect);
        }

        private static final Pointer HWND_TOPMOST = new Pointer(-1);
        private final OverlayUser32 user32;

        JnaNativePeer() {
            OverlayUser32 loaded;
            try {
                com.minion.core.tools.NativeLibraryBootstrap.prepare();
                loaded = (OverlayUser32) Native.loadLibrary("user32", OverlayUser32.class);
            } catch (Throwable unavailable) {
                loaded = null;
            }
            if (loaded == null) throw new IllegalStateException("user32 不可用，边框提示降级");
            this.user32 = loaded;
        }

        @Override public void setWindowExStyle(long hwnd, long exStyle) {
            Pointer p = new Pointer(hwnd);
            if (Native.POINTER_SIZE == 8) {
                long current = user32.GetWindowLongPtrW(p, GWL_EXSTYLE);
                user32.SetWindowLongPtrW(p, GWL_EXSTYLE, current | exStyle);
            } else {
                int current = user32.GetWindowLongW(p, GWL_EXSTYLE);
                user32.SetWindowLongW(p, GWL_EXSTYLE, current | (int) exStyle);
            }
        }

        @Override public void setLayeredAlpha(long hwnd, int flags, int alpha) {
            if (!user32.SetLayeredWindowAttributes(new Pointer(hwnd), 0, (byte) alpha, flags))
                throw new IllegalStateException("SetLayeredWindowAttributes 失败");
        }

        @Override public boolean setDisplayAffinity(long hwnd, int affinity) {
            try { return user32.SetWindowDisplayAffinity(new Pointer(hwnd), affinity); }
            catch (Throwable unavailable) { return false; }   // Win7 / 旧 Win10：不排除截屏，交给 ScreenTool 短暂隐藏
        }

        @Override public void showNoActivate(long hwnd, int x, int y, int w, int h, int flags) {
            if (!user32.SetWindowPos(new Pointer(hwnd), HWND_TOPMOST, x, y, Math.max(1, w), Math.max(1, h), flags))
                throw new IllegalStateException("SetWindowPos 失败");
        }

        @Override public void hide(long hwnd) {
            user32.ShowWindow(new Pointer(hwnd), SHOW_HIDE);   // SW_HIDE
        }

        @Override public Rectangle windowBounds(long hwnd) {
            if (hwnd <= 0) return null;
            Pointer p = new Pointer(hwnd);
            if (!user32.IsWindow(p) || user32.IsIconic(p)) return null;
            Win32Gui.RECT r = new Win32Gui.RECT();
            if (!user32.GetWindowRect(p, r)) return null;
            int width = r.right - r.left, height = r.bottom - r.top;
            if (r.left <= DesktopOverlayGeometry.MINIMIZED_COORD || r.top <= DesktopOverlayGeometry.MINIMIZED_COORD
                    || width <= 0 || height <= 0) return null;
            return new Rectangle(r.left, r.top, width, height);
        }

        @Override public Rectangle screenBounds() {
            int[] vs = Win32Gui.virtualScreen();
            return vs == null ? null : new Rectangle(vs[0], vs[1], vs[2], vs[3]);
        }
    }
}
