package com.minion.core.tools.browser;

import com.minion.core.tools.NativeLibraryBootstrap;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * minion 自己启动的那个 Chrome 的窗口（2026-12-18，用户要求：minion 一打开浏览器，工作区右侧就直接显示页面）：
 * Chrome 的窗口一起来就把它放到 minion 主窗口的后面——位置大小不动、不激活它，Chrome 刚抢走的前台还给 minion；
 * 页面在右侧「浏览器」面板里看（启动参数带了防遮挡那一组，被 minion 盖住也照常出画面）。要亲手在页面上操作
 * （登录、输验证码）时用面板上的「显示窗口」。
 *
 * <p>只认 minion 自己直接起出来的那个 chrome.exe（按进程号）的、看得见的顶层窗口，别的 Chrome 一概不碰；
 * 窗口一直不出来（启动慢、起不来、无头模式）或者本地库加载不了，就什么都不做。只在窗口刚出来那两三秒里管它：
 * 之后用户自己把 Chrome 点到前面，这里不会再把它压回去。
 *
 * <p>面板发现「被盖住就不出画面」（旧版 Chrome 上防遮挡参数不起作用）时调一次 {@link #bringToFront()} 把窗口放回去；
 * 这一次之后不再自动动窗口——否则会和用户「点回 minion」打架，那种时候由用户点「显示窗口」（面板点这个按钮前也先调它一次：
 * 看守线程就此收手，不会把用户要看的东西又压回去）。
 *
 * <p>Chrome 抢到的前台还不给 minion（系统不让，或者 minion 自己最小化着）的时候不放：把 Chrome 放回最前面、从此不管它——
 * 一个看不见的窗口占着键盘，比 Chrome 挡在前面糟得多。
 *
 * <p>线程：{@link #putBehind} 起一条守护线程去做，不等窗口（启动 Chrome 的那一路是工具线程）。
 */
public final class BrowserWindow {

    /** 系统调用（测试换成替身） */
    public interface Native {
        /** 本地库能不能用 */
        boolean available();
        /** minion 直接起出来的那个进程的进程号；拿不到是 0 */
        long pidOf(Process chrome);
        /** minion 这个进程直接起出来的 chrome.exe 的进程号（进程句柄拿不到时用）；拿不到是空集 */
        Set<Long> childChromePids();
        /** 这个进程此刻看得见的 Chrome 顶层窗口（窗口类 Chrome_WidgetWin_1） */
        List<Long> visibleWindows(long pid);
        /** 把 hwnd 放到 front 这个窗口的后面：不改位置大小、不激活 */
        boolean placeBehind(long hwnd, long front);
        /** 把 hwnd 放到最前面（不激活） */
        boolean bringToTop(long hwnd);
        /** 现在的前台窗口；没有是 0 */
        long foreground();
        /** 把前台给 hwnd */
        boolean activate(long hwnd);
    }

    /** Chrome 的窗口最迟这么久还没出来就不管了 */
    static final long WAIT_MS = 15000;
    /** 窗口出来之后再把守这么久：Chrome 启动途中可能自己又把窗口提到前面 */
    static final long SETTLE_MS = 2500;
    /** 找窗口的间隔：隔得越久，Chrome 在 minion 前面露出来的那一下越明显 */
    static final long STEP_MS = 25;

    /** 系统调用；null = 还没用到（第一次真要动窗口的时候才加载本地库——无头模式、命令行、附着模式下永远不加载） */
    private volatile Native win;
    private final long waitMs, settleMs, stepMs;
    /** 下面三样只在 {@link #lock} 里读写：放到 minion 后面去的那些窗口（空 = 没放过）、放成功过而且还没有「放回前面」、
     *  代次（每叫一次「放回前面」/「忘掉」就加一：看守线程发现和自己的那一代不一样了就收手） */
    private final Object lock = new Object();
    private List<Long> placed = Collections.<Long>emptyList();
    private boolean behind;
    private int generation;

    public BrowserWindow() { this(null, WAIT_MS, SETTLE_MS, STEP_MS); }

    /** 给了系统调用和三个时限（测试用：把时限缩短） */
    public BrowserWindow(Native win, long waitMs, long settleMs, long stepMs) {
        this.win = win;
        this.waitMs = waitMs;
        this.settleMs = settleMs;
        this.stepMs = stepMs;
    }

    private Native nativeCalls() {
        Native loaded = win;
        if (loaded != null) return loaded;
        synchronized (this) {
            if (win == null) win = load();
            return win;
        }
    }

    private static Native load() {
        Native jna = null;
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) jna = Jna.load();
        return jna != null ? jna : UNAVAILABLE;
    }

    private static final Native UNAVAILABLE = new Native() {
        @Override public boolean available() { return false; }
        @Override public long pidOf(Process chrome) { return 0; }
        @Override public Set<Long> childChromePids() { return Collections.<Long>emptySet(); }
        @Override public List<Long> visibleWindows(long pid) { return Collections.<Long>emptyList(); }
        @Override public boolean placeBehind(long hwnd, long front) { return false; }
        @Override public boolean bringToTop(long hwnd) { return false; }
        @Override public long foreground() { return 0; }
        @Override public boolean activate(long hwnd) { return false; }
    };

    public boolean available() { return nativeCalls().available(); }

    /** minion 刚起了一个 Chrome：它的窗口一出来就放到 minion 主窗口（{@code mainWindow}，现场取句柄）后面。立刻返回，不等窗口 */
    public void putBehind(Process chrome, LongSupplier mainWindow) {
        final int mine;
        synchronized (lock) { mine = reset(); }
        // 没有主窗口可垫（命令行、旧版界面没有登记过）：Chrome 照常在最前面，本地库也不去加载
        if (chrome == null || mainWindow == null) return;
        final Native w = nativeCalls();
        if (!w.available()) return;
        Thread worker = new Thread(() -> keepBehind(w, chrome, mainWindow, mine), "minion-browser-window");
        worker.setDaemon(true);
        worker.start();
    }

    /** 这个 Chrome 的窗口是我们放到 minion 后面的，而且还没有放回前面过 */
    public boolean behind() { synchronized (lock) { return behind; } }

    /** 把我们放到后面的窗口放回最前面（不激活）。只有确实是放到后面的才做；做过一次之后就不再是了，看守线程也就收手。有没有动到窗口 */
    public boolean bringToFront() {
        final List<Long> ours;
        synchronized (lock) {
            if (!behind) return false;
            ours = placed;
            reset();
        }
        boolean moved = false;
        for (long hwnd : ours) moved |= win.bringToTop(hwnd);
        return moved;
    }

    /** Chrome 关了 / 换了一个：忘掉之前放过的窗口 */
    public void forget() { synchronized (lock) { reset(); } }

    /** 忘掉放过的窗口、让现在的看守线程收手（代次加一）；新的代次。要在 lock 里调 */
    private int reset() {
        generation++;
        behind = false;
        placed = Collections.<Long>emptyList();
        return generation;
    }

    /** 看守线程有没有被叫停（放回前面 / 忘掉了 / 换了一代） */
    private boolean keeping(int mine) { synchronized (lock) { return generation == mine; } }

    /** 镜像线程之外的一条守护线程：等窗口 → 放到后面 → 再看守一小会儿 */
    private void keepBehind(Native w, Process chrome, LongSupplier mainWindow, int mine) {
        try {
            Set<Long> pids = Collections.<Long>emptySet();
            List<Long> windows = Collections.<Long>emptyList();
            long until = System.currentTimeMillis() + waitMs;
            while (keeping(mine) && System.currentTimeMillis() < until && chrome.isAlive()) {
                pids = processesOf(w, chrome);
                if (!pids.isEmpty()) {
                    windows = windowsOf(w, pids);
                    if (!windows.isEmpty()) break;
                }
                Thread.sleep(stepMs);
            }
            if (windows.isEmpty() || !keeping(mine)) return;
            long settle = System.currentTimeMillis() + settleMs;
            while (keeping(mine) && System.currentTimeMillis() < settle && chrome.isAlive()) {
                long front = 0;
                try { front = mainWindow.getAsLong(); } catch (RuntimeException | LinkageError noHandle) { front = 0; }
                if (front != 0) for (long hwnd : windowsOf(w, pids)) if (!place(w, hwnd, front, mine)) return;
                Thread.sleep(stepMs * 3);
            }
        } catch (InterruptedException minionIsExiting) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | LinkageError systemCallFailed) { /* 管不了就不管：Chrome 留在原地，面板照常 */ }
    }

    /** @return false = 收手了（这个窗口刚被原样放回最前面，或者已经把所有窗口放回最前面），这里不再管它 */
    private boolean place(Native w, long hwnd, long front, int mine) {
        if (!w.placeBehind(hwnd, front)) return true;
        List<Long> known = null;
        boolean stale = false, notReturned = false;
        synchronized (lock) {
            // 压下去的这一下中间被叫停了（「显示窗口」/ 关了 Chrome）：这一下不算，原样放回去。
            // 认代次、记窗口、还前台放在同一把锁里：「放回前面」要么整件在这之前（这里就收手），
            // 要么整件在这之后（那时窗口已经压好、前台已经还完），不会夹在中间
            if (generation != mine) stale = true;
            else {
                known = new ArrayList<Long>(placed);
                if (!known.contains(hwnd)) known.add(hwnd);
                placed = known;
                behind = true;
                // Chrome 刚才抢到的前台还给 minion。还不回去（系统不让 / minion 自己最小化着）就不能把它留在看不见的地方
                if (w.foreground() == hwnd) notReturned = !w.activate(front);
            }
        }
        if (stale) { w.bringToTop(hwnd); return false; }
        if (notReturned) {
            // 放回最前面、从此不管——一个看不见的窗口占着键盘，比 Chrome 挡在前面糟得多
            for (long one : known) w.bringToTop(one);
            forget();
            return false;
        }
        return true;
    }

    private Set<Long> processesOf(Native w, Process chrome) {
        Set<Long> pids = new HashSet<Long>();
        long own = w.pidOf(chrome);
        if (own > 0) pids.add(own);
        else pids.addAll(w.childChromePids());
        return pids;
    }

    private static List<Long> windowsOf(Native w, Set<Long> pids) {
        List<Long> out = new ArrayList<Long>();
        for (long pid : pids) out.addAll(w.visibleWindows(pid));
        return out;
    }

    // ==================== 真的系统调用（纯 JNA 自声明接口，和 WindowsJobObjects / Win32Gui 同一种写法） ====================

    interface Kernel32 extends StdCallLibrary {
        Pointer CreateToolhelp32Snapshot(int flags, int processId);
        boolean Process32FirstW(Pointer snapshot, ProcessEntry32 entry);
        boolean Process32NextW(Pointer snapshot, ProcessEntry32 entry);
        boolean CloseHandle(Pointer handle);
        int GetCurrentProcessId();
        int GetProcessId(Pointer process);
    }

    interface User32 extends StdCallLibrary {
        /** Win32 的回调在 32 位上是 stdcall：要继承 StdCallCallback（64 位上两种写法一样） */
        interface EnumProc extends StdCallLibrary.StdCallCallback { boolean callback(Pointer hwnd, Pointer extra); }
        boolean EnumWindows(EnumProc proc, Pointer extra);
        int GetClassNameW(Pointer hwnd, char[] text, int max);
        int GetWindowTextW(Pointer hwnd, char[] text, int max);
        int GetWindowThreadProcessId(Pointer hwnd, IntByReference pid);
        boolean IsWindowVisible(Pointer hwnd);
        boolean SetWindowPos(Pointer hwnd, Pointer insertAfter, int x, int y, int width, int height, int flags);
        Pointer GetForegroundWindow();
        boolean SetForegroundWindow(Pointer hwnd);
        boolean IsIconic(Pointer hwnd);
    }

    public static class ProcessEntry32 extends Structure {
        public int dwSize;
        public int cntUsage;
        public int th32ProcessID;
        public Pointer th32DefaultHeapID;   // ULONG_PTR
        public int th32ModuleID;
        public int cntThreads;
        public int th32ParentProcessID;
        public int pcPriClassBase;
        public int dwFlags;
        public char[] szExeFile = new char[260];
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("dwSize", "cntUsage", "th32ProcessID", "th32DefaultHeapID", "th32ModuleID",
                    "cntThreads", "th32ParentProcessID", "pcPriClassBase", "dwFlags", "szExeFile");
        }
    }

    private static final int TH32CS_SNAPPROCESS = 0x00000002;
    private static final Pointer INVALID_HANDLE_VALUE = new Pointer(-1L);
    private static final int SWP_NOSIZE = 0x0001, SWP_NOMOVE = 0x0002, SWP_NOACTIVATE = 0x0010, SWP_NOOWNERZORDER = 0x0200;
    /** HWND_TOP：传空指针 */
    private static final Pointer HWND_TOP = null;
    private static final String CHROME_WINDOW_CLASS = "Chrome_WidgetWin_1";

    private static final class Jna implements Native {
        final Kernel32 k;
        final User32 u;

        Jna(Kernel32 k, User32 u) { this.k = k; this.u = u; }

        static Jna load() {
            try {
                NativeLibraryBootstrap.prepare();
                // 这里要写全名：外层的 Native 是本类自己的那个接口，会把 com.sun.jna.Native 挡住
                return new Jna(com.sun.jna.Native.load("kernel32", Kernel32.class), com.sun.jna.Native.load("user32", User32.class));
            } catch (Throwable unavailable) {
                return null;   // 本地库加载不了：窗口功能不可用，别的照常
            }
        }

        /** Java 8 的 ProcessImpl.handle（进程句柄）；反射不到是 null */
        private static final Field PROCESS_HANDLE = processHandleField();

        private static Field processHandleField() {
            try {
                Field field = Class.forName("java.lang.ProcessImpl").getDeclaredField("handle");
                field.setAccessible(true);
                return field;
            } catch (Exception unavailable) { return null; }
        }

        @Override public boolean available() { return true; }

        @Override public long pidOf(Process chrome) {
            try {
                if (PROCESS_HANDLE == null) return 0;
                long handle = PROCESS_HANDLE.getLong(chrome);
                return handle == 0 ? 0 : k.GetProcessId(new Pointer(handle)) & 0xFFFFFFFFL;
            } catch (Exception | LinkageError no) { return 0; }
        }

        @Override public Set<Long> childChromePids() {
            Set<Long> out = new HashSet<Long>();
            Pointer snapshot = k.CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
            if (snapshot == null || INVALID_HANDLE_VALUE.equals(snapshot)) return out;
            try {
                long me = k.GetCurrentProcessId() & 0xFFFFFFFFL;
                ProcessEntry32 entry = new ProcessEntry32();
                entry.dwSize = entry.size();
                if (!k.Process32FirstW(snapshot, entry)) return out;
                do {
                    String raw = new String(entry.szExeFile);
                    int end = raw.indexOf('\0');
                    String exe = end < 0 ? raw : raw.substring(0, end);
                    if (entry.th32ParentProcessID == me && "chrome.exe".equalsIgnoreCase(exe)) out.add(entry.th32ProcessID & 0xFFFFFFFFL);
                    entry.dwSize = entry.size();
                } while (k.Process32NextW(snapshot, entry));
            } catch (RuntimeException | LinkageError unreadable) { return out; }
            finally { try { k.CloseHandle(snapshot); } catch (RuntimeException | LinkageError ignored) { } }
            return out;
        }

        @Override public List<Long> visibleWindows(final long pid) {
            final List<Long> out = new ArrayList<Long>();
            final IntByReference owner = new IntByReference();
            User32.EnumProc each = new User32.EnumProc() {
                @Override public boolean callback(Pointer hwnd, Pointer extra) {
                    try {
                        if (!u.IsWindowVisible(hwnd)) return true;
                        u.GetWindowThreadProcessId(hwnd, owner);
                        if ((owner.getValue() & 0xFFFFFFFFL) != pid) return true;
                        char[] cls = new char[128];
                        int n = u.GetClassNameW(hwnd, cls, cls.length);
                        if (n <= 0 || !CHROME_WINDOW_CLASS.equals(new String(cls, 0, n))) return true;   // 菜单、提示条这类不是它
                        char[] title = new char[8];
                        if (u.GetWindowTextW(hwnd, title, title.length) <= 0) return true;             // 还没画出内容 / 没标题的窗口先不管
                        out.add(Pointer.nativeValue(hwnd));
                    } catch (RuntimeException | LinkageError failed) { return true; }
                    return true;
                }
            };
            u.EnumWindows(each, null);
            return out;
        }

        @Override public boolean placeBehind(long hwnd, long front) {
            return u.SetWindowPos(new Pointer(hwnd), new Pointer(front), 0, 0, 0, 0, SWP_NOSIZE | SWP_NOMOVE | SWP_NOACTIVATE | SWP_NOOWNERZORDER);
        }

        @Override public boolean bringToTop(long hwnd) {
            return u.SetWindowPos(new Pointer(hwnd), HWND_TOP, 0, 0, 0, 0, SWP_NOSIZE | SWP_NOMOVE | SWP_NOACTIVATE);
        }

        @Override public long foreground() {
            Pointer fg = u.GetForegroundWindow();
            return fg == null ? 0 : Pointer.nativeValue(fg);
        }

        /** minion 自己最小化着的时候不算数：前台给它用户也看不见（还不了就不放，见 place） */
        @Override public boolean activate(long hwnd) {
            Pointer h = new Pointer(hwnd);
            if (u.IsIconic(h)) return false;
            return u.SetForegroundWindow(h);
        }
    }
}
