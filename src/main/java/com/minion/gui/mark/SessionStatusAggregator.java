package com.minion.gui.mark;

/**
 * 会话状态纯逻辑合并器：业务事实快照 → 7 态显示决策。无副作用、不依赖 JavaFX。
 *
 * <p>优先级：1 待确认/待回答 → 2 运行中 → 3 本轮可信失败（未读）→ 4 已暂停（未读，原因明确才报 PAUSED）
 * → 5 完成未读 → 6 完成已读（dim/hide）→ 7 空闲（IDLE）。</p>
 */
public final class SessionStatusAggregator {
    private SessionStatusAggregator() { }

    public static SessionStatusDecision evaluate(SessionStatusFacts facts, boolean completedReadAsDim) {
        if (facts == null) return idle("", "");
        boolean unreadClearedByView = facts.isViewedThisCompletion();

        // 1. 待确认 / 待回答：审批优先于提问，提问与运行并存仍先报等待
        int approvals = facts.getApprovalPendingCount();
        if (approvals > 0) {
            String tip = facts.isAskPending()
                    ? "待确认，请先处理审批（" + approvals + " 项待审批）；另有提问待回答"
                    : "待确认，请先处理审批（" + approvals + " 项待审批）";
            return new SessionStatusDecision(SessionStatusDecision.WAIT_CONFIRM,
                    "待确认（" + approvals + "）", tip);
        }
        if (facts.isAskPending()) {
            return new SessionStatusDecision(SessionStatusDecision.WAIT_CONFIRM,
                    "待回答", "待确认，请先处理提问：智能体正在等待你的回答");
        }

        // 2. 运行中
        if (facts.isRunning()) {
            return new SessionStatusDecision(SessionStatusDecision.RUNNING, "运行中", "智能体正在执行");
        }

        // 3. 本轮可信失败（取消、单次工具错误不算整轮失败；已读或未读位已清不常驻）
        boolean failureUnread = !unreadClearedByView && (!facts.hasUnreadBitsSpecified()
                || facts.isCompletedUnread() || facts.isPausedUnread());
        if (facts.isTerminalFailedTrusted() && !facts.isTerminalCancelled() && failureUnread) {
            String summary = firstNonBlank(facts.getFailureSummary(), facts.getPausedReason());
            String tip = summary != null ? "本轮执行失败：" + summary : "本轮执行失败";
            return new SessionStatusDecision(SessionStatusDecision.FAILED, "失败", tip);
        }

        // 4. 已暂停未读：原因明确才报 PAUSED；原因不明不伪装成功也不误报失败
        if (facts.isPausedUnread() && !unreadClearedByView) {
            if (facts.isPausedReasonKnown()) {
                String reason = trimToNull(facts.getPausedReason());
                String tip = reason != null ? "已暂停：" + reason : "已暂停";
                return new SessionStatusDecision(SessionStatusDecision.PAUSED, "已暂停", tip);
            }
            if (!facts.isCompletedUnread()) {
                String reason = trimToNull(facts.getPausedReason());
                String tip = reason != null ? "状态未确认：" + reason : "状态未确认";
                return new SessionStatusDecision(SessionStatusDecision.IDLE, "状态未确认", tip);
            }
        }

        // 5. 已完成未读
        if (facts.isCompletedUnread() && !unreadClearedByView) {
            return new SessionStatusDecision(SessionStatusDecision.COMPLETED_UNREAD,
                    "已完成，未查看", "已完成，未查看");
        }

        // 6. 已完成已读（dim 给低饱和细勾，hide 隐藏图形但保留已完成 Tooltip）
        if (facts.isLastCompletedSuccessfully()) {
            if (completedReadAsDim) {
                return new SessionStatusDecision(SessionStatusDecision.COMPLETED_READ, "已完成", "已完成");
            }
            return idle("", "已完成");
        }

        // 7. 纯空闲 / 无本轮结论
        return idle("", "");
    }

    private static SessionStatusDecision idle(String accessible, String tooltip) {
        return new SessionStatusDecision(SessionStatusDecision.IDLE, accessible, tooltip);
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static String firstNonBlank(String a, String b) {
        String first = trimToNull(a);
        return first != null ? first : trimToNull(b);
    }
}
