package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.IntentGuardNotice;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.SteeringReceipt;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.AskUserQuestionTool;
import com.minion.core.tools.ToolResult;

import java.util.List;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** AgentUi → EventList 路由：会话级事件缓冲 */
public class SessionController implements AgentUi {
    private volatile java.util.function.Consumer<String> externalWaitListener;
    public void setExternalWaitListener(java.util.function.Consumer<String> listener) { externalWaitListener=listener; }
    @Override public void onExternalWaitChanged(boolean waiting,String jobId) {
        java.util.function.Consumer<String> listener=externalWaitListener;
        if(listener!=null)listener.accept(waiting?jobId:null);
    }

    private final EventList events = new EventList();

    /** AskUserQuestion 挂起状态回调（非 null=开始挂起并携带问题；null=回答完成），SessionManager 注入 */
    private volatile java.util.function.Consumer<String> askStateListener;

    public void setAskStateListener(java.util.function.Consumer<String> l) { this.askStateListener = l; }

    /** 上下文压缩状态回调（true=开始，false=结束），SessionManager 注入 */
    private volatile java.util.function.Consumer<Boolean> compressingStateListener;

    public void setCompressingStateListener(java.util.function.Consumer<Boolean> l) { this.compressingStateListener = l; }

    /** 瞬时错误长重试进度回调（attempt ≥ 1 进入/更新；0 退出），SessionManager 注入 */
    private volatile java.util.function.Consumer<RetryProgress> retryStateListener;

    public void setRetryStateListener(java.util.function.Consumer<RetryProgress> l) { this.retryStateListener = l; }

    /** 上下文统计回调（AgentLoop 关键节点推送），SessionManager 注入 */
    private volatile java.util.function.Consumer<ContextStat> contextStatsListener;

    public void setContextStatsListener(java.util.function.Consumer<ContextStat> l) { this.contextStatsListener = l; }

    private volatile java.util.function.Consumer<String> artifactListener;

    public void setArtifactListener(java.util.function.Consumer<String> l) { this.artifactListener = l; }

    private volatile Consumer<SteeringReceipt> steeringReceiptListener;

    /** WP20 §9.4：任务清单事件（清单提交成功之后才发，可能来自工具线程）；会话所属 Manager 注入 */
    private volatile Consumer<TaskBoardEvent> taskBoardListener;
    public void setTaskBoardListener(Consumer<TaskBoardEvent> l) { this.taskBoardListener = l; }
    @Override public void onTaskBoardChanged(TaskBoardEvent event) {
        Consumer<TaskBoardEvent> listener = taskBoardListener;
        if (listener != null && event != null) listener.accept(event);
    }

    /** 会话所属 Manager 注入；回调携带独立副本，不与事件流共享可变回执。 */
    public void setSteeringReceiptListener(Consumer<SteeringReceipt> listener) {
        steeringReceiptListener = listener;
    }

    private volatile Consumer<IntentGuardNotice> intentGuardListener;

    /** 路线图 T16：意图守卫的结论转给会话所属 Manager（输入舱上方的非阻塞建议条）；通知对象不可变，直接传递。 */
    public void setIntentGuardListener(Consumer<IntentGuardNotice> listener) {
        intentGuardListener = listener;
    }

    @Override public void onIntentGuard(IntentGuardNotice notice) {
        Consumer<IntentGuardNotice> listener = intentGuardListener;
        if (listener != null && notice != null && notice.suggestPlan()) listener.accept(notice);
    }

    @Override public synchronized void onSteeringReceipt(SteeringReceipt receipt) {
        if (!validReceipt(receipt)) return;
        SteeringReceipt snapshot = receipt.copy();
        SteeringReceipt previous = events.steeringReceipt(snapshot.id);
        if (previous != null && EventList.olderReceipt(snapshot, previous)) return;
        recordSteering(snapshot, snapshot.text);
        Consumer<SteeringReceipt> listener = steeringReceiptListener;
        if (listener != null) listener.accept(snapshot.copy());
    }

    private static boolean validReceipt(SteeringReceipt receipt) {
        return receipt != null && receipt.id != null && !receipt.id.trim().isEmpty();
    }

