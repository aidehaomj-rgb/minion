package com.minion.gui;

import com.minion.core.agent.TaskState;
import com.minion.core.agent.TaskState.Evidence;
import com.minion.core.context.ContextBudget;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 任务面板状态区的取数（路线图 T13），纯函数 */
public class DashboardModelTest {
    private static TaskState.Evidence evidence(String tool, boolean ok, String result) {
        Evidence item = new Evidence();
        item.tool = tool;
        item.scope = "step-1";
        item.result = result;
        item.success = ok;
        item.time = System.currentTimeMillis();
        return item;
    }

    @Test public void taskMetricsReportStatusElapsedContinuationsCheckpointsAndEvidence() {
        TaskState state = new TaskState();
        state.activeMillis = 42_000L;
        state.automaticContinuations = 2;
        state.evidence.add(evidence("Read", true, "读取完成"));
        state.evidence.add(evidence("Bash", false, "命令失败\n第二行"));
        DashboardModel.Metric[] running = DashboardModel.taskMetrics(state, true, 100_000L);
        assertEquals("运行中", running[0].value);
        assertEquals("没有进行中的回合：只算累计用时", "42 秒", running[1].value);
        state.turnStartedAt = 70_000L;                       // 本回合从 70 秒开始，现在 100 秒：再加 30 秒
        assertEquals("本回合从 70 秒开始、现在 100 秒：再加 30 秒", "1 分 12 秒", DashboardModel.taskMetrics(state, true, 100_000L)[1].value);
        assertEquals("2", running[2].value);
        assertEquals("断点文件", running[3].label);
        assertEquals("证据：成功 / 总数", "1 / 2", running[4].value);
        assertEquals("空闲", DashboardModel.taskMetrics(state, false, 100_000L)[0].value);
        state.pauseReason = "等待用户";
        assertEquals("已暂停", DashboardModel.taskMetrics(state, false, 100_000L)[0].value);
    }

    @Test public void evidenceBadgesAreNewestFirstWithPassOrFailColourAndOneLineOfDetail() {
        TaskState state = new TaskState();
        state.evidence.add(evidence("Read", true, "读取完成"));
        state.evidence.add(evidence("Bash", false, "命令失败\n第二行"));
        state.evidence.add(evidence("Write", true, "已写入"));
        List<DashboardModel.Badge> badges = DashboardModel.evidenceBadges(state, 12);
        assertEquals(3, badges.size());
        assertEquals("Write ✓", badges.get(0).text);
        assertEquals("agent-status-done", badges.get(0).styleClass);
        assertEquals("Bash ✗", badges.get(1).text);
        assertEquals("agent-status-failed", badges.get(1).styleClass);
        assertEquals("只取第一行做悬停说明", "step-1 · 命令失败", badges.get(1).detail);
        assertEquals("最多列出上限条", 2, DashboardModel.evidenceBadges(state, 2).size());
    }

    @Test public void agentBadgesPutRunningOnesFirstWithAShortIdAndAssignment() {
        List<TaskState.Child> children = new ArrayList<TaskState.Child>();
        TaskState.Child done = new TaskState.Child();
        done.id = "9a07be22-3c51"; done.assignment = "汇总华北区"; done.status = "completed";
        TaskState.Child running = new TaskState.Child();
        running.id = "3f2a9c1b-7d4e"; running.assignment = "汇总华东区销售额并核对口径与上周一致的差异原因说明"; running.status = "running";
        children.add(done);
        children.add(running);
        assertEquals("1 / 2", DashboardModel.agentSummary(children));
        List<DashboardModel.Badge> badges = DashboardModel.agentBadges(children);
        assertEquals("3f2a9c1b  汇总华东区销售额并核对口径与上周一致…", badges.get(0).text);
        assertEquals("agent-status-running", badges.get(0).styleClass);
        assertEquals("9a07be22  汇总华北区", badges.get(1).text);
        assertEquals("agent-status-done", badges.get(1).styleClass);
        assertTrue(badges.get(0).detail.contains("运行中"));
    }

