package com.minion.core.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.gson.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 2026-12-10 复核（MCP 的 HTTP 传输）：
 * <ul>
 *   <li>Streamable 的 POST 回的是一段事件流，流没了结果却没到：以前这条请求一直挂着，白等到调用方的 120 秒
 *       才由调用方拆连接；现在流一没就判它失败</li>
 *   <li>send() 查过「关了没」之后、调用登记进在途集合之前正好 close()：这条调用躲过了 close() 的取消。
 *       GET 事件流没有整次调用的超时，服务端又不回响应头的话就一直留着</li>
 * </ul>
 * 对端是 {@link ScriptedHttpMcpServer}。
 */
public class McpPostEventStreamTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private ScriptedHttpMcpServer server;
    private McpManager manager;
    private McpStore store;
    private final CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<String>();

    @Before
    public void setUp() throws Exception {
        server = new ScriptedHttpMcpServer();
        server.start();
        store = McpStore.load(tmp.newFolder("mcp").toPath());
        manager = new McpManager(store);
        manager.addListener(s -> events.add(s.name + ":" + s.state));
    }

    @After
    public void tearDown() {
        McpHttpTransport.beforeRegistering = null;
        manager.shutdown();
        server.stop();
    }

    /** POST 的事件流结束了、结果没到：这个请求当场失败（以前挂到调用方的 120 秒超时） */
    @Test public void aPostEventStreamThatEndsBeforeTheResultFailsTheCallAtOnce() throws Exception {
        server.callReply = "sse-no-result";
        store.list().add(remote("cut"));
        connect("cut");
        AtomicReference<String> outcome = new AtomicReference<String>();
        Thread caller = call("cut", "echo", outcome);
        caller.join(15_000);
        assertFalse("事件流都结束了，这一声调用还挂着（白等到调用方的超时）", caller.isAlive());
        assertTrue(String.valueOf(outcome.get()), outcome.get().contains("结果到达之前"));
        server.callReply = "json";
        assertEquals("按断连处理之后重连，之后的调用照常", "echo", call("cut", "echo"));
    }

    /** POST 的事件流被这一个请求的上限掐断：报的是超时，连接不断，别的请求照常 */
    @Test public void aPostEventStreamCutByTheRequestTimeoutReportsTheTimeout() throws Exception {
        server.callReply = "sse-hang";
        store.list().add(remote("hang"));
        connect("hang");
        McpHttpTransport transport = transportOf("hang");
        transport.requestPostTimeoutMs = 400;      // 流发了一行心跳就挂着不关：这一个 POST 在 400 毫秒时被掐
        AtomicReference<String> outcome = new AtomicReference<String>();
        Thread caller = call("hang", "echo", outcome);
        caller.join(15_000);
        assertFalse("流被掐断了，这一声调用还挂着", caller.isAlive());
        assertTrue(String.valueOf(outcome.get()), outcome.get().contains("等响应超过"));
        assertEquals("只是一个请求等过了头：连接不断", McpServer.State.CONNECTED, find("hang").state);
        assertFalse(events.contains("hang:DISCONNECTED"));
        server.callReply = "json";
        assertEquals("别的请求照常", "echo", call("hang", "echo"));
    }

    /** close() 正好插在「查过 closed」和「登记进在途集合」之间：这条调用躲过了 close() 的取消，要补一次 */
    @Test public void aCallSentWhileCloseWasRunningIsCancelledToo() throws Exception {
        server.hangStream = true;                  // 连接收下了，响应头一直不来
        McpHttpTransport transport = new McpStreamableHttpTransport(
                McpHttpTransport.okHttpClient(null), server.url("/mcp"), null);
        transport.start(new ConcurrentHashMap<Long, CompletableFuture<JsonNode>>());
        final CountDownLatch checked = new CountDownLatch(1), released = new CountDownLatch(1);
        McpHttpTransport.beforeRegistering = () -> {
            checked.countDown();
            try {
                released.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException left) {
                Thread.currentThread().interrupt();
            }
        };
        Thread opener = new Thread(() -> transport.stream(
                transport.request(server.url("/mcp"), "text/event-stream").get().build(), response -> false),
                "test-event-stream-opener");
        opener.setDaemon(true);
        opener.start();
        try {
            assertTrue("调用没有走到「查过 closed」那一步", checked.await(10, TimeUnit.SECONDS));
            transport.close();                     // 在途集合里还没有它：这一次什么也没取消到
        } finally {
            released.countDown();
            McpHttpTransport.beforeRegistering = null;
        }
        opener.join(10_000);
        assertFalse(opener.isAlive());
        assertTrue("关闭之后才登记、才发出去的调用也要被取消（事件流没有整次调用的超时，不取消就一直留着）",
                await(() -> transport.inFlightCalls() == 0, 10_000));
    }

    // ==================== 辅助 ====================

    /** 在别的线程上调用，结果（或失败的原因）放进 outcome：旧实现下这一声会一直挂着，用例不能跟着挂 */
    private Thread call(final String serverName, final String tool, final AtomicReference<String> outcome) {
        Thread caller = new Thread(() -> {
            try {
                outcome.set(call(serverName, tool));
            } catch (Exception failed) {
                outcome.set("failed: " + failed);
            }
        }, "test-caller");
        caller.setDaemon(true);
        caller.start();
        return caller;
    }

    private McpHttpTransport transportOf(String name) throws Exception {
        return (McpHttpTransport) ((AjMcpClient) clients().get(name)).transport();
    }

    private McpServer remote(String name) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = "streamable";
        s.url = server.url("/mcp");
        s.enabled = true;
        return s;
    }

    private void connect(String name) throws Exception {
        manager.ensureConnectedAsync(name);
        McpServer[] found = new McpServer[1];
        assertTrue(name + " 没有连上", await(() -> {
            found[0] = find(name);
            return found[0] != null && found[0].state == McpServer.State.CONNECTED;
        }, 40_000));
    }

    private String call(String serverName, String tool) throws Exception {
        return manager.call(serverName, tool, new JsonObject());
    }

    private McpServer find(String name) {
        for (McpServer s : manager.allServers()) if (name.equals(s.name)) return s;
        return null;
    }

    private static boolean await(Check condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (holds(condition)) return true;
            Thread.sleep(50);
        }
        return holds(condition);
    }

    private static boolean holds(Check condition) {
        try {
            return condition.get();
        } catch (Exception notYet) {
            return false;
        }
    }

    private interface Check {
        boolean get() throws Exception;
    }

    @SuppressWarnings("unchecked")
    private Map<String, McpHandle> clients() throws Exception {
        java.lang.reflect.Field field = McpManager.class.getDeclaredField("clients");
        field.setAccessible(true);
        return (Map<String, McpHandle>) field.get(manager);
    }
}
