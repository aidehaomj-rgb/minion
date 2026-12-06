package com.minion.core.cli;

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

/** Two real HeadlessRunner assemblies against a local scripted model; no external network. */
public class HeadlessRunnerResumeIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void secondRunContinuesTheSameDurableSessionAndSendsItsHistory() throws Exception {
        MockWebServer server = new MockWebServer();
        List<String> bodies = new ArrayList<String>();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                return reply("已完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            }
        });
        server.start();
        Path home = tmp.newFolder("home").toPath(), work = tmp.newFolder("work").toPath();
        Files.write(home.resolve("config.properties"), ("model.url=" + server.url("/chat/completions")
                + "\nmodel.key=test\nmodel.name=intranet-model\nmodel.thinking=false\n")
                .getBytes(StandardCharsets.UTF_8));
        String previous = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        try {
            Run first = run(home, new String[]{"-p", "FIRST-UNIQUE-PROMPT", "--output-format", "stream-json"});
            assertEquals(first.events.toString(), 0, first.exit);
            Run second = run(home, new String[]{"-p", "-c", "SECOND-UNIQUE-PROMPT", "--output-format", "stream-json"});
            assertEquals(second.events.toString(), 0, second.exit);
            assertEquals(first.sessionId, second.sessionId);
            assertTrue(bodies.get(0).contains("FIRST-UNIQUE-PROMPT"));
            assertFalse(bodies.get(0).contains("SECOND-UNIQUE-PROMPT"));
            String resumedRequest = bodies.get(bodies.size() - 1);
            assertTrue(resumedRequest.contains("FIRST-UNIQUE-PROMPT"));
            assertTrue(resumedRequest.contains("SECOND-UNIQUE-PROMPT"));
            assertEquals("intranet-model", second.init.get("model").getAsString());
        } finally {
            System.setProperty("user.dir", previous);
            server.shutdown();
        }
    }

    private static Run run(Path home, String[] argv) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int exit = new HeadlessRunner(MinionCli.parse(argv), home,
                new StreamJsonProtocol(new PrintStream(bytes, true, "UTF-8"), true)).run();
        List<JsonObject> events = new ArrayList<JsonObject>();
        for (String line : bytes.toString("UTF-8").split("\r?\n"))
            if (!line.trim().isEmpty()) events.add(JsonParser.parseString(line).getAsJsonObject());
        Run run = new Run();
        run.exit = exit;
        run.events = events;
        run.init = events.get(0);
        run.sessionId = run.init.get("session_id").getAsString();
        return run;
    }

    private static MockResponse reply(String content) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", content);
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\n"
                + "data: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private static final class Run {
        int exit;
        String sessionId;
        JsonObject init;
        List<JsonObject> events;
    }
}
