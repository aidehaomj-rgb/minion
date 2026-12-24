package com.minion.gui.cursor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Pure-Java motion, timeline and effect state for the agent visual cursor.
 * No JavaFX types are referenced here so deterministic tests can run without a Toolkit.
 * All timestamps are milliseconds supplied by the injected clock; positions are in CSS coordinates.
 */
public class AgentCursorMotionModel {
    public static final long PRESS_SCALE_DURATION_MS = 65L;
    public static final double PRESSED_SCALE = 0.88;
    public static final long SCALE_RESTORE_DURATION_MS = 120L;
    /** 空闲隐退默认阈值 30 秒：LLM 两次浏览器工具调用之间思考/截图常间隔 5~20 秒，1.5s 隐退会让光标 90% 时间看不见 */
    public static final long IDLE_FADE_DELAY_MS = 30_000L;
    public static final long IDLE_FADE_DURATION_MS = 300L;
    public static final long RING_DURATION_MS = 240L;
    public static final double RING_START_RADIUS = 6.0;
    public static final double RING_END_RADIUS = 24.0;
    public static final long HINT_DURATION_MS = 400L;
    public static final long TRAIL_MAX_AGE_MS = 150L;
    public static final int TRAIL_MAX_POINTS = 6;

    public enum Accent {
        BLUE_PURPLE("#4F6BFF", "#8A7CFF"),
        ORANGE("#F59E0B", "#FBBF24"),
        GREEN("#22C55E", "#6EE7B7"),
        RED("#EF4444", "#FCA5A5");

        private final String hex;
        private final String lightHex;

        Accent(String hex, String lightHex) {
            this.hex = hex;
            this.lightHex = lightHex;
        }

        public String hex() { return hex; }
        public String lightHex() { return lightHex; }
    }

    public enum RingKind { PRESS, SUCCESS, FAILURE, PENDING }

    public static final class Ring {
        private final double xCss;
        private final double yCss;
        private final long startMs;
        private final long durationMs;
        private final RingKind kind;
        private final Accent accent;

        Ring(double xCss, double yCss, long startMs, long durationMs, RingKind kind, Accent accent) {
            this.xCss = xCss;
            this.yCss = yCss;
            this.startMs = startMs;
            this.durationMs = durationMs;
            this.kind = kind;
            this.accent = accent;
        }

        public double getXCss() { return xCss; }
        public double getYCss() { return yCss; }
        public long getStartMs() { return startMs; }
        public long getDurationMs() { return durationMs; }
        public RingKind getKind() { return kind; }
        public Accent getAccent() { return accent; }
        public String getColorHex() { return accent.hex(); }

        public double radiusAt(long nowMs) {
            double p = clamp((nowMs - startMs) / (double) durationMs, 0.0, 1.0);
            double easeOut = 1.0 - (1.0 - p) * (1.0 - p);
            return RING_START_RADIUS + (RING_END_RADIUS - RING_START_RADIUS) * easeOut;
        }

        public double alphaAt(long nowMs) {
            return clamp(1.0 - (nowMs - startMs) / (double) durationMs, 0.0, 1.0);
        }

        public boolean expiredAt(long nowMs) { return nowMs - startMs >= durationMs; }
    }

    public static final class Hint {
        private final double xCss;
        private final double yCss;
        private final int deltaY;
        private final long startMs;

        Hint(double xCss, double yCss, int deltaY, long startMs) {
            this.xCss = xCss;
            this.yCss = yCss;
            this.deltaY = deltaY;
            this.startMs = startMs;
        }

        public double getXCss() { return xCss; }
        public double getYCss() { return yCss; }
        public int getDeltaY() { return deltaY; }
        public long getStartMs() { return startMs; }
        public int direction() { return deltaY < 0 ? -1 : 1; }
        public double alphaAt(long nowMs) { return clamp(1.0 - (nowMs - startMs) / (double) HINT_DURATION_MS, 0.0, 1.0); }
        public boolean expiredAt(long nowMs) { return nowMs - startMs >= HINT_DURATION_MS; }
    }

