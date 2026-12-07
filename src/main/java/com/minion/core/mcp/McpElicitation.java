package com.minion.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * elicitation——server 发起的用户输入请求（v2.4 §3.7 P1 立的骨架，2026-12-07 W10 按 MCP 2025-06-18 标准接通）。
 *
 * <p>标准请求是 {@code elicitation/create}，params = {@code { message, requestedSchema }}；requestedSchema 是一份
 * JSON Schema（type: object + properties + required）。以前这里解析的是自造的 {@code fields} 数组，也没有接到连接上。
 * 现在只认标准写法：字符串（format: password / writeOnly 按密码处理）、数字、整数、布尔、枚举五种；
 * 嵌套对象 / 数组这类看不懂的字段整份回绝（标准要求客户端拒绝它不理解的 schema），不让用户填一半才发现用不了。
 *
 * <p>限制：字段数 ≤8、标签 ≤60、单值 ≤500、枚举候选 ≤32。密码字段掩码渲染，回传值照常但不落日志。
 * 超时 / 取消 / 无界面一律 decline（出错回 cancel）。
 */
public final class McpElicitation {

    public static final String TYPE_TEXT = "text";
    public static final String TYPE_PASSWORD = "password";
    public static final String TYPE_NUMBER = "number";
    public static final String TYPE_INTEGER = "integer";
    public static final String TYPE_BOOLEAN = "boolean";
    public static final String TYPE_ENUM = "enum";

    /** 单次请求的字段定义（按 requestedSchema.properties 里的一项） */
    public static final class Field {
        public final String name;
        public final String label;          // title，没有就用字段名
        public final String type;           // text | password | number | integer | boolean | enum
        public final boolean required;
        public final String placeholder;    // description，没有 = null
        /** enum 类型的候选值（一律按字符串给界面）；其它类型 = 空表 */
        public final List<String> options;

        Field(String name, String label, String type, boolean required, String placeholder,
                List<String> options) {
            this.name = name;
            this.label = label;
            this.type = type;
            this.required = required;
            this.placeholder = placeholder;
            this.options = Collections.unmodifiableList(new ArrayList<String>(options));
        }

        public boolean isSecret() { return TYPE_PASSWORD.equals(type); }
    }

    /** 一次 elicitation/create：哪个服务器、说明、字段。界面照它渲染表单 */
    public static final class Request {
        public final String server;
        public final String message;
        public final Field[] fields;

        Request(String server, String message, Field[] fields) {
            this.server = server;
            this.message = message;
            this.fields = fields;
        }
    }

    /** 响应：accept 携带 content；decline 是用户拒绝；cancel 是这边出错 / 超时 / 没有界面 */
    public static final class Response {
        public final String action;        // accept | decline | cancel
        public final JsonObject content;   // 字段名→按类型整理后的值（仅 accept）

        private Response(String action, JsonObject content) {
            this.action = action;
            this.content = content;
        }

        public static Response decline() { return new Response("decline", null); }

        public static Response cancel() { return new Response("cancel", null); }

        public static Response accept(JsonObject content) { return new Response("accept", content); }

        public boolean accepted() { return "accept".equals(action); }

        /** 序列化为 MCP JSON-RPC result（标准的三个动作，不带多余字段） */
        public JsonObject toResult() {
            JsonObject o = new JsonObject();
            o.addProperty("action", action);
            if (accepted() && content != null) o.add("content", content);
            return o;
        }
    }

    public static final int MAX_FIELDS = 8;
    public static final int MAX_LABEL_CHARS = 60;
    public static final int MAX_VALUE_CHARS = 500;
    public static final int MAX_OPTIONS = 32;

