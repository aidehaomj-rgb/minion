package com.minion.core.tools.browser.cursor;

import com.google.gson.JsonObject;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Subscription;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 代次与人工接管（可视化光标事件流，2026-12-23）：会话切换、主导航之后旧代次的事件按规则过滤；
 * {@code requestTakeover} 先发 CLEAR、再去拿会话锁，正在跑的动作清屏之后不再冒出来。
 */
public class BrowserAgentActionEpochTest {
    private static final String AIM = BrowserAgentActionEvent.AIM, PRESS = BrowserAgentActionEvent.PRESS,
            STATUS = BrowserAgentActionEvent.STATUS, CLEAR = BrowserAgentActionEvent.CLEAR;

    private static final class Recorder implements BrowserAgentActionListener {
        final List<BrowserAgentActionEvent> events = new ArrayList<BrowserAgentActionEvent>();
        @Override public void onAgentAction(BrowserAgentActionEvent event) {
            synchronized (this) { events.add(event); }
        }
        synchronized List<BrowserAgentActionEvent> copy() { return new ArrayList<BrowserAgentActionEvent>(events); }
        void awaitTotal(int expected) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (copy().size() < expected) {
                assertTrue("等订阅方收到 " + expected + " 条事件，超时的时候收到 " + copy().size(), System.nanoTime() < end);
                Thread.sleep(5);
            }
        }
    }

    /** 假的接管入口：先卡住（模拟另一个动作正拿着会话锁），放开之后才真的接管 */
    private final CountDownLatch pauseEntered = new CountDownLatch(1);
    private final CountDownLatch resumePause = new CountDownLatch(1);
    private volatile int pauseCount;

    private BrowserSession session;
    private BrowserAgentActionHub hub;
    private Subscription subscription;

    @After public void shutdown() {
        resumePause.countDown();
        if (session != null) session.close();
        if (hub != null) hub.close();
    }

    private static BrowserSession disconnectedSession() {
        return new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
    }

    private Recorder subscribe(BrowserAgentActionHub target) {
        Recorder recorder = new Recorder();
        subscription = target.subscribe(recorder);
        assertTrue(subscription.isOpen());
        return recorder;
    }

    @Test public void aNavigationWhileNothingRunsClearsAndAdvancesTheEpoch() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = subscribe(hub);
        long before = hub.epoch();
        hub.advanceEpoch("页面跳转");
        recorder.awaitTotal(1);
        BrowserAgentActionEvent clear = recorder.copy().get(0);
        assertEquals(CLEAR, clear.kind);
        assertTrue(clear.sessionEpoch > before);
        assertEquals(hub.epoch(), clear.sessionEpoch);
        assertEquals("页面跳转", clear.label);
        assertEquals(0, clear.actionId);
    }

    @Test public void aNavigationDuringAnActionOnlyAdvancesTheEpochSoTheActionCanStillReport() throws Exception {
        hub = new BrowserAgentActionHub();
        Recorder recorder = subscribe(hub);
        Action action = hub.begin("点击", BrowserAgentActionEvent.PHASE_CLICKING);
        long actionEpoch = action.epoch;
        long seq = action.press(10, 20);
        hub.advanceEpoch("页面跳转");
        long release = action.release(10, 20), result = action.result(true, false, "已验证");
        action.end();
        assertTrue("动作还在跑：这次导航只换代次，不发 CLEAR", hub.epoch() > actionEpoch);
        assertTrue(release > seq && result > release);
        recorder.awaitTotal(3);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals("这次动作的结果照常送到，没有 CLEAR 把它冲掉", 3, events.size());
        for (BrowserAgentActionEvent e : events) assertEquals(actionEpoch, e.sessionEpoch);
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(2).outcome());
        // 下一次动作带着新代次来：订阅方先清再画
        Action next = hub.begin("点击", BrowserAgentActionEvent.PHASE_CLICKING);
        long aim = next.aim(1, 1, BrowserAgentActionEvent.PLAN_POINT);
        next.end();
        recorder.awaitTotal(5);
        BrowserAgentActionEvent moved = recorder.copy().get(3);
        assertEquals(AIM, moved.kind);
        assertEquals(aim, moved.seq);
        assertTrue(moved.sessionEpoch > actionEpoch);
    }

    @Test public void theSubscriberDropsLateEventsFromAnOldEpoch() {
        BrowserAgentActionFilter filter = new BrowserAgentActionFilter();
        BrowserAgentActionEvent aim = new BrowserAgentActionEvent(10, 1, 1, "", AIM, 1, 1,
                BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0, 0, 1);
        BrowserAgentActionEvent clear = new BrowserAgentActionEvent(11, 2, 0, "", CLEAR, 0, 0,
                BrowserAgentActionEvent.NONE, "done", "页面跳转", false, false, "", 0, 0, 2);
        BrowserAgentActionEvent lateRelease = new BrowserAgentActionEvent(10, 3, 1, "", BrowserAgentActionEvent.RELEASE,
                1, 1, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0, 0, 3);
        BrowserAgentActionEvent nextAim = new BrowserAgentActionEvent(12, 4, 2, "", AIM, 2, 2,
                BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0, 0, 4);
        assertTrue(filter.accept(aim));
        assertFalse("同一个代次不是新代次", filter.isNewerEpoch(aim));
        assertTrue("CLEAR 带的是新代次：订阅方先清屏再收", filter.isNewerEpoch(clear));
        assertTrue(filter.accept(clear));
        assertFalse("收下之后它就不再是「新」代次了", filter.isNewerEpoch(clear));
        assertTrue(lateRelease.isStale(filter.epoch()));
        assertFalse("旧页面上迟到的 RELEASE 丢掉", filter.accept(lateRelease));
        assertEquals(11, filter.epoch());
        assertTrue("同代次的事件照常放行", filter.accept(new BrowserAgentActionEvent(11, 5, 0, "", CLEAR, 0, 0,
                BrowserAgentActionEvent.NONE, "done", "停止", false, false, "", 0, 0, 5)));
        assertTrue(filter.accept(nextAim));
        assertEquals(12, filter.epoch());
        filter.reset();
        assertEquals("换订阅的会话之后从零开始", 0, filter.epoch());
        assertTrue(filter.accept(aim));
        assertFalse(filter.accept(null));
    }

    @Test public void epochsNeverGoBackwardsAcrossHubs() {
        BrowserAgentActionHub first = new BrowserAgentActionHub(), second = new BrowserAgentActionHub();
        try {
            long a = first.epoch(), b = second.epoch();
            assertTrue("两个会话的代次也不重复", b > a);
            first.advanceEpoch("页面跳转");
            assertTrue(first.epoch() > b);
            long c = first.epoch();
            assertEquals(0, first.clear("停止"));
            assertTrue(first.epoch() > c);
        } finally {
            first.close();
            second.close();
        }
    }

    @Test public void takeoverClearsBeforeItWaitsForTheSessionLockAndTheOldActionStaysCleared() throws Exception {
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
            @Override public synchronized JsonObject pauseForUserTakeover() {
                pauseCount++;
                pauseEntered.countDown();
                try { resumePause.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                JsonObject state = new JsonObject();
                state.addProperty("status", "waiting_user");
                state.addProperty("userTakeover", true);
                return state;
            }
        };
        hub = session.agentActions();
        Recorder recorder = subscribe(hub);
        // 一个动作正拿着会话锁在跑：它已经按下了
        Action running = hub.begin("点击", BrowserAgentActionEvent.PHASE_CLICKING);
        assertEquals(1, running.press(30, 40));
        recorder.awaitTotal(1);

        ExecutorService background = Executors.newSingleThreadExecutor();
        try {
            Future<JsonObject> takeover = background.submit(new Callable<JsonObject>() {
                @Override public JsonObject call() throws IOException {
                    return BrowserAgentActionHub.requestTakeover(session, null);
                }
            });
            assertTrue("接管要去拿会话锁", pauseEntered.await(10, TimeUnit.SECONDS));
            recorder.awaitTotal(2);
            BrowserAgentActionEvent clear = recorder.copy().get(1);
            assertEquals("会话锁还没拿到，CLEAR 已经先发出去了", CLEAR, clear.kind);
            assertEquals(BrowserAgentActionHub.LABEL_TAKEOVER, clear.label);
            assertFalse("这时候接管本身还没做成", takeover.isDone());

            running.release(30, 40);
            running.result(true, false, "已验证");
            running.end();
            assertTrue(running.press(31, 41) > 0);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (subscription.queued() > 0) {
                assertTrue("等队列排空", System.nanoTime() < end);
                Thread.sleep(5);
            }
            assertEquals("清屏之后旧动作余下的事件一条也没交出来", 2, recorder.copy().size());
            assertEquals(3, subscription.staleDropped());

            resumePause.countDown();
            JsonObject state = takeover.get(10, TimeUnit.SECONDS);
            assertTrue(state.get("userTakeover").getAsBoolean());
            assertEquals("走的是 BrowserSession 现有的接管入口，而且只走了一次", 1, pauseCount);
        } finally {
            resumePause.countDown();
            background.shutdownNow();
        }
    }

    @Test public void aTakeoverThatCannotHappenStillClearsFirstAndReportsTheOriginalReason() throws Exception {
        session = disconnectedSession();   // 没打开过页面：现有的接管入口会拒绝
        hub = session.agentActions();
        Recorder recorder = subscribe(hub);
        Action action = hub.begin("点击", BrowserAgentActionEvent.PHASE_CLICKING);
        assertEquals(1, action.press(1, 1));
        recorder.awaitTotal(1);
        try {
            BrowserAgentActionHub.requestTakeover(session, "  ");
            fail("没有页面时不该接管成功");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("还没有打开任何页面"));
        }
        recorder.awaitTotal(2);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals("接管没做成，清屏照样已经发出去了", CLEAR, events.get(1).kind);
        assertEquals("空白的原因按默认文案", BrowserAgentActionHub.LABEL_TAKEOVER, events.get(1).label);
        assertEquals("会话没有被带上「用户接管」", "ready", session.automationState().get("status").getAsString());
        assertEquals(0, pauseCount);
    }

    @Test public void requestTakeoverWithoutASessionIsRefused() throws Exception {
        try {
            BrowserAgentActionHub.requestTakeover(null, null);
            fail("没有会话就该报错");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("没有可以接管的浏览器会话"));
        }
    }
}
