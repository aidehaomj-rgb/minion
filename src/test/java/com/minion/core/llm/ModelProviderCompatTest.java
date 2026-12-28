package com.minion.core.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 通用提供方 openai-compatible（2.4.44 M4）：用户明确选它时请求体按 OpenAI 标准发，不带任何一家的专属参数。 */
public class ModelProviderCompatTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String GENERIC = "openai-compatible";
    private static final String ARK = "https://ark.cn-beijing.volces.com/api/v3";
    private static final String DONE = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
    private static final StreamHandler SILENT = new StreamHandler() {
        @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) { }
    };

    private MockWebServer server;

    @Before public void start() throws Exception { server = new MockWebServer(); server.start(); }
    @After public void stop() throws Exception { server.shutdown(); }

    // ===== 请求体 =====

    @Test public void thinkingOn_sendsOnlyTheStandardThinkingObject() throws Exception {
        JsonObject body = send(GENERIC, "ep-20260101000000-abcde", true, "max", "normal", oneTool());
        assertStandard(body);
        JsonObject thinking = body.getAsJsonObject("thinking");
        assertEquals("enabled", thinking.get("type").getAsString());
        assertEquals("开思考只发 thinking.type，不带哪一家的档位参数", 1, thinking.entrySet().size());
        assertFalse("reasoning_effort 不是通用字段: " + body, body.has("reasoning_effort"));
        assertEquals("ep-20260101000000-abcde", body.get("model").getAsString());
        assertTrue(body.get("stream").getAsBoolean());
        assertEquals(8192, body.get("max_tokens").getAsInt());
        assertEquals(1, body.getAsJsonArray("tools").size());
    }

    @Test public void thinkingOff_sendsNoThinkingFieldAtAll() throws Exception {
        JsonObject recovery = send(GENERIC, "doubao-seed-1-6-250615", true, "max", "withoutThinking", oneTool());
        assertStandard(recovery);
        assertFalse("关思考的恢复轮不发 thinking: " + recovery, recovery.has("thinking"));
        assertFalse(recovery.has("reasoning_effort"));

        JsonObject configured = send(GENERIC, "doubao-seed-1-6-250615", false, "max", "normal", oneTool());
        assertStandard(configured);
        assertFalse("模型设置里关了思考就不发 thinking: " + configured, configured.has("thinking"));
        assertFalse(configured.has("reasoning_effort"));
    }

    /** 模型设置里关了思考、恢复轮又关一次：两种「关」叠加同样什么都不发 */
    @Test public void thinkingOffEverywhere_sendsNoThinkingField() throws Exception {
        JsonObject body = send(GENERIC, "doubao-seed-1-6-250615", false, "max", "withoutThinking", null);
        assertStandard(body);
        assertFalse(body.has("thinking"));
        assertFalse(body.has("reasoning_effort"));
        assertFalse("没带 tools 的请求不发 tools", body.has("tools"));
    }

    @Test public void theExplicitChoiceWinsEvenWhenTheModelNameContainsQwen() throws Exception {
        JsonObject qwenNamed = send(GENERIC, "qwen3-max", true, "max", "normal", oneTool());
        assertStandard(qwenNamed);
        assertEquals("enabled", qwenNamed.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(qwenNamed.has("reasoning_effort"));

        JsonObject upper = send("OpenAI-Compatible", "qwen3-max", true, "max", "withoutThinking", null);
        assertStandard(upper);
        assertFalse(upper.has("thinking"));
    }

    /** 「模型名含 qwen 就按 Qwen 协议发」的兼容逻辑只在没有明确选通用提供方时生效 */
    @Test public void theQwenCompatRuleStillAppliesWhenTheProviderIsNotTheGenericOne() throws Exception {
        JsonObject mislabelled = send("deepseek", "qwen3-max", true, "high", "normal", oneTool());
        assertTrue("provider 误选 deepseek、模型名是 Qwen：照旧按 Qwen 协议", mislabelled.get("enable_thinking").getAsBoolean());
        assertTrue(mislabelled.getAsJsonObject("chat_template_kwargs").get("enable_thinking").getAsBoolean());

        JsonObject qwen = send("qwen", "qwen3-max", true, "high", "normal", oneTool());
        assertTrue(qwen.get("enable_thinking").getAsBoolean());
        assertEquals("high", qwen.get("reasoning_effort").getAsString());

        JsonObject deepseek = send("deepseek", "deepseek-v4-flash", true, "max", "normal", oneTool());
        assertEquals("enabled", deepseek.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("max", deepseek.get("reasoning_effort").getAsString());
        assertFalse("deepseek 零回归：不发送 stream_options", deepseek.has("stream_options"));
    }

    /** OpenAI / 火山方舟的流式末帧：choices 为空、只带 usage */
    @Test public void theUsageFrameOfAnOpenAiStyleStreamWithEmptyChoicesIsAccepted() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse));
        DeepSeekClient client = new DeepSeekClient(server.url("/v1").toString(), "sk-test", "ep-20260101000000-abcde",
                true, "max", GENERIC);
        final StringBuilder text = new StringBuilder();
        final Usage[] seen = new Usage[1];
        final String[] finish = new String[1];
        try {
            client.streamChat(Collections.singletonList(Message.user("hi")), null, new StreamHandler() {
                @Override public void onContent(String delta) { text.append(delta); }
                @Override public void onFinish(String reason, Usage usage, List<ToolCall> calls) {
                    finish[0] = reason; seen[0] = usage;
                }
            });
        } finally { client.close(); }
        assertEquals("你好", text.toString());
        assertEquals("stop", finish[0]);
        assertEquals(12, seen[0].inputTokens);
        assertEquals(3, seen[0].outputTokens);
        assertFalse("用量取服务端实数，不靠估算", seen[0].estimated);
        assertEquals("/v1/chat/completions", server.takeRequest().getPath());
    }

    // ===== 地址补全 =====

    /** 火山方舟按文档习惯只填到基础地址；补全规则本身没改，这里把方舟的写法锁住 */
    @Test public void theArkBaseAddressIsCompletedIntoTheChatEndpoint() {
        assertEquals(ARK + "/chat/completions", DeepSeekClient.endpoint(ARK, GENERIC));
        assertEquals("结尾的斜杠与首尾空白不影响", ARK + "/chat/completions",
                DeepSeekClient.endpoint(" " + ARK + "/ ", "OpenAI-Compatible"));
        assertEquals("已经是完整端点的地址原样保留", ARK + "/chat/completions",
                DeepSeekClient.endpoint(ARK + "/chat/completions", GENERIC));
        assertEquals("另一个地域的方舟地址同样补全",
                "https://ark.ap-southeast.bytepluses.com/api/v3/chat/completions",
                DeepSeekClient.endpoint("https://ark.ap-southeast.bytepluses.com/api/v3", GENERIC));
        assertEquals("只填到域名按通用规则补成 /v1/chat/completions（方舟要填到 /api/v3）",
                "https://ark.cn-beijing.volces.com/v1/chat/completions",
                DeepSeekClient.endpoint("https://ark.cn-beijing.volces.com", GENERIC));
        assertEquals("版本段不分大小写（路径原样保留，只补后半段）",
                "https://ark.cn-beijing.volces.com/API/V3/chat/completions",
                DeepSeekClient.endpoint("https://ark.cn-beijing.volces.com/API/V3", GENERIC));
        assertEquals("别的提供方填同一个方舟地址也补成同一个端点",
                ARK + "/chat/completions", DeepSeekClient.endpoint(ARK, "deepseek"));
        assertEquals("SFM 远程 Agent 的地址不替用户猜路径", ARK, DeepSeekClient.endpoint(ARK, "sfm-agent"));
    }

    @Test public void theArkBaseAddressActuallyReceivesTheRequestAtTheCompletedPath() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"));
        DeepSeekClient client = new DeepSeekClient(server.url("/api/v3").toString(), "sk-test",
                "ep-20260101000000-abcde", true, "max", GENERIC);
        try {
            assertEquals("ok", client.quickComplete(Collections.singletonList(Message.user("x")), "sys", 128, 3000));
        } finally { client.close(); }
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("请求没有发出", request);
        assertEquals("/api/v3/chat/completions", request.getPath());
        assertEquals("Bearer sk-test", request.getHeader("Authorization"));
    }

    // ===== 配置往返 =====

    @Test public void theProviderSurvivesModelManagerAddUpdateAndReload() throws Exception {
        Path jar = tmp.newFolder("models").toPath();
        ModelManager models = ModelManager.load(jar);
        ModelConfig ark = models.defaultModel().copy();
        ark.displayName = "方舟"; ark.provider = GENERIC; ark.modelName = "ep-20260101000000-abcde";
        ark.url = ARK; ark.apiKey = "sk-ark-0123456789";
        assertTrue(models.add(ark));

        ModelConfig edited = models.get("方舟").copy();
        edited.url = ARK + "/chat/completions"; edited.modelName = "doubao-seed-1-6-250615";
        assertTrue(models.update(edited));

        ModelConfig other = models.defaultModel().copy();
        other.displayName = "自建网关"; other.provider = "my-gateway";
        assertTrue(models.add(other));

        ModelManager reloaded = ModelManager.load(jar);
        assertEquals(GENERIC, reloaded.get("方舟").provider);
        assertEquals("下拉里没有的提供方原值同样原样保存", "my-gateway", reloaded.get("自建网关").provider);
        assertEquals(ARK + "/chat/completions", reloaded.get("方舟").url);
        assertEquals("接入点 ID 只是模型名的一种填法，改回模型名同样保存", "doubao-seed-1-6-250615",
                reloaded.get("方舟").modelName);
    }

    // ===== 辅助 =====

    /** 起一个请求并返回请求体；kind = normal / withoutThinking / forAction */
    private JsonObject send(String provider, String model, boolean thinking, String effort, String kind,
                            List<JsonObject> tools) throws Exception {
        server.enqueue(new MockResponse().setBody(DONE));
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "sk-test", model, thinking, effort, provider);
        try {
            List<Message> messages = Collections.singletonList(Message.user("hi"));
            if ("forAction".equals(kind)) client.streamChatForAction(messages, tools, SILENT);
            else if ("withoutThinking".equals(kind)) client.streamChatWithoutThinking(messages, tools, SILENT);
            else client.streamChat(messages, tools, SILENT);
        } finally { client.close(); }
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("请求没有发出", request);
        return JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
    }

    /** OpenAI 标准请求体：不带 qwen 专属字段，不替用户限制并行工具调用，流式末帧要 usage */
    private static void assertStandard(JsonObject body) {
        assertFalse("enable_thinking 是 qwen 专属参数: " + body, body.has("enable_thinking"));
        assertFalse("chat_template_kwargs 是 qwen 专属参数: " + body, body.has("chat_template_kwargs"));
        assertFalse("不替用户加 parallel_tool_calls 限制: " + body, body.has("parallel_tool_calls"));
        assertNotNull("流式末帧要带 stream_options: " + body, body.get("stream_options"));
        assertTrue("流式末帧带 usage: " + body, body.getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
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
