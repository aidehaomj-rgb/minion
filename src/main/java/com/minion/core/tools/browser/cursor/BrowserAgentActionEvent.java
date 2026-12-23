package com.minion.core.tools.browser.cursor;

/**
 * 浏览器动作事件流的一条事件（工作区可视化光标用，2026-12-23）：只描述<b>真实发生</b>的动作——目标确定（{@link #AIM}）、
 * 按下（{@link #PRESS}）、释放（{@link #RELEASE}）、滚动（{@link #SCROLL}）、状态 / 结果（{@link #STATUS}）、清屏（{@link #CLEAR}）。
 * 由 {@link BrowserAgentActionHub} 在 {@code BrowserSession} 的真实动作链路上发出；不可变，纯 Java，不依赖 JavaFX。
 *
 * <p>坐标是页面主视口的 CSS 像素。{@link #positionKind} 说明这个点是怎么来的，订阅方据此决定画「精确的点」还是「目标区域」：
 * {@link #PLAN_POINT} 是真实发给页面的那一个点；{@link #RECT_CENTER_ESTIMATE} 只是目标框中心的估算，不代表点在那里；
 * {@link #NONE} 没有坐标（这时 {@link #hasPosition} 为 false，{@link #cssX} / {@link #cssY} 恒为 0）。</p>
 *
 * <p>结果状态看 {@link #verified} / {@link #failed}，二者都是 false 就是「已发出但没有验证」（{@link #outcome()}）。
 * 未验证绝不当成功；没有明确证据也绝不报失败。只有 {@link #STATUS}（{@link #phase} 为 {@link #PHASE_DONE}）带结果。</p>
 */
public final class BrowserAgentActionEvent {
    public static final String AIM = "AIM";
    public static final String PRESS = "PRESS";
    public static final String RELEASE = "RELEASE";
    public static final String SCROLL = "SCROLL";
    public static final String STATUS = "STATUS";
    public static final String CLEAR = "CLEAR";

    public static final String PLAN_POINT = "PLAN_POINT";
    public static final String RECT_CENTER_ESTIMATE = "RECT_CENTER_ESTIMATE";
    public static final String NONE = "NONE";

    public static final String PHASE_BROWSING = "browsing";
    public static final String PHASE_CLICKING = "clicking";
    public static final String PHASE_SCROLLING = "scrolling";
    public static final String PHASE_TYPING = "typing";
    public static final String PHASE_THINKING = "thinking";
    public static final String PHASE_LOADING = "loading";
    public static final String PHASE_DONE = "done";

    public static final String OUTCOME_VERIFIED = "verified";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_PENDING = "pendingVerification";

    /** 代次：会话切换、页面主导航、清屏时换成更大的值；同一个 hub 里严格递增，跨 hub（跨会话）也不会倒退 */
    public final long sessionEpoch;
    /** hub 内单调递增的序号。中间的事件可能被合并 / 丢弃，所以只保证递增，不保证连续 */
    public final long seq;
    /** 这条事件属于哪一次动作；同一次动作的事件相同。0 = 不属于任何动作（CLEAR） */
    public final long actionId;
    /** 动作落在哪个页签（targetId）；不知道是空串 */
    public final String targetId;
    /** AIM / PRESS / RELEASE / SCROLL / STATUS / CLEAR */
    public final String kind;
    public final double cssX;
    public final double cssY;
    public final boolean hasPosition;
    public final String positionKind;
    /** browsing / clicking / scrolling / typing / thinking / loading / done */
    public final String phase;
    /** 简短的动作描述：点击、滚动、输入……不含页面内容 */
    public final String label;
    public final boolean verified;
    public final boolean failed;
    /** 给状态条用的一句短话；没有就是空串 */
    public final String statusText;
    /** 只有 SCROLL 用：滚轮的 CSS 像素位移，正负号是方向；不知道是 0 */
    public final double deltaX;
    public final double deltaY;
    /** 发射那一刻的 {@code System.nanoTime()}（单调时间，只用来算间隔） */
    public final long emittedNanos;
    /** 关键事件：PRESS / RELEASE / SCROLL / CLEAR 和带结果的 STATUS。队列再满也不丢；能丢的只有 AIM 和中间状态 */
    public final boolean critical;

    public BrowserAgentActionEvent(long sessionEpoch, long seq, long actionId, String targetId, String kind,
                                   double cssX, double cssY, String positionKind, String phase, String label,
                                   boolean verified, boolean failed, String statusText,
                                   double deltaX, double deltaY, long emittedNanos) {
        this.sessionEpoch = sessionEpoch;
        this.seq = seq;
        this.actionId = actionId;
        this.targetId = targetId == null ? "" : targetId;
        this.kind = kind == null ? "" : kind;
        boolean positioned = positionKind != null && !NONE.equals(positionKind)
                && !Double.isNaN(cssX) && !Double.isInfinite(cssX) && !Double.isNaN(cssY) && !Double.isInfinite(cssY);
        this.hasPosition = positioned;
        this.cssX = positioned ? cssX : 0;
        this.cssY = positioned ? cssY : 0;
        this.positionKind = positioned ? positionKind : NONE;
        this.phase = phase == null || phase.isEmpty() ? PHASE_BROWSING : phase;
        this.label = label == null ? "" : label;
        this.verified = verified && !failed;
        this.failed = failed;
        this.statusText = statusText == null ? "" : statusText;
        this.deltaX = Double.isNaN(deltaX) || Double.isInfinite(deltaX) ? 0 : deltaX;
        this.deltaY = Double.isNaN(deltaY) || Double.isInfinite(deltaY) ? 0 : deltaY;
        this.emittedNanos = emittedNanos;
        this.critical = !AIM.equals(this.kind) && !(STATUS.equals(this.kind) && !PHASE_DONE.equals(this.phase));
    }

    /** verified / failed / pendingVerification */
    public String outcome() {
        return verified ? OUTCOME_VERIFIED : failed ? OUTCOME_FAILED : OUTCOME_PENDING;
    }

    /** 带坐标的四类事件 */
    public boolean isPositionEvent() {
        return hasPosition && (AIM.equals(kind) || PRESS.equals(kind) || RELEASE.equals(kind) || SCROLL.equals(kind));
    }

    /** 清屏，或者带结果的状态：收到之后这一次动作就收口了 */
    public boolean isTerminal() {
        return CLEAR.equals(kind) || (STATUS.equals(kind) && PHASE_DONE.equals(this.phase));
    }

    /** 这条事件是不是比 {@code maxEpochSeen} 旧：会话 / 页面已经换过，属于迟到事件 */
    public boolean isStale(long maxEpochSeen) {
        return sessionEpoch < maxEpochSeen;
    }

    @Override public String toString() {
        return kind + "#" + seq + "@" + sessionEpoch + "/" + actionId
                + (hasPosition ? "(" + positionKind + " " + cssX + "," + cssY + ")" : "")
                + " " + phase + (label.isEmpty() ? "" : " " + label)
                + (isTerminal() && !CLEAR.equals(kind) ? " " + outcome() : "");
    }
}
