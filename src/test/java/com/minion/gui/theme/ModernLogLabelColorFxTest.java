package com.minion.gui.theme;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** P1-4：暗色与浅色现代主题下 .log-error/.log-warn/.log-tool 计算文字色不被通用 .label 洗成 -wb-ink。 */
public class ModernLogLabelColorFxTest {

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    private static void assertColor(String hex, javafx.scene.paint.Paint paint) {
        Color actual = (Color) paint;
        Color expected = Color.web(hex);
        assertNotNull("文字颜色为 null", actual);
        assertEquals("R of " + hex, expected.getRed(), actual.getRed(), 1e-4);
        assertEquals("G of " + hex, expected.getGreen(), actual.getGreen(), 1e-4);
        assertEquals("B of " + hex, expected.getBlue(), actual.getBlue(), 1e-4);
    }

    @Test public void logSemanticLabelsKeepDangerWarnToolColorsInObsidianAndLight() throws Exception {
        final String[] oldProp = {System.getProperty(UiStyle.PROPERTY)};
        fx(() -> {
            String savedTheme = Theme.activeId();
            try {
                System.clearProperty(UiStyle.PROPERTY);
                UiStyle.reload();

                Label err = new Label("校验错误");
                err.getStyleClass().add("log-error");
                Label warn = new Label("警告");
                warn.getStyleClass().add("log-warn");
                Label tool = new Label("工具");
                tool.getStyleClass().add("log-tool");
                VBox box = new VBox(4, err, warn, tool);
                javafx.scene.layout.StackPane root = new javafx.scene.layout.StackPane(box);
                root.getStyleClass().add("minion-workbench");
                Scene scene = new Scene(root, 200, 120);
                scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);

                Theme.apply(root, "obsidian");
                root.applyCss();
                assertColor("#FF9FAD", err.getTextFill());
                assertColor("#FFD080", warn.getTextFill());
                assertColor("#C6ADFF", tool.getTextFill());
                assertTrue(!Color.web("#F6F8FF").equals(err.getTextFill()));

                Theme.apply(root, "light");
                root.applyCss();
                assertColor("#A62035", err.getTextFill());
                assertColor("#794600", warn.getTextFill());
                assertColor("#5840A5", tool.getTextFill());
            } finally {
                Theme.apply(new javafx.scene.layout.StackPane(), savedTheme);
                if (oldProp[0] != null) System.setProperty(UiStyle.PROPERTY, oldProp[0]);
                else System.clearProperty(UiStyle.PROPERTY);
                UiStyle.reload();
            }
            return null;
        });
    }
}
