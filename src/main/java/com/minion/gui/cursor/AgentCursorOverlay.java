package com.minion.gui.cursor;

import javafx.animation.Animation;
import javafx.animation.AnimationTimer;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.util.Duration;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.RadialGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;
import javafx.scene.text.Font;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-workspace JavaFX visual cursor overlay. It is only a mouse-transparent Node meant to be
 * placed on top of a workspace StackPane; it never opens a window or Stage and never dispatches input.
 */
public class AgentCursorOverlay {
    interface FxPoster {
        void post(Runnable task);
    }

    // 画布像素下固定小尺寸（约 10.8×16px），热点 (0,0) 为箭头尖端，不随 CSS 视口映射缩放
    static final double[] ARROW_X = {0.0, 0.0, 3.6, 6.3, 8.55, 5.85, 10.8};
    static final double[] ARROW_Y = {0.0, 13.44, 10.08, 15.96, 15.12, 9.24, 9.24};

    private final AgentCursorMotionModel model;
    private final FxPoster poster;
    private final StackPane root;
    private final Canvas canvas;
    private final AtomicLong renderEpoch = new AtomicLong(1L);

    private AnimationTimer timer;
    private volatile boolean timerRunning;
    private PauseTransition idleWakeup;
    private long idleWakeupSeq;

    public AgentCursorOverlay() {
        this(new AgentCursorMotionModel(), new FxPoster() {
            @Override public void post(Runnable task) {
                Platform.runLater(task);
            }
        });
    }

    AgentCursorOverlay(AgentCursorMotionModel model, FxPoster poster) {
        if (model == null || poster == null) throw new IllegalArgumentException("model/poster must not be null");
        this.model = model;
        this.poster = poster;
        if (com.minion.gui.Motion.explicitlyReduced()) {
            this.model.setReducedMotion(true);
        } else {
            // 软件管线只降级呼吸光晕等装饰动画，不关闭光标本身的平滑滑行
            this.model.setDecorativeReducedMotion(com.minion.gui.Motion.reduced());
        }
        this.model.setSmoothGlideSupplier(com.minion.gui.Motion::cursorSmoothGlide);
        this.model.setIdleAnimationSupplier(com.minion.gui.Motion::cursorIdleAnimation);

        root = new StackPane();
        root.setMouseTransparent(true);
        root.setPickOnBounds(false);
        root.setMinSize(0.0, 0.0);
        root.setPrefSize(800.0, 600.0);
        root.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        canvas = new Canvas(800.0, 600.0);
        canvas.setMouseTransparent(true);
        canvas.setPickOnBounds(false);
        canvas.widthProperty().bind(root.widthProperty());
        canvas.heightProperty().bind(root.heightProperty());
        root.getChildren().add(canvas);

        root.widthProperty().addListener((obs, oldV, newV) -> requestRender());
        root.heightProperty().addListener((obs, oldV, newV) -> requestRender());
        root.visibleProperty().addListener((obs, oldV, newV) -> {
            if (!Boolean.TRUE.equals(newV)) postSafely(this::stopIdleWakeupOnFx);
        });

        timer = new AnimationTimer() {
            @Override public void handle(long now) {
                renderFrameOnFx();
            }
        };
    }

    public Node view() {
        return root;
    }

