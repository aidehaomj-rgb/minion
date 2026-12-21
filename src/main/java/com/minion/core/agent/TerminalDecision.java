package com.minion.core.agent;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 根回合每一次退出的统一出口记录（WP21 §10.2）。
 *
 * <p>以前「这一轮算不算成功」只有 {@code lastTurnSucceeded} 一个布尔值，各个出口各写各的；暂停的原因只有退出码
 * （{@code TaskState.pauseCode}），「等用户」「核验器没给出结论」「无进展」「额度用尽」在界面和通知里都只是「已暂停」。
 * 现在每一轮怎么结束，都归成这一份记录：
 * <ul>
 *   <li>{@link #terminalState}：completed / waiting_user / paused_budget / paused_no_progress / blocked / review_unknown /
 *       failed / cancelled / unknown。只有 completed 算成功；waiting_user 不是失败，paused 不冒充完成。</li>
 *   <li>{@link #reasonCode}：机器可读的原因（退出码，再细分一层，比如 waiting_user 是缺资料、缺权限还是要用户选择）。</li>
 *   <li>{@link #resumePolicy}：none / automatic / manual / user_required——能不能自动续接，由谁续。</li>
 *   <li>{@link #nextAction}：下一步做什么（给人看的一句话）。</li>
 * </ul>
 * 界面任务面板、SDK 的 result 帧、Hook 负载、自动化账本都从这一份记录投影；{@code lastTurnSucceeded} 保留兼容，
 * 但它的值由 {@link #terminalState} 推导（{@link #completed()}），不再各路径独立赋值。
 *
 * <p>记录随任务状态落盘。旧会话文件里没有：{@link TaskState#terminalDecision()} 按旧的 status / pauseCode 现推一份。
 * 这个类只做分类和投影，不改任何裁决：怎么结束仍然由主循环和完成门禁决定。
 */
public final class TerminalDecision {

    public static final String COMPLETED = "completed", WAITING_USER = "waiting_user", PAUSED_BUDGET = "paused_budget",
            PAUSED_NO_PROGRESS = "paused_no_progress", BLOCKED = "blocked", REVIEW_UNKNOWN = "review_unknown",
            FAILED = "failed", CANCELLED = "cancelled", UNKNOWN = "unknown";
    public static final String RESUME_NONE = "none", RESUME_AUTOMATIC = "automatic", RESUME_MANUAL = "manual",
            RESUME_USER_REQUIRED = "user_required";

    public static final int MAX_TEXT = 600, MAX_REFS = 16;

    // ==================== 字段（开发说明 §10.2 的 TerminalDecision） ====================

    public String taskId;
    public long revision;
    public String turnId;
    public String terminalState;
    public String reasonCode;
    public String reason;
    /** 完成门禁快照的版本（StopGate 的 version）；这一轮没有经过门禁时为空 */
    public String snapshotVersion;
    public List<String> evidenceRefs = new ArrayList<String>();
    /** 挡住完成的原因（门禁的 blocking，一条一个）；没有被挡时为空 */
    public List<String> blockingRefs = new ArrayList<String>();
    public String nextAction;
    public String resumePolicy;
    /** 最后一个判定的来源（local_evidence / reviewer / normal_answer / …） */
    public String decisionSource;
    /** 进展版本：证据版本 / 任务修订 / 本回合续接次数（见 ProgressFact）；没有为空 */
    public String progressVersion;
    /** 本回合每一次续接的原因分类和次数（「新证据 2、无新事实 1」）：看得出哪些续跑是白跑的 */
    public String continueReasons = "";
    public int hookContinuationCount;
    public long createdAt;
    /** 收尾时这份记录落盘的时刻（落盘之前写上，盘上那一行自己就带着；落盘失败、或者没有配置会话库时为空） */
    public Long persistedAt;
    /** 这一轮是不是被用户停止的 */
    public boolean interrupted;
    /** 兼容：这一轮的退出码（写进 {@code TaskState.pauseCode} 的那一个）；完成时为空 */
    public String exitCode;
    /** 最后一次门禁判定的「无进展」计数 */
    public int noProgress;
    /** 退出那一刻根任务额度的剩余情况（墙钟 / 请求 / token）；不带额度的循环为空 */
    public String budgetRemaining;

    // ==================== 怎么结束的（输入） ====================

    /** 一轮结束时的原始事实。{@link #resolve} 只看这里，不看主循环的局部变量。 */
    public static final class End {
        public String taskId;
        public long revision;
        public String turnId;
        /** 退出码（原有口径）；门禁放行而正常完成时为空 */
        public String exitCode, exitReason;
        /** 门禁放行、Hook 和补充检查都过了的那个判定；只有正常完成时非空 */
        public StopGate.Decision approved;
        /** 这一轮最后一次门禁判定（没经过门禁的出口为空） */
        public StopGate.Decision lastDecision;
        public boolean interrupted;
        /** round_limit 出口：此刻自动续接的条件成不成立（TaskState.canAutomaticallyContinue） */
        public boolean autoResumeAllowed;
        public String progressVersion, budgetRemaining, continueReasons;
        public int hookContinuationCount;
    }

    // ==================== 分类 ====================

    /** 把一轮怎么结束的事实归一成出口记录。不改任何状态。 */
    public static TerminalDecision resolve(End end) {
        TerminalDecision d = new TerminalDecision();
        d.createdAt = System.currentTimeMillis();
        if (end == null) {
            d.terminalState = UNKNOWN;
            d.reasonCode = "unclassified";
            d.reason = "没有这一轮的出口信息";
            exit(d, RESUME_MANUAL, "人工核对会话记录后再决定怎么继续");
            return d;
        }
        d.taskId = end.taskId;
        d.revision = end.revision;
        d.turnId = end.turnId;
        d.exitCode = end.exitCode;
        d.interrupted = end.interrupted;
        d.progressVersion = end.progressVersion;
        d.continueReasons = end.continueReasons == null ? "" : end.continueReasons;
        d.budgetRemaining = end.budgetRemaining;
        d.hookContinuationCount = end.hookContinuationCount;
        StopGate.Decision last = end.lastDecision;
        if (last != null) {
            d.snapshotVersion = last.version;
            d.decisionSource = last.source;
            d.noProgress = last.noProgress;
            refs(d.evidenceRefs, last.evidence);
        }
        String code = end.exitCode;
        if (code == null) {
            StopGate.Decision approved = end.approved;
            if (approved != null && "completed".equals(approved.status)) {
                d.terminalState = COMPLETED;
                d.decisionSource = approved.source;
                d.snapshotVersion = approved.version;
                d.evidenceRefs.clear();
                refs(d.evidenceRefs, approved.evidence);
                d.reasonCode = completedCode(approved.source);
                d.reason = clip(approved.reason);
                d.resumePolicy = RESUME_NONE;
                d.nextAction = "任务已完成，不续跑；队列里的后续输入按既有规则推进";
                return d;
            }
            code = "unclassified";
        }
        // 收尾时加的固定前缀不带进记录：记录里已经有状态和原因码，各处投影（面板、通知、SDK、Hook）不再重复一遍
        String why = stripExitPrefix(clip(end.exitReason != null && !end.exitReason.trim().isEmpty() ? end.exitReason
                : last != null && last.reason != null ? last.reason : ""));
        d.reason = why;
        String lower = why.toLowerCase(Locale.ROOT);
        if ("waiting_user".equals(code)) {
            d.terminalState = WAITING_USER;
            d.decisionSource = source(last, "local_user_dependency");
            d.reasonCode = waitingUserCode(last, end.exitReason);
            // 门禁要等用户时，挡住完成的就是那条原因；本地判定没有 blocking 文本
            splitRefs(d.blockingRefs, last == null ? null : last.reason);
            exit(d, RESUME_USER_REQUIRED, "等用户补齐所缺的资料 / 权限 / 选择后再继续；不自动发送后续队列，断点已保留");
        } else if ("review_unknown".equals(code)) {
            d.terminalState = REVIEW_UNKNOWN;
            d.decisionSource = source(last, "reviewer");
            d.reasonCode = last != null && last.recoverableReviewFailure ? "malformed"
                    : last != null && last.reviewUnavailable ? "unavailable"
                    : lower.contains("不匹配") ? "snapshot_expired" : "unconfirmed";
            exit(d, RESUME_MANUAL, "重新核验交付：只核对已有产物和证据，不重放已成功的操作；需要时人工确认");
        } else if ("no_progress".equals(code)) {
            d.terminalState = PAUSED_NO_PROGRESS;
            d.decisionSource = source(last, "local_block");
            String src = d.decisionSource;
            d.reasonCode = "unchanged_review".equals(src) || "reviewer".equals(src) ? "repeated_review"
                    : "local_block".equals(src) ? "blocked_repeat" : "repeated_continue";
            splitRefs(d.blockingRefs, last == null ? null : last.reason);
            exit(d, RESUME_MANUAL, "自动续接已停：人工检查卡在哪里，再发消息指明下一步；断点已保留，未标记为完成");
        } else if ("stop_hook".equals(code)) {
            d.terminalState = PAUSED_NO_PROGRESS;
            d.decisionSource = "stop_hook";
            d.reasonCode = "repeated_hook";
            exit(d, RESUME_MANUAL, "检查 Stop Hook 为什么一直阻断，或发消息说明还缺什么；断点已保留，未标记为完成");
        } else if ("hook_failed".equals(code)) {
            d.terminalState = FAILED;
            d.decisionSource = "completion_hook";
            d.reasonCode = "hook_failed";
            exit(d, RESUME_MANUAL, "检查 before_complete Hook；修好后发消息继续，不要重放已成功的操作");
        } else if ("round_limit".equals(code)) {
            d.terminalState = PAUSED_BUDGET;
            d.reasonCode = "round_limit";
            exit(d, end.autoResumeAllowed ? RESUME_AUTOMATIC : RESUME_MANUAL, end.autoResumeAllowed
                    ? "从同一修订自动续接：任务、清单、证据都保留，不重建任务、不重放用户指令"
                    : "自动续接预算已用尽：检查断点后发一条消息继续；任务、清单、证据都保留");
        } else if ("task_budget".equals(code)) {
            d.terminalState = PAUSED_BUDGET;
            d.reasonCode = lower.contains("运行时间") ? "wall" : lower.contains("请求数") ? "requests"
                    : lower.contains("token") ? "token" : "task_budget";
            exit(d, RESUME_MANUAL, "发一条新消息即可从断点继续（额度随新消息重开）；清单、证据、修订都保留，未标记为完成");
        } else if ("interrupted".equals(code)) {
            d.terminalState = CANCELLED;
            d.reasonCode = "user_stop";
            d.interrupted = true;
            exit(d, RESUME_MANUAL, "用户停止：不自动恢复。继续前先核对可能已经执行的工具副作用");
        } else if ("job_unknown".equals(code)) {
            d.terminalState = UNKNOWN;
            d.reasonCode = "side_effect_unknown";
            exit(d, RESUME_MANUAL, "不自动重放：用只读方式核对实际副作用，再用 AgentControl verify_step 登记结论");
        } else if ("control_loop".equals(code) || "tool_loop".equals(code) || "repetition".equals(code) || "output_length".equals(code)
                || "model_silent".equals(code)) {
            d.terminalState = PAUSED_NO_PROGRESS;
            d.reasonCode = "model_silent".equals(code) ? "empty_output" : code;
            exit(d, RESUME_MANUAL, "自动续接已停：人工看一眼对话，再发消息指明下一步；断点已保留，未标记为完成");
        } else if ("model_error".equals(code) || "content_filter".equals(code) || "stream_incomplete".equals(code)
                || "malformed_tool".equals(code) || "exception".equals(code)) {
            d.terminalState = FAILED;
            d.reasonCode = code;
            exit(d, RESUME_MANUAL, "没有标记为完成。排除故障后发消息继续；继续前先核对可能已经执行的工具副作用");
        } else if ("restart".equals(code)) {
            d.terminalState = UNKNOWN;
            d.reasonCode = "crash";
            exit(d, RESUME_MANUAL, "程序在任务进行中退出：先核对最后一次工具调用的副作用，再从断点继续；不自动重放");
        } else if ("prompt_blocked".equals(code)) {
            d.terminalState = BLOCKED;
            d.reasonCode = "prompt_blocked";
            exit(d, RESUME_MANUAL, "本轮输入被 UserPromptSubmit Hook 拦下，没有执行；处理后重新发送");
        } else if ("journal_failed".equals(code) || "journal_error".equals(code)) {
            // journal_error 是用户自己的消息没写进日志（pauseCode 的原有拼写）；journal_failed 是排空补充时没写进
            d.terminalState = FAILED;
            d.reasonCode = "journal_failed";
            exit(d, RESUME_MANUAL, "用户输入没能安全记入日志，本轮没有发请求；排除写入故障后重新发送");
        } else {
            d.terminalState = UNKNOWN;
            d.reasonCode = code == null ? "unclassified" : code;
            exit(d, RESUME_MANUAL, "人工核对会话记录后再决定怎么继续；不自动重放");
        }
        return d;
    }

    /** 旧会话文件没有出口记录：按旧的 status / pauseCode / pauseReason 现推一份（只读，不写回） */
    public static TerminalDecision legacy(TaskState state) {
        if (state == null) return resolve(null);
        synchronized (state) {
            End end = new End();
            end.taskId = state.id;
            end.revision = state.revision();
            end.turnId = Long.toString(state.turnStartedAt);
            if ("running".equals(state.status)) return null;      // 还在跑，没有出口
            if ("completed".equals(state.status)) end.approved = state.stopDecision != null
                    && "completed".equals(state.stopDecision.status) ? state.stopDecision : approvedPlaceholder(state);
            else end.exitCode = state.pauseCode != null ? state.pauseCode : "unclassified";
            end.exitReason = state.pauseReason;
            end.lastDecision = state.stopDecision;
            return resolve(end);
        }
    }

    /**
     * 等用户再细分一层（§10.2：缺资料、缺权限、要用户选择，还是副作用待核对）。
     * 判定自己带 waitKind（本地判定按回复原文分的）就用它；没有的话按理由文本的关键词粗分，分不清记 missing_input。
     * 只看判定自己的理由：收尾时加的固定前缀「等待用户资料/授权/选择：」三个词都有，拿整句匹配永远分不出来
     * （旧会话的 pauseReason 就是带前缀的整句，所以先去掉前缀）。
     */
    static String waitingUserCode(StopGate.Decision last, String exitReason) {
        if (last != null && last.waitKind != null) {
            if ("permission".equals(last.waitKind)) return "permission";
            if ("choice".equals(last.waitKind)) return "choice";
            if ("side_effect".equals(last.waitKind)) return "uncertain_side_effect";
            if ("input".equals(last.waitKind)) return "missing_input";
        }
        if (last != null && "local_block".equals(last.source)) return "uncertain_side_effect";   // 本地：工具步骤结果不可读取
        // 旧会话里的本地判定没有 waitKind，理由是「资料、权限或选择」都提到的一句固定话：分不出来，记最常见的缺资料
        if (last != null && "local_user_dependency".equals(last.source)) return "missing_input";
        String text = last != null && last.reason != null && !last.reason.trim().isEmpty() ? last.reason : exitReason;
        text = stripExitPrefix(text);
        String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (lower.contains("副作用") || lower.contains("不可读取") || lower.contains("无法读取")
                || lower.contains("结果未知") || lower.contains("结果不明")) return "uncertain_side_effect";
        if (lower.contains("权限") || lower.contains("授权") || lower.contains("审批")
                || lower.contains("permission") || lower.contains("approv")) return "permission";
        if (lower.contains("选择") || lower.contains("决定") || lower.contains("抉择") || lower.contains("还是")
                || lower.contains("哪个") || lower.contains("哪种") || lower.contains("哪一") || lower.contains("哪些")
                || lower.contains("choice") || lower.contains("decide")) return "choice";
        return "missing_input";
    }

    private static StopGate.Decision approvedPlaceholder(TaskState state) {
        StopGate.Decision d = new StopGate.Decision();
        d.taskId = state.id;
        d.status = "completed";
        d.reason = "任务已完成（旧会话没有记录完成时的判定来源）";
        return d;
    }

    // ==================== 投影 ====================

    /** 只有 completed 算成功——lastTurnSucceeded 的值从这里来 */
    public boolean completed() { return COMPLETED.equals(terminalState); }

    /** 任务没有完成，但也不是失败 / 取消：等用户、额度、无进展、核验不出结论、阻断 */
    public boolean paused() {
        return WAITING_USER.equals(terminalState) || PAUSED_BUDGET.equals(terminalState)
                || PAUSED_NO_PROGRESS.equals(terminalState) || REVIEW_UNKNOWN.equals(terminalState)
                || BLOCKED.equals(terminalState);
    }

    /** 给日志、轨迹、面板用的一句话：不含正文 */
    public String headline() {
        return label(terminalState) + "（" + reasonCode + "）";
    }

    /** 给人看的短句（桌面通知、会话列表）：「等待用户：请上传需要核对的证据材料文件」；没有原因时只有标签 */
    public String noticeLine() {
        String text = label(terminalState);
        String line = reason == null ? "" : reason.trim();
        int cut = line.indexOf('\n');
        if (cut >= 0) line = line.substring(0, cut);
        return line.isEmpty() ? text : text + "：" + (line.length() <= 100 ? line : line.substring(0, 100) + "…");
    }

    /** 中文标签 */
    public static String label(String state) {
        if (state == null) return "未知";
        switch (state) {
            case COMPLETED: return "已完成";
            case WAITING_USER: return "等待用户";
            case PAUSED_BUDGET: return "额度用尽，已暂停";
            case PAUSED_NO_PROGRESS: return "没有进展，已暂停";
            case BLOCKED: return "被阻断";
            case REVIEW_UNKNOWN: return "完成无法确认";
            case FAILED: return "失败";
            case CANCELLED: return "已取消";
            default: return "状态未知";
        }
    }

    /** 续接策略的中文说法 */
    public static String resumeLabel(String policy) {
        if (RESUME_AUTOMATIC.equals(policy)) return "会自动续接";
        if (RESUME_USER_REQUIRED.equals(policy)) return "等用户";
        if (RESUME_NONE.equals(policy)) return "不需要续接";
        return "需要人工继续";
    }

    /** 摘要（JSON）：只带状态、原因码、来源和计数，不带正文——日志、轨迹、Hook 负载用它 */
    public JsonObject summary() {
        JsonObject o = new JsonObject();
        o.addProperty("terminal_state", terminalState);
        o.addProperty("reason_code", reasonCode);
        o.addProperty("resume_policy", resumePolicy);
        o.addProperty("decision_source", decisionSource == null ? "" : decisionSource);
        o.addProperty("revision", revision);
        // 即任务状态里最终的 pauseCode（正常完成时没有）：轨迹、旧日志、面板按同一个码对得上号
        if (exitCode != null) o.addProperty("exit_code", exitCode);
        if (snapshotVersion != null) o.addProperty("snapshot_version", shortVersion(snapshotVersion));
        if (progressVersion != null) o.addProperty("progress_version", progressVersion);
        o.addProperty("continue_reasons", continueReasons == null ? "" : continueReasons);
        o.addProperty("no_progress", noProgress);
        o.addProperty("hook_continuation_count", hookContinuationCount);
        if (budgetRemaining != null) o.addProperty("budget_remaining", budgetRemaining);
        o.addProperty("evidence_refs", evidenceRefs.size());
        o.addProperty("blocking_refs", blockingRefs.size());
        return o;
    }

    /** 给宿主 / Hook 的负载：摘要加上原因和下一步（都截断） */
    public JsonObject payload() {
        JsonObject o = summary();
        if (taskId != null) o.addProperty("task_id", taskId);
        o.addProperty("reason", reason == null ? "" : reason);
        o.addProperty("next_action", nextAction == null ? "" : nextAction);
        return o;
    }

    /** 轨迹里快照版本只留前 16 位；门禁的每条判定和出口记录用同一个截法，两边对得上号 */
    static String shortVersion(String version) {
        return version == null ? "" : version.length() > 16 ? version.substring(0, 16) : version;
    }

    // ==================== 内部 ====================

    /** 主循环收尾时给退出原因加的两个固定前缀（AgentLoop.evaluateCompletionGate） */
    static final String WAIT_PREFIX = "等待用户资料/授权/选择：", REVIEW_PREFIX = "结束核验无法确认：";

    private static String stripExitPrefix(String text) {
        if (text == null) return "";
        if (text.startsWith(WAIT_PREFIX)) return text.substring(WAIT_PREFIX.length());
        if (text.startsWith(REVIEW_PREFIX)) return text.substring(REVIEW_PREFIX.length());
        return text;
    }

    private static void exit(TerminalDecision d, String resume, String next) {
        d.resumePolicy = resume;
        d.nextAction = next;
    }

    private static String completedCode(String source) {
        if ("reviewer".equals(source)) return "reviewer_completed";
        if ("plan_mode".equals(source)) return "plan_completed";
        if ("local_evidence".equals(source)) return "local_evidence";
        if ("normal_answer".equals(source)) return "normal_answer";
        // 核验器故障、纯回答按本地回答兜底完成：原因码保留「兜底」字样，宿主和用户看得出这不是核验器确认的
        return source == null ? "completed" : source;
    }

    private static String source(StopGate.Decision last, String fallback) {
        return last != null && last.source != null ? last.source : fallback;
    }

    private static void refs(List<String> into, List<String> from) {
        if (from == null) return;
        for (String ref : from) {
            if (ref == null || ref.trim().isEmpty() || into.contains(ref)) continue;
            if (into.size() >= MAX_REFS) return;
            into.add(clip(ref));
        }
    }

    /** 门禁的 blocking 是用「；」拼起来的一句话：拆成一条一条，最多 MAX_REFS 条 */
    static void splitRefs(List<String> into, String blocking) {
        if (blocking == null || blocking.trim().isEmpty()) return;
        for (String part : blocking.split("；")) {
            String text = part.trim();
            if (text.isEmpty() || into.contains(text)) continue;
            if (into.size() >= MAX_REFS) return;
            into.add(clip(text));
        }
    }

    private static String clip(String text) {
        if (text == null) return "";
        String trimmed = text.trim();
        return trimmed.length() <= MAX_TEXT ? trimmed : trimmed.substring(0, MAX_TEXT) + "…";
    }
}
