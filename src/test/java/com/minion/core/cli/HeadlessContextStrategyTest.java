package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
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
import java.util.List;

import static org.junit.Assert.*;

/**
 * 无界面 stream-json 里与上下文策略对比有关的几样（能力补齐 WP7）：request 事件带接口报的缓存命中 / 未命中 token，
 * microcompact 真的清理时发一条只含条数的事件。本机脚本化的协议模拟，只证明“事件确实发出来了、字段对得上”，
 * 不是内网模型的验收——那要在内网机上 eval --suite context-ab --run。
 */
public class HeadlessContextStrategyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 读一次 a.txt 然后作答；reportCache = usage 里带 DeepSeek 口径的缓存字段 */
    private static final class Reader extends Dispatcher {
        final boolean reportCache;
        Reader(boolean reportCache) { this.reportCache = reportCache; }

        @Override public MockResponse dispatch(RecordedRequest request) {
            JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
            JsonArray messages = body.getAsJsonArray("messages");
            if (text(messages.get(0).getAsJsonObject()).startsWith(com.minion.core.agent.StopGate.SYSTEM)) {
                // 结束核验是独立的只读请求：按 StopGate.parse 的要求回执
                JsonObject data = JsonParser.parseString(text(messages.get(1).getAsJsonObject())).getAsJsonObject();
                JsonObject answer = new JsonObject();
                for (String key : new String[]{"taskId", "ticket", "version"}) answer.add(key, data.get(key));
                answer.addProperty("status", "completed");
                answer.addProperty("kind", "task");
                answer.addProperty("reason", "脚本核验");
                answer.addProperty("nextStep", "");
                JsonArray refs = new JsonArray();
                refs.add("reply");
                for (JsonElement item : data.getAsJsonArray("receipts")) {
                    JsonObject receipt = item.getAsJsonObject();
                    if (receipt.get("ok").getAsBoolean()) { refs.add(receipt.get("ref")); break; }
                }
                answer.add("evidence", refs);
                JsonObject message = new JsonObject();
                message.addProperty("role", "assistant");
                message.addProperty("content", answer.toString());
                JsonObject choice = new JsonObject();
                choice.addProperty("index", 0);
                choice.add("message", message);
                choice.addProperty("finish_reason", "stop");
                JsonArray choices = new JsonArray();
                choices.add(choice);
                JsonObject envelope = new JsonObject();
                envelope.add("choices", choices);
                return new MockResponse().setHeader("Content-Type", "application/json").setBody(envelope.toString());
            }
            int assistantTurns = 0;
            for (JsonElement element : messages) if ("assistant".equals(role(element.getAsJsonObject()))) assistantTurns++;
            JsonObject delta = new JsonObject();
            String finish = "stop";
            if (assistantTurns == 0) {
                JsonObject call = new JsonObject();
                call.addProperty("index", 0);
                call.addProperty("id", "call-1");
                call.addProperty("type", "function");
                JsonObject function = new JsonObject();
                function.addProperty("name", "Read");
                function.addProperty("arguments", "{\"path\":\"a.txt\"}");
                call.add("function", function);
                JsonArray calls = new JsonArray();
                calls.add(call);
                delta.add("tool_calls", calls);
                finish = "tool_calls";
            } else delta.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            String usage = reportCache
                    ? "{\"prompt_tokens\":1000,\"completion_tokens\":10,\"prompt_cache_hit_tokens\":600,\"prompt_cache_miss_tokens\":400}"
                    : "{\"prompt_tokens\":1000,\"completion_tokens\":10}";
            String stream = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                    + "data: {\"choices\":[],\"usage\":" + usage + "}\n\ndata: [DONE]\n\n";
            return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream);
        }

        private static String text(JsonObject message) {
            return message.has("content") && message.get("content").isJsonPrimitive() ? message.get("content").getAsString() : "";
        }

        private static String role(JsonObject message) {
            return message.has("role") && message.get("role").isJsonPrimitive() ? message.get("role").getAsString() : "";
        }
    }

    private List<JsonObject> run(boolean reportCache) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Reader(reportCache));
        server.start();
        Path home = tmp.newFolder("home").toPath();
        Path work = tmp.newFolder("work").toPath();
        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        try {
            Files.write(home.resolve("config.properties"), ("model.url=" + server.url("/chat/completions") + "\n"
                    + "model.key=test-key\nmodel.name=test-model\nmodel.thinking=false\n").getBytes(StandardCharsets.UTF_8));
            Files.write(work.resolve("a.txt"), "材料一行。\n".getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{"-p", "读 a.txt", "--output-format", "stream-json",
                    "--permission-mode", "bypassPermissions"}), home,
                    new StreamJsonProtocol(new PrintStream(out, true, "UTF-8"), true)).run();
            String output = out.toString("UTF-8");
            assertEquals("回合应以 0 退出；输出：\n" + output, 0, exit);
            List<JsonObject> events = new ArrayList<JsonObject>();
            for (String line : output.split("\\r?\\n"))
                if (!line.trim().isEmpty()) events.add(JsonParser.parseString(line).getAsJsonObject());
            return events;
        } finally {
            System.setProperty("user.dir", previous);
            server.shutdown();
        }
    }

    private static List<JsonObject> rootRequests(List<JsonObject> events) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject event : events)
            if ("request".equals(event.get("type").getAsString()) && "root".equals(event.get("agent").getAsString()))
                out.add(event);
        return out;
    }

    @Test public void requestEventsCarryTheCacheTokensTheApiReported() throws Exception {
        List<JsonObject> requests = rootRequests(run(true));
        assertEquals("读一次、作答一次", 2, requests.size());
        for (JsonObject request : requests) {
            assertTrue(request.toString(), request.get("cache_reported").getAsBoolean());
            assertEquals(600, request.get("cache_hit_tokens").getAsInt());
            assertEquals(400, request.get("cache_miss_tokens").getAsInt());
            assertEquals(1000, request.get("input_tokens").getAsInt());
        }
    }

    @Test public void requestEventsSaySoWhenTheApiReportsNoCacheFields() throws Exception {
        List<JsonObject> requests = rootRequests(run(false));
        assertEquals(2, requests.size());
        for (JsonObject request : requests) {
            assertTrue(request.toString(), !request.get("cache_reported").getAsBoolean());
            assertEquals(0, request.get("cache_hit_tokens").getAsInt());
            assertEquals(0, request.get("cache_miss_tokens").getAsInt());
        }
    }

    /** microcompact 清理时发一条事件，只记条数；没有清理（0 条）不发 */
    @Test public void aMicrocompactCleanupBecomesOneEventCarryingOnlyTheCount() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HeadlessUi ui = new HeadlessUi(new StreamJsonProtocol(new PrintStream(out, true, "UTF-8"), true), "s-1");
        ui.onMicrocompact(2);
        ui.onMicrocompact(0);
        String[] lines = out.toString("UTF-8").split("\\r?\\n");
        assertEquals("只发一条", 1, lines.length);
        JsonObject event = JsonParser.parseString(lines[0]).getAsJsonObject();
        assertEquals("microcompact", event.get("type").getAsString());
        assertEquals(2, event.get("cleaned").getAsInt());
        assertEquals("s-1", event.get("session_id").getAsString());
        assertEquals(1, event.get("protocolVersion").getAsInt());
        assertTrue("带发出时间", event.get("ts").getAsLong() > 0);
        assertEquals("只有这几个字段，没有正文", 5, event.entrySet().size());
    }
}
