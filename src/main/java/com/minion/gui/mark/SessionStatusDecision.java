package com.minion.gui.mark;

import java.util.Objects;

/** 会话标记的不可变显示决策：kind、可访问文案、悬停 Tooltip 文案（文案字段保证非 null）。 */
public final class SessionStatusDecision {
    public static final String WAIT_CONFIRM = "WAIT_CONFIRM";
    public static final String RUNNING = "RUNNING";
    public static final String FAILED = "FAILED";
    public static final String PAUSED = "PAUSED";
    public static final String COMPLETED_UNREAD = "COMPLETED_UNREAD";
    public static final String COMPLETED_READ = "COMPLETED_READ";
    public static final String IDLE = "IDLE";

    private final String kind;
    private final String accessibleText;
    private final String tooltipText;

    public SessionStatusDecision(String kind, String accessibleText, String tooltipText) {
        this.kind = kind == null ? IDLE : kind;
        this.accessibleText = accessibleText == null ? "" : accessibleText;
        this.tooltipText = tooltipText == null ? "" : tooltipText;
    }

    public String getKind() { return kind; }
    public String getAccessibleText() { return accessibleText; }
    public String getTooltipText() { return tooltipText; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SessionStatusDecision)) return false;
        SessionStatusDecision other = (SessionStatusDecision) o;
        return kind.equals(other.kind)
                && accessibleText.equals(other.accessibleText)
                && tooltipText.equals(other.tooltipText);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, accessibleText, tooltipText);
    }

    @Override
    public String toString() {
        return "SessionStatusDecision{kind=" + kind
                + ", accessibleText='" + accessibleText + '\''
                + ", tooltipText='" + tooltipText + '\'' + '}';
    }
}
