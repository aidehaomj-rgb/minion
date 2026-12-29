package com.minion.core.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * v2.4 §10.6/§10.7 任务面板共用可视化模型（只读快照）：TodoWrite 待办、TaskV2 子任务
 * （状态/负责人/依赖/验收）与后台任务（shell/agent/monitor；实时输出尾部）合并为统一行。
 * 面板不得直接修改任务账本——所有变更经 TaskV2/TodoWrite/TaskStop 工具与串行事务提交，
 * 本模型只做展示投影。/tasks 文本渲染与 GUI 面板共用。
 *
 * <p>WP20：清单行带稳定 id、三态与 {@link #outcome}（取代 isDone）；「完成数」只数 OUTCOME_COMPLETED，
 * 待复核、失败、取消、未知、已过期都不算，也不混进后台进程；被新修订取代的上一版项单列，不计完成率。
 */
public final class TaskBoardModel {

    public static final String KIND_TODO = "todo";
    public static final String KIND_TASK = "task";
    public static final String KIND_BACKGROUND = "background";

    // ==================== WP20 §9.5：状态投影 ====================
    // outcome 取代含义混乱的 isDone：「完成」只给真正做完的；待复核、失败、取消、未知都不计入完成数
    /** 已完成 / 已复核 / 已验证（按各自契约） */
    public static final String OUTCOME_COMPLETED = "completed";
    /** 子 Agent 已返回或已合并，但还要主 Agent 复核 / 联合验证：不算完成，仍然是在办的事 */
    public static final String OUTCOME_NEEDS_REVIEW = "needs_review";
    /** 待办 / 排队 */
    public static final String OUTCOME_PENDING = "pending";
    /** 进行中（含核验、重试） */
    public static final String OUTCOME_IN_PROGRESS = "in_progress";
    /** 被阻塞或在等用户 / 外部：在办，但暂停等待 */
    public static final String OUTCOME_WAITING = "waiting";
    /** 失败、超时、失败或中断：没完成，也不再推进 */
    public static final String OUTCOME_FAILED = "failed";
    /** 已取消：不计成功 */
    public static final String OUTCOME_CANCELLED = "cancelled";
    /** 状态未知 / 中断待核对：不算完成，也不算在跑，需要人工核对 */
    public static final String OUTCOME_UNKNOWN = "unknown";
    /** 被新修订取代：只是历史 */
    public static final String OUTCOME_SUPERSEDED = "superseded";

    /** 单行（三类共用字段；不适用的为 null/空） */
    public static final class BoardRow {
        public final String kind;
        public final String id;           // todo: 清单项的稳定 id / task: 子任务 id / 后台: jobId
        public final String title;        // todo 内容 / 子任务 assignment / 后台命令描述
        public final String owner;        // 子任务 mode（worker/reviewer 等）
        /** todo: pending / in_progress / completed / superseded；task: Child.status；后台: JobRecord.status */
        public final String status;
        public final String acceptance;   // 子任务验收（result/stopDecision 摘要）
        public final String recentOutput; // 后台任务输出尾部（≤240 字符，无则空）
        public final Integer exitCode;    // 后台任务退出码（未结束 null）
        /** WP20 §9.5 的状态投影（见上面的 OUTCOME_*）；完成率只数 OUTCOME_COMPLETED */
        public final String outcome;
        /** todo：这一项登记时所属的任务修订；其它行为 0 */
        public final long revision;
        /** todo：进行中时的说法、优先级 */
        public final String activeForm;
        public final String priority;
        /** todo：被新修订取代的上一版项（只供查看，不计完成率，也不是欠账） */
        public final boolean superseded;

        BoardRow(String kind, String id, String title, String owner, String status,
                String acceptance, String recentOutput, Integer exitCode) {
            this(kind, id, title, owner, status, acceptance, recentOutput, exitCode,
                    outcome(kind, status, exitCode), 0L, "", "", false);
        }

        BoardRow(String kind, String id, String title, String owner, String status,
                 String acceptance, String recentOutput, Integer exitCode,
                 String outcome, long revision, String activeForm, String priority, boolean superseded) {
            this.kind = kind;
            this.id = id;
            this.title = title;
            this.owner = owner;
            this.status = status;
            this.acceptance = acceptance;
            this.recentOutput = recentOutput;
            this.exitCode = exitCode;
            this.outcome = outcome;
            this.revision = revision;
            this.activeForm = activeForm == null ? "" : activeForm;
            this.priority = priority == null ? "" : priority;
            this.superseded = superseded;
        }
    }

    /**
     * 状态投影（WP20 §9.5 的表）。没见过的状态一律算 unknown：不算完成、也不算在跑——宁可多让人看一眼，
     * 也不把不认识的东西报成完成。todo 行兼容旧快照里的中文状态（待办 / 进行中 / 完成）。
     */
    public static String outcome(String kind, String status) {
        String s = status == null ? "" : status;
        if (KIND_TODO.equals(kind)) {
            if (TodoList.COMPLETED.equals(s) || "完成".equals(s)) return OUTCOME_COMPLETED;
            if (TodoList.IN_PROGRESS.equals(s) || "进行中".equals(s)) return OUTCOME_IN_PROGRESS;
            if (OUTCOME_SUPERSEDED.equals(s)) return OUTCOME_SUPERSEDED;
            return OUTCOME_PENDING;
        }
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        if (KIND_BACKGROUND.equals(kind)) {
            if ("completed".equals(lower)) return OUTCOME_COMPLETED;
            if ("failed".equals(lower)) return OUTCOME_FAILED;
            if ("cancelled".equals(lower)) return OUTCOME_CANCELLED;
            if ("running".equals(lower) || "queued".equals(lower) || "verifying".equals(lower)) return OUTCOME_IN_PROGRESS;
            if ("waiting_user".equals(lower) || "waiting_external".equals(lower)) return OUTCOME_WAITING;
            return OUTCOME_UNKNOWN;   // unknown 以及没见过的
        }
        if ("completed".equals(lower) || "reviewed".equals(lower) || "validated".equals(lower)) return OUTCOME_COMPLETED;
        if ("returned_needs_review".equals(lower) || "partial_needs_review".equals(lower) || "merged_needs_validation".equals(lower)) return OUTCOME_NEEDS_REVIEW;
        if ("pending".equals(lower) || "queued".equals(lower)) return OUTCOME_PENDING;
        if ("running".equals(lower) || "verifying".equals(lower) || "retrying".equals(lower)) return OUTCOME_IN_PROGRESS;
        if ("blocked".equals(lower) || "paused".equals(lower) || "waiting_user".equals(lower)
                || "waiting_external".equals(lower)) return OUTCOME_WAITING;
        if ("failed".equals(lower) || "timed_out".equals(lower) || "failed_or_interrupted".equals(lower)
                || "failed_needs_review".equals(lower) || "merge_failed_needs_review".equals(lower)
                || "apply_failed_needs_review".equals(lower)) return OUTCOME_FAILED;
        if ("cancelled".equals(lower)) return OUTCOME_CANCELLED;
        if (OUTCOME_SUPERSEDED.equals(lower)) return OUTCOME_SUPERSEDED;
        return OUTCOME_UNKNOWN;   // unknown、interrupted_needs_review 以及没见过的
    }

    /** 清单的对账状态（current / pending_guidance / required）；没有清单时是 current */
    public static String reconciliation(Session session) {
        return session == null || session.todos == null ? TodoList.CURRENT : session.todos.reconciliationState();
    }

    /** 后台进程带上退出码就是结束了（账本里退出码和终态一起写；旧快照可能只有退出码）：0 算成功，非 0 算失败 */
    public static String outcome(String kind, String status, Integer exitCode) {
        String projected = outcome(kind, status);
        if (KIND_BACKGROUND.equals(kind) && exitCode != null
                && !OUTCOME_COMPLETED.equals(projected) && !OUTCOME_FAILED.equals(projected)
                && !OUTCOME_CANCELLED.equals(projected))
            return exitCode.intValue() == 0 ? OUTCOME_COMPLETED : OUTCOME_FAILED;
        return projected;
    }

    /** 清单版本（TodoRead、/tasks、SDK 事件、界面核对同一个数用的就是它） */
    public static long listVersion(Session session) {
        return session == null || session.todos == null ? 0L : session.todos.listVersion();
    }

    /**
     * 清单行：当前修订的项（稳定 id）。清单「待确认 / 待重规划」时，被取代的上一版项跟在后面、标 superseded——
     * 只供查看，不计完成率。两次取数放在同一把锁里，界面拿到的才是同一份清单。
     */
    static void addTodoRows(Session session, List<BoardRow> rows) {
        if (session == null || session.todos == null) return;
        synchronized (session.todos) {
            for (TodoList.TodoItem item : session.todos.currentItems())
                rows.add(todoRow(item, item.status, false));
            for (TodoList.TodoItem item : session.todos.retiredItems())
                rows.add(todoRow(item, OUTCOME_SUPERSEDED, true));
        }
    }

    private static BoardRow todoRow(TodoList.TodoItem item, String status, boolean superseded) {
        return new BoardRow(KIND_TODO, item.id, item.content(), "", status, "", "", null,
                outcome(KIND_TODO, status), item.revision,
                superseded ? "" : item.activeForm, superseded ? "" : item.priority, superseded);
    }

    /** 只读快照（后台注册表可空=无后台任务段） */
    public static List<BoardRow> snapshot(Session session, RuntimeJobRegistry jobs) {
        List<BoardRow> rows = new ArrayList<BoardRow>();
        if (session == null) return rows;
        // 任务清单（与 TaskV2 同一可视化面）
        addTodoRows(session, rows);
        // TaskV2 子任务（状态/负责人/依赖/验收）
        TaskState state = session.taskState;
        if (state != null) synchronized (state) {
            for (TaskState.Child child : state.children) {
                String acceptance = child.result == null || child.result.isEmpty()
                        ? (child.stopDecision == null ? "" : child.stopDecision.reason)
                        : child.result;
                rows.add(new BoardRow(KIND_TASK, child.id,
                        child.assignment == null ? "" : child.assignment,
                        child.mode == null ? "" : child.mode,
                        child.status == null ? "" : child.status,
                        clip(acceptance, 120), "", null));
            }
        }
        // 后台任务（ProcessTool 唯一真源的账本；输出尾部只读）
        if (jobs != null) {
            for (RuntimeJobRegistry.JobRecord job : jobs.list()) {
                String tail = outputTail(job.resultPath);
                rows.add(new BoardRow(KIND_BACKGROUND, job.jobId,
                        job.description == null ? job.kind : job.description,
                        job.kind == null ? "" : job.kind,
                        String.valueOf(job.status), "",
                        tail, job.exitCode));
            }
        }
        return rows;
    }

    /** 当前化快照（I1，任务条专用）：todos 全量 + 可见子任务（running 排前）+ 未结束后台。
     *  历史修订已结束子agent与已结束后台不入条；全量账本仍走 snapshot()（面板//tasks 共用）。 */
    public static List<BoardRow> currentSnapshot(Session session, RuntimeJobRegistry jobs) {
        List<BoardRow> rows = new ArrayList<BoardRow>();
        if (session == null) return rows;
        addTodoRows(session, rows);
        TaskState state = session.taskState;
        if (state != null) {
            List<TaskState.Child> visible = state.childRows(64);
            List<TaskState.Child> ordered = new ArrayList<TaskState.Child>();
            for (TaskState.Child c : visible) if ("running".equals(c.status)) ordered.add(c);
            for (TaskState.Child c : visible) if (!"running".equals(c.status)) ordered.add(c);
            for (TaskState.Child child : ordered) {
                String acceptance = child.result == null || child.result.isEmpty()
                        ? (child.stopDecision == null ? "" : child.stopDecision.reason)
                        : child.result;
                rows.add(new BoardRow(KIND_TASK, child.id,
                        child.assignment == null ? "" : child.assignment,
                        child.mode == null ? "" : child.mode,
                        child.status == null ? "" : child.status,
                        clip(acceptance, 120), "", null));
            }
        }
        if (jobs != null) {
            for (RuntimeJobRegistry.JobRecord job : jobs.list()) {
                if (job.status != null && job.status.settled()) continue;
                String tail = outputTail(job.resultPath);
                rows.add(new BoardRow(KIND_BACKGROUND, job.jobId,
                        job.description == null ? job.kind : job.description,
                        job.kind == null ? "" : job.kind,
                        String.valueOf(job.status), "",
                        tail, job.exitCode));
            }
        }
        return rows;
    }

    /** /tasks 文本渲染（GUI 面板与命令共用口径）。清单段与 TodoRead、SDK 事件读的是同一份清单：带上清单版本，方便对照。 */
    public static String render(List<BoardRow> rows) {
        return render(rows, TodoList.CURRENT, 0L);
    }

    /** 同上，带对账状态与清单版本（WP20 §9.4.8）：待确认 / 待重规划时在清单段开头说明，被取代的上一版项标「已过期」 */
    public static String render(List<BoardRow> rows, String reconciliationState, long listVersion) {
        StringBuilder sb = new StringBuilder("任务面板（待办/子任务/后台）");
        boolean anyTodo = false, anyTask = false, anyBg = false, anyRetired = false;
        for (BoardRow r : rows) {
            if (KIND_TODO.equals(r.kind)) {
                if (r.superseded) anyRetired = true; else anyTodo = true;
            }
            else if (KIND_TASK.equals(r.kind)) anyTask = true;
            else anyBg = true;
        }
        String state = reconciliationState == null ? TodoList.CURRENT : reconciliationState;
        boolean pending = TodoList.PENDING_GUIDANCE.equals(state), required = TodoList.REQUIRED.equals(state);
        if (anyTodo || anyRetired) {
            sb.append("\n[任务清单 TodoWrite");
            if (listVersion > 0) sb.append(" · 清单版本 ").append(listVersion);
            sb.append(']');
            if (pending) sb.append("\n  （用户刚补充了要求，清单还没按补充调整——下面仍是当前计划）");
            if (required) sb.append("\n  （待重规划：用户补充把任务推进到新修订，上一版清单已作废，只供参考，不再是欠账）");
            for (BoardRow r : rows) {
                if (!KIND_TODO.equals(r.kind)) continue;
                String mark = r.superseded ? "▨" : OUTCOME_COMPLETED.equals(r.outcome) ? "☑"
                        : OUTCOME_IN_PROGRESS.equals(r.outcome) ? "◐" : "☐";
                sb.append("\n  ").append(mark).append(' ').append(r.title);
                if (r.superseded) sb.append("（已过期）");
                else if (!r.activeForm.isEmpty() && OUTCOME_IN_PROGRESS.equals(r.outcome)) sb.append("（进行中：").append(r.activeForm).append('）');
            }
        } else if (pending || required) {
            sb.append("\n[任务清单 TodoWrite]");
            sb.append(pending ? "\n  （用户刚补充了要求，目前没有清单项）" : "\n  （待重规划：用户补充把任务推进到新修订，目前没有清单项）");
        }
        if (anyTask) {
            sb.append("\n[子任务 TaskV2]");
            for (BoardRow r : rows)
                if (KIND_TASK.equals(r.kind))
                    sb.append(String.format("%n  %s [%s·%s] %s%s", r.id, r.status, r.owner,
                            clip(r.title, 80),
                            r.acceptance.isEmpty() ? "" : " → " + r.acceptance));
        }
        if (anyBg) {
            sb.append("\n[后台任务 /tasks]");
            for (BoardRow r : rows)
                if (KIND_BACKGROUND.equals(r.kind))
                    sb.append(String.format("%n  %s [%s]%s %s", r.id, r.status,
                            r.exitCode == null ? "" : " exit=" + r.exitCode,
                            r.recentOutput.isEmpty() ? clip(r.title, 60)
                                    : clip(r.recentOutput, 120)));
        }
        if (!anyTodo && !anyRetired && !anyTask && !anyBg && !pending && !required) sb.append("\n（空）");
        return sb.toString();
    }

    /** 后台输出尾部（≤240 字符；无文件/读失败=空；只读不改账本） */
    static String outputTail(String resultPath) {
        if (resultPath == null || resultPath.trim().isEmpty()) return "";
        try {
            Path file = Paths.get(resultPath);
            if (!Files.isRegularFile(file)) return "";
            long size = Files.size(file);
            long skip = Math.max(0, size - 2048);   // 只读尾部 2KB
            java.io.InputStream in = Files.newInputStream(file);
            try {
                long skipped = 0;
                while (skipped < skip) {
                    long n = in.skip(skip - skipped);
                    if (n <= 0) break;
                    skipped += n;
                }
                byte[] buf = new byte[2048];
                int read = 0, n;
                while (read < buf.length && (n = in.read(buf, read, buf.length - read)) != -1)
                    read += n;
                String text = new String(buf, 0, read, StandardCharsets.UTF_8).trim();
                // 保留末端（最新输出）：超长取最后 240 字符
                if (text.length() <= 240) return text.replace('\n', ' ').replace('\r', ' ');
                return "…" + text.substring(text.length() - 240)
                        .replace('\n', ' ').replace('\r', ' ');
            } finally {
                in.close();
            }
        } catch (IOException unreadable) {
            return "";
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String oneLine = s.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }

    private TaskBoardModel() { }
}
