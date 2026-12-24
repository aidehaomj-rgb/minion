package com.minion.core.tools.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class BrowserDiagnosticsTest {
    @Test public void recordsCountersAndLatency() {
        BrowserDiagnostics diagnostics = new BrowserDiagnostics();
        diagnostics.recordFrameReceived(100);
        diagnostics.recordAck();
        diagnostics.recordDelivered(105);
        diagnostics.recordUiDisplayed(112);
        diagnostics.recordDroppedByLimit();

        BrowserDiagnostics.Snapshot snapshot = diagnostics.snapshot();
        assertEquals(1, snapshot.frameCount);
        assertEquals(1, snapshot.ackCount);
        assertEquals(1, snapshot.deliveredCount);
        assertEquals(1, snapshot.uiDisplayCount);
        assertEquals(1, snapshot.droppedByLimit);
        assertEquals(12, snapshot.lastFrameToDisplayMs);
        assertEquals(7, snapshot.lastDeliverToDisplayMs);
    }

    @Test public void boundedHistoryHandlesManyEvents() {
        BrowserDiagnostics diagnostics = new BrowserDiagnostics();
        for (int i = 0; i < 500; i++) {
            diagnostics.recordFrameReceived(i);
            diagnostics.recordAck();
            diagnostics.recordDelivered(i + 1);
            diagnostics.recordUiDisplayed(i + 2);
        }
        BrowserDiagnostics.Snapshot snapshot = diagnostics.snapshot();
        assertEquals(500, snapshot.frameCount);
        assertEquals(500, snapshot.ackCount);
        assertEquals(500, snapshot.deliveredCount);
        assertEquals(500, snapshot.uiDisplayCount);
    }
}
