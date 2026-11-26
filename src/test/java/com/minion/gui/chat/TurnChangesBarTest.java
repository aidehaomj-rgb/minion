package com.minion.gui.chat;

import com.minion.core.checkpoint.TurnChanges.FileChange;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.input.MouseEvent;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 回复下方的「本轮变更」折叠条（路线图 T08）：摘要文案、显隐、展开与点行回调 */
public class TurnChangesBarTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static FileChange change(String path, int added, int removed, boolean existed, boolean later) {
        return new FileChange(path, "C:\\work\\" + path, "cp-1", existed, false, later, later ? "cp-9" : null, added, removed, 1L);
    }

    @Test public void theSummaryCountsFilesAndLines() {
        assertEquals("本轮变更 2 个文件（+14 / −4）", TurnChangesBar.summary(Arrays.asList(
                change("a.txt", 12, 3, true, false), change("b.md", 2, 1, true, false))));
        assertEquals("本轮变更 1 个文件（+12 / −3）", TurnChangesBar.summary(Arrays.asList(change("a.txt", 12, 3, true, false))));
        assertEquals("全是二进制时只报文件数", "本轮变更 1 个文件", TurnChangesBar.summary(Arrays.asList(
                new FileChange("x.bin", "C:\\work\\x.bin", "cp-2", true, true, false, null, 0, 0, 2L))));
    }

    @Test public void theBarIsHiddenWithoutChangesAndExpandsOnDemand() throws Exception {
        TurnChangesBar[] bar = new TurnChangesBar[1];
        fx(() -> {
            bar[0] = new TurnChangesBar();
            assertFalse(bar[0].isVisible());
            bar[0].setChanges(new ArrayList<FileChange>());
            assertFalse("没有变更不占位", bar[0].isVisible());
            bar[0].setChanges(Arrays.asList(change("a.txt", 12, 3, true, false), change("b.md", 2, 1, false, false)));
            assertTrue(bar[0].isVisible());
            Button header = (Button) bar[0].getChildren().get(0);
            assertEquals("▸ 本轮变更 2 个文件（+14 / −4）", header.getText());
            assertEquals("默认折叠，但行已经备好", 2, bar[0].rowCount());
            assertFalse(bar[0].isExpanded());
            header.fire();
            assertTrue(bar[0].isExpanded());
            assertTrue(header.getText().startsWith("▾ "));
            header.fire();
            assertFalse(bar[0].isExpanded());
        });
    }

    @Test public void clickingARowHandsTheChangeToTheHost() throws Exception {
        TurnChangesBar[] bar = new TurnChangesBar[1];
        List<FileChange> opened = new ArrayList<FileChange>();
        FileChange first = change("a.txt", 12, 3, true, false);
        fx(() -> {
            bar[0] = new TurnChangesBar();
            bar[0].setOpener(opened::add);
            bar[0].setChanges(Arrays.asList(first, change("b.md", 2, 1, false, true)));
            HBox row = (HBox) ((javafx.scene.Parent) bar[0].getChildren().get(1)).getChildrenUnmodifiable().get(0);
            row.fireEvent(new MouseEvent(MouseEvent.MOUSE_CLICKED, 2, 2, 2, 2, javafx.scene.input.MouseButton.PRIMARY, 1,
                    false, false, false, false, true, false, false, false, false, true, null));
            assertEquals(Arrays.asList(first), opened);
        });
    }

    @Test public void theBarLaysOutInsideAWorkbenchRoot() throws Exception {
        fx(() -> {
            TurnChangesBar bar = new TurnChangesBar();
            bar.setChanges(Arrays.asList(change("docs/report.md", 40, 6, true, false)));
            StackPane holder = new StackPane(bar);
            holder.getStyleClass().addAll("minion-workbench", "theme-obsidian");
            Scene scene = new Scene(holder, 600, 120);
            scene.getStylesheets().addAll(com.minion.gui.theme.Theme.STYLESHEET, com.minion.gui.theme.Theme.WORKBENCH);
            holder.applyCss();
            holder.layout();
            assertTrue(bar.getHeight() > 0);
        });
    }
}
