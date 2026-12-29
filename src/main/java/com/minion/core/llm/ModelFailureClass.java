package com.minion.core.llm;

import java.util.Locale;

/**
 * 模型请求失败的统一分类（组合 A P0-2）。
 *
 * <p>{@link LlmException#failureClass} 与 {@link ModelErrorAdvisor} 的限流建议<b>共用这一个函数</b>：
 * 「额度不足」和「限流」在界面上给的建议、AgentLoop 要不要进长重试、要不要走降级链，看的是同一份判定，
 * 不会出现「建议说额度不足、循环却按限流重试二十分钟」这种各说各的。
 *
 * <p>响应体<b>先脱敏再分类</b>：分类结果会被写进错误文案与诊断日志，先脱敏才不会把凭据带出去；
 * 也避免「关键词正好落在被掩掉的那段里」时把额度不足误判成普通限流。
 */
public final class ModelFailureClass {

    private ModelFailureClass() { }

    /** 失败种类：额度/余额不足、限流/并发、过载、其他 */
    public enum Kind { QUOTA, RATE, OVERLOAD, OTHER }

    /** 429 里表示「额度或余额不足」的关键词（与接线前的限流建议口径逐字一致） */
    private static final String[] QUOTA_WORDS = {"quota", "insufficient", "balance", "余额"};
    /** 429 里表示「限流或并发上限」的关键词（与接线前的限流建议口径逐字一致） */
    private static final String[] RATE_WORDS = {"rate", "concurrency", "parallel", "rpm", "tpm"};

    /**
     * 按 HTTP 状态码与响应体分类。响应体先经 {@link ModelErrorAdvisor#mask(String)} 脱敏再转小写匹配。
     *
     * <ul>
     *   <li>429：命中额度类关键词 → {@link Kind#QUOTA}；命中限流类关键词 → {@link Kind#RATE}；都不沾 → {@link Kind#OTHER}
     *       （界面上仍给通用的限流提示，行为与接线前一致）；</li>
     *   <li>529，或响应体含 {@code overloaded_error} → {@link Kind#OVERLOAD}；</li>
     *   <li>其余（含非 HTTP 错误）→ {@link Kind#OTHER}。</li>
     * </ul>
     */
    public static Kind classify(int httpCode, String body) {
        String lower = ModelErrorAdvisor.mask(body).toLowerCase(Locale.ROOT);
        if (httpCode == 429) {
            if (containsAny(lower, QUOTA_WORDS)) return Kind.QUOTA;
            if (containsAny(lower, RATE_WORDS)) return Kind.RATE;
            return Kind.OTHER;
        }
        if (httpCode == 529 || lower.contains("overloaded_error")) return Kind.OVERLOAD;
        return Kind.OTHER;
    }

    /** 429 的分类（{@link ModelErrorAdvisor} 的限流建议走这里，保证与 {@link #classify(int, String)} 是同一个判定） */
    static Kind classifyRateLimit(String body) { return classify(429, body); }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) if (text.contains(word)) return true;
        return false;
    }
}
