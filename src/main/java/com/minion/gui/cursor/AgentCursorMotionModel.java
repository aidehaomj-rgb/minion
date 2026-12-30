package com.minion.gui.cursor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
    /** Antigravity 实测：90ms ease-out 微缩到 0.86，变换原点为箭头尖端 */
    public static final long PRESS_SCALE_DURATION_MS = 90L;
    public static final double PRESSED_SCALE = 0.86;
    public static final long SCALE_RESTORE_DURATION_MS = 120L;
    /** 空闲隐退默认阈值 30 秒：LLM 两次浏览器工具调用之间思考/截图常间隔 5~20 秒，1.5s 隐退会让光标 90% 时间看不见 */
    public static final long IDLE_FADE_DELAY_MS = 30_000L;
    public static final long IDLE_FADE_DURATION_MS = 300L;
    public static final long HINT_DURATION_MS = 400L;

    /** 三层波纹（32px 基准盒）与整组最长周期：第三层 110ms 延迟 + 820ms 持续 = 930ms */
    public static final double RIPPLE_BASE_DIAMETER_PX = 32.0;
    public static final long RIPPLE_DISC_DURATION_MS = 520L;
    public static final long RIPPLE_RING1_DURATION_MS = 700L;
    public static final long RIPPLE_RING2_DURATION_MS = 820L;
    public static final long RIPPLE_RING2_DELAY_MS = 110L;
    public static final long RIPPLE_GROUP_DURATION_MS = 930L;

    /** 保留 API 常量；波纹组周期以 RIPPLE_GROUP_DURATION_MS 为准 */
    public static final long RING_DURATION_MS = RIPPLE_GROUP_DURATION_MS;
    public static final long TRAIL_MAX_AGE_MS = 200L;
    public static final int TRAIL_MAX_POINTS = 4;
    public static final int MAX_PENDING_EFFECTS = 8;
    public static final int MAX_ACTIVE_BURSTS = 8;
    public static final int PILL_MAX_CHARS = 20;
    private static final double PILL_OFFSET_PX = 15.0;
    private static final double PILL_FLIP_MARGIN_PX = 170.0;

    private static final double GLIDE_MIN_DISTANCE_PX = 2.0;
    private static final long DENSE_AIM_INTERVAL_MS = 48L;
    private static final long PENDING_GROUP_INTERVAL_MS = 90L;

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

    /** 波纹组中的单层参数与按时间求值；scale/diameter 单位均为 Canvas 像素，不随页面视口缩放。 */
    public static final class RippleLayer {
        private final int index;
        private final long burstStartMs;
        private final double diameterPx;
        private final double startScale;
        private final double endScale;
        private final double startAlpha;
        private final double lineWidthPx;
        private final long durationMs;
        private final long delayMs;
        private final boolean disc;

        RippleLayer(int index, long burstStartMs, double diameterPx, double startScale, double endScale,
                    double startAlpha, double lineWidthPx, long durationMs, long delayMs, boolean disc) {
            this.index = index;
            this.burstStartMs = burstStartMs;
            this.diameterPx = diameterPx;
            this.startScale = startScale;
            this.endScale = endScale;
            this.startAlpha = startAlpha;
            this.lineWidthPx = lineWidthPx;
            this.durationMs = durationMs;
            this.delayMs = delayMs;
            this.disc = disc;
        }

        public int getIndex() { return index; }
        public long getStartMs() { return burstStartMs; }
        public long getDelayMs() { return delayMs; }
        public long getVisibleStartMs() { return burstStartMs + delayMs; }
        public long getDurationMs() { return durationMs; }
        public long getEndMs() { return burstStartMs + delayMs + durationMs; }
        public double getDiameterPx() { return diameterPx; }
        public double getStartScale() { return startScale; }
        public double getEndScale() { return endScale; }
        public double getStartAlpha() { return startAlpha; }
        public double getLineWidthPx() { return lineWidthPx; }
        public boolean isDisc() { return disc; }

        private double progressAt(long nowMs) {
            long elapsed = (nowMs - burstStartMs) - delayMs;
            double t = clamp(elapsed / (double) durationMs, 0.0, 1.0);
            return disc ? easeOutCubic(t) : cubicBezier(0.2, 0.7, 0.3, 1.0, t);
        }

        public double scaleAt(long nowMs) {
            return startScale + (endScale - startScale) * progressAt(nowMs);
        }

        public double diameterAt(long nowMs) { return diameterPx * scaleAt(nowMs); }

        public double alphaAt(long nowMs) {
            long elapsed = (nowMs - burstStartMs) - delayMs;
            if (elapsed < 0L || elapsed >= durationMs) return 0.0;
            return startAlpha * (1.0 - progressAt(nowMs));
        }

        public boolean drawableAt(long nowMs) {
            long elapsed = (nowMs - burstStartMs) - delayMs;
            return elapsed >= 0L && elapsed < durationMs;
        }
    }

    /** 一次点击对应一组三层波纹；组周期 930ms，结果到达后可原位更新本组颜色/类型，不重复叠第二组。 */
    public static final class Ring {
        private final double xCss;
        private final double yCss;
        private final long startMs;
        private final long durationMs;
        private final List<RippleLayer> layers;
        private RingKind kind;
        private Accent accent;

        Ring(double xCss, double yCss, long startMs, RingKind kind, Accent accent) {
            this.xCss = xCss;
            this.yCss = yCss;
            this.startMs = startMs;
            this.durationMs = RIPPLE_GROUP_DURATION_MS;
            this.kind = kind;
            this.accent = accent;
            List<RippleLayer> list = new ArrayList<RippleLayer>(3);
            list.add(new RippleLayer(1, startMs, RIPPLE_BASE_DIAMETER_PX, 0.5, 1.9, 0.30, 0.0,
                    RIPPLE_DISC_DURATION_MS, 0L, true));
            list.add(new RippleLayer(2, startMs, RIPPLE_BASE_DIAMETER_PX, 0.3, 2.4, 1.0, 2.0,
                    RIPPLE_RING1_DURATION_MS, 0L, false));
            list.add(new RippleLayer(3, startMs, RIPPLE_BASE_DIAMETER_PX, 0.3, 3.1, 0.7, 1.5,
                    RIPPLE_RING2_DURATION_MS, RIPPLE_RING2_DELAY_MS, false));
            this.layers = Collections.unmodifiableList(list);
        }

        public double getXCss() { return xCss; }
        public double getYCss() { return yCss; }
        public long getStartMs() { return startMs; }
        public long getDurationMs() { return durationMs; }
        public RingKind getKind() { return kind; }
        public Accent getAccent() { return accent; }
        public String getColorHex() { return accent.hex(); }
        public List<RippleLayer> getLayers() { return layers; }

        public double radiusAt(long nowMs) { return layers.get(1).diameterAt(nowMs) * 0.5; }
        public double alphaAt(long nowMs) { return Math.max(alphaOf(0, nowMs), Math.max(alphaOf(1, nowMs), alphaOf(2, nowMs))); }
        private double alphaOf(int i, long nowMs) { return layers.get(i).alphaAt(nowMs); }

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

    /** 兼容保留的类型；Antigravity 方案不用拖尾圆点，getTrail 恒返回空列表。 */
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

    private static final class PendingEffect {
        final boolean press;
        boolean hasResult;
        RingKind kind;
        Accent accent;
        String statusText;

        PendingEffect(boolean press) { this.press = press; }

        static PendingEffect pressItem() { return new PendingEffect(true); }
        static PendingEffect resultItem(RingKind kind, Accent accent, String text) {
            PendingEffect p = new PendingEffect(false);
            p.hasResult = true;
            p.kind = kind;
            p.accent = accent;
            p.statusText = text;
            return p;
        }

        void attachResult(RingKind kind, Accent accent, String text) {
            this.hasResult = true;
            this.kind = kind;
            this.accent = accent;
            this.statusText = text;
        }
    }

    private final LongSupplier clockMillis;
    private final long idleFadeDelayMs;
    private volatile java.util.function.BooleanSupplier sessionActiveSupplier;
    private volatile java.util.function.BooleanSupplier smoothGlideSupplier;
    /** 静止呼吸动画的开关来源：默认开着（没有接线时和以前一样），AgentCursorOverlay 接 ui.cursor.idleAnimation.enabled */
    private volatile java.util.function.BooleanSupplier idleAnimationSupplier = () -> true;
    private volatile boolean reducedMotion;
    private boolean decorativeReducedMotion;
    private boolean smoothGlideEnabled = true;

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
    private boolean moveDenseLinear;

    private long pressStartMs = Long.MIN_VALUE;

    private String phase;
    private String label;
    private String statusOverride;
    private Accent accent = Accent.BLUE_PURPLE;
    private long phaseStartMs;
    private long lastActionMs = Long.MIN_VALUE;

    private final List<Ring> rings = new ArrayList<Ring>();
    private final List<Hint> hints = new ArrayList<Hint>();
    private final List<PendingEffect> pendingEffects = new ArrayList<PendingEffect>();
    private Ring activeClickBurst;
    private long nextPendingEffectMs;
    private long lastAimEventMs = Long.MIN_VALUE;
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

    /** reduced 模式：关闭平滑滑行并清空待播效果，指针瞬时落点；同时关闭呼吸微光 */
    public synchronized void setReducedMotion(boolean reduced) {
        this.reducedMotion = reduced;
        this.decorativeReducedMotion = reduced;
        if (reduced) {
            pendingEffects.clear();
            nextPendingEffectMs = 0L;
            if (hasRealPosition) finishMoveAtTarget(clockMillis.getAsLong());
        }
    }

    /** 仅降级呼吸微光等装饰动画（如软件渲染 auto 降级），不影响光标平滑滑行 */
    public synchronized void setDecorativeReducedMotion(boolean reduced) { this.decorativeReducedMotion = reduced; }

    /** 外部配置读取口（如 FeatureFlags 现读）；未设置时只看 smoothGlideEnabled */
    public void setSmoothGlideSupplier(java.util.function.BooleanSupplier supplier) { this.smoothGlideSupplier = supplier; }

    /** 静止呼吸动画的外部配置读取口；传 null 不改 */
    public void setIdleAnimationSupplier(java.util.function.BooleanSupplier supplier) { if (supplier != null) this.idleAnimationSupplier = supplier; }

    private boolean idleAnimationActive() {
        java.util.function.BooleanSupplier supplier = idleAnimationSupplier;
        if (supplier == null) return true;
        try { return supplier.getAsBoolean(); } catch (RuntimeException broken) { return true; }
    }

    public synchronized void setSmoothGlideEnabled(boolean enabled) {
        this.smoothGlideEnabled = enabled;
        if (!enabled) {
            pendingEffects.clear();
            nextPendingEffectMs = 0L;
            if (hasRealPosition) finishMoveAtTarget(clockMillis.getAsLong());
        }
    }

    public synchronized boolean isSmoothGlideEnabled() { return smoothGlideActive(); }
    public synchronized int getPendingEffectCount() { return pendingEffects.size(); }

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
            boolean hadRealPosition = hasRealPosition;
            if (smoothGlideActive()) {
                boolean dense = lastAimEventMs != Long.MIN_VALUE && now - lastAimEventMs >= 0L
                        && now - lastAimEventMs <= DENSE_AIM_INTERVAL_MS;
                boolean targetMove = isTargetPhase(phase) || !pendingEffects.isEmpty();
                startSmoothMove(curX, curY, cssX, cssY, now, hadRealPosition, targetMove, dense);
                lastAimEventMs = now;
            } else {
                startLegacyAim(curX, curY, cssX, cssY, now, hadRealPosition);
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
            moveDenseLinear = false;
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

        if (!smoothGlideActive()) {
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
            firePressBurst(now, null, null);
            prune(now);
            return true;
        }

        double curX = currentCssXAt(now);
        double curY = currentCssYAt(now);
        double distance = Math.hypot(cssX - curX, cssY - curY);
        hasRealPosition = true;
        pointerShown = true;
        if (distance < GLIDE_MIN_DISTANCE_PX && pendingEffects.isEmpty()) {
            moveStartX = cssX;
            moveStartY = cssY;
            moveControlX = cssX;
            moveControlY = cssY;
            moveTargetX = cssX;
            moveTargetY = cssY;
            moveStartMs = now;
            moveDurationMs = 0L;
            moveDenseLinear = false;
            firePressBurst(now, null, null);
        } else {
            startSmoothMove(curX, curY, cssX, cssY, now, true, true, false);
            enqueuePending(PendingEffect.pressItem());
        }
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

        RingKind kind;
        Accent resultAccent;
        String resultText;
        if (failed) {
            kind = RingKind.FAILURE;
            resultAccent = Accent.RED;
            resultText = isNonEmpty(statusText) ? statusText : "操作失败";
        } else if (verified) {
            kind = RingKind.SUCCESS;
            resultAccent = Accent.GREEN;
            resultText = isNonEmpty(statusText) ? statusText : "已完成";
        } else {
            kind = RingKind.PENDING;
            resultAccent = Accent.ORANGE;
            resultText = isNonEmpty(statusText) ? statusText : "已发送，待核实";
        }

        if (!smoothGlideActive()) {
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
            moveDenseLinear = false;
            accent = resultAccent;
            statusOverride = resultText;
            createBurst(now, kind, resultAccent);
            prune(now);
            return true;
        }

        // 同一次点击已有未触发的按压组：合并进最新的一个待播按压项，按序收尾时最后播放的是最终结果色
        for (int i = pendingEffects.size() - 1; i >= 0; i--) {
            PendingEffect p = pendingEffects.get(i);
            if (p.press && !p.hasResult) {
                p.attachResult(kind, resultAccent, resultText);
                prune(now);
                return true;
            }
        }
        // 按压波纹刚在到位时触发、结果随后才返回：原位更新这一组的颜色/类型与状态文字，不再叠第二组
        if (activeClickBurst != null && !activeClickBurst.expiredAt(now)
                && pendingEffects.isEmpty() && atArrivalForEffects(now)) {
            activeClickBurst.kind = kind;
            activeClickBurst.accent = resultAccent;
            accent = resultAccent;
            statusOverride = resultText;
            prune(now);
            return true;
        }
        if (pendingEffects.isEmpty() && atArrivalForEffects(now)) {
            fireResultBurst(now, kind, resultAccent, resultText);
        } else {
            enqueuePending(PendingEffect.resultItem(kind, resultAccent, resultText));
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
        moveDenseLinear = false;

        pressStartMs = Long.MIN_VALUE;
        activeClickBurst = null;

        phase = null;
        label = null;
        statusOverride = null;
        accent = Accent.BLUE_PURPLE;
        phaseStartMs = 0L;
        lastActionMs = Long.MIN_VALUE;

        rings.clear();
        hints.clear();
        pendingEffects.clear();
        nextPendingEffectMs = 0L;
        lastAimEventMs = Long.MIN_VALUE;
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
        if (!smoothGlideActive()) {
            if (!pendingEffects.isEmpty()) pendingEffects.clear();
            if (moveDurationMs > 0L) finishMoveAtTarget(nowMillis);
            return;
        }
        fireDuePending(nowMillis);
    }

    public synchronized boolean isActive() {
        return isActiveAt(clockMillis.getAsLong());
    }

    public synchronized boolean isActiveAt(long nowMs) {
        if (!enabled) return false;
        if (smoothGlideActive() && !pendingEffects.isEmpty()) return true;
        if (moveDurationMs > 0L && nowMs - moveStartMs < moveDurationMs) return true;
        if (pressStartMs != Long.MIN_VALUE && nowMs - pressStartMs >= 0L
                && nowMs - pressStartMs < PRESS_SCALE_DURATION_MS + SCALE_RESTORE_DURATION_MS) return true;
        for (Ring r : rings) if (!r.expiredAt(nowMs)) return true;
        for (Hint h : hints) if (!h.expiredAt(nowMs)) return true;
        if (isBreathing() && idleAnimationActive() && pointerShown && hasRealPosition) return true;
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
        double t = getMoveLinearProgress(nowMs);
        return moveDenseLinear ? t : cubicBezier(0.6, 0.0, 0.2, 1.0, t);
    }

    public synchronized double getScale(long nowMs) { return scaleAt(nowMs); }

    public synchronized double getCursorAlpha(long nowMs) { return cursorAlphaAt(nowMs); }

    public synchronized boolean isBreathing() {
        return !reducedMotion && !decorativeReducedMotion && ("thinking".equals(phase) || "loading".equals(phase));
    }

    /** 柔和微光半径：静态 10.5px，呼吸 10.5±2.0px（替代旧 22±5 大光晕） */
    public synchronized double getHaloRadius(long nowMs) {
        if (!isBreathing() || !idleAnimationActive()) return 10.5;
        double phaseAngle = 2.0 * Math.PI * (nowMs - phaseStartMs) / 1200.0;
        return 10.5 + 2.0 * Math.sin(phaseAngle);
    }

    public synchronized Accent getAccent() { return accent; }
    public synchronized String getColorHex() { return accent.hex(); }
    public synchronized String getPhase() { return phase; }
    public synchronized String getLabel() { return label; }
    public synchronized String getStatusText() { return statusOverride; }
    public synchronized String getDisplayLabel() {
        if (isNonEmpty(statusOverride)) return compactPillLabel(statusOverride);
        if (isNonEmpty(label)) return compactPillLabel(label);
        if (phase == null) return "";
        String p = phase.toLowerCase(java.util.Locale.ROOT);
        if ("browsing".equals(p)) return "浏览中";
        if ("clicking".equals(p)) return "正在点击";
        if ("scrolling".equals(p)) return "滚动中";
        if ("typing".equals(p)) return "输入中";
        if ("thinking".equals(p)) return "思考中";
        if ("loading".equals(p)) return "加载中";
        if ("done".equals(p)) return "已完成";
        return compactPillLabel(phase);
    }

    public synchronized List<Ring> getActiveRings(long nowMs) {
        List<Ring> out = new ArrayList<Ring>();
        for (Ring r : rings) if (!r.expiredAt(nowMs)) out.add(r);
        return out;
    }

    public synchronized List<Ring> getRings() { return getActiveRings(clockMillis.getAsLong()); }

    /** 累计创建的波纹组数（每组固定 3 个 RippleLayer，不按层重复计数） */
    public synchronized long getTotalRingsCreated() { return totalRingsCreated; }
    public synchronized long getTotalRippleBurstsCreated() { return totalRingsCreated; }

    public synchronized List<Hint> getActiveHints(long nowMs) {
        List<Hint> out = new ArrayList<Hint>();
        for (Hint h : hints) if (!h.expiredAt(nowMs)) out.add(h);
        return out;
    }

    public synchronized List<Hint> getHints() { return getActiveHints(clockMillis.getAsLong()); }

    /** Antigravity 方案不用连续拖尾圆点，恒为空列表。 */
    public synchronized List<TrailPoint> getTrail(long nowMs) {
        return new ArrayList<TrailPoint>();
    }

    public static double easeInOutCubic(double t) {
        double c = clamp(t, 0.0, 1.0);
        return c < 0.5 ? 4.0 * c * c * c : 1.0 - Math.pow(-2.0 * c + 2.0, 3.0) / 2.0;
    }

    /** 精确 CSS cubic-bezier(x1,y1,x2,y2) 求值：二分求 x(t)=u 后返回 y(t)，端点精确、x 单调时曲线单调。 */
    public static double cubicBezier(double x1, double y1, double x2, double y2, double u) {
        double target = clamp(u, 0.0, 1.0);
        if (target <= 0.0) return 0.0;
        if (target >= 1.0) return 1.0;
        double lo = 0.0;
        double hi = 1.0;
        for (int i = 0; i < 26; i++) {
            double t = (lo + hi) * 0.5;
            double x = cubicCoord(t, x1, x2);
            if (Math.abs(x - target) < 1e-7) return cubicCoord(t, y1, y2);
            if (x < target) lo = t; else hi = t;
        }
        return cubicCoord((lo + hi) * 0.5, y1, y2);
    }

    private static double cubicCoord(double t, double p1, double p2) {
        double om = 1.0 - t;
        return 3.0 * om * om * t * p1 + 3.0 * om * t * t * p2 + t * t * t;
    }

    /** 胶囊文案：取前 3 个空白分词，总长 ≤20 字（超长 19 字 + 省略号） */
    public static String compactPillLabel(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.isEmpty()) return "";
        String[] words = t.split("\\s+");
        if (words.length > 1) {
            int count = Math.min(3, words.length);
            t = String.join(" ", Arrays.copyOf(words, count));
        }
        return truncate(t, PILL_MAX_CHARS);
    }

    /** 胶囊右边缘翻面判定（对齐 Antigravity data-pill-side=left 规则，170px 边距阈值） */
    public static boolean shouldFlipPillLeft(double cursorViewX, double viewWidth) {
        if (!isFinite(cursorViewX) || !isPositiveFinite(viewWidth)) return false;
        return cursorViewX > viewWidth - PILL_FLIP_MARGIN_PX && cursorViewX > viewWidth * 0.5;
    }

    /** 胶囊左边界 X（Canvas 像素）：光标右侧 15px，靠右边缘时翻到左侧 15px，并夹紧在画布内 */
    public static double pillLeftX(double cursorViewX, double viewWidth, double pillWidth) {
        double raw = shouldFlipPillLeft(cursorViewX, viewWidth)
                ? cursorViewX - PILL_OFFSET_PX - pillWidth
                : cursorViewX + PILL_OFFSET_PX;
        return clamp(raw, 4.0, Math.max(4.0, viewWidth - pillWidth - 4.0));
    }

    public static Accent accentForPhase(String phase) {
        if (phase == null) return Accent.BLUE_PURPLE;
        String p = phase.toLowerCase(java.util.Locale.ROOT);
        if ("done".equals(p)) return Accent.GREEN;
        return Accent.BLUE_PURPLE;
    }

    private static boolean isTargetPhase(String phase) {
        if (phase == null) return false;
        String p = phase.trim().toLowerCase(java.util.Locale.ROOT);
        return "clicking".equals(p) || "press".equals(p) || "click".equals(p);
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

    private boolean smoothGlideActive() {
        if (!smoothGlideEnabled || reducedMotion) return false;
        java.util.function.BooleanSupplier supplier = smoothGlideSupplier;
        if (supplier == null) return true;
        try { return supplier.getAsBoolean(); } catch (RuntimeException broken) { return true; }
    }

    private void startLegacyAim(double curX, double curY, double cssX, double cssY, long now, boolean hadRealPosition) {
        moveDenseLinear = false;
        moveTargetX = cssX;
        moveTargetY = cssY;
        moveStartMs = now;
        if (!hadRealPosition) {
            moveStartX = cssX;
            moveStartY = cssY;
            moveControlX = cssX;
            moveControlY = cssY;
            moveDurationMs = 0L;
            return;
        }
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

    private void startSmoothMove(double curX, double curY, double cssX, double cssY, long now,
                                 boolean hadRealPosition, boolean targetMove, boolean dense) {
        if (hadRealPosition && moveDurationMs > 0L && now - moveStartMs >= 0L && now - moveStartMs < moveDurationMs
                && Math.hypot(cssX - moveTargetX, cssY - moveTargetY) < 0.5) {
            return;
        }
        double d = Math.hypot(cssX - curX, cssY - curY);
        moveTargetX = cssX;
        moveTargetY = cssY;
        moveStartMs = now;
        moveDenseLinear = !targetMove && dense && hadRealPosition;
        if (!hadRealPosition || d < GLIDE_MIN_DISTANCE_PX) {
            moveDenseLinear = false;
            moveStartX = cssX;
            moveStartY = cssY;
            moveControlX = cssX;
            moveControlY = cssY;
            moveDurationMs = 0L;
            return;
        }
        moveStartX = curX;
        moveStartY = curY;
        double offset = Math.min(32.0, 0.10 * d);
        double perpX = -((cssY - curY) / d);
        double perpY = (cssX - curX) / d;
        moveControlX = (curX + cssX) * 0.5 + perpX * offset;
        moveControlY = (curY + cssY) * 0.5 + perpY * offset;
        if (targetMove) {
            // Antigravity target 短滑 zsb：clamp(round(0.45*d), 120, 220)
            moveDurationMs = (long) clamp(Math.round(0.45 * d), 120L, 220L);
        } else if (dense) {
            // 密集拖拽采样短追赶，避免慢起步累计滞后
            moveDurationMs = (long) clamp(Math.round(85.0 + 0.05 * d), 90L, 130L);
        } else {
            // waypoint 途经点：clamp(round(1.4*d), 240, 700)
            moveDurationMs = (long) clamp(Math.round(1.4 * d), 240L, 700L);
        }
    }

    private void finishMoveAtTarget(long now) {
        moveDenseLinear = false;
        moveStartX = moveTargetX;
        moveStartY = moveTargetY;
        moveControlX = moveTargetX;
        moveControlY = moveTargetY;
        moveStartMs = now;
        moveDurationMs = 0L;
    }

    private void enqueuePending(PendingEffect effect) {
        while (pendingEffects.size() >= MAX_PENDING_EFFECTS) pendingEffects.remove(0);
        pendingEffects.add(effect);
    }

    private boolean atArrivalForEffects(long nowMs) {
        if (!hasRealPosition || moveDurationMs <= 0L) return true;
        if (getMoveLinearProgress(nowMs) >= 0.95) return true;
        double curX = currentCssXAt(nowMs);
        double curY = currentCssYAt(nowMs);
        return Math.hypot(moveTargetX - curX, moveTargetY - curY) <= GLIDE_MIN_DISTANCE_PX;
    }

    private void fireDuePending(long nowMs) {
        if (pendingEffects.isEmpty() || nowMs < nextPendingEffectMs || !atArrivalForEffects(nowMs)) return;
        PendingEffect next = pendingEffects.remove(0);
        Ring burst;
        if (next.press) {
            if (next.hasResult) {
                accent = next.accent;
                statusOverride = next.statusText;
                burst = createBurst(nowMs, next.kind, next.accent);
            } else {
                statusOverride = null;
                accent = accentForPhase(phase);
                burst = createBurst(nowMs, RingKind.PRESS, Accent.BLUE_PURPLE);
            }
        } else {
            accent = next.accent;
            statusOverride = next.statusText;
            burst = createBurst(nowMs, next.kind, next.accent);
        }
        pressStartMs = nowMs;
        activeClickBurst = burst;
        lastActionMs = nowMs;
        nextPendingEffectMs = pendingEffects.isEmpty() ? 0L : nowMs + PENDING_GROUP_INTERVAL_MS;
    }

    private void firePressBurst(long nowMs, RingKind kind, Accent burstAccent) {
        Ring burst = createBurst(nowMs, kind == null ? RingKind.PRESS : kind,
                burstAccent == null ? Accent.BLUE_PURPLE : burstAccent);
        pressStartMs = nowMs;
        activeClickBurst = burst;
        statusOverride = null;
        accent = accentForPhase(phase);
    }

    private void fireResultBurst(long nowMs, RingKind kind, Accent resultAccent, String resultText) {
        Ring burst = createBurst(nowMs, kind, resultAccent);
        pressStartMs = nowMs;
        activeClickBurst = burst;
        accent = resultAccent;
        statusOverride = resultText;
        lastActionMs = nowMs;
    }

    private Ring createBurst(long nowMs, RingKind kind, Accent burstAccent) {
        while (rings.size() >= MAX_ACTIVE_BURSTS) rings.remove(0);
        double ringX = currentCssXAt(nowMs);
        double ringY = currentCssYAt(nowMs);
        Ring burst = new Ring(ringX, ringY, nowMs, kind, burstAccent);
        rings.add(burst);
        totalRingsCreated++;
        return burst;
    }

    private double currentCssXAt(long nowMs) { return bezierAt(nowMs, true); }
    private double currentCssYAt(long nowMs) { return bezierAt(nowMs, false); }

    private double bezierAt(long nowMs, boolean xAxis) {
        if (moveDurationMs <= 0L) return xAxis ? moveTargetX : moveTargetY;
        double t = clamp((nowMs - moveStartMs) / (double) moveDurationMs, 0.0, 1.0);
        if (t <= 0.0) return xAxis ? moveStartX : moveStartY;
        if (t >= 1.0) return xAxis ? moveTargetX : moveTargetY;
        double u = moveDenseLinear ? t : cubicBezier(0.6, 0.0, 0.2, 1.0, t);
        double om = 1.0 - u;
        double p0 = xAxis ? moveStartX : moveStartY;
        double pc = xAxis ? moveControlX : moveControlY;
        double p2 = xAxis ? moveTargetX : moveTargetY;
        return om * om * p0 + 2.0 * om * u * pc + u * u * p2;
    }

    private double scaleAt(long nowMs) {
        if (pressStartMs == Long.MIN_VALUE) return 1.0;
        long elapsed = nowMs - pressStartMs;
        if (elapsed < 0L) return 1.0;
        if (elapsed < PRESS_SCALE_DURATION_MS) {
            double t = elapsed / (double) PRESS_SCALE_DURATION_MS;
            return 1.0 + (PRESSED_SCALE - 1.0) * easeOutCubic(t);
        }
        if (elapsed < PRESS_SCALE_DURATION_MS + SCALE_RESTORE_DURATION_MS) {
            double t = (elapsed - PRESS_SCALE_DURATION_MS) / (double) SCALE_RESTORE_DURATION_MS;
            return PRESSED_SCALE + (1.0 - PRESSED_SCALE) * easeOutCubic(t);
        }
        return 1.0;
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
