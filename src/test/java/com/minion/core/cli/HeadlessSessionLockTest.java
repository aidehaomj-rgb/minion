package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.storage.SessionCleanup;
import com.minion.core.storage.SessionLock;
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
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 无界面回合进行中，会话由活跃锁保护着：另一个进程的过期清理删不掉它；跑完以后锁释放。本机脚本化的协议模拟，不是内网模型的验收。 */
public class HeadlessSessionLockTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /**
     * 脚本化模型：第一个主请求到来时（回合正跑到一半）在模拟服务器的线程上做一次「另一个进程的清理」，
     * 然后照常读一次 a.txt、作答；结束核验是独立请求，按 StopGate.parse 的要求回执。
     */
    private static final class ProbingModel extends Dispatcher {
        final Path sessionDir;
        final AtomicBoolean probed = new AtomicBoolean(false);
        final AtomicInteger cleanedDuringRun = new AtomicInteger(-1);
        final AtomicBoolean heldDuringRun = new AtomicBoolean(false);
        final AtomicReference<String> sessionId = new AtomicReference<String>();
        final AtomicReference<Throwable> probeFailure = new AtomicReference<Throwable>();

        ProbingModel(Path sessionDir) { this.sessionDir = sessionDir; }

        @Override public MockResponse dispatch(RecordedRequest request) {
            JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();
            JsonArray messages = body.getAsJsonArray("messages");
            if (text(messages.get(0).getAsJsonObject()).startsWith(com.minion.core.agent.StopGate.SYSTEM)) {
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
                return assistant(answer.toString());
            }
            if (probed.compareAndSet(false, true)) {
                try { cleanupAsAnotherProcessDuringRun(); }
                catch (Throwable problem) { probeFailure.set(problem); }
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
            String stream = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":10}}\n\ndata: [DONE]\n\n";
            return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(stream);
        }

        /** 把这个会话的落盘文件时间拨到 10 天前（模拟它早就没写过），再按另一个进程的口径清理：保护名单里没有它。 */
        private void cleanupAsAnotherProcessDuringRun() throws Exception {
            List<String> ids = sessionIds(sessionDir);
            assertEquals("此时无界面会话目录里只有一个会话: " + ids, 1, ids.size());
            String id = ids.get(0);
            sessionId.set(id);
            heldDuringRun.set(SessionLock.isHeld(sessionDir, id));
            FileTime old = FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(10));
            Path events = sessionDir.resolve(".events").resolve(id);
            if (Files.isDirectory(events))
                try (DirectoryStream<Path> evs = Files.newDirectoryStream(events, "*.json")) {
                    for (Path ev : evs) Files.setLastModifiedTime(ev, old);
                }
            for (Path file : new Path[]{sessionDir.resolve(id + ".json"), sessionDir.resolve(id + ".queue.json")})
                if (Files.exists(file)) Files.setLastModifiedTime(file, old);
            cleanedDuringRun.set(SessionCleanup.cleanup(sessionDir, 7, Collections.<String>emptySet(),
                    System.currentTimeMillis()));
        }

        private static MockResponse assistant(String content) {
            JsonObject message = new JsonObject();
            message.addProperty("role", "assistant");
            message.addProperty("content", content);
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

        private static String text(JsonObject message) {
            return message.has("content") && message.get("content").isJsonPrimitive() ? message.get("content").getAsString() : "";
        }

        private static String role(JsonObject message) {
            return message.has("role") && message.get("role").isJsonPrimitive() ? message.get("role").getAsString() : "";
        }
    }

    private static List<String> sessionIds(Path dir) throws Exception {
        List<String> ids = new ArrayList<String>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!name.startsWith(".") && !name.endsWith(".queue.json")) ids.add(name.substring(0, name.length() - 5));
            }
        }
        return ids;
    }

    @Test public void anActiveHeadlessSessionSurvivesAnotherProcessCleanupAndReleasesTheLockOnExit() throws Exception {
        MockWebServer server = new MockWebServer();
        Path home = tmp.newFolder("home").toPath();
        Path work = tmp.newFolder("work").toPath();
        Path sessionDir = work.resolve(".minion").resolve("headless-sessions");
        ProbingModel model = new ProbingModel(sessionDir);
        server.setDispatcher(model);
        server.start();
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
            assertEquals("回合应以 0 退出；输出：\n" + output + "；探测异常：" + model.probeFailure.get(), 0, exit);
            assertNull("回合进行中的清理探测自己出了错", model.probeFailure.get());
            assertTrue(model.probed.get());
            assertEquals("无界面回合进行中，另一个进程的清理不该删掉它正在用的会话", 0, model.cleanedDuringRun.get());
            assertEquals("回合跑完会话还在", 1, sessionIds(sessionDir).size());
            assertTrue("回合进行中，无界面会话由本次运行持有活跃锁", model.heldDuringRun.get());
            assertFalse("跑完以后释放（进程还活着的时候别的会话才能用）",
                    SessionLock.isHeld(sessionDir, model.sessionId.get()));
        } finally {
            System.setProperty("user.dir", previous);
            server.shutdown();
        }
    }
}
