package com.minion.core.tools.computeruse;

import com.sun.jna.Callback;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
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
        boolean IsIconic(Pointer hwnd);
        boolean IsWindow(Pointer hwnd);
        boolean IsHungAppWindow(Pointer hwnd);
        boolean BringWindowToTop(Pointer hwnd);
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
        // W12：DPI 状态、菜单栏直读、跨进程控件文本、坐标命中
        boolean IsProcessDPIAware();
        int GetClassNameW(Pointer hwnd, char[] text, int max);
        // WString：JNA 一律按带结尾的宽字符串编组；char[] 参数没有结尾符，只能当输出缓冲区用
        Pointer FindWindowExW(Pointer parent, Pointer after, WString cls, WString title);
        Pointer GetMenu(Pointer hwnd);
        int GetMenuItemCount(Pointer hmenu);
        int GetMenuStringW(Pointer hmenu, int id, char[] text, int max, int flags);
        int GetMenuState(Pointer hmenu, int id, int flags);
        boolean GetMenuItemRect(Pointer hwnd, Pointer hmenu, int index, RECT rect);
        Pointer WindowFromPoint(POINT.ByValue pt);
        Pointer GetAncestor(Pointer hwnd, int flags);
        Pointer SendMessageTimeoutW(Pointer hwnd, int msg, Pointer wParam, char[] buffer, int flags, int timeoutMs,
                com.sun.jna.ptr.PointerByReference result);
        Pointer SendMessageTimeoutW(Pointer hwnd, int msg, Pointer wParam, WString text, int flags, int timeoutMs,
                com.sun.jna.ptr.PointerByReference result);
        Pointer SendMessageTimeoutW(Pointer hwnd, int msg, Pointer wParam, Pointer lParam, int flags, int timeoutMs,
                com.sun.jna.ptr.PointerByReference result);
        // M3：后台通道、模态弹窗扫描、光标原位恢复
        Pointer GetWindow(Pointer hwnd, int cmd);
        Pointer GetParent(Pointer hwnd);
        int GetDlgCtrlID(Pointer hwnd);
        int GetWindowLongW(Pointer hwnd, int index);
        long GetWindowLongPtrW(Pointer hwnd, int index);
        boolean GetCursorPos(POINT pt);
        boolean SetCursorPos(int x, int y);
    }
    interface Kernel32Lib extends StdCallLibrary {
        int GetCurrentThreadId();
        Pointer OpenProcess(int access, boolean inherit, int pid);
        boolean CloseHandle(Pointer handle);
        boolean QueryFullProcessImageNameW(Pointer process, int flags, char[] path, IntByReference length);
    }
    interface Gdi32Lib extends StdCallLibrary { int GetDeviceCaps(Pointer hdc, int index); }

    public static class RECT extends Structure {
        public int left, top, right, bottom;
        @Override protected List<String> getFieldOrder() {
            return java.util.Arrays.asList("left", "top", "right", "bottom");
        }
    }

    /** WindowFromPoint 的参数按值传递，所以要一个 ByValue 子类。 */
    public static class POINT extends Structure {
        public int x, y;
        @Override protected List<String> getFieldOrder() {
            return java.util.Arrays.asList("x", "y");
        }
        public static class ByValue extends POINT implements Structure.ByValue { }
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
    private static final int SW_RESTORE = 9, SW_MINIMIZE = 6, SW_MAXIMIZE = 3, SW_SHOW = 5;
    private static final int SWP_NOSIZE = 0x0001, SWP_NOMOVE = 0x0002, SWP_NOACTIVATE = 0x0010;
    private static final int SM_XVIRTUALSCREEN = 76, SM_YVIRTUALSCREEN = 77, SM_CXVIRTUALSCREEN = 78, SM_CYVIRTUALSCREEN = 79;
    private static final int HORZRES = 8, DESKTOPHORZRES = 118;
    private static final int MF_BYPOSITION = 0x0400, MF_GRAYED = 0x1, MF_DISABLED = 0x2;
    private static final int WM_GETTEXT = 0x000D, WM_SETTEXT = 0x000C, SMTO_ABORTIFHUNG = 0x0002, GA_ROOT = 2;
    private static final int WM_COMMAND = 0x0111, BM_CLICK = 0x00F5, CB_SELECTSTRING = 0x014D, CB_GETCURSEL = 0x0147;
    private static final int CBN_SELCHANGE = 1, EM_SETSEL = 0x00B1, EM_REPLACESEL = 0x00C2;
    private static final int GWL_STYLE = -16, GW_OWNER = 4;
    private static final int ES_MULTILINE = 0x0004, ES_PASSWORD = 0x0020, ES_READONLY = 0x0800;
    private static final Pointer HWND_TOPMOST = new Pointer(-1), HWND_NOTOPMOST = new Pointer(-2);
    /** 内部浮窗（桌面操控边框提示）：不属于用户的可见窗口，枚举 / 前台 / 按句柄查询一律排除。 */
    private static final java.util.Set<Long> INTERNAL_OVERLAYS =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Long, Boolean>());

    public static boolean available() { return U != null; }

    /** 窗口样式（GWL_STYLE）；非 Windows / 无效句柄 / 异常返回 0。 */
    public static int windowStyle(Pointer hwnd) {
        if (U == null || hwnd == null) return 0;
        try {
            if (Native.POINTER_SIZE == 8) return (int) U.GetWindowLongPtrW(hwnd, GWL_STYLE);
            return U.GetWindowLongW(hwnd, GWL_STYLE);
        } catch (Throwable unavailable) {
            return 0;
        }
    }
    public static boolean isMultilineStyle(int style) { return (style & ES_MULTILINE) != 0; }
    public static boolean isReadOnlyStyle(int style) { return (style & ES_READONLY) != 0; }
    public static boolean isPasswordStyle(int style) { return (style & ES_PASSWORD) != 0; }
    static boolean isButtonClass(String className) {
        return className != null && className.toLowerCase(java.util.Locale.ROOT).contains("button");
    }
    static boolean isComboBoxClass(String className) {
        if (className == null) return false;
        String lower = className.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("combobox") || lower.equals("combo") || lower.endsWith(".combo");
    }
    /** 多行编辑框用 EM_REPLACESEL 写入时把孤立的 \n 规整成 \r\n（已经 \r\n 的不重复）。 */
    static String normalizeMultilineText(String text) {
        if (text == null) return "";
        return text.replace("\r\n", "\n").replace("\n", "\r\n");
    }

    /** 后台 BM_CLICK 传统 Win32 按钮（SendMessageTimeout + SMTO_ABORTIFHUNG）；成功返回 null，否则返回错误。 */
    public static String clickBackgroundButton(Pointer hwnd, int timeoutMs) {
        if (U == null || hwnd == null || !isWindow(hwnd)) return "目标按钮窗口无效";
        try {
            Pointer done = U.SendMessageTimeoutW(hwnd, BM_CLICK, null, (Pointer) null, SMTO_ABORTIFHUNG,
                    Math.max(100, Math.min(timeoutMs, 10000)), new com.sun.jna.ptr.PointerByReference());
            return done == null ? "BM_CLICK 未返回（目标可能无响应）" : null;
        } catch (Throwable unavailable) {
            return "BM_CLICK 失败：" + unavailable.getMessage();
        }
    }

    /** 后台 CB_SELECTSTRING 选择 Win32 下拉框项，回读 CB_GETCURSEL，并向父窗口发 WM_COMMAND(CBN_SELCHANGE)。 */
    public static String selectComboBox(Pointer comboHwnd, String itemText) {
        return selectComboBox(comboHwnd, itemText, U);
    }

    /** 包内可注入 User32Lib 的实现：单测用替身校验 WM_COMMAND wParam 的 LOWORD/HIWORD，不碰真实桌面。 */
    static String selectComboBox(Pointer comboHwnd, String itemText, User32Lib u) {
        if (u == null || comboHwnd == null || !u.IsWindow(comboHwnd)) return "目标下拉框窗口无效";
        if (itemText == null || itemText.isEmpty()) return "下拉框选项文字为空";
        try {
            com.sun.jna.ptr.PointerByReference chosen = new com.sun.jna.ptr.PointerByReference();
            Pointer done = u.SendMessageTimeoutW(comboHwnd, CB_SELECTSTRING, new Pointer(-1), new WString(itemText),
                    SMTO_ABORTIFHUNG, 2000, chosen);
            if (done == null) return "CB_SELECTSTRING 未返回（目标可能无响应）";
            int index = chosen.getValue() == null ? -1 : (int) Pointer.nativeValue(chosen.getValue());
            if (index < 0) return "下拉框没有匹配项：「" + itemText.replace('\n', ' ').replace('\r', ' ') + "」";
            com.sun.jna.ptr.PointerByReference current = new com.sun.jna.ptr.PointerByReference();
            if (u.SendMessageTimeoutW(comboHwnd, CB_GETCURSEL, null, (Pointer) null, SMTO_ABORTIFHUNG, 2000, current) == null)
                return "CB_GETCURSEL 回读失败（目标可能无响应）";
            int selected = current.getValue() == null ? -1 : (int) Pointer.nativeValue(current.getValue());
            if (selected < 0) return "下拉框回读未选中任何项（CB_GETCURSEL=" + selected + "）";
            Pointer parent = u.GetParent(comboHwnd);
            if (parent == null) return "找不到下拉框父窗口，无法通知 CBN_SELCHANGE";
            int id = u.GetDlgCtrlID(comboHwnd);
            // WM_COMMAND: LOWORD(wParam)=控件 ID，HIWORD(wParam)=通知码；反过来会把 CBN_SELCHANGE(1) 当成 IDOK。
            long wparam = ((long) (CBN_SELCHANGE & 0xFFFF) << 16) | (id & 0xFFFF);
            if (u.SendMessageTimeoutW(parent, WM_COMMAND, new Pointer(wparam), comboHwnd, SMTO_ABORTIFHUNG, 2000,
                    new com.sun.jna.ptr.PointerByReference()) == null)
                return "WM_COMMAND(CBN_SELCHANGE) 未返回（目标可能无响应）";
            return null;
        } catch (Throwable unavailable) {
            return "Win32 下拉框选择失败：" + unavailable.getMessage();
        }
    }

    /** 多行编辑框整段替换：先核验多行 / 非只读，再 EM_SETSEL(0,-1)+EM_REPLACESEL，自动 \n→\r\n。 */
    public static String replaceMultilineEdit(Pointer editHwnd, String text) {
        if (U == null || editHwnd == null || !isWindow(editHwnd)) return "目标编辑框窗口无效";
        int style = windowStyle(editHwnd);
        if (isReadOnlyStyle(style)) return "编辑框是只读的（ES_READONLY），未写入";
        if (!isMultilineStyle(style)) return "不是多行编辑框（ES_MULTILINE），不能走 EM_REPLACESEL";
        try {
            com.sun.jna.ptr.PointerByReference result = new com.sun.jna.ptr.PointerByReference();
            if (U.SendMessageTimeoutW(editHwnd, EM_SETSEL, new Pointer(0), new Pointer(-1), SMTO_ABORTIFHUNG, 2000,
                    result) == null)
                return "EM_SETSEL 未返回（目标可能无响应）";
            Pointer done = U.SendMessageTimeoutW(editHwnd, EM_REPLACESEL, new Pointer(0),
                    new WString(normalizeMultilineText(text)), SMTO_ABORTIFHUNG, 2000,
                    new com.sun.jna.ptr.PointerByReference());
            return done == null ? "EM_REPLACESEL 未返回（目标可能无响应）" : null;
        } catch (Throwable unavailable) {
            return "EM_REPLACESEL 失败：" + unavailable.getMessage();
        }
    }

    /** 扫描同 PID、GW_OWNER == target 的可见顶层子弹窗（最多 5 个、枚举上限 5000、全程 fail-safe）。 */
    public static List<WindowInfo> ownedVisibleDialogs(final WindowInfo target) {
        final List<WindowInfo> out = new ArrayList<WindowInfo>();
        if (U == null || target == null || target.hwnd == null) return out;
        final int[] scanned = {0};
        try {
            U.EnumWindows(new User32Lib.EnumWindowsProc() {
                @Override public boolean callback(Pointer hwnd, Pointer lParam) {
                    if (++scanned[0] > 5000) return false;
                    try {
                        if (isInternalOverlay(hwnd) || hwnd.equals(target.hwnd)) return true;
                        Pointer owner = U.GetWindow(hwnd, GW_OWNER);
                        if (owner == null || !owner.equals(target.hwnd)) return true;
                        if (!U.IsWindowVisible(hwnd)) return true;
                        IntByReference pid = new IntByReference();
                        U.GetWindowThreadProcessId(hwnd, pid);
                        if (pid.getValue() != target.pid) return true;
                        RECT r = new RECT();
                        if (!U.GetWindowRect(hwnd, r) || r.right <= r.left || r.bottom <= r.top) return true;
                        char[] buf = new char[512];
                        int n = U.GetWindowTextW(hwnd, buf, buf.length);
                        out.add(new WindowInfo(hwnd, n > 0 ? new String(buf, 0, n) : "", pid.getValue(), r.left, r.top,
                                r.right - r.left, r.bottom - r.top));
                        return out.size() < 5;
                    } catch (Throwable ignored) {
                        return true;
                    }
                }
            }, null);
        } catch (Throwable unavailable) {
            return new ArrayList<WindowInfo>();
        }
        return out;
    }

    /** 当前鼠标屏幕坐标 {x,y}；非 Windows / 取不到返回 null。 */
    public static int[] cursorPosition() {
        if (U == null) return null;
        try {
            POINT pt = new POINT();
            return U.GetCursorPos(pt) ? new int[] {pt.x, pt.y} : null;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    public static boolean setCursorPosition(int x, int y) {
        if (U == null) return false;
        try { return U.SetCursorPos(x, y); }
        catch (Throwable unavailable) { return false; }
    }

    /** 登记一个内部浮窗句柄（桌面操控边框提示用）。 */
    public static void registerInternalOverlay(Pointer hwnd) {
        if (hwnd != null) registerInternalOverlay(Pointer.nativeValue(hwnd));
    }
    public static void registerInternalOverlay(long handle) {
        if (handle > 0) INTERNAL_OVERLAYS.add(handle);
    }
    public static void unregisterInternalOverlay(Pointer hwnd) {
        if (hwnd != null) unregisterInternalOverlay(Pointer.nativeValue(hwnd));
    }
    public static void unregisterInternalOverlay(long handle) {
        if (handle > 0) INTERNAL_OVERLAYS.remove(handle);
    }
    public static boolean isInternalOverlay(Pointer hwnd) {
        return hwnd != null && isInternalOverlay(Pointer.nativeValue(hwnd));
    }
    public static boolean isInternalOverlay(long handle) {
        return handle > 0 && INTERNAL_OVERLAYS.contains(handle);
    }
    static List<WindowInfo> filterInternalOverlays(List<WindowInfo> windows) {
        List<WindowInfo> out = new ArrayList<WindowInfo>();
        if (windows == null) return out;
        for (WindowInfo w : windows) if (w != null && !isInternalOverlay(w.hwnd)) out.add(w);
        return out;
    }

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

    /** 前台进程的可执行文件真实身份；查询失败返回空串，应用级名单据此失败关闭。 */
    public static String foregroundProcessPath() {
        WindowInfo foreground = foregroundWindow();
        return foreground == null ? "" : processPath(foreground.pid);
    }

    /** 指定 PID 的 exe 真实路径；查询失败 / 非 Windows / 无效 PID 返回空串（调用方 fail-closed）。 */
    public static String processPath(int pid) {
        if (K == null || pid <= 0) return "";
        Pointer process = null;
        try {
            process = K.OpenProcess(0x1000, false, pid);
            if (process == null) return "";
            char[] buffer = new char[32768];
            IntByReference length = new IntByReference(buffer.length);
            if (!K.QueryFullProcessImageNameW(process, 0, buffer, length)) return "";
            String path = new String(buffer, 0, length.getValue());
            return java.nio.file.Paths.get(path).toRealPath().toString();
        } catch (Throwable unavailable) {
            return "";
        } finally {
            if (process != null) try { K.CloseHandle(process); } catch (Throwable ignored) { }
        }
    }

    /** 指定窗口所属进程的 exe 真实路径；窗口/句柄无效或无权限返回空串。 */
    public static String windowProcessPath(long handle) {
        if (U == null || K == null || handle <= 0) return "";
        try {
            IntByReference pid = new IntByReference();
            U.GetWindowThreadProcessId(new Pointer(handle), pid);
            return processPath(pid.getValue());
        } catch (Throwable unavailable) {
            return "";
        }
    }
    public static String windowProcessPath(Pointer hwnd) {
        return hwnd == null ? "" : windowProcessPath(Pointer.nativeValue(hwnd));
    }

    /** 安全包装：句柄是否仍是有效窗口。非 Windows / 空句柄 / 异常一律 false。 */
    public static boolean isWindow(Pointer hwnd) {
        if (U == null || hwnd == null) return false;
        try { return U.IsWindow(hwnd); }
        catch (Throwable unavailable) { return false; }
    }

    /** 安全包装：窗口是否已最小化。非 Windows / 空句柄 / 异常一律 false。 */
    public static boolean isIconic(Pointer hwnd) {
        if (U == null || hwnd == null) return false;
        try { return U.IsIconic(hwnd); }
        catch (Throwable unavailable) { return false; }
    }

    /** child 的顶层根窗口是不是 root（WM_SETTEXT 归属核验：不能写到别的窗口里的控件）。 */
    public static boolean belongsToRoot(Pointer child, Pointer root) {
        if (U == null || child == null || root == null) return false;
        try {
            Pointer top = U.GetAncestor(child, GA_ROOT);
            return top != null && top.equals(root);
        } catch (Throwable unavailable) {
            return false;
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
        return filterInternalOverlays(out);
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

    /** 前台窗口的信息；没有前台窗口（桌面未激活、锁屏）或出错返回 null。 */
    public static WindowInfo foregroundWindow() {
        if (U == null) return null;
        try {
            Pointer foreground = U.GetForegroundWindow();
            return foregroundWindow(foreground, new WindowResolver() {
                @Override public WindowInfo resolve(long handle) { return describe(new Pointer(handle)); }
            });
        } catch (Throwable unavailable) {
            return null;
        }
    }
    interface WindowResolver { WindowInfo resolve(long handle); }
    static WindowInfo foregroundWindow(Pointer foreground, WindowResolver resolver) {
        if (foreground == null || isInternalOverlay(foreground)) return null;
        if (resolver == null) return null;
        try { return resolver.resolve(Pointer.nativeValue(foreground)); }
        catch (Throwable unavailable) { return null; }
    }

    /** 按句柄取顶层窗口的信息；句柄无效，或它只是某个窗口的子窗口时返回 null。 */
    public static WindowInfo topLevelWindow(long handle) {
        if (U == null || handle <= 0) return null;
        try {
            Pointer hwnd = new Pointer(handle);
            return topLevelWindow(hwnd, new WindowResolver() {
                @Override public WindowInfo resolve(long ignored) {
                    Pointer root = U.GetAncestor(new Pointer(ignored), GA_ROOT);
                    return root == null || !root.equals(new Pointer(ignored)) ? null : describe(new Pointer(ignored));
                }
            });
        } catch (Throwable unavailable) {
            return null;
        }
    }
    static WindowInfo topLevelWindow(Pointer hwnd, WindowResolver resolver) {
        if (hwnd == null || isInternalOverlay(hwnd)) return null;
        if (resolver == null) return null;
        try { return resolver.resolve(Pointer.nativeValue(hwnd)); }
        catch (Throwable unavailable) { return null; }
    }

    private static WindowInfo describe(Pointer hwnd) {
        char[] buf = new char[512];
        int n = U.GetWindowTextW(hwnd, buf, buf.length);
        RECT r = new RECT();
        if (!U.GetWindowRect(hwnd, r)) return null;
        IntByReference pid = new IntByReference();
        U.GetWindowThreadProcessId(hwnd, pid);
        return new WindowInfo(hwnd, n > 0 ? new String(buf, 0, n) : "", pid.getValue(), r.left, r.top,
                r.right - r.left, r.bottom - r.top);
    }

    /** Compatibility lookup. WindowTool uses findWindows and rejects ambiguous matches. */
    public static WindowInfo findWindow(String titlePart) {
        List<WindowInfo> matches = findWindows(titlePart);
        return matches.isEmpty() ? null : matches.get(0);
    }

    /** 激活结果（结构化状态）：调用方据此给出明确失败信息，假死 / 失效窗口绝不能签发 inputTargetId。 */
    public enum ActivateStatus {
        OK(true), ALREADY_FOREGROUND(true), HUNG(false), INVALID_WINDOW(false), UNAVAILABLE(false), FOREGROUND_LOCKED(false);
        private final boolean ok;
        ActivateStatus(boolean ok) { this.ok = ok; }
        public boolean ok() { return ok; }
    }

    /** 前台激活：所有成功建立的输入队列绑定都用原线程对成对解绑。 */
    public static boolean activate(WindowInfo w) {
        return activateWithStatus(w).ok();
    }

    /** 带结构化状态的前台激活：假死 / 失效 / 环境不支持 / 前台锁定时调用方按状态区分处理。 */
    public static ActivateStatus activateWithStatus(WindowInfo w) {
        if (U == null || K == null) return ActivateStatus.UNAVAILABLE;
        return activateWithStatus(w, U, K);
    }

    /** 安全包装：问询窗口是否假死；非 Windows / 空句柄 / 调用异常一律按「不假死」返回（不抛出）。 */
    public static boolean isHung(Pointer hwnd) {
        if (U == null || hwnd == null) return false;
        try { return U.IsHungAppWindow(hwnd); }
        catch (Throwable unavailable) { return false; }
    }

    /**
     * 激活的实现，库由调用方传入（测试里换成只记录调用的替身）。
     * 只有最小化了的窗口才 SW_RESTORE（它还原成最小化之前的样子，原本最大化就还是最大化），隐藏着的显示出来；
     * 普通窗口和最大化窗口不动大小。以前这里无条件 SW_RESTORE：对已经最大化的窗口，SW_RESTORE 是「还原」——
     * 窗口缩回没最大化时的大小，界面猛跳，之前截图里的坐标也跟着作废（2026-12-20 对标修复）。
     *
     * <p>2026-12-20 第二批：先校验句柄与假死（假死判定必须在「已在前台」早退、AttachThreadInput、ShowWindow 之前，
     * 否则会对假死线程同步调用 ShowWindow 或对假死前台 AttachThreadInput，把本线程拖死）；AttachThreadInput 全在 try 内、
     * 跳过同线程自绑定；finally 两条解绑互不阻断；BringWindowToTop 只作非致命辅助提层，不冒充 SetForegroundWindow 成功。</p>
     */
    static boolean activate(WindowInfo w, User32Lib u, Kernel32Lib k) {
        return activateWithStatus(w, u, k).ok();
    }

    static ActivateStatus activateWithStatus(WindowInfo w, User32Lib u, Kernel32Lib k) {
        if (u == null || k == null) return ActivateStatus.UNAVAILABLE;
        if (w == null || w.hwnd == null || !u.IsWindow(w.hwnd)) return ActivateStatus.INVALID_WINDOW;
        if (u.IsHungAppWindow(w.hwnd)) return ActivateStatus.HUNG;
        Pointer fg = u.GetForegroundWindow();
        if (fg != null && fg.equals(w.hwnd) && !u.IsIconic(w.hwnd) && u.IsWindowVisible(w.hwnd))
            return ActivateStatus.ALREADY_FOREGROUND;
        boolean attachedThis = false, attachedTarget = false;
        int thisThread = 0, fgThread = 0, targetThread = 0;
        try {
            if (fg != null && !u.IsHungAppWindow(fg)) {
                // 当前前台窗口自身假死：跳过 AttachThreadInput，避免把 minion 线程挂进假死输入队列
                thisThread = k.GetCurrentThreadId();
                IntByReference unused = new IntByReference();
                fgThread = u.GetWindowThreadProcessId(fg, unused);
                targetThread = u.GetWindowThreadProcessId(w.hwnd, unused);
                if (fgThread != 0 && targetThread != 0) {
                    if (thisThread != fgThread) attachedThis = u.AttachThreadInput(thisThread, fgThread, true);
                    if (targetThread != fgThread && targetThread != thisThread)
                        attachedTarget = u.AttachThreadInput(targetThread, fgThread, true);
                }
            }
            if (u.IsIconic(w.hwnd)) u.ShowWindow(w.hwnd, SW_RESTORE);
            else if (!u.IsWindowVisible(w.hwnd)) u.ShowWindow(w.hwnd, SW_SHOW);
            u.BringWindowToTop(w.hwnd);   // 非致命辅助提层：失败不阻断 SetForegroundWindow，成功也不替代焦点判定
            return u.SetForegroundWindow(w.hwnd) ? ActivateStatus.OK : ActivateStatus.FOREGROUND_LOCKED;
        } finally {
            if (attachedTarget) { try { u.AttachThreadInput(targetThread, fgThread, false); } catch (Throwable ignored) { } }
            if (attachedThis) { try { u.AttachThreadInput(thisThread, fgThread, false); } catch (Throwable ignored) { } }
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

    /** 系统 DPI 缩放（物理像素 / 本进程逻辑像素；125% → 1.25）。Screen 的 OCR 结果用它做说明；UIA 桥的物理坐标按它换算。
     *  以前这里读 LOGPIXELSX，而 DPI 不感知的进程拿到的 LOGPIXELSX 恒为 96，所以缩放下永远报 1.0——见 screenScale()。 */
    public static double dpiScale() {
        return screenScale();
    }

    private static volatile double scaleCache;

    /** 物理像素 / 本进程逻辑像素（W12）。minion 的 JVM 是 DPI 不感知的，系统把整个桌面虚拟化后再给它看：
     *  GetDeviceCaps 的 HORZRES 是虚拟化后的逻辑宽度，DESKTOPHORZRES 是物理宽度，两者之比就是缩放。
     *  截图、Robot 点击、GetWindowRect 都在这套逻辑坐标里，彼此本来就一致；只有 UIA 给的是物理像素，要除以它。
     *  这里不调 SetProcessDPIAware：那会改变整个 JavaFX 界面和截图的坐标系，且必须在建任何窗口之前调。
     *  缩放在进程生命周期内不变，算一次缓存。 */
    public static double screenScale() {
        double cached = scaleCache;
        if (cached > 0) return cached;
        double scale = 1.0;
        if (U != null && G != null) {
            Pointer dc = null;
            try {
                dc = U.GetDC(null);
                if (dc != null) {
                    int logical = G.GetDeviceCaps(dc, HORZRES), physical = G.GetDeviceCaps(dc, DESKTOPHORZRES);
                    scale = U.IsProcessDPIAware() ? 1.0 : DpiMapper.scaleOf(physical, logical);
                }
            } catch (Throwable unavailable) {
                scale = 1.0;
            } finally {
                if (dc != null) try { U.ReleaseDC(null, dc); } catch (Throwable ignored) { }
            }
        }
        scaleCache = scale;
        return scale;
    }

    public static final class MenuItem {
        public final int index;
        public final String text;
        public final int x, y, w, h;
        public final boolean enabled;
        MenuItem(int index, String text, int x, int y, int w, int h, boolean enabled) {
            this.index = index; this.text = text; this.x = x; this.y = y; this.w = w; this.h = h; this.enabled = enabled;
        }
    }

    /** 顶层窗口菜单栏上的各项（按位置；坐标是本进程的逻辑坐标，不必再换算）。分隔线没有文字，自然被跳过。
     *  UIA 在有的系统上不暴露传统程序的菜单栏（Win11 + .NET 4.8 的客户端就没有），ui_tree 用这份直读结果补齐。 */
    public static List<MenuItem> menuBar(Pointer hwnd) {
        List<MenuItem> out = new ArrayList<MenuItem>();
        if (U == null || hwnd == null) return out;
        try {
            Pointer menu = U.GetMenu(hwnd);
            int count = menu == null ? 0 : U.GetMenuItemCount(menu);
            for (int i = 0; i < count; i++) {
                // 不按 GetMenuState 里的 0x800 位判断分隔线：高位里还有未公开的标志（实测“文件”就带着它），只认文字和矩形
                int state = U.GetMenuState(menu, i, MF_BYPOSITION);
                char[] buf = new char[256];
                int len = U.GetMenuStringW(menu, i, buf, buf.length, MF_BYPOSITION);
                RECT r = new RECT();
                if (len <= 0 || !U.GetMenuItemRect(hwnd, menu, i, r)) continue;
                if (r.right <= r.left || r.bottom <= r.top) continue;
                out.add(new MenuItem(i, menuText(new String(buf, 0, len)), r.left, r.top, r.right - r.left, r.bottom - r.top,
                        (state & (MF_GRAYED | MF_DISABLED)) == 0));
            }
        } catch (Throwable unavailable) {
        }
        return out;
    }

    /** 菜单项文字里的加速键标记：&F → F（只去掉 & 本身，字母是要显示的），&& → &。和资源管理器、UIA 显示的一致。 */
    static String menuText(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '&') { out.append(c); continue; }
            if (i + 1 >= raw.length()) continue;   // 末尾孤零零的 & 什么也不显示
            if (raw.charAt(i + 1) == '&') { out.append('&'); i++; }   // && 是字面的 &
            // 其余情况只吞掉 &，下一个字符照常输出
        }
        return out.toString().trim();
    }

    public static String windowClass(Pointer hwnd) {
        if (U == null || hwnd == null) return "";
        try {
            char[] buf = new char[256];
            int n = U.GetClassNameW(hwnd, buf, buf.length);
            return n > 0 ? new String(buf, 0, n) : "";
        } catch (Throwable unavailable) {
            return "";
        }
    }

    /** parent 的第一个指定类名的直接子窗口（after=null）；找不到返回 null。 */
    public static Pointer childWindow(Pointer parent, Pointer after, String className) {
        if (U == null || parent == null || className == null) return null;
        try {
            return U.FindWindowExW(parent, after, new WString(className), null);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** 类名像不像可输入文本的编辑框（Edit / RichEdit / WindowsForms10.EDIT…）。ui_set_value 的 WM_SETTEXT 兜底只对这类控件做。 */
    static boolean isEditLike(String className) {
        return className != null && className.toLowerCase(java.util.Locale.ROOT).contains("edit");
    }

    /** 读别的进程里控件的文字（WM_GETTEXT，带超时）。GetWindowTextW 读不到其他进程里无标题控件的文字。 */
    public static String controlText(Pointer hwnd) {
        if (U == null || hwnd == null) return "";
        try {
            char[] buf = new char[4096];
            com.sun.jna.ptr.PointerByReference result = new com.sun.jna.ptr.PointerByReference();
            Pointer done = U.SendMessageTimeoutW(hwnd, WM_GETTEXT, new Pointer(buf.length), buf, SMTO_ABORTIFHUNG, 2000, result);
            if (done == null) return "";
            int n = Math.min(result.getValue() == null ? 0 : (int) Pointer.nativeValue(result.getValue()), buf.length);
            return n > 0 ? new String(buf, 0, n) : "";
        } catch (Throwable unavailable) {
            return "";
        }
    }

    /** 往别的进程的编辑框里写文字（WM_SETTEXT，带超时）：不需要焦点，不发按键。只应对 isEditLike 的控件调用。 */
    public static boolean setControlText(Pointer hwnd, String text) {
        if (U == null || hwnd == null || text == null || text.indexOf('\0') >= 0) return false;
        try {
            return U.SendMessageTimeoutW(hwnd, WM_SETTEXT, null, new WString(text), SMTO_ABORTIFHUNG, 2000,
                    new com.sun.jna.ptr.PointerByReference()) != null;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** 逻辑坐标 (x,y) 处最上层的窗口是不是 root 自己或它的子窗口：用来确认要点的地方没被别的窗口盖住。 */
    public static boolean pointBelongsTo(int x, int y, Pointer root) {
        if (U == null || root == null) return false;
        try {
            POINT.ByValue pt = new POINT.ByValue();
            pt.x = x; pt.y = y;
            Pointer hit = U.WindowFromPoint(pt);
            if (hit == null) return false;
            Pointer top = U.GetAncestor(hit, GA_ROOT);
            return root.equals(top != null ? top : hit);
        } catch (Throwable unavailable) {
            return false;
        }
    }
}
