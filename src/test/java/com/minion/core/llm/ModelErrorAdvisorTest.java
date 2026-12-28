package com.minion.core.llm;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 模型错误可读分类（2.4.44 M5）：HTTP 出错和网络、超时两类异常的消息里带一句给人看的建议，
 *  响应体先脱敏再截断；type / retryable / httpCode / body 这些恢复逻辑看的字段一个不变。 */
public class ModelErrorAdvisorTest {
    private static final String AUTH_TIP = "请确认该 API Key 属于当前 URL 对应的提供方";
    private static final String GENERIC_429 = "请求被限流（429），可能是并发限制或额度原因，请查看提供方返回";
    private static final String CHECKLIST = "排障建议";
    private static final String LEAKED_KEY = "sk-proj-abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOP";

    private MockWebServer server;

    @Before public void start() throws Exception { server = new MockWebServer(); server.start(); }
    @After public void stop() throws Exception { server.shutdown(); }

    private static LlmException of(int code, String body) { return LlmException.of(code, body); }

    private static LlmException assertKind(LlmException e, LlmException.Type type, boolean retryable) {
        assertEquals("type: " + e.getMessage(), type, e.type);
        assertEquals("retryable: " + e.getMessage(), retryable, e.retryable);
        return e;
    }

    // ===== 401 / 403 =====

    @Test public void unauthorized_keepsTheKeyHintAndAsksToMatchTheProvider() {
        LlmException e = assertKind(of(401, ""), LlmException.Type.AUTH, false);
        assertTrue(e.getMessage(), e.getMessage().startsWith("认证失败(401)，请检查 API Key（界面：设置里的模型配置；命令行：config.properties 的 model.key）"));
        assertTrue(e.getMessage(), e.getMessage().contains(AUTH_TIP));
        assertFalse("没有响应体就不带「服务端返回」", e.getMessage().contains("服务端返回"));
    }

    @Test public void forbidden_getsTheSameAdviceAndTheServerText() {
        LlmException e = assertKind(of(403, "{\"error\":{\"message\":\"no permission to this model\"}}"), LlmException.Type.AUTH, false);
        assertTrue(e.getMessage(), e.getMessage().contains("认证失败(403)") && e.getMessage().contains(AUTH_TIP));
        assertTrue(e.getMessage(), e.getMessage().contains("服务端返回：") && e.getMessage().contains("no permission to this model"));
    }

    // ===== 404 / 405 =====

    @Test public void notFound_asksToCheckTheUrlAndTheModelName() {
        LlmException e = assertKind(of(404, "{\"error\":{\"message\":\"Not Found\"}}"), LlmException.Type.OTHER, false);
        assertTrue(e.getMessage(), e.getMessage().startsWith("接口地址或模型名不对(404)：请核对模型设置里的接口地址与模型名"));
        assertTrue(e.getMessage(), e.getMessage().contains("/chat/completions 结尾"));
        assertTrue(e.getMessage(), e.getMessage().contains("基础地址"));
        assertTrue(e.getMessage(), e.getMessage().contains("ep-…"));
        assertTrue(e.getMessage(), e.getMessage().contains("config.properties 的 model.url / model.name"));
        assertTrue("服务端原文保留: " + e.getMessage(), e.getMessage().contains("Not Found"));
    }

    @Test public void methodNotAllowed_getsTheSameAdviceWithoutInventingServerText() {
        LlmException e = assertKind(of(405, null), LlmException.Type.OTHER, false);
        assertTrue(e.getMessage(), e.getMessage().startsWith("接口地址或模型名不对(405)："));
        assertTrue(e.getMessage(), e.getMessage().contains("/chat/completions 结尾") && e.getMessage().contains("ep-…"));
        assertFalse(e.getMessage(), e.getMessage().contains("服务端返回"));
    }

    // ===== 400 / 413：按响应体关键词 =====

