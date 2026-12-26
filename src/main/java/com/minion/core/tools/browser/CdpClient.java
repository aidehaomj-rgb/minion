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
    private final AtomicLong networkActivitySeq = new AtomicLong();
    private final Map<String,java.util.LinkedHashSet<String>> inflightRequests=new ConcurrentHashMap<String,java.util.LinkedHashSet<String>>();
    private static final int MAX_INFLIGHT_PER_SESSION=4096;
    public long networkActivitySequence(){return networkActivitySeq.get();}
    /** Bounded copy of current CDP events, isolated to the attached session. */
    public List<JsonObject> boundedEvents(String sessionId, int limit) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        int start = Math.max(0, events.size() - Math.max(1, limit));
        for (int i = start; i < events.size(); i++) {
            JsonObject e = events.get(i);
            String sid = value(e, "sessionId");
            if (sessionId == null || sessionId.equals(sid) || (sessionId.isEmpty() && sid.isEmpty())) out.add(e.deepCopy());
        }
        return out;
    }
    public int inflightCount(String sessionId){
        String sid=sessionId==null?String.valueOf(defaultSessionId):sessionId;
        java.util.LinkedHashSet<String> requests=inflightRequests.get(sid);
        synchronized(this){return requests==null?0:requests.size();}
    }
    private void trackNetwork(JsonObject msg) {
        String method=value(msg,"method");if(!method.startsWith("Network."))return;
        JsonObject p=params(msg);String id=value(p,"requestId");if(id.isEmpty())return;
        String sid=value(msg,"sessionId");if(sid.isEmpty())sid=String.valueOf(defaultSessionId);
        if("Network.requestWillBeSent".equals(method)) {
            String type=value(p,"type");if("WebSocket".equals(type)||"EventSource".equals(type))return;
            synchronized(this) {
                java.util.LinkedHashSet<String> requests=inflightRequests.get(sid);
                if(requests==null){requests=new java.util.LinkedHashSet<String>();inflightRequests.put(sid,requests);}
                if(requests.size()>=MAX_INFLIGHT_PER_SESSION) {
                    java.util.Iterator<String> it=requests.iterator();if(it.hasNext()){it.next();it.remove();}
                }
                requests.add(id);
            }
            networkActivitySeq.incrementAndGet();
        } else if("Network.loadingFinished".equals(method)||"Network.loadingFailed".equals(method)) {
            synchronized(this){java.util.LinkedHashSet<String> requests=inflightRequests.get(sid);if(requests!=null)requests.remove(id);}
            networkActivitySeq.incrementAndGet();
        }
    }
    private void clearInflight(String sessionId) {
        synchronized(this){if(sessionId==null)inflightRequests.clear();else inflightRequests.remove(sessionId);}
    }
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
        default void targetCrashed(String sessionId) { }
    }

    private volatile SessionListener sessionListener;

    public void setSessionListener(SessionListener listener) { this.sessionListener = listener; }

    /**
     * 浏览器级的 target 发现事件（Target.setDiscoverTargets 之后才来）：Target.targetCreated / targetInfoChanged / targetDestroyed（内网浏览器方案 BR4）。
     * 在 OkHttp 的读线程上调，实现里只碰并发表。这三种事件只交给监听者，不进 {@link #events} 环形缓冲、也不占事件序号——
     * 否则它们会把网络 / 下载事件挤出缓冲，让「事件缓冲已截断」的判断误报。
     */
    public interface TargetListener {
        void targetCreated(JsonObject targetInfo);
        void targetInfoChanged(JsonObject targetInfo);
        void targetDestroyed(String targetId);
    }

    private volatile TargetListener targetListener;

    public void setTargetListener(TargetListener listener) { this.targetListener = listener; }

    /**
     * 主框架导航事件（Page.frameNavigated，只报各会话自己的根文档；内网浏览器方案 BR8）：站点策略靠它知道页签换到了哪个地址。
     * 在 OkHttp 的读线程上调，实现里只碰 volatile 字段 / 并发表。事件照旧进 {@link #events}，这里只是多告诉监听者一声。
     */
    public interface NavigationListener {
        void mainFrameNavigated(String sessionId, String frameId, String url);
    }

    private volatile NavigationListener navigationListener;

    public void setNavigationListener(NavigationListener listener) { this.navigationListener = listener; }

    public interface DownloadListener {
        void event(String method, JsonObject params);
    }
    private volatile DownloadListener downloadListener;
    public void setDownloadListener(DownloadListener listener) { this.downloadListener = listener; }

    /**
     * 页面画面帧（Page.startScreencast 之后 Chrome 推的 Page.screencastFrame；内网浏览器方案 BR13）。
     * 在 OkHttp 的读线程上调，实现里只碰并发表 / volatile 字段。帧只交给监听者，不进 {@link #events} 环形缓冲、也不占事件序号——
     * 一帧 base64 JPEG 几十 KB，500 帧就是几十 MB，还会把网络 / 下载事件挤出缓冲。回执用 {@link #notify}（只发不等）。
     */
    public interface FrameListener {
        void frame(String sessionId, JsonObject params);
    }

    private volatile FrameListener frameListener;

    public void setFrameListener(FrameListener listener) { this.frameListener = listener; }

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
        clearInflight(null);
        events.clear(); // 不能把上一个标签页的诊断当成本页证据
        openDialogs.clear();   // 会话都没了，记着的弹窗和弹窗策略一并作废
        dialogWatches.clear();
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
        return send(null, method, params, true);
    }

    /**
     * 在指定会话上发命令（浏览器端点 + 扁平化附着）。
     * sessionId 为 null 用默认会话；{@link #BROWSER} 表示浏览器级命令；其余为 Target.attachToTarget 返回的 sessionId。
     * 没有任何会话时等同于 {@link #command(String, JsonObject)}（保持子类/测试替身的覆写有效）。
     */
    public JsonObject command(String sessionId, String method, JsonObject params) throws IOException {
        String sid = sessionId == null ? defaultSessionId : sessionId;
        if (sid == null) return command(method, params);
        return send(sid, method, params, true, commandTimeoutMs);
    }

    /**
     * 同上，但这一条命令最多等 {@code timeoutMs}：给「可能卡住、又不值得等满默认超时」的查询用——比如页面看不见时的截图
     * （旧版 Chrome 上它一直不回来）。sessionId 为 null 时用默认会话；{@link #BROWSER} 表示浏览器级命令。
     */
    public JsonObject command(String sessionId, String method, JsonObject params, int timeoutMs) throws IOException {
        return send(sessionId == null ? defaultSessionId : sessionId, method, params, true, timeoutMs);
    }

    /**
     * 只发不等（内网浏览器方案 BR13）：给读线程上的回执用——在 onMessage 里等同一连接的响应会把自己堵死。
     * 回来的结果没人等，按 id 查不到 pending 就直接丢掉。没连接 / 已断开返回 false。
     */
    public boolean notify(String sessionId, String method, JsonObject params) {
        WebSocket current = socket;
        if (!connected || current == null) return false;
        JsonObject msg = new JsonObject();
        msg.addProperty("id", nextId.getAndIncrement());
        msg.addProperty("method", method);
        if (sessionId != null && !sessionId.isEmpty()) msg.addProperty("sessionId", sessionId);
        if (params != null) msg.add("params", params);
        return current.send(msg.toString());
    }

    /**
     * 发命令并等结果。{@code watchDialogs}：这个会话登记了弹窗策略时，等的过程中出现页面弹窗就按策略处理
     * （{@link DialogWatch}）；登记了「不替用户处理」的策略时抛 {@link DialogInterrupted}，命令留在 {@link #pending} 里。
     */
    private JsonObject send(String sessionId, String method, JsonObject params, boolean watchDialogs) throws IOException {
        return send(sessionId, method, params, watchDialogs, commandTimeoutMs);
    }

    private JsonObject send(String sessionId, String method, JsonObject params, boolean watchDialogs, int timeoutMs) throws IOException {
        if (!connected) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        int id = nextId.getAndIncrement();
        JsonObject msg = new JsonObject();
        msg.addProperty("id", id);
        msg.addProperty("method", method);
        if (sessionId != null && !sessionId.isEmpty()) msg.addProperty("sessionId", sessionId);
        if (params != null) msg.add("params", params);
        Pending p = new Pending(sessionId == null ? defaultSessionId : sessionId);
        pending.put(id, p);
        if (!socket.send(msg.toString())) {
            // send 返回 false 说明连接已断开(对端关闭/失败),立即失败而非等待超时
            pending.remove(id);
            String reason = error != null ? error : "连接已断开";
            throw new IOException(reason + ",命令发送失败: " + method);
        }
        DialogWatch watch = watchDialogs && sessionId != null && !sessionId.isEmpty() ? dialogWatches.get(sessionId) : null;
        synchronized (p) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (p.result == null && p.err == null) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    // 超时了也先看一眼是不是弹窗挡着：是就按「被弹窗打断」报，别报成一句干巴巴的超时
                    JsonObject late = watch == null ? null : openDialogs.get(sessionId);
                    if (late != null && late.get("__minionHandled") == null) throw new DialogInterrupted(sessionId, late, id, method);
                    pending.remove(id);
                    throw new IOException("CDP 命令超时(" + timeoutMs + "ms): " + method);
                }
                if (watch != null) {
                    JsonObject dialog = openDialogs.get(sessionId);
                    if (dialog != null && dialog.get("__minionHandled") == null) {
                        CdpClient.DialogWatch.Decision decision = watch.onDialog(publicDialog(dialog));
                        if (decision == null || decision == CdpClient.DialogWatch.Decision.RETURN)
                            throw new DialogInterrupted(sessionId, dialog, id, method);   // 不从 pending 里拿掉：弹窗处理完它自己会回来
                        // 替用户处理：先记上，同一个弹窗不让并发的另一条命令再处理一遍
                        dialog.addProperty("__minionHandled", decision == CdpClient.DialogWatch.Decision.ACCEPT ? "accept" : "dismiss");
                        try {
                            // 自动处理只点「确定」或「取消」，不往 prompt 里填任何东西（prompt 由 BrowserSession 一律交回来问）
                            handleJavaScriptDialog(sessionId, decision == CdpClient.DialogWatch.Decision.ACCEPT, null);
                        } catch (IOException | RuntimeException alreadyGone) { /* 弹窗已经不在了（比如用户自己点了）：接着等命令的结果 */ }
                    }
                }
                try { p.wait(watch == null ? remain : Math.min(remain, DIALOG_POLL_MS)); }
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

    /**
     * 只取某一条页签会话上的事件（浏览器对标优化 P0-2，2026-12-25）：会话监视器收窄之后一次调用固定在自己的页签上，
     * network / console 这些查询不能再跟着连接上「默认会话」走，否则一个对话会读到另一个对话页签上的记录。
     * sessionId 为 null = 不带会话的那些事件（浏览器级、直连）
     */
    public List<JsonObject> events(String sessionId, String methodPrefix) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : events)
            if (e.has("method") && e.get("method").getAsString().startsWith(methodPrefix) && belongsToSession(e, sessionId)) out.add(e);
        return out;
    }

    /** 同 {@link #eventsSince}，只取某一条页签会话上的事件 */
    public List<JsonObject> eventsSince(String sessionId, String prefix, long cursor) {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonObject e : events(sessionId, prefix))
            if (e.has("__minionSequence") && e.get("__minionSequence").getAsLong() > cursor) out.add(e.deepCopy());
        return out;
    }

    private static boolean belongsToSession(JsonObject e, String sessionId) {
        String sid = e.has("sessionId") && !e.get("sessionId").isJsonNull() ? e.get("sessionId").getAsString() : null;
        return sessionId == null || sessionId.isEmpty() ? sid == null : sessionId.equals(sid);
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
                if (notifyTargetListener(msg)) return;
                if (notifyFrameListener(msg)) return;   // 画面帧：只交给监听者，不进环形缓冲（内网浏览器方案 BR13）
                notifyNavigationListener(msg);
                trackNetwork(msg);
                String eventMethod = value(msg, "method");
                if (eventMethod.endsWith("downloadWillBegin") || eventMethod.endsWith("downloadProgress")) {
                    DownloadListener listener = downloadListener;
                    if (listener != null) listener.event(eventMethod, params(msg));
                }
                msg.addProperty("__minionSequence", eventSequence.incrementAndGet());
                msg.addProperty("__minionReceivedAt", System.currentTimeMillis());
                events.add(msg);
                if (events.size() > MAX_EVENTS) events.remove(0);
                notifySessionListener(msg);
                noteDialog(msg);
            }
        } catch (Exception ignored) { } // 非 JSON 消息忽略
    }

    /** 画面帧交给监听者；是画面帧事件且有人监听 = true（调用方就不把它当普通事件记了）。
     *  监听者抛出来的异常由 onMessage 外层那一句兜住，不拖垮读线程——这里不再包一层 */
    private boolean notifyFrameListener(JsonObject msg) {
        FrameListener listener = frameListener;
        if (listener == null || !"Page.screencastFrame".equals(value(msg, "method"))) return false;
        listener.frame(msg.has("sessionId") ? value(msg, "sessionId") : null, params(msg));
        return true;
    }

    private static JsonObject params(JsonObject msg) {
        return msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
    }

    /** target 发现事件交给监听者；是发现事件且有人监听 = true（调用方就不把它当普通事件记了） */
    private boolean notifyTargetListener(JsonObject msg) {
        TargetListener listener = targetListener;
        if (listener == null) return false;
        String method = value(msg, "method");
        boolean created = "Target.targetCreated".equals(method), changed = "Target.targetInfoChanged".equals(method);
        if (!created && !changed && !"Target.targetDestroyed".equals(method)) return false;
        JsonObject p = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        try {
            if (created || changed) {
                JsonObject info = p.has("targetInfo") && p.get("targetInfo").isJsonObject() ? p.getAsJsonObject("targetInfo") : null;
                if (info != null) {
                    if (created) listener.targetCreated(info); else listener.targetInfoChanged(info);
                }
            } else {
                String targetId = value(p, "targetId");
                if (!targetId.isEmpty()) listener.targetDestroyed(targetId);
            }
        } catch (RuntimeException listenerBug) { return true; }   // 监听者出错不能连累读线程
        return true;
    }

    /** 主框架导航（Page.frameNavigated 且没有 parentId）告诉监听者；子框架的、没有地址的不报。监听者出错不能连累读线程 */
    private void notifyNavigationListener(JsonObject msg) {
        NavigationListener listener = navigationListener;
        if (!"Page.frameNavigated".equals(value(msg, "method"))) return;
        JsonObject p = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        JsonObject frame = p.has("frame") && p.get("frame").isJsonObject() ? p.getAsJsonObject("frame") : null;
        if (frame == null || frame.has("parentId") && !frame.get("parentId").isJsonNull()) return;
        String url = value(frame, "url");
        if (url.isEmpty()) return;
        String sessionId=msg.has("sessionId")?value(msg,"sessionId"):String.valueOf(defaultSessionId);
        clearInflight(sessionId);
        if(listener!=null)try { listener.mainFrameNavigated(value(msg, "sessionId"), value(frame, "id"), url); }
        catch (RuntimeException listenerBug) { }
    }

    private void notifySessionListener(JsonObject msg) {
        SessionListener listener = sessionListener;
        String method=value(msg,"method");
        if ("Inspector.targetCrashed".equals(method)) {
            String crashed=msg.has("sessionId")?value(msg,"sessionId"):null;
            for(java.util.Iterator<Map.Entry<Integer,Pending>> it=pending.entrySet().iterator();it.hasNext();) {
                Map.Entry<Integer,Pending> entry=it.next();Pending pending=entry.getValue();
                if(java.util.Objects.equals(crashed,pending.sessionId)) {
                    synchronized(pending){pending.err="页面目标已崩溃";pending.notifyAll();}it.remove();
                }
            }
            clearInflight(crashed==null?String.valueOf(defaultSessionId):crashed);if(listener!=null)listener.targetCrashed(crashed);return;
        }
        if (listener == null || !"Target.attachedToTarget".equals(method)
                && !"Target.detachedFromTarget".equals(method)) return;
        JsonObject p = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        String sessionId = value(p, "sessionId");
        if("Target.detachedFromTarget".equals(method))clearInflight(sessionId);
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
        clearInflight(null);
        openDialogs.clear();
        dialogWatches.clear();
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
        clearInflight(null);
        openDialogs.clear();
        dialogWatches.clear();
    }

    // ==================== 页面上的 JS 弹窗（内网浏览器方案 BR3，2026-12-15） ====================

    /**
     * 弹窗出现了怎么办（BrowserSession 按配置登记在每个页签会话上；没有登记 = 不看弹窗，和以前一样）。
     * ACCEPT / DISMISS：替用户处理掉，接着等命令的结果；RETURN：不处理，带着弹窗信息返回（{@link DialogInterrupted}），命令还挂在连接上。
     * 页面卡在弹窗上时，发到这个页面的命令（鼠标、键盘、求值、取节点……）都要等到弹窗关掉才回来；只有处理弹窗的那一条不用等。
     */
    public interface DialogWatch {
        enum Decision { ACCEPT, DISMISS, RETURN }
        Decision onDialog(JsonObject dialog);
    }

    /** 一条命令被页面弹窗打断了：弹窗还开着，这条命令还挂在连接上（弹窗处理完它的结果才会回来，见 {@link #awaitInterrupted}） */
    public static final class DialogInterrupted extends IOException {
        public final String sessionId;
        public final JsonObject dialog;
        public final int commandId;
        public final String method;

        DialogInterrupted(String sessionId, JsonObject dialog, int commandId, String method) {
            super("页面弹出了 " + value(dialog, "type") + " 弹窗，操作被挡住：" + value(dialog, "message")
                    + "；用 BrowserAction dialog_accept / dialog_dismiss 处理之后才能继续");
            this.sessionId = sessionId; this.dialog = dialog; this.commandId = commandId; this.method = method;
        }
    }

    /** 弹窗来去（BrowserSession 登记：给「等待用户」的提示、台账用）；在 OkHttp 的读线程上调，只碰并发表 */
    public interface DialogListener {
        void dialogOpened(String sessionId, JsonObject dialog);
        void dialogClosed(String sessionId, String result);
    }

    /** 挂着的弹窗，键是它所在会话的 id；弹窗在哪个 frame 弹出，事件就带哪个会话（跨进程 iframe 有自己的会话） */
    private final ConcurrentHashMap<String, JsonObject> openDialogs = new ConcurrentHashMap<String, JsonObject>();
    private final ConcurrentHashMap<String, DialogWatch> dialogWatches = new ConcurrentHashMap<String, DialogWatch>();
    private volatile DialogListener dialogListener;
    /** 登记了弹窗策略的会话上，等命令结果时多久看一眼弹窗事件 */
    private static final long DIALOG_POLL_MS = 50;

    public void setDialogListener(DialogListener listener) { this.dialogListener = listener; }

    /** 这个页签会话的弹窗策略；null = 不看弹窗 */
    public void setDialogWatch(String sessionId, DialogWatch watch) {
        if (sessionId == null || sessionId.isEmpty()) return;
        if (watch == null) dialogWatches.remove(sessionId); else dialogWatches.put(sessionId, watch);
    }

    /** 这个会话的页面上挂着的弹窗（type / message / defaultPrompt / url …）；没有 = null */
    public JsonObject pendingDialog(String sessionId) {
        JsonObject dialog = rawPendingDialog(sessionId);
        return dialog == null ? null : publicDialog(dialog);
    }

    /** 同上，但是登记着的那个对象本身（给「这个弹窗还挂着吗」按对象认，见 {@link #isPendingDialog}）；外面要拿去给模型看的用 {@link #pendingDialog} */
    JsonObject rawPendingDialog(String sessionId) {
        return sessionId == null ? null : openDialogs.get(sessionId);
    }

    /** 这个弹窗现在还挂着吗：按对象认，哪个会话上都行（有的被打断记录里没带会话 id）。同一个会话上后来又弹了别的不算——哪怕类型和文字一模一样 */
    boolean isPendingDialog(JsonObject dialog) {
        if (dialog == null) return false;
        for (JsonObject open : openDialogs.values()) if (open == dialog) return true;
        return false;
    }

    /** 处理挂着的弹窗；不看弹窗策略（它正是要在弹窗开着的时候发出去的那一条） */
    public void handleJavaScriptDialog(String sessionId, boolean accept, String promptText) throws IOException {
        JsonObject p = new JsonObject();
        p.addProperty("accept", accept);
        if (promptText != null) p.addProperty("promptText", promptText);
        send(sessionId, "Page.handleJavaScriptDialog", p, false);
    }

    /** 等一条被打断的命令回来（弹窗处理之后）；超时抛 IOException */
    public JsonObject awaitInterrupted(DialogInterrupted interrupted, long timeoutMs) throws IOException {
        Pending p = pending.get(interrupted.commandId);
        if (p == null) throw new IOException("被打断的命令已经不在了（连接断开或页签关闭）: " + interrupted.method);
        synchronized (p) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (p.result == null && p.err == null) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) throw new IOException("弹窗处理之后命令没有回来(" + timeoutMs + "ms): " + interrupted.method);
                try { p.wait(remain); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("命令等待被中断: " + interrupted.method); }
            }
        }
        pending.remove(interrupted.commandId);
        if (p.err != null) throw new IOException(p.err);
        return p.result.has("result") ? p.result.getAsJsonObject("result") : new JsonObject();
    }

    /** 给外面看的弹窗信息：去掉内部字段 */
    static JsonObject publicDialog(JsonObject dialog) {
        JsonObject out = dialog.deepCopy();
        out.remove("__minionHandled");
        return out;
    }

    /** 弹窗事件与页签会话的detach：都在读线程上，只碰并发表 */
    private void noteDialog(JsonObject msg) {
        String method = value(msg, "method");
        if ("Target.detachedFromTarget".equals(method)) {
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            String gone = value(params, "sessionId");
            openDialogs.remove(gone);
            dialogWatches.remove(gone);
            return;
        }
        if (!method.startsWith("Page.javascriptDialog")) return;
        String sessionId = value(msg, "sessionId");
        JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
        DialogListener listener = dialogListener;
        if ("Page.javascriptDialogOpening".equals(method)) {
            JsonObject dialog = params.deepCopy();
            dialog.addProperty("sessionId", sessionId);
            openDialogs.put(sessionId, dialog);
            if (listener != null) listener.dialogOpened(sessionId, publicDialog(dialog));
        } else if ("Page.javascriptDialogClosed".equals(method)) {
            JsonObject gone = openDialogs.remove(sessionId);
            if (listener != null && gone != null) listener.dialogClosed(sessionId, value(params, "result"));
        }
    }

    private static class Pending {
        final String sessionId;
        Pending(String sessionId){this.sessionId=sessionId;}
        JsonObject result;
        String err;
    }
}
