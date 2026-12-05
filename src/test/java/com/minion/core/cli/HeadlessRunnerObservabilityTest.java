package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.ModelProbe;
import com.minion.core.config.Config;
import com.minion.core.config.ConfigOverrides;
import com.minion.core.config.HeadlessModelConfig;
import com.minion.core.config.ModelConfig;
import com.minion.core.llm.ModelCapabilityProfile;
import com.minion.core.llm.ModelCapabilityStore;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 无界面模式（-p）的请求级观测（Win7 内网适配开发文档 T3）。本机脚本化的协议模拟，只证明“观测事件确实发出来了、
 * 字段对得上、能力档案接线生效”，不能冒充真实内网模型的验收——那要在内网机上跑 eval --run --probe。
 *
 * <p>脚本：主 Agent 先后台派发两个子 Agent（各自读 a.txt 后给结论）→ 复核 → 连续两批各读两个文件 → 完成。
 * 以前无界面模式既没有 finish_reason / token / 耗时可查，也从不读取模型能力档案，只读工具永远单调用。
 */
public class HeadlessRunnerObservabilityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final Pattern CHILD_ID = Pattern.compile("childId=([A-Za-z0-9._-]+)");
    private static final String USAGE = "{\"prompt_tokens\":30,\"completion_tokens\":12}";

    @Test public void everyRequestIsRecordedWithFinishReasonTokensAndTiming() throws Exception {
        List<JsonObject> events = run(false);
        List<JsonObject> rootRequests = eventsOf(events, "request", "root");
        assertTrue("主 Agent 至少 6 次请求（派发 / 等待 / 复核 / 两批读取 / 完成），实际 " + rootRequests.size(),
                rootRequests.size() >= 6);
        for (JsonObject request : rootRequests) {
            assertTrue(request.get("finish_reason").getAsString(), "stop".equals(request.get("finish_reason").getAsString())
                    || "tool_calls".equals(request.get("finish_reason").getAsString()));
            assertTrue(request.get("ok").getAsBoolean());
            assertEquals("", request.get("error").getAsString());
            assertEquals(30, request.get("input_tokens").getAsInt());
            assertEquals(12, request.get("output_tokens").getAsInt());
            assertFalse(request.get("usage_estimated").getAsBoolean());
            assertTrue(request.get("duration_ms").getAsLong() >= 0);
            assertTrue("带发出时间", request.get("ts").getAsLong() > 0);
        }
        Set<String> finishes = new HashSet<String>();
        for (JsonObject request : rootRequests) finishes.add(request.get("finish_reason").getAsString());
        assertTrue(finishes.contains("tool_calls"));
        assertTrue(finishes.contains("stop"));
        String taskId=rootRequests.get(0).get("task_id").getAsString();
        assertFalse("根任务关联ID不能为空",taskId.trim().isEmpty());
        for(JsonObject request:rootRequests)assertEquals(taskId,request.get("task_id").getAsString());
        List<JsonObject> childRequests=eventsOf(events,"request","child:");
        assertTrue("子 Agent 的请求也逐条记录，并带子任务标识",childRequests.size()>=4);
        for(JsonObject request:childRequests)assertEquals("主/子请求必须关联同一个根任务",taskId,request.get("task_id").getAsString());
    }

    @Test public void childLifecycleAndToolBatchesAreRecorded() throws Exception {
        List<JsonObject> events = run(false);
        Set<String> children = new HashSet<String>();
        for (JsonObject event : eventsOf(events, "child", null)) {
            children.add(event.get("child_id").getAsString());
            assertTrue(event.get("kind").getAsString(), "START".equals(event.get("kind").getAsString())
                    || "DONE".equals(event.get("kind").getAsString()) || "TOOL_CALL".equals(event.get("kind").getAsString())
                    || "TOOL_RESULT".equals(event.get("kind").getAsString()) || "WARNING".equals(event.get("kind").getAsString())
                    || "ERROR".equals(event.get("kind").getAsString()));
            assertTrue(event.get("ts").getAsLong() > 0);
        }
        assertEquals("两个后台子 Agent", 2, children.size());
        List<JsonObject> batches = eventsOf(events, "tool_batch", null);
        assertTrue("派发一批 + 两批读取，实际 " + batches.size(), batches.size() >= 3);
        for (JsonObject batch : batches) {
            assertEquals(2, batch.get("calls").getAsInt());
            assertTrue(batch.get("all_ok").getAsBoolean());
            assertEquals("没有能力档案：只读工具始终串行执行", 1, batch.get("widest_wave").getAsInt());
            assertEquals(1, batch.get("max_parallel_reads").getAsInt());
        }
        JsonObject result = eventsOf(events, "result", null).get(0);
        assertFalse("回合正常完成", result.get("is_error").getAsBoolean());
    }

    @Test public void aCurrentCapabilityProfileLetsReadBatchesRunInParallel() throws Exception {
        List<JsonObject> batches = eventsOf(run(true), "tool_batch", null);
        assertTrue(batches.size() >= 3);
        JsonObject trial = batches.get(batches.size() - 2), parallel = batches.get(batches.size() - 1);
        String all = batches.toString();
        assertEquals("试用批次先串行执行 " + all, 1, trial.get("widest_wave").getAsInt());
        assertEquals("批量协议验证通过，调度上限升到 2 " + all, 2, trial.get("max_parallel_reads").getAsInt());
        assertEquals("下一批只读调用真正并行 " + all, 2, parallel.get("widest_wave").getAsInt());
    }

    /** 跑一遍脚本化会话，返回解析后的 stream-json 事件；seedProfile = 预先放一份“工具协议可用”的模型能力档案 */
    @Test public void transientRetriesAreRecordedWithTheirCause() throws Exception {
        List<JsonObject> retries = eventsOf(run(false, 1), "retry", null);
        assertFalse("第一次请求 500 之后应有重试进度事件", retries.isEmpty());
        JsonObject first = retries.get(0);
        assertEquals(1, first.get("attempt").getAsInt());
        assertEquals(500, first.get("http_code").getAsInt());
        assertTrue(first.get("ts").getAsLong() > 0);
    }

    private List<JsonObject> run(boolean seedProfile) throws Exception { return run(seedProfile, 0); }

    /** failFirst > 0：最先的几次请求返回 HTTP 500，用来验证重试进度事件 */
    private List<JsonObject> run(boolean seedProfile, int failFirst) throws Exception {
        MockWebServer server = new MockWebServer();
        ScriptedModel model = new ScriptedModel();
        model.failFirst = failFirst;
        server.setDispatcher(model);
        server.start();
        Path home = tmp.newFolder("home").toPath();
        Path work = tmp.newFolder("work").toPath();
        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        try {
            Files.write(home.resolve("config.properties"), ("model.url=" + server.url("/chat/completions") + "\n"
                    + "model.key=test-key\nmodel.name=test-model\nmodel.thinking=false\n").getBytes(StandardCharsets.UTF_8));
            byte[] configBefore = Files.readAllBytes(home.resolve("config.properties"));
            Files.write(work.resolve("a.txt"), "第一份材料：共 1 行。".getBytes(StandardCharsets.UTF_8));
            Files.write(work.resolve("b.txt"), "第二份材料：共 1 行。".getBytes(StandardCharsets.UTF_8));
            MinionCli.Args args = MinionCli.parse(new String[]{"-p", "ROOT-PROMPT 并行调研两份材料",
                    "--output-format", "stream-json", "--permission-mode", "bypassPermissions",
                    "--max-turns", "40", "--config", "model.maxContextTokens=200000"});
            if (seedProfile) seedProfile(home, work, args);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int exit = new HeadlessRunner(args, home, new StreamJsonProtocol(
                    new PrintStream(out, true, "UTF-8"), true)).run();
            List<JsonObject> events = new ArrayList<JsonObject>();
            for (String line : out.toString("UTF-8").split("\r?\n")) {
                if (!line.trim().isEmpty()) events.add(JsonParser.parseString(line).getAsJsonObject());
            }
            JsonObject init = events.get(0);
            assertEquals("system", init.get("type").getAsString());
            assertEquals("--config 覆盖只作用于本次进程", "test-model", init.get("model").getAsString());
            assertEquals("回合应以 0 退出，事件: " + out.toString("UTF-8"), 0, exit);
            assertArrayEquals("--config 只作用于本次进程，不写配置文件", configBefore,
                    Files.readAllBytes(home.resolve("config.properties")));
            return events;
        } finally {
            System.setProperty("user.dir", previous);
            server.shutdown();
        }
    }

    private static void seedProfile(Path home, Path work, MinionCli.Args args) throws Exception {
        Config config = Config.load(home);
        ConfigOverrides.apply(config, args.configOverrides);
        ModelConfig model = HeadlessModelConfig.resolve(home, config, args.model, args.configOverrides).model;
        String fingerprint = ModelProbe.fingerprint(model);
        long now = System.currentTimeMillis();
        java.util.EnumMap<ModelCapabilityProfile.Capability, ModelCapabilityProfile.State> states =
                new java.util.EnumMap<ModelCapabilityProfile.Capability, ModelCapabilityProfile.State>(
                        ModelCapabilityProfile.Capability.class);
        states.put(ModelCapabilityProfile.Capability.TOOLS, ModelCapabilityProfile.State.SUPPORTED);
        Path root = work.resolve(".minion/model-capabilities");
        Files.createDirectories(root);
        new ModelCapabilityStore(root).save(new ModelCapabilityProfile(fingerprint, fingerprint, now,
                now + ModelCapabilityProfile.DEFAULT_TTL_MS, 0, states));
    }

    private static List<JsonObject> eventsOf(List<JsonObject> events, String type, String agentPrefix) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject event : events) {
            if (!type.equals(event.get("type").getAsString())) continue;
            if (agentPrefix != null && !event.get("agent").getAsString().startsWith(agentPrefix)) continue;
            out.add(event);
        }
        return out;
    }

    /** 按脚本回答：对话里带 ROOT-PROMPT 的是主 Agent，否则是子 Agent；步数 = 历史里 assistant 消息的条数 */
    private static final class ScriptedModel extends Dispatcher {
        private int ids;
        private int failFirst;

        @Override public MockResponse dispatch(RecordedRequest request) {
            if (failFirst > 0) {
                failFirst--;
                return new MockResponse().setResponseCode(500);
            }
            JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
            boolean root = false;
            int assistantTurns = 0;
            List<String> toolTexts = new ArrayList<String>();
            for (JsonElement element : body.getAsJsonArray("messages")) {
                JsonObject message = element.getAsJsonObject();
                String role = text(message, "role");
                if ("assistant".equals(role)) assistantTurns++;
                String content = text(message, "content");
                if (content.contains("ROOT-PROMPT")) root = true;
                if ("tool".equals(role)) toolTexts.add(content);
            }
            if (root) return rootReply(assistantTurns, toolTexts);
            if (assistantTurns == 0) return calls(new String[]{next(), "Read", "{\"path\":\"a.txt\"}"});
            return text("子任务结论：a.txt 共 1 行。" + AgentLoop.TASK_COMPLETE_MARKER);
        }

        private MockResponse rootReply(int turn, List<String> toolTexts) {
            if (turn == 0) return calls(new String[]{next(), "task", task("调研 a.txt"), next(), "task", task("调研 b.txt")});
            if (turn == 1) return text("已派发，等待结果。");
            if (turn == 2) {
                List<String> review = new ArrayList<String>();
                for (String toolText : toolTexts) {
                    Matcher matcher = CHILD_ID.matcher(toolText);
                    if (matcher.find()) {
                        review.add(next());
                        review.add("AgentControl");
                        review.add("{\"action\":\"review\",\"childId\":\"" + matcher.group(1) + "\",\"note\":\"已核对\"}");
                    }
                }
                if (!review.isEmpty()) return calls(review.toArray(new String[0]));
            }
            if (turn == 3) return reads();
            if (turn == 4) return reads();
            return text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        }

        private static String task(String description) {
            return "{\"description\":\"" + description + "\",\"mode\":\"explore\",\"run_in_background\":true}";
        }

        private MockResponse reads() {
            return calls(new String[]{next(), "Read", "{\"path\":\"a.txt\"}", next(), "Read", "{\"path\":\"b.txt\"}"});
        }

        private String next() { return "call-" + System.nanoTime() + "-" + (++ids); }

        private static MockResponse calls(String... triples) {
            JsonArray toolCalls = new JsonArray();
            for (int i = 0; i < triples.length; i += 3) {
                JsonObject call = new JsonObject();
                call.addProperty("index", i / 3);
                call.addProperty("id", triples[i]);
                call.addProperty("type", "function");
                JsonObject function = new JsonObject();
                function.addProperty("name", triples[i + 1]);
                function.addProperty("arguments", triples[i + 2]);
                call.add("function", function);
                toolCalls.add(call);
            }
            JsonObject delta = new JsonObject();
            delta.add("tool_calls", toolCalls);
            return sse(delta, "tool_calls");
        }

        private static MockResponse text(String content) {
            JsonObject delta = new JsonObject();
            delta.addProperty("content", content);
            return sse(delta, "stop");
        }

        private static MockResponse sse(JsonObject delta, String finish) {
            String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                    + "data: {\"choices\":[],\"usage\":" + USAGE + "}\n\ndata: [DONE]\n\n";
            return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
        }

        private static String text(JsonObject message, String key) {
            return message.has(key) && message.get(key).isJsonPrimitive() ? message.get(key).getAsString() : "";
        }
    }
}
