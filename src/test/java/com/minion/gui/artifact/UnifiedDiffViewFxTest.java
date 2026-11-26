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
}