    /** 只创建 GUI 事件，绝不向 Session.messages 或模型发送新用户消息。 */
    private void recordSteering(SteeringReceipt receipt, String originalText) {
        boolean first = events.steeringReceipt(receipt.id) == null;
        events.add(new EventList.Ev(first ? EventList.Kind.USER_SUPPLEMENT : EventList.Kind.STEERING_UPDATE,
                first ? (originalText == null ? "" : originalText) : null, receipt.copy()));
    }

    /** 上下文统计快照（used/max = 估算 token；估算线程推送，只读） */
    public static class ContextStat {
        public final int used;
        public final int max;
        public ContextStat(int used, int max) {
            this.used = used;
            this.max = max;
        }
    }

    public EventList eventList() { return events; }

    /** 恢复会话时把历史消息灌入事件流：正常 USER→USER_MESSAGE、ASSISTANT→THINKING/CONTENT/TOOL_CALL、
     *  TOOL→TOOL_RESULT；运行中引导精简为原位说明（详见双参重载），SYSTEM 跳过。模型正文与工具过程随历史重演 */
    public void replayHistory(List<Message> messages) {
        replayHistory(messages, null);
    }

    /** 重放历史到 GUI 事件流：只投影正常「用户↔助手」对话（AskUserQuestion 回答对与系统控制提示照常）。
     * 运行中引导/补充（m.supplement=true 或命中回执）原话保留在 session.messages 供模型上下文使用，回放时不逐条生成用户气泡；
     * 连续一串引导在原位合并成一条精简灰字说明（对齐 Claude Code 普通视图过滤 isMeta/isVisibleInTranscriptOnly、ZCode model-only 的模型/界面可见性分离）。
     * 绝不修改 session.messages 或调用方回执列表，也不触发运行时 listener。 */
    public synchronized void replayHistory(List<Message> messages, List<SteeringReceipt> receipts) {
        synchronized (runningChildIds) { runningChildIds.clear(); }
        Map<String, SteeringReceipt> byId = new LinkedHashMap<String, SteeringReceipt>();
        if (receipts != null) for (SteeringReceipt receipt : receipts) {
            if (!validReceipt(receipt)) continue;
            SteeringReceipt previous = byId.get(receipt.id);
            if (previous == null || !EventList.olderReceipt(receipt, previous)) byId.put(receipt.id, receipt.copy());
        }
        int skippedSteeringRun = 0;
        if (messages == null) messages = Collections.emptyList();
        for (Message m : messages) {
            if (m == null || m.role == null) continue;
            if (m.role == Message.Role.USER) {
                // 回答已由对应 TOOL 重演一次；这条消息只承载像素，不重复显示为新用户任务。
                if (m.toolImage && m.replyToToolCallId != null) continue;
                boolean control = m.origin == Message.Origin.TASK_CONTROL
                        || m.origin == Message.Origin.HISTORY_RECALL;
                // 运行中引导（无论带 supplement 标志还是仅靠 steeringId 命中回执）：模型上下文里保留，历史回放不生成引导气泡
                if (!control && (m.supplement || byId.get(m.steeringId) != null)) {
                    skippedSteeringRun++;
                    continue;
                }
                if (skippedSteeringRun > 0) { emitReplaySteeringSummary(skippedSteeringRun); skippedSteeringRun = 0; }
                events.add(new EventList.Ev(EventList.Kind.USER_MESSAGE,
                        ImagePart.displayText(m.images, m.content), null, null, null,
                        System.currentTimeMillis(), control));
            } else if (m.role == Message.Role.ASSISTANT) {
                if (skippedSteeringRun > 0) { emitReplaySteeringSummary(skippedSteeringRun); skippedSteeringRun = 0; }
                if (m.reasoningContent != null && !m.reasoningContent.isEmpty()) {
                    events.add(new EventList.Ev(EventList.Kind.THINKING, m.reasoningContent, null));
                }
                if (m.content != null && !m.content.trim().isEmpty()) {
                    // 思考内容先于正文重演：ChatView 的【思考】段只由 THINKING 事件驱动，
                    // 不重演则重启恢复后思考丢失（上下文完好，纯显示缺失）
                    events.add(new EventList.Ev(EventList.Kind.CONTENT, m.content, null));
                }
                if ((m.content != null && !m.content.trim().isEmpty())
                        || (m.reasoningContent != null && !m.reasoningContent.isEmpty())) onResponseEnd();
                // 工具调用逐个重演（含纯工具调用无正文消息），参数同运行时 onToolCall 格式
                if (m.toolCalls != null) {
                    for (ToolCall tc : m.toolCalls) {
                        if (tc == null || hiddenControlTool(tc.name)) continue;
                        events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, tc.name,
                                tc.arguments == null ? "{}" : tc.arguments, null, tc.id));
                    }
                }
            } else if (m.role == Message.Role.TOOL && m.name != null) {
                if (hiddenControlTool(m.name)) continue;
                // AskUserQuestion 的回答存于 TOOL 消息 output：先重演回答行（USER_SUPPLEMENT【输入】段）
                // 再 ✅ 行，恢复会话后提问与回答成对显示、顺序与运行时一致。
                // 例外：带 INVALID_PREFIX 的是「提不出提问内容」的失败输出（历史无成败标记），
                // 不能当成用户回答重演，只在 ✅ 行显示原因
                if ("AskUserQuestion".equals(m.name) && m.content != null && !m.content.trim().isEmpty()
                        && !m.content.startsWith(AskUserQuestionTool.INVALID_PREFIX)) {
                    events.add(new EventList.Ev(EventList.Kind.USER_SUPPLEMENT,
                            AskUserQuestionTool.answerForDisplay(m.content), null));
                }
                // 历史 TOOL 消息无成败标记（只存 output），统一按成功态重演，携带完整输出；调用 ID 原样带回
                String out = (m.content == null || m.content.trim().isEmpty()) ? "ok" : "ok\n" + m.content;
                events.add(new EventList.Ev(EventList.Kind.TOOL_RESULT, m.name, out, null, m.toolCallId));
            }
        }
        if (skippedSteeringRun > 0) emitReplaySteeringSummary(skippedSteeringRun);
        // 未写入 session.messages 的残留排队回执同样不在历史回放末尾补成假用户气泡（内容仍在 steeringSnapshot 中）
    }

    private void emitReplaySteeringSummary(int count) {
        events.add(new EventList.Ev(EventList.Kind.SYSTEM,
                count + " 条运行中引导已并入上下文（原文保留，回放不逐条展开）", null));
    }

    @Override public void onUserMessage(String text) {
        runningChildIds.clear();   // 新一轮开始：上一轮遗留的计数作废
        events.add(new EventList.Ev(EventList.Kind.USER_MESSAGE, text, null));
    }
    @Override public void onThinking(String delta) {
        events.add(new EventList.Ev(EventList.Kind.THINKING, delta, null));
        if (delta != null && !delta.isEmpty()) activity("thinking");
    }
    @Override public void onContent(String delta) {
        events.add(new EventList.Ev(EventList.Kind.CONTENT, delta, null));
        if (delta != null && !delta.isEmpty()) {
            activity("output");
            // 每段增量都通知（在模型回调线程上，可能很密）：界面用它估算吐字速率，由监听方自己节流
            java.util.function.Consumer<String> listener = outputDeltaListener;
            if (listener != null) listener.accept(delta);
        }
    }
    @Override public void onTaskCompletionTime(String line) { onSystem(line); }
    @Override public void onResponseEnd() {
        events.add(new EventList.Ev(EventList.Kind.RESPONSE_END, null, null));
        activity("idle");
    }
    @Override public void onToolCall(String name, JsonObject args) {
        if (hiddenControlTool(name)) return;
        events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, name,
                args == null ? "{}" : args.toString()));
    }
    @Override public void onToolCall(String callId, String name, JsonObject args) {
        if (hiddenControlTool(name)) return;
        events.add(new EventList.Ev(EventList.Kind.TOOL_CALL, name,
                args == null ? "{}" : args.toString(), null, callId));
        activity("tool:" + name);
        if ("AskUserQuestion".equals(name)) {
            // 问答卡要读结构化的问题与选项；提问紧跟在 ExitPlanMode 之后时，这是计划审批
            pendingAskArguments = args == null ? "{}" : args.toString();
            askAfterPlan = "ExitPlanMode".equals(lastToolName);
        } else {
            lastToolName = name;
        }
    }
    @Override public void onToolResult(String name, ToolResult result) {
        onToolResult(null, name, result);
    }
    @Override public void onToolOutput(String callId, String name, String chunk, boolean stderr) {
        if (hiddenControlTool(name) || chunk == null || chunk.isEmpty()) return;
        events.add(new EventList.Ev(EventList.Kind.TOOL_OUTPUT, chunk, stderr, null, callId));
    }
    @Override public void onToolResult(String callId, String name, ToolResult result) {
        if (hiddenControlTool(name)) return;
        String data;
        if (result == null) {
            data = "ok";
        } else if (result.ok) {
            // "ok" 前缀保持 ChatView 现有 ok 判断兼容；换行后接完整输出（可能为空串）
            data = "ok\n" + (result.output == null ? "" : result.output);
        } else {
            data = "error:" + (result.output == null ? "" : result.output);
        }
        events.add(new EventList.Ev(EventList.Kind.TOOL_RESULT, name, data, null, callId));
        if ("ExitPlanMode".equals(name)) lastPlanText = result == null ? null : result.output;
        activity("idle");
    }

    // ==================== 界面遥测：回合活动与相位（只供显示，不参与任何判定） ====================

    /** 回合活动回调：thinking=思考增量；output=正文增量；tool:<工具名>=工具执行中；idle=工具已返回；
     *  children:<n>=有 n 个子Agent在跑（优先于主 agent 的工具/思考）。SessionManager 注入。 */
    private volatile java.util.function.Consumer<String> activityListener;
    /** 最近一次对外通知的活动（只在变化时通知：流式增量很密，界面不需要每个增量都刷新） */
    private volatile String lastActivity;
    /** 主 agent 当前活动；children 为空时直接对外显示 */
    private volatile String mainActivity = "idle";
    /** 在跑的子Agent ID：来自带 ID 的 START/DONE 子事件，新用户消息到达时清空 */
    private final Set<String> runningChildIds =
            Collections.synchronizedSet(new HashSet<String>());

    public void setActivityListener(java.util.function.Consumer<String> l) { this.activityListener = l; }

    /** 最近一次对外通知的活动：切换会话时状态条据此恢复，不必等下一次活动变化 */
    public String lastActivity() { return lastActivity; }

    /** 每段正文增量回调（模型回调线程） */
    private volatile java.util.function.Consumer<String> outputDeltaListener;

    public void setOutputDeltaListener(java.util.function.Consumer<String> l) { this.outputDeltaListener = l; }

    /** 内核相位回调（AgentUi.onPhase）：verifying=完成度门禁核验中；children=等待后台子Agent返回；null=结束 */
    private volatile java.util.function.Consumer<String> phaseListener;

    public void setPhaseListener(java.util.function.Consumer<String> l) { this.phaseListener = l; }

    @Override public void onPhase(String phase) {
        java.util.function.Consumer<String> listener = phaseListener;
        if (listener != null) listener.accept(phase);
    }

    // ==================== 提问结构（点选问答卡用，路线图 T04） ====================

    /** 挂起中的 AskUserQuestion 调用的参数原文；null=当前没有挂起的提问 */
    private volatile String pendingAskArguments;
    /** 提问前一个工具调用是 ExitPlanMode：这一问是计划审批 */
    private volatile boolean askAfterPlan;
    /** ExitPlanMode 返回的计划正文（问答卡里折叠展示） */
    private volatile String lastPlanText;
    private volatile String lastToolName;

    /** 挂起中的提问（问题、选项、是否多选、批量子问）；没有或参数无法规范化时为 null，界面退回到打字回答 */
    public com.minion.core.tools.AskUserQuestionTool.Ask pendingAsk() {
        String arguments = pendingAskArguments;
        if (arguments == null) return null;
        try { return com.minion.core.tools.AskUserQuestionTool.normalize(arguments); }
        catch (RuntimeException unusable) { return null; }
    }

    /** 这一问是不是计划审批：模型先提交计划（ExitPlanMode），紧接着请求批准 */
    public boolean askFollowsPlan() { return pendingAskArguments != null && askAfterPlan; }

    /** 最近一次 ExitPlanMode 返回的计划正文；没有为 null */
    public String lastPlanText() { return lastPlanText; }

    private void activity(String next) {
        mainActivity = next == null ? "idle" : next;
        publishActivity();
    }

    private void publishActivity() {
        int children;
        synchronized (runningChildIds) { children = runningChildIds.size(); }
        String next = children > 0 ? "children:" + children : mainActivity;
        if (java.util.Objects.equals(next, lastActivity)) return;
        lastActivity = next;
        java.util.function.Consumer<String> listener = activityListener;
        if (listener != null) listener.accept(next);
    }

    /** Internal orchestration remains durable in task/event storage but does not pollute chat. */
    static boolean hiddenControlTool(String name) {
        if (name == null) return false;
        String normalized=name.toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("agentcontrol") || normalized.equals("todowrite") || normalized.equals("todoread")
                || normalized.equals("discovertools") || normalized.equals("context")
                || normalized.equals("skill");
    }
    @Override public void onSubAgentStart(String description) {
        events.add(new EventList.Ev(EventList.Kind.SUB_AGENT_START, description, null));
    }
    @Override public void onChildEvent(String id,String kind,String text,Object data) {
        EventList.Kind type;
        if ("START".equals(kind)) type=EventList.Kind.SUB_AGENT_START;
        else if ("DONE".equals(kind)) type=EventList.Kind.SUB_AGENT_DONE;
        else type=EventList.Kind.valueOf(kind);
        events.add(new EventList.Ev(type,text,data,id));
        if (id != null && ("START".equals(kind) || "DONE".equals(kind))) {
            synchronized (runningChildIds) {
                if ("START".equals(kind)) runningChildIds.add(id); else runningChildIds.remove(id);
            }
            publishActivity();
        }
    }
    @Override public void onSubAgentDelta(String delta) {
        events.add(new EventList.Ev(EventList.Kind.SUB_AGENT_DELTA, delta, null));
    }
    @Override public void onSubAgentDone(String summary) {
        events.add(new EventList.Ev(EventList.Kind.SUB_AGENT_DONE, summary, null));
    }
    @Override public void onStatsLine(String line) {
        events.add(new EventList.Ev(EventList.Kind.STATS, line, null));
    }
    @Override public void onError(String message) {
        events.add(new EventList.Ev(EventList.Kind.ERROR, message, null));
    }
    @Override public void onWarning(String message) {
        events.add(new EventList.Ev(EventList.Kind.WARNING, message, null));
    }
    @Override public void onUserSupplement(String text) {
        events.add(new EventList.Ev(EventList.Kind.USER_SUPPLEMENT, text, null));
    }
    /** 系统行（斜杠命令结果等 GUI 本地事件；非 AgentUi 接口方法，仅命令分发路径使用） */
    public void onSystem(String text) {
        events.add(new EventList.Ev(EventList.Kind.SYSTEM, text, null));
    }
    @Override public void onAskUserStart(String question) {
        if (askStateListener != null) askStateListener.accept(question);
    }
    @Override public void onAskUserDone(String answer) {
        if (askStateListener != null) askStateListener.accept(null);
        pendingAskArguments = null;   // 这一问已经回答完（或被中断），问答卡收起
        // 回答入事件流（USER_SUPPLEMENT 渲染为【输入】段）：消息区提问「❓ 模型向你提问」与回答成对显示；
        // 空回答不投递，与「输入为空不发」一致
        if (answer != null && !answer.isEmpty()) onUserSupplement(answer);
    }
    @Override public void onCompressingChanged(boolean compressing) {
        if (compressingStateListener != null) compressingStateListener.accept(compressing);
    }

    @Override public void onRetryProgress(RetryProgress p) {
        if (retryStateListener != null) retryStateListener.accept(p);
    }

    @Override public void onContextStats(int used, int max) {
        if (contextStatsListener != null) contextStatsListener.accept(new ContextStat(used, max));
    }
    @Override public void onArtifactCreated(String path) {
        if(path==null||path.trim().isEmpty())return;
        events.add(new EventList.Ev(EventList.Kind.ARTIFACT,path,null));
        if (artifactListener != null) artifactListener.accept(path);
    }
    public void replayArtifacts(java.util.List<com.minion.core.agent.GeneratedArtifact> artifacts) {
        if(artifacts==null)return;
        int count = 0;
        for(com.minion.core.agent.GeneratedArtifact a:artifacts)
            if(com.minion.gui.artifact.ArtifactSelection.presentable(a))count++;
        // Saved artifacts are already indexed in the workspace. Don't append a
        // wall of old paths after the restored transcript.
        if(count>0)events.add(new EventList.Ev(EventList.Kind.ARTIFACT_ARCHIVE,Integer.toString(count),null));
    }
}
