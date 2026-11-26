package com.minion.gui.artifact;

import com.minion.gui.artifact.ChartInsight.ChartType;
import com.minion.gui.artifact.ChartInsight.Kpi;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.Toggle;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 只读的多工作表 OOXML 表格预览。每个工作表的工具条上有「表格 | 图表洞察 | 统计摘要」（路线图 T07）：
 * 表格仍是默认；没有数值列的工作表后两项置灰。
 */
public final class WorkbookPreviewView extends BorderPane {
    private final TabPane tabs = new TabPane();

    public WorkbookPreviewView(List<XlsxPreview.Sheet> sheets) {
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        for (XlsxPreview.Sheet sheet : sheets) {
            Tab tab = new Tab(sheet.name, new SheetPane(sheet));
            tabs.getTabs().add(tab);
        }
        setCenter(tabs);
    }

    /** 一个工作表：工具条 + 三种视图（表格 / 图表洞察 / 统计摘要） */
    static final class SheetPane extends VBox {
        private final XlsxPreview.Sheet sheet;
        private final ChartInsight.Table insight;
        private final TableView<ObservableList<String>> table;
        private final StackPane body = new StackPane();
        private final Map<String, Node> views = new HashMap<String, Node>();
        private final ToggleGroup modes = new ToggleGroup();
        private final ToggleButton gridButton = mode("表格", true);
        private final ToggleButton chartButton;
        private final ToggleButton statsButton;

        SheetPane(XlsxPreview.Sheet sheet) {
            this.sheet = sheet;
            insight = ChartInsight.detect(sheet.name, sheet.rows);
            boolean drawable = insight.suggested != null;
            table = table(sheet);
            chartButton = mode("图表洞察", drawable);
            statsButton = mode("统计摘要", drawable);
            if (!drawable) {
                String why = insight.rows.isEmpty() ? "此工作表为空" : "没有可画的数值列";
                chartButton.setTooltip(new javafx.scene.control.Tooltip(why));
                statsButton.setTooltip(new javafx.scene.control.Tooltip(why));
            }
            Label meta = new Label(sheet.truncated
                    ? "已截断为前 200 行、30 列" : "只读表格预览");
            meta.getStyleClass().add("artifact-meta");
            Button copy = new Button("复制 CSV");
            copy.setOnAction(e -> copy(sheet));
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            HBox bar = new HBox(8, gridButton, chartButton, statsButton, meta, spacer, copy);
            bar.setAlignment(Pos.CENTER_LEFT);
            VBox.setVgrow(body, Priority.ALWAYS);
            body.getChildren().add(table);
            getStyleClass().add("workbook-sheet");
            getChildren().addAll(bar, body);
            modes.selectedToggleProperty().addListener((obs, old, selected) -> show(
                    selected == chartButton ? "chart" : selected == statsButton ? "stats" : "table"));
            gridButton.setSelected(true);
        }

        private ToggleButton mode(String text, boolean enabled) {
            ToggleButton button = new ToggleButton(text);
            button.getStyleClass().add("workbook-mode");
            button.setToggleGroup(modes);
            button.setDisable(!enabled);
            return button;
        }

        /** 当前显示的视图名：table / chart / stats（测试与样式诊断用） */
        String currentView() {
            Toggle selected = modes.getSelectedToggle();
            return selected == chartButton ? "chart" : selected == statsButton ? "stats" : "table";
        }

        private void show(String name) {
            Node view = views.get(name);
            if (view == null) {
                view = "chart".equals(name) ? new ChartInsightView(insight) : "stats".equals(name) ? stats(insight) : table;
                views.put(name, view);
            }
            body.getChildren().setAll(view);
        }

        private static TableView<ObservableList<String>> table(XlsxPreview.Sheet sheet) {
            TableView<ObservableList<String>> table = new TableView<ObservableList<String>>();
            ObservableList<ObservableList<String>> rows = FXCollections.observableArrayList();
            int columns = 0;
            for (List<String> row : sheet.rows) {
                columns = Math.max(columns, row.size());
                rows.add(FXCollections.observableArrayList(row));
            }
            columns = Math.min(XlsxPreview.MAX_COLUMNS, Math.max(1, columns));
            for (int column = 0; column < columns; column++) {
                final int index = column;
                TableColumn<ObservableList<String>, String> value =
                        new TableColumn<ObservableList<String>, String>(columnName(column));
                value.setCellValueFactory(data -> new ReadOnlyStringWrapper(
                        index < data.getValue().size() ? data.getValue().get(index) : ""));
                value.setPrefWidth(130);
                table.getColumns().add(value);
            }
            table.setItems(rows);
            table.setColumnResizePolicy(TableView.UNCONSTRAINED_RESIZE_POLICY);
            table.setPlaceholder(new Label("此工作表为空"));
            return table;
        }

        /** 统计摘要：每个数值列一行 */
        private static TableView<Kpi> stats(ChartInsight.Table insight) {
            TableView<Kpi> view = new TableView<Kpi>();
            view.setPlaceholder(new Label("没有数值列"));
            view.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY);
            String[][] columns = {{"数值列", "name"}, {"有效值", "count"}, {"合计", "sum"}, {"均值", "mean"}, {"最小", "min"}, {"最大", "max"}};
            for (final String[] column : columns) {
                TableColumn<Kpi, String> cell = new TableColumn<Kpi, String>(column[0]);
                cell.setCellValueFactory(data -> new ReadOnlyStringWrapper(stat(data.getValue(), column[1])));
                cell.setPrefWidth(110);
                if (!"数值列".equals(column[0])) cell.setStyle("-fx-alignment: center-right;");
                view.getColumns().add(cell);
            }
            view.getItems().setAll(ChartInsight.kpis(insight, insight.numericColumns));
            int lines = Math.max(1, insight.numericColumns.size());
            view.setPrefHeight(36 + 28 * lines);                 // 只占数据行那么高，不铺满整块面板
            view.setMaxHeight(36 + 28 * lines);
            StackPane.setAlignment(view, Pos.TOP_LEFT);
            return view;
        }

        private static String stat(Kpi kpi, String field) {
            if ("name".equals(field)) return kpi.name;
            if ("count".equals(field)) return String.valueOf(kpi.count);
            return ChartInsight.format("sum".equals(field) ? kpi.sum : "mean".equals(field) ? kpi.mean
                    : "min".equals(field) ? kpi.min : kpi.max);
        }

        private static void copy(XlsxPreview.Sheet sheet) {
            StringBuilder csv = new StringBuilder();
            for (List<String> row : sheet.rows) {
                for (int i = 0; i < row.size(); i++) {
                    if (i > 0) csv.append(',');
                    csv.append(escape(row.get(i)));
                }
                csv.append('\n');
            }
            ClipboardContent content = new ClipboardContent();
            content.putString(csv.toString());
            Clipboard.getSystemClipboard().setContent(content);
        }

        private static String escape(String value) {
            String text = value == null ? "" : value;
            return text.indexOf(',') >= 0 || text.indexOf('"') >= 0
                    || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0
                    ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
        }

        private static String columnName(int index) {
            return ChartInsight.columnLetter(index);
        }
    }
}
