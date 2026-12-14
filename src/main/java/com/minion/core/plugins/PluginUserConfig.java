package com.minion.core.plugins;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.minion.core.security.SecretRef;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 插件的用户配置声明（能力补齐 WP16，2026-12-14）：{@code plugin.json} 里可选的 {@code userConfig} 对象。
 *
 * <pre>
 * "userConfig": {
 *   "baseUrl": { "type": "string", "title": "服务地址", "default": "http://intranet/", "pattern": "^https?://" },
 *   "apiKey":  { "type": "string", "title": "访问令牌", "required": true, "sensitive": true, "minLength": 8 },
 *   "retries": { "type": "integer", "default": 3, "minimum": 0, "maximum": 10 },
 *   "mode":    { "type": "string", "enum": ["fast", "deep"], "default": "fast" },
 *   "verbose": { "type": "boolean", "default": false }
 * }
 * </pre>
 *
 * <p>只认这里列出的键。声明里出现别的键、默认值和声明对不上（类型不对、不在枚举里、不符合正则……）、必填项或敏感项
 * 带默认值、{@code scope} 不是 {@code user}——整个声明无效：插件装不上，装了的也不装载（{@link PluginPackageVerifier}）。
 * 敏感项必须是字符串，它的值只进 {@link com.minion.core.security.SecretStore}，任何地方都不显示。
 *
 * <p>声明只说「有哪些项、每项长什么样」。值存在 {@link PluginConfigStore} 里；脚本工具和 MCP 服务器各自在声明里写明
 * 读哪几项（{@link ScriptToolDeclaration#userConfig}、{@code ${userConfig.<键>}}），运行时才注入。
 * 没声明 {@code userConfig} 的插件行为不变。
 *
 * <p>作用域现在只有 {@code user} 一种（跟着这台机器的当前用户走，和已安装插件存在一起）；项目级配置没做，
 * 写了别的值直接拒绝，不悄悄当成 user。
 */
public final class PluginUserConfig {
    public static final String STRING = "string", INTEGER = "integer", NUMBER = "number", BOOLEAN = "boolean";
    public static final int MAX_FIELDS = 32;
    /** 没写 maxLength 的字符串（含敏感项）最长这么多字符 */
    public static final int MAX_VALUE_CHARS = 8192;
    static final String USER_SCOPE = "user";
    private static final int MAX_KEY = 40, MAX_TITLE = 80, MAX_DESCRIPTION = 500, MAX_ENUM = 32, MAX_ENUM_ITEM = 200,
            MAX_PATTERN = 500;
    /** 整数按 double 存，超出这个范围就不精确了 */
    private static final double MAX_INTEGER = 9007199254740992d;
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0," + (MAX_KEY - 1) + "}");
    private static final Set<String> FIELD_KEYS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "type", "title", "description", "required", "default", "enum", "sensitive", "pattern",
            "minLength", "maxLength", "minimum", "maximum", "scope")));
    private static final List<String> TYPES = Collections.unmodifiableList(Arrays.asList(STRING, INTEGER, NUMBER, BOOLEAN));

    /** 一个配置项的声明 */
    public static final class Field {
        public final String key;
        public final String type;
        /** 没写 = 配置项的名字 */
        public final String title;
        /** 没写 = 空串 */
        public final String description;
        public final boolean required;
        /** 值只进密钥库、任何地方都不显示；只有字符串能声明成敏感 */
        public final boolean sensitive;
        /** 没写默认值 = null；必填项和敏感项不许带默认值 */
        public final JsonPrimitive defaultValue;
        /** 枚举取值（只有字符串能写）；没写 = 空 */
        public final List<String> options;
        /** 值里须能找到的正则（与 JSON Schema 的 pattern 一致：不要求整体匹配；只有字符串能写）；没写 = null */
        public final String pattern;
        public final Integer minLength, maxLength;
        public final Double minimum, maximum;
        public final String scope;
        private final Pattern compiled;

        Field(String key, String type, String title, String description, boolean required, boolean sensitive,
                JsonPrimitive defaultValue, List<String> options, String pattern, Integer minLength, Integer maxLength,
                Double minimum, Double maximum, String scope) {
            this.key = key;
            this.type = type;
            this.title = title;
            this.description = description;
            this.required = required;
            this.sensitive = sensitive;
            this.defaultValue = defaultValue;
            this.options = Collections.unmodifiableList(new ArrayList<String>(options));
            this.pattern = pattern;
            this.minLength = minLength;
            this.maxLength = maxLength;
            this.minimum = minimum;
            this.maximum = maximum;
            this.scope = scope;
            this.compiled = pattern == null ? null : Pattern.compile(pattern);
        }

        /** 值与这份声明对不上时返回一句说明（不含值）；对得上返回 null */
        public String problem(JsonElement value) {
            if (value == null || !value.isJsonPrimitive()) return "须是 " + typeName(type);
            JsonPrimitive v = value.getAsJsonPrimitive();
            if (STRING.equals(type)) {
                if (!v.isString()) return "须是字符串";
                String s = v.getAsString();
                int limit = maxLength == null ? MAX_VALUE_CHARS : maxLength;
                if (s.length() > limit) return "超过 " + limit + " 个字符";
                if (minLength != null && s.length() < minLength) return "不足 " + minLength + " 个字符";
                if (!options.isEmpty() && !options.contains(s)) return "取值须在 " + String.join(" / ", options) + " 之内";
                // 与 JSON Schema 的 pattern 一个口径：值里能找到就算符合，不要求整体匹配（要整体匹配自己写 ^ 和 $）
                if (compiled != null && !compiled.matcher(s).find()) return "须符合 " + pattern;
            } else if (INTEGER.equals(type) || NUMBER.equals(type)) {
                if (!v.isNumber()) return "须是 " + typeName(type);
                double d = v.getAsDouble();
                if (Double.isNaN(d) || Double.isInfinite(d)) return "须是有限的数";
                if (INTEGER.equals(type) && (d != Math.rint(d) || Math.abs(d) > MAX_INTEGER)) return "须是整数";
                if (minimum != null && d < minimum) return "不能小于 " + plain(minimum);
                if (maximum != null && d > maximum) return "不能大于 " + plain(maximum);
            } else if (!v.isBoolean()) return "须是 true 或 false";
            return null;
        }

        /** 给清单和设置页用的一行说明：类型、必填、敏感、默认值、取值范围与限制。敏感项不显示任何值 */
        public String summary() {
            List<String> parts = new ArrayList<String>();
            parts.add(typeName(type));
            parts.add(required ? "必填" : "可选");
            if (sensitive) parts.add("敏感（值只存密钥库，不显示）");
            if (!options.isEmpty()) parts.add("取值 " + String.join(" / ", options));
            if (pattern != null) parts.add("须符合 " + pattern);
            if (minLength != null && maxLength != null) parts.add("长度 " + minLength + ".." + maxLength + " 个字符");
            else if (minLength != null) parts.add("至少 " + minLength + " 个字符");
            else if (maxLength != null) parts.add("不超过 " + maxLength + " 个字符");
            if (minimum != null && maximum != null) parts.add("范围 " + plain(minimum) + ".." + plain(maximum));
            else if (minimum != null) parts.add("不小于 " + plain(minimum));
            else if (maximum != null) parts.add("不大于 " + plain(maximum));
            if (defaultValue != null) parts.add("默认值 " + defaultValue.getAsString());
            return String.join("，", parts);
        }

        /** 密钥库里这一项的名字：cred.plugin.&lt;插件&gt;.&lt;配置项&gt;（两段都是「可读片段-短哈希」） */
        public String secretName(String plugin) {
            return SecretRef.name(PluginConfigStore.SECRET_PREFIX, SecretRef.slug(plugin), SecretRef.slug(key));
        }
    }

    /** 配置项（按声明里的顺序） */
    public final Map<String, Field> fields;

    private PluginUserConfig(LinkedHashMap<String, Field> fields) {
        this.fields = Collections.unmodifiableMap(fields);
    }

    /** 解析 plugin.json 里的 userConfig：没声明（或为 null）返回 null；不合规矩抛 IOException（消息说哪里不对） */
    public static PluginUserConfig parse(JsonElement element) throws IOException {
        if (element == null || element.isJsonNull()) return null;
        if (!element.isJsonObject()) throw new IOException("userConfig 须是 JSON 对象（配置项名字 → 每一项的声明）");
        LinkedHashMap<String, Field> fields = new LinkedHashMap<String, Field>();
        Set<String> slugs = new HashSet<String>();
        for (Map.Entry<String, JsonElement> e : element.getAsJsonObject().entrySet()) {
            String key = e.getKey();
            if (!KEY.matcher(key).matches())
                throw new IOException("userConfig 里的配置项名 " + key + " 不合法（字母开头，只含字母、数字、下划线，不超过 "
                        + MAX_KEY + " 个字符）");
            if (!e.getValue().isJsonObject()) throw new IOException("userConfig." + key + " 须是 JSON 对象");
            fields.put(key, field(key, e.getValue().getAsJsonObject()));
            if (fields.size() > MAX_FIELDS) throw new IOException("userConfig 最多声明 " + MAX_FIELDS + " 个配置项");
            // 密钥库里的名字按「可读片段-短哈希」拼：两项拼出来一样的话会共用同一条密钥
            if (!slugs.add(SecretRef.slug(key)))
                throw new IOException("userConfig 里的配置项名 " + key + " 与另一项拼出来的密钥名相同，换一个名字");
        }
        return new PluginUserConfig(fields);
    }

    private static Field field(String key, JsonObject o) throws IOException {
        String where = "userConfig." + key + " ";
        for (String name : o.keySet())
            if (!FIELD_KEYS.contains(name))
                throw new IOException(where + "不认识的键 " + name + "（只认 type / title / description / required / default / "
                        + "enum / sensitive / pattern / minLength / maxLength / minimum / maximum / scope）");
        String type = o.has("type") ? text(o.get("type"), where + "type 须是字符串") : null;
        if (type == null || !TYPES.contains(type))
            throw new IOException(where + "type 须是 string / integer / number / boolean");
        String title = o.has("title") ? text(o.get("title"), where + "title 须是字符串") : key;
        if (title.trim().isEmpty()) throw new IOException(where + "title 不能是空的");
        if (title.length() > MAX_TITLE) throw new IOException(where + "title 超过 " + MAX_TITLE + " 个字符");
        String description = o.has("description") ? text(o.get("description"), where + "description 须是字符串") : "";
        if (description.length() > MAX_DESCRIPTION)
            throw new IOException(where + "description 超过 " + MAX_DESCRIPTION + " 个字符");
        boolean required = bool(o, "required", where, false);
        boolean sensitive = bool(o, "sensitive", where, false);
        List<String> options = new ArrayList<String>();
        if (o.has("enum")) {
            if (!STRING.equals(type)) throw new IOException(where + "只有字符串能写 enum");
            if (!o.get("enum").isJsonArray()) throw new IOException(where + "enum 须是字符串数组");
            for (JsonElement item : o.getAsJsonArray("enum")) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) throw new IOException(where + "enum 里须都是字符串");
                String option = item.getAsString();
                if (option.length() > MAX_ENUM_ITEM) throw new IOException(where + "enum 里的取值超过 " + MAX_ENUM_ITEM + " 个字符");
                if (options.contains(option)) throw new IOException(where + "enum 里的取值重复: " + option);
                options.add(option);
                if (options.size() > MAX_ENUM) throw new IOException(where + "enum 最多列 " + MAX_ENUM + " 个取值");
            }
            if (options.isEmpty()) throw new IOException(where + "enum 不能是空数组");
        }
        String pattern = null;
        if (o.has("pattern")) {
            if (!STRING.equals(type)) throw new IOException(where + "只有字符串能写 pattern");
            pattern = text(o.get("pattern"), where + "pattern 须是字符串");
            if (pattern.isEmpty() || pattern.length() > MAX_PATTERN)
                throw new IOException(where + "pattern 须是 1.." + MAX_PATTERN + " 个字符");
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException bad) {
                throw new IOException(where + "pattern 不是合法的正则: " + bad.getMessage());
            }
        }
        Integer minLength = null, maxLength = null;
        if (o.has("minLength")) minLength = count(o.get("minLength"), where + "minLength");
        if (o.has("maxLength")) maxLength = count(o.get("maxLength"), where + "maxLength");
        if ((minLength != null || maxLength != null) && !STRING.equals(type))
            throw new IOException(where + "只有字符串能写 minLength / maxLength");
        if (minLength != null && maxLength != null && minLength > maxLength)
            throw new IOException(where + "minLength 不能大于 maxLength");
        Double minimum = null, maximum = null;
        if (o.has("minimum")) minimum = bound(o.get("minimum"), where + "minimum");
        if (o.has("maximum")) maximum = bound(o.get("maximum"), where + "maximum");
        if ((minimum != null || maximum != null) && !(INTEGER.equals(type) || NUMBER.equals(type)))
            throw new IOException(where + "只有 integer / number 能写 minimum / maximum");
        if (minimum != null && maximum != null && minimum > maximum)
            throw new IOException(where + "minimum 不能大于 maximum");
        if (sensitive && !STRING.equals(type)) throw new IOException(where + "只有字符串能声明成敏感（sensitive）");
        JsonPrimitive defaultValue = null;
        if (o.has("default") && !o.get("default").isJsonNull()) {
            if (required) throw new IOException(where + "必填项不能再写 default（写了就永远不会缺）");
            if (sensitive) throw new IOException(where + "敏感项不能带 default（密钥不写进插件包）");
            if (!o.get("default").isJsonPrimitive()) throw new IOException(where + "default 须是 " + typeName(type));
            defaultValue = o.get("default").getAsJsonPrimitive();
        }
        String scope = USER_SCOPE;
        if (o.has("scope") && !o.get("scope").isJsonNull()) {
            scope = text(o.get("scope"), where + "scope 须是字符串");
            if (!USER_SCOPE.equals(scope))
                throw new IOException(where + "scope 只支持 user（项目级配置没做）；写的是 " + scope);
        }
        Field field = new Field(key, type, title, description, required, sensitive, defaultValue, options, pattern,
                minLength, maxLength, minimum, maximum, scope);
        if (defaultValue != null) {
            String problem = field.problem(defaultValue);
            if (problem != null) throw new IOException(where + "default 无效: " + problem);
        }
        return field;
    }

    /** 必填项里还没有值的那些（按声明顺序） */
    public List<String> missing(Collection<String> present) {
        List<String> out = new ArrayList<String>();
        for (Field f : fields.values()) if (f.required && !present.contains(f.key)) out.add(f.key);
        return out;
    }

    /** 用户（或 /plugin config set）输入的一段文字按声明的类型理解；类型不对抛 IOException */
    public static JsonPrimitive parse(Field field, String text) throws IOException {
        if (STRING.equals(field.type)) return new JsonPrimitive(text);
        String trimmed = text == null ? "" : text.trim();
        if (INTEGER.equals(field.type)) {
            try {
                return new JsonPrimitive(Long.valueOf(Long.parseLong(trimmed)));
            } catch (NumberFormatException notANumber) {
                throw new IOException("须是整数");
            }
        }
        if (NUMBER.equals(field.type)) {
            double number;
            try {
                number = Double.parseDouble(trimmed);
            } catch (NumberFormatException notANumber) {
                throw new IOException("须是数字");
            }
            if (Double.isNaN(number) || Double.isInfinite(number)) throw new IOException("须是有限的数");
            return new JsonPrimitive(Double.valueOf(number));
        }
        if ("true".equalsIgnoreCase(trimmed)) return new JsonPrimitive(Boolean.TRUE);
        if ("false".equalsIgnoreCase(trimmed)) return new JsonPrimitive(Boolean.FALSE);
        throw new IOException("须写 true 或 false");
    }

    private static String text(JsonElement e, String problem) throws IOException {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw new IOException(problem);
        return e.getAsString();
    }

    /** 没写（或写了 null）按 fallback；写了别的类型（"yes"、1）不悄悄当成真或假 */
    private static boolean bool(JsonObject o, String name, String where, boolean fallback) throws IOException {
        JsonElement e = o.get(name);
        if (e == null || e.isJsonNull()) return fallback;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) throw new IOException(where + name + " 须是 true 或 false");
        return e.getAsBoolean();
    }

    private static Integer count(JsonElement e, String problem) throws IOException {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw new IOException(problem);
        double d = e.getAsDouble();
        if (d != Math.rint(d) || d < 0 || d > MAX_VALUE_CHARS) throw new IOException(problem + "（0.." + MAX_VALUE_CHARS + " 的整数）");
        return Integer.valueOf((int) d);
    }

    private static Double bound(JsonElement e, String problem) throws IOException {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw new IOException(problem);
        double d = e.getAsDouble();
        if (Double.isNaN(d) || Double.isInfinite(d)) throw new IOException(problem);
        return Double.valueOf(d);
    }

    public static String typeName(String type) {
        if (STRING.equals(type)) return "字符串";
        if (INTEGER.equals(type)) return "整数";
        if (NUMBER.equals(type)) return "数字";
        return "布尔（true / false）";
    }

    /** 数字不带多余的 .0 */
    private static String plain(Double d) {
        return d == Math.rint(d) && !d.isInfinite() ? String.valueOf(d.longValue()) : d.toString();
    }
}
