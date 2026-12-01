package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.IntentGuardNotice;
import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 路线图 T16：意图守卫的结论经会话管理层到达界面；“停止并进入计划模式”把原请求以计划模式重发。 */
public class SessionManagerPlanSuggestTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    /** 主模型桩：意图检查答“有歧义”；blockFirst=true 时第一次正式请求一直挂着直到被取消（模拟正在执行的任务）。 */
    private static final class GuardedFake extends FakeLlmClient {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger streams = new AtomicInteger();
        volatile boolean blockFirst;
        @Override public String quickComplete(List<Message> messages, String systemPrompt, int maxTokens, long timeoutMillis) {
            return "{\"ambiguous\":true,\"complex\":false,\"missing\":[\"目标模块\"],\"questions\":[],\"reason\":\"对象不明\"}";
        }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler) throws LlmException {
            if (blockFirst && streams.incrementAndGet() == 1) {
                entered.countDown();
                try { release.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new LlmException(LlmException.Type.NETWORK, "canceled", false);
            }
            super.streamChat(messages, tools, handler);
        }
        @Override public void cancel() { release.countDown(); }
    }

    private static final class GuardedManager extends SessionManager {
        final List<GuardedFake> created = new ArrayList<GuardedFake>();
        GuardedManager(ConfirmUi ui, Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(ui, config, jar, ws, models, new ArrayList<com.minion.core.skills.Skill>(), null, null);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { GuardedFake f = new GuardedFake(); created.add(f); return f; }
    }

    /** 只关心意图守卫通知的监听器：其余必需回调给空实现。 */
    private abstract static class GuardListener implements SessionManager.Listener {
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { }
    }

    @Test public void theNoticeReachesTheListenerAndRestartRunsTheSameRequestInPlanMode() throws Exception {
        Path jar = tmp.newFolder("plan-suggest-jar").toPath();
        Config config = Config.load(jar);
        config.set("intent.guard.mode", "HINT");
        final BlockingQueue<IntentGuardNotice> notices = new LinkedBlockingQueue<IntentGuardNotice>();
        GuardedManager m = new GuardedManager(FAKE_UI, config, jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        try {
            m.addListener(new GuardListener() {
                @Override public void onIntentGuardSuggested(SessionHandle h, IntentGuardNotice notice) { notices.add(notice); }
            });
            SessionHandle h = m.createSession("规划建议");
            GuardedFake llm = m.created.get(0);
            llm.blockFirst = true;
            llm.stopKind = "task";
            llm.addTurn("登录流程优化计划：\n1. 目标：缩短登录耗时。\n2. 步骤：梳理登录模块、列出改动点、补测试。\n3. 验收：现有登录用例全部通过。");
            m.send(h, "帮我优化一下登录流程");

            IntentGuardNotice notice = notices.poll(15, TimeUnit.SECONDS);
            assertNotNull("意图守卫的结论应到达监听器", notice);
            assertEquals("帮我优化一下登录流程", notice.input);
            assertTrue(notice.ambiguous);
            assertEquals(h.id, notice.sessionId);
            assertTrue("任务此时仍在执行", llm.entered.await(15, TimeUnit.SECONDS));

            m.restartInPlanMode(h, notice);
            h.pool.submit(() -> {}).get(30, TimeUnit.SECONDS);     // 会话线程空闲即两个回合都已结束

            assertEquals("plan", h.session.taskState.executionMode);
            assertEquals("原请求原样重发了一次", 2, h.session.messages.stream()
                    .filter(x -> x.role == Message.Role.USER && "帮我优化一下登录流程".equals(x.content)).count());
            assertEquals("两次正式请求：被打断的一次（挂在桩里，未计入脚本请求）+ 计划回合", 2, llm.streams.get());
            assertEquals(1, llm.requests.size());
            assertTrue(llm.requests.get(0).messages.stream().anyMatch(message->message.content!=null
                    &&message.content.contains("当前回合模式：计划")&&message.content.contains("本会话的计划文件：")));
            assertTrue("计划回合正常收尾", h.loop.lastTurnSucceeded());
            assertFalse(h.running);
            assertNull("计划回合本来就在只读规划：不再弹第二次建议条", notices.poll(500, TimeUnit.MILLISECONDS));
        } finally { m.shutdown(); }
    }

    @Test public void restartingAFinishedTurnDoesNothing() throws Exception {
        Path jar = tmp.newFolder("plan-suggest-idle-jar").toPath();
        Config config = Config.load(jar);
        config.set("intent.guard.mode", "HINT");
        GuardedManager m = new GuardedManager(FAKE_UI, config, jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        try {
            SessionHandle h = m.createSession("回合已结束");
            GuardedFake llm = m.created.get(0);
            llm.addTurn("好的。");
            m.send(h, "帮我优化一下登录流程");
            h.pool.submit(() -> {}).get(30, TimeUnit.SECONDS);
            assertFalse(h.running);
            IntentGuardNotice stale = new IntentGuardNotice(h.id, "t", "帮我优化一下登录流程", true, false,
                    java.util.Collections.<String>emptyList(), java.util.Collections.<String>emptyList(), "");
            m.restartInPlanMode(h, stale);                                     // 回合已结束：没有可停止的东西
            assertEquals("normal", h.session.taskState.executionMode);
            assertEquals(1, h.session.messages.stream().filter(x -> x.role == Message.Role.USER).count());
        } finally { m.shutdown(); }
    }

    @Test public void offModeNeverNotifiesAndTheListenerMethodIsOptional() throws Exception {
        Path jar = tmp.newFolder("plan-suggest-off-jar").toPath();
        Config config = Config.load(jar);
        GuardedManager m = new GuardedManager(FAKE_UI, config, jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        try {
            final int[] notified = {0};
            m.addListener(new GuardListener() {
                @Override public void onIntentGuardSuggested(SessionHandle h, IntentGuardNotice notice) { notified[0]++; }
            });
            SessionHandle h = m.createSession("关闭守卫");
            GuardedFake llm = m.created.get(0);
            llm.addTurn("好的。");
            m.send(h, "帮我优化一下登录流程");
            h.pool.submit(() -> {}).get(30, TimeUnit.SECONDS);
            assertEquals("默认 OFF：不给建议", 0, notified[0]);
            assertEquals(1, llm.requests.size());
        } finally { m.shutdown(); }
    }
}