    public void setViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight,
                                   double cssWidth, double cssHeight) {
        model.setViewportMapping(offsetX, offsetY, viewWidth, viewHeight, cssWidth, cssHeight);
        requestRender();
    }

    public void aim(long sessionEpoch, long seq, double cssX, double cssY,
                    boolean hasPosition, String phase, String label) {
        if (model.aim(sessionEpoch, seq, cssX, cssY, hasPosition, phase, label)) requestRender();
    }

    public void press(long sessionEpoch, long actionSeq, double cssX, double cssY) {
        if (model.press(sessionEpoch, actionSeq, cssX, cssY)) requestRender();
    }

    public void release(long sessionEpoch, long actionSeq, boolean verified, boolean failed, String statusText) {
        if (model.release(sessionEpoch, actionSeq, verified, failed, statusText)) requestRender();
    }

    public void scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY) {
        if (model.scrollHint(sessionEpoch, cssX, cssY, deltaY)) requestRender();
    }

    public void clearAndStop() {
        long token = renderEpoch.incrementAndGet();
        model.clearAndStop();
        postSafely(() -> {
            stopIdleWakeupOnFx();
            if (token != renderEpoch.get()) return;
            stopTimerOnFx();
            clearCanvasOnFx();
            model.markClearHandled();
        });
    }

    public void setEnabled(boolean enabled) {
        if (!enabled) {
            long token = renderEpoch.incrementAndGet();
            model.setEnabled(false);
            postSafely(() -> {
                stopIdleWakeupOnFx();
                if (token != renderEpoch.get()) return;
                stopTimerOnFx();
                clearCanvasOnFx();
                model.markClearHandled();
            });
        } else {
            model.setEnabled(true);
            requestRender();
        }
    }

    public boolean isEnabled() {
        return model.isEnabled();
    }

    AgentCursorMotionModel model() { return model; }

    Canvas canvasNode() { return canvas; }

    boolean isTimerRunning() { return timerRunning; }

    void runPendingFrameOnFx() {
        renderFrameOnFx();
    }

    private void requestRender() {
        final long token = renderEpoch.get();
        if (!model.isEnabled()) return;
        postSafely(() -> {
            if (token != renderEpoch.get() || !model.isEnabled()) return;
            renderFrameOnFx();
        });
    }

    private void postSafely(Runnable task) {
        try {
            poster.post(task);
        } catch (IllegalStateException ignored) {
            // JavaFX Toolkit not initialized yet: model state is already updated; view can render later.
        }
    }

    private void renderFrameOnFx() {
        GraphicsContext gc = canvas.getGraphicsContext2D();
        double w = canvas.getWidth();
        double h = canvas.getHeight();
        gc.clearRect(0.0, 0.0, Math.max(1.0, w), Math.max(1.0, h));
        model.markClearHandled();

        if (!model.isEnabled()) {
            stopTimerOnFx();
            return;
        }

        long now = model.nowMillis();
        model.tick(now);
        if (model.isMappingValid() && w > 0.0 && h > 0.0) {
            drawHints(gc, now);
            drawRings(gc, now);
            drawCursor(gc, now);
            drawStatusPill(gc, w, h, model.getDisplayLabel(), now);
        }

        stopIdleWakeupOnFx();
        if (model.isActiveAt(now) && model.isEnabled()) {
            startTimerOnFx();
        } else {
            stopTimerOnFx();
            long wakeInMs = model.millisUntilFadeStart(now);
            if (model.isEnabled() && wakeInMs > 0L) scheduleIdleWakeupOnFx(wakeInMs);
        }
    }

    /** 复用同一个单次 PauseTransition 调度淡出唤醒；仅 FX 线程调用。 */
    void scheduleIdleWakeupOnFx(long delayMs) {
        stopIdleWakeupOnFx();
        if (idleWakeup == null) idleWakeup = new PauseTransition();
        final long token = renderEpoch.get();
        final long seq = idleWakeupSeq;
        idleWakeup.setDuration(Duration.millis(Math.max(1L, delayMs)));
        idleWakeup.setOnFinished(ev -> {
            if (seq != idleWakeupSeq || token != renderEpoch.get()) return;
            if (!model.isEnabled() || !model.isCursorVisible()) return;
            if (model.millisUntilFadeStart(model.nowMillis()) < 0L) return;
            requestRender();
        });
        idleWakeup.play();
    }

    private void stopIdleWakeupOnFx() {
        idleWakeupSeq++;
        if (idleWakeup != null) idleWakeup.stop();
    }

    boolean isIdleWakeupScheduled() {
        return idleWakeup != null && idleWakeup.getStatus() == Animation.Status.RUNNING;
    }

    private void drawHints(GraphicsContext gc, long now) {
        List<AgentCursorMotionModel.Hint> hints = model.getActiveHints(now);
        gc.setLineCap(StrokeLineCap.ROUND);
        for (AgentCursorMotionModel.Hint hint : hints) {
            double hx = model.mapViewX(hint.getXCss());
            double hy = model.mapViewY(hint.getYCss());
            double alpha = hint.alphaAt(now);
            int dir = hint.direction();
            double elapsed = now - hint.getStartMs();
            double phase = (elapsed % 160.0) / 160.0;
            gc.setLineWidth(2.2);
            for (int i = 0; i < 3; i++) {
                double offset = (i * 9.0 + phase * 9.0 - 9.0) * dir;
                double cy = hy + offset;
                double half = 6.5;
                gc.setStroke(Color.web(AgentCursorMotionModel.Accent.BLUE_PURPLE.hex(), alpha * (0.45 + 0.2 * i)));
                gc.beginPath();
                gc.moveTo(hx - half, cy - dir * 4.0);
                gc.lineTo(hx, cy);
                gc.lineTo(hx + half, cy - dir * 4.0);
                gc.stroke();
            }
        }
    }

    private void drawRings(GraphicsContext gc, long now) {
        for (AgentCursorMotionModel.Ring ring : model.getActiveRings(now)) {
            double rx = model.mapViewX(ring.getXCss());
            double ry = model.mapViewY(ring.getYCss());
            for (AgentCursorMotionModel.RippleLayer layer : ring.getLayers()) {
                if (!layer.drawableAt(now)) continue;
                double alpha = layer.alphaAt(now);
                if (alpha <= 0.0) continue;
                double d = layer.diameterAt(now);
                if (layer.isDisc()) {
                    gc.setFill(Color.web(ring.getColorHex(), alpha));
                    gc.fillOval(rx - d * 0.5, ry - d * 0.5, d, d);
                } else {
                    gc.setStroke(Color.web(ring.getColorHex(), alpha));
                    gc.setLineWidth(layer.getLineWidthPx());
                    gc.strokeOval(rx - d * 0.5, ry - d * 0.5, d, d);
                }
            }
        }
    }

    private void drawCursor(GraphicsContext gc, long now) {
        if (!model.isCursorVisible()) return;
        double alpha = model.getCursorAlpha(now);
        if (alpha <= 0.0) return;
        double cx = model.getCurrentViewX(now);
        double cy = model.getCurrentViewY(now);
        if (!isFinite(cx) || !isFinite(cy)) return;

        AgentCursorMotionModel.Accent accent = model.getAccent();
        Color base = Color.web(accent.hex());

        // 小尺寸柔和微光（静态半径 10.5px、呼吸 10.5±2，峰值 alpha 0.16），不再是 44–54px 大发光盘
        double haloR = model.getHaloRadius(now);
        RadialGradient halo = new RadialGradient(0.0, 0.0, 0.0, 0.0, 1.0, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, withAlpha(base, 0.16 * alpha)),
                new Stop(0.55, withAlpha(base, 0.07 * alpha)),
                new Stop(1.0, withAlpha(base, 0.0)));
        gc.setFill(halo);
        gc.fillOval(cx - haloR, cy - haloR, haloR * 2.0, haloR * 2.0);

        double scale = model.getScale(now);
        gc.save();
        gc.translate(cx, cy);
        gc.scale(scale, scale);
        gc.setLineJoin(StrokeLineJoin.ROUND);

        gc.beginPath();
        gc.moveTo(ARROW_X[0], ARROW_Y[0]);
        for (int i = 1; i < ARROW_X.length; i++) gc.lineTo(ARROW_X[i], ARROW_Y[i]);
        gc.closePath();
        gc.setStroke(withAlpha(base, 0.16 * alpha));
        gc.setLineWidth(2.8);
        gc.stroke();

        gc.beginPath();
        gc.moveTo(ARROW_X[0], ARROW_Y[0]);
        for (int i = 1; i < ARROW_X.length; i++) gc.lineTo(ARROW_X[i], ARROW_Y[i]);
        gc.closePath();
        LinearGradient fill = new LinearGradient(0.0, 0.0, 1.0, 1.0, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, withAlpha(Color.web(accent.lightHex()), alpha)),
                new Stop(1.0, withAlpha(base, alpha)));
        gc.setFill(fill);
        gc.fill();
        gc.setStroke(new Color(1.0, 1.0, 1.0, 0.96 * alpha));
        gc.setLineWidth(1.5);
        gc.stroke();
        gc.restore();
    }

    private void drawStatusPill(GraphicsContext gc, double viewW, double viewH, String label, long now) {
        String text = AgentCursorMotionModel.compactPillLabel(label);
        if (text.isEmpty()) return;
        double cx = model.getCurrentViewX(now);
        double cy = model.getCurrentViewY(now);
        double cursorAlpha = model.getCursorAlpha(now);
        if (cursorAlpha <= 0.0 || !isFinite(cx) || !isFinite(cy)) return;
        gc.save();
        gc.setFont(Font.font(11.5));
        double textW = 0.0;
        for (int i = 0; i < text.length(); i++) {
            textW += text.charAt(i) < 128 ? 6.2 : 11.5;
        }
        double pillW = Math.min(220.0, textW + 18.0);
        double pillH = 20.0;
        double px = AgentCursorMotionModel.pillLeftX(cx, viewW, pillW);
        double py = Math.max(4.0, Math.min(Math.max(4.0, viewH - pillH - 4.0), cy - pillH * 0.5));

        gc.setFill(new Color(0.09, 0.11, 0.19, 0.84 * cursorAlpha));
        gc.fillRoundRect(px, py, pillW, pillH, pillH, pillH);
        gc.setStroke(Color.web(model.getColorHex(), 0.6 * cursorAlpha));
        gc.setLineWidth(1.0);
        gc.strokeRoundRect(px, py, pillW, pillH, pillH, pillH);

        gc.beginPath();
        gc.rect(px + 2.0, py, pillW - 4.0, pillH);
        gc.clip();
        gc.setFill(new Color(1.0, 1.0, 1.0, cursorAlpha));
        gc.fillText(text, px + 9.0, py + 14.2);
        gc.restore();
    }

    private void clearCanvasOnFx() {
        GraphicsContext gc = canvas.getGraphicsContext2D();
        gc.clearRect(0.0, 0.0, Math.max(1.0, canvas.getWidth()), Math.max(1.0, canvas.getHeight()));
        model.markClearHandled();
    }

    private void startTimerOnFx() {
        if (timer != null && !timerRunning) {
            timer.start();
            timerRunning = true;
        }
    }

    private void stopTimerOnFx() {
        if (timer != null && timerRunning) timer.stop();
        timerRunning = false;
    }

    private static Color withAlpha(Color c, double a) {
        double alpha = Math.max(0.0, Math.min(1.0, a));
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), alpha);
    }

    private static boolean isFinite(double v) { return !Double.isNaN(v) && !Double.isInfinite(v); }
}
