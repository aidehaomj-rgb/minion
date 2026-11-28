package com.minion.gui.input;

import com.minion.core.agent.StatsLine;
import com.minion.gui.Motion;
import com.minion.gui.theme.Theme;
import javafx.animation.AnimationTimer;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.ArcType;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import java.util.ArrayList;
import java.util.List;

/**
 * 上下文环形进度圈（参考 Claude VSCode context 指示器）：
 * Canvas 自绘背景环+进度弧+中心百分比数字；颜色随主题自适应（深色主题亮色系 /
 * 浅色主题深色系）；三段色彩：<50% 蓝绿、50-80% 橙、>80% 红。
 * 悬停显示"上下文大小xk,占比y%,剩余z%自动压缩"，
 * 超 30% 第二行提示"点击立即压缩"；压缩中环体旋转动画。
 */
public class ContextRing extends Canvas {

    /** 可点击压缩阈值：超过 30% 才可点击 */
    public static final double COMPRESS_HINT_PCT = 0.3;

    private static final double SIZE = 24;      // 画布宽（保持原始尺寸）
    private static final double HEIGHT = 38;    // 画布高（保持原始尺寸）
    private static final double CY_RATIO = 0.41; // 圆心垂直位置（原始值）
    private static final double STROKE = 3.5;   // 环线宽（稍加粗但不改外径）
    private static final double R = SIZE / 2 - STROKE / 2 - 0.5;

    // 深色主题配色（亮色系在深底上醒目）
    private static final Color DARK_BG = Color.web("#3a3f4c", 0.6);
    private static final Color DARK_OK = Color.web("#4a9eff");    // <50% 蓝
    private static final Color DARK_WARN = Color.web("#ff9500");  // 50-80% 橙
    private static final Color DARK_HOT = Color.web("#ff4757");   // >80% 红
    private static final Color DARK_TEXT = Color.web("#c8cbd1");

    // 浅色主题配色（深色系在白底上醒目）
    private static final Color LIGHT_BG = Color.web("#c5c9d0", 0.5);
    private static final Color LIGHT_OK = Color.web("#2196f3");
    private static final Color LIGHT_WARN = Color.web("#e65100");
    private static final Color LIGHT_HOT = Color.web("#d32f2f");
    private static final Color LIGHT_TEXT = Color.web("#5f6570");

    private int used;
    private int max;
    private boolean running;
    private boolean compressing;
    private double threshold = 0.8;
    private Runnable onCompress;

    private final Label infoLine = new Label();
    private final Label hintLine = new Label();
    /** 悬停时的上下文构成明细（路线图 T11）：四类构成各占一行、各取一色，末行是合计；文本由宿主在后台估算后设置，环自身不做任何计算 */
    private final Label[] detailLines = {new Label(), new Label(), new Label(), new Label(), new Label()};
    private String breakdownText = "";
    private final AnimationTimer spinner = new AnimationTimer() {
        @Override public void handle(long now) {
            if (!compressing) { stop(); return; }
            repaint(now / 1_000_000);
        }
    };

    public ContextRing() {
        super(SIZE, HEIGHT);
        VBox box = new VBox(3);
        // 提示文字的取色交给样式表（ring-info / ring-hint / ring-part-*）：浅色主题的悬停提示是浅底，
        // 沿用基础主题的浅色字会看不见
        infoLine.getStyleClass().add("ring-info");
        hintLine.getStyleClass().add("ring-hint");
        for (int i = 0; i < detailLines.length; i++) {
            detailLines[i].setStyle("-fx-font-family: \"Consolas\"; -fx-font-size: 12px;");
            detailLines[i].getStyleClass().add(i < detailLines.length - 1 ? "ring-part-" + i : "ring-part-total");
            detailLines[i].setVisible(false);
            detailLines[i].setManaged(false);
        }
        box.getChildren().add(infoLine);
        box.getChildren().add(hintLine);
        box.getChildren().addAll(detailLines);
        // 路线图 T17：上下文浮层里列出固定到上下文的文件与最大的几条工具输出（纯提示；操作入口在成果列表和时间轴的右键菜单）
        pinLine.getStyleClass().add("ring-info");
        pruneLine.getStyleClass().add("ring-hint");
        setPinnedFiles(null);
        setLargestOutputs(null);
        box.getChildren().addAll(pinLine, pruneLine);
        Tooltip tip = new Tooltip();
        tip.setGraphic(box);
        Tooltip.install(this, tip);
        hoverProperty().addListener((obs, ov, nv) -> repaint(-1));
        setOnMouseClicked(e -> {
            if (compressable(compressing, running, pct()) && onCompress != null) onCompress.run();
        });
        repaint(-1);
    }

    public void update(int used, int max, double threshold, boolean running) {
        this.used = used;
        this.max = max;
        this.threshold = threshold;
        this.running = running;
        refreshTooltip();
        repaint(-1);
    }

    public void setRunning(boolean running) {
        this.running = running;
        refreshTooltip();
        repaint(-1);
    }

    public void setCompressing(boolean compressing) {
        this.compressing = compressing;
        refreshTooltip();
        if (compressing && !Motion.reduced()) {
            spinner.start();
        } else {
            spinner.stop();
            repaint(-1);
        }
    }

    public void setOnCompress(Runnable onCompress) { this.onCompress = onCompress; }

