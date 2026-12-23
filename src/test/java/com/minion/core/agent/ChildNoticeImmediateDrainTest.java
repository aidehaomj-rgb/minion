package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P2-5：immediate 模式下子 Agent 完成回调线程不再自己排空——通知只由会话线程在安全点写进会话。
 *  会话线程用一条单线程队列模拟（和界面 h.pool、SDK 轮次队列同构），提交方把空闲排空排到它上面。 */
public class ChildNoticeImmediateDrainTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 会话消息列表：记下每次写入发生在哪个线程 */
    private static final class ThreadRecordingList extends AbstractList<Message> {
        final List<Message> delegate = new ArrayList<Message>();
        final Set<Thread> writers = ConcurrentHashMap.newKeySet();
        @Override public Message get(int index) { return delegate.get(index); }
        @Override public int size() { return delegate.size(); }
        @Override public boolean add(Message message) { writers.add(Thread.currentThread()); return delegate.add(message); }
    }

    private static final class Rig {
        final AgentLoop loop;
        final ThreadRecordingList messages = new ThreadRecordingList();
        final ExecutorService sessionThread = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "session-thread");
            thread.setDaemon(true);
            return thread;
        });
        final AtomicInteger drainRequests = new AtomicInteger(), drainRuns = new AtomicInteger(), resumeAsks = new AtomicInteger();
        volatile boolean accepting = true;
        final String task;
        final long revision;

        Rig(Path root, String mode) {
            Config cfg = Config.load(root.resolve("cfg"));
            cfg.set("agent.childNotice.mode", mode);
            ConfirmGate gate = new ConfirmGate(cfg, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            loop = new AgentLoop(new FakeLlmClient(), new ToolRegistry(),
                    new SystemPromptBuilder(root.resolve("p.md").toString()), gate, new AgentUi() { }, null,
                    new Workspace(root.toString()), Session.create(root.toString(), "test-model"));
            loop.session.messages = messages;
            loop.session.taskState.begin("P2-5 通知排空目标", false);
            task = loop.session.taskState.id;
            revision = loop.session.taskState.revision();
            loop.setParentResumeRequester(new AgentLoop.ParentResumeRequester() {
                @Override public boolean requestParentResume(String sessionId, long generation) {
                    resumeAsks.incrementAndGet();
                    return false;   // 这里只看排空通道，不开续接轮
                }
                @Override public boolean requestNoticeDrain(String sessionId) {
                    if (!accepting || !loop.session.id.equals(sessionId)) return false;
                    drainRequests.incrementAndGet();
                    sessionThread.execute(() -> { drainRuns.incrementAndGet(); loop.drainControlNoticesWhenIdle(); });
                    return true;
                }
            });
        }

        void register(String childId) {
            TaskState state = loop.session.taskState;
            TaskState.Child child = new TaskState.Child();
            child.id = childId; child.taskId = state.id; child.revision = state.revision();
            child.status = "completed"; child.mode = "explore";
            List<TaskState.Child> next = new ArrayList<TaskState.Child>(state.children);
            next.add(child);
            state.children = next;
        }

        void publish(String childId) {
            assertTrue("通知要入账", loop.publishChildCompletion(
                    new AgentLoop.BackgroundChild(childId, task, revision, "explore", 1000), "结果-" + childId));
        }

        /** 在会话线程上跑，返回值给调用方 */
        <T> T onSessionThread(java.util.concurrent.Callable<T> work) throws Exception {
            return sessionThread.submit(work).get(60, TimeUnit.SECONDS);
        }

        /** 等会话队列上排在前面的事（含排空任务）都做完 */
        void awaitQuiescent() throws Exception { onSessionThread(() -> null); }

        Thread sessionThreadIdentity() throws Exception { return onSessionThread(Thread::currentThread); }

        void close() {
            sessionThread.shutdownNow();
            loop.shutdown();
        }
    }

    private static List<Message> noticeMessages(Rig r) {
        List<Message> out = new ArrayList<Message>();
        for (Message message : r.messages.delegate) if (message.noticeIds != null) out.add(message);
        return out;
    }

    /** 会话里的通知顺序（每条消息一个通知 id） */
    private static List<String> deliveredOrder(Rig r) {
        List<String> order = new ArrayList<String>();
        for (Message message : noticeMessages(r)) order.addAll(message.noticeIds);
        return order;
    }

    /** 台账里的入账顺序 */
    private static List<String> ledgerOrder(Rig r) {
        List<String> order = new ArrayList<String>();
        for (ParentNotificationStore.Notice notice : r.loop.childNotifications.snapshot()) order.add(notice.id);
        return order;
    }

    private static List<Message> conversationCopy(Rig r) { return new ArrayList<Message>(r.messages.delegate); }

    /** 模拟主回合空闲时别处在读会话消息（界面回放、统计） */
    private static void scan(AgentLoop loop) {
        int seen = 0;
        for (Message message : loop.session.messages) if (message != null) seen++;
    }

    /** 模拟一个主回合：构建请求时反复遍历会话消息，轮次里隔一段做一次安全点排空 */
    private static void fakeTurn(AgentLoop loop, int scans) {
        loop.rootTurnActive = true;
        try {
            for (int i = 0; i < scans; i++) {
                scan(loop);
                if (i % 400 == 399) loop.drainControlNotices();
            }
        } finally {
            loop.rootTurnActive = false;
        }
    }

    @Test public void completionWhileIdleIsWrittenIntoTheConversationByTheSessionThreadOnly() throws Exception {
        Rig r = new Rig(tmp.newFolder().toPath(), "immediate");
        try {
            r.register("child-idle");
            Thread callback = new Thread(() -> r.publish("child-idle"), "completion-callback");
            callback.start();
            callback.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse("完成回调要返回", callback.isAlive());
            r.awaitQuiescent();
            assertEquals("空闲时 immediate 的通知要立刻进对话", 1, noticeMessages(r).size());
            assertEquals("通知只能由会话线程写进会话，完成回调线程不碰它",
                    Collections.singleton(r.sessionThreadIdentity()), r.messages.writers);
            assertEquals(1, r.drainRequests.get());
            assertEquals("接下的请求各跑一次，不重复排空", 1, r.drainRuns.get());
            assertTrue(r.loop.childNotifications.pending(r.task, r.revision).isEmpty());
        } finally {
            r.close();
        }
    }

    @Test public void concurrentCompletionsWhileTurnsStartAndRunStayOrderedWithOneCopyEach() throws Exception {
        final int children = 48, publishers = 8;
        final Rig r = new Rig(tmp.newFolder().toPath(), "immediate");
        try {
            List<Thread> callbacks = new ArrayList<Thread>();
            CountDownLatch go = new CountDownLatch(1);
            for (int publisher = 0; publisher < publishers; publisher++) {
                final int mine = publisher;
                final List<String> ids = new ArrayList<String>();
                for (int child = mine; child < children; child += publishers) {
                    r.register("child-" + child);
                    ids.add("child-" + child);
                }
                Thread thread = new Thread(() -> {
                    try { go.await(); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return; }
                    for (String id : ids) r.publish(id);
                }, "completion-callback-" + publisher);
                callbacks.add(thread);
                thread.start();
            }
            // 会话线程：主回合一个接一个地启动、结束；回合之间是空闲。回调线程就在这期间并发完成
            Future<?> turns = r.sessionThread.submit(() -> {
                try { go.await(); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return null; }
                for (int round = 0; round < 40; round++) {
                    if (round % 3 == 0) fakeTurn(r.loop, 6000); else for (int i = 0; i < 60; i++) scan(r.loop);
                }
                return null;
            });
            go.countDown();
            for (Thread callback : callbacks) {
                callback.join(TimeUnit.SECONDS.toMillis(20));
                assertFalse("完成回调 " + callback.getName() + " 要返回", callback.isAlive());
            }
            turns.get(60, TimeUnit.SECONDS);   // 会话线程上出任何异常（并发修改等）都会从这里抛出
            r.awaitQuiescent();

            assertEquals("每个子任务的通知恰好进对话一次", children, noticeMessages(r).size());
            assertEquals("对话里的顺序就是入账顺序", ledgerOrder(r), deliveredOrder(r));
            assertEquals("对话里没有重复的通知", children, new java.util.HashSet<String>(deliveredOrder(r)).size());
            assertEquals("通知只能由会话线程写进会话", Collections.singleton(r.sessionThreadIdentity()), r.messages.writers);
            assertTrue("空闲下来之后不剩没进对话的通知（不丢唤醒）", r.loop.childNotifications.pending(r.task, r.revision).isEmpty());
            assertEquals(children, r.loop.childNotifications.count(ParentNotificationStore.PROMOTED));
            assertEquals("按会话消息对账：没有该补的", 0, r.loop.childNotifications.reconcile(conversationCopy(r)));
            assertTrue(r.drainRequests.get() >= 1 && r.drainRequests.get() <= children);
            assertEquals("接下的请求各跑一次，不重复排空", r.drainRequests.get(), r.drainRuns.get());
        } finally {
            r.close();
        }
    }

    @Test public void requestNotAcceptedLeavesTheNoticeForLaterAndDoesNotBlockTheNextRequest() throws Exception {
        Rig r = new Rig(tmp.newFolder().toPath(), "immediate");
        try {
            r.accepting = false;
            r.register("child-a");
            r.register("child-b");
            r.publish("child-a");
            r.awaitQuiescent();
            assertEquals("没接下：通知留在台账，回调线程也不自己写", 0, noticeMessages(r).size());
            assertEquals(1, r.loop.childNotifications.pending(r.task, r.revision).size());

            r.accepting = true;   // 会话回来了：这一次请求要照常发出（上一次没接下不能把请求标记卡住）
            r.publish("child-b");
            r.awaitQuiescent();
            assertEquals(Arrays.asList("child-a", "child-b"), childOrder(r));
            assertTrue(r.loop.childNotifications.pending(r.task, r.revision).isEmpty());
        } finally {
            r.close();
        }
    }

    @Test public void withoutASubmitterTheNoticeWaitsForTheNextSafePoint() throws Exception {
        Rig r = new Rig(tmp.newFolder().toPath(), "immediate");
        try {
            r.loop.setParentResumeRequester(new AgentLoop.ParentResumeRequester() {
                @Override public boolean requestParentResume(String sessionId, long generation) { return false; }
            });   // 只实现续接的提交方（例如旧适配器）：排空通道用默认的「不接」
            r.register("child-solo");
            r.publish("child-solo");
            r.awaitQuiescent();
            assertEquals(0, noticeMessages(r).size());
            assertEquals(1, r.loop.childNotifications.pending(r.task, r.revision).size());
            r.onSessionThread(() -> { r.loop.drainControlNotices(); return null; });   // 下一个轮次安全点
            assertEquals(Collections.singletonList("child-solo"), childOrder(r));
        } finally {
            r.close();
        }
    }

    @Test public void idleDrainDoesNotInjectBehindAnUnpairedHalfTurn() throws Exception {
        Rig r = new Rig(tmp.newFolder().toPath(), "immediate");
        try {
            r.onSessionThread(() -> {
                r.loop.session.messages.add(Message.user("查一下"));
                Message half = Message.assistant("调用工具");
                ToolCall call = new ToolCall();
                call.id = "call-1"; call.name = "Read"; call.arguments = "{}";
                half.toolCalls = Collections.singletonList(call);
                r.loop.session.messages.add(half);   // 半轮：tool_calls 还没有结果
                return null;
            });
            r.register("child-half");
            r.publish("child-half");
            r.awaitQuiescent();
            assertEquals("半轮未配对时不往后面插 user 消息", 0, noticeMessages(r).size());
            assertEquals(1, r.loop.childNotifications.pending(r.task, r.revision).size());

            r.onSessionThread(() -> {   // 结果补上之后，空闲排空照常注入
                Message result = Message.toolResult("call-1", "Read", "内容", true);
                r.loop.session.messages.add(result);
                r.loop.drainControlNoticesWhenIdle();
                return null;
            });
            assertEquals(Collections.singletonList("child-half"), childOrder(r));
        } finally {
            r.close();
        }
    }

    @Test public void idleDrainDrainsABurstInLedgerOrderUntilNothingIsPending() throws Exception {
        Rig r = new Rig(tmp.newFolder().toPath(), "immediate");
        try {
            List<String> ids = new ArrayList<String>();
            for (int i = 0; i < 6; i++) {
                String id = "child-burst-" + i;
                ids.add(id);
                r.register(id);
            }
            for (String id : ids) r.publish(id);
            r.awaitQuiescent();
            assertEquals("一批批排到没有待处理的（immediate 每批 1 条），不用等下一个轮次", ids, childOrder(r));
            assertEquals(6, noticeMessages(r).size());
            assertTrue(r.loop.childNotifications.pending(r.task, r.revision).isEmpty());
        } finally {
            r.close();
        }
    }

    @Test public void defaultBatchBoundaryModeDoesNotAskForAnIdleDrain() throws Exception {
        Rig r = new Rig(tmp.newFolder().toPath(), "batch_boundary");
        try {
            r.register("child-default");
            r.publish("child-default");
            r.awaitQuiescent();
            assertEquals("默认模式只在轮次边界注入：不请求空闲排空，也不自己写", 0, r.drainRequests.get());
            assertEquals(0, noticeMessages(r).size());
            assertEquals(1, r.loop.childNotifications.pending(r.task, r.revision).size());
            r.onSessionThread(() -> { r.loop.drainControlNotices(); return null; });
            assertEquals(Collections.singletonList("child-default"), childOrder(r));
        } finally {
            r.close();
        }
    }

    /** 通知正文里的 childId 顺序（入账时写进去的，不依赖通知 id 的格式） */
    private static List<String> childOrder(Rig r) {
        List<String> order = new ArrayList<String>();
        for (Message message : noticeMessages(r)) {
            String text = message.content;
            order.add(text.substring(text.indexOf("childId=") + "childId=".length(), text.indexOf(" mode=")));
        }
        return order;
    }
}
