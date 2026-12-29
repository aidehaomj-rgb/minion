package com.minion.core.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 组合 A P0-2：会话级推理力度覆盖真的进了请求体（真实 {@link DeepSeekClient} 打本机 MockWebServer），
 * 以及 {@link RoleRoutedLlmClient} 只把它转给主客户端。
 *
 * <p>覆盖只在本来就发力度字段的请求上生效：没开深度思考、按 OpenAI 标准发送的通用提供方不发这个字段
 * （此时覆盖只记录在会话里，{@code /effort} 的文案会说明）。
 */
public class ReasoningEffortOverrideRequestTest {

    private MockWebServer server;

    @Before public void start() throws Exception { server = new MockWebServer(); server.start(); }
    @After public void stop() throws Exception { server.shutdown(); }

    private DeepSeekClient client(String provider, String model, boolean thinking, String effort) {
        return new DeepSeekClient(server.url("/").toString(), "sk-test", model, thinking, effort, provider);
    }

    private static void enqueueDone() {
        // 占位：每个用例自己 enqueue
    }

    private JsonObject send(DeepSeekClient client) throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                        + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n"));
        client.streamChat(Collections.singletonList(Message.user("hi")), null, new StreamHandler() {
            @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
        });
        RecordedRequest request = server.takeRequest(10, TimeUnit.SECONDS);
        assertNotNull("请求真的发出去了", request);
        return JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
    }

    private static String effortOf(JsonObject body) {
        return body.has("reasoning_effort") ? body.get("reasoning_effort").getAsString() : null;
    }

    @Test public void deepseekRequestCarriesTheOverrideAndInheritRestoresTheConfiguredTier() throws Exception {
        DeepSeekClient client = client("deepseek", "deepseek-v4-flash", true, "max");
        try {
            assertEquals("没设覆盖时照模型配置发", "max", effortOf(send(client)));
            client.setReasoningEffortOverride("low");
            assertEquals("low", effortOf(send(client)));
            client.setReasoningEffortOverride("xhigh");
            assertEquals("xhigh", effortOf(send(client)));
            client.setReasoningEffortOverride("inherit");
            assertEquals("inherit 回到模型配置", "max", effortOf(send(client)));
            client.setReasoningEffortOverride("low");
            assertEquals("low", effortOf(send(client)));
            client.setReasoningEffortOverride(null);
            assertEquals("null 回到模型配置", "max", effortOf(send(client)));
            client.setReasoningEffortOverride("  ");
            assertEquals("空串回到模型配置", "max", effortOf(send(client)));
        } finally {
            client.close();
        }
    }

    @Test public void overrideIsNormalizedAndUnknownValuesFallBackToTheConfiguredTier() throws Exception {
        DeepSeekClient client = client("deepseek", "deepseek-v4-flash", true, "max");
        try {
            client.setReasoningEffortOverride(" HIGH ");
            assertEquals("high", effortOf(send(client)));
            client.setReasoningEffortOverride("turbo");
            assertEquals("认不出的值不进请求体", "max", effortOf(send(client)));
            client.setReasoningEffortOverride("low high");
            assertEquals("max", effortOf(send(client)));
        } finally {
            client.close();
        }
    }

    @Test public void qwenRequestCarriesTheOverride() throws Exception {
        DeepSeekClient client = client("qwen", "qwen3-max", true, "xhigh");
        try {
            JsonObject plain = send(client);
            assertTrue(plain.get("enable_thinking").getAsBoolean());
            assertEquals("xhigh", effortOf(plain));
            client.setReasoningEffortOverride("medium");
            JsonObject overridden = send(client);
            assertTrue(overridden.get("enable_thinking").getAsBoolean());
            assertEquals("medium", effortOf(overridden));
            assertTrue(overridden.getAsJsonObject("chat_template_kwargs").get("enable_thinking").getAsBoolean());
        } finally {
            client.close();
        }
    }

    /** 没开深度思考：请求里本来就没有力度字段，覆盖也不让它出现 */
    @Test public void thinkingOffNeverSendsTheField() throws Exception {
        DeepSeekClient client = client("deepseek", "deepseek-v4-flash", false, "max");
        try {
            client.setReasoningEffortOverride("low");
            JsonObject body = send(client);
            assertNull("未开思考不带力度字段", effortOf(body));
            assertFalse(body.has("thinking"));
        } finally {
            client.close();
        }
    }

    /** 通用提供方按 OpenAI 标准发送：只发 thinking.type=enabled，不带力度字段，覆盖也不让它出现 */
    @Test public void openAiCompatibleNeverSendsTheField() throws Exception {
        DeepSeekClient client = client("openai-compatible", "deepseek-v4-flash", true, "max");
        try {
            client.setReasoningEffortOverride("low");
            JsonObject body = send(client);
            assertNull("通用提供方不带力度字段", effortOf(body));
            assertEquals("enabled", body.getAsJsonObject("thinking").get("type").getAsString());
        } finally {
            client.close();
        }
    }

    @Test public void sendsReasoningEffortTellsWhetherTheFieldWillBeSent() {
        assertTrue(DeepSeekClient.sendsReasoningEffort("deepseek", "deepseek-v4-flash", true));
        assertFalse(DeepSeekClient.sendsReasoningEffort("deepseek", "deepseek-v4-flash", false));
        assertTrue(DeepSeekClient.sendsReasoningEffort("qwen", "qwen3-max", true));
        assertFalse(DeepSeekClient.sendsReasoningEffort("qwen", "qwen3-max", false));
        assertFalse(DeepSeekClient.sendsReasoningEffort("openai-compatible", "deepseek-v4-flash", true));
        assertFalse(DeepSeekClient.sendsReasoningEffort("openai-compatible", "qwen3-max", true));
        assertTrue("没写供应商、模型名是 Qwen：按 Qwen 协议", DeepSeekClient.sendsReasoningEffort(null, "qwen3-max", true));
        assertTrue("供应商误选 deepseek、模型名是 Qwen：按 Qwen 协议", DeepSeekClient.sendsReasoningEffort("deepseek", "qwen3-max", true));
        assertTrue(DeepSeekClient.sendsReasoningEffort(null, "some-model", true));
        assertFalse(DeepSeekClient.sendsReasoningEffort(null, "some-model", false));
    }

    // ===== 角色路由：只转给主客户端 =====

    private static final class RecordingClient extends FakeLlmClient {
        final List<String> overrides = new ArrayList<String>();
        @Override public void setReasoningEffortOverride(String effort) { overrides.add(effort); }
    }

    @Test public void roleRouterForwardsTheOverrideToThePrimaryOnly() {
        RecordingClient primary = new RecordingClient();
        RecordingClient title = new RecordingClient();
        Map<String, RoleRoutedLlmClient.RoleFactory> routes = new LinkedHashMap<String, RoleRoutedLlmClient.RoleFactory>();
        routes.put(RoleRoutedLlmClient.TITLE, new RoleRoutedLlmClient.RoleFactory() {
            @Override public LlmClient create() { return title; }
        });
        RoleRoutedLlmClient routed = new RoleRoutedLlmClient(primary, routes);
        routed.setReasoningEffortOverride("low");
        assertEquals(Arrays.asList("low"), primary.overrides);
        assertTrue("标题等旁路角色有自己的模型配置，不吃主会话的覆盖", title.overrides.isEmpty());
        routed.forRole(RoleRoutedLlmClient.TITLE).setReasoningEffortOverride("high");
        assertEquals("角色视图不接覆盖", 1, primary.overrides.size());
        assertTrue(title.overrides.isEmpty());
    }

    /** 生产里会话客户端可能被 RoleRoutedLlmClient 包一层：覆盖照样进主请求体 */
    @Test public void overrideReachesTheRequestThroughTheRoleRouter() throws Exception {
        DeepSeekClient real = client("deepseek", "deepseek-v4-flash", true, "max");
        RoleRoutedLlmClient routed = new RoleRoutedLlmClient(real,
                new LinkedHashMap<String, RoleRoutedLlmClient.RoleFactory>());
        try {
            routed.setReasoningEffortOverride("low");
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n"));
            routed.streamChat(Collections.singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
            });
            RecordedRequest request = server.takeRequest(10, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals("low", effortOf(JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject()));
        } finally {
            routed.close();
        }
    }
}
