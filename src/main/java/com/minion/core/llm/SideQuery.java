package com.minion.core.llm;

import com.minion.core.agent.RetryPolicy;
import com.minion.core.diagnostics.DiagnosticLog;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 侧路请求通道（开发说明 v2.4 §1.6）：压缩摘要、标题生成、空闲整理等辅助调用统一入口（记忆召回的精排从 2026-12-14
 * 能力补齐 WP6 起走 {@link LlmClient#quickComplete}——自带整次墙钟超时，不进这里的限流等待）。
 *
 * <p>约束：最大重试 2 次（辅助请求不放大重试）；认证/配置类错误立即放弃；限流/过载（429/529）
 * 按<b>与主请求同一套退避</b>（{@link RetryPolicy}，服务端 Retry-After 取大值）在墙钟预算内等待重试，
 * 预算用尽才放弃（2026-12-03：以前一次 429 就放弃并计入自动压缩熔断，内网限流时压缩会无故熔断）；
 * 任何失败只告警返回 null，<b>绝不中断主循环</b>。usage/成本由底层客户端既有统计路径计入
 * （CostTracker 的 side 标记随 §1.1 批量接线）。
 */
public final class SideQuery {

    public static final int MAX_RETRIES = 2;
    /** 限流/过载等待的默认墙钟预算（sidequery.rateLimitBudgetMs 可改；≤0 = 限流立即放弃，即 2.4.19 之前的行为） */
    public static final long DEFAULT_RATE_LIMIT_BUDGET_MS = 3 * 60 * 1000L;

    private static volatile RetryPolicy rateLimitPolicy = RetryPolicy.transientErrors();
    private static volatile long rateLimitBudgetMs = DEFAULT_RATE_LIMIT_BUDGET_MS;
    /** 测试用：睡眠替身（返回 true = 继续等待，false = 被中断） */
    private static volatile LongSleeper sleeper = SideQuery::realSleep;

    private SideQuery() { }

    interface LongSleeper { boolean sleep(long millis) throws InterruptedException; }

    private static boolean realSleep(long millis) throws InterruptedException { Thread.sleep(millis); return true; }

    /** 限流/过载的退避策略与墙钟预算（由会话装配处按 retry.profile 注入；不注入则用默认策略） */
    public static void configureRateLimitRetry(RetryPolicy policy, long budgetMs) {
        if (policy != null) rateLimitPolicy = policy;
        rateLimitBudgetMs = Math.max(0L, budgetMs);
    }
    public static long rateLimitBudgetMs() { return rateLimitBudgetMs; }
    static void sleeperForTest(LongSleeper s) { sleeper = s == null ? SideQuery::realSleep : s; }

    /** 一次侧路补全的结果：text 为 null 表示失败；cancelled 表示失败原因是用户中断（停止按钮 / 子 agent 被取消）；
     *  rateLimited 表示放弃前的最后一次失败是限流/过载（调用方据此不计入熔断）。 */
    public static final class Outcome {
        public final String text;
        public final boolean cancelled;
        public final boolean rateLimited;
        Outcome(String text, boolean cancelled) { this(text, cancelled, false); }
        Outcome(String text, boolean cancelled, boolean rateLimited) { this.text = text; this.cancelled = cancelled; this.rateLimited = rateLimited; }
    }

    /** 限流（429 Type.RATE_LIMIT）或过载（529 / overloaded_error）的统一判定：值得等，不值得按失败计；null 返回 false */
    public static boolean isRateLimit(LlmException e) {
        if (e == null) return false;
        return e.type == LlmException.Type.RATE_LIMIT || e.httpCode == 529
                || (e.getMessage() != null && e.getMessage().contains("overloaded_error"));
    }

    /**
     * 执行一次侧路补全；purpose 仅用于诊断日志归因。
     * 返回 null = 侧路失败（调用方按各自降级路径处理，不得抛出）。
     */
    public static String complete(LlmClient llm, List<Message> messages, String systemPrompt, String purpose) {
        return completeTracked(llm, messages, systemPrompt, purpose).text;
    }

    /**
     * 同 {@link #complete}，另把“用户中断”与普通失败分开返回：由多段侧路请求组成的操作（上下文压缩）
     * 据此整项放弃。
     * 2026-12-02 内网实测：停止按钮只取消了当前这一个请求，这里把“已取消”当成普通网络错误又重试一次，
     * 新请求照发；压缩各段的递归也不看停止标志——按了停止还要等整棵压缩树跑完（十几分钟）才停。
     */
    public static Outcome completeTracked(LlmClient llm, List<Message> messages, String systemPrompt, String purpose) {
        boolean rateLimited = false;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return new Outcome(llm.completeChat(messages, systemPrompt), false);
            } catch (LlmException e) {
                if (isCancelled(e)) {
                    DiagnosticLog.info("sidequery", purpose + " 侧路请求已被用户中断，不再重试");
                    return new Outcome(null, true);
                }
                if (isRateLimit(e)) {
                    // 限流/过载：与主请求同一套退避（指数退避 + 抖动，Retry-After 取大值），在墙钟预算内等；预算用尽才放弃
                    Outcome waited = waitForRateLimit(llm, messages, systemPrompt, purpose, e);
                    if (waited != null) return waited;
                    rateLimited = true;
                    DiagnosticLog.warn("sidequery", purpose + " 侧路请求限流/过载，等待 " + (rateLimitBudgetMs / 1000) + " 秒预算用尽（放弃）: " + e.getMessage());
                    return new Outcome(null, false, true);
                }
                rateLimited = false;
                boolean giveUp = attempt == MAX_RETRIES || !isWorthRetry(e);
                if (giveUp) {
                    DiagnosticLog.warn("sidequery", purpose + " 侧路请求失败（第 " + attempt + " 次，放弃）: " + e.getMessage());
                    return new Outcome(null, false);
                }
            } catch (RuntimeException unexpected) {
                DiagnosticLog.warn("sidequery", purpose + " 侧路请求异常（放弃）: " + unexpected.getMessage());
                return new Outcome(null, Thread.currentThread().isInterrupted());
            }
        }
        return new Outcome(null, false, rateLimited);   // 不可达
    }

    /** 限流期间的等待循环：预算内按策略退避重发；成功 / 用户中断 / 非限流错误都返回给调用方。
     *  返回 null = 预算用尽（调用方按限流放弃）。非限流错误按“本次已消耗一次普通重试”处理，直接返回失败。 */
    private static Outcome waitForRateLimit(LlmClient llm, List<Message> messages, String systemPrompt,
                                            String purpose, LlmException first) {
        long started = System.currentTimeMillis();
        long waited = 0;   // 累计纯等待时长；与墙钟取大值判预算（请求自身耗时也算）
        RetryPolicy policy = rateLimitPolicy;
        LlmException last = first;
        for (int attempt = 1; ; attempt++) {
            if (rateLimitBudgetMs <= 0) return null;
            long delay = Math.max(policy.nextDelayMs(attempt), last.retryAfterMs);
            long consumed = Math.max(System.currentTimeMillis() - started, waited);
            if (consumed + delay > rateLimitBudgetMs) return null;   // 等完就超预算：不再等
            DiagnosticLog.info("sidequery", purpose + " 侧路请求限流/过载，第 " + attempt + " 次退避 " + delay + " 毫秒后重试");
            boolean slept;
            try { slept = sleeper.sleep(delay); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); slept = false; }
            if (!slept || Thread.currentThread().isInterrupted()) {
                DiagnosticLog.info("sidequery", purpose + " 侧路请求等待限流期间被中断，不再重试");
                return new Outcome(null, true);
            }
            waited += delay;
            try {
                return new Outcome(llm.completeChat(messages, systemPrompt), false);
            } catch (LlmException again) {
                if (isCancelled(again)) {
                    DiagnosticLog.info("sidequery", purpose + " 侧路请求已被用户中断，不再重试");
                    return new Outcome(null, true);
                }
                if (!isRateLimit(again)) {
                    DiagnosticLog.warn("sidequery", purpose + " 侧路请求失败（限流重试中遇其他错误，放弃）: " + again.getMessage());
                    return new Outcome(null, false);
                }
                last = again;
            } catch (RuntimeException unexpected) {
                DiagnosticLog.warn("sidequery", purpose + " 侧路请求异常（放弃）: " + unexpected.getMessage());
                return new Outcome(null, Thread.currentThread().isInterrupted());
            }
        }
    }

    /** 用户中断：底层把取消归为 CANCELLED（不可重试）；执行线程本身被打断（子 agent 被取消）同样算 */
    static boolean isCancelled(LlmException e) {
        return LlmRecovery.classify(e) == LlmRecovery.Category.CANCELLED || Thread.currentThread().isInterrupted();
    }

    /** 认证/配置错误与取消之外都值得普通重试；限流另有等待路径 */
    private static boolean isWorthRetry(LlmException e) {
        return e.type != LlmException.Type.AUTH;   // 401/403 直接配置错误，重试无意义
    }

    /** 供诊断展示：当前预算（秒） */
    static long budgetSeconds() { return TimeUnit.MILLISECONDS.toSeconds(rateLimitBudgetMs); }
}
