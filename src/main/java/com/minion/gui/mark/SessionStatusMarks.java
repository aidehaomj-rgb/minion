package com.minion.gui.mark;

import com.minion.gui.config.UiConfig;
import com.minion.gui.session.SessionHandle;

/** 三处会话入口（项目树子行、旧会话列表、会话页签）共用的状态决策与标记节点适配。 */
public final class SessionStatusMarks {

    private SessionStatusMarks() { }

    public static SessionStatusDecision decide(SessionHandle h) {
        return SessionStatusAggregator.evaluate(SessionStatusInputs.fromSessionHandle(h), UiConfig.completedReadAsDim());
    }

    public static StatusMarkView createView(SessionHandle h) {
        return applyDecision(null, decide(h));
    }

    public static StatusMarkView applyDecision(StatusMarkView target, SessionStatusDecision decision) {
        StatusMarkView view = target != null ? target : new StatusMarkView();
        SessionStatusDecision d = decision != null ? decision : new SessionStatusDecision(SessionStatusDecision.IDLE, "", "");
        view.setMark(d.getKind(), d.getAccessibleText(), d.getTooltipText());
        return view;
    }

    public static String appendTooltip(String base, SessionStatusDecision d) {
        String extra = d == null ? "" : d.getTooltipText();
        if (extra == null || extra.trim().isEmpty()) return base;
        return (base == null || base.isEmpty() ? "" : base + "\n") + extra;
    }

    public static String accessibleText(String title, SessionStatusDecision d) {
        String base = title == null ? "" : title;
        String extra = d == null ? "" : d.getAccessibleText();
        if (extra == null || extra.trim().isEmpty()) return base;
        return base.isEmpty() ? extra : base + "，" + extra;
    }
}
