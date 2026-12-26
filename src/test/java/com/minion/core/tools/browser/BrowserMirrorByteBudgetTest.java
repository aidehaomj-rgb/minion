package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.plugin.BrowserConfig;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * P0-4 功能 2：右侧「浏览器」面板实时画面的单帧字节预算与超大帧慢刷保底（tools.json 的
 * browser.mirrorByteBudgetEnabled / mirrorFrameByteBudget / mirrorByteBudgetIntervalMs，默认关）。
 * 用 MockWebServer 模拟浏览器级调试端点（帧由用例自己推，都是真 JPEG），不启动 Chrome、不开窗口；
 * 保底间隔用假时钟推进，不写靠计时的断言。这里不冒充 Chrome：真实 Chrome 上的那一份在 BrowserMirrorRealTest。
 */
public class BrowserMirrorByteBudgetTest {
    /** 假 Chrome 给页签 T1 的页面会话号（BrowserMirrorTest.FakeChrome：S- + 页签号） */
    private static final String PAGE_SESSION = "S-T1";
    /** 普通帧：纯色 800×600 的真 JPEG（几 KB） */
    private static final byte[] SMALL = jpeg(false);
    /** 超大帧：噪点 800×600 按最高质量压的真 JPEG，比出厂预算 262144 字节大 */
    private static final byte[] BIG = jpeg(true);
    private static final String SMALL_B64 = Base64.getEncoder().encodeToString(SMALL);
    private static final String BIG_B64 = Base64.getEncoder().encodeToString(BIG);

    private static byte[] jpeg(boolean noise) {
        try {
            BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
            if (noise) {
                Random random = new Random(20261227L);
                int[] rgb = new int[800 * 600];
                for (int i = 0; i < rgb.length; i++) rgb[i] = 0xFF000000 | random.nextInt(1 << 24);
                image.setRGB(0, 0, 800, 600, rgb, 0, 800);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageWriter writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
            javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
            if (noise) {
                param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(1.0f);
            }
            javax.imageio.stream.ImageOutputStream stream = new javax.imageio.stream.MemoryCacheImageOutputStream(out);
            writer.setOutput(stream);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), param);
            stream.close();
            writer.dispose();
            byte[] bytes = out.toByteArray();
            assertTrue("夹具前提：超大帧比出厂预算 262144 字节大，实际 " + bytes.length, !noise || bytes.length > 262144);
            assertTrue("夹具前提：普通帧比 1024 字节大、比 64KB 小，实际 " + bytes.length, noise || bytes.length > 1024 && bytes.length < 65536);
            return bytes;
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** 记下镜像交出来的每一帧：{字节数, 视口宽度}（推流帧带 800，兜底截图是 0） */
    static final class Frames implements BrowserMirror.Listener {
        final List<int[]> delivered = Collections.synchronizedList(new ArrayList<int[]>());

        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) {
            delivered.add(new int[]{jpeg.length, viewportWidth});
        }

        @Override public void status(String text, boolean connected) { }
        @Override public void target(String targetId) { }

        /** 交给面板的推流帧数 */
        int pushed() { return pushed(0); }

        /** 交给面板的、字节数等于 jpeg 的推流帧数 */
        int pushed(byte[] jpeg) { return pushed(jpeg.length); }

        /** size = 0 时不看字节数 */
        private int pushed(int size) {
            int n = 0;
            synchronized (delivered) { for (int[] frame : delivered) if (frame[1] == 800 && (size == 0 || frame[0] == size)) n++; }
            return n;
        }
    }

    private MockWebServer browser;
    private BrowserMirrorTest.FakeChrome fake;
    private BrowserMirrorTest.Where where;
    private Frames frames;
    private final List<BrowserMirror> mirrors = new ArrayList<BrowserMirror>();
    private BrowserMirror mirror;
    /** 假时钟：预算量间隔只看它 */
    private final AtomicLong clock = new AtomicLong(1000000L);
    private final AtomicInteger pushed = new AtomicInteger();

