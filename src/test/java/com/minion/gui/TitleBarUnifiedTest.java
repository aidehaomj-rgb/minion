package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.geometry.Rectangle2D;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Screen;
import javafx.stage.Stage;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 一体顶栏（路线图 T10）：结构、哪些区域能拖动窗口、双击最大化与关闭，同经典标题栏的窗口行为 */
public class TitleBarUnifiedTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static <T> T fx(java.util.concurrent.Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<T>(action);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static void fx(Runnable action) throws Exception {
        fx(() -> { action.run(); return null; });
    }

    private static Stage stage() {
        Stage stage = new Stage();
        stage.setX(100);
        stage.setY(80);
        stage.setWidth(600);
        stage.setHeight(400);
        return stage;
    }

    private static MouseEvent mouse(javafx.event.EventType<? extends MouseEvent> kind, double localX, double localY, double screenX, double screenY, int clicks) {
        return new MouseEvent(kind, localX, localY, screenX, screenY, MouseButton.PRIMARY, clicks,
                false, false, false, false, true, false, false, false, false, true, null);
    }

    private static void press(javafx.scene.Node target, double screenX, double screenY, int clicks) {
        target.fireEvent(mouse(MouseEvent.MOUSE_PRESSED, 10, 8, screenX, screenY, clicks));
    }


    @Test public void theBarHoldsTheEmblemTheToggleTheHostsItemsAndTheThreeWindowButtonsInOrder() throws Exception {
        fx(() -> {
            Button toggle = new Button("侧栏");
            Label crumb = new Label("项目");
            Button search = new Button("搜索");
            TitleBar bar = TitleBar.unified(stage(), () -> { }, toggle, crumb, new Region(), search);
            assertTrue(bar.getStyleClass().contains("topbar"));
            assertTrue(bar.getStyleClass().contains("unified-topbar"));
            assertEquals(6, bar.getChildrenUnmodifiable().size());
            assertTrue(bar.getChildrenUnmodifiable().get(0) instanceof StackPane);
            assertSame(toggle, bar.getChildrenUnmodifiable().get(1));
            HBox middle = (HBox) bar.getChildrenUnmodifiable().get(2);
            assertEquals("中间区按传入顺序排列", 3, middle.getChildrenUnmodifiable().size());
            assertSame(crumb, middle.getChildrenUnmodifiable().get(0));
            assertSame(search, middle.getChildrenUnmodifiable().get(2));
            assertTrue(HBox.getHgrow(middle) == javafx.scene.layout.Priority.ALWAYS);
            for (int i = 3; i < 6; i++) assertTrue(bar.getChildrenUnmodifiable().get(i) instanceof Button);
            assertTrue("窗口按钮沿用既有样式类", bar.getChildrenUnmodifiable().get(5).getStyleClass().contains("btn-close"));
            TitleBar bare = TitleBar.unified(stage(), () -> { }, null, crumb);
            assertEquals("没有折叠键就不占位", 5, bare.getChildrenUnmodifiable().size());
        });
    }

    @Test public void theClassicBarIsUntouched() throws Exception {
        fx(() -> {
            TitleBar classic = new TitleBar(stage(), () -> { });
            assertEquals(java.util.Collections.singletonList("topbar"), classic.getStyleClass());
            assertEquals("应用名 | 模式标签 | 留白 | 最小化 | 最大化 | 关闭", 6, classic.getChildrenUnmodifiable().size());
        });
    }

    @Test public void controlsInTheMiddleAreaDoNotDragTheWindow() throws Exception {
        fx(() -> {
            Stage stage = stage();
            Button search = new Button("搜索");
            TitleBar bar = TitleBar.unified(stage, () -> { }, null, new Label("项目"), search);
            press(search, 300, 100, 1);
            search.fireEvent(mouse(MouseEvent.MOUSE_DRAGGED, 60, 40, 360, 150, 1));
            assertEquals("在中间区的控件上拖动，窗口不动", 100, stage.getX(), 0.001);
            assertEquals(80, stage.getY(), 0.001);
            search.fireEvent(mouse(MouseEvent.MOUSE_RELEASED, 60, 40, 360, 150, 1));
        });
    }

    @Test public void draggingTheBlankChromeMovesTheWindow() throws Exception {
        fx(() -> {
            Stage stage = stage();
            TitleBar bar = TitleBar.unified(stage, () -> { }, new Button("侧栏"), new Label("项目"));
            press(bar, 130, 100, 1);                       // 按下点距窗口左上角 (30, 20)
            bar.fireEvent(mouse(MouseEvent.MOUSE_DRAGGED, 40, 18, 170, 130, 1));
            assertEquals(140, stage.getX(), 0.001);
            assertEquals(110, stage.getY(), 0.001);
            bar.fireEvent(mouse(MouseEvent.MOUSE_RELEASED, 40, 18, 170, 130, 1));
            bar.fireEvent(mouse(MouseEvent.MOUSE_DRAGGED, 40, 18, 200, 160, 1));
            assertEquals("松开后继续移动鼠标不再拖动窗口", 140, stage.getX(), 0.001);
            HBox middle = (HBox) bar.getChildrenUnmodifiable().get(2);
            middle.fireEvent(mouse(MouseEvent.MOUSE_PRESSED, 200, 8, 320, 88, 1));
            middle.fireEvent(mouse(MouseEvent.MOUSE_DRAGGED, 230, 8, 350, 88, 1));
            assertEquals("中间区的留白也能拖", 170, stage.getX(), 0.001);
        });
    }

    @Test public void doubleClickOnBlankChromeMaximizesToTheVisualBoundsAndBack() throws Exception {
        fx(() -> {
            Stage stage = stage();
            TitleBar bar = TitleBar.unified(stage, () -> { }, new Button("侧栏"), new Label("项目"));
            Rectangle2D visual = Screen.getPrimary().getVisualBounds();
            bar.fireEvent(mouse(MouseEvent.MOUSE_CLICKED, 10, 8, 110, 88, 2));
            assertEquals("手动最大化到可视区（不遮任务栏），同经典标题栏", visual.getWidth(), stage.getWidth(), 0.001);
            bar.fireEvent(mouse(MouseEvent.MOUSE_CLICKED, 10, 8, 110, 88, 2));
            assertEquals("再双击还原", 600, stage.getWidth(), 0.001);
            assertEquals(100, stage.getX(), 0.001);
            Button search = new Button("搜索");
            TitleBar withControl = TitleBar.unified(stage, () -> { }, null, search);
            search.fireEvent(mouse(MouseEvent.MOUSE_CLICKED, 5, 5, 105, 85, 2));
            assertEquals("双击中间区的控件不最大化", 600, stage.getWidth(), 0.001);
        });
    }

    @Test public void theCloseButtonGoesThroughTheSharedExitConfirmation() throws Exception {
        fx(() -> {
            int[] closed = {0};
            TitleBar bar = TitleBar.unified(stage(), () -> closed[0]++, new Button("侧栏"), new Label("项目"));
            ((Button) bar.getChildrenUnmodifiable().get(5)).fire();
            assertEquals(1, closed[0]);
        });
    }
}
