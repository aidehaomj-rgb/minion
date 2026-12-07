package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CDP 客户端:okhttp WebSocket 直连 Chrome 调试端点。
 * 命令/响应按自增 id 匹配;事件推入环形缓冲(上限 MAX_EVENTS)供 BrowserDebug 查询。
 */
public class CdpClient extends WebSocketListener {

    private static final int MAX_EVENTS = 500;

    private final int connectTimeoutMs;
    private final int commandTimeoutMs;
    private final List<JsonObject> events = new CopyOnWriteArrayList<JsonObject>();
    private final Map<Integer, Pending> pending = new ConcurrentHashMap<Integer, Pending>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final AtomicLong eventSequence = new AtomicLong();
    /**
     * 浏览器级命令（Target.* / Browser.*）的会话标识：显式传它表示「不带 sessionId」。
     * 传 null 则用当前默认会话（{@link #defaultSession()}），两者都没有时走直连页面端点的老路径。
     */
    public static final String BROWSER = "";

    private volatile WebSocket socket;
    private volatile String error;
    private volatile boolean connected;
    /** 扁平化附着的当前会话（Target.attachToTarget flatten=true 返回的 sessionId）；直连页面端点时为 null */
    private volatile String defaultSessionId;
    private CountDownLatch openLatch;

    public CdpClient(int connectTimeoutMs, int commandTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
        this.commandTimeoutMs = commandTimeoutMs;
    }

    public boolean isConnected() { return connected; }

    /** 当前默认会话；null = 直连页面端点（消息不带 sessionId）。 */
    public String defaultSession() { return defaultSessionId; }

    /** 扁平化附着的会话变化（Target.setAutoAttach 之后浏览器主动挂上来的子目标：跨进程 iframe、worker）。 */
    public interface SessionListener {
        void attachedToTarget(String parentSessionId, String sessionId, String targetId, String type);
        void detachedFromTarget(String sessionId, String targetId);
    }

    private volatile SessionListener sessionListener;

    public void setSessionListener(SessionListener listener) { this.sessionListener = listener; }

    /** 切换默认会话（附着到别的页签时调用）；事件查询 events/eventsSince 只看默认会话的事件。 */
    public void setDefaultSession(String sessionId) { defaultSessionId = sessionId == null || sessionId.isEmpty() ? null : sessionId; }

    /** 主动断开当前页面端点（切换标签页/应用退出时使用）。 */
    public synchronized void disconnect() {
        connected = false;
        defaultSessionId = null;
        WebSocket current = socket;
        socket = null;
        if (current != null) current.close(1000, "switch target");
        for (Pending p : pending.values()) {
            synchronized (p) { p.err = "连接已切换"; p.notifyAll(); }
        }
        pending.clear();
        events.clear(); // 不能把上一个标签页的诊断当成本页证据
    }

