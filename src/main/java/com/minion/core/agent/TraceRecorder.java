package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;

/**
 * 把 AgentUi 上与耗时 / 判定有关的回调写进 {@link SessionTrace}（W18）。挂在界面回调旁边（见 {@link AgentUiTee}），
 * 自己不做任何判定，也不往外抛异常：记录出问题只是少一条时间轴，任务照常跑。
 *
 * <p>一次任务 = 一段 start … end：用户输入（或任何第一个事件）开段，每轮结束的统计行（onStatsLine，中断路径也发）收段。
 *
 * <p>故意不记的（量太大，回放用不上）：逐 token 的思考与正文增量、工具的流式输出、子 Agent 的正文增量。
 * AgentUi 新增回调时要先决定记不记——SessionTraceTest.everyCallbackIsEitherRecordedOrOnTheIgnoreList 守着这张清单。
 */
public final class TraceRecorder implements AgentUi {
    private final SessionTrace.Writer trace;

    private TraceRecorder(SessionTrace.Writer trace) { this.trace = trace; }

    /**
     * 挂在 delegate 旁边。trace.enabled 关着、或者轨迹文件打不开（只读目录等）时原样返回 delegate——
     * 诊断永远不能成为任务跑不起来的原因。
     */
    public static AgentUi attach(AgentUi delegate, Workspace workspace, Session session, Config config) {
        if (delegate == null || workspace == null || session == null || !enabled(config)) return delegate;
        try {
            return new AgentUiTee(delegate, recorder(workspace, session.id, session.modelDisplayName));
        } catch (java.io.IOException | RuntimeException unavailable) {
            return delegate;
        }
    }

    private static boolean enabled(Config config) { return config == null || config.traceEnabled(); }

    /** 只造记录器（不挂到任何回调上） */
    public static TraceRecorder recorder(Workspace workspace, String sessionId, String model) throws java.io.IOException {
        return new TraceRecorder(SessionTrace.Writer.open(java.nio.file.Paths.get(workspace.workDir()), sessionId, model));
    }

    /** 已经停写（只读目录 / 超过上限 / 会话已删除） */
    public boolean disabled() { return trace.disabled(); }

    /** 会话删除时停用（2026-12-10 审计 P1 #37）：循环停下以后还会有晚到的回调（收尾的统计行、请求失败的通知），
     *  不停用的话刚删掉的时间轴文件会被写回来 */
    public void retire() { trace.retire(); }

    private static void safely(Runnable effect) {
        try { effect.run(); } catch (RuntimeException ignored) { }
    }

