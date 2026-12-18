package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.Assert.*;

/** CDP 客户端:命令/响应 id 匹配、事件缓冲、超时与断线 */
public class CdpClientTest {

    private MockWebServer server;
    private WebSocket serverWs;
    private WebSocket serverWs2;
    /** 升级响应 listener 的服务端 WebSocket 槽位:Java 无法按引用写回字段,经数组槽位中转 */
    private final WebSocket[] firstWsSlot = new WebSocket[1];
    private final WebSocket[] secondWsSlot = new WebSocket[1];

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.enqueue(upgradeResponse(firstWsSlot));
        server.start();
    }

    /** 构造带自动应答的 WebSocket 升级响应(重连测试复用);服务端 WebSocket 写入 slot[0] */
    private MockResponse upgradeResponse(final WebSocket[] slot) {
        return new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) { slot[0] = ws; }
            @Override
            public void onMessage(WebSocket ws, String text) { autoAnswer(ws, text); }
        });
    }

    /** 自动应答:收到命令回同 id 的 result(网络事件除外,事件不发 id) */
    private static void autoAnswer(WebSocket ws, String text) {
        JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
        if (!msg.has("id")) return;
        int id = msg.get("id").getAsInt();
        JsonObject resp = new JsonObject();
        resp.addProperty("id", id);
        if ("Runtime.evaluate".equals(msg.get("method").getAsString())) {
            JsonObject value = new JsonObject();
            value.addProperty("value", "42");
            JsonObject result = new JsonObject();
            result.add("result", value);
            resp.add("result", result);
        } else {
            resp.add("result", new JsonObject());
        }
        ws.send(resp.toString());
    }

    @After
    public void tearDown() throws Exception { server.shutdown(); }

    private String wsUrl() {
        return "ws://" + server.getHostName() + ":" + server.getPort() + "/devtools/page/1";
    }

    private void waitServerWs() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (firstWsSlot[0] == null && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertNotNull("服务端 WebSocket 未建立", firstWsSlot[0]);
        serverWs = firstWsSlot[0]; // 既有测试继续经 serverWs 字段收发
    }

    @Test
    public void commandRoundTrip() throws Exception {
        CdpClient client = new CdpClient(5000, 5000);
        client.connect(wsUrl());
        waitServerWs();
        JsonObject params = new JsonObject();
        params.addProperty("expression", "1+1");
        JsonObject result = client.command("Runtime.evaluate", params);
        assertEquals("42", result.getAsJsonObject("result").get("value").getAsString());
    }

    @Test
    public void eventsBufferedByPrefix() throws Exception {
        CdpClient client = new CdpClient(5000, 5000);
        client.connect(wsUrl());
        waitServerWs();
        serverWs.send("{\"method\":\"Runtime.consoleAPICalled\",\"params\":{\"type\":\"log\",\"args\":[]}}");
        serverWs.send("{\"method\":\"Network.requestWillBeSent\",\"params\":{}}");
        // 等待事件到达(异步推送)
        long deadline = System.currentTimeMillis() + 5000;
        while (client.events("Runtime").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertEquals(1, client.events("Runtime.consoleAPICalled").size());
        assertEquals(1, client.events("Network").size());
        assertEquals(0, client.events("Page").size());
    }

    @Test
    public void commandTimeout() throws Exception {
        // 不回应的服务端
        MockWebServer silent = new MockWebServer();
        silent.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) { }
        }));
        silent.start();
        try {
            CdpClient client = new CdpClient(5000, 500);
            client.connect("ws://" + silent.getHostName() + ":" + silent.getPort() + "/devtools/page/1");
            try {
                client.command("Page.navigate", new JsonObject());
                fail("应抛超时 IOException");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("超时"));
            }
        } finally {
            silent.shutdown();
        }
    }

    /** 单次命令可以自带超时（给「可能卡住、又不值得等满默认超时」的查询用）：这条按自己的时限超时、报的也是这个时限，不等默认的 */
    @Test
    public void oneCommandCanCarryItsOwnShorterTimeout() throws Exception {
        MockWebServer silent = new MockWebServer();
        silent.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) { }
        }));
        silent.start();
        try {
            CdpClient client = new CdpClient(5000, 5000);
            client.connect("ws://" + silent.getHostName() + ":" + silent.getPort() + "/devtools/page/1");
            long start = System.currentTimeMillis();
            try {
                client.command((String) null, "Page.captureScreenshot", new JsonObject(), 300);
                fail("应抛超时 IOException");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("CDP 命令超时(300ms): Page.captureScreenshot"));
            }
            assertTrue("按自己的时限超时，不等默认的 5 秒", System.currentTimeMillis() - start < 3000);
            try {
                client.command(CdpClient.BROWSER, "Browser.getWindowForTarget", new JsonObject(), 300);
                fail("应抛超时 IOException");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("CDP 命令超时(300ms): Browser.getWindowForTarget"));
            }
        } finally {
            silent.shutdown();
        }
    }

    @Test
    public void commandAfterDisconnectFails() throws Exception {
        CdpClient client = new CdpClient(5000, 5000);
        client.connect(wsUrl());
        waitServerWs();
        serverWs.close(1000, "bye");
        long deadline = System.currentTimeMillis() + 5000;
        while (client.isConnected() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        try {
            client.command("Page.navigate", new JsonObject());
            fail("应抛 IOException");
        } catch (IOException expected) { }
    }

    /** 断线重连回归:上次断线的 error 必须在重连 onOpen 时清理,
     *  否则 connect 握手成功后仍抛「连接失败: 旧错误」,设计文档的「连接中断 → 重新 open」恢复流程被破坏 */
    @Test
    public void reconnect_afterServerClose_clearsStaleError() throws Exception {
        CdpClient client = new CdpClient(5000, 5000);
        client.connect(wsUrl());
        waitServerWs();
        serverWs.close(1000, "bye");
        long deadline = System.currentTimeMillis() + 5000;
        while (client.isConnected() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertFalse("对端关闭后应标记断线", client.isConnected());
        // 第二条升级响应:自动应答行为与首条一致,服务端 WebSocket 写入 serverWs2
        server.enqueue(upgradeResponse(secondWsSlot));
        client.connect(wsUrl());
        deadline = System.currentTimeMillis() + 5000;
        while (secondWsSlot[0] == null && System.currentTimeMillis() < deadline) Thread.sleep(10);
        serverWs2 = secondWsSlot[0];
        assertNotNull("第二条连接的服务端 WebSocket 未建立", serverWs2);
        assertTrue("重连后应恢复连接状态", client.isConnected());
        // 命令需能完整往返,证明新连接真正可用而非仅状态位恢复
        JsonObject params = new JsonObject();
        params.addProperty("expression", "1+1");
        JsonObject result = client.command("Runtime.evaluate", params);
        assertEquals("42", result.getAsJsonObject("result").get("value").getAsString());
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(10);
    }

    /** 扁平化附着：命令带 sessionId，浏览器级命令不带；事件按当前默认会话过滤，浏览器级事件单独可取 */
    @Test
    public void flattenSessionsCarrySessionIdAndEventsFollowTheDefaultSession() throws Exception {
        MockWebServer browser = new MockWebServer();
        final WebSocket[] slot = new WebSocket[1];
        browser.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) { slot[0] = ws; }
            // 客户端断开时回发 close 完成握手，否则 MockWebServer 关不掉这条连接
            @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
            @Override public void onMessage(WebSocket ws, String text) {
                JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
                JsonObject resp = new JsonObject();
                resp.addProperty("id", msg.get("id").getAsInt());
                if (msg.has("sessionId")) resp.addProperty("sessionId", msg.get("sessionId").getAsString());
                JsonObject result = new JsonObject();
                result.addProperty("seenSession", msg.has("sessionId") ? msg.get("sessionId").getAsString() : "");
                result.addProperty("method", msg.get("method").getAsString());
                if ("Target.attachToTarget".equals(msg.get("method").getAsString()))
                    result.addProperty("sessionId", "S-" + msg.getAsJsonObject("params").get("targetId").getAsString());
                resp.add("result", result);
                ws.send(resp.toString());
            }
        }));
        browser.start();
        final WebSocket[] server = slot;
        try {
            CdpClient client = new CdpClient(5000, 5000);
            client.connect("ws://" + browser.getHostName() + ":" + browser.getPort() + "/devtools/browser/x");
            await(() -> server[0] != null);
            assertEquals("", client.command(CdpClient.BROWSER, "Target.getTargets", new JsonObject())
                    .get("seenSession").getAsString());
            JsonObject attach = new JsonObject(); attach.addProperty("targetId", "P1"); attach.addProperty("flatten", true);
            String page = client.command(CdpClient.BROWSER, "Target.attachToTarget", attach).get("sessionId").getAsString();
            assertEquals("S-P1", page);
            assertEquals("指定会话的命令带那个 sessionId", page,
                    client.command(page, "Page.enable", new JsonObject()).get("seenSession").getAsString());
            assertNull("没设默认会话前 defaultSession 为空", client.defaultSession());
            client.setDefaultSession(page);
            assertEquals("null 会话 = 默认会话", page,
                    client.command(null, "Page.enable", new JsonObject()).get("seenSession").getAsString());
            assertEquals("浏览器级命令始终不带 sessionId", "",
                    client.command(CdpClient.BROWSER, "Target.getTargets", new JsonObject()).get("seenSession").getAsString());

            server[0].send("{\"method\":\"Network.requestWillBeSent\",\"sessionId\":\"S-P1\",\"params\":{\"requestId\":\"a\"}}");
            server[0].send("{\"method\":\"Network.requestWillBeSent\",\"sessionId\":\"S-OTHER\",\"params\":{\"requestId\":\"b\"}}");
            server[0].send("{\"method\":\"Browser.downloadWillBegin\",\"params\":{\"guid\":\"g\"}}");
            await(() -> client.allEventsSince(0).size() >= 3);
            assertEquals("只看得到默认会话的网络事件", 1, client.events("Network.").size());
            assertEquals("a", client.events("Network.requestWillBeSent").get(0).getAsJsonObject("params").get("requestId").getAsString());
            client.setDefaultSession("S-OTHER");
            assertEquals("换默认会话后看到的是另一个页签的事件", "b",
                    client.events("Network.requestWillBeSent").get(0).getAsJsonObject("params").get("requestId").getAsString());
            assertEquals(2, client.allEvents("Network.").size());
            int downloads = 0;
            for (JsonObject e : client.allEventsSince(0)) if ("Browser.downloadWillBegin".equals(e.get("method").getAsString())) downloads++;
            assertEquals("浏览器级的下载事件不带 sessionId，跨会话都能取到", 1, downloads);

            final List<String> seen = new java.util.ArrayList<String>();
            client.setSessionListener(new CdpClient.SessionListener() {
                @Override public void attachedToTarget(String parent, String sessionId, String targetId, String type) {
                    seen.add("attached " + parent + " " + sessionId + " " + targetId + " " + type);
                }
                @Override public void detachedFromTarget(String sessionId, String targetId) {
                    seen.add("detached " + sessionId + " " + targetId);
                }
            });
            server[0].send("{\"method\":\"Target.attachedToTarget\",\"sessionId\":\"S-P1\",\"params\":{\"sessionId\":\"S-IF1\",\"targetInfo\":{\"targetId\":\"IF1\",\"type\":\"iframe\"}}}");
            server[0].send("{\"method\":\"Target.detachedFromTarget\",\"params\":{\"sessionId\":\"S-IF1\",\"targetId\":\"IF1\"}}");
            await(() -> seen.size() >= 2);
            assertEquals(java.util.Arrays.asList("attached S-P1 S-IF1 IF1 iframe", "detached S-IF1 IF1"), seen);
            client.disconnect();
            assertNull("断开后默认会话清空", client.defaultSession());
        } finally {
            browser.shutdown();
        }
    }
}