    /** 连接(阻塞至握手完成或超时);失败抛 IOException */
    public void connect(String wsUrl) throws IOException {
        if (connected) return;
        WebSocket old = socket; socket = null;
        if (old != null) old.cancel();
        error = null; // 重连前清理上次断线遗留的 error,避免新握手被旧错误误判为失败
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // 长连接,命令层自行控制超时
                .build();
        openLatch = new CountDownLatch(1);
        socket = client.newWebSocket(new Request.Builder().url(wsUrl).build(), this);
        try {
            if (!openLatch.await(connectTimeoutMs, TimeUnit.MILLISECONDS)) {
                WebSocket timedOut = socket; socket = null;
                if (timedOut != null) timedOut.cancel();
                throw new IOException("连接 Chrome 超时: " + wsUrl);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            WebSocket canceled = socket; socket = null;
            if (canceled != null) canceled.cancel();
            throw new IOException("连接被中断");
        }
        if (error != null) throw new IOException("连接失败: " + error);
        connected = true;
    }

    /**
     * 发送命令并等待响应;未连接/超时/协议错误/断线抛 IOException。
     * 直连页面端点时消息不带 sessionId。
     */
    public JsonObject command(String method, JsonObject params) throws IOException {
        return send(null, method, params);
    }

    /**
     * 在指定会话上发命令（浏览器端点 + 扁平化附着）。
     * sessionId 为 null 用默认会话；{@link #BROWSER} 表示浏览器级命令；其余为 Target.attachToTarget 返回的 sessionId。
     * 没有任何会话时等同于 {@link #command(String, JsonObject)}（保持子类/测试替身的覆写有效）。
     */
    public JsonObject command(String sessionId, String method, JsonObject params) throws IOException {
        String sid = sessionId == null ? defaultSessionId : sessionId;
        if (sid == null) return command(method, params);
        return send(sid, method, params);
    }

    private JsonObject send(String sessionId, String method, JsonObject params) throws IOException {
        if (!connected) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        int id = nextId.getAndIncrement();
        JsonObject msg = new JsonObject();
        msg.addProperty("id", id);
        msg.addProperty("method", method);
        if (sessionId != null && !sessionId.isEmpty()) msg.addProperty("sessionId", sessionId);
        if (params != null) msg.add("params", params);
        Pending p = new Pending();
        pending.put(id, p);
        if (!socket.send(msg.toString())) {
            // send 返回 false 说明连接已断开(对端关闭/失败),立即失败而非等待超时
            pending.remove(id);
            String reason = error != null ? error : "连接已断开";
            throw new IOException(reason + ",命令发送失败: " + method);
        }
        synchronized (p) {
            long deadline = System.currentTimeMillis() + commandTimeoutMs;
            while (p.result == null && p.err == null) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    pending.remove(id);
                    throw new IOException("CDP 命令超时(" + commandTimeoutMs + "ms): " + method);
                }
                try { p.wait(remain); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    pending.remove(id);
                    throw new IOException("命令等待被中断: " + method);
                }
            }
        }
        pending.remove(id);
        if (p.err != null) throw new IOException(p.err);
        if (p.result.has("error")) {
            String msg2 = p.result.getAsJsonObject("error").has("message")
                    ? p.result.getAsJsonObject("error").get("message").getAsString() : "未知错误";
            throw new IOException("CDP 命令失败 " + method + ": " + msg2);
        }
        return p.result.has("result") ? p.result.getAsJsonObject("result") : new JsonObject();
    }

    /**
     * 按方法名前缀取事件(网络/console 调试用)。
     * 扁平化附着时一个连接上混着多个页签的事件，只返回当前默认会话的（浏览器级事件无 sessionId，归直连模式）。
     */
    public List<JsonObject> events(String methodPrefix) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : events) {
            if (e.has("method") && e.get("method").getAsString().startsWith(methodPrefix) && belongsToDefaultSession(e)) {
                out.add(e);
            }
        }
        return out;
    }

    /** 全部事件，不分会话（下载事件是浏览器级、不带 sessionId；附着模式的页签诊断也要跨会话看） */
    public List<JsonObject> allEvents(String methodPrefix) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : events) {
            if (e.has("method") && e.get("method").getAsString().startsWith(methodPrefix)) out.add(e);
        }
        return out;
    }

    private boolean belongsToDefaultSession(JsonObject e) {
        String sid = e.has("sessionId") && !e.get("sessionId").isJsonNull() ? e.get("sessionId").getAsString() : null;
        return sid == null ? defaultSessionId == null : sid.equals(defaultSessionId);
    }

    public long eventCursor() { return eventSequence.get(); }

    public List<JsonObject> eventsSince(String prefix, long cursor) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : events(prefix))
            if (e.has("__minionSequence") && e.get("__minionSequence").getAsLong() > cursor) out.add(e.deepCopy());
        return out;
    }

    /** 同 {@link #eventsSince}，但不分会话 */
    public List<JsonObject> allEventsSince(long cursor) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : events)
            if (e.has("__minionSequence") && e.get("__minionSequence").getAsLong() > cursor) out.add(e.deepCopy());
        return out;
    }

    public boolean hasEventGap(long cursor) {
        List<JsonObject> snapshot = new ArrayList<JsonObject>(events);
        return eventSequence.get() > cursor && (snapshot.isEmpty()
                || snapshot.get(0).get("__minionSequence").getAsLong() > cursor + 1);
    }

    @Override
    public void onOpen(WebSocket ws, Response response) {
        if (socket != null && socket != ws) return;
        socket = ws;
        error = null; // 握手成功即视为恢复:清除上次断线错误,否则重连后 connect 永远抛旧错误
        if (openLatch != null) openLatch.countDown();
    }

    @Override
    public void onMessage(WebSocket ws, String text) {
        if (ws != null && ws != socket) return; // 旧标签页/旧连接的迟到消息不能污染新页面
        try {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            if (msg.has("id") && !msg.get("id").isJsonNull()) {
                Pending p = pending.get(msg.get("id").getAsInt());
                if (p != null) {
                    synchronized (p) { p.result = msg; p.notifyAll(); }
                }
            } else if (msg.has("method")) {
                msg.addProperty("__minionSequence", eventSequence.incrementAndGet());
                msg.addProperty("__minionReceivedAt", System.currentTimeMillis());
                events.add(msg);
                if (events.size() > MAX_EVENTS) events.remove(0);
                notifySessionListener(msg);
            }
        } catch (Exception ignored) { } // 非 JSON 消息忽略
    }

    private void notifySessionListener(JsonObject msg) {
        SessionListener listener = sessionListener;
        if (listener == null || !"Target.attachedToTarget".equals(value(msg, "method"))
                && !"Target.detachedFromTarget".equals(value(msg, "method"))) return;
        JsonObject p = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        String sessionId = value(p, "sessionId");
        String targetId = value(p, "targetId");
        if ("Target.attachedToTarget".equals(value(msg, "method"))) {
            JsonObject info = p.has("targetInfo") && p.get("targetInfo").isJsonObject() ? p.getAsJsonObject("targetInfo") : new JsonObject();
            listener.attachedToTarget(value(msg, "sessionId"), sessionId, value(info, "targetId").isEmpty() ? targetId : value(info, "targetId"), value(info, "type"));
        } else if (listener != null) {
            listener.detachedFromTarget(sessionId, targetId);
        }
    }

    private static String value(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    /** 对端发起关闭(如用户关闭浏览器窗口):回发 close 完成握手,否则 onClosed 不会触发 */
    @Override
    public void onClosing(WebSocket ws, int code, String reason) {
        ws.close(code, reason);
    }

    /** 对端正常关闭:标记断线并唤醒所有等待中的命令立即失败 */
    @Override
    public void onClosed(WebSocket ws, int code, String reason) {
        if (ws != socket) return;
        connected = false;
        error = "连接已关闭";
        if (openLatch != null) openLatch.countDown();
        for (Pending p : pending.values()) {
            synchronized (p) { p.err = error; p.notifyAll(); }
        }
        pending.clear();
    }

    @Override
    public void onFailure(WebSocket ws, Throwable t, Response response) {
        if (ws != socket) return;
        connected = false;
        error = t == null ? "连接断开" : t.getMessage();
        if (openLatch != null) openLatch.countDown();
        for (Pending p : pending.values()) {
            synchronized (p) { p.err = error; p.notifyAll(); }
        }
        pending.clear();
    }

    private static class Pending {
        JsonObject result;
        String err;
    }
}
