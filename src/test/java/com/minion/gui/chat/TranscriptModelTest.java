package com.minion.gui.chat;

import com.minion.core.agent.SteeringReceipt;
import com.minion.gui.chat.TranscriptModel.AgentCell;
import com.minion.gui.chat.TranscriptModel.AgentsBlock;
import com.minion.gui.chat.TranscriptModel.AskBlock;
import com.minion.gui.chat.TranscriptModel.Block;
import com.minion.gui.chat.TranscriptModel.BlockKind;
import com.minion.gui.chat.TranscriptModel.Change;
import com.minion.gui.chat.TranscriptModel.ChangeType;
import com.minion.gui.chat.TranscriptModel.DeliverableBlock;
import com.minion.gui.chat.TranscriptModel.ReplyBlock;
import com.minion.gui.chat.TranscriptModel.SystemBlock;
import com.minion.gui.chat.TranscriptModel.TextStep;
import com.minion.gui.chat.TranscriptModel.TimelineBlock;
import com.minion.gui.chat.TranscriptModel.ToolStep;
import com.minion.gui.chat.TranscriptModel.UserBlock;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 新对话界面的纯逻辑模型（路线图 T01/T02/T05/T06）：事件 → 块序列。不依赖 JavaFX。
 * 重点锁定：回复的定性（最终回复 vs 过程说明）、按调用 ID 合并工具调用与返回、
 * 子 agent 聚合、重放收尾，以及 classic 既有的轮次边界语义不被改变。
 */
public class TranscriptModelTest {
    private final TranscriptModel model = new TranscriptModel();
    private long clock = 1_000_000L;

    private Ev ev(Kind kind, String text, Object data) { return ev(kind, text, data, null, null); }
    private Ev ev(Kind kind, String text, Object data, String child, String callId) {
        clock += 20;
        return new Ev(kind, text, data, child, callId, clock, false);
    }
    private Ev user(String text) { return ev(Kind.USER_MESSAGE, text, null); }
    private Ev think(String text) { return ev(Kind.THINKING, text, null); }
    private Ev say(String text) { return ev(Kind.CONTENT, text, null); }
    private Ev call(String id, String name) { return ev(Kind.TOOL_CALL, name, "{\"path\":\"a.txt\"}", null, id); }
    private Ev result(String id, String name, boolean ok) {
        return ev(Kind.TOOL_RESULT, name, (ok ? "ok\n" : "error:") + "输出", null, id);
    }
    private Ev end() { return ev(Kind.RESPONSE_END, null, null); }
    private Ev child(String id, Kind kind, String text) { return ev(kind, text, null, id, null); }

    private static void feed(TranscriptModel model, Ev... events) {
        for (Ev e : events) model.accept(e);
    }

    private static void assertShape(TranscriptModel model, BlockKind... expected) {
        assertEquals(Arrays.asList(expected), model.shape());
    }

    private static Block last(TranscriptModel model) {
        List<Block> blocks = model.blocks();
        return blocks.get(blocks.size() - 1);
    }

    @Test public void aSimpleTurnIsUserTimelineReplyDeliverable() {
        feed(model, user("整理目录"), think("先看一下"), call("r1", "Read"), result("r1", "Read", true),
                say("共 3 个文件。"), end(), ev(Kind.ARTIFACT, "D:/out/report.docx", null));
        assertShape(model, BlockKind.USER, BlockKind.TIMELINE, BlockKind.REPLY, BlockKind.DELIVERABLE);

        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        assertFalse("最终回复定稿后时间轴折叠", timeline.expanded);
        assertEquals(1, timeline.toolCount());
        assertEquals(0, timeline.failedCount());
        assertEquals("思考与工具各一步", 2, timeline.steps.size());
        assertTrue(((TextStep) timeline.steps.get(0)).thinking);
        ToolStep tool = (ToolStep) timeline.steps.get(1);
        assertEquals("输出", tool.output);
        assertEquals(20, tool.endedAt - tool.startedAt);
        assertEquals("共 3 个文件。", ((ReplyBlock) model.blocks().get(2)).text);
        assertTrue(((ReplyBlock) model.blocks().get(2)).finalized);
        assertEquals(Arrays.asList("D:/out/report.docx"), ((DeliverableBlock) last(model)).paths);
    }

