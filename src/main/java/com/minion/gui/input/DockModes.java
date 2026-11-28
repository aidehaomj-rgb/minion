package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;

/**
 * 输入舱底部的两条纯规则，可单测。
 *
 * <p>只读状态「规划中」：三段式模式胶囊 2026-11-28 起移除（规划用 /plan、/normal 即可），已给下一条任务武装规划时
 * 靠这枚只读状态提示。权限级别与当前模型由旁边的权限下拉、模型下拉一直显示，这里不重复
 * （用户同日更正：只去掉胶囊那一个控件，两个下拉保留）。
 */
public final class DockModes {
    private DockModes() { }

    /** 规划已武装时返回「规划中」，否则返回 null（不显示）。
     *  任务运行中不显示：武装的模式已被本条任务用掉（或刚开始用），这时显示会误导。 */
    public static String statusText(boolean running, ExecutionMode armed) {
        return !running && armed == ExecutionMode.PLAN ? "规划中" : null;
    }

    /** 输入舱宽度规则（纯函数）：flow 下与阅读列同宽（上限 0 表示铺满），classic 保持原来的黄金比例规则 */
    public static double composerWidth(double available, boolean flow, double readerMax, double comfort, double legacyMax) {
        if (flow) {
            double room = Math.max(240, available);
            return readerMax > 0 ? Math.min(room, readerMax) : room;
        }
        return Math.min(available, Math.min(legacyMax, Math.max(comfort, available * 0.618)));
    }
}
