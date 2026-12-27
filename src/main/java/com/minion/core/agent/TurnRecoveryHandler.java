package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.context.ContextManager;
import com.minion.core.context.AutoMemoryExtractor;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.llm.UsageTracker;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.storage.HistoryArchive;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 模型请求外围的恢复（W17 从 AgentLoop 拆出）：模型降级链与切换器、流式请求与断线续写、被打断回复的识别、
 * 失败后的重试退避与进度提示、请求观测上报、压缩结果采纳与「压缩中」提示。
 * 主循环的相位方法（callModelWithRetry / classifyStreamOutcome）由 AgentLoopPhaseContractTest 按源码核对，留在 AgentLoop。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 AgentLoop 里，经 agentLoop 读写；AgentLoop 上留一行转调。
 */
final class TurnRecoveryHandler {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final AgentLoop agentLoop;

    TurnRecoveryHandler(AgentLoop agentLoop) { this.agentLoop = agentLoop; }

    /** §1.3 配置降级链（逗号分隔模型名）与切换器；switcher 负责替换本会话客户端（不得用 ModelManager.setCurrent 污染新会话默认） */
    public void setModelFallback(String chainCsv, java.util.function.UnaryOperator<String> switcher) {
        agentLoop.fallbackChain = chainCsv == null || chainCsv.trim().isEmpty()
                ? new String[0] : chainCsv.trim().split("[,，\\s]+");
        agentLoop.fallbackSwitch = switcher;
    }

    /** 链中当前 override 之后的下一个模型；无可用项返回 null */
    String nextFallbackModel() {
        String current = agentLoop.session.modelOverride;
        String[] chain = agentLoop.fallbackChain;
        int start = 0;
        if (current != null)
            for (int i = 0; i < chain.length; i++)
                if (current.equals(chain[i])) { start = i + 1; break; }
        for (int i = start; i < chain.length; i++)
            if (chain[i] != null && !chain[i].isEmpty()) return chain[i];
        return null;
    }

    boolean adoptCompaction(List<Message> before, List<Message> compacted) {
        boolean ledgerOn=agentLoop.costLedgerEnabled();
        long costBefore=ledgerOn&&before!=null?com.minion.core.context.TokenCounter.estimateMessages(before):0L;
        boolean adopted=agentLoop.compaction.adoptCompaction(before,compacted);
        if(adopted){
            agentLoop.clearFixedRecall();
            if(agentLoop.contextManager!=null)agentLoop.contextManager.clearObservedRequestTokens();
            if(ledgerOn){long costAfter=com.minion.core.context.TokenCounter.estimateMessages(agentLoop.session.messages);agentLoop.session.costLedger().recordCompaction(costBefore,costAfter);}
        }
        return adopted;
    }

    /** 请求观测只做记录：无界面模式写 stream-json，界面不实现；观测自身出错不能影响请求结果。 */
    void reportModelRequest(String finish, Usage usage, LlmException error, long durationMs,
                                    long firstDeltaMs, List<ToolCall> toolCalls) {
        try {
            ModelRequestObservation observation=ModelRequestObservation.of(finish,usage,error,durationMs,firstDeltaMs,
                    toolCalls==null?0:toolCalls.size());
            observation.taskId(agentLoop.session.taskState==null?null:agentLoop.session.taskState.id);
            com.minion.core.diagnostics.LocalMetrics.recordModel(observation);
            agentLoop.ui.onModelRequest(observation);
        } catch (RuntimeException ignored) { }
    }

