package com.minion.gui.cursor;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.StackPane;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.junit.Assert.*;

/** Overlay view tests: no Stage/window is ever shown and desktop focus is never taken. */
public class AgentCursorOverlayTest {
    private static boolean fxAvailable;

    private static final class ManualClock implements LongSupplier {
        long now;
        ManualClock(long start) { this.now = start; }
        @Override public long getAsLong() { return now; }
        void advance(long ms) { now += ms; }
    }

    private static final class CollectingPoster implements AgentCursorOverlay.FxPoster {
        final List<Runnable> tasks = new ArrayList<Runnable>();
        @Override public void post(Runnable task) { tasks.add(task); }
    }

    @BeforeClass public static void startFx() {
        try {
            new JFXPanel();
            Platform.setImplicitExit(false);
            fxAvailable = true;
        } catch (Throwable t) {
            fxAvailable = false;
        }
    }

    @Before public void requireFx() {
        Assume.assumeTrue("JavaFX Toolkit unavailable in this environment", fxAvailable);
    }

    private static void fx(final Runnable r) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(r, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    private static <T> T fxGet(final java.util.concurrent.Callable<T> c) throws Exception {
        FutureTask<T> task = new FutureTask<T>(c);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static void sizeView(AgentCursorOverlay overlay, double w, double h) throws Exception {
        fx(() -> {
            Parent root = (Parent) overlay.view();
            root.resize(w, h);
            root.applyCss();
            root.layout();
        });
    }

    private static int nonZeroAlphaPixels(Canvas canvas, int x0, int y0, int w, int h) {
        javafx.scene.SnapshotParameters params = new javafx.scene.SnapshotParameters();
        params.setFill(javafx.scene.paint.Color.TRANSPARENT);
        javafx.scene.image.WritableImage img = canvas.snapshot(params, null);
        javafx.scene.image.PixelReader pr = img.getPixelReader();
        int count = 0;
        for (int y = Math.max(0, y0); y < Math.min((int) img.getHeight(), y0 + h); y++) {
            for (int x = Math.max(0, x0); x < Math.min((int) img.getWidth(), x0 + w); x++) {
                if (((pr.getArgb(x, y) >>> 24) & 0xff) != 0) count++;
            }
        }
        return count;
    }

    @Test
    public void viewAndAllDescendantsAreMouseTransparentAndNeverCreateWindows() throws Exception {
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> {
            AgentCursorOverlay overlay = new AgentCursorOverlay();
            holder[0] = overlay;
            assertNotNull(overlay.view());
            assertTrue(overlay.view().isMouseTransparent());
            assertTrue(overlay.view() instanceof StackPane);
            for (Node child : ((StackPane) overlay.view()).getChildren()) {
                assertTrue(child.isMouseTransparent());
            }
            overlay.aim(1L, 1L, 50, 60, true, "browsing", null);
            overlay.clearAndStop();
        });
        fx(() -> { });
        assertTrue(holder[0].view().isMouseTransparent());
        assertTrue(holder[0].canvasNode().isMouseTransparent());
    }

    @Test
    public void mouseEventsFiredAtViewCanvasAndParentNeverChangeModelState() throws Exception {
        ManualClock ca = new ManualClock(1000);
        ManualClock cb = new ManualClock(1000);
        CollectingPoster pa = new CollectingPoster();
        CollectingPoster pb = new CollectingPoster();
        AgentCursorMotionModel ma = new AgentCursorMotionModel(ca);
        AgentCursorMotionModel mb = new AgentCursorMotionModel(cb);
        AgentCursorOverlay a = new AgentCursorOverlay(ma, pa);
        AgentCursorOverlay b = new AgentCursorOverlay(mb, pb);

        a.setViewportMapping(20, 30, 800, 500, 1600, 1000);
        b.setViewportMapping(20, 30, 800, 500, 1600, 1000);
        a.aim(42L, 1L, 200, 150, true, "browsing", null);
        b.aim(42L, 1L, 200, 150, true, "browsing", null);
        ca.advance(40);
        cb.advance(40);
        a.aim(42L, 2L, 900, 700, true, "browsing", null);
        b.aim(42L, 2L, 900, 700, true, "browsing", null);

        fx(() -> {
            StackPane host = new StackPane(a.view());
            host.resize(800, 600);
            host.applyCss();
            host.layout();
            Scene scene = new Scene(host, 800, 600);
            assertNotNull(scene);

            javafx.event.EventType<MouseEvent>[] types = new javafx.event.EventType[]{
                    MouseEvent.MOUSE_MOVED, MouseEvent.MOUSE_DRAGGED, MouseEvent.MOUSE_PRESSED,
                    MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED, MouseEvent.MOUSE_ENTERED,
                    MouseEvent.MOUSE_EXITED
            };
            double[] coords = {0, 0, -50, -80, 799, 599, 400, 300, 1200, -300};

            for (int step = 0; step < 30; step++) {
                double mx = coords[(step * 2) % coords.length];
                double my = coords[(step * 2 + 1) % coords.length];
                for (javafx.event.EventType<MouseEvent> type : types) {
                    MouseEvent evt = new MouseEvent(type, mx, my, mx + 100, my + 100,
                            step % 2 == 0 ? MouseButton.PRIMARY : MouseButton.SECONDARY, 1,
                            false, true, false, false, true, false, false, false, false, false, null);
                    a.view().fireEvent(evt);
                    a.canvasNode().fireEvent(evt);
                    Event.fireEvent(a.view(), evt);
                    Event.fireEvent(host, evt);
                }
                ca.advance(17);
                cb.advance(17);
                a.model().tick(ca.now);
                b.model().tick(cb.now);

                long now = ca.now;
                assertEquals(mb.getCurrentCssX(now), ma.getCurrentCssX(now), 0.0);
                assertEquals(mb.getCurrentCssY(now), ma.getCurrentCssY(now), 0.0);
                assertEquals(mb.getTargetCssX(), ma.getTargetCssX(), 0.0);
                assertEquals(mb.getTargetCssY(), ma.getTargetCssY(), 0.0);
                assertEquals(mb.getMoveProgress(now), ma.getMoveProgress(now), 0.0);
                assertEquals(mb.getScale(now), ma.getScale(now), 0.0);
                assertEquals(mb.getCursorAlpha(now), ma.getCursorAlpha(now), 0.0);
                assertEquals(mb.getRings().size(), ma.getRings().size());
                assertEquals(mb.getHints().size(), ma.getHints().size());
                assertEquals(mb.getTrail(now).size(), ma.getTrail(now).size());
            }
        });
    }

    @Test
    public void staleQueuedTasksCannotResurrectCanvasAfterClearAndStop() throws Exception {
        ManualClock clock = new ManualClock(5000);
        CollectingPoster poster = new CollectingPoster();
        AgentCursorMotionModel model = new AgentCursorMotionModel(clock);
        AgentCursorOverlay overlay = new AgentCursorOverlay(model, poster);
        sizeView(overlay, 800, 600);

        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);
        poster.tasks.clear();
        overlay.aim(1L, 1L, 200, 200, true, "browsing", null);
        overlay.press(1L, 1L, 200, 200);
        assertTrue("model updated synchronously on caller thread", model.isCursorVisible());
        assertEquals(200.0, model.getCurrentCssX(clock.now), 0.0);
        assertTrue("render tasks queued", poster.tasks.size() >= 2);

        List<Runnable> stale = new ArrayList<Runnable>(poster.tasks);
        poster.tasks.clear();
        overlay.clearAndStop();
        assertFalse(model.isActive());
        assertTrue(model.isClearPending());
        assertFalse(poster.tasks.isEmpty());
        List<Runnable> clears = new ArrayList<Runnable>(poster.tasks);

        fx(() -> {
            for (Runnable r : clears) r.run();
            for (Runnable r : stale) r.run();
            for (Runnable r : clears) r.run();
        });

        assertFalse(model.isActive());
        assertFalse(model.isClearPending());
        assertFalse(overlay.isTimerRunning());
        fx(() -> assertEquals("canvas stays completely clean after stale tasks run", 0,
                nonZeroAlphaPixels(overlay.canvasNode(), 0, 0, 800, 600)));

        overlay.aim(2L, 1L, 200, 200, true, "browsing", null);
        List<Runnable> next = new ArrayList<Runnable>(poster.tasks);
        poster.tasks.clear();
        fx(() -> {
            for (Runnable r : next) r.run();
            assertTrue(nonZeroAlphaPixels(overlay.canvasNode(), 195, 195, 30, 30) > 0);
        });
        assertTrue("new epoch after clearAndStop still renders", model.isEpochBound() && model.getSessionEpoch() == 2L);
        overlay.clearAndStop();
        fx(() -> {
            List<Runnable> rest = new ArrayList<Runnable>(poster.tasks);
            poster.tasks.clear();
            for (Runnable r : rest) r.run();
        });
    }

