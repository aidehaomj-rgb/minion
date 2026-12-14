package com.minion.core.cli;

import com.minion.core.agent.ModelRequestObservation;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.ToolBatchObservation;
import com.minion.core.llm.ImagePart;
import com.minion.core.tools.ToolResult;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Headless UI（§12）：收集 AgentLoop 回调供 CLI 输出——无 JavaFX。
 * 正文增量经 StreamJsonProtocol 转发；错误/警告到 stderr。
 *
 * <p>请求级观测（Win7 内网适配 T3）在这里落进 stream-json：每次模型请求的 finish_reason / 耗时 / token、
 * 多调用工具批的执行方式、子 Agent 的起止与工具调用、上下文压缩。冒烟与评测只读轨迹文件就能逐条核对，
 * 不必再翻日志；界面模式没有这些事件。
 */
public final class HeadlessUi implements com.minion.core.agent.AgentUi {
    /** 子 Agent 事件里写进轨迹的类型：起止、工具调用与结果、告警和错误。正文 / 思考增量与流式输出不写（量大且无核对价值） */
    private static final Set<String> CHILD_KINDS = new HashSet<String>(Arrays.asList(
            "START", "DONE", "TOOL_CALL", "TOOL_RESULT", "WARNING", "ERROR"));
    public final List<String> warnings = new CopyOnWriteArrayList<String>();
    public final List<String> errors = new CopyOnWriteArrayList<String>();
    private final StreamJsonProtocol protocol;
    private final String sessionId;

    public HeadlessUi(StreamJsonProtocol protocol, String sessionId) {
        this.protocol = protocol;
        this.sessionId = sessionId;
    }

    @Override public void onContent(String delta) {
        if (protocol != null) protocol.textDelta(sessionId, delta);
    }
    /** 警告 / 错误除了留在列表里还打到 stderr：以前只收不显，-p 模式下请求重试、核验失败全都看不见；
     *  评测把 stderr 收进 <用例>.err.log，用例失败时有据可查（Win7 内网适配 T3） */
    @Override public void onWarning(String message) {
        warnings.add(message);
        System.err.println("[minion] 警告: " + message);
    }
    @Override public void onError(String message) {
        errors.add(message);
        System.err.println("[minion] 错误: " + message);
    }
    @Override public void onToolCall(String callId,String name,JsonObject args){
        if(protocol!=null){
            protocol.toolProgress(sessionId,callId,name,"start",args==null?"":clip(args.toString(),4000));
            // 不在这里发 requires_action：那是“正在等人”的意思。以前每次工具调用（含只读、已放行的）都发一次，
            // 按协议语义实现的 SDK 宿主会把每次调用都当成等待人工动作，并行工具时状态来回跳（2026-12-01 审查）
        }
    }
    /** 只有真的在等用户回答时才告诉宿主 requires_action；回答完回到 running */
    @Override public void onAskUserStart(String question){
        if(protocol!=null)protocol.sessionStateChanged(sessionId,"requires_action");
    }
    @Override public void onAskUserDone(String answer){
        if(protocol!=null)protocol.sessionStateChanged(sessionId,"running");
    }
    @Override public void onToolResult(String callId,String name,ToolResult result){
        if(protocol!=null){
            protocol.toolProgress(sessionId,callId,name,result!=null&&result.ok?"success":"error",
                    result==null?"":clip(result.preview(),4000));
            protocol.sessionStateChanged(sessionId,"running");
        }
    }
    @Override public void onModelRequest(ModelRequestObservation observation){
        if(protocol!=null)protocol.modelRequest(sessionId,"root",observation);
    }
    @Override public void onChildModelRequest(String childId,ModelRequestObservation observation){
        if(protocol!=null)protocol.modelRequest(sessionId,"child:"+childId,observation);
    }
    @Override public void onToolBatch(ToolBatchObservation batch){
        if(protocol!=null)protocol.toolBatch(sessionId,batch);
    }
    @Override public void onRetryProgress(RetryProgress progress){
        if(protocol!=null&&progress!=null&&progress.attempt>0)
            protocol.retry(sessionId,progress.attempt,progress.httpCode,progress.label,progress.body);
    }
    @Override public void onChildEvent(String id,String kind,String text,Object data){
        if(protocol!=null&&CHILD_KINDS.contains(kind))protocol.childEvent(sessionId,id,kind,clip(text,2000));
    }
    @Override public void onCompressingChanged(boolean compressing){
        if(protocol!=null)protocol.compaction(sessionId,compressing);
    }
    /** 能力补齐 WP7：microcompact 清理了多少条旧工具结果（它改的是持久会话）。只记条数 */
    @Override public void onMicrocompact(int cleaned){
        if(protocol!=null&&cleaned>0)protocol.microcompact(sessionId,cleaned);
    }
    /** WP20 §9.4：清单提交成功之后才到这里（内核保证「校验 → 改内存 → 落盘 → 发事件」的顺序，失败不发） */
    @Override public void onTaskBoardChanged(TaskBoardEvent event){
        if(protocol!=null&&event!=null)protocol.todoUpdated(event);
    }
    private static String clip(String value,int max){
        if(value==null)return "";
        return value.length()<=max?value:value.substring(0,max)+"…";
    }
}
