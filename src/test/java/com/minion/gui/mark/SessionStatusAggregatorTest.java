package com.minion.gui.mark;

import org.junit.Test;

import static org.junit.Assert.*;

public class SessionStatusAggregatorTest {

    @Test public void allSevenKindsAreReachable() {
        assertEquals(SessionStatusDecision.WAIT_CONFIRM,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").approvalPendingCount(1).build(), true).getKind());
        assertEquals(SessionStatusDecision.RUNNING,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").running(true).build(), true).getKind());
        assertEquals(SessionStatusDecision.FAILED,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").terminalFailedTrusted(true).build(), true).getKind());
        assertEquals(SessionStatusDecision.PAUSED,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").pausedUnread(true).pausedReasonKnown(true).build(), true).getKind());
        assertEquals(SessionStatusDecision.COMPLETED_UNREAD,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").completedUnread(true).lastCompletedSuccessfully(true).build(), true).getKind());
        assertEquals(SessionStatusDecision.COMPLETED_READ,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").lastCompletedSuccessfully(true).build(), true).getKind());
        assertEquals(SessionStatusDecision.IDLE,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").build(), true).getKind());
    }

    @Test public void approvalBeatsAskAndRunningWithCountAndNormalizesNegative() {
        SessionStatusDecision d = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .approvalPendingCount(2).askPending(true).running(true).build(), true);
        assertEquals(SessionStatusDecision.WAIT_CONFIRM, d.getKind());
        assertEquals("待确认（2）", d.getAccessibleText());
        assertTrue(d.getTooltipText(), d.getTooltipText().contains("审批"));

        SessionStatusDecision negative = SessionStatusAggregator.evaluate(
                SessionStatusFacts.builder("s").approvalPendingCount(-3).askPending(true).build(), true);
        assertEquals(SessionStatusDecision.WAIT_CONFIRM, negative.getKind());
        assertEquals("待回答", negative.getAccessibleText());
        assertEquals(0, SessionStatusFacts.builder("s").approvalPendingCount(-5).build().getApprovalPendingCount());
    }

    @Test public void approvalClearedRecomputesBackToRunning() {
        assertEquals(SessionStatusDecision.WAIT_CONFIRM, SessionStatusAggregator.evaluate(
                SessionStatusFacts.builder("s").approvalPendingCount(1).running(true).build(), true).getKind());
        SessionStatusDecision after = SessionStatusAggregator.evaluate(
                SessionStatusFacts.builder("s").approvalPendingCount(0).running(true).build(), true);
        assertEquals(SessionStatusDecision.RUNNING, after.getKind());
        assertEquals("运行中", after.getAccessibleText());
        assertEquals("智能体正在执行", after.getTooltipText());
        assertFalse(after.getTooltipText().contains("正在生成"));
    }

    @Test public void askPendingBeatsRunningAndFailure() {
        SessionStatusDecision d = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .running(true).askPending(true).terminalFailedTrusted(true).build(), true);
        assertEquals(SessionStatusDecision.WAIT_CONFIRM, d.getKind());
        assertEquals("待回答", d.getAccessibleText());
        assertNotNull(d.getTooltipText());
    }

    @Test public void toolOnlyErrorCancellationAndLegacyInferenceNeverReportFailure() {
        SessionStatusDecision toolOnly = SessionStatusAggregator.evaluate(
                SessionStatusFacts.builder("s").toolOnlyError(true).build(), true);
        assertEquals(SessionStatusDecision.IDLE, toolOnly.getKind());

        assertNotEquals(SessionStatusDecision.FAILED,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").terminalCancelled(true).build(), true).getKind());
        assertNotEquals(SessionStatusDecision.FAILED,
                SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s").terminalFailedTrusted(true)
                        .terminalCancelled(true).pausedUnread(true).build(), true).getKind());

        SessionStatusDecision legacyPaused = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .pausedUnread(true).pausedReasonKnown(false).toolOnlyError(true).build(), true);
        assertEquals(SessionStatusDecision.IDLE, legacyPaused.getKind());
        assertEquals("状态未确认", legacyPaused.getAccessibleText());
    }

    @Test public void trustedFailureUnreadClearsAfterViewWithoutFakeSuccessCheck() {
        SessionStatusDecision failed = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .terminalFailedTrusted(true).failureSummary("模型请求超时").build(), true);
        assertEquals(SessionStatusDecision.FAILED, failed.getKind());
        assertEquals("失败", failed.getAccessibleText());
        assertTrue(failed.getTooltipText(), failed.getTooltipText().contains("本轮执行失败"));
        assertTrue(failed.getTooltipText(), failed.getTooltipText().contains("模型请求超时"));

        SessionStatusDecision viewed = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .terminalFailedTrusted(true).viewedThisCompletion(true).build(), true);
        assertEquals(SessionStatusDecision.IDLE, viewed.getKind());

        assertEquals(SessionStatusDecision.FAILED, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .terminalFailedTrusted(true).pausedUnread(true).build(), true).getKind());
        SessionStatusDecision bitCleared = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .terminalFailedTrusted(true).pausedUnread(false).build(), true);
        assertEquals(SessionStatusDecision.IDLE, bitCleared.getKind());

        assertEquals("本轮执行失败", SessionStatusAggregator.evaluate(
                SessionStatusFacts.builder("s").terminalFailedTrusted(true).build(), true).getTooltipText());
    }

    @Test public void pausedKnownAndUnknownReasonPaths() {
        SessionStatusDecision known = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .pausedUnread(true).pausedReasonKnown(true).pausedReason("自动续接预算已用尽").build(), true);
        assertEquals(SessionStatusDecision.PAUSED, known.getKind());
        assertEquals("已暂停", known.getAccessibleText());
        assertTrue(known.getTooltipText(), known.getTooltipText().contains("自动续接预算已用尽"));

