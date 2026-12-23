package com.minion.gui.effect;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class MicroMotionTest {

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

    @Test public void interpolateEndpointsAndMonotonicity() {
        assertEquals(10.0, MicroMotion.interpolate(10, 20, 0), 1e-12);
        assertEquals(20.0, MicroMotion.interpolate(10, 20, 1), 1e-12);
        assertEquals(15.0, MicroMotion.interpolate(10, 20, 0.5), 1e-12);
        double prev = Double.NEGATIVE_INFINITY;
        for (int i = 0; i <= 20; i++) {
            double v = MicroMotion.interpolate(0, 100, i / 20.0);
            assertTrue(v > prev);
            prev = v;
        }
        assertEquals(1.0, MicroMotion.interpolate(1, 0, 0), 1e-12);
        assertEquals(0.0, MicroMotion.interpolate(1, 0, 1), 1e-12);
    }

    @Test public void reducedMotionImmediatelyLandsWithoutAnimation() throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            System.setProperty("minion.animations", "reduced");
            fx(new Runnable() {
                @Override public void run() {
                    Circle star = new Circle(5);
                    Rectangle body = new Rectangle(40, 40);
                    MicroMotion.playPinBounce(star);
                    assertEquals(0, star.getTranslateY(), 1e-9);
                    assertEquals(1.0, star.getScaleX(), 1e-9);
                    assertEquals(1.0, star.getScaleY(), 1e-9);

                    body.setOpacity(0.2);
                    MicroMotion.playExpandFade(body, true);
                    assertEquals("reduced 下展开立即 opacity=1", 1.0, body.getOpacity(), 1e-9);
                    body.setOpacity(0.4);
                    MicroMotion.playExpandFade(body, false);
                    assertEquals("reduced 下收起也落位 opacity=1", 1.0, body.getOpacity(), 1e-9);
                }
            });
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }

    @Test public void nonReducedBounceAndFadeResetCleanlyOnRepeat() throws Exception {
        String old = System.getProperty("minion.animations");
        try {
            System.setProperty("minion.animations", "full");
            fx(new Runnable() {
                @Override public void run() {
                    Circle star = new Circle(5);
                    Rectangle body = new Rectangle(40, 40);
                    MicroMotion.playExpandFade(body, true);
                    assertTrue(body.getOpacity() < 1.0);
                    MicroMotion.playExpandFade(body, false);
                    assertEquals(1.0, body.getOpacity(), 1e-9);

                    MicroMotion.playPinBounce(star);
                    MicroMotion.playPinBounce(star);
                    assertEquals("同一节点重复触发只保留一个时间线", 1, star.getProperties().size());
                    MicroMotion.stopPinBounce(star);
                    assertEquals(0, star.getTranslateY(), 1e-9);
                    assertEquals(0, star.getProperties().size());

                    Circle fillIcon = new Circle(4, Color.GRAY);
                    MicroMotion.applyPinnedGold(fillIcon, true);
                    assertEquals(MicroMotion.PIN_GOLD, fillIcon.getFill());
                    MicroMotion.applyPinnedGold(fillIcon, false);
                    assertEquals(Color.GRAY, fillIcon.getFill());
                }
            });
        } finally {
            if (old == null) System.clearProperty("minion.animations");
            else System.setProperty("minion.animations", old);
        }
    }
}
