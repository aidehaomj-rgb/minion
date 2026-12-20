package com.minion.core.tools.computeruse;

import java.util.List;
import java.util.function.Supplier;

/** 应用级名单；启用后身份读取失败一律拒绝写动作。 */
final class ComputerAppPolicy {
    private final Supplier<List<String>> approved, denied;
    private final Supplier<String> foregroundPath;
    private final java.util.function.LongFunction<String> windowPath;

    ComputerAppPolicy(ComputerUseConfig config) { this(config, Win32Gui::foregroundProcessPath, Win32Gui::windowProcessPath); }
    ComputerAppPolicy(ComputerUseConfig config, Supplier<String> foregroundPath) {
        this(config, foregroundPath, Win32Gui::windowProcessPath);
    }
    ComputerAppPolicy(ComputerUseConfig config, Supplier<String> foregroundPath,
                      java.util.function.LongFunction<String> windowPath) {
        this(() -> config.approvedApps, () -> config.deniedApps, foregroundPath, windowPath);
    }
    ComputerAppPolicy(List<String> approved, List<String> denied, Supplier<String> foregroundPath) {
        this(approved, denied, foregroundPath, Win32Gui::windowProcessPath);
    }
    ComputerAppPolicy(List<String> approved, List<String> denied, Supplier<String> foregroundPath,
                      java.util.function.LongFunction<String> windowPath) {
        this(() -> approved, () -> denied, foregroundPath, windowPath);
    }
    private ComputerAppPolicy(Supplier<List<String>> approved, Supplier<List<String>> denied,
                              Supplier<String> foregroundPath, java.util.function.LongFunction<String> windowPath) {
        this.approved = approved; this.denied = denied; this.foregroundPath = foregroundPath;
        this.windowPath = windowPath == null ? handle -> "" : windowPath;
    }

    boolean restricted() { return !normalized(approved.get()).isEmpty() || !normalized(denied.get()).isEmpty(); }
    String problem() {
        return problemForPath(foregroundPath == null ? "" : foregroundPath.get());
    }

    /** 按给定的 exe 真实路径核对应用名单；空路径 / 读不到身份一律拒绝（fail-closed）。 */
    String problemForPath(String exePath) {
        return problemForPath(exePath, "当前前台程序");
    }

    /** 按目标窗口的进程身份核对应用名单（后台静默操作不得只查前台进程）；空句柄 / 空路径 fail-closed。 */
    String problemForWindow(long hwnd) {
        if (hwnd <= 0) return problemForPath("", "目标窗口");
        String path;
        try { path = windowPath == null ? "" : windowPath.apply(hwnd); }
        catch (RuntimeException unreadable) { path = ""; }
        return problemForPath(path, "目标窗口");
    }

    private String problemForPath(String exePath, String subject) {
        List<String> allow = normalized(approved.get()), block = normalized(denied.get());
        if (allow.isEmpty() && block.isEmpty()) return null;
        String path = normalize(exePath == null ? "" : exePath);
        if (path.isEmpty()) return subject + "的 exe 真实路径无法核验，应用级策略下写动作未执行";
        if (block.contains(path)) return subject + "已被 computerUse.deniedApps 拒绝：" + path;
        if (!allow.isEmpty() && !allow.contains(path)) return subject + "不在 computerUse.approvedApps：" + path;
        return null;
    }

    static boolean explicitlyApproved(String path, List<String> approved, List<String> denied) {
        String normalized = normalize(path);
        return !normalized.isEmpty() && normalized(approved).contains(normalized) && !normalized(denied).contains(normalized);
    }

    static String normalize(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        try {
            return java.nio.file.Paths.get(raw.trim()).toAbsolutePath().normalize().toRealPath().toString()
                    .replace('/', '\\').toLowerCase(java.util.Locale.ROOT);
        } catch (Exception unavailable) {
            return java.nio.file.Paths.get(raw.trim()).toAbsolutePath().normalize().toString()
                    .replace('/', '\\').toLowerCase(java.util.Locale.ROOT);
        }
    }
    private static List<String> normalized(List<String> paths) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<String>();
        if (paths != null) for (String path : paths) {
            String value = normalize(path); if (!value.isEmpty()) out.add(value);
        }
        return new java.util.ArrayList<String>(out);
    }
}
