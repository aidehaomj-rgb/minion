package com.minion.gui.chat;

import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 聊天 Markdown 表格列宽回归：首列不得被压成一字竖排，各列按 percentWidth 分配并随可用宽度重排。 */
public class BlockNodeTableLayoutTest {
    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    private static Region cell(GridPane grid, int column, int row) {
        for (Node child : grid.getChildren()) {
            Integer c = GridPane.getColumnIndex(child);
            Integer r = GridPane.getRowIndex(child);
            if ((c == null ? 0 : c) == column && (r == null ? 0 : r) == row) return (Region) child;
        }
        fail("缺少单元格 (" + column + ", " + row + ")");
        return null;
    }

    private static void layoutAt(StackPane holder, GridPane grid, double width) {
        holder.resize(width, 900);
        holder.applyCss();
        holder.layout();
        holder.applyCss();
        holder.layout();
        assertEquals("表格应铺满父容器可用宽度", width, grid.getWidth(), 2.0);
    }

    private static void assertEqualColumns(GridPane grid, int columns, double minShare) {
        assertEquals(columns, grid.getColumnConstraints().size());
        double percentSum = 0;
        for (int c = 0; c < columns; c++) {
            ColumnConstraints cc = grid.getColumnConstraints().get(c);
            assertNotNull(cc);
            assertTrue(cc.getMinWidth() >= 60);
            percentSum += cc.getPercentWidth();
        }
        assertEquals(100.0, percentSum, 0.001);

        Region first = cell(grid, 0, 1);
        Region last = cell(grid, columns - 1, 1);
        double col0 = first.getWidth();
        double colLast = last.getWidth();
        assertTrue("首列不得是一字宽: " + col0, col0 >= 90);
        assertTrue("首列占比过低: " + col0 + "/" + grid.getWidth(), col0 >= minShare * grid.getWidth());
        assertTrue("末列占比异常: " + colLast + "/" + grid.getWidth(), colLast <= (1.0 - minShare * (columns - 1) + 0.05) * grid.getWidth());
        for (int c = 0; c < columns; c++) {
            Region n = cell(grid, c, 1);
            assertEquals("等 percentWidth 列宽应接近", grid.getWidth() / columns, n.getWidth(), 16);
            assertEquals(0, n.getMinWidth(), 0.01);
            assertEquals(Double.MAX_VALUE, n.getMaxWidth(), 0.01);
            assertTrue("单元格文字应横排换行而非一字竖排: row=" + 1 + " col=" + c + " h=" + n.getHeight(),
                    n.getHeight() < 90);
        }
    }

    private static StackPane holderOf(GridPane grid) {
        Pane root = new Pane();
        StackPane holder = new StackPane(grid);
        root.getChildren().add(holder);
        Scene scene = new Scene(root, 1500, 1000);
        scene.getStylesheets().add(Theme.STYLESHEET);
        root.applyCss();
        return holder;
    }

    @Test public void screenshotTwoColumnTableKeepsColumnsReadableAcrossWidths() throws Exception {
        fx(() -> {
            String md = "| 步骤 | 本轮新增内容 |\n"
                    + "|---|---|\n"
                    + "| 门户框架+61应用清单 | menuCache 直读，16 分类 |\n"
                    + "| 刀客导航8入口 | bundle 静态提取真实 URL |\n"
                    + "| 统一配置权限 | 逐项核对，详见说明 |\n";
            List<MarkdownRenderer.Block> blocks = MarkdownRenderer.parse(md);
            GridPane grid = (GridPane) BlockNodeFactory.create(blocks.get(0),
                    null, null, 19, Theme.bodyFamily());
            assertEquals(0, grid.getMinWidth(), 0.01);
            assertEquals(Double.MAX_VALUE, grid.getMaxWidth(), 0.01);
            assertTrue("纯文本单元格走 TextFlow 分支", cell(grid, 0, 1) instanceof javafx.scene.text.TextFlow);
            assertTrue("纯文本单元格无 Hyperlink", BlockNodeFactoryTest.links(cell(grid, 1, 1)).isEmpty());

            StackPane holder = holderOf(grid);
            double lastGridHeight = 0;
            for (double width : new double[]{900, 1200, 560}) {
                layoutAt(holder, grid, width);
                assertEqualColumns(grid, 2, 0.25);
                Region c0 = cell(grid, 0, 1);
                Region c1 = cell(grid, 1, 1);
                assertEquals("等比例两列宽度应近似相等", c1.getWidth(), c0.getWidth(), 8);
                System.out.println(String.format(java.util.Locale.ROOT,
                        "TABLE_WIDTH_METRIC width=%.0f gridW=%.1f col0=%.1f col1=%.1f row1col0H=%.1f gridPrefH=%.1f",
                        width, grid.getWidth(), c0.getWidth(), c1.getWidth(), c0.getHeight(),
                        grid.prefHeight(grid.getWidth())));
                assertTrue("第 1 列宽度不得超过表格 75%", c1.getWidth() <= grid.getWidth() * 0.75);
                lastGridHeight = grid.prefHeight(grid.getWidth());
            }
            assertTrue("窄宽度下高度仍应正常（无竖排十几行）: " + lastGridHeight, lastGridHeight > 0 && lastGridHeight < 240);
            return null;
        });
    }

