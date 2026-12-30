package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 2.4.46 后台页兜底截图恢复与观看挂起：不注入来源时严格是旧行为；注入以后非最小化的后台页用快速截图参数、按配置的间隔重试，
 * Chrome 不认新参数就用原来的参数补发；主窗口最小化（观看挂起）时不抓兜底截图、不把画面交给面板，推流回执照发。
 * 用假的浏览器级调试端点，不开真 Chrome、不开窗口。
 */
public class BrowserMirrorHiddenShotRecoverTest {
    private static final byte[] JPEG = jpeg();
    private static final String JPEG_B64 = Base64.getEncoder().encodeToString(JPEG);
    private static byte[] jpeg() {
        try {
            BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "jpeg", out);
            return out.toByteArray();
        } catch (java.io.IOException impossible) { throw new AssertionError(impossible); }
    }

    /** 假的浏览器级调试端点：回一个 sessionId，截图回一帧；可以不认快速截图参数、可以让截图一直不回 */
    static final class FakeChrome extends WebSocketListener {
        final List<JsonObject> messages = Collections.synchronizedList(new ArrayList<JsonObject>());
        final AtomicInteger acks = new AtomicInteger();
        /** 每一条兜底截图命令的参数，按先后 */
        final List<JsonObject> shotParams = Collections.synchronizedList(new ArrayList<JsonObject>());
        volatile int framesToPush = 0;
        volatile boolean pageHidden = false;
        volatile String windowState = "normal";
        volatile boolean screenshotHangs = false;
        /** 这台 Chrome 不认 captureBeyondViewport（像内网的 Chrome 109） */
        volatile boolean rejectFastShotParams = false;

        @Override public void onOpen(WebSocket ws, Response response) { }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            messages.add(msg);
            String method = msg.has("method") ? msg.get("method").getAsString() : "";
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            if ("Page.screencastFrameAck".equals(method)) { acks.incrementAndGet(); return; }
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            boolean screenshot = "Page.captureScreenshot".equals(method);
            if (screenshot) {
                synchronized (shotParams) { shotParams.add(params.deepCopy()); }
                if (rejectFastShotParams && params.has("captureBeyondViewport")) {
                    JsonObject error = new JsonObject();
                    error.addProperty("code", -32602);
                    error.addProperty("message", "Invalid parameters  Failed to deserialize params.captureBeyondViewport.");
                    JsonObject no = new JsonObject();
                    no.addProperty("id", msg.get("id").getAsInt());
                    no.addProperty("sessionId", sessionId);
                    no.add("error", error);
                    ws.send(no.toString());
                    return;
                }
                if (screenshotHangs) return;   // 一直不回
            }
            JsonObject result = new JsonObject();
            if ("Target.attachToTarget".equals(method)) result.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            if ("Page.startScreencast".equals(method)) for (int i = 0; i < framesToPush; i++) push(ws, sessionId, i);
            if (screenshot) result.addProperty("data", JPEG_B64);
            if ("Browser.getWindowForTarget".equals(method)) {
                result.addProperty("windowId", 77);
                JsonObject bounds = new JsonObject();
                bounds.addProperty("left", 40);
                bounds.addProperty("top", 40);
                bounds.addProperty("width", 900);
                bounds.addProperty("height", 600);
                bounds.addProperty("windowState", windowState);
                result.add("bounds", bounds);
            }
            if ("Runtime.evaluate".equals(method)) {
                JsonObject value = new JsonObject();
                value.addProperty("value", pageHidden ? "hidden" : "visible");
                result.add("result", value);
            }
            JsonObject reply = new JsonObject();
            reply.addProperty("id", msg.get("id").getAsInt());
            if (!sessionId.isEmpty()) reply.addProperty("sessionId", sessionId);
            reply.add("result", result);
            ws.send(reply.toString());
        }

        private void push(WebSocket ws, String sessionId, int i) {
            JsonObject frame = new JsonObject();
            frame.addProperty("method", "Page.screencastFrame");
            frame.addProperty("sessionId", sessionId);
            JsonObject p = frameParams(i, true, (double) i);
            p.addProperty("sessionId", "frame-" + i);
            frame.add("params", p);
            ws.send(frame.toString());
        }

        int count(String method) {
            int n = 0;
            synchronized (messages) { for (JsonObject m : messages) if (m.has("method") && method.equals(m.get("method").getAsString())) n++; }
            return n;
        }

        List<JsonObject> shots() { synchronized (shotParams) { return new ArrayList<JsonObject>(shotParams); } }
    }

    static final class Recorder implements BrowserMirror.Listener {
        final AtomicInteger frames = new AtomicInteger();
        final List<String> statuses = Collections.synchronizedList(new ArrayList<String>());
        volatile boolean lastConnected;
        final List<BrowserMirror.Stall> stalls = Collections.synchronizedList(new ArrayList<BrowserMirror.Stall>());
        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) { frames.incrementAndGet(); }
        @Override public void status(String text, boolean connected) { statuses.add(text); lastConnected = connected; }
        @Override public void target(String targetId) { }
        @Override public void stalled(BrowserMirror.Stall stall) { stalls.add(stall); }
        BrowserMirror.Stall lastStall() { synchronized (stalls) { return stalls.isEmpty() ? BrowserMirror.Stall.NONE : stalls.get(stalls.size() - 1); } }
    }

    static final class Where implements BrowserMirror.Source {
        volatile String endpoint;
        @Override public String browserEndpoint() { return endpoint; }
        @Override public String targetId() { return "T1"; }
        @Override public boolean screencastEnabled() { return true; }
    }

    /** 假连接：只数镜像发来的推流回执，不连任何东西 */
    static final class FakeLink extends CdpClient {
        final AtomicInteger acks = new AtomicInteger();
        FakeLink() { super(100, 100); }
        @Override public boolean notify(String sessionId, String method, JsonObject params) {
            if ("Page.screencastFrameAck".equals(method)) acks.incrementAndGet();
            return true;
        }
    }

    /** 一帧推流（带位置信息）或一张兜底截图（没有位置信息） */
    private static JsonObject frameParams(int i, boolean pushed, double timestamp) {
        JsonObject p = new JsonObject();
        p.addProperty("data", JPEG_B64);
        if (pushed) {
            JsonObject meta = new JsonObject();
            meta.addProperty("offsetX", i);
            meta.addProperty("offsetY", 10);
            meta.addProperty("deviceWidth", 800);
            meta.addProperty("deviceHeight", 600);
            meta.addProperty("timestamp", timestamp);
            p.add("metadata", meta);
        }
        return p;
    }

    private final List<BrowserMirror> mirrors = new ArrayList<BrowserMirror>();
    private final List<MockWebServer> servers = new ArrayList<MockWebServer>();

    @After public void stopEverything() throws Exception {
        for (BrowserMirror m : mirrors) m.close();
        for (MockWebServer s : servers) s.shutdown();
    }

    private BrowserMirror track(BrowserMirror m) { mirrors.add(m); return m; }

    private static BrowserMirror bare() { return new BrowserMirror(new Where(), new Recorder()); }

    private static int size(JsonObject shot) {
        int n = 0;
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : shot.entrySet()) if (!e.getValue().isJsonNull()) n++;
        return n;
    }

    private static void eventually(String what, long timeoutMs, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    private static FakeChrome serving() throws Exception {
        FakeChrome fake = new FakeChrome();
        return fake;
    }

    private BrowserMirror connectedTo(FakeChrome fake, Recorder recorder) throws Exception {
        MockWebServer browser = new MockWebServer();
        servers.add(browser);
        for (int i = 0; i < 4; i++) browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        Where where = new Where();
        where.endpoint = "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake";
        return track(new BrowserMirror(where, recorder));
    }

    // ==================== 同步：重试间隔与截图参数 ====================

    @Test public void withoutInjectedSuppliersEverythingIsTheOldBehaviour() {
        BrowserMirror mirror = bare();
        assertEquals("最小化恒 15 秒", 15000L, mirror.hiddenRetryAfterMs(true));
        assertEquals("开关没开也是 15 秒", 15000L, mirror.hiddenRetryAfterMs(false));
        JsonObject visible = mirror.buildIdleShotParams(false, false, 0);
        JsonObject hidden = mirror.buildIdleShotParams(false, true, 1);
        JsonObject minimized = mirror.buildIdleShotParams(true, true, 1);
        for (JsonObject shot : new JsonObject[]{visible, hidden, minimized}) {
            assertEquals("原来就两个参数", 2, size(shot));
            assertEquals("jpeg", shot.get("format").getAsString());
            assertEquals(BrowserMirror.SHOT_QUALITY, shot.get("quality").getAsInt());
            assertFalse(shot.has("captureBeyondViewport"));
            assertFalse(shot.has("optimizeForSpeed"));
            assertFalse(shot.has("fromSurface"));
        }
    }

    @Test public void theRetryIntervalFollowsTheSupplierOnlyForPagesThatAreNotMinimized() {
        BrowserMirror mirror = bare();
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 2000);
        assertEquals(2000L, mirror.hiddenRetryAfterMs(false));
        assertEquals("最小化永远保持原来的 15 秒", 15000L, mirror.hiddenRetryAfterMs(true));
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 100);
        assertEquals("下限 1500", 1500L, mirror.hiddenRetryAfterMs(false));
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 999999);
        assertEquals("上限 15000", 15000L, mirror.hiddenRetryAfterMs(false));
        mirror.setHiddenShotRecoverSuppliers(() -> false, () -> 2000);
        assertEquals("开关关着：间隔也回 15 秒", 15000L, mirror.hiddenRetryAfterMs(false));
        mirror.setHiddenShotRecoverSuppliers(null, null);
        assertEquals("传 null 不改", 15000L, mirror.hiddenRetryAfterMs(false));
    }

    @Test public void aHiddenPageThatIsNotMinimizedGetsTheFastParametersAndAlternatesTheCaptureSurfaceAfterFailures() {
        BrowserMirror mirror = bare();
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 4000);
        JsonObject first = mirror.buildIdleShotParams(false, true, 0);
        assertEquals("jpeg", first.get("format").getAsString());
        assertEquals(BrowserMirror.SHOT_QUALITY, first.get("quality").getAsInt());
        assertEquals(false, first.get("captureBeyondViewport").getAsBoolean());
        assertEquals(true, first.get("optimizeForSpeed").getAsBoolean());
        assertFalse("第一次失败之前不带 fromSurface", first.has("fromSurface"));
        assertEquals("失败 1 次后的那一次：不走合成器", false, mirror.buildIdleShotParams(false, true, 1).get("fromSurface").getAsBoolean());
        assertFalse("再下一次回到默认取图", mirror.buildIdleShotParams(false, true, 2).has("fromSurface"));
        assertEquals(false, mirror.buildIdleShotParams(false, true, 3).get("fromSurface").getAsBoolean());
        assertEquals("最小化：还是原来的两个参数", 2, size(mirror.buildIdleShotParams(true, true, 1)));
        assertEquals("页面看得见时的兜底截图：原来的两个参数", 2, size(mirror.buildIdleShotParams(false, false, 1)));
        mirror.setHiddenShotRecoverSuppliers(() -> false, () -> 4000);
        assertEquals("开关关着：原来的两个参数", 2, size(mirror.buildIdleShotParams(false, true, 1)));
    }

    @Test public void parameterRejectionsAreRecognisedByTheirMessage() {
        assertTrue(BrowserMirror.isCdpParamRejected(new java.io.IOException("CDP命令失败 Page.captureScreenshot: Invalid parameters  Failed to deserialize params.captureBeyondViewport.")));
        assertTrue(BrowserMirror.isCdpParamRejected(new java.io.IOException("code -32602")));
        assertTrue(BrowserMirror.isCdpParamRejected(new IllegalStateException("Unknown parameter: optimizeForSpeed")));
        assertFalse(BrowserMirror.isCdpParamRejected(new java.io.IOException("timeout")));
        assertFalse(BrowserMirror.isCdpParamRejected(new java.io.IOException((String) null)));
        assertFalse(BrowserMirror.isCdpParamRejected(null));
    }

    // ==================== 推流帧：观看挂起时只回执、不交付 ====================

    private static void deliver(BrowserMirror mirror, FakeLink link, JsonObject params, boolean pushed) throws Exception {
        Method method = BrowserMirror.class.getDeclaredMethod("deliver", CdpClient.class, String.class, JsonObject.class, boolean.class);
        method.setAccessible(true);
        try { method.invoke(mirror, link, "S-T1", params, pushed); }
        catch (java.lang.reflect.InvocationTargetException e) { throw (Exception) e.getCause(); }
    }

    @Test public void aSuspendedViewerStillAcknowledgesPushedFramesButHandsNothingToThePanel() throws Exception {
        Recorder recorder = new Recorder();
        BrowserMirror mirror = new BrowserMirror(new Where(), recorder);
        FakeLink link = new FakeLink();
        mirror.setViewerSuspendedSupplier(() -> true);
        JsonObject frame = frameParams(1, true, 1.0);
        frame.addProperty("sessionId", "frame-1");
        deliver(mirror, link, frame, true);
        assertEquals("推流回执照发，Chrome 的推流不会卡住", 1, link.acks.get());
        assertEquals("画面不交给面板", 0, recorder.frames.get());
        deliver(mirror, link, frameParams(0, false, 0), false);
        assertEquals("挂起期间抓到的兜底截图也不交", 0, recorder.frames.get());
    }

    @Test public void onceTheViewerIsBackFramesAreDeliveredAgain() throws Exception {
        Recorder recorder = new Recorder();
        BrowserMirror mirror = new BrowserMirror(new Where(), recorder);
        FakeLink link = new FakeLink();
        java.util.concurrent.atomic.AtomicBoolean suspended = new java.util.concurrent.atomic.AtomicBoolean(true);
        mirror.setViewerSuspendedSupplier(suspended::get);
        JsonObject frame = frameParams(1, true, 1.0);
        frame.addProperty("sessionId", "frame-1");
        deliver(mirror, link, frame, true);
        assertEquals(0, recorder.frames.get());
        suspended.set(false);
        Thread.sleep(650L);   // 让开默认的帧率上限（每秒 2 帧）
        JsonObject next = frameParams(2, true, 2.0);
        next.addProperty("sessionId", "frame-2");
        deliver(mirror, link, next, true);
        assertEquals(1, recorder.frames.get());
        assertEquals(2, link.acks.get());
    }

    // ==================== 跑起来：兜底截图 ====================

    @Test public void aSuspendedViewerTakesNoFallbackScreenshotsWhileANormalOneDoes() throws Exception {
        FakeChrome fakeForSuspended = serving(), fakeForNormal = serving();
        Recorder suspendedRecorder = new Recorder(), normalRecorder = new Recorder();
        BrowserMirror suspended = connectedTo(fakeForSuspended, suspendedRecorder);
        suspended.setViewerSuspendedSupplier(() -> true);
        suspended.start();
        BrowserMirror normal = connectedTo(fakeForNormal, normalRecorder);
        normal.start();
        try {
            eventually("没挂起的镜像抓到了兜底截图", 15000, () -> fakeForNormal.count("Page.captureScreenshot") >= 1);
            Thread.sleep(1200L);
            assertEquals("主窗口最小化期间不抓兜底截图", 0, fakeForSuspended.count("Page.captureScreenshot"));
            assertEquals("也没交出任何画面", 0, suspendedRecorder.frames.get());
        } finally {
            suspended.close();
            normal.close();
        }
    }

    @Test public void whenChromeRejectsTheFastParametersTheOldOnesAreSentAtOnceAndThePictureArrives() throws Exception {
        FakeChrome fake = serving();
        fake.pageHidden = true;
        fake.rejectFastShotParams = true;
        Recorder recorder = new Recorder();
        BrowserMirror mirror = connectedTo(fake, recorder);
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 1500);
        mirror.start();
        try {
            eventually("补发的旧参数拿到了画面", 20000, () -> recorder.frames.get() >= 1 && fake.shots().size() >= 2);
            List<JsonObject> shots = fake.shots();
            assertTrue("先试快速参数", shots.get(0).has("captureBeyondViewport"));
            assertFalse("被拒以后用原来的两个参数补发", shots.get(1).has("captureBeyondViewport"));
            assertEquals(2, size(shots.get(1)));
            assertTrue(recorder.statuses.contains(BrowserMirror.HIDDEN_SHOT_TEXT));
            assertEquals("画面回来了，不再报卡住", BrowserMirror.Stall.NONE, recorder.lastStall());
            assertTrue("状态说现在收得到画面", recorder.lastConnected);
            assertEquals("镜像自己不动窗口", 0, fake.count("Browser.setWindowBounds") + fake.count("Page.bringToFront"));
        } finally { mirror.close(); }
    }

    @Test public void aHungScreenshotOnAHiddenPageIsRetriedAfterTheConfiguredInterval() throws Exception {
        FakeChrome fake = serving();
        fake.pageHidden = true;
        fake.screenshotHangs = true;
        Recorder recorder = new Recorder();
        BrowserMirror mirror = connectedTo(fake, recorder);
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 1500);
        mirror.start();
        try {
            eventually("卡住的截图按配置的间隔（1500 毫秒）重试", 25000, () -> fake.count("Page.captureScreenshot") >= 3);
            List<JsonObject> shots = fake.shots();
            assertTrue(shots.get(0).has("captureBeyondViewport"));
            assertEquals("失败一次后的重试不走合成器", false, shots.get(1).get("fromSurface").getAsBoolean());
            assertFalse(shots.get(2).has("fromSurface"));
            assertTrue("仍然如实报着卡住", recorder.lastStall() == BrowserMirror.Stall.HIDDEN);
        } finally { mirror.close(); }
    }

    @Test public void aMinimizedWindowKeepsTheOldFifteenSecondProtectionEvenWhenRecoveryIsOn() throws Exception {
        FakeChrome fake = serving();
        fake.windowState = "minimized";
        fake.screenshotHangs = true;
        Recorder recorder = new Recorder();
        BrowserMirror mirror = connectedTo(fake, recorder);
        mirror.setHiddenShotRecoverSuppliers(() -> true, () -> 1500);
        mirror.start();
        try {
            eventually("最小化的状态", 15000, () -> BrowserMirror.Stall.MINIMIZED.equals(recorder.lastStall()));
            Thread.sleep(4500L);
            assertEquals("最小化：卡住的截图在 15 秒内不重试", 1, fake.count("Page.captureScreenshot"));
            assertEquals("用的还是原来的两个参数", 2, size(fake.shots().get(0)));
        } finally { mirror.close(); }
    }
}