    @Override public void onUserMessage(String text) {
        safely(() -> {
            trace.startRun("user");
            trace.emit("user", SessionTrace.obj("text", SessionTrace.text(text)));
        });
    }
    @Override public void onUserSupplement(String text) {
        safely(() -> trace.duringRun("supplement", SessionTrace.obj("text", SessionTrace.text(text))));
    }
    @Override public void onToolCall(String callId, String name, JsonObject args) {
        safely(() -> trace.emit("tool_call", SessionTrace.obj("tool_use_id", callId, "tool_name", name,
                "args", SessionTrace.args(name, args == null ? null : args.toString()))));
    }
    @Override public void onToolResult(String callId, String name, ToolResult result) {
        safely(() -> trace.duringRun("tool_result", SessionTrace.obj("tool_use_id", callId, "tool_name", name,
                "ok", result != null && result.ok, "chars", result == null || result.output == null ? 0 : result.output.length(),
                "text", SessionTrace.preview(result == null || result.output == null ? null : result.output))));
    }
    /** 不带调用 ID 的旧回调照样记（读回来按工具名配对） */
    @Override public void onToolCall(String name, JsonObject args) { onToolCall("", name, args); }
    @Override public void onToolResult(String name, ToolResult result) { onToolResult("", name, result); }
    @Override public void onToolBatch(ToolBatchObservation batch) {
        safely(() -> {
            if (batch == null) return;
            trace.duringRun("tool_batch", SessionTrace.obj("calls", batch.calls, "widest_wave", batch.widestWave,
                    "all_ok", batch.allOk, "max_parallel_reads", batch.maxParallelReads));
        });
    }
    @Override public void onModelRequest(ModelRequestObservation observation) {
        safely(() -> { if (observation != null) trace.emit("request", observation.toJson()); });
    }
    @Override public void onChildModelRequest(String childId, ModelRequestObservation observation) {
        safely(() -> {
            if (observation == null) return;
            JsonObject o = observation.toJson();
            o.addProperty("child_id", childId);
            trace.emit("request", o);
        });
    }
    @Override public void onChildEvent(String id, String kind, String text, Object data) {
        safely(() -> {
            String body = text == null ? "" : text;
            JsonObject o;
            if ("TOOL_CALL".equals(kind)) {   // ChildAgentUi：text 是工具名，data 是参数 JSON 串
                o = SessionTrace.obj("child_id", id, "kind", kind, "tool_name", body,
                        "args", SessionTrace.args(body, data instanceof String ? (String) data : null));
            } else if ("TOOL_RESULT".equals(kind)) {   // text 是工具名，data 是「ok\n返回内容」或「error:…」
                String merged = data instanceof String ? (String) data : "";
                boolean ok = merged.startsWith("ok");
                o = SessionTrace.obj("child_id", id, "kind", kind, "tool_name", body, "ok", ok,
                        "text", SessionTrace.preview(ok ? merged.substring(Math.min(3, merged.length())) : merged));
            } else {
                o = SessionTrace.obj("child_id", id, "kind", kind, "text", SessionTrace.text(body));
            }
            trace.duringRun("child", o);
        });
    }
    @Override public void onCompressingChanged(boolean compressing) {
        safely(() -> trace.emit("compaction", SessionTrace.obj("status", compressing ? "start" : "end")));
    }
    /** microcompact 改的是持久会话：时间轴里记一条条数，回放时看得出正文从哪一步起已经没了 */
    @Override public void onMicrocompact(int cleaned) {
        safely(() -> trace.emit("microcompact", SessionTrace.obj("cleaned", cleaned)));
    }
    @Override public void onContextStats(int used, int max) {
        safely(() -> trace.duringRun("context", SessionTrace.obj("used", used, "max", max)));
    }
    @Override public void onPhase(String phase) {
        safely(() -> trace.duringRun("phase", SessionTrace.obj("phase", phase == null ? "" : phase)));
    }
    @Override public void onRetryProgress(RetryProgress p) {
        safely(() -> {
            if (p == null) return;
            if (p.attempt <= 0) {
                trace.duringRun("retry_end", SessionTrace.obj());
                return;
            }
            trace.emit("retry", SessionTrace.obj("attempt", p.attempt, "http_code", p.httpCode, "label", p.label,
                    "detail", SessionTrace.preview(p.body)));
        });
    }
    @Override public void onWarning(String message) {
        safely(() -> trace.duringRun("notice", SessionTrace.obj("level", "warning", "text", SessionTrace.text(message))));
    }
    @Override public void onError(String message) {
        safely(() -> trace.duringRun("notice", SessionTrace.obj("level", "error", "text", SessionTrace.text(message))));
    }
    @Override public void onAskUserStart(String question) {
        safely(() -> trace.duringRun("ask", SessionTrace.obj("status", "start", "text", SessionTrace.text(question))));
    }
    @Override public void onAskUserDone(String answer) {
        safely(() -> trace.duringRun("ask", SessionTrace.obj("status", "done", "text", SessionTrace.text(answer))));
    }
    @Override public void onArtifactCreated(String path) {
        safely(() -> trace.duringRun("artifact", SessionTrace.obj("path", path)));
    }
    @Override public void onStopDecision(StopGate.Decision decision) {
        safely(() -> {
            if (decision == null) return;
            // WP21 §10.6：判「继续」的带上续接依据（原因分类 + 证据版本）；每条判定都带它看的快照版本，和出口记录对得上号
            trace.emit("stop", SessionTrace.obj("status", decision.status, "kind", decision.kind, "source", decision.source,
                    "reason", SessionTrace.text(decision.reason), "next_step", SessionTrace.text(decision.nextStep),
                    "valid", decision.valid, "no_progress", decision.noProgress > 0,
                    "recoverable", decision.recoverableReviewFailure, "review_unavailable", decision.reviewUnavailable,
                    "evidence", decision.evidence == null ? 0 : decision.evidence.size(), "task_id", decision.taskId,
                    "snapshot_version", TerminalDecision.shortVersion(decision.version),
                    "continue_reason", decision.continueReason == null ? "" : decision.continueReason,
                    "evidence_version", decision.evidenceVersion));
        });
    }
    /** WP21 §10.6：这一轮怎么结束的——只记状态、原因码、续接策略、来源和计数，不记正文。
     *  输入被拦下 / 没能记入日志的回合没有开头（没有用户输入那一行）也没有统计行收尾：单独成一段 start … end，
     *  不并进下一段任务，也不留一段永远「进行中」的空任务 */
    @Override public void onTerminalDecision(TerminalDecision terminal) {
        safely(() -> {
            if (terminal == null) return;
            if (trace.runOpen()) trace.emit("stop_decision", terminal.summary());
            else {
                trace.startRun("user");
                trace.emit("stop_decision", terminal.summary());
                trace.endRun(null);
            }
        });
    }
    @Override public void onCachePrefix(String change, long previousHit, long hit, long cacheHit) {
        safely(() -> trace.emit("kv", SessionTrace.obj("change", change == null ? "" : change,
                "prev_hit", previousHit, "hit", hit, "cache_hit", cacheHit)));
    }
    /** WP20 §9.4：任务清单变了。只记摘要——种类、清单版本、对账状态、进度一句话和变更条目；不记整份清单 */
    @Override public void onTaskBoardChanged(TaskBoardEvent event) {
        safely(() -> {
            if (event == null) return;
            StringBuilder changes = new StringBuilder();
            for (String change : event.changeSet) {
                if (changes.length() > 0) changes.append("；");
                changes.append(change);
            }
            trace.duringRun("todo", SessionTrace.obj("kind", event.kind == null ? "" : event.kind,
                    "list_version", event.listVersion, "revision", event.revision,
                    "reconciliation", event.reconciliationState == null ? "" : event.reconciliationState,
                    "summary", SessionTrace.text(event.summary), "changes", SessionTrace.text(changes.toString())));
        });
    }
    @Override public void onTaskCompletionTime(String line) {
        safely(() -> trace.duringRun("completion", SessionTrace.obj("text", SessionTrace.text(line))));
    }
    /** 每轮结束的统计行（中断 / 异常路径也发）：一段任务到这里收尾 */
    @Override public void onStatsLine(String line) {
        safely(() -> trace.endRun(line));
    }
}
