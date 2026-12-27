package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 面板换页签时沿用调试连接（浏览器对标 P1-4，tools.json 的 browser.mirrorReuseConnection）：端点没变、连接还活着，只是要看的页签换了，
 * 就在同一条连接上停掉旧页签的推流、解附着、再附着新页签——不 {@code disconnect}、不重新握手；开关关掉回到 2.4.40 的断开重连；
 * 软切换中途不成自动退回断开重连。用记命令的假连接看发了什么，再用假浏览器级端点真走一遍 WebSocket。不要 Chrome。
 */
public class BrowserMirrorReuseTest {
    private static final byte[] JPEG = jpeg();
    private static final String JPEG_B64 = Base64.getEncoder().encodeToString(JPEG);

    private static byte[] jpeg() {
        try {
            BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
            for (int x = 0; x < 800; x++) for (int y = 0; y < 600; y++) image.setRGB(x, y, 0x3366CC);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "jpeg", out);
            return out.toByteArray();
        } catch (java.io.IOException impossible) { throw new AssertionError(impossible); }
    }

    /** 记命令的假连接：附着回「S-<页签>」，别的命令一律空结果；帧由测试自己推 */
    private static final class FakeLink extends CdpClient {
        final List<String> commands = Collections.synchronizedList(new ArrayList<String>());
        final List<JsonObject> casts = Collections.synchronizedList(new ArrayList<JsonObject>());
        final List<JsonObject> detaches = Collections.synchronizedList(new ArrayList<JsonObject>());
        final AtomicInteger disconnects = new AtomicInteger();
        final AtomicInteger connects = new AtomicInteger();
        volatile boolean connected;
        volatile boolean refuseDetach;
        /** 只对这一个页签拒绝附着 / 开推流 */
        volatile String refuseAttachFor = "", refuseScreencastFor = "";
        volatile FrameListener frames;
        volatile SessionListener sessions;

        FakeLink() { super(100, 100); }
        @Override public void setFrameListener(FrameListener listener) { frames = listener; super.setFrameListener(listener); }
        @Override public void setSessionListener(SessionListener listener) { sessions = listener; super.setSessionListener(listener); }
        @Override public void connect(String wsUrl) { connects.incrementAndGet(); connected = true; }
        @Override public synchronized void disconnect() { disconnects.incrementAndGet(); connected = false; }
        @Override public boolean isConnected() { return connected; }
        @Override public boolean notify(String sessionId, String method, JsonObject params) { return connected; }
        @Override public JsonObject command(String sessionId, String method, JsonObject params) throws IOException {
            // 推流参数先记进 casts 再记 commands：等命令的测试一旦看到 startScreencast 就会读 casts，不能让它读到空列表
            if ("Page.startScreencast".equals(method)) casts.add(params.deepCopy());
            commands.add((sessionId == null ? "" : sessionId) + "|" + method);
            if ("Target.attachToTarget".equals(method)) {
                String target = params.get("targetId").getAsString();
                if (target.equals(refuseAttachFor)) throw new IOException("CDP 命令失败 Target.attachToTarget: No target with given id found");
                JsonObject out = new JsonObject();
                out.addProperty("sessionId", "S-" + target);
                return out;
            }
            if ("Target.detachFromTarget".equals(method)) {
                detaches.add(params.deepCopy());
                if (refuseDetach) throw new IOException("CDP 命令失败 Target.detachFromTarget: 'Target.detachFromTarget' wasn't found");
            }
            if ("Page.startScreencast".equals(method)) {
                if (sessionId.equals("S-" + refuseScreencastFor)) throw new IOException("CDP 命令失败 Page.startScreencast: boom");
            }
            return new JsonObject();
        }
        /** 像浏览器那样推一帧给某个页面会话 */
        void push(String session, int n) {
            JsonObject meta = new JsonObject();
            meta.addProperty("offsetX", 0);
            meta.addProperty("offsetY", 0);
            meta.addProperty("deviceWidth", 800);
            meta.addProperty("deviceHeight", 600);
            meta.addProperty("timestamp", (double) n);
            JsonObject params = new JsonObject();
            params.addProperty("sessionId", "frame-" + n);
            params.addProperty("data", JPEG_B64);
            params.add("metadata", meta);
            frames.frame(session, params);
        }
    }

    private static final class Where implements BrowserMirror.Source {
        volatile String endpoint = "ws://127.0.0.1:1/devtools/browser/none";
        volatile String target = "T1";
        @Override public String browserEndpoint() { return endpoint; }
        @Override public String targetId() { return target; }
        @Override public boolean screencastEnabled() { return true; }
    }

    private static final class Recorder implements BrowserMirror.Listener {
        final AtomicInteger frames = new AtomicInteger();
        final List<String> targets = Collections.synchronizedList(new ArrayList<String>());
        final List<String> statuses = Collections.synchronizedList(new ArrayList<String>());
        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) { frames.incrementAndGet(); }
        @Override public void status(String text, boolean connected) { statuses.add(text); }
        @Override public void target(String targetId) { targets.add(targetId); }
        String lastStatus() { synchronized (statuses) { return statuses.isEmpty() ? "" : statuses.get(statuses.size() - 1); } }
    }

    private final List<BrowserMirror> mirrors = new ArrayList<BrowserMirror>();
    private MockWebServer server;

    @After public void stopEverything() throws Exception {
        for (BrowserMirror mirror : mirrors) mirror.close();
        if (server != null) server.shutdown();
    }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    /** expected 里的命令按先后出现在 list 里（中间夹着的别的命令不管） */
    private static void assertInOrder(List<String> list, String... expected) {
        int at = 0;
        for (String command : expected) {
            int found = list.subList(at, list.size()).indexOf(command);
            assertTrue("要有 " + command + "（实际 " + list + "）", found >= 0);
            at += found + 1;
        }
    }

    private BrowserMirror mirrorWithFakeLinks(final List<FakeLink> made, Where where, Recorder recorder) {
        BrowserMirror mirror = new BrowserMirror(where, recorder, 0, () -> { FakeLink link = new FakeLink(); made.add(link); return link; });
        mirrors.add(mirror);
        return mirror;
    }

    private static void attachedTo(FakeLink link, String target) throws Exception {
        eventually("附着到 " + target + " 并开了推流", () -> link.commands.contains("S-" + target + "|Page.startScreencast"));
    }

    @Test public void switchingTheTargetStaysOnTheSameConnection() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        FakeLink link = made.get(0);
        attachedTo(link, "T1");
        int before = link.commands.size();

        where.target = "T2";
        mirror.poke();
        eventually("镜像报了换到 T2", () -> recorder.targets.size() >= 2);
        assertEquals(Arrays.asList("T1", "T2"), recorder.targets);
        assertEquals("连接没有重建", 1, made.size());
        assertEquals("连接没有 disconnect", 0, link.disconnects.get());
        assertEquals("没有重新握手", 1, link.connects.get());
        assertInOrder(link.commands.subList(before, link.commands.size()),
                "S-T1|Page.stopScreencast", "|Target.detachFromTarget", "|Target.attachToTarget", "S-T2|Page.enable", "S-T2|Page.startScreencast");
        assertEquals("解附着的是旧页签的页面会话", "S-T1", link.detaches.get(0).get("sessionId").getAsString());
        assertEquals("报的状态还是已连接", "已连接", recorder.lastStatus());

        int frames = recorder.frames.get();
        link.push("S-T1", 1);
        link.push("S-T2", 2);
        eventually("新页签的帧照常交出去", () -> recorder.frames.get() == frames + 1);
        Thread.sleep(100);
        assertEquals("旧页签迟到的帧丢掉（换了页签之后才到的那些）", frames + 1, recorder.frames.get());

        assertEquals("看着的时候连接一直在", 0, link.disconnects.get());
        mirror.stop();
        assertTrue("停了才断开", link.disconnects.get() >= 1);
    }

    /** 旧页签已经被 Chrome 关掉了（报过附着断开）：不再对它发命令，直接附着新页签 */
    @Test public void aTargetChromeAlreadyDetachedIsNotToldToDetachAgain() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        FakeLink link = made.get(0);
        attachedTo(link, "T1");
        link.sessions.detachedFromTarget("", "T1");   // 用户 / 模型把那一页关了
        int before = link.commands.size();

        where.target = "T2";
        mirror.poke();
        eventually("镜像报了换到 T2", () -> recorder.targets.size() >= 2);
        List<String> after = link.commands.subList(before, link.commands.size());
        assertFalse("对已经没了的页签不再发停推流：" + after, after.contains("S-T1|Page.stopScreencast"));
        assertFalse("也不再发解附着：" + after, after.contains("|Target.detachFromTarget"));
        assertInOrder(after, "|Target.attachToTarget", "S-T2|Page.enable", "S-T2|Page.startScreencast");
        assertEquals("连接留着", 0, link.disconnects.get());
        assertEquals(1, made.size());
    }

    /** tools.json 关掉复用（browser.mirrorReuseConnection=false）：回到 2.4.40 的旧行为——每次换页签都断开重连 */
    @Test public void withReuseOffTheTargetChangeDisconnectsAndReconnects() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.setReuseConnectionSupplier(() -> false);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        FakeLink first = made.get(0);
        attachedTo(first, "T1");

        where.target = "T2";
        mirror.poke();
        eventually("换了一条新连接附着到 T2", () -> made.size() == 2 && made.get(1).commands.contains("S-T2|Page.startScreencast"));
        assertEquals("旧连接整个断开", 1, first.disconnects.get());
        assertFalse("旧行为不发解附着", first.commands.contains("|Target.detachFromTarget"));
        assertEquals("新连接上先附着新页签、开页面域、开推流",
                Arrays.asList("|Target.attachToTarget", "S-T2|Page.enable", "S-T2|Page.startScreencast"), made.get(1).commands.subList(0, 3));
        eventually("镜像报了换到 T2", () -> !recorder.targets.isEmpty() && "T2".equals(recorder.targets.get(recorder.targets.size() - 1)));
    }

    /** 软切换中途不成：旧内核不认解附着 */
    @Test public void anOldKernelThatRefusesToDetachFallsBackToReconnecting() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        FakeLink first = made.get(0);
        attachedTo(first, "T1");
        first.refuseDetach = true;

        where.target = "T2";
        mirror.poke();
        eventually("退回断开重连，画面照样换到 T2 且状态回调到位", () -> made.size() == 2
                && made.get(1).commands.contains("S-T2|Page.startScreencast")
                && !recorder.targets.isEmpty() && "T2".equals(recorder.targets.get(recorder.targets.size() - 1))
                && "已连接".equals(recorder.lastStatus()));
        assertEquals("旧连接断开", 1, first.disconnects.get());
        int frames = recorder.frames.get();
        made.get(1).push("S-T2", 1);
        eventually("新连接上的帧照常交出去", () -> recorder.frames.get() == frames + 1);
    }

    /** 软切换中途不成：新页签附着不上、或者开推流失败 */
    @Test public void aFailedAttachOrScreencastOnTheNewTabFallsBackToReconnecting() throws Exception {
        for (String refusal : new String[]{"attach", "screencast"}) {
            List<FakeLink> made = new ArrayList<FakeLink>();
            Where where = new Where();
            Recorder recorder = new Recorder();
            BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
            mirror.start();
            eventually(refusal + "：建了一条连接", () -> made.size() == 1);
            FakeLink first = made.get(0);
            attachedTo(first, "T1");
            if ("attach".equals(refusal)) first.refuseAttachFor = "T2"; else first.refuseScreencastFor = "T2";

            where.target = "T2";
            mirror.poke();
            // 「报了换到 T2、报了已连接」是镜像线程在 startScreencast 返回之后才发的回调：和命令记录一起等齐，不能等到命令就断言
            eventually(refusal + "：退回断开重连，画面照样换到 T2 且状态回调到位", () -> made.size() == 2
                    && made.get(1).commands.contains("S-T2|Page.startScreencast")
                    && !recorder.targets.isEmpty() && "T2".equals(recorder.targets.get(recorder.targets.size() - 1))
                    && "已连接".equals(recorder.lastStatus()));
            assertEquals(refusal + "：旧连接断开", 1, first.disconnects.get());
            mirror.stop();
        }
    }

    /** 连接已经断了（Chrome 关过）再换页签：没有可以沿用的连接，走新的 */
    @Test public void aDeadConnectionIsNotReused() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        FakeLink first = made.get(0);
        attachedTo(first, "T1");
        first.connected = false;

        where.target = "T2";
        mirror.poke();
        eventually("换了新连接", () -> made.size() == 2 && made.get(1).commands.contains("S-T2|Page.startScreencast"));
        assertTrue("断掉的旧连接被收走", first.disconnects.get() >= 1);
    }

    /** 换了浏览器端点（Chrome 重开过）：即使页签没换也重新连接，不往旧连接上附着 */
    @Test public void aChangedEndpointIsNeverReused() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        attachedTo(made.get(0), "T1");
        where.endpoint = "ws://127.0.0.1:1/devtools/browser/restarted";
        mirror.poke();
        eventually("换了端点就重连", () -> made.size() == 2);
        assertTrue("旧端点的连接断开", made.get(0).disconnects.get() >= 1);
    }

    /** 自适应推流（2.4.38）：新页签的推流按当时生效的参数开——模型正动着就每帧都要，和重连时的记法一致，不会多一次停 / 开 */
    @Test public void theScreencastOnTheNewTabStartsWithTheParametersInForce() throws Exception {
        List<FakeLink> made = new ArrayList<FakeLink>();
        Where where = new Where();
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorWithFakeLinks(made, where, recorder);
        mirror.setAdaptiveSuppliers(() -> true, () -> 15, () -> 30000L);
        mirror.start();
        eventually("建了一条连接", () -> made.size() == 1);
        FakeLink link = made.get(0);
        attachedTo(link, "T1");
        assertEquals("没有动作时按基线：每 2 帧取 1", 2, link.casts.get(0).get("everyNthFrame").getAsInt());
        mirror.onAgentActivity(System.currentTimeMillis());
        eventually("模型动了：T1 的推流调成每帧都要", () -> mirror.appliedEveryNth() == 1 && mirror.appliedMaxFps() == 15
                && link.casts.get(link.casts.size() - 1).get("everyNthFrame").getAsInt() == 1);
        int commandsBefore = link.commands.size();

        where.target = "T2";
        mirror.poke();
        eventually("镜像报了换到 T2", () -> recorder.targets.size() >= 2);
        JsonObject cast = link.casts.get(link.casts.size() - 1);
        assertEquals("新页签的推流：每帧都要", 1, cast.get("everyNthFrame").getAsInt());
        assertEquals("jpeg、质量 60、最大 1100×700，和原来一样", "jpeg", cast.get("format").getAsString());
        assertEquals(60, cast.get("quality").getAsInt());
        assertEquals(1100, cast.get("maxWidth").getAsInt());
        assertEquals(700, cast.get("maxHeight").getAsInt());
        assertEquals(1, mirror.appliedEveryNth());
        assertEquals(15, mirror.appliedMaxFps());
        Thread.sleep(400);
        List<String> after = new ArrayList<String>(link.commands.subList(commandsBefore, link.commands.size()));
        assertInOrder(after, "S-T1|Page.stopScreencast", "|Target.detachFromTarget", "|Target.attachToTarget", "S-T2|Page.enable", "S-T2|Page.startScreencast");
        List<String> screencasts = new ArrayList<String>();
        for (String command : after) if (command.endsWith("Page.stopScreencast") || command.endsWith("Page.startScreencast")) screencasts.add(command);
        assertEquals("换页签只停一次旧的、开一次新的，没有多余的一次停 / 开", Arrays.asList("S-T1|Page.stopScreencast", "S-T2|Page.startScreencast"), screencasts);
        assertEquals(0, link.disconnects.get());
    }

    /** 真走 WebSocket（假浏览器级端点）：换页签只用原来那一条连接，旧页签解附着、新页签的帧照常到 */
    @Test public void overARealWebSocketTheTargetSwitchReusesTheConnection() throws Exception {
        server = new MockWebServer();
        CountingChrome chrome = new CountingChrome();
        for (int i = 0; i < 4; i++) server.enqueue(new MockResponse().withWebSocketUpgrade(chrome));
        server.start();
        Where where = new Where();
        where.endpoint = "ws://127.0.0.1:" + server.getPort() + "/devtools/browser/fake";
        Recorder recorder = new Recorder();
        BrowserMirror mirror = new BrowserMirror(where, recorder);
        mirrors.add(mirror);
        mirror.start();
        eventually("T1 的帧到了", () -> recorder.frames.get() >= 3);

        where.target = "T2";
        mirror.poke();
        eventually("换到 T2，T2 的帧也到了", () -> recorder.targets.size() >= 2 && recorder.frames.get() >= 6);
        assertEquals(Arrays.asList("T1", "T2"), recorder.targets);
        assertEquals("只握过一次手", 1, chrome.opens.get());
        assertEquals("连接没有关过", 0, chrome.inner.closes.get());
        assertEquals("旧页签解附着了一次", 1, chrome.inner.count("Target.detachFromTarget"));
        assertEquals("附着过两次", 2, chrome.inner.count("Target.attachToTarget"));
        assertEquals("两个页签各开过一次推流", 2, chrome.inner.count("Page.startScreencast"));
        assertEquals("旧页签的推流停过一次", 1, chrome.inner.count("Page.stopScreencast"));
        eventually("帧都回了执", () -> chrome.inner.acks.get() == 6);
        assertEquals("帧都回了执", 6, chrome.inner.acks.get());
    }

    private static final class CountingChrome extends WebSocketListener {
        final BrowserMirrorTest.FakeChrome inner = new BrowserMirrorTest.FakeChrome();
        final AtomicInteger opens = new AtomicInteger();
        @Override public void onOpen(WebSocket ws, Response response) { opens.incrementAndGet(); inner.onOpen(ws, response); }
        @Override public void onClosing(WebSocket ws, int code, String reason) { inner.onClosing(ws, code, reason); }
        @Override public void onFailure(WebSocket ws, Throwable t, Response response) { inner.onFailure(ws, t, response); }
        @Override public void onMessage(WebSocket ws, String text) { inner.onMessage(ws, text); }
    }
}
