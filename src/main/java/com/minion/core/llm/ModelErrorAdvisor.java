package com.minion.core.llm;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 模型请求出错时给人看的分类建议与脱敏。只管展示文本：异常的 type / retryable / httpCode / body 不经这里改，
 *  重试次数、退避和回退都不看这里的输出。
 *
 * 恢复逻辑（LlmRecovery、StreamRecoveryPolicy、isToolChoiceUnsupported）是在「响应体 + 异常消息」里找关键字判断的
 * （上下文超限、图片被拒、tool_choice 不支持、过载），所以这里的建议文字里不能出现那些词，否则本来不该恢复的 400
 *  会被当成超限去强制压缩、被当成图片被拒去降级。改这里的文案之前先看 ModelErrorAdviceRecoveryIsolationTest：
 * 长度类建议只说「处理长度/精简历史」，不写「上下文+超/长度」组合；能力类建议写「看不了/处理不了/接受不了」，不写「不支持」。 */
public final class ModelErrorAdvisor {
    private ModelErrorAdvisor() { }

    static final String MASK = "***";
    /** 响应体摘录的长度上限（沿用以前的 500） */
    private static final int EXCERPT_LIMIT = 500;
    /** 短于这个长度的「密钥」可能是普通单词，不做整串替换 */
    private static final int MIN_SECRET = 12;

    static final String AUTH_ADVICE = "请确认该 API Key 属于当前 URL 对应的提供方";
    static final String CONTEXT_ADVICE = "输入超出了模型的处理长度，建议精简历史消息或开新会话，并降低输出上限";
    static final String TOOL_ADVICE = "模型可能处理不了当前的工具调用格式，或者工具参数太长，请检查提供方的工具能力";
    static final String IMAGE_ADVICE = "当前模型可能看不了图片，请移除图片后重试，或换用多模态模型";
    static final String THINKING_ADVICE = "模型可能接受不了这个思考参数，请关掉深度思考后重试";
    static final String QUOTA_ADVICE = "额度或余额不足，请到提供方控制台查额度";
    static final String RATE_ADVICE = "触发了限流或并发上限，请降低子 Agent 并行数并稍后重试";
    static final String GENERIC_RATE_LIMIT_ADVICE = "请求被限流（429），可能是并发限制或额度原因，请查看提供方返回";
    /** 网络、超时共用的排障顺序；不断言请求没有被执行（超时的请求服务端可能已经收到） */
    static final String CHECKLIST = "排障建议：依次核对 URL 地址有没有拼对、内网通不通；要不要代理、代理有没有拦；"
            + "证书有没有被内网网关替换拦截；超时是不是太短";

    // ===== 建议 =====

    /** 一句主建议；给不出建议时是空串 */
    public static String advice(int httpCode, String body) {
        String lower = lower(body);
        if (httpCode == 400 || httpCode == 413) {
            String advice = badRequestAdvice(lower);
            if (!advice.isEmpty()) return advice;
            return httpCode == 413 && !lower.trim().isEmpty() ? CONTEXT_ADVICE : "";
        }
        if (httpCode == 429) return rateLimitAdvice(body);
        if (httpCode == 401 || httpCode == 403) return AUTH_ADVICE;
        return "";
    }

    /** 400 / 413 按响应体里的关键词分类，不分大小写；先后：上下文 → 工具 → 图片 → 思考 */
    private static String badRequestAdvice(String lower) {
        if (contextLike(lower)) return CONTEXT_ADVICE;
        if (lower.contains("tool") || lower.contains("function")) return TOOL_ADVICE;
        if (lower.contains("image") || lower.contains("vision")) return IMAGE_ADVICE;
        if (lower.contains("reasoning") || lower.contains("thinking")) return THINKING_ADVICE;
        return "";
    }

    private static boolean contextLike(String lower) {
        if (lower.contains("context") || lower.contains("window") || lower.contains("too long") || lower.contains("length"))
            return true;
        return lower.contains("token") && (lower.contains("超") || lower.contains("limit")
                || lower.contains("exceed") || lower.contains("maximum") || lower.contains("too many"));
    }

    /** 429 的建议：与 {@link LlmException#failureClass} 共用 {@link ModelFailureClass} 的同一个判定
     *  （响应体先脱敏再分类）。分类结果与接线前逐字一致：额度 → 额度建议；限流 → 限流建议；都不沾 → 通用那句。 */
    private static String rateLimitAdvice(String body) {
        switch (ModelFailureClass.classifyRateLimit(body)) {
            case QUOTA: return QUOTA_ADVICE;
            case RATE: return RATE_ADVICE;
            default: return GENERIC_RATE_LIMIT_ADVICE;
        }
    }

    static String notFoundAdvice() {
        return "OpenAI 兼容的服务一般要以 /chat/completions 结尾，或者填基础地址；火山方舟的模型名填接入点 ID，例如 ep-…"
                + "；命令行：config.properties 的 model.url / model.name";
    }

    // ===== 完整消息（LlmException.of 用；每类的第一句和以前一样） =====

    static String authMessage(int httpCode, String body) {
        return "认证失败(" + httpCode + ")，请检查 API Key（界面：设置里的模型配置；命令行：config.properties 的 model.key）。"
                + AUTH_ADVICE + serverText(body);
    }

    static String notFoundMessage(int httpCode, String body) {
        return "接口地址或模型名不对(" + httpCode + ")：请核对模型设置里的接口地址与模型名（" + notFoundAdvice() + "）"
                + serverText(body);
    }

    static String rateLimitMessage(int httpCode, String body) {
        String advice = rateLimitAdvice(body);
        return advice == GENERIC_RATE_LIMIT_ADVICE
                ? advice + serverText(body) : "请求被限流（" + httpCode + "）：" + advice + serverText(body);
    }

