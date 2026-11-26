package com.minion.gui;

import com.minion.gui.chat.ToolLabels;

/**
 * 运行状态条（路线图 T03）的文案与读数规则，纯函数，可单测。
 *
 * <p>相位来自真实信号而不是随机文案：内核相位（完成度门禁核验、等待子Agent返回）优先于回合活动
 * （思考、输出、执行某个工具、并行调度 N 个子Agent）。都没有信号时返回 null，由调用方回到
 * 原来的轮换文案（重试态的文案由既有逻辑负责，不在这里合成）。
 */
final class HudState {
    /** 速率统计窗口：统计最近这么久里输出的 token */
    static final long RATE_WINDOW_MS = 3000L;
    /** 低于这个速率不显示（刚开始输出、窗口还没填满时不给一个吓人的小数字） */
    static final int RATE_MIN = 2;

    static final String VERIFYING = "完成度门禁核验…";
    static final String CHILDREN = "等待子Agent返回…";
    static final String COMPRESSING = "上下文压缩中...";

    private HudState() { }

    /** 当前应该显示的相位文案；null=没有任何真实信号 */
    static String text(boolean externalWait, boolean compressing, String phase, String activity) {
        if (externalWait) return "等待外部作业完成...";
        if (compressing) return COMPRESSING;
        if ("verifying".equals(phase)) return VERIFYING;
        if ("children".equals(phase)) return CHILDREN;
        return activityText(activity);
    }

    /** 回合活动 → 文案：thinking / output / tool:&lt;工具名&gt; / children:&lt;n&gt; / idle；认不出返回 null */
    static String activityText(String activity) {
        if (activity == null) return null;
        if ("thinking".equals(activity)) return "思考中…";
        if ("output".equals(activity)) return "正在输出…";
        if ("idle".equals(activity)) return "等待模型响应…";
        if (activity.startsWith("tool:")) {
            String name = activity.substring(5);
            return (name.isEmpty() ? "工具" : ToolLabels.verb(name)) + "中…";
        }
        if (activity.startsWith("children:")) {
            try {
                int count = Integer.parseInt(activity.substring(9).trim());
                return count > 0 ? "并行调度 " + count + " 个子Agent…" : null;
            } catch (RuntimeException notANumber) {
                return null;
            }
        }
        return null;
    }

    /** 秒表读数：42 秒 → 00:42；12 分 5 秒 → 12:05；超过一小时也按分钟累计（05:12:30 这种三段式不易读） */
    static String stopwatch(long millis) {
        long total = Math.max(0, millis) / 1000;
        return String.format(java.util.Locale.ROOT, "%02d:%02d", total / 60, total % 60);
    }

    /**
     * 吐字速率读数：窗口内共 tokens 个 token，折算成每秒；窗口没填满或速率过低时返回空串（不显示）。
     * 这是按字符估算的 token 数，所以带 ≈。
     */
    static String rate(long tokens, long windowMillis) {
        if (tokens <= 0 || windowMillis < RATE_WINDOW_MS) return "";
        long perSecond = Math.round(tokens * 1000.0 / windowMillis);
        return perSecond < RATE_MIN ? "" : "≈ " + perSecond + " tok/s";
    }
}
