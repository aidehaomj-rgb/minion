package com.minion.gui.cursor;

import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.gui.Motion;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.Assert.*;

/** 纯 Java L0：Antigravity 实测参数平滑轨迹、三层波纹、到位延迟反馈、有界队列、胶囊翻面与回退开关。 */
public class AgentCursorSmoothGlideTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final double EPS = 1e-9;

    private static final class ManualClock implements LongSupplier {
        long now;
        ManualClock(long start) { now = start; }
        @Override public long getAsLong() { return now; }
        void advance(long ms) { now += ms; }
    }

    private static void step(AgentCursorMotionModel m, ManualClock clock, long ms, long stepMs) {
        long end = clock.now + ms;
        while (clock.now < end) {
            clock.advance(Math.min(stepMs, end - clock.now));
            m.tick(clock.now);
        }
    }

    private static double distance(double x0, double y0, double x1, double y1) {
        return Math.hypot(x1 - x0, y1 - y0);
    }

    private static boolean hasRingKind(List<AgentCursorMotionModel.Ring> rings, AgentCursorMotionModel.RingKind kind) {
        for (AgentCursorMotionModel.Ring r : rings) if (r.getKind() == kind) return true;
        return false;
    }

    @Test public void cubicBezierMatchesIndependentReferenceValuesAndMonotonicEndpoints() {
        assertEquals(0.0, AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, 0.0), 0.0);
        assertEquals(1.0, AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, 1.0), 0.0);
        double[] us = {0.2, 0.25, 0.5, 0.75, 0.8};
        double[] expected = {0.053819849090, 0.095832728909, 0.704685330175, 0.956226683306, 0.973876172768};
        for (int i = 0; i < us.length; i++) {
            double got = AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, us[i]);
            assertEquals("cubic-bezier(.6,0,.2,1) 在 u=" + us[i], expected[i], got, 1e-4);
            assertEquals("高精度误差进一步小于 1e-6", expected[i], got, 1e-6);
        }
        double prev = 0.0;
        for (int i = 0; i <= 100; i++) {
            double v = AgentCursorMotionModel.cubicBezier(0.6, 0.0, 0.2, 1.0, i / 100.0);
            assertTrue("x 单调时曲线输出单调不降", v >= prev - 1e-12);
            prev = v;
        }
        // 波纹层曲线 cubic-bezier(.2,.7,.3,1)：端点与单调性
        assertEquals(0.0, AgentCursorMotionModel.cubicBezier(0.2, 0.7, 0.3, 1.0, 0.0), 0.0);
        assertEquals(1.0, AgentCursorMotionModel.cubicBezier(0.2, 0.7, 0.3, 1.0, 1.0), 0.0);
        prev = 0.0;
        for (int i = 0; i <= 100; i++) {
            double v = AgentCursorMotionModel.cubicBezier(0.2, 0.7, 0.3, 1.0, i / 100.0);
            assertTrue(v >= prev - 1e-12);
            prev = v;
        }
    }

    @Test public void targetAndWaypointDurationTiersMatchAntigravityFormulas() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 0, 0, true, "browsing", null);

        // target：clicking 目标 aim 与 press 都用 clamp(round(0.45*d), 120, 220)
        clock.advance(100);
        m.aim(1L, 2L, 10, 0, true, "clicking", "点击");
        assertEquals(120L, m.getMoveDurationMs());
        clock.advance(300);
        m.tick(clock.now);
        m.aim(1L, 3L, 10 + 400, 0, true, "clicking", "点击"); // 距当前位置 400 → round(180)=180
        assertEquals(180L, m.getMoveDurationMs());
        clock.advance(300);
        m.tick(clock.now);
        assertTrue(m.press(1L, 30L, 10000, 0));
        assertEquals(220L, m.getMoveDurationMs());
        assertTrue("target 短滑时长始终在 120..220ms", m.getMoveDurationMs() >= 120L && m.getMoveDurationMs() <= 220L);

        // waypoint：非点击 aim 用 clamp(round(1.4*d), 240, 700)
        m.clearAndStop();
        m.aim(2L, 1L, 0, 0, true, "browsing", null);
        clock.advance(100);
        m.aim(2L, 2L, 10, 0, true, "browsing", null);
        assertEquals(240L, m.getMoveDurationMs());
        clock.advance(300);
        m.tick(clock.now);
        double cur = m.getCurrentCssX(clock.now);
        m.aim(2L, 3L, cur + 200, 0, true, "browsing", null);
        assertEquals(280L, m.getMoveDurationMs());
        clock.advance(400);
        m.tick(clock.now);
        m.aim(2L, 4L, m.getCurrentCssX(clock.now) + 5000, 0, true, "browsing", null);
        assertEquals(700L, m.getMoveDurationMs());
    }

    @Test public void clickBurstShortGlideArrivesWithin220msAndFiresOneThreeLayerBurst() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 40, 60, true, "browsing", null);
        clock.advance(200);

        m.aim(1L, 2L, 440, 260, true, "clicking", "点击");
        m.press(1L, 10L, 440, 260);
        m.aim(1L, 3L, 440, 260, true, "clicking", "点击");
        m.release(1L, 10L, true, false, "已核对");
        final long start = clock.now;
        final long duration = m.getMoveDurationMs();

        assertTrue("target 短滑时长在 120..220ms", duration >= 120L && duration <= 220L);
        assertEquals("PRESS 与结果合并为一个待播组", 1, m.getPendingEffectCount());
        assertTrue(m.isActiveAt(start));

        step(m, clock, 60, 10);
        double x60 = m.getCurrentCssX(clock.now), y60 = m.getCurrentCssY(clock.now);
        assertTrue("t+60ms 严格在起点终点之间", x60 > 40.0 && x60 < 440.0 && y60 > 60.0 && y60 < 260.0);
        assertEquals("未到位不按压缩放", 1.0, m.getScale(clock.now), EPS);
        assertEquals("未到位不创建波纹组", 0L, m.getTotalRingsCreated());
        assertEquals("未到位不变绿", AgentCursorMotionModel.Accent.BLUE_PURPLE, m.getAccent());
        assertTrue(m.getTrail(clock.now).isEmpty());

        step(m, clock, 90, 10);
        double x150 = m.getCurrentCssX(clock.now), y150 = m.getCurrentCssY(clock.now);
        assertTrue("t+150ms 连续推进且未瞬移", x150 > x60 && x150 < 440.0 && y150 > y60 && y150 < 260.0);
        double chordDistance = Math.abs(400.0 * (y150 - 60.0) - 200.0 * (x150 - 40.0)) / distance(40, 60, 440, 260);
        assertTrue("贝塞尔轨迹有可见侧向弧度: " + chordDistance, chordDistance > 1.5);
        assertEquals("t+150ms 仍未提前出波纹组", 0L, m.getTotalRingsCreated());

        // 到位触发（≤220ms），记录精确触发时刻
        for (int i = 0; i < 40 && m.getTotalRingsCreated() == 0L; i++) {
            assertTrue(m.isActiveAt(clock.now));
            step(m, clock, 5, 5);
        }
        assertEquals("一次点击只创建一组三层波纹", 1L, m.getTotalRingsCreated());
        AgentCursorMotionModel.Ring group = m.getRings().get(0);
        long groupStart = group.getStartMs();
        assertTrue("按压反馈在到达后触发且延迟不超过 220ms",
                groupStart > start + 60L && groupStart <= start + duration && groupStart - start <= 220L);
        assertEquals(3, group.getLayers().size());
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, group.getKind());
        assertEquals(AgentCursorMotionModel.Accent.GREEN, group.getAccent());
        assertEquals(0.86, m.getScale(groupStart + 90L), 1e-9);
        assertEquals(1.0, m.getScale(groupStart + 210L), 1e-9);

        // 到达时长结束位置精确等于目标
        if (clock.now < start + duration) step(m, clock, start + duration - clock.now, 1L);
        assertEquals(440.0, m.getCurrentCssX(start + duration), 0.0);
        assertEquals(260.0, m.getCurrentCssY(start + duration), 0.0);

        // 最后一层（110ms 延迟 + 820ms）播完前 isActiveAt 一直为 true，930ms 后停表
        m.tick(groupStart + 928L);
        assertTrue("第 3 层 110..930ms 播放期 timer 不停", m.isActiveAt(groupStart + 929L));
        m.tick(groupStart + 930L);
        assertFalse("930ms 播完后停表", m.isActiveAt(groupStart + 930L));
        assertTrue(m.getRings().isEmpty());
    }

    @Test public void threeLayerRippleSpecsDelaysAndFull930msActivityWindow() {
        ManualClock clock = new ManualClock(5000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 100, 100, true, "browsing", null);
        m.press(1L, 1L, 100, 100); // 已在按压点 → 立即一组
        assertEquals(1L, m.getTotalRingsCreated());
        AgentCursorMotionModel.Ring group = m.getRings().get(0);
        long s = group.getStartMs();
        assertEquals(930L, group.getDurationMs());
        List<AgentCursorMotionModel.RippleLayer> ls = group.getLayers();
        assertEquals(3, ls.size());

        AgentCursorMotionModel.RippleLayer a = ls.get(0), b = ls.get(1), c = ls.get(2);
        assertEquals(32.0, a.getDiameterPx(), 0.0);
        assertTrue(a.isDisc());
        assertEquals(520L, a.getDurationMs());
        assertEquals(0.5, a.scaleAt(s), EPS);
        assertEquals(1.9, a.scaleAt(s + 520), EPS);
        assertEquals(0.30, a.alphaAt(s), EPS);
        assertEquals(0.0, a.alphaAt(s + 520), EPS);

        assertEquals(2.0, b.getLineWidthPx(), 0.0);
        assertEquals(700L, b.getDurationMs());
        assertEquals(0.3, b.scaleAt(s), EPS);
        assertEquals(2.4, b.scaleAt(s + 700), EPS);
        assertEquals(1.0, b.alphaAt(s), EPS);
        assertEquals(0.0, b.alphaAt(s + 700), EPS);

        assertEquals(1.5, c.getLineWidthPx(), 0.0);
        assertEquals(820L, c.getDurationMs());
        assertEquals(110L, c.getDelayMs());
        assertEquals(0.0, c.alphaAt(s), EPS);
        assertEquals(0.0, c.alphaAt(s + 109L), EPS);
        assertFalse(c.drawableAt(s + 109L));
        assertEquals(0.7, c.alphaAt(s + 110L), EPS);
        assertTrue(c.drawableAt(s + 110L));
        assertEquals(0.3, c.scaleAt(s + 110L), EPS);
        assertEquals(3.1, c.scaleAt(s + 930L), EPS);
        assertEquals(0.0, c.alphaAt(s + 930L), EPS);

        double prevA = a.scaleAt(s), prevB = b.scaleAt(s), prevC = c.scaleAt(s + 110L);
        for (long t = 20; t <= 900; t += 20) {
            double sa = a.scaleAt(s + t), sb = b.scaleAt(s + t), sc = c.scaleAt(s + Math.max(110L, t));
            assertTrue(sa >= prevA - 1e-9);
            assertTrue(sb >= prevB - 1e-9);
            if (t >= 110L) assertTrue(sc >= prevC - 1e-9);
            prevA = sa; prevB = sb; prevC = sc;
        }

        m.tick(s + 929L);
        assertTrue("定时器覆盖到最后一层结束的最后一刻", m.isActiveAt(s + 929L));
        m.tick(s + 930L);
        assertFalse("930ms 后 isActiveAt=false 可停表", m.isActiveAt(s + 930L));
    }

    private static final class ForwardingSink implements BrowserCursorBridge.Sink {
        final AgentCursorMotionModel model;
        ForwardingSink(AgentCursorMotionModel model) { this.model = model; }
        @Override public void setEnabled(boolean enabled) { model.setEnabled(enabled); }
        @Override public void setVisible(boolean visible) { }
        @Override public void setViewportMapping(double a, double b, double c, double d, double e, double f) { }
        @Override public void aim(long e, long s, double x, double y, boolean hp, String p, String l) { model.aim(e, s, x, y, hp, p, l); }
        @Override public void press(long e, long s, double x, double y) { model.press(e, s, x, y); }
        @Override public void release(long e, long s, boolean v, boolean f, String t) { model.release(e, s, v, f, t); }
        @Override public void scrollHint(long e, double x, double y, int d) { model.scrollHint(e, x, y, d); }
        @Override public void clearAndStop() { model.clearAndStop(); }
    }

    private static final class ManualPoster implements java.util.function.Consumer<Runnable> {
        final Queue<Runnable> queue = new ArrayDeque<Runnable>();
        @Override public void accept(Runnable r) { queue.offer(r); }
        void runAll() { while (!queue.isEmpty()) queue.poll().run(); }
    }

    private static BrowserAgentActionEvent bridgeEvent(long seq, long actionId, String kind,
                                                        double x, double y, String phase, boolean done) {
        return new BrowserAgentActionEvent(9L, seq, actionId, "T1", kind, x, y,
                done ? BrowserAgentActionEvent.NONE : BrowserAgentActionEvent.PLAN_POINT,
                phase, "点击", true, false, "完成", 0, 0, seq * 1000L);
    }

    @Test public void realBridgeFifoBurstKeepsGlideAndDelayedSingleBurstFeedback() {
        AtomicLong clock = new AtomicLong(5000L);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock::get);
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge bridge = new BrowserCursorBridge(new ForwardingSink(m), () -> null, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 800, 600, 800, 600), poster, false);
        try {
            bridge.enqueue(bridgeEvent(1, 1, BrowserAgentActionEvent.AIM, 50, 80, "browsing", false));
            poster.runAll();
            assertEquals(50.0, m.getCurrentCssX(clock.get()), EPS);
            clock.addAndGet(500L);
            m.tick(clock.get());

            bridge.enqueue(bridgeEvent(2, 50, BrowserAgentActionEvent.AIM, 380, 260, "clicking", false));
            bridge.enqueue(bridgeEvent(3, 50, BrowserAgentActionEvent.PRESS, 380, 260, "clicking", false));
            bridge.enqueue(bridgeEvent(4, 50, BrowserAgentActionEvent.RELEASE, 380, 260, "clicking", false));
            bridge.enqueue(bridgeEvent(5, 50, BrowserAgentActionEvent.STATUS, 0, 0, "done", true));
            poster.runAll();

            assertEquals("桥一次 FIFO 排空后未瞬移", 50.0, m.getCurrentCssX(clock.get()), EPS);
            assertEquals(80.0, m.getCurrentCssY(clock.get()), EPS);
            assertEquals("一次点击合并为一个待播波纹组", 1, m.getPendingEffectCount());
            assertEquals(0L, m.getTotalRingsCreated());

            for (long delta : new long[]{60L, 90L}) {
                long end = clock.get() + delta;
                while (clock.get() < end) {
                    clock.addAndGet(Math.min(10L, end - clock.get()));
                    m.tick(clock.get());
                }
                double cx = m.getCurrentCssX(clock.get()), cy = m.getCurrentCssY(clock.get());
                assertTrue("途中位置严格在起终点之间", cx > 50.0 && cx < 380.0 && cy > 80.0 && cy < 260.0);
                assertEquals(0L, m.getTotalRingsCreated());
                assertTrue(m.isActiveAt(clock.get()));
            }

            for (int i = 0; i < 100 && m.getTotalRingsCreated() == 0L; i++) {
                clock.addAndGet(5L);
                m.tick(clock.get());
                assertTrue(m.isActiveAt(clock.get()));
            }
            long endMove = m.getMoveStartMs() + m.getMoveDurationMs();
            if (clock.get() < endMove) {
                clock.set(endMove);
                m.tick(clock.get());
            }
            assertEquals(380.0, m.getCurrentCssX(clock.get()), 0.0);
            assertEquals(260.0, m.getCurrentCssY(clock.get()), 0.0);
            assertEquals("PRESS+结果合并为一组三层波纹，共 3 层", 1L, m.getTotalRingsCreated());
            AgentCursorMotionModel.Ring group = m.getRings().get(0);
            assertEquals(3, group.getLayers().size());
            assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, group.getKind());
            assertEquals("#22C55E", group.getColorHex());
            assertEquals(AgentCursorMotionModel.Accent.GREEN, m.getAccent());
            assertFalse(hasRingKind(m.getRings(), AgentCursorMotionModel.RingKind.PENDING));
        } finally {
            bridge.close();
            poster.runAll();
        }
    }

    @Test public void secondClick20msLaterRedirectsSmoothlyAndBothClicksHaveBoundedFeedback() {
        ManualClock clock = new ManualClock(100);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 20, 20, true, "clicking", "点击");
        m.press(1L, 11L, 320, 160);
        m.release(1L, 11L, true, false, "第一次完成");
        step(m, clock, 20, 5);

        double beforeX = m.getCurrentCssX(clock.now), beforeY = m.getCurrentCssY(clock.now);
        long burstsBefore = m.getTotalRingsCreated();
        assertTrue(m.aim(1L, 2L, 120, 420, true, "clicking", "第二次"));
        assertEquals("新 aim 改道瞬间位置零跳变", beforeX, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(beforeY, m.getCurrentCssY(clock.now), 0.0);
        m.press(1L, 12L, 120, 420);
        m.release(1L, 12L, true, false, "第二次完成");
        assertEquals("两次点击各合并为一组待播反馈", 2, m.getPendingEffectCount());
        assertTrue(m.getPendingEffectCount() <= AgentCursorMotionModel.MAX_PENDING_EFFECTS);

        double lastX = beforeX, lastY = beforeY;
        for (int i = 0; i < 200; i++) {
            assertTrue(m.isActiveAt(clock.now));
            step(m, clock, 10, 10);
            double x = m.getCurrentCssX(clock.now), y = m.getCurrentCssY(clock.now);
            assertTrue("改道后连续推进不跳变: " + distance(lastX, lastY, x, y), distance(lastX, lastY, x, y) < 80.0);
            lastX = x;
            lastY = y;
            if (m.getPendingEffectCount() == 0) break;
        }
        assertEquals(0, m.getPendingEffectCount());
        assertEquals("两次有效点击各生成一组三层波纹", 2L, m.getTotalRingsCreated() - burstsBefore);
        List<AgentCursorMotionModel.Ring> active = m.getRings();
        assertTrue(active.size() <= AgentCursorMotionModel.MAX_ACTIVE_BURSTS);
        for (AgentCursorMotionModel.Ring r : active) assertEquals(3, r.getLayers().size());
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, active.get(active.size() - 1).getKind());
        assertEquals(AgentCursorMotionModel.Accent.GREEN, m.getAccent());
    }

    @Test public void pendingQueueStaysBoundedAndCapsActiveBurstsAndLayers() {
        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 0, 0, true, "browsing", null);
        for (int i = 1; i <= 40; i++) {
            assertTrue(m.press(1L, i, 400 + (i % 4) * 12, 300));
            assertTrue(m.getPendingEffectCount() <= AgentCursorMotionModel.MAX_PENDING_EFFECTS);
        }
        assertEquals(AgentCursorMotionModel.MAX_PENDING_EFFECTS, m.getPendingEffectCount());

        for (int i = 0; i < 400 && m.getPendingEffectCount() > 0; i++) {
            step(m, clock, 10, 10);
            assertTrue(m.getPendingEffectCount() <= AgentCursorMotionModel.MAX_PENDING_EFFECTS);
            assertTrue(m.getRings().size() <= AgentCursorMotionModel.MAX_ACTIVE_BURSTS);
            assertTrue(m.isActiveAt(clock.now));
        }
        assertEquals(0, m.getPendingEffectCount());
        assertEquals("存活的 8 组各触发一次", 8L, m.getTotalRingsCreated());
        assertTrue(m.getRings().size() <= 8);
        int totalLayers = 0;
        for (AgentCursorMotionModel.Ring r : m.getRings()) {
            assertEquals(3, r.getLayers().size());
            totalLayers += r.getLayers().size();
        }
        assertTrue("场景活跃波纹层对象总数 ≤24（8 组 ×3 层）", totalLayers <= 24);
    }

    @Test public void clearAndDisableDropPendingPressesRingsAndScalePermanently() {
        for (int mode = 0; mode < 2; mode++) {
            ManualClock clock = new ManualClock(2000);
            AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
            m.aim(7L, 1L, 50, 50, true, "clicking", null);
            m.press(7L, 1L, 50, 50);
            m.aim(7L, 2L, 500, 500, true, "clicking", null);
            m.press(7L, 2L, 500, 500);
            m.release(7L, 2L, true, false, "排队结果");
            m.scrollHint(7L, 50, 50, 20);
            step(m, clock, 60, 10);
            assertTrue(m.getPendingEffectCount() > 0);

            if (mode == 0) m.clearAndStop(); else m.setEnabled(false);
            assertEquals(0, m.getPendingEffectCount());
            assertTrue(m.getRings().isEmpty());
            assertTrue(m.getTrail(clock.now).isEmpty());
            assertTrue(m.getHints().isEmpty());
            assertFalse(m.isCursorVisible());
            assertFalse(m.isActiveAt(clock.now));

            for (int i = 0; i < 100; i++) {
                clock.advance(50L);
                m.tick(clock.now);
                assertTrue("推进 5 秒无任何幽灵波纹", m.getRings().isEmpty());
                assertEquals(0L, m.getTotalRingsCreated());
                assertEquals(0, m.getPendingEffectCount());
                assertEquals(1.0, m.getScale(clock.now), EPS);
                assertEquals(0.0, m.getCursorAlpha(clock.now), 0.0);
                assertFalse(m.isActiveAt(clock.now));
            }
            if (mode == 1) {
                m.setEnabled(true);
                assertTrue(m.isEnabled());
            }
        }
    }

    @Test public void reducedMotionAndModelFallbackSwitchUseLegacyImmediatePressPath() {
        ManualClock clock = new ManualClock(500);
        AgentCursorMotionModel reduced = new AgentCursorMotionModel(clock);
        reduced.aim(1L, 1L, 10, 10, true, "clicking", null);
        reduced.setReducedMotion(true);
        clock.advance(100);
        reduced.press(1L, 2L, 300, 300);
        assertEquals(300.0, reduced.getCurrentCssX(clock.now), 0.0);
        assertEquals(1L, reduced.getTotalRingsCreated());
        step(reduced, clock, 20, 5);
        assertTrue(reduced.getTrail(clock.now).isEmpty());

        AgentCursorMotionModel legacy = new AgentCursorMotionModel(clock);
        legacy.aim(1L, 1L, 10, 10, true, "clicking", null);
        legacy.setSmoothGlideEnabled(false);
        clock.advance(100);
        legacy.press(1L, 2L, 300, 300);
        assertEquals(300.0, legacy.getCurrentCssX(clock.now), 0.0);
        assertEquals(1L, legacy.getTotalRingsCreated());
        assertEquals(0, legacy.getPendingEffectCount());

        legacy.setSmoothGlideEnabled(true);
        clock.advance(10);
        legacy.press(1L, 3L, 500, 100);
        assertTrue(legacy.getPendingEffectCount() > 0);
        assertEquals(300.0, legacy.getCurrentCssX(clock.now), 0.0);
    }

    @Test public void configFeatureFlagIsRegisteredAndReadLiveThroughSupplier() throws Exception {
        Config config = Config.load(tmp.newFolder().toPath());
        assertTrue(FeatureFlags.known("ui.cursor.smoothGlide.enabled"));
        assertTrue(FeatureFlags.wired("ui.cursor.smoothGlide.enabled"));
        assertEquals("true", config.get("ui.cursor.smoothGlide.enabled", null));
        assertTrue(Motion.cursorSmoothGlide(config));

        ManualClock clock = new ManualClock(1000);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.setSmoothGlideSupplier(() -> Motion.cursorSmoothGlide(config));
        m.aim(1L, 1L, 10, 10, true, "clicking", null);

        config.setTransient("ui.cursor.smoothGlide.enabled", "false");
        assertFalse(m.isSmoothGlideEnabled());
        clock.advance(100);
        m.press(1L, 2L, 250, 260);
        assertEquals(250.0, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(1L, m.getTotalRingsCreated());

        config.setTransient("ui.cursor.smoothGlide.enabled", "true");
        assertTrue(m.isSmoothGlideEnabled());
        clock.advance(100);
        m.press(1L, 3L, 500, 500);
        assertTrue(m.getPendingEffectCount() > 0);
        assertEquals(250.0, m.getCurrentCssX(clock.now), 0.0);
    }

    @Test public void smallArrowHaloPillFlipAndCompactLabelPureContracts() {
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
        double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (int i = 0; i < AgentCursorOverlay.ARROW_X.length; i++) {
            minX = Math.min(minX, AgentCursorOverlay.ARROW_X[i]);
            maxX = Math.max(maxX, AgentCursorOverlay.ARROW_X[i]);
            minY = Math.min(minY, AgentCursorOverlay.ARROW_Y[i]);
            maxY = Math.max(maxY, AgentCursorOverlay.ARROW_Y[i]);
        }
        assertEquals(0.0, AgentCursorOverlay.ARROW_X[0], 0.0);
        assertEquals(0.0, AgentCursorOverlay.ARROW_Y[0], 0.0);
        assertTrue("小箭头画布宽度约 10.5–11.5px: " + (maxX - minX), maxX - minX >= 10.5 && maxX - minX <= 11.5);
        assertTrue("小箭头画布高度约 15–16px: " + (maxY - minY), maxY - minY >= 15.0 && maxY - minY <= 16.0);

        assertTrue(AgentCursorMotionModel.shouldFlipPillLeft(650, 800)); // 800-170=630，650>630 且 >半宽
        assertTrue(AgentCursorMotionModel.shouldFlipPillLeft(795, 800));
        assertFalse("未超过 width-170 阈值不翻面", AgentCursorMotionModel.shouldFlipPillLeft(620, 800));
        assertFalse("左半屏不翻面", AgentCursorMotionModel.shouldFlipPillLeft(100, 800));
        assertFalse("非法宽度不翻面", AgentCursorMotionModel.shouldFlipPillLeft(790, 0));

        double rightPx = AgentCursorMotionModel.pillLeftX(300, 800, 100);
        assertEquals(315.0, rightPx, 0.0);
        double flippedPx = AgentCursorMotionModel.pillLeftX(680, 800, 100);
        assertEquals("翻到左侧时光标左侧 15px", 680 - 15 - 100, flippedPx, 0.0);
        assertTrue(flippedPx + 100 <= 680);
        double edgePx = AgentCursorMotionModel.pillLeftX(795, 800, 180);
        assertTrue("翻面后也夹紧在画布内", edgePx >= 4.0 && edgePx + 180 <= 800.0);

        assertEquals("思考中", AgentCursorMotionModel.compactPillLabel("思考中"));
        String longCn = AgentCursorMotionModel.compactPillLabel("这是一段非常非常长的浏览器状态说明文字用来测试截断省略号");
        assertEquals(20, longCn.length());
        assertTrue(longCn.endsWith("…"));
        String longEn = AgentCursorMotionModel.compactPillLabel("open dialog settings panel immediately now");
        assertTrue("最多取前 3 个词", longEn.equals("open dialog settings") || longEn.length() <= 20);
        assertFalse(longEn.contains("panel"));
    }

    @Test public void denseDragAimSamplesFollowWithoutJumpOrRunawayLag() {
        ManualClock clock = new ManualClock(0);
        AgentCursorMotionModel m = new AgentCursorMotionModel(clock);
        m.aim(1L, 1L, 50, 50, true, "browsing", "拖拽");
        double lastSampleX = 50.0, lastSampleY = 50.0;
        for (int i = 1; i <= 40; i++) {
            clock.advance(20);
            double movedX = m.getCurrentCssX(clock.now), movedY = m.getCurrentCssY(clock.now);
            double targetX = 50 + i * 12.0, targetY = 50 + i * 8.0;
            assertTrue(m.aim(1L, i + 1L, targetX, targetY, true, "browsing", "拖拽跟随"));
            assertEquals("每次密集改目标瞬间位置连续", movedX, m.getCurrentCssX(clock.now), 0.0);
            assertEquals(movedY, m.getCurrentCssY(clock.now), 0.0);
            m.tick(clock.now);
            long duration = m.getMoveDurationMs();
            assertTrue("密集采样短追赶时长: " + duration, duration >= 90L && duration <= 180L);
            if (i > 1) assertTrue("20ms 采样间隔内密集跟随向前推进", movedX > lastSampleX && movedY > lastSampleY);
            assertTrue("与实时拖拽目标滞后有界: " + distance(movedX, movedY, targetX, targetY),
                    distance(movedX, movedY, targetX, targetY) < 65.0);
            lastSampleX = movedX;
            lastSampleY = movedY;
        }
        step(m, clock, 250, 10);
        assertEquals(50 + 40 * 12.0, m.getCurrentCssX(clock.now), 0.0);
        assertEquals(50 + 40 * 8.0, m.getCurrentCssY(clock.now), 0.0);
    }
}
