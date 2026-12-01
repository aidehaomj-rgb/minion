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

    /** 护航开关是否该改写已武装的执行模式。槽里已经由 /plan（或「改为计划模式」）武装了 PLAN 时不改：
     *  明确武装优先于护航这个默认值。以前关护航会把已武装的 PLAN 清成普通（“规划中”消失），开着护航发消息
     *  则把武装的 PLAN 盖成 GOAL——/plan 答应的“下一条任务生效”落空，跑成了可写的一轮（2026-12-01 审查） */
    public static boolean escortApplies(ExecutionMode armed) {
        return armed != ExecutionMode.PLAN;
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
