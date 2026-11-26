package com.minion.gui;

import com.minion.core.agent.TaskState;
import com.minion.core.agent.TaskState.Evidence;
import com.minion.core.context.ContextBudget;

import java.util.ArrayList;
import java.util.List;

/**
 * 任务面板四个面板的状态区取数（路线图 T13，纯函数、可单测）：指标卡、证据徽章、子 Agent 徽章、上下文构成。
 * 只读会话状态、不做任何变更；所有变更仍归 TaskV2/TodoWrite/TaskStop 与面板里的原按钮。
 */
final class DashboardModel {

    /** 一枚指标卡：名称 + 取值 */
    static final class Metric {
        final String label;
        final String value;
        Metric(String label, String value) { this.label = label; this.value = value; }
    }

    /** 一枚徽章：文字 + 配色类（agent-status-* 既有配色）+ 悬停说明 */
    static final class Badge {
        final String text;
        final String styleClass;
        final String detail;
        Badge(String text, String styleClass, String detail) { this.text = text; this.styleClass = styleClass; this.detail = detail; }
    }

    private DashboardModel() { }

    /** “任务与验收”的指标卡：执行状态、已用时长、自动续接、断点文件、证据 */
    static Metric[] taskMetrics(TaskState state, boolean running, long now) {
        String status = running ? "运行中"
                : state.pauseReason != null || "paused".equals(state.status) ? "已暂停" : "空闲";
        long active = state.activeMillis;
        if (running && state.turnStartedAt > 0 && now > state.turnStartedAt) active += now - state.turnStartedAt;
        int passed = 0;
        List<Evidence> evidence = evidence(state);
        for (Evidence item : evidence) if (item.success) passed++;
        return new Metric[] {
                new Metric("执行状态", status),
                new Metric("已用时长", elapsed(active)),
                new Metric("自动续接", String.valueOf(state.automaticContinuations)),
                new Metric("断点文件", state.checkpointFiles == null ? "0" : String.valueOf(state.checkpointFiles.size())),
                new Metric("证据", passed + " / " + evidence.size()),
        };
    }

    /** 证据徽章：每条证据一枚（工具名 + 成功/失败），最新的在前 */
    static List<Badge> evidenceBadges(TaskState state, int limit) {
        List<Evidence> evidence = evidence(state);
        List<Badge> out = new ArrayList<Badge>();
        for (int i = evidence.size() - 1; i >= 0 && out.size() < limit; i--) {
            Evidence item = evidence.get(i);
            boolean ok = item.success;
            out.add(new Badge((item.tool == null ? "证据" : item.tool) + (ok ? " ✓" : " ✗"),
                    ok ? "agent-status-done" : "agent-status-failed",
                    (item.scope == null ? "" : item.scope + " · ") + firstLine(item.result)));
        }
        return out;
    }

    /** “多 Agent 协同”：运行中 / 总数 */
    static String agentSummary(List<TaskState.Child> children) {
        int running = 0;
        for (TaskState.Child child : children) if ("running".equals(child.status) || "RUNNING".equals(child.status)) running++;
        return running + " / " + children.size();
    }

    /** 每个子 Agent 一枚状态徽章（短 ID + 分工），运行中的在前 */
    static List<Badge> agentBadges(List<TaskState.Child> children) {
        List<Badge> out = new ArrayList<Badge>();
        for (TaskState.Child child : TaskDashboard.runningFirst(children)) {
            String id = child.id == null ? "?" : child.id.substring(0, Math.min(8, child.id.length()));
            out.add(new Badge(id + "  " + clip(child.assignment, 18), TaskDashboard.statusClass(child.status),
                    child.assignment + " · " + TaskStrip.zhStatus(child.status)));
        }
        return out;
    }

    /** 上下文构成：四类各占多少（合计为 0 时全为 0），顺序同 ContextBreakdown.LABELS */
    static double[] contextShares(ContextBudget.Estimate estimate) {
        int[] four = com.minion.gui.input.ContextBreakdown.grouped(estimate);
        long total = 0;
        for (int value : four) total += value;
        double[] out = new double[four.length];
        for (int i = 0; i < four.length; i++) out[i] = total == 0 ? 0 : four[i] / (double) total;
        return out;
    }

    /** 上下文占用比例（0~1；上限未知时为 0） */
    static double contextUsed(long used, long max) {
        return max <= 0 ? 0 : Math.max(0, Math.min(1, used / (double) max));
    }

    /** 时长：42 秒 / 2 分 18 秒 / 1 小时 3 分 */
    static String elapsed(long millis) {
        long total = Math.max(0, millis) / 1000;
        long hours = total / 3600, minutes = (total % 3600) / 60, seconds = total % 60;
        if (hours > 0) return minutes == 0 ? hours + " 小时" : hours + " 小时 " + minutes + " 分";
        if (minutes > 0) return seconds == 0 ? minutes + " 分" : minutes + " 分 " + seconds + " 秒";
        return seconds + " 秒";
    }

    static String percent(double share) {
        return Math.round(share * 100) + "%";
    }

    private static List<Evidence> evidence(TaskState state) {
        synchronized (state) {
            return state.evidence == null ? new ArrayList<Evidence>() : new ArrayList<Evidence>(state.evidence);
        }
    }

    private static String firstLine(String text) {
        if (text == null) return "";
        int end = text.indexOf('\n');
        return clip(end < 0 ? text : text.substring(0, end), 80);
    }

    static String clip(String text, int max) {
        if (text == null) return "";
        String line = text.replace('\n', ' ').replace('\r', ' ');
        return line.length() <= max ? line : line.substring(0, max) + "…";
    }
}
