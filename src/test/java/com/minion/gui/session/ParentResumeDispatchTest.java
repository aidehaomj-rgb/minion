package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.TaskState;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.StopReviewResponse;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.Assert.*;

/**
 * WP13 §6.6-14（GUI 入口）：子 Agent 返回时主 Agent 正空闲——经真实的 SessionManager / SessionDispatcher
 * 在这个会话的串行队列上续接没做完的任务。入口是真实的：m.send 发消息、真实的 RuntimeConfigurer 给子 Agent 建运行时、
 * SessionLoader 绑定的续接回调、SessionDispatcher 的 fence 与提交；模型是桩（子 Agent 的模型桩卡在闸上，由测试放行）。
 *
 * <p>不 sleep 计时：等回合结束靠 SessionManager 监听器的运行状态变化，等子 Agent 返回靠它的模型线程。
 */
public class ParentResumeDispatchTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    /** 派发 1 次 + 之后连着 4 次断流：主回合停在 stream_incomplete 时的请求总数 */
    private static final int BROKEN_TURN_REQUESTS = 5;

    /** 主 Agent 的模型桩：脚本按序出牌，最后一幕一直重复；非流式请求（结束核验）交给既有夹具 */
    private static final class MainClient implements LlmClient {
        final FakeLlmClient peer = new FakeLlmClient();
        final java.util.ArrayDeque<Object> turns = new java.util.ArrayDeque<Object>();
        final AtomicInteger requests = new AtomicInteger();
        /** 每次请求所在的线程：续接必须和用户回合排在同一个会话线程上 */
        final List<Thread> threads = Collections.synchronizedList(new ArrayList<Thread>());
        volatile AgentLoop loop;
        /** 接下来这么多次请求「响应流在收到完成信号前断开」（从请求序号 incompleteFromRequest 起算） */
        volatile int incompleteFromRequest = 1, incompleteRequests;
        /** 最后一次断流发出去之前要办的事（在会话线程上、主回合还活着的时候）：P1-2 用它把子 Agent 的返回精确放进收尾前的那个窗口 */
        volatile Runnable beforeLastIncomplete;

        void text(String text) { turns.addLast(text); }
        void fixed(List<ToolCall> calls) { turns.addLast(calls); }
        void dynamic(Function<AgentLoop, List<ToolCall>> turn) { turns.addLast(turn); }

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            int request = requests.incrementAndGet();
            threads.add(Thread.currentThread());
            if (incompleteRequests > 0 && request >= incompleteFromRequest) {
                incompleteRequests--;
                if (incompleteRequests == 0 && beforeLastIncomplete != null) beforeLastIncomplete.run();
                handler.onContent("只收到半截");
                handler.onFinish("incomplete", new Usage(), null);
                return;
            }
            Object turn = turns.peekFirst();
            if (turn == null) throw new LlmException(LlmException.Type.OTHER, "主模型脚本为空", false);
            if (turns.size() > 1) turns.removeFirst();
            Usage usage = new Usage();
            usage.inputTokens = 10;
            usage.outputTokens = 5;
            List<ToolCall> calls = Collections.emptyList();
            if (turn instanceof String) handler.onContent((String) turn);
            else if (turn instanceof List) calls = (List<ToolCall>) turn;
            else calls = ((Function<AgentLoop, List<ToolCall>>) turn).apply(loop);
            handler.onFinish(calls.isEmpty() ? "stop" : "tool_calls", usage, calls);
        }

        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return peer.completeChat(messages, systemPrompt);
        }

        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            return peer.reviewStop(input, systemPrompt);
        }
    }

    /** 子 Agent 的模型桩：卡在闸上等测试放行，放行后回一句带完成标记的结论 */
    private static final class ChildClient implements LlmClient {
        final CountDownLatch release;
        final FakeLlmClient script = new FakeLlmClient();
        /** 子 Agent 是在哪个线程上发模型请求的：测试靠 join 它等子 Agent 真正返回 */
        volatile Thread servedBy;
        ChildClient(CountDownLatch release) {
            this.release = release;
            script.addTurn("已返回。子任务结论。" + AgentLoop.TASK_COMPLETE_MARKER);
        }
        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            servedBy = Thread.currentThread();
            try { release.await(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                handler.onError(new LlmException(LlmException.Type.OTHER, "子任务被中断", false));
                return;
            }
            script.streamChat(messages, tools, handler);
        }
        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return script.completeChat(messages, systemPrompt);
        }
        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            return script.reviewStop(input, systemPrompt);
        }
    }

    /** 会话管理器：主 Agent 用 MainClient；会话建好以后 newLlm 的调用都来自子 Agent 的运行时工厂（RuntimeConfigurer），给子 Agent 桩 */
    private static final class Manager extends SessionManager {
        final MainClient main = new MainClient();
        final CountDownLatch release = new CountDownLatch(1);
        final List<ChildClient> children = Collections.synchronizedList(new ArrayList<ChildClient>());
        volatile boolean sessionCreated;

        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models) {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }

        @Override public LlmClient newLlm(ModelConfig mc) {
            if (!sessionCreated) return main;
            ChildClient child = new ChildClient(release);
            children.add(child);
            return child;
        }
    }

    /** 记运行状态的变化：等「第一轮停下」「续接的一轮也停下」都靠它，不靠计时 */
    private static final class RunningLog implements SessionManager.Listener {
        final List<Boolean> changes = Collections.synchronizedList(new ArrayList<Boolean>());
        final CountDownLatch firstIdle = new CountDownLatch(1);
        final CountDownLatch secondIdle = new CountDownLatch(1);
        final List<String> errors = Collections.synchronizedList(new ArrayList<String>());
        private boolean running;
        /** 运行 → 空闲转过几次（P1-2 的用例按次数等，不靠上面两个闸门：它们在第一次空闲时就都放了） */
        final AtomicInteger idles = new AtomicInteger();
        @Override public void onSessionRunningChanged(SessionHandle h, boolean value) {
            changes.add(value);
            if (value) running = true;
            else if (running) { running = false; idles.incrementAndGet(); firstIdle.countDown(); secondIdle.countDown(); }
        }
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { errors.add(message); }
        int started() {
            int count = 0;
            boolean was = false;
            for (boolean value : new ArrayList<Boolean>(changes)) { if (value && !was) count++; was = value; }
            return count;
        }
    }

    private Manager manager;
    private RunningLog log;

    @org.junit.After public void cleanup() { if (manager != null) manager.shutdown(); }

    private static ToolCall call(String name, String arguments) {
        ToolCall call = new ToolCall();
        call.id = name.toLowerCase() + "-" + System.nanoTime();
        call.name = name;
        call.arguments = arguments;
        return call;
    }

    private static List<String> systemLines(SessionHandle h) {
        List<String> out = new ArrayList<String>();
        for (EventList.Ev e : h.controller.eventList().snapshot())
            if (e.kind == EventList.Kind.SYSTEM) out.add(e.text);
        return out;
    }

    private static int noticeBatches(SessionHandle h) {
        int batches = 0;
        for (Message m : h.session.messages) if (m.noticeIds != null && !m.noticeIds.isEmpty()) batches++;
        return batches;
    }

    private static int userMessages(SessionHandle h) {
        int count = 0;
        for (Message m : h.session.messages)
            if (m.role == Message.Role.USER && !m.supplement && m.noticeIds == null) count++;
        return count;
    }

    private static boolean containsLine(List<String> lines, String fragment) {
        for (String line : lines) if (line.contains(fragment)) return true;
        return false;
    }

    private static String state(SessionHandle h) {
        StringBuilder out = new StringBuilder("\n任务: status=" + h.session.taskState.status + " pauseCode="
                + h.session.taskState.pauseCode + " running=" + h.running + " continuations="
                + h.session.taskState.notificationContinuations + " undelivered=" + h.loop.undeliveredChildNotices()
                + " queue=" + h.queuedSnapshot().size() + " runningChanges=" + h.session.taskState.notificationContinuations);
        for (TaskState.Child c : h.session.taskState.children)
            out.append("\n  子任务 ").append(c.id, 0, Math.min(8, c.id.length())).append(' ').append(c.status);
        out.append("\n系统行:").append(systemLines(h));
        return out.toString();
    }

    /** 建一个工作区在临时目录里的会话，脚本：派发一个后台子任务（模型卡在闸上）→ 之后连着 4 次断流 */
    private SessionHandle idleAfterBrokenStream(String configOverrides) throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config.load(jar);                                   // 生成外部配置
        if (configOverrides != null) {
            Path file = jar.resolve("config.properties");
            Files.write(file, (new String(Files.readAllBytes(file), StandardCharsets.UTF_8) + "\n" + configOverrides)
                    .getBytes(StandardCharsets.UTF_8));
        }
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Path workDir = tmp.newFolder("work").toPath();
        Files.createDirectories(workDir.resolve(".minion").resolve("skills"));
        assertTrue(ws.add("ws", workDir.toString(), null, ".minion/skills"));
        assertTrue(ws.setCurrent("ws"));
        manager = new Manager(Config.load(jar), jar, ws, ModelManager.load(jar));
        manager.main.peer.stopKind = "task";
        manager.main.peer.stopStatuses.add("completed");
        SessionHandle h = manager.createSession("空闲续接");
        manager.sessionCreated = true;
        manager.main.loop = h.loop;
        log = new RunningLog();
        manager.addListener(log);
        manager.main.fixed(Collections.singletonList(call("task",
                "{\"description\":\"空闲时返回\",\"run_in_background\":true,\"mode\":\"explore\"}")));
        manager.main.incompleteFromRequest = 2;
        manager.main.incompleteRequests = 4;
        return h;
    }

    /** 续接那一轮的脚本：复核已返回待复核的子任务，然后收尾 */
    private void scriptResumeTurn() {
        manager.main.dynamic(l -> {
            List<ToolCall> calls = new ArrayList<ToolCall>();
            for (TaskState.Child c : l.session().taskState.children)
                if ("returned_needs_review".equals(c.status))
                    calls.add(call("AgentControl", "{\"action\":\"review\",\"childId\":\"" + c.id
                            + "\",\"note\":\"已核对子任务结论\"}"));
            return calls;
        });
        manager.main.text("续接后已复核，全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
    }

    /** 等子 Agent 的模型线程开始发请求（它卡在闸上），保证它在主回合停下之前就已经在跑 */
    private static void awaitChildInFlight(Manager manager) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            synchronized (manager.children) {
                for (ChildClient child : manager.children) if (child.servedBy != null) return;
            }
            Thread.sleep(10);
        }
        fail("子 Agent 没有开始发模型请求");
    }

    /** 放行子 Agent，等它的模型线程退出、它所在的执行线程收尾 */
    private static void releaseChild(Manager manager) throws Exception {
        Thread servedBy = null;
        synchronized (manager.children) { for (ChildClient child : manager.children) servedBy = child.servedBy; }
        manager.release.countDown();
        if (servedBy != null) servedBy.join(TimeUnit.SECONDS.toMillis(10));
    }

    /** 等到某个条件成立（有界；条件由别的事件推进，不是计时断言） */
    private static void await(java.util.function.BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("超时：" + what);
    }

    /** §6.6-14：开关在配置里打开（opt-in，出厂关）→ 主回合因断流停下后子 Agent 才返回 → 本会话的串行队列上自动续接一轮：
     *  通知进对话、复核、收尾；不重放用户指令；同一会话线程；监听器看到的运行状态是 跑 → 停 → 跑 → 停。 */
    @Test public void anIdleSessionIsResumedOnItsOwnQueueWhenABackgroundChildReturns() throws Exception {
        SessionHandle h = idleAfterBrokenStream("agent.resumeOnChildReturn=true");
        assertTrue("配置里的开关要写到会话上", h.loop.resumesOnChildReturn());
        scriptResumeTurn();
        try {
            manager.send(h, "调研");
            assertTrue("第一轮没有停下" + state(h), log.firstIdle.await(20, TimeUnit.SECONDS));
            assertEquals("stream_incomplete", h.session.taskState.pauseCode);
            assertEquals(BROKEN_TURN_REQUESTS, manager.main.requests.get());
            awaitChildInFlight(manager);
            assertEquals("断流停下的回合不取消子 Agent", 1, h.loop.runningBackgroundChildren());
            assertEquals("子 Agent 还没返回：没有续接", 0, h.session.taskState.notificationContinuations);

            releaseChild(manager);
            assertTrue("续接的一轮没有跑完" + state(h), log.secondIdle.await(20, TimeUnit.SECONDS));
            assertTrue("续接的一轮正常完成" + state(h), h.loop.lastTurnSucceeded());
            assertEquals("completed", h.session.taskState.status);
            assertEquals(1, h.session.taskState.notificationContinuations);
            assertEquals("续接的一轮：复核一次 + 一次收尾", BROKEN_TURN_REQUESTS + 2, manager.main.requests.get());
            assertEquals("通知进入了对话，只注入一次", 1, noticeBatches(h));
            assertEquals(0, h.loop.undeliveredChildNotices());
            assertEquals("不重放用户指令：对话里只有一条用户消息", 1, userMessages(h));
            assertEquals("只起了两轮：用户的一轮 + 续接的一轮", 2, log.started());
            assertFalse("收尾后回到空闲", h.running);
            Thread first = manager.main.threads.get(0);
            for (Thread thread : manager.main.threads)
                assertSame("续接排在同一个会话线程上，不并发重入", first, thread);
            assertTrue("界面有系统行说明在续接" + state(h),
                    containsLine(systemLines(h), "后台子 Agent 已返回，正在续接未完成的任务"));
            assertTrue("没有报错" + log.errors, log.errors.isEmpty());
        } finally { manager.release.countDown(); }
    }

    /** P2-5：immediate 模式、续接关——主回合停下之后子 Agent 才返回：通知立刻进对话，但只是排空，不开模型轮、不报运行；
     *  写进会话的是会话线程，完成回调线程不碰会话消息。 */
    @Test public void aChildReturningWhileIdleInImmediateModeIsDrainedOnTheSessionQueueWithoutATurn() throws Exception {
        SessionHandle h = idleAfterBrokenStream("agent.childNotice.mode=immediate");
        try {
            final Set<Thread> writers = ConcurrentHashMap.newKeySet();
            final List<Message> real = new ArrayList<Message>(h.session.messages);
            h.session.messages = new AbstractList<Message>() {
                @Override public Message get(int index) { return real.get(index); }
                @Override public int size() { return real.size(); }
                @Override public boolean add(Message message) { writers.add(Thread.currentThread()); return real.add(message); }
            };
            manager.send(h, "调研");
            assertTrue("第一轮没有停下" + state(h), log.firstIdle.await(20, TimeUnit.SECONDS));
            awaitChildInFlight(manager);
            releaseChild(manager);
            await(() -> noticeBatches(h) == 1, "通知进对话");
            await(() -> h.loop.undeliveredChildNotices() == 0, "台账里没有待处理的通知");
            assertEquals("只是排空，不开模型轮" + state(h), BROKEN_TURN_REQUESTS, manager.main.requests.get());
            assertEquals("只起了用户那一轮", 1, log.started());
            assertFalse("不开续接：回到空闲", h.running);
            assertEquals("会话里的消息都由会话线程写入（通知也是）", Collections.singleton(manager.main.threads.get(0)), writers);
            assertTrue("没有报错" + log.errors, log.errors.isEmpty());
        } finally { manager.release.countDown(); }
    }

    /** 2026-12-17 审计 P1-2：子 Agent 在「主回合最后一个安全点之后、界面还没转空闲之前」返回——核心在回合 finally 里补问续接时
     *  running 还没放下，提交方只能不接；以前核心已经把这一代记成请求过，就再也不会问了，通知要等用户再发消息才续接。
     *  现在界面收尾转空闲的同一处会补问一次。子 Agent 的返回用桩上的闸门精确放在最后一次断流之前（在会话线程上等它入账），不靠计时。 */
    @Test public void aChildReturningBeforeTheSessionTurnsIdleIsStillResumed() throws Exception {
        SessionHandle h = idleAfterBrokenStream("agent.resumeOnChildReturn=true");
        scriptResumeTurn();
        try {
            manager.main.beforeLastIncomplete = () -> {
                try {
                    awaitChildInFlight(manager);
                    releaseChild(manager);
                    await(() -> h.loop.undeliveredChildNotices() == 1, "子 Agent 的返回通知入账");
                } catch (Exception e) { throw new RuntimeException(e); }
            };
            manager.send(h, "调研");
            assertTrue("主回合没有停下" + state(h), log.firstIdle.await(20, TimeUnit.SECONDS));
            await(() -> log.idles.get() >= 2, "收尾前返回的子 Agent 触发的续接那一轮停下" + state(h));
            assertTrue("续接的一轮正常完成" + state(h), h.loop.lastTurnSucceeded());
            assertEquals(1, h.session.taskState.notificationContinuations);
            assertEquals("续接的一轮：复核一次 + 一次收尾", BROKEN_TURN_REQUESTS + 2, manager.main.requests.get());
            assertEquals(0, h.loop.undeliveredChildNotices());
            assertEquals("只起了两轮：用户的一轮 + 续接的一轮", 2, log.started());
            assertFalse(h.running);
            assertTrue("没有报错" + log.errors, log.errors.isEmpty());
        } finally { manager.release.countDown(); }
    }

    /** 请求到达时这个会话已经有一轮在跑（用户先发了消息）：不另开一轮——活动回合会在自己的安全点取通知；fence 是 SessionHandle.running。 */
    @Test public void aResumeRequestArrivingWhileATurnRunsDoesNotStartASecondOne() throws Exception {
        SessionHandle h = idleAfterBrokenStream("agent.resumeOnChildReturn=true");
        try {
            manager.send(h, "调研");
            assertTrue(log.firstIdle.await(20, TimeUnit.SECONDS));
            awaitChildInFlight(manager);
            h.running = true;                                        // 用户的一轮正在跑
            releaseChild(manager);
            await(() -> h.loop.undeliveredChildNotices() == 1, "子 Agent 的返回通知入账");
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
            h.running = false;                                       // 那一轮结束了（这条通知留给下一轮）
            assertEquals("没有为它另开一轮" + state(h), BROKEN_TURN_REQUESTS, manager.main.requests.get());
            assertEquals(0, h.session.taskState.notificationContinuations);
            assertFalse(containsLine(systemLines(h), "子 Agent 已返回"));
            assertEquals("通知还在，没被并行的那一轮取走", 1, h.loop.undeliveredChildNotices());
            assertEquals(1, log.started());
        } finally { manager.release.countDown(); }
    }

    /** 队列里有用户更新的指令：只留一条系统行，不抢在用户指令前面开轮，模型一次请求都不多发 */
    @Test public void aQueuedUserInstructionWinsOverTheResume() throws Exception {
        SessionHandle h = idleAfterBrokenStream("agent.resumeOnChildReturn=true");
        try {
            manager.send(h, "调研");
            assertTrue(log.firstIdle.await(20, TimeUnit.SECONDS));
            awaitChildInFlight(manager);
            // 用户在空闲后、子 Agent 返回前排了一条指令（排队入口：运行中才排队，所以先占住 running 再放回空闲）
            h.running = true;
            manager.stageGuidance(h, "用户排队的新任务", null);
            h.running = false;
            assertEquals(1, h.queuedSnapshot().size());

            releaseChild(manager);
            await(() -> h.loop.undeliveredChildNotices() == 1, "子 Agent 的返回通知入账");
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);   // 队列里如果排了续接，到这里一定跑完了
            assertEquals("模型一次请求都没多发" + state(h), BROKEN_TURN_REQUESTS, manager.main.requests.get());
            assertEquals(0, h.session.taskState.notificationContinuations);
            assertEquals("用户的指令原样留在队列里", 1, h.queuedSnapshot().size());
            assertFalse(h.running);
            assertTrue(containsLine(systemLines(h), "队列里有你的指令，未自动续接"));
            assertFalse(containsLine(systemLines(h), "正在续接未完成的任务"));
            assertEquals("通知留着，等用户的下一轮", 1, h.loop.undeliveredChildNotices());
        } finally { manager.release.countDown(); }
    }

    /** 出厂配置（开关关）：子 Agent 返回后不续接、没有系统行；通知留在台账里等用户下一轮 */
    @Test public void factoryConfigDoesNotResumeTheIdleSession() throws Exception {
        SessionHandle h = idleAfterBrokenStream(null);
        assertFalse(h.loop.resumesOnChildReturn());
        try {
            manager.send(h, "调研");
            assertTrue(log.firstIdle.await(20, TimeUnit.SECONDS));
            awaitChildInFlight(manager);
            releaseChild(manager);
            await(() -> h.loop.undeliveredChildNotices() == 1, "子 Agent 的返回通知入账");
            h.pool.submit(() -> { }).get(10, TimeUnit.SECONDS);
            assertEquals(BROKEN_TURN_REQUESTS, manager.main.requests.get());
            assertEquals(0, h.session.taskState.notificationContinuations);
            assertEquals("paused", h.session.taskState.status);
            assertEquals(1, h.loop.undeliveredChildNotices());
            assertEquals(1, log.started());
            assertTrue(systemLines(h).toString(), !containsLine(systemLines(h), "子 Agent 已返回"));
        } finally { manager.release.countDown(); }
    }
}
