package com.minion.core.diagnostics;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ModelRequestObservation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Local-only, structured operational metrics. No prompts, model output, tool arguments,
 * task identifiers, URLs, credentials or free-form error messages are ever persisted. */
public final class LocalMetrics {
    private static final long ROTATE_BYTES = 2L * 1024L * 1024L;
    private static final Object LOCK = new Object();
    private static volatile Path file;

    private LocalMetrics() { }

    public static void initialize(Path jarDir) {
        file = jarDir == null ? null : jarDir.resolve(".minion").resolve("logs").resolve("metrics.jsonl");
    }

    public static Path file() { return file; }

    public static void recordModel(ModelRequestObservation observation) {
        if (observation == null) return;
        JsonObject event = new JsonObject();
        event.addProperty("kind", "model");
        event.addProperty("ok", observation.ok);
        event.addProperty("finish", label(observation.finishReason, "unknown"));
        event.addProperty("error", label(observation.error, ""));
        event.addProperty("input_tokens", nonNegative(observation.inputTokens));
        event.addProperty("output_tokens", nonNegative(observation.outputTokens));
        event.addProperty("reasoning_tokens", nonNegative(observation.reasoningTokens));
        event.addProperty("usage_estimated", observation.usageEstimated);
        event.addProperty("duration_ms", nonNegative(observation.durationMs));
        event.addProperty("first_delta_ms", observation.firstDeltaMs < 0 ? -1 : observation.firstDeltaMs);
        event.addProperty("tool_calls", nonNegative(observation.toolCalls));
        append(event);
    }

    public static void recordTool(String name, long elapsedMs, boolean ok) {
        JsonObject event = new JsonObject();
        event.addProperty("kind", "tool");
        event.addProperty("name", label(name, "unknown"));
        event.addProperty("ok", ok);
        event.addProperty("duration_ms", nonNegative(elapsedMs));
        append(event);
    }

