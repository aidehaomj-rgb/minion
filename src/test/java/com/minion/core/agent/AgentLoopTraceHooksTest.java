package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.PromptCacheBreakDetector;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.example.ExampleTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** W18：AgentLoop 把每次 StopGate 判定和每次请求的 KV 前缀情况告诉界面（时间轴只做记录，不参与判定） */
public class AgentLoopTraceHooksTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 只收时间轴关心的两类回调 */
    private static final class Recording implements AgentUi {
        final List<StopGate.Decision> stops = new ArrayList<StopGate.Decision>();
        /** 每次主模型请求一条；null = 稳定前缀没变 */
        final List<String> prefixes = new ArrayList<String>();
        @Override public void onStopDecision(StopGate.Decision decision) { stops.add(decision); }
        @Override public void onCachePrefix(String change, long previousHit, long hit, long cacheHit) { prefixes.add(change); }
    }

    private AgentLoop loop(FakeLlmClient llm, ToolRegistry tools, AgentUi ui) {
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        return new AgentLoop(llm, tools, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null, ws, Session.create(ws.workDir(), "model"));
    }

    private static String statuses(List<StopGate.Decision> stops) {
        List<String> out = new ArrayList<String>();
        for (StopGate.Decision d : stops) out.add(d.status + "/" + d.source + "/" + d.reason);
        return out.toString();
    }

    @Test public void everyStopGateVerdictReachesTheUiWithStatusAndReason() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ExampleTool());
        Recording ui = new Recording();
        AgentLoop loop = loop(llm, tools, ui);
        try {
            // 向用户要资料的回复：门禁认得出「必须用户提供」，判 unknown 而不是 completed，理由要带给界面
            llm.addTurn("请提供服务器地址，我才能继续部署。");
            loop.runUserTurn("帮我部署");
            assertEquals("这一轮门禁评估了几次就发几次: " + statuses(ui.stops), 1, ui.stops.size());
            StopGate.Decision blocked = ui.stops.get(0);
            assertNotEquals("要资料的回复不算完成", "completed", blocked.status);
            assertNotNull(blocked.source);
            assertFalse("判定理由要原样带出来", blocked.reason.isEmpty());

            // 用户补了资料，任务收尾：completed 的判定同样发出来
            llm.addTurn("核对完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("地址是 10.0.0.8");
            assertTrue(statuses(ui.stops), ui.stops.size() >= 2);
            StopGate.Decision last = ui.stops.get(ui.stops.size() - 1);
            assertEquals("completed", last.status);
            assertNotNull(last.source);
            assertFalse(last.reason.isEmpty());
        } finally { loop.shutdown(); }
    }

    @Test public void eachRequestReportsWhetherTheStablePrefixChanged() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        final ToolRegistry tools = new ToolRegistry();
        // 这个工具一执行就往注册表里再挂一个工具：下一次请求的 tools 数组变了 = 稳定前缀变了
        tools.register(new Tool() {
            @Override public String name() { return "Grow"; }
            @Override public String description() { return "grow the tool list"; }
            @Override public JsonObject schema() { return new JsonObject(); }
            @Override public boolean isHighRisk(JsonObject args) { return false; }
            @Override public ToolResult execute(JsonObject args) {
                tools.register(new Tool() {
                    @Override public String name() { return "Late"; }
                    @Override public String description() { return "registered mid-task"; }
                    @Override public JsonObject schema() { return new JsonObject(); }
                    @Override public boolean isHighRisk(JsonObject args) { return false; }
                    @Override public ToolResult execute(JsonObject args) { return ToolResult.success("late"); }
                });
                return ToolResult.success("grown");
            }
        });
        Recording ui = new Recording();
        AgentLoop loop = loop(llm, tools, ui);
        try {
            ToolCall grow = new ToolCall();
            grow.id = "g"; grow.name = "Grow"; grow.arguments = "{}";
            llm.addTurnWithTools(Collections.singletonList(grow), null);
            llm.addTurn("完成。" + AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("长一个工具出来");
            assertTrue(ui.prefixes.size() >= 2);
            int changed = 0;
            for (String change : ui.prefixes) if (change != null) changed++;
            assertEquals("只有工具表变了的这一次请求报「前缀已变」", 1, changed);
            assertEquals(PromptCacheBreakDetector.PREFIX_CHANGED_CAUSE, ui.prefixes.get(1));
            assertNull("第一次请求没有可比的上一轮", ui.prefixes.get(0));
        } finally { loop.shutdown(); }
    }

    @Test public void theDetectorRemembersAPrefixChangeAcrossRetriesUntilItIsTaken() {
        PromptCacheBreakDetector detector = new PromptCacheBreakDetector();
        detector.beforeRequest("m", "a");
        assertFalse(detector.consumePrefixChange());
        detector.beforeRequest("m", "b");
        detector.beforeRequest("m", "b");   // 同一个请求重试：前缀没再变
        assertTrue("第一次变化不能被重试冲掉", detector.consumePrefixChange());
        assertFalse("取走即清零", detector.consumePrefixChange());
        detector.beforeRequest("m", "b");
        assertFalse(detector.consumePrefixChange());
    }
}