    public static final class TrailPoint {
        private final double xCss;
        private final double yCss;
        private final long timeMs;

        TrailPoint(double xCss, double yCss, long timeMs) {
            this.xCss = xCss;
            this.yCss = yCss;
            this.timeMs = timeMs;
        }

        public double getXCss() { return xCss; }
        public double getYCss() { return yCss; }
        public long getTimeMs() { return timeMs; }
    }

    private final LongSupplier clockMillis;
    private final long idleFadeDelayMs;
    private volatile java.util.function.BooleanSupplier sessionActiveSupplier;
    private volatile boolean reducedMotion;

    private boolean enabled = true;
    private boolean epochBound;
    private long currentEpoch;
    private boolean hasLastAimSeq;
    private long lastAimSeq;
    private long maxActionSeqSeen = Long.MIN_VALUE;
    private final Set<Long> consumedPressSeqs = new HashSet<Long>();
    private final Set<Long> consumedReleaseSeqs = new HashSet<Long>();

    private double offsetX = 0;
    private double offsetY = 0;
    private double viewWidth = 100;
    private double viewHeight = 100;
    private double cssWidth = 100;
    private double cssHeight = 100;

    private boolean hasRealPosition;
    private boolean pointerShown;
    private double moveStartX;
    private double moveStartY;
    private double moveControlX;
    private double moveControlY;
    private double moveTargetX;
    private double moveTargetY;
    private long moveStartMs;
    private long moveDurationMs;

    private boolean pressed;
    private long pressStartMs;
    private double scaleBase = 1.0;
    private long scaleAnimStartMs = Long.MIN_VALUE;

    private String phase;
    private String label;
    private String statusOverride;
    private Accent accent = Accent.BLUE_PURPLE;
    private long phaseStartMs;
    private long lastActionMs = Long.MIN_VALUE;

    private final List<Ring> rings = new ArrayList<Ring>();
    private final List<Hint> hints = new ArrayList<Hint>();
    private final List<TrailPoint> trail = new ArrayList<TrailPoint>();
    private long totalRingsCreated;

    private boolean clearPending;

    public AgentCursorMotionModel() {
        this(new LongSupplier() {
            @Override public long getAsLong() { return System.currentTimeMillis(); }
        });
    }

    public AgentCursorMotionModel(LongSupplier clockMillis) {
        this(clockMillis, IDLE_FADE_DELAY_MS);
    }

    /** @param idleFadeDelayMs 空闲多久后开始淡出（毫秒；小于等于 0 按 0 处理）；默认 {@link #IDLE_FADE_DELAY_MS} 30 秒 */
    public AgentCursorMotionModel(LongSupplier clockMillis, long idleFadeDelayMs) {
        if (clockMillis == null) throw new IllegalArgumentException("clockMillis must not be null");
        this.clockMillis = clockMillis;
        this.idleFadeDelayMs = Math.max(0L, idleFadeDelayMs);
    }

    public long getIdleFadeDelayMs() { return idleFadeDelayMs; }

    /** 本轮任务运行中（或外部认为仍处于浏览器活动期）时不自动隐退，静止停在上次位置 */
    public void setSessionActiveSupplier(java.util.function.BooleanSupplier supplier) { this.sessionActiveSupplier = supplier; }

    /** reduced 模式：关闭呼吸光晕脉动等连续装饰动画，指针保持静态可见 */
    public void setReducedMotion(boolean reduced) { this.reducedMotion = reduced; }

    private boolean sessionActiveNow() {
        java.util.function.BooleanSupplier supplier = sessionActiveSupplier;
        if (supplier == null) return false;
        try { return supplier.getAsBoolean(); } catch (RuntimeException broken) { return false; }
    }

    public synchronized long nowMillis() { return clockMillis.getAsLong(); }

