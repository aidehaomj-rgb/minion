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
            if (!isSafeRegex(re))
                throw new BatchStepException("REGEX_UNSAFE", "valueMatches 正则不在安全子集内：含嵌套量词/量词组交替/堆叠量词/反向引用等回溯炸弹构造，"
                        + "或可变量词数超过安全上限 " + MAX_REGEX_QUANTIFIERS);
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
                    else {
                        String pat = ev.getAsString();
                        if (!isSafeRegex(pat))
                            return new Result(false, false, "REGEX_UNSAFE",
                                    "valueMatches 正则含回溯炸弹风险构造或可变量词数超过安全上限 " + MAX_REGEX_QUANTIFIERS
                                            + "，已拒绝执行（REGEX_UNSAFE）", brief(actual));
                        String input = actual.length() > MAX_MATCH_INPUT_CHARS
                                ? actual.substring(0, MAX_MATCH_INPUT_CHARS) : actual;
                        try { ok = Pattern.compile(pat).matcher(input).find(); }
                        catch (RuntimeException bad) {
                            return new Result(false, false, "REGEX_UNSAFE",
                                    "valueMatches 正则执行失败（REGEX_UNSAFE）: " + bad.getMessage(), brief(actual));
                        }
                    }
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

    /** valueMatches 只在读回值前这么多字符内匹配。 */
    private static final int MAX_MATCH_INPUT_CHARS = 512;
    /**
     * valueMatches 允许的可变量词总数：* + ? 和 {m,n}（m<n）各算一个，定长 {n} 不重试、不计。
     * 回溯引擎不响应中断，耗时只能靠这组上限兜：k 个可变量词、输入 N 字时最坏约 N^(k+1) 步，
     * 2×512 是百毫秒级，3×512 实测要十几秒。
     */
    private static final int MAX_REGEX_QUANTIFIERS = 2;
    private static final int MAX_GROUP_DEPTH = 16;

    public static boolean looksStale(String s) {
        if (s == null) return false;
        JsonObject o = parseObject(s);
        if (o != null) {
            JsonElement st = o.get("stale");
            if (st != null && st.isJsonPrimitive() && st.getAsJsonPrimitive().isBoolean() && st.getAsBoolean()) return true;
            for (String k : new String[]{"failureClass", "errorCategory", "errorCode", "code", "status"}) {
                String v = optString(o, k);
                if (v != null && isStaleCode(v)) return true;
            }
            return false;
        }
        String l = s.toLowerCase(java.util.Locale.ROOT);
        for (String code : new String[]{"stale_observation", "stale_snapshot", "observation_stale", "snapshot_stale"})
            if (l.contains(code)) return true;
        return l.contains("stale observation") || l.contains("observation is stale") || l.contains("snapshot is stale")
                || l.contains("快照已过期") || l.contains("快照已改变") || l.contains("快照已变");
    }

    private static boolean isStaleCode(String v) {
        String u = v.trim().toUpperCase(java.util.Locale.ROOT);
        return "STALE".equals(u) || "STALE_OBSERVATION".equals(u) || "STALE_SNAPSHOT".equals(u)
                || "OBSERVATION_STALE".equals(u) || "SNAPSHOT_STALE".equals(u) || "OBSERVATION_EXPIRED".equals(u);
    }

    /**
     * 拒绝嵌套量词组、量词组交替、嵌套重复组、堆叠量词与数字反向引用等回溯炸弹构造，
     * 并限制可变量词总数（顶层连续的独立量词 .*.* / a*a* 每个都算）与组嵌套深度。
     */
    public static boolean isSafeRegex(String re) {
        if (re == null || re.isEmpty() || re.length() > 200) return false;
        java.util.ArrayDeque<GroupFlags> stack = new java.util.ArrayDeque<GroupFlags>();
        stack.push(new GroupFlags());
        int quantifiers = 0;
        int n = re.length();
        for (int i = 0; i < n; i++) {
            char c = re.charAt(i);
            GroupFlags top = stack.peek();
            if (c == '\\') {
                if (i + 1 >= n) return false;
                char e = re.charAt(++i);
                if ((e >= '1' && e <= '9') || e == 'k') return false;
                if ((e == 'p' || e == 'P') && i + 1 < n && re.charAt(i + 1) == '{') {
                    int close = re.indexOf('}', i + 2);
                    if (close < 0) return false;
                    i = close;
                }
                top.lastQuantifier = false;
                continue;
            }
            if (c == '[') {
                int j = i + 1;
                if (j < n && re.charAt(j) == '^') j++;
                if (j < n && re.charAt(j) == ']') j++;
                while (j < n && re.charAt(j) != ']') {
                    if (re.charAt(j) == '\\') j++;
                    j++;
                }
                if (j >= n) return false;
                i = j;
                top.lastQuantifier = false;
                continue;
            }
            if (c == '(') {
                if (stack.size() >= MAX_GROUP_DEPTH) return false;
                stack.push(new GroupFlags());
                if (i + 1 < n && re.charAt(i + 1) == '?') {
                    i += 2;
                    if (i < n && re.charAt(i) == '<') {
                        i++;
                        if (i < n && (re.charAt(i) == '=' || re.charAt(i) == '!')) { /* lookbehind */ }
                        else { while (i < n && re.charAt(i) != '>') i++; if (i >= n) return false; }
                    }
                }
                continue;
            }
            if (c == ')') {
                if (stack.size() <= 1) return false;
                GroupFlags closed = stack.pop();
                GroupFlags parent = stack.peek();
                if (i + 1 < n && isQuantifierAt(re, i + 1)) {
                    if (closed.hasQuantifier || closed.hasAlternation) return false;
                    parent.hasQuantifier = true;
                    parent.lastQuantifier = true;
                    if (!isFixedBrace(re, i + 1) && ++quantifiers > MAX_REGEX_QUANTIFIERS) return false;
                    i = skipBraceQuantifier(re, i + 1) - 1;
                } else {
                    parent.lastQuantifier = false;
                }
                parent.hasQuantifier |= closed.hasQuantifier;
                parent.hasAlternation |= closed.hasAlternation;
                continue;
            }
            if (c == '|') { top.hasAlternation = true; top.lastQuantifier = false; continue; }
            if (c == '*' || c == '+' || c == '?') {
                if (top.lastQuantifier) {
                    if (c == '?') continue;   // 惰性量词后缀 a*? / a+?
                    return false;
                }
                top.hasQuantifier = true; top.lastQuantifier = true;
                if (++quantifiers > MAX_REGEX_QUANTIFIERS) return false;
                continue;
            }
            if (c == '{' && isBraceQuantifier(re, i)) {
                if (top.lastQuantifier) return false;
                top.hasQuantifier = true; top.lastQuantifier = true;
                if (!isFixedBrace(re, i) && ++quantifiers > MAX_REGEX_QUANTIFIERS) return false;
                i = skipBraceQuantifier(re, i) - 1;
                continue;
            }
            top.lastQuantifier = false;
        }
        return stack.size() == 1;
    }

    private static final class GroupFlags {
        boolean hasQuantifier, hasAlternation, lastQuantifier;
    }

    private static boolean isQuantifierAt(String re, int pos) {
        char c = re.charAt(pos);
        return c == '*' || c == '+' || c == '?' || (c == '{' && isBraceQuantifier(re, pos));
    }

    private static boolean isBraceQuantifier(String re, int pos) {
        if (pos >= re.length() || re.charAt(pos) != '{') return false;
        int i = pos + 1, n = re.length(), digits = 0;
        while (i < n && Character.isDigit(re.charAt(i))) { i++; digits++; }
        if (digits == 0) return false;
        if (i < n && re.charAt(i) == ',') {
            i++;
            while (i < n && Character.isDigit(re.charAt(i))) i++;
        }
        return i < n && re.charAt(i) == '}';
    }

    /** {n} / {n,n} 是定长重复，没有可回退的分配点。 */
    private static boolean isFixedBrace(String re, int pos) {
        if (!isBraceQuantifier(re, pos)) return false;
        int i = pos + 1, n = re.length();
        int minStart = i;
        while (Character.isDigit(re.charAt(i))) i++;
        String min = re.substring(minStart, i);
        if (re.charAt(i) != ',') return true;
        int maxStart = ++i;
        while (Character.isDigit(re.charAt(i))) i++;
        return !min.isEmpty() && min.equals(re.substring(maxStart, i));
    }

    private static int skipBraceQuantifier(String re, int pos) {
        if (pos >= re.length() || re.charAt(pos) != '{') return pos + 1;
        int close = re.indexOf('}', pos + 1);
        return close < 0 ? pos + 1 : close + 1;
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
