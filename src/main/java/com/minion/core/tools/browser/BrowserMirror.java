package com.minion.core.tools.browser;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.Base64;

/**
 * 右侧「浏览器」面板的实时画面来源（内网浏览器方案 BR13 / P2-1）：一条独立的只读调试连接，附着到指定的页签上收画面帧。
 *
 * <p>不碰 {@link BrowserSession} 的连接和锁：只读 Chrome 的调试端口，唯一的写操作是帧回执（{@code Page.screencastFrameAck}）。
 * 帧不进 {@link CdpClient} 的事件环形缓冲（{@link CdpClient.FrameListener}）。2 秒没有新帧（窗口最小化 / 被遮挡 / 109 上的差异）时
 * 每 1.5 秒抓一张截图兜底。Chrome 没在监听时只显示「未启动」，<b>绝不启动 Chrome</b>。面板不可见时必须 {@link #stop()}：线程、连接都关掉。
 *
 * <p>线程：一个守护线程负责连接 / 重连 / 兜底截图；帧在 OkHttp 的读线程上到（监听者要轻，自己转线程）。
 * {@link Source} 会在镜像线程上调，里面可能拿会话的锁——所以 {@link #stop()} 直接断连接，不等线程。
 */
public final class BrowserMirror implements AutoCloseable {

