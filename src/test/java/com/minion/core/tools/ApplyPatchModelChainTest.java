package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.RetryPolicy;
import com.minion.core.agent.Session;
import com.minion.core.agent.StopReviewDispatcher;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;

import static org.junit.Assert.*;

/**
 * 模型驱动的端到端工具链回放（loopback MockWebServer 脚本化模型输出，不连真实模型）：
 * 验证 ToolExecutor → ApplyPatchTool 链路、L1 容错、结构化失败回执随下一轮 tool 消息回到模型并支持一次重发修正。
 * 注意：这是宿主链路正确性测试，不代表真实内网模型首过率（真实模型首过率未实测）。
 */
public class ApplyPatchModelChainTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final List<MockWebServer> servers = new ArrayList<MockWebServer>();

    @After public void tearDown() {
        for (MockWebServer s : servers) try { s.shutdown(); } catch (Exception ignored) { }
        servers.clear();
    }

    private static final class Script extends Dispatcher {
        final Queue<MockResponse> streamQueue = new LinkedList<MockResponse>();
        final StopReviewDispatcher reviews = new StopReviewDispatcher();
        final List<JsonObject> streamBodies = new ArrayList<JsonObject>();

        @Override public MockResponse dispatch(RecordedRequest request) {
            JsonObject body = JsonParser.parseString(request.getBody().clone().readUtf8()).getAsJsonObject();
            if (body.has("stream") && !body.get("stream").getAsBoolean()) return reviews.dispatch(request);
            streamBodies.add(body);
            MockResponse next = streamQueue.poll();
            return next != null ? next : text("已处理完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        }
    }

    @Test public void modelPatchWithTrailingSpacesAppliesThroughToolExecutor() throws Exception {
        Path root = tmp.newFolder("chain1").toPath();
        Path f = root.resolve("a.txt");
        Files.write(f, "first line   \nsecond\n".getBytes(StandardCharsets.UTF_8));

        Script script = new Script();
        Config cfg = Config.load(tmp.newFolder("cfg1").toPath());
        AgentLoop loop = newLoop(root, cfg, script, false);

        // 模型输出 context 省略了行尾空格（走 L1）并替换 - 行
        String patch = "*** Begin Patch\n*** Update File: a.txt\n@@\n first line\n-second\n+second-changed\n*** End Patch";
        script.streamQueue.add(toolCall("call-1", "ApplyPatch", jsonArgs(patch).toString()));
        script.streamQueue.add(text("补丁已应用。" + AgentLoop.TASK_COMPLETE_MARKER));

        loop.runUserTurn("修改文件");
        assertTrue("模型链路补丁应成功: " + warningsOf(loop), loop.lastTurnSucceeded());
        assertEquals("first line   \nsecond-changed\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        assertTrue(script.streamBodies.size() >= 2);
        // 第二次请求的 messages 里包含成功工具回执，且配对 tool_call_id
        String secondMessages = script.streamBodies.get(1).getAsJsonArray("messages").toString();
        assertTrue(secondMessages.contains("补丁已原子应用"));
        loop.shutdown();
    }

    @Test public void modelCurlyQuoteMismatchGetsStructuredJsonInNextRequestToolMessageThenCorrects() throws Exception {
        Path root = tmp.newFolder("chain2").toPath();
        Path f = root.resolve("b.txt");
        Files.write(f, "String s = \"old\";\n".getBytes(StandardCharsets.UTF_8));

        Script script = new Script();
        Config cfg = Config.load(tmp.newFolder("cfg2").toPath()); // 默认 unicodePunctuation=false
        AgentLoop loop = newLoop(root, cfg, script, true);

        String wrongPatch = "*** Begin Patch\n*** Update File: b.txt\n@@\n-String s = “old”;\n+String s = \"new\";\n*** End Patch";
        String fixedPatch = "*** Begin Patch\n*** Update File: b.txt\n@@\n-String s = \"old\";\n+String s = \"new\";\n*** End Patch";
        script.streamQueue.add(toolCall("call-a", "ApplyPatch", jsonArgs(wrongPatch).toString()));
        script.streamQueue.add(toolCall("call-b", "ApplyPatch", jsonArgs(fixedPatch).toString()));
        script.streamQueue.add(text("已修正并应用。" + AgentLoop.TASK_COMPLETE_MARKER));

        loop.runUserTurn("替换字符串");
        assertTrue("模型二次纠错后应成功", loop.lastTurnSucceeded());
        assertEquals("String s = \"new\";\n", new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        assertTrue(script.streamBodies.size() >= 3);

        String req2Messages = script.streamBodies.get(1).getAsJsonArray("messages").toString();
        assertTrue("第 2 次请求应把结构化失败回执作为 tool 消息回给模型", req2Messages.contains("PATCH_ERROR_JSON"));
        assertTrue(req2Messages.contains("CONTEXT_NOT_FOUND"));

        String req3Messages = script.streamBodies.get(2).getAsJsonArray("messages").toString();
        assertTrue("第 3 次请求应包含第二次补丁成功的回执", req3Messages.contains("补丁已原子应用"));
        loop.shutdown();
    }

    private static String warningsOf(AgentLoop loop) {
        return loop.messages().size() + " msgs";
    }

    private AgentLoop newLoop(Path root, Config cfg, Script script, boolean unicodeOn) throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        servers.add(server);
        server.setDispatcher(script);
        DeepSeekClient client = new DeepSeekClient(server.url("/").toString(), "test-key", "deepseek-v4-flash-0731", true, "high", "deepseek");
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        ApplyPatchTool apply = new ApplyPatchTool(ws);
        apply.setConfig(cfg);
        registry.register(apply);
        ContextManager context = new ContextManager(900000, .9, 50, client, 0);
        context.setPreservePrefixCache(true);
        ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(client, registry, new SystemPromptBuilder(null), gate, new AgentUi() {
            @Override public void onWarning(String s) { }
            @Override public void onError(String s) { }
        }, context, ws, Session.create(ws.workDir(), "deepseek-v4-flash-0731"));
        loop.retryPolicy = new RetryPolicy(0, 0, 0, 200);
        loop.setSchemaRouterEnabled(false);
        return loop;
    }

    private static JsonObject jsonArgs(String patch) {
        JsonObject o = new JsonObject(); o.addProperty("patch", patch); return o;
    }

    private static MockResponse text(String content) {
        JsonObject delta = new JsonObject(); delta.addProperty("content", content);
        return sse(delta, "stop");
    }

    private static MockResponse toolCall(String id, String name, String arguments) {
        JsonObject fn = new JsonObject(); fn.addProperty("name", name); fn.addProperty("arguments", arguments);
        JsonObject call = new JsonObject(); call.addProperty("index", 0); call.addProperty("id", id);
        call.addProperty("type", "function"); call.add("function", fn);
        JsonArray calls = new JsonArray(); calls.add(call);
        JsonObject delta = new JsonObject(); delta.add("tool_calls", calls);
        return sse(delta, "tool_calls");
    }

    private static MockResponse sse(JsonObject delta, String reason) {
        JsonObject choice = new JsonObject(); choice.add("delta", delta); choice.addProperty("finish_reason", reason);
        JsonArray choices = new JsonArray(); choices.add(choice);
        JsonObject root = new JsonObject(); root.add("choices", choices);
        return new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: " + root.toString() + "\n\ndata: [DONE]\n\n");
    }
}
