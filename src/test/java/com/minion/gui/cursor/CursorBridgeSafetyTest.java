package com.minion.gui.cursor;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class CursorBridgeSafetyTest {
    private static final class Sink implements BrowserCursorBridge.Sink {
        int aim, press, release, scroll, clear;
        public void setEnabled(boolean v) { }
        public void setVisible(boolean v) { }
        public void setViewportMapping(double a, double b, double c, double d, double e, double f) { }
        public void aim(long a, long b, double c, double d, boolean e, String f, String g) { aim++; }
        public void press(long a, long b, double c, double d) { press++; }
        public void release(long a, long b, boolean c, boolean d, String e) { release++; }
        public void scrollHint(long a, double b, double c, int d) { scroll++; }
        public void clearAndStop() { clear++; }
    }

    private static BrowserAgentActionEvent event(long seq, long action, String target, String kind,
                                                  double x, double y, String phase, String pos) {
        return epochEvent(1, seq, action, target, kind, x, y, phase, pos);
    }

    private static BrowserAgentActionEvent epochEvent(long epoch, long seq, long action, String target, String kind,
                                                      double x, double y, String phase, String pos) {
        return new BrowserAgentActionEvent(epoch, seq, action, target, kind, x, y, pos, phase, "",
                true, false, "", 0, 0, System.nanoTime());
    }

    private static BrowserCursorBridge bridge(Sink sink) {
        return new BrowserCursorBridge(sink, () -> null, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
    }

    private static BrowserSession targetSession(final String target) {
        String chrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        return new BrowserSession(new ChromeLauncher(chrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
            @Override public synchronized String currentTabId() { return target; }
        };
    }

    @Test public void takeoverLatchBlocksAllLateDrawingAndCanResume() {
        Sink sink = new Sink(); BrowserCursorBridge bridge = bridge(sink);
        bridge.enqueue(event(1, 1, "", BrowserAgentActionEvent.AIM, 10, 20, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(1, sink.aim);
        bridge.latchTakeover();
        int beforeAim = sink.aim, beforePress = sink.press, beforeRelease = sink.release;
        bridge.enqueue(event(2, 2, "", BrowserAgentActionEvent.AIM, 20, 30, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        bridge.enqueue(event(3, 2, "", BrowserAgentActionEvent.PRESS, 20, 30, "clicking", BrowserAgentActionEvent.PLAN_POINT));
        bridge.enqueue(event(4, 2, "", BrowserAgentActionEvent.RELEASE, 20, 30, "clicking", BrowserAgentActionEvent.PLAN_POINT));
        bridge.enqueue(event(5, 2, "", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        bridge.enqueue(event(6, 3, "", BrowserAgentActionEvent.SCROLL, 20, 30, "scrolling", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(beforeAim, sink.aim); assertEquals(beforePress, sink.press); assertEquals(beforeRelease, sink.release);
        assertTrue(bridge.isTakeoverLatched());
        bridge.releaseTakeoverLatch();
        bridge.enqueue(event(7, 4, "", BrowserAgentActionEvent.AIM, 30, 40, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertFalse(bridge.isTakeoverLatched()); assertEquals(beforeAim + 1, sink.aim);
    }

    @Test public void failedResumeKeepsLatchUntilSuccessfulResume() {
        Sink sink = new Sink(); BrowserCursorBridge bridge = bridge(sink);
        bridge.latchTakeover(); bridge.releaseTakeoverLatchIfResumed(false);
        assertTrue(bridge.isTakeoverLatched());
        bridge.enqueue(event(1, 1, "", BrowserAgentActionEvent.AIM, 1, 1, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(0, sink.aim);
        bridge.releaseTakeoverLatchIfResumed(true); assertFalse(bridge.isTakeoverLatched());
    }

    /** 切页靠 sessionEpoch 代次隔离：旧 epoch 迟到事件丢弃、新 epoch 新页签事件照常绘制，且桥从不调 synchronized currentTabId() */
    @Test public void oldEpochDroppedAfterSwitchTabWhileNewTabDrawnWithoutCurrentTabIdReads() {
        final AtomicInteger currentTabReads = new AtomicInteger();
        String chrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        BrowserSession session = new BrowserSession(new ChromeLauncher(chrome, 1, Paths.get("."), false, 1000),
                new CdpClient(1000, 1000)) {
            @Override public synchronized String currentTabId() { currentTabReads.incrementAndGet(); return "tabB"; }
        };
        Sink sink = new Sink();
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, () -> session, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        assertEquals(0, currentTabReads.get());

        bridge.enqueue(epochEvent(10, 1, 1, "tabA", BrowserAgentActionEvent.AIM, 10, 20, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(1, sink.aim);

        // 模拟 switchTab 推进 epoch 后新页签 tabB 的事件（与切页前 targetId 不同）必须正常画
        bridge.enqueue(epochEvent(20, 2, 2, "tabB", BrowserAgentActionEvent.AIM, 30, 40, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(2, sink.aim);
        int clearAfterNewEpoch = sink.clear;

        // 旧页签 epoch=10 的迟到 AIM 与迟到 STATUS(done) 都被 epochFilter 丢弃
        bridge.enqueue(epochEvent(10, 3, 3, "tabA", BrowserAgentActionEvent.AIM, 50, 60, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        bridge.enqueue(epochEvent(10, 4, 4, "tabA", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals(2, sink.aim);
        assertEquals(0, sink.release);
        assertEquals(clearAfterNewEpoch, sink.clear);

        bridge.enqueue(epochEvent(20, 5, 5, "tabB", BrowserAgentActionEvent.AIM, 70, 80, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(3, sink.aim);
        assertEquals(0, currentTabReads.get());
        assertEquals(0L, bridge.applyFailureCount());
        bridge.close();
    }

    /** 接管闩锁只由「继续」成功或 close 释放：刷新、开关关闭/重开不清闩锁；切到别的会话不误伤 B，切回 A 继续锁；解除后恢复 */
    @Test public void takeoverLatchSurvivesRefreshAndSwitchToggleAndScopesToLatchedSession() {
        Sink sink = new Sink();
        BrowserSession sessionA = targetSession("tabA"), sessionB = targetSession("tabB");
        AtomicReference<BrowserSession> current = new AtomicReference<BrowserSession>(sessionA);
        AtomicBoolean switchOn = new AtomicBoolean(true);
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, current::get, switchOn::get, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        bridge.latchTakeover();
        assertTrue(bridge.isTakeoverLatched());

        bridge.refreshNow();
        switchOn.set(false); bridge.refreshNow();
        switchOn.set(true); bridge.refreshNow();
        assertTrue("刷新与开关关闭/重开后闩锁仍保持", bridge.isTakeoverLatched());
        bridge.enqueue(epochEvent(10, 11, 11, "tabA", BrowserAgentActionEvent.AIM, 1, 1, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        bridge.enqueue(epochEvent(10, 12, 12, "tabA", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals(0, sink.aim);
        assertEquals(0, sink.release);

        current.set(sessionB); bridge.refreshNow();
        assertTrue("切到会话 B 时闩锁本身不丢", bridge.isTakeoverLatched());
        bridge.enqueue(epochEvent(10, 20, 20, "tabB", BrowserAgentActionEvent.AIM, 2, 2, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals("会话 A 的闩锁不误伤会话 B 的绘制", 1, sink.aim);

        current.set(sessionA); bridge.refreshNow();
        assertTrue("切回会话 A 闩锁仍在", bridge.isTakeoverLatched());
        bridge.enqueue(epochEvent(10, 30, 30, "tabA", BrowserAgentActionEvent.AIM, 3, 3, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals("切回会话 A 自动继续拦截", 1, sink.aim);

        bridge.releaseTakeoverLatchIfResumed(true);
        assertFalse(bridge.isTakeoverLatched());
        bridge.enqueue(epochEvent(10, 40, 40, "tabA", BrowserAgentActionEvent.AIM, 4, 4, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals("解除闩锁后新动作恢复绘制", 2, sink.aim);

        bridge.latchTakeover();
        assertTrue(bridge.isTakeoverLatched());
        bridge.close();
        assertFalse("close 销毁释放闩锁", bridge.isTakeoverLatched());
    }

    /** 换 BrowserSession 实例时清空 completedClickSeqs 防误去重；集合保持 <=256 有界且同会话同 actionId 仍去重 */
    @Test public void completedClickSeqsResetOnSessionSwitchAndBounded() throws Exception {
        Sink sink = new Sink();
        BrowserSession sessionA = targetSession("tabA"), sessionB = targetSession("tabB");
        AtomicReference<BrowserSession> current = new AtomicReference<BrowserSession>(sessionA);
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, current::get, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        bridge.enqueue(epochEvent(1, 1, 1, "tabA", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        bridge.enqueue(epochEvent(1, 2, 1, "tabA", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals("同一会话内同一 actionId 重复 STATUS(done) 只画一次结果", 1, sink.release);

        current.set(sessionB); bridge.refreshNow();
        bridge.enqueue(epochEvent(1, 3, 1, "tabB", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals("换新 BrowserSession 后 actionId 重新计数不被旧集合误吞", 2, sink.release);

        for (int i = 0; i < 400; i++)
            bridge.enqueue(epochEvent(1, 10 + i, 1000 + i, "tabB", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals(402, sink.release);
        bridge.enqueue(epochEvent(1, 999, 1399, "tabB", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals("最近一次结果仍在有界集合内可去重", 402, sink.release);

        java.lang.reflect.Field field = BrowserCursorBridge.class.getDeclaredField("completedClickSeqs");
        field.setAccessible(true);
        assertTrue("去重集合有界 <=256", ((Set<?>) field.get(bridge)).size() <= 256);
        bridge.close();
    }

    @Test public void phaseNormalizationAndDuplicateDoneAreStable() {
        assertEquals("clicking", BrowserCursorBridge.normalizePhase("press", "AIM"));
        assertEquals("scrolling", BrowserCursorBridge.normalizePhase("scroll", "SCROLL"));
        assertEquals("typing", BrowserCursorBridge.normalizePhase("typing", "STATUS"));
        assertEquals("done", BrowserCursorBridge.normalizePhase("done", "STATUS"));
        assertEquals("done", BrowserCursorBridge.normalizePhase("phase_done", "STATUS"));
        assertEquals("browsing", BrowserCursorBridge.normalizePhase(null, "AIM"));
        Sink sink = new Sink(); BrowserCursorBridge bridge = bridge(sink);
        bridge.enqueue(event(1, 9, "", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        bridge.enqueue(event(2, 9, "", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals(1, sink.release);
        for (int i = 0; i < 400; i++) bridge.enqueue(event(10 + i, 100 + i, "", BrowserAgentActionEvent.STATUS, 0, 0, "done", BrowserAgentActionEvent.NONE));
        assertEquals(401, sink.release);
        bridge.close();
    }

    @Test public void closeClearsLatchAndDoesNotWriteSinkAfterClosing() {
        Sink sink = new Sink(); BrowserCursorBridge bridge = bridge(sink);
        bridge.latchTakeover(); bridge.close();
        assertFalse(bridge.isTakeoverLatched());
        int clear = sink.clear;
        bridge.latchTakeover();
        assertEquals(clear, sink.clear);
    }

    private static void waitForLatchState(BrowserCursorBridge bridge, boolean expected) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end) {
            if (bridge.isTakeoverLatched() == expected) return;
            Thread.sleep(20);
        }
        assertEquals(expected, bridge.isTakeoverLatched());
    }

    /** 未打开任何页面（session.current == null）点「接管」：pauseForUserTakeover 抛 IOException 后乐观闩锁回滚，光标不再被误拦 */
    @Test public void takeoverWithoutOpenPageReleasesOptimisticLatch() throws Exception {
        Sink sink = new Sink();
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        final BrowserSession emptySession = new BrowserSession(
                new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, () -> emptySession, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        bridge.requestTakeoverAsync("未开页面试接管");
        assertTrue("点击瞬间乐观上锁", bridge.isTakeoverLatched());
        waitForLatchState(bridge, false);
        assertFalse("接管失败后闩锁回滚", bridge.isTakeoverLatched());
        // 接管时 hub.clear 已把代次推高（全局 EPOCHS 递增），这里用更大的新代次验证闩锁本身已不再拦截光标
        bridge.enqueue(epochEvent(Long.MAX_VALUE - 100, 1, 1, "tabA", BrowserAgentActionEvent.AIM, 10, 20, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals("回滚后虚拟光标照常绘制", 1, sink.aim);
        bridge.close();
    }

    /** sessionSupplier 返回 null 时接管同样失败并回滚闩锁 */
    @Test public void takeoverWithNullSessionReleasesOptimisticLatch() throws Exception {
        Sink sink = new Sink();
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, () -> null, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        bridge.requestTakeoverAsync("无会话接管");
        waitForLatchState(bridge, false);
        assertFalse(bridge.isTakeoverLatched());
        bridge.close();
    }

    /** 后一次新接管已重新上锁时，前一次迟到的失败回滚绝不能误清后一次的闩锁；正常接管成功后闩锁保持到「继续」成功 */
    @Test public void olderFailedTakeoverDoesNotClearNewerTakeoverLatch() throws Exception {
        Sink sink = new Sink();
        final java.util.concurrent.CountDownLatch firstEntered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch secondPaused = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        final AtomicInteger pauseCalls = new AtomicInteger();
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        final BrowserSession session = new BrowserSession(
                new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000)) {
            @Override public com.google.gson.JsonObject pauseForUserTakeover() throws java.io.IOException {
                int n = pauseCalls.incrementAndGet();
                if (n == 1) {
                    firstEntered.countDown();
                    try { releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    throw new java.io.IOException("第一次接管迟到失败");
                }
                secondPaused.countDown();
                return new com.google.gson.JsonObject();
            }
        };
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, () -> session, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        bridge.requestTakeoverAsync("第一次接管");
        assertTrue(firstEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        bridge.requestTakeoverAsync("第二次接管");
        assertTrue(secondPaused.await(5, java.util.concurrent.TimeUnit.SECONDS));
        Thread.sleep(100);
        releaseFirst.countDown();
        Thread.sleep(300);
        assertTrue("第一次迟到失败回滚不清掉第二次接管的闩锁", bridge.isTakeoverLatched());
        bridge.releaseTakeoverLatchIfResumed(false);
        assertTrue(bridge.isTakeoverLatched());
        bridge.releaseTakeoverLatchIfResumed(true);
        assertFalse("继续成功后闩锁才释放", bridge.isTakeoverLatched());
        bridge.close();
    }
}
