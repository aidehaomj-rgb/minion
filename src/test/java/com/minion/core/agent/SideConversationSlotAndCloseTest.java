package com.minion.core.agent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * {@link SideConversationService} 的在途名额与关闭。
 *
 * <p>名额：16 个线程同时提问，真正发出去的恰好是 {@link SideConversationService#MAX_IN_FLIGHT} 个，其余立刻拿到满员提示；
 * 打开失败、正常答完、超时各放回恰好一个名额。关闭：在途请求立刻取消，不再回显，之后的提问不再发请求。
 *
 * <p>不 sleep 赌时序：并发靠闸门，等结果靠回显口与在途计数（有界等待）。
 */
public class SideConversationSlotAndCloseTest {

    private static final String FULL =
            "已有 " + SideConversationService.MAX_IN_FLIGHT + " 个旁支问题在途，请等它们回完再问";

    /** 回显口：收集每次回显并放闸门 */
    private static final class Replies implements SideConversationService.Reply {
        final List<String> lines = Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch latch;
        Replies(int expected) { latch = new CountDownLatch(expected); }
        @Override public void show(String text) { lines.add(text); latch.countDown(); }
        String await() throws Exception {
            assertTrue("回显没有在限时内到达", latch.await(10, TimeUnit.SECONDS));
            synchronized (lines) { return lines.get(0); }
        }
        int count() { synchronized (lines) { return lines.size(); } }
    }

    /** 卡住不回答的通道：等放行；取消会放行 */
    private static final class BlockingChannel implements SideConversationService.Channel {
        final AtomicInteger opened = new AtomicInteger();
        final AtomicInteger live = new AtomicInteger();
        final AtomicInteger peakLive = new AtomicInteger();
        /** 这次打开的请求等哪一把闸门：测试每轮换一把新的 */
        volatile CountDownLatch gate = new CountDownLatch(1);
        volatile boolean failOpen;

        @Override public SideConversationService.Channel.Call open(String question, String background) {
            if (failOpen) { failOpen = false; throw new IllegalStateException("打不开通道"); }
            peakLive.accumulateAndGet(live.incrementAndGet(), Math::max);
            opened.incrementAndGet();
            final CountDownLatch gateAtOpen = gate;
            return new SideConversationService.Channel.Call() {
                @Override public String await() throws Exception {
                    try { gateAtOpen.await(); return "答案"; }
                    finally { live.decrementAndGet(); }
                }
                @Override public void cancel() { gateAtOpen.countDown(); }
            };
        }
    }

    /** 有界等待（条件由别的线程推进，轮询只是兜底） */
    private static void awaitTrue(java.util.function.BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(what, condition.getAsBoolean());
    }

    private static void awaitDrained(SideConversationService service) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (service.inFlight() != 0 && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals("在途计数应恰好归零（不多放、不少放）", 0, service.inFlight());
    }

    // ===== 名额：原子预占 =====

    @Test public void simultaneousQuestionsNeverExceedTheInFlightCap() throws Exception {
        final int threads = 16;
        final BlockingChannel channel = new BlockingChannel();
        Replies replies = new Replies(0);
        final SideConversationService service = new SideConversationService(channel, () -> "背景", replies, 60000L, () -> true);
        final CyclicBarrier together = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> results = new ArrayList<Future<String>>();
            for (int i = 0; i < threads; i++)
                results.add(pool.submit(() -> { together.await(10, TimeUnit.SECONDS); return service.command("问题"); }));
            int accepted = 0;
            for (Future<String> result : results) {
                String ack = result.get(20, TimeUnit.SECONDS);
                if (ack.startsWith("旁支问题已发出")) accepted++;
                else assertEquals(ack, FULL);
            }
            assertEquals("恰好放行两个", SideConversationService.MAX_IN_FLIGHT, accepted);
            awaitTrue(() -> channel.opened.get() == SideConversationService.MAX_IN_FLIGHT, "放行的两个请求都打开了通道");
            assertEquals("通道实际打开的次数等于上限", SideConversationService.MAX_IN_FLIGHT, channel.opened.get());
            assertEquals("同时在途的最多两个", SideConversationService.MAX_IN_FLIGHT, channel.peakLive.get());
            assertEquals(SideConversationService.MAX_IN_FLIGHT, service.inFlight());

            channel.gate.countDown();     // 放行：全部答完
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (channel.live.get() != 0 && System.nanoTime() < deadline) Thread.sleep(5);
            awaitDrained(service);
            assertEquals("每个放行的问题各回显一次", SideConversationService.MAX_IN_FLIGHT, replies.count());
        } finally {
            channel.gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void aSlotIsReleasedExactlyOnceSoLaterQuestionsCanUseIt() throws Exception {
        BlockingChannel channel = new BlockingChannel();
        Replies replies = new Replies(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", replies, 60000L, () -> true);

        for (int round = 0; round < 3; round++) {
            channel.gate = new CountDownLatch(1);
            for (int i = 0; i < SideConversationService.MAX_IN_FLIGHT; i++)
                assertTrue("第 " + round + " 轮", service.command("问题").startsWith("旁支问题已发出"));
            assertEquals("第 " + round + " 轮：满了就拒绝", FULL, service.command("多出来的问题"));
            final int expected = SideConversationService.MAX_IN_FLIGHT * (round + 1);
            awaitTrue(() -> channel.opened.get() == expected, "第 " + round + " 轮的两个请求都打开了通道");
            channel.gate.countDown();                       // 这一轮全部答完
            awaitDrained(service);
        }
        assertEquals("6 个问题各回显一次（拒绝的不回显）", 6, replies.count());
        assertEquals("累计打开 6 次", 6, channel.opened.get());
    }

    @Test public void aQuestionThatFailsToOpenGivesItsSlotBackAtOnce() throws Exception {
        BlockingChannel channel = new BlockingChannel();
        channel.failOpen = true;
        Replies replies = new Replies(2);
        SideConversationService service = new SideConversationService(channel, () -> "背景", replies);

        assertTrue(service.command("打不开的问题").startsWith("旁支问题已发出"));
        awaitTrue(() -> replies.count() == 1, "打开失败回显一次");
        assertTrue(replies.lines.get(0).startsWith("【旁支】打不开的问题\n旁支提问失败（主线不受影响）："));
        awaitDrained(service);
        assertEquals("打开失败没有占用名额", 0, channel.opened.get());

        channel.gate.countDown();                         // 下一个问题正常答完
        assertTrue("失败的名额已经放回，紧接着的提问能发出去", service.command("下一个问题").startsWith("旁支问题已发出"));
        awaitTrue(() -> replies.count() == 2, "下一个问题回显一次");
        assertEquals("【旁支】下一个问题\n答案", replies.lines.get(1));
        awaitDrained(service);
        assertEquals(1, channel.opened.get());
    }

    @Test public void anAnswerAndATimeoutEachGiveBackExactlyOneSlot() throws Exception {
        BlockingChannel channel = new BlockingChannel();
        channel.gate.countDown();                         // 一打开就有答案
        Replies answered = new Replies(1);
        SideConversationService quick = new SideConversationService(channel, () -> "背景", answered);
        quick.command("能答完的问题");
        assertEquals("【旁支】能答完的问题\n答案", answered.await());
        awaitDrained(quick);

        BlockingChannel stuck = new BlockingChannel();
        Replies timedOut = new Replies(1);
        SideConversationService slow = new SideConversationService(stuck, () -> "背景", timedOut, 150L, () -> true);
        slow.command("卡住的问题");
        assertTrue(timedOut.await().contains("旁支提问超时"));
        awaitDrained(slow);
        stuck.gate = new CountDownLatch(1);
        assertTrue("超时放回的名额可以再用", slow.command("超时之后的问题").startsWith("旁支问题已发出"));
        stuck.gate.countDown();
        awaitDrained(slow);
        assertEquals("两个服务各回显两次、一次", 3, answered.count() + timedOut.count());
    }

    // ===== 关闭 =====

    @Test public void closeCancelsTheInFlightRequestAtOnce() throws Exception {
        final CountDownLatch callOpened = new CountDownLatch(1);
        final CountDownLatch callCancelled = new CountDownLatch(1);
        final CountDownLatch neverAnswers = new CountDownLatch(1);
        SideConversationService.Channel channel = (question, background) -> {
            callOpened.countDown();
            return new SideConversationService.Channel.Call() {
                @Override public String await() throws Exception { neverAnswers.await(); return "迟到的答案"; }
                @Override public void cancel() { callCancelled.countDown(); }
            };
        };
        Replies replies = new Replies(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", replies, 120000L, () -> true);
        service.command("在途的问题");
        assertTrue(callOpened.await(10, TimeUnit.SECONDS));
        assertEquals(1, service.inFlight());

        long started = System.nanoTime();
        service.close();

        assertTrue("取消立刻发生（不等 120 秒超时）", callCancelled.await(10, TimeUnit.SECONDS));
        assertTrue("关闭到取消远小于超时时长",
                System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10));
        awaitDrained(service);
        assertTrue("关闭之后不回显", replies.lines.isEmpty());
        assertTrue(service.isClosed());
        neverAnswers.countDown();
    }

    /** 通道不理会取消：关闭也会唤醒等着它的线程，名额照样放回 */
    @Test public void closeAlsoWakesAWorkerWhoseCallIgnoresCancel() throws Exception {
        final CountDownLatch callOpened = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean(false);
        final CountDownLatch awaiting = new CountDownLatch(1);
        SideConversationService.Channel channel = (question, background) -> {
            callOpened.countDown();
            return new SideConversationService.Channel.Call() {
                @Override public String await() throws Exception {
                    awaiting.countDown();
                    try { new CountDownLatch(1).await(); return "答案"; }
                    catch (InterruptedException woken) { interrupted.set(true); throw woken; }
                }
                @Override public void cancel() { }
            };
        };
        Replies replies = new Replies(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", replies, 120000L, () -> true);
        service.command("在途的问题");
        assertTrue(awaiting.await(10, TimeUnit.SECONDS));

        service.close();

        awaitDrained(service);
        assertTrue("等待的线程被唤醒", interrupted.get());
        assertTrue(replies.lines.isEmpty());
    }

    @Test public void closeIsIdempotent() throws Exception {
        final AtomicInteger cancelled = new AtomicInteger();
        final CountDownLatch callOpened = new CountDownLatch(1);
        final CountDownLatch neverAnswers = new CountDownLatch(1);
        SideConversationService.Channel channel = (question, background) -> {
            callOpened.countDown();
            return new SideConversationService.Channel.Call() {
                @Override public String await() throws Exception { neverAnswers.await(); return "答案"; }
                @Override public void cancel() { cancelled.incrementAndGet(); }
            };
        };
        SideConversationService service = new SideConversationService(channel, () -> "背景", new Replies(0), 120000L, () -> true);
        service.command("在途的问题");
        assertTrue(callOpened.await(10, TimeUnit.SECONDS));

        service.close();
        awaitDrained(service);
        int afterFirst = cancelled.get();
        service.close();
        service.close();

        assertTrue("在途请求确实被取消过", afterFirst >= 1);
        assertEquals("重复关闭不再重复取消", afterFirst, cancelled.get());
        assertTrue(service.isClosed());
        neverAnswers.countDown();
    }

    @Test public void aServiceThatWasNeverUsedClosesQuietly() {
        BlockingChannel channel = new BlockingChannel();
        SideConversationService service = new SideConversationService(channel, () -> "背景", new Replies(0));
        service.close();
        assertTrue(service.isClosed());
        assertEquals(0, service.inFlight());
    }

    @Test public void afterCloseAQuestionGetsAShortNoticeAndNothingIsSent() {
        BlockingChannel channel = new BlockingChannel();
        Replies replies = new Replies(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", replies);
        service.close();

        assertEquals(SideConversationService.CLOSED, service.command("关闭之后的问题"));
        assertEquals("关闭后不再打开通道", 0, channel.opened.get());
        assertEquals(0, service.inFlight());
        assertEquals(0, replies.count());
    }

    /** 通道还在打开的时候服务被关闭：打开出来的请求立刻收掉，不回显 */
    @Test public void closingWhileTheChannelIsStillOpeningCancelsTheCallOnceItAppears() throws Exception {
        final CountDownLatch opening = new CountDownLatch(1);
        final CountDownLatch letItOpen = new CountDownLatch(1);
        final AtomicInteger cancelled = new AtomicInteger();
        // 打开的过程不理会中断：建连阶段照常结束，请求在关闭之后才出现
        SideConversationService.Channel channel = (question, background) -> {
            opening.countDown();
            while (true) {
                try { letItOpen.await(); break; }
                catch (InterruptedException ignored) { /* 建连阶段照常结束 */ }
            }
            return new SideConversationService.Channel.Call() {
                @Override public String await() { return "答案"; }
                @Override public void cancel() { cancelled.incrementAndGet(); }
            };
        };
        Replies replies = new Replies(0);
        SideConversationService service = new SideConversationService(channel, () -> "背景", replies);
        service.command("正在打开的问题");
        assertTrue(opening.await(10, TimeUnit.SECONDS));
        assertEquals("打开期间也占着名额", 1, service.inFlight());

        service.close();
        letItOpen.countDown();

        awaitDrained(service);
        assertEquals("打开出来的请求被收掉", 1, cancelled.get());
        assertTrue("关闭之后的答案不回显", replies.lines.isEmpty());
    }
}