        assertEquals(SessionStatusDecision.IDLE, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .pausedUnread(true).pausedReasonKnown(true).pausedReason("预算").viewedThisCompletion(true).build(), true).getKind());

        SessionStatusDecision unknown = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .pausedUnread(true).pausedReasonKnown(false).build(), true);
        assertEquals(SessionStatusDecision.IDLE, unknown.getKind());
        assertEquals("状态未确认", unknown.getAccessibleText());
        assertTrue(unknown.getTooltipText().contains("状态未确认"));
    }

    @Test public void completedUnreadThenReadDimOrHide() {
        SessionStatusDecision unreadD = SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .completedUnread(true).lastCompletedSuccessfully(true).build(), true);
        assertEquals(SessionStatusDecision.COMPLETED_UNREAD, unreadD.getKind());
        assertEquals("已完成，未查看", unreadD.getAccessibleText());

        SessionStatusFacts read = SessionStatusFacts.builder("s").completedUnread(false)
                .viewedThisCompletion(true).lastCompletedSuccessfully(true).build();
        SessionStatusDecision dim = SessionStatusAggregator.evaluate(read, true);
        assertEquals(SessionStatusDecision.COMPLETED_READ, dim.getKind());
        assertEquals("已完成", dim.getAccessibleText());
        assertEquals("已完成", dim.getTooltipText());

        SessionStatusDecision hide = SessionStatusAggregator.evaluate(read, false);
        assertEquals(SessionStatusDecision.IDLE, hide.getKind());
        assertEquals("", hide.getAccessibleText());
        assertEquals("已完成", hide.getTooltipText());

        assertEquals(SessionStatusDecision.COMPLETED_READ, SessionStatusAggregator.evaluate(
                SessionStatusFacts.builder("s").completedUnread(false).everCompletedSinceRead(true).build(), true).getKind());
    }

    @Test public void newTurnStartDoesNotRetainCompletedRead() {
        assertEquals(SessionStatusDecision.COMPLETED_READ, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .completedUnread(false).lastCompletedSuccessfully(true).build(), true).getKind());

        assertEquals(SessionStatusDecision.RUNNING, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .running(true).completedUnread(false).lastCompletedSuccessfully(false).build(), true).getKind());

        assertEquals(SessionStatusDecision.IDLE, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .running(false).completedUnread(false).lastCompletedSuccessfully(false).build(), true).getKind());
    }

    @Test public void priorityOrderAcrossOverlappingFlags() {
        assertEquals(SessionStatusDecision.RUNNING, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .running(true).completedUnread(true).lastCompletedSuccessfully(true).build(), true).getKind());

        assertEquals(SessionStatusDecision.FAILED, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .terminalFailedTrusted(true).pausedUnread(true).pausedReasonKnown(true)
                .completedUnread(true).build(), true).getKind());

        assertEquals(SessionStatusDecision.PAUSED, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .pausedUnread(true).pausedReasonKnown(true).completedUnread(true).build(), true).getKind());

        assertEquals(SessionStatusDecision.COMPLETED_UNREAD, SessionStatusAggregator.evaluate(SessionStatusFacts.builder("s")
                .pausedUnread(true).pausedReasonKnown(false).completedUnread(true).build(), true).getKind());
    }

    @Test public void idleDefaultsNullsAndInputsNullHandleAreSafe() {
        SessionStatusDecision idle = SessionStatusAggregator.evaluate(SessionStatusFacts.builder(null).build(), true);
        assertEquals(SessionStatusDecision.IDLE, idle.getKind());
        assertEquals("", idle.getAccessibleText());

        SessionStatusDecision nullFacts = SessionStatusAggregator.evaluate(null, false);
        assertEquals(SessionStatusDecision.IDLE, nullFacts.getKind());

        SessionStatusFacts fromNullHandle = SessionStatusInputs.fromSessionHandle(null);
        assertNull(fromNullHandle.getSessionId());
        assertEquals(SessionStatusDecision.IDLE,
                SessionStatusAggregator.evaluate(fromNullHandle, true).getKind());

        for (SessionStatusFacts f : new SessionStatusFacts[]{
                SessionStatusFacts.builder("s").build(),
                SessionStatusFacts.builder("s").running(true).build(),
                SessionStatusFacts.builder("s").approvalPendingCount(3).build(),
                SessionStatusFacts.builder("s").askPending(true).build(),
                SessionStatusFacts.builder("s").terminalFailedTrusted(true).build(),
                SessionStatusFacts.builder("s").pausedUnread(true).build(),
                SessionStatusFacts.builder("s").completedUnread(true).build(),
                SessionStatusFacts.builder("s").lastCompletedSuccessfully(true).build(),
                null}) {
            SessionStatusDecision d = SessionStatusAggregator.evaluate(f, true);
            assertNotNull(d.getKind());
            assertNotNull(d.getAccessibleText());
            assertNotNull(d.getTooltipText());
            assertNotNull(d.toString());
        }
    }

    @Test public void decisionValueSemantics() {
        SessionStatusDecision a = new SessionStatusDecision("RUNNING", "运行中", "智能体正在执行");
        SessionStatusDecision b = new SessionStatusDecision("RUNNING", "运行中", "智能体正在执行");
        SessionStatusDecision c = new SessionStatusDecision("IDLE", "", "");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertTrue(a.toString().contains("RUNNING"));
        SessionStatusDecision nullSafe = new SessionStatusDecision(null, null, null);
        assertEquals(SessionStatusDecision.IDLE, nullSafe.getKind());
        assertEquals("", nullSafe.getAccessibleText());
        assertEquals("", nullSafe.getTooltipText());
    }
}
