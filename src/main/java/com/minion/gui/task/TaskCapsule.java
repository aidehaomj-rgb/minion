package com.minion.gui.task;

import com.minion.gui.Motion;
import com.minion.gui.theme.UiStyle;
import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Path;
import javafx.scene.shape.Shape;
import javafx.scene.shape.StrokeLineCap;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 03 任务摘要胶囊（任务动态岛）：收起为单行胶囊，点击横向先展开再揭示步骤明细。
 *
 * <p>纯视图组件：收起/展开不影响任务继续运行；「停止」只在用户点击时回调 {@code onStop}。
 * 默认内联样式保证未加载 modern.css 时也可读；样式类 {@code v2-task-capsule} 供主题样式表覆盖。</p>
 */
public class TaskCapsule extends StackPane {

    public static final double DEFAULT_MIN_WIDTH = 180;
    public static final double DEFAULT_EXPANDED_WIDTH = 308;
    public static final double COLLAPSED_HEIGHT = 32;
    public static final long EXPAND_DURATION_MS = 200;
    public static final long EXPAND_HEIGHT_DELAY_MS = 80;
    public static final long COLLAPSE_DURATION_MS = 140;
    public static final int MAX_VISIBLE_STEPS = 5;

    /** 步骤数据：status 支持 "done"、"running"、"pending"、"failed"，其他字符串按 pending 图形展示。 */
    public static class Step {
        public String title;
        public String status;

        public Step() { }

        public Step(String title, String status) {
            this.title = title;
            this.status = status;
        }
    }

    private String summaryTitle = "";
    private int doneCount;
    private int totalCount;
    private long baseElapsedSeconds;
    private long elapsedBaseMillis = System.currentTimeMillis();
    private List<Step> steps = new ArrayList<Step>();
    private Boolean activeOverride;

    private volatile boolean expanded;
    private boolean animated = true;
    private volatile boolean decorativeMotionAllowed = true;
    private volatile boolean taskRunning = true;
    private volatile boolean clockPaused;
    private volatile boolean disposed;
    private double expandedWidth = DEFAULT_EXPANDED_WIDTH;
    private Runnable onOpenDetail;
    private Runnable onStop;

    private final VBox rootBox = new VBox(4);
    private final HBox headerRow = new HBox(8);
    private final StackPane statusIconSlot = new StackPane();
    private final Label titleLabel = new Label();
    private final Label progressLabel = new Label();
    private final Label timeLabel = new Label();
    private final Path chevron = new Path();
    private final VBox detailsBox = new VBox(6);
    private final ProgressBar progressBar = new ProgressBar(0);
    private final VBox stepsBox = new VBox(3);
    private final HBox buttonRow = new HBox(8);
    private final Button detailButton = new Button("详情");
    private final Button stopButton = new Button("停止");

    private Timeline expandCollapseTimeline;
    private Timeline clockTimeline;
    private final ChangeListener<Boolean> visibleListener;