    @Test public void contextSharesSplitTheEstimateIntoTheSameFourPartsAsTheRingTooltip() throws Exception {
        java.lang.reflect.Constructor<ContextBudget.Estimate> constructor =
                ContextBudget.Estimate.class.getDeclaredConstructor(int.class, int.class, int.class, int.class,
                        int.class, int.class, int.class, int.class, int.class);
        constructor.setAccessible(true);
        // system, skills, summary, history, tools, reasoning, images, args, schema
        ContextBudget.Estimate estimate = constructor.newInstance(3000, 500, 2000, 8000, 3000, 1000, 500, 2000, 4000);
        double[] shares = DashboardModel.contextShares(estimate);
        assertEquals(4, shares.length);
        assertEquals(3000 / (double) 24000, shares[0], 0.0001);            // 系统提示
        assertEquals(1000 / (double) 24000, shares[1], 0.0001);            // 技能与文件 = skills + images
        assertEquals(9000 / (double) 24000, shares[2], 0.0001);            // 工具定义与回执 = schema + args + tools
        assertEquals(11000 / (double) 24000, shares[3], 0.0001);           // 历史与推理 = summary + history + reasoning
        assertEquals(1.0, shares[0] + shares[1] + shares[2] + shares[3], 0.0001);
        assertEquals("与进度环悬停明细同一套分组", 4, com.minion.gui.input.ContextBreakdown.LABELS.length);
        assertArrayEquals(new double[] {0, 0, 0, 0}, DashboardModel.contextShares(null), 0.0001);
        assertArrayEquals(new double[] {0, 0, 0, 0},
                DashboardModel.contextShares(ContextBudget.estimate(new ArrayList<com.minion.core.llm.Message>(), new ArrayList<com.google.gson.JsonObject>())), 0.0001);
    }

    @Test public void usageShareFormattingAndElapsedText() {
        assertEquals(0.394, DashboardModel.contextUsed(50400, 128000), 0.001);
        assertEquals("上限未知时不报比例", 0, DashboardModel.contextUsed(50400, 0), 0.0001);
        assertEquals("不超过 100%", 1.0, DashboardModel.contextUsed(200, 100), 0.0001);
        assertEquals("42 秒", DashboardModel.elapsed(42_300));
        assertEquals("2 分 18 秒", DashboardModel.elapsed(138_000));
        assertEquals("5 分", DashboardModel.elapsed(300_000));
        assertEquals("1 小时 3 分", DashboardModel.elapsed(3_780_000));
        assertEquals("2 小时", DashboardModel.elapsed(7_200_000));
        assertEquals("0 秒", DashboardModel.elapsed(-5));
        assertEquals("39%", DashboardModel.percent(0.394));
        assertEquals("…", DashboardModel.clip("abcdef", 5).substring(5));
    }

    private static com.minion.core.agent.TerminalDecision exit(String code, String reason) {
        com.minion.core.agent.TerminalDecision.End end = new com.minion.core.agent.TerminalDecision.End();
        end.taskId = "task-1"; end.revision = 1; end.turnId = "1"; end.exitCode = code; end.exitReason = reason;
        return com.minion.core.agent.TerminalDecision.resolve(end);
    }

