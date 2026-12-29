package com.minion.core.llm;

public class LlmException extends Exception {

    public enum Type { AUTH, RATE_LIMIT, BAD_REQUEST, NETWORK, TIMEOUT, OTHER }

    public final Type type;
    public final boolean retryable;
    /** HTTP 状态码（非 HTTP 错误为 0；瞬时错误长重试判断依据） */
    public final int httpCode;
    /** 原始响应体（非 HTTP 错误或未捕获为 null；429/500/502 指示器展示用） */
    public final String body;
    /** 服务端 Retry-After 头折算的毫秒数（0=无/非法/超上限；重试延迟取其与策略延迟的较大值） */
    public final long retryAfterMs;
    /** 失败分类（组合 A P0-2）：只读，由 {@link ModelFailureClass#classify(int, String)} 按状态码与响应体算出；
     *  与 {@link ModelErrorAdvisor} 的限流建议共用同一个判定。额度不足（QUOTA）不进长重试。 */
    public final ModelFailureClass.Kind failureClass;

    public LlmException(Type type, String message, boolean retryable) {
        this(type, message, retryable, 0, null);
    }

    public LlmException(Type type, String message, boolean retryable, int httpCode, String body) {
        this(type, message, retryable, httpCode, body, 0);
    }

    public LlmException(Type type, String message, boolean retryable, int httpCode, String body, long retryAfterMs) {
        super(message);
        this.type = type;
        this.retryable = retryable;
        this.httpCode = httpCode;
        this.body = body;
        this.retryAfterMs = retryAfterMs;
        this.failureClass = ModelFailureClass.classify(httpCode, body);
    }

    /** 失败分类的只读访问器（与字段同值；给按方法取值的调用方用） */
    public ModelFailureClass.Kind failureClass() { return failureClass; }

    public static LlmException of(int httpCode, String body) {
        return of(httpCode, body, 0);
    }

    /** 消息文本由 ModelErrorAdvisor 给（一句建议 + 脱敏后的响应体摘录）；type / retryable / httpCode / body 的定法没变，
     *  恢复逻辑看的也只有这几样。 */
    public static LlmException of(int httpCode, String body, long retryAfterMs) {
        if (httpCode == 401 || httpCode == 403) {
            return new LlmException(Type.AUTH, ModelErrorAdvisor.authMessage(httpCode, body), false, httpCode, body, retryAfterMs);
        }
        if (httpCode == 404 || httpCode == 405) {
            // 多数是接口地址不对（比如只填了域名、路径写错）；不少服务对“模型名不存在”也回 404，所以两样都让核对。原文一并给出，方便排错
            return new LlmException(Type.OTHER, ModelErrorAdvisor.notFoundMessage(httpCode, body), false, httpCode, body, retryAfterMs);
        }
        if (httpCode == 429) {
            return new LlmException(Type.RATE_LIMIT, ModelErrorAdvisor.rateLimitMessage(httpCode, body), true, httpCode, body, retryAfterMs);
        }
        if (httpCode == 400 || httpCode == 413) {
            // 带 body：400 根因（如上下文超限、tool_call 配对）只在响应体里，
            // 曾只给通用文案导致无法诊断
            return new LlmException(Type.BAD_REQUEST, ModelErrorAdvisor.badRequestMessage(httpCode, body), false, httpCode, body, retryAfterMs);
        }
        return new LlmException(Type.OTHER, ModelErrorAdvisor.serverMessage(httpCode, body), httpCode >= 500, httpCode, body, retryAfterMs);
    }
}