    void streamChat(List<Message> request, com.minion.core.llm.StreamHandler handler,
                            boolean withoutThinking, boolean forAction) throws LlmException {
        List<JsonObject> schemas = ToolSchemaVisibilitySupport.selectToolsForRequest(agentLoop);
        if(agentLoop.cacheBreakDetectEnabled)agentLoop.cacheBreakDetector.beforeRequest(agentLoop.session.modelName,
                request.isEmpty()||request.get(0).content==null?"":request.get(0).content,
                request.size()<2||request.get(1).content==null?"":request.get(1).content,schemas.toString());
        agentLoop.lastRequestSchemaTokens=com.minion.core.context.ContextBudget.estimate(java.util.Collections.<Message>emptyList(),schemas).schema;
        if(agentLoop.contextManager!=null)agentLoop.contextManager.requestOverhead(request,agentLoop.contextManager.prepareForRequest(agentLoop.session.messages),agentLoop.lastRequestSchemaTokens);
        agentLoop.budgetText=com.minion.core.context.ContextBudget.describe(request,schemas,
                agentLoop.contextManager==null?0:agentLoop.contextManager.configuredMaxTokens(),agentLoop.contextManager==null?0:agentLoop.contextManager.maxTokens(),
                agentLoop.contextManager==null?0:agentLoop.contextManager.autoCompressAtTokens(),agentLoop.session.contextProfile);
        SteeringTracker.Request delivery;
        List<SteeringReceipt> sending;
        synchronized(agentLoop.steeringFence) {
            delivery=SteeringTracker.snapshot(agentLoop.session,request,agentLoop.steeringEpoch);
            sending=SteeringTracker.sending(agentLoop.session,delivery);
        }
        agentLoop.sessionLifecycle.publishSteering(sending,delivery.sessionId,delivery.epoch);
        final com.minion.core.llm.StreamHandler downstream=handler;
        handler=new com.minion.core.llm.StreamHandler() {
            public boolean shouldStopResponse(){return downstream.shouldStopResponse();}
            public void onThinking(String delta){if(delta!=null&&!delta.isEmpty())agentLoop.sessionLifecycle.steeringFeedback(delivery,true);downstream.onThinking(delta);}
            public void onContent(String delta){if(delta!=null&&!delta.isEmpty())agentLoop.sessionLifecycle.steeringFeedback(delivery,true);downstream.onContent(delta);}
            public void onToolCallDelta(){agentLoop.sessionLifecycle.steeringFeedback(delivery,true);downstream.onToolCallDelta();}
            public void onUsage(Usage usage){downstream.onUsage(usage);}
            public void onFinish(String reason,Usage usage,List<ToolCall> calls){
                agentLoop.sessionLifecycle.steeringFeedback(delivery,java.util.Arrays.asList("stop","tool_calls","length","content_filter","function_call").contains(reason));
                downstream.onFinish(reason,usage,calls);
            }
            public void onError(LlmException error){agentLoop.sessionLifecycle.steeringFeedback(delivery,false);downstream.onError(error);}
        };
        try {
        ModelRequestAdmission gate = agentLoop.admissionEnabled ? agentLoop.turnDriver.admission() : null;
        if (gate != null && !gate.awaitPermit(ModelRequestAdmission.MAX_CLOSE_MS))
            throw new com.minion.core.llm.LlmRecovery.Failure(
                    com.minion.core.llm.LlmRecovery.Category.RATE_LIMIT,
                    LlmException.Type.RATE_LIMIT,
                    "等待端点限流准入超时；本轮不发送请求", true, 429, null);
        agentLoop.runBudget.beginRequest();
        agentLoop.rootStreamThread=Thread.currentThread();
        agentLoop.streamInFlight=true;   // 只有下面这一次主模型的流式请求，运行中引导可以直接取消
        try {
        // 排队等端点放行、建请求的途中来了运行中引导：手上这个请求已经旧了，不发（与等待中被中断同样按「已取消、不发请求」处理），
        // 回到轮循环先读引导。检查放在 streamInFlight=true 之后：此后才到的引导若没在这里拦住，就一定会看到 streamInFlight 并取消本次请求
        if (agentLoop.steerDeliveredImmediately() && agentLoop.steerArrivedSinceRoundStart() && agentLoop.hasPendingSupplements())
            throw new com.minion.core.llm.LlmRecovery.Failure(com.minion.core.llm.LlmRecovery.Category.CANCELLED,
                    LlmException.Type.NETWORK, "请求发出前收到运行中引导，本次不发", false, 0, null);
        if (forAction && !schemas.isEmpty()) {
            agentLoop.ui.onWarning("模型连续只返回执行计划，正在切换工具动作恢复；工具仍按原权限确认执行");
            DiagnosticLog.info("agent-continue", "reason=action_protocol_recovery");
            agentLoop.llm.streamChatForAction(request, schemas, handler);
        } else if (withoutThinking) agentLoop.llm.streamChatWithoutThinking(request, schemas, handler);
        else agentLoop.llm.streamChat(request, schemas, handler);
        agentLoop.p0Recovery.markHostFactsSent(); // P0-A：请求正常交给模型后推进宿主事实防重复注入水位
        } catch (LlmException rateLimited) {
            // 限流/过载：把端点关一会儿，并行的子 Agent 与其它会话请求排队等，不再各自撞端点
            if (gate != null && ModelRequestAdmission.isRateLimit(rateLimited))
                gate.noteRateLimited(rateLimited.retryAfterMs, agentLoop.retryPolicy.delayMs(1), rateLimited.httpCode > 0 ? String.valueOf(rateLimited.httpCode) : "overloaded");
            throw rateLimited;
        } finally { agentLoop.streamInFlight=false; agentLoop.rootStreamThread=null; }
        } finally {agentLoop.sessionLifecycle.steeringFeedback(delivery,false);}
    }

