package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Usage;

/**
 * 一次模型请求的收尾观测（Win7 内网适配开发文档 T3）：成功、失败、被中断都算一次。
 * 只含结束原因、用量与耗时，不含正文、工具参数、地址或凭据。无界面模式把它写进 stream-json，
 * 冒烟与评测据此逐条记录 finish_reason / 耗时 / token，不必再翻日志；界面不消费。
 */
public final class ModelRequestObservation {
    /** 模型的 finish_reason（stop / tool_calls / length …）；请求失败为 error；什么都没收到为 null */
    public final String finishReason;
    /** 本次请求是否拿到了完整的流响应（finish 不是 error、也没有异常） */
    public final boolean ok;
    /** 失败原因：“异常类型[http 码]”，成功为空串。不含响应体 */
    public final String error;
    public final int inputTokens, outputTokens, reasoningTokens;
    /** 用量是接口返回的（false）还是本地估算的（true） */
    public final boolean usageEstimated;
    /** 从发起请求到结束，含客户端内的重试与退避等待 */
    public final long durationMs;
    /** 首个流式增量到达的毫秒数；一个增量都没收到为 -1 */
    public final long firstDeltaMs;
    public final int toolCalls;
    /** 接口报的前缀缓存命中 / 未命中 token（能力补齐 WP7：上下文策略 A/B 对比要量“缓存损失”）。
     *  cacheReported=false 表示接口这次没报缓存字段，上面两个数按 0 记，不能当成“命中为 0” */
    public final int cacheHitTokens, cacheMissTokens;
    public final boolean cacheReported;
    private String taskId;

    /** 可选根任务关联；不参与请求结果或完成判定。 */
    public void taskId(String taskId){this.taskId=taskId==null||taskId.trim().isEmpty()?null:taskId.trim();}

    /** 不带缓存字段的观测（接口没报、或调用方不关心）：与“没报”同义 */
    public ModelRequestObservation(String finishReason, boolean ok, String error, int inputTokens, int outputTokens,
                                   int reasoningTokens, boolean usageEstimated, long durationMs, long firstDeltaMs,
                                   int toolCalls) {
        this(finishReason, ok, error, inputTokens, outputTokens, reasoningTokens, usageEstimated, durationMs, firstDeltaMs,
                toolCalls, 0, 0, false);
    }

    public ModelRequestObservation(String finishReason, boolean ok, String error, int inputTokens, int outputTokens,
                                   int reasoningTokens, boolean usageEstimated, long durationMs, long firstDeltaMs,
                                   int toolCalls, int cacheHitTokens, int cacheMissTokens, boolean cacheReported) {
        this.finishReason = finishReason;
        this.ok = ok;
        this.error = error;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.reasoningTokens = reasoningTokens;
        this.usageEstimated = usageEstimated;
        this.durationMs = durationMs;
        this.firstDeltaMs = firstDeltaMs;
        this.toolCalls = toolCalls;
        this.cacheHitTokens = Math.max(0, cacheHitTokens);
        this.cacheMissTokens = Math.max(0, cacheMissTokens);
        this.cacheReported = cacheReported;
    }

    /** 调用点手里的三样东西：finish、usage、异常。三者皆空说明请求没发完（线程被中断） */
    public static ModelRequestObservation of(String finish, Usage usage, LlmException error, long durationMs,
                                             long firstDeltaMs, int toolCalls) {
        boolean failed = error != null || "error".equals(finish);
        boolean noResponse = finish == null && usage == null && error == null;
        return new ModelRequestObservation(finish == null ? (noResponse ? "none" : "error") : finish, !failed && !noResponse,
                failed || noResponse ? describe(error) : "",
                usage == null ? 0 : usage.inputTokens, usage == null ? 0 : usage.outputTokens,
                usage == null ? 0 : usage.reasoningTokens, usage == null || usage.estimated,
                Math.max(0L, durationMs), firstDeltaMs, toolCalls,
                usage == null ? 0 : usage.cacheHitTokens, usage == null ? 0 : usage.cacheMissTokens,
                usage != null && usage.cacheReported);
    }

    private static String describe(LlmException error) {
        if (error == null) return "INTERRUPTED";
        return error.type == null ? "ERROR" : error.type.name() + "[" + error.httpCode + "]";
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("finish_reason", finishReason);
        o.addProperty("ok", ok);
        o.addProperty("error", error);
        o.addProperty("input_tokens", inputTokens);
        o.addProperty("output_tokens", outputTokens);
        o.addProperty("reasoning_tokens", reasoningTokens);
        o.addProperty("usage_estimated", usageEstimated);
        o.addProperty("duration_ms", durationMs);
        o.addProperty("first_delta_ms", firstDeltaMs);
        o.addProperty("tool_calls", toolCalls);
        o.addProperty("cache_hit_tokens", cacheHitTokens);
        o.addProperty("cache_miss_tokens", cacheMissTokens);
        o.addProperty("cache_reported", cacheReported);
        if(taskId!=null)o.addProperty("task_id",taskId);
        return o;
    }
}