    public TaskCapsule() {
        getStyleClass().add("v2-task-capsule");
        if (!UiStyle.isModern()) {
            setStyle("-fx-background-color: #232B36; -fx-background-radius: 16;"
                    + " -fx-border-color: #394454; -fx-border-width: 1; -fx-border-radius: 16;");
        }
        setAlignment(Pos.TOP_LEFT);
        setMinWidth(DEFAULT_MIN_WIDTH);
        setMaxWidth(DEFAULT_EXPANDED_WIDTH);
        setPrefWidth(Region.USE_COMPUTED_SIZE);
        setPrefHeight(COLLAPSED_HEIGHT);

        javafx.scene.shape.Rectangle clipRect = new javafx.scene.shape.Rectangle();
        clipRect.setArcWidth(32);
        clipRect.setArcHeight(32);
        clipRect.widthProperty().bind(widthProperty());
        clipRect.heightProperty().bind(heightProperty());
        setClip(clipRect);

        rootBox.setPadding(new Insets(4, 12, 6, 12));
        rootBox.setFillWidth(true);

        headerRow.setAlignment(Pos.CENTER_LEFT);
        headerRow.setMinHeight(22);
        headerRow.setMaxHeight(22);
        headerRow.setCursor(Cursor.HAND);
        statusIconSlot.setMinSize(16, 16);
        statusIconSlot.setPrefSize(16, 16);
        statusIconSlot.setMaxSize(16, 16);
        statusIconSlot.getChildren().add(statusDot("#67DFD4", "v2-capsule-icon-running"));

        titleLabel.getStyleClass().add("v2-capsule-title");
        if (!UiStyle.isModern()) titleLabel.setStyle("-fx-text-fill: #E6EDF7; -fx-font-size: 12px;");
        titleLabel.setMaxWidth(Region.USE_COMPUTED_SIZE);
        HBox.setHgrow(titleLabel, Priority.ALWAYS);

        progressLabel.getStyleClass().add("v2-capsule-progress-text");
        if (!UiStyle.isModern()) progressLabel.setStyle("-fx-text-fill: #A9B6C8; -fx-font-size: 11.5px; -fx-font-family: 'Consolas', 'Monospace';");
        progressLabel.setMinWidth(Region.USE_PREF_SIZE);
        progressLabel.setText("0/0");

        timeLabel.getStyleClass().add("v2-capsule-time");
        if (!UiStyle.isModern()) timeLabel.setStyle("-fx-text-fill: #A9B6C8; -fx-font-size: 11.5px; -fx-font-family: 'Consolas', 'Monospace';");
        timeLabel.setMinWidth(46);
        timeLabel.setPrefWidth(46);
        timeLabel.setMaxWidth(46);
        timeLabel.setAlignment(Pos.CENTER_RIGHT);
        timeLabel.setText("00:00");

        javafx.scene.shape.MoveTo chevronMove = new javafx.scene.shape.MoveTo(-3, -4);
        javafx.scene.shape.LineTo chevronLine1 = new javafx.scene.shape.LineTo(1, 0);
        javafx.scene.shape.LineTo chevronLine2 = new javafx.scene.shape.LineTo(-3, 4);
        chevron.getElements().addAll(chevronMove, chevronLine1, chevronLine2);
        chevron.getStyleClass().add("v2-capsule-chevron");
        chevron.setStroke(Color.web("#A9B6C8"));
        chevron.setStrokeWidth(1.6);
        chevron.setStrokeLineCap(StrokeLineCap.ROUND);
        chevron.setFill(Color.TRANSPARENT);
        StackPane chevronSlot = new StackPane(chevron);
        chevronSlot.setMinSize(12, 12);
        chevronSlot.setPrefSize(12, 12);
        chevronSlot.setMaxSize(12, 12);

        headerRow.getChildren().addAll(statusIconSlot, titleLabel, progressLabel, timeLabel, chevronSlot);
        headerRow.setOnMouseClicked(this::onHeaderClicked);

        progressBar.setMaxWidth(Double.MAX_VALUE);
        progressBar.setMinHeight(5);
        progressBar.setPrefHeight(5);
        progressBar.setMaxHeight(5);
        if (!UiStyle.isModern()) progressBar.setStyle("-fx-accent: #67DFD4;");
        detailButton.getStyleClass().add("v2-capsule-detail-btn");
        stopButton.getStyleClass().add("v2-capsule-stop-btn");
        if (!UiStyle.isModern()) {
            detailButton.setStyle(buttonStyle("#2E3A4B", "#DCE6F5"));
            stopButton.setStyle(buttonStyle("#3A2B34", "#FF9FAD"));
        }
        detailButton.setOnAction(e -> {
            e.consume();
            Runnable r = onOpenDetail;
            if (r != null) r.run();
        });
        stopButton.setOnAction(e -> {
            e.consume();
            if (!taskRunning || disposed) return;
            Runnable r = onStop;
            if (r != null) r.run();
        });
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        buttonRow.setAlignment(Pos.CENTER_RIGHT);
        buttonRow.getChildren().addAll(spacer, detailButton, stopButton);

        detailsBox.getChildren().addAll(progressBar, stepsBox, buttonRow);
        detailsBox.setPadding(new Insets(4, 0, 0, 0));
        detailsBox.setVisible(false);
        detailsBox.setManaged(false);
        detailsBox.setOnMouseClicked(MouseEvent::consume);

        rootBox.getChildren().addAll(headerRow, detailsBox);
        getChildren().add(rootBox);

        visibleListener = new ChangeListener<Boolean>() {
            @Override public void changed(ObservableValue<? extends Boolean> obs, Boolean ov, Boolean nv) {
                refreshClock();
            }
        };
        visibleProperty().addListener(visibleListener);
        setVisible(false);
        setManaged(false);
    }

