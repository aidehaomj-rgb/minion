package com.minion.core.tools.browser;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** 下载前置策略与 Windows 文件名规范化；不代替既有的 CDP/文件完成核验。 */
final class BrowserDownloadGuard {
    private BrowserDownloadGuard() { }
    private static final Set<String> DANGEROUS = new HashSet<String>(Arrays.asList(
            "exe", "msi", "bat", "cmd", "com", "scr", "ps1", "vbs", "vbe", "jse", "wsf", "wsh",
            "js", "jar", "dll", "lnk", "reg", "hta", "gadget", "application", "appref-ms"));
    static final long ASSOCIATION_TTL_MS = 60000;

    static boolean dangerous(String name) {
        String clean = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        int dot = clean.lastIndexOf('.');
        return dot >= 0 && dot + 1 < clean.length() && DANGEROUS.contains(clean.substring(dot + 1));
    }

    static String safeFilename(String raw) {
        String value = raw == null ? "" : raw.replaceAll("[\\x00-\\x1f<>:\"/\\\\|?*]", "_").trim();
        while (value.endsWith(".") || value.endsWith(" ")) value = value.substring(0, value.length() - 1).trim();
        if (value.isEmpty() || ".".equals(value) || "..".equals(value)) value = "download";
        int dot = value.indexOf('.');
        String stem = dot < 0 ? value : value.substring(0, dot);
        if (stem.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])")) value = "_" + value;
        if (value.length() > 120) {
            int extension = value.lastIndexOf('.');
            String suffix = extension > 0 && value.length() - extension <= 16 ? value.substring(extension) : "";
            value = value.substring(0, 120 - suffix.length()) + suffix;
        }
        return value;
    }

    static boolean associable(long actionAt, long downloadAt) {
        return actionAt > 0 && downloadAt >= actionAt && downloadAt - actionAt <= ASSOCIATION_TTL_MS;
    }
}
