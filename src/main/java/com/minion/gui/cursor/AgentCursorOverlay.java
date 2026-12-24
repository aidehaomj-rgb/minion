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

    private static final double[] ARROW_X = {0.0, 0.0, 4.0, 7.0, 9.5, 6.5, 12.0};
    private static final double[] ARROW_Y = {0.0, 16.0, 12.0, 19.0, 18.0, 11.0, 11.0};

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
        this.model.setReducedMotion(com.minion.gui.Motion.reduced());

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
            drawStatusPill(gc, w, model.getDisplayLabel());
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
            double radius = ring.radiusAt(now);
            double alpha = ring.alphaAt(now);
            gc.setFill(Color.web(ring.getColorHex(), alpha * 0.07));
            gc.fillOval(rx - radius, ry - radius, radius * 2.0, radius * 2.0);
            gc.setStroke(Color.web(ring.getColorHex(), alpha * 0.92));
            gc.setLineWidth(2.6 - 1.2 * (1.0 - alpha));
            gc.strokeOval(rx - radius, ry - radius, radius * 2.0, radius * 2.0);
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

        List<AgentCursorMotionModel.TrailPoint> trail = model.getTrail(now);
        for (AgentCursorMotionModel.TrailPoint p : trail) {
            double age = now - p.getTimeMs();
            double life = Math.max(0.0, 1.0 - age / (double) AgentCursorMotionModel.TRAIL_MAX_AGE_MS);
            double tx = model.mapViewX(p.getXCss());
            double ty = model.mapViewY(p.getYCss());
            double r = 2.0 + 3.5 * life;
            gc.setFill(withAlpha(base, 0.28 * life * alpha));
            gc.fillOval(tx - r, ty - r, r * 2.0, r * 2.0);
        }

        double haloR = model.getHaloRadius(now);
        RadialGradient halo = new RadialGradient(0.0, 0.0, 0.0, 0.0, 1.0, true, CycleMethod.NO_CYCLE,
                new Stop(0.0, withAlpha(base, 0.30 * alpha)),
                new Stop(0.55, withAlpha(base, 0.12 * alpha)),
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
        gc.setStroke(withAlpha(base, 0.30 * alpha));
        gc.setLineWidth(5.0);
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
        gc.setStroke(new Color(1.0, 1.0, 1.0, 0.95 * alpha));
        gc.setLineWidth(1.5);
        gc.stroke();
        gc.restore();
    }

    private void drawStatusPill(GraphicsContext gc, double viewW, String text) {
        if (text == null || text.isEmpty()) return;
        gc.save();
        gc.setFont(Font.font(12.0));
        double textW = 0.0;
        for (int i = 0; i < text.length(); i++) {
            textW += text.charAt(i) < 128 ? 6.8 : 12.5;
        }
        double pillW = Math.min(280.0, textW + 32.0);
        double pillH = 24.0;
        double px = Math.max(8.0, (viewW - pillW) * 0.5);
        double py = 10.0;

        gc.setFill(new Color(0.09, 0.11, 0.19, 0.84));
        gc.fillRoundRect(px, py, pillW, pillH, pillH, pillH);
        gc.setStroke(Color.web(model.getColorHex(), 0.75));
        gc.setLineWidth(1.0);
        gc.strokeRoundRect(px, py, pillW, pillH, pillH, pillH);

        gc.setFill(Color.web(model.getColorHex(), 1.0));
        gc.fillOval(px + 9.0, py + 8.0, 8.0, 8.0);

        gc.beginPath();
        gc.rect(px + 20.0, py, pillW - 22.0, pillH);
        gc.clip();
        gc.setFill(Color.WHITE);
        gc.fillText(text, px + 22.0, py + 16.5);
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