    @Before public void startFakeChrome() throws Exception {
        browser = new MockWebServer();
        fake = new BrowserMirrorTest.FakeChrome();
        fake.framesToPush = 0;   // 帧都由用例自己推
        for (int i = 0; i < 4; i++) browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        where = new BrowserMirrorTest.Where();
        where.endpoint = "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake";
        frames = new Frames();
        mirror = track(new BrowserMirror(where, frames));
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

    /** 开着预算（阈值和间隔由用例给）并换上假时钟 */
    private void budgetOn(int budgetBytes, long intervalMs) {
        mirror.setByteBudgetSuppliers(() -> true, () -> budgetBytes, () -> intervalMs);
        mirror.setByteBudgetClock(clock::get);
    }

    private void startAndAwaitStream() throws Exception {
        mirror.start();
        eventually("附着到页签并开了推流", 10000, () -> fake.count("Page.startScreencast") >= 1 && fake.socket != null);
    }

    /** 推一帧推流帧（带位置信息，和真 Chrome 的 Page.screencastFrame 一个样子）并等它回了执 */
    private void pushFrame(String data) throws Exception {
        JsonObject frame = new JsonObject();
        frame.addProperty("method", "Page.screencastFrame");
        frame.addProperty("sessionId", PAGE_SESSION);
        JsonObject p = new JsonObject();
        p.addProperty("sessionId", "frame-" + pushed.incrementAndGet());
        p.addProperty("data", data);
        JsonObject meta = new JsonObject();
        meta.addProperty("offsetX", 0);
        meta.addProperty("offsetY", 10);
        meta.addProperty("deviceWidth", 800);
        meta.addProperty("deviceHeight", 600);
        p.add("metadata", meta);
        frame.add("params", p);
        int before = fake.acks.get();
        fake.socket.send(frame.toString());
        eventually("这一帧的回执", 10000, () -> fake.acks.get() > before);
    }

    /** 推一帧并等镜像处理完（交给面板或被预算跳过），返回有没有交给面板 */
    private boolean arrivesAtPanel(String data) throws Exception {
        int delivered = frames.pushed();
        long skipped = mirror.framesSkippedByByteBudget();
        pushFrame(data);
        eventually("镜像处理这一帧", 10000, () -> frames.pushed() > delivered || mirror.framesSkippedByByteBudget() > skipped);
        return frames.pushed() > delivered;
    }

    /** 1. 开关默认关闭（不接任何预算来源）：超过出厂预算的超大帧照常交付，丢弃计数是 0 */
    @Test public void offByDefaultOversizedFramesAreDeliveredAndNothingIsSkipped() throws Exception {
        assertFalse("BrowserConfig 出厂关", new BrowserConfig().mirrorByteBudgetEnabled);
        assertEquals(BrowserMirror.DEFAULT_FRAME_BYTE_BUDGET, mirror.effectiveByteBudget());
        startAndAwaitStream();
        for (int i = 0; i < 3; i++) assertTrue("第 " + (i + 1) + " 张超大帧照常交给面板", arrivesAtPanel(BIG_B64));
        eventually("三张都回了执", 10000, () -> fake.acks.get() >= 3);
        assertEquals(3, frames.pushed(BIG));
        assertEquals("开关关闭时不跳过任何帧", 0, mirror.framesSkippedByByteBudget());
        assertEquals("回执照数 = 推来的帧数", 3, fake.acks.get());
        assertEquals(3, mirror.diagnostics().snapshot().deliveredCount);
    }

    /** 2. 开关打开、阈值设得小（下限按 64KB 生效，超大帧照样超过它）：连着到 5 张超预算的帧，面板只收到保底允许的那一张，其余跳过并计数；回执照数等于推来的帧数 */
    @Test public void oversizedFramesArrivingFastAreDeliveredOnceAndAllOfThemAreAcknowledged() throws Exception {
        budgetOn(1024, 2000L);
        assertEquals("阈值设得再小也按 64KB 生效", 65536, mirror.effectiveByteBudget());
        assertTrue(BIG.length > 65536);
        startAndAwaitStream();
        for (int i = 0; i < 5; i++) pushFrame(BIG_B64);
        eventually("其余 4 张被跳过", 10000, () -> mirror.framesSkippedByByteBudget() >= 4);
        assertEquals("保底只交出第一张", 1, frames.pushed());
        assertEquals(4, mirror.framesSkippedByByteBudget());
        assertEquals("回执照发，Chrome 的推流不会卡住：回执数 = 推来的帧数", 5, fake.acks.get());
        assertEquals("跳过的帧不记交付", 5, mirror.diagnostics().snapshot().frameCount);
        assertEquals(1, mirror.diagnostics().snapshot().deliveredCount);
        assertEquals(5, mirror.diagnostics().snapshot().ackCount);
    }

    /** 3. 假时钟推进：间隔没到，下一张超大帧照样跳过；间隔一到，保底放行新的一张 */
    @Test public void theNextOversizedFrameIsLetThroughOnceTheIntervalHasPassed() throws Exception {
        budgetOn(1024, 2000L);
        startAndAwaitStream();
        long start = clock.get();
        assertTrue("首张超大帧不用等", arrivesAtPanel(BIG_B64));
        clock.set(start + 1999);
        assertFalse("差 1 毫秒没到间隔：跳过", arrivesAtPanel(BIG_B64));
        clock.set(start + 2000);
        assertTrue("间隔到了：保底放行", arrivesAtPanel(BIG_B64));
        clock.set(start + 3999);
        assertFalse(arrivesAtPanel(BIG_B64));
        clock.set(start + 4000);
        assertTrue(arrivesAtPanel(BIG_B64));
        assertEquals(3, frames.pushed(BIG));
        assertEquals(2, mirror.framesSkippedByByteBudget());
        assertEquals("跳过的也都回了执", 5, fake.acks.get());
    }

    /** 4. 不超过预算的普通小帧在开关打开时照常交付，不误丢 */
    @Test public void framesUnderTheBudgetAreDeliveredAsBefore() throws Exception {
        budgetOn(8 * 1024 * 1024, 60000L);
        startAndAwaitStream();
        for (int i = 0; i < 5; i++) assertTrue("第 " + (i + 1) + " 张普通帧照常交给面板", arrivesAtPanel(SMALL_B64));
        assertEquals(5, frames.pushed());
        assertEquals(0, mirror.framesSkippedByByteBudget());
        assertEquals(5, mirror.diagnostics().snapshot().deliveredCount);
    }

    /** 开关打开时普通帧仍受原来的帧率上限管（到得太密的回执照发、不交付，不算预算跳过） */
    @Test public void framesUnderTheBudgetStillFollowTheFrameRateLimit() throws Exception {
        mirror = track(new BrowserMirror(where, frames, 1));   // 每秒最多 1 帧
        budgetOn(8 * 1024 * 1024, 60000L);
        startAndAwaitStream();
        for (int i = 0; i < 3; i++) pushFrame(SMALL_B64);
        eventually("连着到的三帧只交出第一帧", 10000, () -> frames.pushed() >= 1);
        assertEquals(1, frames.pushed());
        assertTrue("多出来的两帧是按帧率上限丢的", mirror.diagnostics().snapshot().droppedByLimit >= 2);
        assertEquals("不是预算跳过的", 0, mirror.framesSkippedByByteBudget());
        assertEquals(3, fake.acks.get());
    }

    /** 5. 下限夹取：传 10 字节、10 毫秒，按 65536 字节、200 毫秒生效 */
    @Test public void tinyBudgetAndIntervalAreClampedToTheProtectiveMinimums() throws Exception {
        mirror.setByteBudgetSuppliers(() -> true, () -> 10, () -> 10L);
        mirror.setByteBudgetClock(clock::get);
        assertEquals(BrowserMirror.MIN_FRAME_BYTE_BUDGET, mirror.effectiveByteBudget());
        assertEquals(BrowserMirror.MIN_BYTE_BUDGET_INTERVAL_MS, mirror.effectiveByteBudgetIntervalMs());
        assertEquals(65536, mirror.effectiveByteBudget());
        assertEquals(200L, mirror.effectiveByteBudgetIntervalMs());
        startAndAwaitStream();
        assertTrue("普通帧比 10 字节大、比 64KB 小：不算超大帧，照常交付", arrivesAtPanel(SMALL_B64));
        assertTrue(arrivesAtPanel(SMALL_B64));
        long start = clock.get();
        assertTrue("首张超大帧放行", arrivesAtPanel(BIG_B64));
        clock.set(start + 199);
        assertFalse("差 1 毫秒没到 200：跳过（不是按 10 毫秒放行）", arrivesAtPanel(BIG_B64));
        clock.set(start + 200);
        assertTrue("满 200 毫秒：保底放行", arrivesAtPanel(BIG_B64));
        assertEquals(2, frames.pushed(BIG));
        assertEquals(1, mirror.framesSkippedByByteBudget());
    }

    /** 6. 配置：三个字段的出厂值，copy() 和 copyFrom() 都带得走 */
    @Test public void browserConfigCarriesTheThreeNewFieldsThroughCopyAndCopyFrom() {
        BrowserConfig defaults = new BrowserConfig();
        assertFalse(defaults.mirrorByteBudgetEnabled);
        assertEquals(262144, defaults.mirrorFrameByteBudget);
        assertEquals(2000, defaults.mirrorByteBudgetIntervalMs);
        assertEquals(BrowserMirror.DEFAULT_FRAME_BYTE_BUDGET, defaults.mirrorFrameByteBudget);
        assertEquals(BrowserMirror.DEFAULT_BYTE_BUDGET_INTERVAL_MS, defaults.mirrorByteBudgetIntervalMs);

        BrowserConfig source = new BrowserConfig();
        source.mirrorByteBudgetEnabled = true;
        source.mirrorFrameByteBudget = 1048576;
        source.mirrorByteBudgetIntervalMs = 500;
        BrowserConfig copy = source.copy();
        BrowserConfig from = new BrowserConfig();
        from.copyFrom(source);
        for (BrowserConfig config : new BrowserConfig[]{copy, from}) {
            assertTrue(config.mirrorByteBudgetEnabled);
            assertEquals(1048576, config.mirrorFrameByteBudget);
            assertEquals(500, config.mirrorByteBudgetIntervalMs);
        }
        copy.mirrorFrameByteBudget = 1;
        assertEquals("改副本不动原件", 1048576, source.mirrorFrameByteBudget);
    }

    /** 生产装配：面板建镜像的那一处（和 mirrorReuseConnection 同一个工厂）把三个配置从 tools.json 的 BrowserConfig 接进去 */
    @Test public void thePanelWiresTheByteBudgetFromToolsJsonIntoTheMirror() throws IOException {
        String basedir = System.getProperty("basedir");
        Path root = Paths.get(basedir != null && !basedir.trim().isEmpty() ? basedir.trim() : System.getProperty("user.dir", "."));
        Path source = root.resolve(Paths.get("src", "main", "java", "com", "minion", "gui", "BrowserDockPane.java"));
        Assume.assumeTrue("不在仓库里跑（找不到 " + source + "），这一项跳过", Files.isRegularFile(source));
        String pane = new String(Files.readAllBytes(source), StandardCharsets.UTF_8);
        int factory = pane.indexOf("new BrowserMirror(s, l, f)");
        assertTrue("面板里找不到建镜像的工厂", factory >= 0);
        int end = pane.indexOf("return m;", factory);
        assertTrue("找不到工厂的结尾", end > factory);
        String wiring = pane.substring(factory, end);
        assertTrue("工厂里要接 mirrorReuseConnection：" + wiring, wiring.contains("m.setReuseConnectionSupplier("));
        assertTrue("工厂里要接单帧字节预算：" + wiring, wiring.contains("m.setByteBudgetSuppliers("));
        for (String field : new String[]{"mirrorByteBudgetEnabled", "mirrorFrameByteBudget", "mirrorByteBudgetIntervalMs"})
            assertTrue("单帧字节预算的来源是 tools.json 的 browser." + field + "：" + wiring, wiring.contains(field));
    }
}
