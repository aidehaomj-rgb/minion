package com.minion.core.tools.computeruse;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.tools.ToolResult;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 桌面闭环纯逻辑单测：桥失败三态、Toggle/Select 回读解析、值回读与 E0 事件映射、CancelGate 与计数器。 */
public class DesktopClosedLoopSupportTest {

    @Test public void bridgeFailureDistinguishesTimeoutFromPrecheckFail() {
        assertEquals(ActionStatus.UNKNOWN, DesktopClosedLoopSupport.bridgeFailureStatus(false, "timeout after 30000ms"));
        assertEquals(ActionStatus.NOT_SENT, DesktopClosedLoopSupport.bridgeFailureStatus(true, "no ValuePattern: use click_control"));
        assertEquals(ActionStatus.NOT_SENT, DesktopClosedLoopSupport.bridgeFailureStatus(true, "the control is read-only"));
        assertEquals(ActionStatus.NOT_SENT, DesktopClosedLoopSupport.bridgeFailureStatus(true, "out of range: 0.0..10.0"));
        assertEquals(ActionStatus.UNKNOWN, DesktopClosedLoopSupport.bridgeFailureStatus(true, "Invoke threw mid-way"));
    }

    @Test public void toggleAndSelectReadbackParsersAreStrict() {
        assertEquals("On", DesktopClosedLoopSupport.toggleReadbackState("toggle:On"));
        assertEquals("Indeterminate", DesktopClosedLoopSupport.toggleReadbackState("toggle:Indeterminate"));
        assertNull(DesktopClosedLoopSupport.toggleReadbackState("toggle:done"));
        assertNull(DesktopClosedLoopSupport.toggleReadbackState(null));

        assertEquals(Boolean.TRUE, DesktopClosedLoopSupport.selectedReadback("select:True"));
        assertEquals(Boolean.FALSE, DesktopClosedLoopSupport.selectedReadback("select:false"));
        assertNull(DesktopClosedLoopSupport.selectedReadback("select:maybe"));
        assertNull(DesktopClosedLoopSupport.selectedReadback("ok"));
    }

    @Test public void valueWriteOutcomeThreeStatesAndAttachNeverTouchPrefix() {
        DesktopClosedLoopSupport.Outcome ok = DesktopClosedLoopSupport.valueWriteOutcome("WM_SETTEXT", "abc", "abc", true);
        assertEquals(ActionStatus.VERIFIED, ok.status);
        DesktopClosedLoopSupport.Outcome bad = DesktopClosedLoopSupport.valueWriteOutcome("WM_SETTEXT", "abc", "ab", true);
        assertEquals(ActionStatus.UNKNOWN, bad.status);
        DesktopClosedLoopSupport.Outcome unread = DesktopClosedLoopSupport.valueWriteOutcome("ValuePattern", "abc", null, false);
        assertEquals(ActionStatus.OBSERVED, unread.status);

        List<ActionEvent> events = new ArrayList<ActionEvent>();
        ToolResult base = ToolResult.error("原错误前缀：写入失败");
        ToolResult attached = bad.attach(base, "act-9", 7L, "Window", "ui_set_value @c2", "0x1234", true, "true", events::add);
        assertFalse(attached.ok);
        assertFalse("UNKNOWN 不标 noSideEffect=true", attached.noSideEffect);
        assertTrue(attached.output.startsWith("原错误前缀：写入失败"));
        assertTrue(attached.output.contains("[桌面闭环] readback=uncertain"));
        assertEquals(1, events.size());
        assertEquals("act-9", events.get(0).getActionId());
        assertEquals(7L, events.get(0).getTaskRevision());
        assertEquals(ActionStatus.UNKNOWN, events.get(0).getStatus());
        assertEquals("uncertain", events.get(0).getAttributes().get("readback"));
        assertEquals("true", events.get(0).getAttributes().get("isPasswordField"));

        ToolResult notSent = DesktopClosedLoopSupport.Outcome.notSent("拒绝", "UIPI_TARGET_ELEVATED")
                .attach(ToolResult.error("原预检拒绝"), "act-10", 0, "Window", "x", "0x1234", true, null, events::add);
        assertFalse(notSent.ok);
        assertTrue(notSent.noSideEffect);
        assertEquals(ActionStatus.NOT_SENT, events.get(1).getStatus());
        assertEquals("UIPI_TARGET_ELEVATED", events.get(1).getAttributes().get("integrity"));
    }

    @Test public void cancelGateIsAtomicIdempotentAndMetricsResettable() {
        DesktopClosedLoopSupport.CancelGate gate = new DesktopClosedLoopSupport.CancelGate();
        assertFalse(gate.isCancelled());
        gate.cancel();
        long ts = gate.cancelTimestampNanos();
        assertTrue(gate.isCancelled());
        assertTrue(ts > 0);
        gate.cancel();
        assertEquals(ts, gate.cancelTimestampNanos());
        gate.reset();
        assertFalse(gate.isCancelled());
        assertEquals(0, gate.cancelTimestampNanos());

        DesktopClosedLoopSupport.Metrics m = new DesktopClosedLoopSupport.Metrics();
        m.recordBackgroundActivation();
        m.recordBackgroundForegroundChange();
        m.recordCoordinateFallback();
        assertEquals(1, m.backgroundActivationCount());
        assertEquals(1, m.backgroundForegroundChangeCount());
        assertEquals(1, m.coordinateFallbackCount());
        assertEquals(1, m.toJson().get("coordinateFallbackCount").getAsLong());
    }
}
