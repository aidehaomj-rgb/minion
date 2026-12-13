package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;
import static org.junit.Assert.assertEquals;
import static com.minion.core.agent.TerminalDecision.*;

/**
 * WP21 §10.2：根回合的每一种退出都归到唯一的出口记录上——状态、原因码、续接策略、下一步；
 * 「完成」「等待用户」「安全暂停」「失败」「取消」「未知」不混用。只测纯逻辑（{@link TerminalDecision#resolve}），
 * 主循环怎么接线另见 {@code TerminalDecisionWiringTest}。
 */
public class TerminalDecisionTest {

    private static TerminalDecision.End end(String exitCode, String reason) {
        TerminalDecision.End end = new TerminalDecision.End();
        end.taskId = "task-1";
        end.revision = 3;
        end.turnId = "17";
        end.exitCode = exitCode;
        end.exitReason = reason;
        return end;
    }

    private static StopGate.Decision decision(String status, String source, String reason) {
        StopGate.Decision d = new StopGate.Decision();
        d.taskId = "task-1";
        d.status = status;
        d.source = source;
        d.reason = reason;
        d.version = "snapshot-version-0123456789";
        d.time = 1L;
        return d;
    }

    @Test public void everyExitCodeHasOneDocumentedStateAndResumePolicy() {
        String[][] table = {
                {"waiting_user", WAITING_USER, RESUME_USER_REQUIRED, "missing_input"},
                {"review_unknown", REVIEW_UNKNOWN, RESUME_MANUAL, "unconfirmed"},
                {"no_progress", PAUSED_NO_PROGRESS, RESUME_MANUAL, "repeated_continue"},
                {"stop_hook", PAUSED_NO_PROGRESS, RESUME_MANUAL, "repeated_hook"},
                {"hook_failed", FAILED, RESUME_MANUAL, "hook_failed"},
                {"round_limit", PAUSED_BUDGET, RESUME_MANUAL, "round_limit"},
                {"task_budget", PAUSED_BUDGET, RESUME_MANUAL, "task_budget"},
                {"interrupted", CANCELLED, RESUME_MANUAL, "user_stop"},
                {"job_unknown", UNKNOWN, RESUME_MANUAL, "side_effect_unknown"},
                {"control_loop", PAUSED_NO_PROGRESS, RESUME_MANUAL, "control_loop"},
                {"repetition", PAUSED_NO_PROGRESS, RESUME_MANUAL, "repetition"},
                {"output_length", PAUSED_NO_PROGRESS, RESUME_MANUAL, "output_length"},
                {"model_silent", PAUSED_NO_PROGRESS, RESUME_MANUAL, "empty_output"},
                {"model_error", FAILED, RESUME_MANUAL, "model_error"},
                {"content_filter", FAILED, RESUME_MANUAL, "content_filter"},
                {"stream_incomplete", FAILED, RESUME_MANUAL, "stream_incomplete"},
                {"malformed_tool", FAILED, RESUME_MANUAL, "malformed_tool"},
                {"exception", FAILED, RESUME_MANUAL, "exception"},
                {"restart", UNKNOWN, RESUME_MANUAL, "crash"},
                {"prompt_blocked", BLOCKED, RESUME_MANUAL, "prompt_blocked"},
                {"journal_failed", FAILED, RESUME_MANUAL, "journal_failed"},
        };
        int paused = 0, failed = 0;
        for (String[] row : table) {
            TerminalDecision.End end = end(row[0], "原因 " + row[0]);
            if ("no_progress".equals(row[0])) end.lastDecision = decision("continue", "local_incomplete", "仍在描述下一步");
            TerminalDecision d = TerminalDecision.resolve(end);
            assertEquals(row[0], row[1], d.terminalState);
            assertEquals(row[0], row[2], d.resumePolicy);
            assertEquals(row[0], row[3], d.reasonCode);
            assertEquals("退出码原样留着给旧调用方", row[0], d.exitCode);
            assertEquals("task-1", d.taskId);
            assertEquals(3, d.revision);
            assertEquals("17", d.turnId);
            assertFalse("没有一种暂停或失败算成功: " + row[0], d.completed());
            assertFalse("每种出口都有下一步: " + row[0], d.nextAction.trim().isEmpty());
            assertFalse("每种出口都有原因: " + row[0], d.reason.trim().isEmpty());
            if (d.paused()) paused++;
            if (FAILED.equals(d.terminalState)) failed++;
        }
        assertEquals("等用户、额度、无进展、核验不出结论、被阻断都是「没完成但不是失败」：11 种", 11, paused);
        assertEquals("Hook 失败、模型错误、内容过滤、断流、工具畸形、异常、日志失败都是失败：7 种", 7, failed);
    }

