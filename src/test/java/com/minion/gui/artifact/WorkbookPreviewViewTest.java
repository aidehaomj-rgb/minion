package com.minion.gui.artifact;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableView;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 工作表预览的三态切换（路线图 T07）：表格仍是默认，图表洞察与统计摘要按需建出来；没有数值列时置灰 */
public class WorkbookPreviewViewTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static XlsxPreview.Sheet sheet(String name, boolean numeric) {
        List<List<String>> rows = new ArrayList<List<String>>();
        rows.add(new ArrayList<String>(Arrays.asList("名称", "数量")));
        rows.add(new ArrayList<String>(Arrays.asList("甲", numeric ? "12" : "很多")));
        rows.add(new ArrayList<String>(Arrays.asList("乙", numeric ? "7" : "少许")));
        return new XlsxPreview.Sheet(name, rows, false);
    }

    private static TabPane tabs(WorkbookPreviewView view) {
        try {
            Field field = WorkbookPreviewView.class.getDeclaredField("tabs");
            field.setAccessible(true);
            return (TabPane) field.get(view);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static WorkbookPreviewView.SheetPane pane(TabPane tabs, int index) {
        return (WorkbookPreviewView.SheetPane) tabs.getTabs().get(index).getContent();
    }

    private static ToggleButton mode(WorkbookPreviewView.SheetPane pane, String text) {
        for (Node node : ((HBox) pane.getChildren().get(0)).getChildren())
            if (node instanceof ToggleButton && text.equals(((ToggleButton) node).getText())) return (ToggleButton) node;
        throw new AssertionError("没有按钮 " + text);
    }

    @Test public void everySheetKeepsItsOwnTabAndOpensOnTheTable() throws Exception {
        WorkbookPreviewView[] view = new WorkbookPreviewView[1];
        fx(() -> {
            view[0] = new WorkbookPreviewView(Arrays.asList(sheet("汇总", true), sheet("说明", false)));
            TabPane tabs = tabs(view[0]);
            assertEquals(2, tabs.getTabs().size());
            assertEquals("汇总", tabs.getTabs().get(0).getText());
            WorkbookPreviewView.SheetPane summary = pane(tabs, 0), notes = pane(tabs, 1);
            assertEquals("table", summary.currentView());
            StackPane body = (StackPane) summary.getChildren().get(1);
            assertEquals(1, body.getChildren().size());
            assertTrue(body.getChildren().get(0) instanceof TableView);
            @SuppressWarnings("unchecked")
            TableView<javafx.collections.ObservableList<String>> grid =
                    (TableView<javafx.collections.ObservableList<String>>) (TableView<?>) body.getChildren().get(0);
            assertEquals("表头是数据的第一行（这里只是照搬单元格）", "名称", grid.getItems().get(0).get(0));
            assertEquals(3, grid.getItems().size());
            assertEquals("没有数值列的工作表：两个按钮都置灰", true, mode(notes, "图表洞察").isDisable());
            assertTrue(mode(notes, "统计摘要").isDisable());
            assertFalse(mode(summary, "图表洞察").isDisable());
        });
    }

    @Test public void chartAndSummaryViewsAreBuiltOnDemandAndCached() throws Exception {
        WorkbookPreviewView[] view = new WorkbookPreviewView[1];
        fx(() -> {
            view[0] = new WorkbookPreviewView(Arrays.asList(sheet("汇总", true)));
            WorkbookPreviewView.SheetPane pane = pane(tabs(view[0]), 0);
            StackPane body = (StackPane) pane.getChildren().get(1);
            Node table = body.getChildren().get(0);
            mode(pane, "图表洞察").fire();
            assertEquals("chart", pane.currentView());
            assertTrue(body.getChildren().get(0) instanceof ChartInsightView);
            Node chart = body.getChildren().get(0);
            mode(pane, "统计摘要").fire();
            assertEquals("stats", pane.currentView());
            TableView<?> stats = (TableView<?>) body.getChildren().get(0);
            assertEquals("每个数值列一行", 1, stats.getItems().size());
            Node summary = body.getChildren().get(0);
            mode(pane, "图表洞察").fire();
            assertSame("切回去不重建", chart, body.getChildren().get(0));
            mode(pane, "表格").fire();
            assertSame(table, body.getChildren().get(0));
            mode(pane, "统计摘要").fire();
            assertSame("来回切换后统计视图仍是同一个", summary, body.getChildren().get(0));
        });
    }

    @Test public void theWorkbookLaysOutWithAChartInside() throws Exception {
        fx(() -> {
            WorkbookPreviewView view = new WorkbookPreviewView(Arrays.asList(sheet("汇总", true)));
            VBox holder = new VBox(view);
            holder.getStyleClass().addAll("minion-workbench", "artifact-workspace", "theme-obsidian");
            StackPane root = new StackPane(holder);
            Scene scene = new Scene(root, 820, 520);
            scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
            WorkbookPreviewView.SheetPane pane = pane(tabs(view), 0);
            mode(pane, "图表洞察").fire();
            root.applyCss();
            root.layout();
            ChartInsightView insight = (ChartInsightView) ((StackPane) pane.getChildren().get(1)).getChildren().get(0);
            assertTrue(insight.chart().getWidth() > 100);
            assertTrue(insight.chart().getHeight() > 100);
        });
    }
}
