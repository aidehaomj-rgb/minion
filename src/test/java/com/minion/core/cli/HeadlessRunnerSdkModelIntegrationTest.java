package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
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
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Real headless SDK duplex assembly against an offline local model; no external network. */
public class HeadlessRunnerSdkModelIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void setModelChangesTheNextHttpRequestAndDurableSession() throws Exception {
        MockWebServer server = new MockWebServer();
        List<String> bodies = Collections.synchronizedList(new ArrayList<String>());
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                return reply("已完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            }
        });
        server.start();
        Path home = tmp.newFolder("home").toPath(), work = tmp.newFolder("work").toPath();
        Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
        String modelJson = "{\"models\":[{\"displayName\":\"命名内网配置\","
                + "\"url\":\"" + server.url("/chat/completions") + "\",\"apiKey\":\"test\","
                + "\"modelName\":\"intranet-model\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"命名内网配置\",\"defaultModelName\":\"命名内网配置\"}";
        Files.write(home.resolve("model.json"), modelJson.getBytes(StandardCharsets.UTF_8));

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
                    in.send("{\"type\":\"user\",\"content\":\"BEFORE-MODEL-SWITCH\"}");
                    waitForCount(captured, "\"type\":\"result\"", 1);
                    in.send("{\"type\":\"control_request\",\"request_id\":\"switch-1\","
                            + "\"subtype\":\"set_model\",\"model\":\"switched-intranet-model\"}");
                    waitForCount(captured, "\"request_id\":\"switch-1\"", 1);
                    in.send("{\"type\":\"user\",\"content\":\"AFTER-MODEL-SWITCH\"}");
                    waitForCount(captured, "\"type\":\"result\"", 2);
                } catch (Throwable failure) {
                    driverFailure.set(failure);
                } finally {
                    in.finish();
                }
            }, "sdk-model-test-driver");
            driver.start();
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{
                    "--input-format", "stream-json", "--output-format", "stream-json", "--bare"}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
            driver.join(10000);
            assertFalse("SDK driver must finish", driver.isAlive());
            if (driverFailure.get() != null) throw new AssertionError("SDK driver failed: " + captured.toString("UTF-8"), driverFailure.get());
            assertEquals(captured.toString("UTF-8"), 0, exit);
            assertTrue(captured.toString("UTF-8").contains("\"subtype\":\"success\""));

            assertEquals("one request before and one after set_model", 2, bodies.size());
            assertEquals("intranet-model", model(bodies.get(0)));
            assertEquals("switched-intranet-model", model(bodies.get(1)));
            assertTrue(bodies.get(0).contains("BEFORE-MODEL-SWITCH"));
            assertTrue(bodies.get(1).contains("AFTER-MODEL-SWITCH"));
            assertTrue("next request retains durable conversation", bodies.get(1).contains("BEFORE-MODEL-SWITCH"));

            String sessionId = firstSessionId(captured.toString("UTF-8"));
            Session saved = HeadlessSessions.store(work).load(sessionId);
            assertEquals("switched-intranet-model", saved.modelName);
            assertEquals("命名内网配置", saved.modelDisplayName);

            ByteArrayOutputStream resumedOutput = new ByteArrayOutputStream();
            int resumedExit = new HeadlessRunner(MinionCli.parse(new String[]{
                    "-p", "-c", "AFTER-PROCESS-RESTART", "--output-format", "stream-json", "--bare"}),
                    home, new StreamJsonProtocol(new PrintStream(resumedOutput, true, "UTF-8"), true)).run();
            assertEquals(resumedOutput.toString("UTF-8"), 0, resumedExit);
            assertEquals("resume sends a third request", 3, bodies.size());
            assertEquals("named endpoint config must not restore its old modelName",
                    "switched-intranet-model", model(bodies.get(2)));
            assertTrue(bodies.get(2).contains("AFTER-PROCESS-RESTART"));
            assertTrue(bodies.get(2).contains("BEFORE-MODEL-SWITCH"));
        } finally {
            System.setIn(originalIn);
            System.setProperty("user.dir", previousDir);
            server.shutdown();
        }
    }

    private static String model(String body) {
        return JsonParser.parseString(body).getAsJsonObject().get("model").getAsString();
    }

    private static String firstSessionId(String output) {
        for (String line : output.split("\\r?\\n")) {
            if (line.trim().isEmpty()) continue;
            JsonObject event = JsonParser.parseString(line).getAsJsonObject();
            if (event.has("session_id")) return event.get("session_id").getAsString();
        }
        fail("missing session_id in SDK output: " + output);
        return null;
    }

    private static void waitForCount(ByteArrayOutputStream output, String needle, int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline) {
            String text = output.toString("UTF-8");
            int count = 0, at = 0;
            while ((at = text.indexOf(needle, at)) >= 0) { count++; at += needle.length(); }
            if (count >= expected) return;
            Thread.sleep(20);
        }
        fail("timed out waiting for " + expected + " occurrences of " + needle + ": " + output.toString("UTF-8"));
    }

    private static MockResponse reply(String content) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", content);
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\n"
                + "data: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }
}
