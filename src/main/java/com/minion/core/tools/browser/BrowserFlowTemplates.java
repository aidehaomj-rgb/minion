package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 流程里的 {@code ${变量}}（内网浏览器方案 BR16，2026-12-16）：代入参数的那一步和「按角色 + 名字在快照里找引用」。
 * 纯逻辑，不碰浏览器、不碰文件；取不到值抛 {@link IOException}，话说清是哪一步、哪个变量。
 */
final class BrowserFlowTemplates {
    private BrowserFlowTemplates() { }

    /**
     * 快照 tree 里的一行：「    [e12] button "查询" in-viewport」；子 frame 的引用带前缀「[f1:e12]」；增量输出里前面多一个「+ 」「~ 」
     * （带「- 」的是已经消失的节点，不在这里解析）。名字后面可以跟 value="…" / disabled / checked / unchecked / in-viewport /
     * focused / scrollable（{@link AccessibilitySnapshot} 的写法），名字取到第一个后面跟着这些的引号为止
     */
    private static final Pattern REF_LINE = Pattern.compile("^\\s*[+~]?\\s*\\[((?:f\\d+:)?e\\d+)\\] (\\S+) \"(.*?)\"(?= value=\"| disabled| checked| unchecked| in-viewport| focused| scrollable|\\s*$)");

