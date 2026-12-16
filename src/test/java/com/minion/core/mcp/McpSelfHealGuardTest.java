package com.minion.core.mcp;

import com.google.gson.JsonObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * MCP 自愈的守门（2026-12-09 审计 P1 #19）：断连通知摘不掉已经换上来的新连接；
 * 工具调用前的自动重连不去碰停用的、已经熔断的服务器。子进程是按剧本行事的真实进程（ScriptedMcpServer）。
 */
public class McpSelfHealGuardTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private McpManager manager;
    private McpStore store;
    private final CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<String>();

    @Before
    public void setUp() throws Exception {
        store = McpStore.load(tmp.newFolder("mcp").toPath());
        manager = new McpManager(store);
        manager.addListener(s -> events.add(s.name + ":" + s.state));
    }

    @After
    public void tearDown() {
        manager.shutdown();
    }

    /** 只会记事的句柄：关没关看得见 */
    private static final class RecordingHandle implements java.lang.reflect.InvocationHandler {
        final AtomicBoolean closed = new AtomicBoolean();
        McpHandle proxy() {
            return (McpHandle) Proxy.newProxyInstance(McpSelfHealGuardTest.class.getClassLoader(),
                    new Class<?>[]{McpHandle.class}, this);
        }
        @Override public Object invoke(Object proxy, Method method, Object[] args) {
            if ("close".equals(method.getName())) { closed.set(true); return null; }
            if ("toString".equals(method.getName())) return "recording-handle";
            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
            if ("equals".equals(method.getName())) return proxy == args[0];
            throw new UnsupportedOperationException(method.getName());
        }
    }

    /**
     * 旧连接 c1 的读线程来报“断了”（connectionLost）：它读到当前句柄之后、进锁之前，新连接 c2 已经换上。
     * 摘掉、关掉的只能是被换下的 c1；c2 要原样留着（以前在锁外读句柄、拿到锁里再用，摘掉的是 c2，
     * 刚连上的连接成了没人管的孤儿）。这里把先后顺序排死：第一次读句柄的那一刻，另起线程去换上新连接。
     */
    @Test public void aLateDisconnectNoticeCannotEvictTheConnectionThatReplacedIt() throws Exception {
        manager.backoffForTest(60_000);
        final McpServer s = stdio("race", "");
        store.list().add(s);
        final RecordingHandle old = new RecordingHandle(), fresh = new RecordingHandle();
        final McpHandle c1 = old.proxy(), c2 = fresh.proxy();
        final AtomicReference<Thread> replacer = new AtomicReference<Thread>();

        Field field = McpManager.class.getDeclaredField("clients");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        final ConcurrentHashMap<String, McpHandle> hooked = new ConcurrentHashMap<String, McpHandle>(
                (Map<String, McpHandle>) field.get(manager)) {
            volatile boolean first = true;
            @Override public McpHandle get(Object key) {
                McpHandle seen = super.get(key);
                if (first && "race".equals(key)) {
                    first = false;
                    // 换新连接要拿管理器的锁（真实的连接流程就是这样换的）。句柄是在锁外读的，它这时换得上；
                    // 在锁里读的话它只能等到超时
                    Thread worker = new Thread(() -> {
                        synchronized (manager) {
                            put("race", c2);
                            s.state = McpServer.State.CONNECTED;
                        }
                    }, "mcp-self-heal-test-replacer");
                    replacer.set(worker);
                    worker.start();
                    try { worker.join(1_500); } catch (InterruptedException e) { throw new RuntimeException(e); }
                }
                return seen;
            }
        };
        hooked.put("race", c1);
        field.set(manager, hooked);
        s.state = McpServer.State.CONNECTED;

        Method lost = McpManager.class.getDeclaredMethod("connectionLost", McpServer.class, McpHandle.class, String.class);
        lost.setAccessible(true);
        lost.invoke(manager, s, c1, "测试：旧连接的读线程来报断连");
        replacer.get().join(5_000);

        assertSame("刚换上的新连接要原样留着", c2, ((Map<?, ?>) field.get(manager)).get("race"));
        assertEquals(McpServer.State.CONNECTED, s.state);
        assertTrue("被换下的旧连接要关掉", old.closed.get());
        assertFalse("新连接不能被关", fresh.closed.get());
    }

    /** 停用的服务器：工具调用不能把它连起来，更不能把它卡在 CONNECTING 上 */
    @Test public void aDisabledServerIsNeverConnectedForACall() throws Exception {
        McpServer off = stdio("off", "");
        off.enabled = false;
        store.list().add(off);
        try {
            manager.call("off", "echo", new JsonObject());
            fail("停用的服务器不可用，调用要报错");
        } catch (McpException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("不可用"));
        }
        assertEquals("停用的服务器不该去连", 0, count("off:CONNECTING"));
        assertEquals("停用的服务器不能卡在 CONNECTING 上", McpServer.State.DISCONNECTED, find("off").state);
        // 以后再启用：照常连得上
        off.enabled = true;
        manager.ensureConnectedAsync("off");
        awaitState("off", McpServer.State.CONNECTED, 40_000);
        assertEquals("echo:{}", manager.call("off", "echo", new JsonObject()));
    }

    /** 熔断之后：工具调用不触发重连（否则模型每调一次就再连一次，熔断等于没有）；手动重连照旧解除 */
    @Test public void aTrippedBreakerIsNotResetByACall() throws Exception {
        manager.backoffForTest(50, 100, 150);
        McpServer bad = stdio("bad", "");
        bad.command = "definitely-not-a-command-xyz";
        bad.args = new ArrayList<String>();
        store.list().add(bad);
        manager.ensureConnectedAsync("bad");
        assertTrue("连续失败 5 次之后没有熔断",
                await(() -> manager.isPaused("bad"), 30_000));
        int attempts = count("bad:CONNECTING");
        assertEquals(5, attempts);
        try {
            manager.call("bad", "echo", new JsonObject());
            fail("熔断中的服务器不可用，调用要报错");
        } catch (McpException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("已暂停自动重连"));
        }
        // 调用是同步的：会连的话 CONNECTING 在 call 返回之前就发了；第 5 次失败熔断、不再排重试，
        // 所以这一刻也没有到点的自动重连会插进来。以前先 sleep(500) 再比，靠的是计时（能力补齐 WP10）
        assertEquals("熔断之后工具调用不该再触发连接", attempts, count("bad:CONNECTING"));
        assertTrue(manager.isPaused("bad"));

        manager.reconnect("bad");   // 手动重连：解除熔断，同步连一次并等它落定
        assertFalse(manager.isPaused("bad"));
        // 立刻又连了一次。这一次失败时熔断已经解除，会按退避（这里 50ms）再排一次自动重连，
        // reconnect 返回之前它可能已经开连——以前断言“恰好多 1 次”，全量里偶发数到 7（能力补齐 WP10）
        assertTrue("手动重连要立刻再连一次（之前 " + attempts + " 次，现在 " + count("bad:CONNECTING") + " 次）",
                count("bad:CONNECTING") >= attempts + 1);
        // 解除熔断之后自动重连照旧
        assertTrue("手动重连失败后自动重连照旧",
                await(() -> count("bad:CONNECTING") >= attempts + 2, 10_000));
    }

    // ==================== 辅助 ====================

    private static McpServer stdio(String name, String modes) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = "stdio";
        s.command = System.getProperty("java.home") + "/bin/java";
        s.args = new ArrayList<String>(Arrays.asList("-cp", System.getProperty("java.class.path"),
                ScriptedMcpServer.class.getName(), modes));
        s.enabled = true;
        return s;
    }

    private McpServer find(String name) {
        for (McpServer s : manager.allServers()) if (name.equals(s.name)) return s;
        return null;
    }

    private int count(String event) {
        int n = 0;
        for (String e : events) if (e.equals(event)) n++;
        return n;
    }

    private McpServer awaitState(String name, McpServer.State target, long timeoutMs) throws Exception {
        McpServer[] found = new McpServer[1];
        assertTrue(name + " 没有在 " + timeoutMs + "ms 内进入 " + target, await(() -> {
            found[0] = find(name);
            return found[0] != null && found[0].state == target;
        }, timeoutMs));
        return found[0];
    }

    private interface Check { boolean get() throws Exception; }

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
        } catch (Exception unexpected) {
            throw new RuntimeException(unexpected);
        }
    }
}