    /** 一帧画面和它的位置信息（都在镜像线程或读线程上调；实现里自己转界面线程）：offsetX / offsetY = 这一帧在页面上的位置，viewportWidth / viewportHeight = 视口大小（兜底截图四项都是 0） */
    public interface Listener {
        void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight);
        /** 连接状态：connected = 现在收得到画面；text 是给用户看的一句 */
        void status(String text, boolean connected);
        /** 开始镜像另一个页签 */
        void target(String targetId);
    }

    /** 去哪儿找 Chrome、附着哪个页签（面板实现；都在镜像线程上调） */
    public interface Source {
        /** 浏览器级调试端点；Chrome 没在监听 / 没配置时 null。只查询，不能启动 Chrome */
        String browserEndpoint();
        /** 要镜像的页签；没有页签是空串 */
        String targetId();
        /** false = 不收帧（tools.json 的 browser.screencast=false），只连着看状态 */
        boolean screencastEnabled();
    }

    /** 多久回头看一眼端点和目标页签（切页签之后最迟这么久跟上） */
    static final long CHECK_MS = 1500;
    /** 这么久没有新帧就当画面停了，开始截图兜底 */
    static final long IDLE_MS = 2000;
    /** 兜底截图的间隔 */
    static final long POLL_MS = 1500;
    static final int FRAME_QUALITY = 60, SHOT_QUALITY = 50, MAX_WIDTH = 1100, MAX_HEIGHT = 700, EVERY_NTH = 2;

    private final Source source;
    private final Listener listener;
    /** 每秒最多交给监听者几帧（0 = 不限）：到得更密的推流帧照样回执，只是不交出去（browser.screencast.fps，省 CPU） */
    private final int maxFps;
    /** 上一帧交给监听者的时间 */
    private volatile long lastDeliveredAt;
    private final Object startStop = new Object();
    private Thread worker;
    private volatile boolean running;
    /** 被换页签 / 换端点时置位：下一圈立刻重查，不用等 CHECK_MS */
    private volatile boolean poked;
    private volatile CdpClient client;
    private volatile boolean screencast;
    /** 最近一帧推流帧到的时间（连接刚建好时也记一次，兜底截图从这之后 2 秒才开始） */
    private volatile long lastFrameAt;

    public BrowserMirror(Source source, Listener listener) {
        this(source, listener, 0);
    }

    /** @param maxFps 每秒最多交给监听者几帧（<= 0 = 不限） */
    public BrowserMirror(Source source, Listener listener, int maxFps) {
        if (source == null || listener == null) throw new IllegalArgumentException("BrowserMirror 需要 Source 和 Listener");
        this.source = source;
        this.listener = listener;
        this.maxFps = maxFps <= 0 ? 0 : maxFps;
    }

    /** 开始（已经在跑就只当催一下）；Chrome 没起来也没关系——线程会每 1.5 秒看一眼，起来了自动连上 */
    public void start() {
        synchronized (startStop) {
            running = true;
            if (worker == null || !worker.isAlive()) {
                worker = new Thread(this::loop, "minion-browser-mirror");
                worker.setDaemon(true);
                worker.start();
            }
        }
    }

    /** 停：先断连接（面板已经看不到了，别再占 Chrome），再叫停线程。不阻塞等线程 */
    public void stop() {
        CdpClient current;
        synchronized (startStop) {
            running = false;
            current = client;
        }
        if (current != null) current.disconnect();
        Thread thread = worker;
        if (thread != null && thread != Thread.currentThread()) thread.interrupt();
    }

    /** 面板切了页签 / 换了会话：让它尽快重查目标 */
    public void poke() { poked = true; }

    public boolean running() { return running; }

    /** 镜像线程还在不在（测试用：停了之后等它真的退出） */
    boolean workerAlive() {
        Thread thread = worker;
        return thread != null && thread.isAlive();
    }

    @Override public void close() { stop(); }

    private void loop() {
        CdpClient mine = null;
        String endpoint = null, targetId = "", sessionId = null;
        long lastCheckAt = 0, lastPollAt = 0;
        lastStatusKey = "";
        while (running) {
            long now = System.currentTimeMillis();
            try {
                if (now - lastCheckAt >= CHECK_MS || poked) {
                    lastCheckAt = now;
                    poked = false;
                    String found = source.browserEndpoint();
                    String target = found == null ? "" : source.targetId();
                    boolean stream = source.screencastEnabled();
                    if (found == null) {
                        drop("未启动：Chrome 还没有起来（模型第一次用浏览器工具时会自动启动）", false);
                        endpoint = null; targetId = ""; sessionId = null; mine = null;
                    } else if (target.isEmpty()) {
                        drop("Chrome 已启动，但没有可以显示的页签", false);
                        endpoint = null; targetId = ""; sessionId = null; mine = null;
                    } else if (mine == null || !found.equals(endpoint) || !target.equals(targetId) || stream != screencast) {
                        // 新连接 / 换了端点 / 换了页签 / 推流开关变了：旧连接整个不要（旧页签的 startScreencast 随连接一起失效）
                        if (mine != null) mine.disconnect();
                        CdpClient fresh = new CdpClient(5000, 10000);
                        final CdpClient owner = fresh;
                        fresh.setFrameListener((sid, params) -> deliver(owner, sid, params, true));
                        try {
                            fresh.connect(found);
                            JsonObject attach = new JsonObject();
                            attach.addProperty("targetId", target);
                            attach.addProperty("flatten", true);
                            String sid = text(fresh.command(CdpClient.BROWSER, "Target.attachToTarget", attach), "sessionId");
                            if (sid.isEmpty()) throw new IOException("附着页签失败");
                            fresh.command(sid, "Page.enable", new JsonObject());
                            if (stream) {
                                JsonObject cast = new JsonObject();
                                cast.addProperty("format", "jpeg");
                                cast.addProperty("quality", FRAME_QUALITY);
                                cast.addProperty("maxWidth", MAX_WIDTH);
                                cast.addProperty("maxHeight", MAX_HEIGHT);
                                cast.addProperty("everyNthFrame", EVERY_NTH);
                                fresh.command(sid, "Page.startScreencast", cast);
                            }
                            mine = fresh;
                            client = fresh;
                            endpoint = found;
                            targetId = target;
                            sessionId = sid;
                            screencast = stream;
                            lastFrameAt = now;
                            lastPollAt = 0;
                            listener.target(target);
                            report(stream ? "已连接" : "已连接（实时画面已关：只看状态）", true);
                        } catch (IOException | RuntimeException problem) {
                            fresh.disconnect();
                            if (client == fresh) client = null;
                            mine = null; endpoint = null; targetId = ""; sessionId = null;
                            report("连接失败：" + problem.getMessage(), false);
                        }
                    }
                }
                if (mine != null && sessionId != null) {
                    if (!mine.isConnected()) {           // Chrome 关了 / 调试连接断了：下一圈重查端点
                        drop("连接已断开", false);
                        mine.disconnect(); mine = null; endpoint = null; sessionId = null; client = null;
                    } else if (screencast && now - lastFrameAt >= IDLE_MS && now - lastPollAt >= POLL_MS) {
                        // 兜底：画面停了（最小化 / 被遮挡）就定时抓一张
                        lastPollAt = now;
                        try {
                            JsonObject shot = new JsonObject();
                            shot.addProperty("format", "jpeg");
                            shot.addProperty("quality", SHOT_QUALITY);
                            deliver(mine, sessionId, mine.command(sessionId, "Page.captureScreenshot", shot), false);
                            // 不动 lastFrameAt：截图不算「画面回来了」，下一张只按 POLL_MS 的间隔来；真有推流帧到了它自己会把 lastFrameAt 推上去
                        } catch (IOException | RuntimeException shotFailed) {
                            report("截图失败：" + shotFailed.getMessage(), false);
                        }
                    }
                }
            } catch (RuntimeException problem) {
                report("镜像出错：" + problem.getMessage(), false);
            }
            if (!running) break;
            try { Thread.sleep(200); }
            catch (InterruptedException interrupted) { break; }
        }
        if (mine != null) mine.disconnect();
        if (client == mine) client = null;
        // 停了之后又被很快 start()：那一次 start() 看到本线程还没退就没有另起线程——由本线程在退出前补起一个
        synchronized (startStop) { if (worker == Thread.currentThread()) worker = null; }
        if (running) start();
    }

    private void drop(String text, boolean connected) {
        CdpClient old = client;
        client = null;
        if (old != null) old.disconnect();
        report(text, connected);
    }

    /** 上一次报出去的状态（只在镜像线程上碰） */
    private String lastStatusKey = "";

    /** 同一句状态不重复报：Chrome 没起来时每 1.5 秒查一次，面板不需要一直重画同一行字 */
    private void report(String text, boolean connected) {
        String key = (connected ? "+" : "-") + text;
        if (key.equals(lastStatusKey)) return;
        lastStatusKey = key;
        listener.status(text, connected);
    }

    /** 一帧（startScreencast 推来的，带 metadata）或一张兜底截图（没有位置信息）；先回执再交出去 */
    private void deliver(CdpClient from, String sid, JsonObject params, boolean pushed) {
        if (pushed) {
            lastFrameAt = System.currentTimeMillis();
            if (params.has("sessionId") && !params.get("sessionId").isJsonNull()) {
                JsonObject ack = new JsonObject();
                ack.add("sessionId", params.get("sessionId"));
                from.notify(sid, "Page.screencastFrameAck", ack);
            }
            // 到得太密：回执照发（不让 Chrome 停下来），这一帧不交给面板
            if (maxFps > 0 && lastFrameAt - lastDeliveredAt < 1000L / maxFps) return;
        }
        String data = text(params, "data");
        if (data.isEmpty()) return;
        byte[] jpeg;
        try { jpeg = Base64.getDecoder().decode(data); }
        catch (IllegalArgumentException broken) { return; }
        JsonObject meta = params.has("metadata") && params.get("metadata").isJsonObject() ? params.getAsJsonObject("metadata") : null;
        // 元数据（ScreencastFrameMetadata）：offsetX / offsetY 是这一帧在页面上的位置，deviceWidth / deviceHeight 是视口大小；兜底截图没有这些
        lastDeliveredAt = System.currentTimeMillis();
        listener.frame(jpeg, number(meta, "offsetX"), number(meta, "offsetY"), number(meta, "deviceWidth"), number(meta, "deviceHeight"));
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static int number(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : 0;
    }
}
