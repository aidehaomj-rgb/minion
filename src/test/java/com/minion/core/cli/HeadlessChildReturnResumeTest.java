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
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * WP13 §6.6-14（CLI / SDK 入口）：无界面两个运行面对「子 Agent 返回时主 Agent 空闲」的处理。
 * 入口是真实的 HeadlessRunner（stream-json SDK 双向模式、单次 -p），模型是本机回环上的脚本服务（MockWebServer，
 * 不出本机、不用真实密钥）：主 Agent 派发一个后台子 Agent 后响应流连着断开、停在 stream_incomplete；子 Agent 的请求卡在闸上，
 * 由测试放行。等事件靠帧计数和闸门，不靠计时。
 */
public class HeadlessChildReturnResumeTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String ROOT_MARK = "ROOT-PROMPT", NOTICE = "[后台子Agent返回]", USAGE =
            "{\"prompt_tokens\":30,\"completion_tokens\":12}";
    private static final Pattern CHILD_ID = Pattern.compile("childId=([A-Za-z0-9._-]+)");

    /** 本地假模型：主 Agent 的请求按对话里的状态回答（派发 → 断流 → 复核 → 收尾），子 Agent 的请求卡在闸上 */
    private static final class FakeModel extends Dispatcher {
        /** 子 Agent 的请求卡在这里，测试放行 */
        final CountDownLatch release = new CountDownLatch(1);
        /** 子 Agent 的第一次模型请求已经到了假模型这边 */
        final CountDownLatch childInFlight = new CountDownLatch(1);
        final AtomicInteger rootRequests = new AtomicInteger(), childRequests = new AtomicInteger(), truncated = new AtomicInteger();
        final AtomicInteger reviews = new AtomicInteger();
        final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());

        FakeModel() { }

        @Override public MockResponse dispatch(RecordedRequest request) {
            String text = request.getBody().readUtf8();
            bodies.add(text);
            JsonObject body = JsonParser.parseString(text).getAsJsonObject();
            if (body.has("stream") && !body.get("stream").getAsBoolean()) return nonStream(body);
            boolean root = false, dispatched = false, noticed = false, reviewed = false;
            String childId = null;
            for (JsonElement element : body.getAsJsonArray("messages")) {
                JsonObject message = element.getAsJsonObject();
                String role = string(message, "role"), content = string(message, "content");
                if (content.contains(ROOT_MARK)) root = true;
                Matcher id = CHILD_ID.matcher(content);
                if ("tool".equals(role) && id.find()) { dispatched = true; if (childId == null) childId = id.group(1); }
                if (content.contains(NOTICE)) { noticed = true; if (id.find()) childId = id.group(1); }
                if (isReviewCall(message)) reviewed = true;
            }
            if (!root) return childReply();
            rootRequests.incrementAndGet();
            if (!dispatched) return calls(new String[]{next(), "task",
                    "{\"description\":\"调研并给出结论\",\"mode\":\"explore\",\"run_in_background\":true}"});
            if (!noticed) {
                // 响应流在收到完成信号前断开（没有 finish_reason、没有 [DONE]）：主 Agent 连着 4 次后停在 stream_incomplete
                truncated.incrementAndGet();
                return new MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"只收到半截\"}}]}\n\n");
            }
            if (!reviewed) return calls(new String[]{next(), "AgentControl",
                    "{\"action\":\"review\",\"childId\":\"" + childId + "\",\"note\":\"已核对子任务结论\"}"});
            return text("续接后已复核，全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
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
            decision.addProperty("status", facts.has("child") ? "completed"
                    : com.minion.core.agent.LegacyStopFixtures.status(data.get("candidate").getAsString(), tools, structured));
            decision.addProperty("kind", tools || structured ? "task" : "answer");
            decision.addProperty("reason", "回环假模型核验");
            decision.addProperty("nextStep", "交付");
            JsonArray evidence = new JsonArray();
            evidence.add("reply");
            for (JsonElement item : data.getAsJsonArray("receipts")) {
                JsonObject receipt = item.getAsJsonObject();
                if (receipt.get("ok").getAsBoolean()) { evidence.add(receipt.get("ref")); break; }
            }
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

        /** 子 Agent：卡在闸上；被中断（进程收尾）时按出错结束 */
        private MockResponse childReply() {
            childRequests.incrementAndGet();
            childInFlight.countDown();
            try { release.await(60, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new MockResponse().setResponseCode(500);
            }
            return text("子任务结论：已核对。" + AgentLoop.TASK_COMPLETE_MARKER);
        }

        /** 这条 assistant 消息里的工具调用是不是复核 */
        private static boolean isReviewCall(JsonObject message) {
            if (!message.has("tool_calls") || !message.get("tool_calls").isJsonArray()) return false;
            for (JsonElement call : message.getAsJsonArray("tool_calls")) {
                JsonObject function = call.getAsJsonObject().getAsJsonObject("function");
                if (function == null) continue;
                if ("AgentControl".equals(string(function, "name")) && string(function, "arguments").contains("\"review\""))
                    return true;
            }
            return false;
        }

        private int ids;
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

        private static String string(JsonObject object, String key) {
            return object != null && object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
        }
    }

    private static MockWebServer server(FakeModel model) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(model);
        server.start();
        return server;
    }

    /** home 当 jar 目录：配置（可带 agent.resumeOnChildReturn=true）+ 指向回环假模型的 model.json */
    private Path home(MockWebServer server, String extraConfig) throws Exception {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), ("model.thinking=false\n" + extraConfig).getBytes(StandardCharsets.UTF_8));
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

    private static List<String> states(List<JsonObject> frames) {
        List<String> out = new ArrayList<String>();
        for (JsonObject frame : frames)
            if ("system".equals(string(frame, "type")) && frame.has("state")) out.add(string(frame, "state"));
        return out;
    }

    /** 连着重复的状态并成一次（协议层和回合各报一次 running，看的是状态怎么变） */
    private static List<String> collapsed(List<String> states) {
        List<String> out = new ArrayList<String>();
        for (String state : states) if (out.isEmpty() || !out.get(out.size() - 1).equals(state)) out.add(state);
        return out;
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : null;
    }

    /** 主 Agent 的请求正文（按先后）；对话里的用户消息条数；正文里通知出现几次 */
    private static List<String> rootBodies(FakeModel model) {
        List<String> out = new ArrayList<String>();
        synchronized (model.bodies) { for (String body : model.bodies) if (body.contains(ROOT_MARK)) out.add(body); }
        return out;
    }

    /** 对话里用户自己发的那条消息（ROOT-PROMPT 开头）出现几次：项目上下文、尾部动态控制、控制消息都不算 */
    private static int userMessages(String body) {
        int count = 0;
        for (JsonElement element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages"))
            if ("user".equals(string(element.getAsJsonObject(), "role"))
                    && string(element.getAsJsonObject(), "content").startsWith(ROOT_MARK)) count++;
        return count;
    }

    /** 这次请求的历史里有没有 AgentControl review 调用 */
    private static boolean hasReviewCall(String body) {
        for (JsonElement element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages"))
            if (FakeModel.isReviewCall(element.getAsJsonObject())) return true;
        return false;
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) count++;
        return count;
    }

    private static void waitForCount(ByteArrayOutputStream output, String needle, int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline) {
            if (occurrences(output.toString("UTF-8"), needle) >= expected) return;
            Thread.sleep(20);
        }
        fail("超时：没等到 " + expected + " 个 " + needle + "：" + output.toString("UTF-8"));
    }

    /** 等进程里不再有子 Agent 的执行线程（单次运行已返回、子 Agent 被收尾之后） */
    private static void awaitNoChildThread() throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline) {
            boolean alive = false;
            for (Map.Entry<Thread, StackTraceElement[]> stack : Thread.getAllStackTraces().entrySet())
                for (StackTraceElement frame : stack.getValue())
                    if (frame.getClassName().endsWith(".SubAgentLoop")) { alive = true; break; }
            if (!alive) return;
            Thread.sleep(20);
        }
        fail("子 Agent 的执行线程没有结束");
    }

    /** SDK 双向模式：开关打开（配置里 opt-in）。主回合因断流停下后子 Agent 才返回 → 续接轮排在跑用户回合的同一个队列上：
     *  宿主看到 running → result(stream_incomplete) → idle → running → result(success) → idle，不需要再发 user 帧。 */
    @Test public void sdkDuplexResumesAnIdleSessionOnItsTurnQueueWhenAChildReturns() throws Exception {
        FakeModel model = new FakeModel();
        MockWebServer server = server(model);
        Path home = home(server, "agent.resumeOnChildReturn=true\n"), work = tmp.newFolder("work-sdk").toPath();
        InputStream originalIn = System.in;
        String previousDir = System.getProperty("user.dir");
        SdkDuplexTest.ScriptedStdin in = new SdkDuplexTest.ScriptedStdin();
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        AtomicReference<Throwable> driverFailure = new AtomicReference<Throwable>();
        try {
            System.setIn(in);
            System.setProperty("user.dir", work.toString());
            Thread driver = new Thread(() -> {
                try {
                    in.send("{\"type\":\"initialize\",\"protocolVersion\":1}");
                    in.send("{\"type\":\"user\",\"content\":\"" + ROOT_MARK + " 调研并给结论\"}");
                    waitForCount(captured, "\"subtype\":\"stream_incomplete\"", 1);
                    assertEquals("主回合停下时子 Agent 已经在跑", 0, model.childInFlight.getCount());
                    model.release.countDown();                       // 子 Agent 这才返回
                    waitForCount(captured, "\"type\":\"result\"", 2);
                } catch (Throwable failure) {
                    driverFailure.set(failure);
                } finally {
                    in.finish();                                       // 宿主断开
                }
            }, "wp13-sdk-driver");
            driver.start();
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{
                    "--input-format", "stream-json", "--output-format", "stream-json", "--bare"}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
            driver.join(30000);
            String output = captured.toString("UTF-8");
            assertFalse("驱动线程要结束", driver.isAlive());
            if (driverFailure.get() != null) throw new AssertionError(output, driverFailure.get());
            assertEquals(output, 0, exit);

            List<JsonObject> results = ofType(frames(output), "result");
            assertEquals(output, 2, results.size());
            assertEquals("stream_incomplete", string(results.get(0), "subtype"));
            assertTrue("断流停下的一轮按出错报", results.get(0).get("is_error").getAsBoolean());
            assertEquals("success", string(results.get(1), "subtype"));
            assertFalse("续接的一轮正常完成", results.get(1).get("is_error").getAsBoolean());
            assertEquals("两轮之间回到过空闲，续接又报了一次运行：同一会话串行，不并发",
                    Arrays.asList("idle", "running", "idle", "running", "idle"), collapsed(states(frames(output))));

            List<String> bodies = rootBodies(model);
            assertEquals("派发 1 次 + 断流 4 次 + 续接（复核一次、收尾一次）" + bodies.size(), 7, bodies.size());
            assertEquals(4, model.truncated.get());
            assertEquals("续接的第一步带着子 Agent 的返回通知和续接说明", true,
                    occurrences(bodies.get(5), NOTICE) == 1 && bodies.get(5).contains("系统续接"));
            int noticeAt = bodies.get(5).indexOf(NOTICE);
            assertTrue("子 Agent 正常返回待复核（不是失败）：" + bodies.get(5).substring(Math.max(0, noticeAt), Math.min(bodies.get(5).length(), noticeAt + 900)),
                    bodies.get(5).contains("状态=returned_needs_review"));
            assertEquals("通知只注入一次", 1, occurrences(bodies.get(6), NOTICE));
            assertTrue("复核过了", hasReviewCall(bodies.get(6)));
            for (String body : bodies.subList(5, 7))
                assertEquals("续接不重放用户指令：对话里仍只有一条用户消息", 1, userMessages(body));
            assertEquals(1, model.childRequests.get());
            assertTrue("子 Agent 的结束核验走的是假模型：" + model.reviews.get(), model.reviews.get() >= 1);
        } finally {
            model.release.countDown();
            System.setIn(originalIn);
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    /** 单次运行（-p）：开关即使打开也不会自己续开模型轮。主回合因断流停下、子 Agent 还在跑 → 结果帧 stream_incomplete、退出码 1，
     *  另有一帧 capability_limit 明说还有子 Agent 没返回；子 Agent 之后返回也不会多一次主 Agent 请求。 */
    @Test public void singleRunWithAChildStillRunningSaysSoAndNeverResumes() throws Exception {
        FakeModel model = new FakeModel();
        MockWebServer server = server(model);
        Path home = home(server, "agent.resumeOnChildReturn=true\n"), work = tmp.newFolder("work-p-paused").toPath();
        String previousDir = System.getProperty("user.dir");
        ByteArrayOutputStream captured = new ByteArrayOutputStream(), errors = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        int exit;
        try {
            System.setProperty("user.dir", work.toString());
            System.setErr(new PrintStream(errors, true, "UTF-8"));
            exit = new HeadlessRunner(MinionCli.parse(new String[]{"-p", ROOT_MARK + " 调研并给结论",
                    "--output-format", "stream-json", "--permission-mode", "bypassPermissions", "--bare"}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
        } finally {
            System.setErr(originalErr);
            System.setProperty("user.dir", previousDir);
        }
        String output = captured.toString("UTF-8"), stderr = errors.toString("UTF-8");
        try {
            List<JsonObject> results = ofType(frames(output), "result");
            assertEquals(output, 1, results.size());
            assertEquals("stream_incomplete", string(results.get(0), "subtype"));
            assertEquals("断流停下的一轮退出码不是 0", 1, exit);
            List<JsonObject> limits = new ArrayList<JsonObject>();
            for (JsonObject frame : ofType(frames(output), "system"))
                if ("capability_limit".equals(string(frame, "subtype"))) limits.add(frame);
            assertEquals("能力限制要明确输出一帧：" + output, 1, limits.size());
            String message = string(limits.get(0), "message");
            assertTrue(message, message.contains("单次运行（-p）到此结束") && message.contains("还有 1 个后台子 Agent 没返回")
                    && message.contains("不算完成") && message.contains("-c"));
            assertTrue("stderr 也要说：" + stderr, stderr.contains("[minion] 能力限制：单次运行（-p）到此结束"));
            int limitAt = -1, resultAt = -1;
            List<JsonObject> all = frames(output);
            for (int i = 0; i < all.size(); i++) {
                if ("capability_limit".equals(string(all.get(i), "subtype"))) limitAt = i;
                if (resultAt < 0 && "result".equals(string(all.get(i), "type"))) resultAt = i;
            }
            assertTrue("能力限制要在 result 之前说（宿主常常读到 result 就不读了）：" + output, limitAt >= 0 && limitAt < resultAt);
            assertEquals("派发 1 次 + 断流 4 次", 5, model.rootRequests.get());

            model.release.countDown();                                 // 子 Agent 这才返回：单次运行已经结束，不能有人去处理它
            awaitNoChildThread();
            assertEquals("没有续接：主 Agent 的请求数不变" + rootBodies(model).size(), 5, model.rootRequests.get());
            assertFalse("单次运行不会自己报一次「回到空闲再续接」", output.contains("\"state\":\"running\",\"session_id\"")
                    && occurrences(output, "\"state\":\"running\"") > 1);
        } finally {
            model.release.countDown();
            server.shutdown();
        }
    }
}
