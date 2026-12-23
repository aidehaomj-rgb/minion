package com.minion.gui.mark;

import com.minion.core.config.Config;
import com.minion.gui.theme.UiMetrics;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.scene.shape.SVGPath;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.shape.StrokeLineJoin;

/**
 * 会话/工具状态标记（UI 2.0）：固定 12×12 布局槽位、纯静态矢量自绘、无光晕无呼吸动画。
 * IDLE 与未知 kind 保留 12×12 槽位但清空图形、不占用 Tab 焦点；颜色由 modern.css 的 -wb-mark-* 令牌驱动。
 */
public class StatusMarkView extends Pane {

    public static final String WAIT_CONFIRM = "WAIT_CONFIRM";
    public static final String RUNNING = "RUNNING";
    public static final String FAILED = "FAILED";
    public static final String PAUSED = "PAUSED";
    public static final String COMPLETED_UNREAD = "COMPLETED_UNREAD";
    public static final String COMPLETED_READ = "COMPLETED_READ";
    public static final String IDLE = "IDLE";

    private static final String[] MARK_KIND_CLASSES = {
            "v2-mark-wait", "v2-mark-running", "v2-mark-failed", "v2-mark-paused",
            "v2-mark-completed-unread", "v2-mark-completed-read", "v2-mark-idle"
    };

    private static final String CHECK_PATH = "M 2.4 6.0 L 4.9 8.3 L 9.6 3.2";
    private static final String CROSS_PATH = "M 2.5 2.5 L 9.5 9.5 M 9.5 2.5 L 2.5 9.5";

    private static final Color DEFAULT_WAIT = Color.web("#FFB469");
    private static final Color DEFAULT_RUNNING = Color.web("#90BDFF");
    private static final Color DEFAULT_FAILED = Color.web("#FF9FAD");
    private static final Color DEFAULT_PAUSED = Color.web("#D7DFEF");
    private static final Color DEFAULT_COMPLETED = Color.web("#79E5AB");
    private static final Color DEFAULT_COMPLETED_READ = Color.web("#5B9F81");

    private String kind = IDLE;
    private Tooltip tooltip;

    public StatusMarkView() {
        this(IDLE);
    }

    public StatusMarkView(String kind) {
        setPadding(Insets.EMPTY);
        setManaged(true);
        setFocusTraversable(false);
        setMouseTransparent(false);
        setEffect(null);
        getStyleClass().add("v2-status-mark");
        double size = UiMetrics.MARK_SIZE;
        setMinWidth(size);
        setPrefWidth(size);
        setMaxWidth(size);
        setMinHeight(size);
        setPrefHeight(size);
        setMaxHeight(size);
        setMark(kind);
    }

    public String getKind() {
        return kind;
    }

    public Tooltip getTooltip() {
        return tooltip;
    }

    public void setMark(String kind) {
        String normalized = normalize(kind);
        setMark(normalized, defaultAccessibleText(normalized), defaultTooltipText(normalized));
    }

    public void setMark(String kind, String accessibleText, String tooltipText) {
        String normalized = normalize(kind);
        this.kind = normalized;
        getStyleClass().removeAll(MARK_KIND_CLASSES);
        getStyleClass().add(kindClass(normalized));

        // 先移除旧图形子节点，避免切换时叠图或泄漏旧引用
        getChildren().clear();
        addShapes(normalized);

        setManaged(true);
        setFocusTraversable(false);
        setEffect(null);
        setAccessibleText(accessibleText);
        updateTooltip(tooltipText);
    }

