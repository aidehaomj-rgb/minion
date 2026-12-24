package com.minion.gui.cursor;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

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
        return new BrowserAgentActionEvent(1, seq, action, target, kind, x, y, pos, phase, "",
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

    @Test public void targetIdIsStrictlyFilteredWhenSessionHasCurrentTab() {
        Sink sink = new Sink(); BrowserSession session = targetSession("tabA");
        BrowserCursorBridge bridge = new BrowserCursorBridge(sink, () -> session, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), Runnable::run, false);
        bridge.refreshNow();
        bridge.enqueue(event(1, 1, "tabB", BrowserAgentActionEvent.AIM, 1, 1, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        bridge.enqueue(event(2, 2, "tabB", BrowserAgentActionEvent.STATUS, 0, 0, "typing", BrowserAgentActionEvent.NONE));
        assertEquals(0, sink.aim);
        bridge.enqueue(event(3, 3, "tabA", BrowserAgentActionEvent.AIM, 1, 1, "browsing", BrowserAgentActionEvent.PLAN_POINT));
        assertEquals(1, sink.aim);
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