    @Test public void waitingUserIsNeitherAFailureNorACompletion() {
        TerminalDecision d = TerminalDecision.resolve(end("waiting_user", "回复明确要求用户提供资料"));
        assertTrue(d.paused());
        assertEquals(WAITING_USER, d.terminalState);
        assertEquals(RESUME_USER_REQUIRED, d.resumePolicy);
        assertNotEquals(FAILED, d.terminalState);
        assertNotEquals(COMPLETED, d.terminalState);
        assertTrue("不自动发送后续队列", d.nextAction.contains("不自动发送后续队列"));
    }

    @Test public void onlyAnApprovedGateDecisionCountsAsCompleted() {
        StopGate.Decision approved = decision("completed", "reviewer", "所有要求已交付且有证据");
        approved.evidence.add("reply");
        approved.evidence.add("call-3");
        TerminalDecision.End e = end(null, null);
        e.approved = approved;
        TerminalDecision d = TerminalDecision.resolve(e);
        assertTrue(d.completed());
        assertEquals(COMPLETED, d.terminalState);
        assertEquals("reviewer_completed", d.reasonCode);
        assertEquals(RESUME_NONE, d.resumePolicy);
        assertEquals(Arrays.asList("reply", "call-3"), d.evidenceRefs);
        assertEquals("snapshot-version-0123456789", d.snapshotVersion);
        assertNull("完成的没有退出码", d.exitCode);
        assertTrue(d.blockingRefs.isEmpty());
        assertFalse(d.paused());

        // 没有放行的判定、也没有退出码：不能当成完成
        TerminalDecision odd = TerminalDecision.resolve(end(null, null));
        assertFalse(odd.completed());
        assertEquals(UNKNOWN, odd.terminalState);
        assertEquals("unclassified", odd.reasonCode);
        // 判定不是 completed 的不算放行
        TerminalDecision.End notApproved = end(null, null);
        notApproved.approved = decision("continue", "reviewer", "还有缺项");
        assertFalse(TerminalDecision.resolve(notApproved).completed());
        assertFalse(TerminalDecision.resolve(null).completed());
    }

    @Test public void completedReasonCodeFollowsTheDecisionSource() {
        assertEquals("normal_answer", resolveApproved("normal_answer").reasonCode);
        assertEquals("plan_completed", resolveApproved("plan_mode").reasonCode);
        assertEquals("local_evidence", resolveApproved("local_evidence").reasonCode);
        assertEquals("reviewer_completed", resolveApproved("reviewer").reasonCode);
        assertEquals("核验器故障、纯回答按本地回答兜底完成：原因码保留「兜底」，不冒充核验器确认", "local_answer_fallback",
                resolveApproved("local_answer_fallback").reasonCode);
    }

    /** 给人看的短句：标签 + 原因第一行（截断），没有原因只有标签 */
    @Test public void noticeLineIsALabelAndTheFirstLineOfTheReason() {
        assertEquals("已完成：已交付", resolveApproved("reviewer").noticeLine());
        TerminalDecision waiting = waiting("reviewer", "需要用户提供数据文件路径\n第二行不显示");
        assertEquals("等待用户：需要用户提供数据文件路径", waiting.noticeLine());
        TerminalDecision.End bare = end("no_progress", "  ");
        assertEquals("没有进展，已暂停", TerminalDecision.resolve(bare).noticeLine());
        StringBuilder longReason = new StringBuilder();
        for (int i = 0; i < 40; i++) longReason.append("原因很长");
        String line = TerminalDecision.resolve(end("no_progress", longReason.toString())).noticeLine();
        assertTrue(line, line.startsWith("没有进展，已暂停：") && line.endsWith("…"));
        assertEquals("没有进展，已暂停：".length() + 100 + 1, line.length());
    }

    private static TerminalDecision resolveApproved(String source) {
        TerminalDecision.End e = end(null, null);
        e.approved = decision("completed", source, "已交付");
        return TerminalDecision.resolve(e);
    }

