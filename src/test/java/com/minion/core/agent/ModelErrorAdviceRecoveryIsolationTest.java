package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.LlmRecovery;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
import com.minion.core.llm.ToolCall;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 模型错误的建议文字（core.llm.ModelErrorAdvisor）只是展示。恢复逻辑是按「响应体 + 异常消息」找关键字判断的
 *  （上下文超限、图片被拒、tool_choice 不支持、过载），建议里要是出现那些词，本来不该恢复的 400 就会被
 *  当成超限去强制压缩、被当成图片被拒去降级。这里守住：消息里多了建议，恢复判定和以前一模一样。 */
public class ModelErrorAdviceRecoveryIsolationTest {
    private MockWebServer server;

    @Before public void start() throws Exception { server = new MockWebServer(); server.start(); }
    @After public void stop() throws Exception { server.shutdown(); }

    private static LlmException of(int code, String body) { return LlmException.of(code, body); }

    /** 这几个判定只读异常本身，不碰宿主 */
    private static final StreamRecoveryPolicy POLICY = new StreamRecoveryPolicy(null);

    private static final String[] CONTEXT_BODIES = {
            "This model's maximum context length is 32768 tokens", "the request exceeds the context window",
            "max context exceeded", "too many tokens in the request", "请求体超过 token limit", "上下文长度超限",
            "输入长度超过模型上下文限制"};

    private static final String[] OTHER_BODIES = {
            "tool_calls[0].function.arguments: invalid JSON", "unknown function: read_file",
            "image_url is not supported by this model", "vision is not enabled for this deployment",
            "reasoning_effort is not supported for this model", "unknown parameter: thinking",
            "unexpected end of JSON", "bad request", "input is too long", "请求 token 数量超限", ""};

    @Test public void anUnrelated400IsNotReadAsContextOverflow() {
        for (String body : OTHER_BODIES) {
            LlmException e = of(400, body);
            assertFalse("400「" + body + "」和上下文无关，不能因为建议文字被当成超限: " + e.getMessage(),
                    POLICY.isContextOverflow(e));
        }
    }

    @Test public void aRealContextOverflowIsStillRecognised() {
        for (int code : new int[]{400, 413})
            for (String body : CONTEXT_BODIES)
                assertTrue(code + "「" + body + "」是上下文超限，改了文案恢复逻辑也要认得: " + of(code, body).getMessage(),
                        POLICY.isContextOverflow(of(code, body)));
    }

    @Test public void imageRejectionIsUnchanged() {
        for (String body : new String[]{"图片输入格式错误", "{\"code\":1210,\"message\":\"invalid image\"}",
                "image format not allowed", "image input is too large"})
            assertTrue(body, POLICY.isImageRejection(of(400, body)));
        for (String body : new String[]{"image_url is not supported", "vision is not enabled", "bad request"}) {
            LlmException e = of(400, body);
            assertFalse("400「" + body + "」不是明确的图片拒绝: " + e.getMessage(), POLICY.isImageRejection(e));
        }
        assertFalse(POLICY.isImageRejection(of(413, "图片输入格式错误")));
    }

    @Test public void overloadDetectionIsUnchanged() {
        assertTrue(StreamRecoveryPolicy.isOverload(of(529, "")));
        assertTrue(StreamRecoveryPolicy.isOverload(of(500, "{\"error\":\"overloaded_error\"}")));
        assertTrue(ModelRequestAdmission.isRateLimit(of(503, "overloaded_error")));
        assertFalse(StreamRecoveryPolicy.isOverload(of(500, "internal")));
        assertFalse(StreamRecoveryPolicy.isOverload(of(400, "thinking unknown")));
        assertFalse(ModelRequestAdmission.isRateLimit(of(500, "busy")));
    }

    /** 把消息清空再分类，结果必须和带着建议的消息一样：说明分类只看响应体和状态码 */
    @Test public void recoveryCategoriesDoNotDependOnTheAdviceText() {
        String[] bodies = {null, "", "bad request", "context length exceeded", "input is too long", "token 超限",
                "tool_choice is not supported", "tool_calls invalid", "image_url invalid", "image input", "图片输入格式错误",
                "reasoning unknown", "response_format unsupported", "stream unrecognized", "overloaded_error",
                "insufficient_quota", "rate limit exceeded"};
        for (int code : new int[]{400, 401, 404, 413, 422, 429, 500, 502})
            for (String body : bodies) {
                LlmException advised = LlmException.of(code, body);
                LlmException bare = new LlmException(advised.type, "", advised.retryable, advised.httpCode, advised.body, advised.retryAfterMs);
                assertEquals(code + " " + body, LlmRecovery.classify(bare), LlmRecovery.classify(advised));
                assertEquals(code + " " + body, LlmRecovery.action(bare), LlmRecovery.action(advised));
                assertEquals(code + " " + body, TurnSemantics.transientFailure(bare), TurnSemantics.transientFailure(advised));
            }
    }

    /** 动作恢复轮：服务端明确说不支持 tool_choice 才回退成普通请求（两条都发到服务器） */
    @Test public void aToolChoiceRejectionStillTriggersTheActionFallback() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(400).setBody(
                "{\"error\":{\"message\":\"tool_choice 'required' is not supported by this model\",\"type\":\"invalid_request_error\"}}"));
        server.enqueue(ok());
        DeepSeekClient client = client();
        try { client.streamChatForAction(user(), oneTool(), quiet()); } finally { client.close(); }
        assertEquals("明确不支持 tool_choice：回退后重发一次", 2, server.getRequestCount());
    }

    /** 只是工具参数有问题、没说「不支持 tool_choice」：不回退，只发一条 */
    @Test public void toolProblemsThatAreNotAboutToolChoiceDoNotTriggerTheActionFallback() throws Exception {
        for (String message : new String[]{"tool_choice: unexpected field", "invalid tool arguments", "function arguments: malformed"}) {
            server.enqueue(new MockResponse().setResponseCode(400).setBody(
                    "{\"error\":{\"message\":\"" + message + "\",\"type\":\"invalid_request_error\"}}"));
            int before = server.getRequestCount();
            DeepSeekClient client = client();
            try {
                client.streamChatForAction(user(), oneTool(), quiet());
                fail("应当报 400");
            } catch (LlmException e) {
                assertEquals(400, e.httpCode);
            } finally { client.close(); }
            assertEquals(message + "：不回退，只发一条", before + 1, server.getRequestCount());
        }
    }

    private DeepSeekClient client() {
        return new DeepSeekClient(server.url("/v1/chat/completions").toString(), "sk-test", "m", true, "max", "deepseek");
    }

    private static MockResponse ok() {
        return new MockResponse().setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n");
    }

    private static List<Message> user() { return Collections.singletonList(Message.user("hi")); }

    private static StreamHandler quiet() {
        return new StreamHandler() {
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        };
    }

    private static List<JsonObject> oneTool() {
        JsonObject fn = new JsonObject();
        fn.addProperty("name", "Read");
        fn.addProperty("description", "read a file");
        fn.add("parameters", new JsonObject());
        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        tool.add("function", fn);
        List<JsonObject> out = new ArrayList<JsonObject>();
        out.add(tool);
        return out;
    }
}
