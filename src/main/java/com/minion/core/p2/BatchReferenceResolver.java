package com.minion.core.p2;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 声明式批次步骤间引用：{@code ${step.<id>.<field>[.<sub>...]}}。
 * 只允许引用前面已声明的步骤 id（前向引用与自引用一律在预检拒绝，不可能成环死锁）；
 * 单次替换不二次展开替换结果，限制路径长度、嵌套段数、单值与总解析长度。
 */
public final class BatchReferenceResolver {
    public static final int MAX_PATH_CHARS = 200;
    public static final int MAX_SEGMENTS = 16;
    public static final int MAX_VALUE_CHARS = 8000;
    public static final int MAX_RESOLVED_CHARS = 16000;
    private static final Pattern TEMPLATE = Pattern.compile("\\$\\{([^{}]*)\\}");
    private static final Pattern ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,39}");
    private static final Pattern FIELD = Pattern.compile("[A-Za-z0-9_\\-一-鿿]+");

    private BatchReferenceResolver() { }

    /** 扫描树里所有 ${step...} 引用做预检：语法、深度、长度、id 已声明且严格早于当前步。 */
    public static void validateReferences(JsonElement tree, Map<String, Integer> stepOrder, int currentIndex) {
        if (tree == null || tree.isJsonNull()) return;
        if (tree.isJsonPrimitive()) {
            if (tree.getAsJsonPrimitive().isString()) checkString(tree.getAsString(), stepOrder, currentIndex);
            return;
        }
        if (tree.isJsonArray()) {
            for (JsonElement e : tree.getAsJsonArray()) validateReferences(e, stepOrder, currentIndex);
            return;
        }
        for (Map.Entry<String, JsonElement> e : tree.getAsJsonObject().entrySet())
            validateReferences(e.getValue(), stepOrder, currentIndex);
    }

    public static void checkString(String text, Map<String, Integer> stepOrder, int currentIndex) {
        if (text == null || text.indexOf("${") < 0) return;
        Matcher m = TEMPLATE.matcher(text);
        StringBuilder rest = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String path = m.group(1).trim();
            if (isStepRef(path)) validateStepPath(path, stepOrder, currentIndex);
            rest.append(text, last, m.start());
            last = m.end();
        }
        rest.append(text, last, text.length());
        if (rest.indexOf("${") >= 0)
            throw new BatchStepException("REFERENCE_INVALID", "存在未闭合的 ${ 模板引用");
    }

    public static boolean isStepRef(String path) {
        return path != null && ("step".equals(path) || path.startsWith("step."));
    }

    private static void validateStepPath(String path, Map<String, Integer> stepOrder, int currentIndex) {
        if (path.length() > MAX_PATH_CHARS)
            throw new BatchStepException("REFERENCE_TOO_LARGE", "引用路径超过 " + MAX_PATH_CHARS + " 字符上限");
        String[] parts = path.split("\\.", -1);
        if (parts.length < 3)
            throw new BatchStepException("REFERENCE_INVALID", "步骤引用须写成 ${step.<id>.<field>}，当前为 ${" + path + "}");
        if (parts.length > MAX_SEGMENTS)
            throw new BatchStepException("REFERENCE_INVALID", "引用嵌套深度超过 " + MAX_SEGMENTS + " 段上限: ${" + path + "}");
        if (!ID.matcher(parts[1]).matches())
            throw new BatchStepException("REFERENCE_INVALID", "步骤引用 id 非法: " + parts[1]);
        for (int i = 2; i < parts.length; i++)
            if (!FIELD.matcher(parts[i]).matches())
                throw new BatchStepException("REFERENCE_INVALID", "引用字段段非法: " + parts[i]);
        Integer refIdx = stepOrder == null ? null : stepOrder.get(parts[1]);
        if (refIdx == null)
            throw new BatchStepException("REFERENCE_NOT_FOUND", "引用了未声明的步骤 id「" + parts[1] + "」");
        if (refIdx >= currentIndex)
            throw new BatchStepException("REFERENCE_FORWARD_OR_CYCLE",
                    "只允许引用前面步骤的结果，${" + path + "} 引用了自身或后面的第 " + (refIdx + 1) + " 步");
    }

    /** 深度拷贝 args 并代入已完成步骤输出；缺失值 / 超长值抛出带精确分类的 BatchStepException。 */
    public static JsonObject bindArgs(JsonObject args, Map<String, JsonObject> stepResults,
                                     Map<String, Integer> stepOrder, int currentIndex) {
        if (args == null) return new JsonObject();
        return (JsonObject) bindValue(args.deepCopy(), stepResults, stepOrder, currentIndex);
    }

    private static JsonElement bindValue(JsonElement node, Map<String, JsonObject> results,
                                        Map<String, Integer> order, int currentIndex) {
        if (node == null || node.isJsonNull()) return node;
        if (node.isJsonPrimitive()) {
            if (!node.getAsJsonPrimitive().isString()) return node;
            String text = node.getAsString();
            if (text.indexOf("${step.") < 0) return new JsonPrimitive(text);
            checkString(text, order, currentIndex);
            Matcher m = TEMPLATE.matcher(text);
            StringBuilder sb = new StringBuilder();
            int last = 0;
            while (m.find()) {
                sb.append(text, last, m.start());
                String path = m.group(1).trim();
                if (isStepRef(path)) sb.append(escapeForTemplate(resolveRef(path, results)));
                else sb.append(m.group(0));
                last = m.end();
            }
            sb.append(text.substring(last));
            String out = sb.toString();
            if (out.length() > MAX_RESOLVED_CHARS)
                throw new BatchStepException("REFERENCE_TOO_LARGE", "引用代入后字符串超过 " + MAX_RESOLVED_CHARS + " 字符上限");
            return new JsonPrimitive(out);
        }
        if (node.isJsonArray()) {
            JsonArray arr = new JsonArray();
            for (JsonElement e : node.getAsJsonArray()) arr.add(bindValue(e, results, order, currentIndex));
            return arr;
        }
        JsonObject obj = new JsonObject();
        for (Map.Entry<String, JsonElement> e : node.getAsJsonObject().entrySet())
            obj.add(e.getKey(), bindValue(e.getValue(), results, order, currentIndex));
        return obj;
    }

    /** 字段提取时若结果恰好是单个占位符且原始值不是字符串（数字/布尔），返回原始文本；统一字符串安全代入。 */
    private static String escapeForTemplate(String value) {
        return value == null ? "" : value;
    }

    public static String resolveRef(String path, Map<String, JsonObject> stepResults) {
        String[] parts = path.split("\\.");
        JsonObject root = stepResults == null ? null : stepResults.get(parts[1]);
        if (root == null) throw new BatchStepException("REFERENCE_NOT_FOUND", "步骤「" + parts[1] + "」尚未产出可用结果");
        JsonElement cur = root;
        for (int i = 2; i < parts.length; i++) {
            if (cur == null || cur.isJsonNull()) throw missing(path, parts[i]);
            if (cur.isJsonObject()) cur = cur.getAsJsonObject().get(parts[i]);
            else if (cur.isJsonArray() && parts[i].matches("\\d{1,4}")) {
                int idx = Integer.parseInt(parts[i]);
                JsonArray arr = cur.getAsJsonArray();
                cur = idx < arr.size() ? arr.get(idx) : null;
            } else throw new BatchStepException("REFERENCE_NOT_FOUND",
                    "路径中途遇到非对象值: ${" + path + "}（段 " + parts[i] + "）");
        }
        if (cur == null || cur.isJsonNull() || !cur.isJsonPrimitive())
            throw missing(path, "末段");
        String value = cur.getAsString();
        if (value.length() > MAX_VALUE_CHARS)
            throw new BatchStepException("REFERENCE_TOO_LARGE", "引用值超过 " + MAX_VALUE_CHARS + " 字符上限: ${" + path + "}");
        return value;
    }

    private static BatchStepException missing(String path, String seg) {
        return new BatchStepException("REFERENCE_NOT_FOUND", "引用 ${" + path + "} 取不到字段「" + seg + "」或非单个值");
    }

    public static List<String> referencedIds(String text) {
        List<String> ids = new ArrayList<String>();
        if (text == null) return ids;
        Matcher m = TEMPLATE.matcher(text);
        while (m.find()) {
            String path = m.group(1).trim();
            if (path.startsWith("step.") && !ids.contains(path.split("\\.")[1])) ids.add(path.split("\\.")[1]);
        }
        return ids;
    }
}
