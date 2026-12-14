package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;

/**
 * 把 AgentUi 的每个回调原样转给两个接收方（W18：界面 + 时间轴记录器）。先转第一个、再转第二个：第一个抛出的异常
 * 照旧往外抛，和没挂记录器时一样；第二个（记录器）自己吞异常，不会影响后面的流程。
 *
 * <p>AgentUi 的 default 方法之间有转调（带调用 ID 的 onToolCall 默认转给不带 ID 的，onChildEvent 默认转给
 * onSubAgentStart 等）。这里每个方法都覆写并按「被调用时的样子」转发，转调留给各个接收方自己走——两个接收方各自
 * 走的默认链路和直接拿到这个回调时完全一样，不漏也不重。
 *
 * <p>AgentUi 新增回调时这里必须跟着加，否则第一个接收方就收不到那个回调了（AgentUiTeeTest 逐个方法核对）。
 */
public final class AgentUiTee implements AgentUi {
    private final AgentUi first;
    private final AgentUi second;

    public AgentUiTee(AgentUi first, AgentUi second) {
        this.first = first;
        this.second = second;
    }

    public AgentUi first() { return first; }
    public AgentUi second() { return second; }

    @Override public void onExternalWaitChanged(boolean waiting, String jobId) {
        if (first != null) first.onExternalWaitChanged(waiting, jobId);
        if (second != null) second.onExternalWaitChanged(waiting, jobId);
    }
    @Override public void onUserMessage(String text) {
        if (first != null) first.onUserMessage(text);
        if (second != null) second.onUserMessage(text);
    }
    @Override public void onThinking(String delta) {
        if (first != null) first.onThinking(delta);
        if (second != null) second.onThinking(delta);
    }
    @Override public void onContent(String delta) {
        if (first != null) first.onContent(delta);
        if (second != null) second.onContent(delta);
    }
    @Override public void onResponseEnd() {
        if (first != null) first.onResponseEnd();
        if (second != null) second.onResponseEnd();
    }
    @Override public void onTaskCompletionTime(String line) {
        if (first != null) first.onTaskCompletionTime(line);
        if (second != null) second.onTaskCompletionTime(line);
    }
    @Override public void onToolCall(String name, JsonObject args) {
        if (first != null) first.onToolCall(name, args);
        if (second != null) second.onToolCall(name, args);
    }
    @Override public void onToolResult(String name, ToolResult result) {
        if (first != null) first.onToolResult(name, result);
        if (second != null) second.onToolResult(name, result);
    }
    @Override public void onToolCall(String callId, String name, JsonObject args) {
        if (first != null) first.onToolCall(callId, name, args);
        if (second != null) second.onToolCall(callId, name, args);
    }
    @Override public void onToolResult(String callId, String name, ToolResult result) {
        if (first != null) first.onToolResult(callId, name, result);
        if (second != null) second.onToolResult(callId, name, result);
    }
    @Override public void onToolOutput(String callId, String name, String chunk, boolean stderr) {
        if (first != null) first.onToolOutput(callId, name, chunk, stderr);
        if (second != null) second.onToolOutput(callId, name, chunk, stderr);
    }
    @Override public void onPhase(String phase) {
        if (first != null) first.onPhase(phase);
        if (second != null) second.onPhase(phase);
    }
    @Override public void onSubAgentStart(String description) {
        if (first != null) first.onSubAgentStart(description);
        if (second != null) second.onSubAgentStart(description);
    }
    @Override public void onSubAgentDelta(String delta) {
        if (first != null) first.onSubAgentDelta(delta);
        if (second != null) second.onSubAgentDelta(delta);
    }
    @Override public void onSubAgentDone(String summary) {
        if (first != null) first.onSubAgentDone(summary);
        if (second != null) second.onSubAgentDone(summary);
    }
    @Override public void onChildEvent(String id, String kind, String text, Object data) {
        if (first != null) first.onChildEvent(id, kind, text, data);
        if (second != null) second.onChildEvent(id, kind, text, data);
    }
    @Override public void onTaskBoardChanged(TaskBoardEvent event) {
        if (first != null) first.onTaskBoardChanged(event);
        if (second != null) second.onTaskBoardChanged(event);
    }
    @Override public void onStatsLine(String line) {
        if (first != null) first.onStatsLine(line);
        if (second != null) second.onStatsLine(line);
    }
    @Override public void onError(String message) {
        if (first != null) first.onError(message);
        if (second != null) second.onError(message);
    }
    @Override public void onWarning(String message) {
        if (first != null) first.onWarning(message);
        if (second != null) second.onWarning(message);
    }
    @Override public void onUserSupplement(String text) {
        if (first != null) first.onUserSupplement(text);
        if (second != null) second.onUserSupplement(text);
    }
    @Override public void onSteeringReceipt(SteeringReceipt receipt) {
        if (first != null) first.onSteeringReceipt(receipt);
        if (second != null) second.onSteeringReceipt(receipt);
    }
    @Override public void onIntentGuard(IntentGuardNotice notice) {
        if (first != null) first.onIntentGuard(notice);
        if (second != null) second.onIntentGuard(notice);
    }
    @Override public void onAskUserStart(String question) {
        if (first != null) first.onAskUserStart(question);
        if (second != null) second.onAskUserStart(question);
    }
    @Override public void onAskUserDone(String answer) {
        if (first != null) first.onAskUserDone(answer);
        if (second != null) second.onAskUserDone(answer);
    }
    @Override public void onCompressingChanged(boolean compressing) {
        if (first != null) first.onCompressingChanged(compressing);
        if (second != null) second.onCompressingChanged(compressing);
    }
    @Override public void onMicrocompact(int cleaned) {
        if (first != null) first.onMicrocompact(cleaned);
        if (second != null) second.onMicrocompact(cleaned);
    }
    @Override public void onContextStats(int used, int max) {
        if (first != null) first.onContextStats(used, max);
        if (second != null) second.onContextStats(used, max);
    }
    @Override public void onArtifactCreated(String path) {
        if (first != null) first.onArtifactCreated(path);
        if (second != null) second.onArtifactCreated(path);
    }
    @Override public void onRetryProgress(RetryProgress p) {
        if (first != null) first.onRetryProgress(p);
        if (second != null) second.onRetryProgress(p);
    }
    @Override public void onModelRequest(ModelRequestObservation observation) {
        if (first != null) first.onModelRequest(observation);
        if (second != null) second.onModelRequest(observation);
    }
    @Override public void onChildModelRequest(String childId, ModelRequestObservation observation) {
        if (first != null) first.onChildModelRequest(childId, observation);
        if (second != null) second.onChildModelRequest(childId, observation);
    }
    @Override public void onToolBatch(ToolBatchObservation batch) {
        if (first != null) first.onToolBatch(batch);
        if (second != null) second.onToolBatch(batch);
    }
    @Override public void onStopDecision(StopGate.Decision decision) {
        if (first != null) first.onStopDecision(decision);
        if (second != null) second.onStopDecision(decision);
    }
    @Override public void onTerminalDecision(TerminalDecision decision) {
        if (first != null) first.onTerminalDecision(decision);
        if (second != null) second.onTerminalDecision(decision);
    }
    @Override public void onCachePrefix(String change, long previousHit, long hit, long cacheHit) {
        if (first != null) first.onCachePrefix(change, previousHit, hit, cacheHit);
        if (second != null) second.onCachePrefix(change, previousHit, hit, cacheHit);
    }
}
