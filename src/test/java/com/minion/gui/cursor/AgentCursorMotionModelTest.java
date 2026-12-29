package com.minion.gui.cursor;

import org.junit.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.List;
import java.util.function.LongSupplier;

import static org.junit.Assert.*;

/** Pure-model deterministic tests: manual clock, no sleeps, no JavaFX Toolkit. */
public class AgentCursorMotionModelTest {
    private static final class ManualClock implements LongSupplier {
        long now;
        ManualClock(long start) { this.now = start; }
        @Override public long getAsLong() { return now; }
        void advance(long ms) { now += ms; }
    }

    private static final double EPS = 1e-9;

    @Test
    public void firstAimLandsDirectlyAtTargetWithoutOriginJump() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        assertTrue(m.aim(7L, 1L, 320.5, 240.25, true, "browsing", null));
        assertTrue(m.isCursorVisible());
        assertEquals(320.5, m.getCurrentCssX(1000), EPS);
        assertEquals(240.25, m.getCurrentCssY(1000), EPS);
        assertEquals(1.0, m.getMoveLinearProgress(1000), EPS);
    }

    @Test
    public void bezierArcAndEaseInOutCubicSpeedAndExactEndpoints() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 0.0, 0.0, true, "browsing", null);
        clock.advance(200);
        assertTrue(m.aim(1L, 2L, 400.0, 0.0, true, "browsing", null));

        long start = clock.now;
        long dur = m.getMoveDurationMs();
        assertEquals("waypoint 途经点时长 clamp(round(1.4*d), 240, 700)", 560L, dur);
        assertEquals(0.0, m.getCurrentCssX(start), 0.0);
        assertEquals(0.0, m.getCurrentCssY(start), 0.0);

        double endX = m.getCurrentCssX(start + dur);
        double endY = m.getCurrentCssY(start + dur);
        assertEquals(400.0, endX, 0.0);
        assertEquals(0.0, endY, 0.0);

        double uMid = AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, 0.5);
        double midX = m.getCurrentCssX(start + dur / 2L);
        double midY = m.getCurrentCssY(start + dur / 2L);
        assertEquals("模型中点进度精确等于 cubic-bezier(.6,0,.2,1) 求值", uMid * 400.0, midX, 1e-6);
        assertTrue("bezier control point offset bends the arc off the chord", Math.abs(midY) > 1.0);

        assertTrue("Antigravity 曲线起笔快于旧线性一半进度", m.getMoveProgress(start + dur / 4L) < 0.1);
        assertTrue("中点进度 >0.7", m.getMoveProgress(start + dur / 2L) > 0.7);
        assertTrue("收尾长缓不顿挫", 1.0 - m.getMoveProgress(start + Math.round(0.75 * dur)) < 0.05);
        assertEquals(0.0, AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, 0.0), 0.0);
        assertEquals(1.0, AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, 1.0), 0.0);
    }

    private static double distance(AgentCursorMotionModel m, long t0, long t1) {
        double dx = m.getCurrentCssX(t1) - m.getCurrentCssX(t0);
        double dy = m.getCurrentCssY(t1) - m.getCurrentCssY(t0);
        return Math.hypot(dx, dy);
    }

    @Test
    public void droppedFramesCatchUpByAbsoluteElapsedTime() {
        ManualClock c1 = new ManualClock(0);
        ManualClock c2 = new ManualClock(0);
        AgentCursorMotionModel a = new AgentCursorMotionModel(c1);
        AgentCursorMotionModel b = new AgentCursorMotionModel(c2);
        a.aim(1L, 1L, 10, 20, true, "browsing", null);
        b.aim(1L, 1L, 10, 20, true, "browsing", null);
        c1.advance(200);
        c2.advance(200);
        a.aim(1L, 2L, 500, 380, true, "browsing", null);
        b.aim(1L, 2L, 500, 380, true, "browsing", null);

        for (int t = 5; t <= 150; t += 5) {
            c1.advance(5);
            a.tick(c1.now);
        }
        c2.advance(155);
        assertEquals(a.getCurrentCssX(355), b.getCurrentCssX(355), EPS);
        assertEquals(a.getCurrentCssY(355), b.getCurrentCssY(355), EPS);
    }

    @Test
    public void newAimMidFlightContinuesFromCurrentDisplayPositionWithoutJump() {
        ManualClock clock = new ManualClock(100);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(5L, 1L, 0, 0, true, "browsing", null);
        clock.advance(20);
        m.aim(5L, 2L, 300, 200, true, "browsing", null);
        clock.advance(60);
        double beforeX = m.getCurrentCssX(clock.now);
        double beforeY = m.getCurrentCssY(clock.now);
        assertTrue(m.aim(5L, 3L, 600, 100, true, "browsing", null));
        assertEquals(beforeX, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(beforeY, m.getCurrentCssY(clock.now), 0.0);
        assertEquals(600.0, m.getTargetCssX(), 0.0);
        assertEquals(100.0, m.getTargetCssY(), 0.0);
    }

    @Test
    public void moveDurationUsesAntigravityWaypointAndTargetTiers() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 0, 0, true, "browsing", null);
        clock.advance(100);
        m.aim(1L, 2L, 5, 0, true, "browsing", null);
        assertEquals(240L, m.getMoveDurationMs());
        clock.advance(300);
        double curWay = m.getCurrentCssX(clock.now);
        m.aim(1L, 3L, curWay + 200.0, 0, true, "browsing", null);
        assertEquals(280L, m.getMoveDurationMs());
        clock.advance(800);
        m.aim(1L, 4L, 5000, 0, true, "browsing", null);
        assertEquals(700L, m.getMoveDurationMs());

        m.clearAndStop();
        m.aim(2L, 1L, 0, 0, true, "clicking", null);
        clock.advance(100);
        assertTrue(m.press(2L, 11L, 5, 0));
        assertEquals("target 短滑下限 120ms", 120L, m.getMoveDurationMs());
        clock.advance(300);
        m.tick(clock.now);
        double midTarget = m.getCurrentCssX(clock.now) + 400.0;
        assertTrue(m.press(2L, 12L, midTarget, 0));
        assertEquals("target 短滑 0.45*d 精确档（d≈400 → 180ms）", 180L, m.getMoveDurationMs());
        clock.advance(500);
        m.tick(clock.now);
        assertTrue(m.press(2L, 13L, 1000, 0));
        assertEquals("target 短滑上限 220ms", 220L, m.getMoveDurationMs());
    }

    @Test
    public void viewportMappingExactWithOffsetAndScaleAndInvalidIgnored() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        assertEquals(0, Double.compare(12.5, m.mapViewX(12.5)));

        m.setViewportMapping(20, 30, 800, 500, 1600, 1000);
        assertTrue(m.isMappingValid());
        assertEquals(820.0, m.mapViewX(1600), 0.0);
        assertEquals(530.0, m.mapViewY(1000), 0.0);
        assertEquals(20 + 333.25 * 800.0 / 1600.0, m.mapViewX(333.25), 1e-12);
        assertEquals(30 + 222.75 * 500.0 / 1000.0, m.mapViewY(222.75), 1e-12);

        m.aim(1L, 1L, 1600, 1000, true, "browsing", null);
        assertEquals(820.0, m.getCurrentViewX(0), 1e-9);
        assertEquals(530.0, m.getCurrentViewY(0), 1e-9);

        m.setViewportMapping(20, 30, 800, 500, 0, 1000);
        assertFalse(m.isMappingValid());
        assertTrue(Double.isNaN(m.mapViewX(100)));
        m.setViewportMapping(20, 30, 800, 500, 1600, 0);
        assertFalse(m.isMappingValid());
        m.setViewportMapping(20, 30, 0, 500, 1600, 1000);
        assertFalse(m.isMappingValid());
        assertTrue(m.aim(1L, 2L, 50, 60, true, "browsing", null));
        assertTrue(Double.isFinite(m.getCurrentCssX(clock.now)));
        assertTrue(Double.isNaN(m.getCurrentViewX(clock.now)));
    }

    @Test
    public void pressScaleAndIdempotentDedupOnActionSeq() {
        ManualClock clock = new ManualClock(500);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 20, 20, true, "clicking", null);
        assertTrue(m.press(1L, 10L, 250, 260));
        assertEquals("未到位不瞬移到按下点", 20.0, m.getCurrentCssX(clock.now), EPS);
        assertEquals(20.0, m.getCurrentCssY(clock.now), EPS);
        assertEquals("未到位不提前按下缩放", 1.0, m.getScale(clock.now), EPS);
        assertEquals(0L, m.getTotalRingsCreated());
        assertTrue(m.getRings().isEmpty());
        assertTrue(m.isActive());

        advanceSettledAtTarget(m, clock, 250.0, 260.0);
        long burstStart = m.getRings().get(0).getStartMs();
        assertEquals(1.0, m.getScale(burstStart), EPS);
        double midScale = m.getScale(burstStart + AgentCursorMotionModel.PRESS_SCALE_DURATION_MS / 2L);
        assertTrue("90ms 按压过渡中值处于 0.86 与 1 之间", midScale > 0.86 && midScale < 1.0);
        assertEquals("90ms 末精确缩到 0.86", AgentCursorMotionModel.PRESSED_SCALE,
                m.getScale(burstStart + AgentCursorMotionModel.PRESS_SCALE_DURATION_MS), 1e-9);
        assertEquals("按压脉冲后自动回弹到 1.0",
                1.0, m.getScale(burstStart + AgentCursorMotionModel.PRESS_SCALE_DURATION_MS
                        + AgentCursorMotionModel.SCALE_RESTORE_DURATION_MS), 1e-9);
        assertEquals(1L, m.getTotalRingsCreated());
        assertEquals(1, m.getRings().size());
        assertEquals(3, m.getRings().get(0).getLayers().size());

        assertFalse(m.press(1L, 10L, 999, 999));
        assertFalse(m.press(1L, 10L, 250, 260));
        assertEquals(250.0, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(1L, m.getTotalRingsCreated());
        assertEquals(1, m.getRings().size());

        clock.advance(300);
        assertTrue(m.release(1L, 10L, false, false, "已发送，待核实"));
        clock.advance(200);
        m.tick(clock.now);
        assertEquals(1.0, m.getScale(clock.now), 1e-6);
    }

    private static void advanceSettledAtTarget(AgentCursorMotionModel m, ManualClock clock,
                                               double targetX, double targetY) {
        for (int i = 0; i < 300; i++) {
            clock.advance(10);
            m.tick(clock.now);
            if (m.getPendingEffectCount() == 0 && m.getMoveLinearProgress(clock.now) >= 1.0
                    && Math.hypot(m.getCurrentCssX(clock.now) - targetX, m.getCurrentCssY(clock.now) - targetY) < 1e-9) {
                return;
            }
        }
        fail("光标未在限时内到位并完成待播反馈");
    }

    @Test
    public void releaseColorsOnlyGreenWhenVerifiedAndNotFailed() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(3L, 1L, 100, 100, true, "clicking", null);

        m.press(3L, 1L, 120, 130);
        assertTrue(m.release(3L, 1L, true, false, null));
        assertEquals("未到位不提前变绿", AgentCursorMotionModel.Accent.BLUE_PURPLE, m.getAccent());
        advanceSettledAtTarget(m, clock, 120.0, 130.0);
        assertEquals(AgentCursorMotionModel.Accent.GREEN, m.getAccent());
        List<AgentCursorMotionModel.Ring> rings = m.getActiveRings(clock.now);
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, rings.get(rings.size() - 1).getKind());

        clock.advance(10);
        m.press(3L, 2L, 120, 130);
        assertTrue(m.release(3L, 2L, false, false, "已发送，待核实"));
        assertEquals(AgentCursorMotionModel.Accent.ORANGE, m.getAccent());
        rings = m.getActiveRings(clock.now);
        assertEquals(AgentCursorMotionModel.RingKind.PENDING, rings.get(rings.size() - 1).getKind());
        assertEquals("已发送，待核实", m.getDisplayLabel());

        clock.advance(300);
        m.tick(clock.now);
        m.aim(3L, 2L, 300, 300, true, "browsing", null);
        clock.advance(10);
        m.press(3L, 3L, 300, 300);
        clock.advance(20);
        assertTrue(m.release(3L, 3L, true, true, "权限被拒绝"));
        advanceSettledAtTarget(m, clock, 300.0, 300.0);
        assertEquals(AgentCursorMotionModel.Accent.RED, m.getAccent());
        double arrivedX = m.getCurrentCssX(clock.now);
        assertEquals(300.0, arrivedX, 0.0);
        clock.advance(40);
        assertEquals(arrivedX, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(AgentCursorMotionModel.RingKind.FAILURE, rings(m).getKind());
        assertEquals("权限被拒绝", m.getDisplayLabel());

        assertTrue(m.release(3L, 4L, false, false, null));
        assertEquals(AgentCursorMotionModel.Accent.ORANGE, m.getAccent());
    }

    private static AgentCursorMotionModel.Ring rings(AgentCursorMotionModel m) {
        List<AgentCursorMotionModel.Ring> list = m.getRings();
        return list.get(list.size() - 1);
    }

    @Test
    public void epochIsolationAndSeqActionSeqOrdering() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        assertFalse(m.isEpochBound());
        assertTrue(m.aim(100L, 5L, 10, 10, true, "browsing", null));
        assertTrue(m.isEpochBound());
        assertEquals(100L, m.getSessionEpoch());

        assertFalse(m.aim(99L, 6L, 50, 50, true, "browsing", null));
        assertFalse(m.aim(101L, 6L, 50, 50, true, "browsing", null));
        assertFalse(m.aim(100L, 5L, 50, 50, true, "browsing", null));
        assertFalse(m.aim(100L, 4L, 50, 50, true, "browsing", null));
        assertEquals(10.0, m.getTargetCssX(), 0.0);
        assertTrue(m.aim(100L, 6L, 60, 60, true, "browsing", null));
        assertFalse(m.press(99L, 7L, 70, 70));
        assertFalse(m.scrollHint(101L, 80, 80, 5));

        assertTrue(m.press(100L, 20L, 70, 70));
        assertTrue("release shares actionSeq and is allowed at equal non-decreasing seq",
                m.release(100L, 20L, true, false, null));
        assertFalse(m.press(100L, 19L, 80, 80));
        assertTrue(m.press(100L, 21L, 80, 80));
        assertFalse("release older than consumed actionSeq is dropped", m.release(100L, 20L, false, false, null));

        m.clearAndStop();
        assertFalse(m.isEpochBound());
        assertTrue(m.aim(200L, 1L, 15, 15, true, "browsing", null));
        assertEquals(200L, m.getSessionEpoch());
        assertFalse("late old-epoch aim after clearAndStop is ignored", m.aim(100L, 999L, 900, 900, true, "browsing", null));
        assertFalse(m.press(100L, 999L, 900, 900));
        assertEquals(15.0, m.getCurrentCssX(clock.now), 0.0);
    }

    @Test
    public void aimWithoutPositionKeepsPointerAtLastPositionAndNeverHidesIt() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        // 从未有过位置时，无坐标状态只更新标签、不画假指针
        assertTrue(m.aim(1L, 1L, 0, 0, false, "typing", "准备"));
        assertFalse("never-aimed cursor stays hidden on status-only update", m.isCursorVisible());

        m.aim(1L, 2L, 111, 222, true, "browsing", null);
        assertTrue(m.isCursorVisible());
        assertTrue("无坐标状态更新（如 typing/thinking）只停住位置更新标签，不把已显示的指针藏起来",
                m.aim(1L, 3L, 999, 999, false, "thinking", null));
        assertTrue(m.isCursorVisible());
        assertEquals(111.0, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(222.0, m.getCurrentCssY(clock.now), 0.0);
        assertEquals("思考中", m.getDisplayLabel());
        assertTrue(m.isBreathing());

        // reduced 模式：关掉呼吸脉动但指针保持静态可见（alpha=1）
        m.setReducedMotion(true);
        assertFalse(m.isBreathing());
        assertTrue(m.isCursorVisible());
        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);

        clock.advance(50);
        m.aim(1L, 4L, 300, 400, true, "typing", null);
        assertTrue(m.isCursorVisible());
        assertEquals(111.0, m.getCurrentCssX(clock.now), EPS);
        assertEquals(222.0, m.getCurrentCssY(clock.now), EPS);
        assertEquals("输入中", m.getDisplayLabel());
    }

    @Test
    public void idleFadeDefaultsTo30sIsConfigurableAndRunningActivityKeepsVisible() {
        // 口径说明（2026-12-24 内网实测修复）：LLM 两次浏览器调用间隔常 5~20s，旧 1.5s+0.3s 隐退让指针 90% 时间隐形；
        // 默认改为 30s 后才开始 300ms 淡出，阈值可经构造参数配置；活动期 supplier 为 true 时保持 alpha=1 不隐退。
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        assertEquals(30_000L, AgentCursorMotionModel.IDLE_FADE_DELAY_MS);
        assertEquals(30_000L, m.getIdleFadeDelayMs());
        m.aim(1L, 1L, 50, 50, true, "browsing", null);

        clock.advance(10_000);   // 模型思考 10s：仍清晰停在原位置，但静态保持期不跑逐帧动画
        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse("static idle hold is visible without per-frame timer", m.isActive());
        clock.advance(19_999);
        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse(m.isActive());
        clock.advance(1);        // 到 30_000ms 边界：进入淡出窗，alpha 仍为 1，timer 恢复逐帧
        assertEquals(1.0, m.getCursorAlpha(clock.now), 1e-9);
        assertTrue(m.isActive());
        clock.advance(150);
        assertEquals(0.5, m.getCursorAlpha(clock.now), 1e-9);
        assertTrue(m.isActive());
        clock.advance(150);
        assertEquals(0.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse("idle faded cursor must let timer stop", m.isActive());
        assertTrue(m.isCursorVisible());

        // 可配置阈值：5s 后开始淡出
        AgentCursorMotionModel custom = new AgentCursorMotionModel(clock, 5_000L);
        custom.aim(1L, 1L, 60, 60, true, "browsing", null);
        assertEquals(5_000L, custom.getIdleFadeDelayMs());
        clock.advance(5_150L);
        assertEquals(0.5, custom.getCursorAlpha(clock.now), 1e-9);

        // 活动期（如本轮 running）保持 alpha=1 不隐退，且同样不因 alpha>0 空转 timer
        custom.setSessionActiveSupplier(() -> true);
        clock.advance(60_000L);
        assertEquals(1.0, custom.getCursorAlpha(clock.now), 0.0);
        assertFalse(custom.isActive());
    }

    @Test
    public void staticHoldRemainingWakeupDelayAndBreathingTransitionWindows() {
        ManualClock clock = new ManualClock(5_000L);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 100, 100, true, "browsing", null);

        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse(m.isActiveAt(clock.now));
        assertEquals(30_000L, m.millisUntilFadeStart(clock.now));

        clock.advance(10_000L);
        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse(m.isActiveAt(clock.now));
        assertEquals(20_000L, m.millisUntilFadeStart(clock.now));

        clock.advance(15_000L);   // +25s
        assertEquals(1.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse(m.isActiveAt(clock.now));
        assertEquals(5_000L, m.millisUntilFadeStart(clock.now));

        clock.advance(5_150L);    // +30.15s 进入淡出窗
        assertEquals(0.5, m.getCursorAlpha(clock.now), 1e-9);
        assertTrue(m.isActiveAt(clock.now));
        assertEquals(0L, m.millisUntilFadeStart(clock.now));

        clock.advance(200L);      // +30.35s 淡出结束
        assertEquals(0.0, m.getCursorAlpha(clock.now), 0.0);
        assertFalse(m.isActiveAt(clock.now));
        assertEquals(-1L, m.millisUntilFadeStart(clock.now));

        // 呼吸光晕相位属于真实连续动画，移动结束后保持期仍需逐帧驱动
        m.aim(1L, 2L, 120, 120, true, "thinking", null);
        clock.advance(400L);
        assertTrue(m.isBreathing());
        assertTrue(m.isActiveAt(clock.now));
        m.setReducedMotion(true);
        assertFalse(m.isActiveAt(clock.now));
    }

    @Test
    public void thinkingAndLoadingBreathingHaloAndUnknownPhaseDefaultColor() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 50, 50, true, "loading", null);
        assertTrue(m.isBreathing());
        double r0 = m.getHaloRadius(1000);
        double r300 = m.getHaloRadius(1300);
        assertEquals("微光静态基准半径 10.5px", 10.5, r0, 1e-9);
        assertEquals("呼吸峰值半径 12.5px（10.5±2）", 12.5, r300, 1e-9);
        assertTrue(m.getHaloRadius(1600) >= 8.5 && m.getHaloRadius(1600) <= 12.5);
        assertEquals(r0, m.getHaloRadius(2200), 1e-9);

        m.aim(1L, 2L, 50, 50, true, "unknown-phase-xyz", "自定义");
        assertFalse(m.isBreathing());
        assertEquals(AgentCursorMotionModel.Accent.BLUE_PURPLE, m.getAccent());
        assertEquals("自定义", m.getDisplayLabel());
    }

    @Test
    public void scrollHintLifespan400msDirectionAndPointerUnchanged() {
        ManualClock clock = new ManualClock(2000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 50, 50, true, "browsing", null);
        assertTrue(m.scrollHint(1L, 90, 110, 42));
        assertEquals(1, m.getHints().size());
        AgentCursorMotionModel.Hint h = m.getHints().get(0);
        assertEquals(1, h.direction());
        assertEquals(0.5, h.alphaAt(2200), 1e-9);
        assertFalse(h.expiredAt(2399));
        assertTrue(h.expiredAt(2400));
        assertEquals(50.0, m.getCurrentCssX(clock.now), 0.0);
        clock.advance(400);
        assertTrue(m.getHints().isEmpty());

        m.scrollHint(1L, 90, 110, -3);
        assertEquals(-1, m.getHints().get(0).direction());
    }

    @Test
    public void clearAndStopResetsStateAndSetsClearPendingFlag() {
        ManualClock clock = new ManualClock(3000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(9L, 1L, 100, 100, true, "clicking", "点这里");
        clock.advance(50);
        m.press(9L, 1L, 120, 120);
        m.release(9L, 1L, false, false, "已发送，待核实");
        m.scrollHint(9L, 120, 120, 10);
        for (int i = 0; i < 5; i++) { clock.advance(10); m.tick(clock.now); }

        m.clearAndStop();
        assertFalse(m.isActive());
        assertTrue(m.isClearPending());
        assertFalse(m.isCursorVisible());
        assertTrue(m.getRings().isEmpty());
        assertTrue(m.getHints().isEmpty());
        assertTrue(m.getTrail(clock.now).isEmpty());
        assertEquals("", m.getDisplayLabel());
        assertFalse(m.isEpochBound());
        assertEquals(0L, m.getTotalRingsCreated());
        assertEquals(0, m.getMoveDurationMs());

        m.markClearHandled();
        assertFalse(m.isClearPending());
    }

    @Test
    public void noDotTrailAndThreeLayerRippleParametersAndCurves() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 0, 0, true, "browsing", null);
        m.aim(1L, 2L, 300, 0, true, "browsing", null);
        for (int i = 0; i < 20; i++) {
            clock.advance(10);
            m.tick(clock.now);
            assertTrue("Antigravity 方案不画拖尾圆点", m.getTrail(clock.now).isEmpty());
        }

        clock.advance(500);
        m.tick(clock.now);
        m.press(1L, 50L, 100, 100);
        advanceSettledAtTarget(m, clock, 100.0, 100.0);
        List<AgentCursorMotionModel.Ring> rings = m.getActiveRings(clock.now);
        assertEquals(1, rings.size());
        AgentCursorMotionModel.Ring group = rings.get(0);
        assertEquals(AgentCursorMotionModel.RingKind.PRESS, group.getKind());
        assertEquals(AgentCursorMotionModel.RIPPLE_GROUP_DURATION_MS, group.getDurationMs());
        assertEquals(930L, group.getDurationMs());
        List<AgentCursorMotionModel.RippleLayer> layers = group.getLayers();
        assertEquals(3, layers.size());
        long s = group.getStartMs();

        AgentCursorMotionModel.RippleLayer l1 = layers.get(0);
        assertTrue(l1.isDisc());
        assertEquals(32.0, l1.getDiameterPx(), 0.0);
        assertEquals(520L, l1.getDurationMs());
        assertEquals(0L, l1.getDelayMs());
        assertEquals(0.5, l1.scaleAt(s), 1e-9);
        assertEquals(1.9, l1.scaleAt(s + 520), 1e-9);
        assertEquals(0.30, l1.alphaAt(s), 1e-9);
        assertEquals(0.0, l1.alphaAt(s + 520), 1e-9);

        AgentCursorMotionModel.RippleLayer l2 = layers.get(1);
        assertFalse(l2.isDisc());
        assertEquals(2.0, l2.getLineWidthPx(), 0.0);
        assertEquals(700L, l2.getDurationMs());
        assertEquals(0L, l2.getDelayMs());
        assertEquals(0.3, l2.scaleAt(s), 1e-9);
        assertEquals(2.4, l2.scaleAt(s + 700), 1e-9);
        assertEquals(1.0, l2.alphaAt(s), 1e-9);
        assertEquals(0.0, l2.alphaAt(s + 700), 1e-9);

        AgentCursorMotionModel.RippleLayer l3 = layers.get(2);
        assertFalse(l3.isDisc());
        assertEquals(1.5, l3.getLineWidthPx(), 0.0);
        assertEquals(820L, l3.getDurationMs());
        assertEquals(110L, l3.getDelayMs());
        assertEquals(0.0, l3.alphaAt(s + 109), 1e-9);
        assertFalse("第三层延迟 110ms 内不绘制", l3.drawableAt(s + 109));
        assertEquals(0.7, l3.alphaAt(s + 110), 1e-9);
        assertTrue(l3.drawableAt(s + 110));
        assertEquals(0.3, l3.scaleAt(s + 110), 1e-9);
        assertEquals(3.1, l3.scaleAt(s + 110 + 820), 1e-9);
        assertEquals(0.0, l3.alphaAt(s + 930), 1e-9);
        assertEquals(16.0, l1.diameterAt(s), 1e-9);
        assertEquals(9.6, l2.diameterAt(s), 1e-9);
    }

    @Test
    public void setEnabledFalseClearsAndBlocksUntilReEnabled() {
        ManualClock clock = new ManualClock(100);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        assertTrue(m.isEnabled());
        m.aim(1L, 1L, 50, 50, true, "browsing", null);
        m.setEnabled(false);
        assertFalse(m.isEnabled());
        assertFalse(m.isActive());
        assertFalse(m.isCursorVisible());
        assertFalse(m.aim(1L, 2L, 80, 80, true, "browsing", null));
        assertFalse(m.press(1L, 2L, 80, 80));
        assertFalse(m.release(1L, 1L, true, false, null));
        assertFalse(m.scrollHint(1L, 50, 50, 1));
        assertTrue(m.getRings().isEmpty());
        assertFalse(m.isCursorVisible());

        m.setEnabled(true);
        assertTrue(m.isEnabled());
        assertTrue(m.aim(55L, 1L, 60, 70, true, "browsing", null));
        assertTrue(m.isCursorVisible());
    }

    @Test
    public void modelIsPureJavaAndHasNoMouseOrJavaFxApi() {
        for (Method method : AgentCursorMotionModel.class.getDeclaredMethods()) {
            for (Class<?> p : method.getParameterTypes()) {
                assertFalse("model must not depend on JavaFX/MouseEvent params: " + method, p.getName().startsWith("javafx."));
            }
            assertFalse(method.getReturnType().getName().startsWith("javafx."));
            assertNoJavaFxGeneric(method.getGenericReturnType());
        }
    }

    private static void assertNoJavaFxGeneric(Type type) {
        String s = type.getTypeName();
        assertFalse("no JavaFX type references: " + s, s.contains("javafx."));
    }
}
