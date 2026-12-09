package com.minion.core.cli;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.AgentLoop;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginLoader;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.security.ProjectTrustStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * SDK 双向模式里插件带出来的托管 MCP（2026-12-09 审计 P1 #17）：连上之后它的工具要进会话的注册表（模型看得到、调得动），
 * 这次运行返回之前要关停 MCP。对端是本机回环上的剧本服务器，不出网。
 */
public class HeadlessSdkMcpIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String TOOL = "headless_hello";

    /**
     * 回环上的剧本 MCP 服务器（Streamable HTTP）：只有一个工具 {@link #TOOL}；握手之后客户端会开一条 GET 事件流，
     * 这条流被客户端断掉的时刻记在 {@link #streamClosedByClient} 里（关停 MCP 的可观察点）
     */
    private static final class FakeMcp {
        final List<String> posts = new CopyOnWriteArrayList<String>();
        final CountDownLatch streamOpened = new CountDownLatch(1);
        volatile boolean streamClosedByClient;
        private HttpServer server;
        private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-mcp");
            t.setDaemon(true);
            return t;
        });

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"; }

        void start() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", this::handle);
            server.setExecutor(pool);
            server.start();
        }

        void stop() {
            streamClosedByClient = false;   // 停服务器也会断流：那不算客户端断的
            if (server != null) server.stop(0);
            pool.shutdownNow();
        }

        private void handle(HttpExchange ex) throws IOException {
            if ("GET".equals(ex.getRequestMethod())) {
                openStream(ex);
                return;
            }
            try {
                String body = read(ex.getRequestBody());
                posts.add(body);
                String reply = reply(body);
                if (reply == null) {
                    ex.sendResponseHeaders(202, -1);
                    return;
                }
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                if (body.contains("\"initialize\"")) ex.getResponseHeaders().set("Mcp-Session-Id", "s-1");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
            } finally {
                ex.close();
            }
        }

        /** 事件流一直开着，定期写一行注释：对端把它断掉时写入会抛 IOException */
        private void openStream(HttpExchange ex) throws IOException {
            try {
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                OutputStream os = ex.getResponseBody();
                os.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                streamOpened.countDown();
                while (true) {
                    Thread.sleep(100);
                    os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            } catch (IOException closed) {
                streamClosedByClient = true;
            } finally {
                try { ex.close(); } catch (RuntimeException ignored) { }
            }
        }

        private static String reply(String body) {
            String id = body.contains("\"id\":") ? body.substring(body.indexOf("\"id\":") + 5).split("[,}]", 2)[0].trim() : "0";
            if (body.contains("\"initialize\""))
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"2025-03-26\","
                        + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"fake\",\"version\":\"1\"}}}";
            if (body.contains("\"tools/list\""))
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[{\"name\":\"" + TOOL + "\","
                        + "\"description\":\"问候\",\"inputSchema\":{\"type\":\"object\",\"properties\":"
                        + "{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}}]}}";
            if (body.contains("\"tools/call\"")) {
                String text = "";
                try {
                    text = new JsonParser().parse(body).getAsJsonObject().getAsJsonObject("params")
                            .getAsJsonObject("arguments").get("text").getAsString();
                } catch (RuntimeException none) { /* 没带参数 */ }
                return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"content\":[{\"type\":\"text\","
                        + "\"text\":\"" + TOOL + ":" + text + "\"}],\"isError\":false}}";
            }
            return null;   // notifications/initialized 等通知
        }

        private static String read(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static MockResponse sse(JsonObject delta, String finish) {
        String body = "data: {\"choices\":[{\"delta\":" + delta + ",\"finish_reason\":\"" + finish + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    /** 本地假模型：第一次请求回一次对 MCP 工具的调用，之后收尾 */
    private static MockWebServer scriptedModel(List<String> bodies) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            volatile int requests;
            @Override public MockResponse dispatch(RecordedRequest request) {
                bodies.add(request.getBody().readUtf8());
                if (++requests > 1) {
                    JsonObject done = new JsonObject();
                    done.addProperty("content", "完成。" + AgentLoop.TASK_COMPLETE_MARKER);
                    return sse(done, "stop");
                }
                JsonObject call = new JsonObject();
                call.addProperty("index", 0);
                call.addProperty("id", "call-1");
                call.addProperty("type", "function");
                JsonObject function = new JsonObject();
                function.addProperty("name", TOOL);
                function.addProperty("arguments", "{\"text\":\"hi\"}");
                call.add("function", function);
                JsonArray calls = new JsonArray();
                calls.add(call);
                JsonObject delta = new JsonObject();
                delta.add("tool_calls", calls);
                return sse(delta, "tool_calls");
            }
        });
        server.start();
        return server;
    }

    private static void waitFor(ByteArrayOutputStream output, String needle, int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline) {
            String text = output.toString("UTF-8");
            int count = 0, at = 0;
            while ((at = text.indexOf(needle, at)) >= 0) { count++; at += needle.length(); }
            if (count >= expected) return;
            Thread.sleep(20);
        }
        fail("timed out waiting for " + expected + " occurrences of " + needle + ": " + output.toString("UTF-8"));
    }

    /** --plugin-dir 指向的插件：只声明一个远程 MCP 服务器（地址是回环上的剧本服务器），并把这个声明批准进信任库 */
    private Path pluginWithMcp(Path home, String url) throws Exception {
        Path plugin = tmp.newFolder("plugin").toPath();
        Files.createDirectories(plugin.resolve(".minion-plugin"));
        Files.write(plugin.resolve(".minion-plugin/plugin.json"), ("{\"name\":\"sdkdemo\",\"version\":\"1.0.0\","
                + "\"description\":\"带 MCP 的插件\",\"mcpServers\":{\"tools\":{\"transport\":\"streamable\","
                + "\"url\":\"" + url + "\"}}}").getBytes(StandardCharsets.UTF_8));
        PluginLoader loader = new PluginLoader(new PluginInstaller(home, new PluginMarketplace(home)),
                ProjectTrustStore.load(home), true);
        PluginLoader.Runtime probe = new PluginLoader.Runtime();
        assertTrue(loader.loadDir(plugin, probe));
        int approved = 0;
        for (PluginLoader.Approval a : probe.approvals)
            if (PluginLoader.Approval.KIND_MCP.equals(a.kind)) { ProjectTrustStore.load(home).approve(a.spec); approved++; }
        assertEquals("插件只声明了一个 MCP 服务器", 1, approved);
        return plugin;
    }

    @Test public void managedMcpToolsReachTheModelAndMcpIsShutDownOnExit() throws Exception {
        List<String> bodies = new ArrayList<String>();
        MockWebServer model = scriptedModel(bodies);
        FakeMcp mcp = new FakeMcp();
        mcp.start();
        InputStream originalIn = System.in;
        String previousDir = System.getProperty("user.dir");
        SdkDuplexTest.ScriptedStdin in = new SdkDuplexTest.ScriptedStdin();
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        AtomicReference<Throwable> driverFailure = new AtomicReference<Throwable>();
        try {
            Path home = tmp.newFolder("home").toPath(), work = tmp.newFolder("work").toPath();
            Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
            Files.write(home.resolve("model.json"), ("{\"models\":[{\"displayName\":\"内网配置\","
                    + "\"url\":\"" + model.url("/chat/completions") + "\",\"apiKey\":\"test\",\"modelName\":\"m\","
                    + "\"provider\":\"\",\"thinking\":false,\"maxOutputTokens\":4096,\"maxContextTokens\":65536,"
                    + "\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                    + "\"currentModelName\":\"内网配置\",\"defaultModelName\":\"内网配置\"}").getBytes(StandardCharsets.UTF_8));
            Path plugin = pluginWithMcp(home, mcp.url());
            System.setIn(in);
            System.setProperty("user.dir", work.toString());
            Thread driver = new Thread(() -> {
                try {
                    in.send("{\"type\":\"initialize\",\"protocolVersion\":1}");
                    // 托管服务器的连接是异步的：问到它连上为止，再发这一轮
                    for (int n = 1; ; n++) {
                        in.send("{\"type\":\"control_request\",\"request_id\":\"poll-" + n + "\",\"subtype\":\"mcp_status\"}");
                        waitFor(captured, "\"request_id\":\"poll-" + n + "\"", 1);
                        if (captured.toString("UTF-8").contains("\"state\":\"CONNECTED\"")) break;
                        if (n > 200) throw new AssertionError("托管 MCP 一直没连上: " + captured.toString("UTF-8"));
                        Thread.sleep(100);
                    }
                    in.send("{\"type\":\"user\",\"content\":\"调用 " + TOOL + "\"}");
                    waitFor(captured, "\"type\":\"result\"", 1);
                    // 等客户端把事件流开起来：那是“退出时关停 MCP”的可观察点
                    if (!mcp.streamOpened.await(15, TimeUnit.SECONDS))
                        throw new AssertionError("客户端没有开事件流");
                } catch (Throwable failure) {
                    driverFailure.set(failure);
                } finally {
                    in.finish();
                }
            }, "sdk-mcp-test-driver");
            driver.start();
            int exit = new HeadlessRunner(MinionCli.parse(new String[]{
                    "--input-format", "stream-json", "--output-format", "stream-json",
                    "--permission-mode", "bypassPermissions", "--plugin-dir", plugin.toString()}),
                    home, new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true)).run();
            driver.join(30000);
            assertFalse("SDK driver must finish", driver.isAlive());
            if (driverFailure.get() != null)
                throw new AssertionError("SDK driver failed: " + captured.toString("UTF-8"), driverFailure.get());
            assertEquals(captured.toString("UTF-8"), 0, exit);
            assertTrue(captured.toString("UTF-8").contains("\"subtype\":\"success\""));

            // #17b：插件带出来的 MCP 工具进了注册表——模型第一次请求的工具表里有它，调用结果回到了第二次请求
            assertEquals("一次工具调用 + 收尾", 2, bodies.size());
            assertTrue("托管 MCP 的工具要出现在发给模型的工具表里", bodies.get(0).contains("\"name\":\"" + TOOL + "\""));
            assertTrue("工具结果回到模型: " + bodies.get(1), bodies.get(1).contains(TOOL + ":hi"));
            boolean called = false;
            for (String post : mcp.posts) if (post.contains("\"tools/call\"") && post.contains("\"" + TOOL + "\"")) called = true;
            assertTrue("MCP 服务器收到了这次调用", called);

            // #17c：这次运行返回之前关停了 MCP——客户端把自己开的那条事件流断掉
            long deadline = System.currentTimeMillis() + 10000;
            while (!mcp.streamClosedByClient && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertTrue("运行返回时 MCP 还连着（事件流没断）：sdkMcp.shutdown() 没有调用", mcp.streamClosedByClient);
        } finally {
            System.setIn(originalIn);
            System.setProperty("user.dir", previousDir);
            mcp.stop();
            model.shutdown();
        }
    }
}
