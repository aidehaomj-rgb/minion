package com.minion.gui.artifact;

import com.minion.gui.artifact.ChartInsight.ChartType;
import com.minion.gui.artifact.ChartInsight.Kpi;
import com.minion.gui.artifact.ChartInsight.Table;
import javafx.collections.FXCollections;
import javafx.embed.swing.SwingFXUtils;
import javafx.event.ActionEvent;
import javafx.event.EventHandler;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.SnapshotParameters;
import javafx.scene.chart.BarChart;
import javafx.scene.chart.CategoryAxis;
import javafx.scene.chart.Chart;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.PieChart;
import javafx.scene.chart.StackedAreaChart;
import javafx.scene.chart.XYChart;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Toggle;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.transform.Scale;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import javax.imageio.ImageIO;
import java.io.File;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 表格的图表洞察（路线图 T07）：图型切换、表头开关、分类列与数值列选择、KPI 指标卡、JavaFX 原生图表、导出 PNG。
 * 数据识别全在 {@link ChartInsight}；这里只负责交互与绘制。关闭动画（软件渲染下不给每帧开销），
 * 颜色全部取 -wb-* 令牌（见样式表 chart-insight 一节）。控制行用流式布局，预览面板窄时自动换行。
 */
public final class ChartInsightView extends VBox {

    /** 最多同时画这么多条系列 */
    public static final int MAX_SERIES = 4;

    private final String title;
    private Table table;
    private final ToggleGroup types = new ToggleGroup();
    private final Map<ChartType, ToggleButton> typeButtons = new EnumMap<ChartType, ToggleButton>(ChartType.class);
    private final List<ComboBox<String>> seriesBoxes = new ArrayList<ComboBox<String>>();
    private final HBox kpis = new HBox(10);
    private final StackPane chartHost = new StackPane();
    /** 当前分类列；-1 = 按行号 */
    private int categoryColumn;
    /** 各槽位画的数值列；-1 = 空槽 */
    private final List<Integer> series = new ArrayList<Integer>();
    private boolean syncing;

    public ChartInsightView(Table table) {
        this.table = table;
        this.title = table.title;
        getStyleClass().add("chart-insight");
        setSpacing(10);
        VBox.setVgrow(chartHost, Priority.ALWAYS);
        chartHost.getStyleClass().add("insight-chart");
        chartHost.setMinHeight(260);
        kpis.getStyleClass().add("insight-kpis");
        getChildren().addAll(build(), kpis, chartHost);
    }

    public Table table() { return table; }

