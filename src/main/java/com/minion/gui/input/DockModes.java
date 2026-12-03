package com.minion.gui.input;

import com.minion.core.agent.ExecutionMode;

/**
 * 输入舱底部的两条纯规则，可单测。
 *
 * <p>只读状态：三段式模式胶囊 2026-11-28 起移除（规划用 /plan、/normal 即可），已给下一条任务武装规划时
 * 靠这枚只读状态提示。2026-12-03（用户定）：/goal、/review 武装后同样显示状态——以前只有规划显示，
 * 目标 / 审查模式武装后界面没有任何提示，用户不知道下一条任务会按什么模式跑。
 * 权限级别与当前模型由旁边的权限下拉、模型下拉一直显示，这里不重复
 * （用户同日更正：只去掉胶囊那一个控件，两个下拉保留）。
 */
public final class DockModes {
    private DockModes() { }

    /** 已武装的模式名：规划 →「规划中」、目标 →「目标推进中」、审查 →「审查中」；普通 / 未武装返回 null（不显示）。
     *  任务运行中不显示：武装的模式已被本条任务用掉（或刚开始用），这时显示会误导。 */
    public static String statusText(boolean running, ExecutionMode armed) {
        if (running || armed == null) return null;
        switch (armed) {
            case PLAN: return "规划中";
            case GOAL: return "目标推进中";
            case REVIEW: return "审查中";
            default: return null;
        }
    }

    /** 兼容旧调用：固定阅读宽度。 */
    public static double composerWidth(double available, boolean flow, double readerMax, double comfort, double legacyMax) {
        return composerWidth(available, flow, readerMax, false, comfort, legacyMax);
    }

    /** flow 下与阅读列共用自适应规则；classic 保持原来的黄金比例规则。 */
    public static double composerWidth(double available, boolean flow, double readerMax,
                                       boolean adaptive, double comfort, double legacyMax) {
        if (flow) {
            return com.minion.gui.layout.ReadingWidth.resolve(available, readerMax, adaptive);
        }
        return Math.min(available, Math.min(legacyMax, Math.max(comfort, available * 0.618)));
    }
}
