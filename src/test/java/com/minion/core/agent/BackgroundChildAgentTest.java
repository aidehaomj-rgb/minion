package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.StopReviewResponse;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static org.junit.Assert.*;

/**
 * §8.1 后台子 agent 验收（2026-11-23 修复）：task 的 run_in_background 必须真正执行子 agent。
 * 此前只登记不执行——子任务永远停在 running，child_wait 等不到结果，僵尸记录还会挡住后续派发。
 *
 * <p>两个模型桩互相独立：主 agent 用 {@link MainClient}（脚本里可以按运行时状态生成工具调用，
 * 例如复核一个 id 只有派发后才知道的子任务）；子 agent 每个各拿一份 {@link ChildClient}
 * （回复脚本从头出牌，并发在途/请求数记到共享的 {@link ChildProbe}）。
 */
public class BackgroundChildAgentTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 主 agent 模型桩：脚本按序出牌，最后一幕一直重复；非流式请求（结束核验）交给既有夹具 */
    private static final class MainClient implements LlmClient {
        final FakeLlmClient peer = new FakeLlmClient();
        final java.util.ArrayDeque<Object> turns = new java.util.ArrayDeque<Object>();
        final AtomicInteger requests = new AtomicInteger();
        volatile AgentLoop loop;
        /** 注入模型故障（走失败回调，与真实客户端报错同一条路）：请求序号（本任务内从 1 起）等于 failAtRequest 的那一次报错。0 = 不注入 */
        volatile int failAtRequest;
        /** 接下来这么多次请求「响应流在收到完成信号前断开」（连满 4 次回合以 stream_incomplete 停下；子 Agent 不受影响，继续跑）。
         *  只从请求序号 incompleteFromRequest 起算（2 = 跳过派发那一次）。0 = 不注入 */
        volatile int incompleteFromRequest = 1, incompleteRequests;

        void text(String text) { turns.addLast(text); }

        void fixed(List<ToolCall> calls) { turns.addLast(calls); }

        void dynamic(Function<AgentLoop, List<ToolCall>> turn) { turns.addLast(turn); }

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            int request = requests.incrementAndGet();
            if (failAtRequest > 0 && request == failAtRequest) {
                handler.onError(new LlmException(LlmException.Type.AUTH, "注入的模型故障", false));
                return;
            }
            if (incompleteRequests > 0 && request >= incompleteFromRequest) {
                incompleteRequests--;
                handler.onContent("只收到半截");
                handler.onFinish("incomplete", new Usage(), null);
                return;
            }
            // 最后一幕一直重复（不轮转：轮转会把开头的派发再演一遍）
            Object turn = turns.peekFirst();
            if (turn == null) throw new LlmException(LlmException.Type.OTHER, "主模型脚本为空", false);
            if (turns.size() > 1) turns.removeFirst();
            Usage usage = new Usage();
            usage.inputTokens = 10;
            usage.outputTokens = 5;
            List<ToolCall> calls = Collections.emptyList();
            if (turn instanceof String) {
                handler.onContent((String) turn);
            } else if (turn instanceof List) {
                calls = (List<ToolCall>) turn;
            } else {
                calls = ((Function<AgentLoop, List<ToolCall>>) turn).apply(loop);
            }
            handler.onFinish(calls.isEmpty() ? "stop" : "tool_calls", usage, calls);
        }

        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return peer.completeChat(messages, systemPrompt);
        }

        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            return peer.reviewStop(input, systemPrompt);
        }
    }

    /** 所有子 agent 共享的观测与控制：并发在途、请求计数、慢速/阻塞/会合 */
    private static final class ChildProbe {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        final AtomicInteger requests = new AtomicInteger();
        /** 每次请求的固定耗时（模拟慢模型，让并发/串行关系可观测） */
        volatile long holdMillis;
        /** 非 null：请求先在此会合（验证并发）；超时放行，串行执行时不会卡死 */
        volatile CyclicBarrier rendezvous;
        volatile CountDownLatch blockUntil;
        /** 按子 Agent 记的闸门（派发时由脚本回调登记）：几个子 Agent 各堵在各的闸门上，才能定出「一个先返回、另一个还在跑」 */
        final java.util.concurrent.ConcurrentMap<String, CountDownLatch> gates = new java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>();
        volatile boolean aborted;
    }

    /** 单个子 agent 的模型桩：自带一份回复脚本，计数记到共享探针 */
    private static final class ChildClient implements LlmClient {
        final ChildProbe probe;
        final FakeLlmClient script;
        /** 只堵这一个子 Agent 的闸门（可空） */
        final CountDownLatch ownGate;

        ChildClient(ChildProbe probe, FakeLlmClient script, CountDownLatch ownGate) {
            this.probe = probe; this.script = script; this.ownGate = ownGate;
        }

        @Override public void streamChat(List<Message> messages, List<JsonObject> tools,
                                         StreamHandler handler) throws LlmException {
            ChildProbe probe = this.probe;
            int inFlight = probe.active.incrementAndGet();
            probe.maxActive.getAndUpdate(m -> Math.max(m, inFlight));
            probe.requests.incrementAndGet();
            try {
                if (probe.aborted) {
                    handler.onError(new LlmException(LlmException.Type.OTHER, "子任务已被取消", false));
                    return;
                }
                if (ownGate != null) ownGate.await();
                CountDownLatch gate = probe.blockUntil;
                if (gate != null) gate.await();
                CyclicBarrier barrier = probe.rendezvous;
                if (barrier != null) {
                    try { barrier.await(10, TimeUnit.SECONDS); }
                    catch (java.util.concurrent.TimeoutException | java.util.concurrent.BrokenBarrierException notConcurrent) {
                        probe.aborted = true;   // 没等到另一个子 agent：后面的请求直接报错，不拖长测试
                        handler.onError(new LlmException(LlmException.Type.OTHER, "子 agent 未能并发执行", false));
                        return;
                    }
                }
                if (probe.holdMillis > 0) Thread.sleep(probe.holdMillis);
                script.streamChat(messages, tools, handler);
            } catch (InterruptedException interrupted) {
                probe.aborted = true;
                Thread.currentThread().interrupt();
                handler.onError(new LlmException(LlmException.Type.OTHER, "子任务被中断", false));
            } finally {
                probe.active.decrementAndGet();
            }
        }

        @Override public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            return script.completeChat(messages, systemPrompt);
        }

        @Override public StopReviewResponse reviewStop(String input, String systemPrompt) throws LlmException {
            return script.reviewStop(input, systemPrompt);
        }
    }

    private static final class Rig {
        final MainClient main = new MainClient();
        final ChildProbe child = new ChildProbe();
        /** 每个子 agent 的回复脚本：派发时（带 childId）对新的夹具重新套用，所以每个子 agent 都从头出牌 */
        BiConsumer<String, FakeLlmClient> childScript = (id, script) -> { };
        final AgentLoop loop;

        final List<String> childUiEvents = Collections.synchronizedList(new ArrayList<String>());
        /** 内核相位通知（AgentUi.onPhase；null 记成 "null"），验证遥测相位成对发出 */
        final List<String> phases = Collections.synchronizedList(new ArrayList<String>());

        Rig(TemporaryFolder tmp) {
            ToolRegistry registry = new ToolRegistry();
            registry.register(new com.minion.core.tools.example.ExampleTool());
            Workspace ws = new Workspace(tmp.getRoot().getPath());
            registry.register(new com.minion.core.tools.ReadTool(ws));
            registry.register(new com.minion.core.tools.StructuredOutputTool());
            registry.register(new com.minion.core.tools.WriteTool(ws));
            loop = new AgentLoop(main, registry, new SystemPromptBuilder(null),
                    new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                    new AgentUi() {
                        public void onContent(String s) { }
                        public void onWarning(String s) { }
                        public void onError(String s) { }
                        public void onChildEvent(String id, String kind, String text, Object data) {
                            childUiEvents.add(id + ":" + kind + ":" + (text == null ? "" : text));
                        }
                        @Override public void onPhase(String phase) { phases.add(String.valueOf(phase)); }
                    }, null, ws, Session.create(tmp.getRoot().getPath(), "test-model"));
            main.loop = loop;
            main.peer.stopKind = "task";
            main.peer.stopStatuses.add("completed");
            loop.setAgentRuntimeFactory((model, id) -> {
                FakeLlmClient script = new FakeLlmClient();
                childScript.accept(id, script);
                return new AgentRuntime(new ChildClient(child, script, child.gates.get(id)), "test-model", 60000, 0.8, registry, ws, false);
            });
            loop.roundLimit = 16;
        }

        /** 给之后派发的每个子 agent 追加回复脚本 */
        void childReplies(BiConsumer<String, FakeLlmClient> replies) { childScript = childScript.andThen(replies); }

        /** 之后派发的子 agent 按派发先后各堵在各人的闸门上 */
        void childBlocksInDispatchOrder(final CountDownLatch... gates) {
            final AtomicInteger dispatched = new AtomicInteger();
            childScript = childScript.andThen((id, script) -> child.gates.put(id, gates[dispatched.getAndIncrement()]));
        }

        /** 注入模型故障：主 Agent 这一次任务的第 2 个请求（派发之后那一个）直接失败 → 回合以 model_error 停下、子 Agent 被一并取消 */
        void failSecondRequest() { main.failAtRequest = 2; }

        /** 让主 Agent 派发之后的响应流连着断：回合以 stream_incomplete 停下，已派发的后台子 Agent 不受影响继续跑 */
        void breakStreamsAfterDispatch(int requests) { main.incompleteFromRequest = 2; main.incompleteRequests = requests; }

        /** 让主 Agent 的每一个请求都断流（包括之后的回合）：每个回合 4 次后停在 stream_incomplete */
        void breakEveryStream() { main.incompleteFromRequest = 1; main.incompleteRequests = 1000; }

        ToolCall call(String name, String arguments) {
            ToolCall call = new ToolCall();
            call.id = name.toLowerCase() + "-" + System.nanoTime();
            call.name = name;
            call.arguments = arguments;
            return call;
        }

        /** 主 agent 派发一个后台子任务 */
        void dispatch(String description, String extra) {
            main.fixed(Collections.singletonList(call("task",
                    "{\"description\":\"" + description + "\",\"run_in_background\":true" + extra + "}")));
        }

        /** 主 agent 一次复核全部“已返回待复核”的子任务（childId 只有派发后才知道，所以运行时生成） */
        void reviewAllPending() {
            main.dynamic(l -> {
                List<ToolCall> calls = new ArrayList<ToolCall>();
                for (TaskState.Child c : l.session().taskState.children)
                    if ("returned_needs_review".equals(c.status))
                        calls.add(call("AgentControl",
                                "{\"action\":\"review\",\"childId\":\"" + c.id + "\",\"note\":\"已核对子任务结论\"}"));
                if (calls.isEmpty()) calls.add(call("AgentControl", "{\"action\":\"child_status\"}"));
                return calls;
            });
        }

        ToolCall write(String path) {
            return call("Write", "{\"path\":\"" + path + "\",\"content\":\"主任务写入\"}");
        }

        String firstToolResultContaining(String text) {
            for (Message m : loop.messages())
                if (m.role == Message.Role.TOOL && m.content != null && m.content.contains(text)) return m.content;
            return null;
        }

        /** 某个工具在主对话里的全部结果（按先后顺序） */
        List<Message> toolResults(String tool) {
            List<Message> out = new ArrayList<Message>();
            for (Message m : loop.messages()) if (m.role == Message.Role.TOOL && tool.equals(m.name)) out.add(m);
            return out;
        }

        /** 含指定文字的后台返回通知是否已注入主对话 */
        boolean hasNotice(String text) {
            for (Message m : loop.messages())
                if (m.content != null && m.content.startsWith("[后台子Agent返回]") && m.content.contains(text)) return true;
            return false;
        }

        /** 该子任务的返回通知是否已注入主对话 */
        boolean hasNotice(TaskState.Child child) {
            return hasNotice("childId=" + child.id + " ");
        }

        List<TaskState.Child> children() {
            return new ArrayList<TaskState.Child>(loop.session().taskState.children);
        }

        /** 等全部子任务离开 running（有界轮询） */
        void awaitChildrenSettled(long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                boolean running = false;
                for (TaskState.Child c : children()) if ("running".equals(c.status)) running = true;
                if (!running) return;
                Thread.sleep(50);
            }
        }

        /** 等后台任务全部出表（有界轮询）：子任务状态先结算，任务线程收尾（通知入账、还名额）之后才出表，两件事之间有一小段窗口 */
        void awaitBackgroundJobsDrained(long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (loop.runningBackgroundChildren() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(20);
        }

        /** 失败时的现场：子任务状态 + 主对话里的工具结果 */
        String diagnose() {
            StringBuilder out = new StringBuilder("\n子任务:");
            for (TaskState.Child c : children())
                out.append("\n  ").append(c.id, 0, 8).append(' ').append(c.mode).append(' ').append(c.status)
                        .append(" 分工=").append(c.assignment).append(" 结果=").append(c.result);
            out.append("\n主对话工具结果:");
            for (Message m : loop.messages())
                if (m.role == Message.Role.TOOL)
                    out.append("\n  ").append(m.name).append(": ").append(m.content);
            return out.toString();
        }
    }

    private Rig rig;

    @After public void cleanup() { if (rig != null) rig.loop.shutdown(); }

    private Rig newRig() { rig = new Rig(tmp); return rig; }

    private static void awaitingBackgroundChange(Thread thread) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<deadline){
            if(thread.getState()==Thread.State.WAITING||thread.getState()==Thread.State.TIMED_WAITING)
                for(StackTraceElement frame:thread.getStackTrace())
                    if("awaitBackgroundChange".equals(frame.getMethodName()))return;
            Thread.sleep(5);
        }
        fail("等待线程没有进入后台条件等待: "+thread.getState());
    }

    /** 挂起的用户补充是否已经被主循环取走（按产品代码同一个监视器读） */
    private static boolean supplementsDrained(Rig r) {
        synchronized (r.loop.session.pendingSupplements) { return r.loop.session.pendingSupplements.isEmpty(); }
    }

    private static java.util.concurrent.FutureTask<Void> backgroundWaiter(Rig r) throws Exception {
        java.util.concurrent.FutureTask<Void> waiting=new java.util.concurrent.FutureTask<>(()->{
            r.loop.childOrchestrationFacade.awaitBackgroundChange(20000);return null;
        });
        Thread thread=new Thread(waiting,"background-wait-event");
        thread.start();
        awaitingBackgroundChange(thread);
        return waiting;
    }

    /** 后台子 agent 真正执行：子 agent 发出模型请求、结果注入主对话、复核后回合正常完成 */
    @Test public void runInBackgroundActuallyExecutesAndInjectsResult() throws Exception {
        Rig r = newRig();
        r.childReplies((id, script) -> script.addTurn("子任务结论：共 3 个要点。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch("调研文档结构", ",\"mode\":\"explore\"");
        r.main.text("已派发，等待结果");
        r.reviewAllPending();
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("调研");

        assertEquals("后台子 agent 应真正执行（发出 1 次模型请求）" + r.diagnose(), 1, r.child.requests.get());
        TaskState.Child child = r.children().get(0);
        assertEquals("explore", child.mode);
        String launch = r.firstToolResultContaining("childId=");
        assertNotNull(launch);
        assertTrue("登记回执要给出跟踪方式", launch.contains("child_status") && launch.contains("child_wait"));
        assertTrue("返回结果应注入主对话", r.hasNotice("子任务结论：共 3 个要点"));
        assertEquals("主 agent 复核后子任务应记为 reviewed", "reviewed", child.status);
        assertTrue("复核后回合应正常完成", r.loop.lastTurnSucceeded());
    }

    @Test public void backgroundWaitWakesDirectlyWhenTheChildReturns() throws Exception {
        Rig r=newRig();
        CountDownLatch release=new CountDownLatch(1);
        r.child.blockUntil=release;
        r.childReplies((id,script)->script.addTurn("已返回。"+AgentLoop.TASK_COMPLETE_MARKER));
        try{
            r.loop.session().taskState.begin("等待事件",true);
            String launched=r.loop.runSubAgent(JsonParser.parseString("{\"description\":\"等待事件\",\"mode\":\"explore\",\"run_in_background\":true}").getAsJsonObject());
            assertTrue(launched,launched.contains("childId="));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(r.child.requests.get()==0&&System.nanoTime()<deadline)Thread.sleep(10);
            assertEquals(1,r.child.requests.get());
            java.util.concurrent.FutureTask<Void> waiting=backgroundWaiter(r);
            release.countDown();
            waiting.get(10,TimeUnit.SECONDS);
            r.awaitChildrenSettled(5000);
            assertEquals("returned_needs_review",r.children().get(0).status);
        }finally{release.countDown();}
    }

    @Test public void userGuidanceWakesTheBackgroundWaitWithoutCancellingTheChild() throws Exception {
        Rig r=newRig();
        CountDownLatch release=new CountDownLatch(1);
        r.child.blockUntil=release;
        r.childReplies((id,script)->script.addTurn("已返回。"+AgentLoop.TASK_COMPLETE_MARKER));
        try{
            r.loop.session().taskState.begin("等待引导",true);
            r.loop.runSubAgent(JsonParser.parseString("{\"description\":\"等待引导\",\"mode\":\"explore\",\"run_in_background\":true}").getAsJsonObject());
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(r.child.requests.get()==0&&System.nanoTime()<deadline)Thread.sleep(10);
            assertEquals(1,r.child.requests.get());
            java.util.concurrent.FutureTask<Void> waiting=backgroundWaiter(r);
            r.loop.offerSupplement("补充范围说明");
            waiting.get(10,TimeUnit.SECONDS);
            assertEquals("running",r.children().get(0).status);
            assertFalse("引导不应取消子任务",r.child.aborted);
        }finally{release.countDown();}
    }

    /** 两个后台子 Agent 同时在跑：一个返回就立即醒，不等另一个（开发说明 §6.6 的门禁场景「一个完成立即继续」），剩下的预算留给调用方 */
    @Test public void theBackgroundWaitReturnsAsSoonAsOneOfTwoChildrenReturns() throws Exception {
        Rig r=newRig();
        CountDownLatch first=new CountDownLatch(1), second=new CountDownLatch(1);
        r.childBlocksInDispatchOrder(first, second);
        r.childReplies((id, script)->script.addTurn("已返回。"+AgentLoop.TASK_COMPLETE_MARKER));
        try {
            r.loop.session().taskState.begin("等第一个返回", true);
            for (String description : new String[]{"先返回的子任务", "还在跑的子任务"})
                assertTrue(r.loop.runSubAgent(JsonParser.parseString("{\"description\":\"" + description
                        + "\",\"mode\":\"explore\",\"run_in_background\":true}").getAsJsonObject()).contains("childId="));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(r.child.requests.get()<2&&System.nanoTime()<deadline)Thread.sleep(10);
            assertEquals("两个子 Agent 都已经开始执行", 2, r.child.requests.get());

            java.util.concurrent.FutureTask<Void> waiting=new java.util.concurrent.FutureTask<>(()->{
                r.loop.childOrchestrationFacade.waitBackgroundChildren(20000);return null;
            });
            Thread thread=new Thread(waiting,"background-wait-first-of-two");
            thread.start();
            awaitingBackgroundChange(thread);
            first.countDown();
            waiting.get(5,TimeUnit.SECONDS);                      // 第二个还堵着：要等它的话这里会超时
            assertEquals("另一个还在跑，这次返回没有取消它", 1, r.loop.runningBackgroundChildren());
            second.countDown();
            r.awaitChildrenSettled(5000);
            r.awaitBackgroundJobsDrained(5000);
        } finally { first.countDown(); second.countDown(); }
    }

    /** 等待期间用户补充了要求：等待立即返回，剩下的交给主循环在安全点处理——不在剩余预算里干等到超时，也不取消子 Agent */
    @Test public void aUserSupplementEndsTheBackgroundWaitWithoutWaitingOutTheBudget() throws Exception {
        Rig r=newRig();
        CountDownLatch release=new CountDownLatch(1);
        r.child.blockUntil=release;
        r.childReplies((id, script)->script.addTurn("已返回。"+AgentLoop.TASK_COMPLETE_MARKER));
        try {
            r.loop.session().taskState.begin("等待时来了补充", true);
            r.loop.runSubAgent(JsonParser.parseString("{\"description\":\"等待时来了补充\",\"mode\":\"explore\",\"run_in_background\":true}").getAsJsonObject());
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(r.child.requests.get()==0&&System.nanoTime()<deadline)Thread.sleep(10);
            java.util.concurrent.FutureTask<Void> waiting=new java.util.concurrent.FutureTask<>(()->{
                r.loop.childOrchestrationFacade.waitBackgroundChildren(20000);return null;
            });
            Thread thread=new Thread(waiting,"background-wait-supplement");
            thread.start();
            awaitingBackgroundChange(thread);

            r.loop.offerSupplement("补充：范围再扩大一点");
            waiting.get(5,TimeUnit.SECONDS);                      // 预算是 20 秒：等满预算才是这里超时
            assertEquals("子 Agent 没有被取消，照常在跑", 1, r.loop.runningBackgroundChildren());
            assertEquals("running", r.children().get(0).status);
            assertFalse(r.child.aborted);
        } finally { release.countDown(); }
    }

    @Test public void childCannotReenterWhileItsPreviousBackgroundRunIsStillFinalizing() throws Exception {
        Rig r=newRig();
        CountDownLatch childRelease=new CountDownLatch(1),persistEntered=new CountDownLatch(1),persistRelease=new CountDownLatch(1);
        r.child.blockUntil=childRelease;
        r.childReplies((id,script)->script.addTurn("已返回。"+AgentLoop.TASK_COMPLETE_MARKER));
        try{
            r.loop.session().taskState.begin("重入保护",true);
            String launched=r.loop.runSubAgent(JsonParser.parseString("{\"description\":\"收尾竞态\",\"mode\":\"explore\",\"run_in_background\":true}").getAsJsonObject());
            String childId=r.children().get(0).id;
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(r.child.requests.get()==0&&System.nanoTime()<deadline)Thread.sleep(10);
            assertEquals(1,r.child.requests.get());
            r.loop.setSessionStore(new com.minion.core.storage.SessionStore(tmp.getRoot().toPath().resolve("store")){
                @Override public java.nio.file.Path saveState(Session session)throws java.io.IOException{
                    persistEntered.countDown();
                    try{persistRelease.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                    return tmp.getRoot().toPath().resolve("store").resolve(session.id+".json");
                }
            });
            childRelease.countDown();
            assertTrue("执行已进入最终落盘",persistEntered.await(5,TimeUnit.SECONDS));
            assertTrue(r.loop.resumeSubAgent(childId,true),r.loop.resumeSubAgent(childId,true).contains("尚未完全退出"));
            ToolResult continued=r.loop.childOrchestrationFacade.continueChild(JsonParser.parseString(
                    "{\"action\":\"child_continue\",\"childId\":\""+childId+"\",\"note\":\"新续跑\"}").getAsJsonObject());
            assertFalse(continued.ok);assertTrue(continued.output,continued.output.contains("尚未完全退出"));
            assertEquals("旧收尾未退出时不能发起新执行",1,r.child.requests.get());
        }finally{childRelease.countDown();persistRelease.countDown();}
    }

    /** 并行：两个只读后台子 agent 同时在跑（在途并发峰值 =2），都返回并注入主对话 */
    @Test public void twoBackgroundExploreChildrenRunConcurrently() throws Exception {
        Rig r = newRig();
        r.child.rendezvous = new CyclicBarrier(2);   // 两个子 agent 必须同时在途才能会合
        r.childReplies((id, script) -> script.addTurn("子任务完成。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch("调研模块 A", ",\"mode\":\"explore\"");
        r.dispatch("调研模块 B", ",\"mode\":\"explore\"");
        r.main.text("等待两个子任务");
        r.reviewAllPending();
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("并行调研");

        assertEquals("两个子 agent 各应只发 1 次模型请求" + r.diagnose(), 2, r.child.requests.get());
        assertEquals("两个只读子 agent 应同时在跑，实际并发峰值 " + r.child.maxActive.get(),
                2, r.child.maxActive.get());
        List<TaskState.Child> children = r.children();
        assertEquals(2, children.size());
        for (TaskState.Child c : children) {
            assertEquals("explore", c.mode);
            assertTrue("子任务 " + c.id + " 的结果应注入主对话", r.hasNotice(c));
            assertEquals("复核后应记为 reviewed", "reviewed", c.status);
        }
        assertTrue("复核后回合应正常完成", r.loop.lastTurnSucceeded());
    }

    /** 并行度与协调队列共用配置（agent.childConcurrency 默认 4）：四个只读后台子 agent 默认就能同时在跑；
     *  等待它们返回期间内核发出 children 相位，等待结束即复位 */
    @Test public void backgroundPoolFollowsTheConfiguredConcurrency() throws Exception {
        Rig r = newRig();
        r.child.rendezvous = new CyclicBarrier(4);   // 四个子 agent 必须同时在途才能会合
        r.childReplies((id, script) -> script.addTurn("子任务完成。" + AgentLoop.TASK_COMPLETE_MARKER));
        for (String name : new String[]{"A", "B", "C", "D"}) r.dispatch("调研模块 " + name, ",\"mode\":\"explore\"");
        r.main.text("等待四个子任务");
        r.reviewAllPending();
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("并行调研");

        assertEquals("默认并行度下四个只读子 agent 应同时在跑，实际并发峰值 " + r.child.maxActive.get() + r.diagnose(),
                4, r.child.maxActive.get());
        assertEquals("四个子 agent 各应只发 1 次模型请求" + r.diagnose(), 4, r.child.requests.get());
        assertEquals(4, r.children().size());
        int waiting = r.phases.indexOf("children");
        assertTrue("等待后台子Agent期间应发出相位提示: " + r.phases, waiting >= 0);
        assertEquals("等待结束后相位应复位: " + r.phases, "null", r.phases.get(waiting + 1));
    }

    @Test public void runningChildIsNotCancelledByAUserSupplement() throws Exception {
        Rig r = newRig();
        CountDownLatch release = new CountDownLatch(1);
        r.child.blockUntil = release;
        r.childReplies((id, script) -> script.addTurn("子任务已完成。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch("调研模块", ",\"mode\":\"explore\"");
        r.main.text("已派发，等待子任务返回");
        r.reviewAllPending();
        r.main.text("已结合补充完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        Thread worker = new Thread(() -> r.loop.runUserTurn("调研"), "supplement-child-wait");
        worker.setDaemon(true);
        worker.start();
        try {
            long deadline = System.currentTimeMillis() + 5000;
            while (r.child.requests.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertEquals("子任务应已进入模型调用", 1, r.child.requests.get());
            r.loop.offerSupplement("补充：完成后同时给出风险提示");
            // 2026-12-13（WP13 收尾）：这里原来是 Thread.sleep(300) 再断言线程还活着——靠墙钟，机器慢的时候白等、
            // 快的时候测不到。改成等事件：补充被主循环取走之后，它应当回到「等后台子 Agent」的条件等待上，子任务照常在跑
            long drainedBy = System.currentTimeMillis() + 5000;
            while (!supplementsDrained(r) && System.currentTimeMillis() < drainedBy) Thread.sleep(10);
            assertTrue("补充应被当前回合取走" + r.diagnose(), supplementsDrained(r));
            awaitingBackgroundChange(worker);
            assertTrue("主循环应继续等待正在运行的子任务"+r.diagnose()
                    +" 状态="+r.loop.session.taskState.status+" 暂停="+r.loop.session.taskState.pauseCode
                    +" 相位="+r.phases, worker.isAlive());
            assertEquals("补充输入不得取消在途子任务", "running", r.children().get(0).status);
            assertFalse("子任务线程没有被打断", r.child.aborted);
            release.countDown();
            worker.join(10000);
            assertFalse("等待子任务返回后应继续当前回合", worker.isAlive());
            assertTrue("子任务结果应正常注入并被复核" + r.diagnose(),
                    r.hasNotice("子任务已完成") && "reviewed".equals(r.children().get(0).status));
            assertTrue("补充后的当前目标应正常收口", r.loop.lastTurnSucceeded());
        } finally {
            release.countDown();
            r.loop.interrupt();
            worker.join(5000);
        }
    }

    @Test public void oldRevisionExploreIsSoftRetiredInsteadOfInterrupted() throws Exception {
        Rig r = newRig();
        CountDownLatch release = new CountDownLatch(1);
        r.child.blockUntil = release;
        r.childReplies((id, script) -> script.addTurn("旧修订只读结果。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.loop.session().taskState.begin("调研", false);
        try {
            String launched = r.loop.runSubAgent(JsonParser.parseString(
                    "{\"description\":\"旧修订只读调查\",\"mode\":\"explore\",\"run_in_background\":true}").getAsJsonObject());
            assertTrue(launched, launched.contains("childId="));
            long deadline = System.currentTimeMillis() + 5000;
            while (r.child.requests.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertEquals(1, r.child.requests.get());
            r.loop.session().taskState.addGuidance("用户修订：只读旧调查可以返回，但不自动重派");
            java.lang.reflect.Method retire = AgentLoop.class.getDeclaredMethod("retireOutdatedCoordination");
            retire.setAccessible(true);
            retire.invoke(r.loop);
            assertEquals("running", r.children().get(0).status);
            release.countDown();
            r.awaitChildrenSettled(5000);
            // 2026-12-13（WP13 收尾）：这里原来是「等 300 毫秒再看有没有被中断」。子 Agent 整段时间都卡在闸上，
            // 期间只要收到中断就会以出错结束、结论到不了「已返回待复核」——放行之后看最终状态，比墙钟更严
            assertFalse("旧修订explore不应被中断", r.child.aborted);
            assertEquals("只读旧结果必须保留待复核", "returned_needs_review", r.children().get(0).status);
        } finally {
            release.countDown();
        }
    }

    @Test public void backgroundConcurrencyIsClampedToTheSameRangeAsTheCoordinationQueue() {
        assertEquals(1, AgentLoop.backgroundConcurrency(0));
        assertEquals(1, AgentLoop.backgroundConcurrency(-3));
        assertEquals(4, AgentLoop.backgroundConcurrency(4));
        assertEquals(16, AgentLoop.backgroundConcurrency(99));
    }

    /** 写入型后台子 agent 没有写范围隔离：彼此串行，执行期间主任务不得写入，返回后恢复 */
    @Test public void backgroundWorkersAreSerializedAndBlockMainWrites() throws Exception {
        Rig r = newRig();
        r.child.holdMillis = 600;
        r.childReplies((id, script) -> {
            ToolCall write = new ToolCall();     // 写入型子 agent 必须有真实操作，只回文字不算交付
            write.id = "child-write";            // 各写各的文件：子 agent 改已有文件必须先 Read
            write.name = "Write";
            write.arguments = "{\"path\":\"child-" + id + ".txt\",\"content\":\"子任务写入\"}";
            script.addTurnWithTools(Collections.singletonList(write), null);
            script.addTurn("写入完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        });
        r.dispatch("整理目录 A", "");     // 省略 mode = worker（可写）
        r.dispatch("整理目录 B", "");
        r.main.fixed(Collections.singletonList(r.write("during.txt")));   // 子任务执行期间
        r.main.fixed(Collections.singletonList(r.call("AgentControl", "{\"action\":\"child_status\"}")));
        r.main.text("等待");
        r.reviewAllPending();
        r.main.fixed(Collections.singletonList(r.write("after.txt")));    // 子任务返回之后
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("整理");

        assertEquals("每个子 agent 应发 2 次模型请求（写入 + 交付）" + r.diagnose(), 4, r.child.requests.get());
        assertEquals("写入型子 agent 同时只能跑 1 个", 1, r.child.maxActive.get());
        // child_status 的结果保持合法 JSON，并如实列出后台子任务（一个在跑、一个排队）
        JsonObject listed = null;
        for (Message m : r.toolResults("AgentControl"))
            if (m.content.contains("backgroundChildren")) listed = JsonParser.parseString(m.content).getAsJsonObject();
        assertNotNull("child_status 应返回后台子任务情况" + r.diagnose(), listed);
        java.util.Set<String> states = new java.util.HashSet<String>();
        for (com.google.gson.JsonElement row : listed.getAsJsonArray("backgroundChildren"))
            states.add(row.getAsJsonObject().get("state").getAsString());
        assertEquals(new java.util.HashSet<String>(java.util.Arrays.asList("running", "queued")), states);
        List<TaskState.Child> children = r.children();
        assertEquals(2, children.size());
        for (TaskState.Child c : children) {
            assertEquals("worker", c.mode);
            assertTrue("子任务 " + c.id + " 自己的写入应落盘",
                    new File(tmp.getRoot(), "child-" + c.id + ".txt").exists());
            assertTrue("子任务 " + c.id + " 的结果应注入主对话", r.hasNotice(c));
            assertEquals("复核后应记为 reviewed", "reviewed", c.status);
        }
        List<Message> writes = r.toolResults("Write");
        assertEquals("主任务的两次 Write 都应有工具结果", 2, writes.size());
        assertTrue("子任务执行期间主任务写入应被拦下: " + writes.get(0).content,
                writes.get(0).content.contains("后台写入型子任务"));
        assertFalse("执行期间不得落盘", new File(tmp.getRoot(), "during.txt").exists());
        assertTrue("子任务返回后主任务写入应恢复: " + writes.get(1).content,
                new File(tmp.getRoot(), "after.txt").exists());
        assertTrue("复核后回合应正常完成", r.loop.lastTurnSucceeded());
    }

    /** 用户停止：后台子 agent 被中断并落账，不留永远 running 的僵尸记录 */
    @Test public void interruptStopsBackgroundChildrenWithoutZombie() throws Exception {
        Rig r = newRig();
        r.child.blockUntil = new CountDownLatch(1);
        r.childReplies((id, script) -> script.addTurn("不会被用到"));
        r.dispatch("长时间调研", ",\"mode\":\"explore\"");
        r.main.text("等待");
        final Throwable[] failure = new Throwable[1];
        Thread turn = new Thread(() -> {
            try { r.loop.runUserTurn("开始"); } catch (Throwable t) { failure[0] = t; }
        }, "test-main-turn");
        turn.start();
        long deadline = System.currentTimeMillis() + 10000;
        while (r.child.active.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertEquals("子 agent 应已在执行", 1, r.child.active.get());

        r.loop.interrupt();
        turn.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse("中断后主回合应结束", turn.isAlive());
        if (failure[0] != null) throw new AssertionError(failure[0]);
        r.awaitChildrenSettled(10000);

        TaskState.Child child = r.children().get(0);
        assertNotEquals("中断后不能留下 running 的僵尸记录", "running", child.status);
        assertFalse("被取消的子任务不应作为“已返回”注入对话", r.hasNotice("不会被用到"));
        assertTrue(r.loop.wasInterrupted());
    }

    /** 会话关闭：后台池停止，子任务不再占用线程 */
    @Test public void shutdownStopsBackgroundChildren() throws Exception {
        Rig r = newRig();
        r.child.blockUntil = new CountDownLatch(1);
        r.childReplies((id, script) -> script.addTurn("不会被用到"));
        r.dispatch("长时间调研", ",\"mode\":\"explore\"");
        r.main.text("等待");
        Thread turn = new Thread(() -> { try { r.loop.runUserTurn("开始"); } catch (Throwable ignored) { } },
                "test-main-turn-shutdown");
        turn.start();
        long deadline = System.currentTimeMillis() + 10000;
        while (r.child.active.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertEquals(1, r.child.active.get());

        r.loop.shutdown();
        turn.join(TimeUnit.SECONDS.toMillis(10));
        r.loop.awaitToolsTerminated(5000);
        r.awaitChildrenSettled(10000);
        assertNotEquals("running", r.children().get(0).status);
        rig = null;   // 已关闭，cleanup 不再重复 shutdown
    }

    /** 结构化入口自愈：只给 description/prompt/mode/scope，缺的 stepId/dependsOn/acceptance/revision 自动补齐 */
    @Test public void structuredEntrySelfHealsMissingKeys() throws Exception {
        Rig r = newRig();
        r.loop.roundLimit = 6;
        r.childReplies((id, script) -> script.addTurn("结构化子任务完成。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.main.fixed(Collections.singletonList(r.call("task",
                "{\"description\":\"调研模块 A\",\"prompt\":\"返回要点\",\"mode\":\"explore\",\"scope\":[\".\"]}")));
        for (int i = 0; i < 6; i++) r.main.text("等待");
        r.loop.runUserTurn("结构化调研");

        String result = r.firstToolResultContaining("已登记排队");
        assertNotNull("缺省的可选键应自动补齐而不是拒绝；首个工具结果: "
                + r.firstToolResultContaining("子Agent"), result);
        TaskState.Child child = null;
        for (TaskState.Child c : r.children()) if (c.coordinatedStep != null) child = c;
        assertNotNull("应进入协调队列", child);
        assertEquals("explore", child.mode);
    }

    /** 弱模型常见写法：任务说明写在 prompt、mode 用同义词 read——照常派发为只读子 agent */
    @Test public void promptOnlyCallWithModeSynonymIsAccepted() throws Exception {
        Rig r = newRig();
        r.childReplies((id, script) -> script.addTurn("要点已完成并核对。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.main.fixed(Collections.singletonList(r.call("task",
                "{\"prompt\":\"调研并返回要点\",\"mode\":\"read\"}")));
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("调研");

        assertTrue("同步子 agent 应已执行，实际请求 " + r.child.requests.get(), r.child.requests.get() >= 1);
        TaskState.Child child = r.children().get(0);
        assertEquals("read 应归一为 explore", "explore", child.mode);
        assertTrue(child.assignment.contains("调研并返回要点"));
        assertNotNull(r.firstToolResultContaining("子Agent ID:"));
    }

    /** 实时可视性：后台子任务派发即推送 START（且不与 SubAgentLoop 重复），过程与 DONE 完整送达 AgentUi */
    @Test public void backgroundChildEmitsLiveUiEventsWithoutDuplicateStart() throws Exception {
        Rig r = newRig();
        r.childReplies((id, script) -> script.addTurn("实时提取完毕：23条命中。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch("提取第1块分类结果", ",\"mode\":\"explore\"");
        r.main.text("等待子任务完成");
        r.reviewAllPending();
        r.main.text("全部交付完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("提取全表");

        TaskState.Child child = r.children().get(0);
        int startCount = 0, contentCount = 0, doneCount = 0;
        synchronized (r.childUiEvents) {
            for (String ev : r.childUiEvents) {
                if (ev.startsWith(child.id + ":START:")) startCount++;
                if (ev.startsWith(child.id + ":CONTENT:")) contentCount++;
                if (ev.startsWith(child.id + ":DONE:")) doneCount++;
            }
        }
        assertEquals("每个后台子Agent应恰好发出 1 次 START 事件: " + r.childUiEvents, 1, startCount);
        assertTrue("后台子Agent流式输出应实时送达 CONTENT 事件: " + r.childUiEvents, contentCount >= 1);
        assertEquals("后台子Agent结束应发出 1 次 DONE 事件: " + r.childUiEvents, 1, doneCount);
        assertTrue(r.loop.lastTurnSucceeded());
    }

    /** 只读子Agent分工文案包含“生成/写入/整理结果”等字样时，不得被完成合同误判为必须写文件而卡死失败 */
    @Test public void exploreChildWithDeliverableWordingCompletesWithoutFileMutation() throws Exception {
        Rig r = newRig();
        java.nio.file.Files.write(tmp.getRoot().toPath().resolve("chunk_0.json"),
                "[{\"id\":0,\"name\":\"货物A\"}]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        r.childReplies((id, script) -> {
            script.stopKind = "task";
            script.stopStatuses.add("completed");
            ToolCall read = new ToolCall();
            read.id = "read-1";
            read.name = "Read";
            read.arguments = "{\"path\":\"chunk_0.json\"}";
            script.addTurnWithTools(Collections.singletonList(read), null);
            // 故意不带 [[MINION_TASK_COMPLETE]]，验证 StopGate 核验只读子Agent不会因“生成结果文件”字样强求写入收据
            script.addTurn("已提取23条分类JSON数据，供主Agent合并生成结果文件。");
        });
        r.dispatch("读取 chunk_0.json 并生成 23 条分类结果用于写入最终汇总表", ",\"mode\":\"explore\"");
        r.main.text("等待子任务");
        r.reviewAllPending();
        r.main.fixed(Collections.singletonList(r.write("summary.json")));
        r.main.text("汇总核验完成。");
        r.loop.runUserTurn("分类汇总生成结果文件");

        TaskState.Child child = r.children().get(0);
        assertEquals("只读子任务不应因分工含‘生成/写入’而被门禁打回重跑: " + r.diagnose(), 2, r.child.requests.get());
        assertEquals("reviewed", child.status);
        assertTrue("主任务无需特殊完成暗号也应正常交付" + r.diagnose(), r.loop.lastTurnSucceeded());
    }

    /** 实机截图回归：后台子Agent停滞时，主Agent调用 child_cancel 放弃并自行产出结果后，不再死锁或误停 */
    @Test public void stalledBackgroundChildCanBeCancelledAndTakenOverByMainAgent() throws Exception {
        Rig r = newRig();
        r.child.blockUntil = new CountDownLatch(1);
        r.childReplies((id, script) -> script.addTurn("停滞不返回"));
        r.dispatch("提取分块数据", ",\"mode\":\"explore\"");
        r.main.dynamic(l -> {
            TaskState.Child stalled = l.session().taskState.children.get(0);
            List<ToolCall> calls = new ArrayList<ToolCall>();
            calls.add(r.call("AgentControl",
                    "{\"action\":\"child_cancel\",\"childId\":\"" + stalled.id
                            + "\",\"note\":\"子agent停滞，放弃子任务改由主Agent直接逐票提取\"}"));
            calls.add(r.write("result_sheet1.json"));
            return calls;
        });
        r.main.text("子agent停滞已解决：改由主Agent直接逐票提取，result_sheet1.json 已全部产出并核验完成。");
        r.loop.runUserTurn("生成分类结果文件");

        r.awaitChildrenSettled(5000);
        TaskState.Child child = r.children().get(0);
        assertEquals("被取消的子任务状态应记为 cancelled" + r.diagnose(), "cancelled", child.status);
        assertTrue("主Agent自行写入的结果文件应存在", new File(tmp.getRoot(), "result_sheet1.json").exists());
        assertTrue("取消停滞子Agent并由主Agent完成交付后，本轮应直接通过完成门禁" + r.diagnose(),
                r.loop.lastTurnSucceeded());
    }

    /** G2：后台子 agent 高危确认自动拒绝（不弹卡、不持锁等待），拿到可操作文案后改新文件交付照常完成 */
    @Test public void backgroundChildHighRiskConfirmAutoRejectedWithActionableMessage() throws Exception {
        Rig r = newRig();
        java.nio.file.Files.write(tmp.getRoot().toPath().resolve("existing.txt"),
                "原始内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        r.childReplies((id, script) -> {
            ToolCall overwrite = new ToolCall();
            overwrite.id = "child-overwrite";
            overwrite.name = "Write";
            overwrite.arguments = "{\"path\":\"existing.txt\",\"content\":\"覆盖\"}";
            script.addTurnWithTools(Collections.singletonList(overwrite), null);
            ToolCall fresh = new ToolCall();
            fresh.id = "child-fresh";
            fresh.name = "Write";
            fresh.arguments = "{\"path\":\"fallback-" + id + ".txt\",\"content\":\"替代交付\"}";
            script.addTurnWithTools(Collections.singletonList(fresh), null);
            script.addTurn("高危覆盖被自动拒绝，已改为新文件交付。" + AgentLoop.TASK_COMPLETE_MARKER);
        });
        r.dispatch("整理已有文件", "");     // worker（可写）
        r.main.text("等待子任务");
        r.reviewAllPending();
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("整理");

        r.awaitChildrenSettled(10000);
        TaskState.Child child = r.children().get(0);
        assertEquals("worker", child.mode);
        assertEquals("高危覆盖不得落盘", "原始内容",
                new String(java.nio.file.Files.readAllBytes(tmp.getRoot().toPath().resolve("existing.txt")),
                        java.nio.charset.StandardCharsets.UTF_8));
        assertTrue("子agent应改用新文件完成交付", new File(tmp.getRoot(), "fallback-" + child.id + ".txt").exists());
        String transcript = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(child.transcript)),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("子agent应收到可操作的自动拒绝文案: " + r.diagnose(),
                transcript.contains("后台子Agent无法交互确认") && transcript.contains("交主Agent前台执行"));
        assertEquals("reviewed", child.status);
        assertTrue("复核后回合应正常完成", r.loop.lastTurnSucceeded());
    }

    /** 只读探索模式白名单：允许 StructuredOutput 与只读 Files，严禁可写 Files 与 Bash */
    @Test public void explorePolicyAllowsStructuredOutputAndReadOnlyFilesOnly() {
        AgentToolPolicy policy = new AgentToolPolicy(true, "");
        JsonObject structuredArgs = JsonParser.parseString("{\"data\":{\"rows\":23}}").getAsJsonObject();
        assertTrue(policy.permits("StructuredOutput", structuredArgs));
        assertTrue(policy.permits("Files", JsonParser.parseString("{\"action\":\"read\",\"path\":\"a.txt\"}").getAsJsonObject()));
        assertTrue(policy.permits("Files", JsonParser.parseString("{\"action\":\"read_chunk\",\"path\":\"a.txt\"}").getAsJsonObject()));
        assertFalse(policy.permits("Files", JsonParser.parseString("{\"action\":\"write\",\"path\":\"a.txt\"}").getAsJsonObject()));
        assertFalse(policy.permits("Bash", JsonParser.parseString("{\"command\":\"echo hi\"}").getAsJsonObject()));
    }

    // ==================== W13：后台子任务登记进运行任务账本（统一查看、一键停止） ====================

    /** 账本里某个子 Agent 的那条记录 */
    private static RuntimeJobRegistry.JobRecord ledgerChild(AgentLoop loop, String childId) {
        RuntimeJobRegistry jobs = loop.peekRuntimeJobs();
        if (jobs == null) return null;
        for (RuntimeJobRegistry.JobRecord job : jobs.list())
            if (AgentLoop.CHILD_JOB_KIND.equals(job.kind) && childId.equals(job.externalInstanceId)) return job;
        return null;
    }

    /** 后台子任务接手执行时登记进账本，返回后记“完成”——完成只表示子 Agent 返回了，不代表复核通过 */
    @Test public void backgroundChildIsRegisteredInTheRuntimeLedger() throws Exception {
        Rig r = newRig();
        r.childReplies((id, script) -> script.addTurn("子任务结论：共 3 个要点。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch("调研文档结构", ",\"mode\":\"explore\"");
        r.main.text("已派发，等待结果");
        r.reviewAllPending();
        r.main.text("全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("调研");
        r.awaitChildrenSettled(10000);

        TaskState.Child child = r.children().get(0);
        RuntimeJobRegistry.JobRecord job = ledgerChild(r.loop, child.id);
        assertNotNull("后台子任务应登记进运行任务账本", job);
        assertEquals(AgentLoop.CHILD_JOB_KIND, job.kind);
        assertEquals("后台子任务（explore）：调研文档结构", job.description);
        assertEquals(RuntimeJobRegistry.Status.COMPLETED, job.status);
        assertEquals(child.transcript, job.resultPath);
        assertEquals("登记的是子任务实际所在的那个任务", child.taskId, job.taskId);
        assertFalse("后台工作不等结果：不占前台等待", job.waitForCompletion);
        assertTrue(job.detail, job.detail.contains("尚需主 Agent"));
    }

    /** 从账本那一行停后台子任务：子 Agent 被停，账本记“已取消”，收尾后也不被改写成失败 */
    @Test public void stoppingABackgroundChildFromItsLedgerRowCancelsIt() throws Exception {
        Rig r = newRig();
        r.child.blockUntil = new CountDownLatch(1);
        r.childReplies((id, script) -> script.addTurn("不会被用到"));
        r.dispatch("长时间调研", ",\"mode\":\"explore\"");
        r.main.text("等待");
        Thread turn = new Thread(() -> { try { r.loop.runUserTurn("开始"); } catch (Throwable ignored) { } }, "test-main-turn");
        turn.start();
        long deadline = System.currentTimeMillis() + 10000;
        while (r.child.active.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertEquals("子 agent 应已在执行", 1, r.child.active.get());
        RuntimeJobRegistry.JobRecord running = null;
        while (running == null && System.currentTimeMillis() < deadline) {
            running = ledgerChild(r.loop, r.children().get(0).id); Thread.sleep(20);
        }
        assertNotNull("运行中的后台子任务应在账本里", running);
        assertEquals(RuntimeJobRegistry.Status.RUNNING, running.status);

        String reply = r.loop.stopRuntimeJob(running.jobId);
        assertTrue(reply, reply.contains("已请求停止子任务") && reply.contains("长时间调研"));
        RuntimeJobRegistry.JobRecord after = r.loop.peekRuntimeJobs().get(running.jobId);
        assertEquals(RuntimeJobRegistry.Status.CANCELLED, after.status);
        assertTrue(after.cancelRequested);

        r.child.blockUntil.countDown();
        turn.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse("主回合应结束", turn.isAlive());
        r.awaitChildrenSettled(10000);
        assertEquals("收尾后仍是“已取消”", RuntimeJobRegistry.Status.CANCELLED,
                r.loop.peekRuntimeJobs().get(running.jobId).status);
        assertEquals("只登记了一次", 1, countKind(r.loop, AgentLoop.CHILD_JOB_KIND));
    }

    private static int countKind(AgentLoop loop, String kind) {
        int n = 0;
        for (RuntimeJobRegistry.JobRecord job : loop.peekRuntimeJobs().list()) if (kind.equals(job.kind)) n++;
        return n;
    }

    /** 主任务被停：还在跑的后台子任务在账本里记“已取消”（不是失败），子 Agent 线程带着中断标志收尾也不影响记账 */
    @Test public void interruptingTheMainTaskRecordsRunningBackgroundChildrenAsCancelled() throws Exception {
        Rig r = newRig();
        r.child.blockUntil = new CountDownLatch(1);
        r.childReplies((id, script) -> script.addTurn("不会被用到"));
        r.dispatch("长时间调研", ",\"mode\":\"explore\"");
        r.main.text("等待");
        Thread turn = new Thread(() -> { try { r.loop.runUserTurn("开始"); } catch (Throwable ignored) { } }, "test-main-turn");
        turn.start();
        long deadline = System.currentTimeMillis() + 10000;
        while (r.child.active.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertEquals("子 agent 应已在执行", 1, r.child.active.get());
        RuntimeJobRegistry.JobRecord running = null;
        while (running == null && System.currentTimeMillis() < deadline) {
            running = ledgerChild(r.loop, r.children().get(0).id); Thread.sleep(20);
        }
        assertNotNull(running);

        r.loop.interrupt();
        r.child.blockUntil.countDown();
        turn.join(TimeUnit.SECONDS.toMillis(10));
        r.awaitChildrenSettled(10000);
        RuntimeJobRegistry.JobRecord after = null;
        deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline) { after = r.loop.peekRuntimeJobs().get(running.jobId); if (after.status.settled()) break; Thread.sleep(20); }
        assertNotNull("账本记录应已收尾", after);
        assertEquals("主任务停下带走的后台子任务：记“已取消”，不当成失败", RuntimeJobRegistry.Status.CANCELLED, after.status);
        assertTrue(after.detail, after.detail.contains("停止了后台子任务"));
    }

    // ==================== WP13：子 Agent 返回后、主 Agent 空闲时的续接（agent.resumeOnChildReturn，出厂关） ====================

    /** 充当调度器的提交方：记下每次请求带的执行代际。测试随后在同一个线程上开轮（对应会话的串行队列）。
     *  一律回「接下了」（2026-12-17 审计 P1-2 之后接口要返回接没接下；不接下的情况见 aRequestTheSubmitterDoesNotTake…）。 */
    private static final class ResumeProbe implements AgentLoop.ParentResumeRequester {
        final List<Long> generations = Collections.synchronizedList(new ArrayList<Long>());
        final CountDownLatch requested = new CountDownLatch(1);
        @Override public boolean requestParentResume(String sessionId, long generation) {
            generations.add(generation);
            requested.countDown();
            return true;
        }
    }

    /** 主回合因断流停下时一共发了几个请求：派发 1 次 + 断流 4 次 */
    private static final int BROKEN_TURN_REQUESTS = 5;

    /** 派一个后台子 Agent（阻塞着不返回），主回合紧接着因响应流连着断开停在 stream_incomplete——
     *  既有口径里子 Agent 唯一会留下来继续跑的异常停点（其余异常结束由 settleChildrenAfterFailedTurn 把子 Agent 一并取消）：
     *  主 Agent 空闲、任务没做完。 */
    private static ResumeProbe idleAfterBrokenStream(Rig r, String description) {
        r.loop.resumeOnChildReturn = true;                         // opt-in：出厂是关的
        ResumeProbe probe = new ResumeProbe();
        r.loop.setParentResumeRequester(probe);
        r.child.blockUntil = new CountDownLatch(1);
        r.childReplies((id, script) -> script.addTurn("已返回。子任务结论。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch(description, ",\"mode\":\"explore\"");
        r.breakStreamsAfterDispatch(4);                            // 派发之后连着 4 次断流 → stream_incomplete，子 Agent 不受影响
        return probe;
    }

    private static int noticeBatches(Rig r) {
        int batches = 0;
        for (Message m : r.loop.messages()) if (m.noticeIds != null && !m.noticeIds.isEmpty()) batches++;
        return batches;
    }

    /** 在任务状态里登记一个子 Agent（通知入账要带上它的状态） */
    private static void registerChild(Rig r, String childId, String status) {
        TaskState state = r.loop.session().taskState;
        TaskState.Child child = new TaskState.Child();
        child.id = childId; child.taskId = state.id; child.revision = state.revision(); child.status = status; child.mode = "explore";
        List<TaskState.Child> next = new ArrayList<TaskState.Child>(state.children);
        next.add(child);
        state.children = next;
    }

    /** 失败时的现场：任务状态、子任务、台账 */
    private static String resumeState(Rig r) {
        StringBuilder out = new StringBuilder("\n任务: status=" + r.loop.session().taskState.status
                + " pauseCode=" + r.loop.session().taskState.pauseCode + " revision=" + r.loop.session().taskState.revision()
                + " available=" + r.loop.notificationContinuationAvailable() + " undelivered=" + r.loop.undeliveredChildNotices()
                + " runningBackground=" + r.loop.runningBackgroundChildren() + " memoryQueue=" + r.loop.pendingControlNoticeCount()
                + " mainRequests=" + r.main.requests.get() + r.diagnose());
        for (ParentNotificationStore.Notice notice : r.loop.childNotifications.snapshot())
            out.append("\n  台账: state=").append(notice.state).append(" reason=").append(notice.reason)
                    .append(" child=").append(notice.childId).append(" revision=").append(notice.revision).append(" status=").append(notice.status);
        return out.toString();
    }

    /** §6.6-6/7：主 Agent 空闲时子 Agent 返回 → 恰好请求一次续接（重复唤醒不重复请求）；开轮后通知只进对话一次、只开一轮。 */
    @Test public void anIdleSessionIsResumedExactlyOnceWhenABackgroundChildReturns() throws Exception {
        Rig r = newRig();
        ResumeProbe probe = idleAfterBrokenStream(r, "空闲时返回");
        r.reviewAllPending();
        r.main.text("续接后已复核，全部完成。" + AgentLoop.TASK_COMPLETE_MARKER);
        try {
            r.loop.runUserTurn("调研");
            assertEquals("stream_incomplete", r.loop.session().taskState.pauseCode);
            assertEquals(BROKEN_TURN_REQUESTS, r.main.requests.get());
            assertEquals("回合在跑、通知还没入账：没有续接请求", 0, probe.generations.size());
            assertEquals("断流停下的回合不取消子 Agent", 1, r.loop.runningBackgroundChildren());

            r.child.blockUntil.countDown();                        // 子 Agent 这才返回
            assertTrue("入账后要请求续接" + resumeState(r), probe.requested.await(10, TimeUnit.SECONDS));
            r.awaitChildrenSettled(10000);
            for (int wake = 0; wake < 3; wake++) r.loop.requestParentResume();   // 重复唤醒
            assertEquals("同一执行代际只请求一次", 1, probe.generations.size());
            assertEquals(1, r.loop.undeliveredChildNotices());
            assertEquals("请求不等于开轮：还没发新的模型请求", BROKEN_TURN_REQUESTS, r.main.requests.get());

            assertTrue(r.loop.runNotificationContinuationTurn(probe.generations.get(0)));
            assertEquals("续接的一轮：复核一次 + 一次收尾", BROKEN_TURN_REQUESTS + 2, r.main.requests.get());
            assertTrue("续接的一轮正常完成", r.loop.lastTurnSucceeded());
            assertEquals("completed", r.loop.session().taskState.status);
            assertEquals(1, r.loop.session().taskState.notificationContinuations);
            assertTrue("通知进入了对话", r.hasNotice("子任务结论"));
            assertEquals("只注入一次", 1, noticeBatches(r));
            assertEquals(0, r.loop.undeliveredChildNotices());
        } finally { r.child.blockUntil.countDown(); }
    }

    /** §6.6-9：用户先动了（补充 → 执行代际变了）：旧代际的续接请求不开轮、不发模型请求；通知留给用户下一轮。 */
    @Test public void aStaleResumeRequestDoesNotStartATurnAfterTheUserActs() throws Exception {
        Rig r = newRig();
        ResumeProbe probe = idleAfterBrokenStream(r, "用户先动");
        try {
            r.loop.runUserTurn("调研");
            r.child.blockUntil.countDown();
            assertTrue(probe.requested.await(10, TimeUnit.SECONDS));
            long stale = probe.generations.get(0);
            r.loop.offerSupplement("先别处理子任务结果，先改一下范围");
            assertFalse(r.loop.runNotificationContinuationTurn(stale));
            assertEquals("旧代际的请求不发模型请求", BROKEN_TURN_REQUESTS, r.main.requests.get());
            assertEquals(1, r.loop.undeliveredChildNotices());
        } finally { r.child.blockUntil.countDown(); }
    }

    /** 同一任务里子 Agent 返回触发的续接有上限（3 次）：每次都又停在 stream_incomplete，第 4 次不再开轮；用户发来新输入才复位。 */
    @Test public void notificationContinuationsAreBoundedPerTask() throws Exception {
        Rig r = newRig();
        ResumeProbe probe = new ResumeProbe();
        r.loop.resumeOnChildReturn = true;
        r.loop.setParentResumeRequester(probe);
        r.breakEveryStream();                                       // 每个请求都断流：每个回合 4 次后停在 stream_incomplete
        r.loop.runUserTurn("一直断流");
        assertEquals("stream_incomplete", r.loop.session().taskState.pauseCode);
        assertEquals(4, r.main.requests.get());
        String task = r.loop.session().taskState.id;
        long revision = r.loop.session().taskState.revision();
        int started = 0;
        for (int attempt = 1; attempt <= 4; attempt++) {
            r.loop.childNotifications.publish(task, revision, "execution-" + attempt, "child-" + attempt,
                    "returned_needs_review", "[后台子Agent返回] childId=child-" + attempt, null, task, revision);
            r.loop.requestParentResume();
            boolean ran = r.loop.runNotificationContinuationTurn(r.loop.executionGeneration.get());
            if (ran) started++;
            assertEquals("第 " + attempt + " 次之后的续接次数", Math.min(attempt, 3), r.loop.session().taskState.notificationContinuations);
        }
        assertEquals("第 4 次不再开轮", 3, started);
        assertEquals("用户回合 4 次 + 三轮续接各 4 次", 4 * 4, r.main.requests.get());

        r.main.incompleteRequests = 0;                             // 模型恢复
        r.main.text("接着做完了。" + AgentLoop.TASK_COMPLETE_MARKER);
        r.loop.runUserTurn("继续");
        assertTrue(r.loop.lastTurnSucceeded());
        assertEquals("用户的新输入开了新的窗口", 0, r.loop.session().taskState.notificationContinuations);
    }

    /** 2026-12-17 审计 P1-2：提交方这一会儿不接（界面还在收尾、running 没放下）——核心不能把这一代记成「已请求」；
     *  提交方转空闲后的补问（retryParentResumeAfterIdle）要能再送到它。以前是先记后问：被挡回一次，这一代就再也不问了。 */
    @Test public void aRequestTheSubmitterDoesNotTakeIsAskedAgainOnceTheSubmitterIsIdle() throws Exception {
        Rig r = newRig();
        r.loop.resumeOnChildReturn = true;
        java.util.concurrent.atomic.AtomicInteger asks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean accepting = new java.util.concurrent.atomic.AtomicBoolean(false);
        r.loop.setParentResumeRequester((sessionId, generation) -> { asks.incrementAndGet(); return accepting.get(); });
        r.breakEveryStream();
        r.loop.runUserTurn("一直断流");
        String task = r.loop.session().taskState.id;
        long revision = r.loop.session().taskState.revision();
        assertEquals("回合在跑、通知还没入账：没问过提交方", 0, asks.get());
        r.loop.childNotifications.publish(task, revision, "execution-1", "child-1", "returned_needs_review",
                "[后台子Agent返回] childId=child-1", null, task, revision);

        r.loop.requestParentResume();                              // 回合 finally 里 / 后台线程：提交方不接（还在收尾）
        assertEquals("不接也要问到提交方", 1, asks.get());
        accepting.set(true);
        r.loop.retryParentResumeAfterIdle();                       // 提交方转空闲后的补问
        assertEquals("被挡回的那一次不算数：补问要再送到提交方", 2, asks.get());
        r.loop.retryParentResumeAfterIdle();                       // 接下之后同一代际不再问
        r.loop.requestParentResume();
        assertEquals(2, asks.get());
        assertEquals("通知还在，没被请求本身取走", 1, r.loop.undeliveredChildNotices());
    }

    /** §6.6-6：同一个安全点有 10 个终态——每个终态各唤醒一次，只请求一次、只开一轮续接；
     *  10 条通知合进一条控制消息，各自标 promoted。 */
    @Test public void tenReturnedChildrenProduceOneContinuationAndTenPromotedNotices() throws Exception {
        Rig r = newRig();
        ResumeProbe probe = new ResumeProbe();
        r.loop.resumeOnChildReturn = true;
        r.loop.setParentResumeRequester(probe);
        r.breakEveryStream();
        r.loop.runUserTurn("一直断流");
        assertEquals("stream_incomplete", r.loop.session().taskState.pauseCode);
        String task = r.loop.session().taskState.id;
        long revision = r.loop.session().taskState.revision();
        for (int i = 1; i <= 10; i++) {
            r.loop.childNotifications.publish(task, revision, "execution-" + i, "child-" + i, "returned_needs_review",
                    "[后台子Agent返回] childId=child-" + i + " 结论" + i, null, task, revision);
            r.loop.requestParentResume();                           // 每个终态各唤醒一次
        }
        assertEquals("同一个执行代际只请求一次续接", 1, probe.generations.size());
        assertEquals(10, r.loop.undeliveredChildNotices());
        assertEquals("请求不等于开轮：还没发新的模型请求", 4, r.main.requests.get());

        r.main.incompleteRequests = 0;                             // 模型恢复
        r.main.text("十条结果已合并核对。" + AgentLoop.TASK_COMPLETE_MARKER);
        assertTrue(r.loop.runNotificationContinuationTurn(probe.generations.get(0)));
        assertEquals("只开了一轮、只发了一次模型请求", 5, r.main.requests.get());
        assertEquals(1, r.loop.session().taskState.notificationContinuations);
        assertEquals(1, noticeBatches(r));
        Message batch = null;
        for (Message m : r.loop.messages()) if (m.noticeIds != null && !m.noticeIds.isEmpty()) batch = m;
        assertNotNull(batch);
        assertEquals("10 条通知合进同一条控制消息", 10, batch.noticeIds.size());
        for (int i = 1; i <= 10; i++) assertTrue("第 " + i + " 条进了对话", r.hasNotice("childId=child-" + i + " "));
        assertEquals(0, r.loop.undeliveredChildNotices());
        for (ParentNotificationStore.Notice notice : r.loop.childNotifications.snapshot())
            assertEquals(ParentNotificationStore.PROMOTED, notice.state);
    }

    /** §6.6-8/9/11：只有响应流中断这一种停点由子 Agent 返回续接（子 Agent 在这个停点下会继续跑）——
     *  模型请求失败等其余异常结束、用户停止、预算边界、无进展、Hook 拦截、等待用户、重启恢复、已完成都不续；
     *  被取消的子 Agent 只入账、不据此请求；出厂开关是关的；会话关闭后不再请求。 */
    @Test public void onlyABrokenStreamIsResumedByAChildReturn() throws Exception {
        Rig r = newRig();
        r.loop.resumeOnChildReturn = true;
        r.loop.session().taskState.begin("暂停原因", true);
        String task = r.loop.session().taskState.id;
        long revision = r.loop.session().taskState.revision();
        r.loop.childNotifications.publish(task, revision, "execution-matrix", "child-matrix",
                "returned_needs_review", "[后台子Agent返回] childId=child-matrix", null, task, revision);
        r.loop.session().taskState.finish(false, "停一下", "stream_incomplete");
        assertTrue("stream_incomplete", r.loop.notificationContinuationAvailable());
        for (String stop : new String[]{"interrupted", "round_limit", "task_budget", "no_progress", "stop_hook", "hook_failed",
                "waiting_user", "review_unknown", "restart", "exception", "unclassified", "repetition", "model_error",
                "model_silent", "content_filter", "malformed_tool", "output_length"}) {
            r.loop.session().taskState.finish(false, "停一下", stop);
            assertFalse(stop, r.loop.notificationContinuationAvailable());
        }
        r.loop.session().taskState.finish(true);
        assertFalse("已完成的任务不因为迟到的子结果重开", r.loop.notificationContinuationAvailable());

        // 被取消的子 Agent（用户停止 / 换模型 / 关会话时的收尾）：结果照常入账，但不请求续接
        ResumeProbe probe = new ResumeProbe();
        r.loop.setParentResumeRequester(probe);
        r.loop.session().taskState.finish(false, "停一下", "stream_incomplete");
        registerChild(r, "child-cancelled", "failed");
        registerChild(r, "child-returned", "returned_needs_review");
        AgentLoop.BackgroundChild cancelled = new AgentLoop.BackgroundChild("child-cancelled", task, revision, "explore", 1000);
        cancelled.cancelled.set(true);
        assertTrue(r.loop.publishChildCompletion(cancelled, "已取消"));
        assertEquals(2, r.loop.undeliveredChildNotices());
        assertEquals("取消不是新进展", 0, probe.generations.size());
        AgentLoop.BackgroundChild returned = new AgentLoop.BackgroundChild("child-returned", task, revision, "explore", 1000);
        assertTrue(r.loop.publishChildCompletion(returned, "结果"));
        assertEquals(1, probe.generations.size());

        // 出厂开关是关的：有未处理通知、任务可续接，也不请求
        Rig off = newRig();
        ResumeProbe offProbe = new ResumeProbe();
        off.loop.setParentResumeRequester(offProbe);
        off.loop.session().taskState.begin("开关关", true);
        String offTask = off.loop.session().taskState.id;
        off.loop.childNotifications.publish(offTask, 1, "execution-off", "child-off", "returned_needs_review", "结果", null, offTask, 1);
        off.loop.session().taskState.finish(false, "停一下", "stream_incomplete");
        off.loop.requestParentResume();
        assertEquals("没开开关就不续接", 0, offProbe.generations.size());
        assertFalse(off.loop.notificationContinuationAvailable());

        // 会话关闭后：不再请求，排上的续接也开不了轮
        Rig closed = newRig();
        ResumeProbe closedProbe = new ResumeProbe();
        closed.loop.resumeOnChildReturn = true;
        closed.loop.setParentResumeRequester(closedProbe);
        closed.loop.session().taskState.begin("关闭", true);
        String closedTask = closed.loop.session().taskState.id;
        closed.loop.childNotifications.publish(closedTask, 1, "execution-closed", "child-closed", "returned_needs_review", "结果", null, closedTask, 1);
        closed.loop.session().taskState.finish(false, "停一下", "stream_incomplete");
        long generation = closed.loop.executionGeneration.get();
        closed.loop.shutdown();
        closed.loop.requestParentResume();
        assertEquals(0, closedProbe.generations.size());
        assertFalse(closed.loop.runNotificationContinuationTurn(generation));

        // 请求发出之后开关被关掉：排上的那一轮开轮前再核一遍，不开、不发模型请求
        Rig flipped = newRig();
        flipped.loop.resumeOnChildReturn = true;
        flipped.loop.setParentResumeRequester((sessionId, generationAfter) -> { return true; });
        flipped.loop.session().taskState.begin("开关中途关", true);
        String flippedTask = flipped.loop.session().taskState.id;
        flipped.loop.childNotifications.publish(flippedTask, 1, "execution-flipped", "child-flipped", "returned_needs_review",
                "结果", null, flippedTask, 1);
        flipped.loop.session().taskState.finish(false, "停一下", "stream_incomplete");
        assertTrue("开关开着的时候可以续接", flipped.loop.notificationContinuationAvailable());
        long queued = flipped.loop.executionGeneration.get();
        flipped.loop.resumeOnChildReturn = false;
        flipped.main.text("不应该发出去的一次模型请求。" + AgentLoop.TASK_COMPLETE_MARKER);
        assertFalse("开关关了：排上的续接开不了轮", flipped.loop.runNotificationContinuationTurn(queued));
        assertEquals(0, flipped.main.requests.get());
        assertEquals(0, flipped.loop.session().taskState.notificationContinuations);
        flipped.loop.shutdown();
        r.loop.shutdown();
        off.loop.shutdown();
    }

    /** 模型请求失败（model_error）这种异常结束：既有口径把子 Agent 一并取消，不会留下「主 Agent 空闲、子 Agent 还在跑」；
     *  被取消的子结果入账后也不触发续接。 */
    @Test public void aFailedModelRequestCancelsTheChildrenAndIsNotResumedByTheirReturn() throws Exception {
        Rig r = newRig();
        r.loop.resumeOnChildReturn = true;
        ResumeProbe probe = new ResumeProbe();
        r.loop.setParentResumeRequester(probe);
        CountDownLatch release = new CountDownLatch(1);
        r.child.blockUntil = release;
        r.childReplies((id, script) -> script.addTurn("不会作为新进展。" + AgentLoop.TASK_COMPLETE_MARKER));
        r.dispatch("失败时取消", ",\"mode\":\"explore\"");
        r.failSecondRequest();
        try {
            r.loop.runUserTurn("调研");
            assertEquals("model_error", r.loop.session().taskState.pauseCode);
            release.countDown();
            r.awaitChildrenSettled(10000);
            r.awaitBackgroundJobsDrained(10000);
            assertEquals("子 Agent 被一并取消", 0, r.loop.runningBackgroundChildren());
            r.loop.requestParentResume();
            assertEquals("模型请求失败不因被取消的子结果而自动重试", 0, probe.generations.size());
            assertFalse(r.loop.notificationContinuationAvailable());
        } finally { release.countDown(); }
    }
}
