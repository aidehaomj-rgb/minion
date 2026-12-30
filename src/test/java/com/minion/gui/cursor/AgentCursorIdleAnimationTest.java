package com.minion.gui.cursor;

import com.minion.core.config.Config;
import com.minion.gui.Motion;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.function.LongSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** 光标静止降载（ui.cursor.idleAnimation.enabled，默认关）：静止的思考 / 加载不再维持呼吸动画，移动、按压、波纹照常 */
public class AgentCursorIdleAnimationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    static final class ManualClock implements LongSupplier {
        long now;
        ManualClock(long start) { now = start; }
        void advance(long ms) { now += ms; }
        @Override public long getAsLong() { return now; }
    }

    /** 让光标先落到一个位置并等滑行结束，之后只剩呼吸 */
    private static void settle(AgentCursorMotionModel m, ManualClock clock, String phase) {
        assertTrue(m.aim(1L, 1L, 120, 120, true, phase, null));
        clock.advance(600L);
    }

    @Test public void aModelWithoutWiringKeepsTheOldBreathingContract() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        settle(m, clock, "thinking");
        assertTrue(m.isBreathing());
        assertTrue("没有接开关时呼吸动画照旧", m.isActiveAt(clock.now));
        assertNotEquals("呼吸光晕仍然起伏", 10.5, m.getHaloRadius(clock.now + 300L), 1e-9);
    }

    @Test public void idleAnimationOffStopsBreathingFramesButKeepsTheBreathingFlagAndThePointer() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.setIdleAnimationSupplier(() -> false);
        settle(m, clock, "thinking");
        assertTrue("isBreathing 的契约不变", m.isBreathing());
        assertFalse("静止的思考不再逐帧驱动", m.isActiveAt(clock.now));
        assertEquals(10.5, m.getHaloRadius(clock.now), 1e-9);
        assertEquals(10.5, m.getHaloRadius(clock.now + 150L), 1e-9);
        assertEquals(10.5, m.getHaloRadius(clock.now + 300L), 1e-9);
        assertEquals(10.5, m.getHaloRadius(clock.now + 450L), 1e-9);
        assertTrue("指针本身照常显示", m.isCursorVisible());
        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);

        assertTrue(m.aim(1L, 2L, 120, 120, false, "loading", null));
        clock.advance(600L);
        assertTrue(m.isBreathing());
        assertFalse(m.isActiveAt(clock.now));
        assertEquals(10.5, m.getHaloRadius(clock.now + 300L), 1e-9);
    }

    @Test public void switchingTheSupplierBackOnRestoresTheAnimation() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.setIdleAnimationSupplier(() -> false);
        settle(m, clock, "thinking");
        assertFalse(m.isActiveAt(clock.now));
        m.setIdleAnimationSupplier(() -> true);
        assertTrue(m.isActiveAt(clock.now));
        assertNotEquals(10.5, m.getHaloRadius(clock.now + 300L), 1e-9);
    }

    @Test public void aNullSupplierIsIgnoredAndABrokenOneFallsBackToAnimating() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.setIdleAnimationSupplier(() -> false);
        m.setIdleAnimationSupplier(null);
        settle(m, clock, "thinking");
        assertFalse("传 null 不改原来的开关", m.isActiveAt(clock.now));
        m.setIdleAnimationSupplier(() -> { throw new IllegalStateException("配置读不了"); });
        assertTrue("开关来源出错时按开着处理，不让光标卡死", m.isActiveAt(clock.now));
    }

    @Test public void newAimsAndPressesStillAnimateWhileIdleAnimationIsOffAndThenReturnToRest() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.setIdleAnimationSupplier(() -> false);
        assertTrue(m.aim(1L, 1L, 40, 40, true, "browsing", null));   // 先落位：第一次是直接出现，没有滑行
        clock.advance(600L);
        assertTrue(m.aim(1L, 2L, 300, 200, true, "thinking", null));
        assertTrue("滑行途中照常逐帧驱动", m.isActiveAt(clock.now));
        clock.advance(100L);
        assertTrue(m.isActiveAt(clock.now));
        clock.advance(600L);
        assertFalse("滑行结束回到静止", m.isActiveAt(clock.now));

        assertTrue(m.aim(1L, 3L, 300, 200, true, "clicking", null));
        assertTrue(m.press(1L, 4L, 300, 200));
        assertTrue("按压缩放照常", m.isActiveAt(clock.now));
        assertEquals(AgentCursorMotionModel.PRESS_SCALE_DURATION_MS, 90L);
        clock.advance(AgentCursorMotionModel.PRESS_SCALE_DURATION_MS + AgentCursorMotionModel.SCALE_RESTORE_DURATION_MS + 200L);
        assertTrue(m.release(1L, 5L, true, false, "已点击"));
        clock.advance(6000L);
        assertFalse("按压和波纹都过期后回到静止", m.isActiveAt(clock.now));
    }

    @Test public void clearingOrDisablingLeavesNoResidue() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.setIdleAnimationSupplier(() -> false);
        settle(m, clock, "thinking");
        m.clearAndStop();
        assertFalse(m.isActiveAt(clock.now));
        assertFalse("清掉以后不留残影", m.isCursorVisible());

        ManualClock clock2 = new ManualClock(1000);
        AgentCursorMotionModel n = new AgentCursorMotionModel(clock2);
        n.setEnabled(true);
        n.setIdleAnimationSupplier(() -> false);
        settle(n, clock2, "thinking");
        n.setEnabled(false);
        assertFalse("会话失活以后不再驱动", n.isActiveAt(clock2.now));
    }

    @Test public void theIdleAnimationFlagIsReadFromTheConfigAndDefaultsToOff() throws Exception {
        Config c = Config.load(tmp.newFolder().toPath());
        assertFalse("默认关", Motion.cursorIdleAnimation(c));
        c.setTransient("ui.cursor.idleAnimation.enabled", "true");
        assertTrue(Motion.cursorIdleAnimation(c));
        c.setTransient("ui.cursor.idleAnimation.enabled", "false");
        assertFalse(Motion.cursorIdleAnimation(c));
        assertFalse("没有配置时按关", Motion.cursorIdleAnimation(null));
    }

    /** 应用配置是进程级的私有的，测试里不碰它：接线本身按源码核对 */
    @Test public void theOverlayWiresTheIdleAnimationFlagIntoItsModel() throws Exception {
        java.io.File source = new java.io.File("src/main/java/com/minion/gui/cursor/AgentCursorOverlay.java");
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", source.isFile());
        String text = new String(java.nio.file.Files.readAllBytes(source.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        String wiring = "this.model.setIdleAnimationSupplier(com.minion.gui.Motion::cursorIdleAnimation);";
        assertEquals("光标覆盖层里应当恰好接一次静止呼吸动画的开关", 1, countOf(text, wiring));
        int glide = text.indexOf("this.model.setSmoothGlideSupplier(com.minion.gui.Motion::cursorSmoothGlide);");
        int idle = text.indexOf(wiring);
        assertTrue("紧挨着平滑滑行的接线", glide > 0 && idle > glide);
        String model = new String(java.nio.file.Files.readAllBytes(
                new java.io.File("src/main/java/com/minion/gui/cursor/AgentCursorMotionModel.java").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(countOf(model, "isBreathing() && idleAnimationActive() && pointerShown && hasRealPosition") == 1);
        assertTrue(countOf(model, "if (!isBreathing() || !idleAnimationActive()) return 10.5;") == 1);
    }

    private static int countOf(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) n++;
        return n;
    }
}
