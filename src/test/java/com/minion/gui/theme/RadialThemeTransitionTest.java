package com.minion.gui.theme;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.Path;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class RadialThemeTransitionTest {

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    @Test public void requiredRadiusCoversFarthestCorner() {
        assertEquals(Math.hypot(100, 50), RadialThemeTransition.requiredRadius(100, 50, 0, 0), 1e-9);
        assertEquals(Math.hypot(100, 50), RadialThemeTransition.requiredRadius(100, 50, 100, 50), 1e-9);
        assertEquals(Math.hypot(50, 25), RadialThemeTransition.requiredRadius(100, 50, 50, 25), 1e-9);
        double edge = RadialThemeTransition.requiredRadius(200, 100, 200, 0);
        assertEquals(Math.hypot(200, 100), edge, 1e-9);
        for (double x = 0; x <= 100; x += 25) {
            for (double y = 0; y <= 50; y += 10) {
                double r = RadialThemeTransition.requiredRadius(100, 50, x, y);
                assertTrue(r >= Math.hypot(x, y) - 1e-9);
                assertTrue(r >= Math.hypot(100 - x, 50 - y) - 1e-9);
            }
        }
    }

    @Test public void shouldSkipBoundariesAt16MiB() {
        long mib16 = 16L * 1024L * 1024L;
        assertFalse("2048x2048 RGBA 恰好 16 MiB，不跳过", RadialThemeTransition.shouldSkip(2048, 2048, false, mib16));
        assertTrue("超过阈值 1 字节即跳过",
                RadialThemeTransition.shouldSkip(2048, 2048, false, mib16 - 1));
        assertTrue("超 1 像素×4 字节即超过 16 MiB",
                RadialThemeTransition.shouldSkip(2048, 2049, false, mib16));
        assertTrue("reducedMotion=true 一律跳过",
                RadialThemeTransition.shouldSkip(64, 64, true, mib16));
        assertFalse(RadialThemeTransition.shouldSkip(800, 600, false, mib16));
        assertTrue(RadialThemeTransition.shouldSkip(0, 0, false, mib16));
        assertTrue(RadialThemeTransition.shouldSkip(-5, 10, false, mib16));
    }

    @Test public void reducedMotionRunsApplyThemeSynchronouslyExactlyOnceWithoutOverlay() throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            System.setProperty("minion.animations", "reduced");
            final AtomicInteger calls = new AtomicInteger();
            final int[] sizes = new int[2];
            FutureTask<Void> f = new FutureTask<Void>(new Runnable() {
                @Override public void run() {
                    StackPane parent = new StackPane();
                    StackPane root = new StackPane(new Label("旧主题"));
                    parent.getChildren().add(root);
                    sizes[0] = parent.getChildren().size();
                    RadialThemeTransition.run(root, 10, 12, 320, new Runnable() {
                        @Override public void run() { calls.incrementAndGet(); }
                    });
                    sizes[1] = parent.getChildren().size();
                }
            }, null);
            Platform.runLater(f);
            f.get(30, TimeUnit.SECONDS);
            assertEquals(1, calls.get());
            assertEquals(1, sizes[0]);
            assertEquals("跳过时不留任何叠层", 1, sizes[1]);
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void nullRootOrNotShowingWindowAppliesThemeOnceAndLeavesNoOverlay() throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            System.setProperty("minion.animations", "full");
            FutureTask<Void> f = new FutureTask<Void>(new Runnable() {
                @Override public void run() {
                    final AtomicInteger nullCalls = new AtomicInteger();
                    RadialThemeTransition.run(null, 0, 0, 320, new Runnable() {
                        @Override public void run() { nullCalls.incrementAndGet(); }
                    });
                    assertEquals(1, nullCalls.get());

                    final AtomicInteger detachedCalls = new AtomicInteger();
                    StackPane detached = new StackPane(new Label("脱离窗口"));
                    detached.resize(300, 200);
                    RadialThemeTransition.run(detached, 10, 10, 320, new Runnable() {
                        @Override public void run() { detachedCalls.incrementAndGet(); }
                    });
                    assertEquals(1, detachedCalls.get());
                    assertEquals(1, detached.getChildren().size());

                    final AtomicInteger sceneCalls = new AtomicInteger();
                    StackPane parent = new StackPane();
                    final StackPane root = new StackPane(new Label("场景内但未显示窗口"));
                    parent.getChildren().add(root);
                    Scene scene = new Scene(parent, 400, 300);
                    assertNotNull(scene);
                    RadialThemeTransition.run(root, 20, 20, 60, new Runnable() {
                        @Override public void run() { sceneCalls.incrementAndGet(); }
                    });
                    assertEquals(1, sceneCalls.get());
                    assertEquals("root 不在显示窗口中：applyTheme 后直接返回，不挂遮片", 1, parent.getChildren().size());
                    assertSame(parent, root.getParent());
                }
            }, null);
            Platform.runLater(f);
            f.get(30, TimeUnit.SECONDS);
            Thread.sleep(120);
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void holeClipDirectionNeverReversesAndApplyThemeExceptionLeavesNoOverlay() {
        // 纯几何方向断言：t=0 全屏旧主题；中间半径圆内新主题、圆外旧主题；结束半径全覆盖后无旧图可见点
        Path t0 = RadialThemeTransition.buildOldOverlayClip(300, 200, 30, 40, 0);
        assertTrue(RadialThemeTransition.oldThemeVisibleAt(t0, 30, 40));
        assertTrue(RadialThemeTransition.oldThemeVisibleAt(t0, 290, 190));

        Path mid = RadialThemeTransition.buildOldOverlayClip(300, 200, 30, 40, 60);
        assertFalse("圆心属于镂空区，必须显示新主题", RadialThemeTransition.oldThemeVisibleAt(mid, 30, 40));
        assertFalse("半径内偏上点显示新主题", RadialThemeTransition.oldThemeVisibleAt(mid, 30, 0));
        assertTrue("圆外右侧点显示旧主题", RadialThemeTransition.oldThemeVisibleAt(mid, 120, 40));
        assertTrue("圆外远角点显示旧主题", RadialThemeTransition.oldThemeVisibleAt(mid, 290, 190));

        double full = RadialThemeTransition.requiredRadius(300, 200, 30, 40);
        Path end = RadialThemeTransition.buildOldOverlayClip(300, 200, 30, 40, full);
        assertFalse(RadialThemeTransition.oldThemeVisibleAt(end, 30, 40));
        assertFalse(RadialThemeTransition.oldThemeVisibleAt(end, 295, 195));
    }

    @Test public void applyThemeThrowingRunsWithoutLeftoverOverlay() throws Exception {
        String old = System.getProperty("minion.animations");
        final javafx.stage.Stage[] stageHolder = new javafx.stage.Stage[1];
        try {
            System.setProperty("minion.animations", "full");
            fx(new Callable<Void>() {
                @Override public Void call() {
                    javafx.stage.Stage stage = new javafx.stage.Stage();
                    stage.initStyle(javafx.stage.StageStyle.UNDECORATED);
                    StackPane holder = new StackPane();
                    StackPane root = new StackPane(new Label("主题内容"));
                    root.setMinSize(200, 150);
                    root.setPrefSize(200, 150);
                    holder.getChildren().add(root);
                    stage.setScene(new Scene(holder, 200, 150));
                    stage.show();
                    stageHolder[0] = stage;
                    RadialThemeTransition.run(root, 10, 10, 80, new Runnable() {
                        @Override public void run() { throw new IllegalStateException("模拟换肤抛错"); }
                    });
                    assertEquals("applyTheme 抛异常时也不留任何旧图叠片", 1, holder.getChildren().size());
                    assertSame(root, holder.getChildren().get(0));
                    return null;
                }
            });
        } finally {
            if (stageHolder[0] != null) {
                fx(new Callable<Void>() {
                    @Override public Void call() { stageHolder[0].close(); return null; }
                });
            }
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void showingWindowOverlaysCleanUpAndDoNotStack() throws Exception {
        String old = System.getProperty("minion.animations");
        final javafx.stage.Stage[] stageHolder = new javafx.stage.Stage[1];
        final StackPane[] holderRef = new StackPane[1];
        final StackPane[] rootRef = new StackPane[1];
        try {
            System.setProperty("minion.animations", "full");
            fx(new Callable<Void>() {
                @Override public Void call() {
                    javafx.stage.Stage stage = new javafx.stage.Stage();
                    stage.initStyle(javafx.stage.StageStyle.UNDECORATED);
                    StackPane holder = new StackPane();
                    StackPane root = new StackPane(new Label("主题内容"));
                    root.setMinSize(200, 150);
                    root.setPrefSize(200, 150);
                    holder.getChildren().add(root);
                    stage.setScene(new Scene(holder, 200, 150));
                    stage.show();
                    stageHolder[0] = stage;
                    holderRef[0] = holder;
                    rootRef[0] = root;
                    assertTrue(stage.isShowing());

                    final AtomicInteger applied = new AtomicInteger();
                    RadialThemeTransition.run(root, 10, 10, 80, new Runnable() {
                        @Override public void run() { applied.incrementAndGet(); }
                    });
                    assertEquals("非跳过路径叠一层旧图遮片", 2, holder.getChildren().size());
                    RadialThemeTransition.run(root, 30, 40, 80, new Runnable() {
                        @Override public void run() { applied.incrementAndGet(); }
                    });
                    assertEquals(2, applied.get());
                    assertEquals("连续换肤取消上一次遮片，不叠加多个残影", 2, holder.getChildren().size());
                    // 方向防回归：叠在最上层的旧图 ImageView 用镂空 Path 裁剪，圆心处不属于旧图可见区（露出新主题），外圈角点属于旧图可见区
                    Node top = holder.getChildren().get(holder.getChildren().size() - 1);
                    assertTrue("最上层叠片必须是旧图 ImageView", top instanceof ImageView);
                    assertTrue(top.getClip() instanceof Path);
                    Path clip = (Path) top.getClip();
                    assertTrue("t=0 半径为 0 时圆心仍被旧图盖住（不能先闪全屏新主题）",
                            RadialThemeTransition.oldThemeVisibleAt(clip, 20, 20));
                    Path midClip = RadialThemeTransition.buildOldOverlayClip(200, 150, 20, 20, 50);
                    assertFalse("圆内点不应属于旧图可见裁剪区（应露出新主题）",
                            RadialThemeTransition.oldThemeVisibleAt(midClip, 25, 25));
                    assertTrue("圆外点仍属于旧图可见裁剪区", RadialThemeTransition.oldThemeVisibleAt(midClip, 190, 140));
                    assertTrue("初始 t=0 裁剪圆外点可见旧图", RadialThemeTransition.oldThemeVisibleAt(clip, 190, 140));
                    return null;
                }
            });
            Thread.sleep(200);
            fx(new Callable<Void>() {
                @Override public Void call() {
                    assertEquals("动画结束后遮片完全移除", 1, holderRef[0].getChildren().size());
                    assertSame(rootRef[0], holderRef[0].getChildren().get(0));
                    return null;
                }
            });
        } finally {
            if (stageHolder[0] != null) {
                fx(new Callable<Void>() {
                    @Override public Void call() { stageHolder[0].close(); return null; }
                });
            }
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }
}