    public synchronized void setViewportMapping(double offsetX, double offsetY,
                                                double viewWidth, double viewHeight,
                                                double cssWidth, double cssHeight) {
        this.offsetX = offsetX;
        this.offsetY = offsetY;
        this.viewWidth = viewWidth;
        this.viewHeight = viewHeight;
        this.cssWidth = cssWidth;
        this.cssHeight = cssHeight;
    }

    public synchronized boolean isMappingValid() {
        return isPositiveFinite(viewWidth) && isPositiveFinite(viewHeight)
                && isPositiveFinite(cssWidth) && isPositiveFinite(cssHeight);
    }

    public synchronized double mapViewX(double cssX) {
        if (!isMappingValid() || Double.isNaN(cssX) || Double.isInfinite(cssX)) return Double.NaN;
        return offsetX + cssX * viewWidth / cssWidth;
    }

    public synchronized double mapViewY(double cssY) {
        if (!isMappingValid() || Double.isNaN(cssY) || Double.isInfinite(cssY)) return Double.NaN;
        return offsetY + cssY * viewHeight / cssHeight;
    }

    public synchronized boolean aim(long sessionEpoch, long seq, double cssX, double cssY,
                                    boolean hasPosition, String phase, String label) {
        long now = clockMillis.getAsLong();
        if (!enabled || !epochMatchesOrBindable(sessionEpoch)) return false;
        if (hasLastAimSeq && seq <= lastAimSeq) return false;
        bindEpochIfNeeded(sessionEpoch);
        lastAimSeq = seq;
        hasLastAimSeq = true;

        this.phase = phase;
        this.label = label;
        this.statusOverride = null;
        this.accent = accentForPhase(phase);
        this.phaseStartMs = now;
        this.lastActionMs = now;

        if (hasPosition && isFinite(cssX) && isFinite(cssY)) {
            double curX = currentCssXAt(now);
            double curY = currentCssYAt(now);
            moveTargetX = cssX;
            moveTargetY = cssY;
            moveStartMs = now;
            if (!hasRealPosition) {
                moveStartX = cssX;
                moveStartY = cssY;
                moveControlX = cssX;
                moveControlY = cssY;
                moveDurationMs = 0L;
            } else {
                double dx = cssX - curX;
                double dy = cssY - curY;
                double d = Math.hypot(dx, dy);
                moveStartX = curX;
                moveStartY = curY;
                if (d < 1e-6) {
                    moveControlX = cssX;
                    moveControlY = cssY;
                    moveDurationMs = 0L;
                } else {
                    double offset = Math.min(12.0, 0.04 * d);
                    double perpX = -dy / d;
                    double perpY = dx / d;
                    moveControlX = (curX + cssX) * 0.5 + perpX * offset;
                    moveControlY = (curY + cssY) * 0.5 + perpY * offset;
                    moveDurationMs = (long) clamp(Math.round(0.38 * d), 100L, 360L);
                }
            }
            hasRealPosition = true;
            pointerShown = true;
        } else {
            // 无坐标状态更新只停住当前位置、更新 phase/label/颜色，绝不把已显示的指针藏起来；从未有位置时保持不显示
            moveStartX = currentCssXAt(now);
            moveStartY = currentCssYAt(now);
            moveControlX = moveStartX;
            moveControlY = moveStartY;
            moveTargetX = moveStartX;
            moveTargetY = moveStartY;
            moveDurationMs = 0L;
            moveStartMs = now;
        }
        prune(now);
        return true;
    }

