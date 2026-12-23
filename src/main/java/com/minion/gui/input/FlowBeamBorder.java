package com.minion.gui.input;

import com.minion.gui.Motion;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.scene.Node;
import javafx.scene.layout.Pane;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Line;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeType;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 05 生成流光：包住输入舱/输入框的非侵入式双束流光边框（蓝青 + 紫粉，相隔 180° 顺时针绕行）。
 *
 * <p>用法：{@code FlowBeamBorder box = new FlowBeamBorder(inputNode);}，把 box 放回 inputNode 原父容器位置。
 * 边框层 {@code mouseTransparent} 且不可聚焦，不影响原有点击、焦点、快捷键与输入法中文输入。</p>
 *
 * <p>规约：默认一圈 3.6s，每 40ms 一步（25fps），尾长占周长 12%；THINKING 持续超过 300ms 才亮双束；
 * IDLE/WAITING/FAILED/BROWSER/reduced 下所有循环时钟停止，{@link #isAnimating()} 为 false；
 * DONE 用 120ms 淡出回 IDLE 后彻底停表；窗口隐藏或 {@link #dispose()} 时释放全部动画。</p>
 */
public class FlowBeamBorder extends StackPane {

    public enum BeamState { IDLE, THINKING, BROWSER, WAITING, FAILED, DONE }

    public static final double DEFAULT_PERIOD_SECONDS = 3.6;
    public static final long DEFAULT_START_DELAY_MS = 300;
    public static final double DEFAULT_ARC_RADIUS = 12;
    public static final double DEFAULT_DONE_FADE_MS = 120;
    private static final double FRAME_MS = 40;
    private static final double TAIL_FRACTION = 0.12;
    private static final int TAIL_SEGMENTS = 24;
    private static final double BEAM_WIDTH = 1.5;
    private static final double INSET = 1.0;

    private static final Color IDLE_BORDER = Color.web("#3A4656");
    private static final Color THINKING_STATIC_BORDER = Color.web("#7C9BFF");
    private static final Color BROWSER_BORDER = Color.web("#4A5568");
    private static final Color WAITING_BORDER = Color.web("#FFD080");
    private static final Color FAILED_BORDER = Color.web("#FF9FAD");
    private static final Color DEFAULT_BEAM_A = Color.web("#67DFD4");
    private static final Color DEFAULT_BEAM_B = Color.web("#C6ADFF");

    private volatile BeamState state = BeamState.IDLE;
    private volatile boolean beamAllowed = true;
    private volatile boolean rotating;
    private boolean disposed;
    private boolean idleBorderVisible = true;
    private double periodSeconds = DEFAULT_PERIOD_SECONDS;
    private long startDelayMs = DEFAULT_START_DELAY_MS;
    private double arcRadius = DEFAULT_ARC_RADIUS;
    private double beamProgress;
    private Color beamColorA = DEFAULT_BEAM_A;
    private Color beamColorB = DEFAULT_BEAM_B;

    private Node content;
    private final Pane borderLayer = new Pane();
    private final Rectangle borderRect = new Rectangle();
    private final Pane beamLayer = new Pane();
    private final List<Line> beamLinesA = new ArrayList<Line>();
    private final List<Line> beamLinesB = new ArrayList<Line>();

    private Timeline rotationTimeline;
    private Timeline startDelayTimeline;
    private Timeline doneFadeTimeline;
    private final ChangeListener<Number> sizeListener;
    private final ChangeListener<Boolean> visibleListener;

    public FlowBeamBorder(Node content) {
        this(content, DEFAULT_START_DELAY_MS, DEFAULT_PERIOD_SECONDS);
    }

    /** 测试/特殊场景可传入更短的启动延迟与周期（delayMs &lt;= 0 表示立即亮束）。 */
    public FlowBeamBorder(Node content, double startDelayMs, double periodSeconds) {
        setMouseTransparent(false);
        setFocusTraversable(false);
        getStyleClass().add("flow-beam-border");
        this.startDelayMs = Math.max(0L, Math.round(startDelayMs));
        this.periodSeconds = periodSeconds > 0 ? periodSeconds : DEFAULT_PERIOD_SECONDS;

        borderLayer.setMouseTransparent(true);
        borderLayer.setPickOnBounds(false);
        borderLayer.setFocusTraversable(false);
        borderRect.getStyleClass().add("v2-beam-border-rect");
        borderRect.setFill(Color.TRANSPARENT);
        borderRect.setStroke(IDLE_BORDER);
        borderRect.setStrokeWidth(1.0);
        borderRect.setStrokeType(StrokeType.INSIDE);
        borderRect.setMouseTransparent(true);
        borderRect.widthProperty().bind(borderLayer.widthProperty());
        borderRect.heightProperty().bind(borderLayer.heightProperty());
        updateArcs();
        borderLayer.getChildren().add(borderRect);

        beamLayer.setMouseTransparent(true);
        beamLayer.setPickOnBounds(false);
        beamLayer.setFocusTraversable(false);
        beamLayer.setVisible(false);
        for (int i = 0; i < TAIL_SEGMENTS; i++) {
            Line a = createBeamLine(beamColorA, i);
            Line b = createBeamLine(beamColorB, i);
            beamLinesA.add(a);
            beamLinesB.add(b);
            beamLayer.getChildren().addAll(a, b);
        }
        borderLayer.getChildren().add(beamLayer);
        getChildren().add(borderLayer);
        if (content != null) setContent(content);

        sizeListener = new ChangeListener<Number>() {
            @Override public void changed(ObservableValue<? extends Number> obs, Number ov, Number nv) {
                updateArcs();
                drawBeams(beamProgress);
            }
        };
        widthProperty().addListener(sizeListener);
        heightProperty().addListener(sizeListener);
        visibleListener = new ChangeListener<Boolean>() {
            @Override public void changed(ObservableValue<? extends Boolean> obs, Boolean ov, Boolean nv) {
                if (Boolean.TRUE.equals(nv)) applyState();
                else stopBeamTimers();
            }
        };
        visibleProperty().addListener(visibleListener);
        applyStaticAppearance();
    }

    private static Line createBeamLine(Color base, int index) {
        Line line = new Line();
        line.setStroke(base);
        line.setStrokeWidth(BEAM_WIDTH);
        line.setStrokeLineCap(StrokeLineCap.ROUND);
        line.setMouseTransparent(true);
        line.setOpacity(segmentOpacity(index));
        return line;
    }

    private static double segmentOpacity(int index) {
        double t = 1.0 - (index / (double) TAIL_SEGMENTS);
        double alpha = 0.08 + 0.90 * t * t;
        return Math.max(0.05, Math.min(0.98, alpha));
    }

    public void setContent(Node node) {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                if (content != null) getChildren().remove(content);
                content = node;
                if (content != null) getChildren().add(0, content);
            }
        });
    }

    public Node getContent() { return content; }

    public BeamState getState() { return state; }

    Rectangle borderRectForTest() { return borderRect; }

    public void setState(BeamState newState) {
        final BeamState target = newState == null ? BeamState.IDLE : newState;
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                state = target;
                applyState();
            }
        });
    }

    public void setBeamAllowed(boolean allowed) {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                beamAllowed = allowed;
                applyState();
            }
        });
    }

    /** 包装已有边框的输入舱时可关闭 IDLE 静态描边，避免与原输入框边框叠成双线；非 IDLE 状态边线照常显示。 */
    public void setIdleBorderVisible(boolean visible) {
        runOnFx(new Runnable() {
            @Override public void run() {
                idleBorderVisible = visible;
                if (!disposed) applyStaticAppearance();
            }
        });
    }

    public boolean isBeamAllowed() { return beamAllowed; }

    public boolean isAnimating() {
        Timeline tl = rotationTimeline;
        return !disposed && rotating && tl != null && tl.getStatus() == Animation.Status.RUNNING;
    }

    /** 测试/诊断：300ms 延迟时钟是否仍在等待。 */
    public boolean isStartDelayPending() {
        Timeline tl = startDelayTimeline;
        return tl != null && tl.getStatus() == Animation.Status.RUNNING;
    }

    public double getPeriodSeconds() { return periodSeconds; }

    public void setPeriodSeconds(double periodSeconds) {
        if (periodSeconds <= 0) return;
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                FlowBeamBorder.this.periodSeconds = periodSeconds;
                drawBeams(beamProgress);
            }
        });
    }

    public long getStartDelayMillis() { return startDelayMs; }

    public void setStartDelayMillis(long startDelayMs) {
        this.startDelayMs = Math.max(0L, startDelayMs);
    }

    public double getArcRadius() { return arcRadius; }

    public void setArcRadius(double arcRadius) {
        this.arcRadius = Math.max(0, arcRadius);
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                updateArcs();
                drawBeams(beamProgress);
            }
        });
    }

    public void setBeamColors(Color colorA, Color colorB) {
        if (colorA == null || colorB == null) return;
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                beamColorA = colorA;
                beamColorB = colorB;
                for (Line l : beamLinesA) l.setStroke(colorA);
                for (Line l : beamLinesB) l.setStroke(colorB);
            }
        });
    }

    /** 幂等释放：停全部 Timeline、移除监听并清空引用；保留 content 子节点不动。 */
    public void dispose() {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                disposed = true;
                stopBeamTimers();
                beamLinesA.clear();
                beamLinesB.clear();
                beamLayer.getChildren().clear();
                widthProperty().removeListener(sizeListener);
                heightProperty().removeListener(sizeListener);
                visibleProperty().removeListener(visibleListener);
            }
        });
    }

    private void applyState() {
        if (disposed) return;
        updateBeamStyleClasses();
        borderRect.setVisible(true);
        boolean reduced = Motion.reduced();
        switch (state) {
            case IDLE:
                stopBeamTimers();
                applyStaticAppearance();
                break;
            case THINKING:
                if (reduced || !beamAllowed || !isVisible()) {
                    stopBeamTimers();
                    applyStaticAppearance();
                } else {
                    doneFadeStop();
                    borderRect.setStroke(THINKING_STATIC_BORDER);
                    borderRect.setStrokeWidth(1.2);
                    borderRect.setOpacity(1.0);
                    if (rotationTimeline != null && rotationTimeline.getStatus() == Animation.Status.RUNNING) return;
                    stopDelayTimer();
                    if (startDelayMs <= 0) {
                        startRotation();
                    } else {
                        beamLayer.setVisible(false);
                        startDelayTimeline = new Timeline(new KeyFrame(Duration.millis(startDelayMs), e -> {
                            stopDelayTimer();
                            if (!disposed && state == BeamState.THINKING && beamAllowed
                                    && !Motion.reduced() && isVisible()) {
                                startRotation();
                            }
                        }));
                        startDelayTimeline.setOnFinished(e -> { });
                        startDelayTimeline.play();
                    }
                }
                break;
            case BROWSER:
                stopBeamTimers();
                applyStaticAppearance();
                break;
            case WAITING:
                stopBeamTimers();
                applyStaticAppearance();
                break;
            case FAILED:
                stopBeamTimers();
                applyStaticAppearance();
                break;
            case DONE:
                stopBeamTimers();
                applyStaticAppearance();
                if (reduced) break;
                borderRect.setOpacity(0.55);
                doneFadeTimeline = new Timeline(
                        new KeyFrame(Duration.ZERO, new javafx.animation.KeyValue(borderRect.opacityProperty(), 0.55)),
                        new KeyFrame(Duration.millis(DEFAULT_DONE_FADE_MS),
                                new javafx.animation.KeyValue(borderRect.opacityProperty(), 1.0)));
                doneFadeTimeline.setOnFinished(e -> doneFadeStop());
                doneFadeTimeline.play();
                break;
            default:
                stopBeamTimers();
                applyStaticAppearance();
                break;
        }
    }

    private void updateBeamStyleClasses() {
        javafx.collections.ObservableList<String> classes = getStyleClass();
        for (int i = classes.size() - 1; i >= 0; i--) {
            String c = classes.get(i);
            if ("v2-beam-active".equals(c) || (c != null && c.startsWith("v2-beam-state-"))) classes.remove(i);
        }
        classes.add("v2-beam-state-" + state.name().toLowerCase(Locale.ROOT));
        if (state != BeamState.IDLE) classes.add("v2-beam-active");
    }

    private void applyStaticAppearance() {
        beamLayer.setVisible(false);
        beamLayer.setOpacity(1.0);
        borderRect.setOpacity(1.0);
        borderRect.setVisible(state != BeamState.IDLE || idleBorderVisible);
        switch (state) {
            case THINKING:
                borderRect.setStroke(beamAllowed ? THINKING_STATIC_BORDER : Color.web("#5F789E"));
                borderRect.setStrokeWidth(1.4);
                break;
            case WAITING:
                borderRect.setStroke(WAITING_BORDER);
                borderRect.setStrokeWidth(1.5);
                break;
            case FAILED:
                borderRect.setStroke(FAILED_BORDER);
                borderRect.setStrokeWidth(1.5);
                break;
            case BROWSER:
                borderRect.setStroke(BROWSER_BORDER);
                borderRect.setStrokeWidth(1.2);
                break;
            case DONE:
            case IDLE:
            default:
                borderRect.setStroke(IDLE_BORDER);
                borderRect.setStrokeWidth(1.0);
                break;
        }
    }

    private void startRotation() {
        stopRotationTimeline();
        beamLayer.setVisible(true);
        beamLayer.setOpacity(1.0);
        drawBeams(beamProgress);
        rotationTimeline = new Timeline(new KeyFrame(Duration.millis(FRAME_MS), e -> {
            beamProgress = (beamProgress + (FRAME_MS / 1000.0) / periodSeconds) % 1.0;
            drawBeams(beamProgress);
        }));
        rotationTimeline.setCycleCount(Animation.INDEFINITE);
        rotating = true;
        rotationTimeline.play();
    }

    private void stopBeamTimers() {
        stopRotationTimeline();
        stopDelayTimer();
        doneFadeStop();
        beamLayer.setVisible(false);
        rotating = false;
    }

    private void stopRotationTimeline() {
        rotating = false;
        if (rotationTimeline != null) {
            rotationTimeline.stop();
            rotationTimeline.setOnFinished(null);
            rotationTimeline = null;
        }
    }

    private void stopDelayTimer() {
        if (startDelayTimeline != null) {
            startDelayTimeline.stop();
            startDelayTimeline.setOnFinished(null);
            startDelayTimeline = null;
        }
    }

    private void doneFadeStop() {
        if (doneFadeTimeline != null) {
            doneFadeTimeline.stop();
            doneFadeTimeline.setOnFinished(null);
            doneFadeTimeline = null;
        }
        borderRect.setOpacity(1.0);
    }

    private void updateArcs() {
        double w = borderRect.getWidth();
        double h = borderRect.getHeight();
        double r = Math.max(0, Math.min(arcRadius, Math.min(w, h) / 2.0));
        borderRect.setArcWidth(r * 2);
        borderRect.setArcHeight(r * 2);
    }

    private void drawBeams(double headProgress) {
        double w = getWidth();
        double h = getHeight();
        if (w <= 2 * INSET || h <= 2 * INSET) return;
        double bw = w - 2 * INSET;
        double bh = h - 2 * INSET;
        double r = Math.max(0, Math.min(arcRadius, Math.min(bw, bh) / 2.0));
        double perimeter = perimeter(bw, bh, r);
        if (perimeter <= 1e-6) return;
        drawOneBeam(beamLinesA, headProgress, perimeter, bw, bh, r);
        drawOneBeam(beamLinesB, (headProgress + 0.5) % 1.0, perimeter, bw, bh, r);
    }

    private static void drawOneBeam(List<Line> lines, double headProgress, double perimeter,
                                    double w, double h, double r) {
        double headDist = headProgress * perimeter;
        double tailLength = perimeter * TAIL_FRACTION;
        for (int i = 0; i < lines.size(); i++) {
            double d0 = headDist - tailLength * (i / (double) TAIL_SEGMENTS);
            double d1 = headDist - tailLength * ((i + 1) / (double) TAIL_SEGMENTS);
            double[] p0 = pointAt(d0, w, h, r, perimeter);
            double[] p1 = pointAt(d1, w, h, r, perimeter);
            Line line = lines.get(i);
            line.setStartX(INSET + p0[0]);
            line.setStartY(INSET + p0[1]);
            line.setEndX(INSET + p1[0]);
            line.setEndY(INSET + p1[1]);
        }
    }

    /** 圆角矩形周长（包内静态纯函数，便于核对几何）。 */
    static double perimeter(double w, double h, double r) {
        double rr = Math.max(0, Math.min(r, Math.min(w, h) / 2.0));
        return 2.0 * Math.max(0, w - 2 * rr) + 2.0 * Math.max(0, h - 2 * rr) + 2.0 * Math.PI * rr;
    }

    /**
     * 圆角矩形上距起点 (r, 0) 顺时针行进 dist 后的坐标（包内静态纯函数）。
     * 支持负 dist 与超周长 dist（自动按周长取模回绕）。
     */
    static double[] pointAt(double dist, double w, double h, double r, double perimeter) {
        double rr = Math.max(0, Math.min(r, Math.min(w, h) / 2.0));
        double per = perimeter > 0 ? perimeter : perimeter(w, h, rr);
        double d = dist % per;
        if (d < 0) d += per;
        double straightH = Math.max(0, w - 2 * rr);
        double straightV = Math.max(0, h - 2 * rr);
        double arc = 0.5 * Math.PI * rr;
        double[] segLengths = { straightH, arc, straightV, arc, straightH, arc, straightV, arc };
        for (int i = 0; i < segLengths.length; i++) {
            if (d <= segLengths[i] || i == segLengths.length - 1) {
                return onSegment(i, d, w, h, rr);
            }
            d -= segLengths[i];
        }
        return new double[] { rr, 0 };
    }

    private static double[] onSegment(int index, double local, double w, double h, double r) {
        switch (index) {
            case 0: return new double[] { r + local, 0 };
            case 1: {
                double theta = -Math.PI / 2.0 + (r > 0 ? local / r : 0);
                return new double[] { (w - r) + r * Math.cos(theta), r + r * Math.sin(theta) };
            }
            case 2: return new double[] { w, r + local };
            case 3: {
                double theta = (r > 0 ? local / r : 0);
                return new double[] { (w - r) + r * Math.cos(theta), (h - r) + r * Math.sin(theta) };
            }
            case 4: return new double[] { (w - r) - local, h };
            case 5: {
                double theta = Math.PI / 2.0 + (r > 0 ? local / r : 0);
                return new double[] { r + r * Math.cos(theta), (h - r) + r * Math.sin(theta) };
            }
            case 6: return new double[] { 0, (h - r) - local };
            case 7:
            default: {
                double theta = Math.PI + (r > 0 ? local / r : 0);
                return new double[] { r + r * Math.cos(theta), r + r * Math.sin(theta) };
            }
        }
    }

    private static void runOnFx(Runnable action) {
        if (Platform.isFxApplicationThread()) action.run();
        else Platform.runLater(action);
    }
}
