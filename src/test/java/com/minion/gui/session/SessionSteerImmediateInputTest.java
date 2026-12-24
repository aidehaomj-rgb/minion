package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SteeringReceipt;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.LlmRecovery;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/** 输入框手动发送立即转 steer（steer.immediateDelivery）：运行中纯文本/带图消息进挂起引导并触发打断，不往串行池排新任务；
 *  开关关闭恢复原排队；与回合结束的并发窗口里消息绝不丢失、也不重复入历史。 */
public class SessionSteerImmediateInputTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final class ControllableModel extends FakeLlmClient {
        private static final class Attempt {
            final int n;
            final CountDownLatch gate = new CountDownLatch(1);
            volatile boolean cancelled;
            Attempt(int n) { this.n = n; }
        }
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger streamCancels = new AtomicInteger();
        final CountDownLatch firstEntered = new CountDownLatch(1);
        final List<List<Message>> wire = Collections.synchronizedList(new ArrayList<List<Message>>());
        volatile int hangThroughAttempt = 1;
        volatile boolean ignoreStreamCancel;
        private volatile Attempt current;

        ControllableModel() { for (int i = 0; i < 1000; i++) stopStatuses.add("completed"); }

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) throws LlmException {
            int n = attempts.incrementAndGet();
            Attempt a = new Attempt(n);
            current = a;
            wire.add(new ArrayList<Message>(messages));
            if (n <= hangThroughAttempt) {
                if (n == 1) firstEntered.countDown();
                handler.onContent("正在输出第 " + n + " 步");
                try { a.gate.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); a.cancelled = true; }
                if (a.cancelled)
                    throw new LlmRecovery.Failure(LlmRecovery.Category.CANCELLED, LlmException.Type.NETWORK, "请求已取消", false, 0, null);
            }
            handler.onContent("处理完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            handler.onFinish("stop", new Usage(), Collections.emptyList());
        }

        void releaseCurrent() { Attempt a = current; if (a != null) a.gate.countDown(); }

        @Override public void cancelStreamOf(Thread owner) {
            streamCancels.incrementAndGet();
            if (ignoreStreamCancel) return;
            Attempt a = current;
            if (a != null) { a.cancelled = true; a.gate.countDown(); }
        }
        @Override public void cancel() { cancelStreamOf(Thread.currentThread()); }
    }

    private static final class SteerManager extends SessionManager {
        volatile LlmClient modelToReturn;
        SteerManager(ConfirmUi ui, Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(ui, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return modelToReturn; }
    }

    private SteerManager newManager(Path jar, Config config, ControllableModel model) {
        SteerManager m = new SteerManager(request -> ConfirmUi.Decision.APPROVE, config, jar,
                TempWorkspaces.load(jar), ModelManager.load(jar));
        m.modelToReturn = model;
        return m;
    }

    private static ImagePart image() {
        ImagePart p = new ImagePart(); p.mime = "image/png"; p.base64 = "QUJD"; p.name = "截图.png";
        return p;
    }

    private static boolean await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline) return false;
            Thread.sleep(10);
        }
        return true;
    }

    private static int countHistoryStarting(Session s, String text) {
        int n = 0;
        for (Message m : s.messages) if (m != null && m.content != null && m.content.startsWith(text)) n++;
        return n;
    }

    @Test public void runningTextImageAndDispatchCommandSteerImmediatelyIntoPendingSupplements() throws Exception {
        Path jar = temp.newFolder("steer-input").toPath();
        Config config = Config.load(jar);
        ControllableModel model = new ControllableModel();
        model.ignoreStreamCancel = true; // 打断信号照发，但流暂时不结束，方便确定性地检查挂起队列
        SteerManager m = newManager(jar, config, model);
        try {
            SessionHandle h = m.createSession("steer");
            m.send(h, "原始任务");
            assertTrue(model.firstEntered.await(5, TimeUnit.SECONDS));
            assertTrue(h.running);

            m.sendUserInput(h, "先分析SQL哪里会超时", null);
            assertEquals("立即进入 pendingSupplements", 1, h.session.pendingSupplements.size());
            assertEquals("先分析SQL哪里会超时", h.session.pendingSupplements.get(0));
            assertTrue("不往会话队列/串行池排新任务", h.queuedSnapshot().isEmpty());
            assertEquals("触发了 cutForSteer（取消主模型流）", 1, model.streamCancels.get());

            m.sendUserInput(h, "再看这张图优化", Collections.singletonList(image()));
            assertEquals(2, h.session.pendingSupplements.size());

            m.dispatchCommand(h, "你用自己的专属标签"); // 纯文本经 dispatchCommand 收口
            assertEquals(3, h.session.pendingSupplements.size());
            assertEquals("流一直在飞（ignoreStreamCancel），每条引导都定向取消主模型流", 3, model.streamCancels.get());

            boolean feedbackFound = false;
            boolean fakeReadFound = false;
            for (EventList.Ev ev : h.controller.eventList().snapshot()) {
                if (ev.kind == EventList.Kind.SYSTEM && ev.text != null && ev.text.contains("已打断当前执行，优先处理你的引导"))
                    feedbackFound = true;
                if (ev.kind == EventList.Kind.USER_SUPPLEMENT && ev.data instanceof SteeringReceipt
                        && ((SteeringReceipt) ev.data).isRead()) fakeReadFound = true;
            }
            assertTrue("UI 收到明确的已打断优先处理反馈", feedbackFound);
            assertFalse("尚未真正 drain 进历史发送给模型前不能标假已读", fakeReadFound);

            model.ignoreStreamCancel = false;
            model.releaseCurrent();
            assertTrue("模型下一次请求已经读到全部引导", await(() -> model.wire.size() >= 2
                    && h.session.pendingSupplements.isEmpty(), 10000));
            assertTrue(await(() -> !h.running, 10000));
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);

            assertEquals(1, countHistoryStarting(h.session, "先分析SQL哪里会超时"));
            assertEquals(1, countHistoryStarting(h.session, "再看这张图优化"));
            assertEquals(1, countHistoryStarting(h.session, "你用自己的专属标签"));
            assertTrue("引导均以 supplement 入历史", h.session.messages.stream()
                    .filter(x -> x.supplement).count() >= 3);
            assertEquals("带图引导的图片也进入历史", 1, h.session.messages.stream()
                    .filter(x -> x.supplement && x.content != null && x.content.startsWith("再看这张图优化")
                            && x.images != null && x.images.size() == 1).count());
            assertTrue(h.session.pendingSupplements.isEmpty());
            assertFalse("steer 不是用户停止", h.loop.wasInterrupted());
            assertTrue(h.loop.lastTurnSucceeded());
        } finally { m.shutdown(); }
    }

    @Test public void flagOffRestoresOriginalSendQueueingWithoutSteer() throws Exception {
        Path jar = temp.newFolder("steer-off").toPath();
        Config config = Config.load(jar);
        config.setTransient("steer.immediateDelivery", "false");
        ControllableModel model = new ControllableModel();
        SteerManager m = newManager(jar, config, model);
        try {
            SessionHandle h = m.createSession("steer-off");
            m.send(h, "第一条任务");
            assertTrue(model.firstEntered.await(5, TimeUnit.SECONDS));
            assertTrue(h.running);

            m.sendUserInput(h, "开关关闭时的排队消息", null);
            Thread.sleep(150);
            assertTrue("开关关闭：不投 steer 挂起队列", h.session.pendingSupplements.isEmpty());
            assertEquals("不取消当前流", 0, model.streamCancels.get());
            assertEquals("当前轮没结束前不开新模型请求", 1, model.attempts.get());

            model.releaseCurrent();
            assertTrue(await(() -> model.attempts.get() >= 2 && !h.running, 15000));
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
            assertEquals(1, countHistoryStarting(h.session, "开关关闭时的排队消息"));
            for (Message msg : h.session.messages) {
                if (msg.content != null && msg.content.startsWith("开关关闭时的排队消息")) {
                    assertEquals(Message.Role.USER, msg.role);
                    assertFalse("走原 send 排队：作为普通用户消息而非补充", msg.supplement);
                }
            }
            assertTrue(h.session.pendingSupplements.isEmpty());
        } finally { m.shutdown(); }
    }

    @Test public void slashAndSpecialPrefixesKeepDispatchSemanticsWhileRunning() throws Exception {
        Path jar = temp.newFolder("steer-prefix").toPath();
        Config config = Config.load(jar);
        ControllableModel model = new ControllableModel();
        model.ignoreStreamCancel = true;
        SteerManager m = newManager(jar, config, model);
        try {
            SessionHandle h = m.createSession("prefix");
            m.send(h, "原始任务");
            assertTrue(model.firstEntered.await(5, TimeUnit.SECONDS));

            m.dispatchCommand(h, "/auto");
            m.dispatchCommand(h, "&echo background-task");
            assertTrue("斜杠命令与 & 前缀不进入 steer 挂起队列", h.session.pendingSupplements.isEmpty());
            m.dispatchCommand(h, "!echo direct-bash-test");
            assertTrue(await(() -> h.session.messages.stream().anyMatch(msg ->
                    msg.content != null && msg.content.contains("[! 直接执行]")), 10000));
            assertTrue("! 直执 bash 不进入 steer 挂起队列", h.session.pendingSupplements.isEmpty());
            assertEquals("普通引导取消流的次数为 0（特殊前缀未误触发 steer）", 0, model.streamCancels.get());
            assertEquals(1, model.attempts.get());

            model.ignoreStreamCancel = false;
            model.releaseCurrent();
            assertTrue(await(() -> !h.running, 10000));
        } finally { m.shutdown(); }
    }

    @Test public void idleSendUserInputRunsAsNormalTurn() throws Exception {
        Path jar = temp.newFolder("steer-idle").toPath();
        Config config = Config.load(jar);
        ControllableModel model = new ControllableModel();
        model.hangThroughAttempt = 0;
        SteerManager m = newManager(jar, config, model);
        try {
            SessionHandle h = m.createSession("idle");
            m.sendUserInput(h, "第一条正常任务", null);
            assertTrue(await(() -> !h.running && model.attempts.get() >= 1, 10000));
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
            assertEquals(1, countHistoryStarting(h.session, "第一条正常任务"));
            for (Message msg : h.session.messages) if (msg.content != null && msg.content.startsWith("第一条正常任务"))
                assertFalse(msg.supplement);
        } finally { m.shutdown(); }
    }

    @Test public void afterUserStopImmediateInputNeverSteersIntoDyingTurn() throws Exception {
        Path jar = temp.newFolder("steer-after-stop").toPath();
        Config config = Config.load(jar);
        ControllableModel model = new ControllableModel();
        model.ignoreStreamCancel = true;
        SteerManager m = newManager(jar, config, model);
        try {
            SessionHandle h = m.createSession("after-stop");
            m.send(h, "会被用户停止的任务");
            assertTrue(model.firstEntered.await(5, TimeUnit.SECONDS));
            m.stop(h);
            assertTrue(h.loop.wasInterrupted());
            model.releaseCurrent();
            // 停止收尾仍在进行时立即发新消息：不得投 pendingSupplements（不复活被停轮次），走正常新轮次
            m.sendUserInput(h, "停止后立刻发的新消息", null);
            assertTrue(h.session.steeringSnapshot().stream()
                    .noneMatch(r -> r.text != null && r.text.startsWith("停止后立刻发的新消息")));
            assertTrue(await(() -> !h.running && countHistoryStarting(h.session, "停止后立刻发的新消息") == 1, 15000));
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
            assertEquals(1, countHistoryStarting(h.session, "停止后立刻发的新消息"));
            for (Message msg : h.session.messages) if (msg.content != null && msg.content.startsWith("停止后立刻发的新消息"))
                assertFalse("作为停止后的新用户轮次而非被停轮次的补充", msg.supplement);
            assertTrue(h.session.pendingSupplements.isEmpty());
        } finally { m.shutdown(); }
    }

    @Test public void raceBetweenTurnEndAndInputSteerNeverLosesOrDuplicatesGuidance() throws Exception {
        Path jar = temp.newFolder("steer-race").toPath();
        Config config = Config.load(jar);
        ControllableModel model = new ControllableModel();
        model.hangThroughAttempt = 0; // 模型立刻回答，让每次发送都撞在回合开始/收尾的真实窗口上
        SteerManager m = newManager(jar, config, model);
        try {
            SessionHandle h = m.createSession("race");
            List<String> allTexts = Collections.synchronizedList(new ArrayList<String>());
            List<ImagePart> img = Collections.singletonList(image());
            int rounds = 40;
            for (int r = 0; r < rounds; r++) {
                if (r % 2 == 0) m.send(h, "基础任务 " + r); // 一半在已有回合运行时发、一半在空闲边界并发发
                final String t1 = "并发引导" + r + "甲。";
                final String t2 = "并发引导" + r + "乙。";
                allTexts.add(t1); allTexts.add(t2);
                final CountDownLatch gun = new CountDownLatch(1);
                final List<ImagePart> sendImages = r % 4 == 0 ? img : null;
                Thread a = new Thread(() -> { try { gun.await(); } catch (InterruptedException ignored) { } m.sendUserInput(h, t1, null); });
                Thread b = new Thread(() -> { try { gun.await(); } catch (InterruptedException ignored) { } m.sendUserInput(h, t2, sendImages); });
                a.setDaemon(true); b.setDaemon(true);
                a.start(); b.start();
                Thread.sleep((r * 7) % 5); // 0..4ms 抖动，覆盖不同收尾阶段
                gun.countDown();
                a.join(10000); b.join(10000);
                assertFalse(a.isAlive() || b.isAlive());
                assertTrue("本轮发送后应在限定时间内转空闲", await(() -> !h.running, 15000));
                h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
            }
            assertFalse(h.running);
            assertTrue("结束时挂起补充队列必须排空", h.session.pendingSupplements.isEmpty());
            for (String text : allTexts) {
                assertEquals("每条引导必须恰好入历史一次: " + text, 1, countHistoryStarting(h.session, text));
            }
            assertFalse(h.loop.wasInterrupted());
        } finally { m.shutdown(); }
    }
}
