package com.minion.core.p2;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.agent.ActionLedger;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;
import com.minion.core.tools.computeruse.ComputerBatch;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserBatchTool;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** P2 声明式批次共享预检、开关与生产账本绑定辅助（不改 AgentLoop 调度结构，只经 bindRegistry 挂账本与配置读取）。 */
public final class BatchStepSupport {
    public static final String EXT_PROP = "minion.tools.batch.extendedSchema";

    public static final String SCHEMA_INVALID = "BATCH_SCHEMA_INVALID";
    public static final String EXT_DISABLED = "BATCH_EXTENSION_DISABLED";

    private BatchStepSupport() { }

    public static boolean systemExtendedEnabled() { return Boolean.getBoolean(EXT_PROP); }

    /** 生产装配一次性给本会话注册表里的 ComputerBatch / BrowserBatch / BrowserAction 绑定共享账本与配置开关读取。 */
    public static void bindRegistry(Iterable<Tool> tools, ActionLedger ledger,
                                    String sessionId, final Config config) {
        boolean any = false;
        for (Tool t : tools)
            if (t instanceof ComputerBatch || t instanceof BrowserBatchTool || t instanceof BrowserActionTool) { any = true; break; }
        if (!any) return;
        final long revision = 1L;
        Supplier<Boolean> ext = new Supplier<Boolean>() {
            @Override public Boolean get() {
                return config != null ? config.batchExtendedSchemaEnabled() : systemExtendedEnabled();
            }
        };
        for (Tool t : tools) {
            if (t instanceof ComputerBatch) {
                ComputerBatch b = (ComputerBatch) t;
                b.bindActionLedger(ledger, sessionId, revision);
                b.setExtendedSchemaEnabled(ext);
            } else if (t instanceof BrowserBatchTool) {
                ((BrowserBatchTool) t).setBatchP2(ledger, sessionId, revision, ext);
            } else if (t instanceof BrowserActionTool) {
                ((BrowserActionTool) t).bindBatchP2(ledger, sessionId, revision, ext);
            }
        }
    }

    public static boolean hasExtField(JsonObject step) {
        return step != null && (step.has("id") || step.has("expect") || step.has("onError"));
    }

    public static boolean containsStepRefs(JsonElement e) {
        if (e == null || e.isJsonNull()) return false;
        if (e.isJsonPrimitive()) {
            String s = e.getAsJsonPrimitive().isString() ? e.getAsString() : "";
            return s.contains("${step.");
        }
        if (e.isJsonArray()) { for (JsonElement c : e.getAsJsonArray()) if (containsStepRefs(c)) return true; return false; }
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) if (containsStepRefs(en.getValue())) return true;
        return false;
    }

    public static String stepId(JsonObject step, boolean allowNameFallback) {
        if (step == null) return "";
        JsonElement id = step.get("id");
        if (id != null && id.isJsonPrimitive()) {
            String s = id.getAsString().trim();
            if (!s.isEmpty()) return s;
        }
        if (allowNameFallback) {
            JsonElement name = step.get("name");
            if (name != null && name.isJsonPrimitive()) {
                String s = name.getAsString().trim();
                if (!s.isEmpty()) return s;
            }
        }
        return "";
    }

    /** 校验 id / onError / expect 结构与步骤 id 唯一性；返回 stepOrder（引用键 → 下标），非法抛 BatchStepException。 */
    public static Map<String, Integer> validateStepMeta(JsonArray steps, boolean allowNameFallback) {
        Map<String, Integer> order = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < steps.size(); i++) {
            JsonElement el = steps.get(i);
            if (el == null || !el.isJsonObject()) continue;
            JsonObject step = el.getAsJsonObject();
            if (step.has("id") && !step.get("id").isJsonNull()) {
                if (!step.get("id").isJsonPrimitive() || !step.get("id").getAsJsonPrimitive().isString()
                        || !step.get("id").getAsString().matches("[A-Za-z_][A-Za-z0-9_-]{0,39}"))
                    throw new BatchStepException(SCHEMA_INVALID, "第 " + (i + 1) + " 步 id 须为字母/下划线开头、字母数字_-、最长 40 字符");
            }
            String key = stepId(step, false);
            if (!key.isEmpty()) {
                if (!key.matches("[A-Za-z_][A-Za-z0-9_-]{0,39}"))
                    throw new BatchStepException(SCHEMA_INVALID, "第 " + (i + 1) + " 步引用标识非法: " + key);
                if (order.put(key, i) != null)
                    throw new BatchStepException(SCHEMA_INVALID, "步骤 id 重复: " + key);
            }
            if (allowNameFallback) {
                JsonElement nm = step.get("name");
                if (nm != null && nm.isJsonPrimitive() && nm.getAsJsonPrimitive().isString()) {
                    String nameKey = nm.getAsString().trim();
                    if (!nameKey.isEmpty() && !nameKey.equals(key)) {
                        if (nameKey.matches("[A-Za-z_][A-Za-z0-9_-]{0,39}")) {
                            if (order.containsKey(nameKey) && order.get(nameKey) != i)
                                throw new BatchStepException(SCHEMA_INVALID, "步骤 id/name 与其它步骤冲突: " + nameKey);
                            order.put(nameKey, i);
                        }
                    }
                }
            }
            if (step.has("onError") && !step.get("onError").isJsonNull()) {
                JsonElement oe = step.get("onError");
                if (!oe.isJsonPrimitive() || !oe.getAsJsonPrimitive().isString()
                        || !("stop".equals(oe.getAsString()) || "continue_readonly".equals(oe.getAsString())))
                    throw new BatchStepException(SCHEMA_INVALID,
                            "第 " + (i + 1) + " 步 onError 只能是 stop（默认）或 continue_readonly（失败后只继续只读步）");
            }
            if (step.has("expect") && !step.get("expect").isJsonNull()) BatchExpectation.validate(step.get("expect"));
        }
        return order;
    }

    public static String onError(JsonObject step) {
        if (step != null && step.has("onError") && step.get("onError").isJsonPrimitive()) {
            String v = step.get("onError").getAsString();
            if ("continue_readonly".equals(v)) return "continue_readonly";
        }
        return "stop";
    }
}