    /** WP21：停下来的状态卡说得出是哪一种；旧会话没有出口记录时还是「已暂停」 */
    @Test public void pausedStatusNamesTheKindOfPauseWhenThereIsAnExitRecord() {
        TaskState state = new TaskState();
        state.status = "paused"; state.pauseReason = "等待用户";
        assertEquals("已暂停", DashboardModel.pausedStatus(state));
        state.terminalDecision = exit("waiting_user", "请提供数据文件路径");
        assertEquals("已暂停：等待用户", DashboardModel.pausedStatus(state));
        state.terminalDecision = exit("no_progress", "无实质进展");
        assertEquals("已暂停：没有进展，已暂停", DashboardModel.pausedStatus(state));
        state.terminalDecision = exit("task_budget", "根任务运行时间达到上限");
        assertEquals("已暂停：额度用尽，已暂停", DashboardModel.pausedStatus(state));
        state.terminalDecision = exit("model_error", "模型请求失败");
        assertEquals("失败", DashboardModel.pausedStatus(state));
        state.terminalDecision = exit("interrupted", "用户主动中断");
        assertEquals("已取消", DashboardModel.pausedStatus(state));
        state.terminalDecision = exit("job_unknown", "外部作业状态未知");
        assertEquals("状态未知", DashboardModel.pausedStatus(state));
    }

    /** WP21 §10.6：面板那一行——已暂停：原因 · 怎么继续（额度）；正在继续：原因（第 n 次）；额度提示；其余为空 */
    @Test public void exitLineExplainsWhyItStoppedAndHowToResume() {
        TaskState state = new TaskState();
        assertEquals("运行中、没有记录：由状态卡表达", "", DashboardModel.exitLine(state, true));
        assertEquals("空闲：空", "", DashboardModel.exitLine(state, false));

        state.status = "paused";
        state.terminalDecision = exit("waiting_user", "等待用户资料/授权/选择：请提供数据文件路径");
        assertEquals("已暂停：请提供数据文件路径 · 怎么继续：等用户补齐所缺的资料 / 权限 / 选择后再继续；不自动发送后续队列，断点已保留",
                DashboardModel.exitLine(state, false));

        state.terminalDecision = exit("task_budget", "根任务运行时间达到上限 2 小时");
        state.terminalDecision.budgetRemaining = "运行时间 2 小时/2 小时、请求 120/400";
        assertTrue(DashboardModel.exitLine(state, false),
                DashboardModel.exitLine(state, false).endsWith(" · 额度 运行时间 2 小时/2 小时、请求 120/400"));

        // 同一份记录、任务又在跑、且是自动续接开的头：说明正在为什么续接、第几次
        state.status = "running"; state.automaticContinuations = 2;
        state.terminalDecision = exit("round_limit", "工具轮数上限（200）已用尽；任务未通过完成验收");
        state.terminalDecision.budgetRemaining = null;
        assertEquals("正在继续：工具轮数上限（200）已用尽；任务未通过完成验收（第 2 次）", DashboardModel.exitLine(state, true));
        // 用户自己发的回合（续接计数为 0）不显示「正在继续」
        state.automaticContinuations = 0;
        assertEquals("", DashboardModel.exitLine(state, true));

        state.terminalDecision = null;
        state.budgetNotice = "请求 330/400、运行时间 1 小时 40 分钟/2 小时";
        assertEquals("额度提示：请求 330/400、运行时间 1 小时 40 分钟/2 小时", DashboardModel.exitLine(state, true));
        state.automaticContinuations = 1;
        state.terminalDecision = exit("round_limit", "工具轮数上限（200）已用尽");
        assertEquals("正在继续：工具轮数上限（200）已用尽（第 1 次） · 额度提示：请求 330/400、运行时间 1 小时 40 分钟/2 小时",
                DashboardModel.exitLine(state, true));

        // 完成的任务不显示暂停那一行；原因和下一步太长时截断
        state.status = "completed"; state.budgetNotice = null; state.terminalDecision = null;
        assertEquals("", DashboardModel.exitLine(state, false));
        state.status = "paused";
        StringBuilder longReason = new StringBuilder();
        for (int i = 0; i < 100; i++) longReason.append("原因");
        state.terminalDecision = exit("no_progress", longReason.toString());
        String line = DashboardModel.exitLine(state, false);
        assertTrue(line, line.startsWith("已暂停：原因原因") && line.contains("… · 怎么继续："));
    }
}
