package com.minion.core.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.minion.core.config.Config;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 工具标量参数宽松预处理（在 validateInput / isHighRisk / 权限确认 / execute 之前调用）。
 * 只按工具 schema 声明的 type 转换字符串 JsonPrimitive，绝不改动数组/对象/null，不原地改入参。
 */
public final class ToolArgumentPreprocess {

    public static final String ENABLED_KEY = "tools.toolArgs.coerceScalars.enabled";
    private static final Pattern INTEGER_PATTERN = Pattern.compile("^[+-]?\\d+$");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$");

    private ToolArgumentPreprocess() { }

    /** 按配置开关决定是否预处理；cfg 为 null 时用默认开启。返回新的 JsonObject，不修改入参。 */
    public static JsonObject apply(Tool tool, JsonObject args, Config cfg) {
        boolean enabled = cfg == null || Boolean.parseBoolean(cfg.get("tools.toolArgs.coerceScalars.enabled", "true"));
        JsonObject schema;
        try { schema = tool == null ? null : tool.schema(); }
        catch (RuntimeException broken) { schema = null; }
        return apply(schema, args, enabled);
    }

    /** 按工具 schema 与显式开关做纯转换（供测试与不需要 Config 的调用方使用）。 */
    public static JsonObject apply(Tool tool, JsonObject args, boolean enabled) {
        return apply(tool == null ? null : tool.schema(), args, enabled);
    }

    /** 纯函数转换：按 schema.properties.&lt;key&gt;.type 转换字符串标量，返回规范化后的新 JsonObject。 */
    public static JsonObject apply(JsonObject schema, JsonObject args, boolean enabled) {
        if (args == null) return new JsonObject();
        JsonObject out = args.deepCopy();
        if (!enabled || schema == null || !schema.has("properties") || !schema.get("properties").isJsonObject()) return out;
        JsonObject props = schema.getAsJsonObject("properties");
        for (Map.Entry<String, JsonElement> entry : props.entrySet()) {
            String key = entry.getKey();
            if (!out.has(key)) continue;
            JsonElement rawValue = out.get(key);
            if (rawValue == null || !rawValue.isJsonPrimitive()) continue;
            JsonPrimitive primitive = rawValue.getAsJsonPrimitive();
            if (!primitive.isString()) continue;
            JsonElement specEl = entry.getValue();
            if (specEl == null || !specEl.isJsonObject()) continue;
            JsonObject spec = specEl.getAsJsonObject();
            if (hasStringEnum(spec)) continue;
            if (!spec.has("type") || !spec.get("type").isJsonPrimitive()) continue;
            String type = spec.get("type").getAsString();
            String text = primitive.getAsString();
            JsonPrimitive converted = convert(type, text);
            if (converted != null) out.add(key, converted);
        }
        return out;
    }

    private static boolean hasStringEnum(JsonObject spec) {
        if (!spec.has("enum") || !spec.get("enum").isJsonArray()) return false;
        JsonArray values = spec.getAsJsonArray("enum");
        if (values.size() == 0) return true;
        for (JsonElement el : values) {
            if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) return false;
        }
        return true;
    }

    private static JsonPrimitive convert(String type, String raw) {
        String t = raw.trim();
        if ("boolean".equals(type)) {
            String lower = t.toLowerCase(Locale.ROOT);
            if ("true".equals(lower) || "1".equals(lower) || "yes".equals(lower) || "on".equals(lower))
                return new JsonPrimitive(Boolean.TRUE);
            if ("false".equals(lower) || "0".equals(lower) || "no".equals(lower) || "off".equals(lower))
                return new JsonPrimitive(Boolean.FALSE);
            return null;
        }
        if ("integer".equals(type)) {
            if (!INTEGER_PATTERN.matcher(t).matches()) return null;
            try { return new JsonPrimitive(Long.parseLong(t)); }
            catch (NumberFormatException overflow) { return null; }
        }
        if ("number".equals(type)) {
            if (!NUMBER_PATTERN.matcher(t).matches()) return null;
            try {
                double d = Double.parseDouble(t);
                if (Double.isNaN(d) || Double.isInfinite(d)) return null;
                return new JsonPrimitive(d);
            } catch (NumberFormatException bad) { return null; }
        }
        return null;
    }
}
