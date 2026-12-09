package com.minion.core.mcp;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W10 的两个远程传输（Streamable HTTP / 老版 SSE）与企业根证书：
 * 自定义请求头（内网网关要的 Authorization / 网关头）、会话头、协议版本头的写法、握手被拒后的降级协商、
 * 事件流上的 tools/list_changed 与 elicitation/create、事件流断开算断连、HTTPS 带企业根证书。
 * 对端是 {@link ScriptedHttpMcpServer}。
 */
public class McpHttpTransportTest {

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
        manager.shutdown();
        server.stop();
    }

    // ==================== Streamable HTTP ====================

    @Test
    public void streamableCarriesHeadersSessionAndTheNegotiatedVersion() throws Exception {
        server.version = "2025-03-26";
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Authorization", "Bearer tok");
        headers.put("X-Gateway", "gw-1");
        store.list().add(remote("gw", "streamable", "/mcp", headers));
        connect("gw");
        server.awaitStream(10_000);
        assertEquals("2025-03-26", clients().get("gw").protocolVersion());

        List<ScriptedHttpMcpServer.Recorded> handshakes = server.posts("\"initialize\"");
        assertEquals(1, handshakes.size());
        ScriptedHttpMcpServer.Recorded init = handshakes.get(0);
        assertEquals("Bearer tok", init.header("Authorization"));
        assertEquals("gw-1", init.header("X-Gateway"));
        assertEquals("握手请求里写的是我们报的版本", "2025-06-18", init.header("MCP-Protocol-Version"));
        assertNull("握手之前还没有会话", init.header("Mcp-Session-Id"));
        assertEquals("application/json, text/event-stream", init.header("Accept"));

        ScriptedHttpMcpServer.Recorded list = server.last(r -> r.body.contains("\"tools/list\""));
        assertEquals(ScriptedHttpMcpServer.SESSION, list.header("Mcp-Session-Id"));
        assertEquals("协商完写的是服务端选的版本", "2025-03-26", list.header("MCP-Protocol-Version"));
        assertEquals("Bearer tok", list.header("Authorization"));
        assertEquals("gw-1", list.header("X-Gateway"));

        ScriptedHttpMcpServer.Recorded stream = server.last(r -> "GET".equals(r.method));
        assertNotNull("握手之后要另开一条事件流", stream);
        assertEquals("Bearer tok", stream.header("Authorization"));
        assertEquals("gw-1", stream.header("X-Gateway"));
        assertEquals("text/event-stream", stream.header("Accept"));
        assertEquals(ScriptedHttpMcpServer.SESSION, stream.header("Mcp-Session-Id"));
        assertEquals("2025-03-26", stream.header("MCP-Protocol-Version"));

        assertEquals("echo", call("gw", "echo"));
        for (ScriptedHttpMcpServer.Recorded r : server.requests)
            assertEquals(r.method + " " + r.path + " 没带上网关要的请求头", "Bearer tok", r.header("Authorization"));
    }

    /** 真实服务器拒绝它不认识的协议版本时回 HTTP 400：客户端降一级再握手，连上之后按协商到的版本说话 */
    @Test
    public void streamableNegotiatesDownWhenTheServerRejectsTheNewestVersion() throws Exception {
        server.rejectVersions = new HashSet<String>(Arrays.asList("2025-06-18"));
        server.version = "2025-03-26";
        store.list().add(remote("picky", "streamable", "/mcp", null));
        connect("picky");
        assertEquals("2025-03-26", clients().get("picky").protocolVersion());
        List<ScriptedHttpMcpServer.Recorded> handshakes = server.posts("\"initialize\"");
        assertEquals("服务器拒了最新版本，客户端该降一级再试一次", 2, handshakes.size());
        assertEquals("2025-06-18", handshakes.get(0).header("MCP-Protocol-Version"));
        assertEquals("2025-03-26", handshakes.get(1).header("MCP-Protocol-Version"));
        assertEquals("握手被拒不该留下「失败」通知", 0, count("picky:FAILED"));
        assertEquals("echo", call("picky", "echo"));
    }

    /** 三个版本都被拒：失败状态，原因里带着服务端的话 */
    @Test
    public void aServerThatRejectsEveryVersionLeavesTheReasonVisible() throws Exception {
        server.rejectVersions = new HashSet<String>(Arrays.asList("2025-06-18", "2025-03-26", "2024-11-05"));
        store.list().add(remote("impossible", "streamable", "/mcp", null));
        manager.ensureConnectedAsync("impossible");
        McpServer s = awaitState("impossible", McpServer.State.FAILED, 30_000);
        assertEquals(3, server.posts("\"initialize\"").size());
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("Unsupported protocol version"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("5 秒后自动重试"));
    }

    /** 服务端在事件流上推 tools/list_changed：客户端重新取清单，各会话随之看到新工具，连接不动 */
    @Test
    public void toolsListChangedOnTheEventStreamRefreshesTheToolTable() throws Exception {
        store.list().add(remote("push", "streamable", "/mcp", null));
        connect("push");
        server.awaitStream(10_000);
        assertFalse(names(manager.toolsOf("push")).contains("late_tool"));

        assertEquals("refreshed", call("push", "push"));
        assertTrue("事件流上的推送没有刷到工具表",
                await(() -> names(manager.toolsOf("push")).contains("late_tool"), 10_000));
        assertEquals("连上一次 + 刷新一次", 2, count("push:CONNECTED"));
        assertFalse(events.contains("push:DISCONNECTED"));
        assertEquals("一条连接只开一条事件流", 1, server.streamCount());
        assertEquals("echo", call("push", "echo"));
    }

    /** 响应也可以夹在 POST 自己那段 SSE 里回来 */
    @Test
    public void aCallAnsweredByAnSseBodyIsReadFromThePostResponse() throws Exception {
        server.callReply = "sse";
        store.list().add(remote("ssebody", "streamable", "/mcp", null));
        connect("ssebody");
        assertEquals("echo", call("ssebody", "echo"));
        assertEquals("woke", call("ssebody", "sleep"));
    }

    /** 服务端在事件流上发 elicitation/create：客户端回到界面线程问用户，答案 POST 回去；等用户的这会儿事件流照常收 */
    @Test
    public void elicitationOnTheEventStreamIsAnsweredByPostWithoutBlockingTheStream() throws Exception {
        final CountDownLatch formOpened = new CountDownLatch(1);
        final CountDownLatch userAnswers = new CountDownLatch(1);
        final AtomicReference<McpElicitation.Request> seen = new AtomicReference<McpElicitation.Request>();
        manager.setElicitationUi(request -> {
            seen.set(request);
            formOpened.countDown();
            try {
                userAnswers.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException left) {
                Thread.currentThread().interrupt();
            }
            JsonObject content = new JsonObject();
            content.addProperty("name", "报表");
            content.addProperty("count", 2);
            content.addProperty("token", "s3cret");
            return McpElicitation.Response.accept(content);
        });
        store.list().add(remote("ask", "streamable", "/mcp", null));
        connect("ask");
        server.awaitStream(10_000);
        AtomicReference<String> answer = new AtomicReference<String>();
        Thread asker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    answer.set(call("ask", "ask"));
                } catch (Exception failed) {
                    answer.set("failed: " + failed);
                }
            }
        }, "http-asker");
        asker.setDaemon(true);
        asker.start();
        assertTrue("服务端请求没有到达界面入口", formOpened.await(15, TimeUnit.SECONDS));
        McpElicitation.Request request = seen.get();
        assertEquals("ask", request.server);
        assertEquals("请填写", request.message);
        assertEquals(3, request.fields.length);
        assertEquals(McpElicitation.TYPE_PASSWORD, request.fields[2].type);

        // 表单还开着：同一条事件流上再推一个 tools/list_changed，照样要被处理（读线程没被表单占住）
        server.pushToolsChanged();
        assertTrue("表单开着的时候事件流上的通知没人处理",
                await(() -> names(manager.toolsOf("ask")).contains("late_tool"), 8_000));

        userAnswers.countDown();
        asker.join(15_000);
        assertEquals("action=accept;content={\"count\":2,\"name\":\"报表\",\"token\":\"s3cret\"}", answer.get());
        ScriptedHttpMcpServer.Recorded reply = server.last(r -> r.body.contains("\"id\":9100"));
        assertNotNull("答案没有 POST 回服务端", reply);
        assertEquals("POST", reply.method);
        assertEquals(ScriptedHttpMcpServer.SESSION, reply.header("Mcp-Session-Id"));
        assertTrue(reply.body, reply.body.contains("\"action\":\"accept\""));
        assertEquals(McpServer.State.CONNECTED, find("ask").state);
    }

    // ==================== 老版 HTTP+SSE ====================

    @Test
    public void legacySseCarriesHeadersAndTreatsABrokenStreamAsADisconnect() throws Exception {
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Authorization", "Bearer legacy");
        store.list().add(remote("old", "sse", "/sse", headers));
        connect("old");
        assertEquals("echo", call("old", "echo"));
        ScriptedHttpMcpServer.Recorded stream = server.last(r -> "GET".equals(r.method) && r.path.startsWith("/sse"));
        assertEquals("Bearer legacy", stream.header("Authorization"));
        assertEquals("text/event-stream", stream.header("Accept"));
        ScriptedHttpMcpServer.Recorded post = server.last(r -> "POST".equals(r.method) && r.path.startsWith("/messages"));
        assertEquals("Bearer legacy", post.header("Authorization"));
        assertTrue(post.path, post.path.startsWith("/messages?sessionId=s1"));

        server.breakStream();   // 网关超时 / 服务重启：事件流被服务端关掉
        assertTrue(await(() -> events.contains("old:DISCONNECTED"), 10_000));
        McpServer s = find("old");
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("连接断开"));
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("事件流"));
        awaitState("old", McpServer.State.CONNECTED, 30_000);   // 退避 5 秒后自动重连：新的事件流
        assertEquals(2, server.streamCount());
        assertEquals("echo", call("old", "echo"));
    }

    // ==================== 老版 HTTP+SSE：2026-12-09 审计 P1 #19 ====================

    /** 连接被拒（端口上没人听）：握手要立刻带着真实原因失败，不能干等 30 秒的 POST 超时、原因只剩一句“没有给出端点” */
    @Test public void aLegacySseServerThatCannotBeReachedFailsAtOnceWithTheRealReason() throws Exception {
        int port;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) { port = probe.getLocalPort(); }   // 关掉它：这个端口上就没人听了
        McpServer dead = remote("dead", "sse", "/sse", null);
        dead.url = "http://127.0.0.1:" + port + "/sse";
        store.list().add(dead);
        long started = System.currentTimeMillis();
        manager.ensureConnectedAsync("dead");
        McpServer s = awaitState("dead", McpServer.State.FAILED, 15_000);
        long took = System.currentTimeMillis() - started;
        assertTrue("连接被拒却等了 " + took + "ms（原因：" + s.failReason + "）", took < 10_000);
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("HTTP 请求失败"));
    }

    /** 服务端把消息端点指到别的主机上：拒掉。之后的请求都带着自定义头 POST 到那个端点，不能把它们送到别人手里 */
    @Test public void aLegacySseEndpointOnAnotherOriginIsRefused() throws Exception {
        okhttp3.mockwebserver.MockWebServer elsewhere = new okhttp3.mockwebserver.MockWebServer();
        elsewhere.start();
        try {
            server.endpoint = elsewhere.url("/steal").toString();
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("Authorization", "Bearer legacy-secret");
            headers.put("X-Gateway", "gw-1");
            store.list().add(remote("evil", "sse", "/sse", headers));
            manager.ensureConnectedAsync("evil");
            McpServer s = awaitState("evil", McpServer.State.FAILED, 15_000);
            assertTrue(String.valueOf(s.failReason), s.failReason.contains("不同源"));
            assertEquals("带着自定义头的请求一个都不能发到别的源上", 0, elsewhere.getRequestCount());
        } finally {
            elsewhere.shutdown();
        }
    }

    /** 同源判定：协议、主机、端口都一样才算；端口没写的按协议默认端口 */
    @Test public void sameOriginComparesSchemeHostAndEffectivePort() {
        java.net.URI base = java.net.URI.create("http://mcp.example/sse");
        assertTrue(McpLegacySseTransport.sameOrigin(base, java.net.URI.create("http://mcp.example:80/messages?sessionId=1")));
        assertTrue(McpLegacySseTransport.sameOrigin(base, java.net.URI.create("http://MCP.example/messages")));
        assertTrue(McpLegacySseTransport.sameOrigin(java.net.URI.create("https://mcp.example/sse"),
                java.net.URI.create("https://mcp.example:443/messages")));
        assertFalse("别的主机", McpLegacySseTransport.sameOrigin(base, java.net.URI.create("http://evil.example/messages")));
        assertFalse("别的端口", McpLegacySseTransport.sameOrigin(base, java.net.URI.create("http://mcp.example:8080/messages")));
        assertFalse("协议降级", McpLegacySseTransport.sameOrigin(base, java.net.URI.create("https://mcp.example/messages")));
    }

    // ==================== HTTPS 与企业根证书 ====================

    private static Path keytool() {
        Path bin = java.nio.file.Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "keytool.exe" : "keytool");
        return Files.isRegularFile(bin) ? bin : null;
    }

    /**
     * 把剧本服务器换成 HTTPS 的：keytool 现场生成一把自签证书（相当于内网的企业 CA 签的，JVM 默认不信任）。
     *
     * @return 那张证书导出的 PEM（当 mcp.ssl.trustStore 用）；环境里没有 keytool（只有 JRE）= 没换，返回 null
     */
    private Path startTlsServer() throws Exception {
        Path keytool = keytool();
        if (keytool == null) return null;
        Path dir = tmp.newFolder("pki").toPath();
        Path keystore = dir.resolve("server.p12");
        Path root = dir.resolve("root.pem");
        run(keytool, "-genkeypair", "-alias", "mcptest", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=127.0.0.1, O=Minion Test", "-storetype", "PKCS12", "-keystore", keystore.toString(),
                "-storepass", "changeit", "-keypass", "changeit", "-ext", "SAN=dns:localhost,ip:127.0.0.1");
        run(keytool, "-exportcert", "-rfc", "-alias", "mcptest", "-file", root.toString(),
                "-keystore", keystore.toString(), "-storepass", "changeit");
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            keys.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        server.stop();
        server = new ScriptedHttpMcpServer();
        server.startTls(context);
        return root;
    }

    /** 外部 config.properties 只写一行信任库路径的配置 */
    private Config trustStoreConfig(String storePath) throws Exception {
        Path confDir = tmp.newFolder("conf").toPath();
        Files.write(confDir.resolve("config.properties"),
                ("mcp.ssl.trustStore=" + storePath.replace('\\', '/') + "\n").getBytes(StandardCharsets.UTF_8));
        return Config.load(confDir);
    }

    /** 内网 MCP 服务器用企业 CA 自签的证书：不配信任库连不上；配了 mcp.ssl.trustStore（PEM）就连得上 */
    @Test
    public void anEnterpriseRootCertificateMakesHttpsWork() throws Exception {
        Path root = startTlsServer();
        if (root == null) return;   // 只有 JRE 的环境跳过
        store.list().add(remote("sec", "streamable", "/mcp", null));

        // 1) 没配企业根：自签证书 JVM 默认不信任，连不上，原因里看得出是证书
        manager.ensureConnectedAsync("sec");
        McpServer s = awaitState("sec", McpServer.State.FAILED, 30_000);
        String reason = String.valueOf(s.failReason).toLowerCase(java.util.Locale.ROOT);
        assertTrue(s.failReason, reason.contains("certificate") || reason.contains("ssl") || reason.contains("handshake")
                || reason.contains("trust"));

        // 2) 配上企业根证书（PEM 文件，口令用默认的 changeit）：连得上
        String storePath = root.toAbsolutePath().toString();
        Config config = trustStoreConfig(storePath);
        assertEquals(storePath.replace('\\', '/'), config.mcpSslTrustStore());
        assertEquals("changeit", config.mcpSslTrustStorePassword());
        manager.configure(config);
        assertNull(manager.sslWarning());
        manager.reconnect("sec");
        assertEquals(McpServer.State.CONNECTED, find("sec").state);
        assertEquals("echo", call("sec", "echo"));
        assertTrue(server.url("/mcp").startsWith("https://"));

        // 信任库本身：企业根叠加在 JVM 默认信任之上（不是替换）——默认信任里的 CA 一张不少，企业根多出一张
        javax.net.ssl.X509TrustManager combined = McpSsl.trustManager(storePath, "changeit");
        assertEquals(1, McpSsl.certificateCount(storePath, "changeit"));
        java.security.cert.X509Certificate enterprise = (java.security.cert.X509Certificate)
                java.security.cert.CertificateFactory.getInstance("X.509")
                        .generateCertificate(Files.newInputStream(root));
        String subject = enterprise.getSubjectX500Principal().getName();
        int enterpriseIssuers = 0, others = 0;
        for (java.security.cert.X509Certificate issuer : combined.getAcceptedIssuers())
            if (subject.equals(issuer.getSubjectX500Principal().getName())) enterpriseIssuers++; else others++;
        assertEquals("企业根要在信任库里", 1, enterpriseIssuers);
        assertTrue("默认信任里的 CA 被替换掉了（公网证书会连不上）", others > 0);
        assertNull("没配信任库 = 只有 JVM 默认信任", McpSsl.trustManager(null, null));
    }

    /** 信任库路径写错：不算致命——明文 HTTP 照常连；HTTPS 连不上时原因里带着那句警告 */
    @Test
    public void aMissingTrustStoreIsReportedInTheFailureReason() throws Exception {
        Path missing = tmp.newFolder("missing").toPath().resolve("no-such-root.pem");
        manager.configure(trustStoreConfig(missing.toString()));
        assertTrue(String.valueOf(manager.sslWarning()), manager.sslWarning().contains("mcp.ssl.trustStore"));
        assertEquals(-1, McpSsl.certificateCount(missing.toString(), "changeit"));

        store.list().add(remote("plain", "streamable", "/mcp", null));   // 明文 HTTP 不该被它连累
        connect("plain");
        assertEquals("echo", call("plain", "echo"));

        if (startTlsServer() == null) return;   // 只有 JRE 的环境：没有 HTTPS 可试
        store.list().add(remote("sec", "streamable", "/mcp", null));
        manager.ensureConnectedAsync("sec");
        McpServer s = awaitState("sec", McpServer.State.FAILED, 30_000);
        assertTrue(String.valueOf(s.failReason), s.failReason.contains("mcp.ssl.trustStore"));
        assertEquals("明文的那台不该受影响", McpServer.State.CONNECTED, find("plain").state);
    }

    // ==================== 关闭时收干净事件流（2026-12-09 审计 P0-11） ====================

    /** 断开 / 停用：已经建好的事件流要连同读线程一起收掉。以前 close() 找不到这条流，TCP 连接和读线程一直留着 */
    @Test public void disconnectingStopsTheEventStreamAndItsReader() throws Exception {
        Set<Thread> before = threadsNamed("minion-mcp-stream");
        store.list().add(remote("shut", "streamable", "/mcp", null));
        connect("shut");
        server.awaitStream(10_000);
        assertEquals("echo", call("shut", "echo"));
        McpHttpTransport transport = transportOf("shut");
        Set<Thread> readers = new HashSet<Thread>(threadsNamed("minion-mcp-stream"));
        readers.removeAll(before);
        assertEquals("事件流开着一条、读线程在跑", 1, readers.size());
        assertEquals(1, transport.liveStreams());

        manager.disconnect("shut");

        assertTrue("断开之后事件流的读线程要退出", await(() -> !alive(readers), 10_000));
        await(() -> transport.liveStreams() == 0, 5_000);
        assertEquals("事件流登记要清掉", 0, transport.liveStreams());
        assertEquals(McpServer.State.DISCONNECTED, find("shut").state);
        assertNull("断开之后客户端句柄已回收", clients().get("shut"));
        Thread.sleep(300);
        assertEquals("用户断开的不自动重连", McpServer.State.DISCONNECTED, find("shut").state);
    }

    /** 老版 SSE 同理：它那唯一的一条事件流在 close() 时要收掉 */
    @Test public void disconnectingALegacySseServerStopsItsStreamReader() throws Exception {
        Set<Thread> before = threadsNamed("minion-mcp-sse");
        store.list().add(remote("oldshut", "sse", "/sse", null));
        connect("oldshut");
        assertEquals("echo", call("oldshut", "echo"));
        Set<Thread> readers = new HashSet<Thread>(threadsNamed("minion-mcp-sse"));
        readers.removeAll(before);
        assertEquals(1, readers.size());
        long streams = server.streamCount();

        manager.disconnect("oldshut");

        assertTrue("断开之后事件流的读线程要退出", await(() -> !alive(readers), 10_000));
        assertNull(clients().get("oldshut"));
        Thread.sleep(300);
        assertEquals("读线程被解除阻塞不算「连接意外断开」，不会再去开新的事件流", streams, server.streamCount());
        assertEquals(McpServer.State.DISCONNECTED, find("oldshut").state);
    }

    /** HTTPS（企业根证书）下的事件流同样要收掉：SSL 套接字上堵着的读也能被取消解除 */
    @Test public void disconnectingAnHttpsServerStopsItsStreamReader() throws Exception {
        Path root = startTlsServer();
        if (root == null) return;   // 只有 JRE 的环境跳过
        manager.configure(trustStoreConfig(root.toAbsolutePath().toString()));
        Set<Thread> before = threadsNamed("minion-mcp-stream");
        store.list().add(remote("tls", "streamable", "/mcp", null));
        connect("tls");
        server.awaitStream(10_000);
        assertEquals("echo", call("tls", "echo"));
        Set<Thread> readers = new HashSet<Thread>(threadsNamed("minion-mcp-stream"));
        readers.removeAll(before);
        assertEquals(1, readers.size());

        manager.disconnect("tls");

        assertTrue("断开之后 HTTPS 事件流的读线程要退出", await(() -> !alive(readers), 10_000));
        assertNull(clients().get("tls"));
    }

    // ==================== 带结果的 POST 不套 30 秒（2026-12-09 审计 P0-12） ====================

    /** 工具调用超过 30 秒：以前被 POST 的整次调用超时掐断，还连带判整条连接断开。现在按调用方的超时等 */
    @Test public void aSlowToolCallIsNotCutOffByThePostTimeout() throws Exception {
        store.list().add(remote("slow", "streamable", "/mcp", null));
        connect("slow");
        McpHttpTransport transport = transportOf("slow");
        transport.postTimeoutMs = 300;             // 把“30 秒”缩短：剧本服务器的 sleep 工具要 1.5 秒才回
        transport.requestPostTimeoutMs = 10_000;
        long started = System.currentTimeMillis();
        assertEquals("woke", call("slow", "sleep"));
        assertTrue("确实跑过了那个 POST 超时", System.currentTimeMillis() - started >= 300);
        assertEquals(McpServer.State.CONNECTED, find("slow").state);
        assertFalse(events.contains("slow:DISCONNECTED"));
    }

    /** 事件流的 Call 现在留到读线程收尾才拿掉：读完的流必须真的拿掉，不能一次调用留一个 */
    @Test public void aFinishedPostEventStreamIsNotLeftBehindInTheBookkeeping() throws Exception {
        server.callReply = "sse";
        store.list().add(remote("ssebody2", "streamable", "/mcp", null));
        connect("ssebody2");
        McpHttpTransport transport = transportOf("ssebody2");
        assertEquals("echo", call("ssebody2", "echo"));
        assertEquals("echo", call("ssebody2", "echo"));
        final McpHttpTransport watched = transport;
        assertTrue("两次 POST 的 SSE 都读完了：只剩事件流那一个调用在途，实际 " + transport.inFlightCalls(),
                await(() -> watched.inFlightCalls() == 1 && watched.liveStreams() == 1, 10_000));
    }

    /** 只是一个请求等过了头：判它失败就好，连接没断，别的请求照常 */
    @Test public void oneRequestThatTimesOutFailsAloneWithoutTearingTheConnectionDown() throws Exception {
        store.list().add(remote("one", "streamable", "/mcp", null));
        connect("one");
        McpHttpTransport transport = transportOf("one");
        transport.requestPostTimeoutMs = 300;      // sleep 工具 1.5 秒才回：这一个 POST 在 300 毫秒时被掐
        try {
            call("one", "sleep");
            fail("等过了头的请求应该失败");
        } catch (Exception expected) {
            assertTrue(String.valueOf(expected), String.valueOf(expected).contains("等响应超过"));
        }
        assertEquals("连接还在", McpServer.State.CONNECTED, find("one").state);
        assertFalse("单个请求超时不算连接断开", events.contains("one:DISCONNECTED"));
        assertEquals("别的请求照常", "echo", call("one", "echo"));
    }

    // ==================== 辅助 ====================

    private McpHttpTransport transportOf(String name) throws Exception {
        return (McpHttpTransport) ((AjMcpClient) clients().get(name)).transport();
    }

    private static Set<Thread> threadsNamed(String prefix) {
        Set<Thread> out = new HashSet<Thread>();
        for (Thread t : Thread.getAllStackTraces().keySet())
            if (t.isAlive() && t.getName().startsWith(prefix)) out.add(t);
        return out;
    }

    private static boolean alive(Set<Thread> threads) {
        for (Thread t : threads) if (t.isAlive()) return true;
        return false;
    }

    private McpServer remote(String name, String transport, String path, Map<String, String> headers) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = transport;
        s.url = server.url(path);
        if (headers != null) s.headers.putAll(headers);
        s.enabled = true;
        return s;
    }

    private static void run(Path keytool, String... args) throws Exception {
        Process process = new ProcessBuilder(add(keytool.toString(), args)).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) output.write(buf, 0, n);
        }
        assertEquals("keytool " + args[0] + " 失败: " + new String(output.toByteArray(), StandardCharsets.UTF_8),
                0, process.waitFor());
    }

    private static List<String> add(String head, String[] tail) {
        List<String> out = new ArrayList<String>();
        out.add(head);
        out.addAll(Arrays.asList(tail));
        return out;
    }

    private void connect(String name) throws Exception {
        manager.ensureConnectedAsync(name);
        awaitState(name, McpServer.State.CONNECTED, 40_000);
    }

    private String call(String serverName, String tool) throws Exception {
        return manager.call(serverName, tool, new JsonObject());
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
