package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.ToolSchemaRouter;
import com.minion.core.agent.ToolSchemaVisibilitySupport;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 仅主会话发现已启用工具；不是插件启用器，不执行命令，不引入新权限。 */
public final class DiscoverToolsTool implements Tool {
    private final ToolRegistry registry;
    private final ToolSchemaRouter router;
    private final AgentLoop loop;

    public DiscoverToolsTool(ToolRegistry registry, ToolSchemaRouter router) { this(registry, router, null); }
    public DiscoverToolsTool(ToolRegistry registry, ToolSchemaRouter router, AgentLoop loop) {
        this.registry = registry;
        this.router = router;
        this.loop = loop;
    }

    public String name() { return "DiscoverTools"; }

    public String description() {
        if (loop != null && ToolSchemaVisibilitySupport.isProgressiveActive(loop)) {
            return "按需发现工具：query关键词或names精确名选择后，所选工具的完整schema会加入下一次请求的可用工具列表；未选中的重型工具暂不注入。仅限已启用工具，不执行动作、不修改权限";
        }
        return "按需查找工具：query关键词会选择本页命中工具，names可逗号列出精确工具名，完整schema在下一请求可用；空query仅分页目录。仅限已启用工具，不执行动作、不修改权限";
    }

    public JsonObject schema() {
        return SchemaGenerator.objectSchema("发现与检索工具", new String[]{"query", "names", "offset", "limit"}, new String[]{});
    }

    public ToolResult execute(JsonObject args) {
        try {
            JsonObject discovered = router.discover(registry.schemas(), text(args, "query"), text(args, "names"),
                    number(args, "offset", 0), number(args, "limit", 10));
            boolean progressive = loop != null && ToolSchemaVisibilitySupport.isProgressiveActive(loop);
            boolean supportsRef = loop != null && ToolSchemaVisibilitySupport.supportsToolReference(loop);
            Set<String> names = selectedNames(discovered);
            StringBuilder out = new StringBuilder(discovered.toString()).append("\n\n");
            if (progressive) {
                out.append("[DiscoverTools 已注入可用工具：").append(names.isEmpty() ? "（本次未显式选中）" : joinNames(names))
                        .append("；所选工具完整 schema 已加入后续请求的可用 tools 列表，未选中的非核心重型工具仍不在列表中。");
                if (!supportsRef) {
                    out.append("当前端点不支持原生 tool_reference 工具引用，以下为所选工具参数摘要（* 为必填参数），可直接按工具名传参调用：]\n");
                    out.append(parameterSummaries(names));
                } else {
                    out.append("当前端点标记支持 tool_reference 工具引用（supportsToolReference=true）。");
                }
            } else {
                out.append("[DiscoverTools 模式说明：当前为兼容/非渐进模式，返回的 schema 文本供参考；若未开启按关键词裁剪，全量已启用工具本就全部在请求的 tools 列表中可见。]"
                        + "若要注入新选择的工具，请由管理员开启 tools.progressive.enabled（或 tools.schemaRouter.enabled）。");
            }
            return ToolResult.success(out.toString());
        } catch (RuntimeException invalid) {
            return ToolResult.errorWithoutSideEffects(invalid.getMessage());
        }
    }

    private String parameterSummaries(Set<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            Tool tool = registry.get(name);
            if (tool == null) continue;
            sb.append(tool.name()).append('(');
            JsonObject schema = tool.schema();
            if (schema != null && schema.has("properties") && schema.get("properties").isJsonObject()) {
                JsonObject props = schema.getAsJsonObject("properties");
                Set<String> required = new LinkedHashSet<String>();
                if (schema.has("required") && schema.get("required").isJsonArray()) {
                    for (com.google.gson.JsonElement el : schema.getAsJsonArray("required"))
                        if (el.isJsonPrimitive()) required.add(el.getAsString());
                }
                int count = 0;
                for (Map.Entry<String, com.google.gson.JsonElement> e : props.entrySet()) {
                    if (count++ > 0) sb.append(", ");
                    sb.append(e.getKey()).append(':').append(typeName(e.getValue()));
                    if (required.contains(e.getKey())) sb.append('*');
                    if (count >= 30) { sb.append(", ..."); break; }
                }
            }
            sb.append(")\n");
        }
        return sb.toString().trim();
    }

    private static String typeName(com.google.gson.JsonElement spec) {
        if (spec != null && spec.isJsonObject() && spec.getAsJsonObject().has("type")
                && spec.getAsJsonObject().get("type").isJsonPrimitive())
            return spec.getAsJsonObject().get("type").getAsString();
        return "string";
    }

    private static Set<String> selectedNames(JsonObject discovered) {
        Set<String> names = new LinkedHashSet<String>();
        if (discovered.has("selected") && discovered.get("selected").isJsonArray()) {
            for (com.google.gson.JsonElement el : discovered.getAsJsonArray("selected"))
                if (el.isJsonPrimitive()) names.add(el.getAsString());
        }
        if (names.isEmpty() && discovered.has("matches") && discovered.get("matches").isJsonArray()) {
            for (com.google.gson.JsonElement el : discovered.getAsJsonArray("matches")) {
                if (el.isJsonObject() && el.getAsJsonObject().has("name"))
                    names.add(el.getAsJsonObject().get("name").getAsString());
                if (names.size() >= 10) break;
            }
        }
        return names;
    }

    private static String joinNames(Set<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) { if (sb.length() > 0) sb.append(", "); sb.append(n); }
        return sb.toString();
    }

    private static String text(JsonObject a, String k) {
        return a.has(k) && !a.get(k).isJsonNull() ? a.get(k).getAsString() : "";
    }
    private static int number(JsonObject a, String k, int d) { return ToolArguments.integer(a, k, d); }
}
