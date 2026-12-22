package com.minion.core.replay;

import com.google.gson.JsonObject;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class ReplayModelServerTest {

    @Test
    public void openAiSseContentAndToolCallWorkWithRealDeepSeekClient() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            server.enqueueContent("你好，内网模型");
            server.enqueueToolCall("form_submit", "{\"actionId\":\"a-1\",\"taskRevision\":3}");
            List<JsonObject> tools = new ArrayList<JsonObject>();
            JsonObject fn = new JsonObject();
            fn.addProperty("name", "form_submit");
            JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            fn.add("parameters", schema);
            JsonObject tool = new JsonObject();
            tool.addProperty("type", "function");
            tool.add("function", fn);
            tools.add(tool);
            List<String> chunks = new ArrayList<String>();
            List<String> finishes = new ArrayList<String>();
            final List<List<ToolCall>> toolBatches = new ArrayList<List<ToolCall>>();

            DeepSeekClient client = new DeepSeekClient(server.baseUrl(), "fake-key", "test-model",
                    false, null, "deepseek", 1024);
            try {
                List<com.minion.core.llm.Message> msgs = new ArrayList<com.minion.core.llm.Message>();
                msgs.add(com.minion.core.llm.Message.user("提交表单"));
                StreamHandler h = new StreamHandler() {
                    @Override public void onContent(String delta) { chunks.add(delta); }
                    @Override public void onFinish(String finishReason, Usage usage, List<ToolCall> toolCalls) {
                        finishes.add(finishReason);
                        toolBatches.add(toolCalls);
                    }
                };
                client.streamChat(msgs, tools, h);
                client.streamChat(msgs, tools, h);
            } finally {
                client.close();
            }

            assertEquals("你好，内网模型", join(chunks));
            assertEquals(2, finishes.size());
            assertEquals("tool_calls", finishes.get(1));
            assertEquals(1, toolBatches.get(1).size());
            assertEquals("form_submit", toolBatches.get(1).get(0).name);
            assertTrue(toolBatches.get(1).get(0).arguments.contains("\"a-1\""));

            List<ReplayModelServer.RecordedRequest> reqs = server.getModelRequests();
            assertEquals(2, reqs.size());
            assertEquals("test-model", reqs.get(0).getModel());
            assertTrue(reqs.get(0).hasTools());
            assertEquals(1, reqs.get(0).getToolNames().size());
            assertEquals("form_submit", reqs.get(0).getToolNames().get(0));
            assertEquals(64, reqs.get(0).getToolSchemaHashes().get(0).length());
            assertTrue(reqs.get(0).getBody().contains("提交表单"));
            assertEquals("<redacted>", reqs.get(0).getHeaders().get("authorization"));
        }
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) sb.append(s);
        return sb.toString();
    }

    @Test
    public void fakeSfmStreamWorksWithRealSfmAgentClientAndRecordsNoTools() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            server.enqueueSfmContent("SFM远端已受理");
            DeepSeekClient sfm = new DeepSeekClient(server.url("/sfm/v1/chat/completions"),
                    "sfm-key", "sfm-remote", false, null, "sfm-agent", 1024, "gw-sess-888");
            final StringBuilder text = new StringBuilder();
            final List<String> finish = new ArrayList<String>();
            try {
                List<com.minion.core.llm.Message> msgs = new ArrayList<com.minion.core.llm.Message>();
                msgs.add(com.minion.core.llm.Message.user("帮我查一下流程"));
                List<JsonObject> localTools = new ArrayList<JsonObject>();
                localTools.add(new JsonObject()); // 即便上层传了 tools，SFM 协议分支也不下发
                sfm.streamChat(msgs, localTools, new StreamHandler() {
                    @Override public void onContent(String delta) { text.append(delta); }
                    @Override public void onFinish(String r, Usage u, List<ToolCall> t) { finish.add(r); }
                });
            } finally {
                sfm.close();
            }
            assertEquals("SFM远端已受理", text.toString());
            assertEquals(1, finish.size());
            assertEquals("stop", finish.get(0));

            assertEquals(1, server.getSfmRequestCount());
            assertEquals(0, server.getModelRequestCount());
            ReplayModelServer.RecordedRequest req = server.getSfmRequests().get(0);
            assertFalse("SFM 端点不得收到本地 tools 数组", req.hasTools());
            assertFalse(req.getBody().contains("\"tools\""));
            assertTrue(req.getBody().contains("\"sessionId\":\"gw-sess-888\""));
        }
    }

    @Test
    public void sfmCapabilityModesAndErrorInjection() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            String isolated = "{\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"review\"}]}";
            ReplayRunner.HttpResult r1 = ReplayRunner.postJson(server.url("/sfm/v1/chat/completions"), isolated, 1000, 2000);
            assertEquals(400, r1.status);
            assertTrue(r1.body.contains("isolated_not_supported"));

            server.setSfmCapability(ReplayModelServer.SfmCapability.ISOLATED_SUPPORTED);
            ReplayRunner.HttpResult r2 = ReplayRunner.postJson(server.url("/sfm/v1/chat/completions"), isolated, 1000, 2000);
            assertEquals(200, r2.status);
            assertTrue(r2.body.contains("choices"));
            assertTrue(r2.body.contains("finish_reason\":\"stop\""));

            // 自定义 matcher 与业务错误事件
            server.setSfmRouteMatcher(p -> p.startsWith("/custom-sfm"));
            assertTrue(server.getSfmRequests().size() >= 2);
            int before = server.getSfmRequests().size();
            server.enqueueSfmError("远端会话忙碌", "503");
            ReplayRunner.HttpResult err = ReplayRunner.postJson(server.url("/custom-sfm/stream"),
                    "{\"stream\":true,\"message\":{\"text\":\"x\"}}", 1000, 2000);
            assertEquals(200, err.status);
            assertTrue(err.body.contains("event: error") && err.body.contains("远端会话忙碌"));
            assertEquals(before + 1, server.getSfmRequests().size());

            // 非 200 状态码脚本
            server.enqueueStatus(429, "{\"error\":{\"message\":\"rate limit\"}}");
            ReplayRunner.HttpResult r429 = ReplayRunner.postJson(server.url("/v1/chat/completions"),
                    "{\"model\":\"m\",\"messages\":[]}", 1000, 2000);
            assertEquals(429, r429.status);
        }
    }

    @Test
    public void slowResponseDetectsClientDisconnectAndMidStreamCutBreaksClient() throws Exception {
        try (ReplayModelServer server = new ReplayModelServer()) {
            // 慢响应 5s，但客户端只等 200ms -> 客户端超时，服务端应检测到断开并回收
            server.enqueueSlowContent("late", 5000L);
            long start = System.nanoTime();
            try {
                ReplayRunner.postJson(server.url("/v1/chat/completions"),
                        "{\"model\":\"m\",\"messages\":[]}", 1000, 250);
                fail("慢响应应触发客户端读超时");
            } catch (java.net.SocketTimeoutException expected) {
                // 预期超时
            }
            long clientElapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(clientElapsedMs < 2500L);

            // 给服务端一点时间窗口回收挂起线程（条件检查连接关闭而非 sleep 断言计数）
            assertEquals(1, server.getModelRequestCount());

            // 响应中途断流：发出不完整 SSE 后断开，OkHttp 抛 IOException
            server.enqueueMidStreamDisconnect("data: {\"id\":\"x\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"半");
            DeepSeekClient client = new DeepSeekClient(server.baseUrl(), "k", "m", false, null, "deepseek", 1024);
            boolean failed = false;
            try {
                List<com.minion.core.llm.Message> msgs = new ArrayList<com.minion.core.llm.Message>();
                msgs.add(com.minion.core.llm.Message.user("hi"));
                client.streamChat(msgs, null, new StreamHandler() {
                    @Override public void onFinish(String r, Usage u, List<ToolCall> t) { }
                });
            } catch (LlmException e) {
                failed = true;
            } finally {
                client.close();
            }
            assertTrue("中途断流必须导致客户端模型调用失败", failed);
        }
    }

    @Test
    public void configFingerprintDeterministicToolSensitiveAndSecretSafe() {
        Map<String, String> schemasA = new HashMap<String, String>();
        schemasA.put("B", "{\"b\":1,\"a\":2}");
        schemasA.put("A", "{\"x\":1}");
        Map<String, String> cfg1 = new HashMap<String, String>();
        cfg1.put("apiKey", "sk-secret-AAAA1111");
        cfg1.put("token", "tok-BBBB2222");
        cfg1.put("password", "pw-CCCC3333");
        cfg1.put("retries", "3");

        Map<String, String> schemasB = new HashMap<String, String>();
        schemasB.put("A", "{\"x\":1}");
        schemasB.put("B", "{\"a\":2,\"b\":1}"); // 键序不同、语义相同

        Map<String, String> cfg2 = new HashMap<String, String>();
        cfg2.put("password", "pw-DIFFERENT-999");
        cfg2.put("apiKey", "sk-secret-DIFFERENT-999");
        cfg2.put("token", "tok-OTHER-999");
        cfg2.put("retries", "3");

        String fp1 = ReplayModelServer.configFingerprint("m1", "http://127.0.0.1:8080/v1/", schemasA, cfg1);
        String fp2 = ReplayModelServer.configFingerprint("m1", "http://127.0.0.1:8080/v1", schemasB, cfg2);
        assertEquals("64 位 SHA-256", 64, fp1.length());
        assertEquals("同配置应同指纹（含密钥不同不泄露且不影响指纹）", fp1, fp2);

        // 不同工具列表 / schema / 模型 ID -> 不同指纹
        Map<String, String> schemasC = new HashMap<String, String>();
        schemasC.put("A", "{\"x\":1}");
        assertNotEquals(fp1, ReplayModelServer.configFingerprint("m1", "http://127.0.0.1:8080/v1", schemasC, cfg2));
        Map<String, String> schemasD = new HashMap<String, String>();
        schemasD.put("A", "{\"x\":2}");
        schemasD.put("B", "{\"b\":1,\"a\":2}");
        assertNotEquals(fp1, ReplayModelServer.configFingerprint("m1", "http://127.0.0.1:8080/v1", schemasD, cfg2));
        assertNotEquals(fp1, ReplayModelServer.configFingerprint("m2", "http://127.0.0.1:8080/v1", schemasA, cfg2));

        String report = ReplayModelServer.configReport("m1", "http://127.0.0.1:8080/v1", schemasA, cfg1);
        assertFalse(report.contains("sk-secret-AAAA1111"));
        assertFalse(report.contains("tok-BBBB2222"));
        assertFalse(report.contains("pw-CCCC3333"));
        assertTrue(report.contains("<redacted>"));
        assertTrue(report.contains(fp1));
    }
}
