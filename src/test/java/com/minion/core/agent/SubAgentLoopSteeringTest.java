package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 路线图 T15：子 agent 运行期补充指令——只在轮间安全点（上一轮工具结果之后、下一次请求之前）进入历史，
 * 来源如实标记，队列有界；没有指令时请求序列与以前完全一样。
 */
public class SubAgentLoopSteeringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 工具执行时给子 agent 入队补充指令（模拟主 Agent / 用户趁它跑工具时发指令）。 */
    private static final class SteeringTool implements Tool {
        final java.util.concurrent.atomic.AtomicReference<SubAgentLoop> loop = new java.util.concurrent.atomic.AtomicReference<SubAgentLoop>();
        String text;
        boolean fromUser;
        public String name() { return "example"; }
        public String description() { return "测试用：执行时入队一条补充指令"; }
        public JsonObject schema() { return SchemaGenerator.objectSchema(description(), new String[0], new String[0]); }
        public ToolResult execute(JsonObject args) {
            if (loop.get() != null && text != null) loop.get().offerSteering(text, fromUser);
            return ToolResult.success("ok");
        }
    }

    private static ToolCall call(String name) {
        ToolCall c = new ToolCall(); c.id = "call-1"; c.name = name; c.arguments = "{}"; return c;
    }

    private SubAgentLoop sub(FakeLlmClient llm, ToolRegistry registry) throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        return new SubAgentLoop("系统", "整理文档", tmp.getRoot().toString(), llm, registry,
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new RecordingUi());
    }

    private static List<Message> request(FakeLlmClient llm, int index) { return llm.requests.get(index).messages; }

    @Test public void steeringQueuedDuringToolsEntersRightAfterTheToolResults() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("example")), null);
        llm.addTurn("子任务完成");
        SteeringTool tool = new SteeringTool(); tool.text = "改为只改 README";
        ToolRegistry registry = new ToolRegistry(); registry.register(tool);
        SubAgentLoop sub = sub(llm, registry); tool.loop.set(sub);
        assertEquals("子任务完成", sub.run());
        assertEquals(2, llm.requests.size());
        assertTrue("第一轮请求里不该有补充指令", request(llm, 0).stream().noneMatch(m -> m.supplement));
        List<Message> second = request(llm, 1);
        Message last = second.get(second.size() - 1);
        assertEquals("补充指令必须排在工具结果之后，不能插进“工具调用—工具结果”中间", Message.Role.TOOL, second.get(second.size() - 2).role);
        assertEquals(Message.Role.USER, last.role);
        assertTrue(last.supplement);
        assertEquals("[协调补充] 改为只改 README", last.content);      // 主 Agent 发的：带来源前缀，不冒充用户
        assertFalse(last.userAuthored);
        assertNull(last.origin);
    }

    @Test public void steeringQueuedBeforeStartFollowsTheTaskInTheFirstRequest() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("example")), null);   // 有一次成功的操作回执，结束核验才放行
        llm.addTurn("子任务完成");
        ToolRegistry registry = new ToolRegistry(); registry.register(new SteeringTool());
        SubAgentLoop sub = sub(llm, registry);
        assertTrue(sub.offerSteering("顺便检查链接", false));
        assertTrue(sub.offerSteering("第二句", false));
        assertEquals("子任务完成", sub.run());
        List<Message> first = request(llm, 0);
        assertEquals("任务: 整理文档", first.get(first.size() - 3).content);
        assertEquals("[协调补充] 顺便检查链接", first.get(first.size() - 2).content);
        assertEquals("[协调补充] 第二句", first.get(first.size() - 1).content);   // 先发的先到
    }

    @Test public void userSteeringKeepsRealUserProvenance() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("example")), null);
        llm.addTurn("子任务完成");
        ToolRegistry registry = new ToolRegistry(); registry.register(new SteeringTool());
        SubAgentLoop sub = sub(llm, registry);
        assertTrue(sub.offerSteering("测试文件不要动", true));
        sub.run();
        Message last = request(llm, 0).get(request(llm, 0).size() - 1);
        assertEquals("测试文件不要动", last.content);                     // 用户原话：不加前缀
        assertTrue(last.supplement);
        assertTrue(last.userAuthored);
        assertEquals(Message.Origin.REAL_USER, last.origin);
    }

    @Test public void withoutSteeringNothingIsInjected() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("example")), null);
        llm.addTurn("子任务完成");
        ToolRegistry registry = new ToolRegistry(); registry.register(new SteeringTool());
        assertEquals("子任务完成", sub(llm, registry).run());
        for (int i = 0; i < llm.requests.size(); i++)
            assertFalse("第 " + (i + 1) + " 轮请求里不该有补充指令", request(llm, i).stream().anyMatch(m -> m.supplement));
    }

    @Test public void queueIsBoundedAndBlankInputIsRejected() throws Exception {
        SubAgentLoop sub = sub(new FakeLlmClient(), new ToolRegistry());
        assertFalse(sub.offerSteering("   ", false));
        assertFalse(sub.offerSteering(null, true));
        assertFalse(sub.offerSteering("", true));
        for (int i = 0; i < SubAgentLoop.STEERING_LIMIT; i++) assertTrue("第 " + (i + 1) + " 条应入队", sub.offerSteering("指令 " + i, false));
        assertFalse("超过上限必须拒收，而不是悄悄丢掉旧的", sub.offerSteering("多出来的一条", false));
    }

    @Test public void longSteeringIsClipped() throws Exception {
        char[] big = new char[5000]; Arrays.fill(big, '字');
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("example")), null);
        llm.addTurn("子任务完成");
        ToolRegistry registry = new ToolRegistry(); registry.register(new SteeringTool());
        SubAgentLoop sub = sub(llm, registry);
        assertTrue(sub.offerSteering(new String(big), false));
        sub.run();
        Message last = request(llm, 0).get(request(llm, 0).size() - 1);
        assertEquals("[协调补充] ".length() + 4000, last.content.length());
    }

    @Test public void steeringToolQueueSurvivesBeingOfferedFromAnotherThread() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(Collections.singletonList(call("example")), null);
        llm.addTurn("子任务完成");
        SteeringTool tool = new SteeringTool(); tool.text = "来自别的线程";
        ToolRegistry registry = new ToolRegistry(); registry.register(tool);
        SubAgentLoop sub = sub(llm, registry); tool.loop.set(sub);
        Thread worker = new Thread(() -> sub.run());
        // 测试线程在子 agent 启动前入队（进第一轮请求）；子 agent 线程执行工具时再入队（进第二轮请求）：队列本身线程安全
        sub.offerSteering("启动前就到了", false);
        worker.start();
        worker.join(30000);
        assertFalse("子 agent 应已结束", worker.isAlive());
        List<Message> first = request(llm, 0), second = request(llm, 1);
        assertEquals("[协调补充] 启动前就到了", first.get(first.size() - 1).content);
        assertEquals("[协调补充] 来自别的线程", second.get(second.size() - 1).content);
    }

    /** 最后一段回答发出后才到达的补充：子 agent 已没有下一个安全点，必须如实提示，不能悄悄丢掉。 */
    @Test public void steeringThatArrivesDuringTheFinalAnswerIsReportedNotDropped() throws Exception {
        FakeLlmClient inner = new FakeLlmClient();
        inner.addTurnWithTools(Collections.singletonList(call("example")), null);
        inner.addTurn("子任务完成");
        final SubAgentLoop[] running = new SubAgentLoop[1];
        final int[] calls = {0};
        LlmClient late = new com.minion.core.llm.LlmClient() {
            @Override public void streamChat(List<Message> messages, List<com.google.gson.JsonObject> tools,
                    com.minion.core.llm.StreamHandler handler) throws com.minion.core.llm.LlmException {
                if (++calls[0] == 2) assertTrue(running[0].offerSteering("回答到一半才到", false));
                inner.streamChat(messages, tools, handler);
            }
            @Override public String completeChat(List<Message> messages, String systemPrompt) throws com.minion.core.llm.LlmException {
                return inner.completeChat(messages, systemPrompt);
            }
        };
        RecordingUi ui = new RecordingUi();
        ToolRegistry registry = new ToolRegistry(); registry.register(new SteeringTool());   // text 留空：工具本身不入队
        SubAgentLoop sub = new SubAgentLoop("系统", "整理文档", tmp.getRoot().toString(), late, registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), ui);
        running[0] = sub;
        assertEquals("子任务完成", sub.run());
        for (int i = 0; i < inner.requests.size(); i++)
            assertFalse("没轮到处理的补充不能进入任何请求", request(inner, i).stream().anyMatch(m -> m.supplement));
        assertTrue(ui.warnings.toString(), ui.warnings.stream().anyMatch(w -> w.contains("1 条补充指令") && w.contains("未生效")));
        assertFalse("已结束的子 agent 不再接收补充", sub.offerSteering("再补一句", false));
    }
}