    static boolean isNormalStopFinish(String finish) {
        if (finish == null) return false;
        String lower = finish.trim().toLowerCase(java.util.Locale.ROOT);
        return "stop".equals(lower) || "end_turn".equals(lower)
                || "eos".equals(lower) || "stop_sequence".equals(lower);
    }

    static boolean looksLikeInterruptedReply(String text) {
        if (text == null) return false;
        String s = text.trim();
        if (s.isEmpty() || AgentLoop.hasTaskCompleteMarker(s)) return false;
        if (s.split("```", -1).length % 2 == 0) return true;
        String withoutCode = s.replaceAll("(?s)```.*?```", "").trim();
        if (withoutCode.matches("(?s).*(?:但|但是|因为|由于|并且|以及|不过|然而|而|所以|因此|:|：|,|，|;|；|、)$")
                || withoutCode.matches("(?is).*\\b(?:then|but|because|and|however)$")) return true;
        if (countChar(withoutCode, '（') > countChar(withoutCode, '）')
                || countChar(withoutCode, '(') > countChar(withoutCode, ')')) return true;
        if (withoutCode.length() > 600 && !withoutCode.matches("(?s).*[。！？.!?\\]}>）)”\"'’』》*`|%]$")) {
            int nl = withoutCode.lastIndexOf('\n');
            String lastLine = (nl >= 0 ? withoutCode.substring(nl + 1) : withoutCode).trim();
            boolean structuredLastLine = lastLine.matches(
                    "^(?:[-*+•·]|\\d+[.、)）]|[一二三四五六七八九十]+[、.）)]|（[一二三四五六七八九十0-9]+）|\\([0-9a-zA-Z]+\\)|#+|\\|>?).*");
            if (!structuredLastLine && lastLine.length() > 160) {
                return true;
            }
        }
        return false;
    }

    static int countChar(String s, char target) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == target) count++;
        return count;
    }

    /** 可中断等待：100ms 小片轮询 interrupted 标志（interrupt() 只设标志不中断线程，
     *  直接 sleep 无法及时响应停止；返回 false 表示用户已中断） */
    boolean sleepWithInterruptCheck(long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (agentLoop.interrupted) return false;
            Thread.sleep(Math.min(100, end - System.currentTimeMillis()));
        }
        return !agentLoop.interrupted;
    }

    /** 中断时把已收到的流式内容补进历史；不含 toolCalls（切断的 tool_calls 流不可信）。
     *  正文未到达时（仅思考）不入历史：仅 reasoning_content 无 content/tool_calls 的
     *  assistant 消息回传会 400（DeepSeek 思考模式硬性要求）。 */
    void appendPartialAssistant(StringBuilder content, StringBuilder thinking) {
        if (!StreamRecoveryPolicy.hasVisibleText(content)) return;
        Message assistantMsg = Message.assistant(content.toString());
        assistantMsg.reasoningContent = thinking.length() == 0 ? null : thinking.toString();
        agentLoop.appendLive(assistantMsg);
    }

    void reportRetryProgress(RetryProgress progress) {
        agentLoop.session.taskState.runtimePhase=progress.attempt>0?"retrying":null;
        agentLoop.ui.onRetryProgress(progress);
    }

    void notifyCompressing(boolean active) {
        if(active)agentLoop.compressionStartedNanos=System.nanoTime();
        else if(agentLoop.compressionStartedNanos!=0){agentLoop.phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.COMPRESSION,AgentLoop.elapsedMs(agentLoop.compressionStartedNanos));agentLoop.compressionStartedNanos=0;}
        agentLoop.ui.onCompressingChanged(active);
    }

}
