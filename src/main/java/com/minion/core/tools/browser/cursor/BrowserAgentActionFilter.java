package com.minion.core.tools.browser.cursor;

/**
 * 订阅方的代次过滤：只放行不比已见最大 {@link BrowserAgentActionEvent#sessionEpoch} 旧的事件。
 * 会话切换、页面主导航、人工接管之后，旧页面上迟到的 AIM / PRESS / RELEASE 都比新代次小，按这个规则丢掉。
 *
 * <p>不是线程安全的：谁应用事件谁持有，并且在<b>应用的那一刻</b>调 {@link #accept}（事件先投递到界面线程再应用的话，
 * 投递前过了也不算，中间可能已经收到 CLEAR）。</p>
 */
public final class BrowserAgentActionFilter {
    private long maxEpoch;
    private boolean seen;

    /** 事件不比已见的旧就记下它的代次并返回 true；迟到的返回 false */
    public boolean accept(BrowserAgentActionEvent event) {
        if (event == null) return false;
        if (seen && event.sessionEpoch < maxEpoch) return false;
        maxEpoch = seen ? Math.max(maxEpoch, event.sessionEpoch) : event.sessionEpoch;
        seen = true;
        return true;
    }

    /** 这条事件的代次是不是比已见的大（订阅方据此先清屏再画） */
    public boolean isNewerEpoch(BrowserAgentActionEvent event) {
        return event != null && (!seen || event.sessionEpoch > maxEpoch);
    }

    /** 已见的最大代次；一条都没见过是 0 */
    public long epoch() {
        return seen ? maxEpoch : 0;
    }

    /** 下一条事件不论是哪个代次都放行（换了订阅的会话时调） */
    public void reset() {
        seen = false;
        maxEpoch = 0;
    }
}
