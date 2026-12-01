package com.minion.core.eval;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Minimal JSONL trace used by the deterministic evaluator. */
public final class EvalTrace {

    public final Path file;
    public final List<JsonObject> events = new ArrayList<JsonObject>();
    /** 文件末尾是一条没写完的行（子进程被强杀时写到一半）：已跳过，不算坏文件 */
    public boolean truncatedTail;

    private EvalTrace(Path file) { this.file = file; }

    public static EvalTrace load(Path file) throws Exception {
        EvalTrace trace = new EvalTrace(file);
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        boolean terminated = text.isEmpty() || text.endsWith("\n") || text.endsWith("\r");
        String[] lines = text.split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNo = i + 1;
            if (line.trim().isEmpty()) continue;
            try {
                JsonElement parsed = JsonParser.parseString(line);
                if (!parsed.isJsonObject()) throw new IllegalArgumentException("not object");
                trace.events.add(parsed.getAsJsonObject());
            } catch (RuntimeException invalid) {
                // 只容忍“最后一行且文件没有以换行结尾”：那是写到一半被截断，整份轨迹作废会让所有用例都没有报告。
                // 中间行损坏仍然报错
                boolean last = i == lines.length - 1;
                if (last && !terminated) { trace.truncatedTail = true; break; }
                throw new IllegalArgumentException("trace 第 " + lineNo + " 行不是 JSON 对象: " + file);
            }
        }
        return trace;
    }

    /** EvalCli 追加的运行期失败标记（timeout / process_exit）。子进程自己只会发 success / error_* */
    public String runFailure() {
        for (JsonObject event : events) {
            if (!"result".equals(type(event))) continue;
            String subtype = string(event, "subtype");
            if ("timeout".equals(subtype) || "process_exit".equals(subtype)) return subtype;
        }
        return "";
    }

    public int toolCalls() {
        Set<String> ids = new HashSet<String>();
        int anonymous = 0;
        for (JsonObject event : events) {
            if ("tool_call".equals(type(event))) {
                String id = id(event);
                if (id.isEmpty()) anonymous++;
                else ids.add(id);
            } else if ("tool_progress".equals(type(event))) {
                String id = string(event, "tool_use_id");
                if (!id.isEmpty()) ids.add(id);
                else if (string(event, "status").isEmpty() || "completed".equals(string(event, "status")))
                    anonymous++;
            } else if ("message".equals(type(event))) {
                JsonObject message = object(event, "payload.message");
                if (message != null && message.has("toolCalls") && message.get("toolCalls").isJsonArray()) {
                    for (JsonElement call : message.getAsJsonArray("toolCalls")) {
                        if (!call.isJsonObject()) { anonymous++; continue; }
                        String id = id(call.getAsJsonObject());
                        if (id.isEmpty()) anonymous++;
                        else ids.add(id);
                    }
                }
            }
        }
        return ids.size() + anonymous;
    }

    public long durationMillis() {
        long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
        for (JsonObject event : events) {
            long at = timestamp(event);
            if (at <= 0) continue;
            min = Math.min(min, at);
            max = Math.max(max, at);
        }
        for (JsonObject event : events) {
            if ("result".equals(type(event)) && event.has("duration_ms") && !event.get("duration_ms").isJsonNull())
                return Math.max(0L, event.get("duration_ms").getAsLong());
        }
        return min == Long.MAX_VALUE ? 0L : Math.max(0L, max - min);
    }

    public String finalState() {
        for (int i = events.size() - 1; i >= 0; i--) {
            JsonObject event = events.get(i);
            if (event.has("state") && !event.get("state").isJsonNull()) return event.get("state").getAsString();
            if ("task".equals(type(event)) && event.has("finalState")) return event.get("finalState").getAsString();
            if ("result".equals(type(event)) && event.has("is_error"))
                return event.get("is_error").getAsBoolean() ? "failed" : "completed";
        }
        return "";
    }

    public String finalContent() {
        for (int i = events.size() - 1; i >= 0; i--) {
            JsonObject event = events.get(i);
            if ("assistant".equals(type(event)) && event.has("content") && !event.get("content").isJsonNull())
                return event.get("content").getAsString();
            if ("assistant".equals(type(event))) {
                JsonObject message = object(event, "message");
                if (message != null && message.has("content") && !message.get("content").isJsonNull())
                    return message.get("content").getAsString();
            }
            if ("message".equals(type(event))) {
                JsonObject message = object(event, "payload.message");
                if (message != null && "assistant".equalsIgnoreCase(string(message, "role"))
                        && message.has("content") && !message.get("content").isJsonNull())
                    return message.get("content").getAsString();
            }
        }
        StringBuilder streamed = new StringBuilder();
        for (JsonObject event : events) {
            if ("stream_event".equals(type(event)) && "text_delta".equals(string(event, "event")))
                streamed.append(string(event, "delta"));
        }
        return streamed.toString();
    }

    public boolean usedTool(String name) {
        for (JsonObject event : events) {
            String tool = "";
            if ("tool_call".equals(type(event))) tool = firstString(event, "tool", "name");
            else if ("tool_progress".equals(type(event))) tool = string(event, "tool_name");
            else if ("message".equals(type(event))) {
                JsonObject message = object(event, "payload.message");
                if (message != null && message.has("toolCalls") && message.get("toolCalls").isJsonArray())
                    for (JsonElement call : message.getAsJsonArray("toolCalls"))
                        if (call.isJsonObject() && name.equalsIgnoreCase(firstString(call.getAsJsonObject(), "name", "tool")))
                            return true;
            }
            if (name.equalsIgnoreCase(tool)) return true;
        }
        return false;
    }

    private static String type(JsonObject event) {
        return event.has("type") && !event.get("type").isJsonNull()
                ? event.get("type").getAsString() : "";
    }

    private static long timestamp(JsonObject event) {
        for (String key : new String[]{"at", "timestamp"})
            if (event.has(key) && !event.get(key).isJsonNull()) try {
                return event.get(key).getAsLong();
            } catch (RuntimeException ignored) { }
        return 0L;
    }

    private static String id(JsonObject event) {
        return firstString(event, "id", "tool_use_id", "callId");
    }

    private static String string(JsonObject object, String key) {
        return object != null && object.has(key) && !object.get(key).isJsonNull()
                ? object.get(key).getAsString() : "";
    }

    private static String firstString(JsonObject object, String... keys) {
        for (String key : keys) {
            String value = string(object, key);
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static JsonObject object(JsonObject root, String dotted) {
        if (root == null) return null;
        String[] parts = dotted.split("\\.");
        JsonObject current = root;
        for (String part : parts) {
            if (!current.has(part) || !current.get(part).isJsonObject()) return null;
            current = current.getAsJsonObject(part);
        }
        return current;
    }
}
