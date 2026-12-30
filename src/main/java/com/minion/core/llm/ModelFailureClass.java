package com.minion.core.llm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Locale;
import java.util.regex.Pattern;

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

    /**
     * 429 里表示「额度或余额不足」的关键词。英文四个词与接线前的限流建议口径逐字一致；
     * 中文只收明确的额度 / 周期上限短语（智谱的周、月套餐额度用完时写的是「您已达到每周/每月使用上限」），
     * 不收裸的「上限」「已达上限」——「并发数已达上限」是限流，不是额度不足。
     */
    private static final String[] QUOTA_WORDS = {"quota", "insufficient", "balance", "余额",
            "每周/每月使用上限", "每周使用上限", "每月使用上限",
            "额度不足", "配额不足", "套餐额度", "额度已用完", "额度已用尽", "额度耗尽"};
    /** 429 里表示「限流或并发上限」的关键词（与接线前的限流建议口径逐字一致） */
    private static final String[] RATE_WORDS = {"rate", "concurrency", "parallel", "rpm", "tpm"};

    /** 智谱「已达到每周/每月使用上限」的错误码：响应体的 type 写的是 rate_limit_error，字面上看是限流，实际是套餐额度用完 */
    private static final String QUOTA_ERROR_CODE = "1310";
    /** JSON 的 code 字段是 1310（字符串或数字都算）；响应体不是完整 JSON、或外面包着一层状态文本时的认法 */
    private static final Pattern QUOTA_CODE_FIELD = Pattern.compile("\"code\"\\s*:\\s*\"?1310\"?(?![0-9])");
    /** 报错消息里的「[1310]」标记 */
    private static final Pattern QUOTA_CODE_BRACKET = Pattern.compile("\\[1310\\]");

    /**
     * 按 HTTP 状态码与响应体分类。响应体先经 {@link ModelErrorAdvisor#mask(String)} 脱敏再转小写匹配。
     *
     * <ul>
     *   <li>429：命中额度类关键词、或带智谱的额度错误码 1310 → {@link Kind#QUOTA}；
     *       命中限流类关键词 → {@link Kind#RATE}；都不沾 → {@link Kind#OTHER}
     *       （界面上仍给通用的限流提示，行为与接线前一致）；</li>
     *   <li>529，或响应体含 {@code overloaded_error} → {@link Kind#OVERLOAD}；</li>
     *   <li>其余（含非 HTTP 错误）→ {@link Kind#OTHER}。</li>
     * </ul>
     */
    public static Kind classify(int httpCode, String body) {
        String lower = ModelErrorAdvisor.mask(body).toLowerCase(Locale.ROOT);
        if (httpCode == 429) {
            if (containsAny(lower, QUOTA_WORDS) || carriesQuotaCode(lower)) return Kind.QUOTA;
            if (containsAny(lower, RATE_WORDS)) return Kind.RATE;
            return Kind.OTHER;
        }
        if (httpCode == 529 || lower.contains("overloaded_error")) return Kind.OVERLOAD;
        return Kind.OTHER;
    }

    /** 429 的分类（{@link ModelErrorAdvisor} 的限流建议走这里，保证与 {@link #classify(int, String)} 是同一个判定） */
    static Kind classifyRateLimit(String body) { return classify(429, body); }

    /**
     * （已脱敏、已转小写的）响应体里有没有智谱的额度错误码 1310。先按 JSON 读 {@code code} 字段（顶层，或 {@code error} 里面；
     * 外层带「429 」这类状态前缀时从第一个 {@code {} 起读），读不出来再按上面的两条文本记法认。
     * 不用「整段里出现过 1310」：时间戳和请求号里也有这四位数字。
     */
    private static boolean carriesQuotaCode(String lower) {
        int start = lower.indexOf('{');
        if (start >= 0) {
            try {
                JsonElement root = new JsonParser().parse(lower.substring(start));
                if (root != null && root.isJsonObject()) {
                    JsonObject top = root.getAsJsonObject();
                    if (isQuotaCode(top.get("code"))) return true;
                    JsonElement nested = top.get("error");
                    if (nested != null && nested.isJsonObject() && isQuotaCode(nested.getAsJsonObject().get("code"))) return true;
                }
            } catch (RuntimeException notJson) { /* 不是完整的 JSON：按文本记法认 */ }
        }
        return QUOTA_CODE_FIELD.matcher(lower).find() || QUOTA_CODE_BRACKET.matcher(lower).find();
    }

    /** JSON 的 {@code code} 字段是 1310（写成字符串或数字都算） */
    private static boolean isQuotaCode(JsonElement code) {
        return code != null && code.isJsonPrimitive() && QUOTA_ERROR_CODE.equals(code.getAsString().trim());
    }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) if (text.contains(word)) return true;
        return false;
    }
}
