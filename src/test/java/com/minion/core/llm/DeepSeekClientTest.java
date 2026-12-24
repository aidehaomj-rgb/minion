package com.minion.core.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DeepSeekClientTest {

    @Test
    public void eofWithoutTermination_isIncomplete() throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"));
        final String[] reason = new String[1];
        newClient().streamChat(Collections.singletonList(Message.user("hi")), null, new StreamHandler() {
            @Override public void onFinish(String r, Usage usage, List<ToolCall> calls) {
                reason[0] = r;
                assertTrue(usage.estimated);
            }
        });
        assertEquals("incomplete", reason[0]);
    }

    @Test
    public void doneWithoutFinishReason_isAccepted() throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"));
        final String[] reason = new String[1];
        newClient().streamChat(Collections.singletonList(Message.user("hi")), null, new StreamHandler() {
            @Override public void onFinish(String r, Usage usage, List<ToolCall> calls) { reason[0] = r; }
        });
        assertEquals("stop", reason[0]);
    }

    @Test
    public void incompleteSummary_isRejected() throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"partial summary\"}}]}\n\n"));
        try {
            newClient().completeChat(Collections.singletonList(Message.user("hi")), "summarize");
            fail("Partial summary must not replace history");
        } catch (LlmException expected) {
            assertTrue(expected.getMessage().contains("保留原始上下文"));
        }
    }

    private MockWebServer server;

    @Before
    public void setup() { server = new MockWebServer(); }

    @After
    public void teardown() throws Exception { server.shutdown(); }

    private DeepSeekClient newClient() {
        return newClient("deepseek", true, "max");
    }

    private DeepSeekClient newClient(String provider, boolean thinking, String reasoningEffort) {
        return new DeepSeekClient(server.url("/").toString(),
                "sk-test", "deepseek-v4-flash", thinking, reasoningEffort, provider);
    }

    @Test
    public void streamChat_parsesDeltasAndFinish() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"思考片段\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"，世界\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"completion_tokens_details\":{\"reasoning_tokens\":20}}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final StringBuilder thinking = new StringBuilder();
        final StringBuilder content = new StringBuilder();
        final CountDownLatch done = new CountDownLatch(1);
        final List<Object> out = new ArrayList<Object>();

        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")),
                null, new StreamHandler() {
                    @Override
                    public void onThinking(String delta) { thinking.append(delta); }
                    @Override
                    public void onContent(String delta) { content.append(delta); }
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        out.add(finishReason);
                        out.add(usage);
                        done.countDown();
                    }
                });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("思考片段", thinking.toString());
        assertEquals("你好，世界", content.toString());
        assertEquals("stop", out.get(0));
        Usage usage = (Usage) out.get(1);
        assertEquals(100, usage.inputTokens);
        assertEquals(50, usage.outputTokens);
        assertEquals(20, usage.reasoningTokens);

        RecordedRequest req = server.takeRequest();
        String body = req.getBody().readUtf8();
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertEquals("deepseek-v4-flash", json.get("model").getAsString());
        assertTrue(json.get("stream").getAsBoolean());
        assertEquals(8192, json.get("max_tokens").getAsInt());
        assertEquals("max", json.get("reasoning_effort").getAsString());
        assertEquals("enabled", json.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(json.has("stream_options")); // deepseek 零回归：不发送 stream_options
    }

    @Test
    public void request_usesConfiguredMaxOutputTokens() throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "qwen", true, "xhigh", "qwen", 16384);
        client.streamChat(Collections.singletonList(Message.user("hi")), null, new StreamHandler() {
            @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
        });
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        assertEquals(16384, body.get("max_tokens").getAsInt());
        client.close();
    }

    @Test
    public void sfmAgent_usesDocumentedPayloadAndParsesTextArray() throws Exception {
        String sse = "data: {\"content\":[{\"text\":[{\"value\":\"你是\",\"type\":\"text\"}]}],\"end\":false}\n\n"
                + "data: {\"content\":[{\"text\":[{\"value\":\"Qwen\",\"type\":\"text\"}]}],\"end\":true}\n\n";
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(sse));
        DeepSeekClient client = new DeepSeekClient(server.url("/agent/api/run").toString(),
                "app-key", "", false, "medium", "sfm-agent", 8192,
                "7b9a3896-c0f6-4148-b2ab-15a82e6fbb75");
        final StringBuilder content = new StringBuilder();
        client.streamChat(Collections.singletonList(Message.user("你是什么模型")), null,
                new StreamHandler() {
                    @Override public void onContent(String delta) { content.append(delta); }
                    @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
                });
        assertEquals("你是Qwen", content.toString());
        RecordedRequest request = server.takeRequest();
        assertEquals("Bearer app-key", request.getHeader("Authorization"));
        JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
        assertTrue(body.get("stream").getAsBoolean());
        assertTrue(body.get("delta").getAsBoolean());
        assertEquals("7b9a3896-c0f6-4148-b2ab-15a82e6fbb75", body.get("sessionId").getAsString());
        JsonObject message = body.getAsJsonObject("message");
        assertEquals("你是什么模型", message.get("text").getAsString());
        assertTrue(message.get("metadata").isJsonObject());
        assertEquals("", message.getAsJsonArray("attachments").get(0).getAsJsonObject()
                .get("url").getAsString());
        client.close();
    }

    @Test
    public void recoveryRequest_temporarilyDisablesQwenThinking() throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "qwen", true, "xhigh", "qwen", 8192);
        client.streamChatWithoutThinking(Collections.singletonList(Message.user("继续并执行")),
                null, new StreamHandler() {
                    @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
                });
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        assertFalse(body.get("enable_thinking").getAsBoolean());
        assertFalse(body.getAsJsonObject("chat_template_kwargs").get("enable_thinking").getAsBoolean());
        assertFalse("没带 tools 的请求不发 parallel_tool_calls（审计 P1 #9）", body.has("parallel_tool_calls"));
        client.close();
    }

    @Test
    public void recoveryRequest_detectsQwenFromModelNameWhenProviderIsLegacyDeepseek() throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "Qwen3.8-27B", true, "medium", "deepseek", 2048);
        client.streamChatWithoutThinking(Collections.singletonList(Message.user("立即执行")),
                null, new StreamHandler() {
                    @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
                });
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        assertFalse(body.get("enable_thinking").getAsBoolean());
        assertFalse(body.getAsJsonObject("chat_template_kwargs").get("enable_thinking").getAsBoolean());
        assertFalse(body.has("thinking"));
        assertTrue(body.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
        assertFalse("没带 tools 的请求不发 parallel_tool_calls", body.has("parallel_tool_calls"));
        client.close();
    }

    @Test
    public void qwen_auto_allowsParallelToolCallsWhenOutputBudgetIsSufficient() throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "qwen", true, "xhigh", "qwen", 8192);
        client.streamChat(Collections.singletonList(Message.user("列出文件")), oneTool(), new StreamHandler() {
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        });
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        assertTrue(body.has("tools"));
        assertFalse("输出预算充足时不应强制单调用: " + body.get("parallel_tool_calls"),
                body.has("parallel_tool_calls"));
        client.close();
    }

    @Test
    public void qwen_auto_forcesSingleToolCallWhenOutputBudgetIsSmall() throws Exception {
        JsonObject body = qwenRequest("auto", 2048, false, false);
        assertFalse(body.get("parallel_tool_calls").getAsBoolean());
    }

    @Test
    public void qwen_false_keepsLegacySingleToolCall() throws Exception {
        JsonObject body = qwenRequest("false", 16384, false, false);
        assertFalse(body.get("parallel_tool_calls").getAsBoolean());
    }

    @Test
    public void qwen_true_onlyForcesSingleToolCallOnActionRecovery() throws Exception {
        assertFalse("true：普通请求不强制", qwenRequest("true", 2048, false, false).has("parallel_tool_calls"));
        assertFalse("true：关思考的恢复请求也不强制", qwenRequest("true", 2048, true, false).has("parallel_tool_calls"));
        JsonObject action = qwenRequest("true", 2048, true, true);
        assertFalse("true：动作恢复轮收回", action.get("parallel_tool_calls").getAsBoolean());
        assertEquals("required", action.get("tool_choice").getAsString());
    }

    @Test
    public void qwen_auto_recoveryTurnsStaySingleToolCall() throws Exception {
        assertFalse("auto：关思考的恢复请求只允许一个",
                qwenRecovery("auto", 16384, oneTool(), null).get("parallel_tool_calls").getAsBoolean());
        JsonObject action = qwenRequest("auto", 16384, true, true);
        assertFalse("auto：动作恢复轮只允许一个", action.get("parallel_tool_calls").getAsBoolean());
    }

    /** 审计 P1 #9：parallel_tool_calls 只管并行工具调用——没带 tools 的请求不发（个别网关会直接拒），带了照旧 */
    @Test
    public void qwenSendsParallelToolCallsOnlyWhenToolsArePresent() throws Exception {
        assertFalse("关思考的恢复请求没带 tools", qwenRecovery("auto", 16384, null, null).has("parallel_tool_calls"));
        assertFalse("普通请求没带 tools", qwenNormal("false", 2048, null, null).has("parallel_tool_calls"));
        assertFalse("关思考的恢复请求带了 tools：照旧只允许一个",
                qwenRecovery("false", 16384, oneTool(), null).get("parallel_tool_calls").getAsBoolean());
        assertFalse("普通请求带了 tools、额度不足：照旧只允许一个",
                qwenNormal("auto", 2048, oneTool(), null).get("parallel_tool_calls").getAsBoolean());
    }

    /** 审计 P1 #9：auto 按本请求实际生效的输出额度判——§1.4 长度升档改了 max_tokens，判断要跟着走 */
    @Test
    public void qwenAutoLooksAtTheEscalatedOutputBudget() throws Exception {
        assertFalse("配置额度不足", qwenNormal("auto", 2048, oneTool(), null).get("parallel_tool_calls").getAsBoolean());
        JsonObject escalated = qwenNormal("auto", 2048, oneTool(), 8192);
        assertEquals("max_tokens 用升档值", 8192, escalated.get("max_tokens").getAsInt());
        assertFalse("升档到充足额度后放开并行", escalated.has("parallel_tool_calls"));
        JsonObject squeezed = qwenNormal("auto", 8192, oneTool(), 1024);
        assertEquals(1024, squeezed.get("max_tokens").getAsInt());
        assertFalse("配置额度充足但被压到很小：收回并行", squeezed.get("parallel_tool_calls").getAsBoolean());
        assertFalse("恢复轮不管额度多少都只允许一个",
                qwenRecovery("auto", 16384, oneTool(), 16384).get("parallel_tool_calls").getAsBoolean());
    }

    @Test
    public void qwenParallelDefault_appliesToNewInstancesAndIgnoresTypos() throws Exception {
        DeepSeekClient.setQwenParallelToolCallsDefault("false");
        try {
            JsonObject body = qwenRequest(null, 16384, false, false);
            assertFalse(body.get("parallel_tool_calls").getAsBoolean());
            DeepSeekClient.setQwenParallelToolCallsDefault("yes-please");
            assertFalse("写错按 auto", qwenRequest(null, 16384, false, false).has("parallel_tool_calls"));
        } finally {
            DeepSeekClient.setQwenParallelToolCallsDefault("auto");
        }
    }

    @Test
    public void nonQwenProviders_neverSendParallelToolCalls() throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "deepseek-v4", true, "max", "deepseek", 8192);
        client.streamChat(Collections.singletonList(Message.user("hi")), oneTool(), new StreamHandler() {
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        });
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        assertFalse(body.has("parallel_tool_calls"));
        client.close();
    }

    /** 起一个 Qwen 请求并返回请求体；mode 为 null 表示沿用出厂值 */
    private JsonObject qwenRequest(String mode, int maxOutputTokens,
                                   boolean withoutThinking, boolean forAction) throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "qwen", true, "xhigh", "qwen", maxOutputTokens);
        if (mode != null) client.setQwenParallelToolCalls(mode);
        StreamHandler handler = new StreamHandler() {
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        };
        List<JsonObject> tools = forAction ? oneTool() : withoutThinking ? null : oneTool();
        if (forAction) client.streamChatForAction(Collections.singletonList(Message.user("执行")), tools, handler);
        else if (withoutThinking) client.streamChatWithoutThinking(Collections.singletonList(Message.user("继续")), tools, handler);
        else client.streamChat(Collections.singletonList(Message.user("列出文件")), tools, handler);
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        client.close();
        return body;
    }

    /** 普通请求（带思考）；override 非 null 时先做 §1.4 长度升档 */
    private JsonObject qwenNormal(String mode, int maxOutputTokens, List<JsonObject> tools, Integer override)
            throws Exception {
        return qwenCall(mode, maxOutputTokens, tools, override, false);
    }

    /** 关思考的恢复请求 */
    private JsonObject qwenRecovery(String mode, int maxOutputTokens, List<JsonObject> tools, Integer override)
            throws Exception {
        return qwenCall(mode, maxOutputTokens, tools, override, true);
    }

    private JsonObject qwenCall(String mode, int maxOutputTokens, List<JsonObject> tools, Integer override,
                                boolean withoutThinking) throws Exception {
        server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(),
                "sk-test", "qwen", true, "xhigh", "qwen", maxOutputTokens);
        if (mode != null) client.setQwenParallelToolCalls(mode);
        if (override != null) client.setMaxTokensOverride(override);
        StreamHandler handler = new StreamHandler() {
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        };
        if (withoutThinking) client.streamChatWithoutThinking(Collections.singletonList(Message.user("继续")), tools, handler);
        else client.streamChat(Collections.singletonList(Message.user("列出文件")), tools, handler);
        JsonObject body = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        client.close();
        return body;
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

    @Test
    public void streamChat_parsesToolCallDeltas() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"Read\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"path\\\":\\\"a\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\".txt\\\"}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final CountDownLatch done = new CountDownLatch(1);
        final List<Object> out = new ArrayList<Object>();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("读文件")),
                null, new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        out.add(finishReason);
                        out.add(toolCalls);
                        done.countDown();
                    }
                });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("tool_calls", out.get(0));
        List<ToolCall> tcs = (List<ToolCall>) out.get(1);
        assertEquals(1, tcs.size());
        assertEquals("call_1", tcs.get(0).id);
        assertEquals("Read", tcs.get(0).name);
        assertEquals("{\"path\":\"a.txt\"}", tcs.get(0).arguments);
    }

    @Test
    public void request_roundTripsReasoningContent() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        Message assistant = Message.assistant("已分析");
        assistant.reasoningContent = "历史思考";
        List<Message> messages = new ArrayList<Message>();
        messages.add(Message.user("继续"));
        messages.add(assistant);
        newClient().streamChat(messages, null, new StreamHandler() {
            @Override
            public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
        });
        RecordedRequest req = server.takeRequest();
        String body = req.getBody().readUtf8();
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertEquals("历史思考", json.getAsJsonArray("messages").get(1).getAsJsonObject()
                .get("reasoning_content").getAsString());
    }

    @Test
    public void httpError_mapsToLlmException() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429).setBody("rate limited"));
        DeepSeekClient client = newClient();
        try {
            client.streamChat(Collections.<Message>singletonList(Message.user("x")), null,
                    new StreamHandler() {
                        @Override
                        public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                    });
            fail("should throw");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.RATE_LIMIT, e.type);
            assertTrue(e.retryable);
        }
    }

    @Test
    public void completeChat_returnsContent() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"摘要结果\"}}]}\n\ndata: [DONE]\n\n", 1));
        String r = newClient().completeChat(Collections.<Message>singletonList(Message.user("压缩")), "你是一个压缩器");
        assertEquals("摘要结果", r);
    }

    @Test
    public void completeChat_triesWithoutThinkingThenFallsBackWhenGatewayReturnsNoText() throws Exception {
        server.enqueue(new MockResponse().setBody(
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"只返回思考\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n"));
        server.enqueue(new MockResponse().setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"摘要正文\"},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n"));
        String result = newClient("qwen", true, "xhigh").completeChat(
                Collections.singletonList(Message.user("待压缩历史")), "摘要指令");
        assertEquals("摘要正文", result);
        JsonObject first = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        JsonObject second = JsonParser.parseString(server.takeRequest().getBody().readUtf8()).getAsJsonObject();
        assertFalse(first.get("enable_thinking").getAsBoolean());
        assertTrue(second.get("enable_thinking").getAsBoolean());
    }

    @Test
    public void cancel_killsAllInFlightRequests() throws Exception {
        // 两个并发请求都延迟响应体，保持 in-flight；cancel() 必须同时取消两者（多子 agent 并行安全）
        // 注：body 延迟 2s，确保 cancel 后 server 侧线程在 teardown 5s 等待窗口内自然结束
        server.enqueue(new MockResponse().setBodyDelay(2, TimeUnit.SECONDS)
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\ndata: [DONE]\n\n", 1));
        server.enqueue(new MockResponse().setBodyDelay(2, TimeUnit.SECONDS)
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"y\"}}]}\n\ndata: [DONE]\n\n", 1));
        final DeepSeekClient client = newClient();
        final List<String> outcomes = Collections.synchronizedList(new ArrayList<String>());
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    client.streamChat(Collections.<Message>singletonList(Message.user("x")), null,
                            new StreamHandler() {
                                @Override
                                public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                            });
                    outcomes.add("ok");
                } catch (LlmException e) {
                    outcomes.add(e.type.name());
                }
            }
        };
        Thread t1 = new Thread(task);
        Thread t2 = new Thread(task);
        t1.start();
        t2.start();
        // 两个请求都已到达 server（= 都已进入 execute，call 已在 in-flight 集合中）
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));
        client.cancel(); // 必须同时取消两个在途请求
        t1.join(5000);
        t2.join(5000);
        assertFalse(t1.isAlive());
        assertFalse(t2.isAlive());
        assertEquals(2, outcomes.size());
        for (String o : outcomes) assertEquals("NETWORK", o);
    }

    /**
     * qwen 流式每 chunk 的 delta 同时携带 content 与 reasoning_content 字段（另一个为空字符串，
     * 非 null）。空字符串增量不得转发给 handler——否则 ChatView 每正文 chunk 追加一段，
     * 界面表现为"同一段问候语不停重复"（qwen3.8-max 线上实证）。
     */
    @Test
    public void streamChat_ignoresEmptyStringDeltas() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":\"We\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":\" need answer\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"Hello! How\",\"reasoning_content\":\"\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\" can I help you\",\"reasoning_content\":\"\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"\",\"reasoning_content\":\"\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final StringBuilder thinking = new StringBuilder();
        final StringBuilder content = new StringBuilder();
        final List<String> thinkingDeltas = new ArrayList<String>();
        final List<String> contentDeltas = new ArrayList<String>();
        final CountDownLatch done = new CountDownLatch(1);
        newClient("qwen", true, "max").streamChat(
                Collections.<Message>singletonList(Message.user("asdasd")), null,
                new StreamHandler() {
                    @Override public void onThinking(String delta) {
                        thinking.append(delta);
                        thinkingDeltas.add(delta);
                    }
                    @Override public void onContent(String delta) {
                        content.append(delta);
                        contentDeltas.add(delta);
                    }
                    @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        done.countDown();
                    }
                });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        // 累积不变（空串 append 无影响），但增量不得把空字符串转发给 UI
        assertEquals("We need answer", thinking.toString());
        assertEquals("Hello! How can I help you", content.toString());
        for (String d : thinkingDeltas) assertFalse("思考增量不得为空串: " + d, d.isEmpty());
        for (String d : contentDeltas) assertFalse("正文增量不得为空串: " + d, d.isEmpty());
    }

    /** S7：reasoning_tokens 为 null 时不得崩溃（getAsInt 抛 UOE → 整轮流中断） */
    @Test
    public void streamChat_reasoningTokensNull_doesNotCrash() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"completion_tokens_details\":{\"reasoning_tokens\":null}}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final CountDownLatch done = new CountDownLatch(1);
        final StringBuilder content = new StringBuilder();
        final Usage[] usage = new Usage[1];
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")),
                null, new StreamHandler() {
                    @Override
                    public void onContent(String delta) { content.append(delta); }
                    @Override
                    public void onFinish(String finishReason, Usage u, List<ToolCall> toolCalls) {
                        usage[0] = u;
                        done.countDown();
                    }
                });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("你好", content.toString());
        assertEquals(100, usage[0].inputTokens);
        assertEquals(50, usage[0].outputTokens);
        assertEquals(0, usage[0].reasoningTokens); // null 守卫：不解析为 0
    }

    @Test
    public void streamChat_emptyChoicesChunkStillParsesUsage() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"completion_tokens_details\":{\"reasoning_tokens\":20}}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody(sse, 1));

        final CountDownLatch done = new CountDownLatch(1);
        final List<Object> out = new ArrayList<Object>();
        final StringBuilder content = new StringBuilder();
        newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")),
                null, new StreamHandler() {
                    @Override
                    public void onContent(String delta) { content.append(delta); }
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        out.add(finishReason);
                        out.add(usage);
                        done.countDown();
                    }
                });

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("你好", content.toString());
        assertEquals("stop", out.get(0));
        Usage usage = (Usage) out.get(1);
        assertEquals(100, usage.inputTokens);
        assertEquals(50, usage.outputTokens);
        assertEquals(20, usage.reasoningTokens);
    }

    // ===== 多供应商：thinkingParams 纯函数 =====

    @Test
    public void thinkingParams_deepseekEnabled() {
        JsonObject p = DeepSeekClient.thinkingParams("deepseek", true, "max");
        assertNotNull(p);
        assertEquals("enabled", p.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", p.get("reasoning_effort").getAsString());
    }

    @Test
    public void thinkingParams_deepseekDisabled_returnsNull() {
        assertNull(DeepSeekClient.thinkingParams("deepseek", false, "max"));
    }

    @Test
    public void thinkingParams_qwenEnabled() {
        JsonObject p = DeepSeekClient.thinkingParams("qwen", true, "max");
        assertNotNull(p);
        assertTrue(p.get("enable_thinking").getAsBoolean());
        assertFalse(p.has("thinking"));
        assertEquals("max", p.get("reasoning_effort").getAsString());
    }

    @Test
    public void thinkingParams_qwenEnabled_xhigh() {
        JsonObject p = DeepSeekClient.thinkingParams("qwen", true, "xhigh");
        assertNotNull(p);
        assertTrue(p.get("enable_thinking").getAsBoolean());
        assertEquals("xhigh", p.get("reasoning_effort").getAsString());
    }

    @Test
    public void thinkingParams_qwenDisabled() {
        JsonObject p = DeepSeekClient.thinkingParams("qwen", false, "max");
        assertNotNull(p);
        assertFalse(p.get("enable_thinking").getAsBoolean());
    }

    @Test
    public void thinkingParams_unknownProvider_fallsBackToDeepseek() {
        JsonObject p = DeepSeekClient.thinkingParams("other", true, "max");
        assertNotNull(p);
        assertEquals("enabled", p.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", p.get("reasoning_effort").getAsString());
    }

    // ===== 多供应商：qwen 请求体 =====

    @Test
    public void request_qwenEnabled_sendsEnableThinkingAndStreamOptions() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("qwen", true, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertTrue(json.get("enable_thinking").getAsBoolean());
        assertTrue(json.getAsJsonObject("chat_template_kwargs").get("enable_thinking").getAsBoolean());
        assertFalse("普通请求（非恢复轮）在 auto 下不再强制单调用: " + json.get("parallel_tool_calls"),
                json.has("parallel_tool_calls"));
        assertFalse(json.has("thinking"));
        assertEquals("max", json.get("reasoning_effort").getAsString());
        assertTrue(json.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
    }

    @Test
    public void request_qwenDisabled_sendsEnableThinkingFalse() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("qwen", false, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertFalse(json.get("enable_thinking").getAsBoolean());
        assertFalse(json.getAsJsonObject("chat_template_kwargs").get("enable_thinking").getAsBoolean());
        assertFalse("普通请求（非恢复轮）在 auto 下不再强制单调用", json.has("parallel_tool_calls"));
        assertTrue(json.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
    }

    @Test
    public void request_unknownProvider_fallsBackToDeepseekBody() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("other", true, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertEquals("enabled", json.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", json.get("reasoning_effort").getAsString());
        assertFalse(json.has("enable_thinking"));
        assertFalse(json.has("stream_options"));
    }

    @Test
    public void request_deepseekDisabled_sendsNoThinkingParams() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setChunkedBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n", 1));
        newClient("deepseek", false, "max").streamChat(
                Collections.<Message>singletonList(Message.user("hi")), null,
                new StreamHandler() {
                    @Override
                    public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
                });
        RecordedRequest req = server.takeRequest();
        JsonObject json = JsonParser.parseString(req.getBody().readUtf8()).getAsJsonObject();
        assertFalse(json.has("thinking"));
        assertFalse(json.has("reasoning_effort"));
        assertFalse(json.has("enable_thinking"));
        assertFalse(json.has("stream_options"));
    }

    /** 无任何响应：首增量看门狗在阈值内 cancel 请求，归类 TIMEOUT（不得误判为 NETWORK） */
    @Test
    public void streamChat_noFirstDeltaWithinThreshold_throwsTimeout() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        DeepSeekClient c = newClient();
        c.firstTokenTimeoutMs = 300;
        try {
            c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onThinking(String delta) { }
                @Override public void onContent(String delta) { }
                @Override public void onFinish(String f, Usage u, List<ToolCall> t) { }
            });
            fail("应在阈值内判定超时");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.TIMEOUT, e.type);
            assertTrue(e.retryable);
            assertTrue(e.getMessage(), e.getMessage().contains("内未收到模型输出"));
        } finally {
            c.close();
        }
    }

    /** 阈值内正常吐字：看门狗不得干扰流式（子线程提前 cancel，后续 chunk 照常） */
    @Test
    public void streamChat_firstDeltaInTime_watchdogStaysQuiet() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"世界\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 1));
        DeepSeekClient c = newClient();
        c.firstTokenTimeoutMs = 2000;
        final StringBuilder out = new StringBuilder();
        try {
            c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onContent(String delta) { out.append(delta); }
                @Override public void onFinish(String f, Usage u, List<ToolCall> t) { }
            });
        } finally {
            c.close();
        }
        assertEquals("你好世界", out.toString());
    }

    /** 用户 cancel：仍是网络错误而非超时（保证调用方按 interrupted 分支走，不进长重试） */
    @Test
    public void streamChat_userCancel_isNetworkNotTimeout() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        final DeepSeekClient c = newClient();
        c.firstTokenTimeoutMs = 60000; // 看门狗远不到期
        final LlmException[] thrown = new LlmException[1];
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    c.streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                        @Override public void onContent(String delta) { }
                        @Override public void onFinish(String f, Usage u, List<ToolCall> x) { }
                    });
                } catch (LlmException e) {
                    thrown[0] = e;
                }
            }
        });
        t.start();
        Thread.sleep(300);
        c.cancel();
        t.join(5000);
        assertNotNull(thrown[0]);
        assertEquals(LlmException.Type.NETWORK, thrown[0].type);
        c.close();
    }

    /** 域名解析失败：永久性网络故障；用包装异常验证，不依赖本机 DNS、代理或防火墙如何回答 .invalid。 */
    @Test
    public void unresolvableHost_isNonRetryableNetworkError() throws Exception {
        java.io.IOException wrapped = new java.io.IOException("DNS lookup failed",
                new java.net.UnknownHostException("minion-nonexistent-host.invalid"));
        LlmException dns = DeepSeekClient.networkFailure(wrapped);
        assertEquals(LlmException.Type.NETWORK, dns.type);
        assertFalse("DNS 失败属永久性故障，不得进长重试", dns.retryable);
        assertTrue(dns.getMessage(), dns.getMessage().contains("请检查设置中的 API 地址"));

        LlmException eof = DeepSeekClient.networkFailure(new java.io.EOFException("unexpected end of stream"));
        assertEquals(LlmException.Type.NETWORK, eof.type);
        assertTrue("EOF 是瞬时传输故障，不应被误当成 DNS 配置错误", eof.retryable);
    }

    /** 视觉滚动窗口（内网 1210 根因修复）：历史图片只随请求携带最近 N 张，更早的降级纯文本 */
    @org.junit.Test public void requestImageWindowKeepsOnlyRecentImages() {
        com.google.gson.JsonObject blank = new com.google.gson.JsonObject();
        java.util.List<Message> msgs = new java.util.ArrayList<Message>();
        for (int i = 1; i <= 6; i++) {   // 6 条带图历史（模拟 pdf_view 逐页注入）
            Message m = Message.user("第" + i + "页 [工具图像资料]");
            ImagePart img = new ImagePart(); img.mime = "image/png"; img.base64 = "PAGE" + i; img.name = "p" + i + ".png";
            m.images = java.util.Collections.singletonList(img);
            msgs.add(m);
        }
        Message tail = Message.user("最新问题");
        msgs.add(tail);
        java.util.List<Message> clamped = DeepSeekClient.clampImages(msgs);
        assertEquals(msgs.size(), clamped.size());                       // 消息条数不变
        int withImages = 0;
        for (int i = 0; i < clamped.size(); i++) {
            boolean had = msgs.get(i).images != null && !msgs.get(i).images.isEmpty();
            boolean kept = clamped.get(i).images != null && !clamped.get(i).images.isEmpty();
            if (had && !kept) assertTrue(clamped.get(i).content.contains("页")); // 降级保留正文描述
            if (kept) withImages++;
        }
        assertEquals(4, withImages);                                     // 只保留最近 4 张
        assertNull(clamped.get(0).images);                               // 最早的第1页已降级
        assertNotNull(clamped.get(5).images);                            // 最近一页保留
        assertEquals("最新问题", clamped.get(6).content);                 // 无图消息原样
        // 审计 P1 #9 说“clampImages 原地改写第 5 张图以前的消息”：不成立——降级的是请求副本，会话里的消息不动。
        // （窗口滑动时请求里较早的带图消息确实会变，那是 1210 自愈的既有设计，前缀缓存在这里断一次）
        assertNotNull("会话里的消息不动", msgs.get(0).images);
        assertNotSame(clamped.get(0), msgs.get(0));
    }

    /** 自愈模式：suppressImages=true 时全部历史图片降级（1210 后的剥图重试路径） */
    @org.junit.Test public void suppressImagesStripsAllHistoryImages() {
        java.util.List<Message> msgs = new java.util.ArrayList<Message>();
        for (int i = 1; i <= 3; i++) {
            Message m = Message.user("页" + i);
            ImagePart img = new ImagePart(); img.mime = "image/png"; img.base64 = "P" + i; img.name = "p" + i + ".png";
            m.images = java.util.Collections.singletonList(img);
            msgs.add(m);
        }
        java.util.List<Message> clamped = DeepSeekClient.clampImages(msgs, true);
        for (int i = 0; i < 3; i++) {
            assertNull(clamped.get(i).images);
            assertEquals("页" + (i + 1), clamped.get(i).content);  // 正文描述保留
            assertNotNull(msgs.get(i).images);                      // 原列表不受影响
        }
    }

    /** 400 响应体全文落诊断日志（根因排查），Retry-After 头折算毫秒随异常携带 */
    @org.junit.Test public void http400_fullBodyLogged_andRetryAfterParsed() throws Exception {
        java.nio.file.Path logDir = java.nio.file.Files.createTempDirectory("minion-llm-log");
        com.minion.core.diagnostics.DiagnosticLog.initialize(logDir);
        String body = "{\"error\":{\"message\":\"root-cause-400-detail\",\"code\":1210}}";
        server.enqueue(new MockResponse().setResponseCode(400).setHeader("Retry-After", "7").setBody(body));
        try {
            newClient().streamChat(Collections.<Message>singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) { }
            });
            fail("400 应抛 LlmException");
        } catch (LlmException e) {
            assertEquals(400, e.httpCode);
            assertEquals(7000, e.retryAfterMs);
            assertTrue(e.body.contains("root-cause-400-detail"));
        }
        String log = new String(java.nio.file.Files.readAllBytes(
                logDir.resolve(".minion").resolve("logs").resolve("minion.log")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(log.contains("HTTP 400"));
        assertTrue("响应体全文应落日志", log.contains("root-cause-400-detail"));
    }

    /** Retry-After：秒数/HTTP-date 均解析；非法、负值、超 5 分钟上限一律忽略 */
    @org.junit.Test public void retryAfterMs_parsesSecondsAndHttpDate() {
        assertEquals(12000, DeepSeekClient.retryAfterMs(responseWithRetryAfter("12")));
        assertEquals(0, DeepSeekClient.retryAfterMs(responseWithRetryAfter("abc")));
        assertEquals(0, DeepSeekClient.retryAfterMs(responseWithRetryAfter("-3")));
        assertEquals(0, DeepSeekClient.retryAfterMs(responseWithRetryAfter("0")));
        assertEquals(0, DeepSeekClient.retryAfterMs(responseWithRetryAfter("9999")));
        assertEquals(0, DeepSeekClient.retryAfterMs(responseWithRetryAfter(null)));
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US);
        String past = fmt.format(new java.util.Date(System.currentTimeMillis() - 60000));
        assertEquals(0, DeepSeekClient.retryAfterMs(responseWithRetryAfter(past)));
        String future = fmt.format(new java.util.Date(System.currentTimeMillis() + 60000));
        long ms = DeepSeekClient.retryAfterMs(responseWithRetryAfter(future));
        assertTrue("HTTP-date 折算约 60s: " + ms, ms >= 50000 && ms <= 61000);
    }

    /** 运行中引导只取消发起该主模型流的线程：共享同一 DeepSeekClient 的其他并发流（如子 Agent）不被误停 */
    @Test public void cancelStreamOfCancelsOnlyThatThreadsStreamOnSharedClient() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final com.sun.net.httpserver.HttpServer http = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final java.util.concurrent.ExecutorService httpPool = java.util.concurrent.Executors.newCachedThreadPool(
                new java.util.concurrent.ThreadFactory() {
                    @Override public Thread newThread(Runnable r) { Thread t = new Thread(r); t.setDaemon(true); return t; }
                });
        http.setExecutor(httpPool);
        http.createContext("/", new com.sun.net.httpserver.HttpHandler() {
            @Override public void handle(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
                byte[] head = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                try {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write(head);
                    exchange.getResponseBody().flush();
                    release.await(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                } finally {
                    try { exchange.close(); } catch (Exception ignored) { }
                }
            }
        });
        http.start();
        DeepSeekClient client = new DeepSeekClient("http://127.0.0.1:" + http.getAddress().getPort() + "/",
                "sk-test", "deepseek-v4-flash", false, "max", "deepseek");
        final CountDownLatch bothStreaming = new CountDownLatch(2);
        final CountDownLatch threadADone = new CountDownLatch(1), threadBDone = new CountDownLatch(1);
        final LlmException[] errorB = new LlmException[1];
        StreamHandler handler = new StreamHandler() {
            @Override public void onContent(String delta) { if (delta != null && !delta.isEmpty()) bothStreaming.countDown(); }
            @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
        };
        Thread threadA = new Thread(() -> {
            try { client.streamChat(Collections.singletonList(Message.user("A")), null, handler); }
            catch (LlmException ignored) { } finally { threadADone.countDown(); }
        });
        Thread threadB = new Thread(() -> {
            try { client.streamChat(Collections.singletonList(Message.user("B")), null, handler); }
            catch (LlmException e) { errorB[0] = e; } finally { threadBDone.countDown(); }
        });
        try {
            threadA.start(); threadB.start();
            assertTrue("两条流都收到首增量后才测取消", bothStreaming.await(5, TimeUnit.SECONDS));
            client.cancelStreamOf(threadB);
            assertTrue("指定线程的流被取消退出", threadBDone.await(5, TimeUnit.SECONDS));
            assertNotNull(errorB[0]);
            assertEquals(LlmRecovery.Category.CANCELLED, LlmRecovery.classify(errorB[0]));
            assertFalse("另一线程的流不受影响、继续挂着", threadADone.await(300, TimeUnit.MILLISECONDS));
            client.cancelStreamOf(threadA);
            assertTrue("随后取消另一线程自己的流", threadADone.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            threadA.interrupt(); threadB.interrupt();
            http.stop(0);
            httpPool.shutdownNow();
            client.close();
        }
    }

    private static okhttp3.Response responseWithRetryAfter(String v) {
        okhttp3.Response.Builder b = new okhttp3.Response.Builder()
                .request(new okhttp3.Request.Builder().url("http://localhost/").build())
                .protocol(okhttp3.Protocol.HTTP_1_1).code(429).message("Too Many Requests");
        if (v != null) b.header("Retry-After", v);
        return b.build();
    }

}
