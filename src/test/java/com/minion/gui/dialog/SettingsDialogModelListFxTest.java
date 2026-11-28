package com.minion.gui.dialog;

import com.minion.core.config.ModelManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 设置 → 模型 列表里的「压缩 xxxK」小字：设置窗的 .label 规则在浅色主题下是深色字，而列表单元格的底色
 *  在各主题下都是深色——这条小字必须在每个主题下都压得过它，保持可读（审查发现）。 */
public class SettingsDialogModelListFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(20, TimeUnit.SECONDS); }

    @Test public void theCompactionLineStaysReadableInEveryTheme() throws Exception {
        Path jar = tmp.newFolder("models").toPath();
        final ModelManager models = ModelManager.load(jar);
        for (final Theme.Variant variant : Theme.Variant.values()) {
            fx(() -> {
                ListView<String> list = new ListView<String>();
                list.setCellFactory(v -> SettingsDialog.modelListCell(models));
                for (com.minion.core.config.ModelConfig model : models.list()) list.getItems().add(model.displayName);
                StackPane root = new StackPane(list);                       // 与 SettingsDialog 的装配一致：pane 上挂这三类
                root.getStyleClass().addAll("minion-workbench", "settings-workbench", "theme-" + variant.id);
                Scene scene = new Scene(root, 360, 120);
                scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
                root.applyCss();
                list.resize(360, 120);
                list.layout();
                Label line = null;
                for (Node node : list.lookupAll(".model-context-line")) if (node instanceof Label) { line = (Label) node; break; }
                assertNotNull(variant.id + " 下应有压缩线小字", line);
                assertTrue(line.getText(), line.getText().startsWith("压缩 "));
                assertEquals(variant.id + " 下小字应是可读的浅灰", Color.web("#98a0ab"), line.getTextFill());
                return null;
            });
        }
    }

    @Test public void theCellTextStaysTheModelNameSoLookupsByNameAreUnaffected() throws Exception {
        Path jar = tmp.newFolder("names").toPath();
        final ModelManager models = ModelManager.load(jar);
        fx(() -> {
            final String name = models.list().get(0).displayName;
            ListView<String> list = new ListView<String>();
            list.setCellFactory(v -> SettingsDialog.modelListCell(models));
            list.getItems().add(name);
            StackPane root = new StackPane(list);
            root.getStyleClass().addAll("minion-workbench", "settings-workbench");
            Scene scene = new Scene(root, 360, 120);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            root.applyCss();
            list.resize(360, 120);
            list.layout();
            ListCell<String> filled = null;
            for (Node node : list.lookupAll(".list-cell")) {
                @SuppressWarnings("unchecked") ListCell<String> cell = (ListCell<String>) node;
                if (cell.isEmpty()) { assertNull(cell.getText()); assertNull(cell.getGraphic()); continue; }
                filled = cell;
            }
            assertNotNull(filled);
            assertEquals("单元格文字就是模型名", name, filled.getText());
            assertTrue("压缩线小字在 graphic 里，不混进名称", filled.getGraphic() instanceof javafx.scene.layout.HBox);
            return null;
        });
    }
}
