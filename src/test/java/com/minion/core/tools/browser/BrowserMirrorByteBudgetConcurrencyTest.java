package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Before;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.Assert.*;

/**
 * 总审返工 P2-4：单帧字节预算的「读上次时间、判断间隔、更新时间」在并发下同一段间隔最多放一张超大帧。
 * 镜像不 start、不连浏览器：N 个线程经反射直接把推流帧送进私有的 deliver，假连接只数回执，时间用假时钟；
 * 断言不靠计时——线程是不是同时进到判断，由预算分支里问时间的「到齐才放行」假时钟和问间隔的闸门保证。
 * 进 deliver 走的是反射，生产方法的可见性没动。
 */
public class BrowserMirrorByteBudgetConcurrencyTest {
    /** 同时进到 deliver 的线程数 */
    private static final int THREADS = 8;
    /** 保底间隔（毫秒）和假时钟的起点 */
    private static final long INTERVAL = 2000L, START = 1_000_000L;
    /** 同一个时刻上连着送几轮（不靠到齐的那一条用例） */
    private static final int ROUNDS = 10;
    private static final String PAGE_SESSION = "S-T1", ACK = "Page.screencastFrameAck";
    /** 超大帧：噪点 800×600 按最高质量压的真 JPEG，比预算下限 65536 字节大 */
    private static final byte[] BIG = jpeg();
    private static final String BIG_B64 = Base64.getEncoder().encodeToString(BIG);

