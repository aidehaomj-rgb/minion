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
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * {@link CdpClient} 自己的弹窗登记（内网浏览器方案 BR3）：用 MockWebServer 的 WebSocket 假装浏览器级端点，
 * 不连 Chrome。盯着的是：弹窗按会话分开记、监听拿得到开关事件、断线之后不残留、被打断的命令等不回来时明确报错。
 * 命令在弹窗出现时怎么处置（ask / accept / dismiss）在 BrowserDialogFlowTest 和 BrowserDialogTest 里。
 */
public class CdpClientDialogTest {
    /** 假的端点：记下收到的命令；可以让它扣住不回；测试线程随时往回推事件 */
    private final class Fake extends WebSocketListener {
        final List<JsonObject> received = Collections.synchronizedList(new ArrayList<JsonObject>());
        final LinkedBlockingQueue<JsonObject> held = new LinkedBlockingQueue<JsonObject>();
        volatile WebSocket socket;
        volatile boolean hold;

        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            received.add(msg);
            if (hold) { held.add(msg); return; }
            answer(msg);
        }

        void answer(JsonObject request) {
            JsonObject r = new JsonObject();
            r.addProperty("id", request.get("id").getAsInt());
            if (request.has("sessionId")) r.addProperty("sessionId", request.get("sessionId").getAsString());
            r.add("result", new JsonObject());
            socket.send(r.toString());
        }

        void emit(String sessionId, String method, String type) {
            JsonObject e = new JsonObject();
            e.addProperty("method", method);
            if (sessionId != null) e.addProperty("sessionId", sessionId);
            JsonObject p = new JsonObject();
            if (type != null) { p.addProperty("type", type); p.addProperty("message", "m"); p.addProperty("defaultPrompt", ""); }
            p.addProperty("result", true);
            e.add("params", p);
            socket.send(e.toString());
        }

        JsonObject nextHeld() throws Exception {
            JsonObject msg = held.poll(5, TimeUnit.SECONDS);
            assertNotNull("假端点没有收到命令", msg);
            return msg;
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
        // connect() 返回只说明客户端这一头握手完成；假端点那一头的 onOpen 在 MockWebServer 的线程上，可能还差一点点才把 socket 记下。
        // 好几个用例一上来就 emit：等它记下再往下（同 CdpClientTargetTest；2026-12-18 回归时这里偶发过一次空指针）
        long end = System.currentTimeMillis() + 5000;
        while (fake.socket == null && System.currentTimeMillis() < end) Thread.sleep(5);
        assertNotNull("假端点没有记下这条连接", fake.socket);
    }

    @After public void disconnect() throws Exception { client.disconnect(); browser.shutdown(); }

    private static CdpClient.DialogWatch asking() {
        return new CdpClient.DialogWatch() {
            @Override public Decision onDialog(JsonObject dialog) { return Decision.RETURN; }
        };
    }

    /** 在别的线程上发一条命令，把结果 / 异常带回来 */
    private static final class Ran {
        final Thread thread;
        final AtomicReference<JsonObject> result = new AtomicReference<JsonObject>();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();

        Ran(final CdpClient client, final String session, final String method) {
            thread = new Thread(() -> {
                try { result.set(client.command(session, method, new JsonObject())); }
                catch (Throwable t) { error.set(t); }
            }, "dialog-test-command");
            thread.start();
        }

        JsonObject outcome() throws Exception {
            thread.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse("命令没有在 5 秒内结束", thread.isAlive());
            if (error.get() != null) throw new AssertionError("命令失败: " + error.get(), error.get());
            return result.get();
        }
    }

    /** 事件是读线程异步送来的：有上限地等到它被记下 */
    private JsonObject awaitDialog(String session) throws Exception {
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end && client.pendingDialog(session) == null) Thread.sleep(10);
        return client.pendingDialog(session);
    }

    private void awaitNoDialog(String session) throws Exception {
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end && client.pendingDialog(session) != null) Thread.sleep(10);
    }

    @Test public void aDialogOnAnotherSessionDoesNotInterruptThisOnesCommand() throws Exception {
        client.setDialogWatch("A", asking());
        fake.hold = true;
        Ran ran = new Ran(client, "A", "Input.dispatchMouseEvent");
        JsonObject command = fake.nextHeld();
        fake.emit("B", "Page.javascriptDialogOpening", "confirm");
        fake.answer(command);
        assertNotNull("A 的命令照常回来", ran.outcome());
        assertNull("A 上没有弹窗", client.pendingDialog("A"));
        assertEquals("B 的弹窗记在 B 上", "confirm", awaitDialog("B").get("type").getAsString());
    }

    @Test public void theListenerIsToldWhenADialogOpensAndCloses() throws Exception {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        client.setDialogListener(new CdpClient.DialogListener() {
            @Override public void dialogOpened(String sessionId, JsonObject dialog) { seen.add("open " + sessionId + " " + dialog.get("type").getAsString() + " " + dialog.get("message").getAsString()); }
            @Override public void dialogClosed(String sessionId, String result) { seen.add("close " + sessionId + " " + result); }
        });
        fake.emit("A", "Page.javascriptDialogOpening", "prompt");
        assertNotNull(awaitDialog("A"));
        fake.emit("A", "Page.javascriptDialogClosed", null);
        awaitNoDialog("A");
        fake.emit("A", "Page.javascriptDialogClosed", null);   // 已经没有了：不再通知
        Thread.sleep(100);
        assertEquals(java.util.Arrays.asList("open A prompt m", "close A true"), seen);
        assertNull(client.pendingDialog("A"));
    }

    @Test public void aDetachedSessionTakesItsDialogWithIt() throws Exception {
        fake.emit("A", "Page.javascriptDialogOpening", "alert");
        assertNotNull(awaitDialog("A"));
        JsonObject detach = new JsonObject();
        detach.addProperty("method", "Target.detachedFromTarget");
        JsonObject p = new JsonObject(); p.addProperty("sessionId", "A"); p.addProperty("targetId", "T");
        detach.add("params", p);
        fake.socket.send(detach.toString());
        awaitNoDialog("A");
        assertNull("页签都没了，弹窗不再挂着", client.pendingDialog("A"));
    }

    @Test public void disconnectForgetsTheDialog() throws Exception {
        fake.emit("A", "Page.javascriptDialogOpening", "alert");
        assertNotNull(awaitDialog("A"));
        client.disconnect();
        assertNull(client.pendingDialog("A"));
    }

    @Test public void waitingForACommandThatIsNotThereAnyMoreFailsClearly() {
        JsonObject dialog = new JsonObject(); dialog.addProperty("type", "confirm"); dialog.addProperty("message", "m");
        CdpClient.DialogInterrupted gone = new CdpClient.DialogInterrupted("A", dialog, 999999, "Input.dispatchMouseEvent");
        assertTrue(gone.getMessage(), gone.getMessage().contains("confirm") && gone.getMessage().contains("dialog_accept"));
        try { client.awaitInterrupted(gone, 200); fail("应当报错"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("已经不在了")); }
    }

    @Test public void withoutAWatchTheDialogEventIsNotedButNothingIsInterrupted() throws Exception {
        fake.hold = true;
        Ran ran = new Ran(client, "A", "Runtime.evaluate");
        JsonObject command = fake.nextHeld();
        fake.emit("A", "Page.javascriptDialogOpening", "alert");
        fake.answer(command);
        assertNotNull("没登记策略的会话：命令照常等结果", ran.outcome());
        assertEquals("alert", awaitDialog("A").get("type").getAsString());
    }
}
