package com.minion.core.action;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link ActionEvent} 的 Gson JSON 编解码。
 * 未知字段忽略；缺失字段用默认值；缺失或未知 {@code status} 一律为 {@link ActionStatus#UNKNOWN}；
 * {@code actionId} 缺失或空白抛 {@link IllegalArgumentException}（绝不伪造 actionId）。
 */
public final class ActionEventJson {
    private static final Gson GSON = new Gson();

    private ActionEventJson() { }

    public static String toJson(ActionEvent event) {
        return GSON.toJson(toJsonObject(event));
    }

    public static JsonObject toJsonObject(ActionEvent event) {
        if (event == null) throw new IllegalArgumentException("event 不能为 null");
        JsonObject o = new JsonObject();
        o.addProperty("eventId", event.getEventId());
        o.addProperty("actionId", event.getActionId());
        o.addProperty("taskRevision", event.getTaskRevision());
        o.addProperty("sessionId", event.getSessionId());
        o.addProperty("toolName", event.getToolName());
        o.addProperty("target", event.getTarget());
        o.addProperty("idempotent", event.isIdempotent());
        o.addProperty("status", event.getStatus().wire());
        o.addProperty("ticketId", event.getTicketId());
        o.addProperty("receiptDigest", event.getReceiptDigest());
        o.addProperty("summary", event.getSummary());
        o.addProperty("processHandle", event.getProcessHandle());
        o.addProperty("grantRef", event.getGrantRef());
        o.addProperty("timestampMillis", event.getTimestampMillis());
        JsonObject attrs = new JsonObject();
        for (Map.Entry<String, String> e : event.getAttributes().entrySet()) {
            attrs.addProperty(e.getKey(), e.getValue());
        }
        o.add("attributes", attrs);
        return o;
    }

    public static ActionEvent fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("JSON 为空");
        }
        final JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("JSON 解析失败: " + e.getMessage(), e);
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException("JSON 不是对象");
        }
        JsonObject o = parsed.getAsJsonObject();
        String actionId = stringOrNull(o, "actionId");
        if (actionId == null || actionId.trim().isEmpty()) {
            throw new IllegalArgumentException("actionId 缺失或为空");
        }
        Map<String, String> attributes = new LinkedHashMap<String, String>();
        JsonElement attrsEl = o.get("attributes");
        if (attrsEl != null && attrsEl.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : attrsEl.getAsJsonObject().entrySet()) {
                JsonElement v = e.getValue();
                if (v == null || v.isJsonNull()) continue;
                attributes.put(e.getKey(), v.isJsonPrimitive() ? v.getAsString() : v.toString());
            }
        }
        ActionStatus status = o.has("status") && !o.get("status").isJsonNull() && o.get("status").isJsonPrimitive()
                ? ActionStatus.fromWire(o.get("status").getAsString()) : ActionStatus.UNKNOWN;
        try {
            return new ActionEvent(
                    stringOrEmpty(o, "eventId"),
                    actionId,
                    longOrDefault(o, "taskRevision", 0L),
                    stringOrEmpty(o, "sessionId"),
                    stringOrEmpty(o, "toolName"),
                    stringOrEmpty(o, "target"),
                    booleanOrDefault(o, "idempotent", false),
                    status,
                    stringOrEmpty(o, "ticketId"),
                    stringOrEmpty(o, "receiptDigest"),
                    stringOrEmpty(o, "summary"),
                    stringOrEmpty(o, "processHandle"),
                    stringOrEmpty(o, "grantRef"),
                    longOrDefault(o, "timestampMillis", 0L),
                    attributes);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("字段类型不合法: " + e.getMessage(), e);
        }
    }

    private static String stringOrNull(JsonObject o, String key) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        return el.getAsString();
    }

    private static String stringOrEmpty(JsonObject o, String key) {
        String s = stringOrNull(o, key);
        return s == null ? "" : s;
    }

    private static long longOrDefault(JsonObject o, String key, long fallback) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        try {
            return el.getAsLong();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("字段 " + key + " 不是有效 long: " + el.getAsString(), e);
        }
    }

    private static boolean booleanOrDefault(JsonObject o, String key, boolean fallback) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return fallback;
        return el.getAsBoolean();
    }
}
