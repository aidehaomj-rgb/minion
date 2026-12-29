package com.minion.core.tools.browser.cursor;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Subscription;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * hub 的队列与顺序（可视化光标事件流，2026-12-23）：移动可以合并，PRESS / RELEASE / CLEAR / 结果按序一条不少，
 * actionId 与 seq 不重复；回调不在发动作的线程上、也不在会话锁里；开关关掉时发射器和订阅都不启动。
 */
public class BrowserAgentActionHubTest {
    private interface Body { void run(int index) throws Exception; }

    private static final String CLICKING = BrowserAgentActionEvent.PHASE_CLICKING;
    private static final String AIM = BrowserAgentActionEvent.AIM, PRESS = BrowserAgentActionEvent.PRESS,
            STATUS = BrowserAgentActionEvent.STATUS, CLEAR = BrowserAgentActionEvent.CLEAR;

    /** 订阅方：给了闸门就卡在第一条回调上（模拟界面线程忙着没空处理） */
    private static final class Recorder implements BrowserAgentActionListener {
        final List<BrowserAgentActionEvent> events = Collections.synchronizedList(new ArrayList<BrowserAgentActionEvent>());
        final AtomicReference<Thread> callbackThread = new AtomicReference<Thread>();
        /** 第一次回调开始（它那条事件已经离开队列，之后的合并、丢弃都算不到它头上） */
        final CountDownLatch entered = new CountDownLatch(1);
        private final AtomicInteger inHand = new AtomicInteger();
        private final CountDownLatch gate;
        private final Object holds;

        Recorder(CountDownLatch gate, Object holds) {
            this.gate = gate;
            this.holds = holds;
        }

        @Override public void onAgentAction(BrowserAgentActionEvent event) {
            inHand.incrementAndGet();
            try {
                callbackThread.set(Thread.currentThread());
                boolean underLock = holds != null && Thread.holdsLock(holds);
                entered.countDown();
                if (gate != null) {
                    try { gate.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                }
                if (underLock) throw new IllegalStateException("回调在会话锁里跑了");
                events.add(event);
            } finally {
                inHand.decrementAndGet();
            }
        }

        List<BrowserAgentActionEvent> of(String kind) {
            List<BrowserAgentActionEvent> out = new ArrayList<BrowserAgentActionEvent>();
            synchronized (events) { for (BrowserAgentActionEvent e : events) if (kind.equals(e.kind)) out.add(e); }
            return out;
        }

        /** 关键事件里去掉 CLEAR 的那部分（同一次动作的 PRESS / RELEASE / 结果） */
        List<BrowserAgentActionEvent> actionCritical() {
            List<BrowserAgentActionEvent> out = new ArrayList<BrowserAgentActionEvent>();
            synchronized (events) {
                for (BrowserAgentActionEvent e : events) if (e.critical && !CLEAR.equals(e.kind)) out.add(e);
            }
            return out;
        }

        static List<Long> seqs(List<BrowserAgentActionEvent> of) {
            List<Long> out = new ArrayList<Long>();
            for (BrowserAgentActionEvent e : of) out.add(e.seq);
            return out;
        }

        /** 等到收满 expected 条（事件总数已知的时候用） */
        void awaitTotal(int expected, long timeoutMs) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (events.size() < expected) {
                assertTrue("等订阅方收到 " + expected + " 条事件，超时的时候收到 " + events.size(), System.nanoTime() < end);
                Thread.sleep(5);
            }
        }

