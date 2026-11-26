package com.minion.gui;

import com.minion.core.agent.GeneratedArtifact;
import com.minion.gui.artifact.LocalFileLinks;
import com.minion.gui.artifact.WorkbookPreviewView;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.StackPane;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** CSV 的“表格与图表”入口（路线图 T07）：默认仍是纯文本；解析得出数值列时才出现这个开关，点了走表格与图表视图 */
public class ArtifactPreviewPaneCsvTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static <T> T field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        @SuppressWarnings("unchecked") T value = (T) f.get(owner);
        return value;
    }

    private static void fx(Runnable r) throws Exception {
        new JFXPanel();
        CompletableFuture<Void> done = new CompletableFuture<Void>();
        Platform.runLater(() -> {
            try { r.run(); done.complete(null); }
            catch (Throwable e) { done.completeExceptionally(e); }
        });
        done.get(30, TimeUnit.SECONDS);
    }

    private static void await(Callable<Boolean> check) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            if (check.call()) return;
            Thread.sleep(20);
        }
        fail("preview did not settle");
    }

    @Test public void aTabularCsvGetsTheTableAndChartToggleAndPlainTextDoesNot() throws Exception {
        Path root = temp.newFolder().toPath();
        Path csv = root.resolve("sales.csv"), notes = root.resolve("notes.csv");
        Files.write(csv, "大区,销售额\n华东,128\n华北,96\n".getBytes(StandardCharsets.UTF_8));
        Files.write(notes, "名称,说明\n甲,完成\n乙,进行中\n".getBytes(StandardCharsets.UTF_8));
        GeneratedArtifact item = new GeneratedArtifact();
        item.path = csv.toString();
        item.kind = GeneratedArtifact.DELIVERABLE;
        GeneratedArtifact other = new GeneratedArtifact();
        other.path = notes.toString();
        other.kind = GeneratedArtifact.DELIVERABLE;
        final ArtifactPreviewPane[] pane = {null};
        final LocalFileLinks[] links = {null};
        try {
            fx(() -> {
                links[0] = new LocalFileLinks(() -> root, () -> null, p -> { }, m -> { });
                pane[0] = new ArtifactPreviewPane(() -> { }, links[0]);
                pane[0].setArtifacts(Arrays.asList(item, other));
                pane[0].open(csv.toString());
            });
            await(() -> field(pane[0], "loaded") != null);
            final ToggleButton[] grid = new ToggleButton[1];
            fx(() -> {
                try {
                    grid[0] = field(pane[0], "grid");
                    assertEquals("表格与图表", grid[0].getText());
                    assertTrue("有数值列的 CSV 出现这个开关", grid[0].isVisible());
                    assertFalse("默认仍是纯文本预览，开关不选中", grid[0].isSelected());
                    grid[0].fire();
                    assertTrue(grid[0].isSelected());
                    StackPane workbookHost = field(pane[0], "workbookHost");
                    assertTrue(workbookHost.isVisible());
                    assertTrue(workbookHost.getChildren().get(0) instanceof WorkbookPreviewView);
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            fx(() -> pane[0].open(notes.toString()));
            await(() -> grid[0].isVisible() == false);
            fx(() -> {
                try {
                    assertFalse("没有数值列的 CSV 不出现这个开关", grid[0].isVisible());
                    assertFalse(grid[0].isSelected());
                    assertFalse(((StackPane) field(pane[0], "workbookHost")).isVisible());
                } catch (Exception e) { throw new RuntimeException(e); }
            });
        } finally {
            fx(() -> { if (pane[0] != null) pane[0].close(); if (links[0] != null) links[0].close(); });
        }
    }
}
