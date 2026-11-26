package com.minion.gui.command;

import com.minion.gui.command.PaletteModel.Item;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BackgroundFill;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 命令面板（路线图 T10）的交互：检索、上下键、回车执行、Esc 与遮罩关闭，界面冒烟 */
public class CommandPaletteFxTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static <T> T part(CommandPalette palette, String name) throws Exception {
        Field field = CommandPalette.class.getDeclaredField(name);
        field.setAccessible(true);
        @SuppressWarnings("unchecked") T value = (T) field.get(palette);
        return value;
    }

    private static ListView<Item> list(CommandPalette palette) throws Exception { return part(palette, "results"); }
    private static TextField input(CommandPalette palette) throws Exception { return part(palette, "input"); }
    private static Label emptyNote(CommandPalette palette) throws Exception { return part(palette, "empty"); }

    private static List<String> labels(ListView<Item> list) {
        List<String> out = new ArrayList<String>();
        for (Item item : list.getItems()) out.add(item.label);
        return out;
    }

    private static KeyEvent key(KeyCode code) {
        return new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false);
    }

    private static List<Item> sample() {
        return Arrays.asList(
                new Item("会话", "周报整理", "项目一", () -> { }),
                new Item("会话", "很早的对话", null, () -> { }, false),
                new Item("命令", "/plan", "规划", () -> { }),
                new Item("命令", "/compact", "压缩", () -> { }),
                new Item("主题", "明亮浅色", "light", () -> { }));
    }

    @Test public void openingListsPinnedItemsInOrderWithTheFirstRowSelected() throws Exception {
        CommandPalette palette = new CommandPalette();
        ListView<Item> list = list(palette);
        fx(() -> {
            assertFalse("没打开时不占布局也不响应鼠标", palette.node().isVisible());
            assertFalse(palette.node().isManaged());
            palette.show(sample());
            assertTrue(palette.isShowing());
            assertTrue(palette.node().isVisible());
            assertEquals(Arrays.asList("周报整理", "/plan", "/compact", "明亮浅色"), labels(list));
            assertEquals(0, list.getSelectionModel().getSelectedIndex());
            assertEquals("列表高度随条目数：4 行", 4 * CommandPalette.ROW_HEIGHT, list.getPrefHeight(), 0.001);
        });
    }

    @Test public void typingFiltersAndReachesItemsHiddenByDefault() throws Exception {
        CommandPalette palette = new CommandPalette();
        ListView<Item> list = list(palette);
        TextField input = input(palette);
        fx(() -> {
            palette.show(sample());
            input.setText("早的对");
            assertEquals(Arrays.asList("很早的对话"), labels(list));
            input.setText("pl");
            assertEquals(Arrays.asList("/plan"), labels(list));
            input.setText("压缩");
            assertEquals("说明文字也能检索到", Arrays.asList("/compact"), labels(list));
        });
    }

    @Test public void arrowKeysMoveTheSelectionAndWrapAround() throws Exception {
        CommandPalette palette = new CommandPalette();
        ListView<Item> list = list(palette);
        fx(() -> {
            palette.show(sample());
            palette.handle(key(KeyCode.DOWN));
            palette.handle(key(KeyCode.DOWN));
            assertEquals(2, list.getSelectionModel().getSelectedIndex());
            palette.handle(key(KeyCode.DOWN));
            palette.handle(key(KeyCode.DOWN));
            assertEquals("到底后回到第一行", 0, list.getSelectionModel().getSelectedIndex());
            palette.handle(key(KeyCode.UP));
            assertEquals("在第一行按上键到最后一行", 3, list.getSelectionModel().getSelectedIndex());
        });
    }

    @Test public void enterRunsTheSelectedRowClosesAndHandsFocusBack() throws Exception {
        CommandPalette palette = new CommandPalette();
        final List<String> ran = new ArrayList<String>();
        int[] hidden = {0};
        palette.setOnHidden(() -> hidden[0]++);
        TextField input = input(palette);
        fx(() -> {
            palette.show(Arrays.asList(new Item("主题", "明亮浅色", "light", () -> ran.add("light")),
                    new Item("命令", "/compact", "压缩", () -> ran.add("compact"))));
            input.setText("压");
            palette.handle(key(KeyCode.ENTER));
            assertEquals(Arrays.asList("compact"), ran);
            assertFalse(palette.isShowing());
            assertFalse(palette.node().isVisible());
            assertEquals("关闭时清空输入，下次打开从头开始", "", input.getText());
            assertEquals("焦点交还给输入框的回调只触发一次", 1, hidden[0]);
            palette.handle(key(KeyCode.ENTER));
            assertEquals("已关闭的面板不再处理按键", 1, ran.size());
        });
    }

    @Test public void escapeAndClickingTheScrimCloseWithoutRunningAnything() throws Exception {
        CommandPalette palette = new CommandPalette();
        final int[] ran = {0};
        Node overlay = palette.node();
        fx(() -> {
            palette.show(Arrays.asList(new Item("命令", "/compact", "压缩", () -> ran[0]++)));
            palette.handle(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, true, false, false));
            assertEquals("带修饰键的回车也是执行", 1, ran[0]);
            palette.show(Arrays.asList(new Item("命令", "/compact", "压缩", () -> ran[0]++)));
            assertTrue(palette.handle(key(KeyCode.ESCAPE)));
            assertFalse(palette.isShowing());
            palette.show(Arrays.asList(new Item("命令", "/compact", "压缩", () -> ran[0]++)));
            overlay.fireEvent(new MouseEvent(MouseEvent.MOUSE_CLICKED, 5, 5, 5, 5, javafx.scene.input.MouseButton.PRIMARY, 1,
                    false, false, false, false, true, false, false, false, false, false, null));
            assertFalse("点遮罩关闭", palette.isShowing());
            assertEquals("关闭不执行条目", 1, ran[0]);
        });
    }

    @Test public void typingKeysAreLeftToTheInputAndLongListsScroll() throws Exception {
        CommandPalette palette = new CommandPalette();
        ListView<Item> list = list(palette);
        fx(() -> {
            palette.show(sample());
            assertFalse("字符键、退格等归输入框", palette.handle(key(KeyCode.A)));
            assertFalse(palette.handle(key(KeyCode.BACK_SPACE)));
            assertTrue("Tab 被面板接住：焦点不落到遮罩后面的控件上", palette.handle(key(KeyCode.TAB)));
            assertTrue(palette.isShowing());
            List<Item> many = new ArrayList<Item>();
            for (int i = 0; i < 20; i++) many.add(new Item("会话", "会话" + i, null, () -> { }));
            palette.show(many);
            assertEquals(20, labels(list).size());
            assertEquals("超过 8 行只显示 8 行的高度，其余滚动", 8 * CommandPalette.ROW_HEIGHT, list.getPrefHeight(), 0.001);
        });
    }

    /** 浮层自己就是工作台根节点：遮罩规则必须真的盖在它身上（曾因写成后代选择器而失效，整窗被不透明底色盖住） */
    @Test public void theScrimIsTranslucentEvenThoughTheOverlayIsAWorkbenchRoot() throws Exception {
        CommandPalette palette = new CommandPalette();
        fx(() -> {
            palette.show(sample());
            StackPane holder = new StackPane(palette.node());
            Scene scene = new Scene(holder);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            holder.applyCss();
            List<BackgroundFill> fills = ((StackPane) palette.node()).getBackground().getFills();
            assertEquals(1, fills.size());
            Color scrim = (Color) fills.get(0).getFill();
            assertTrue("遮罩要能透出下面的对话：" + scrim, scrim.getOpacity() > 0.15 && scrim.getOpacity() < 0.7);
        });
    }

    @Test public void noMatchShowsTheEmptyNoteInsteadOfTheList() throws Exception {
        CommandPalette palette = new CommandPalette();
        ListView<Item> list = list(palette);
        TextField input = input(palette);
        Label empty = emptyNote(palette);
        fx(() -> {
            palette.show(sample());
            input.setText("zzz");
            assertTrue(labels(list).isEmpty());
            assertFalse(list.isVisible());
            assertTrue(empty.isVisible());
            palette.handle(key(KeyCode.DOWN));
            palette.handle(key(KeyCode.ENTER));
            assertTrue("没有条目时回车不关闭也不报错", palette.isShowing());
        });
    }
}