    private static void append(JsonObject event) {
        final Path target = file;
        if (target == null) return;
        event.addProperty("timestamp_ms", System.currentTimeMillis());
        String line = event.toString() + "\n";
        synchronized (LOCK) {
            try {
                Files.createDirectories(target.getParent());
                if (Files.exists(target) && Files.size(target) >= ROTATE_BYTES)
                    Files.move(target, rotated(target), StandardCopyOption.REPLACE_EXISTING);
                Files.write(target, line.getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // Metrics must never break or block the task because local storage is unavailable.
            }
        }
    }

    public static JsonObject summary() {
        JsonObject result = new JsonObject();
        JsonObject model = new JsonObject();
        JsonObject tool = new JsonObject();
        long modelCount = 0, modelOk = 0, input = 0, output = 0, reasoning = 0;
        long duration = 0, firstDeltaTotal = 0, firstDeltaCount = 0, toolCalls = 0;
        long toolCount = 0, toolOk = 0, toolDuration = 0, toolMax = 0;
        Map<String, long[]> finishes = new LinkedHashMap<String, long[]>();
        Map<String, long[]> errors = new LinkedHashMap<String, long[]>();
        Map<String, long[]> tools = new LinkedHashMap<String, long[]>();
        for (JsonObject event : readEvents()) {
            if (!event.has("kind")) continue;
            String kind = event.get("kind").getAsString();
            if ("model".equals(kind)) {
                modelCount++;
                if (bool(event, "ok")) modelOk++;
                input += longValue(event, "input_tokens");
                output += longValue(event, "output_tokens");
                reasoning += longValue(event, "reasoning_tokens");
                duration += longValue(event, "duration_ms");
                toolCalls += longValue(event, "tool_calls");
                long first = signedLongValue(event, "first_delta_ms", -1);
                if (first >= 0) { firstDeltaTotal += first; firstDeltaCount++; }
                increment(finishes, stringValue(event, "finish", "unknown"));
                String error = stringValue(event, "error", "");
                if (!error.isEmpty()) increment(errors, error);
            } else if ("tool".equals(kind)) {
                toolCount++;
                long elapsed = longValue(event, "duration_ms");
                toolDuration += elapsed;
                toolMax = Math.max(toolMax, elapsed);
                boolean ok = bool(event, "ok");
                if (ok) toolOk++;
                String name = stringValue(event, "name", "unknown");
                long[] aggregate = tools.get(name);
                if (aggregate == null) { aggregate = new long[3]; tools.put(name, aggregate); }
                aggregate[0]++;
                if (ok) aggregate[1]++;
                aggregate[2] += elapsed;
            }
        }
        model.addProperty("requests", modelCount);
        model.addProperty("successful", modelOk);
        model.addProperty("failed", modelCount - modelOk);
        model.addProperty("success_rate_percent", rate(modelOk, modelCount));
        model.addProperty("input_tokens", input);
        model.addProperty("output_tokens", output);
        model.addProperty("reasoning_tokens", reasoning);
        model.addProperty("total_tokens", input + output + reasoning);
        model.addProperty("average_duration_ms", modelCount == 0 ? 0 : duration / modelCount);
        model.addProperty("average_first_delta_ms", firstDeltaCount == 0 ? -1 : firstDeltaTotal / firstDeltaCount);
        model.addProperty("tool_calls", toolCalls);
        model.add("finish_reasons", counts(finishes));
        model.add("errors", counts(errors));
        tool.addProperty("calls", toolCount);
        tool.addProperty("successful", toolOk);
        tool.addProperty("failed", toolCount - toolOk);
        tool.addProperty("success_rate_percent", rate(toolOk, toolCount));
        tool.addProperty("average_duration_ms", toolCount == 0 ? 0 : toolDuration / toolCount);
        tool.addProperty("max_duration_ms", toolMax);
        JsonObject byName = new JsonObject();
        for (Map.Entry<String, long[]> entry : tools.entrySet()) {
            JsonObject item = new JsonObject();
            long[] value = entry.getValue();
            item.addProperty("calls", value[0]);
            item.addProperty("successful", value[1]);
            item.addProperty("failed", value[0] - value[1]);
            item.addProperty("average_duration_ms", value[0] == 0 ? 0 : value[2] / value[0]);
            byName.add(entry.getKey(), item);
        }
        tool.add("by_name", byName);
        result.add("model", model);
        result.add("tools", tool);
        return result;
    }

    public static String summaryText() {
        JsonObject root = summary(), model = root.getAsJsonObject("model"), tools = root.getAsJsonObject("tools");
        StringBuilder text = new StringBuilder("本地运行指标（仅结构化数据，无正文/参数/密钥）\n");
        text.append("模型请求: ").append(model.get("requests").getAsLong())
                .append("，成功率 ").append(model.get("success_rate_percent").getAsDouble()).append("%")
                .append("，平均耗时 ").append(model.get("average_duration_ms").getAsLong()).append(" ms")
                .append("，平均首增量 ").append(model.get("average_first_delta_ms").getAsLong()).append(" ms\n");
        text.append("Token: 输入 ").append(model.get("input_tokens").getAsLong())
                .append("，输出 ").append(model.get("output_tokens").getAsLong())
                .append("，推理 ").append(model.get("reasoning_tokens").getAsLong()).append('\n');
        text.append("工具调用: ").append(tools.get("calls").getAsLong())
                .append("，成功率 ").append(tools.get("success_rate_percent").getAsDouble()).append("%")
                .append("，平均耗时 ").append(tools.get("average_duration_ms").getAsLong()).append(" ms");
        JsonObject errors = model.getAsJsonObject("errors");
        if (errors.entrySet().size() > 0) text.append("\n错误类别: ").append(errors.toString());
        return text.toString();
    }

    public static Path exportTo(Path target) throws IOException {
        return exportTo(target, false);
    }

    /** @param includeToolRing true 时附上进程级诊断 ring buffer（P2-3，只含工具调用的元数据）；读不读开关由调用方决定 */
    public static Path exportTo(Path target, boolean includeToolRing) throws IOException {
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        JsonObject report = new JsonObject();
        report.addProperty("schema_version", 1);
        report.addProperty("generated_at_ms", System.currentTimeMillis());
        report.addProperty("scope", "local_structured_metrics_only");
        report.add("summary", summary());
        JsonArray excluded = new JsonArray();
        for (String value : new String[]{"prompts", "model_output", "tool_arguments", "tool_output",
                "task_ids", "urls", "file_paths", "credentials", "free_form_errors"}) excluded.add(value);
        report.add("excluded_fields", excluded);
        if (includeToolRing) report.add("toolRing", DiagnosticRingBuffer.global().snapshotJson());
        String json = new GsonBuilder().setPrettyPrinting().create().toJson(report);
        Files.write(target, SecretRedactor.redact(json).getBytes(StandardCharsets.UTF_8));
        return target;
    }

    private static List<JsonObject> readEvents() {
        Path current = file;
        if (current == null) return Collections.emptyList();
        List<JsonObject> events = new ArrayList<JsonObject>();
        synchronized (LOCK) {
            readOne(rotated(current), events);
            readOne(current, events);
        }
        return events;
    }

    private static void readOne(Path path, List<JsonObject> events) {
        if (path == null || !Files.exists(path)) return;
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line == null || line.trim().isEmpty()) continue;
                try {
                    JsonElement parsed = JsonParser.parseString(line);
                    if (parsed.isJsonObject()) events.add(parsed.getAsJsonObject());
                } catch (RuntimeException ignored) { /* Skip only the damaged line. */ }
            }
        } catch (IOException ignored) { /* Observability is best-effort. */ }
    }

    private static Path rotated(Path current) { return current.resolveSibling("metrics.jsonl.1"); }
    private static long nonNegative(long value) { return Math.max(0L, value); }
    private static int nonNegative(int value) { return Math.max(0, value); }
    private static double rate(long ok, long total) { return total == 0 ? 0 : Math.round(ok * 10000.0 / total) / 100.0; }
    private static boolean bool(JsonObject o, String key) {
        try { return o.has(key) && o.get(key).getAsBoolean(); } catch (RuntimeException ignored) { return false; }
    }
    private static long longValue(JsonObject o, String key) {
        try { return o.has(key) ? Math.max(0L, o.get(key).getAsLong()) : 0; }
        catch (RuntimeException ignored) { return 0; }
    }
    private static long signedLongValue(JsonObject o, String key, long fallback) {
        try { return o.has(key) ? o.get(key).getAsLong() : fallback; }
        catch (RuntimeException ignored) { return fallback; }
    }
    private static String stringValue(JsonObject o, String key, String fallback) {
        try { return o.has(key) ? label(o.get(key).getAsString(), fallback) : fallback; }
        catch (RuntimeException ignored) { return fallback; }
    }
    private static void increment(Map<String, long[]> counts, String key) {
        long[] count = counts.get(key);
        if (count == null) { count = new long[1]; counts.put(key, count); }
        count[0]++;
    }
    private static JsonObject counts(Map<String, long[]> counts) {
        List<Map.Entry<String, long[]>> entries = new ArrayList<Map.Entry<String, long[]>>(counts.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<String, long[]>>() {
            @Override public int compare(Map.Entry<String, long[]> a, Map.Entry<String, long[]> b) {
                return a.getKey().compareTo(b.getKey());
            }
        });
        JsonObject result = new JsonObject();
        for (Map.Entry<String, long[]> entry : entries) result.addProperty(entry.getKey(), entry.getValue()[0]);
        return result;
    }
    private static String label(String value, String fallback) {
        if (value == null) return fallback;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return fallback;
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < trimmed.length() && safe.length() < 64; i++) {
            char c = trimmed.charAt(i);
            safe.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.' || c == '[' || c == ']' ? c : '_');
        }
        return safe.length() == 0 ? fallback : safe.toString();
    }
}