    private static void assertContextAdvice(LlmException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("精简历史消息") && e.getMessage().contains("开新会话")
                && e.getMessage().contains("降低输出上限"));
    }

    @Test public void aContextOverflow_suggestsASmallerHistory() {
        LlmException e = assertKind(of(400, "This model's maximum context length is 128000 tokens. However, you sent 150000 tokens"), LlmException.Type.BAD_REQUEST, false);
        assertContextAdvice(e);
        assertTrue(e.getMessage(), e.getMessage().startsWith("请求被拒绝(400)："));
        assertTrue(e.getMessage(), e.getMessage().contains("服务端返回：") && e.getMessage().contains("128000 tokens"));
    }

    @Test public void everyContextKeywordLeadsToTheSameAdvice() {
        for (String body : new String[]{"context_length exceeded", "the model's window is 32k", "input is too long",
                "maximum context exceeded", "input length exceeds limit", "请求 token 数量超限", "too many tokens in the request"})
            assertContextAdvice(assertKind(of(400, body), LlmException.Type.BAD_REQUEST, false));
    }

    @Test public void aTooLargePayload_getsTheContextAdvice() {
        assertContextAdvice(assertKind(of(413, "Request Entity Too Large: the request exceeds the context window"), LlmException.Type.BAD_REQUEST, false));
    }

    @Test public void aToolProblem_suggestsCheckingTheProvidersToolSupport() {
        LlmException e = assertKind(of(400, "tool_calls[0].function.arguments: invalid JSON"), LlmException.Type.BAD_REQUEST, false);
        assertTrue(e.getMessage(), e.getMessage().contains("工具调用格式") && e.getMessage().contains("工具参数太长")
                && e.getMessage().contains("提供方的工具能力"));
        assertFalse("工具类问题不给上下文建议", e.getMessage().contains("精简历史消息"));
        assertTrue(e.getMessage(), e.getMessage().contains("服务端返回：") && e.getMessage().contains("invalid JSON"));
    }

    @Test public void anUnknownFunction_getsTheToolAdvice() {
        LlmException e = assertKind(of(400, "unknown function: read_file"), LlmException.Type.BAD_REQUEST, false);
        assertTrue(e.getMessage(), e.getMessage().contains("工具调用格式"));
    }

    @Test public void anImageProblem_suggestsRemovingTheImageOrChangingTheModel() {
        LlmException e = assertKind(of(400, "image_url is not supported by this model"), LlmException.Type.BAD_REQUEST, false);
        assertTrue(e.getMessage(), e.getMessage().contains("图片") && e.getMessage().contains("多模态模型"));
        assertFalse(e.getMessage(), e.getMessage().contains("工具调用格式"));
    }

    @Test public void aVisionProblem_getsTheImageAdvice() {
        LlmException e = assertKind(of(400, "vision is not enabled for this deployment"), LlmException.Type.BAD_REQUEST, false);
        assertTrue(e.getMessage(), e.getMessage().contains("图片") && e.getMessage().contains("多模态模型"));
    }

    @Test public void aThinkingParameterProblem_suggestsTurningThinkingOff() {
        LlmException e = assertKind(of(400, "reasoning_effort is not supported for this model"), LlmException.Type.BAD_REQUEST, false);
        assertTrue(e.getMessage(), e.getMessage().contains("思考参数") && e.getMessage().contains("关掉深度思考"));
        for (String body : new String[]{"unknown parameter: thinking", "thinking.type must be one of enabled, disabled"})
            assertTrue(of(400, body).getMessage(), of(400, body).getMessage().contains("关掉深度思考"));
    }

    /** 关键词一个都不沾：只保留服务端原文，格式和以前一模一样 */
    @Test public void anUnclassifiedRejection_keepsTheServerTextInTheOldFormat() {
        String body = "{\"error\":{\"message\":\"Invalid 'messages[3].role'\", \"type\":\"invalid_request_error\"}}";
        assertEquals("请求被拒绝(400)：\n" + body, of(400, body).getMessage());
        assertEquals("请求被拒绝(400)：\nbad", of(400, "bad").getMessage());
        assertEquals("请求被拒绝(413)", of(413, "").getMessage());
    }

    /** 分类有先后：同时提到工具和图片、或者同时提到思考与长度时，按上下文 → 工具 → 图片 → 思考 */
    @Test public void theCategoriesAreTriedInAFixedOrder() {
        LlmException toolAndImage = of(400, "function image_url: malformed");
        assertTrue(toolAndImage.getMessage(), toolAndImage.getMessage().contains("工具调用格式") && !toolAndImage.getMessage().contains("多模态模型"));
        LlmException imageAndThinking = of(400, "image with reasoning disabled");
        assertTrue(imageAndThinking.getMessage(), imageAndThinking.getMessage().contains("多模态模型") && !imageAndThinking.getMessage().contains("关掉深度思考"));
        LlmException lengthAndTool = of(400, "tool arguments length exceeded");
        assertTrue(lengthAndTool.getMessage(), lengthAndTool.getMessage().contains("精简历史消息") && !lengthAndTool.getMessage().contains("工具调用格式"));
    }

    // ===== 429 =====

    @Test public void aQuotaProblem_saysToCheckTheBalanceAtTheProvider() {
        LlmException e = assertKind(of(429, "{\"error\":{\"type\":\"insufficient_user_quota\",\"code\":\"insufficient_quota\"}}"), LlmException.Type.RATE_LIMIT, true);
        assertTrue(e.getMessage(), e.getMessage().contains("额度或余额不足") && e.getMessage().contains("控制台"));
        assertTrue(e.getMessage(), e.getMessage().contains("服务端返回：") && e.getMessage().contains("insufficient_quota"));
        assertFalse(e.getMessage(), e.getMessage().contains("降低子 Agent 并行数"));
    }

    @Test public void everyQuotaKeywordLeadsToTheQuotaAdvice() {
        for (String body : new String[]{"quota exceeded", "insufficient balance", "您的账户余额不足，请充值后重试"})
            assertTrue(body + " → " + of(429, body).getMessage(), of(429, body).getMessage().contains("额度或余额不足"));
    }

    @Test public void aRateOrConcurrencyLimit_saysToLowerParallelismAndRetryLater() {
        LlmException e = assertKind(of(429, "Rate limit reached for requests, concurrency limit exceeded"), LlmException.Type.RATE_LIMIT, true);
        assertTrue(e.getMessage(), e.getMessage().contains("限流") && e.getMessage().contains("并发上限")
                && e.getMessage().contains("降低子 Agent 并行数") && e.getMessage().contains("稍后重试"));
        assertFalse(e.getMessage(), e.getMessage().contains("控制台"));
        for (String body : new String[]{"too many parallel requests", "rpm limit reached", "tpm exceeded"})
            assertTrue(body + " → " + of(429, body).getMessage(), of(429, body).getMessage().contains("降低子 Agent 并行数"));
    }

    @Test public void anUnrecognised429_givesTheGenericSentence() {
        assertEquals(GENERIC_429, of(429, null).getMessage());
        LlmException e = assertKind(of(429, "busy"), LlmException.Type.RATE_LIMIT, true);
        assertTrue(e.getMessage(), e.getMessage().startsWith(GENERIC_429) && e.getMessage().contains("busy"));
    }

    // ===== 其它状态码：格式不变 =====

    @Test public void serverErrorsKeepTheirFormat() {
        LlmException e = assertKind(of(500, "internal"), LlmException.Type.OTHER, true);
        assertEquals("API 错误(500): internal", e.getMessage());
        assertEquals("API 错误(502)", of(502, "").getMessage().substring(0, "API 错误(502)".length()));
        assertKind(of(408, "request timeout"), LlmException.Type.OTHER, false);
    }

    // ===== 脱敏 =====

    @Test public void aLongTokenEchoedByTheServerIsMasked() {
        LlmException e = of(401, "Incorrect API key provided: " + LEAKED_KEY + ". You can find your API key at https://platform.example.com/api-keys.");
        assertFalse(e.getMessage(), e.getMessage().contains(LEAKED_KEY));
        assertFalse(e.getMessage(), e.getMessage().contains("sk-proj-abcdef"));
        assertTrue(e.getMessage(), e.getMessage().contains("Incorrect API key provided: ***. You can find your API key"));
        assertTrue("原来那句认证提示还在: " + e.getMessage(), e.getMessage().contains(AUTH_TIP));
    }

    @Test public void shortSkPrefixesAreNotMistakenForKeys() {
        assertEquals("请求被拒绝(400)：\nmodel sk-1 is unknown", of(400, "model sk-1 is unknown").getMessage());
        assertEquals("请求被拒绝(400)：\ntask-bar and sk are fine", of(400, "task-bar and sk are fine").getMessage());
    }

    @Test public void bearerTokensAreMasked() {
        LlmException e = of(400, "upstream rejected Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk");
        assertFalse(e.getMessage(), e.getMessage().contains("eyJhbGciOiJIUzI1NiJ9"));
        assertTrue(e.getMessage(), e.getMessage().contains("Authorization: Bearer ***"));
    }

    @Test public void apiKeyFieldsAreMasked() {
        String body = "{\"api_key\": \"my-key-0123456789\", \"apiKey\":\"another-key-987654321\", \"x-api-key\": \"third-key-555\","
                + " \"authorization\": \"Bearer fourth-token-777\", \"access_token\": \"fifth-token-888\"}";
        String message = of(500, body).getMessage();
        for (String secret : new String[]{"my-key-0123456789", "another-key-987654321", "third-key-555", "fourth-token-777", "fifth-token-888"})
            assertFalse(secret + " 不能留在消息里: " + message, message.contains(secret));
        assertEquals("值的引号留着，JSON 读起来还是一份 JSON",
                "{\"api_key\": \"***\", \"apiKey\":\"***\", \"x-api-key\": \"***\","
                        + " \"authorization\": \"Bearer ***\", \"access_token\": \"***\"}", message.substring("API 错误(500): ".length()));
    }

    @Test public void cookieHeadersAreMaskedAsAWhole() {
        String headers = "HTTP/1.1 502 Bad Gateway\nSet-Cookie: session=abc123DEF456; Path=/; HttpOnly\nCookie: sid=zzz999yyy; theme=dark\nX-Trace: t-1";
        LlmException e = of(502, headers);
        assertFalse(e.getMessage(), e.getMessage().contains("abc123DEF456") || e.getMessage().contains("zzz999yyy"));
        assertTrue(e.getMessage(), e.getMessage().contains("Set-Cookie: ***") && e.getMessage().contains("Cookie: ***"));
        assertTrue("同一份里的别的头不受影响: " + e.getMessage(), e.getMessage().contains("X-Trace: t-1"));

        String json = "{\"error\":\"gateway\",\"headers\":{\"Set-Cookie\":\"a=1; Path=/\",\"Cookie\":\"b=2\"},\"code\":\"upstream\"}";
        String message = of(502, json).getMessage();
        assertFalse(message, message.contains("a=1") || message.contains("b=2"));
        assertTrue("JSON 里带引号的值只掩到引号为止: " + message,
                message.contains("\"Set-Cookie\":\"***\"") && message.contains("\"Cookie\":\"***\"") && message.contains("\"code\":\"upstream\""));
    }

    /** 令牌从第 495 个字符开始、一直写到 500 之后：先截断再脱敏的话会漏出前半个令牌 */
    @Test public void maskingHappensBeforeTruncation() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 480; i++) body.append('x');
        body.append(" api_key=").append(LEAKED_KEY);
        String message = of(400, body.toString()).getMessage();
        assertTrue(message, message.contains("api_key=***"));
        assertFalse(message, message.contains(LEAKED_KEY.substring(0, 16)));
    }

    @Test public void longBodiesAreStillCutAtTheOldLimit() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 2000; i++) body.append('y');
        String message = of(400, body.toString()).getMessage();
        int shown = message.length() - "请求被拒绝(400)：\n".length();
        assertEquals(500, shown);
        assertEquals(500, of(500, body.toString()).getMessage().length() - "API 错误(500): ".length());
    }

    /** 脱敏只发生在消息里；恢复逻辑和指示器读的 body 字段保持原样 */
    @Test public void theBodyFieldKeepsTheRawServerText() {
        String body = "Incorrect API key provided: " + LEAKED_KEY;
        LlmException e = of(401, body);
        assertEquals(body, e.body);
        assertEquals(401, e.httpCode);
    }

    // ===== 恢复逻辑看的字段不变 =====

    @Test public void typeAndRetryableAreTheSameWhateverTheAdvice() {
        String[] bodies = {null, "", "bad request", "context length exceeded", "tool_choice is not supported", "image_url invalid",
                "thinking unknown", "insufficient_quota", "rate limit exceeded", "余额不足", "internal error"};
        Object[][] table = {
                {400, LlmException.Type.BAD_REQUEST, false}, {413, LlmException.Type.BAD_REQUEST, false},
                {401, LlmException.Type.AUTH, false}, {403, LlmException.Type.AUTH, false},
                {404, LlmException.Type.OTHER, false}, {405, LlmException.Type.OTHER, false},
                {429, LlmException.Type.RATE_LIMIT, true},
                {500, LlmException.Type.OTHER, true}, {502, LlmException.Type.OTHER, true}, {529, LlmException.Type.OTHER, true},
                {408, LlmException.Type.OTHER, false}, {422, LlmException.Type.OTHER, false}};
        for (Object[] row : table)
            for (String body : bodies) {
                LlmException e = LlmException.of((Integer) row[0], body);
                assertEquals("code " + row[0] + " body " + body, row[1], e.type);
                assertEquals("code " + row[0] + " body " + body, row[2], e.retryable);
                assertEquals(row[0], e.httpCode);
                assertEquals(body, e.body);
            }
    }

    @Test public void retryAfterAndCodeTravelWithTheException() {
        LlmException e = LlmException.of(429, "rate limited", 3000);
        assertEquals(3000, e.retryAfterMs);
        assertEquals(429, e.httpCode);
        assertEquals(LlmException.Type.RATE_LIMIT, e.type);
        assertTrue(e.getMessage(), e.getMessage().contains("降低子 Agent 并行数"));
        assertEquals(0, LlmException.of(429, "rate limited").retryAfterMs);
    }

    // ===== 网络与超时 =====

    /** 顺序：URL → 内网 → 代理 → 证书 → 超时 */
    private static void assertChecklist(String message) {
        assertTrue(message, message.contains(CHECKLIST));
        String[] order = {"URL 地址有没有拼对", "内网通不通", "要不要代理、代理有没有拦", "证书有没有被内网网关替换拦截", "超时是不是太短"};
        int previous = message.indexOf(CHECKLIST);
        for (String item : order) {
            int at = message.indexOf(item);
            assertTrue(item + " 不在排障建议里: " + message, at > previous);
            previous = at;
        }
        assertFalse("不能断言请求没有被执行（超时的请求服务端可能已经收到）: " + message,
                message.contains("未执行") || message.contains("没有执行") || message.contains("未发出") || message.contains("没有发出"));
    }

    @Test public void aNetworkFailureCarriesTheOrderedChecklist() {
        LlmException e = assertKind(DeepSeekClient.networkFailure(new java.net.ConnectException("Failed to connect to /127.0.0.1:8080")), LlmException.Type.NETWORK, true);
        assertTrue(e.getMessage(), e.getMessage().startsWith("网络错误: Failed to connect to /127.0.0.1:8080"));
        assertChecklist(e.getMessage());
        assertChecklist(assertKind(DeepSeekClient.networkFailure(new java.io.EOFException("unexpected end of stream")), LlmException.Type.NETWORK, true).getMessage());
    }

    @Test public void aDnsFailureKeepsItsOwnHintAndGainsTheChecklist() {
        java.io.IOException wrapped = new java.io.IOException("DNS lookup failed",
                new java.net.UnknownHostException("minion-nonexistent-host.invalid"));
        LlmException e = assertKind(DeepSeekClient.networkFailure(wrapped), LlmException.Type.NETWORK, false);
        assertTrue(e.getMessage(), e.getMessage().contains("域名无法解析，请检查设置中的 API 地址"));
        assertChecklist(e.getMessage());
    }

    @Test public void aReadTimeoutCarriesTheChecklist() throws Exception {
        for (int i = 0; i < 3; i++) server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "sk-test", "m", true, "max", "deepseek");
        java.lang.reflect.Field http = DeepSeekClient.class.getDeclaredField("http");
        http.setAccessible(true);
        http.set(client, new OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build());
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, quiet());
            fail("应当超时");
        } catch (LlmException e) {
            assertKind(e, LlmException.Type.TIMEOUT, true);
            assertTrue(e.getMessage(), e.getMessage().startsWith("请求超时: "));
            assertChecklist(e.getMessage());
        } finally { client.close(); }
    }

    @Test public void aFirstTokenTimeoutCarriesTheChecklist() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "sk-test", "m", true, "max", "deepseek");
        client.firstTokenTimeoutMs = 300;
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, quiet());
            fail("应当在阈值内判定超时");
        } catch (LlmException e) {
            assertKind(e, LlmException.Type.TIMEOUT, true);
            assertTrue(e.getMessage(), e.getMessage().startsWith("请求超时：300 毫秒内未收到模型输出"));
            assertChecklist(e.getMessage());
        } finally { client.close(); }
    }

    /** 取消是用户自己的动作，不是故障：不给排障建议 */
    @Test public void aCancelledRequestIsNotDressedUpAsAFailure() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        final DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "sk-test", "m", true, "max", "deepseek");
        final LlmException[] thrown = new LlmException[1];
        Thread t = new Thread(() -> {
            try {
                client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, quiet());
            } catch (LlmException e) { thrown[0] = e; }
        });
        t.start();
        // 按条件等：服务器收到了请求，客户端这边这次调用就已经登记在册，取消才一定找得到它
        assertNotNull("请求没有到达服务器", server.takeRequest(10, TimeUnit.SECONDS));
        client.cancel();
        t.join(10000);
        assertFalse("取消后流请求应当结束", t.isAlive());
        client.close();
        assertNotNull(thrown[0]);
        assertEquals(LlmException.Type.NETWORK, thrown[0].type);
        assertFalse(thrown[0].getMessage(), thrown[0].getMessage().contains(CHECKLIST));
    }

    // ===== 接到了真实请求上 =====

    @Test public void theAdviceReachesTheExceptionThrownByARealRequest() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(401).setBody("{\"error\":{\"message\":\"Invalid API key\",\"type\":\"authentication_error\"}}"));
        DeepSeekClient client = new DeepSeekClient(server.url("/v1/chat/completions").toString(), "sk-test", "m", true, "max", "deepseek");
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, quiet());
            fail("应当报认证失败");
        } catch (LlmException e) {
            assertKind(e, LlmException.Type.AUTH, false);
            assertTrue(e.getMessage(), e.getMessage().contains(AUTH_TIP) && e.getMessage().contains("Invalid API key"));
        }
        server.enqueue(new MockResponse().setResponseCode(404).setBody("Not Found"));
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, quiet());
            fail("应当报地址或模型名不对");
        } catch (LlmException e) {
            assertKind(e, LlmException.Type.OTHER, false);
            assertTrue(e.getMessage(), e.getMessage().contains("接口地址或模型名不对(404)") && e.getMessage().contains("ep-…"));
        } finally { client.close(); }
    }

    // ===== 纯函数 =====

    /** 每类只有一句主建议；给不出建议时是空串（5xx、408 不套用 400 的分类） */
    @Test public void adviceIsOneSentencePerCategoryAndEmptyWhenThereIsNothingToSay() {
        assertEquals("", ModelErrorAdvisor.advice(400, "Invalid 'messages[3].role'"));
        assertEquals("", ModelErrorAdvisor.advice(413, ""));
        assertEquals("服务端错误不给 400 那几类建议", "", ModelErrorAdvisor.advice(500, "context length exceeded"));
        assertEquals("", ModelErrorAdvisor.advice(408, null));
        for (String body : new String[]{"context_length exceeded", "window", "too long", "maximum context", "length", "token 超限"})
            assertEquals(body, ModelErrorAdvisor.CONTEXT_ADVICE, ModelErrorAdvisor.advice(400, body));
        assertEquals(ModelErrorAdvisor.CONTEXT_ADVICE, ModelErrorAdvisor.advice(413, "payload too large"));
        assertEquals(ModelErrorAdvisor.TOOL_ADVICE, ModelErrorAdvisor.advice(413, "tool_calls invalid"));
        assertEquals(ModelErrorAdvisor.IMAGE_ADVICE, ModelErrorAdvisor.advice(400, "IMAGE_URL INVALID"));
        assertEquals(ModelErrorAdvisor.THINKING_ADVICE, ModelErrorAdvisor.advice(400, "Thinking"));
        assertEquals(ModelErrorAdvisor.AUTH_ADVICE, ModelErrorAdvisor.advice(403, null));
        assertEquals(ModelErrorAdvisor.QUOTA_ADVICE, ModelErrorAdvisor.advice(429, "Insufficient_Balance"));
        assertEquals(ModelErrorAdvisor.RATE_ADVICE, ModelErrorAdvisor.advice(429, "PARALLEL"));
        assertEquals(ModelErrorAdvisor.GENERIC_RATE_LIMIT_ADVICE, ModelErrorAdvisor.advice(429, ""));
    }

    /** 恢复逻辑按「响应体 + 异常消息」找这些词：建议文字里一个都不能有（逐类把所有建议取出来核对） */
    @Test public void theAdviceTextNeverContainsTheWordsTheRecoveryLogicMatchesOn() {
        String[] banned = {"image", "vision", "图片输入", "图片格式", "图片解析", "unsupported", "not support", "不支持",
                "invalid", "not allowed", "only text", "context length", "context_length", "context window",
                "maximum context", "max context", "too many tokens", "token limit", "上下文", "response_format",
                "tool_choice", "tool choice", "stream", "unknown", "unrecognized", "unrecognised", "overloaded_error",
                "1210", "不支持图片", "不支持图像", "image_url", "image input"};
        java.util.LinkedHashSet<String> advices = new java.util.LinkedHashSet<String>();
        String[] bodies = {null, "", "context length exceeded", "window", "too long", "token 超限", "tool_calls invalid",
                "function unknown", "image_url invalid", "vision", "reasoning", "thinking", "insufficient_quota",
                "rate limit", "rpm", "parallel"};
        for (int code : new int[]{400, 413, 429, 401, 403, 404, 405})
            for (String body : bodies) advices.add(ModelErrorAdvisor.advice(code, body));
        advices.add(ModelErrorAdvisor.notFoundAdvice());
        advices.add(ModelErrorAdvisor.CHECKLIST);
        assertTrue(advices.size() >= 9);
        for (String advice : advices)
            for (String word : banned)
                assertFalse("建议「" + advice + "」里有恢复逻辑会认的词「" + word + "」", advice.toLowerCase(java.util.Locale.ROOT).contains(word));
    }

    @Test public void maskCoversEveryKindOfSecretAndLeavesOrdinaryTextAlone() {
        assertEquals("plain text, max_tokens=8192, token_count=3", ModelErrorAdvisor.mask("plain text, max_tokens=8192, token_count=3"));
        assertEquals("api_key=***", ModelErrorAdvisor.mask("api_key=abcdefgh"));
        assertEquals("{\"apiKey\":\"***\"}", ModelErrorAdvisor.mask("{\"apiKey\":\"abcdefgh\"}"));
        assertEquals("\"x-api-key\": \"***\"", ModelErrorAdvisor.mask("\"x-api-key\": \"abcdefgh\""));
        assertEquals("Bearer ***", ModelErrorAdvisor.mask("Bearer abcdefgh"));
        assertEquals("https://user:***@gw.example.com/v1", ModelErrorAdvisor.mask("https://user:abcdefgh@gw.example.com/v1"));
        assertEquals("", ModelErrorAdvisor.mask(null));
        assertEquals("", ModelErrorAdvisor.excerpt(null));
        assertEquals("short", ModelErrorAdvisor.excerpt("short"));
    }

    /** 超长的空白、超长的令牌形状：脱敏不能陷进回溯（不断言耗时，卡住就是失败） */
    @Test public void maskingStaysLinearOnPathologicalInput() {
        StringBuilder spaces = new StringBuilder("token:");
        for (int i = 0; i < 60000; i++) spaces.append(' ');
        String input = spaces.toString() + "x";
        assertEquals(spaces.append("***").toString(), ModelErrorAdvisor.mask(input));
        StringBuilder noSeparator = new StringBuilder("secret");
        for (int i = 0; i < 60000; i++) noSeparator.append(' ');
        assertEquals("后面没有分隔符：原样交回", "secret", ModelErrorAdvisor.mask(noSeparator.toString()).trim());
        StringBuilder jwtLike = new StringBuilder("abc eyJ");
        for (int i = 0; i < 60000; i++) jwtLike.append('Q');
        assertEquals("看着像令牌、后面却没有分段：不掩", jwtLike.toString(), ModelErrorAdvisor.mask(jwtLike.toString()));
        String segmented = jwtLike + "." + jwtLike.substring(4) + "." + jwtLike.substring(4);
        assertFalse(ModelErrorAdvisor.mask(segmented).contains("eyJ"));
    }

    @Test public void excerptMasksFirstAndCutsAt500Characters() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 600; i++) body.append('x');
        body.append(" api_key=").append(LEAKED_KEY);
        String excerpt = ModelErrorAdvisor.excerpt(body.toString());
        assertEquals(500, excerpt.length());
        assertTrue(excerpt, excerpt.endsWith("xxxxx"));
        assertFalse(excerpt, excerpt.contains("sk-"));
    }

    @Test public void withoutSecretRebuildsTheExceptionWithEveryOtherFieldIntact() {
        LlmException e = LlmException.of(401, "key abcdefghijklmnop is rejected", 0);
        LlmException masked = ModelErrorAdvisor.withoutSecret(e, "abcdefghijklmnop");
        assertNotSame(e, masked);
        assertTrue(masked.getMessage(), masked.getMessage().contains("key *** is rejected"));
        assertEquals(e.type, masked.type);
        assertEquals(e.retryable, masked.retryable);
        assertEquals(e.httpCode, masked.httpCode);
        assertEquals(e.body, masked.body);
        assertEquals(e.retryAfterMs, masked.retryAfterMs);
        assertEquals("body 字段仍是原文", "key abcdefghijklmnop is rejected", masked.body);
        assertSame("消息里没有这个值：原样交回", e, ModelErrorAdvisor.withoutSecret(e, "zzzzzzzzzzzzzzzz"));
        assertSame(e, ModelErrorAdvisor.withoutSecret(e, null));
        assertSame("太短的值可能是普通单词，不做整串替换", e, ModelErrorAdvisor.withoutSecret(e, "key"));
        LlmRecovery.Failure failure = LlmRecovery.format();
        assertSame("带类别的 Failure 不拆开重建", failure, ModelErrorAdvisor.withoutSecret(failure, failure.getMessage()));
    }

    /** 服务端把这次的 API Key 原样回显，写法又不像任何一种已知的令牌格式：客户端知道自己用的 Key，照样掩掉 */
    @Test public void theClientsOwnKeyNeverAppearsEvenWhenTheServerEchoesItInAnUnfamiliarShape() throws Exception {
        String key = "ark.custom~0123456789.zyxwvuts";
        String[] bodies = {"{\"error\":{\"code\":\"AuthenticationError\",\"message\":\"provided key " + key + " is wrong\"}}",
                "no route for " + key};
        int[] codes = {401, 404};
        for (int i = 0; i < bodies.length; i++) {
            server.enqueue(new MockResponse().setResponseCode(codes[i]).setBody(bodies[i]));
            DeepSeekClient client = new DeepSeekClient(server.url("/v1/chat/completions").toString(), key, "m", true, "max", "openai-compatible");
            try {
                client.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, quiet());
                fail("应当报错");
            } catch (LlmException e) {
                assertEquals(codes[i], e.httpCode);
                assertFalse("消息里不能有这次的 API Key: " + e.getMessage(), e.getMessage().contains(key));
                assertTrue(e.getMessage(), e.getMessage().contains(key.replace(key, "***")));
                assertEquals("body 字段不脱敏", bodies[i], e.body);
            } finally { client.close(); }
        }
    }

    private static StreamHandler quiet() {
        return new StreamHandler() {
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        };
    }
}
