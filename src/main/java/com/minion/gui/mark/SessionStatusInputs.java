package com.minion.gui.mark;

import com.minion.core.agent.TaskState;
import com.minion.core.agent.TerminalDecision;
import com.minion.core.tools.confirm.ConfirmWaitRegistry;
import com.minion.gui.session.SessionHandle;

/**
 * 从现有 {@link SessionHandle} 只读取数的适配器（字段全 public，不修改 SessionHandle，不依赖 JavaFX）。
 * 未读位直接映射 h.completionUnread / h.pauseUnread（SessionQueries 查看后会清两位）；
 * viewedThisCompletion 保持 false，由未读位主导清除。
 */
public final class SessionStatusInputs {
    private SessionStatusInputs() { }

    public static SessionStatusFacts fromSessionHandle(SessionHandle h) {
        int approvals = 0;
        if (h != null && h.id != null) {
            try {
                approvals = ConfirmWaitRegistry.pendingFor(h.id);
            } catch (Throwable unavailable) {
                approvals = 0;
            }
        }
        return fromSessionHandle(h, approvals);
    }

    public static SessionStatusFacts fromSessionHandle(SessionHandle h, int approvalPendingCount) {
        if (h == null) {
            return SessionStatusFacts.builder(null).approvalPendingCount(approvalPendingCount).build();
        }
        TaskState ts = h.session != null ? h.session.taskState : null;
        TerminalDecision recorded = ts != null ? ts.terminalDecision : null;
        boolean ended = !h.running && ts != null && !"running".equals(ts.status);

        boolean failedTrusted = ended && recorded != null
                && TerminalDecision.FAILED.equals(recorded.terminalState) && !recorded.interrupted;
        boolean cancelled = ended && ("interrupted".equals(ts.pauseCode)
                || (recorded != null && (TerminalDecision.CANCELLED.equals(recorded.terminalState) || recorded.interrupted)));
        boolean completedOk = ended && "completed".equals(ts.status);

        String pauseCode = ts != null ? ts.pauseCode : null;
        String rawReason = ts != null ? ts.pauseReason : null;
        boolean pausedReasonKnown = false;
        String pausedReason = trimToNull(rawReason);
        if (ended && !cancelled) {
            if (recorded != null) {
                pausedReasonKnown = recorded.paused();
                if (pausedReason == null) pausedReason = TerminalDecision.label(recorded.terminalState);
            } else if ("round_limit".equals(pauseCode) || "task_budget".equals(pauseCode)) {
                pausedReasonKnown = true;
                if (pausedReason == null) pausedReason = "额度或轮数预算已用尽";
            }
        }

        return SessionStatusFacts.builder(h.id)
                .running(h.running)
                .approvalPendingCount(approvalPendingCount)
                .askPending(h.askPending)
                .completedUnread(h.completionUnread)
                .pausedUnread(h.pauseUnread)
                .pausedReasonKnown(pausedReasonKnown)
                .pausedReason(pausedReason)
                .terminalFailedTrusted(failedTrusted)
                .terminalCancelled(cancelled)
                .toolOnlyError(false)
                .viewedThisCompletion(false)
                .lastCompletedSuccessfully(completedOk)
                .failureSummary(failedTrusted ? oneLineSummary(rawReason != null ? rawReason : recorded.reason) : null)
                .build();
    }

    private static String oneLineSummary(String raw) {
        String text = trimToNull(raw);
        if (text == null) return null;
        int nl = text.indexOf('\n');
        if (nl >= 0) text = text.substring(0, nl).trim();
        return text.length() <= 120 ? text : text.substring(0, 120) + "…";
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
