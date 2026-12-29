package com.minion.gui.cursor;

import com.minion.core.tools.browser.BrowserInput;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub;
import org.junit.Test;

import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.Assert.*;

/** 纯无头桥接测试：真实 AgentCursorMotionModel + 可控时钟与手动 poster 队列，不启 JavaFX Toolkit、不连浏览器。 */
public class BrowserCursorBridgeTest {

    /** 线程安全的 poster 队列：测试手动 drain，完全确定。 */
    private static final class ManualPoster implements Consumer<Runnable> {
        private final Queue<Runnable> tasks = new ArrayDeque<Runnable>();
        @Override public void accept(Runnable runnable) {
            synchronized (tasks) { tasks.offer(runnable); }
        }
        void runAll() {
            while (true) {
                Runnable next;
                synchronized (tasks) { next = tasks.poll(); }
                if (next == null) return;
                next.run();
            }
        }
        int size() { synchronized (tasks) { return tasks.size(); } }
    }

    /** 把 Sink 落到 Kimi 真实纯模型上，同时记录 visible 调用。 */
    private static final class ModelSink implements BrowserCursorBridge.Sink {
        final AgentCursorMotionModel model;
        boolean visible;
        int setEnabledCalls, setVisibleCalls;
        ModelSink(AgentCursorMotionModel model) { this.model = model; }
        @Override public void setEnabled(boolean enabled) { setEnabledCalls++; model.setEnabled(enabled); }
        @Override public void setVisible(boolean visible) { setVisibleCalls++; this.visible = visible; }
        @Override public void setViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight, double cssWidth, double cssHeight) {
            model.setViewportMapping(offsetX, offsetY, viewWidth, viewHeight, cssWidth, cssHeight);
        }
        @Override public void aim(long sessionEpoch, long seq, double cssX, double cssY, boolean hasPosition, String phase, String label) {
            model.aim(sessionEpoch, seq, cssX, cssY, hasPosition, phase, label);
        }
        @Override public void press(long sessionEpoch, long actionSeq, double cssX, double cssY) {
            model.press(sessionEpoch, actionSeq, cssX, cssY);
        }
        @Override public void release(long sessionEpoch, long actionSeq, boolean verified, boolean failed, String statusText) {
            model.release(sessionEpoch, actionSeq, verified, failed, statusText);
        }
        @Override public void scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY) {
            model.scrollHint(sessionEpoch, cssX, cssY, deltaY);
        }
        @Override public void clearAndStop() { model.clearAndStop(); }
    }

    private static BrowserAgentActionEvent event(long epoch, long seq, long actionId, String kind,
                                                  double x, double y, String positionKind,
                                                  String phase, String label,
                                                  boolean verified, boolean failed, String statusText, double deltaY) {
        return new BrowserAgentActionEvent(epoch, seq, actionId, "T1", kind, x, y, positionKind, phase, label,
                verified, failed, statusText, 0, deltaY, System.nanoTime());
    }

    private static BrowserAgentActionEvent aim(long epoch, long seq, long actionId, double x, double y) {
        return event(epoch, seq, actionId, BrowserAgentActionEvent.AIM, x, y, BrowserAgentActionEvent.PLAN_POINT,
                "clicking", "点击", false, false, "", 0);
    }

    private static BrowserAgentActionEvent statusDone(long epoch, long seq, long actionId, boolean verified, boolean failed, String text) {
        return event(epoch, seq, actionId, BrowserAgentActionEvent.STATUS, 0, 0, BrowserAgentActionEvent.NONE,
                BrowserAgentActionEvent.PHASE_DONE, "点击", verified, failed, text, 0);
    }

    private static BrowserAgentActionEvent clear(long epoch, long seq, String label) {
        return event(epoch, seq, 0, BrowserAgentActionEvent.CLEAR, 0, 0, BrowserAgentActionEvent.NONE,
                BrowserAgentActionEvent.PHASE_DONE, label, false, false, label, 0);
    }

    private static BrowserCursorBridge bridge(BrowserCursorBridge.Sink sink, ManualPoster poster, Supplier<BrowserSession> sessions,
                                               AtomicBoolean switchOn, Runnable autoShow) {
        return new BrowserCursorBridge(sink, sessions, switchOn::get, autoShow,
                () -> new BrowserCursorBridge.ViewportMapping(10, 20, 400, 300, 800, 600), poster, false);
    }

    @Test public void pressThenReleaseNeverSwallowEachOtherAndVerifiedResultDrawsGreenOnce() {
        AtomicLong clock = new AtomicLong(1000);
        AgentCursorMotionModel model = new AgentCursorMotionModel(clock::get);
        ModelSink sink = new ModelSink(model);
        ManualPoster poster = new ManualPoster();
        AtomicInteger shows = new AtomicInteger();
        BrowserCursorBridge b = bridge(sink, poster, () -> null, new AtomicBoolean(true), shows::incrementAndGet);

        b.enqueue(aim(100, 10, 1, 50, 60));
        b.enqueue(event(100, 11, 1, BrowserAgentActionEvent.PRESS, 50, 60, BrowserAgentActionEvent.PLAN_POINT,
                "clicking", "点击", false, false, "", 0));
        poster.runAll();
        long pressRings = model.getTotalRingsCreated();
        assertEquals(1, pressRings);
        long pressBurstStart = model.getRings().get(0).getStartMs();
        assertTrue(model.isCursorVisible());
        clock.addAndGet(100);   // 90ms 按压收敛窗刚结束、进入自动回弹段
        assertEquals(AgentCursorMotionModel.PRESSED_SCALE,
                model.getScale(pressBurstStart + AgentCursorMotionModel.PRESS_SCALE_DURATION_MS), 1e-6);
        assertTrue(model.getScale(clock.get()) > AgentCursorMotionModel.PRESSED_SCALE
                && model.getScale(clock.get()) < 1.0);

        b.enqueue(event(100, 12, 1, BrowserAgentActionEvent.RELEASE, 52, 61, BrowserAgentActionEvent.PLAN_POINT,
                "clicking", "点击", false, false, "", 0));
        poster.runAll();
        // 普通 RELEASE 不画橙色待确认圈、不消费 release 去重槽
        for (AgentCursorMotionModel.Ring r : model.getRings()) assertEquals(AgentCursorMotionModel.RingKind.PRESS, r.getKind());
        assertEquals("RELEASE 微移到松开点", 52, model.getTargetCssX(), 0.001);

        b.enqueue(statusDone(100, 13, 1, true, false, "已核对成功"));
        poster.runAll();
        assertTrue("光标仍在微移途中，结果反馈已排队而不是瞬移触发", model.getPendingEffectCount() > 0);
        for (AgentCursorMotionModel.Ring r : model.getRings())
            assertNotEquals(AgentCursorMotionModel.RingKind.SUCCESS, r.getKind());
        settleModel(model, clock);
        assertEquals(AgentCursorMotionModel.Accent.GREEN, model.getAccent());
        assertEquals("#22C55E", model.getColorHex());
        assertEquals("已核对成功", model.getStatusText());
        assertEquals("按下波纹 + 最终结果圈各一个，没有多余橙色圈", 2, model.getTotalRingsCreated());
        List<AgentCursorMotionModel.Ring> rings = model.getRings();
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, rings.get(rings.size() - 1).getKind());
        assertEquals("#22C55E", rings.get(rings.size() - 1).getColorHex());
        assertTrue("结果到达后 pressed 状态收口回弹", model.getScale(clock.get() + 200) > 0.99);

        b.enqueue(statusDone(100, 14, 1, true, false, "重复结果"));   // 同 seq 不重发；即便换 seq 也已收口
        poster.runAll();
        b.close();
    }

    private static void settleModel(AgentCursorMotionModel model, AtomicLong clock) {
        for (int i = 0; i < 400; i++) {
            clock.addAndGet(10L);
            model.tick(clock.get());
            if (model.getPendingEffectCount() == 0) return;
        }
        fail("模型未在限时内到位并完成待播反馈");
    }

    @Test public void threeOutcomesAndFailedPriorityAlwaysUseRealVerifiedFailedFlags() {
        AtomicLong clock = new AtomicLong(1000);
        AgentCursorMotionModel model = new AgentCursorMotionModel(clock::get);
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge b = bridge(new ModelSink(model), poster, () -> null, new AtomicBoolean(true), null);

        // ① verified 成功 → 绿
        b.enqueue(aim(50, 1, 101, 120, 80));
        b.enqueue(event(50, 2, 101, BrowserAgentActionEvent.PRESS, 120, 80, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        b.enqueue(event(50, 3, 101, BrowserAgentActionEvent.RELEASE, 120, 80, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        b.enqueue(statusDone(50, 4, 101, true, false, ""));
        poster.runAll();
        assertEquals("verified 成功绿", "#22C55E", model.getColorHex());
        assertEquals("空 statusText 用模型默认「已完成」", "已完成", model.getStatusText());
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, lastRing(model).getKind());

        // ② 明确失败 → 红（即使 verified 同时为 true 构造器也压成 failed）
        b.enqueue(event(50, 5, 102, BrowserAgentActionEvent.AIM, 200, 90, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        b.enqueue(statusDone(50, 6, 102, true, true, "明确未执行"));
        poster.runAll();
        assertEquals("新点击移动途中保持蓝紫，不提前变红或画红圈", "#4F6BFF", model.getColorHex());
        for (AgentCursorMotionModel.Ring r : model.getRings())
            assertNotEquals(AgentCursorMotionModel.RingKind.FAILURE, r.getKind());
        assertTrue(model.getPendingEffectCount() > 0);
        settleModel(model, clock);
        assertEquals("失败红", "#EF4444", model.getColorHex());
        assertEquals(AgentCursorMotionModel.Accent.RED, model.getAccent());
        assertEquals("明确未执行", model.getStatusText());
        assertEquals(AgentCursorMotionModel.RingKind.FAILURE, lastRing(model).getKind());

        // ③ 已发出待确认 / 超时未验证（verified=false, failed=false）→ 橙，绝不是绿
        b.enqueue(statusDone(50, 7, 103, false, false, ""));
        poster.runAll();
        assertEquals("待确认橙", "#F59E0B", model.getColorHex());
        assertEquals(AgentCursorMotionModel.Accent.ORANGE, model.getAccent());
        assertEquals("已发送，待核实", model.getStatusText());
        assertEquals(AgentCursorMotionModel.RingKind.PENDING, lastRing(model).getKind());

        // 双击 / 同 actionId 两次 PRESS：两个按压各自一组三层波纹、结果合并到最后一组且不被吞，收尾为诚实绿
        long before = model.getTotalRingsCreated();
        b.enqueue(aim(50, 8, 105, 300, 200));
        b.enqueue(event(50, 9, 105, BrowserAgentActionEvent.PRESS, 300, 200, BrowserAgentActionEvent.PLAN_POINT, "clicking", "双击", false, false, "", 0));
        b.enqueue(event(50, 10, 105, BrowserAgentActionEvent.PRESS, 300, 200, BrowserAgentActionEvent.PLAN_POINT, "clicking", "双击", false, false, "", 0));
        b.enqueue(statusDone(50, 11, 105, true, false, "双击完成"));
        poster.runAll();
        assertEquals("未到位前待播反馈先排队，不瞬移出圈", 0L, model.getTotalRingsCreated() - before);
        assertEquals("两个按压各有待播组且结果合并后不额外多算一组", 2, model.getPendingEffectCount());
        settleModel(model, clock);
        assertEquals("两次 PRESS 共 2 组三层波纹，结果合并在最后一组", 2, model.getTotalRingsCreated() - before);
        assertEquals("#22C55E", model.getColorHex());
        List<AgentCursorMotionModel.Ring> doubleRings = model.getRings();
        AgentCursorMotionModel.Ring lastGroup = doubleRings.get(doubleRings.size() - 1);
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, lastGroup.getKind());
        assertEquals(3, lastGroup.getLayers().size());

        // SCROLL：deltaY=0 用合理默认方向值；hasPosition=false 不画假提示
        b.enqueue(event(50, 12, 106, BrowserAgentActionEvent.SCROLL, 300, 200, BrowserAgentActionEvent.PLAN_POINT, "scrolling", "滚动", false, false, "", 0));
        b.enqueue(event(50, 13, 107, BrowserAgentActionEvent.SCROLL, 0, 0, BrowserAgentActionEvent.NONE, "scrolling", "滚动", false, false, "", 0));
        poster.runAll();
        assertEquals(1, model.getHints().size());
        assertEquals(BrowserCursorBridge.DEFAULT_SCROLL_DELTA, model.getHints().get(0).getDeltaY());
        b.close();
    }

    private static AgentCursorMotionModel.Ring lastRing(AgentCursorMotionModel model) {
        List<AgentCursorMotionModel.Ring> rings = model.getRings();
        return rings.get(rings.size() - 1);
    }

    @Test public void queuedActionsThenClearAndLateOldEpochEventsNeverResurrect() {
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge b = bridge(new ModelSink(model), poster, () -> null, new AtomicBoolean(true), null);

        // 先排一批动作再排 CLEAR 和迟到的旧 epoch 动作，全部入队后 FX 才第一次跑
        b.enqueue(aim(7, 1, 1, 11, 12));
        b.enqueue(event(7, 2, 1, BrowserAgentActionEvent.PRESS, 11, 12, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        b.enqueue(clear(12, 3, "用户接管"));
        b.enqueue(aim(7, 4, 1, 999, 888));                                  // 迟到旧 epoch AIM
        b.enqueue(event(7, 5, 1, BrowserAgentActionEvent.PRESS, 999, 888, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        b.enqueue(statusDone(7, 6, 1, true, false, "迟到旧结果"));           // 迟到旧 epoch 结果
        poster.runAll();

        assertFalse("CLEAR 清空后旧 epoch 事件没有重新绑定画面", model.isEpochBound());
        assertFalse(model.isCursorVisible());
        assertTrue("清屏后没有任何旧圆环复活", model.getRings().isEmpty());
        assertEquals(0, model.getCurrentCssX(), 0.001);
        assertEquals(0, model.getCurrentCssY(), 0.001);

        // 清屏前已在队列外、清屏后才到达的旧 epoch 事件同样被丢
        b.enqueue(aim(11, 7, 2, 500, 500));
        poster.runAll();
        assertFalse(model.isEpochBound());

        // 清屏之后的新代次事件正常工作；新 epoch 到来先清再画（overlay 自身 epoch 隔离双重保险）
        b.enqueue(aim(12, 8, 3, 77, 88));
        poster.runAll();
        assertTrue(model.isEpochBound());
        assertEquals(12, model.getSessionEpoch());
        assertEquals(77, model.getTargetCssX(), 0.001);
        assertEquals(88, model.getTargetCssY(), 0.001);

        b.enqueue(aim(20, 9, 4, 123, 234));   // 导航只换代次不发 CLEAR：bridge 也应先清再绑新 epoch
        poster.runAll();
        assertEquals(20, model.getSessionEpoch());
        assertEquals(123, model.getTargetCssX(), 0.001);
        b.close();
    }

    @Test public void concurrentHubCallbacksFromManyThreadsKeepStrictOrderAndBoundedDrain() throws Exception {
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge b = bridge(new ModelSink(model), poster, () -> null, new AtomicBoolean(true), null);
        // 单线程按 hub 顺序投递但每投递一条交错不同线程 enqueue，只验证入队并发安全与最终一致性
        Thread[] threads = new Thread[8];
        for (int t = 0; t < threads.length; t++) {
            final int idx = t;
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 50; i++) b.enqueue(aim(300, idx * 1000L + i + 1, 1, idx, i));
            });
            threads[t].start();
        }
        for (Thread t : threads) t.join(5000);
        b.enqueue(clear(301, 99999, "结束清理"));
        poster.runAll();
        assertFalse("并发投递后 CLEAR 仍是最后生效的清理", model.isEpochBound());
        assertTrue(model.getRings().isEmpty());
        b.close();
    }

    @Test public void autoShowRunsOncePerSessionNeverPullsBackAfterUserLeavesAndResetsOnSessionChange() {
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ManualPoster poster = new ManualPoster();
        AtomicInteger shows = new AtomicInteger();
        final BrowserSession sessionA = bareSession(), sessionB = bareSession();
        AtomicBoolean switchOn = new AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicReference<BrowserSession> currentSession =
                new java.util.concurrent.atomic.AtomicReference<BrowserSession>(sessionA);
        BrowserCursorBridge b = bridge(new ModelSink(model), poster, currentSession::get, switchOn, shows::incrementAndGet);

        b.enqueue(clear(10, 1, "页面跳转"));   // CLEAR 本身不触发自动显示
        poster.runAll();
        assertEquals(0, shows.get());

        b.enqueue(aim(10, 2, 1, 20, 30));      // 首个非 CLEAR 事件 → 自动显示恰好一次
        poster.runAll();
        assertEquals(1, shows.get());
        assertEquals(1, b.autoShowCount());

        for (int i = 0; i < 10; i++) b.enqueue(aim(10, 3 + i, 1, 20 + i, 30 + i));
        poster.runAll();
        assertEquals("后续动作不反复切页", 1, shows.get());

        b.onPanelHidden();                     // 用户切去别的工作区页签
        poster.runAll();
        for (int i = 0; i < 5; i++) b.enqueue(aim(10, 50 + i, 2, 40, 50));
        poster.runAll();
        assertEquals("用户切走后绝不拽回浏览器页", 1, shows.get());

        currentSession.set(sessionB);          // 换 BrowserSession 实例 → 重新允许一次
        b.refreshNow();
        poster.runAll();
        assertTrue("换会话清空旧画面并关掉旧会话订阅", model.getRings().isEmpty());
        b.enqueue(aim(30, 60, 3, 12, 13));
        poster.runAll();
        assertEquals(2, shows.get());

        b.onSessionIdChanged();                // 同 BrowserSession 但换了对话会话 id
        poster.runAll();
        b.enqueue(aim(31, 61, 4, 14, 15));
        poster.runAll();
        assertEquals(3, shows.get());
        b.close();
    }

    private static BrowserSession bareSession() {
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        return new BrowserSession(new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
    }

    @Test public void switchOffBlocksDrawingAutoShowAndSubscriptionAndLiveToggleWorks() throws Exception {
        AtomicBoolean switchOn = new AtomicBoolean(false);
        BrowserSession session = bareSession();
        session.setAgentCursorEnabledBy(switchOn::get);   // 与 BrowserManager.wireAgentCursor 一样接到同一开关
        BrowserAgentActionHub hub = session.agentActions();

        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ModelSink sink = new ModelSink(model);
        ManualPoster poster = new ManualPoster();
        AtomicInteger shows = new AtomicInteger();
        BrowserCursorBridge b = new BrowserCursorBridge(sink, () -> session, switchOn::get, shows::incrementAndGet,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 400, 300, 800, 600), poster, false);

        b.refreshNow();
        poster.runAll();
        assertFalse(model.isEnabled());
        assertFalse(sink.visible);
        assertFalse(bridgeSubscribed(b));

        // 开关关着直接塞事件也不会画、不会自动切
        b.enqueue(aim(1, 1, 1, 10, 10));
        b.enqueue(statusDone(1, 2, 1, true, false, "成功"));
        poster.runAll();
        assertEquals(0, shows.get());
        assertFalse(model.isEpochBound());
        assertEquals(0, model.getTotalRingsCreated());

        // 打开开关：订阅建立、overlay 可见可用，真实 hub 链路事件 → 绿圈 + 自动显示一次
        switchOn.set(true);
        b.refreshNow();
        poster.runAll();
        assertTrue(model.isEnabled());
        assertTrue(sink.visible);
        assertTrue("开关打开后订阅上会话 hub", bridgeSubscribed(b));

        BrowserAgentActionHub.Action action = hub.begin("点击", "clicking");
        assertFalse(action.isNone());
        action.aim(44, 55, BrowserAgentActionEvent.PLAN_POINT);
        action.press(44, 55);
        action.release(44, 55);
        action.result(true, false, "已完成");
        action.end();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && !"#22C55E".equals(model.getColorHex())) {
            poster.runAll();
            Thread.sleep(15);
        }
        poster.runAll();
        assertEquals("#22C55E", model.getColorHex());
        assertEquals(1, shows.get());

        // 关掉开关：订阅关闭、overlay 禁用并清空、隐藏；旧动作余下事件也不画
        switchOn.set(false);
        b.refreshNow();
        poster.runAll();
        assertFalse(bridgeSubscribed(b));
        assertFalse(model.isEnabled());
        assertFalse(sink.visible);
        assertFalse(model.isActive());
        int showsAfterOff = shows.get();
        b.enqueue(aim(1, 99, 2, 1, 2));   // 哪怕绕过 hub 直接入队也不画不切
        poster.runAll();
        assertEquals(showsAfterOff, shows.get());

        b.close();
        poster.runAll();
        assertFalse(b.isSubscribed());
        assertEquals("无残留订阅", 0, hub.subscriptionCount());
        session.close();
    }

    private static boolean bridgeSubscribed(BrowserCursorBridge b) {
        return b.isSubscribed();
    }

    @Test public void viewportMappingIsExactInverseOfBrowserInputMapIncludingDprAndLetterbox() {
        double[][] cases = {
                {584, 384, 8, 8, 1600, 1000, 1600, 1000},        // 常规 1:1
                {584, 384, 8, 8, 2400, 1500, 1600, 1000},        // DPR 1.5 像素图，CSS 视口不变
                {800, 500, 0, 0, 800, 1600, 800, 1600},          // 竖长图左右留白
                {900, 300, 12.5, 8.25, 2400, 800, 1600, 533.333}, // 横向宽图上下留白 + 非整数偏移
                {640, 480, 8, 8, 1280, 960, 1365.333, 1024.125},
        };
        for (double[] c : cases) {
            double viewW = c[0], viewH = c[1], ox = c[2], oy = c[3], imgW = c[4], imgH = c[5], cssW = c[6], cssH = c[7];
            BrowserCursorBridge.ViewportMapping m = BrowserCursorBridge.ViewportMapping.of(viewW, viewH, ox, oy, imgW, imgH, cssW, cssH);
            assertTrue(m.isValid());
            for (int ix = 0; ix <= 20; ix++) {
                for (int iy = 0; iy <= 20; iy++) {
                    double cssX = cssW * (0.01 + 0.98 * ix / 20.0);
                    double cssY = cssH * (0.01 + 0.98 * iy / 20.0);
                    double overlayX = m.viewX(cssX), overlayY = m.viewY(cssY);
                    // BrowserDockPane.point() 收的是 ImageView 局部坐标：overlay 本地坐标减去 view 左上角偏移
                    double localX = overlayX - ox, localY = overlayY - oy;
                    double[] back = BrowserInput.map(viewW, viewH, imgW, imgH, cssW, cssH, localX, localY);
                    assertNotNull("映射点必须落在 BrowserInput.map 画面内容区内", back);
                    assertEquals("X 互逆误差 ≤1 CSS px（实际近 0）", cssX, back[0], 1.0);
                    assertEquals("Y 互逆误差 ≤1 CSS px（实际近 0）", cssY, back[1], 1.0);
                    assertEquals(cssX, back[0], 1e-6);
                    assertEquals(cssY, back[1], 1e-6);
                }
            }
        }
        // 无镜像帧 / 非法尺寸 → 安全无效映射，模型判定 isMappingValid=false 不画点
        assertFalse(BrowserCursorBridge.ViewportMapping.of(0, 384, 8, 8, 1600, 1000, 1600, 1000).isValid());
        assertFalse(BrowserCursorBridge.ViewportMapping.of(584, 384, 8, 8, 0, 0, 0, 0).isValid());
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        BrowserCursorBridge.ViewportMapping bad = BrowserCursorBridge.ViewportMapping.invalid();
        model.setViewportMapping(bad.offsetX, bad.offsetY, bad.viewWidth, bad.viewHeight, bad.cssWidth, bad.cssHeight);
        assertFalse(model.isMappingValid());
    }

    @Test public void glueSourceHasNoStageFocusOrAlwaysOnTopCallsAndReusesExistingManualSwitch() throws Exception {
        String bridgeSrc = read("src/main/java/com/minion/gui/cursor/BrowserCursorBridge.java");
        for (String token : new String[]{"toFront(", "setAlwaysOnTop", "SetForegroundWindow", "requestFocus",
                "setIconified", "iconified", "javafx.stage", "java.awt"}) {
            assertFalse("桥接源码不得出现 " + token, bridgeSrc.contains(token));
        }
        String paneSrc = read("src/main/java/com/minion/gui/BrowserDockPane.java");
        String dockSrc = read("src/main/java/com/minion/gui/WorkspaceDock.java");
        for (String token : new String[]{"toFront(", "setAlwaysOnTop", "SetForegroundWindow", "setIconified(false)"}) {
            assertFalse("BrowserDockPane 不得出现 " + token, paneSrc.contains(token));
            assertFalse("WorkspaceDock 不得出现 " + token, dockSrc.contains(token));
        }
        assertTrue("自动显示走 manual=false 不触发 browserShownManually，手动入口走 manual=true", dockSrc.contains("browser.setAutoShowBrowserAction(() -> showBrowser(false));")
                && dockSrc.contains("void showBrowser(){showBrowser(true);}")
                && dockSrc.contains("if(manual)browser.browserShownManually();")
                && dockSrc.contains("browser.setSession(owner==null?null:owner.id);tabs.getSelectionModel().select(5);")
                && dockSrc.contains("runtime.setOpenBrowser(this::showBrowser);"));
        assertTrue("overlay 通过子节点列表 add 顺序置顶", paneSrc.contains("stage.getChildren().add(agentCursor.view());"));
        assertTrue("复用现有接管按钮，不另加按钮", !paneSrc.contains("new Button(\"人工接管\")")
                && paneSrc.contains("cursorBridge.requestTakeoverAsync(\"用户点击人工接管\")"));
        assertTrue("会话获取只走 existingSession 非懒加载", paneSrc.contains("m.existingSession()")
                && bridgeSrc.contains("BrowserAgentActionHub.requestTakeover(session, cleanLabel)"));
        assertTrue("不依赖可能被覆盖的旧开关名", paneSrc.contains("m.config().agentCursorEnabled"));
    }

    @Test public void p2_2BadEventBetweenNormalEventsIsSkippedAndQueueNeverStalls() {
        final AgentCursorMotionModel model = new AgentCursorMotionModel();
        final ModelSink baseSink = new ModelSink(model);
        ManualPoster poster = new ManualPoster();
        // Sink 装饰器：特定坐标 (666,...) 的 aim 抛 RuntimeException，模拟绘制 / 参数异常
        BrowserCursorBridge.Sink throwingSink = new BrowserCursorBridge.Sink() {
            @Override public void setEnabled(boolean enabled) { baseSink.setEnabled(enabled); }
            @Override public void setVisible(boolean visible) { baseSink.setVisible(visible); }
            @Override public void setViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight, double cssWidth, double cssHeight) {
                baseSink.setViewportMapping(offsetX, offsetY, viewWidth, viewHeight, cssWidth, cssHeight);
            }
            @Override public void aim(long sessionEpoch, long seq, double cssX, double cssY, boolean hasPosition, String phase, String label) {
                if (Double.compare(cssX, 666.0) == 0) throw new RuntimeException("注入的绘制异常");
                baseSink.aim(sessionEpoch, seq, cssX, cssY, hasPosition, phase, label);
            }
            @Override public void press(long sessionEpoch, long actionSeq, double cssX, double cssY) { baseSink.press(sessionEpoch, actionSeq, cssX, cssY); }
            @Override public void release(long sessionEpoch, long actionSeq, boolean verified, boolean failed, String statusText) { baseSink.release(sessionEpoch, actionSeq, verified, failed, statusText); }
            @Override public void scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY) { baseSink.scrollHint(sessionEpoch, cssX, cssY, deltaY); }
            @Override public void clearAndStop() { baseSink.clearAndStop(); }
        };
        AtomicBoolean throwMapping = new AtomicBoolean(false);
        BrowserCursorBridge b = new BrowserCursorBridge(throwingSink, () -> null, () -> true, null,
                () -> {
                    if (throwMapping.getAndSet(false)) throw new RuntimeException("注入的映射异常");
                    return new BrowserCursorBridge.ViewportMapping(0, 0, 800, 600, 800, 600);
                }, poster, false);

        // 坏事件插在两条正常事件之间（同时掺杂 mappingSupplier 抛异常的一条）
        b.enqueue(aim(70, 1, 1, 10, 10));
        b.enqueue(aim(70, 2, 1, 666, 20));       // sink.aim 抛异常
        b.enqueue(aim(70, 3, 1, 30, 30));
        throwMapping.set(true);
        b.enqueue(aim(70, 4, 1, 40, 40));        // syncMappingNow / mappingSupplier 抛异常
        b.enqueue(aim(70, 5, 1, 50, 50));        // 坏事件之后的正常事件仍被应用
        poster.runAll();

        assertEquals("两条坏事件被隔离跳过计数", 2, b.applyFailureCount());
        assertEquals("坏事件后面的正常事件仍被应用绘制", 50.0, model.getTargetCssX(), 0.001);

        // 之后再入队新事件也能正常排空（drainScheduled 没有卡成 true 无人 drain）
        int failureBefore = (int) b.applyFailureCount();
        b.enqueue(aim(70, 6, 2, 77, 88));
        b.enqueue(aim(70, 7, 2, 666, 99));       // 再来一条坏的也不影响后续
        b.enqueue(aim(70, 8, 2, 123, 234));
        poster.runAll();
        assertEquals(failureBefore + 1, b.applyFailureCount());
        assertEquals(123.0, model.getTargetCssX(), 0.001);
        assertEquals(234.0, model.getTargetCssY(), 0.001);
        b.close();
    }

    @Test public void p2_3SessionSwitchDropsQueuedAndLateOldSubscriptionEventsAndAllowsLowerEpochOfNewSession() {
        final java.util.concurrent.atomic.AtomicReference<BrowserSession> current =
                new java.util.concurrent.atomic.AtomicReference<BrowserSession>();
        BrowserSession sessionA = bareSession();
        BrowserSession sessionB = bareSession();
        current.set(sessionA);
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge b = new BrowserCursorBridge(new ModelSink(model), current::get, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 800, 600, 800, 600), poster, false);

        b.refreshNow();
        poster.runAll();
        long genA = b.queueGenerationForTest();

        // 订阅 A 已入队若干高 epoch=500 事件，但尚未在 FX drain（poster 里还挂着 drainOnFx）
        b.enqueue(genA, aim(500, 1, 1, 901, 901));
        b.enqueue(genA, event(500, 2, 1, BrowserAgentActionEvent.PRESS, 901, 901, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        assertEquals(2, b.pendingCount());

        // 在 FX 上执行切会话（applyRefresh 清 pending、增 gen、reset epochFilter，订阅新会话 B）
        current.set(sessionB);
        b.refreshNow();
        long genB = b.queueGenerationForTest();
        assertTrue("订阅代次已递增", genB != genA);
        assertEquals("切会话时已入队未 drain 的旧事件被清掉", 0, b.pendingCount());

        // 旧订阅 A 的回调在切会话「之后」才迟到投递：gen 是旧的，必须被丢弃、不能污染 maxEpoch
        b.enqueue(genA, aim(500, 3, 1, 999, 999));
        b.enqueue(genA, statusDone(500, 4, 1, true, false, "旧会话迟到结果"));

        // 新会话 B 的低 epoch=20 事件正常入队应用
        b.enqueue(genB, aim(20, 1, 9, 44, 55));
        b.enqueue(genB, event(20, 2, 9, BrowserAgentActionEvent.PRESS, 44, 55, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        b.enqueue(genB, statusDone(20, 3, 9, true, false, "B 成功"));
        poster.runAll();

        assertTrue("新会话低 epoch 正常绑定绘制", model.isEpochBound());
        assertEquals("epoch 过滤基线是新会话的 20 而不是旧会话的 500", 20, model.getSessionEpoch());
        assertEquals("画的是 B 的位置，不是 A 的旧位置", 44.0, model.getTargetCssX(), 0.001);
        assertEquals(55.0, model.getTargetCssY(), 0.001);
        assertEquals(AgentCursorMotionModel.Accent.GREEN, model.getAccent());
        assertEquals("切会话后只创建 B 的一次点击波纹组（A 的组从未创建）", 1L, model.getTotalRingsCreated());
        assertEquals(1, model.getRings().size());
        assertEquals(AgentCursorMotionModel.RingKind.SUCCESS, model.getRings().get(0).getKind());
        assertEquals("B 的一次点击波纹组为完整三层同心波纹", 3, model.getRings().get(0).getLayers().size());

        // B 运行中再收到旧 gen 迟到事件，画面仍不被污染
        b.enqueue(genA, aim(500, 10, 2, 777, 777));
        poster.runAll();
        assertEquals(20, model.getSessionEpoch());
        assertEquals(44.0, model.getTargetCssX(), 0.001);

        // 关闭后再入队也不接受
        b.close();
        poster.runAll();
        assertFalse(model.isEnabled());
        assertFalse(model.isEpochBound());
        b.enqueue(b.queueGenerationForTest(), aim(20, 99, 3, 11, 11));
        poster.runAll();
        assertFalse(model.isEpochBound());
        assertEquals(0.0, model.getTargetCssX(), 0.001);
    }

    @Test public void queueFullEvictionNeverDropsClearAndTypingStatusKeepsPointerVisible() {
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        final ModelSink base = new ModelSink(model);
        final AtomicInteger clearCalls = new AtomicInteger();
        BrowserCursorBridge.Sink counting = new BrowserCursorBridge.Sink() {
            @Override public void setEnabled(boolean enabled) { base.setEnabled(enabled); }
            @Override public void setVisible(boolean visible) { base.setVisible(visible); }
            @Override public void setViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight, double cssWidth, double cssHeight) { base.setViewportMapping(offsetX, offsetY, viewWidth, viewHeight, cssWidth, cssHeight); }
            @Override public void aim(long sessionEpoch, long seq, double cssX, double cssY, boolean hasPosition, String phase, String label) { base.aim(sessionEpoch, seq, cssX, cssY, hasPosition, phase, label); }
            @Override public void press(long sessionEpoch, long actionSeq, double cssX, double cssY) { base.press(sessionEpoch, actionSeq, cssX, cssY); }
            @Override public void release(long sessionEpoch, long actionSeq, boolean verified, boolean failed, String statusText) { base.release(sessionEpoch, actionSeq, verified, failed, statusText); }
            @Override public void scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY) { base.scrollHint(sessionEpoch, cssX, cssY, deltaY); }
            @Override public void clearAndStop() { clearCalls.incrementAndGet(); base.clearAndStop(); }
        };
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge b = bridge(counting, poster, () -> null, new AtomicBoolean(true), null);

        b.enqueue(clear(950, 1, "清屏在队首"));
        for (int i = 0; i < 600; i++) {
            b.enqueue(event(900, i + 2, 1, BrowserAgentActionEvent.PRESS, 10, 10, BrowserAgentActionEvent.PLAN_POINT, "clicking", "点击", false, false, "", 0));
        }
        poster.runAll();
        assertEquals("CLEAR 自身只执行一次 clearAndStop（无后续 PRESS 触发 newer 清屏）", 1, clearCalls.get());
        assertFalse("队首 CLEAR 没被挤掉：其后的旧 epoch=900 PRESS 全部被判迟到丢弃，画面保持清空未绑定", model.isEpochBound());

        // typing 等非 done 无坐标 STATUS 不再把已经显示的指针本体隐藏
        b.enqueue(aim(960, 600, 5, 150, 160));
        poster.runAll();
        assertTrue(model.isCursorVisible());
        b.enqueue(event(960, 601, 5, BrowserAgentActionEvent.STATUS, 0, 0, BrowserAgentActionEvent.NONE, "typing", "输入", false, false, "", 0));
        poster.runAll();
        assertTrue("typing 状态提示后指针仍显示", model.isCursorVisible());
        assertEquals("输入", model.getDisplayLabel());
        b.close();
    }

    /** 回归：启动时 MainWindow suspend() → panelHidden() → onPanelHidden() 不得把 autoShown 永久锁成 true。
     *  旧实现本测试在首个 aim 后 shows=0（启动即锁死），修复后首轮浏览器事件照常自动弹出一次。 */
    @Test public void panelHiddenBeforeFirstAutoShowDoesNotLockStartupAndNewTurnRearmsOnce() {
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ModelSink sink = new ModelSink(model);
        ManualPoster poster = new ManualPoster();
        AtomicInteger shows = new AtomicInteger();
        com.minion.core.agent.Session coreSession = com.minion.core.agent.Session.create(System.getProperty("java.io.tmpdir"), "no-model");
        com.minion.gui.session.SessionHandle handle = new com.minion.gui.session.SessionHandle(
                coreSession.id, "ws", coreSession, null, new com.minion.gui.session.SessionController(), "t", false, null);
        try {
            BrowserCursorBridge b = bridge(new ModelSink(model), poster, () -> null, new AtomicBoolean(true), shows::incrementAndGet);
            b.setAutoShowSuppressSupplier(() -> handle.suppressBrowserAutoShow);
            b.refreshNow();
            poster.runAll();

            b.onPanelHidden();              // 启动 suspend / panelHidden（发生在任何自动弹出之前）
            poster.runAll();
            assertEquals(0, b.autoShowCount());

            b.enqueue(aim(10, 2, 1, 30, 40));   // 同一 session 首个非 open 的浏览器动作
            poster.runAll();
            assertEquals("启动 panelHidden 后首轮动作仍能自动弹出", 1, shows.get());
            assertEquals(1, b.autoShowCount());

            // 用户手动收起工作区：SessionHandle.suppressBrowserAutoShow=true（同轮不再拽回，即便去抖被重置也不弹）
            handle.suppressBrowserAutoShow = true;
            b.onPanelHidden();
            b.onNewTurnStarted();
            poster.runAll();
            for (int i = 0; i < 4; i++) b.enqueue(aim(10, 10 + i, 2, 50 + i, 60));
            poster.runAll();
            assertEquals("用户手动收起（suppress=true）后同轮不拽回", 1, shows.get());

            // 新一轮 running：MainWindow 清 suppressBrowserAutoShow=false 并调 onNewTurnStarted() → 同 session 再次自动弹一次
            handle.suppressBrowserAutoShow = false;
            b.onNewTurnStarted();
            poster.runAll();
            b.enqueue(aim(10, 20, 3, 70, 80));
            b.enqueue(aim(10, 21, 3, 75, 85));
            poster.runAll();
            assertEquals("新轮 running 清 suppress 后能再自动弹一次", 2, shows.get());
            b.close();
        } finally {
            handle.pool.shutdownNow();
        }
    }

    /** 映射恢复补画：映射无效时 aim 的最近目标点保存在运动模型中，映射变为有效后立即把有效 mapping 推给 Sink 且按原目标位置映射，无需等新动作。 */
    @Test public void mappingBecomingValidAfterAimPushesMappingAndKeepsLastTargetPosition() {
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ModelSink sink = new ModelSink(model);
        ManualPoster poster = new ManualPoster();
        final java.util.concurrent.atomic.AtomicReference<BrowserCursorBridge.ViewportMapping> currentMapping =
                new java.util.concurrent.atomic.AtomicReference<BrowserCursorBridge.ViewportMapping>(
                        BrowserCursorBridge.ViewportMapping.invalid());
        BrowserCursorBridge b = new BrowserCursorBridge(sink, () -> null, () -> true, null,
                currentMapping::get, poster, false);

        b.enqueue(aim(50, 1, 1, 160, 90));
        poster.runAll();
        assertTrue(model.isCursorVisible());
        assertEquals(160.0, model.getTargetCssX(), 0.001);
        assertEquals(90.0, model.getTargetCssY(), 0.001);
        assertFalse("无镜像帧时映射无效、overlay 暂不画点", model.isMappingValid());
        assertTrue(Double.isNaN(model.mapViewX(160)));

        currentMapping.set(new BrowserCursorBridge.ViewportMapping(10, 20, 400, 300, 800, 600));
        b.triggerSyncMapping();
        poster.runAll();

        assertTrue("映射变有效后 Sink/模型立即收到有效 mapping", model.isMappingValid());
        assertTrue(model.isCursorVisible());
        assertEquals(160.0, model.getTargetCssX(), 0.001);
        assertEquals(10 + 160 * 0.5, model.getCurrentViewX(model.nowMillis()), 0.001);
        assertEquals(20 + 90 * 0.5, model.getCurrentViewY(model.nowMillis()), 0.001);
        b.close();
    }

    /** signalStatus 不占 depth、不触发 end() 兜底结果环；导航 advanceEpoch 后用当前 hub 新代次发出，桥不被 epochFilter 丢弃、在新页面画出指针。 */
    @Test public void signalStatusNavigationPromptSurvivesEpochAdvanceAndKeepsPointerWithoutFakeRing() throws Exception {
        BrowserSession session = bareSession();
        AgentCursorMotionModel model = new AgentCursorMotionModel();
        ModelSink sink = new ModelSink(model);
        ManualPoster poster = new ManualPoster();
        BrowserCursorBridge b = new BrowserCursorBridge(sink, () -> session, () -> true, null,
                () -> new BrowserCursorBridge.ViewportMapping(0, 0, 800, 600, 800, 600), poster, false);
        try {
            b.refreshNow();
            poster.runAll();
            BrowserAgentActionHub hub = session.agentActions();
            assertTrue(b.isSubscribed());

            assertTrue(hub.signalStatus("打开页面", BrowserAgentActionEvent.PHASE_LOADING, "打开页面", 120, 130, true) > 0);
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline && (!model.isCursorVisible() || model.getTargetCssX() != 120)) {
                poster.runAll();
                Thread.sleep(15);
            }
            poster.runAll();
            assertTrue(model.isCursorVisible());
            assertEquals(120, model.getTargetCssX(), 0.001);
            assertEquals("signalStatus 不占动作深度", 0, hub.depth());
            assertTrue("非终态阶段提示不画结果环", model.getRings().isEmpty());

            hub.advanceEpoch("页面跳转");
            long navEpoch = hub.epoch();
            hub.signalStatus("已打开页面", BrowserAgentActionEvent.PHASE_BROWSING, "已打开页面", 200, 210, true);
            deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline && (!model.isCursorVisible() || model.getTargetCssX() != 200)) {
                poster.runAll();
                Thread.sleep(15);
            }
            poster.runAll();
            assertTrue("导航清屏+新代次提示后指针仍显示在新页面位置", model.isCursorVisible());
            assertEquals(200, model.getTargetCssX(), 0.001);
            assertEquals(210, model.getTargetCssY(), 0.001);
            assertEquals(navEpoch, model.getSessionEpoch());
        } finally {
            b.close();
            poster.runAll();
            session.close();
        }
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }
}
