package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.SessionTrace;
import com.minion.core.agent.TraceTimeline;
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

/** W18：无界面单次执行（minion -p）同样落任务时间轴，和界面是同一份格式；trace.enabled=false 时一个文件都不建 */
public class HeadlessTraceWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PROMPT = "把这句话原样回复：归档制度已下发";

    private static MockResponse sse(String content) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", content);
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    /** 本地假模型：每次请求直接收尾 */
    private static MockWebServer model(List<String> bodies) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                return sse("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            }
        });
        server.start();
        return server;
    }

    private static void prepareHome(Path home, String url, String config) throws Exception {
        Files.write(home.resolve("config.properties"), ("model.thinking=false\n" + config).getBytes(StandardCharsets.UTF_8));
        String modelJson = "{\"models\":[{\"displayName\":\"内网配置\",\"url\":\"" + url
                + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\",\"thinking\":false,"
                + "\"maxOutputTokens\":4096,\"maxContextTokens\":65536,\"compressThreshold\":0.8,"
                + "\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"内网配置\",\"defaultModelName\":\"内网配置\"}";
        Files.write(home.resolve("model.json"), modelJson.getBytes(StandardCharsets.UTF_8));
    }

    private static int run(Path home) throws Exception {
        String[] argv = {"-p", PROMPT, "--output-format", "json", "--bare"};
        return new HeadlessRunner(MinionCli.parse(argv), home,
                new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true)).run();
    }

    @Test public void aHeadlessTaskLeavesACompleteTraceAndTheSwitchTurnsItOff() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        String previousDir = System.getProperty("user.dir");
        try {
            System.setProperty("user.dir", work.toString());

            List<String> on = new ArrayList<String>();
            MockWebServer onServer = model(on);
            prepareHome(tmp.newFolder("home-on").toPath(), onServer.url("/chat/completions").toString(), "");
            try {
                assertEquals(0, run(tmp.getRoot().toPath().resolve("home-on")));
                Path traces = work.resolve(SessionTrace.DIR);
                java.io.File[] files = traces.toFile().listFiles();
                assertNotNull(traces.toString(), files);
                assertEquals("一个会话一个文件", 1, files.length);
                TraceTimeline.Run task = TraceTimeline.read(files[0].toPath()).last();
                assertTrue("任务有始有终：" + new String(Files.readAllBytes(files[0].toPath()), StandardCharsets.UTF_8), task.ended);
                assertTrue("用户原话进了时间轴", task.prompt.contains("归档制度已下发"));
                assertEquals(1, task.rounds.size());
                assertEquals("stop", task.rounds.get(0).finish);
                assertTrue("默认开着缓存打破检测：每一轮都有 KV 前缀结论", task.rounds.get(0).prefixTracked);
                assertFalse("时间轴里要有 StopGate 的判定", task.stops.isEmpty());
                assertEquals("completed", task.stops.get(task.stops.size() - 1).status);
            } finally { onServer.shutdown(); }

            Path offWork = tmp.newFolder("work-off").toPath();
            System.setProperty("user.dir", offWork.toString());
            List<String> off = new ArrayList<String>();
            MockWebServer offServer = model(off);
            prepareHome(tmp.newFolder("home-off").toPath(), offServer.url("/chat/completions").toString(), "trace.enabled=false\n");
            try {
                assertEquals(0, run(tmp.getRoot().toPath().resolve("home-off")));
                assertFalse("trace.enabled=false：任务照常跑完，但不建时间轴", Files.exists(offWork.resolve(SessionTrace.DIR)));
                assertEquals(on.size(), off.size());
            } finally { offServer.shutdown(); }
        } finally {
            System.setProperty("user.dir", previousDir);
        }
    }
}
