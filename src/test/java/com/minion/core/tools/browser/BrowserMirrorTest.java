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
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 右侧「浏览器」面板的画面来源 {@link BrowserMirror}（内网浏览器方案 BR13）不靠 Chrome 的那一部分：
 * 用 MockWebServer 模拟浏览器级调试端点。盯着的是：另开一条连接附着到指定页签、帧交出去并且每一帧都回了执、
 * 不收帧时退成定时截图、Chrome 没在监听时只说「未启动」而且不来连、换了页签重新附着、停了之后不再有帧。
 * 这里不冒充 Chrome：真实 Chrome 上的那一份在 BrowserMirrorRealTest。
 */
public class BrowserMirrorTest {
    /** 一帧假 JPEG：magic 够了，镜像不解码 */
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3};
    private static final String JPEG_B64 = Base64.getEncoder().encodeToString(JPEG);

    /** 假的浏览器级调试端点：附着回一个 sessionId，startScreencast 之后推几帧，截图回一帧 */
    private static final class FakeChrome extends WebSocketListener {
        final List<JsonObject> messages = Collections.synchronizedList(new ArrayList<JsonObject>());
        final AtomicInteger acks = new AtomicInteger();
        /** 对端看到的关闭 / 断开次数 */
        final AtomicInteger closes = new AtomicInteger();
        volatile WebSocket socket;
        /** startScreencast 之后推几帧（0 = 一帧都不推，模拟窗口被遮挡） */
        volatile int framesToPush = 3;
        /** 好帧之后再推几帧解不开的（base64 是坏的） */
        volatile int badFrames = 0;

        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }
        @Override public void onClosing(WebSocket ws, int code, String reason) { closes.incrementAndGet(); ws.close(code, reason); }
        @Override public void onFailure(WebSocket ws, Throwable t, Response response) { closes.incrementAndGet(); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            messages.add(msg);
            String method = msg.has("method") ? msg.get("method").getAsString() : "";
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            if ("Page.screencastFrameAck".equals(method)) { acks.incrementAndGet(); return; }   // 只发不等：没有回复
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            JsonObject result = new JsonObject();
            if ("Target.attachToTarget".equals(method)) result.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            if ("Page.startScreencast".equals(method)) {
                for (int i = 0; i < framesToPush + badFrames; i++) push(ws, sessionId, i, i < framesToPush);
            }
            if ("Page.captureScreenshot".equals(method)) result.addProperty("data", JPEG_B64);
            JsonObject reply = new JsonObject();
            reply.addProperty("id", msg.get("id").getAsInt());
            if (!sessionId.isEmpty()) reply.addProperty("sessionId", sessionId);
            reply.add("result", result);
            ws.send(reply.toString());
        }

        /** 第 i 帧：好的带一帧假 JPEG 和位置信息，坏的 base64 是乱码 */
        private static void push(WebSocket ws, String sessionId, int i, boolean good) {
            JsonObject frame = new JsonObject();
            frame.addProperty("method", "Page.screencastFrame");
            frame.addProperty("sessionId", sessionId);
            JsonObject p = new JsonObject();
            p.addProperty("sessionId", "frame-" + i);
            p.addProperty("data", good ? JPEG_B64 : "***不是base64***");
            JsonObject meta = new JsonObject();
            meta.addProperty("offsetX", i); meta.addProperty("offsetY", 10); meta.addProperty("deviceWidth", 800); meta.addProperty("deviceHeight", 600);
            p.add("metadata", meta);
            frame.add("params", p);
            ws.send(frame.toString());
        }

        int count(String method) {
            int n = 0;
            synchronized (messages) { for (JsonObject m : messages) if (m.has("method") && method.equals(m.get("method").getAsString())) n++; }
            return n;
        }

        JsonObject first(String method) {
            synchronized (messages) { for (JsonObject m : messages) if (m.has("method") && method.equals(m.get("method").getAsString())) return m; }
            return null;
        }
    }

    /** 记下镜像交出来的东西 */
    private static final class Recorder implements BrowserMirror.Listener {
        final AtomicInteger frames = new AtomicInteger();
        final List<String> statuses = Collections.synchronizedList(new ArrayList<String>());
        final List<String> targets = Collections.synchronizedList(new ArrayList<String>());
        /** 每一帧交出来时的视口宽度：推流帧带 800，兜底截图是 0 */
        final List<Integer> widths = Collections.synchronizedList(new ArrayList<Integer>());
        volatile byte[] lastJpeg;
        volatile int offsetX = -1, viewportWidth = -1;

        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) {
            frames.incrementAndGet();
            lastJpeg = jpeg;
            this.offsetX = offsetX;
            this.viewportWidth = viewportWidth;
            widths.add(viewportWidth);
        }

        int pushedFrames() {
            int n = 0;
            synchronized (widths) { for (int w : widths) if (w == 800) n++; }
            return n;
        }
        @Override public void status(String text, boolean connected) { statuses.add(text); }
        @Override public void target(String targetId) { targets.add(targetId); }
    }

    /** 面板给镜像的「去哪儿找」；测试里直接改字段 */
    private static final class Where implements BrowserMirror.Source {
        volatile String endpoint;
        volatile String target = "T1";
        volatile boolean screencast = true;
        /** 镜像回头查了几次端点 */
        final AtomicInteger checks = new AtomicInteger();
        @Override public String browserEndpoint() { checks.incrementAndGet(); return endpoint; }
        @Override public String targetId() { return target; }
        @Override public boolean screencastEnabled() { return screencast; }
    }

    @org.junit.Rule public org.junit.rules.TemporaryFolder tmp = new org.junit.rules.TemporaryFolder();

    private MockWebServer browser;
    private FakeChrome fake;
    private final List<BrowserMirror> mirrors = new ArrayList<BrowserMirror>();
    private BrowserMirror mirror;
    private Recorder recorder;
    private Where where;

    @Before public void startFakeChrome() throws Exception {
        browser = new MockWebServer();
        fake = new FakeChrome();
        // 每次连接消耗一个应答：换页签 / 断线重连会再连，多备几个
        for (int i = 0; i < 8; i++) browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        where = new Where();
        where.endpoint = "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake";
        recorder = new Recorder();
        mirror = track(new BrowserMirror(where, recorder));
    }

    @After public void stopEverything() throws Exception {
        for (BrowserMirror m : mirrors) m.close();
        browser.shutdown();
    }

    private BrowserMirror track(BrowserMirror m) { mirrors.add(m); return m; }

    private static void eventually(String what, long timeoutMs, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    /** 镜像自己开一条连接附着到目标页签、开推流；帧交出来（字节原样、位置信息带上），每一帧都回了执 */
    @Test public void framesAreHandedOverAndEveryOneOfThemIsAcknowledged() throws Exception {
        mirror.start();
        eventually("三帧", 10000, () -> recorder.frames.get() >= 3);
        assertArrayEquals(JPEG, recorder.lastJpeg);
        assertEquals("帧的位置信息跟着一起交出来", 800, recorder.viewportWidth);
        assertEquals("第三帧（offsetX = 2）是最后交出来的那一帧", 2, recorder.offsetX);
        assertEquals(Collections.singletonList("T1"), recorder.targets);
        assertTrue("状态是已连接", recorder.statuses.get(recorder.statuses.size() - 1).contains("已连接"));
        eventually("每一帧都有回执", 5000, () -> fake.acks.get() >= 3);
        assertEquals(1, fake.count("Target.attachToTarget"));
        assertEquals(1, fake.count("Page.startScreencast"));
        assertTrue("开了推流就没有兜底截图", fake.count("Page.captureScreenshot") == 0);
        // 先附着（扁平化）、再开页面域、再开推流；帧回来不带页面域也行，但顺序和参数是方案里写死的
        List<String> order = new ArrayList<String>();
        synchronized (fake.messages) { for (int i = 0; i < 3; i++) order.add(fake.messages.get(i).get("method").getAsString()); }
        assertEquals(Arrays.asList("Target.attachToTarget", "Page.enable", "Page.startScreencast"), order);
        assertEquals("flatten", true, fake.first("Target.attachToTarget").getAsJsonObject("params").get("flatten").getAsBoolean());
        assertEquals("T1", fake.first("Target.attachToTarget").getAsJsonObject("params").get("targetId").getAsString());
    }

    /** Chrome 没在监听：只说「未启动」，不来连——打开面板不能把浏览器拉起来 */
    @Test public void withoutAListeningChromeItSaysSoAndNeverConnects() throws Exception {
        where.endpoint = null;
        mirror.start();
        eventually("未启动的状态", 5000, () -> !recorder.statuses.isEmpty());
        assertTrue(recorder.statuses.toString(), recorder.statuses.get(recorder.statuses.size() - 1).contains("未启动"));
        assertTrue("没有页签可镜像时不来连", fake.messages.isEmpty());
        // Chrome 起来了：自己连上
        where.endpoint = "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake";
        eventually("连上并收到帧", 10000, () -> recorder.frames.get() >= 3);
    }

    /** 没有可以显示的页签：说清楚，也不来连 */
    @Test public void withoutATabItSaysSoAndNeverConnects() throws Exception {
        where.target = "";
        mirror.start();
        eventually("没有页签的状态", 5000, () -> !recorder.statuses.isEmpty());
        assertTrue(recorder.statuses.toString(), recorder.statuses.get(recorder.statuses.size() - 1).contains("没有可以显示的页签"));
        assertTrue(fake.messages.isEmpty());
    }

    /** tools.json 里把实时画面关了（browser.screencast=false）：照常连上、能看状态，但不请求推流也没有帧 */
    @Test public void withScreencastOffItConnectsButAsksForNoFrames() throws Exception {
        where.screencast = false;
        mirror.start();
        eventually("已连接的状态", 10000, () -> !recorder.statuses.isEmpty() && recorder.statuses.get(recorder.statuses.size() - 1).contains("实时画面已关"));
        assertEquals(1, fake.count("Target.attachToTarget"));
        assertEquals("不请求推流", 0, fake.count("Page.startScreencast"));
        // 推流和兜底截图都只在这个开关开着时才会请求；连上的状态已经报了，所以此刻没有就是永远没有
        assertEquals("没有帧也没有兜底截图", 0, fake.count("Page.captureScreenshot"));
        assertEquals(0, recorder.frames.get());
    }

    /** 一帧都不来（窗口最小化 / 被遮挡）：2 秒后退成每 1.5 秒一张截图，画面还在走 */
    @Test public void whenNoFrameArrivesItFallsBackToPeriodicScreenshots() throws Exception {
        fake.framesToPush = 0;
        mirror.start();
        eventually("兜底截图", 10000, () -> recorder.frames.get() >= 2);
        assertTrue("截图不带位置信息", recorder.viewportWidth == 0);
        assertEquals("兜底没有推流帧可回执", 0, fake.acks.get());
        assertEquals(1, fake.count("Page.startScreencast"));
    }

    /** 换了页签：重新附着到新的页签，旧连接整个不要 */
    @Test public void switchingTheTargetReattachesToTheNewTab() throws Exception {
        mirror.start();
        eventually("第一帧", 10000, () -> recorder.frames.get() >= 1);
        where.target = "T2";
        mirror.poke();
        eventually("附着到 T2", 10000, () -> fake.count("Target.attachToTarget") >= 2);
        assertEquals(Arrays.asList("T1", "T2"), recorder.targets);
        boolean attached = false;
        synchronized (fake.messages) {
            for (JsonObject m : fake.messages)
                if (m.has("method") && "Target.attachToTarget".equals(m.get("method").getAsString())
                        && "T2".equals(m.getAsJsonObject("params").get("targetId").getAsString())) attached = true;
        }
        assertTrue("确实附着到了 T2", attached);
    }

    /** 停了：连接关掉，不再有帧 */
    @Test public void stoppingClosesTheConnectionAndNoMoreFramesArrive() throws Exception {
        mirror.start();
        eventually("帧到了", 10000, () -> recorder.frames.get() >= 3);
        mirror.stop();
        assertFalse(mirror.running());
        int atStop = recorder.frames.get();
        fake.framesToPush = 5;
        where.target = "T3";
        mirror.poke();
        // 等镜像线程真的退出再数：之后不会再附着、也不会再有帧
        eventually("镜像线程退出", 5000, () -> !mirror.workerAlive());
        assertEquals("停了之后不再有帧", atStop, recorder.frames.get());
        assertEquals("停了之后不再附着", 1, fake.count("Target.attachToTarget"));
    }

    /** 帧率上限（browser.screencast.fps）：帧到得太密时回执照发（不让 Chrome 停下来），但多出来的不交给面板 */
    @Test public void framesThatArriveTooFastAreAcknowledgedButNotDelivered() throws Exception {
        BrowserMirror capped = track(new BrowserMirror(where, recorder, 1));   // 每秒最多 1 帧
        capped.start();
        eventually("三帧都回了执", 10000, () -> fake.acks.get() >= 3);
        assertEquals("连着到的三帧只交出第一帧", 1, recorder.pushedFrames());
        assertTrue("回执不受上限影响", fake.acks.get() >= 3);
    }

    /** 上限的默认值和两头夹住（Config.browserScreencastFps）：没配是 2；配得太大按 30，配成 0 / 负数按 1，不是数字按默认 */
    @Test public void theFrameRateLimitIsTwoByDefaultAndClampedToOneThroughThirty() throws Exception {
        java.nio.file.Path dir = tmp.newFolder().toPath();
        assertEquals(2, com.minion.core.config.Config.load(dir).browserScreencastFps());
        java.nio.file.Files.write(dir.resolve("config.properties"), "browser.screencast.fps=99\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(30, com.minion.core.config.Config.load(dir).browserScreencastFps());
        java.nio.file.Files.write(dir.resolve("config.properties"), "browser.screencast.fps=0\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("0 = 关不掉，按 1", 1, com.minion.core.config.Config.load(dir).browserScreencastFps());
        java.nio.file.Files.write(dir.resolve("config.properties"), "browser.screencast.fps=soon\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("不是数字按默认", 2, com.minion.core.config.Config.load(dir).browserScreencastFps());
        java.nio.file.Files.write(dir.resolve("config.properties"), "browser.screencast.fps=5\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(5, com.minion.core.config.Config.load(dir).browserScreencastFps());
    }

    /** 推流按方案里的参数开（jpeg、质量 60、最大 1100×700、每 2 帧取 1）；兜底截图是 jpeg、质量 50 */
    @Test public void screencastAndFallbackScreenshotsAreRequestedWithThePlannedParameters() throws Exception {
        fake.framesToPush = 0;
        mirror.start();
        eventually("兜底截图", 10000, () -> recorder.frames.get() >= 1);
        JsonObject cast = fake.first("Page.startScreencast").getAsJsonObject("params");
        assertEquals("jpeg", cast.get("format").getAsString());
        assertEquals(60, cast.get("quality").getAsInt());
        assertEquals(1100, cast.get("maxWidth").getAsInt());
        assertEquals(700, cast.get("maxHeight").getAsInt());
        assertEquals(2, cast.get("everyNthFrame").getAsInt());
        JsonObject shot = fake.first("Page.captureScreenshot").getAsJsonObject("params");
        assertEquals("jpeg", shot.get("format").getAsString());
        assertEquals(50, shot.get("quality").getAsInt());
    }

    /** 解不开的帧（base64 是坏的）：回执照发，这一帧丢掉，别的帧照常 */
    @Test public void aFrameThatCannotBeDecodedIsAcknowledgedAndDropped() throws Exception {
        fake.badFrames = 1;
        mirror.start();
        eventually("四帧都回了执", 10000, () -> fake.acks.get() >= 4);
        assertEquals("坏的那一帧没有交出去", 3, recorder.pushedFrames());
    }

    /** 同一句状态不重复报：催它重查几次，状态还是只报那一次 */
    @Test public void theSameStatusIsReportedOnce() throws Exception {
        where.endpoint = null;
        mirror.start();
        eventually("未启动的状态", 5000, () -> !recorder.statuses.isEmpty());
        int before = where.checks.get();
        for (int i = 0; i < 3; i++) mirror.poke();
        eventually("重查了三次", 5000, () -> where.checks.get() >= before + 3);
        assertEquals("同一句不重复报", 1, recorder.statuses.size());
    }

    /** 镜像自己出错（端点连不上）：状态说失败，不抛出去；之后端点好了自己恢复 */
    @Test public void aConnectionFailureIsReportedAndLaterRecovers() throws Exception {
        where.endpoint = "ws://127.0.0.1:1/devtools/browser/nope";
        mirror.start();
        eventually("连接失败的状态", 10000, () -> !recorder.statuses.isEmpty() && recorder.statuses.get(recorder.statuses.size() - 1).contains("连接失败"));
        where.endpoint = "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake";
        eventually("自己恢复", 10000, () -> recorder.frames.get() >= 1);
    }
}
