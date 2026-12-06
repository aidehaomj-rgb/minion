package com.minion.core.tools.computeruse;

import com.sun.jna.Callback;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.util.ArrayList;
import java.util.List;

/** Win32 窗口操作（纯 JNA 自声明接口，Win7/JDK8 离线可用，与 ProcessCleanup 同模式）：
 *  枚举可见窗口 / 前台激活 / 最小化 / 温和关闭。仅 user32/kernel32 公开 API，不注入；
 *  close 走 WM_CLOSE（等同点关闭按钮，应用可弹保存确认），绝不 WM_TERMINATE。 */
public final class Win32Gui {
    private Win32Gui() {}

    /** 纯 jna 的 user32 声明（不依赖 jna-platform：本地离线仓库只有 jna 核心） */
    interface User32Lib extends StdCallLibrary {
        interface EnumWindowsProc extends Callback {
            boolean callback(Pointer hwnd, Pointer lParam);
        }
        boolean EnumWindows(EnumWindowsProc proc, Pointer lParam);
        int GetWindowTextW(Pointer hwnd, char[] text, int max);
        boolean IsWindowVisible(Pointer hwnd);
        boolean GetWindowRect(Pointer hwnd, RECT rect);
        int GetWindowThreadProcessId(Pointer hwnd, IntByReference pid);
        Pointer GetForegroundWindow();
        boolean SetForegroundWindow(Pointer hwnd);
        boolean ShowWindow(Pointer hwnd, int cmd);
        boolean PostMessageW(Pointer hwnd, int msg, Pointer wParam, Pointer lParam);
        boolean AttachThreadInput(int idAttach, int idAttachTo, boolean attach);
        // 三批 C3（路线图 T20）：窗口移动缩放、置顶、虚拟屏幕、DPI
        boolean MoveWindow(Pointer hwnd, int x, int y, int width, int height, boolean repaint);
        boolean SetWindowPos(Pointer hwnd, Pointer insertAfter, int x, int y, int cx, int cy, int flags);
        int GetSystemMetrics(int index);
        Pointer GetDC(Pointer hwnd);
        int ReleaseDC(Pointer hwnd, Pointer hdc);
    }
    interface Kernel32Lib extends StdCallLibrary { int GetCurrentThreadId(); }
    interface Gdi32Lib extends StdCallLibrary { int GetDeviceCaps(Pointer hdc, int index); }

    public static class RECT extends Structure {
        public int left, top, right, bottom;
        @Override protected List<String> getFieldOrder() {
            return java.util.Arrays.asList("left", "top", "right", "bottom");
        }
    }

    private static final User32Lib U;
    private static final Kernel32Lib K;
    private static final Gdi32Lib G;
    static {
        User32Lib u; Kernel32Lib k; Gdi32Lib g;
        try {
            com.minion.core.tools.NativeLibraryBootstrap.prepare();
            u = (User32Lib) Native.loadLibrary("user32", User32Lib.class);
            k = (Kernel32Lib) Native.loadLibrary("kernel32", Kernel32Lib.class);
            g = (Gdi32Lib) Native.loadLibrary("gdi32", Gdi32Lib.class);
        } catch (Throwable unavailable) {
            u = null; k = null; g = null;   // 非 Windows：窗口功能不可用，列表为空/操作报错
        }
        U = u; K = k; G = g;
    }

    private static final int WM_CLOSE = 0x0010;
    private static final int SW_RESTORE = 9, SW_MINIMIZE = 6, SW_MAXIMIZE = 3;
    private static final int SWP_NOSIZE = 0x0001, SWP_NOMOVE = 0x0002, SWP_NOACTIVATE = 0x0010;
    private static final int SM_XVIRTUALSCREEN = 76, SM_YVIRTUALSCREEN = 77, SM_CXVIRTUALSCREEN = 78, SM_CYVIRTUALSCREEN = 79, LOGPIXELSX = 88;
    private static final Pointer HWND_TOPMOST = new Pointer(-1), HWND_NOTOPMOST = new Pointer(-2);

    public static boolean available() { return U != null; }

    /** C5 审计：前台窗口标题；非 Windows/无前台/异常返回空串（绝不抛出，审计不得致败） */
    public static String foregroundTitle() {
        if (U == null) return "";
        try {
            Pointer fg = U.GetForegroundWindow();
            if (fg == null) return "";
            char[] buf = new char[512];
            int n = U.GetWindowTextW(fg, buf, buf.length);
            return n > 0 ? new String(buf, 0, n) : "";
        } catch (Throwable unavailable) {
            return "";
        }
    }

    /** Native handle + pid + title: detects a foreground change even when two titles are equal. */
    static String foregroundFingerprint() {
        if (U == null) return "";
        try {
            Pointer fg = U.GetForegroundWindow();
            if (fg == null) return "";
            IntByReference pid = new IntByReference();
            U.GetWindowThreadProcessId(fg, pid);
            return Long.toHexString(Pointer.nativeValue(fg)) + ":" + pid.getValue() + ":" + foregroundTitle();
        } catch (Throwable unavailable) {
            return "";
        }
    }

    public static final class WindowInfo {
        public final Pointer hwnd;
        public final String title;
        public final int pid;
        public final int x, y, w, h;
        WindowInfo(Pointer hwnd, String title, int pid, int x, int y, int w, int h) {
            this.hwnd = hwnd; this.title = title; this.pid = pid;
            this.x = x; this.y = y; this.w = w; this.h = h;
        }
    }

