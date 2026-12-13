package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * WP20 §9.4.6 / §9.6 第 5、8 条（SDK 入口）：单次 -p 配 stream-json 输出，模型提交清单成功之后，宿主在 stdout 上收到
 * 版本化的 todo_updated 帧——清单版本、完成数、变更条目都对得上，帧排在 result 之前。
 * 入口是真实的 HeadlessRunner（AgentLoop → 事件总线 → HeadlessUi → StreamJsonProtocol 整条接线都是真的），
 * 模型是本机回环上的脚本服务（MockWebServer，不出本机、不用真实密钥）。
 *
 * <p>模型脚本按主 Agent 的流式请求次序回答：第 1 次 TodoWrite 建两步清单（甲已完成、乙待办）；第 2 次不带 id 重交一份、
 * 把乙标完成（内容和当前项一样，认作同一项）；第 3 次交付一句话。结束核验的非流式请求按「核验通过」回答。
 */
public class HeadlessTodoEventTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String ROOT_MARK = "ROOT-PROMPT", USAGE =
            "{\"prompt_tokens\":30,\"completion_tokens\":12}";

    private static final class FakeModel extends Dispatcher {
        final AtomicInteger streamRequests = new AtomicInteger(), reviews = new AtomicInteger();

        @Override public MockResponse dispatch(RecordedRequest request) {
            String text = request.getBody().readUtf8();
            JsonObject body = JsonParser.parseString(text).getAsJsonObject();
            if (body.has("stream") && !body.get("stream").getAsBoolean()) return nonStream(body);
            if (!text.contains(ROOT_MARK)) return text("侧路请求，不参与。");
            switch (streamRequests.incrementAndGet()) {
                case 1:
                    return calls("call-todo-1", "TodoWrite", "{\"items\":[{\"content\":\"甲\",\"status\":\"completed\"},"
                            + "{\"content\":\"乙\",\"status\":\"pending\"}]}");
                case 2:
                    return calls("call-todo-2", "TodoWrite", "{\"items\":[{\"content\":\"甲\",\"status\":\"completed\"},"
                            + "{\"content\":\"乙\",\"status\":\"completed\"}],\"updateReason\":\"乙也做完了\"}");
                default:
                    return text("两步都做完了。" + com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
            }
        }

        /** 非流式请求：结束核验按「核验通过」回答（与 FakeLlmClient.reviewStop 同一种回答）；别的侧路请求给空结果 */
        private MockResponse nonStream(JsonObject body) {
            JsonArray messages = body.getAsJsonArray("messages");
            String system = string(messages.get(0).getAsJsonObject(), "content"), input = string(
                    messages.get(messages.size() - 1).getAsJsonObject(), "content");
            if (!system.startsWith(com.minion.core.agent.StopGate.SYSTEM)) return completion("");
            JsonObject data = JsonParser.parseString(input).getAsJsonObject(), facts = data.getAsJsonObject("facts");
            boolean tools = facts.has("toolsUsed") && facts.get("toolsUsed").getAsBoolean();
            boolean structured = facts.has("structured") && facts.get("structured").getAsBoolean();
            JsonObject decision = new JsonObject();
            for (String key : new String[]{"taskId", "ticket", "version"}) decision.add(key, data.get(key));
            decision.addProperty("status", com.minion.core.agent.LegacyStopFixtures.status(
                    data.get("candidate").getAsString(), tools, structured));
            decision.addProperty("kind", tools || structured ? "task" : "answer");
            decision.addProperty("reason", "回环假模型核验");
            decision.addProperty("nextStep", "交付");
            JsonArray evidence = new JsonArray();
            evidence.add("reply");
            decision.add("evidence", evidence);
            reviews.incrementAndGet();
            return completion(decision.toString());
        }

        /** 一次普通的非流式补全应答 */
        private static MockResponse completion(String content) {
            JsonObject message = new JsonObject(), choice = new JsonObject(), root = new JsonObject();
            JsonArray choices = new JsonArray();
            message.addProperty("content", content);
            choice.add("message", message);
            choice.addProperty("finish_reason", "stop");
            choices.add(choice);
            root.add("choices", choices);
            return new MockResponse().setHeader("Content-Type", "application/json").setBody(root.toString());
        }

        private static MockResponse calls(String id, String name, String arguments) {
            JsonObject call = new JsonObject();
            call.addProperty("index", 0);
            call.addProperty("id", id);
            call.addProperty("type", "function");
            JsonObject function = new JsonObject();
            function.addProperty("name", name);
            function.addProperty("arguments", arguments);
            call.add("function", function);
            JsonArray toolCalls = new JsonArray();
            toolCalls.add(call);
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

        private static String string(JsonObject object, String key) {
            return object != null && object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
        }
    }

    /** home 当 jar 目录：配置 + 指向回环假模型的 model.json（密钥是占位，不出本机） */
    private Path home(MockWebServer server) throws Exception {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
        Files.write(home.resolve("model.json"), ("{\"models\":[{\"displayName\":\"回环假模型\","
                + "\"url\":\"" + server.url("/chat/completions") + "\",\"apiKey\":\"test\","
                + "\"modelName\":\"loopback-model\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"回环假模型\",\"defaultModelName\":\"回环假模型\"}").getBytes(StandardCharsets.UTF_8));
        return home;
    }

    private static List<JsonObject> frames(String output) {
        List<JsonObject> frames = new ArrayList<JsonObject>();
        for (String line : output.split("\r?\n")) {
            if (line.trim().isEmpty()) continue;
            try { frames.add(JsonParser.parseString(line).getAsJsonObject()); }
            catch (RuntimeException notJson) { fail("stdout 出现非协议行: " + line); }
        }
        return frames;
    }

    private static List<JsonObject> ofType(List<JsonObject> frames, String type) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject frame : frames) if (type.equals(string(frame, "type"))) out.add(frame);
        return out;
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : null;
    }

    private static String itemId(JsonObject frame, String content) {
        for (JsonElement element : frame.getAsJsonObject("snapshot").getAsJsonArray("items")) {
            JsonObject item = element.getAsJsonObject();
            if (content.equals(string(item, "content"))) return string(item, "id");
        }
        return null;
    }

    /** 这一帧在输出里排第几（按对象同一性比，不靠 JsonObject 的 equals） */
    private static int position(List<JsonObject> frames, JsonObject frame) {
        for (int i = 0; i < frames.size(); i++) if (frames.get(i) == frame) return i;
        return -1;
    }

    @Test public void aCommittedListReachesTheSdkHostAsAVersionedFrameBeforeTheResult() throws Exception {
        FakeModel model = new FakeModel();
        MockWebServer server = new MockWebServer();
        server.setDispatcher(model);
        server.start();
        Path home = home(server), work = tmp.newFolder("work-p").toPath();
        String previousDir = System.getProperty("user.dir");
        ByteArrayOutputStream captured = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        int exit;
        try {
            System.setProperty("user.dir", work.toString());
            System.setErr(new PrintStream(errors, true, "UTF-8"));
            exit = new HeadlessRunner(MinionCli.parse(new String[]{"-p", ROOT_MARK + " 建一个两步清单并做完",
                    "--output-format", "stream-json", "--permission-mode", "bypassPermissions", "--bare"}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
        } finally {
            System.setErr(originalErr);
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
        String output = captured.toString("UTF-8"), stderr = errors.toString("UTF-8");
        List<JsonObject> frames = frames(output);
        List<JsonObject> todos = ofType(frames, "todo_updated"), results = ofType(frames, "result");

        assertEquals(output + stderr, 1, results.size());
        String subtype = string(results.get(0), "subtype");
        assertEquals(output + stderr + " subtype=" + subtype, "success", subtype);
        assertEquals("任务做完，退出码 0", 0, exit);
        assertEquals("两次提交各一帧\n" + output, 2, todos.size());
        assertEquals(output, 3, model.streamRequests.get());

        JsonObject first = todos.get(0), second = todos.get(1);
        assertEquals(1, first.get("protocolVersion").getAsInt());
        assertEquals("todo_updated", string(first, "kind"));
        assertEquals("current", string(first, "reconciliation_state"));
        assertEquals(1, first.get("list_version").getAsLong());
        assertEquals(2, first.getAsJsonObject("snapshot").getAsJsonArray("items").size());
        assertEquals(1, first.getAsJsonObject("snapshot").get("completed").getAsInt());
        assertTrue(string(first, "summary"), string(first, "summary").contains("1/2 完成"));
        assertTrue(first.getAsJsonArray("change_set").toString(), first.getAsJsonArray("change_set").toString().contains("add "));

        assertEquals(2, second.get("list_version").getAsLong());
        assertEquals("乙也做完了", string(second, "update_reason"));
        assertEquals(2, second.getAsJsonObject("snapshot").get("completed").getAsInt());
        String changes = second.getAsJsonArray("change_set").toString();
        assertTrue(changes, changes.contains("status ") && changes.contains("completed"));
        assertNotNull(string(first, "session_id"));
        assertEquals("两次快照里「乙」是同一项", itemId(first, "乙"), itemId(second, "乙"));
        assertEquals("帧里的会话就是这一次运行的会话", string(results.get(0), "session_id"), string(first, "session_id"));
        assertEquals("帧里的会话 ID 和 result 里的一致", string(results.get(0), "session_id"), string(second, "session_id"));
        assertEquals("两次提交之间任务修订没变", first.get("revision").getAsLong(), second.get("revision").getAsLong());
        assertTrue("两帧 todo_updated 都排在 result 之前（宿主读到 result 时清单已经是最终的）",
                position(frames, second) < position(frames, results.get(0)));
    }
}