    @Test
    public void defaultPosterClearFromBackgroundThreadLeavesCanvasCleanAndTimerStopped() throws Exception {
        final ManualClock clock = new ManualClock(10_000L);
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> {
            AgentCursorOverlay overlay = new AgentCursorOverlay(new AgentCursorMotionModel(clock), new AgentCursorOverlay.FxPoster() {
                @Override public void post(Runnable task) { Platform.runLater(task); }
            });
            holder[0] = overlay;
        });
        final AgentCursorOverlay overlay = holder[0];
        sizeView(overlay, 800, 600);
        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);

        Thread worker = new Thread(() -> {
            overlay.aim(7L, 1L, 300, 300, true, "clicking", null);
            overlay.press(7L, 1L, 300, 300);
        });
        worker.start();
        worker.join(5000);

        fx(() -> {
            assertTrue(overlay.isTimerRunning());
            assertTrue(nonZeroAlphaPixels(overlay.canvasNode(), 290, 290, 30, 30) > 0);
        });

        overlay.clearAndStop();
        fx(() -> {
            assertFalse(overlay.model().isActive());
            assertFalse(overlay.isTimerRunning());
            assertEquals(0, nonZeroAlphaPixels(overlay.canvasNode(), 0, 0, 800, 600));
        });
    }

    @Test
    public void timerRunsOnlyWhileActiveAndStopsAfterIdleFadeOrDisable() throws Exception {
        final ManualClock clock = new ManualClock(1000L);
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> holder[0] = new AgentCursorOverlay(new AgentCursorMotionModel(clock), new AgentCursorOverlay.FxPoster() {
            @Override public void post(Runnable task) { Platform.runLater(task); }
        }));
        AgentCursorOverlay overlay = holder[0];
        sizeView(overlay, 800, 600);
        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);

        overlay.aim(1L, 1L, 400, 300, true, "browsing", null);
        fx(() -> { });
        // 首次直接落位后画面静态：保持 alpha=1 可见并保留像素，但 AnimationTimer 停止、仅挂一次淡出唤醒
        assertFalse(overlay.isTimerRunning());
        assertFalse(overlay.model().isActive());
        assertEquals(1.0, overlay.model().getCursorAlpha(clock.now), 0.0);

        clock.advance(2_000L);
        fx(() -> overlay.runPendingFrameOnFx());
        assertFalse(overlay.isTimerRunning());
        assertEquals(1.0, overlay.model().getCursorAlpha(clock.now), 0.0);
        clock.advance(AgentCursorMotionModel.IDLE_FADE_DELAY_MS + 150L - 2_000L);
        fx(() -> overlay.runPendingFrameOnFx());
        assertTrue("淡出窗口内恢复逐帧 timer", overlay.isTimerRunning());
        clock.advance(AgentCursorMotionModel.IDLE_FADE_DURATION_MS);
        fx(() -> overlay.runPendingFrameOnFx());
        assertFalse(overlay.isTimerRunning());
        assertFalse(overlay.model().isActive());

        overlay.aim(1L, 2L, 420, 320, true, "browsing", null);
        fx(() -> { });
        assertTrue(overlay.isTimerRunning());

        overlay.setEnabled(false);
        assertFalse(overlay.isEnabled());
        fx(() -> {
            assertFalse(overlay.isTimerRunning());
            assertEquals(0, nonZeroAlphaPixels(overlay.canvasNode(), 0, 0, 800, 600));
        });

        overlay.aim(1L, 3L, 420, 320, true, "browsing", null);
        fx(() -> { });
        assertFalse(overlay.isTimerRunning());
        assertFalse(overlay.model().isCursorVisible());

        overlay.setEnabled(true);
        assertTrue(overlay.isEnabled());
    }

    @Test
    public void smoothGlideKeepsAnimationTimerRunningUntilLandingAndFeedbackFinish() throws Exception {
        final ManualClock clock = new ManualClock(1000L);
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> holder[0] = new AgentCursorOverlay(new AgentCursorMotionModel(clock), new AgentCursorOverlay.FxPoster() {
            @Override public void post(Runnable task) { Platform.runLater(task); }
        }));
        AgentCursorOverlay overlay = holder[0];
        sizeView(overlay, 800, 600);
        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);

        overlay.aim(1L, 1L, 100, 100, true, "browsing", null);
        fx(overlay::runPendingFrameOnFx);
        assertFalse(overlay.isTimerRunning());

        overlay.aim(1L, 2L, 500, 300, true, "clicking", "点击");
        overlay.press(1L, 7L, 500, 300);
        overlay.release(1L, 7L, true, false, "已完成");
        fx(overlay::runPendingFrameOnFx);
        assertTrue("未到位就发起点击后 overlay 进入逐帧滑行", overlay.isTimerRunning());
        assertEquals(100.0, overlay.model().getCurrentCssX(clock.now), 0.0);

        double midX = 0.0;
        for (int i = 0; i < 4; i++) {
            clock.advance(15L);
            fx(overlay::runPendingFrameOnFx);
            midX = overlay.model().getCurrentCssX(clock.now);
            assertTrue("每 15ms 都在推进且未瞬移", midX > 100.0 && midX < 500.0);
            assertTrue(overlay.isTimerRunning());
        }
        final double midXFinal = midX;
        final double midYFinal = overlay.model().getCurrentCssY(clock.now);
        assertTrue("途中光标位置已绘到画布", fxGet(() -> nonZeroAlphaPixels(overlay.canvasNode(),
                (int) midXFinal - 12, (int) midYFinal - 12, 30, 30)) > 0);

        for (int i = 0; i < 250 && overlay.isTimerRunning(); i++) {
            clock.advance(16L);
            fx(overlay::runPendingFrameOnFx);
        }
        assertEquals("滑行结束后位置精确到目标", 500.0, overlay.model().getCurrentCssX(clock.now), 0.0);
        assertEquals("按压与结果合并为一组三层波纹且已播放", 1L, overlay.model().getTotalRingsCreated());
        assertFalse("反馈与拖尾全部播完后停表", overlay.isTimerRunning());
        overlay.clearAndStop();
        fx(() -> { });
    }

    @Test
    public void invalidViewportMappingDrawsNoCursorPointsAndRecoversOnValidMapping() throws Exception {
        final ManualClock clock = new ManualClock(500L);
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> holder[0] = new AgentCursorOverlay(new AgentCursorMotionModel(clock), new AgentCursorOverlay.FxPoster() {
            @Override public void post(Runnable task) { Platform.runLater(task); }
        }));
        AgentCursorOverlay overlay = holder[0];
        sizeView(overlay, 800, 600);
        overlay.setViewportMapping(0, 0, 800, 600, 0, 600);
        overlay.aim(1L, 1L, 200, 200, true, "browsing", null);
        fx(() -> assertEquals(0, nonZeroAlphaPixels(overlay.canvasNode(), 190, 190, 40, 40)));

        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);
        fx(() -> assertTrue(nonZeroAlphaPixels(overlay.canvasNode(), 195, 195, 30, 30) > 0));
    }

    @Test
    public void staticHoldKeepsPixelsWithoutTimerAndFadesOnlyInFadeWindow() throws Exception {
        final ManualClock clock = new ManualClock(10_000L);
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> holder[0] = new AgentCursorOverlay(new AgentCursorMotionModel(clock), new AgentCursorOverlay.FxPoster() {
            @Override public void post(Runnable task) { Platform.runLater(task); }
        }));
        AgentCursorOverlay overlay = holder[0];
        sizeView(overlay, 800, 600);
        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);

        overlay.aim(1L, 1L, 300, 300, true, "browsing", null);
        fx(overlay::runPendingFrameOnFx);
        assertTrue(fxGet(() -> nonZeroAlphaPixels(overlay.canvasNode(), 290, 290, 40, 40) > 0));
        assertFalse(overlay.isTimerRunning());
        assertTrue(fxGet(overlay::isIdleWakeupScheduled));

        clock.advance(10_000L);   // +10s
        fx(overlay::runPendingFrameOnFx);
        assertEquals(1.0, overlay.model().getCursorAlpha(clock.now), 0.0);
        assertFalse(overlay.model().isActiveAt(clock.now));
        assertFalse(overlay.isTimerRunning());
        assertTrue(fxGet(overlay::isIdleWakeupScheduled));
        assertTrue("静态保持期不清画布，光标像素仍在", fxGet(() -> nonZeroAlphaPixels(overlay.canvasNode(), 290, 290, 40, 40) > 0));

        clock.advance(15_000L);   // +25s
        fx(overlay::runPendingFrameOnFx);
        assertEquals(1.0, overlay.model().getCursorAlpha(clock.now), 0.0);
        assertFalse(overlay.model().isActiveAt(clock.now));
        assertFalse(overlay.isTimerRunning());
        assertTrue(fxGet(overlay::isIdleWakeupScheduled));
        assertTrue(fxGet(() -> nonZeroAlphaPixels(overlay.canvasNode(), 290, 290, 40, 40) > 0));

        clock.advance(5_150L);    // +30.15s 进入 300ms 淡出窗
        fx(overlay::runPendingFrameOnFx);
        assertTrue(overlay.model().isActiveAt(clock.now));
        assertTrue(overlay.isTimerRunning());
        assertEquals(0.5, overlay.model().getCursorAlpha(clock.now), 1e-6);

        clock.advance(200L);      // +30.35s 淡出结束
        fx(overlay::runPendingFrameOnFx);
        assertEquals(0.0, overlay.model().getCursorAlpha(clock.now), 0.0);
        assertFalse(overlay.isTimerRunning());
        assertFalse(fxGet(overlay::isIdleWakeupScheduled));
        assertEquals(0, (int) fxGet(() -> nonZeroAlphaPixels(overlay.canvasNode(), 290, 290, 40, 40)));
        overlay.clearAndStop();
        fx(() -> { });
    }

    @Test
    public void scheduledWakeupFiresIntoFadeAndIsCancelledByClearOrSupersededByNewAction() throws Exception {
        final ManualClock clock = new ManualClock(50_000L);
        final AgentCursorOverlay[] holder = new AgentCursorOverlay[1];
        fx(() -> holder[0] = new AgentCursorOverlay(new AgentCursorMotionModel(clock), new AgentCursorOverlay.FxPoster() {
            @Override public void post(Runnable task) { Platform.runLater(task); }
        }));
        AgentCursorOverlay overlay = holder[0];
        sizeView(overlay, 800, 600);
        overlay.setViewportMapping(0, 0, 800, 600, 800, 600);

        // 1) 真实 PauseTransition 短延时唤醒：静态期 timer 停，到点唤醒后进入淡出并重新拉起 timer
        overlay.aim(1L, 1L, 300, 300, true, "browsing", null);
        fx(overlay::runPendingFrameOnFx);
        assertFalse(overlay.isTimerRunning());
        clock.advance(AgentCursorMotionModel.IDLE_FADE_DELAY_MS + 100L);
        fx(() -> overlay.scheduleIdleWakeupOnFx(30L));
        assertTrue(fxGet(overlay::isIdleWakeupScheduled));

        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline && !overlay.isTimerRunning()) {
            Thread.sleep(20L);
            fx(() -> { });
        }
        assertTrue("单次唤醒到期后 requestRender 触发淡出并拉起 timer", overlay.isTimerRunning());
        clock.advance(AgentCursorMotionModel.IDLE_FADE_DURATION_MS);
        fx(overlay::runPendingFrameOnFx);
        assertFalse(overlay.isTimerRunning());
        assertFalse(fxGet(overlay::isIdleWakeupScheduled));

        // 2) clearAndStop 取消待执行唤醒：到期后不复活、不重画
        overlay.aim(1L, 2L, 320, 320, true, "browsing", null);
        clock.advance(500L);
        fx(overlay::runPendingFrameOnFx);
        assertFalse(overlay.isTimerRunning());
        fx(() -> overlay.scheduleIdleWakeupOnFx(40L));
        overlay.clearAndStop();
        fx(() -> { });
        Thread.sleep(150L);
        fx(() -> { });
        assertFalse(overlay.isTimerRunning());
        assertFalse(fxGet(overlay::isIdleWakeupScheduled));
        assertFalse(overlay.model().isCursorVisible());
        assertEquals(0, (int) fxGet(() -> nonZeroAlphaPixels(overlay.canvasNode(), 0, 0, 800, 600)));

        // 3) 静态等待期新动作 / 禁用以旧换新：旧唤醒被取消，不残留悬挂
        overlay.setEnabled(true);
        overlay.aim(2L, 1L, 350, 350, true, "browsing", null);
        fx(overlay::runPendingFrameOnFx);
        assertFalse(overlay.isTimerRunning());
        assertTrue(fxGet(overlay::isIdleWakeupScheduled));
        fx(() -> overlay.scheduleIdleWakeupOnFx(60_000L));
        overlay.press(2L, 5L, 350, 350);
        fx(overlay::runPendingFrameOnFx);
        clock.advance(AgentCursorMotionModel.RIPPLE_GROUP_DURATION_MS + 50L);   // 三层波纹最长周期 930ms 播完回到静态保持
        fx(overlay::runPendingFrameOnFx);
        assertFalse(overlay.isTimerRunning());
        assertTrue(fxGet(overlay::isIdleWakeupScheduled));

        overlay.setEnabled(false);
        fx(() -> { });
        assertFalse(overlay.isTimerRunning());
        assertFalse(fxGet(overlay::isIdleWakeupScheduled));
    }
}
