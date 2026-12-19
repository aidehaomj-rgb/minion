package com.minion.core.tools.computeruse;

import java.util.List;
import java.util.function.Supplier;

/** 应用级名单；启用后身份读取失败一律拒绝写动作。 */
final class ComputerAppPolicy {
    private final Supplier<List<String>> approved, denied;
    private final Supplier<String> foregroundPath;

    ComputerAppPolicy(ComputerUseConfig config) { this(config, Win32Gui::foregroundProcessPath); }
    ComputerAppPolicy(ComputerUseConfig config, Supplier<String> foregroundPath) {
        this(() -> config.approvedApps, () -> config.deniedApps, foregroundPath);
    }
    ComputerAppPolicy(List<String> approved, List<String> denied, Supplier<String> foregroundPath) {
        this(() -> approved, () -> denied, foregroundPath);
    }
    private ComputerAppPolicy(Supplier<List<String>> approved, Supplier<List<String>> denied, Supplier<String> foregroundPath) {
        this.approved = approved; this.denied = denied; this.foregroundPath = foregroundPath;
    }

    boolean restricted() { return !normalized(approved.get()).isEmpty() || !normalized(denied.get()).isEmpty(); }
    String problem() {
        List<String> allow = normalized(approved.get()), block = normalized(denied.get());
        if (allow.isEmpty() && block.isEmpty()) return null;
        String path = normalize(foregroundPath == null ? "" : foregroundPath.get());
        if (path.isEmpty()) return "当前前台程序的 exe 真实路径无法核验，应用级策略下写动作未执行";
        if (block.contains(path)) return "当前程序已被 computerUse.deniedApps 拒绝：" + path;
        if (!allow.isEmpty() && !allow.contains(path)) return "当前程序不在 computerUse.approvedApps：" + path;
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
