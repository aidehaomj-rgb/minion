package com.minion.core.p2.code;

import com.google.gson.JsonObject;
import com.minion.core.p2.BatchStepException;
import com.minion.core.p2.BatchReferenceResolver;
import com.minion.core.p2.BatchStepSupport;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.computeruse.ComputerBatch;

/**
 * 白名单步骤 DSL 解释器：不解析/执行任意编程语言，直接复用 ComputerBatch 的白名单工具集与扩展预检，
 * 并强制以声明式批次扩展语义运行（步骤引用、expect、ActionLedger、onError 停止非幂等写）。
 */
public final class WhitelistDslInterpreter implements StepDslInterpreter {
    public static final String ENABLE_PROP = "minion.p2.codeModeDsl.enabled";
    private final ComputerBatch batch;

    public WhitelistDslInterpreter(ComputerBatch batch) { this.batch = batch; }

    @Override public void validate(JsonObject request) {
        if (request == null || request.get("steps") == null || !request.get("steps").isJsonArray())
            throw new BatchStepException(BatchStepSupport.SCHEMA_INVALID, "受限 DSL 必须包含 steps 数组（白名单步骤编排）");
        // 借 ComputerBatch 的扩展预检（白名单 Mouse/Keyboard/Window/Screen + id/onError/expect/引用）：
        // 经 ComputerBatch 提供静态校验入口或临时执行前校验——这里直接校验元数据与引用结构。
        com.google.gson.JsonArray steps = request.getAsJsonArray("steps");
        if (steps.size() < 1 || steps.size() > 20)
            throw new BatchStepException(BatchStepSupport.SCHEMA_INVALID, "受限 DSL 步骤数须为 1..20");
        java.util.Map<String, Integer> order = BatchStepSupport.validateStepMeta(steps, false);
        for (int i = 0; i < steps.size(); i++) {
            JsonObject s = steps.get(i).getAsJsonObject();
            String tool = s.has("tool") && s.get("tool").isJsonPrimitive() ? s.get("tool").getAsString() : "";
            if (!"Mouse".equals(tool) && !"Keyboard".equals(tool) && !"Window".equals(tool) && !"Screen".equals(tool))
                throw new BatchStepException(BatchStepSupport.SCHEMA_INVALID, "受限 DSL 工具不在白名单（Mouse/Keyboard/Window/Screen）: " + tool);
            com.minion.core.p2.BatchReferenceResolver.validateReferences(s.get("args"), order, i);
        }
    }

    @Override public ToolResult execute(JsonObject request) {
        if (!Boolean.getBoolean(ENABLE_PROP))
            return ToolResult.errorWithoutSideEffects("受限步骤 DSL 独立开关默认关闭（-D" + ENABLE_PROP + "=false），未执行任何步骤");
        return executeInternal(request);
    }

    @Override public ToolResult executeInternal(JsonObject request) {
        validate(request);
        batch.setExtendedSchemaEnabled(() -> true);
        return batch.execute(request);
    }
}
