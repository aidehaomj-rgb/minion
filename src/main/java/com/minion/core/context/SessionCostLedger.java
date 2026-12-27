package com.minion.core.context;

import com.google.gson.JsonObject;
import com.minion.core.llm.Usage;

import java.nio.charset.StandardCharsets;

/**
 * P1-5 会话级 token 与工具成本账本：只存数字与计数（绝不存提示词、工具参数或结果正文），纯内存不自动落盘。
 * 口径：apiInput/Output/Reasoning 只累加非 estimated 的真实报告；estimatedInputTokens 只累加 estimated/缺失 usage 请求的
 * 本地估算输入，因此 apiInputTokens + estimatedInputTokens 是不重复计算的输入总量基数（用于 overBudget 阈值判定）。
 * 会话建的账本记着自己属于哪个会话号：/new 给同一个 Session 对象换了号之后，旧的不再算它的，下次用到时重建。
 */
public final class SessionCostLedger {
    private long requests, reportedRequests, estimatedOnlyRequests;
    private long apiInputTokens, apiOutputTokens, apiReasoningTokens, estimatedInputTokens, cacheHitTokens;
    private long toolResultChars, toolResultBytes;
    private long compactions, compactionSavedTokens;
    private final long startedAt;
    private long updatedAt;
    /** 属于哪个会话号；null = 不认会话号（无参构造的账本对任何会话号都算属于） */
    private final String sessionId;

    public SessionCostLedger() { this(null); }

    public SessionCostLedger(String sessionId) {
        long now = System.currentTimeMillis();
        this.sessionId = sessionId;
        this.startedAt = now;
        this.updatedAt = now;
    }

    /** 这份账本是不是这个会话的：/new 换号之后，换号之前建的那个就不属于它了 */
    public synchronized boolean belongsTo(String sessionId) {
        return this.sessionId == null || this.sessionId.equals(sessionId);
    }

    public synchronized void recordUsage(Usage u) {
        requests++;
        if (u != null && !u.estimated) {
            reportedRequests++;
            apiInputTokens += Math.max(0, u.inputTokens);
            apiOutputTokens += Math.max(0, u.outputTokens);
            apiReasoningTokens += Math.max(0, u.reasoningTokens);
            if (u.cacheReported) cacheHitTokens += Math.max(0, u.cacheHitTokens);
        } else {
            estimatedOnlyRequests++;
            estimatedInputTokens += Math.max(0, u != null ? u.inputTokens : 0);
        }
        updatedAt = System.currentTimeMillis();
    }

    public synchronized void recordToolResult(String content) {
        if (content != null && !content.isEmpty()) {
            toolResultChars += content.length();
            toolResultBytes += content.getBytes(StandardCharsets.UTF_8).length;
        }
        updatedAt = System.currentTimeMillis();
    }

    public synchronized void recordCompaction(long beforeEstTokens, long afterEstTokens) {
        compactions++;
        long saved = beforeEstTokens - afterEstTokens;
        if (saved > 0) compactionSavedTokens += saved;
        updatedAt = System.currentTimeMillis();
    }

    public synchronized JsonObject toJson(long warnThreshold) {
        JsonObject o = new JsonObject();
        o.addProperty("requests", requests);
        o.addProperty("reportedRequests", reportedRequests);
        o.addProperty("estimatedOnlyRequests", estimatedOnlyRequests);
        o.addProperty("apiInputTokens", apiInputTokens);
        o.addProperty("apiOutputTokens", apiOutputTokens);
        o.addProperty("apiReasoningTokens", apiReasoningTokens);
        o.addProperty("estimatedInputTokens", estimatedInputTokens);
        o.addProperty("cacheHitTokens", cacheHitTokens);
        o.addProperty("toolResultChars", toolResultChars);
        o.addProperty("toolResultBytes", toolResultBytes);
        o.addProperty("compactions", compactions);
        o.addProperty("compactionSavedTokens", compactionSavedTokens);
        o.addProperty("startedAt", startedAt);
        o.addProperty("updatedAt", updatedAt);
        o.addProperty("scope", "session_memory_only");
        long inputBasis = apiInputTokens + estimatedInputTokens;
        o.addProperty("overBudget", warnThreshold > 0L && inputBasis >= warnThreshold);
        o.addProperty("warnThreshold", warnThreshold);
        return o;
    }
}
