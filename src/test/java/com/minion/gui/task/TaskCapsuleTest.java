package com.minion.gui.task;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class TaskCapsuleTest {

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    private static void fx(Runnable action) throws Exception {
        fx(new Callable<Void>() {
            @Override public Void call() { action.run(); return null; }
        });
    }

    private static List<TaskCapsule.Step> steps(int n) {
        List<TaskCapsule.Step> list = new ArrayList<TaskCapsule.Step>();
        String[] statuses = { "done", "running", "pending", "failed" };
        for (int i = 0; i < n; i++) list.add(new TaskCapsule.Step("步骤 " + (i + 1), statuses[i % 4]));
        return list;
    }

    @Test public void hiddenWithoutTaskAndShownWithTask() throws Exception {
        fx(new Runnable() {
            @Override public void run() {
                TaskCapsule c = new TaskCapsule();
                assertFalse(c.isVisible());
                assertFalse(c.isManaged());
                assertFalse(c.isClockRunning());

                c.setTaskData("生成周报", 3, 8, 65, steps(7));
                assertTrue(c.isVisible());
                assertTrue(c.isManaged());
                assertEquals("3/8", c.progressLabel().getText());
                assertEquals("01:05", c.timeLabel().getText());
                assertEquals("最多展示前 5 步", 5, c.visibleStepCount());
                assertTrue(c.getStyleClass().contains("v2-task-capsule"));
                assertTrue(c.isClockRunning());

                c.setHasActiveTask(false);
                assertFalse(c.isVisible());
                assertFalse(c.isManaged());
                assertFalse(c.isClockRunning());
                c.setHasActiveTask(true);
                assertTrue(c.isVisible() && c.isManaged());

                c.dispose();
                c.dispose();
                assertFalse(c.isClockRunning());
            }
        });
    }

    @Test public void emptyCountsAndStepsHideCapsule() throws Exception {
        fx(new Runnable() {
            @Override public void run() {
                TaskCapsule c = new TaskCapsule();
                c.setTaskData("空任务", 0, 0, 0, new ArrayList<TaskCapsule.Step>());
                assertFalse(c.isVisible());
                assertFalse(c.isManaged());
                c.setTaskData("有计数", 0, 3, 2, null);
                assertTrue(c.isVisible());
                assertEquals("00:02", c.timeLabel().getText());
                c.dispose();
            }
        });
    }

    @Test public void expansionSettlesWithoutAnimationAndWithReducedMotion() throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            System.setProperty("minion.animations", "reduced");
            fx(new Runnable() {
                @Override public void run() {
                    TaskCapsule c = new TaskCapsule();
                    c.setTaskData("任务甲", 1, 4, 10, steps(4));
                    c.setExpanded(true); // Motion.reduced() 自动即时落位
                    assertTrue(c.isExpanded());
                    assertTrue(c.detailsBox().isVisible() && c.detailsBox().isManaged());
                    assertEquals(308, c.getPrefWidth(), 1e-6);

                    c.setExpanded(false);
                    assertFalse(c.isExpanded());
                    assertFalse(c.detailsBox().isVisible() || c.detailsBox().isManaged());
                    assertEquals(TaskCapsule.COLLAPSED_HEIGHT, c.getPrefHeight(), 1e-6);
                    c.dispose();

                    TaskCapsule c2 = new TaskCapsule();
                    c2.setAnimated(true);
                    c2.setDecorativeMotionAllowed(false);
                    c2.setTaskData("任务乙", 2, 5, 3, steps(3));
                    c2.setExpanded(true);
                    assertTrue(c2.isExpanded() && c2.detailsBox().isManaged());
                    c2.dispose();
                }
            });
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void nonAnimatedModeFlipsState() throws Exception {
        fx(new Runnable() {
            @Override public void run() {
                TaskCapsule c = new TaskCapsule();
                c.setAnimated(false);
                c.setTaskData("任务", 0, 2, 0, steps(2));
                c.setExpanded(true);
                assertTrue(c.isExpanded());
                c.setExpanded(false);
                assertFalse(c.isExpanded());
                c.dispose();
            }
        });
    }

    @Test public void animatedExpansionFinishesAtTargetWithoutError() throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            System.setProperty("minion.animations", "full");
            final TaskCapsule[] holder = new TaskCapsule[1];
            fx(new Runnable() {
                @Override public void run() {
                    holder[0] = new TaskCapsule();
                    holder[0].setTaskData("任务", 2, 6, 12, steps(4));
                    holder[0].setExpanded(true);
                    assertTrue("逻辑展开状态立即翻转", holder[0].isExpanded());
                    holder[0].setTaskData("任务", 3, 6, 13, steps(4)); // 展开动画途中刷新数据不重播、不翻转状态
                    assertTrue(holder[0].isExpanded());
                }
            });
            Thread.sleep(300);
            fx(new Runnable() {
                @Override public void run() {
                    assertTrue(holder[0].isExpanded());
                    assertTrue(holder[0].detailsBox().isManaged());
                    assertEquals(308, holder[0].getPrefWidth(), 1e-6);
                    holder[0].setExpanded(false);
                    assertFalse(holder[0].isExpanded());
                }
            });
            Thread.sleep(200);
            fx(new Runnable() {
                @Override public void run() {
                    assertFalse(holder[0].detailsBox().isVisible());
                    holder[0].dispose();
                }
            });
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void dataRefreshDoesNotToggleExpansionOrReplay() throws Exception {
        fx(new Runnable() {
            @Override public void run() {
                TaskCapsule c = new TaskCapsule();
                c.setAnimated(false);
                c.setTaskData("任务", 1, 8, 5, steps(8));
                c.setExpanded(true);
                double widthBefore = c.getPrefWidth();
                for (int i = 2; i <= 7; i++) {
                    c.setTaskData("任务标题 " + i, i, 8, 5 + i, steps(8));
                    assertEquals(i + "/8", c.progressLabel().getText());
                    assertTrue(c.isExpanded());
                    assertEquals(widthBefore, c.getPrefWidth(), 1e-6);
                }
                c.setExpanded(false);
                for (int i = 1; i <= 4; i++) {
                    c.setTaskData("收起刷新", i, 4, 10 + i, steps(4));
                    assertFalse(c.isExpanded());
                }
                c.dispose();
            }
        });
    }

    @Test public void buttonsFireCallbacksOnceAndInnerClicksDoNotBubble() throws Exception {
        fx(new Runnable() {
            @Override public void run() {
                TaskCapsule c = new TaskCapsule();
                c.setAnimated(false);
                c.setTaskData("任务", 1, 3, 5, steps(3));
                final AtomicInteger detail = new AtomicInteger();
                final AtomicInteger stop = new AtomicInteger();
                c.setOnOpenDetail(new Runnable() {
                    @Override public void run() { detail.incrementAndGet(); }
                });
                c.setOnStop(new Runnable() {
                    @Override public void run() { stop.incrementAndGet(); }
                });

                c.detailButton().fire();
                assertEquals(1, detail.get());
                assertEquals(0, stop.get());
                c.stopButton().fire();
                assertEquals(1, detail.get());
                assertEquals(1, stop.get());

                c.setExpanded(true);
                MouseEvent blankClick = new MouseEvent(MouseEvent.MOUSE_CLICKED, 20, 20, 20, 20,
                        MouseButton.PRIMARY, 1, false, false, false, false, true, false, false, false, false, true, null);
                c.detailsBox().fireEvent(blankClick);
                assertTrue("点胶囊内部空白不误触收起", c.isExpanded());
                assertEquals(1, detail.get());
                assertEquals(1, stop.get());

                MouseEvent headerClick = new MouseEvent(MouseEvent.MOUSE_CLICKED, 20, 10, 20, 10,
                        MouseButton.PRIMARY, 1, false, false, false, false, true, false, false, false, false, true, null);
                c.headerRow().fireEvent(headerClick);
                assertFalse("点标题栏切换收起，且任务回调不被触发", c.isExpanded());
                assertEquals(1, detail.get());
                assertEquals(1, stop.get());
                c.dispose();
            }
        });
    }
}
