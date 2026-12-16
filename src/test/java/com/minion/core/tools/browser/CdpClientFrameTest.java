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

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * {@link CdpClient} 的画面帧旁路（内网浏览器方案 BR13）：Page.screencastFrame 只交给帧监听者，不进事件环形缓冲、不占事件序号
 * （一帧几十 KB，进缓冲会把网络 / 下载事件挤出去）；没设监听者时照旧当普通事件记着。另有只发不等的 {@code notify}：
 * 给读线程上的回执用——在 onMessage 里等同一连接的响应会把自己堵死。用 MockWebServer 模拟调试端点。
 */
public class CdpClientFrameTest {
    private static final String FRAME_B64 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2, 3});

    /** 假的页面调试端点：把收到的每条消息记下来；要它推什么由测试说了算 */
    private static final class FakeEndpoint extends WebSocketListener {
        final List<JsonObject> received = Collections.synchronizedList(new ArrayList<JsonObject>());
        final AtomicReference<WebSocket> socket = new AtomicReference<WebSocket>();

        @Override public void onOpen(WebSocket ws, Response response) { socket.set(ws); }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
        @Override public void onMessage(WebSocket ws, String text) { received.add(JsonParser.parseString(text).getAsJsonObject()); }

        /** 客户端的 connect() 一返回测试就发；对端这边的 onOpen 在 MockWebServer 的线程上，可能还差一点点——等它连上再发（直接 socket.get() 偶发过空指针） */
        void send(JsonObject msg) {
            WebSocket s = socket.get();
            long end = System.currentTimeMillis() + 5000;
            while (s == null && System.currentTimeMillis() < end) {
                try { Thread.sleep(20); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("等对端连上时被中断", interrupted); }
                s = socket.get();
            }
            if (s == null) throw new IllegalStateException("对端 5 秒内没有连上");
            s.send(msg.toString());
        }

        int count(String method) {
            int n = 0;
            synchronized (received) { for (JsonObject m : received) if (m.has("method") && method.equals(m.get("method").getAsString())) n++; }
            return n;
        }
    }

    private MockWebServer server;
    private FakeEndpoint fake;
    private CdpClient client;

    @Before public void connect() throws Exception {
        server = new MockWebServer();
        fake = new FakeEndpoint();
        server.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        server.start();
        client = new CdpClient(3000, 3000);
        client.connect("ws://127.0.0.1:" + server.getPort() + "/devtools/page/1");
    }

    @After public void disconnect() throws Exception { client.disconnect(); server.shutdown(); }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("等不到：" + what);
    }

    private static JsonObject event(String method, String session, String frameId) {
        JsonObject msg = new JsonObject();
        msg.addProperty("method", method);
        if (session != null) msg.addProperty("sessionId", session);
        JsonObject params = new JsonObject();
        if (frameId != null) {
            params.addProperty("sessionId", frameId);
            params.addProperty("data", FRAME_B64);
        }
        msg.add("params", params);
        return msg;
    }

    /** 设了帧监听者：帧交给它（带帧自己的 id），不进 events、不占事件序号；别的事件照旧进缓冲 */
    @Test public void framesGoToTheListenerAndStayOutOfTheEventBuffer() throws Exception {
        final AtomicInteger frames = new AtomicInteger();
        final AtomicReference<String> frameSession = new AtomicReference<String>(), frameId = new AtomicReference<String>();
        client.setFrameListener((session, params) -> {
            frames.incrementAndGet();
            frameSession.set(session);
            frameId.set(params.get("sessionId").getAsString());
        });
        fake.send(event("Page.screencastFrame", "S1", "frame-7"));
        fake.send(event("Page.screencastFrame", "S1", "frame-8"));
        fake.send(event("Network.requestWillBeSent", "S1", null));
        eventually("三件事都到了", () -> frames.get() == 2 && client.allEvents("Network.requestWillBeSent").size() == 1);
        assertEquals("S1", frameSession.get());
        assertEquals("帧带着它自己的 id（回执要用）", "frame-8", frameId.get());
        assertTrue("帧不进事件缓冲", client.allEvents("Page.screencastFrame").isEmpty());
        assertEquals("帧不占事件序号：网络事件的序号还是 1", 1L, client.allEvents("Network.requestWillBeSent").get(0).get("__minionSequence").getAsLong());
    }

    /** 没设帧监听者：帧就是普通事件，照旧进缓冲（别的连接——比如会话自己那条——的行为不变） */
    @Test public void withoutAListenerFramesAreOrdinaryEvents() throws Exception {
        fake.send(event("Page.screencastFrame", null, "frame-1"));
        eventually("帧进了缓冲", () -> client.allEvents("Page.screencastFrame").size() == 1);
        assertEquals("frame-1", client.allEvents("Page.screencastFrame").get(0).getAsJsonObject("params").get("sessionId").getAsString());
    }

    /** 监听者自己抛异常：读线程不受影响，后面的事件照常处理 */
    @Test public void aListenerThatThrowsDoesNotBreakTheReaderThread() throws Exception {
        client.setFrameListener((session, params) -> { throw new IllegalStateException("监听者出错"); });
        fake.send(event("Page.screencastFrame", "S1", "frame-1"));
        fake.send(event("Network.requestWillBeSent", "S1", null));
        eventually("后面的事件照常到", () -> client.allEvents("Network.requestWillBeSent").size() == 1);
        assertTrue(client.allEvents("Page.screencastFrame").isEmpty());
    }

    /** notify：只发不等——对端不回也不会卡，消息原样到达（带 id、会话、参数）；没连接时返回 false */
    @Test public void notifySendsWithoutWaitingForAReply() throws Exception {
        JsonObject ack = new JsonObject();
        ack.addProperty("sessionId", "frame-7");
        assertTrue(client.notify("S1", "Page.screencastFrameAck", ack));   // 对端永远不回：它照样马上返回
        eventually("回执到了对端", () -> fake.count("Page.screencastFrameAck") == 1);
        JsonObject sent = fake.received.get(0);
        assertTrue(sent.has("id"));
        assertEquals("S1", sent.get("sessionId").getAsString());
        assertEquals("frame-7", sent.getAsJsonObject("params").get("sessionId").getAsString());
        client.disconnect();
        assertFalse("没连接就发不出去", client.notify("S1", "Page.screencastFrameAck", ack));
    }
}
