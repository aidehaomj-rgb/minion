package com.minion.core.tools.computeruse;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

/**
 * 桌面窗口权限完整性 / 可达性只读分类（P0-B B2.3，UIPI 缺口补齐）。
 * 全部 Win32 查询经可注入 {@link IntegrityPeer}：单测用假 peer 喂组合，绝不在单测开真实管理员窗口；
 * 默认 Win32Peer 只做只读 TokenElevation / IsHungAppWindow / IsIconic 查询，任何异常内部吞掉转 UNKNOWN，不抛未捕获异常。
 */
public final class DesktopIntegrityClassifier {
    public static final String SAME_INTEGRITY_OK = "SAME_INTEGRITY_OK";
    public static final String UIPI_TARGET_ELEVATED = "UIPI_TARGET_ELEVATED";
    public static final String INTEGRITY_UNKNOWN_ACCESS_DENIED = "INTEGRITY_UNKNOWN_ACCESS_DENIED";
    public static final String WINDOW_HUNG = "WINDOW_HUNG";
    public static final String WINDOW_MINIMIZED_BACKGROUND_UNSUPPORTED = "WINDOW_MINIMIZED_BACKGROUND_UNSUPPORTED";
    public static final String SESSION_LOCKED_OR_RDP = "SESSION_LOCKED_OR_RDP";

    public static final String MANUAL_TAKEOVER_HINT = "请留人工接管处理（不强行注入输入、绝不回退坐标点击）";

    public enum TokenState { ELEVATED, NOT_ELEVATED, ACCESS_DENIED, UNKNOWN }

    public interface IntegrityPeer {
        TokenState targetElevation(int pid);
        TokenState selfElevation();
        default boolean isHung(long hwnd) { return false; }
        default boolean isIconic(long hwnd) { return false; }
        default boolean isSessionLocked() { return false; }
    }

    public static final class Result {
        public final String code;
        public final boolean block;
        public final String advice;
        public final TokenState targetToken;
        public final TokenState selfToken;

        Result(String code, boolean block, String advice, TokenState targetToken, TokenState selfToken) {
            this.code = code;
            this.block = block;
            this.advice = advice == null ? "" : advice;
            this.targetToken = targetToken == null ? TokenState.UNKNOWN : targetToken;
            this.selfToken = selfToken == null ? TokenState.UNKNOWN : selfToken;
        }
    }

    public static Result classify(long hwnd, int pid, boolean backgroundRequired, IntegrityPeer peer) {
        return classify(hwnd, pid, backgroundRequired, peer, true);
    }

    /**
     * 分类顺序：锁屏/RDP 信号 → 假死 → 后台最小化 → 目标提升而自身未提升 → 目标令牌拒绝访问/读取失败。
     * blockUnknown=false 时「非拒绝访问原因的读不到令牌」（如单测里的虚构 pid）只标代码不拦截，避免误伤普通环境既有测试。
     */
    public static Result classify(long hwnd, int pid, boolean backgroundRequired, IntegrityPeer peer, boolean blockUnknown) {
        IntegrityPeer p = peer == null ? defaultPeer() : peer;
        if (safeLocked(p))
            return new Result(SESSION_LOCKED_OR_RDP, true, "会话可能已锁屏或 RDP 断开，拒绝桌面写动作，" + MANUAL_TAKEOVER_HINT, null, null);
        if (hwnd > 0 && safeHung(p, hwnd))
            return new Result(WINDOW_HUNG, true, "窗口无响应/假死（IsHungAppWindow=true），拒绝强行动作，" + MANUAL_TAKEOVER_HINT, null, null);
        if (backgroundRequired && hwnd > 0 && safeIconic(p, hwnd))
            return new Result(WINDOW_MINIMIZED_BACKGROUND_UNSUPPORTED, true, "目标窗口最小化，后台动作不支持且不自动还原，" + MANUAL_TAKEOVER_HINT, null, null);
        TokenState self = safeSelf(p);
        TokenState target = safeTarget(p, pid);
        if (self != TokenState.ELEVATED) {
            if (target == TokenState.ELEVATED)
                return new Result(UIPI_TARGET_ELEVATED, true,
                        "目标窗口以管理员/提升令牌运行而当前进程未提升（UIPI 跨完整性隔离），写输入会被系统静默丢弃；已拒绝强行动作，" + MANUAL_TAKEOVER_HINT,
                        target, self);
            if (target == TokenState.ACCESS_DENIED)
                return new Result(INTEGRITY_UNKNOWN_ACCESS_DENIED, blockUnknown,
                        "无法读取目标进程令牌（ERROR_ACCESS_DENIED，目标可能为更高权限/受保护进程），按不可安全写入处理，" + MANUAL_TAKEOVER_HINT,
                        target, self);
            if (target == TokenState.UNKNOWN)
                return new Result(INTEGRITY_UNKNOWN_ACCESS_DENIED, blockUnknown,
                        "未能确认目标进程完整性级别（" + (blockUnknown ? "严格模式拒绝写入，" : "") + MANUAL_TAKEOVER_HINT + "）", target, self);
        }
        return new Result(SAME_INTEGRITY_OK, false, "", target, self);
    }