    /** ui.sessionMark.completedRead=hide 时展示层可收起已读完成勾（默认 dim 保留）。 */
    public static boolean isCompletedReadHidden(Config config) {
        if (config == null) return false;
        try {
            String value = config.get("ui.sessionMark.completedRead", "dim");
            return value != null && "hide".equalsIgnoreCase(value.trim());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** kind 归一化：只认 7 个已知值（忽略大小写与首尾空白），其余一律归 IDLE。 */
    public static String normalize(String raw) {
        if (raw == null) return IDLE;
        String value = raw.trim();
        if (value.equalsIgnoreCase(WAIT_CONFIRM)) return WAIT_CONFIRM;
        if (value.equalsIgnoreCase(RUNNING)) return RUNNING;
        if (value.equalsIgnoreCase(FAILED)) return FAILED;
        if (value.equalsIgnoreCase(PAUSED)) return PAUSED;
        if (value.equalsIgnoreCase(COMPLETED_UNREAD)) return COMPLETED_UNREAD;
        if (value.equalsIgnoreCase(COMPLETED_READ)) return COMPLETED_READ;
        return IDLE;
    }

    private void addShapes(String kind) {
        switch (kind) {
            case WAIT_CONFIRM: {
                Circle ring = new Circle(6, 6, 4);
                ring.setFill(Color.TRANSPARENT);
                ring.setStroke(DEFAULT_WAIT);
                ring.setStrokeWidth(2);
                addShape(ring);
                break;
            }
            case RUNNING: {
                Circle dot = new Circle(6, 6, 4);
                dot.setFill(DEFAULT_RUNNING);
                dot.setStroke(null);
                dot.setStrokeWidth(0);
                addShape(dot);
                break;
            }
            case FAILED: {
                addShape(openPath(CROSS_PATH, DEFAULT_FAILED, 2));
                break;
            }
            case PAUSED: {
                // 两条 2×10 竖线、间隔 3，总宽 7 居中于 12×12 槽位（左右各留 2.5）
                addShape(bar(2.5));
                addShape(bar(7.5));
                break;
            }
            case COMPLETED_UNREAD:
                addShape(openPath(CHECK_PATH, DEFAULT_COMPLETED, 2));
                break;
            case COMPLETED_READ:
                addShape(openPath(CHECK_PATH, DEFAULT_COMPLETED_READ, 1.8));
                break;
            default:
                break;
        }
    }

    private void addShape(Node shape) {
        shape.setManaged(false);
        shape.setMouseTransparent(true);
        shape.setFocusTraversable(false);
        shape.setEffect(null);
        shape.getStyleClass().add("v2-mark-shape");
        getChildren().add(shape);
    }

    private static Rectangle bar(double x) {
        Rectangle r = new Rectangle(x, 1, 2, 10);
        r.setFill(DEFAULT_PAUSED);
        r.setStroke(null);
        r.setStrokeWidth(0);
        return r;
    }

    private static SVGPath openPath(String content, Color color, double strokeWidth) {
        SVGPath path = new SVGPath();
        path.setContent(content);
        path.setFill(null);
        path.setStroke(color);
        path.setStrokeWidth(strokeWidth);
        path.setStrokeLineCap(StrokeLineCap.ROUND);
        path.setStrokeLineJoin(StrokeLineJoin.ROUND);
        return path;
    }

    private static String kindClass(String kind) {
        switch (kind) {
            case WAIT_CONFIRM: return "v2-mark-wait";
            case RUNNING: return "v2-mark-running";
            case FAILED: return "v2-mark-failed";
            case PAUSED: return "v2-mark-paused";
            case COMPLETED_UNREAD: return "v2-mark-completed-unread";
            case COMPLETED_READ: return "v2-mark-completed-read";
            default: return "v2-mark-idle";
        }
    }

    private static String defaultAccessibleText(String kind) {
        switch (kind) {
            case WAIT_CONFIRM: return "待确认";
            case RUNNING: return "运行中";
            case FAILED: return "失败";
            case PAUSED: return "已暂停";
            case COMPLETED_UNREAD: return "已完成";
            case COMPLETED_READ: return "已完成";
            default: return null;
        }
    }

    private static String defaultTooltipText(String kind) {
        return defaultAccessibleText(kind);
    }

    private void updateTooltip(String tooltipText) {
        if (tooltipText == null) {
            if (tooltip != null) Tooltip.uninstall(this, tooltip);
            tooltip = null;
            return;
        }
        if (tooltip == null) {
            tooltip = new Tooltip(tooltipText);
            Tooltip.install(this, tooltip);
        } else {
            tooltip.setText(tooltipText);
        }
    }
}
