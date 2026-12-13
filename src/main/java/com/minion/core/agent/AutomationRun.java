package com.minion.core.agent;

/**
 * 一次自动化运行（WP14 §7.2）。和任务定义一起存在同一份 jobs.json 的同一个原子快照里——定义和运行记录不会一个新一个旧。
 *
 * <p>只记状态、时间、计数和一句摘要：不记提示词正文、模型输出、秘密和完整的异常堆栈。
 *
 * <p>派发状态（{@link #dispatchState}）和执行状态（{@link #executionState}）分开：一次运行可能根本没交给执行
 * （认领之后宿主没接受、或程序在派发前退出），这时执行状态始终是 not_started，不能写成成功或失败。
 */
public final class AutomationRun {
    // ---- 触发方式 ----
    /** 按时间表到点 */
    public static final String SCHEDULE = "schedule";
    /** 用户点「立即运行」 */
    public static final String MANUAL = "manual";
    // ---- 派发状态 ----
    public static final String CLAIMED = "claimed", DISPATCHING = "dispatching", ADMITTED = "admitted", RETRY_WAIT = "retry_wait",
            COMPLETED = "completed", FAILED = "failed", CANCELLED = "cancelled", SKIPPED = "skipped", UNKNOWN = "unknown";
    // ---- 执行状态 ----
    public static final String NOT_STARTED = "not_started", RUNNING = "running", SUCCEEDED = "succeeded";
    // ---- 失败分类（WP14 §7.5） ----
    /** 瞬时派发故障：没有可加载的宿主、串行队列暂时不可用、接受之前的运行时失败——会按退避重试 */
    public static final String TRANSIENT_DISPATCH = "transient_dispatch";
    /** 定义本身有问题：Cron 非法、模型指纹不符、授权封条失效、交付目录越界——停用，不重试 */
    public static final String PERMANENT_DEFINITION = "permanent_definition";
    /** 已经进入 Agent 之后失败——不自动重放 */
    public static final String EXECUTION_FAILED = "execution_failed";
    /** 用户停止 */
    public static final String USER_CANCELLED = "cancelled";
    /** 程序在结算之前退出（崩溃、被杀）：没交给执行的记 skipped，交给执行了的记 unknown */
    public static final String ABANDONED = "abandoned";
    /** 回执绑不上运行、或者宿主派发时出错、接没接下无法确认——禁止自动重试，等人工核对 */
    public static final String UNCONFIRMED = "unconfirmed";
    /** 到点了却没能在宽限时间内派发（宿主一直忙、机器休眠）——不补跑 */
    public static final String MISSED = "misfire";

    /** 摘要最多留这么多字 */
    public static final int MAX_SUMMARY = 300;

    public String runId;
    public String jobId;
    /** 认领时的定义版本：定义之后被改过，这次运行的结果只进历史，不改新定义 */
    public int definitionVersion;
    /** schedule / manual；重试沿用同一个 runId，只把 attempt 加一 */
    public String trigger;
    /** 这一次本该在什么时候跑（到点的那个时刻；手动运行就是点下去的时刻） */
    public long scheduledAt;
    /** 第几次尝试：从 1 起 */
    public int attempt;
    /** 认领它的那个调度器实例（{@link LocalJobs#ownerEpoch()}）；别的实例的回执不认 */
    public String ownerEpoch;
    public long claimedAt;
    /** 最近一次「还在跑」的心跳；长时间任务靠它证明活着，不靠一个固定的认领超时 */
    public long heartbeatAt;
    public String dispatchState = CLAIMED;
    public String executionState = NOT_STARTED;
    public String sessionId;
    public long dispatchGeneration;
    public long startedAt, finishedAt;
    public String failureKind;
    public String errorSummary;
    /** 结果引用：这一轮的出口记录（terminal_state / reason_code），不是正文 */
    public String resultRef;

    /** 派发状态到了终态：不会再变，迟到的回执不改它 */
    public static boolean terminal(String state) {
        return COMPLETED.equals(state) || FAILED.equals(state) || CANCELLED.equals(state)
                || SKIPPED.equals(state) || UNKNOWN.equals(state);
    }

    public boolean terminal() { return terminal(dispatchState); }

    /** 给人看的一句：触发方式 · 第几次 · 状态（原因） */
    public String label() {
        StringBuilder out = new StringBuilder(MANUAL.equals(trigger) ? "手动" : "定时");
        if (attempt > 1) out.append(" · 第 ").append(attempt).append(" 次");
        out.append(" · ").append(stateLabel());
        if (failureKind != null && !failureKind.isEmpty()) out.append("（").append(kindLabel(failureKind)).append("）");
        return out.toString();
    }

    public String stateLabel() {
        if (CLAIMED.equals(dispatchState) || DISPATCHING.equals(dispatchState)) return "正在派发";
        if (RETRY_WAIT.equals(dispatchState)) return "等待重试";
        if (ADMITTED.equals(dispatchState)) return RUNNING.equals(executionState) ? "运行中" : "排队中";
        if (COMPLETED.equals(dispatchState)) return "完成";
        if (FAILED.equals(dispatchState)) return "失败";
        if (CANCELLED.equals(dispatchState)) return "已取消";
        if (SKIPPED.equals(dispatchState)) return "已跳过";
        if (UNKNOWN.equals(dispatchState)) return "结果未知";
        return String.valueOf(dispatchState);
    }

    public static String kindLabel(String kind) {
        if (kind == null || kind.isEmpty()) return "";
        if (TRANSIENT_DISPATCH.equals(kind)) return "没能派发";
        if (PERMANENT_DEFINITION.equals(kind)) return "任务定义有问题";
        if (EXECUTION_FAILED.equals(kind)) return "执行失败";
        if (USER_CANCELLED.equals(kind)) return "用户停止";
        if (ABANDONED.equals(kind)) return "程序中断";
        if (UNCONFIRMED.equals(kind)) return "无法确认";
        if (MISSED.equals(kind)) return "错过触发";
        return kind;
    }

    public static String triggerLabel(String trigger) { return MANUAL.equals(trigger) ? "手动" : "定时"; }
}
