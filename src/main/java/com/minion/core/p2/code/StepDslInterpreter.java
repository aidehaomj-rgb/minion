package com.minion.core.p2.code;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;

/**
 * 通用 code mode 的安全替代占位：纯 Java 受限步骤 DSL 校验/解释接口（本质是白名单动作编排，与声明式批次统一）。
 * 不引入 JS/Python/Jython/Node 运行时，不执行任意脚本代码。
 */
public interface StepDslInterpreter {
    /** 仅校验 DSL 白名单与步骤结构，不执行动作。 */
    void validate(JsonObject request);

    /** 独立开关保护的生产式入口（系统属性 minion.p2.codeModeDsl.enabled 默认 false，关闭时拒绝执行）。 */
    ToolResult execute(JsonObject request);

    /** 供基准与宿主显式编排调用的内部执行（仍走白名单工具与声明式批次同一执行链）。 */
    ToolResult executeInternal(JsonObject request);
}
