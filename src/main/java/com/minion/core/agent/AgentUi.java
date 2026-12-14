package com.minion.core.agent;

public interface AgentUi {
    /** External wait is not a model request, retry or a completed task. */
    default void onExternalWaitChanged(boolean waiting, String jobId) {
        if(waiting)onWarning("等待外部作业完成（不重复提交）："+jobId);
    }
    default void onUserMessage(String text) { }
    default void onThinking(String delta) { }
    default void onContent(String delta) { }
    /** 一次模型响应结束（不代表主任务完成），供界面折叠思考和分隔后续响应。 */
    default void onResponseEnd() { }
    /** Host-generated completion metadata, not a new model response. */
    default void onTaskCompletionTime(String line) { onContent("\n\n" + line); onResponseEnd(); }
    default void onToolCall(String name, com.google.gson.JsonObject args) { }
    default void onToolResult(String name, com.minion.core.tools.ToolResult result) { }
    /** 带调用 ID 的工具通知：界面把同一次调用的发起与返回合并为一行（主 agent 的只读并行批次可能乱序返回，
     *  只按工具名配不上对）。默认转发到旧回调，只实现旧回调的宿主行为不变。 */
    default void onToolCall(String callId, String name, com.google.gson.JsonObject args) { onToolCall(name, args); }
    default void onToolResult(String callId, String name, com.minion.core.tools.ToolResult result) { onToolResult(name, result); }
    /** Incremental stdout/stderr for a running tool. This is telemetry only; the final ToolResult remains authoritative. */
    default void onToolOutput(String callId, String name, String chunk, boolean stderr) { }
    /** 回合相位提示，只供界面遥测，不影响任何判定：verifying=完成度门禁核验中，children=等待后台子Agent返回；
     *  null=回到没有特定相位。成对发出。 */
    default void onPhase(String phase) { }
    default void onSubAgentStart(String description) { }
    default void onSubAgentDelta(String delta) { }
    default void onSubAgentDone(String summary) { }
    /** 带稳定子任务标识的独立消息通道，旧实现继续通过原回调接收。 */
    default void onChildEvent(String id, String kind, String text, Object data) {
        if ("START".equals(kind)) onSubAgentStart(text);
        else if ("CONTENT".equals(kind)) onSubAgentDelta(text);
        else if ("DONE".equals(kind)) onSubAgentDone(text);
    }
    /** WP20 §9.4：任务清单或对账状态变了。提交成功之后才发，不触发模型轮；界面据此立即刷新任务面板，SDK 据此发 todo 事件。 */
    default void onTaskBoardChanged(TaskBoardEvent event) { }
    default void onStatsLine(String line) { }
    default void onError(String message) { }
    default void onWarning(String message) { }
    /** 运行中用户补充（UI 事件在点击时发一次；历史注入不再发） */
    default void onUserSupplement(String text) { }
    /** Technical main-model delivery only, not understanding, execution or task completion. */
    default void onSteeringReceipt(SteeringReceipt receipt) { }
    /** 路线图 T16：意图守卫认为该任务有歧义或跨多文件/多阶段（仅 HINT/GATE 档位会发；界面据此给非阻塞建议条） */
    default void onIntentGuard(IntentGuardNotice notice) { }
    /** AskUserQuestion 工具开始挂起等待回答 */
    default void onAskUserStart(String question) { }
    /** AskUserQuestion 收到回答（answer 为回答文本；中断路径不回调，由运行态复位兜底） */
    default void onAskUserDone(String answer) { }
    /** 上下文压缩进行中（true=开始，false=结束；同步阻塞压缩前后成对发出） */
    default void onCompressingChanged(boolean compressing) { }
    /** microcompact 真的清理了会话历史（cleaned ≥ 1）：较早的可再生工具结果已被换成占位符并落盘，关掉开关不会恢复。
     *  只做记录，不影响任何判定；界面不实现（只有时间轴与无界面 stream-json 各记一条），评测据此看出哪一臂动过持久会话
     *  （能力补齐 WP7） */
    default void onMicrocompact(int cleaned) { }
    /** 上下文统计推送（used/max = 估算 token；关键节点：消息入历史/回复完成/工具结果/压缩完成/轮次结束） */
    default void onContextStats(int used, int max) { }
    /** 生成了可在工作区预览的文件（当前用于任务 Markdown 报告） */
    default void onArtifactCreated(String path) { }
    /** 瞬时错误长重试进度（attempt ≥ 1 进入/更新重试态，httpCode/body 为最近一次失败信息；
     *  attempt == 0 退出重试态恢复轮换） */
    default void onRetryProgress(RetryProgress p) { }
    /** 主 Agent 的一次模型请求结束（成功 / 失败 / 被中断都算）。只做记录，不影响任何判定；界面不实现，
     *  无界面模式写进 stream-json 供冒烟与评测逐条核对 finish_reason、耗时与 token（Win7 内网适配 T3）。 */
    default void onModelRequest(ModelRequestObservation observation) { }
    /** 子 Agent 的一次模型请求结束，childId 是稳定的子任务标识。单独一个回调而不走 onChildEvent：
     *  界面的 EventList.Kind 按名字解析事件类型，新类型会抛异常。 */
    default void onChildModelRequest(String childId, ModelRequestObservation observation) { }
    /** 主 Agent 一轮里的多个工具调用执行完（单调用的批次不发）。只做记录；界面不实现。 */
    default void onToolBatch(ToolBatchObservation batch) { }
    /** StopGate 对本轮候选回复的判定（每次门禁评估后发一次，completed 之外的 status 也发）。只做记录，不影响判定；界面不实现。 */
    default void onStopDecision(StopGate.Decision decision) { }
    /** 这一轮怎么结束的统一出口记录（WP21 §10.2；每轮结束时发一次，被 Hook 拦下、没发请求就结束的也发）。只做记录，界面不实现。 */
    default void onTerminalDecision(TerminalDecision decision) { }
    /**
     * 一次主模型请求的 KV 前缀情况（W18 时间轴；只做记录，界面不实现）。每次请求结束都发：change 为 null = 稳定前缀
     * 没变、也没检测到命中骤降；{@link com.minion.core.llm.PromptCacheBreakDetector#PREFIX_CHANGED_CAUSE} = 稳定前缀
     * 相对上一轮变了；其余是检测到一次命中骤降时的归因文案（previousHit / hit 为骤降前后的 token）。cacheHit 是接口
     * 报的本轮缓存命中 token，没报为 -1。关着缓存打破检测（cost.cachebreak.detect）时不发。
     */
    default void onCachePrefix(String change, long previousHit, long hit, long cacheHit) { }
}