        /** 等到至少收到 min 条、队列排空、手里也没有没处理完的（事件总数里含会被合并的 AIM 的时候用） */
        void awaitDrained(Subscription subscription, int min, long timeoutMs) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (events.size() < min || subscription.queued() > 0 || inHand.get() > 0) {
                assertTrue("等订阅方把队列排空：已收 " + events.size() + " / 至少 " + min + "，还排着 "
                        + subscription.queued() + "，手里 " + inHand.get(), System.nanoTime() < end);
                Thread.sleep(5);
            }
        }
    }

    private BrowserAgentActionHub hub;

    @After public void shutdown() {
        if (hub != null) hub.close();
    }

    private static void runConcurrently(int threads, final Body body) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        List<Thread> all = new ArrayList<Thread>();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    try { body.run(index); }
                    catch (Throwable problem) { failure.compareAndSet(null, problem); }
                }
            }, "cursor-test-emitter-" + i);
            thread.start();
            all.add(thread);
        }
        for (Thread thread : all) thread.join(TimeUnit.SECONDS.toMillis(30));
        for (Thread thread : all) assertFalse("发射线程被订阅方拖住了: " + thread.getName(), thread.isAlive());
        if (failure.get() != null) throw new AssertionError("发射线程出错", failure.get());
    }

    private static void assertStrictlyIncreasing(List<Long> seqs) {
        for (int i = 1; i < seqs.size(); i++)
            assertTrue("seq 不是严格递增: " + seqs, seqs.get(i) > seqs.get(i - 1));
    }

    private static int indexOf(List<BrowserAgentActionEvent> events, long seq) {
        for (int i = 0; i < events.size(); i++) if (events.get(i).seq == seq) return i;
        throw new AssertionError("没送到: seq " + seq);
    }

    private static List<String> kinds(List<BrowserAgentActionEvent> events) {
        List<String> out = new ArrayList<String>();
        for (BrowserAgentActionEvent e : events) out.add(e.kind);
        return out;
    }

    @Test public void movesAreCoalescedWhileTheListenerIsBehindAndNothingCriticalIsLost() throws Exception {
        hub = new BrowserAgentActionHub(64);
        CountDownLatch gate = new CountDownLatch(1);
        Recorder slow = new Recorder(gate, null);
        Recorder fast = new Recorder(null, null);
        Subscription slowSubscription = hub.subscribe(slow);
        Subscription fastSubscription = hub.subscribe(fast);
        List<Action> actions = Collections.synchronizedList(new ArrayList<Action>());
        Set<Long> ids = Collections.synchronizedSet(new HashSet<Long>());
        // 先让慢的订阅方卡在第一条上：之后它的队列里从头到尾只有 AIM
        Action opener = hub.begin("点击", CLICKING).on("T0");
        assertTrue(opener.aim(0, 0, BrowserAgentActionEvent.PLAN_POINT) > 0);
        assertTrue("慢的订阅方要先进回调", slow.entered.await(10, TimeUnit.SECONDS));
        actions.add(opener);
        ids.add(opener.id);
        final int threads = 4, aimsPerThread = 500;

        runConcurrently(threads, new Body() {
            @Override public void run(int index) {
                Action action = hub.begin("点击", CLICKING).on("T" + index);
                actions.add(action);
                ids.add(action.id);
                for (int i = 0; i < aimsPerThread; i++)
                    assertTrue("有订阅者时 aim 一定拿到序号", action.aim(i, index, BrowserAgentActionEvent.PLAN_POINT) > 0);
            }
        });
        assertEquals("每条线程各一次动作，actionId 不重复", threads + 1, ids.size());
        assertEquals("监听跟不上时队列里只留最新的一条 AIM", 1, slowSubscription.queued());
        assertEquals("2000 条里第一条排进去，其余 1999 条都是被更新的那条顶掉的",
                threads * aimsPerThread - 1, slowSubscription.merged());
        assertEquals("队列没满，不该丢任何事件", 0, slowSubscription.dropped());
        fast.awaitDrained(fastSubscription, 1, 10_000);
        int fastAims = fast.of(AIM).size();
        assertTrue("一个订阅卡着不影响另一个订阅：它已经收到了事件", fastAims >= 1);
        assertTrue("没被卡住的订阅自己队列里相邻的 AIM 也只留最新一条", fastAims < threads * aimsPerThread + 1);
        assertEquals("它的 AIM 去了哪里要有账", threads * aimsPerThread + 1,
                fastAims + fastSubscription.merged() + fastSubscription.dropped() + fastSubscription.staleDropped());

        gate.countDown();
        for (Action action : actions) {
            assertTrue(action.result(true, false, "已验证") > 0);
            action.end();
        }
        slow.awaitTotal(7, 10_000);
        fast.awaitTotal(fastAims + threads + 1, 10_000);
        assertEquals("卡住时拿在手里的那条 + 合并后留下的最新一条", 2, slow.of(AIM).size());
        assertEquals(threads + 1, slow.of(STATUS).size());
        assertEquals("没被卡住的订阅：结果一条不少", threads + 1, fast.of(STATUS).size());
        assertStrictlyIncreasing(Recorder.seqs(slow.events));
        assertStrictlyIncreasing(Recorder.seqs(fast.events));
        for (BrowserAgentActionEvent e : slow.events) assertTrue("actionId 不该重复用到别的事件上", ids.contains(e.actionId));
        assertEquals("没有动作在跑", 0, hub.depth());
        assertEquals("没有任何一条关键事件被丢", 0, slowSubscription.criticalDropped());
        assertEquals(0, fastSubscription.criticalDropped());
    }

    private static final int AIM_KIND = 0, PRESS_KIND = 1, RELEASE_KIND = 2, RESULT_KIND = 3, CLEAR_KIND = 4;

    @Test public void interleavedPressReleaseAndClearKeepTheirOrderAndActionIdentity() throws Exception {
        hub = new BrowserAgentActionHub(256);
        CountDownLatch gate = new CountDownLatch(1);
        Recorder slow = new Recorder(gate, null);
        Subscription subscription = hub.subscribe(slow);
        final int threads = 4, actionsPerThread = 60;
        final List<List<long[]>> perThread = new ArrayList<List<long[]>>();
        for (int i = 0; i < threads; i++) perThread.add(Collections.synchronizedList(new ArrayList<long[]>()));
        // 发射日志：序号 → {事件种类, 代次}。序号是连着的，从 1 起
        final Map<Long, long[]> log = Collections.synchronizedMap(new HashMap<Long, long[]>());
        final Object clearLock = new Object();   // 这个用例里只有 clear 会换代次：记代次的时候不能被别的线程插进来

        runConcurrently(threads, new Body() {
            @Override public void run(int index) {
                for (int i = 0; i < actionsPerThread; i++) {
                    Action action = hub.begin("点击", CLICKING);
                    long[] row = new long[]{action.id, action.epoch, -1, -1, -1, -1};
                    long aim = action.aim(i, index, BrowserAgentActionEvent.PLAN_POINT);
                    row[2] = aim;
                    if (aim > 0) log.put(aim, new long[]{AIM_KIND, action.epoch});
                    row[3] = action.press(i, index);
                    log.put(row[3], new long[]{PRESS_KIND, action.epoch});
                    row[4] = action.release(i, index);
                    log.put(row[4], new long[]{RELEASE_KIND, action.epoch});
                    row[5] = action.result(true, false, "已验证");
                    log.put(row[5], new long[]{RESULT_KIND, action.epoch});
                    action.end();
                    perThread.get(index).add(row);
                    if (i % 11 == 5) synchronized (clearLock) {
                        long clear = hub.clear("停止");
                        if (clear > 0) log.put(clear, new long[]{CLEAR_KIND, hub.epoch()});
                    }
                }
            }
        });
        gate.countDown();
        // 按规则推一遍该送到什么：AIM 可以合并 / 丢；别的事件只在「代次已经过去」的时候不交
        List<Long> expected = new ArrayList<Long>();
        long maxEpoch = Long.MIN_VALUE;
        int staleNonAim = 0, aims = 0;
        for (long seq = 1; seq <= log.size(); seq++) {
            long[] row = log.get(seq);
            if (row[0] == AIM_KIND) {
                aims++;
                continue;
            }
            if (row[1] < maxEpoch) {
                staleNonAim++;
                continue;
            }
            expected.add(seq);
            maxEpoch = Math.max(maxEpoch, row[1]);
        }
        slow.awaitDrained(subscription, expected.size(), 15_000);

        Set<Long> actionIds = new HashSet<Long>();
        List<BrowserAgentActionEvent> delivered = new ArrayList<BrowserAgentActionEvent>(slow.events);
        List<BrowserAgentActionEvent> nonAim = new ArrayList<BrowserAgentActionEvent>();
        for (BrowserAgentActionEvent e : delivered) if (!AIM.equals(e.kind)) nonAim.add(e);
        assertEquals("PRESS / RELEASE / 结果 / CLEAR 按序送到，除了代次已经过去的，一条不少", expected, Recorder.seqs(nonAim));
        assertStrictlyIncreasing(Recorder.seqs(delivered));
        Set<Long> seqs = new HashSet<Long>();
        for (BrowserAgentActionEvent e : delivered) {
            assertTrue("seq 重复: " + e, seqs.add(e.seq));
            assertEquals("交出去的事件带的种类和发射时一致", log.get(e.seq)[0], kindCode(e));
        }
        for (List<long[]> one : perThread)
            for (long[] row : one) {
                assertTrue("actionId 重复: " + row[0], actionIds.add(row[0]));
                if (!expected.contains(row[5])) continue;   // 这次动作被别的线程的清屏盖过去了：余下的事件按规则不交
                int press = indexOf(delivered, row[3]), release = indexOf(delivered, row[4]), result = indexOf(delivered, row[5]);
                assertTrue("同一次动作的 RELEASE 排在 PRESS 之后", release > press);
                assertTrue("同一次动作的结果排在 RELEASE 之后", result > release);
                for (int at : new int[]{press, release, result}) assertEquals("一次动作的事件都带同一个 actionId", row[0], delivered.get(at).actionId);
            }
        long deliveredAims = slow.of(AIM).size();
        assertTrue("移动确实被合并 / 丢掉了一部分: 发出 " + aims + "，送到 " + deliveredAims, deliveredAims < aims);
        assertEquals("AIM 去了哪里要有账：合并 + 丢弃 + 代次过去 + 送到 = 发出",
                aims - deliveredAims, subscription.merged() + subscription.dropped() + (subscription.staleDropped() - staleNonAim));
        assertEquals("关键事件不到硬上限不丢", 0, subscription.criticalDropped());
    }

    private static int kindCode(BrowserAgentActionEvent e) {
        if (AIM.equals(e.kind)) return AIM_KIND;
        if (PRESS.equals(e.kind)) return PRESS_KIND;
        if (BrowserAgentActionEvent.RELEASE.equals(e.kind)) return RELEASE_KIND;
        return CLEAR.equals(e.kind) ? CLEAR_KIND : RESULT_KIND;
    }

    @Test public void pressReleaseAndClearFromOneActionAfterAnotherArriveInExactOrder() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = new Recorder(null, null);
        Subscription subscription = hub.subscribe(recorder);
        Action click = hub.begin("点击", CLICKING);
        long aim = click.aim(1, 1, BrowserAgentActionEvent.PLAN_POINT), press = click.press(1, 1);
        long release = click.release(1, 1), result = click.result(true, false, "已验证");
        click.end();
        long stop = hub.clear("停止");
        Action drag = hub.begin("拖动", CLICKING);
        long dragAim = drag.aim(2, 2, BrowserAgentActionEvent.PLAN_POINT), dragPress = drag.press(2, 2);
        long dragRelease = drag.release(3, 3);
        drag.end();
        hub.advanceEpoch("页面跳转");
        recorder.awaitTotal(10, 10_000);
        assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L),
                Arrays.asList(aim, press, release, result, stop, dragAim, dragPress, dragRelease));
        assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), Recorder.seqs(recorder.events));
        assertEquals(Arrays.asList(AIM, PRESS, BrowserAgentActionEvent.RELEASE, STATUS, CLEAR, AIM, PRESS,
                BrowserAgentActionEvent.RELEASE, STATUS, CLEAR), kinds(recorder.events));
        List<BrowserAgentActionEvent> statuses = recorder.of(STATUS);
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, statuses.get(0).outcome());
        assertEquals("拖动没有报结果：收尾按「结果未报告」交待，不当成成功", BrowserAgentActionEvent.OUTCOME_PENDING, statuses.get(1).outcome());
        assertEquals("停止", recorder.of(CLEAR).get(0).label);
        assertEquals("页面跳转", recorder.of(CLEAR).get(1).label);
        assertEquals(0, subscription.merged());
        assertEquals(0, subscription.dropped());
        assertEquals(0, subscription.staleDropped());
    }

    @Test public void stoppingDropsWhateverTheRunningActionEmitsAfterwards() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = new Recorder(null, null);
        Subscription subscription = hub.subscribe(recorder);
        Action running = hub.begin("点击", CLICKING);
        assertEquals(1, running.press(1, 1));
        assertEquals(2, hub.clear("停止"));
        // 动作还在跑：它余下的事件照常发射、带着清屏之前的代次，投递时丢掉
        assertTrue(running.release(1, 1) > 2);
        assertTrue(running.result(true, false, "已验证") > 2);
        running.end();
        recorder.awaitTotal(2, 10_000);
        assertEquals(Arrays.asList(PRESS, CLEAR), kinds(recorder.events));
        assertEquals(2, subscription.staleDropped());
        Action next = hub.begin("点击", CLICKING);   // 清屏之后开始的动作不受影响
        long press = next.press(2, 2);
        next.end();
        recorder.awaitTotal(4, 10_000);
        assertEquals(press, recorder.events.get(2).seq);
        assertTrue(recorder.events.get(2).sessionEpoch > running.epoch);
    }

    @Test public void aFullQueueDropsTheOldestAimsAndKeepsEveryCriticalEvent() throws Exception {
        hub = new BrowserAgentActionHub(8);
        CountDownLatch gate = new CountDownLatch(1);
        Recorder slow = new Recorder(gate, null);
        Subscription subscription = hub.subscribe(slow);
        List<Long> critical = new ArrayList<Long>();
        int actions = 15, aims = 0;
        for (int i = 0; i < actions; i++) {
            Action action = hub.begin("点击", CLICKING);
            if (action.aim(i, i, BrowserAgentActionEvent.PLAN_POINT) > 0) aims++;
            critical.add(action.press(i, i));
            critical.add(action.release(i, i));
            critical.add(action.result(true, false, "已验证"));
            action.end();
        }
        assertTrue("队列里几乎全是关键事件，早就超过了容量", subscription.queued() > 8);
        gate.countDown();
        slow.awaitDrained(subscription, critical.size(), 10_000);
        assertEquals(critical, Recorder.seqs(slow.actionCritical()));
        long deliveredAims = slow.of(AIM).size();
        assertTrue("AIM 最多留到容量那么多: " + deliveredAims, deliveredAims <= 8);
        assertEquals("AIM 去了哪里要有账", aims - deliveredAims, subscription.merged() + subscription.dropped());
        assertEquals(0, subscription.criticalDropped());
    }

    @Test public void withNoAimsLeftToDropCriticalEventsStillArriveBeyondCapacity() throws Exception {
        hub = new BrowserAgentActionHub(8);
        Recorder slow = new Recorder(null, null);
        Subscription subscription = hub.subscribe(slow);
        Action action = hub.begin("拖动", CLICKING);
        List<Long> presses = new ArrayList<Long>();
        for (int i = 0; i < 50; i++) presses.add(action.press(i, i));
        action.end();
        slow.awaitTotal(51, 10_000);
        assertEquals(presses, Recorder.seqs(slow.of(PRESS)));
        assertEquals("收尾补的那条「结果未报告」也在", 1, slow.of(STATUS).size());
        assertEquals("没有 AIM 可丢的时候，容量 8 的队列照收 51 条关键事件", 0, subscription.criticalDropped());
        assertEquals(0, subscription.dropped());
    }

    @Test public void aFullQueueOfCriticalEventsTakesAnIntermediateStatusOutFirst() throws Exception {
        hub = new BrowserAgentActionHub(8);
        CountDownLatch gate = new CountDownLatch(1);
        Recorder slow = new Recorder(gate, null);
        Subscription subscription = hub.subscribe(slow);
        Action action = hub.begin("输入", BrowserAgentActionEvent.PHASE_TYPING);
        assertTrue(action.aim(1, 1, BrowserAgentActionEvent.RECT_CENTER_ESTIMATE) > 0);
        assertTrue("慢的订阅方先把 AIM 拿在手里", slow.entered.await(10, TimeUnit.SECONDS));
        List<Long> kept = new ArrayList<Long>();
        for (int i = 0; i < 6; i++) kept.add(action.press(i, i));
        assertTrue(action.status(BrowserAgentActionEvent.PHASE_TYPING, "正在输入") > 0);
        for (int i = 6; i < 30; i++) kept.add(action.press(i, i));
        assertEquals("6 条 PRESS + 中间状态 = 容量 8，后面的 23 条照收", 30, subscription.queued());
        action.end();
        gate.countDown();
        slow.awaitTotal(32, 10_000);
        assertEquals(kept, Recorder.seqs(slow.of(PRESS)));
        assertEquals("中间状态被挤掉了，收尾补的结果还在", 1, slow.of(STATUS).size());
        assertEquals(1, slow.of(AIM).size());
        assertEquals("只丢了那一条中间状态", 1, subscription.dropped());
        assertEquals(0, subscription.criticalDropped());
    }

    @Test public void aDeadListenerCanOnlyBackUpCriticalEventsToTheHardCap() throws Exception {
        hub = new BrowserAgentActionHub(8);
        CountDownLatch gate = new CountDownLatch(1);
        Recorder slow = new Recorder(gate, null);
        Subscription subscription = hub.subscribe(slow);
        Action action = hub.begin("拖动", CLICKING);
        action.press(0, 0);
        assertTrue("第一条回调先进订阅方手里（离开队列）", slow.entered.await(10, TimeUnit.SECONDS));
        for (int i = 1; i < 200; i++) action.press(i, i);
        assertEquals("硬上限 = 容量 × 8", 64, subscription.queued());
        action.end();   // 收尾补一条结果，也挤掉最旧的一条
        gate.countDown();
        slow.awaitTotal(65, 10_000);   // 卡住时拿在手里的第一条 + 队列里的 64 条
        List<BrowserAgentActionEvent> delivered = slow.of(PRESS);
        assertEquals(64, delivered.size());
        assertEquals("卡住时拿在手里的第一条", 0.0, delivered.get(0).cssX, 0);
        for (int i = 1; i < delivered.size(); i++)
            assertEquals("队列里留的是最新的那些，按序送到", 136.0 + i, delivered.get(i).cssX, 0);
        // 队列里始终只留 64 条：第一条 PRESS 在订阅方手里，不算在内 → 挤掉 (200 - 1) - 64 = 135 条，收尾那条结果再挤掉 1 条
        assertEquals("到硬上限才丢，丢了多少有账", 200 - 1 - 64 + 1, subscription.criticalDropped());
    }

    @Test public void callbacksNeverRunOnTheActionThreadOrUnderTheSessionLock() throws Exception {
        hub = new BrowserAgentActionHub();
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
        try {
            Recorder recorder = new Recorder(null, session);
            Subscription subscription = hub.subscribe(recorder);
            synchronized (session) {   // 动作方法就是在这种情形下发射的：拿着会话锁
                Action action = hub.begin("点击", CLICKING);
                action.press(3, 4);
                action.release(3, 4);
                action.result(true, false, "已验证");
                action.end();
                hub.clear("停止");
            }
            recorder.awaitTotal(4, 10_000);
            assertEquals(Arrays.asList(PRESS, BrowserAgentActionEvent.RELEASE, STATUS, CLEAR), kinds(recorder.events));
            assertNotSame("回调不在发动作的线程上", Thread.currentThread(), recorder.callbackThread.get());
            assertEquals(0, subscription.listenerErrors());
        } finally {
            session.close();
        }
    }

    @Test public void aThrowingListenerIsCountedAndDoesNotStopTheStreamOrOtherListeners() throws Exception {
        hub = new BrowserAgentActionHub();
        final CountDownLatch calls = new CountDownLatch(3);
        Subscription broken = hub.subscribe(new BrowserAgentActionListener() {
            @Override public void onAgentAction(BrowserAgentActionEvent event) {
                calls.countDown();
                throw new NullPointerException("界面侧出错");
            }
        });
        Recorder healthy = new Recorder(null, null);
        hub.subscribe(healthy);
        Action action = hub.begin("点击", CLICKING);
        action.press(1, 1);
        action.result(false, true, "未执行");
        action.end();
        hub.clear("停止");
        assertTrue(calls.await(10, TimeUnit.SECONDS));
        healthy.awaitTotal(3, 10_000);
        assertEquals("出错的那三条都记了账", 3, broken.listenerErrors());
        assertEquals(3, healthy.events.size());
    }

    @Test public void unsubscribingStopsThatListenerOnly() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder first = new Recorder(null, null), second = new Recorder(null, null);
        Subscription subscription = hub.subscribe(first);
        hub.subscribe(second);
        Action before = hub.begin("点击", CLICKING);
        before.press(1, 1);
        before.end();
        first.awaitTotal(2, 10_000);
        second.awaitTotal(2, 10_000);
        subscription.close();
        subscription.close();
        assertFalse(subscription.isOpen());
        Action after = hub.begin("点击", CLICKING);
        after.press(2, 2);
        after.end();
        second.awaitTotal(4, 10_000);
        assertEquals("注销之后不再收", 2, first.events.size());
        assertEquals(4, second.events.size());
    }

    @Test public void endingAnActionWithoutAResultReportsItAsUnreportedNeverAsSuccess() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = new Recorder(null, null);
        hub.subscribe(recorder);
        Action silent = hub.begin("点击", CLICKING);
        silent.end();
        Action unfinished = hub.begin("点击", CLICKING);
        unfinished.aim(5, 5, BrowserAgentActionEvent.PLAN_POINT);
        unfinished.press(5, 5);
        unfinished.end();
        unfinished.end();
        Action twice = hub.begin("点击", CLICKING);
        twice.press(6, 6);
        twice.result(true, false, "已验证");
        twice.result(false, true, "再来一条不该发");
        twice.end();
        recorder.awaitTotal(5, 10_000);
        List<BrowserAgentActionEvent> statuses = recorder.of(STATUS);
        assertEquals(2, statuses.size());
        BrowserAgentActionEvent unreported = statuses.get(0);
        assertEquals(BrowserAgentActionEvent.OUTCOME_PENDING, unreported.outcome());
        assertTrue(unreported.statusText, unreported.statusText.contains("结果未报告"));
        assertEquals("没有发射过任何事件的动作，收尾也不发", 5, recorder.events.size());
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, statuses.get(1).outcome());
        assertEquals("结果只认第一条", "已验证", statuses.get(1).statusText);
        assertEquals(0, hub.depth());
    }

    @Test public void aDisabledHubStartsNeitherTheEmitterNorSubscriptions() {
        hub = new BrowserAgentActionHub();
        hub.setEnabled(false);
        Subscription subscription = hub.subscribe(new BrowserAgentActionListener() {
            @Override public void onAgentAction(BrowserAgentActionEvent event) { fail("关着的时候不该有回调"); }
        });
        assertFalse(subscription.isOpen());
        assertEquals(0, hub.subscriptionCount());
        assertTrue(hub.begin("点击", CLICKING).isNone());
        assertEquals("关着的时候清屏也不发", 0, hub.clear("停止"));
        assertEquals(0, hub.depth());
    }

    @Test public void turningItOffClearsExistingSubscribersThenStopsEverything() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = new Recorder(null, null);
        Subscription subscription = hub.subscribe(recorder);
        Action action = hub.begin("点击", CLICKING);
        action.press(1, 1);
        action.end();
        hub.setEnabled(false);
        recorder.awaitTotal(3, 10_000);
        List<BrowserAgentActionEvent> clears = recorder.of(CLEAR);
        assertEquals("关掉时给现有订阅发一条 CLEAR", 1, clears.size());
        assertEquals(BrowserAgentActionHub.LABEL_DISABLED, clears.get(0).label);
        assertFalse(subscription.isOpen());
        assertTrue(hub.begin("点击", CLICKING).isNone());
        assertEquals(0, hub.clear("停止"));
        assertEquals(3, recorder.events.size());
    }

    @Test public void closingDeliversTheFinalClearInOrderThenStops() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = new Recorder(null, null);
        Subscription subscription = hub.subscribe(recorder);
        Action action = hub.begin("点击", CLICKING);
        action.aim(1, 1, BrowserAgentActionEvent.PLAN_POINT);
        action.press(1, 1);
        action.end();
        hub.close("会话关闭");
        recorder.awaitTotal(4, 10_000);
        assertEquals(Arrays.asList(AIM, PRESS, STATUS, CLEAR), kinds(recorder.events));
        assertEquals("会话关闭", recorder.of(CLEAR).get(0).label);
        assertFalse(subscription.isOpen());
        assertTrue(hub.begin("点击", CLICKING).isNone());
        assertFalse(hub.subscribe(recorder).isOpen());
        hub.close("再关一次");
        assertEquals(4, recorder.events.size());
    }

    @Test public void withNoSubscribersNothingIsEmittedOrNumbered() throws Exception {
        hub = new BrowserAgentActionHub();
        Action action = hub.begin("点击", CLICKING);
        assertTrue(action.isNone());
        assertEquals(0, action.press(1, 1));
        assertEquals(0, action.result(true, false, "已验证"));
        action.end();
        assertEquals(0, hub.depth());
        assertEquals(0, hub.clear("停止"));
        Recorder late = new Recorder(null, null);
        hub.subscribe(late);
        assertEquals("空句柄：有了订阅者也不补发", 0, action.press(9, 9));
        Action next = hub.begin("点击", CLICKING);
        assertFalse(next.isNone());
        assertEquals("序号从 1 起：空句柄没占号", 1, next.press(2, 2));
        next.end();
        late.awaitTotal(2, 10_000);
        assertEquals(Long.valueOf(1), Recorder.seqs(late.events).get(0));
        assertEquals(next.id, late.events.get(0).actionId);
    }

    @Test public void anEventCarriesOnlySanitizedShortTextAndHonestCoordinates() {
        BrowserAgentActionEvent estimate = new BrowserAgentActionEvent(7, 3, 9, "T1", AIM,
                12.5, 20, BrowserAgentActionEvent.RECT_CENTER_ESTIMATE, "clicking", "点击", true, true, "x",
                Double.NaN, 5, 42L);
        assertTrue(estimate.hasPosition);
        assertEquals(BrowserAgentActionEvent.RECT_CENTER_ESTIMATE, estimate.positionKind);
        assertEquals("同时给 verified 和 failed 时不认成功", false, estimate.verified);
        assertEquals(BrowserAgentActionEvent.OUTCOME_FAILED, estimate.outcome());
        assertEquals(0, estimate.deltaX, 0);
        assertEquals(5, estimate.deltaY, 0);
        BrowserAgentActionEvent noPosition = new BrowserAgentActionEvent(7, 4, 9, null, STATUS,
                12.5, 20, BrowserAgentActionEvent.NONE, null, null, false, false, null, 0, 0, 42L);
        assertFalse(noPosition.hasPosition);
        assertEquals(BrowserAgentActionEvent.NONE, noPosition.positionKind);
        assertEquals(0, noPosition.cssX, 0);
        assertEquals(BrowserAgentActionEvent.PHASE_BROWSING, noPosition.phase);
        assertTrue("中间状态不是关键事件", !noPosition.critical);
        BrowserAgentActionEvent result = new BrowserAgentActionEvent(7, 5, 9, "", STATUS,
                0, 0, BrowserAgentActionEvent.NONE, BrowserAgentActionEvent.PHASE_DONE, "点击", false, false, "x", 0, 0, 42L);
        assertTrue("带结果的状态是关键事件", result.critical);
        assertTrue(result.isTerminal());
        BrowserAgentActionEvent nan = new BrowserAgentActionEvent(7, 6, 9, "", AIM,
                Double.NaN, 20, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0, 0, 42L);
        assertFalse("坐标不是有限数就不带坐标", nan.hasPosition);
        assertEquals("\u4e2d 间 状态: ok", BrowserAgentActionHub.clean("\u4e2d\u0007\n 间\t状态: ok  ", 40));
        assertEquals("\u4e00\u4e8c\u4e09\u56db\u4e94\u516d\u4e03\u516b\u4e5d\u5341\u7532\u4e59\u4e19\u4e01",
                BrowserAgentActionHub.clean("\u4e00\u4e8c\u4e09\u56db\u4e94\u516d\u4e03\u516b\u4e5d\u5341\u7532\u4e59\u4e19\u4e01\u620a\u5df1", 14));
    }
}
