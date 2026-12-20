package com.minion.core.tools.system;

import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.NativeLibraryBootstrap;
import com.sun.jna.Native;
import com.sun.jna.win32.StdCallLibrary;

import java.util.Locale;

/**
 * 长任务防休眠（M4-B，Kimi Code prevent-lid-sleep 对齐）：只调用 Win7 就有的 kernel32!SetThreadExecutionState。
 *
 * <p>活跃计数从 0 变 1 时调用 {@code ES_CONTINUOUS | ES_SYSTEM_REQUIRED (0x80000001)}，归零时恢复
 * {@code ES_CONTINUOUS (0x80000000)}；嵌套 acquire/release 只在边界真正调用原生函数，不会因为每轮工具动作抖动。
 * 非 Windows / 原生加载失败 / 调用返回 0 时自动降级 no-op（本次及后续 acquire 都不再尝试原生调用），绝不抛给业务。</p>
 *
 * <p>Win32 的 SetThreadExecutionState 按线程生效：生产接入点在同一个线程上 acquire / finally release
 * （批量线程、定时回合线程、子 Agent 线程）；若未来跨线程 release，调用线程需自行保证同一线程收尾。
 * 单测通过 {@link NativePeer} 注入替身，不触发真实原生调用；Maven surefire 用系统属性
 * {@code minion.sleepInhibitor.disabled=true} 让其它单测里的默认共享实例也不碰真实 API。</p>
 */
public final class SleepInhibitor {
    /** 连续执行（不重置之前的状态） */
    public static final long ES_CONTINUOUS = 0x80000000L;
    /** 阻止系统睡眠 */
    public static final long ES_SYSTEM_REQUIRED = 0x00000001L;
    /** 保持系统不休眠的完整标志（Win7 兼容） */
    public static final long ACQUIRE_FLAGS = ES_CONTINUOUS | ES_SYSTEM_REQUIRED;
    /** 恢复默认（只保留连续语义，不再要求系统保持唤醒） */
    public static final long RELEASE_FLAGS = ES_CONTINUOUS;
    /** 防止异常路径把计数打成负数 / 溢出；正常业务远达不到 */
    static final int MAX_HOLDERS = 10000;

    /** 可注入原生替身：返回 true 表示 SetThreadExecutionState 非零（成功），false 表示失败 */
    public interface NativePeer {
        boolean setThreadExecutionState(long flags);
    }

    /** 一次持有凭据；close 幂等（重复调用只释放一次） */
    public interface Lease extends AutoCloseable {
        @Override void close();
    }

    private interface Kernel32 extends StdCallLibrary {
        int SetThreadExecutionState(int flags);
    }

    private static final NativePeer NOOP_OK = new NativePeer() {
        @Override public boolean setThreadExecutionState(long flags) { return true; }
    };

    private static final NativePeer NOOP_FAIL = new NativePeer() {
        @Override public boolean setThreadExecutionState(long flags) { return false; }
    };

    private static final class Win32Peer implements NativePeer {
        private volatile Kernel32 api;
        private volatile boolean loadFailed;

        private Kernel32 api() {
            if (api == null && !loadFailed) {
                synchronized (this) {
                    if (api == null && !loadFailed) {
                        try {
                            NativeLibraryBootstrap.prepare();
                            api = Native.load("kernel32", Kernel32.class);
                        } catch (Throwable unavailable) {
                            loadFailed = true;
                        }
                    }
                }
            }
            return api;
        }

        @Override public boolean setThreadExecutionState(long flags) {
            Kernel32 nativeApi = api();
            if (nativeApi == null) return false;
            try {
                return nativeApi.SetThreadExecutionState((int) flags) != 0;
            } catch (Throwable unavailable) {
                loadFailed = true;
                return false;
            }
        }
    }

    private static NativePeer defaultPeer() {
        if (Boolean.getBoolean("minion.sleepInhibitor.disabled")) return NOOP_OK;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.startsWith("windows")) return NOOP_FAIL;
        return new Win32Peer();
    }

    private static final SleepInhibitor SHARED = new SleepInhibitor(defaultPeer());

    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override public void run() { SHARED.releaseAll(); }
            }, "minion-sleep-inhibitor-release"));
        } catch (Throwable ignored) { }
    }

    private final NativePeer peer;
    private final Object lock = new Object();
    private int holders;
    private boolean unavailable;

    /** 测试 / 嵌入注入：传入替身，单测零真实原生调用。null 视为失败 no-op。 */
    public SleepInhibitor(NativePeer peer) {
        this.peer = peer == null ? NOOP_FAIL : peer;
    }

    /** 进程共享实例（生产接入点都用它；Maven 单测里默认 no-op 替代真实 API） */
    public static SleepInhibitor shared() { return SHARED; }

    /** 嵌套获取；计数 0→1 时调用原生 ACQUIRE_FLAGS；原生失败后本实例自动降级 no-op（不增加计数） */
    public void acquire() {
        synchronized (lock) {
            if (unavailable || holders >= MAX_HOLDERS) return;
            if (holders == 0 && !apply(ACQUIRE_FLAGS)) {
                unavailable = true;
                return;
            }
            holders++;
        }
    }

    /** 嵌套释放；幂等（没有持有或多余释放是 no-op）；计数 1→0 时调用原生 RELEASE_FLAGS */
    public void release() {
        synchronized (lock) {
            if (holders <= 0) return;
            holders--;
            if (holders == 0 && !unavailable) apply(RELEASE_FLAGS);
        }
    }

    /** try-with-resources 凭据；close 幂等 */
    public Lease lease() {
        acquire();
        return new Lease() {
            private boolean closed;
            @Override public void close() {
                synchronized (this) {
                    if (closed) return;
                    closed = true;
                }
                release();
            }
        };
    }

    /** 应用关闭 / 急停兜底：无论嵌套多少层都归零并恢复一次 */
    public void releaseAll() {
        synchronized (lock) {
            if (holders <= 0) { holders = 0; return; }
            holders = 0;
            if (!unavailable) apply(RELEASE_FLAGS);
        }
    }

    /** 当前嵌套活跃计数（诊断 / 单测；0 = 未防休眠） */
    public int activeCount() {
        synchronized (lock) { return holders; }
    }

    /** 原生是否已降级不可用（诊断 / 单测） */
    public boolean unavailable() {
        synchronized (lock) { return unavailable; }
    }

    private boolean apply(long flags) {
        try {
            return peer.setThreadExecutionState(flags);
        } catch (Throwable failed) {
            try { DiagnosticLog.warn("system", "SetThreadExecutionState(" + Long.toHexString(flags) + ") 失败，防休眠降级: " + failed); }
            catch (Throwable ignored) { }
            return false;
        }
    }
}
