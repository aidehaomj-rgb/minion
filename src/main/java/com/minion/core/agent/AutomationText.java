package com.minion.core.agent;

import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * 自动化任务和运行记录给人看的几句话（WP14）：状态、下一次触发、当前运行、最近运行。
 * 「自动化」窗口和 Cron 工具的 status / history 都用这里的口径——所有运行面看到的是同一套状态说法。
 * 只读：只看传进来的任务副本，不碰账本。
 */
public final class AutomationText {
    private AutomationText() { }

    /** 定义的现状：运行中 / 等待重试 / 已暂停（原因）/ 停用 / 上次完成 / 等待触发 */
    public static String status(LocalJobs.Job j) {
        if ("dispatched".equals(j.status)) return j.enabled ? "运行中" : "运行中（后续已暂停）";
        // 宿主一时接不了，按退避等重试——定义没停，重试次数用完才会暂停
        if ("retry_wait".equals(j.status)) return j.enabled ? "等待重试" : "等待重试（后续已暂停）";
        if (j.status != null && j.status.startsWith("paused:")) return "已暂停 · " + j.status.substring(7).trim();
        if (!j.enabled) return "停用";
        return "completed".equals(j.status) ? "上次完成" : "等待触发";
    }

    /** 「下一次触发」：账本排好的时刻（{@link LocalJobs.Job#nextFireAt}）。目录变化触发的不排时刻；停用的不显示 */
    public static String nextFire(LocalJobs.Job j) {
        if ("file".equals(j.kind)) return "目录文件变化时（稳定 30 秒后）";
        if (!j.enabled) return "—（已停用）";
        if (j.nextFireAt < 0) return "等不到下一次（时间表里没有这个日期）";
        return j.nextFireAt <= 0 ? "尚未排定（调度器看第一眼时排）" : stamp(j.nextFireAt);
    }

    /** 「当前运行」：进行中的那一条是什么、第几次尝试、卡在哪一步；没有时直说 */
    public static String currentRun(LocalJobs.Job j) {
        AutomationRun run = runOf(j, j.activeRunId);
        if (run == null) return "没有在跑的运行";
        return run.label() + (run.errorSummary == null || run.errorSummary.isEmpty() ? "" : "：" + run.errorSummary);
    }

    /** 最近若干条运行，新的在前，一条一行（行首缩进两格）：什么时候 · 定时 / 手动 · 第几次 · 结局（原因分类）· 摘要 [结果引用]。
     *  只有状态、时间、分类和摘要，不带正文 */
    public static String history(LocalJobs.Job j, int limit) {
        StringBuilder out = new StringBuilder();
        if (j.runs != null) for (int i = j.runs.size() - 1; i >= 0 && limit > 0; i--) {
            AutomationRun run = j.runs.get(i);
            if (run == null) continue;
            limit--;
            if (out.length() > 0) out.append("\n");
            out.append("  ").append(stamp(run.finishedAt > 0 ? run.finishedAt : run.claimedAt > 0 ? run.claimedAt : run.scheduledAt))
                    .append("  ").append(run.label());
            if (run.errorSummary != null && !run.errorSummary.isEmpty()) out.append("：").append(run.errorSummary);
            if (run.resultRef != null && !run.resultRef.isEmpty()) out.append("  [").append(run.resultRef).append("]");
        }
        return out.toString();
    }

    /** 这项任务一共有多少条运行记录 */
    public static int runCount(LocalJobs.Job j) {
        int n = 0;
        if (j.runs != null) for (AutomationRun run : j.runs) if (run != null) n++;
        return n;
    }

    /** 按 runId 在任务的运行记录里找那一条（新的在后，从后面找） */
    public static AutomationRun runOf(LocalJobs.Job j, String runId) {
        if (j.runs == null || runId == null) return null;
        for (int i = j.runs.size() - 1; i >= 0; i--) {
            AutomationRun run = j.runs.get(i);
            if (run != null && runId.equals(run.runId)) return run;
        }
        return null;
    }

    public static String stamp(long at) {
        return at <= 0 ? "—" : new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(at));
    }
}