    /** 关键词都不沾时保持以前的格式：只有状态码和响应体 */
    static String badRequestMessage(int httpCode, String body) {
        String excerpt = excerpt(body);
        String advice = advice(httpCode, body);
        if (advice.isEmpty()) return "请求被拒绝(" + httpCode + ")" + (excerpt.isEmpty() ? "" : "：\n" + excerpt);
        return "请求被拒绝(" + httpCode + ")：" + advice + (excerpt.isEmpty() ? "" : "\n服务端返回：" + excerpt);
    }

    static String serverMessage(int httpCode, String body) {
        return "API 错误(" + httpCode + "): " + excerpt(body);
    }

    private static String serverText(String body) {
        String excerpt = excerpt(body);
        return excerpt.isEmpty() ? "" : "；服务端返回：" + excerpt;
    }

    // ===== 网络、超时 =====

    /** 开头的「网络错误: 」「请求超时: 」「请求超时：」是状态指示器剥前缀用的，不能改 */
    static String networkMessage(String detail) { return "网络错误: " + detail + sentenceEnd(detail) + CHECKLIST; }

    static String timeoutMessage(String detail) { return "请求超时: " + detail + sentenceEnd(detail) + CHECKLIST; }

    static String firstTokenTimeoutMessage(String thresholdText) {
        return "请求超时：" + thresholdText + "内未收到模型输出。" + CHECKLIST;
    }

    private static String sentenceEnd(String detail) {
        String d = detail == null ? "" : detail;
        return d.isEmpty() || "。．.！!？?".indexOf(d.charAt(d.length() - 1)) >= 0 ? "" : "。";
    }

    // ===== 脱敏 =====

    /** 响应体摘录：先脱敏再截断（反过来会漏出半个令牌） */
    public static String excerpt(String body) {
        String masked = mask(body);
        return masked.length() > EXCERPT_LIMIT ? masked.substring(0, EXCERPT_LIMIT) : masked;
    }

    /** 响应体原文脱敏：sk- 这类长令牌、Bearer、密钥类字段的值、Cookie 和 Set-Cookie、地址里的口令，一律掩成 *** */
    public static String mask(String body) {
        if (body == null || body.isEmpty()) return "";
        String out = maskCookies(body);
        out = URL_PASSWORD.matcher(out).replaceAll("$1" + MASK + "$3");
        out = BEARER.matcher(out).replaceAll("Bearer " + MASK);
        out = maskFields(out);
        return TOKENISH.matcher(out).replaceAll(MASK);
    }

    /** 服务端把这次的 API Key 原样回显在报错里（什么写法都有）：消息里换成 ***，异常其余字段原样 */
    public static LlmException withoutSecret(LlmException failure, String secret) {
        if (failure == null || secret == null || secret.trim().length() < MIN_SECRET || failure instanceof LlmRecovery.Failure
                || !failure.getMessage().contains(secret))
            return failure;
        return new LlmException(failure.type, failure.getMessage().replace(secret, MASK), failure.retryable,
                failure.httpCode, failure.body, failure.retryAfterMs);
    }

    private static final Pattern COOKIE_KEY = Pattern.compile("(?i)\\b(?:set-cookie|cookie)([\"']?\\s*[:=]\\s*[\"']?)");
    private static final Pattern URL_PASSWORD = Pattern.compile("(://[^:/\\s\"'@]+:)([^@/\\s\"']+)(@)");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[^\\s\"',;<>]+");
    /** 值前面是 Bearer 的交给 BEARER 处理，保留「Bearer ***」的读法。分隔符后面只留一个 \s：
     *  两个量词夹一个可选项的写法在超长空白上是平方级回溯 */
    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(?<![a-z0-9_])((?:x-)?(?:api[_-]?key|apikey|api[_-]?token|access[_-]?key|access[_-]?token"
                    + "|refresh[_-]?token|id[_-]?token|session[_-]?token|auth[_-]?token|secret|password|passwd"
                    + "|token|authorization))([\"']?\\s*[:=]\\s*)([\"']?)(?!bearer[\\s\"']|$)([^\\s\"',;}\\]&]+)");
    private static final Pattern TOKENISH = Pattern.compile(
            "\\bsk-[A-Za-z0-9_-]{4,}|\\beyJ[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]{4,}){1,2}");

    /** Cookie / Set-Cookie 的值整段掩码：带引号的只掩到引号为止（JSON 里的头字段），不带的掩到行尾 */
    private static String maskCookies(String text) {
        Matcher m = COOKIE_KEY.matcher(text);
        StringBuilder out = new StringBuilder();
        int copied = 0;
        while (m.find()) {
            int valueStart = m.end();
            if (valueStart <= copied) continue;   // 落在上一个已经掩过的范围里
            int valueEnd = text.charAt(valueStart - 1) == '"' || text.charAt(valueStart - 1) == '\''
                    ? nextQuote(text, valueStart) : endOfLine(text, valueStart);
            out.append(text, copied, valueStart).append(MASK);
            copied = valueEnd;
        }
        out.append(text, copied, text.length());
        return out.toString();
    }

    private static int nextQuote(String text, int from) {
        for (int i = from; i < text.length() && text.charAt(i) != '\n'; i++)
            if (text.charAt(i) == '"' || text.charAt(i) == '\'') return i;
        return endOfLine(text, from);
    }

    private static int endOfLine(String text, int from) {
        int eol = text.indexOf('\n', from);
        return eol < 0 ? text.length() : eol;
    }

    private static String maskFields(String text) {
        Matcher m = SECRET_FIELD.matcher(text);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + m.group(2) + m.group(3) + MASK));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String lower(String body) { return body == null ? "" : body.toLowerCase(Locale.ROOT); }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) if (text.contains(word)) return true;
        return false;
    }
}