    @Test public void waitingUserSaysWhatTheUserHasToProvide() {
        assertEquals("missing_input", waiting("local_user_dependency", "回复明确要求用户提供资料").reasonCode);
        assertEquals("permission", waiting("reviewer", "需要用户授权写入门户目录").reasonCode);
        assertEquals("choice", waiting("reviewer", "请确认采用方案 A 还是方案 B").reasonCode);
        assertEquals("uncertain_side_effect", waiting("local_block", "工具步骤执行结果不可读取，需要核对文件或外部副作用").reasonCode);
        // 旧会话只有带固定前缀的 pauseReason：前缀里「资料 / 授权 / 选择」都有，不能拿它当依据
        assertEquals("missing_input", TerminalDecision.resolve(end("waiting_user", "等待用户资料/授权/选择：请提供数据文件路径")).reasonCode);
        assertEquals("uncertain_side_effect", TerminalDecision.resolve(end("waiting_user", "等待用户资料/授权/选择：上一步结果未知，需要核对副作用")).reasonCode);
        // 本地判定自己分的 waitKind 优先于关键词（它的理由是一句「资料、权限或选择」都提到的固定话）
        TerminalDecision.End typed = end("waiting_user", "等待用户资料/授权/选择：回复明确要求用户提供资料、权限或选择后才能继续");
        typed.lastDecision = decision("waiting_user", "local_user_dependency", "回复明确要求用户提供资料、权限或选择后才能继续");
        assertEquals("missing_input", TerminalDecision.resolve(typed).reasonCode);
        typed.lastDecision.waitKind = "permission";
        assertEquals("permission", TerminalDecision.resolve(typed).reasonCode);
        typed.lastDecision.waitKind = "choice";
        assertEquals("choice", TerminalDecision.resolve(typed).reasonCode);
        typed.lastDecision.waitKind = "side_effect";
        assertEquals("uncertain_side_effect", TerminalDecision.resolve(typed).reasonCode);
    }

    /** 回复在向用户要什么：权限、选择，分不清记缺资料 */
    @Test public void replyTextSaysWhatTheUserHasToProvide() {
        assertEquals("permission", ReplyHeuristics.humanDependencyKind("需要您授权写入系统目录后才能继续。"));
        assertEquals("permission", ReplyHeuristics.humanDependencyKind("当前账号没有权限读取该目录。"));
        assertEquals("choice", ReplyHeuristics.humanDependencyKind("请选择先做方案 A 还是方案 B 后再继续。"));
        assertEquals("choice", ReplyHeuristics.humanDependencyKind("请决定是否采用新流程后继续。"));
        assertEquals("input", ReplyHeuristics.humanDependencyKind("请上传需要核对的证据材料文件。"));
        assertEquals("input", ReplyHeuristics.humanDependencyKind(null));
        assertEquals("input", ReplyHeuristics.humanDependencyKind(""));
    }

    private static TerminalDecision waiting(String source, String reason) {
        TerminalDecision.End e = end("waiting_user", reason);
        e.lastDecision = decision("waiting_user", source, reason);
        return TerminalDecision.resolve(e);
    }

    @Test public void reviewUnknownDistinguishesMalformedUnavailableAndExpiredReviews() {
        TerminalDecision.End malformed = end("review_unknown", "结束核验不是完整合法的结构化结果");
        malformed.lastDecision = decision("unknown", "reviewer", "结束核验不是完整合法的结构化结果");
        malformed.lastDecision.recoverableReviewFailure = true;
        assertEquals("malformed", TerminalDecision.resolve(malformed).reasonCode);

        TerminalDecision.End down = end("review_unknown", "结束核验请求失败/超时: timeout");
        down.lastDecision = decision("unknown", "reviewer", "结束核验请求失败/超时: timeout");
        down.lastDecision.reviewUnavailable = true;
        assertEquals("unavailable", TerminalDecision.resolve(down).reasonCode);

        assertEquals("snapshot_expired", TerminalDecision.resolve(end("review_unknown", "结束审批的任务/版本/票据不匹配")).reasonCode);
        assertEquals("unconfirmed", TerminalDecision.resolve(end("review_unknown", "结束核验无法确认")).reasonCode);
        for (String why : new String[]{"结束核验不是完整合法的结构化结果", "结束核验请求失败/超时: timeout", "结束核验无法确认"}) {
            TerminalDecision d = TerminalDecision.resolve(end("review_unknown", why));
            assertEquals(REVIEW_UNKNOWN, d.terminalState);
            assertTrue("核验不出结论：要人工重新核验，不是重放操作", d.nextAction.contains("不重放"));
            assertEquals(RESUME_MANUAL, d.resumePolicy);
        }
    }