    private static boolean safeLocked(IntegrityPeer p) { try { return p.isSessionLocked(); } catch (RuntimeException e) { return false; } }
    private static boolean safeHung(IntegrityPeer p, long h) { try { return p.isHung(h); } catch (RuntimeException e) { return false; } }
    private static boolean safeIconic(IntegrityPeer p, long h) { try { return p.isIconic(h); } catch (RuntimeException e) { return false; } }
    private static TokenState safeSelf(IntegrityPeer p) { try { TokenState s = p.selfElevation(); return s == null ? TokenState.UNKNOWN : s; } catch (RuntimeException e) { return TokenState.UNKNOWN; } }
    private static TokenState safeTarget(IntegrityPeer p, int pid) {
        if (pid <= 0) return TokenState.UNKNOWN;
        try { TokenState s = p.targetElevation(pid); return s == null ? TokenState.UNKNOWN : s; } catch (RuntimeException e) { return TokenState.UNKNOWN; }
    }

    private static final class Holder { static final IntegrityPeer PEER = new Win32Peer(); }
    public static IntegrityPeer defaultPeer() { return Holder.PEER; }

    private interface Advapi32 extends StdCallLibrary {
        boolean OpenProcessToken(Pointer processHandle, int desiredAccess, PointerByReference tokenHandle);
        boolean GetTokenInformation(Pointer tokenHandle, int tokenInformationClass, int[] tokenInformation, int tokenInformationLength, IntByReference returnLength);
    }
    private interface Kernel32 extends StdCallLibrary {
        Pointer GetCurrentProcess();
        Pointer OpenProcess(int desiredAccess, boolean inheritHandle, int processId);
        boolean CloseHandle(Pointer handle);
    }
    private interface Shell32 extends StdCallLibrary {
        boolean IsUserAnAdmin();
    }

    /** 真实只读 Win32 peer：OpenProcess(QUERY_LIMITED_INFORMATION) + OpenProcessToken(TOKEN_QUERY) + TokenElevation。 */
    private static final class Win32Peer implements IntegrityPeer {
        private final Advapi32 adv;
        private final Kernel32 kernel;
        private final Shell32 shell;
        private final boolean windows;

        Win32Peer() {
            boolean win = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
            boolean ok = win && Win32Gui.available();
            Advapi32 a = null; Kernel32 k = null; Shell32 s = null;
            if (ok) {
                try { a = (Advapi32) Native.loadLibrary("advapi32", Advapi32.class); } catch (Throwable ignored) { ok = false; }
                try { k = (Kernel32) Native.loadLibrary("kernel32", Kernel32.class); } catch (Throwable ignored) { ok = false; }
                try { s = (Shell32) Native.loadLibrary("shell32", Shell32.class); } catch (Throwable ignored) { }
            }
            adv = a; kernel = k; shell = s; windows = ok;
        }

        @Override public TokenState targetElevation(int pid) {
            if (!windows || adv == null || kernel == null || pid <= 0) return TokenState.UNKNOWN;
            try {
                Pointer process = kernel.OpenProcess(0x1000, false, pid);
                if (process == null) return Native.getLastError() == 5 ? TokenState.ACCESS_DENIED : TokenState.UNKNOWN;
                try { return queryToken(process); } finally { try { kernel.CloseHandle(process); } catch (Throwable ignored) { } }
            } catch (Throwable failure) { return TokenState.UNKNOWN; }
        }

        @Override public TokenState selfElevation() {
            if (!windows || adv == null || kernel == null) return TokenState.UNKNOWN;
            try {
                Pointer current = kernel.GetCurrentProcess();
                TokenState state = queryToken(current);
                if (state == TokenState.UNKNOWN && shell != null) {
                    try { return shell.IsUserAnAdmin() ? TokenState.ELEVATED : TokenState.NOT_ELEVATED; } catch (Throwable ignored) { }
                }
                return state;
            } catch (Throwable failure) { return TokenState.UNKNOWN; }
        }

        @Override public boolean isHung(long hwnd) { try { return hwnd > 0 && Win32Gui.isHung(new Pointer(hwnd)); } catch (Throwable t) { return false; } }
        @Override public boolean isIconic(long hwnd) { try { return hwnd > 0 && Win32Gui.isIconic(new Pointer(hwnd)); } catch (Throwable t) { return false; } }

        private TokenState queryToken(Pointer process) {
            if (process == null) return TokenState.UNKNOWN;
            PointerByReference tokenRef = new PointerByReference();
            if (!adv.OpenProcessToken(process, 0x0008, tokenRef))
                return Native.getLastError() == 5 ? TokenState.ACCESS_DENIED : TokenState.UNKNOWN;
            Pointer token = tokenRef.getValue();
            try {
                int[] value = new int[1];
                IntByReference len = new IntByReference();
                if (!adv.GetTokenInformation(token, 20, value, 4, len))
                    return Native.getLastError() == 5 ? TokenState.ACCESS_DENIED : TokenState.UNKNOWN;
                return value[0] != 0 ? TokenState.ELEVATED : TokenState.NOT_ELEVATED;
            } finally {
                try { kernel.CloseHandle(token); } catch (Throwable ignored) { }
            }
        }
    }
}
