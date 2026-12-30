package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;

/**
 * 装饰性连续动画开关。
 *
 * <p>软件渲染（无 GPU / 远程桌面）下，任何 60fps 动画都是一次完整的光栅化 + 提交：
 * 实测仅一个 14px 齿轮旋转或 8px 状态点呼吸，在 2x 渲染倍率下就能把 60fps 拉到约 45fps，
 * 低端机更明显。这些动画只表达"正在运行"，不是功能语义，故默认在软件管线降级为静态。</p>
 *
 * <p>配置：{@code -Dminion.animations=auto|full|reduced} 或环境变量 {@code MINION_ANIMATIONS}（默认 auto）。
 * auto = 软件管线降级；full = 强制保留（CPU 富余用户）；reduced = 强制关闭（远程桌面可显式指定）。</p>
 */
public final class Motion {

    private static final String SETTING = "minion.animations";

    private Motion() { }

    /** 是否降级装饰性动画（系统属性优先，其次环境变量；双击启动也可用 MINION_ANIMATIONS 覆盖） */
    public static boolean reduced() {
        return reduced(readSetting(), RenderPipeline.isSoftware());
    }

    /** 用户是否显式指定 reduced / reduced-motion（区别于软件管线 auto 降级）；显式降级才同时关闭光标滑行 */
    public static boolean explicitlyReduced() {
        String setting = readSetting();
        if (setting == null) return false;
        String s = setting.trim();
        return "reduced".equalsIgnoreCase(s) || "reduced-motion".equalsIgnoreCase(s);
    }

    private static String readSetting() {
        String setting = System.getProperty(SETTING);
        if (setting == null || setting.trim().isEmpty()) setting = System.getenv("MINION_ANIMATIONS");
        return setting;
    }

    /** 纯函数（可单测）：setting 为空/未知时按软件管线判定 */
    static boolean reduced(String setting, boolean softwarePipeline) {
        if (setting != null) {
            String s = setting.trim();
            if ("full".equalsIgnoreCase(s)) return false;
            if ("reduced".equalsIgnoreCase(s) || "reduced-motion".equalsIgnoreCase(s)) return true;
        }
        return softwarePipeline;
    }

    /** 可视化光标平滑滑行开关（ui.cursor.smoothGlide.enabled，默认 true）：每次动作现读 Config/FeatureFlags，立即生效。 */
    public static boolean cursorSmoothGlide() {
        Config c = MinionApp.config();
        return c == null || cursorSmoothGlide(c);
    }

    public static boolean cursorSmoothGlide(Config config) {
        if (config == null) return true;
        return new FeatureFlags(config).enabled("ui.cursor.smoothGlide.enabled");
    }

    /** 静止呼吸动画开关（ui.cursor.idleAnimation.enabled，默认 false）：关着时光标静止不再维持呼吸动画、光晕固定，动作、按压、波纹照常；每次渲染现读 */
    public static boolean cursorIdleAnimation() {
        Config c = MinionApp.config();
        return c == null || cursorIdleAnimation(c);
    }

    public static boolean cursorIdleAnimation(Config config) {
        if (config == null) return false;
        return new FeatureFlags(config).enabled("ui.cursor.idleAnimation.enabled");
    }
}