    @Test public void noProgressCarriesWhatKeptBlockingAndHowItWasRepeated() {
        TerminalDecision.End blocked = end("no_progress", "无实质进展的收尾预算已用尽：主任务待办尚未完成（1/2）；子Agent尚未核对或仍在运行/失败（c1，running）");
        blocked.lastDecision = decision("continue", "local_block", "主任务待办尚未完成（1/2）；子Agent尚未核对或仍在运行/失败（c1，running）");
        blocked.lastDecision.noProgress = 5;
        TerminalDecision d = TerminalDecision.resolve(blocked);
        assertEquals("blocked_repeat", d.reasonCode);
        assertEquals("挡住完成的原因一条一条留着", Arrays.asList("主任务待办尚未完成（1/2）", "子Agent尚未核对或仍在运行/失败（c1，running）"), d.blockingRefs);
        assertEquals(5, d.noProgress);

        TerminalDecision.End same = end("no_progress", "无实质进展的收尾预算已用尽：还有缺项");
        same.lastDecision = decision("continue", "unchanged_review", "还有缺项");
        TerminalDecision repeated = TerminalDecision.resolve(same);
        assertEquals("repeated_review", repeated.reasonCode);
        assertEquals("同一个语义快照被重复拒绝：挡着的是核验器指出的那条缺项", Arrays.asList("还有缺项"), repeated.blockingRefs);
    }

    @Test public void roundLimitSaysWhetherItWillResumeByItself() {
        TerminalDecision.End allowed = end("round_limit", "工具轮数上限（1000）已用尽");
        allowed.autoResumeAllowed = true;
        TerminalDecision auto = TerminalDecision.resolve(allowed);
        assertEquals(PAUSED_BUDGET, auto.terminalState);
        assertEquals(RESUME_AUTOMATIC, auto.resumePolicy);
        assertTrue(auto.nextAction.contains("不重建任务"));

        TerminalDecision manual = TerminalDecision.resolve(end("round_limit", "工具轮数上限（1000）已用尽"));
        assertEquals(PAUSED_BUDGET, manual.terminalState);
        assertEquals(RESUME_MANUAL, manual.resumePolicy);
        assertTrue(manual.nextAction.contains("自动续接预算已用尽"));
    }

    @Test public void taskBudgetNamesTheDimensionThatRanOut() {
        assertEquals("wall", TerminalDecision.resolve(end("task_budget", "根任务运行时间达到上限 2 小时（agent.run.maxWallMillis=7200000…）")).reasonCode);
        assertEquals("requests", TerminalDecision.resolve(end("task_budget", "根任务模型请求数达到上限 400（agent.run.maxRequests=400…）")).reasonCode);
        assertEquals("token", TerminalDecision.resolve(end("task_budget", "根任务累计 token 达到上限 30,000,000（agent.run.maxTokens=30000000…）")).reasonCode);
        assertEquals("用户给单个任务配的 token 上限也是 token 这一个维度", "token",
                TerminalDecision.resolve(end("task_budget", "当前任务已达到用户配置的token预算")).reasonCode);
    }

    @Test public void unknownAndCancelledNeverBecomeCompletedOrPaused() {
        TerminalDecision unknown = TerminalDecision.resolve(end("job_unknown", "外部作业尚未确认结果"));
        assertEquals(UNKNOWN, unknown.terminalState);
        assertFalse(unknown.completed());
        assertFalse("未知不是「暂停」：要先核对副作用，不能当成安全暂停", unknown.paused());
        assertTrue(unknown.nextAction.contains("不自动重放"));

        TerminalDecision cancelled = TerminalDecision.resolve(end("interrupted", "用户主动中断；恢复前请核对可能已执行的工具副作用"));
        assertEquals(CANCELLED, cancelled.terminalState);
        assertTrue("被用户停止的记上 interrupted", cancelled.interrupted);
        assertFalse(cancelled.completed());
        assertFalse("取消不自动恢复：需要人来续", cancelled.paused());
        assertEquals(RESUME_MANUAL, cancelled.resumePolicy);
    }

