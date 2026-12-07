package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** W13 并发窗口（AIMD）在子 Agent 这一层：同端点同时在途的子 Agent 请求数不超过窗口，请求结束名额一定归还 */
public class SubAgentAdmissionWindowTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 慢客户端：每次请求占 250 毫秒；几个实例共用同一对计数器，记录同端点同时在途的峰值 */
    private static final class SlowClient extends FakeLlmClient {
        private final AtomicInteger live, peak;
        SlowClient(AtomicInteger live, AtomicInteger peak) { this.live = live; this.peak = peak; }
        @Override public void streamChat(List<Message> messages, List<com.google.gson.JsonObject> tools,
                                         com.minion.core.llm.StreamHandler handler) throws LlmException {
            peak.accumulateAndGet(live.incrementAndGet(), Math::max);
            try { Thread.sleep(250); super.streamChat(messages, tools, handler); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new LlmException(LlmException.Type.TIMEOUT, "interrupted", false); }
            finally { live.decrementAndGet(); }
        }
    }

    private final AtomicInteger live = new AtomicInteger(), peak = new AtomicInteger();

    /** 每个子 Agent 一个客户端（各自的脚本轮次），共用计数器 */
    private SlowClient slowClient() { return new SlowClient(live, peak); }

    private SubAgentLoop child(FakeLlmClient llm, ModelRequestAdmission admission, boolean withToolTurn) {
        if (withToolTurn) {
            ToolCall call = new ToolCall(); call.id = "tick"; call.name = "example"; call.arguments = "{\"text\":\"tick\"}";
            llm.addTurnWithTools(Collections.singletonList(call), null);
        }
        llm.addTurn("完成");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        SubAgentLoop sub = new SubAgentLoop("系统", "处理一批数据", tmp.getRoot().getPath(), llm, registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
        TaskState state = new TaskState(); state.begin("主任务", true);
        TaskState.Child record = state.startChild("处理一批数据");
        sub.setExecutionScope(new com.minion.core.tools.Workspace(tmp.getRoot().getPath()), state, record.id, new AgentToolPolicy(false, "", null));
        sub.admission = admission;
        return sub;
    }

    private static String runInBackground(final SubAgentLoop sub, final java.nio.file.Path root) throws Exception {
        final AtomicReference<String> result = new AtomicReference<String>();
        final CountDownLatch done = new CountDownLatch(1);
        new Thread(() -> {
            result.set(ConfirmGate.nonInteractiveWithin(root, sub::run));
            done.countDown();
        }, "aimd-child").start();
        assertTrue("子 Agent 应在 20 秒内结束", done.await(20, TimeUnit.SECONDS));
        return result.get();
    }

    @Test public void parallelChildrenNeverExceedTheWindow() throws Exception {
        ModelRequestAdmission admission = ModelRequestAdmission.forEndpoint("http://child-aimd-window/v1");
        admission.concurrencyLimit(1);
        SlowClient llm = slowClient(), other = slowClient();
        SubAgentLoop first = child(llm, admission, true);     // 两次模型请求
        SubAgentLoop second = child(other, admission, true);
        java.nio.file.Path root = tmp.getRoot().toPath();
        final AtomicReference<String> secondResult = new AtomicReference<String>();
        final CountDownLatch done = new CountDownLatch(1);
        new Thread(() -> { secondResult.set(ConfirmGate.nonInteractiveWithin(root, second::run)); done.countDown(); }, "aimd-child-2").start();
        assertEquals("完成", runInBackground(first, root));
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertEquals("完成", secondResult.get());
        assertEquals("窗口 1：任何时刻只有一路请求在途，实际峰值 " + peak.get(), 1, peak.get());
        assertEquals("跑完之后名额全部归还", 0, admission.inFlight());
        assertEquals("没有撞限流：窗口不变", 1, admission.window());
    }

    @Test public void windowOfTwoLetsTwoChildrenRunAtOnce() throws Exception {
        ModelRequestAdmission admission = ModelRequestAdmission.forEndpoint("http://child-aimd-window-2/v1");
        admission.concurrencyLimit(2);
        SubAgentLoop first = child(slowClient(), admission, true), second = child(slowClient(), admission, true);
        java.nio.file.Path root = tmp.getRoot().toPath();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> secondResult = new AtomicReference<String>();
        new Thread(() -> { secondResult.set(ConfirmGate.nonInteractiveWithin(root, second::run)); done.countDown(); }, "aimd-child-2").start();
        assertEquals("完成", runInBackground(first, root));
        assertTrue(done.await(20, TimeUnit.SECONDS));
        assertEquals("完成", secondResult.get());
        assertEquals("窗口 2：两路可以同时在途", 2, peak.get());
    }

    @Test public void slotIsReturnedWhenTheChildRequestFails() throws Exception {
        ModelRequestAdmission admission = ModelRequestAdmission.forEndpoint("http://child-aimd-fail/v1");
        admission.concurrencyLimit(1);
        FakeLlmClient failing = new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<com.google.gson.JsonObject> tools,
                                             com.minion.core.llm.StreamHandler handler) throws LlmException {
                throw new LlmException(LlmException.Type.OTHER, "连接被拒绝", false, 0, "", 0);
            }
        };
        failing.addTurn("不会用到");
        String result = runInBackground(child(failing, admission, false), tmp.getRoot().toPath());
        assertTrue(result, result.contains("子 agent 失败"));
        assertEquals("失败的请求也要归还名额", 0, admission.inFlight());
        assertTrue("后面的子 Agent 能立刻拿到名额", admission.acquireSlot(0));
        admission.releaseSlot(true);
    }

    @Test public void rateLimitedChildShrinksTheWindowForEveryoneOnThatEndpoint() throws Exception {
        ModelRequestAdmission admission = ModelRequestAdmission.forEndpoint("http://child-aimd-429/v1");
        admission.concurrencyLimit(4);
        assertEquals(4, admission.window());
        FakeLlmClient limited = new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<com.google.gson.JsonObject> tools,
                                             com.minion.core.llm.StreamHandler handler) throws LlmException {
                // 过载（529 / overloaded_error）按限流处理，但不是可长重试的瞬时错误：子 Agent 直接失败返回，测试不用等退避
                throw new LlmException(LlmException.Type.OTHER, "server overloaded_error", false, 0, "", 0);
            }
        };
        limited.addTurn("不会用到");
        String result = runInBackground(child(limited, admission, false), tmp.getRoot().toPath());
        assertTrue(result, result.contains("子 agent 失败"));
        assertEquals("子 Agent 撞过载：同端点的并发窗口减半", 2, admission.window());
        assertEquals(0, admission.inFlight());
    }
}
