package com.minion.gui.session;

import com.google.gson.JsonParser;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolResult;
import com.minion.gui.session.EventList.Ev;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 界面遥测与时间轴依赖的事件字段（2026-11-26 Sprint 1 的内核附加信号）：
 * 工具调用 ID、事件到达时间、控制消息标记，以及回合活动/内核相位的转发。全部 additive，旧字段不变。
 */
public class UiTelemetryEventsTest {
    @Test public void toolCallAndResultCarryTheSameCallId() {
        SessionController controller = new SessionController();
        controller.onToolCall("call-1", "Read", JsonParser.parseString("{\"path\":\"a.txt\"}").getAsJsonObject());
        controller.onToolResult("call-1", "Read", ToolResult.success("内容"));
        List<Ev> events = controller.eventList().snapshot();
        assertEquals(2, events.size());
        assertEquals(EventList.Kind.TOOL_CALL, events.get(0).kind);
        assertEquals("call-1", events.get(0).toolCallId);
        assertEquals(EventList.Kind.TOOL_RESULT, events.get(1).kind);
        assertEquals("call-1", events.get(1).toolCallId);
        assertTrue("事件记录到达时间", events.get(0).at > 0 && events.get(1).at >= events.get(0).at);
        assertFalse(events.get(0).control);
    }

    @Test public void oldCallbacksStillProduceEventsWithoutACallId() {
        SessionController controller = new SessionController();
        controller.onToolCall("Read", JsonParser.parseString("{}").getAsJsonObject());
        controller.onToolResult("Read", ToolResult.success("内容"));
        List<Ev> events = controller.eventList().snapshot();
        assertEquals(2, events.size());
        assertNull(events.get(0).toolCallId);
        assertNull(events.get(1).toolCallId);
    }

    /** 重启后重演历史：调用 ID 从消息自带字段带回；内核控制消息打标记而不是冒充用户输入 */
    @Test public void replayBackfillsCallIdsAndFlagsControlMessages() {
        SessionController controller = new SessionController();
        Message user = Message.user("整理目录");
        Message call = Message.assistant("我先看一下");
        ToolCall toolCall = new ToolCall();
        toolCall.id = "call-9";
        toolCall.name = "Read";
        toolCall.arguments = "{\"path\":\"x.txt\"}";
        call.toolCalls = Arrays.asList(toolCall);
        Message result = Message.toolResult("call-9", "Read", "文件内容");
        Message hint = Message.taskControl("[技能激活] 目录整理");
        Message real = Message.user("继续");
        controller.replayHistory(Arrays.asList(user, call, result, hint, real));

        List<Ev> events = controller.eventList().snapshot();
        Ev callEvent = find(events, EventList.Kind.TOOL_CALL);
        Ev resultEvent = find(events, EventList.Kind.TOOL_RESULT);
        assertEquals("call-9", callEvent.toolCallId);
        assertEquals("call-9", resultEvent.toolCallId);
        assertEquals("ok\n文件内容", resultEvent.data);

        int userMessages = 0, flagged = 0;
        for (Ev e : events) {
            if (e.kind != EventList.Kind.USER_MESSAGE) continue;
            userMessages++;
            if (e.control) {
                flagged++;
                assertEquals("[技能激活] 目录整理", e.text);
            } else assertFalse(String.valueOf(e.text), e.text.startsWith("["));
        }
        assertEquals(3, userMessages);
        assertEquals(1, flagged);
    }

    @Test public void activityIsReportedOnlyWhenItChanges() {
        SessionController controller = new SessionController();
        final List<String> seen = new ArrayList<String>();
        controller.setActivityListener(seen::add);
        controller.onThinking("想");
        controller.onThinking("再想");
        controller.onContent("答");
        controller.onContent("案");
        controller.onToolCall("call-2", "Bash", JsonParser.parseString("{}").getAsJsonObject());
        controller.onToolResult("call-2", "Bash", ToolResult.success("done"));
        controller.onThinking("");
        assertEquals(Arrays.asList("thinking", "output", "tool:Bash", "idle"), seen);
    }