    public synchronized boolean press(long sessionEpoch, long actionSeq, double cssX, double cssY) {
        long now = clockMillis.getAsLong();
        if (!enabled || !epochMatchesOrBindable(sessionEpoch)) return false;
        if (consumedPressSeqs.contains(actionSeq) || actionSeq < maxActionSeqSeen) return false;
        if (!isFinite(cssX) || !isFinite(cssY)) return false;
        bindEpochIfNeeded(sessionEpoch);
        consumedPressSeqs.add(actionSeq);
        maxActionSeqSeen = Math.max(maxActionSeqSeen, actionSeq);
        lastActionMs = now;

        double beforeScale = scaleAt(now);
        moveStartX = cssX;
        moveStartY = cssY;
        moveControlX = cssX;
        moveControlY = cssY;
        moveTargetX = cssX;
        moveTargetY = cssY;
        moveStartMs = now;
        moveDurationMs = 0L;
        hasRealPosition = true;
        pointerShown = true;

        pressed = true;
        pressStartMs = now;
        scaleBase = 1.0;
        if (beforeScale < scaleBase) scaleBase = beforeScale;
        scaleAnimStartMs = now;
        statusOverride = null;
        accent = accentForPhase(phase);
        rings.add(new Ring(cssX, cssY, now, RING_DURATION_MS, RingKind.PRESS, Accent.BLUE_PURPLE));
        totalRingsCreated++;
        prune(now);
        return true;
    }

    public synchronized boolean release(long sessionEpoch, long actionSeq,
                                        boolean verified, boolean failed, String statusText) {
        long now = clockMillis.getAsLong();
        if (!enabled || !epochMatchesOrBindable(sessionEpoch)) return false;
        if (consumedReleaseSeqs.contains(actionSeq) || actionSeq < maxActionSeqSeen) return false;
        bindEpochIfNeeded(sessionEpoch);
        consumedReleaseSeqs.add(actionSeq);
        maxActionSeqSeen = Math.max(maxActionSeqSeen, actionSeq);
        lastActionMs = now;

        double curX = currentCssXAt(now);
        double curY = currentCssYAt(now);
        moveStartX = curX;
        moveStartY = curY;
        moveControlX = curX;
        moveControlY = curY;
        moveTargetX = curX;
        moveTargetY = curY;
        moveStartMs = now;
        moveDurationMs = 0L;

        double curScale = scaleAt(now);
        pressed = false;
        scaleBase = curScale;
        scaleAnimStartMs = now;

        RingKind kind;
        if (failed) {
            kind = RingKind.FAILURE;
            accent = Accent.RED;
            statusOverride = isNonEmpty(statusText) ? statusText : "操作失败";
        } else if (verified) {
            kind = RingKind.SUCCESS;
            accent = Accent.GREEN;
            statusOverride = isNonEmpty(statusText) ? statusText : "已完成";
        } else {
            kind = RingKind.PENDING;
            accent = Accent.ORANGE;
            statusOverride = isNonEmpty(statusText) ? statusText : "已发送，待核实";
        }
        if (hasRealPosition) {
            rings.add(new Ring(curX, curY, now, RING_DURATION_MS, kind, accent));
            totalRingsCreated++;
        }
        prune(now);
        return true;
    }

