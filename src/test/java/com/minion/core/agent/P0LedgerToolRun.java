package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolResult;

/**
 * 测试桥：别的包里的用例经生产装配的 {@code ToolExecutor} 跑一次工具调用——P0-A 账本的两个挂载点
 * （{@code RecoverySupport.beforeToolExecution} / {@code afterToolExecution}）、权限门禁、执行守卫都在这一条路上。
 * 工具要先登记进这个循环的工具注册表；账本在 {@code loop.actionLedger()}。
 */
public final class P0LedgerToolRun {
    private P0LedgerToolRun() { }

    /** 按模型给出的调用原样跑一遍（callId 进账本的 toolCallId 属性，用它找到这一条记录） */
    public static ToolResult run(AgentLoop loop, String callId, String toolName, JsonObject args) throws Exception {
        ToolCall call = new ToolCall();
        call.id = callId;
        call.name = toolName;
        call.arguments = args.toString();
        return loop.toolExecutor.runOneToolInScope(call, new AgentLoop.ToolOwner(loop));
    }
}
