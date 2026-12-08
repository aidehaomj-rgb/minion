package com.minion.gui.artifact;

import com.minion.core.diff.LineDiff;
import com.minion.core.diff.LineDiff.Row;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.ListView;
import javafx.scene.layout.StackPane;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 统一差异视图（路线图 T08）的装配：行数、统计文案、折叠与展开、高度上限，界面冒烟 */
public class UnifiedDiffViewFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static List<String> numbered(int count, String changed) {
        List<String> out = new ArrayList<String>();
        for (int i = 1; i <= count; i++) out.add(i == 10 ? changed : "l" + i);
        return out;
    }

    private static int skipped(ListView<Row> list) {
        int skipped = 0;
        for (Row row : list.getItems()) if (row.sign == '.') skipped += row.skipped;
        return skipped;
    }

    @Test public void aSmallChangeIsListedLineByLineWithCounts() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView("a\nb\nc\n", "a\nB\nc\nd\n");
            assertEquals(5, view[0].rows().size());
            assertEquals(2, view[0].added());
            assertEquals(1, view[0].removed());
            assertEquals("短对照没有可展开的折叠行", false, view[0].expandButton().isVisible());
            Row change = view[0].rows().get(2);
            assertEquals('+', change.sign);
            assertEquals("B", change.text);
        });
    }

    @Test public void longUnchangedPartsStartFoldedAndTheButtonTogglesThem() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView(numbered(40, "changed"), numbered(40, "CHANGED"));
            assertEquals("折叠后：开头留 3 行 + 折叠行，变更 2 行，结尾 3 行 + 折叠行", 10, view[0].rows().size());
            assertEquals("前 9 行省略 6 行，后 30 行省略 27 行", 6 + 27, skipped(view[0].list()));
            assertTrue(view[0].expandButton().isVisible());
            view[0].expandButton().fire();
            assertEquals("展开后 40 行原样列出，改动的那一行拆成删除 + 新增", 41, view[0].rows().size());
            assertEquals(0, skipped(view[0].list()));
            assertTrue(view[0].expandButton().getText(), view[0].expandButton().getText().startsWith("折叠"));
            view[0].expandButton().fire();
            assertEquals(10, view[0].rows().size());
            assertTrue(view[0].expandButton().getText().startsWith("展开"));
        });
    }

    @Test public void theListHeightFollowsTheVisibleRowsCap() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView("a\nb\nc\nd\ne\n", "a\nb\nC\nd\ne\n", 3);
            assertEquals("只露出 3 行高，其余在列表里滚动", 3 * 21, view[0].list().getPrefHeight(), 0.001);
            assertEquals("4 行未改动 + 改动行拆成的删除与新增", 6, view[0].rows().size());
        });
    }

    @Test public void identicalTextsSaySoAndEmptySidesStillRender() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView("same\n", "same\n");
            assertEquals(0, view[0].added());
            assertEquals(0, view[0].removed());
            view[0] = new UnifiedDiffView("", "new\n");
            assertEquals(1, view[0].added());
            assertEquals('+', view[0].rows().get(0).sign);
        });
    }

    @Test public void cellsCanBeLaidOutWithoutErrorsAndKeepTheirOwnColors() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView(numbered(12, "changed"), numbered(12, "CHANGED"));
            StackPane holder = new StackPane(view[0]);
            holder.getStyleClass().addAll("minion-workbench", "theme-obsidian");
            Scene scene = new Scene(holder, 700, 400);
            scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
            holder.applyCss();
            holder.layout();
            assertTrue(view[0].list().getHeight() > 0);
            assertTrue(view[0].getWidth() > 0);
        });
    }

    // ==================== W14：撑满高度、块级操作、纯文本 ====================

    private static final String TEN = "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\nl9\nl10\n";
    private static final String TEN_CHANGED = "l1\nL2\nl3\nl4\nl5\nnew a\nnew b\nl6\nl7\nl8\nl10\n";

    @Test public void theListCanFillTheAvailableHeightInsteadOfCappingRows() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView("a\nb\nc\nd\ne\n", "a\nb\nc\nd\nE\n", 2);
            assertEquals(2 * 21, view[0].list().getPrefHeight(), 0.001);
            view[0].fillHeight();
            assertEquals(javafx.scene.layout.Region.USE_COMPUTED_SIZE, view[0].list().getPrefHeight(), 0.001);
            assertEquals(javafx.scene.layout.Priority.ALWAYS, javafx.scene.layout.VBox.getVgrow(view[0].list()));
            view[0].expandButton().fire();                       // 重新渲染也不改回定高
            assertEquals(javafx.scene.layout.Region.USE_COMPUTED_SIZE, view[0].list().getPrefHeight(), 0.001);
        });
    }

    @Test public void hunkActionsSitOnTheFirstRowOfEachHunkAndHandOverThatHunk() throws Exception {
        final List<LineDiff.Hunk> got = new ArrayList<LineDiff.Hunk>();
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView(TEN, TEN_CHANGED);
            assertTrue("没设操作就没有链接", view[0].hunks().isEmpty());
            view[0].setHunkAction("回滚此块", got::add);
            assertEquals(java.util.Arrays.asList("-2,1 +2,1", "-6,0 +6,2", "-9,1 +11,0"),
                    java.util.Arrays.asList(String.valueOf(view[0].hunks().get(0)), String.valueOf(view[0].hunks().get(1)),
                            String.valueOf(view[0].hunks().get(2))));
        });
        fx(() -> {
            StackPane holder = new StackPane(view[0]);
            holder.getStyleClass().addAll("minion-workbench", "theme-obsidian");
            Scene scene = new Scene(holder, 700, 600);
            scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
            holder.applyCss();
            holder.layout();
            List<javafx.scene.control.Hyperlink> links = new ArrayList<javafx.scene.control.Hyperlink>();
            for (javafx.scene.Node node : view[0].list().lookupAll(".diff-hunk-action"))
                if (node instanceof javafx.scene.control.Hyperlink) links.add((javafx.scene.control.Hyperlink) node);
            assertEquals("5 行变更行、3 个块：链接只挂在每块的第一行", 3, links.size());
            List<String> rows = new ArrayList<String>();
            for (javafx.scene.control.Hyperlink link : links) {
                assertEquals("回滚此块", link.getText());
                rows.add(codeTextOf(link.getParent()));
                link.fire();
            }
            java.util.Collections.sort(rows);
            assertEquals("链接所在的行：被改的那行、新增的第一行、被删的那行", java.util.Arrays.asList("l2", "l9", "new a"), rows);
            assertEquals(3, got.size());
            assertEquals(String.valueOf(view[0].hunks()), String.valueOf(got));
        });
    }

    /** 这一行里的代码文字（行号与标记不算）：把对照文字节点拼起来 */
    private static String codeTextOf(javafx.scene.Node row) {
        StringBuilder out = new StringBuilder();
        for (javafx.scene.Node part : ((javafx.scene.Parent) row).getChildrenUnmodifiable())
            if (part.getStyleClass().contains("diff-text"))
                for (javafx.scene.Node text : ((javafx.scene.Parent) part).getChildrenUnmodifiable())
                    if (text instanceof javafx.scene.text.Text) out.append(((javafx.scene.text.Text) text).getText());
        return out.toString();
    }

    @Test public void aHunkCutByTheRowLimitGetsNoAction() throws Exception {
        fx(() -> {
            StringBuilder before = new StringBuilder(), after = new StringBuilder();
            for (int i = 0; i < 4000; i++) { before.append("old").append(i).append('\n'); after.append("new").append(i).append('\n'); }
            UnifiedDiffView view = new UnifiedDiffView(before.toString(), after.toString());
            final List<LineDiff.Hunk> got = new ArrayList<LineDiff.Hunk>();
            view.setHunkAction("回滚此块", got::add);
            assertTrue("对照只列了前 3000 行，那段只是块的一部分：不给操作", view.hunks().isEmpty());
            assertEquals("-1,4000 +1,4000", LineDiff.of(before.toString(), after.toString()).hunks.get(0).toString());
        });
    }

    @Test public void plainTextCopiesSignsNumbersAndContent() throws Exception {
        final UnifiedDiffView[] view = new UnifiedDiffView[1];
        fx(() -> {
            view[0] = new UnifiedDiffView(TEN, TEN_CHANGED);
            view[0].expandButton().fire();
            assertTrue(view[0].toPlainText(), view[0].toPlainText().startsWith("  1\t1\tl1\n- 2\t\tl2\n+ \t2\tL2\n  3\t3\tl3\n"));
            StringBuilder twenty = new StringBuilder(), twentyOne = new StringBuilder();
            for (int i = 1; i <= 20; i++) { twenty.append("l").append(i).append('\n'); twentyOne.append("l").append(i).append('\n'); }
            view[0] = new UnifiedDiffView(twenty.toString(), twentyOne + "extra\n");
            assertTrue(view[0].toPlainText(), view[0].toPlainText().contains("… 省略 17 行未改动 …\n"));
            assertTrue(view[0].toPlainText(), view[0].toPlainText().endsWith("  20\t20\tl20\n+ \t21\textra\n"));
        });
    }
}
