package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.MonitorTool;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.dev.ProcessTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W3-4：后台线程（Monitor）产生的控制消息只入队，由 AgentLoop 在轮边界注入。
 * 旧实现里监听线程直接 session.messages.add：遍历历史的线程会抛 ConcurrentModificationException，
 * 还可能把消息插进 assistant(tool_calls) 与 tool 结果之间（OpenAI 兼容网关 400）。
 */
public class ControlNoticeBoundaryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /**
     * “工具执行中”窗口。读线程只在窗口内持在途迭代器；关窗是一次握手——关窗返回时读线程一定不在迭代里，
     * 而且不会再开新的迭代。少了这一步，读线程最后那次迭代会撞上会话线程写 tool 结果（那是合法写入，不算数）。
     */
    private static final class ReadingWindow {
        private final Object gate = new Object();
        private boolean open;
        private boolean inFlight;

        void open() { synchronized (gate) { open = true; gate.notifyAll(); } }

        /** 进入一次迭代；窗口关闭后返回 false（调用方据此退出）。窗口迟迟不开也要能退出，不能把测试挂死 */
        boolean enter() throws InterruptedException {
            synchronized (gate) {
                long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!open && System.nanoTime() < giveUp) gate.wait(20);
                if (!open) return false;
                inFlight = true;
                return true;
            }
        }

        void leave() { synchronized (gate) { inFlight = false; gate.notifyAll(); } }

        void close() throws InterruptedException {
            synchronized (gate) {
                open = false;
                gate.notifyAll();
                while (inFlight) gate.wait();
            }
        }
    }

    /** 工具：启动 Monitor，等监听线程投出若干条事件后再返回——这些事件全部产生在 tool_calls 与 tool 结果“之间” */
    private static final class StartMonitor implements Tool {
        private final MonitorTool monitor;
        private final AgentLoop loop;
        private final ReadingWindow window;
        StartMonitor(MonitorTool monitor, AgentLoop loop, ReadingWindow window) {
            this.monitor = monitor; this.loop = loop; this.window = window;
        }
        @Override public String name() { return "startmonitor"; }
        @Override public String description() { return "启动监控并等事件入队（测试用）"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isHighRisk(JsonObject args) { return false; }
        @Override public ToolResult execute(JsonObject args) throws Exception {
            window.open();   // assistant(tool_calls) 已入历史，会话线程正等本工具返回：此刻不该有任何人写 messages
            try {
                ToolResult started = monitor.execute(args);
                if (!started.ok) return started;
                long deadline = System.currentTimeMillis() + 15_000;
                // 快命令一次轮询就把全部输出读进来（一批），进程结算后再有一条结束事件
                while (loop.pendingControlNoticeCount() < 2 && System.currentTimeMillis() < deadline)
                    Thread.sleep(20);
                return ToolResult.success("已入队 " + loop.pendingControlNoticeCount() + " 条控制消息");
            } finally {
                window.close();   // 返回前先等读线程退出在途迭代：会话线程马上要写 tool 结果
            }
        }
    }

    @Test(timeout = 60000) public void monitorEventsNeverLandBetweenToolCallsAndTheirResults() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        final Workspace ws = new Workspace(tmp.getRoot().getPath());
        final Session session = Session.create(ws.workDir(), "model");
        ToolRegistry tools = new ToolRegistry();
        AgentLoop loop = new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, ws, session);
        ProcessTool process = new ProcessTool(ws);
        final ReadingWindow window = new ReadingWindow();
        final AtomicReference<Throwable> iterateFailure = new AtomicReference<Throwable>();
        // 只在“工具执行中”这段窗口里全程持一个在途迭代器（复现旧实现被监听线程并发写打穿的窗口）：
        // 会话线程此刻在等工具返回，不会写 messages；别的时间段会话线程自己要写用户消息、assistant 消息和 tool 结果
        Thread iterating = new Thread(() -> {
            try {
                while (window.enter()) {
                    try {
                        Iterator<Message> it = session.messages.iterator();
                        if (it.hasNext()) it.next();
                        Thread.sleep(2);
                        while (it.hasNext()) it.next();
                    } finally {
                        window.leave();
                    }
                    Thread.sleep(1);
                }
            } catch (Throwable t) {
                iterateFailure.set(t);
            }
        }, "history-reader");
        try {
            tools.register(new StartMonitor(new MonitorTool(process, session), loop, window));
            ToolCall call = new ToolCall();
            call.id = "monitor-1"; call.name = "startmonitor";
            // 高输出命令：监听线程第一批事件 + 结束事件，都在工具返回之前入队
            call.arguments = "{\"command\":\"for /L %i in (1,1,900) do @echo line%i\",\"description\":\"压测\"}";
            llm.addTurnWithTools(Collections.singletonList(call), null);
            llm.addTurn("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            iterating.start();
            loop.runUserTurn("启动监控");
            iterating.join(5000);

            assertNull("遍历进行中被后台线程写入: " + iterateFailure.get(), iterateFailure.get());
            assertTrue("任务应成功结束", loop.lastTurnSucceeded());
            List<Message> msgs = loop.messages();
            int callIndex = -1, resultIndex = -1, firstEvent = -1;
            for (int i = 0; i < msgs.size(); i++) {
                Message m = msgs.get(i);
                if (m.toolCalls != null && !m.toolCalls.isEmpty() && callIndex < 0) {
                    callIndex = i;
                    assertTrue("assistant(tool_calls) 后面必须紧跟它的 tool 结果，第 " + i + " 条之后是 " + msgs.get(i + 1).role,
                            msgs.get(i + 1).role == Message.Role.TOOL);
                    assertEquals(m.toolCalls.get(0).id, msgs.get(i + 1).toolCallId);
                    resultIndex = i + 1;
                }
                if (firstEvent < 0 && m.content != null && m.content.contains("[监控事件]")) firstEvent = i;
            }
            assertTrue("应有工具调用", callIndex >= 0);
            assertTrue("监控事件应在工具结果落完之后才注入", firstEvent > resultIndex);
        } finally {
            process.shutdown();
            loop.shutdown();
        }
    }

    /** 循环空闲时入队的控制消息，等下一轮开始时才注入（排在用户消息之前），不会凭空出现在历史里 */
    @Test public void noticesQueuedWhileIdleWaitForTheNextTurn() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        Session session = Session.create(ws.workDir(), "model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {}, null, ws, session);
        try {
            assertTrue(session.postControlNotice(Message.taskControl("[监控结束] idle")));
            assertEquals(1, loop.pendingControlNoticeCount());
            assertTrue("入队不等于入历史", loop.messages().isEmpty());
            llm.addTurn("好的。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("继续");
            assertTrue(loop.lastTurnSucceeded());
            assertEquals("[监控结束] idle", loop.messages().get(0).content);
            assertEquals(Message.Role.USER, loop.messages().get(1).role);
            assertEquals(0, loop.pendingControlNoticeCount());
        } finally { loop.shutdown(); }
        // 循环关闭后：投递被拒绝并如实返回 false，不静默丢进历史
        assertFalse(session.postControlNotice(Message.taskControl("late")));
        assertTrue(loop.messages().stream().noneMatch(m -> "late".equals(m.content)));
    }
}
