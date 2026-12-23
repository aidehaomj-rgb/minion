package com.minion.gui.mark;

/**
 * 会话状态合并的不可变输入快照（纯 Java，不依赖 JavaFX）。
 *
 * <p>未读与已读生命周期：
 * <ul>
 *   <li>{@code completedUnread} / {@code pausedUnread} 是系统当前未读位（对应
 *       {@code SessionHandle.completionUnread / pauseUnread}，查看会话后由 SessionQueries 清掉）。</li>
 *   <li>{@code viewedThisCompletion} 是显式「本轮结果已被用户查看清除」标记，只压制未读类提示
 *       （FAILED、PAUSED、COMPLETED_UNREAD），不压制 5b 已读完成细勾（COMPLETED_READ）。</li>
 *   <li>{@code lastCompletedSuccessfully}（别名 {@code everCompletedSinceRead}）表示最近一次结束为成功完成、
 *       且此后尚未开始新一轮：完成未读→已读后仍为 true，下一轮 running 开始或结果非成功时归 false。</li>
 *   <li>{@code failureUnread} 推导：显式调用过 {@code completedUnread}/{@code pausedUnread}（或走全参构造器）时由这两个未读位决定；
 *       builder 从未设置未读位时默认未读（由 {@code viewedThisCompletion} 清除）。</li>
 * </ul>
 */
public final class SessionStatusFacts {
    private final String sessionId;
    private final boolean running;
    private final int approvalPendingCount;
    private final boolean askPending;
    private final boolean completedUnread;
    private final boolean pausedUnread;
    private final boolean pausedReasonKnown;
    private final String pausedReason;
    private final boolean terminalFailedTrusted;
    private final boolean terminalCancelled;
    private final boolean toolOnlyError;
    private final boolean viewedThisCompletion;
    private final boolean lastCompletedSuccessfully;
    private final String failureSummary;
    private final boolean unreadBitsSpecified;

    public SessionStatusFacts(String sessionId, boolean running, int approvalPendingCount, boolean askPending,
                              boolean completedUnread, boolean pausedUnread, boolean pausedReasonKnown,
                              String pausedReason, boolean terminalFailedTrusted, boolean terminalCancelled,
                              boolean toolOnlyError, boolean viewedThisCompletion,
                              boolean lastCompletedSuccessfully) {
        this(sessionId, running, approvalPendingCount, askPending, completedUnread, pausedUnread,
                pausedReasonKnown, pausedReason, terminalFailedTrusted, terminalCancelled, toolOnlyError,
                viewedThisCompletion, lastCompletedSuccessfully, null, true);
    }

    private SessionStatusFacts(Builder b) {
        this(b.sessionId, b.running, b.approvalPendingCount, b.askPending, b.completedUnread, b.pausedUnread,
                b.pausedReasonKnown, b.pausedReason, b.terminalFailedTrusted, b.terminalCancelled, b.toolOnlyError,
                b.viewedThisCompletion, b.lastCompletedSuccessfully, b.failureSummary, b.unreadBitsSpecified);
    }

    private SessionStatusFacts(String sessionId, boolean running, int approvalPendingCount, boolean askPending,
                               boolean completedUnread, boolean pausedUnread, boolean pausedReasonKnown,
                               String pausedReason, boolean terminalFailedTrusted, boolean terminalCancelled,
                               boolean toolOnlyError, boolean viewedThisCompletion,
                               boolean lastCompletedSuccessfully, String failureSummary,
                               boolean unreadBitsSpecified) {
        this.sessionId = sessionId;
        this.running = running;
        this.approvalPendingCount = Math.max(0, approvalPendingCount);
        this.askPending = askPending;
        this.completedUnread = completedUnread;
        this.pausedUnread = pausedUnread;
        this.pausedReasonKnown = pausedReasonKnown;
        this.pausedReason = pausedReason;
        this.terminalFailedTrusted = terminalFailedTrusted;
        this.terminalCancelled = terminalCancelled;
        this.toolOnlyError = toolOnlyError;
        this.viewedThisCompletion = viewedThisCompletion;
        this.lastCompletedSuccessfully = lastCompletedSuccessfully;
        this.failureSummary = failureSummary;
        this.unreadBitsSpecified = unreadBitsSpecified;
    }

    public static Builder builder(String sessionId) {
        return new Builder(sessionId);
    }

    public String getSessionId() { return sessionId; }
    public boolean isRunning() { return running; }
    public int getApprovalPendingCount() { return approvalPendingCount; }
    public boolean isAskPending() { return askPending; }
    public boolean isCompletedUnread() { return completedUnread; }
    public boolean isPausedUnread() { return pausedUnread; }
    public boolean isPausedReasonKnown() { return pausedReasonKnown; }
    public String getPausedReason() { return pausedReason; }
    public boolean isTerminalFailedTrusted() { return terminalFailedTrusted; }
    public boolean isTerminalCancelled() { return terminalCancelled; }
    public boolean isToolOnlyError() { return toolOnlyError; }
    public boolean isViewedThisCompletion() { return viewedThisCompletion; }
    public boolean isLastCompletedSuccessfully() { return lastCompletedSuccessfully; }

    /** {@link #isLastCompletedSuccessfully()} 的生命周期别名：最近一次成功完成后尚未开始新一轮。 */
    public boolean isEverCompletedSinceRead() { return lastCompletedSuccessfully; }
    public String getFailureSummary() { return failureSummary; }
    boolean hasUnreadBitsSpecified() { return unreadBitsSpecified; }

    public static final class Builder {
        private final String sessionId;
        private boolean running;
        private int approvalPendingCount;
        private boolean askPending;
        private boolean completedUnread;
        private boolean pausedUnread;
        private boolean pausedReasonKnown;
        private String pausedReason;
        private boolean terminalFailedTrusted;
        private boolean terminalCancelled;
        private boolean toolOnlyError;
        private boolean viewedThisCompletion;
        private boolean lastCompletedSuccessfully;
        private String failureSummary;
        private boolean unreadBitsSpecified;

        private Builder(String sessionId) {
            this.sessionId = sessionId;
        }

        public Builder running(boolean v) { this.running = v; return this; }
        public Builder approvalPendingCount(int v) { this.approvalPendingCount = Math.max(0, v); return this; }
        public Builder askPending(boolean v) { this.askPending = v; return this; }
        public Builder completedUnread(boolean v) { this.completedUnread = v; this.unreadBitsSpecified = true; return this; }
        public Builder pausedUnread(boolean v) { this.pausedUnread = v; this.unreadBitsSpecified = true; return this; }
        public Builder pausedReasonKnown(boolean v) { this.pausedReasonKnown = v; return this; }
        public Builder pausedReason(String v) { this.pausedReason = v; return this; }
        public Builder terminalFailedTrusted(boolean v) { this.terminalFailedTrusted = v; return this; }
        public Builder terminalCancelled(boolean v) { this.terminalCancelled = v; return this; }
        public Builder toolOnlyError(boolean v) { this.toolOnlyError = v; return this; }
        public Builder viewedThisCompletion(boolean v) { this.viewedThisCompletion = v; return this; }
        public Builder lastCompletedSuccessfully(boolean v) { this.lastCompletedSuccessfully = v; return this; }
        public Builder everCompletedSinceRead(boolean v) { this.lastCompletedSuccessfully = v; return this; }
        public Builder failureSummary(String v) { this.failureSummary = v; return this; }

        public SessionStatusFacts build() { return new SessionStatusFacts(this); }
    }
}