    @Test public void linkedCellsAndPlainCellsBothUseColumnConstraints() throws Exception {
        fx(() -> {
            String md = "| 入口 | 地址 |\n|---|---|\n"
                    + "| [门户框架+61应用清单](https://example.com/menu) | menuCache 直读，16 分类 |\n"
                    + "| [刀客导航8入口](https://example.com/nav) | bundle 静态提取真实 URL |\n";
            GridPane grid = (GridPane) BlockNodeFactory.create(MarkdownRenderer.parse(md).get(0),
                    null, null, 19, Theme.bodyFamily());
            assertFalse("含链接单元格走 flow(...) 分支", BlockNodeFactoryTest.links(cell(grid, 0, 1)).isEmpty());
            assertTrue(cell(grid, 0, 1) instanceof javafx.scene.text.TextFlow);
            StackPane holder = holderOf(grid);
            for (double width : new double[]{900, 560}) {
                layoutAt(holder, grid, width);
                assertEqualColumns(grid, 2, 0.25);
            }
            return null;
        });
    }

    @Test public void threeAndFiveColumnTablesShareWidthEvenly() throws Exception {
        fx(() -> {
            String md3 = "| 列一 | 列二 | 列三 |\n|---|---|---|\n"
                    + "| 门户框架+61应用清单 | menuCache 直读，16 分类 | bundle 静态提取真实 URL |\n"
                    + "| 刀客导航8入口 | 配置加载说明 | 权限初始化流程 |\n";
            GridPane g3 = (GridPane) BlockNodeFactory.create(MarkdownRenderer.parse(md3).get(0));
            StackPane h3 = holderOf(g3);
            layoutAt(h3, g3, 900);
            assertEqualColumns(g3, 3, 0.25);
            layoutAt(h3, g3, 560);
            assertEqualColumns(g3, 3, 0.25);

            StringBuilder md5 = new StringBuilder("| C1 | C2 | C3 | C4 | C5 |\n|---|---|---|---|---|\n");
            md5.append("| 门户框架清单 | menuCache 直读 | bundle 提取 | 配置核对 | 权限说明 |\n");
            md5.append("| 刀客导航8入口 | 分类缓存 | 静态地址 | 开关状态 | 升级路径 |\n");
            GridPane g5 = (GridPane) BlockNodeFactory.create(MarkdownRenderer.parse(md5.toString()).get(0));
            StackPane h5 = holderOf(g5);
            for (double width : new double[]{1200, 900, 560}) {
                layoutAt(h5, g5, width);
                assertEqualColumns(g5, 5, 0.15);
                for (int c = 0; c < 5; c++) {
                    assertTrue("5 列每列至少 minWidth", cell(g5, c, 1).getWidth() >= 84);
                }
            }
            return null;
        });
    }

    @Test public void rowHeightReflowsWhenAvailableWidthChanges() throws Exception {
        fx(() -> {
            String md = "| 步骤 | 说明 |\n|---|---|\n"
                    + "| 门户框架+61应用清单 | 门户框架菜单缓存直读与十六个业务分类的完整加载流程、权限初始化及静态资源提取说明 |\n"
                    + "| 刀客导航8入口 | 从 bundle 包静态提取真实访问地址并写入本地配置 |\n";
            GridPane grid = (GridPane) BlockNodeFactory.create(MarkdownRenderer.parse(md).get(0));
            StackPane holder = holderOf(grid);
            layoutAt(holder, grid, 560);
            double narrowCellHeight = cell(grid, 1, 1).getHeight();
            double narrowGridHeight = grid.prefHeight(grid.getWidth());
            layoutAt(holder, grid, 1200);
            double wideCellHeight = cell(grid, 1, 1).getHeight();
            double wideGridHeight = grid.prefHeight(grid.getWidth());
            System.out.println(String.format(java.util.Locale.ROOT,
                    "TABLE_REFLOW_METRIC narrow560CellH=%.1f wide1200CellH=%.1f narrowPrefH=%.1f widePrefH=%.1f",
                    narrowCellHeight, wideCellHeight, narrowGridHeight, wideGridHeight));
            assertTrue("宽度变窄时长文本应折成更多行: narrow=" + narrowCellHeight + " wide=" + wideCellHeight,
                    narrowCellHeight > wideCellHeight + 10);
            assertTrue("宽度变宽后表格整体高度应收缩: narrow=" + narrowGridHeight + " wide=" + wideGridHeight,
                    narrowGridHeight > wideGridHeight);
            assertTrue("窄列也不应一字竖排成十几行", narrowCellHeight < 130);
            return null;
        });
    }

    @Test public void tableInsideReplyCardVBoxFillsRichContentWidth() throws Exception {
        fx(() -> {
            TranscriptModel.ReplyBlock reply = new TranscriptModel.ReplyBlock();
            reply.text = "| 步骤 | 本轮新增内容 |\n|---|---|\n"
                    + "| 门户框架+61应用清单 | menuCache 直读，16 分类 |\n"
                    + "| 刀客导航8入口 | bundle 静态提取真实 URL |\n";
            reply.finalized = true;
            ReplyCard card = new ReplyCard(reply);
            card.update(false);
            VBox root = new VBox(card);
            Scene scene = new Scene(root, 900, 600);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            root.resize(900, 600);
            root.applyCss();
            root.layout();
            root.applyCss();
            root.layout();
            assertTrue("回复卡应切到富文本视图", card.isRichShown());
            GridPane grid = (GridPane) card.lookup(".md-table");
            assertNotNull(grid);
            double gridWidth = grid.getWidth();
            assertTrue("表格应铺满回复卡富文本宽度: grid=" + gridWidth + " card=" + card.getWidth(),
                    gridWidth > card.getWidth() - 60 && gridWidth <= card.getWidth());
            assertTrue("富文本视图首列宽度正常: " + cell(grid, 0, 1).getWidth(),
                    cell(grid, 0, 1).getWidth() >= gridWidth * 0.25);
            assertTrue(cell(grid, 0, 1).getHeight() < 90);
            return null;
        });
    }
}
