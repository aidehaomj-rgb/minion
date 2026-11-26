package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 一体顶栏（路线图 T10）里随快捷键注册表显示的按键文字，以及页签区的装配规则 */
public class MainWindowTopBarTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    @Test public void shortcutLabelsReadLikeTheOnScreenKeyCaps() {
        assertEquals("Ctrl+K", MainWindow.shortcutLabel("ctrl+k"));
        assertEquals("Ctrl+Shift+C", MainWindow.shortcutLabel("ctrl+shift+c"));
        assertEquals("Alt+P", MainWindow.shortcutLabel(" alt+p "));
        assertEquals("Escape", MainWindow.shortcutLabel("escape"));
    }

    @Test public void noBindingMeansNoKeyCap() {
        assertEquals("", MainWindow.shortcutLabel(null));
        assertEquals("", MainWindow.shortcutLabel("   "));
        assertEquals("Ctrl+K", MainWindow.shortcutLabel("ctrl++k"));
    }

    @Test public void tabsFillTheMiddleAndGiveWayWhenThereAreNone() throws Exception {
        fx(() -> {
            TabPane tabs = new TabPane();
            MainWindow.compactTabs(tabs);
            assertTrue("页签占满中间区，搜索框与开关才靠右", Priority.ALWAYS == HBox.getHgrow(tabs));
            assertTrue(tabs.getStyleClass().contains("conversation-tabs-compact"));
            assertFalse("没有页签不占位", tabs.isManaged());
            assertFalse(tabs.isVisible());
            tabs.getTabs().add(new Tab("周报整理"));
            assertTrue(tabs.isManaged());
            assertTrue(tabs.isVisible());
            tabs.getTabs().clear();
            assertFalse("关掉最后一个页签后再次让位", tabs.isManaged());
        });
    }
}