    /** 并行只读批次可能乱序返回：必须按调用 ID 配对，不能按工具名 */
    @Test public void toolCallsAndResultsArePairedByCallIdEvenWhenResultsComeBackOutOfOrder() {
        feed(model, user("读两份"), call("r1", "Read"), call("r2", "Read"),
                result("r2", "Read", true), result("r1", "Read", true));
        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        // 两份输出文本相同，用到达时间区分：r2 先返回，所以第 2 步先结束
        assertTrue(((ToolStep) timeline.steps.get(1)).endedAt < ((ToolStep) timeline.steps.get(0)).endedAt);
        assertEquals("输出", ((ToolStep) timeline.steps.get(0)).output);
        assertEquals("输出", ((ToolStep) timeline.steps.get(1)).output);
        assertTrue("还没有最终回复：保持展开", timeline.expanded);
    }

    @Test public void resultsWithoutACallIdFallBackToThePendingStepOfTheSameTool() {
        Ev first = ev(Kind.TOOL_CALL, "Read", "{}", null, null);
        Ev second = ev(Kind.TOOL_CALL, "Read", "{}", null, null);
        feed(model, user("读"), first, second,
                ev(Kind.TOOL_RESULT, "Read", "ok\n第一份", null, null),
                ev(Kind.TOOL_RESULT, "Read", "error:第二份失败", null, null));
        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        assertEquals("第一份", ((ToolStep) timeline.steps.get(0)).output);
        assertEquals(1, timeline.failedCount());
        assertEquals("第二份失败", ((ToolStep) timeline.steps.get(1)).output);
    }

    /** 权限拦截等路径只发结果不发调用：仍然记成已返回的一步，不能丢 */
    @Test public void aResultWithoutAnyCallBecomesACompletedStep() {
        feed(model, user("删除"), ev(Kind.TOOL_RESULT, "Bash", "error:用户拒绝了该操作"), end());
        assertShape(model, BlockKind.USER, BlockKind.TIMELINE);
        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        assertEquals(1, timeline.failedCount());
    }

    /** 工具调用之前的回复是过程说明：降级进时间轴，最终回复是最后一条 */
    @Test public void aReplyFollowedByToolCallsBecomesProcessNarration() {
        feed(model, user("核对"), say("我先看一下文件结构。"), call("r1", "Read"), result("r1", "Read", true),
                say("核对完成。"), end());
        assertShape(model, BlockKind.USER, BlockKind.TIMELINE, BlockKind.REPLY);
        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        assertEquals("我先看一下文件结构。", ((TextStep) timeline.steps.get(0)).text.toString());
        assertFalse(((TextStep) timeline.steps.get(0)).thinking);
        assertEquals("核对完成。", ((ReplyBlock) last(model)).text);
    }

    /** 循环在一条回复定稿后继续：这条回复也是过程说明，回到紧挨它的时间轴里 */
    @Test public void continuingAfterAFinalizedReplyDemotesItIntoTheAdjacentTimeline() {
        feed(model, user("执行"), say("先做第一步。"), end(), think("接着做"), call("r1", "Write"),
                result("r1", "Write", true), say("全部完成。"), end());
        assertShape(model, BlockKind.USER, BlockKind.TIMELINE, BlockKind.REPLY);
        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        assertEquals(3, timeline.steps.size());
        assertEquals("先做第一步。", ((TextStep) timeline.steps.get(0)).text.toString());
        assertTrue(((TextStep) timeline.steps.get(1)).thinking);
        assertFalse(timeline.expanded);
    }

    /** 回复后面已经隔着交付物：另起一个时间轴，不把新的步骤塞回交付物前面 */
    @Test public void aTimelineIsNotReusedWhenOtherBlocksFollowTheReply() {
        feed(model, user("出报告"), say("报告已生成。"), end(), ev(Kind.ARTIFACT, "r.docx", null),
                call("r1", "Read"), result("r1", "Read", true), end());
        assertShape(model, BlockKind.USER, BlockKind.DELIVERABLE, BlockKind.TIMELINE);
        TimelineBlock timeline = (TimelineBlock) last(model);
        assertEquals("报告已生成。", ((TextStep) timeline.steps.get(0)).text.toString());
    }

    @Test public void errorsStayVisibleOutsideTheTimelineWhileWarningsJoinIt() {
        feed(model, user("执行"), call("r1", "Bash"), ev(Kind.WARNING, "等待外部作业", null),
                ev(Kind.ERROR, "命令执行失败", null), end());
        assertShape(model, BlockKind.USER, BlockKind.TIMELINE, BlockKind.SYSTEM);
        SystemBlock system = (SystemBlock) last(model);
        assertTrue(system.error);
        TimelineBlock timeline = (TimelineBlock) model.blocks().get(1);
        assertEquals(2, timeline.steps.size());
        assertTrue("警告属于过程，进时间轴", ((TranscriptModel.NoteStep) timeline.steps.get(1)).warning);
    }

