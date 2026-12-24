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
}