    public synchronized boolean scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY) {
        long now = clockMillis.getAsLong();
        if (!enabled || !epochMatchesOrBindable(sessionEpoch)) return false;
        if (!isFinite(cssX) || !isFinite(cssY)) return false;
        bindEpochIfNeeded(sessionEpoch);
        lastActionMs = now;
        hints.add(new Hint(cssX, cssY, deltaY, now));
        while (hints.size() > 16) hints.remove(0);
        prune(now);
        return true;
    }

    public synchronized void clearAndStop() {
        epochBound = false;
        currentEpoch = 0L;
        hasLastAimSeq = false;
        lastAimSeq = 0L;
        maxActionSeqSeen = Long.MIN_VALUE;
        consumedPressSeqs.clear();
        consumedReleaseSeqs.clear();

        hasRealPosition = false;
        pointerShown = false;
        moveStartX = 0;
        moveStartY = 0;
        moveControlX = 0;
        moveControlY = 0;
        moveTargetX = 0;
        moveTargetY = 0;
        moveStartMs = 0L;
        moveDurationMs = 0L;

        pressed = false;
        pressStartMs = 0L;
        scaleBase = 1.0;
        scaleAnimStartMs = Long.MIN_VALUE;

        phase = null;
        label = null;
        statusOverride = null;
        accent = Accent.BLUE_PURPLE;
        phaseStartMs = 0L;
        lastActionMs = Long.MIN_VALUE;

        rings.clear();
        hints.clear();
        trail.clear();
        totalRingsCreated = 0L;
        clearPending = true;
    }

    public synchronized void setEnabled(boolean enabled) {
        if (!enabled) {
            clearAndStop();
            this.enabled = false;
        } else {
            this.enabled = true;
        }
    }

    public synchronized boolean isEnabled() { return enabled; }

    public synchronized boolean isClearPending() { return clearPending; }

    public synchronized void markClearHandled() { clearPending = false; }

    public synchronized void tick(long nowMillis) {
        prune(nowMillis);
        if (!enabled || !pointerShown || !hasRealPosition) return;
        double x = currentCssXAt(nowMillis);
        double y = currentCssYAt(nowMillis);
        if (!isFinite(x) || !isFinite(y)) return;
        if (trail.isEmpty()) {
            trail.add(new TrailPoint(x, y, nowMillis));
        } else {
            TrailPoint last = trail.get(trail.size() - 1);
            if (Math.hypot(x - last.xCss, y - last.yCss) >= 0.5) {
                trail.add(new TrailPoint(x, y, nowMillis));
            }
        }
        pruneTrail(nowMillis);
    }

    public synchronized boolean isActive() {
        return isActiveAt(clockMillis.getAsLong());
    }

    public synchronized boolean isActiveAt(long nowMs) {
        if (!enabled) return false;
        if (moveDurationMs > 0L && nowMs - moveStartMs < moveDurationMs) return true;
        if (nowMs - pressStartMs >= 0L && nowMs - pressStartMs < PRESS_SCALE_DURATION_MS && pressed) return true;
        if (scaleBase < 0.999 && nowMs - scaleAnimStartMs < SCALE_RESTORE_DURATION_MS) return true;
        for (Ring r : rings) if (!r.expiredAt(nowMs)) return true;
        for (Hint h : hints) if (!h.expiredAt(nowMs)) return true;
        if (isBreathing() && pointerShown && hasRealPosition) return true;
        if (pointerShown && hasRealPosition && !sessionActiveNow()) {
            long idle = nowMs - lastActionMs;
            if (idle >= idleFadeDelayMs && idle < idleFadeDelayMs + IDLE_FADE_DURATION_MS) return true;
        }
        return false;
    }

    public synchronized long getLastActionMs() { return lastActionMs; }

    /** 距空闲淡出起点剩余毫秒数：>0 表示处于静态可见等待期（需单次唤醒），0 表示已在淡出窗内，<0 表示无需唤醒。 */
    public synchronized long millisUntilFadeStart(long nowMs) {
        if (!enabled || !pointerShown || !hasRealPosition || sessionActiveNow()) return -1L;
        if (lastActionMs == Long.MIN_VALUE) return -1L;
        long idle = Math.max(0L, nowMs - lastActionMs);
        if (idle < idleFadeDelayMs) return idleFadeDelayMs - idle;
        if (idle < idleFadeDelayMs + IDLE_FADE_DURATION_MS) return 0L;
        return -1L;
    }

    public synchronized boolean isEpochBound() { return epochBound; }
    public synchronized long getSessionEpoch() { return currentEpoch; }
    public synchronized long getLastAimSeq() { return lastAimSeq; }

    public synchronized boolean isCursorVisible() {
        return enabled && pointerShown && hasRealPosition;
    }

    public synchronized double getCurrentCssX() { return currentCssXAt(clockMillis.getAsLong()); }
    public synchronized double getCurrentCssY() { return currentCssYAt(clockMillis.getAsLong()); }
    public synchronized double getCurrentCssX(long nowMs) { return currentCssXAt(nowMs); }
    public synchronized double getCurrentCssY(long nowMs) { return currentCssYAt(nowMs); }
    public synchronized double getTargetCssX() { return moveTargetX; }
    public synchronized double getTargetCssY() { return moveTargetY; }

    public synchronized double getCurrentViewX(long nowMs) { return mapViewX(currentCssXAt(nowMs)); }
    public synchronized double getCurrentViewY(long nowMs) { return mapViewY(currentCssYAt(nowMs)); }

    public synchronized long getMoveDurationMs() { return moveDurationMs; }
    public synchronized long getMoveStartMs() { return moveStartMs; }

    public synchronized double getMoveLinearProgress(long nowMs) {
        if (moveDurationMs <= 0L) return 1.0;
        return clamp((nowMs - moveStartMs) / (double) moveDurationMs, 0.0, 1.0);
    }

    public synchronized double getMoveProgress(long nowMs) {
        return easeInOutCubic(getMoveLinearProgress(nowMs));
    }

    public synchronized double getScale(long nowMs) { return scaleAt(nowMs); }

    public synchronized double getCursorAlpha(long nowMs) { return cursorAlphaAt(nowMs); }

    public synchronized boolean isBreathing() {
        return !reducedMotion && ("thinking".equals(phase) || "loading".equals(phase));
    }

    public synchronized double getHaloRadius(long nowMs) {
        if (!isBreathing()) return 22.0;
        double phaseAngle = 2.0 * Math.PI * (nowMs - phaseStartMs) / 1200.0;
        return 22.0 + 5.0 * Math.sin(phaseAngle);
    }

    public synchronized Accent getAccent() { return accent; }
    public synchronized String getColorHex() { return accent.hex(); }
    public synchronized String getPhase() { return phase; }
    public synchronized String getLabel() { return label; }
    public synchronized String getStatusText() { return statusOverride; }
    public synchronized String getDisplayLabel() {
        if (isNonEmpty(statusOverride)) return truncate(statusOverride, 24);
        if (isNonEmpty(label)) return truncate(label, 24);
        if (phase == null) return "";
        String p = phase.toLowerCase(java.util.Locale.ROOT);
        if ("browsing".equals(p)) return "浏览中";
        if ("clicking".equals(p)) return "正在点击";
        if ("scrolling".equals(p)) return "滚动中";
        if ("typing".equals(p)) return "输入中";
        if ("thinking".equals(p)) return "思考中";
        if ("loading".equals(p)) return "加载中";
        if ("done".equals(p)) return "已完成";
        return truncate(phase, 24);
    }

    public synchronized List<Ring> getActiveRings(long nowMs) {
        List<Ring> out = new ArrayList<Ring>();
        for (Ring r : rings) if (!r.expiredAt(nowMs)) out.add(r);
        return out;
    }

    public synchronized List<Ring> getRings() { return getActiveRings(clockMillis.getAsLong()); }

    public synchronized long getTotalRingsCreated() { return totalRingsCreated; }

    public synchronized List<Hint> getActiveHints(long nowMs) {
        List<Hint> out = new ArrayList<Hint>();
        for (Hint h : hints) if (!h.expiredAt(nowMs)) out.add(h);
        return out;
    }

    public synchronized List<Hint> getHints() { return getActiveHints(clockMillis.getAsLong()); }

    public synchronized List<TrailPoint> getTrail(long nowMs) {
        List<TrailPoint> out = new ArrayList<TrailPoint>();
        for (TrailPoint p : trail) {
            long age = nowMs - p.timeMs;
            if (age >= 0L && age <= TRAIL_MAX_AGE_MS) out.add(p);
        }
        while (out.size() > TRAIL_MAX_POINTS) out.remove(0);
        return out;
    }

    public static double easeInOutCubic(double t) {
        double c = clamp(t, 0.0, 1.0);
        return c < 0.5 ? 4.0 * c * c * c : 1.0 - Math.pow(-2.0 * c + 2.0, 3.0) / 2.0;
    }

    public static Accent accentForPhase(String phase) {
        if (phase == null) return Accent.BLUE_PURPLE;
        String p = phase.toLowerCase(java.util.Locale.ROOT);
        if ("done".equals(p)) return Accent.GREEN;
        return Accent.BLUE_PURPLE;
    }

    private boolean epochMatchesOrBindable(long epoch) {
        return !epochBound || epoch == currentEpoch;
    }

    private void bindEpochIfNeeded(long epoch) {
        if (!epochBound) {
            epochBound = true;
            currentEpoch = epoch;
        }
    }

    private double currentCssXAt(long nowMs) { return bezierAt(nowMs, true); }
    private double currentCssYAt(long nowMs) { return bezierAt(nowMs, false); }

    private double bezierAt(long nowMs, boolean xAxis) {
        if (moveDurationMs <= 0L) return xAxis ? moveTargetX : moveTargetY;
        double t = clamp((nowMs - moveStartMs) / (double) moveDurationMs, 0.0, 1.0);
        if (t <= 0.0) return xAxis ? moveStartX : moveStartY;
        if (t >= 1.0) return xAxis ? moveTargetX : moveTargetY;
        double u = easeInOutCubic(t);
        double om = 1.0 - u;
        double p0 = xAxis ? moveStartX : moveStartY;
        double pc = xAxis ? moveControlX : moveControlY;
        double p2 = xAxis ? moveTargetX : moveTargetY;
        return om * om * p0 + 2.0 * om * u * pc + u * u * p2;
    }

    private double scaleAt(long nowMs) {
        if (pressed) {
            double t = clamp((nowMs - pressStartMs) / (double) PRESS_SCALE_DURATION_MS, 0.0, 1.0);
            return 1.0 + (PRESSED_SCALE - 1.0) * easeOutCubic(t);
        }
        double t = clamp((nowMs - scaleAnimStartMs) / (double) SCALE_RESTORE_DURATION_MS, 0.0, 1.0);
        return scaleBase + (1.0 - scaleBase) * easeOutCubic(t);
    }

    private double cursorAlphaAt(long nowMs) {
        if (!pointerShown || !hasRealPosition) return 0.0;
        if (sessionActiveNow()) return 1.0;
        long idle = nowMs - lastActionMs;
        if (idle < idleFadeDelayMs) return 1.0;
        return clamp(1.0 - (idle - idleFadeDelayMs) / (double) IDLE_FADE_DURATION_MS, 0.0, 1.0);
    }

    private static double easeOutCubic(double t) {
        double inv = 1.0 - clamp(t, 0.0, 1.0);
        return 1.0 - inv * inv * inv;
    }

    private void prune(long nowMs) {
        for (int i = rings.size() - 1; i >= 0; i--) {
            if (rings.get(i).expiredAt(nowMs)) rings.remove(i);
        }
        for (int i = hints.size() - 1; i >= 0; i--) {
            if (hints.get(i).expiredAt(nowMs)) hints.remove(i);
        }
        pruneTrail(nowMs);
    }

    private void pruneTrail(long nowMs) {
        for (int i = trail.size() - 1; i >= 0; i--) {
            long age = nowMs - trail.get(i).timeMs;
            if (age < 0L || age > TRAIL_MAX_AGE_MS) trail.remove(i);
        }
        while (trail.size() > TRAIL_MAX_POINTS) trail.remove(0);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static boolean isFinite(double v) { return !Double.isNaN(v) && !Double.isInfinite(v); }
    private static boolean isPositiveFinite(double v) { return v > 0.0 && isFinite(v); }
    private static boolean isNonEmpty(String s) { return s != null && s.trim().length() > 0; }

    private static String truncate(String s, int max) {
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }
}
