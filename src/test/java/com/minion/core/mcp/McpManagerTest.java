package com.minion.core.mcp;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 用 FakeMcpServer（stdio）验证状态机：惰性连接、去重、失败、工具表、shutdown */
public class McpManagerTest {

    private McpManager manager;
    private McpServer server;

    private static McpServer stdioServer(String name, boolean enabled) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = "stdio";
        s.command = System.getProperty("java.home") + "/bin/java";
        s.args = new ArrayList<String>();
        s.args.add("-cp");
        s.args.add(System.getProperty("java.class.path"));
        s.args.add(FakeMcpServer.class.getName());
        s.enabled = enabled;
        return s;
    }

    @Before
    public void setUp() throws Exception {
        Path d = Files.createTempDirectory("mcp-mgr-test");
        McpStore store = McpStore.load(d);
        server = stdioServer("fake", true);
        store.list().add(server);
        manager = new McpManager(store);
    }

    @After
    public void tearDown() {
        manager.shutdown();
    }

    private static McpServer waitForState(McpManager m, String name, McpServer.State target) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        m.addListener(s -> { if (s.name.equals(name) && s.state == target) latch.countDown(); });
        m.ensureConnectedAsync(name);
        // 已连接的情形也兜底
        if (m.servers().get(0).state != target) {
            assertTrue("等待 " + target + " 超时", latch.await(15, TimeUnit.SECONDS));
        }
        for (McpServer s : m.servers()) if (s.name.equals(name)) return s;
        throw new AssertionError("server not found");
    }

    @Test
    public void ensureConnected_connectsAndFillsTools() throws Exception {
        McpServer s = waitForState(manager, "fake", McpServer.State.CONNECTED);
        assertEquals(5, s.tools.size());   // FakeMcpServer 第一页 4 个 + 第二页 1 个
        assertEquals("fake_tool", s.tools.get(0).name);
        assertTrue(s.tools.stream().anyMatch(t -> "paged_tool".equals(t.name)));
    }

    @Test
    public void connect_failure_marksFailedWithReason() throws Exception {
        McpServer bad = stdioServer("bad", true);
        bad.command = "definitely-not-a-command-xyz";
        manager.servers().add(bad);
        McpServer s = waitForState(manager, "bad", McpServer.State.FAILED);
        assertNotNull(s.failReason);
        assertTrue(s.failReason.length() > 0);
    }

    @Test
    public void call_routesToConnectedServer() throws Exception {
        waitForState(manager, "fake", McpServer.State.CONNECTED);
        com.google.gson.JsonObject args = new com.google.gson.JsonObject();
        args.addProperty("q", "x");
        assertEquals("hello \nworld", manager.call("fake", "fake_tool", args));
    }

    @Test
    public void disconnect_clearsToolsAndState() throws Exception {
        waitForState(manager, "fake", McpServer.State.CONNECTED);
        manager.disconnect("fake");
        McpServer s = manager.servers().get(0);
        assertEquals(McpServer.State.DISCONNECTED, s.state);
        assertTrue(s.tools.isEmpty());
    }

    @Test
    public void ensureConnected_whileConnecting_noDuplicateProcess() throws Exception {
        // 并发两次 ensureConnectedAsync：连接锁去重（状态机一致性：最终 CONNECTED 且无异常）
        manager.ensureConnectedAsync("fake");
        manager.ensureConnectedAsync("fake");
        waitForState(manager, "fake", McpServer.State.CONNECTED);
    }

    @Test
    public void disabledServer_notConnected() throws Exception {
        server.enabled = false;
        manager.ensureConnectedAsync("fake");
        Thread.sleep(500); // 等可能的错误连接发生
        assertEquals(McpServer.State.DISCONNECTED, server.state);
    }

    @Test public void rootsAreRetainedForHostDeclaration() {
        manager.setRoots(java.util.Arrays.asList("file:///D:/workspace", "file:///D:/shared"));
        assertEquals(java.util.Arrays.asList("file:///D:/workspace", "file:///D:/shared"), manager.roots());
        manager.setRoots(java.util.Collections.singletonList("file:///D:/next"));
        assertEquals(1, manager.roots().size());
    }

    // ==================== 2026-12-01 审查：重连期间的连接归属 ====================

    /** call 超时期间心跳已经重连出新的：旧调用失败时不能把新连接一起关掉 */
    @Test public void callFailureDoesNotCloseANewerClient() throws Exception {
        StubHandle failing = new StubHandle(), current = new StubHandle();
        clients().put("fake", failing);
        java.util.concurrent.atomic.AtomicReference<Throwable> thrown = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread caller = new Thread(() -> {
            try { manager.call("fake", "fake_tool", new com.google.gson.JsonObject()); }
            catch (Throwable e) { thrown.set(e); }
        }, "stale-mcp-caller");
        caller.start();
        assertTrue("调用没有进入客户端", failing.entered.await(15, TimeUnit.SECONDS));
        clients().put("fake", current);   // 重连后的新连接
        failing.release.countDown();
        caller.join(15000);
        assertFalse("调用线程没有结束", caller.isAlive());
        assertTrue(String.valueOf(thrown.get()), thrown.get() instanceof McpConnectionException);
        assertFalse("新连接被旧调用的失败顺手关掉了", current.closed);
        assertSame(current, clients().get("fake"));
    }

    /** 握手进行中用户点了“断开”：连接完成后要丢掉，不能把状态盖回“已连接”、留下一个没人管的子进程 */
    @Test public void disconnectDuringConnectIsNotOverridden() throws Exception {
        manager.ensureConnectedAsync("fake");
        manager.disconnect("fake");
        awaitThreadGone("mcp-connect-fake", 20000);
        McpServer s = manager.servers().get(0);
        assertEquals(McpServer.State.DISCONNECTED, s.state);
        assertTrue(s.tools.isEmpty());
        assertFalse("握手完成的连接没有丢掉", clients().containsKey("fake"));
    }

    /** 握手进行中管理器关闭：同样不能留下连接 */
    @Test public void shutdownDuringConnectLeavesNoClientBehind() throws Exception {
        manager.ensureConnectedAsync("fake");
        manager.shutdown();
        awaitThreadGone("mcp-connect-fake", 20000);
        assertFalse(clients().containsKey("fake"));
        assertNotEquals(McpServer.State.CONNECTED, manager.servers().get(0).state);
    }

    /** 心跳里的监听器抛错：不能把定时任务带走（以后每次心跳都不再执行），也不能挡住重连 */
    @Test public void heartbeatSurvivesAListenerThatThrows() throws Exception {
        waitForState(manager, "fake", McpServer.State.CONNECTED);
        StubHandle dead = new StubHandle();
        dead.pingFails = true;
        clients().put("fake", dead);
        final java.util.concurrent.atomic.AtomicInteger notifications = new java.util.concurrent.atomic.AtomicInteger();
        manager.addListener(s -> {
            if (s.name.equals("fake")) {
                notifications.incrementAndGet();
                if (s.state == McpServer.State.DISCONNECTED) throw new IllegalStateException("面板已关闭");
            }
        });
        java.lang.reflect.Method tick = McpManager.class.getDeclaredMethod("heartbeatTick");
        tick.setAccessible(true);
        tick.invoke(manager);   // 第 1 次失败：只计数
        assertSame(dead, clients().get("fake"));
        tick.invoke(manager);   // 第 2 次失败：断开（监听器在这里抛错）→ 按退避安排重连
        assertTrue("监听器抛错后心跳没有继续走到断开", dead.closed);
        assertTrue("断开要通知到（监听器在这里抛错也不影响收尾）", notifications.get() >= 1);
        assertNotEquals(McpServer.State.CONNECTED, manager.servers().get(0).state);
        // 退避之后自动重连（2026-12-07 W10：第一次失败 5 秒后；以前是立刻重连）：监听器抛错不能把它挡住
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline
                && manager.servers().get(0).state != McpServer.State.CONNECTED) Thread.sleep(100);
        assertEquals("退避之后应该自动重连上", McpServer.State.CONNECTED, manager.servers().get(0).state);
        awaitThreadGone("mcp-connect-fake", 20000);
    }

    /** 一个监听器抛错，其它监听器照常收到通知，调用方也不冒泡 */
    @Test public void listenerExceptionDoesNotStopOtherListeners() throws Exception {
        List<String> seen = new ArrayList<String>();
        manager.addListener(s -> { throw new IllegalStateException("面板已关闭"); });
        manager.addListener(s -> seen.add(s.name + ":" + s.state));
        manager.ensureConnectedAsync("fake");   // 通知 CONNECTING
        assertEquals(1, seen.size());
        manager.disconnect("fake");             // 通知 DISCONNECTED
        assertEquals(2, seen.size());
        awaitThreadGone("mcp-connect-fake", 20000);
    }

    // ==================== 辅助 ====================

    /** 可控的假连接：callTool 阻塞到放行再抛连接异常；ping 可配置为连接失败；close 记录 */
    private static final class StubHandle implements McpHandle {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean closed;
        volatile boolean pingFails;
        @Override public void connect() { }
        @Override public List<McpToolInfo> listTools() { return new ArrayList<McpToolInfo>(); }
        @Override public String callTool(String name, com.google.gson.JsonObject args) throws McpException {
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            throw new McpConnectionException("进程已退出");
        }
        @Override public void ping() throws McpException {
            if (pingFails) throw new McpConnectionException("连接已断开");
        }
        @Override public List<String> listResources() { return new ArrayList<String>(); }
        @Override public String readResource(String uri) { return ""; }
        @Override public List<String> listPrompts() { return new ArrayList<String>(); }
        @Override public String getPrompt(String name, java.util.Map<String, Object> arguments) { return ""; }
        @Override public void close() { closed = true; }
        @Override public McpProgressAndCancel.Capabilities capabilities() {
            return new McpProgressAndCancel.Capabilities(false, false, false, false, false);
        }
        @Override public void sendCancelled(String requestId, String reason) { }
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<String, McpHandle> clients() throws Exception {
        java.lang.reflect.Field field = McpManager.class.getDeclaredField("clients");
        field.setAccessible(true);
        return (java.util.Map<String, McpHandle>) field.get(manager);
    }

    private static void awaitThreadGone(String name, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            boolean alive = false;
            for (Thread t : Thread.getAllStackTraces().keySet())
                if (t.isAlive() && name.equals(t.getName())) { alive = true; break; }
            if (!alive) return;
            Thread.sleep(50);
        }
        fail("线程没有结束: " + name);
    }
}
