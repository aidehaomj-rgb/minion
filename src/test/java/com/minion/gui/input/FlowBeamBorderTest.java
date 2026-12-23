package com.minion.gui.input;

import com.minion.gui.theme.Theme;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class FlowBeamBorderTest {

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

    private static String withMotionProperty(String value, Callable<String> body) throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            if (value == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", value);
            return body.call();
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void idleByDefaultAndDisposeIsIdempotentKeepingContent() throws Exception {
        withMotionProperty("full", new Callable<String>() {
            @Override public String call() throws Exception {
                fx(new Runnable() {
                    @Override public void run() {
                        Label content = new Label("输入框占位");
                        FlowBeamBorder border = new FlowBeamBorder(content);
                        assertEquals(FlowBeamBorder.BeamState.IDLE, border.getState());
                        assertFalse(border.isAnimating());
                        assertFalse(border.isStartDelayPending());
                        assertEquals(2, border.getChildren().size());
                        assertSame(content, border.getChildren().get(0));
                        assertEquals(3.6, border.getPeriodSeconds(), 1e-9);
                        assertEquals(300L, border.getStartDelayMillis());

                        border.dispose();
                        border.dispose();
                        assertFalse(border.isAnimating());
                        assertSame("dispose 不移除业务 content 子节点", content, border.getContent());
                        assertTrue(border.getChildren().contains(content));

                        border.setState(FlowBeamBorder.BeamState.THINKING);
                        border.setBeamAllowed(false);
                        border.dispose();
                        assertFalse(border.isAnimating());
                    }
                });
                return null;
            }
        });
    }

    @Test public void thinkingStartsAfterDelayAndStatesStopRotation() throws Exception {
        withMotionProperty("full", new Callable<String>() {
            @Override public String call() throws Exception {
                final FlowBeamBorder[] holder = new FlowBeamBorder[1];
                fx(new Runnable() {
                    @Override public void run() {
                        holder[0] = new FlowBeamBorder(new Label("input"), 120, 3.6);
                    }
                });
                final FlowBeamBorder border = holder[0];
                fx(new Runnable() {
                    @Override public void run() {
                        border.setState(FlowBeamBorder.BeamState.THINKING);
                        assertFalse("300ms/延迟窗口内不强求立即转", border.isAnimating());
                        assertTrue(border.isStartDelayPending());
                    }
                });
                Thread.sleep(45);
                assertFalse(fx(new Callable<Boolean>() {
                    @Override public Boolean call() { return border.isAnimating(); }
                }));
                Thread.sleep(200);
                assertTrue("延迟结束后光束开始转动", fx(new Callable<Boolean>() {
                    @Override public Boolean call() { return border.isAnimating(); }
                }));

                fx(new Runnable() {
                    @Override public void run() {
                        border.setBeamAllowed(false);
                        assertFalse("setBeamAllowed(false) 强制静止", border.isAnimating());
                        border.setBeamAllowed(true);
                    }
                });
                Thread.sleep(170);
                assertTrue("重新允许后恢复转动", fx(new Callable<Boolean>() {
                    @Override public Boolean call() { return border.isAnimating(); }
                }));

                for (FlowBeamBorder.BeamState s : new FlowBeamBorder.BeamState[] {
                        FlowBeamBorder.BeamState.WAITING, FlowBeamBorder.BeamState.BROWSER,
                        FlowBeamBorder.BeamState.FAILED, FlowBeamBorder.BeamState.IDLE }) {
                    fx(new Runnable() {
                        @Override public void run() {
                            border.setState(s);
                            assertFalse("状态 " + s + " 不转光束", border.isAnimating());
                        }
                    });
                }

                fx(new Runnable() {
                    @Override public void run() {
                        border.setStartDelayMillis(0);
                        border.setState(FlowBeamBorder.BeamState.THINKING);
                        assertTrue(border.isAnimating());
                        border.setState(FlowBeamBorder.BeamState.DONE);
                        assertFalse("DONE 立即停旋转", border.isAnimating());
                    }
                });
                Thread.sleep(180);
                fx(new Runnable() {
                    @Override public void run() {
                        assertFalse(border.isAnimating());
                        assertFalse(border.isStartDelayPending());
                        border.dispose();
                        assertFalse(border.isAnimating());
                    }
                });
                return null;
            }
        });
    }

    @Test public void reducedModeOnlyShowsStaticBorders() throws Exception {
        withMotionProperty("reduced", new Callable<String>() {
            @Override public String call() throws Exception {
                fx(new Runnable() {
                    @Override public void run() {
                        FlowBeamBorder border = new FlowBeamBorder(new Label("input"), 0, 1.0);
                        border.setState(FlowBeamBorder.BeamState.THINKING);
                        assertFalse("Motion.reduced() 下 THINKING 不启动 Timeline", border.isAnimating());
                        assertFalse(border.isStartDelayPending());
                        border.setBeamAllowed(true);
                        assertFalse(border.isAnimating());
                        for (FlowBeamBorder.BeamState s : FlowBeamBorder.BeamState.values()) {
                            border.setState(s);
                            assertFalse("reduced 下状态 " + s + " 不启动动画", border.isAnimating());
                        }
                        border.dispose();
                    }
                });
                return null;
            }
        });
    }

    @Test public void staticColorsMatchWaitingAndFailedSpecs() throws Exception {
        fx(new Runnable() {
            @Override public void run() {
                FlowBeamBorder border = new FlowBeamBorder(new Label("input"));
                border.setState(FlowBeamBorder.BeamState.WAITING);
                border.setState(FlowBeamBorder.BeamState.FAILED);
                border.setBeamColors(Color.web("#67DFD4"), Color.web("#C6ADFF"));
                border.setArcRadius(14);
                assertEquals(14, border.getArcRadius(), 1e-9);
                border.dispose();
            }
        });
    }

    private static void assertColor(String hex, Color actual) {
        Color expected = Color.web(hex);
        assertNotNull(actual);
        assertEquals(expected.getRed(), actual.getRed(), 1e-4);
        assertEquals(expected.getGreen(), actual.getGreen(), 1e-4);
        assertEquals(expected.getBlue(), actual.getBlue(), 1e-4);
    }

    @Test public void beamStateBorderUsesTokensAndSuppressesInnerDoubleBorder() throws Exception {
        String oldProp = System.getProperty(UiStyle.PROPERTY);
        try {
            System.setProperty(UiStyle.PROPERTY, "modern");
            UiStyle.reload();
            fx(new Runnable() {
                @Override public void run() {
                    String savedTheme = Theme.activeId();
                    FlowBeamBorder beam = null;
                    try {
                        StackPane frame = new StackPane(new Label("输入框"));
                        frame.getStyleClass().addAll("input-frame", "v2-input-capsule");
                        beam = new FlowBeamBorder(frame);
                        beam.setIdleBorderVisible(false);
                        beam.getStyleClass().add("v2-beam-host");
                        StackPane root = new StackPane(beam);
                        root.getStyleClass().add("minion-workbench");
                        Scene scene = new Scene(root, 400, 100);
                        scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);

                        Theme.apply(root, "obsidian");
                        root.applyCss();
                        assertEquals(FlowBeamBorder.BeamState.IDLE, beam.getState());
                        assertFalse("IDLE 只留内层 frame 一层边框（外层 borderRect 不叠画）", beam.borderRectForTest().isVisible());
                        assertFalse(beam.getStyleClass().contains("v2-beam-active"));
                        assertNotNull(frame.getBorder());
                        assertNotEquals(Color.TRANSPARENT, frame.getBorder().getStrokes().get(0).getTopStroke());

                        beam.setState(FlowBeamBorder.BeamState.WAITING);
                        root.applyCss();
                        assertTrue(beam.getStyleClass().contains("v2-beam-active"));
                        assertTrue(beam.borderRectForTest().isVisible());
                        assertColor("#FFD080", (Color) beam.borderRectForTest().getStroke());
                        assertEquals("非 IDLE 内层 frame 边框透明，不形成双框", Color.TRANSPARENT,
                                frame.getBorder().getStrokes().get(0).getTopStroke());

                        Theme.apply(root, "light");
                        root.applyCss();
                        assertColor("#794600", (Color) beam.borderRectForTest().getStroke());

                        beam.setState(FlowBeamBorder.BeamState.FAILED);
                        root.applyCss();
                        assertColor("#A62035", (Color) beam.borderRectForTest().getStroke());

                        beam.setState(FlowBeamBorder.BeamState.IDLE);
                        root.applyCss();
                        assertFalse(beam.getStyleClass().contains("v2-beam-active"));
                        assertFalse(beam.borderRectForTest().isVisible());
                        assertNotEquals("回到 IDLE 恢复内层 frame 边框", Color.TRANSPARENT,
                                frame.getBorder().getStrokes().get(0).getTopStroke());
                    } finally {
                        if (beam != null) beam.dispose();
                        Theme.apply(new StackPane(), savedTheme);
                    }
                }
            });
        } finally {
            if (oldProp == null) System.clearProperty(UiStyle.PROPERTY);
            else System.setProperty(UiStyle.PROPERTY, oldProp);
            UiStyle.reload();
        }
    }
}