    @Test public void recordSurvivesSessionJsonAndOldSessionsGetOneDerived() {
        TaskState state = new TaskState();
        state.id = "task-9";
        state.status = "paused";
        state.pauseCode = "review_unknown";
        state.pauseReason = "结束核验无法确认：证据不足";
        com.google.gson.JsonObject old = new Gson().toJsonTree(state).getAsJsonObject();
        old.remove("terminalDecision");                         // 旧版本写出的会话文件里没有这个字段
        TaskState loaded = new Gson().fromJson(old, TaskState.class);
        assertNull(loaded.terminalDecision);
        TerminalDecision derived = loaded.terminalDecision();
        assertEquals(REVIEW_UNKNOWN, derived.terminalState);
        assertEquals("unconfirmed", derived.reasonCode);
        assertEquals("task-9", derived.taskId);
        assertEquals("收尾时的固定前缀不带进记录（状态已经说明是核验不出结论）", "证据不足", derived.reason);

        // 新版落盘的记录原样读回
        state.terminalDecision = TerminalDecision.resolve(end("round_limit", "工具轮数上限已用尽"));
        state.terminalDecision.persistedAt = 42L;
        state.terminalDecision.blockingRefs.add("主任务待办尚未完成（1/2）");
        state.terminalDecision.evidenceRefs.add("reply");
        state.terminalDecision.budgetRemaining = "requests=390/400";
        TaskState roundTrip = new Gson().fromJson(new Gson().toJson(state), TaskState.class);
        assertEquals("round_limit", roundTrip.terminalDecision.reasonCode);
        assertEquals(PAUSED_BUDGET, roundTrip.terminalDecision.terminalState);
        assertEquals(Long.valueOf(42L), roundTrip.terminalDecision.persistedAt);
        assertEquals(Arrays.asList("主任务待办尚未完成（1/2）"), roundTrip.terminalDecision.blockingRefs);
        assertEquals(Arrays.asList("reply"), roundTrip.terminalDecision.evidenceRefs);
        assertEquals("requests=390/400", roundTrip.terminalDecision.budgetRemaining);

        // 还在跑、又没有记录：没有出口
        TaskState running = new TaskState();
        running.status = "running";
        assertNull(running.terminalDecision());
    }

    @Test public void executionPhaseShowsWhatKindOfPauseItIs() {
        TaskState state = new TaskState();
        state.status = "paused";
        state.pauseCode = "review_unknown";
        assertEquals("以前笼统的 blocked 之外，现在说得出是核验不出结论", "review_unknown", state.executionPhase());
        state.pauseCode = "no_progress";
        assertEquals("paused_no_progress", state.executionPhase());
        state.pauseCode = "round_limit";
        assertEquals("paused_budget", state.executionPhase());
        state.pauseCode = "interrupted";
        assertEquals("interrupted", state.executionPhase());
        state.pauseCode = "model_error";
        assertEquals("既有口径不变", "blocked", state.executionPhase());
        state.status = "completed";
        state.pauseCode = null;
        assertEquals("completed", state.executionPhase());
    }

    @Test public void summaryAndPayloadCarryNoConversationText() {
        StopGate.Decision last = decision("continue", "local_block", "主任务待办尚未完成（0/1）");
        last.noProgress = 3;
        TerminalDecision.End e = end("no_progress", new String(new char[2000]).replace('\0', '长'));
        e.lastDecision = last;
        e.progressVersion = "stop=2,ledger=7";
        e.budgetRemaining = "requests=12/400 tokens=9000/30000000 wall=60000/7200000ms";
        e.hookContinuationCount = 1;
        TerminalDecision d = TerminalDecision.resolve(e);
        JsonObject summary = d.summary(), payload = d.payload();
        for (String key : new String[]{"terminal_state", "reason_code", "resume_policy", "decision_source", "revision", "exit_code",
                "snapshot_version", "progress_version", "no_progress", "hook_continuation_count", "budget_remaining",
                "evidence_refs", "blocking_refs"})
            assertTrue(key, summary.has(key));
        assertEquals("最终 pauseCode 就在摘要里：轨迹、旧日志按同一个码对得上号", "no_progress", summary.get("exit_code").getAsString());
        assertEquals("没经过门禁的出口没有快照版本：轨迹里这一项留空", "", TerminalDecision.shortVersion(null));
        assertFalse("摘要里不带原因正文", summary.has("reason"));
        assertEquals("摘要里快照版本只留前 16 位", "snapshot-version", summary.get("snapshot_version").getAsString());
        assertTrue(payload.has("reason"));
        assertTrue(payload.has("next_action"));
        assertTrue(payload.has("task_id"));
        assertTrue("原因正文截断", payload.get("reason").getAsString().length() <= MAX_TEXT + 1);
        assertEquals("已完成", TerminalDecision.label(COMPLETED));
        assertEquals("完成无法确认", TerminalDecision.label(REVIEW_UNKNOWN));
        assertEquals("会自动续接", TerminalDecision.resumeLabel(RESUME_AUTOMATIC));
        assertEquals("等用户", TerminalDecision.resumeLabel(RESUME_USER_REQUIRED));
        assertTrue(d.headline().startsWith("没有进展，已暂停（blocked_repeat）"));
    }
}
