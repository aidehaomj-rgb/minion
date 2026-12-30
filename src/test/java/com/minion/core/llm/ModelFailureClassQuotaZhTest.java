package com.minion.core.llm;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 智谱周 / 月套餐额度用完的 429：响应体的 type 写的是 {@code rate_limit_error}、错误码 {@code 1310}，
 * 字面上看是限流，实际是额度不足。
 *
 * <p>证明：① {@code 1310}（字符串或数字，带或不带外层状态文本）判为 {@link ModelFailureClass.Kind#QUOTA}；
 * ② 明确的中文额度 / 周期上限短语判为 QUOTA；③ 正常的限流（含「并发数已达上限」）不进 QUOTA；
 * ④ 时间戳、请求号里出现的 1310 不算数；⑤ 分类仍先脱敏，建议与异常共用同一个判定，文案不含恢复关键词。
 */
public class ModelFailureClassQuotaZhTest {

    /** 本机抓到的智谱真实响应体（周 / 月额度用完） */
    private static final String ZHIPU_1310 = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"code\":\"1310\","
            + "\"message\":\"[1310][您已达到每周/每月使用上限，您的限额将在 2026-12-30 07:13:04 重置。]"
            + "[20261228214806ba8447bf07614cd5]\"}}";
    private static final String FAKE_KEY = "9f3c7ab21e8d4056a8c1310e7d2b5a19";

    // ===== 错误码 1310 =====

    @Test public void realZhipu1310BodyIsQuotaNotRate() {
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, ZHIPU_1310));
        assertEquals(ModelFailureClass.Kind.QUOTA, LlmException.of(429, ZHIPU_1310).failureClass());
    }

    @Test public void messageOnlyBodyWithThe1310MarkIsQuota() {
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429,
                "{\"message\":\"[1310][您已达到每周/每月使用上限，您的限额将在 2026-12-30 07:13:04 重置。]\"}"));
    }

    @Test public void outerStatusTextAroundTheJsonIsTolerated() {
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, "429 " + ZHIPU_1310));
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429,
                "HTTP 429 Too Many Requests\n" + ZHIPU_1310 + "\n(request id 20261228214806ba8447bf07614cd5)"));
    }

    @Test public void numericOrTopLevelCode1310IsQuota() {
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429,
                "{\"error\":{\"type\":\"rate_limit_error\",\"code\":1310,\"message\":\"too many requests\"}}"));
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, "{\"code\":\"1310\"}"));
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, "{\"code\": 1310}"));
    }

    /** 只认 code 字段和 [1310] 标记：时间戳、请求号、别的错误码里的 1310 不算 */
    @Test public void digits1310InsideTimestampsAndRequestIdsDoNotCount() {
        for (String body : new String[]{
                "{\"error\":{\"code\":\"1302\",\"message\":\"rate limited at 2026-12-30 07:13:04, request 20261228214806ba8447bf07614cd5\"}}",
                "{\"error\":{\"code\":\"1302\",\"message\":\"retry after 1310 ms\"}}",
                "{\"error\":{\"code\":\"13102\",\"message\":\"rate limit reached\"}}",
                "{\"request_id\":\"1310\",\"message\":\"Rate limit reached for requests\"}",
                "rate limit reached 1310 times"}) {
            assertNotEquals(body, ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, body));
        }
    }

    // ===== 中文额度词组 =====

    @Test public void explicitChineseQuotaPhrasesAreQuota() {
        for (String body : new String[]{
                "您已达到每周/每月使用上限", "您已达到每周使用上限，请明天再试", "您已达到每月使用上限",
                "套餐额度不足", "额度不足，请充值", "配额不足", "套餐额度已用完", "额度已用尽", "额度耗尽"}) {
            assertEquals(body, ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, body));
        }
    }

    // ===== 正常限流不进 QUOTA =====

    @Test public void ordinaryRateLimitsStayOutOfTheQuotaPath() {
        for (String body : new String[]{
                "Rate limit exceeded",
                "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                        + "\"message\":\"Rate limit reached for requests, please try again later\"}}",
                "rate limit reached for rpm"}) {
            assertEquals(body, ModelFailureClass.Kind.RATE, ModelFailureClass.classify(429, body));
        }
        for (String body : new String[]{
                "请求过于频繁，请稍后再试", "并发数已达上限，请稍后重试", "并发超限",
                "{\"error\":{\"code\":\"1302\",\"type\":\"rate_limit_error\",\"message\":\"并发数已达上限，请稍后重试\"}}"}) {
            assertNotEquals(body, ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, body));
            assertNotSame("仍给限流类的提示，不给额度提示：" + body,
                    ModelErrorAdvisor.QUOTA_ADVICE, ModelErrorAdvisor.advice(429, body));
        }
    }

    // ===== 脱敏、建议与文案 =====

    /** 分类先脱敏：带不带密钥分类一样，异常消息与摘录里都没有密钥 */
    @Test public void keyInsideTheBodyIsMaskedAndDoesNotChangeTheClassification() {
        String clean = "{\"error\":{\"code\":\"1310\",\"message\":\"[1310][您已达到每周/每月使用上限]\"}}";
        String withKey = "{\"error\":{\"code\":\"1310\",\"message\":\"[1310][您已达到每周/每月使用上限]\",\"api_key\":\""
                + FAKE_KEY + "\"}}";
        assertTrue("用例本身有效：响应体里确实带着这把密钥", withKey.contains(FAKE_KEY));
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, withKey));
        assertEquals("带不带密钥分类一致", ModelFailureClass.classify(429, clean), ModelFailureClass.classify(429, withKey));
        assertFalse(LlmException.of(429, withKey).getMessage().contains(FAKE_KEY));
        assertFalse(ModelErrorAdvisor.excerpt(withKey).contains(FAKE_KEY));
        assertEquals(ModelFailureClass.Kind.QUOTA, LlmException.of(429, withKey).failureClass());
    }

    @Test public void adviceForThe1310BodyIsTheQuotaAdvice() {
        assertSame(ModelErrorAdvisor.QUOTA_ADVICE, ModelErrorAdvisor.advice(429, ZHIPU_1310));
        assertTrue(LlmException.of(429, ZHIPU_1310).getMessage().startsWith("请求被限流（429）：额度或余额不足"));
    }

    /** 额度提示与异常消息里不能出现会让恢复逻辑误判的关键词（上下文超限 / 图片被拒 / 工具 / 思考） */
    @Test public void quotaTextsCarryNoRecoveryKeywords() {
        for (String text : new String[]{ModelErrorAdvisor.QUOTA_ADVICE, LlmException.of(429, ZHIPU_1310).getMessage()}) {
            String lower = text.toLowerCase(java.util.Locale.ROOT);
            for (String banned : new String[]{"context", "window", "too long", "length", "token", "超",
                    "image", "vision", "图片", "tool", "function", "reasoning", "thinking", "不支持"}) {
                assertFalse("文案里不应出现「" + banned + "」: " + text, lower.contains(banned));
            }
        }
    }

    /** 额度错误码只对 429 生效 */
    @Test public void code1310OnlyCountsFor429() {
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(500, ZHIPU_1310));
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(401, ZHIPU_1310));
    }
}
