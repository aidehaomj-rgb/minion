package com.minion.core.cli;

import com.google.gson.JsonArray;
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
 * WP21 §10.2（SDK 入口）：单次 -p 的 result 帧附上统一出口记录。宿主读到 result 就知道这一轮是「等用户」
 * 「已完成」还是别的——只加字段，原有字段（subtype / session_id / duration_ms / num_turns / is_error）和取值不变。
 * 入口是真实的 HeadlessRunner（AgentLoop → 统一出口 → StreamJsonProtocol 整条接线都是真的），
 * 模型是本机回环上的脚本服务（MockWebServer，不出本机、不用真实密钥）。
 */
public class HeadlessResultFrameTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String ROOT_MARK = "ROOT-PROMPT", USAGE =
            "{\"prompt_tokens\":30,\"completion_tokens\":12}";

    /** 回环脚本模型：主 Agent 的流式请求一律回同一段文本；结束核验按 LegacyStopFixtures 回答；别的侧路请求给空结果 */
    private static final class ScriptedModel extends Dispatcher {
        private final String reply;
        final AtomicInteger streams = new AtomicInteger();

        ScriptedModel(String reply) { this.reply = reply; }

        @Override public MockResponse dispatch(RecordedRequest request) {
            String text = request.getBody().readUtf8();
            JsonObject body = JsonParser.parseString(text).getAsJsonObject();
            if (body.has("stream") && !body.get("stream").getAsBoolean()) return nonStream(body);
            if (!text.contains(ROOT_MARK)) return text("侧路请求，不参与。");
            streams.incrementAndGet();
            return text(reply);
        }

        private static MockResponse nonStream(JsonObject body) {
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
            return completion(decision.toString());
        }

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

        private static MockResponse text(String content) {
            JsonObject delta = new JsonObject();
            delta.addProperty("content", content);
            String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"stop\"}]}\n\n"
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

    private static final class Run {
        final int exit;
        final String stderr;
        final List<JsonObject> frames = new ArrayList<JsonObject>();

        Run(int exit, String output, String stderr) {
            this.exit = exit; this.stderr = stderr;
            for (String line : output.split("\r?\n")) {
                if (line.trim().isEmpty()) continue;
                try { frames.add(JsonParser.parseString(line).getAsJsonObject()); }
                catch (RuntimeException notJson) { fail("stdout 出现非协议行: " + line); }
            }
        }

        JsonObject only(String type) {
            JsonObject found = null;
            for (JsonObject frame : frames) if (type.equals(string(frame, "type"))) {
                assertNull("只应有一帧 " + type + "\n" + frames, found);
                found = frame;
            }
            assertNotNull("缺 " + type + " 帧", found);
            return found;
        }
    }

    /** 真实入口跑一次单次 -p（stream-json 输出）；模型每次都回 reply */
    private Run runOnce(String prompt, String reply) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new ScriptedModel(reply));
        server.start();
        Path home = home(server), work = tmp.newFolder("work").toPath();
        String previousDir = System.getProperty("user.dir");
        ByteArrayOutputStream captured = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setProperty("user.dir", work.toString());
            System.setErr(new PrintStream(errors, true, "UTF-8"));
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{"-p", prompt,
                    "--output-format", "stream-json", "--permission-mode", "bypassPermissions", "--bare"}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
            return new Run(exit, captured.toString("UTF-8"), errors.toString("UTF-8"));
        } finally {
            System.setErr(originalErr);
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : null;
    }

    /** 等用户而停下：subtype 还是原来的退出码，另外带出口记录；is_error 和退出码不变 */
    @Test public void aTurnThatStopsForTheUserSaysSoInTheResultFrame() throws Exception {
        Run run = runOnce(ROOT_MARK + " 核对资料", "请上传需要核对的证据材料文件。");
        JsonObject result = run.only("result");
        assertEquals(run.stderr, 1, run.exit);
        assertEquals("waiting_user", string(result, "subtype"));
        assertTrue(result.get("is_error").getAsBoolean());
        assertEquals("waiting_user", string(result, "terminal_state"));
        assertEquals("missing_input", string(result, "reason_code"));
        assertEquals("user_required", string(result, "resume_policy"));
        assertEquals("local_user_dependency", string(result, "decision_source"));
        assertNotNull(string(result, "session_id"));
        assertNotNull(string(result, "task_id"));
        assertTrue(string(result, "next_action"), string(result, "next_action").contains("等用户"));
        assertTrue("原因不带收尾时的固定前缀：" + string(result, "reason"),
                string(result, "reason").startsWith("回复明确要求用户提供"));
        assertTrue(result.get("duration_ms").getAsLong() >= 0);
        assertTrue(result.get("revision").getAsLong() > 0);
    }

    /** 正常完成：terminal_state = completed，不需要续接 */
    @Test public void aCompletedTurnIsMarkedCompletedWithNothingToResume() throws Exception {
        Run run = runOnce(ROOT_MARK + " 计算并回答",
                "两步都做完了。" + com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
        JsonObject result = run.only("result");
        assertEquals(run.stderr, 0, run.exit);
        assertEquals("success", string(result, "subtype"));
        assertFalse(result.get("is_error").getAsBoolean());
        assertEquals("completed", string(result, "terminal_state"));
        assertTrue("完成的来源：" + string(result, "reason_code"),
                "local_evidence".equals(string(result, "reason_code"))
                        || "normal_answer".equals(string(result, "reason_code"))
                        || "reviewer_completed".equals(string(result, "reason_code")));
        assertEquals("none", string(result, "resume_policy"));
        assertTrue(string(result, "next_action"), string(result, "next_action").contains("不续跑"));
    }

    /** 没有开始回合的运行（空 prompt）：result 帧和原来一样，没有出口字段 */
    @Test public void aRunThatNeverStartsKeepsThePlainResultFrame() throws Exception {
        Run run = runOnce("", "不应被请求。");
        JsonObject result = run.only("result");
        assertEquals(1, run.exit);
        assertEquals("error_empty_prompt", string(result, "subtype"));
        for (String field : new String[]{"subtype", "session_id", "duration_ms", "num_turns", "is_error"})
            assertTrue("原有字段 " + field, result.has(field));
        for (String field : new String[]{"terminal_state", "reason_code", "resume_policy", "next_action", "task_id"})
            assertFalse("没有出口记录就不带 " + field, result.has(field));
    }
}
