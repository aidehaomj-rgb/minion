package com.minion.core.agent;

/**
 * 派发故障的分类重试（WP14 §7.5）。只有一种情况自动重试：瞬时派发故障——运行还没交给 Agent 执行，宿主一时接不了
 * （没有可加载的宿主、串行队列暂时不可用、接受之前的运行时失败）。30 秒起指数退避、15 分钟封顶、最多 5 次。
 *
 * <p>定义本身有问题（Cron 非法、模型指纹不符、授权封条失效、交付目录越界）不重试，停用等人工；
 * 已经进入 Agent 之后的失败、取消、崩溃、结果不明一律不自动重放。纯函数，不依赖界面。
 */
public final class AutomationRetry {
    public static final long DEFAULT_BASE_MILLIS = 30_000L, DEFAULT_CAP_MILLIS = 900_000L;
    public static final int DEFAULT_MAX_ATTEMPTS = 5;

    private AutomationRetry() { }

    /** 已经失败了 failures 次之后，下一次重试之前等多久：base × 2^(failures-1)，不超过 cap */
    public static long delayMillis(int failures, long baseMillis, long capMillis) {
        long base = baseMillis <= 0 ? DEFAULT_BASE_MILLIS : baseMillis;
        long cap = capMillis < base ? base : capMillis;
        long delay = base;
        for (int doubled = 1; doubled < failures && delay < cap; doubled++) {
            delay = delay > Long.MAX_VALUE / 2 ? cap : delay * 2;
        }
        return Math.min(delay, cap);
    }

    /** 这么多次尝试都没派出去，就不再重试 */
    public static boolean exhausted(int attempts, int maxAttempts) {
        return attempts >= Math.max(1, maxAttempts);
    }

    /** 只有瞬时派发故障重试；别的一律到头 */
    public static boolean retriable(String failureKind) {
        return AutomationRun.TRANSIENT_DISPATCH.equals(failureKind);
    }
}
