package com.minion.core.tools.computeruse;

import com.sun.jna.Callback;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.win32.StdCallLibrary;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 全局物理 Esc；合成按键被排除，回调线程只投递一个停止信号。 */
public final class PhysicalEscHook implements AutoCloseable {
    private final Runnable stop;
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile boolean running;
    private volatile int threadId;
    private volatile Pointer hook;
    private User32 user32;
    private Kernel32 kernel32;
    private HookProc callback;
    private ExecutorService dispatcher;

    public PhysicalEscHook(Runnable stop) { this.stop = stop; }

    public synchronized boolean start() {
        if (running) return true;
        if (stop == null || !System.getProperty("os.name", "").toLowerCase().startsWith("windows")) return false;
        try {
            com.minion.core.tools.NativeLibraryBootstrap.prepare();
            user32 = Native.loadLibrary("user32", User32.class);
            kernel32 = Native.loadLibrary("kernel32", Kernel32.class);
        } catch (Throwable unavailable) { user32 = null; kernel32 = null; return false; }
        dispatcher = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "minion-esc-stop"); t.setDaemon(true); return t; });
        running = true;
        Thread thread = new Thread(this::messageLoop, "minion-physical-esc");
        thread.setDaemon(true); thread.start();
        return true;
    }

    public boolean running() { return running; }
    boolean installed() { return hook != null; }

    static boolean physicalEscape(int message, int virtualKey, int flags) {
        return (message == 0x100 || message == 0x104) && virtualKey == 0x1B && (flags & 0x10) == 0;
    }

    private void messageLoop() {
        threadId = kernel32.GetCurrentThreadId();
        callback = new HookProc() {
            @Override public Pointer callback(int code, Pointer wParam, Pointer lParam) {
                if (code == 0) {
                    Kbd event = new Kbd(lParam);
                    if (physicalEscape((int) Pointer.nativeValue(wParam), event.vkCode, event.flags) && queued.compareAndSet(false, true)) {
                        try {
                            dispatcher.execute(() -> {
                                queued.set(false);
                                if (running) stop.run();
                            });
                        } catch (java.util.concurrent.RejectedExecutionException closing) { queued.set(false); }
                    }
                }
                return user32.CallNextHookEx(hook, code, wParam, lParam);
            }
        };
        hook = user32.SetWindowsHookExW(13, callback, null, 0);
        if (hook == null) { running = false; return; }
        Msg msg = new Msg();
        while (running) {
            int result = user32.GetMessageW(msg, null, 0, 0);
            if (result <= 0) break;
            user32.TranslateMessage(msg); user32.DispatchMessageW(msg);
        }
        Pointer installed = hook; hook = null;
        if (installed != null) user32.UnhookWindowsHookEx(installed);
        running = false;
    }

    @Override public synchronized void close() {
        running = false;
        if (user32 != null && threadId != 0) user32.PostThreadMessageW(threadId, 0x12, null, null);
        if (dispatcher != null) dispatcher.shutdownNow();
    }

    interface User32 extends StdCallLibrary {
        interface StdCallback extends StdCallLibrary.StdCallCallback { }
        Pointer SetWindowsHookExW(int idHook, HookProc proc, Pointer module, int threadId);
        Pointer CallNextHookEx(Pointer hook, int code, Pointer wParam, Pointer lParam);
        boolean UnhookWindowsHookEx(Pointer hook);
        int GetMessageW(Msg msg, Pointer window, int min, int max);
        boolean TranslateMessage(Msg msg);
        Pointer DispatchMessageW(Msg msg);
        boolean PostThreadMessageW(int threadId, int message, Pointer wParam, Pointer lParam);
    }

    interface Kernel32 extends StdCallLibrary { int GetCurrentThreadId(); }

    interface HookProc extends User32.StdCallback {
        Pointer callback(int code, Pointer wParam, Pointer lParam);
    }

    public static class Kbd extends Structure {
        public int vkCode, scanCode, flags, time;
        public Pointer extraInfo;
        public Kbd() { }
        Kbd(Pointer pointer) { super(pointer); read(); }
        @Override protected List<String> getFieldOrder() { return Arrays.asList("vkCode", "scanCode", "flags", "time", "extraInfo"); }
    }

    public static class Msg extends Structure {
        public Pointer hwnd;
        public int message;
        public Pointer wParam, lParam;
        public int time, x, y;
        @Override protected List<String> getFieldOrder() { return Arrays.asList("hwnd", "message", "wParam", "lParam", "time", "x", "y"); }
    }
}
