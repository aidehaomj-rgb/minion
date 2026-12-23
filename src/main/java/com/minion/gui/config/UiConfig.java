package com.minion.gui.config;

import com.minion.core.config.Config;
import com.minion.gui.MinionApp;

import java.util.Locale;

/**
 * UI 新开关统一读取器：系统属性优先，其次 MinionApp.config()（缺失或 null 时用代码内默认值，不落盘、不碰真实配置文件）。
 * 开关方法每次实时读取系统属性与配置；styleMode() 与 UiStyle.isModern() 同一口径（ui.style 重启生效）；保留 {@link #clearCache()} 供测试调用。
 */
public final class UiConfig {
    public static final String SYS_STYLE = "minion.uiStyle";
    public static final String CFG_STYLE = "ui.style";
    public static final String SYS_COMPLETED_READ = "minion.ui.sessionMark.completedRead";
    public static final String CFG_COMPLETED_READ = "ui.sessionMark.completedRead";
    public static final String SYS_BEAM = "minion.ui.beam.enabled";
    public static final String CFG_BEAM = "ui.beam.enabled";
    public static final String SYS_TASK_CAPSULE = "minion.ui.taskCapsule.enabled";
    public static final String CFG_TASK_CAPSULE = "ui.taskCapsule.enabled";
    public static final String SYS_RADIAL_THEME = "minion.ui.radialTheme.enabled";
    public static final String CFG_RADIAL_THEME = "ui.radialTheme.enabled";
    public static final String SYS_MICRO_MOTION = "minion.ui.microMotion.enabled";
    public static final String CFG_MICRO_MOTION = "ui.microMotion.enabled";

    private UiConfig() { }

    /** 与 UiStyle.isModern() 同一口径：系统属性实时优先，配置值走 UiStyle 缓存（ui.style 重启生效）。 */
    public static String styleMode() {
        return com.minion.gui.theme.UiStyle.isModern() ? "modern" : "classic";
    }

    public static boolean completedReadAsDim() {
        String raw = rawValue(SYS_COMPLETED_READ, CFG_COMPLETED_READ, "dim");
        if (raw == null) return true;
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if ("hide".equals(v)) return false;
        if ("dim".equals(v)) return true;
        return true;
    }

    public static boolean beamEnabled() {
        return readBoolean(SYS_BEAM, CFG_BEAM, true);
    }

    public static boolean taskCapsuleEnabled() {
        return readBoolean(SYS_TASK_CAPSULE, CFG_TASK_CAPSULE, true);
    }

    public static boolean radialThemeEnabled() {
        return readBoolean(SYS_RADIAL_THEME, CFG_RADIAL_THEME, true);
    }

    public static boolean microMotionEnabled() {
        return readBoolean(SYS_MICRO_MOTION, CFG_MICRO_MOTION, true);
    }

    /** 解析布尔：false/0/no/off → false，true/1/yes/on → true，缺失或非法回 defaultValue。 */
    public static boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null) return defaultValue;
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if ("false".equals(v) || "0".equals(v) || "no".equals(v) || "off".equals(v)) return false;
        if ("true".equals(v) || "1".equals(v) || "yes".equals(v) || "on".equals(v)) return true;
        return defaultValue;
    }

    public static void clearCache() {
        com.minion.gui.theme.UiStyle.reload();
    }

    private static boolean readBoolean(String sysKey, String cfgKey, boolean defaultValue) {
        return parseBoolean(rawValue(sysKey, cfgKey, Boolean.toString(defaultValue)), defaultValue);
    }

    private static String rawValue(String sysKey, String cfgKey, String defaultValue) {
        String sys;
        try {
            sys = System.getProperty(sysKey);
        } catch (SecurityException denied) {
            sys = null;
        }
        if (sys != null && !sys.trim().isEmpty()) return sys;
        String cfg = null;
        try {
            Config c = MinionApp.config();
            if (c != null) cfg = c.get(cfgKey, null);
        } catch (Throwable unavailable) {
            cfg = null;
        }
        if (cfg != null && !cfg.trim().isEmpty()) return cfg;
        return defaultValue;
    }
}