    private static String buttonStyle(String bg, String fg) {
        return "-fx-background-color: " + bg + "; -fx-text-fill: " + fg + ";"
                + " -fx-background-radius: 10; -fx-font-size: 11.5px; -fx-padding: 2 10 2 10;";
    }

    private static Circle statusDot(String color, String iconClass) {
        Circle c = new Circle(4, Color.web(color));
        c.getStyleClass().addAll("v2-capsule-status-icon", iconClass);
        return c;
    }

    public void setTaskData(String summaryTitle, int doneCount, int totalCount,
                            long elapsedSeconds, List<Step> steps) {
        setTaskData(summaryTitle, doneCount, totalCount, elapsedSeconds, steps, taskRunning);
    }

    public void setTaskData(final String summaryTitle, final int doneCount, final int totalCount,
                           final long elapsedSeconds, final List<Step> steps, final boolean running) {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                TaskCapsule.this.taskRunning = running;
                TaskCapsule.this.summaryTitle = summaryTitle == null ? "" : summaryTitle;
                TaskCapsule.this.doneCount = Math.max(0, doneCount);
                TaskCapsule.this.totalCount = Math.max(0, totalCount);
                TaskCapsule.this.baseElapsedSeconds = Math.max(0L, elapsedSeconds);
                TaskCapsule.this.elapsedBaseMillis = System.currentTimeMillis();
                List<Step> copy = new ArrayList<Step>();
                if (steps != null) {
                    for (Step s : steps) if (s != null) copy.add(s);
                }
                TaskCapsule.this.steps = copy;
                if (TaskCapsule.this.totalCount > 0 || !copy.isEmpty()) activeOverride = null;

                titleLabel.setText(TaskCapsule.this.summaryTitle);
                titleLabel.setTooltip(TaskCapsule.this.summaryTitle.isEmpty()
                        ? null : new javafx.scene.control.Tooltip(TaskCapsule.this.summaryTitle));
                progressLabel.setText(TaskCapsule.this.doneCount + "/" + TaskCapsule.this.totalCount);
                timeLabel.setText(formatElapsed(TaskCapsule.this.baseElapsedSeconds));
                double p = TaskCapsule.this.totalCount > 0
                        ? Math.min(1.0, TaskCapsule.this.doneCount / (double) TaskCapsule.this.totalCount) : 0;
                progressBar.setProgress(p);
                rebuildStatusIcon();
                rebuildStepRows();
                updateActiveVisibility();
                if (expanded && expandCollapseTimeline == null) applyExpandedLayout();
            }
        });
    }

    /** 区分「会话任务正在运行」与「仅展示未完成的待办步骤」：非运行态隐藏并禁用停止按钮、冻结秒表。 */
    public void setRunning(boolean running) {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                taskRunning = running;
                updateStopButtonState();
                updateActiveVisibility();
            }
        });
    }

    public boolean isTaskRunning() { return taskRunning; }

    public void setClockPaused(boolean paused) {
        clockPaused = paused;
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                if (paused) stopClock();
                else refreshClock();
            }
        });
    }

    public void pauseClock() { setClockPaused(true); }

    public void resumeClock() { setClockPaused(false); }

    public boolean isClockPaused() { return clockPaused; }

    public void setHasActiveTask(boolean hasActiveTask) {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                activeOverride = hasActiveTask;
                updateActiveVisibility();
            }
        });
    }

    public boolean isExpanded() { return expanded; }

    public void setExpanded(boolean expand) {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                boolean changed = expanded != expand;
                if (!changed && expandCollapseTimeline == null) {
                    applyRestingExpansionLayout();
                    return;
                }
                stopExpandCollapseTimeline();
                expanded = expand;
                updateChevron();
                if (!animated || !decorativeMotionAllowed || Motion.reduced()) {
                    applyRestingExpansionLayout();
                    return;
                }
                playExpansionAnimation(expand);
            }
        });
    }

    public void setAnimated(boolean animated) { this.animated = animated; }

    public boolean isAnimated() { return animated; }

    public void setDecorativeMotionAllowed(boolean allowed) {
        this.decorativeMotionAllowed = allowed;
        if (!allowed) {
            runOnFx(new Runnable() {
                @Override public void run() {
                    if (expandCollapseTimeline != null) {
                        stopExpandCollapseTimeline();
                        applyRestingExpansionLayout();
                    }
                }
            });
        }
    }

    public boolean isDecorativeMotionAllowed() { return decorativeMotionAllowed; }

    public void setExpandedWidth(double width) {
        if (width < DEFAULT_MIN_WIDTH) return;
        this.expandedWidth = width;
        setMaxWidth(Math.max(width, DEFAULT_MIN_WIDTH));
        if (expanded && expandCollapseTimeline == null) applyRestingExpansionLayout();
    }

    public double getExpandedWidth() { return expandedWidth; }

    public void setOnOpenDetail(Runnable onOpenDetail) { this.onOpenDetail = onOpenDetail; }

    public void setOnStop(Runnable onStop) { this.onStop = onStop; }

    public void dispose() {
        runOnFx(new Runnable() {
            @Override public void run() {
                if (disposed) return;
                disposed = true;
                stopExpandCollapseTimeline();
                stopClock();
                visibleProperty().removeListener(visibleListener);
            }
        });
    }

    public boolean isClockRunning() {
        return clockTimeline != null && clockTimeline.getStatus() == Animation.Status.RUNNING;
    }

    public static String formatElapsed(long seconds) {
        long s = Math.max(0L, seconds);
        return String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
    }

    // ===== 测试与集成辅助（只读视图入口） =====
    Label progressLabel() { return progressLabel; }
    Label timeLabel() { return timeLabel; }
    Label titleLabel() { return titleLabel; }
    Button detailButton() { return detailButton; }
    Button stopButton() { return stopButton; }
    HBox headerRow() { return headerRow; }
    VBox detailsBox() { return detailsBox; }
    int visibleStepCount() { return stepsBox.getChildren().size(); }

    private void onHeaderClicked(MouseEvent e) {
        e.consume();
        setExpanded(!expanded);
    }

    private void rebuildStatusIcon() {
        statusIconSlot.getChildren().clear();
        boolean anyFailed = false;
        for (Step s : steps) {
            if ("failed".equalsIgnoreCase(s.status)) anyFailed = true;
        }
        if (anyFailed) {
            statusIconSlot.getChildren().add(statusDot("#FF9FAD", "v2-capsule-icon-failed-fill"));
        } else if (totalCount > 0 && doneCount >= totalCount) {
            Path check = new Path();
            check.getElements().addAll(new javafx.scene.shape.MoveTo(-4, 0),
                    new javafx.scene.shape.LineTo(-1, 3), new javafx.scene.shape.LineTo(4, -3));
            check.getStyleClass().addAll("v2-capsule-status-icon", "v2-capsule-icon-done");
            check.setStroke(Color.web("#7BD88F"));
            check.setStrokeWidth(1.8);
            check.setFill(Color.TRANSPARENT);
            check.setStrokeLineCap(StrokeLineCap.ROUND);
            statusIconSlot.getChildren().add(check);
        } else {
            statusIconSlot.getChildren().add(statusDot("#67DFD4", "v2-capsule-icon-running"));
        }
    }

    private void rebuildStepRows() {
        stepsBox.getChildren().clear();
        int n = Math.min(MAX_VISIBLE_STEPS, steps.size());
        for (int i = 0; i < n; i++) {
            Step s = steps.get(i);
            HBox row = new HBox(8);
            row.setAlignment(Pos.CENTER_LEFT);
            StackPane iconSlot = new StackPane();
            iconSlot.setMinSize(14, 14);
            iconSlot.setPrefSize(14, 14);
            iconSlot.setMaxSize(14, 14);
            iconSlot.getChildren().add(stepIcon(s.status));
            Label label = new Label(s.title == null ? "" : s.title);
            label.getStyleClass().addAll("v2-capsule-step-title", "v2-capsule-step-label");
            if (!UiStyle.isModern()) label.setStyle("-fx-font-size: 12px;");
            label.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(label, Priority.ALWAYS);
            row.getChildren().addAll(iconSlot, label);
            stepsBox.getChildren().add(row);
        }
    }

    private static Shape stepIcon(String status) {
        String s = status == null ? "pending" : status.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "done": {
                Path check = new Path();
                check.getElements().addAll(new javafx.scene.shape.MoveTo(-4, 0.5),
                        new javafx.scene.shape.LineTo(-1, 3.5), new javafx.scene.shape.LineTo(4, -3));
                check.getStyleClass().addAll("v2-capsule-step-icon", "v2-capsule-icon-done");
                check.setStroke(Color.web("#7BD88F"));
                check.setStrokeWidth(1.7);
                check.setStrokeLineCap(StrokeLineCap.ROUND);
                check.setFill(Color.TRANSPARENT);
                return check;
            }
            case "running": {
                Circle c = new Circle(3.8, Color.web("#67B8FF"));
                c.getStyleClass().addAll("v2-capsule-step-icon", "v2-capsule-icon-running");
                return c;
            }
            case "failed": {
                Path cross = new Path();
                cross.getElements().addAll(new javafx.scene.shape.MoveTo(-3, -3),
                        new javafx.scene.shape.LineTo(3, 3),
                        new javafx.scene.shape.MoveTo(-3, 3),
                        new javafx.scene.shape.LineTo(3, -3));
                cross.getStyleClass().addAll("v2-capsule-step-icon", "v2-capsule-icon-failed");
                cross.setStroke(Color.web("#FF9FAD"));
                cross.setStrokeWidth(1.7);
                cross.setFill(Color.TRANSPARENT);
                cross.setStrokeLineCap(StrokeLineCap.ROUND);
                return cross;
            }
            case "pending":
            default: {
                Circle ring = new Circle(3.5);
                ring.getStyleClass().addAll("v2-capsule-step-icon", "v2-capsule-icon-pending");
                ring.setFill(Color.TRANSPARENT);
                ring.setStroke(Color.web("#7D8794"));
                ring.setStrokeWidth(1.3);
                return ring;
            }
        }
    }

    private boolean effectiveHasTask() {
        if (activeOverride != null) return activeOverride.booleanValue();
        return totalCount > 0 || !steps.isEmpty();
    }

    private void updateActiveVisibility() {
        boolean show = effectiveHasTask();
        setVisible(show);
        setManaged(show);
        updateStopButtonState();
        if (!show) {
            stopClock();
            applyRestingExpansionLayout();
        } else {
            if (expandCollapseTimeline == null) applyRestingExpansionLayout();
            refreshClock();
        }
    }

    private void updateStopButtonState() {
        boolean stopShown = taskRunning && effectiveHasTask();
        stopButton.setVisible(stopShown);
        stopButton.setManaged(stopShown);
        stopButton.setDisable(!stopShown);
    }

    private void updateChevron() {
        chevron.setScaleX(expanded ? 1 : 1);
        chevron.setRotate(expanded ? 90 : 0);
    }

    private void applyExpandedLayout() {
        if (!expanded) return;
        detailsBox.setVisible(true);
        detailsBox.setManaged(true);
    }

    private double expandedTargetWidth() {
        double cap = getMaxWidth() > 0 ? getMaxWidth() : DEFAULT_EXPANDED_WIDTH;
        return Math.min(expandedWidth, Math.max(DEFAULT_MIN_WIDTH, cap));
    }

    private double collapsedTargetWidth() {
        double natural = headerRow.prefWidth(-1) + 24;
        return Math.max(DEFAULT_MIN_WIDTH, Math.min(expandedTargetWidth(), natural));
    }

    private void applyRestingExpansionLayout() {
        stopExpandCollapseTimeline();
        updateChevron();
        if (expanded) {
            detailsBox.setVisible(true);
            detailsBox.setManaged(true);
            setPrefWidth(expandedTargetWidth());
            setPrefHeight(Region.USE_COMPUTED_SIZE);
        } else {
            detailsBox.setVisible(false);
            detailsBox.setManaged(false);
            setPrefWidth(Region.USE_COMPUTED_SIZE);
            setPrefHeight(COLLAPSED_HEIGHT);
        }
    }

    private void playExpansionAnimation(boolean expand) {
        double startW = currentAnimWidth();
        double startH = currentAnimHeight();
        if (expand) {
            detailsBox.setVisible(true);
            detailsBox.setManaged(true);
        }
        double targetW = expand ? expandedTargetWidth() : collapsedTargetWidth();
        double targetH = COLLAPSED_HEIGHT;
        if (expand) {
            setPrefWidth(targetW);
            targetH = Math.max(COLLAPSED_HEIGHT, rootBox.prefHeight(targetW));
            setPrefWidth(startW);
            setPrefHeight(startH);
        }

        Timeline tl = new Timeline();
        if (expand) {
            tl.getKeyFrames().setAll(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(prefWidthProperty(), startW),
                            new KeyValue(prefHeightProperty(), startH)),
                    new KeyFrame(Duration.millis(EXPAND_HEIGHT_DELAY_MS),
                            new KeyValue(prefHeightProperty(), startH)),
                    new KeyFrame(Duration.millis(140),
                            new KeyValue(prefWidthProperty(), targetW + 4, Interpolator.EASE_OUT)),
                    new KeyFrame(Duration.millis(188),
                            new KeyValue(prefHeightProperty(), targetH + 3, Interpolator.EASE_OUT)),
                    new KeyFrame(Duration.millis(EXPAND_DURATION_MS),
                            new KeyValue(prefWidthProperty(), targetW, Interpolator.EASE_BOTH),
                            new KeyValue(prefHeightProperty(), targetH, Interpolator.EASE_OUT)));
        } else {
            tl.getKeyFrames().setAll(
                    new KeyFrame(Duration.ZERO,
                            new KeyValue(prefWidthProperty(), startW),
                            new KeyValue(prefHeightProperty(), startH)),
                    new KeyFrame(Duration.millis(COLLAPSE_DURATION_MS),
                            new KeyValue(prefWidthProperty(), targetW, Interpolator.EASE_BOTH),
                            new KeyValue(prefHeightProperty(), targetH, Interpolator.EASE_OUT)));
        }
        tl.setOnFinished(e -> {
            expandCollapseTimeline = null;
            applyRestingExpansionLayout();
        });
        expandCollapseTimeline = tl;
        tl.playFromStart();
    }

    private double currentAnimWidth() {
        double w = getPrefWidth();
        if (w > 0 && w != Region.USE_COMPUTED_SIZE) return w;
        double actual = getWidth();
        return actual > 0 ? actual : collapsedTargetWidth();
    }

    private double currentAnimHeight() {
        double h = getPrefHeight();
        if (h > 0 && h != Region.USE_COMPUTED_SIZE) return h;
        double actual = getHeight();
        return actual > 0 ? actual : COLLAPSED_HEIGHT;
    }

    private void stopExpandCollapseTimeline() {
        if (expandCollapseTimeline != null) {
            expandCollapseTimeline.stop();
            expandCollapseTimeline.setOnFinished(null);
            expandCollapseTimeline = null;
        }
    }

    private void refreshClock() {
        if (disposed || clockPaused || !taskRunning || !effectiveHasTask() || !isVisible()
                || (getScene() != null && getScene().getWindow() != null && !getScene().getWindow().isShowing())) {
            stopClock();
            return;
        }
        if (clockTimeline == null) {
            clockTimeline = new Timeline(new KeyFrame(Duration.seconds(1), e -> tickClock()));
            clockTimeline.setCycleCount(Animation.INDEFINITE);
        }
        if (clockTimeline.getStatus() != Animation.Status.RUNNING) clockTimeline.play();
        tickClock();
    }

    private void tickClock() {
        long elapsed = baseElapsedSeconds + Math.max(0L, System.currentTimeMillis() - elapsedBaseMillis) / 1000L;
        timeLabel.setText(formatElapsed(elapsed));
    }

    private void stopClock() {
        if (clockTimeline != null) clockTimeline.stop();
    }

    private static void runOnFx(Runnable action) {
        if (Platform.isFxApplicationThread()) action.run();
        else Platform.runLater(action);
    }
}