    /** 按当前表搭控制行；用户改“首行是不是表头”后整块重来 */
    private FlowPane build() {
        FlowPane controls = new FlowPane(8, 6);
        controls.getStyleClass().add("insight-controls");
        types.getToggles().clear();
        typeButtons.clear();
        for (ChartType type : ChartType.values()) {
            ToggleButton button = new ToggleButton(type.label);
            button.getStyleClass().add("insight-type");
            button.setToggleGroup(types);
            button.setUserData(type);
            button.setDisable(table.seriesColumns().isEmpty());
            typeButtons.put(type, button);
            controls.getChildren().add(button);
        }
        ToggleButton header = new ToggleButton("表头");
        header.getStyleClass().add("insight-type");
        header.setSelected(table.header);
        header.setTooltip(new Tooltip("首行是不是表头。年份这类表头自动认不出来时点一下；误把数据当表头时取消"));
        header.setOnAction(new EventHandler<ActionEvent>() {
            @Override public void handle(ActionEvent e) {
                table = ChartInsight.detect(title, table.source, header.isSelected());
                categoryColumn = table.categoryColumn;
                series.clear();
                seriesBoxes.clear();
                getChildren().set(0, build());
                render();
            }
        });
        controls.getChildren().add(header);

        categoryColumn = table.categoryColumn;
        ComboBox<String> categoryBox = new ComboBox<String>();
        categoryBox.getStyleClass().add("insight-select");
        categoryBox.getItems().setAll("（按行号）");
        for (int column = 0; column < table.width(); column++)
            if (table.types.get(column) == ChartInsight.ColumnType.TEXT || column == table.categoryColumn)
                categoryBox.getItems().add(table.headers.get(column));
        categoryBox.setValue(categoryColumn < 0 ? "（按行号）" : table.headers.get(categoryColumn));
        categoryBox.getSelectionModel().selectedItemProperty().addListener((obs, old, value) -> {
            categoryColumn = value == null || value.startsWith("（") ? -1 : table.headers.indexOf(value);
            render();
        });
        controls.getChildren().add(new Label("分类"));
        controls.getChildren().add(categoryBox);

        List<Integer> candidates = table.seriesColumns();
        controls.getChildren().add(new Label("数值"));
        int slots = Math.min(MAX_SERIES, Math.max(1, candidates.size()));
        for (int slot = 0; slot < slots; slot++) {
            final int index = slot;
            final ComboBox<String> box = new ComboBox<String>();
            box.getStyleClass().add("insight-select");
            box.getItems().add("（不画）");
            for (int column : candidates) box.getItems().add(table.headers.get(column));
            series.add(slot < candidates.size() ? candidates.get(slot) : -1);
            box.setValue(nameOf(series.get(slot)));
            box.getSelectionModel().selectedItemProperty().addListener((obs, old, value) -> slotChanged(index, value));
            seriesBoxes.add(box);
            controls.getChildren().add(box);
        }

        Button export = new Button("导出 PNG");
        export.getStyleClass().add("btn-ghost");
        export.setOnAction(new EventHandler<ActionEvent>() {
            @Override public void handle(ActionEvent e) { exportPng(); }
        });
        controls.getChildren().add(export);

        types.selectedToggleProperty().addListener((obs, old, selected) -> render());
        typeButtons.get(table.suggested == null ? ChartType.BAR : table.suggested).setSelected(true);
        return controls;
    }

    private String nameOf(int column) {
        return column < 0 ? "（不画）" : table.headers.get(column);
    }

    /** 某个槽换了数值列：别的槽位上原来画这一列的，换成这个槽原先画的（互换） */
    private void slotChanged(int slot, String value) {
        if (syncing) return;
        int column = value == null || value.startsWith("（") ? -1 : table.headers.indexOf(value);
        int previous = series.get(slot);
        for (int other = 0; other < series.size(); other++) {
            if (other == slot || series.get(other) != column) continue;
            series.set(other, previous);
            syncing = true;
            try { seriesBoxes.get(other).setValue(nameOf(previous)); } finally { syncing = false; }
        }
        series.set(slot, column);
        render();
    }

    public ChartType selectedType() {
        Toggle selected = types.getSelectedToggle();
        return selected == null ? ChartType.BAR : (ChartType) selected.getUserData();
    }

    /** 当前实际画的数值列（跳过空槽） */
    public List<Integer> activeSeries() {
        List<Integer> out = new ArrayList<Integer>();
        for (int column : series) if (column >= 0) out.add(column);
        return out;
    }

    /** 当前显示的图表；没有可画的数据时中间是一段说明，返回 null */
    public Chart chart() {
        Node node = chartHost.getChildren().isEmpty() ? null : chartHost.getChildren().get(0);
        return node instanceof Chart ? (Chart) node : null;
    }

    private void render() {
        List<Integer> active = activeSeries();
        kpis.getChildren().clear();
        if (active.isEmpty()) {
            chartHost.getChildren().setAll(hint("选一个数值列来画图；这张表没有可画的数值。"));
            return;
        }
        for (Kpi kpi : ChartInsight.kpis(table, active)) kpis.getChildren().add(kpiCard(kpi));
        chartHost.getChildren().setAll(build(selectedType(), active));
    }