    /** 设置或清除悬停明细（null/空串=清除）；环的大小与外观不变。按行拆给各明细行，超过 5 行的部分并进最后一行 */
    public void setBreakdown(String text) {
        boolean show = text != null && !text.trim().isEmpty();
        breakdownText = show ? text : "";
        String[] lines = show ? text.split("\n", detailLines.length) : new String[0];
        for (int i = 0; i < detailLines.length; i++) {
            boolean line = i < lines.length;
            detailLines[i].setText(line ? lines[i] : "");
            detailLines[i].setVisible(line);
            detailLines[i].setManaged(line);
        }
    }

    /** 当前明细文本（测试用）；没有为空串 */
    String breakdown() { return breakdownText; }

    private final Label pinLine = new Label();
    private final Label pruneLine = new Label();

    /** 路线图 T17：浮层里“固定到上下文的文件”一行；空列表时提示怎么固定。 */
    public void setPinnedFiles(java.util.List<String> pinned) {
        pinLine.setText(pinned == null || pinned.isEmpty() ? "固定到上下文：无（成果列表里右键文件，或 /pin <路径>）"
                : "固定到上下文：" + String.join("、", pinned));
    }

    /** 路线图 T17：浮层里“最大的工具输出”一行（{工具名, callId, 字符数}）；空列表时不占行。 */
    public void setLargestOutputs(java.util.List<Object[]> largest) {
        boolean show = largest != null && !largest.isEmpty();
        pruneLine.setText(show ? "最大输出：" + String.join("；", describe(largest)) + "（时间轴里右键工具行可折叠）" : "");
        pruneLine.setVisible(show);
        pruneLine.setManaged(show);
    }

    private static List<String> describe(java.util.List<Object[]> largest) {
        List<String> out = new ArrayList<String>();
        for (Object[] item : largest) out.add(item[0] + " " + item[2] + " 字符");
        return out;
    }

    /** 浮层里“固定”与“最大输出”两行（测试用） */
    Label[] contextItemRows() { return new Label[] {pinLine, pruneLine}; }

    /** 明细的各行（测试用）：前四行是四类构成，最后一行是合计 */
    Label[] breakdownRows() { return detailLines; }

    private double pct() { return max > 0 ? (double) used / max : 0; }

    /** 当前是否浅色主题 */
    private static boolean isLightTheme() {
        String id = Theme.activeId();
        return "light".equals(id) || "paper".equals(id) || "mist".equals(id);
    }

    /** 按占比取进度色（三段：蓝/橙/红；主题自适应亮度） */
    private static Color progressColor(double p, boolean light) {
        if (p >= 0.8) return light ? LIGHT_HOT : DARK_HOT;
        if (p >= 0.5) return light ? LIGHT_WARN : DARK_WARN;
        return light ? LIGHT_OK : DARK_OK;
    }

    private void refreshTooltip() {
        infoLine.setText(formatInfo(used, max, threshold));
        boolean over = pct() > COMPRESS_HINT_PCT;
        if (compressing) {
            hintLine.setText("正在压缩中");
        } else {
            hintLine.setText(over ? (running ? "运行中不可压缩" : "点击立即压缩") : "");
        }
        hintLine.setVisible(over || compressing);
        hintLine.setManaged(over || compressing);
    }

    private void repaint(long nowMs) {
        GraphicsContext gc = getGraphicsContext2D();
        double w = getWidth(), h = getHeight();
        gc.clearRect(0, 0, w, h);
        double cx = w / 2;
        double cy = h * CY_RATIO;
        boolean light = isLightTheme();

        // 背景环（半透明，深浅主题都可见）
        gc.setLineWidth(STROKE);
        gc.setStroke(light ? LIGHT_BG : DARK_BG);
        gc.strokeOval(cx - R, cy - R, 2 * R, 2 * R);

        gc.setLineCap(StrokeLineCap.ROUND);
        if (compressing) {
            double start = nowMs < 0 ? 0 : (nowMs % 1000) / 1000.0 * 360;
            gc.setStroke(light ? LIGHT_WARN : DARK_WARN);
            gc.strokeArc(cx - R, cy - R, 2 * R, 2 * R, start, 300, ArcType.OPEN);
            return;
        }

        double p = pct();
        Color c = progressColor(p, light);
        if (isHover()) c = c.brighter();
        gc.setStroke(c);
        gc.strokeArc(cx - R, cy - R, 2 * R, 2 * R, -90, arcAngle(p), ArcType.OPEN);

        // 中心百分比数字（≥10% 才显示；小号粗体+高对比色）
        int pctInt = (int) Math.round(p * 100);
        if (pctInt >= 10) {
            gc.setFill(light ? LIGHT_TEXT : DARK_TEXT);
            gc.setFont(Font.font("System", FontWeight.BOLD, pctInt >= 100 ? 6.5 : 7.5));
            String text = String.valueOf(pctInt);
            javafx.scene.text.Text t = new javafx.scene.text.Text(text);
            t.setFont(gc.getFont());
            double tw = t.getLayoutBounds().getWidth();
            gc.fillText(text, cx - tw / 2, cy + 2.5);
        }
    }

    static double arcAngle(double pct) {
        double p = pct < 0 ? 0 : pct > 1 ? 1 : pct;
        return p * 360;
    }

    static boolean compressable(boolean compressing, boolean running, double pct) {
        return !compressing && !running && pct > COMPRESS_HINT_PCT;
    }

    static String formatInfo(int used, int max, double threshold) {
        int pct = max > 0 ? (int) Math.round(used * 100.0 / max) : 0;
        int remain = max > 0 ? (int) Math.round(threshold * 100.0 - pct) : 0;
        if (remain < 0) remain = 0;
        return "上下文大小" + StatsLine.formatTokens(used) + ",占比" + pct + "%,剩余" + remain + "%自动压缩";
    }
}