    private static byte[] jpeg() {
        try {
            BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
            Random random = new Random(20261227L);
            int[] rgb = new int[800 * 600];
            for (int i = 0; i < rgb.length; i++) rgb[i] = 0xFF000000 | random.nextInt(1 << 24);
            image.setRGB(0, 0, 800, 600, rgb, 0, 800);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageWriter writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
            javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(1.0f);
            javax.imageio.stream.ImageOutputStream stream = new javax.imageio.stream.MemoryCacheImageOutputStream(out);
            writer.setOutput(stream);
            writer.write(null, new javax.imageio.IIOImage(image, null, null), param);
            stream.close();
            writer.dispose();
            byte[] bytes = out.toByteArray();
            assertTrue("夹具前提：超大帧比预算下限 65536 字节大，实际 " + bytes.length, bytes.length > 65536);
            return bytes;
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** 假连接：只数镜像发来的 Page.screencastFrameAck，不连任何东西 */
    static final class FakeLink extends CdpClient {
        final AtomicInteger acks = new AtomicInteger();
        FakeLink() { super(5000, 10000); }
        @Override public boolean notify(String sessionId, String method, JsonObject params) {
            if (ACK.equals(method)) acks.incrementAndGet();
            return true;
        }
    }

    /** 记下镜像交出来的每一帧的字节数 */
    static final class Frames implements BrowserMirror.Listener {
        final List<Integer> sizes = Collections.synchronizedList(new ArrayList<Integer>());
        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) {
            sizes.add(jpeg.length);
        }
        @Override public void status(String text, boolean connected) { }
        @Override public void target(String targetId) { }
    }

    /** 到齐才放行的假时钟：N 个线程都读到了时间才一起返回同一个时刻，它们随后同时进到预算判断 */
    static final class TogetherClock implements LongSupplier {
        private final CyclicBarrier arrived;
        private volatile long now;
        TogetherClock(int threads, long now) { this.arrived = new CyclicBarrier(threads); this.now = now; }
        @Override public long getAsLong() {
            try { arrived.await(30, TimeUnit.SECONDS); }
            catch (Exception notTogether) { throw new IllegalStateException("没有全部线程都进到预算判断", notTogether); }
            return now;
        }
        void advanceBy(long millis) { now += millis; }
    }

    /**
     * 到齐才给间隔的闸门：N 个线程都进了「判断间隔」才一起放行。判断式先算「现在 − 上一张的时间」、再问间隔，
     * 所以放行的时候每个线程手里都是写入之前读到的时间，随后各自决定放行并交付。
     * 判断和更新放进同一把锁之后，持锁的那个线程等不到其余线程（它们被锁挡在外面），超时放行，后面的线程直接拿到屏障已破。
     */
    static final class IntervalGate implements LongSupplier {
        private final CyclicBarrier arrived;
        IntervalGate(int threads) { this.arrived = new CyclicBarrier(threads); }
        @Override public long getAsLong() {
            try { arrived.await(1, TimeUnit.SECONDS); }
            catch (Exception notTogether) { /* 超时，或者屏障已经破过：照常给间隔 */ }
            return INTERVAL;
        }
    }

    private static final Method DELIVER = deliver();
    private static Method deliver() {
        try {
            Method method = BrowserMirror.class.getDeclaredMethod("deliver", CdpClient.class, String.class, JsonObject.class, boolean.class);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException impossible) { throw new AssertionError(impossible); }
    }

    private FakeLink link;
    private Frames frames;
    private BrowserMirror mirror;

    @Before public void createMirror() {
        link = new FakeLink();
        frames = new Frames();
        // 不 start：没有连接、没有线程，帧由用例直接送进 deliver
        mirror = new BrowserMirror(new BrowserMirrorTest.Where(), frames);
    }

    /** 1. 同一间隔并发：N 个线程同时把超大帧送进 deliver，面板只多收 1 张，跳过计数多 N−1，回执照数等于 N */
    @Test public void oversizedFramesArrivingTogetherInOneIntervalLetExactlyOneThrough() throws Exception {
        budgetOn(new TogetherClock(THREADS, START), () -> INTERVAL);
        deliverConcurrently(THREADS);
        assertEquals("同一段间隔里并发到的大帧只交给面板一张", 1, frames.sizes.size());
        assertEquals(THREADS - 1, mirror.framesSkippedByByteBudget());
        assertEquals("回执在预算之前发：N 张都回了执", THREADS, link.acks.get());
        for (int size : frames.sizes) assertEquals("交出去的是超大帧", BIG.length, size);
    }

    /** 2. 隔一段间隔之后再并发一次：上一张超大帧交给面板之后时间推进到间隔已满，N 个线程又同时送一批，还是只多收 1 张。
     *  第二批换上到齐才给间隔的闸门：这一批 N 个线程都会走到问间隔那一步（页面会话对得上、上一张的时间不是 0）。 */
    @Test public void afterTheIntervalAnotherSimultaneousBatchLetsExactlyOneMoreThrough() throws Exception {
        TogetherClock clock = new TogetherClock(THREADS, START);
        budgetOn(clock, () -> INTERVAL);
        deliverConcurrently(THREADS);
        assertEquals("第一批只交一张", 1, frames.sizes.size());
        clock.advanceBy(INTERVAL);
        mirror.setByteBudgetSuppliers(() -> true, () -> 1024, new IntervalGate(THREADS));
        deliverConcurrently(THREADS);
        assertEquals("间隔到了：保底再放一张，一共两张", 2, frames.sizes.size());
        assertEquals(2 * (THREADS - 1), mirror.framesSkippedByByteBudget());
        assertEquals(2 * THREADS, link.acks.get());
    }

    /** 3. 开关关着时并发送 N 张超大帧：全部交付，和没有这个功能时一样，跳过计数是 0 */
    @Test public void withTheBudgetOffConcurrentOversizedFramesAreAllDeliveredAndNothingIsSkipped() throws Exception {
        assertEquals("没接预算来源：开关按关", BrowserMirror.DEFAULT_FRAME_BYTE_BUDGET, mirror.effectiveByteBudget());
        deliverConcurrently(THREADS);
        assertEquals("开关关闭时不跳过任何帧", THREADS, frames.sizes.size());
        assertEquals(0, mirror.framesSkippedByByteBudget());
        assertEquals(THREADS, link.acks.get());
    }

    /** 4. 不靠到齐：时间不动，连着 10 轮、每轮 N 个线程同时送超大帧，每个时刻都只放一张 */
    @Test public void eachMomentLetsOnlyOneFrameThroughNoMatterHowTheThreadsInterleave() throws Exception {
        AtomicLong clock = new AtomicLong(START);
        budgetOn(clock::get, () -> INTERVAL);
        for (int round = 0; round < ROUNDS; round++) {
            deliverConcurrently(THREADS);
            assertEquals("第 " + (round + 1) + " 轮之后交给面板的帧数", round + 1, frames.sizes.size());
            clock.set(START + (round + 1) * INTERVAL);
        }
        assertEquals(ROUNDS * (THREADS - 1), mirror.framesSkippedByByteBudget());
        assertEquals(ROUNDS * THREADS, link.acks.get());
    }

    // ---- 夹具 ----

    /** 开着预算：阈值设得再小也按 64KB 生效（超大帧照样超过它），间隔 2000 毫秒；时间看假时钟，间隔由调用方给 */
    private void budgetOn(LongSupplier clock, LongSupplier intervalMs) {
        mirror.setByteBudgetSuppliers(() -> true, () -> 1024, intervalMs);
        mirror.setByteBudgetClock(clock);
        assertEquals(65536, mirror.effectiveByteBudget());
        assertEquals("超大帧超过生效的预算", true, BIG.length > mirror.effectiveByteBudget());
    }

    /** N 个线程一起起跑，各送一帧推流帧进 deliver，等它们都返回 */
    private void deliverConcurrently(int threads) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> done = new ArrayList<Future<?>>();
            for (int i = 0; i < threads; i++) {
                JsonObject frame = frame(i);
                done.add(pool.submit(() -> { go.await(); deliver(frame); return null; }));
            }
            go.countDown();
            for (Future<?> finished : done) finished.get(60, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    /** 一帧推流帧（带位置信息，和真 Chrome 的 Page.screencastFrame 一个样子） */
    private static JsonObject frame(int index) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", "frame-" + index);
        params.addProperty("data", BIG_B64);
        JsonObject meta = new JsonObject();
        meta.addProperty("offsetX", 0);
        meta.addProperty("offsetY", 0);
        meta.addProperty("deviceWidth", 800);
        meta.addProperty("deviceHeight", 600);
        params.add("metadata", meta);
        return params;
    }

    private void deliver(JsonObject frame) {
        try { DELIVER.invoke(mirror, link, PAGE_SESSION, frame, Boolean.TRUE); }
        catch (IllegalAccessException impossible) { throw new AssertionError(impossible); }
        catch (InvocationTargetException wrapped) { throw new AssertionError(wrapped.getCause()); }
    }
}
