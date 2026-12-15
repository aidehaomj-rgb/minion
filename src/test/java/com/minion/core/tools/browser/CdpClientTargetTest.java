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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link CdpClient} 的 target 发现事件（内网浏览器方案 BR4）：用 MockWebServer 的 WebSocket 假装浏览器级端点，不连 Chrome。
 * 盯着的是：三种发现事件只交给监听者、不进事件缓冲、不占事件序号（否则「事件缓冲已截断」会误报）；没登记监听者时和以前一样进缓冲；
 * 监听者出错不连累读线程。
 */
public class CdpClientTargetTest {
    private final class Fake extends WebSocketListener {
        volatile WebSocket socket;

        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            JsonObject r = new JsonObject();
            r.addProperty("id", msg.get("id").getAsInt());
            r.add("result", new JsonObject());
            ws.send(r.toString());
        }
    }

    private MockWebServer browser;
    private Fake fake;
    private CdpClient client;

    @Before public void connect() throws Exception {
        browser = new MockWebServer();
        fake = new Fake();
        browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        client = new CdpClient(3000, 10000);
        client.connect("ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake");
        // 假端点那一侧的 onOpen 是异步来的：有上限地等到它拿到 socket，测试才能往回推事件
        long end = System.currentTimeMillis() + 2000;
        while (fake.socket == null && System.currentTimeMillis() < end) Thread.sleep(10);
        assertNotNull("假端点没有连上", fake.socket);
    }

    @After public void disconnect() throws Exception { client.disconnect(); browser.shutdown(); }

    /** 发现事件：创建 / 变化带 targetInfo；销毁只带 targetId */
    private void targetEvent(String method, String targetId, String type, String url) {
        JsonObject e = new JsonObject();
        e.addProperty("method", method);
        JsonObject p = new JsonObject();
        if ("Target.targetDestroyed".equals(method)) {
            p.addProperty("targetId", targetId);
        } else if (targetId != null) {
            JsonObject info = new JsonObject();
            info.addProperty("targetId", targetId); info.addProperty("type", type); info.addProperty("url", url);
            p.add("targetInfo", info);
        }
        e.add("params", p);
        fake.socket.send(e.toString());
    }

    private static JsonObject event(String method) {
        JsonObject e = new JsonObject();
        e.addProperty("method", method);
        e.add("params", new JsonObject());
        return e;
    }

    /** 事件是读线程异步处理的：有上限地等 seen 里凑够 n 条 */
    private static void awaitCount(List<String> seen, int n) throws Exception {
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end) {
            synchronized (seen) { if (seen.size() >= n) return; }
            Thread.sleep(10);
        }
    }

    @Test public void theThreeDiscoveryEventsReachTheListenerInShape() throws Exception {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        client.setTargetListener(new CdpClient.TargetListener() {
            @Override public void targetCreated(JsonObject info) { seen.add("created " + info.get("targetId").getAsString() + " " + info.get("type").getAsString() + " " + info.get("url").getAsString()); }
            @Override public void targetInfoChanged(JsonObject info) { seen.add("changed " + info.get("url").getAsString()); }
            @Override public void targetDestroyed(String targetId) { seen.add("destroyed " + targetId); }
        });
        targetEvent("Target.targetCreated", "T1", "page", "");
        targetEvent("Target.targetInfoChanged", "T1", "page", "http://oa/detail");
        targetEvent("Target.targetDestroyed", "T1", null, null);
        awaitCount(seen, 3);
        Thread.sleep(100);
        assertEquals(Arrays.asList("created T1 page ", "changed http://oa/detail", "destroyed T1"), seen);
    }

    @Test public void discoveryEventsStayOutOfTheEventBufferAndDoNotConsumeSequenceNumbers() throws Exception {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        client.setTargetListener(new CdpClient.TargetListener() {
            @Override public void targetCreated(JsonObject info) { seen.add("c"); }
            @Override public void targetInfoChanged(JsonObject info) { seen.add("m"); }
            @Override public void targetDestroyed(String targetId) { seen.add("d"); }
        });
        long cursor = client.eventCursor();
        for (int i = 0; i < 30; i++) targetEvent("Target.targetCreated", "T" + i, "page", "");
        fake.socket.send(event("Page.loadEventFired").toString());
        awaitCount(seen, 30);
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end && client.eventsSince("Page.", cursor).size() == 0) Thread.sleep(10);
        assertEquals("发现事件不进事件缓冲", 0, client.events("Target.").size());
        assertEquals("别的事件照常进", 1, client.eventsSince("Page.", cursor).size());
        assertFalse("发现事件不占序号：网络空闲 / 下载用的「缓冲已截断」判断不能被它们触发", client.hasEventGap(cursor));
    }

    @Test public void withoutAListenerDiscoveryEventsAreBufferedLikeAnyOtherEvent() throws Exception {
        long cursor = client.eventCursor();
        targetEvent("Target.targetCreated", "T1", "page", "about:blank");
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end && client.eventsSince("Target.", cursor).size() == 0) Thread.sleep(10);
        assertEquals(1, client.eventsSince("Target.targetCreated", cursor).size());
    }

    @Test public void aBrokenListenerDoesNotBreakTheReader() throws Exception {
        client.setTargetListener(new CdpClient.TargetListener() {
            @Override public void targetCreated(JsonObject info) { throw new IllegalStateException("listener bug"); }
            @Override public void targetInfoChanged(JsonObject info) { throw new IllegalStateException("listener bug"); }
            @Override public void targetDestroyed(String targetId) { throw new IllegalStateException("listener bug"); }
        });
        targetEvent("Target.targetCreated", "T1", "page", "");
        targetEvent("Target.targetDestroyed", "T1", null, null);
        Thread.sleep(100);
        assertNotNull("读线程还活着：命令照常回来", client.command("Browser.getVersion", new JsonObject()));
    }

    @Test public void malformedDiscoveryEventsAreIgnored() throws Exception {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        client.setTargetListener(new CdpClient.TargetListener() {
            @Override public void targetCreated(JsonObject info) { seen.add("c"); }
            @Override public void targetInfoChanged(JsonObject info) { seen.add("m"); }
            @Override public void targetDestroyed(String targetId) { seen.add("d"); }
        });
        targetEvent("Target.targetCreated", null, null, null);        // 没有 targetInfo
        JsonObject noParams = new JsonObject(); noParams.addProperty("method", "Target.targetDestroyed");
        fake.socket.send(noParams.toString());                        // 没有 params
        Thread.sleep(100);
        assertTrue(seen.isEmpty());
        assertNotNull(client.command("Browser.getVersion", new JsonObject()));
    }
}