    @Test public void askingTheUserIsItsOwnBlockAndTheAnswerIsTagged() {
        feed(model, user("选方案"), call("a1", "AskUserQuestion"),
                ev(Kind.USER_SUPPLEMENT, "方案B", null), result("a1", "AskUserQuestion", true), say("好的。"), end());
        assertShape(model, BlockKind.USER, BlockKind.ASK, BlockKind.USER, BlockKind.REPLY);
        assertTrue(((AskBlock) model.blocks().get(1)).answered);
        UserBlock answer = (UserBlock) model.blocks().get(2);
        assertTrue(answer.answer);
        assertTrue(answer.supplement);
        assertFalse(((UserBlock) model.blocks().get(0)).answer);
    }

    /** 子 agent 的活动聚到一张卡里，主 agent 在此期间照常调用工具；全部返回后卡片定格 */
    @Test public void childActivityAggregatesIntoOneBoardAndFreezesWhenEverythingReturned() {
        feed(model, user("并行调研"), child("c1", Kind.SUB_AGENT_START, "任务: 调研模块 A"),
                child("c1", Kind.TOOL_CALL, "Read"), call("m1", "Read"), result("m1", "Read", true),
                child("c1", Kind.CONTENT, "模块 A 有 3 个要点"), child("c2", Kind.SUB_AGENT_START, "任务: 调研模块 B"),
                child("c2", Kind.SUB_AGENT_DONE, "B 完成"), child("c1", Kind.SUB_AGENT_DONE, "A 完成"), end());
        assertShape(model, BlockKind.USER, BlockKind.AGENTS, BlockKind.TIMELINE);

        AgentsBlock board = (AgentsBlock) model.blocks().get(1);
        assertFalse("全部返回后定格", board.live);
        assertEquals(2, board.cells.size());
        AgentCell c1 = board.cells.get("c1");
        assertFalse(c1.running);
        assertNull("返回后不再显示正在执行的工具", c1.currentTool);
        assertEquals("模块 A 有 3 个要点", c1.text.toString());
        assertEquals("子 agent 结束时还没返回的工具记为中断", Arrays.asList("正在读取…（已中断）"), c1.toolLog);

        feed(model, child("c3", Kind.SUB_AGENT_START, "任务: 调研模块 C"));
        assertShape(model, BlockKind.USER, BlockKind.AGENTS, BlockKind.TIMELINE, BlockKind.AGENTS);
        assertTrue(((AgentsBlock) last(model)).live);
    }

    /** 单元格里的工具记录：调用时先记“正在…”，返回后原地改成结果；子 agent 带着在途工具结束时记为中断 */
    @Test public void cellToolLogSettlesInPlaceAndMarksInterruptedWork() {
        feed(model, user("并行"), child("c1", Kind.SUB_AGENT_START, "任务: 调研 A"),
                child("c1", Kind.TOOL_CALL, "Read", "{\"path\":\"a.txt\"}", null),
                child("c1", Kind.TOOL_RESULT, "Read", "ok\n内容", null),
                child("c1", Kind.TOOL_CALL, "Bash", "{\"command\":\"sleep 9\"}", null),
                child("c1", Kind.WARNING, "子任务重试第 2 次", null, null),
                child("c1", Kind.SUB_AGENT_DONE, "完成", null, null));
        AgentCell cell = ((AgentsBlock) model.blocks().get(1)).cells.get("c1");
        assertEquals(Arrays.asList("读取 a.txt", "正在执行命令 sleep 9…（已中断）"), cell.toolLog);
        assertNull("返回后不再显示正在执行的工具", cell.currentTool);
        assertTrue("提示进入实时输出，明细里看得到", cell.text.toString().contains("[提示] 子任务重试第 2 次"));
    }

    private Ev child(String id, Kind kind, String text, String data, String callId) {
        return ev(kind, text, data, id, callId);
    }

    @Test public void aNewUserMessageFreezesBoardsWhoseChildrenNeverReportedBack() {
        feed(model, user("开始"), child("c1", Kind.SUB_AGENT_START, "任务: 调研"), user("停止"));
        AgentsBlock board = (AgentsBlock) model.blocks().get(1);
        assertFalse(board.live);
        assertFalse(board.cells.get("c1").running);
    }

    /** 运行中补充、对提问的回答都不是新一轮：子 agent 还在跑，卡片必须继续聚合同一个子 agent */
    @Test public void supplementsAndAnswersDoNotFreezeABoardWhileChildrenAreStillRunning() {
        feed(model, user("开始"), child("c1", Kind.SUB_AGENT_START, "任务: 调研"), call("a1", "AskUserQuestion"),
                ev(Kind.USER_SUPPLEMENT, "两种都要", null), result("a1", "AskUserQuestion", true),
                child("c1", Kind.CONTENT, "部分结论"), ev(Kind.USER_SUPPLEMENT, "顺便看下配置", null),
                child("c1", Kind.CONTENT, "更多结论"), child("c1", Kind.SUB_AGENT_DONE, "完成"));
        assertEquals("始终只有一张矩阵卡", 1, countOf(BlockKind.AGENTS));
        AgentCell cell = ((AgentsBlock) model.blocks().get(1)).cells.get("c1");
        assertEquals("部分结论更多结论", cell.text.toString());
        assertFalse(((AgentsBlock) model.blocks().get(1)).live);
    }

