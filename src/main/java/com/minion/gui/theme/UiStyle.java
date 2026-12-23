package com.minion.gui.theme;

import com.minion.core.config.Config;

import java.io.InputStream;
import java.util.Properties;

/**
 * 界面风格开关：modern（默认）或 classic（仅 ui.style / -Dminion.uiStyle 为 classic 时回退）。
 * ui.style 是重启后生效的界面模式设置（配置值缓存，reload() 重读）；系统属性 -Dminion.uiStyle 显式设置时实时优先。
 */
public final class UiStyle {

    public static final String PROPERTY = "minion.uiStyle";
    public static final String CONFIG_KEY = "ui.style";

    private static volatile Boolean cachedModern;

    private UiStyle() { }

    public static boolean isModern() {
        String prop = systemProperty();
        if (prop != null) return parseModern(prop);
        Boolean cached = cachedModern;
        if (cached == null) {
            cached = computeFromConfig();
            cachedModern = cached;
        }
        return cached.booleanValue();
    }

    /** 重新读取配置 ui.style（系统属性每次实时读取，无需 reload）；供测试与设置热切换使用。 */
    public static void reload() {
        cachedModern = computeFromConfig();
    }

    static boolean parseModern(String value) {
        return value == null || !"classic".equalsIgnoreCase(value.trim());
    }

    private static String systemProperty() {
        try {
            String value = System.getProperty(PROPERTY);
            return value == null || value.trim().isEmpty() ? null : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean computeFromConfig() {
        try {
            Config config = com.minion.gui.MinionApp.config();
            if (config != null) {
                return parseModern(config.get("ui.style", "modern"));
            }
            InputStream in = UiStyle.class.getResourceAsStream("/config.properties");
            if (in != null) {
                try {
                    Properties props = new Properties();
                    props.load(in);
                    return parseModern(props.getProperty(CONFIG_KEY, "modern"));
                } finally {
                    in.close();
                }
            }
        } catch (Exception ignored) {
            // 配置读取失败一律按默认 modern 处理，不影响界面启动
        }
        return true;
    }
}
