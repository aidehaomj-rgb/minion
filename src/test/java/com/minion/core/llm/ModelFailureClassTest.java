package com.minion.core.llm;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：失败分类 {@link ModelFailureClass} 与 {@link LlmException#failureClass}。
 *
 * <p>证明：① 429 按额度 / 限流 / 其他分类，关键词口径与接线前 {@link ModelErrorAdvisor} 的限流建议逐字一致；
 * ② 响应体先脱敏再分类（关键词只出现在被掩掉的凭据里不算数）；③ 建议与分类共用同一个函数；
 * ④ 既有构造器与工厂的 type / retryable / httpCode / body / retryAfterMs 一个不变。
 */
public class ModelFailureClassTest {

    private static final String QUOTA_BODY =
            "{\"error\":{\"type\":\"insufficient_user_quota\",\"code\":\"insufficient_quota\"}}";
    private static final String RATE_BODY = "Rate limit reached for requests, concurrency limit exceeded";

    // ===== 429 分类 =====

    @Test public void quotaBodiesClassifyAsQuota() {
        for (String body : new String[]{
                QUOTA_BODY, "quota exceeded", "insufficient balance", "您的账户余额不足，请充值后重试", "Insufficient_Balance"}) {
            assertEquals(body, ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, body));
        }
    }

    @Test public void rateBodiesClassifyAsRate() {
        for (String body : new String[]{
                RATE_BODY, "rate limit exceeded", "RPM limit", "tpm limit", "parallel requests limit"}) {
            assertEquals(body, ModelFailureClass.Kind.RATE, ModelFailureClass.classify(429, body));
        }
    }

    /** 额度先于限流：两个词都出现时按额度算（与接线前的建议口径一致） */
    @Test public void quotaWinsWhenBothKeywordsAppear() {
        assertEquals(ModelFailureClass.Kind.QUOTA,
                ModelFailureClass.classify(429, "rate limit reached: insufficient quota for this account"));
    }

    @Test public void unknownOrMissingBodyIsOther() {
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(429, "busy"));
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(429, null));
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(429, ""));
        // 口径与接线前逐字一致：限流类只认那五个英文关键词，纯中文的「并发超限」接线前后都落到通用限流提示
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(429, "并发超限"));
        assertSame("纯中文的限流响应体仍给通用提示（不回归）", ModelErrorAdvisor.GENERIC_RATE_LIMIT_ADVICE,
                ModelErrorAdvisor.advice(429, "并发超限"));
    }

    /** 额度类关键词只对 429 生效：别的状态码里出现不算额度不足 */
    @Test public void quotaKeywordsOnlyCountFor429() {
        for (int code : new int[]{400, 401, 402, 403, 500, 503}) {
            assertEquals("HTTP " + code, ModelFailureClass.Kind.OTHER,
                    ModelFailureClass.classify(code, "insufficient balance, quota exceeded"));
        }
    }

    // ===== 过载与其他 =====

    @Test public void overloadIs529OrOverloadedError() {
        assertEquals(ModelFailureClass.Kind.OVERLOAD, ModelFailureClass.classify(529, ""));
        assertEquals(ModelFailureClass.Kind.OVERLOAD, ModelFailureClass.classify(529, null));
        assertEquals(ModelFailureClass.Kind.OVERLOAD,
                ModelFailureClass.classify(500, "{\"error\":{\"type\":\"overloaded_error\"}}"));
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(500, "internal error"));
        assertEquals(ModelFailureClass.Kind.OTHER, ModelFailureClass.classify(0, "网络错误"));
    }

    // ===== 先脱敏再分类 =====

    /**
     * 关键词只落在被掩掉的凭据里时不作数：原文里有 quota，但那是 api_key 的值，分类按限流。
     * （反过来先分类再脱敏就会把额度不足误判成普通限流、或者把凭据带进诊断。）
     */
    @Test public void classificationRunsOnTheMaskedBody() {
        String body = "rate limit exceeded; api_key=sk-quota-abcdefgh";
        assertTrue("用例本身有效：原文里确实有 quota 这个词", body.contains("quota"));
        assertEquals(ModelFailureClass.Kind.RATE, ModelFailureClass.classify(429, body));
        assertEquals("脱敏后的文本里已经没有 quota", ModelFailureClass.Kind.RATE,
                ModelFailureClass.classify(429, ModelErrorAdvisor.mask(body)));

        String json = "{\"error\":{\"message\":\"rate limit reached\",\"token\":\"insufficient-balance-token\"}}";
        assertTrue(json.contains("insufficient"));
        assertEquals(ModelFailureClass.Kind.RATE, ModelFailureClass.classify(429, json));

        String cookie = "insufficient quota; Cookie: session=rate-limit-cookie-value";
        assertEquals(ModelFailureClass.Kind.QUOTA, ModelFailureClass.classify(429, cookie));
    }

    // ===== 建议与分类共用一个函数 =====

    @Test public void advisorAndExceptionShareOneClassification() {
        String[] bodies = {QUOTA_BODY, RATE_BODY, "busy", null, "", "rate limit; api_key=sk-quota-abcdefgh",
                "余额不足", "RPM limit", "insufficient balance"};
        for (String body : bodies) {
            ModelFailureClass.Kind kind = ModelFailureClass.classify(429, body);
            LlmException e = LlmException.of(429, body);
            assertEquals("异常上的分类与统一分类一致: " + body, kind, e.failureClass());
            assertEquals("异常上的分类与统一分类一致（访问器）: " + body, kind, e.failureClass);
            String expected = kind == ModelFailureClass.Kind.QUOTA ? ModelErrorAdvisor.QUOTA_ADVICE
                    : kind == ModelFailureClass.Kind.RATE ? ModelErrorAdvisor.RATE_ADVICE
                    : ModelErrorAdvisor.GENERIC_RATE_LIMIT_ADVICE;
            assertSame("建议取自同一个判定: " + body, expected, ModelErrorAdvisor.advice(429, body));
            assertTrue("完整消息带同一句建议: " + body, e.getMessage().contains(expected));
        }
    }

    /** 接线前的三句建议逐字不变 */
    @Test public void advisorAdviceTextIsUnchanged() {
        assertEquals("额度或余额不足，请到提供方控制台查额度", ModelErrorAdvisor.QUOTA_ADVICE);
        assertEquals("触发了限流或并发上限，请降低子 Agent 并行数并稍后重试", ModelErrorAdvisor.RATE_ADVICE);
        assertEquals("请求被限流（429），可能是并发限制或额度原因，请查看提供方返回",
                ModelErrorAdvisor.GENERIC_RATE_LIMIT_ADVICE);
        assertEquals("请求被限流（429），可能是并发限制或额度原因，请查看提供方返回",
                LlmException.of(429, null).getMessage());
        assertTrue(LlmException.of(429, QUOTA_BODY).getMessage().startsWith("请求被限流（429）：额度或余额不足"));
        assertTrue(LlmException.of(429, RATE_BODY).getMessage().startsWith("请求被限流（429）：触发了限流或并发上限"));
    }

    // ===== 既有构造器与工厂不回归 =====

    @Test public void existingConstructorsKeepEveryField() {
        LlmException plain = new LlmException(LlmException.Type.OTHER, "boom", false);
        assertEquals(LlmException.Type.OTHER, plain.type);
        assertFalse(plain.retryable);
        assertEquals(0, plain.httpCode);
        assertNull(plain.body);
        assertEquals(0L, plain.retryAfterMs);
        assertEquals("非 HTTP 错误不属于任何一类", ModelFailureClass.Kind.OTHER, plain.failureClass());

        LlmException withCode = new LlmException(LlmException.Type.RATE_LIMIT, "m", true, 429, RATE_BODY);
        assertEquals(429, withCode.httpCode);
        assertEquals(RATE_BODY, withCode.body);
        assertEquals(0L, withCode.retryAfterMs);
        assertEquals(ModelFailureClass.Kind.RATE, withCode.failureClass());

        LlmException full = new LlmException(LlmException.Type.RATE_LIMIT, "m", true, 429, QUOTA_BODY, 3000L);
        assertEquals(3000L, full.retryAfterMs);
        assertEquals(QUOTA_BODY, full.body);
        assertEquals(ModelFailureClass.Kind.QUOTA, full.failureClass());
    }

    @Test public void factoriesKeepTypeAndRetryability() {
        assertEquals(LlmException.Type.AUTH, LlmException.of(401, "").type);
        assertEquals(LlmException.Type.AUTH, LlmException.of(403, "").type);
        assertEquals(LlmException.Type.OTHER, LlmException.of(404, "").type);
        assertEquals(LlmException.Type.OTHER, LlmException.of(405, "").type);
        assertEquals(LlmException.Type.BAD_REQUEST, LlmException.of(400, "").type);
        assertEquals(LlmException.Type.BAD_REQUEST, LlmException.of(413, "").type);
        LlmException rate = LlmException.of(429, QUOTA_BODY);
        assertEquals(LlmException.Type.RATE_LIMIT, rate.type);
        assertTrue("429 的 retryable 标志不变（恢复逻辑按它决定单次重试）", rate.retryable);
        assertEquals(ModelFailureClass.Kind.QUOTA, rate.failureClass());
        LlmException server = LlmException.of(500, "internal error");
        assertEquals(LlmException.Type.OTHER, server.type);
        assertTrue(server.retryable);
        assertEquals(ModelFailureClass.Kind.OTHER, server.failureClass());
        assertFalse(LlmException.of(400, "").retryable);
        LlmException withRetryAfter = LlmException.of(429, QUOTA_BODY, 3000L);
        assertEquals(3000L, withRetryAfter.retryAfterMs);
        assertEquals(ModelFailureClass.Kind.QUOTA, withRetryAfter.failureClass());
    }

    /** 脱敏换掉消息里的密钥时，分类不变 */
    @Test public void withoutSecretKeepsTheFailureClass() {
        // 服务端把密钥原样回显在报错里（不带 sk- 前缀、不在密钥字段名后面，脱敏规则认不出）
        String secret = "minion-secret-value-1234567890";
        LlmException original = LlmException.of(429, "insufficient quota for credential " + secret);
        assertTrue("用例本身有效：消息里确实带着这把密钥", original.getMessage().contains(secret));
        LlmException masked = ModelErrorAdvisor.withoutSecret(original, secret);
        assertNotSame(original, masked);
        assertFalse(masked.getMessage().contains(secret));
        assertEquals(ModelFailureClass.Kind.QUOTA, masked.failureClass());
        assertEquals(original.httpCode, masked.httpCode);
        assertEquals(original.body, masked.body);
        assertEquals(original.type, masked.type);
        assertEquals(original.retryable, masked.retryable);
        assertEquals(original.retryAfterMs, masked.retryAfterMs);
    }
}