    /** 用量统计挂在最近一条回复下面，即使回复后面还跟着交付物 */
    @Test public void usageStatsAttachToTheLatestReplyEvenWhenDeliverablesFollow() {
        feed(model, user("出报告"), say("报告已生成。"), end(), ev(Kind.ARTIFACT, "r.docx", null),
                ev(Kind.STATS, "⏱ 耗时 1 分", null));
        assertShape(model, BlockKind.USER, BlockKind.REPLY, BlockKind.DELIVERABLE);
        assertEquals("⏱ 耗时 1 分", ((ReplyBlock) model.blocks().get(1)).stats);
    }

    private int countOf(BlockKind kind) {
        int n = 0;
        for (BlockKind k : model.shape()) if (k == kind) n++;
        return n;
    }

    @Test public void steeringUpdatesTouchTheOriginalUserBlock() {
        SteeringReceipt receipt = new SteeringReceipt();
        receipt.id = "s-1";
        feed(model, ev(Kind.USER_SUPPLEMENT, "顺便看下配置", receipt));
        model.drain();
        SteeringReceipt read = new SteeringReceipt();
        read.id = "s-1";
        model.accept(ev(Kind.STEERING_UPDATE, null, read));
        List<Change> changes = model.drain();
        assertEquals(1, changes.size());
        assertEquals(ChangeType.UPDATE, changes.get(0).type);
        assertEquals("s-1", ((UserBlock) changes.get(0).block).steeringId);
    }

    @Test public void replayCollapsesATrailingOpenTimelineUnlessTheTurnIsStillRunning() {
        feed(model, user("执行"), call("r1", "Bash"));
        assertTrue(((TimelineBlock) last(model)).expanded);
        model.finishReplay(true);
        assertTrue("回合仍在进行：保持展开", ((TimelineBlock) last(model)).expanded);
        model.finishReplay(false);
        assertFalse("回合已结束（被中断）：折叠", ((TimelineBlock) last(model)).expanded);
    }

    @Test public void kernelControlMessagesAreFlaggedInsteadOfPassingAsUserInput() {
        clock += 20;
        model.accept(new Ev(Kind.USER_MESSAGE, "[技能激活] 目录整理", null, null, null, clock, true));
        model.accept(user("继续"));
        assertTrue(((UserBlock) model.blocks().get(0)).control);
        assertFalse(((UserBlock) model.blocks().get(1)).control);
    }

    @Test public void consecutiveDeliverablesShareOneBlockAndDuplicatesAreIgnored() {
        feed(model, ev(Kind.ARTIFACT, "a.xlsx", null), ev(Kind.ARTIFACT, "b.docx", null),
                ev(Kind.ARTIFACT, "a.xlsx", null));
        assertShape(model, BlockKind.DELIVERABLE);
        assertEquals(Arrays.asList("a.xlsx", "b.docx"), ((DeliverableBlock) last(model)).paths);
    }

    @Test public void blankLeadingDeltasDoNotCreateAnEmptyReply() {
        feed(model, user("问"), say("  "), say("答"));
        assertShape(model, BlockKind.USER, BlockKind.REPLY);
        assertEquals("答", ((ReplyBlock) last(model)).text);
    }

    @Test public void changesReportAddsUpdatesAndRemovals() {
        feed(model, user("问"), say("先看看"), call("r1", "Read"));
        // 回复：ADD 后紧跟的 UPDATE 不重复登记；工具调用：旧回复 REMOVE、时间轴 ADD（其后的 UPDATE 同理合并）
        assertEquals(Arrays.asList(ChangeType.ADD, ChangeType.ADD, ChangeType.REMOVE, ChangeType.ADD), types(model.drain()));
        assertTrue("取过后清空", model.drain().isEmpty());
        feed(model, result("r1", "Read", true));
        List<Change> changes = model.drain();
        assertEquals("工具返回只刷新它所在的时间轴", Arrays.asList(ChangeType.UPDATE), types(changes));
        assertSame(last(model), changes.get(0).block);
    }

    private static List<ChangeType> types(List<Change> changes) {
        List<ChangeType> out = new java.util.ArrayList<ChangeType>();
        for (Change c : changes) out.add(c.type);
        return out;
    }
}