    /**
     * 按标准解析 elicitation/create 的 params。看不懂、超限、畸形一律返回 null（调用方回绝）。
     */
    public static Field[] parseRequestedSchema(JsonObject params) {
        if (params == null) return null;
        JsonObject schema = params.has("requestedSchema") && params.get("requestedSchema").isJsonObject()
                ? params.getAsJsonObject("requestedSchema") : null;
        if (schema == null) return null;
        if (schema.has("type") && !"object".equals(text(schema, "type"))) return null;
        JsonObject properties = schema.has("properties") && schema.get("properties").isJsonObject()
                ? schema.getAsJsonObject("properties") : null;
        if (properties == null || properties.entrySet().isEmpty() || properties.entrySet().size() > MAX_FIELDS)
            return null;
        List<String> required = new ArrayList<String>();
        if (schema.has("required") && schema.get("required").isJsonArray())
            for (JsonElement e : schema.getAsJsonArray("required"))
                if (e.isJsonPrimitive()) required.add(e.getAsString());

        List<Field> out = new ArrayList<Field>();
        List<String> names = new ArrayList<String>(properties.keySet());
        Collections.sort(names);   // JSON 对象键序不定：按名字排，表单每次一个样
        for (String name : names) {
            if (name.trim().isEmpty() || !properties.get(name).isJsonObject()) return null;
            JsonObject p = properties.getAsJsonObject(name);
            String type = text(p, "type");
            List<String> options = new ArrayList<String>();
            if (p.has("enum") && p.get("enum").isJsonArray()) {
                if (!"string".equals(type) && type != null) return null;   // 数字枚举等：界面按字符串给，先不接
                JsonArray choices = p.getAsJsonArray("enum");
                if (choices.size() == 0 || choices.size() > MAX_OPTIONS) return null;
                for (JsonElement choice : choices) {
                    if (!choice.isJsonPrimitive()) return null;
                    options.add(choice.getAsString());
                }
                type = TYPE_ENUM;
            } else if ("string".equals(type)) {
                boolean writeOnly = p.has("writeOnly") && p.get("writeOnly").isJsonPrimitive()
                        && p.getAsJsonPrimitive("writeOnly").getAsBoolean();
                type = "password".equals(text(p, "format")) || writeOnly ? TYPE_PASSWORD : TYPE_TEXT;
            } else if ("number".equals(type) || "integer".equals(type) || "boolean".equals(type)) {
                // 原样
            } else {
                return null;   // 嵌套对象 / 数组 / 缺类型：看不懂，整份回绝
            }
            String label = clip(text(p, "title") == null ? name : text(p, "title"), MAX_LABEL_CHARS);
            if (label == null || label.trim().isEmpty()) return null;
            out.add(new Field(name, label, type, required.contains(name), clip(text(p, "description"),
                    MAX_LABEL_CHARS), options));
        }
        return out.toArray(new Field[out.size()]);
    }

    /**
     * 按字段类型校验并整理用户输入 → 回给服务器的 content；不合要求返回 null（界面提示后让用户改）。
     * 必填不能缺；文本 ≤500；数字 / 整数 / 布尔按类型收；枚举必须在候选里。
     */
    public static JsonObject validate(Field[] fields, JsonObject userInput) {
        if (fields == null || userInput == null) return null;
        JsonObject content = new JsonObject();
        for (Field f : fields) {
            if (!userInput.has(f.name) || userInput.get(f.name).isJsonNull()) {
                if (f.required) return null;
                continue;
            }
            JsonElement raw = userInput.get(f.name);
            if (!raw.isJsonPrimitive()) return null;
            JsonPrimitive value = raw.getAsJsonPrimitive();
            if (TYPE_BOOLEAN.equals(f.type)) {
                if (!value.isBoolean()) return null;
                content.addProperty(f.name, value.getAsBoolean());
            } else if (TYPE_NUMBER.equals(f.type) || TYPE_INTEGER.equals(f.type)) {
                if (!value.isNumber()) return null;
                double number = value.getAsDouble();
                if (Double.isNaN(number) || Double.isInfinite(number)) return null;
                if (TYPE_INTEGER.equals(f.type) && number != Math.rint(number)) return null;
                content.add(f.name, new JsonPrimitive(TYPE_INTEGER.equals(f.type)
                        ? (Number) Long.valueOf((long) number) : (Number) Double.valueOf(number)));
            } else if (TYPE_ENUM.equals(f.type)) {
                if (!f.options.contains(value.getAsString())) return null;
                content.addProperty(f.name, value.getAsString());
            } else {
                String s = value.getAsString();
                if (s.trim().isEmpty() && f.required) return null;
                if (s.length() > MAX_VALUE_CHARS) return null;
                content.addProperty(f.name, s);
            }
        }
        return content;
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    private static String clip(String s, int max) {
        return s == null ? null : (s.length() <= max ? s : s.substring(0, max) + "…");
    }

    private McpElicitation() { }
}
