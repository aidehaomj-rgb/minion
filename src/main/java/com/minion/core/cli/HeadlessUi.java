package com.minion.core.cli;

import com.minion.core.llm.ImagePart;
import com.minion.core.tools.ToolResult;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Headless UI（§12）：收集 AgentLoop 回调供 CLI 输出——无 JavaFX。
 * 正文增量经 StreamJsonProtocol 转发；错误/警告到 stderr。
 */
public final class HeadlessUi implements com.minion.core.agent.AgentUi {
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
    @Override public void onWarning(String message) { warnings.add(message); }
    @Override public void onError(String message) { errors.add(message); }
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
    private static String clip(String value,int max){
        if(value==null)return "";
        return value.length()<=max?value:value.substring(0,max)+"…";
    }
}
