package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 带调用 ID 的工具回调与内核相位（2026-11-26 界面遥测的附加信号）：AgentLoop 实际发出的
 * onToolCall/onToolResult 带同一个 callId；完成度门禁核验前后成对发出 verifying/null 相位。
 * 只实现旧回调的 AgentUi 经默认转发照常收到通知，行为不变。
 */
public class AgentUiToolIdPhaseTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 只实现新回调：记录调用 ID 与相位 */
    private static final class Recorder implements AgentUi {
        final List<String> calls = new ArrayList<String>();
        final List<String> results = new ArrayList<String>();
        final List<String> phases = new ArrayList<String>();
        @Override public void onToolCall(String callId, String name, JsonObject args) { calls.add(callId + ":" + name); }
        @Override public void onToolResult(String callId, String name, ToolResult result) { results.add(callId + ":" + name); }
        @Override public void onPhase(String phase) { phases.add(String.valueOf(phase)); }
    }

    /** 只实现旧回调（改造前的宿主）：验证默认转发 */
    private static final class LegacyUi implements AgentUi {
        final List<String> calls = new ArrayList<String>();
        final List<String> results = new ArrayList<String>();
        @Override public void onToolCall(String name, JsonObject args) { calls.add(name); }
        @Override public void onToolResult(String name, ToolResult result) { results.add(name); }
    }

    private AgentLoop loop;

    @After public void cleanup() { if (loop != null) loop.shutdown(); }

    private AgentLoop newLoop(AgentUi ui, FakeLlmClient llm) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui, null, new com.minion.core.tools.Workspace(tmp.getRoot().getPath()),
                Session.create(tmp.getRoot().getPath(), "fake"));
        return loop;
    }

    private static ToolCall call(String id) {
        ToolCall call = new ToolCall();
        call.id = id;
        call.name = "example";
        call.arguments = "{\"text\":\"核验产物\"}";
        return call;
    }

    @Test public void toolCallbacksCarryTheCallIdAndTheGateEmitsAPhase() {
        Recorder ui = new Recorder();
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = newLoop(ui, llm);
        loop.requestExecutionMode(ExecutionMode.GOAL);   // 目标模式：收尾必须过完成度门禁核验
        llm.stopKind = "task";
        llm.stopStatuses.add("completed");
        llm.addTurnWithTools(Collections.singletonList(call("call-7")), null);
        llm.addTurn("已核验。");
        loop.runUserTurn("核对");

        assertEquals(Collections.singletonList("call-7:example"), ui.calls);
        assertEquals("结果必须能按调用 ID 与发起配对", Collections.singletonList("call-7:example"), ui.results);
        int verifying = ui.phases.indexOf("verifying");
        assertTrue("完成度门禁核验前应发出相位: " + ui.phases, verifying >= 0);
        assertEquals("核验结束必须复位: " + ui.phases, "null", ui.phases.get(verifying + 1));
    }

    /** 改造前就存在的宿主（只实现旧签名）经默认转发照常收到通知 */
    @Test public void hostsImplementingOnlyTheOldCallbacksKeepWorking() {
        LegacyUi ui = new LegacyUi();
        FakeLlmClient llm = new FakeLlmClient();
        AgentLoop loop = newLoop(ui, llm);
        llm.stopKind = "task";
        llm.addTurnWithTools(Collections.singletonList(call("call-3")), null);
        llm.addTurn("已核验。");
        loop.runUserTurn("核对");
        assertEquals(Collections.singletonList("example"), ui.calls);
        assertEquals(Collections.singletonList("example"), ui.results);
    }
}
