package com.minion.core.llm;

import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 路线图 T16：DeepSeekClient.quickComplete——非流式、不带工具、关闭思考、小 max_tokens、按次硬超时。 */
public class DeepSeekQuickCompleteTest {
    private MockWebServer server;
    private DeepSeekClient client;
    @Before public void setup() throws Exception {
        server = new MockWebServer(); server.start();
        client = new DeepSeekClient(server.url("/").toString(), "not-a-real-key", "synthetic-model", true, "high", "deepseek");
    }
    @After public void cleanup() throws Exception { client.close(); server.shutdown(); }

    private static MockResponse answer(String content) {
        return new MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":"
                + "\"" + content + "\"}}]}");
    }

    @Test public void sendsOneSmallNonStreamingRequestWithoutToolsOrThinking() throws Exception {
        server.enqueue(answer("{\\\"ambiguous\\\":false}"));
        String text = client.quickComplete(Collections.singletonList(Message.user("用户请求：\n帮我优化一下登录流程")),
                "你是意图检查器", 128, 3000);
        assertEquals("{\"ambiguous\":false}", text);
        RecordedRequest request = server.takeRequest();
        com.google.gson.JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
        assertFalse(body.get("stream").getAsBoolean());
        assertEquals(128, body.get("max_tokens").getAsInt());
        assertFalse(body.has("stream_options"));
        assertFalse(body.has("tools"));
        if (body.has("thinking"))   // 客户端用显式的 disabled 表达“关闭思考”
            assertEquals("disabled", body.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals(1, server.getRequestCount());
    }

    @Test public void givesUpAtTheDeadlineEvenWhenTheServerIsSlow() throws Exception {
        server.enqueue(answer("late").setBodyDelay(3, TimeUnit.SECONDS));
        long start = System.nanoTime();
        try {
            client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 300);
            fail("应在截止时间放弃");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.TIMEOUT, e.type);
        }
        assertTrue("必须在截止时间附近返回", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2500);
    }

    @Test public void httpErrorsAndGarbageBecomeLlmExceptions() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"error\":\"slow down\"}"));
        try { client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000); fail(); }
        catch (LlmException e) { assertEquals(429, e.httpCode); }
        server.enqueue(new MockResponse().setBody("{not json"));
        try { client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000); fail(); }
        catch (LlmException e) { assertEquals(LlmException.Type.OTHER, e.type); assertTrue(e.getMessage().contains("协议不合法")); }
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{\"choices\":[]}"));
        try { client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000); fail(); }
        catch (LlmException e) { assertEquals(LlmException.Type.OTHER, e.type); }
    }

    @Test public void aTruncatedAnswerIsReportedInsteadOfReturningHalfAJson() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"role\":\"assistant\","
                + "\"content\":\"{\\\"ambiguous\\\":tr\"}}]}"));
        try { client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000); fail("截断的输出不能当结论"); }
        catch (LlmException e) { assertEquals(LlmException.Type.OTHER, e.type); assertTrue(e.getMessage().contains("finish_reason=length")); }
    }
}
