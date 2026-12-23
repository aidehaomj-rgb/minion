package com.minion.core.p2;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.ToolResult;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 步骤级读回断言：宿主在动作后拿动作结构化回执或显式只读探针（readbackTool/readbackArgs）读回核对。
 * 校验严格类型；任一条件不满足返回明确失败分类（ASSERTION_FAILED / STALE_OBSERVATION）。
 */
public final class BatchExpectation {
    private static final Set<String> KEYS = new HashSet<String>(Arrays.asList(
            "urlContains", "urlEquals", "textContains", "textEquals", "valueEquals", "valueMatches",
            "enabled", "exists", "field", "readbackTool", "readbackArgs"));
    private static final Set<String> PREDICATES = new HashSet<String>(Arrays.asList(
            "urlContains", "urlEquals", "textContains", "textEquals", "valueEquals", "valueMatches",
            "enabled", "exists"));

    public static final class Result {
        public final boolean ok, stale;
        public final String failureClass, detail;
        public final String readbackSummary;
        Result(boolean ok, boolean stale, String failureClass, String detail, String readbackSummary) {
            this.ok = ok; this.stale = stale; this.failureClass = failureClass;
            this.detail = detail == null ? "" : detail; this.readbackSummary = readbackSummary == null ? "" : readbackSummary;
        }
    }

    private BatchExpectation() { }

    /** 严格校验 expect 结构；不合法抛 BatchStepException(BATCH_SCHEMA_INVALID)。 */
    public static void validate(JsonElement raw) {
        if (raw == null || !raw.isJsonObject())
            throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect 必须是 JSON 对象");
        JsonObject o = raw.getAsJsonObject();
        if (o.entrySet().isEmpty())
            throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect 不能为空对象，至少给一个断言条件");
        for (String k : o.keySet())
            if (!KEYS.contains(k))
                throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect 不认识的字段: " + k);
        boolean hasPredicate = false;
        for (String p : PREDICATES) if (o.has(p)) hasPredicate = true;
        if (!hasPredicate)
            throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect 至少要有一个断言条件（urlContains/urlEquals/textContains/textEquals/valueEquals/valueMatches/enabled/exists）");

        str(o, "urlContains", 1, 2000);
        str(o, "urlEquals", 1, 2000);
        str(o, "textContains", 1, 500);
        str(o, "textEquals", 0, 2000);
        if (o.has("valueEquals")) {
            JsonElement v = o.get("valueEquals");
            if (v == null || !v.isJsonPrimitive())
                throw new BatchStepException("BATCH_SCHEMA_INVALID", "valueEquals 只能是字符串、数字或布尔标量");
        }
        String re = str(o, "valueMatches", 1, 200);
        if (re != null) {
            try { Pattern.compile(re); }
            catch (java.util.regex.PatternSyntaxException bad) {
                throw new BatchStepException("BATCH_SCHEMA_INVALID", "valueMatches 正则非法: " + bad.getDescription());
            }
        }
        for (String b : new String[]{"enabled", "exists"}) {
            if (o.has(b) && (o.get(b) == null || !o.get(b).isJsonPrimitive() || !o.get(b).getAsJsonPrimitive().isBoolean()))
                throw new BatchStepException("BATCH_SCHEMA_INVALID", b + " 必须是布尔值 true/false（不接受字符串或数字）");
        }
        String field = str(o, "field", 1, 200);
        if (field != null && (!field.matches("[A-Za-z_][A-Za-z0-9_.-]*") || field.contains("..")))
            throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect.field 路径写法非法: " + field);
        String rt = str(o, "readbackTool", 1, 60);
        if (o.has("readbackArgs")) {
            if (rt == null || o.get("readbackArgs") == null || !o.get("readbackArgs").isJsonObject())
                throw new BatchStepException("BATCH_SCHEMA_INVALID", "readbackArgs 必须是对象且须同时指定 readbackTool");
        }
    }

