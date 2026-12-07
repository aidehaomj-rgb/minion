package com.minion.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.agent.Session;
import com.minion.core.cli.SdkControlHandlers;
import com.minion.core.cli.SdkRequestHandler;
import com.minion.core.config.Config;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.security.ReadStateStore;
import com.minion.core.tools.ProcessCleanup;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W10 的生命周期验收（开发说明 W10）：stdio 子进程崩溃、挂死超时、tools/list_changed 推送、
 * Roots 上报、elicitation 交互——验证没有队头阻塞、没有孙进程泄漏、断了会按退避自动恢复、熔断之后等手动重连。
 * 对端是 {@link ScriptedMcpServer}（一个按剧本行事的真实子进程）。
 */
public class McpLifecycleResilienceTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path dir;
    private McpManager manager;
    private McpStore store;
    private final CopyOnWriteArrayList<String> events = new CopyOnWriteArrayList<String>();

    @Before
    public void setUp() throws Exception {
        dir = tmp.newFolder("mcp").toPath();
        store = McpStore.load(dir);
        manager = new McpManager(store);
        manager.addListener(s -> events.add(s.name + ":" + s.state));
    }

    @After
    public void tearDown() {
        manager.shutdown();
    }

    // ==================== 子进程崩溃：当场发现，退避后自愈 ====================

    @Test
    public void aCrashedChildIsNoticedAtOnceAndComesBackAfterBackoff() throws Exception {
        store.list().add(stdio("crash", "die"));
        connect("crash");
        int pid = Integer.parseInt(call("crash", "pid"));

        long started = System.currentTimeMillis();
        assertEquals("dying", call("crash", "die"));   // 回完这句就退出（退出码 3）
        // 以前要等下一次心跳（最长 30s）才对子进程的请求超时；现在读线程看到 EOF 就回调
        assertTrue("子进程退出了却迟迟没有发现", await(() -> events.contains("crash:DISCONNECTED"), 10_000));
        long noticed = System.currentTimeMillis() - started;
        assertTrue("发现断连用了 " + noticed + "ms", noticed < 8_000);
        McpServer s = find("crash");
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("MCP 子进程已退出"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("退出码 3"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("5 秒后自动重试"));
        assertEquals(1, manager.failuresOf("crash"));
        assertTrue("断连之后工具表要清掉", s.tools.isEmpty());
        awaitDead(pid, 15_000);

        awaitState("crash", McpServer.State.CONNECTED, 30_000);   // 第一次失败：5 秒后自动重连
        assertEquals("echo:{}", call("crash", "echo"));
        assertEquals("只该断这一次", 1, count("crash:DISCONNECTED"));
        assertEquals("活下来之后失败计数不该越积越多", 1, manager.failuresOf("crash"));
    }

    // ==================== 挂死超时：探测并行，互不队头阻塞 ====================

    @Test
    public void aHungServerOnlyHoldsUpItsOwnProbe() throws Exception {
        store.list().add(stdio("hang1", "hang"));
        store.list().add(stdio("hang2", "hang"));
        store.list().add(stdio("ok", ""));
        for (String name : new String[] {"hang1", "hang2", "ok"}) manager.ensureConnectedAsync(name);
        for (String name : new String[] {"hang1", "hang2", "ok"}) awaitState(name, McpServer.State.CONNECTED, 40_000);
        java.lang.reflect.Method tick = McpManager.class.getDeclaredMethod("heartbeatTick");
        tick.setAccessible(true);

        long started = System.currentTimeMillis();
        tick.invoke(manager);
        long first = System.currentTimeMillis() - started;
        // 以前在唯一的心跳线程上一个接一个探测，探测用 120s 的调用超时：两台挂死的要等 240s，排在后面的全堵着。
        // 现在每台最多 5s、彼此并行。第一次失败只计数，不断开（网络抖一下不重连）。
        assertTrue("一次心跳用了 " + first + "ms：探测被挂死的服务器堵住了", first < 8_500);
        assertTrue("挂死的服务器应该在 5 秒超时上被探测到，这次只用了 " + first + "ms", first >= 4_500);
        for (String name : new String[] {"hang1", "hang2", "ok"})
            assertEquals(name, McpServer.State.CONNECTED, find(name).state);

        started = System.currentTimeMillis();
        tick.invoke(manager);
        long second = System.currentTimeMillis() - started;
        assertTrue("第二次心跳用了 " + second + "ms", second < 8_500);
        for (String name : new String[] {"hang1", "hang2"}) {
            McpServer hung = find(name);
            assertEquals(name + " 连着两次探测失败还没断开", McpServer.State.DISCONNECTED, hung.state);
            assertTrue(String.valueOf(hung.failReason), hung.failReason.contains("连接断开"));
            assertTrue(String.valueOf(hung.failReason), hung.failReason.contains("ping"));
            assertTrue(String.valueOf(hung.failReason), hung.failReason.contains("5 秒后自动重试"));
        }
        assertEquals("健康的服务器被别人的挂死连累了", McpServer.State.CONNECTED, find("ok").state);
        assertEquals("echo:{}", call("ok", "echo"));
        assertEquals(1, manager.failuresOf("hang1"));
        assertFalse(manager.isPaused("hang1"));
    }

    // ==================== tools/list_changed 推送 ====================

    @Test
    public void toolsListChangedRefreshesTheToolTableWithoutReconnecting() throws Exception {
        store.list().add(stdio("push", "push"));
        connect("push");
        assertFalse(names(manager.toolsOf("push")).contains("late_tool"));

        assertEquals("refreshed", call("push", "refresh"));
        // 以前回调在读线程上同步发 tools/list：stdio 下读线程在等自己读回响应，要死等到 120s 超时，推送等于失效
        assertTrue("推送之后工具表没有刷新",
                await(() -> names(manager.toolsOf("push")).contains("late_tool"), 10_000));
        assertEquals(McpServer.State.CONNECTED, find("push").state);
        assertFalse("刷新工具表不该重连", events.contains("push:DISCONNECTED"));
        assertEquals("连上一次 + 刷新一次", 2, count("push:CONNECTED"));
        assertEquals("echo:{}", call("push", "echo"));
    }

    // ==================== Roots 上报 ====================

    @Test
    public void rootsAreDeclaredAnsweredAndChangesAreAnnounced() throws Exception {
        manager.setRoots(Arrays.asList("file:///D:/workspace"));
        store.list().add(stdio("roots", "askroots"));
        connect("roots");

        String caps = call("roots", "caps");
        assertTrue(caps, caps.contains("\"roots\""));
        assertTrue(caps, caps.contains("\"listChanged\":true"));
        String roots = call("roots", "roots");
        assertTrue(roots, roots.contains("\"uri\":\"file:///D:/workspace\""));
        assertTrue(roots, roots.contains("\"name\":\"workspace\""));
        assertTrue(roots, roots.contains("changed=0"));

        manager.setRoots(Arrays.asList("file:///E:/other"));   // 连着的时候改根目录：发 roots/list_changed
        assertTrue("服务端没有收到 roots/list_changed",
                await(() -> call("roots", "roots").contains("changed=1"), 10_000));
    }

    // ==================== elicitation 交互 ====================

    @Test
    public void elicitationReachesTheUiHookAndTheAnswerGoesBack() throws Exception {
        final AtomicReference<McpElicitation.Request> seen = new AtomicReference<McpElicitation.Request>();
        manager.setElicitationUi(request -> {
            seen.set(request);
            JsonObject content = new JsonObject();
            content.addProperty("name", "报表");
            content.addProperty("count", 3);
            content.addProperty("ok", true);
            content.addProperty("level", "high");
            content.addProperty("token", "s3cret");
            return McpElicitation.Response.accept(content);
        });
        store.list().add(stdio("ask", "elicit"));
        connect("ask");
        assertTrue(call("ask", "caps").contains("\"elicitation\""));   // 握手时向服务端声明了这项能力

        String answer = call("ask", "ask");
        McpElicitation.Request request = seen.get();
        assertNotNull("界面入口没有被调到", request);
        assertEquals("ask", request.server);
        assertEquals("请填写要创建的东西", request.message);
        assertEquals(5, request.fields.length);
        assertEquals("count", request.fields[0].name);
        assertEquals(McpElicitation.TYPE_INTEGER, request.fields[0].type);
        assertTrue(request.fields[0].required);
        assertEquals(McpElicitation.TYPE_ENUM, request.fields[1].type);
        assertEquals(Arrays.asList("low", "high"), request.fields[1].options);
        assertEquals(McpElicitation.TYPE_TEXT, request.fields[2].type);
        assertEquals(McpElicitation.TYPE_BOOLEAN, request.fields[3].type);
        assertEquals(McpElicitation.TYPE_PASSWORD, request.fields[4].type);
        assertTrue(request.fields[4].isSecret());
        assertEquals("action=accept", answer.substring(0, answer.indexOf(';')));
        assertTrue(answer, answer.contains("\"name\":\"报表\""));
        assertTrue(answer, answer.contains("\"count\":3"));
        assertTrue(answer, answer.contains("\"ok\":true"));
        assertTrue(answer, answer.contains("\"level\":\"high\""));
        assertTrue(answer, answer.contains("\"token\":\"s3cret\""));

        // 看不懂的 schema（嵌套对象）：按标准取消，不拿去问用户
        seen.set(null);
        assertEquals("action=cancel", call("ask", "ask_complex"));
        assertNull(seen.get());

        // 没接界面（无界面运行 / 旧装配）：回绝，不让服务端干等
        manager.setElicitationUi(null);
        manager.disconnect("ask");
        manager.reconnect("ask");
        assertEquals(McpServer.State.CONNECTED, find("ask").state);
        assertEquals("action=decline", call("ask", "ask"));
    }

    /** 表单开着（等用户）的时候，同一条连接上的其它请求照常收发——处理 elicitation 不能占住读线程 */
    @Test
    public void theConnectionKeepsWorkingWhileAFormIsWaitingForTheUser() throws Exception {
        final CountDownLatch formOpened = new CountDownLatch(1);
        final CountDownLatch userAnswers = new CountDownLatch(1);
        manager.setElicitationUi(request -> {
            formOpened.countDown();
            try {
                userAnswers.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException left) {
                Thread.currentThread().interrupt();
            }
            return McpElicitation.Response.decline();
        });
        store.list().add(stdio("busy", "elicit"));
        connect("busy");
        AtomicReference<String> answer = new AtomicReference<String>();
        Thread asker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    answer.set(call("busy", "ask"));
                } catch (Exception failed) {
                    answer.set("failed: " + failed);
                }
            }
        }, "resilience-asker");
        asker.setDaemon(true);
        asker.start();
        assertTrue("服务器没有来问", formOpened.await(15, TimeUnit.SECONDS));

        // 服务端收到 tools/call 之后睡 1.5 秒才回；读线程要是被表单占着，这一句要等到用户答完才回
        FutureTask<String> echo = new FutureTask<String>(() -> call("busy", "sleep"));
        new Thread(echo, "resilience-echo").start();
        long started = System.currentTimeMillis();
        assertEquals("woke", echo.get(6, TimeUnit.SECONDS));
        assertTrue("表单开着的时候别的请求被挡了 " + (System.currentTimeMillis() - started) + "ms",
                System.currentTimeMillis() - started < 4_000);
        assertTrue("表单还开着，服务端的提问不该有结果", answer.get() == null);

        userAnswers.countDown();
        asker.join(15_000);
        assertEquals("action=decline", answer.get());
    }

    // ==================== 孙进程回收 ====================

    @Test
    public void closingTheConnectionReapsTheWholeProcessTree() throws Exception {
        if (!isWindows()) return;   // Job 对象只在 Windows 上
        store.list().add(stdio("tree", "child"));
        connect("tree");
        int serverPid = Integer.parseInt(call("tree", "pid"));
        int grandchild = Integer.parseInt(call("tree", "ping_child"));
        assertTrue("孙进程没起来", ProcessCleanup.isAlive(grandchild));

        manager.disconnect("tree");
        awaitDead(grandchild, 15_000);   // 孙进程是服务端自己起的：靠 Job 的继承才收得到
        awaitDead(serverPid, 15_000);
        assertEquals(McpServer.State.DISCONNECTED, find("tree").state);
        assertEquals("echo:{}", reconnectAndEcho("tree"));   // 之后还能正常重连
    }

    // ==================== 退避重连与熔断 ====================

    @Test
    public void retriesBackOffThenTripTheBreakerUntilSomeoneReconnects() throws Exception {
        manager.backoffForTest(100, 200, 300);   // 真实退避是 5s → 15s → 45s，单测等不了
        McpServer bad = stdio("bad", "");
        bad.command = "definitely-not-a-command-xyz";
        bad.args = new ArrayList<String>();
        store.list().add(bad);
        manager.ensureConnectedAsync("bad");
        McpServer s = awaitState("bad", McpServer.State.FAILED, 15_000);
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("第 1 次失败"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("0.1 秒后自动重试"));

        assertTrue("连续失败 5 次之后没有熔断", await(() -> manager.isPaused("bad"), 30_000));
        s = find("bad");
        assertEquals(McpServer.State.FAILED, s.state);
        assertEquals(5, manager.failuresOf("bad"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("连续 5 次失败"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("已暂停自动重连"));
        int attempts = count("bad:CONNECTING");
        assertEquals(5, attempts);
        Thread.sleep(1_500);   // 最长的一档退避只有 0.3 秒：熔断之后不该再自己试
        assertEquals("熔断之后还在自动重连", attempts, count("bad:CONNECTING"));

        manager.reconnect("bad");   // 手动重连：解除熔断，计数从头来，立刻试一次
        assertFalse(manager.isPaused("bad"));
        assertEquals(McpServer.State.FAILED, find("bad").state);
        assertEquals(1, manager.failuresOf("bad"));
        assertEquals(attempts + 1, count("bad:CONNECTING"));
        assertTrue(String.valueOf(find("bad").failReason), find("bad").failReason.contains("第 1 次失败"));
    }

    /** 用户点的「断开」不是故障：不自动重连，直到有人显式要连接 */
    @Test
    public void aManualDisconnectStaysDisconnected() throws Exception {
        manager.backoffForTest(100);
        store.list().add(stdio("held", ""));
        connect("held");
        manager.disconnect("held");
        Thread.sleep(1_200);   // 退避只有 0.1 秒
        assertEquals(McpServer.State.DISCONNECTED, find("held").state);
        assertEquals(1, count("held:CONNECTING"));
        connect("held");   // 惰性连接解除「手动断开」
        assertEquals("echo:{}", call("held", "echo"));
        assertEquals(2, count("held:CONNECTING"));
    }

    /** 活够久的连接断了不算失败：重试次数给满，不会因为之前攒了几次短命连接就熔断 */
    @Test
    @SuppressWarnings("unchecked")
    public void aStableConnectionThatDropsGetsItsRetryBudgetBack() throws Exception {
        store.list().add(stdio("stable", "die"));
        connect("stable");
        java.lang.reflect.Field failures = McpManager.class.getDeclaredField("failures");
        failures.setAccessible(true);
        ((Map<String, Integer>) failures.get(manager)).put("stable", 4);   // 之前攒了 4 次短命连接
        java.lang.reflect.Field at = McpManager.class.getDeclaredField("connectedAt");
        at.setAccessible(true);
        ((Map<String, Long>) at.get(manager)).put("stable", System.currentTimeMillis() - 120_000);   // 这条活了 2 分钟

        call("stable", "die");
        assertTrue("子进程退出了却没有发现", await(() -> find("stable").state == McpServer.State.DISCONNECTED, 10_000));
        McpServer s = find("stable");
        assertEquals(McpServer.State.DISCONNECTED, s.state);
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("连接活了"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("第 1 次失败"));
        assertEquals("稳过的连接断了：计数清零后从 1 重新数", 1, manager.failuresOf("stable"));
        assertFalse("差一次就熔断的服务器，稳过一次之后不该再熔断", manager.isPaused("stable"));
        assertTrue(await(() -> find("stable").state == McpServer.State.CONNECTED, 30_000));
    }

    // ==================== 协议协商 ====================

    /** 服务端只认 2024-11-05、对别的版本直接回错：客户端一级一级往下试；握手失败的子进程必须回收 */
    @Test
    public void negotiationWalksDownToWhatTheServerSpeaksAndLeaksNoProcess() throws Exception {
        Path log = dir.resolve("handshakes.txt");
        McpServer strict = stdio("strict", "strict");
        strict.args.add(log.toString());
        store.list().add(strict);
        connect("strict");
        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        assertEquals("握手记录 " + lines + "；事件 " + events, 3, lines.size());
        assertEquals("2024-11-05", clients().get("strict").protocolVersion());
        assertTrue(lines.get(0), lines.get(0).endsWith("2025-06-18"));
        assertTrue(lines.get(1), lines.get(1).endsWith("2025-03-26"));
        assertTrue(lines.get(2), lines.get(2).endsWith("2024-11-05"));
        awaitDead(Integer.parseInt(lines.get(0).split(" ")[0]), 15_000);
        awaitDead(Integer.parseInt(lines.get(1).split(" ")[0]), 15_000);
        assertTrue("握手成功的那一个进程应该还在", ProcessCleanup.isAlive(Integer.parseInt(lines.get(2).split(" ")[0])));
        assertEquals("echo:{}", call("strict", "echo"));
    }

    /** 服务端自己选了支持的旧版本：一次握手就成，之后按那个版本说话 */
    @Test
    public void aLegacyServerIsAnsweredInTheVersionItSelected() throws Exception {
        Path log = dir.resolve("legacy.txt");
        McpServer legacy = stdio("legacy", "legacy,elicit");
        legacy.args.add(log.toString());
        store.list().add(legacy);
        connect("legacy");
        assertEquals("2024-11-05", clients().get("legacy").protocolVersion());
        assertEquals("服务端选了它支持的版本，不该再试第二次", 1, Files.readAllLines(log, StandardCharsets.UTF_8).size());
        assertFalse("2024-11-05 没有 elicitation，不该向服务端声明", call("legacy", "caps").contains("elicitation"));
    }

    // ==================== 换服务器清单 ====================

    /** SDK 的 mcp_set_servers 换清单：旧连接先断开（子进程回收），以前直接 clear，旧子进程没人管 */
    @Test
    public void replacingTheServerListDisconnectsTheOldOnes() throws Exception {
        store.list().add(stdio("old", ""));
        connect("old");
        int pid = Integer.parseInt(call("old", "pid"));
        Path jarDir = tmp.newFolder("jar").toPath();
        Session session = Session.create(tmp.newFolder().getPath(), "deepseek-v4-flash");
        Map<String, SdkRequestHandler> handlers = SdkControlHandlers.build(Config.load(jarDir), jarDir, jarDir, manager,
                ProjectTrustStore.load(jarDir), null, null, null, session);

        JsonObject body = new JsonObject();
        body.add("servers", new JsonArray());
        handlers.get("mcp_set_servers").handle(body);
        awaitDead(pid, 15_000);
        assertTrue(manager.servers().isEmpty());
        assertFalse("旧连接还挂在管理器里", clients().containsKey("old"));
    }

    // ==================== 结构化结果 ====================

    @Test
    public void toolResultsCarryImagesAndStructuredContentSeparately() throws Exception {
        store.list().add(stdio("rich", ""));
        connect("rich");
        McpToolResult result = manager.callToolResult("rich", "structured", new JsonObject());
        // 只有图片：base64 不再当正文塞给模型；structuredContent 作为文本一并给模型
        assertEquals("{\"ok\":true,\"count\":2}", result.text);
        assertEquals(2, result.images.size());
        assertEquals("image/png", result.images.get(0).mime);
        assertEquals("aGVsbG8=", result.images.get(0).base64);
        assertEquals("structured-1.png", result.images.get(0).name);
        assertEquals(0, result.imagesDropped);
        assertTrue(result.structuredContent.get("ok").getAsBoolean());
        assertEquals(2, result.structuredContent.get("count").getAsInt());
        // 旧的文本接口：图片块原样 JSON 文本，不抛异常
        assertTrue(manager.call("rich", "structured", new JsonObject()).contains("\"type\":\"image\""));
        // 会话里看到的工具（McpProxyTool）：图片单独带回去给视觉模型，文本进 output
        McpToolInfo info = null;
        for (McpToolInfo t : manager.toolsOf("rich")) if ("structured".equals(t.name)) info = t;
        assertNotNull(info);
        com.minion.core.tools.ToolResult seen = new com.minion.core.tools.mcp.McpProxyTool(manager, "rich", info, false)
                .execute(new JsonObject());
        assertEquals(2, seen.images.size());
        assertEquals("aGVsbG8=", seen.images.get(0).base64);
        assertEquals("{\"ok\":true,\"count\":2}", seen.output);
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

    private void connect(String name) throws Exception {
        manager.ensureConnectedAsync(name);
        awaitState(name, McpServer.State.CONNECTED, 40_000);
    }

    private String call(String server, String tool) throws Exception {
        return manager.call(server, tool, new JsonObject());
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private String reconnectAndEcho(String name) throws Exception {
        connect(name);
        return call(name, "echo");
    }

    private McpServer find(String name) {
        for (McpServer s : manager.allServers()) if (name.equals(s.name)) return s;
        return null;
    }

    private McpServer awaitState(String name, McpServer.State target, long timeoutMs) throws Exception {
        McpServer[] found = new McpServer[1];
        assertTrue(name + " 没有在 " + timeoutMs + "ms 内进入 " + target, await(() -> {
            found[0] = find(name);
            return found[0] != null && found[0].state == target;
        }, timeoutMs));
        return found[0];
    }

    private static boolean await(Check condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (holds(condition)) return true;
            Thread.sleep(50);
        }
        return holds(condition);
    }

    /** 条件里的服务器调用这会儿失败（还没连上之类）按「还不成立」处理，接着等 */
    private static boolean holds(Check condition) {
        try {
            return condition.get();
        } catch (Exception notYet) {
            return false;
        }
    }

    /** 可以抛检查异常的条件：循环里调服务器 */
    private interface Check {
        boolean get() throws Exception;
    }

    private static void awaitDead(int pid, long timeoutMs) throws InterruptedException {
        assertTrue("进程 " + pid + " 没有被回收", await(() -> !ProcessCleanup.isAlive(pid), timeoutMs));
    }

    private int count(String event) {
        int n = 0;
        for (String e : events) if (e.equals(event)) n++;
        return n;
    }

    private static List<String> names(List<McpToolInfo> tools) {
        List<String> out = new ArrayList<String>();
        for (McpToolInfo t : tools) out.add(t.name);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, McpHandle> clients() throws Exception {
        java.lang.reflect.Field field = McpManager.class.getDeclaredField("clients");
        field.setAccessible(true);
        return (Map<String, McpHandle>) field.get(manager);
    }
}