    /** 值里的 ${…} 都换掉：字符串才换，数字 / 布尔原样，对象和数组进去递归（出来的是一份新的） */
    static JsonElement fill(JsonElement value, Map<String, JsonElement> roots, String where) throws IOException {
        if (value == null || value.isJsonNull()) return value;
        if (value.isJsonPrimitive()) {
            return value.getAsJsonPrimitive().isString() ? new JsonPrimitive(fill(value.getAsString(), roots, where)) : value;
        }
        if (value.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement item : value.getAsJsonArray()) out.add(fill(item, roots, where));
            return out;
        }
        JsonObject out = new JsonObject();
        for (Map.Entry<String, JsonElement> e : value.getAsJsonObject().entrySet()) out.add(e.getKey(), fill(e.getValue(), roots, where));
        return out;
    }

    static String fill(String text, Map<String, JsonElement> roots, String where) throws IOException {
        Matcher m = BrowserFlow.TEMPLATE.matcher(text);
        if (!m.find()) return checked(text, where);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        do {
            sb.append(text, last, m.start()).append(resolve(m.group(1), roots, where));
            last = m.end();
        } while (m.find());
        sb.append(text.substring(last));
        checked(text.substring(last), where);   // 存之前校验过，这里兜一道：没写完的 ${ 不当成普通文字放过去
        return sb.toString();
    }

    /** 一段文字里没有没写完的 ${ */
    private static String checked(String text, String where) throws IOException {
        if (text.indexOf("${") >= 0) throw new IOException(where + "里的模板写法不对（有没写完的 ${）");
        return text;
    }

    /** 一个 ${…} 的值：按点号一层层取；取不到、取到的不是单个值，都抛 IOException 说明是哪里断的 */
    static String resolve(String path, Map<String, JsonElement> roots, String where) throws IOException {
        if (!BrowserFlow.PATH.matcher(path).matches()) throw new IOException(where + "里的 ${" + path + "} 写法不对（${名字.名字}，名字之间用点）");
        String[] parts = path.split("\\.");
        JsonElement root = roots.get(parts[0]);
        if (root == null) throw new IOException(where + "用到了没有定义的变量 " + parts[0]);
        // 语义定位：<快照>.ref.<角色>.<名字…> → 这份快照里第一个这个角色、这个名字的节点的引用（@e12 / @f1:e12）
        if (parts.length >= 4 && "ref".equals(parts[1])) return ref(root, parts[2], join(parts, 3), path, where);
        JsonElement cur = root;
        int i = 1;
        // 一层一层往下取；路径还没走完就碰到了单个值（比如 ${snap.pageVersion.x}），和走完了取到对象 / 数组一样，都取不到单个值
        for (; i < parts.length && cur != null && cur.isJsonObject(); i++) cur = cur.getAsJsonObject().get(parts[i]);
        if (i < parts.length || cur == null || cur.isJsonNull() || !cur.isJsonPrimitive())
            throw new IOException(where + "里的 ${" + path + "} 取不到单个值（路径里有一段没有，或者取到的是对象 / 数组）");
        return cur.getAsString();
    }

    static String ref(JsonElement snapshot, String role, String name, String path, String where) throws IOException {
        if (snapshot == null || !snapshot.isJsonObject() || !snapshot.getAsJsonObject().has("tree") || !snapshot.getAsJsonObject().get("tree").isJsonPrimitive())
            throw new IOException(where + "里的 ${" + path + "}：这一步的结果不是一份快照（要先有带 name 的 ax_snapshot）");
        for (String line : snapshot.getAsJsonObject().get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) return "@" + m.group(1);
        }
        throw new IOException(where + "里的 ${" + path + "}：快照里没有角色是「" + role + "」、名字是「" + name + "」的节点（看那份 ax_snapshot 的 tree）");
    }

    /** 这段文字里出现的变量根名字（写法不对的不算）；用来判断用没用到 ${out} */
    static boolean usesRoot(String text, String root) {
        Matcher m = BrowserFlow.TEMPLATE.matcher(text);
        while (m.find()) {
            String path = m.group(1);
            if (BrowserFlow.PATH.matcher(path).matches() && root.equals(BrowserFlow.root(path))) return true;
        }
        return false;
    }

    /** 一份流程里（步骤的参数和 outputs）用没用到某个根名字 */
    static boolean usesRoot(BrowserFlow flow, String root) {
        if (flow.steps != null) for (JsonElement step : flow.steps) if (usesRoot(step, root)) return true;
        if (flow.outputs != null) for (Map.Entry<String, String> e : flow.outputs.entrySet()) if (usesRoot(e.getValue(), root)) return true;
        return false;
    }

    private static boolean usesRoot(JsonElement value, String root) {
        if (value == null || value.isJsonNull()) return false;
        if (value.isJsonPrimitive()) return value.getAsJsonPrimitive().isString() && usesRoot(value.getAsString(), root);
        if (value.isJsonArray()) {
            for (JsonElement item : value.getAsJsonArray()) if (usesRoot(item, root)) return true;
            return false;
        }
        for (Map.Entry<String, JsonElement> e : value.getAsJsonObject().entrySet()) if (usesRoot(e.getValue(), root)) return true;
        return false;
    }

    private static String join(String[] parts, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < parts.length; i++) {
            if (i > from) sb.append('.');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    /** 一次工具调用的结果文字 → 留给后面步骤用的 JSON：是对象就原样，数组包成 items，别的（含不是 JSON 的文字）包成 result */
    static JsonObject captured(String output) {
        JsonObject out = new JsonObject();
        if (output == null) { out.add("result", new JsonPrimitive("")); return out; }
        try {
            JsonElement parsed = new com.google.gson.JsonParser().parse(output);
            if (parsed.isJsonObject()) return parsed.getAsJsonObject();
            if (parsed.isJsonArray()) { out.add("items", parsed); return out; }
            if (parsed.isJsonPrimitive()) { out.add("result", parsed); return out; }
        } catch (RuntimeException notJson) { }
        out.addProperty("result", output);
        return out;
    }

    /** 关联的站点档案 → 模板里 ${site.…} 能取到的样子（id / name / origin / entryUrl / notes / paths / selectors）。origin 是第一个源，用来和站内路径拼成完整地址 */
    static JsonObject siteJson(BrowserSite site) {
        JsonObject out = new JsonObject();
        out.addProperty("id", site.id);
        out.addProperty("name", site.name);
        out.addProperty("origin", site.origins.isEmpty() ? "" : site.origins.get(0));
        out.addProperty("entryUrl", site.entryUrl);
        out.addProperty("notes", site.notes);
        JsonObject paths = new JsonObject();
        for (Map.Entry<String, String> e : site.paths.entrySet()) paths.addProperty(e.getKey(), e.getValue());
        out.add("paths", paths);
        JsonObject selectors = new JsonObject();
        for (Map.Entry<String, String> e : site.selectors.entrySet()) selectors.addProperty(e.getKey(), e.getValue());
        out.add("selectors", selectors);
        return out;
    }
}
