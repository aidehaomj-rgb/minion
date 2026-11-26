package com.minion.gui.artifact;

import com.minion.gui.artifact.ChartInsight.ChartType;
import com.minion.gui.artifact.ChartInsight.Table;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.chart.BarChart;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.PieChart;
import javafx.scene.chart.StackedAreaChart;
import javafx.scene.chart.XYChart;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 图表洞察视图（路线图 T07）的交互：图型切换、表头开关、系列槽互换、KPI 卡，界面冒烟 */
public class ChartInsightViewFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static List<List<String>> sales() {
        List<List<String>> rows = new ArrayList<List<String>>();
        rows.add(new ArrayList<String>(Arrays.asList("大区", "销售额", "利润")));
        String[] regions = {"华东", "华北", "华南", "西南"};
        for (int i = 0; i < regions.length; i++)
            rows.add(new ArrayList<String>(Arrays.asList(regions[i], String.valueOf(100 + i * 30), String.valueOf(10 + i * 3))));
        return rows;
    }

    private static Table table() { return ChartInsight.detect("销售", sales()); }

    private static Pane controls(ChartInsightView view) { return (Pane) view.getChildren().get(0); }

    @SuppressWarnings("unchecked")
    private static List<ComboBox<String>> seriesBoxes(ChartInsightView view) {
        List<ComboBox<String>> out = new ArrayList<ComboBox<String>>();
        for (Node node : controls(view).getChildren())
            if (node instanceof ComboBox && !"（按行号）".equals(((ComboBox<String>) node).getItems().get(0))) out.add((ComboBox<String>) node);
        return out;
    }

    /** 按图型取按钮；传 null 取“表头”开关 */
    private static ToggleButton button(ChartInsightView view, ChartType type) {
        String text = type == null ? "表头" : type.label;
        for (Node node : controls(view).getChildren())
            if (node instanceof ToggleButton && text.equals(((ToggleButton) node).getText())) return (ToggleButton) node;
        throw new AssertionError("没有按钮 " + text);
    }

    @Test public void theViewOpensOnTheSuggestedChartAndSwitchesTypesOnDemand() throws Exception {
        final ChartInsightView[] view = new ChartInsightView[1];
        fx(() -> {
            view[0] = new ChartInsightView(table());
            assertEquals(ChartType.BAR, view[0].selectedType());
            assertTrue(view[0].chart() instanceof BarChart);
            button(view[0], ChartType.LINE).fire();
            assertEquals(ChartType.LINE, view[0].selectedType());
            assertTrue(view[0].chart() instanceof LineChart);
            button(view[0], ChartType.STACKED_AREA).fire();
            assertTrue(view[0].chart() instanceof StackedAreaChart);
            button(view[0], ChartType.PIE).fire();
            assertTrue(view[0].chart() instanceof PieChart);
        });
    }

    @Test public void everyActiveSeriesBecomesOneChartSeriesAndGetsAKpiCard() throws Exception {
        final ChartInsightView[] view = new ChartInsightView[1];
        fx(() -> {
            view[0] = new ChartInsightView(table());
            XYChart<String, Number> chart = (XYChart<String, Number>) view[0].chart();
            assertEquals("销售额、利润两条系列", 2, chart.getData().size());
            assertEquals("每个大区一个数据点", 4, chart.getData().get(0).getData().size());
            assertEquals("华东", chart.getData().get(0).getData().get(0).getXValue());
            assertEquals(100.0, chart.getData().get(0).getData().get(0).getYValue().doubleValue(), 0.0001);
            HBox kpis = (HBox) view[0].getChildren().get(1);
            assertEquals(2, kpis.getChildren().size());
            assertEquals("合计 580", ((Label) ((VBox) kpis.getChildren().get(0)).getChildren().get(1)).getText());
            assertEquals(Arrays.asList(1, 2), view[0].activeSeries());
        });
    }

    @Test public void pickingAColumnAnotherSlotIsUsingSwapsTheTwo() throws Exception {
        final ChartInsightView[] view = new ChartInsightView[1];
        fx(() -> {
            view[0] = new ChartInsightView(table());
            List<ComboBox<String>> boxes = seriesBoxes(view[0]);
            assertEquals(2, boxes.size());
            boxes.get(0).setValue("利润");
            assertEquals("原来画利润的槽换去画销售额", Arrays.asList(2, 1), view[0].activeSeries());
            boxes.get(1).setValue("（不画）");
            assertEquals(Arrays.asList(2), view[0].activeSeries());
            assertEquals(1, ((HBox) view[0].getChildren().get(1)).getChildren().size());
        });
    }

    @Test public void pieSlicesMergeCategoriesWithTheSameName() throws Exception {
        final ChartInsightView[] view = new ChartInsightView[1];
        fx(() -> {
            view[0] = new ChartInsightView(table());
            button(view[0], ChartType.PIE).fire();
            PieChart pie = (PieChart) view[0].chart();
            assertEquals(4, pie.getData().size());
            assertEquals("华东", pie.getData().get(0).getName());
            assertEquals(100.0, pie.getData().get(0).getPieValue(), 0.0001);
            List<List<String>> repeated = new ArrayList<List<String>>();
            repeated.add(new ArrayList<String>(Arrays.asList("大区", "销售额")));
            repeated.add(new ArrayList<String>(Arrays.asList("华东", "10")));
            repeated.add(new ArrayList<String>(Arrays.asList("华东", "5")));
            repeated.add(new ArrayList<String>(Arrays.asList("华北", "20")));
            ChartInsightView merged = new ChartInsightView(ChartInsight.detect("重复分类", repeated));
            button(merged, ChartType.PIE).fire();
            PieChart mergedPie = (PieChart) merged.chart();
            assertEquals("同名分类合成一块", 2, mergedPie.getData().size());
            assertEquals(15.0, mergedPie.getData().get(0).getPieValue(), 0.0001);
        });
    }

    @Test public void theHeaderSwitchLetsTheUserFixAHeaderRowTheDetectorCouldNotRecognise() throws Exception {
        final ChartInsightView[] view = new ChartInsightView[1];
        fx(() -> {
            List<List<String>> rows = new ArrayList<List<String>>();
            rows.add(new ArrayList<String>(Arrays.asList("月份", "2024", "2025")));
            rows.add(new ArrayList<String>(Arrays.asList("1月", "120", "135")));
            rows.add(new ArrayList<String>(Arrays.asList("2月", "132", "141")));
            view[0] = new ChartInsightView(ChartInsight.detect("月度", rows));
            assertFalse("年份表头自动认不出来", view[0].table().header);
            assertEquals(3, view[0].table().rows.size());
            ToggleButton header = button(view[0], null);
            header.fire();
            assertTrue(view[0].table().header);
            assertEquals("表头行成为列名", Arrays.asList("月份", "2024", "2025"), view[0].table().headers);
            assertEquals(2, view[0].table().rows.size());
            XYChart<String, Number> chart = (XYChart<String, Number>) view[0].chart();
            assertEquals("表头行不再被当成数据点", 2, chart.getData().get(0).getData().size());
            assertEquals(120.0, chart.getData().get(0).getData().get(0).getYValue().doubleValue(), 0.0001);
            header.fire();
            assertFalse("再点一下取消", view[0].table().header);
        });
    }

    @Test public void withoutNumericColumnsTheButtonsAreDisabledAndItSaysSo() throws Exception {
        final ChartInsightView[] view = new ChartInsightView[1];
        fx(() -> {
            List<List<String>> rows = new ArrayList<List<String>>();
            rows.add(new ArrayList<String>(Arrays.asList("名称", "说明")));
            rows.add(new ArrayList<String>(Arrays.asList("甲", "完成")));
            view[0] = new ChartInsightView(ChartInsight.detect("备注", rows));
            for (ChartType type : ChartType.values()) assertTrue(button(view[0], type).isDisable());
            assertNull(view[0].chart());
            assertTrue(view[0].activeSeries().isEmpty());
        });
    }

    @Test public void theChartLaysOutInsideAWorkbenchRootInBothKindsOfThemes() throws Exception {
        for (String theme : new String[] {"obsidian", "light"}) {
            final String id = theme;
            fx(() -> {
                ChartInsightView view = new ChartInsightView(table());
                StackPane holder = new StackPane(view);
                holder.getStyleClass().addAll("minion-workbench", "theme-" + id);
                Scene scene = new Scene(holder, 820, 480);
                scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
                holder.applyCss();
                holder.layout();
                assertTrue(view.chart().getWidth() > 100);
                assertTrue(view.chart().getHeight() > 100);
            });
        }
    }
}