    private static String str(JsonObject o, String key, int min, int max) {
        if (!o.has(key)) return null;
        JsonElement v = o.get(key);
        if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString())
            throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect." + key + " 必须是字符串");
        String s = v.getAsString();
        if (s.length() < min || s.length() > max)
            throw new BatchStepException("BATCH_SCHEMA_INVALID", "expect." + key + " 长度须在 " + min + ".." + max + " 之间");
        return s;
    }

    /** 对一次动作结果（以及可选的只读探针回执 readback）做核对。 */
    public static Result check(JsonObject expect, ToolResult lastResult, ToolResult probeResult) {
        if (probeResult != null && !probeResult.ok) {
            String summary = brief(probeResult.output);
            boolean stale = looksStale(probeResult.output);
            return new Result(false, stale, stale ? "STALE_OBSERVATION" : "ASSERTION_FAILED",
                    "只读探针读回失败（未执行新写动作）：" + summary, summary);
        }
        JsonObject merged = new JsonObject();
        mergeJson(merged, lastResult == null ? null : lastResult.output);
        if (probeResult != null) {
            JsonObject p = parseObject(probeResult.output);
            if (p != null) for (Map.Entry<String, JsonElement> e : p.entrySet()) merged.add(e.getKey(), e.getValue());
            merged.addProperty("readbackOutput", probeResult.output == null ? "" : probeResult.output);
        } else {
            merged.addProperty("readbackOutput", lastResult == null ? "" : lastResult.output);
        }

        String field = optString(expect, "field");
        StringBuilder fail = new StringBuilder();
        for (Map.Entry<String, JsonElement> e : expect.entrySet()) {
            String key = e.getKey();
            if (!PREDICATES.contains(key)) continue;
            JsonElement ev = e.getValue();
            if (key.startsWith("url")) {
                String actual = findString(merged, field, "url", "targetUrl", "currentUrl");
                boolean ok = actual != null && ("urlContains".equals(key)
                        ? actual.contains(ev.getAsString()) : actual.equals(ev.getAsString()));
                if (!ok) return fail("url", key, ev, actual, merged);
            } else if (key.startsWith("text")) {
                String actual = findString(merged, field, "text", "markdown", "tree", "value", "readbackOutput");
                boolean ok = actual != null && ("textContains".equals(key)
                        ? actual.contains(ev.getAsString()) : actual.equals(ev.getAsString()));
                if (!ok) return fail("text", key, ev, actual, merged);
            } else if ("valueEquals".equals(key) || "valueMatches".equals(key)) {
                String actual = field != null ? stringAtPath(merged, field) : firstOf(merged, "value", "text", "result", "readbackOutput");
                boolean ok = false;
                if (actual != null) {
                    if ("valueEquals".equals(key)) ok = scalarEquals(ev, actual);
                    else ok = Pattern.compile(ev.getAsString()).matcher(actual.length() > 4000 ? actual.substring(0, 4000) : actual).find();
                }
                if (!ok) return fail("value", key, ev, actual, merged);
            } else if ("enabled".equals(key) || "exists".equals(key)) {
                JsonElement actualEl = field != null ? valueAtPath(merged, field) : merged.get(key);
                Boolean actual = actualEl != null && actualEl.isJsonPrimitive() && actualEl.getAsJsonPrimitive().isBoolean()
                        ? actualEl.getAsBoolean() : null;
                if (actual == null && "exists".equals(key) && ev.getAsBoolean()) {
                    String rb = firstOf(merged, "readbackOutput", "text", "tree", "markdown");
                    if (rb != null && !rb.trim().isEmpty() && probeResult != null && probeResult.ok) actual = true;
                }
                if (actual == null || actual.booleanValue() != ev.getAsBoolean()) return fail(key, key, ev, String.valueOf(actual), merged);
            }
        }
        String rb = merged.get("readbackOutput") != null && merged.get("readbackOutput").isJsonPrimitive()
                ? merged.get("readbackOutput").getAsString() : merged.toString();
        return new Result(true, false, "", "全部读回断言通过", brief(rb));
    }

    private static Result fail(String what, String key, JsonElement expected, String actual, JsonObject merged) {
        String summary = merged.get("readbackOutput") != null && merged.get("readbackOutput").isJsonPrimitive()
                ? merged.get("readbackOutput").getAsString() : merged.toString();
        String detail = "断言不满足 [" + key + "（" + what + "）]：期望 " + brief(expected.toString())
                + "，实际读回 " + brief(actual == null ? "<无该字段>" : actual);
        boolean stale = looksStale(summary) || looksStale(actual);
        return new Result(false, stale, stale ? "STALE_OBSERVATION" : "ASSERTION_FAILED", detail, brief(summary));
    }

    public static boolean looksStale(String s) {
        if (s == null) return false;
        String l = s.toLowerCase(java.util.Locale.ROOT);
        return l.contains("stale") || l.contains("过期") || l.contains("失效") || l.contains("快照已改变")
                || l.contains("快照已变") || l.contains("reobserve");
    }

    private static void mergeJson(JsonObject into, String text) {
        JsonObject o = parseObject(text);
        if (o != null) for (Map.Entry<String, JsonElement> e : o.entrySet()) into.add(e.getKey(), e.getValue());
        into.addProperty("output", text == null ? "" : text);
    }

    public static JsonObject parseObject(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        try { JsonElement e = JsonParser.parseString(text); return e.isJsonObject() ? e.getAsJsonObject() : null; }
        catch (RuntimeException bad) { return null; }
    }

    private static String optString(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }

    private static String findString(JsonObject o, String field, String... fallbackKeys) {
        if (field != null) return stringAtPath(o, field);
        return firstOf(o, fallbackKeys);
    }

    private static String firstOf(JsonObject o, String... keys) {
        for (String k : keys) {
            if (o.has(k) && o.get(k) != null && o.get(k).isJsonPrimitive()) {
                try { return o.get(k).getAsString(); } catch (RuntimeException ignored) { }
            }
        }
        return null;
    }

    private static String stringAtPath(JsonObject o, String path) {
        JsonElement v = valueAtPath(o, path);
        if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) return null;
        return v.getAsString();
    }

    private static JsonElement valueAtPath(JsonObject o, String path) {
        JsonElement cur = o;
        for (String p : path.split("\\.")) {
            if (cur == null || !cur.isJsonObject()) return null;
            cur = cur.getAsJsonObject().get(p);
        }
        return cur;
    }

    private static boolean scalarEquals(JsonElement expected, String actual) {
        JsonPrimitive p = expected.getAsJsonPrimitive();
        if (p.isNumber() && actual.matches("-?\\d+(\\.\\d+)?")) {
            try { return new java.math.BigDecimal(p.getAsString()).compareTo(new java.math.BigDecimal(actual)) == 0; }
            catch (NumberFormatException ignored) { }
        }
        return p.getAsString().equals(actual);
    }

    private static String brief(String s) {
        if (s == null) return "";
        String one = s.replace('\n', ' ').replace('\r', ' ');
        return one.length() <= 300 ? one : one.substring(0, 300) + "…";
    }
}
