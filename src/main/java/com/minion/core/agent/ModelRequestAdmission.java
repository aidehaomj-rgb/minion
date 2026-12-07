package com.minion.core.agent;

import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.LlmException;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按端点共用的模型请求准入（2026-12-03，对照 ZCode 的 modelRequestAdmission）。
 *
 * <p>问题：并行子 Agent 各自退避——某一路撞 429/529 时，其它路和主 Agent 的请求照发，一起撞端点，
 * 内网限流下越撞越乱。做法：同端点共用一个“关闭至”时刻——任一路撞限流/过载后把端点关一段时间
 * （服务端 Retry-After 与策略退避取大值，封顶 {@link #MAX_CLOSE_MS}），其余路在发请求前
 * {@link #awaitPermit} 排队等到开放再发；成功一次即视为端点恢复（关闭时刻不回拨，自然到期）。
 * 只协调进程内、同端点、走模型客户端的请求；侧路（压缩摘要）不参与。
 * 这不是 OS 级限速：端点关闭期间的等待仍可被取消（中断即返回 CANCELLED）。
 */
public final class ModelRequestAdmission {

    /** 单次关闭的封顶：Retry-After 再大也不让整个端点停太久（主循环自己的长重试另有 20 分钟墙钟） */
    static final long MAX_CLOSE_MS = 120 * 1000L;
    private static final ConcurrentHashMap<String, ModelRequestAdmission> BY_ENDPOINT =
            new ConcurrentHashMap<String, ModelRequestAdmission>();

    private final String endpoint;
    private volatile long closedUntil;
    private volatile long lastRateLimitAt;
    private volatile String lastReason;

    private ModelRequestAdmission(String endpoint) { this.endpoint = endpoint; }

    /** 同一端点（模型 URL）共用一个准入；endpoint 为空按 "default"；末尾的 / 不算差别 */
    public static ModelRequestAdmission forEndpoint(String endpoint) {
        String key = endpoint == null || endpoint.trim().isEmpty() ? "default" : endpoint.trim().toLowerCase(Locale.ROOT);
        while (key.endsWith("/") && key.length() > 1) key = key.substring(0, key.length() - 1);
        ModelRequestAdmission fresh = new ModelRequestAdmission(key);
        ModelRequestAdmission prior = BY_ENDPOINT.putIfAbsent(key, fresh);
        return prior == null ? fresh : prior;
    }

    /** 测试 / 切换配置时清空进程内登记 */
    static void resetAll() { BY_ENDPOINT.clear(); }

    public String endpoint() { return endpoint; }

    /** 端点还要关闭多久（≤0 = 已开放） */
    public long closedForMillis() { return closedUntil - System.currentTimeMillis(); }

    /** 最近一次限流的原因（诊断 / child_status 用）；没有则 null */
    public String lastReason() { return lastReason; }
    public long lastRateLimitAt() { return lastRateLimitAt; }

    /** 发请求前调用：端点关闭期间等待（封顶 maxWaitMs），开放即放行。
     *  等待期间被中断（取消 / 子 Agent 被取消）：恢复中断标志并抛 CANCELLED，调用方按“已取消”处理，不发请求。
     *  @return false = 等到 maxWaitMs 仍关闭（调用方照发，由自己的重试处理；不在这里失败） */
    public boolean awaitPermit(long maxWaitMs) throws LlmException {
        long deadline = System.currentTimeMillis() + Math.max(0, maxWaitMs);
        long waited = 0;
        while (true) {
            long closedFor = closedForMillis();
            if (closedFor <= 0) {
                if (waited > 0) DiagnosticLog.info("admission", "端点 " + endpoint + " 限流准入已开放，本次排队 " + waited + " 毫秒");
                return true;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return false;
            long slice = Math.min(closedFor, remaining);
            try {
                synchronized (this) {
                    if (closedForMillis() <= 0) continue;
                    wait(Math.max(1, slice));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new com.minion.core.llm.LlmRecovery.Failure(com.minion.core.llm.LlmRecovery.Category.CANCELLED,
                        LlmException.Type.NETWORK, "等待端点限流准入时被中断", false, 0, null);
            }
            waited += slice;
        }
    }

    /** 某一路撞限流 / 过载：把端点关一会儿（Retry-After 与策略退避取大值，封顶 MAX_CLOSE_MS），其余路排队等 */
    public void noteRateLimited(long retryAfterMs, long policyDelayMs, String reason) {
        shrink();   // W13：撞限流 / 过载的同时把并发窗口减半（下限 1）
        long close = Math.min(MAX_CLOSE_MS, Math.max(Math.max(retryAfterMs, policyDelayMs), 0));
        long until = System.currentTimeMillis() + close;
        long prior;
        do { prior = closedUntil; if (prior >= until) { noteReason(reason); return; } }
        while (!compareAndSetClosed(prior, until));
        noteReason(reason);
        synchronized (this) { notifyAll(); }
        DiagnosticLog.warn("admission", "端点 " + endpoint + " 限流/过载（" + reason + "），关闭 " + close + " 毫秒，其余请求排队");
    }

    private void noteReason(String reason) {
        lastRateLimitAt = System.currentTimeMillis();
        if (reason != null && !reason.isEmpty()) lastReason = reason;
    }

    /** volatile 字段上没有 CAS：用 synchronized 保护这一次比较并交换（关闭时刻只向后推，不回拨） */
    private synchronized boolean compareAndSetClosed(long expect, long update) {
        if (closedUntil != expect) return false;
        closedUntil = update; return true;
    }

    public void noteSuccess() { /* 端点关闭时刻不回拨：到期自然开放；这里只留钩子，便于诊断扩展 */ }

    // ==================== W13：并发窗口（AIMD） ====================

    /** 连续多少次成功之后窗口 +1 */
    static final int AIMD_SUCCESS_STREAK = 5;
    /** 等在途名额的上限：等不到就照发，由各自的限流重试兜底（不让任何请求死在队伍里） */
    static final long SLOT_WAIT_MS = 60 * 1000L;
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger successStreak = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int concurrencyLimit = 2;
    /** ≤0 = 还没被限流缩过，按上限 */
    private volatile int window;

    /** 窗口上限（配置的并发子 Agent 数，夹 1..16）；调低时当前窗口跟着收 */
    public void concurrencyLimit(int limit) {
        int clamped = Math.max(1, Math.min(16, limit));
        concurrencyLimit = clamped;
        if (window > clamped) window = clamped;
    }

    /** 当前允许同时在途的子 Agent 请求数 */
    public int window() { int w = window; return w > 0 ? w : concurrencyLimit; }
    public int inFlight() { return inFlight.get(); }

    /**
     * 子 Agent 发请求前拿一个在途名额：窗口已满时排队（封顶 maxWaitMs），有人释放就接着上。
     * @return false = 等不到名额（调用方照发）；等待期间被中断则抛 CANCELLED
     */
    public boolean acquireSlot(long maxWaitMs) throws LlmException {
        long deadline = System.currentTimeMillis() + Math.max(0, maxWaitMs);
        while (true) {
            int used = inFlight.get();
            if (used < window() && inFlight.compareAndSet(used, used + 1)) return true;
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                DiagnosticLog.warn("admission", "端点 " + endpoint + " 并发窗口 " + window() + " 已满，等待 " + maxWaitMs + " 毫秒仍无名额，本次照发");
                return false;
            }
            try {
                synchronized (this) {
                    if (inFlight.get() < window()) continue;
                    wait(Math.max(1, Math.min(50L, remaining)));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new com.minion.core.llm.LlmRecovery.Failure(com.minion.core.llm.LlmRecovery.Category.CANCELLED,
                        LlmException.Type.NETWORK, "等待端点并发名额时被中断", false, 0, null);
            }
        }
    }

    /** 请求结束归还名额；成功的一次计入恢复窗口的连续成功数（撞限流的那次走 {@link #noteRateLimited}，窗口减半），
     *  其它失败打断连续成功数 */
    public void releaseSlot(boolean succeeded) {
        int used;
        do { used = inFlight.get(); } while (used > 0 && !inFlight.compareAndSet(used, used - 1));
        if (succeeded) noteRequestSuccess(); else successStreak.set(0);
        synchronized (this) { notifyAll(); }
    }

    private void noteRequestSuccess() {
        if (successStreak.incrementAndGet() < AIMD_SUCCESS_STREAK) return;
        successStreak.set(0);
        int limit = concurrencyLimit, w = window();
        if (w < limit) {
            window = w + 1;
            DiagnosticLog.info("admission", "端点 " + endpoint + " 连续 " + AIMD_SUCCESS_STREAK + " 次请求成功，并发窗口恢复到 " + window);
        }
    }

    /** 撞限流 / 过载：窗口减半，下限 1，连续成功数清零 */
    private void shrink() {
        successStreak.set(0);
        int next = Math.max(1, window() / 2);
        if (next < window()) {
            window = next;
            DiagnosticLog.warn("admission", "端点 " + endpoint + " 并发窗口减半到 " + window);
        }
    }

    /** 一行状态（child_status / 诊断用） */
    public String statusText() {
        long closedFor = closedForMillis();
        if (closedFor <= 0) return null;
        return "端点限流准入：还需等待 " + String.format(Locale.ROOT, "%.1f", closedFor / 1000.0) + " 秒"
                + (lastReason == null ? "" : "（" + lastReason + "）");
    }

    /** 限流（429）或过载（529 / overloaded_error）才共享准入；其它错误各路自己处理 */
    public static boolean isRateLimit(LlmException e) {
        if (e == null) return false;
        return e.type == LlmException.Type.RATE_LIMIT || e.httpCode == 529
                || (e.getMessage() != null && e.getMessage().contains("overloaded_error"));
    }

    @Override public String toString() { return "ModelRequestAdmission[" + endpoint + "]"; }
}
