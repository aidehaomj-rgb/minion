package com.minion.core.tools.browser;
import org.junit.Test;
import static org.junit.Assert.*;
public class BrowserDiagnosticsTest {
 @Test public void recordsCountersAndLatency(){ BrowserDiagnostics d=new BrowserDiagnostics(); d.recordFrameReceived(100); d.recordAck(); d.recordDelivered(105); d.recordUiDisplayed(112); d.recordDroppedByLimit(); BrowserDiagnostics.Snapshot s=d.snapshot(); assertEquals(1,s.frameCount); assertEquals(1,s.ackCount); assertEquals(1,s.deliveredCount); assertEquals(1,s.uiDisplayCount); assertEquals(1,s.droppedByLimit); assertEquals(12,s.lastFrameToDisplayMs); assertEquals(7,s.lastDeliverToDisplayMs); }
 @Test public void boundedHistoryHandlesMany(){ BrowserDiagnostics d=new BrowserDiagnostics(); for(int i=0;i<500;i++) d.recordFrameReceived(i); assertEquals(500,d.snapshot().frameCount); }
}