    /** 有子Agent在跑时活动固定为 children:<n>，优先于主 agent 的思考/工具；新用户消息到达时清点 */
    @Test public void runningChildrenTakePrecedenceOverTheMainActivity() {
        SessionController controller = new SessionController();
        final List<String> seen = new ArrayList<String>();
        controller.setActivityListener(seen::add);
        controller.onThinking("想");
        controller.onChildEvent("c1", "START", "任务", null);
        controller.onThinking("还在想");
        controller.onChildEvent("c2", "START", "任务", null);
        controller.onChildEvent("c1", "DONE", "完成", null);
        controller.onChildEvent("c2", "DONE", "完成", null);
        controller.onUserMessage("下一轮");
        controller.onChildEvent("c3", "START", "任务", null);

        assertEquals(Arrays.asList("thinking", "children:1", "children:2", "children:1", "thinking", "children:1"), seen);
    }

    @Test public void kernelPhasesAreForwardedAsIs() {
        SessionController controller = new SessionController();
        final List<String> seen = new ArrayList<String>();
        controller.setPhaseListener(seen::add);
        controller.onPhase("verifying");
        controller.onPhase(null);
        assertEquals(Arrays.asList("verifying", null), seen);
    }

    private static final String QUESTION = "{\"header\":\"周报口径\",\"question\":\"周报按哪种口径统计？\","
            + "\"options\":[{\"label\":\"按大区汇总\"},{\"label\":\"按产品线汇总\"}]}";

    /** 点选问答卡的数据来源：挂起中的提问结构；回答完（或被中断）就收起 */
    @Test public void thePendingQuestionIsExposedForTheAnswerCardUntilItIsAnswered() {
        SessionController controller = new SessionController();
        assertNull(controller.pendingAsk());
        controller.onToolCall("ask-1", "AskUserQuestion", JsonParser.parseString(QUESTION).getAsJsonObject());
        com.minion.core.tools.AskUserQuestionTool.Ask ask = controller.pendingAsk();
        assertEquals("周报按哪种口径统计？", ask.question);
        assertEquals(2, ask.options.size());
        assertFalse(controller.askFollowsPlan());
        controller.onAskUserDone("按大区汇总");
        assertNull("回答后收起", controller.pendingAsk());
    }

    /** 模型先提交计划（ExitPlanMode）再请求批准：这一问是计划审批，计划正文要能在卡片里看到 */
    @Test public void aQuestionRightAfterExitPlanModeIsAPlanApproval() {
        SessionController controller = new SessionController();
        controller.onToolCall("plan-1", "ExitPlanMode", JsonParser.parseString("{}").getAsJsonObject());
        controller.onToolResult("plan-1", "ExitPlanMode", ToolResult.success("## 实施计划\n1. 汇总数据"));
        controller.onToolCall("ask-1", "AskUserQuestion", JsonParser.parseString(QUESTION).getAsJsonObject());
        assertTrue(controller.askFollowsPlan());
        assertEquals("## 实施计划\n1. 汇总数据", controller.lastPlanText());

        controller.onAskUserDone("批准");
        controller.onToolCall("r1", "Read", JsonParser.parseString("{}").getAsJsonObject());
        controller.onToolResult("r1", "Read", ToolResult.success("内容"));
        controller.onToolCall("ask-2", "AskUserQuestion", JsonParser.parseString(QUESTION).getAsJsonObject());
        assertFalse("中间隔了别的工具就只是普通提问", controller.askFollowsPlan());
    }

    /** 每段正文增量都通知（问答卡以外的界面用来估算吐字速率） */
    @Test public void everyContentDeltaIsForwardedForTheSpeedMeter() {
        SessionController controller = new SessionController();
        List<String> deltas = new ArrayList<String>();
        controller.setOutputDeltaListener(deltas::add);
        controller.onContent("你");
        controller.onContent("好");
        controller.onContent("");
        controller.onThinking("想一想");
        assertEquals(Arrays.asList("你", "好"), deltas);
    }

    private static Ev find(List<Ev> events, EventList.Kind kind) {
        for (Ev e : events) if (e.kind == kind) return e;
        throw new AssertionError("没有 " + kind + " 事件: " + events);
    }
}