    /** 可见顶层窗口（有标题、在屏幕内）；EnumWindows 按 z 序回调，越先越在前台 */
    public static List<WindowInfo> visibleWindows() {
        final List<WindowInfo> out = new ArrayList<WindowInfo>();
        if (U == null) return out;
        U.EnumWindows(new User32Lib.EnumWindowsProc() {
            @Override public boolean callback(Pointer hwnd, Pointer lParam) {
                char[] buf = new char[512];
                int n = U.GetWindowTextW(hwnd, buf, buf.length);
                if (n > 0 && U.IsWindowVisible(hwnd)) {
                    RECT r = new RECT();
                    if (U.GetWindowRect(hwnd, r) && r.right > r.left && r.bottom > r.top && r.left > -30000) {
                        IntByReference pid = new IntByReference();
                        U.GetWindowThreadProcessId(hwnd, pid);
                        out.add(new WindowInfo(hwnd, new String(buf, 0, n), pid.getValue(), r.left, r.top,
                                r.right - r.left, r.bottom - r.top));
                    }
                }
                return true;
            }
        }, null);
        return out;
    }

    static List<WindowInfo> matchingWindows(List<WindowInfo> windows, String titlePart) {
        List<WindowInfo> matches = new ArrayList<WindowInfo>();
        if (titlePart == null || titlePart.trim().isEmpty()) return matches;
        String needle = titlePart.trim().toLowerCase(java.util.Locale.ROOT);
        for (WindowInfo w : windows)
            if (w.title.toLowerCase(java.util.Locale.ROOT).contains(needle)) matches.add(w);
        return matches;
    }

    public static List<WindowInfo> findWindows(String titlePart) {
        return matchingWindows(visibleWindows(), titlePart);
    }

    /** Compatibility lookup. WindowTool uses findWindows and rejects ambiguous matches. */
    public static WindowInfo findWindow(String titlePart) {
        List<WindowInfo> matches = findWindows(titlePart);
        return matches.isEmpty() ? null : matches.get(0);
    }

    /** 前台激活：所有成功建立的输入队列绑定都用原线程对成对解绑。 */
    public static boolean activate(WindowInfo w) {
        if (U == null) return false;
        Pointer fg = U.GetForegroundWindow();
        if (fg != null && fg.equals(w.hwnd)) return true;
        boolean attachedThis = false, attachedTarget = false;
        int thisThread = K.GetCurrentThreadId();
        int fgThread = 0, targetThread = 0;
        if (fg != null) {
            IntByReference unused = new IntByReference();
            fgThread = U.GetWindowThreadProcessId(fg, unused);
            targetThread = U.GetWindowThreadProcessId(w.hwnd, unused);
            if (fgThread != 0 && targetThread != 0) {
                attachedThis = U.AttachThreadInput(thisThread, fgThread, true);
                attachedTarget = U.AttachThreadInput(targetThread, fgThread, true);
            }
        }
        try {
            U.ShowWindow(w.hwnd, SW_RESTORE);
            return U.SetForegroundWindow(w.hwnd);
        } finally {
            if (attachedTarget) U.AttachThreadInput(targetThread, fgThread, false);
            if (attachedThis) U.AttachThreadInput(thisThread, fgThread, false);
        }
    }

    /** 温和关闭（WM_CLOSE）：等同点击关闭按钮，应用可取消（未保存弹窗等） */
    public static boolean close(WindowInfo w) {
        return U != null && U.PostMessageW(w.hwnd, WM_CLOSE, null, null);
    }

    /** 最小化 */
    public static void minimize(WindowInfo w) {
        if (U != null) U.ShowWindow(w.hwnd, SW_MINIMIZE);
    }

    /** 最大化（可逆：restore 能还原） */
    public static void maximize(WindowInfo w) {
        if (U != null) U.ShowWindow(w.hwnd, SW_MAXIMIZE);
    }

    /** 还原（从最大化或最小化恢复） */
    public static void restore(WindowInfo w) {
        if (U != null) U.ShowWindow(w.hwnd, SW_RESTORE);
    }

    /** 移动并缩放到指定矩形（像素，虚拟屏幕坐标系） */
    public static boolean move(WindowInfo w, int x, int y, int width, int height) {
        return U != null && U.MoveWindow(w.hwnd, x, y, Math.max(1, width), Math.max(1, height), true);
    }

    /** 置顶 / 取消置顶（HWND_TOPMOST / HWND_NOTOPMOST），不改位置大小、不抢前台 */
    public static boolean alwaysOnTop(WindowInfo w, boolean on) {
        return U != null && U.SetWindowPos(w.hwnd, on ? HWND_TOPMOST : HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
    }

    /** 虚拟屏幕（多显示器的外接矩形）：{x, y, w, h}，副屏可以有负的原点；非 Windows 或取不到返回 null。 */
    public static int[] virtualScreen() {
        if (U == null) return null;
        try {
            int w = U.GetSystemMetrics(SM_CXVIRTUALSCREEN), h = U.GetSystemMetrics(SM_CYVIRTUALSCREEN);
            return w > 0 && h > 0 ? new int[] {U.GetSystemMetrics(SM_XVIRTUALSCREEN), U.GetSystemMetrics(SM_YVIRTUALSCREEN), w, h} : null;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** 系统 DPI 缩放（LOGPIXELSX / 96，125% → 1.25）。只作报告：截图、点击、Toolkit 是否在同一坐标系必须实机校准，这里不做任何修正。 */
    public static double dpiScale() {
        if (U == null || G == null) return 1.0;
        Pointer dc = null;
        try {
            dc = U.GetDC(null);
            return dc == null ? 1.0 : G.GetDeviceCaps(dc, LOGPIXELSX) / 96.0;
        } catch (Throwable unavailable) {
            return 1.0;
        } finally {
            if (dc != null) try { U.ReleaseDC(null, dc); } catch (Throwable ignored) { }
        }
    }
}