    private static Label hint(String text) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.getStyleClass().add("insight-hint");
        StackPane.setAlignment(label, Pos.CENTER);
        return label;
    }

    private static VBox kpiCard(Kpi kpi) {
        VBox card = new VBox(2);
        card.getStyleClass().add("insight-kpi");
        Label name = new Label(kpi.name);
        name.getStyleClass().add("insight-kpi-name");
        Label total = new Label("合计 " + ChartInsight.format(kpi.sum));
        total.getStyleClass().add("insight-kpi-total");
        Label detail = new Label(kpi.count == 0 ? "没有有效数值"
                : "均值 " + ChartInsight.format(kpi.mean) + " · 最小 " + ChartInsight.format(kpi.min) + " · 最大 " + ChartInsight.format(kpi.max));
        detail.getStyleClass().add("insight-kpi-detail");
        card.getChildren().addAll(name, total, detail);
        return card;
    }

    private Chart build(ChartType type, List<Integer> active) {
        if (type == ChartType.PIE) return pie(active.get(0));
        CategoryAxis x = new CategoryAxis();
        NumberAxis y = new NumberAxis();
        x.setAnimated(false);
        y.setAnimated(false);
        x.setLabel(categoryColumn < 0 ? "行号" : table.headers.get(categoryColumn));
        y.setLabel("数值");
        y.setForceZeroInRange(type != ChartType.LINE);
        XYChart<String, Number> chart;
        if (type == ChartType.LINE) chart = new LineChart<String, Number>(x, y);
        else if (type == ChartType.STACKED_AREA) chart = new StackedAreaChart<String, Number>(x, y);
        else chart = new BarChart<String, Number>(x, y);
        chart.setAnimated(false);
        chart.setLegendVisible(active.size() > 1);
        for (int column : active) {
            XYChart.Series<String, Number> series = new XYChart.Series<String, Number>();
            series.setName(table.headers.get(column));
            for (int row = 0; row < table.rows.size(); row++) {
                double value = table.number(row, column);
                if (Double.isNaN(value)) continue;
                series.getData().add(new XYChart.Data<String, Number>(table.category(row), value));
            }
            chart.getData().add(series);
        }
        return chart;
    }

    private PieChart pie(int column) {
        Map<String, Double> totals = new LinkedHashMap<String, Double>();     // 同名分类合并
        for (int row = 0; row < table.rows.size(); row++) {
            double value = table.number(row, column);
            if (Double.isNaN(value)) continue;
            String label = table.category(row);
            totals.put(label, (totals.containsKey(label) ? totals.get(label) : 0) + value);
        }
        List<PieChart.Data> slices = new ArrayList<PieChart.Data>();
        for (Map.Entry<String, Double> entry : totals.entrySet())
            slices.add(new PieChart.Data(entry.getKey(), entry.getValue()));
        PieChart pie = new PieChart(FXCollections.observableArrayList(slices));
        pie.setAnimated(false);
        pie.setLabelLineLength(12);
        pie.setLabelsVisible(true);
        pie.setLegendVisible(true);
        return pie;
    }

    /** 把当前图表按 2 倍分辨率存成 PNG；用户取消或写盘失败返回 false */
    public boolean exportPng() {
        Chart chart = chart();
        if (chart == null) return false;
        FileChooser chooser = new FileChooser();
        chooser.setTitle("导出图表为 PNG");
        String base = table.title == null || table.title.trim().isEmpty() ? "图表" : table.title.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
        chooser.setInitialFileName(base + "-" + selectedType().label + ".png");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG 图片", "*.png"));
        Window owner = getScene() == null ? null : getScene().getWindow();
        File file = chooser.showSaveDialog(owner);
        if (file == null) return false;
        try {
            SnapshotParameters parameters = new SnapshotParameters();
            parameters.setTransform(new Scale(2, 2));
            WritableImage image = chart.snapshot(parameters, null);
            ImageIO.write(SwingFXUtils.fromFXImage(image, null), "png", file);
            return true;
        } catch (Exception failed) {
            return false;
        }
    }
}
