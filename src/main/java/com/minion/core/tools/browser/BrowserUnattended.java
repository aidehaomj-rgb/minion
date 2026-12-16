package com.minion.core.tools.browser;

import com.minion.core.tools.Tool;
import com.minion.core.tools.plugin.BrowserManager;

/**
 * 计划任务回合里的浏览器（内网浏览器方案 BR18）。这一回合代表带浏览器授权的计划任务在跑，没有人看着：浏览器工具这一次调用
 * 按「无人值守」对待——要用户点头的危险点击不弹卡、直接不执行（{@link BrowserDanger}）；连不上浏览器、浏览器停下来等人
 * 这类没有人就做不到的事，由执行器从这一次的结果里认出来，回合结束时按失败记（{@code TurnDriver}）。
 *
 * <p>记在调用它的那条线程上：工具在执行器的线程里跑，同一回合并行的几次调用各看各的；出了这次调用就什么都没有。
 */
public final class BrowserUnattended {
    private BrowserUnattended() { }

    private static final ThreadLocal<Boolean> CURRENT = new ThreadLocal<Boolean>();

    /** 这条线程上这一次浏览器工具调用是不是在无人值守的计划任务回合里 */
    public static boolean on() { return Boolean.TRUE.equals(CURRENT.get()); }

    /** 把 body 包成「无人值守的一次调用」；on = false 时原样执行（普通回合、不带浏览器授权的计划任务回合） */
    public static <T> T around(boolean on, java.util.concurrent.Callable<T> body) throws Exception {
        if (!on) return body.call();
        CURRENT.set(Boolean.TRUE);
        try { return body.call(); }
        finally { CURRENT.remove(); }
    }

    /** 同上，恒按无人值守（{@code BrowserDanger} 的把关逻辑单独核的时候用） */
    public static <T> T within(java.util.concurrent.Callable<T> body) throws Exception { return around(true, body); }

    /** 这几个是浏览器工具：计划任务回合里它们没做成的结果才值得看一眼有没有「没有人就做不到」 */
    public static boolean browserTool(Tool tool) {
        return tool instanceof BrowserTool || tool instanceof BrowserActionTool || tool instanceof BrowserScreenshotTool;
    }

    /** 结果里的话 → 是哪一类。第一项在结果里出现得最早的那一类算数 */
    private static final String[][] SIGNS = {
            {"浏览器启动失败", "浏览器起不来", ""},
            {BrowserManager.NOT_READY, "浏览器没有配置", ""},
            {"waiting_user: ", "浏览器停下来等人处理", "waiting_user: "},
            {"\"status\":\"waiting_user\"", "浏览器停下来等人处理", ""},
            {"危险动作未执行", "危险动作没有人点头", ""},
            {"危险动作被拒绝", "危险动作没有人点头", ""},
            {"paginate 未执行：翻页按钮", "翻页按钮命中危险字样", ""},
    };
    /** 写给人看的那一段最多留多少字 */
    static final int MAX_DETAIL = 300;

    /**
     * 一次没做成的调用，原因是哪一种「没有人就做不到」：返回「类别：原话」；不是（元素没找到这类模型自己能想办法的）返回 null。
     * 流程的报告里带着失败那一步的原话，所以 flow_run 的结果也认得出来（末尾注明是流程里的一步）
     */
    public static String blockerOf(String output) {
        if (output == null || output.isEmpty()) return null;
        int best = -1;
        String kind = null, prefix = null;
        for (String[] candidate : SIGNS) {
            int at = output.indexOf(candidate[0]);
            if (at >= 0 && (best < 0 || at < best)) { best = at; kind = candidate[1]; prefix = candidate[2]; }
        }
        if (best < 0) return null;
        String detail = output.substring(best + prefix.length());   // 闩锁那句开头的「waiting_user: 」是给机器看的前缀，不抄
        int end = detail.indexOf("；禁止自动重放");                  // 后半截是说给模型听的，不是给人看的原因
        if (end >= 0) detail = detail.substring(0, end);
        return kind + "：" + clip(detail) + (best > 0 ? "（流程里的一步）" : "");
    }

    private static String clip(String text) {
        String oneLine = text.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() <= MAX_DETAIL ? oneLine : oneLine.substring(0, MAX_DETAIL) + "…";
    }
}
