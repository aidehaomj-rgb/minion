package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 面板「指选元素」（M4-A，2026-12-20）：解析镜像连接上 {@code DOM.getNodeForLocation} + {@code DOM.describeNode}
 * + {@code DOM.getBoxModel} 的结果，提取角色 / 文本 / 选择器 / 目标框，并生成安全的 {@code @page[role:"文本" selector="..."]}
 * 结构化引用。纯 Java、只读：不点页面、不改页面、不触发动作。引号 / 换行 / 控制符 / 零宽/BiDi 字符会被转义或清掉，超长截断。
 */
public final class BrowserPick {
    public static final int MAX_TEXT = 60;
    public static final int MAX_SELECTOR = 120;
    public static final int MAX_DESCRIBE_NODES = 4000;
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");

    public final String role, text, selector;
    public final double x, y, width, height;
    public final boolean hasRect;

    public BrowserPick(String role, String text, String selector, double x, double y, double width, double height) {
        this.role = role == null ? "" : role;
        this.text = text == null ? "" : text;
        this.selector = selector == null ? "" : selector;
        this.x = finite(x); this.y = finite(y);
        this.width = Math.max(0, finite(width)); this.height = Math.max(0, finite(height));
        this.hasRect = this.width > 0 && this.height > 0;
    }

    public static JsonObject nodeForLocationParams(double x, double y) {
        JsonObject p = new JsonObject();
        // CDP 的 DOM.getNodeForLocation 的 x/y 是 integer（CSS 像素）；传小数会被真实 Chrome 的参数校验拒绝
        p.addProperty("x", Math.round(x)); p.addProperty("y", Math.round(y));
        p.addProperty("includeUserAgentShadowDOM", false);
        p.addProperty("ignorePointerEventsNone", true);
        return p;
    }

    public static JsonObject describeNodeParams(int backendNodeId) {
        JsonObject p = new JsonObject();
        p.addProperty("backendNodeId", backendNodeId);
        p.addProperty("depth", -1);
        p.addProperty("pierce", true);
        return p;
    }

    public static JsonObject boxModelParams(int backendNodeId) {
        JsonObject p = new JsonObject();
        p.addProperty("backendNodeId", backendNodeId);
        return p;
    }

    /** 解析 describeNode / getBoxModel 的响应；node 缺失或读不出返回 null */
    public static BrowserPick fromResponses(JsonObject describeResponse, JsonObject boxModelResponse) {
        try {
            JsonObject node = describeResponse == null ? null
                    : describeResponse.has("node") && describeResponse.get("node").isJsonObject()
                    ? describeResponse.getAsJsonObject("node") : describeResponse;
            if (node == null || (!node.has("nodeName") && !node.has("localName"))) return null;
            Map<String, String> attrs = attributes(node);
            String tag = tagName(node, attrs);
            String role = roleOf(tag, attrs);
            String text = textOf(node, attrs, tag);
            String selector = selectorOf(tag, attrs);
            double[] rect = rectOf(boxModelResponse);
            return new BrowserPick(role, text, selector, rect[0], rect[1], rect[2], rect[3]);
        } catch (RuntimeException bad) {
            return null;
        }
    }

    private static Map<String, String> attributes(JsonObject node) {
        Map<String, String> out = new HashMap<String, String>();
        JsonArray attributes = node.has("attributes") && node.get("attributes").isJsonArray()
                ? node.getAsJsonArray("attributes") : null;
        if (attributes == null) return out;
        for (int i = 0; i + 1 < attributes.size(); i += 2) {
            JsonElement k = attributes.get(i), v = attributes.get(i + 1);
            if (k == null || !k.isJsonPrimitive()) continue;
            String key = k.getAsString().toLowerCase(Locale.ROOT);
            String value = v != null && v.isJsonPrimitive() ? v.getAsString() : "";
            out.put(key, value);
        }
        return out;
    }

    private static String tagName(JsonObject node, Map<String, String> attrs) {
        String local = string(node, "localName");
        if (local.isEmpty()) local = string(node, "nodeName");
        int colon = local.indexOf(':');
        if (colon >= 0) local = local.substring(colon + 1);
        if (local.isEmpty() && node.has("nodeName")) local = string(node, "nodeName");
        String tag = local.trim().toLowerCase(Locale.ROOT);
        if (tag.isEmpty() && attrs.containsKey("role")) tag = "element";
        return tag;
    }

    private static String roleOf(String tag, Map<String, String> attrs) {
        String explicit = attrs.get("role");
        if (explicit != null && !explicit.trim().isEmpty()) {
            String first = explicit.trim().toLowerCase(Locale.ROOT).split("\\s+")[0];
            String safe = sanitizeRole(first);
            if (!safe.isEmpty()) return safe;
        }
        if ("button".equals(tag)) return "button";
        if ("a".equals(tag)) return "link";
        if ("select".equals(tag)) return "combobox";
        if ("textarea".equals(tag)) return "textbox";
        if ("input".equals(tag)) {
            String type = (attrs.get("type") == null ? "text" : attrs.get("type")).toLowerCase(Locale.ROOT);
            if ("checkbox".equals(type)) return "checkbox";
            if ("radio".equals(type)) return "radio";
            if ("button".equals(type) || "submit".equals(type) || "reset".equals(type) || "image".equals(type)) return "button";
            if ("range".equals(type)) return "slider";
            if ("number".equals(type)) return "spinbutton";
            if ("search".equals(type)) return "searchbox";
            if ("hidden".equals(type)) return "hidden";
            return "textbox";
        }
        if (tag.matches("h[1-6]")) return "heading";
        if ("img".equals(tag)) return "image";
        if ("table".equals(tag)) return "table";
        if ("tr".equals(tag)) return "row";
        if ("th".equals(tag) || "td".equals(tag)) return "cell";
        if ("ul".equals(tag) || "ol".equals(tag)) return "list";
        if ("li".equals(tag)) return "listitem";
        if ("form".equals(tag)) return "form";
        if ("label".equals(tag)) return "label";
        if ("dialog".equals(tag)) return "dialog";
        if ("div".equals(tag) || "span".equals(tag) || "section".equals(tag) || "article".equals(tag)) return "element";
        return sanitizeRole(tag);
    }

    private static String textOf(JsonObject node, Map<String, String> attrs, String tag) {
        boolean password = "input".equals(tag) && "password".equalsIgnoreCase(attrs.get("type"));
        String raw = "";
        if (!password) {
            StringBuilder out = new StringBuilder();
            int[] budget = new int[]{MAX_DESCRIBE_NODES};
            collectText(node, out, budget);
            raw = out.toString();
        }
        if (raw.trim().isEmpty()) {
            for (String key : new String[]{"aria-label", "title", "alt", "placeholder"}) {
                String value = attrs.get(key);
                if (value != null && !value.trim().isEmpty()) { raw = value; break; }
            }
        }
        if (raw.trim().isEmpty() && "img".equals(tag) && attrs.get("src") != null) raw = "图片";
        return sanitize(raw, MAX_TEXT);
    }

    private static void collectText(JsonObject node, StringBuilder out, int[] budget) {
        if (node == null || budget[0]-- <= 0 || out.length() > 400) return;
        String name = string(node, "localName").toLowerCase(Locale.ROOT);
        if ("script".equals(name) || "style".equals(name) || "template".equals(name) || "noscript".equals(name)) return;
        String value = string(node, "nodeValue");
        if (!value.isEmpty()) {
            if (out.length() > 0) out.append(' ');
            out.append(value);
        }
        JsonArray children = node.has("children") && node.get("children").isJsonArray()
                ? node.getAsJsonArray("children") : null;
        if (children != null) for (JsonElement child : children)
            if (child != null && child.isJsonObject()) collectText(child.getAsJsonObject(), out, budget);
        JsonArray shadow = node.has("shadowRoots") && node.get("shadowRoots").isJsonArray()
                ? node.getAsJsonArray("shadowRoots") : null;
        if (shadow != null) for (JsonElement root : shadow)
            if (root != null && root.isJsonObject()) collectText(root.getAsJsonObject(), out, budget);
    }

    private static String selectorOf(String tag, Map<String, String> attrs) {
        String base = tag == null || tag.isEmpty() ? "element" : tag;
        String id = attrs.get("id");
        if (id != null && !id.isEmpty()) {
            if (SAFE_ID.matcher(id).matches() && id.length() + 1 <= MAX_SELECTOR) return "#" + id;
            return attrSelector(base, "id", id);
        }
        for (String attr : new String[]{"data-testid", "name", "aria-label"}) {
            String value = attrs.get(attr);
            if (value != null && !value.trim().isEmpty())
                return attrSelector(base, attr, value);
        }
        String cls = attrs.get("class");
        if (cls != null && !cls.trim().isEmpty()) {
            String first = cls.trim().split("\\s+")[0];
            if (first.matches("[A-Za-z_][A-Za-z0-9_-]*")) return cut(base + "." + first, MAX_SELECTOR);
        }
        return cut(base, MAX_SELECTOR);
    }

    /** 构造长度受限的合法属性选择器：超长时只在属性值内部安全截断，保留尾部 \"] 不破坏 CSS。 */
    private static String attrSelector(String base, String attr, String raw) {
        String prefix = base + "[" + attr + "=\"";
        String suffix = "\"]";
        if (prefix.length() + suffix.length() > MAX_SELECTOR) return cut(base, MAX_SELECTOR);
        String value = sanitize(raw, MAX_SELECTOR);
        while (true) {
            String out = prefix + escapeQuoted(value) + suffix;
            if (out.length() <= MAX_SELECTOR) return out;
            int excess = out.length() - MAX_SELECTOR;
            int nextLen = value.length() - excess;
            if (nextLen <= 0) return prefix + suffix;
            String next = cut(value, nextLen);
            if (next.length() >= value.length() && !value.isEmpty())
                next = value.substring(0, value.length() - 1);
            if (next.equals(value)) return prefix + suffix;
            value = next;
        }
    }

    private static double[] rectOf(JsonObject boxModelResponse) {
        double[] none = {0, 0, 0, 0};
        if (boxModelResponse == null) return none;
        JsonObject model = boxModelResponse.has("model") && boxModelResponse.get("model").isJsonObject()
                ? boxModelResponse.getAsJsonObject("model") : null;
        if (model == null) return none;
        JsonArray quad = null;
        if (model.has("border") && model.get("border").isJsonArray()) quad = model.getAsJsonArray("border");
        else if (model.has("content") && model.get("content").isJsonArray()) quad = model.getAsJsonArray("content");
        if (quad == null || quad.size() < 8) return none;
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (int i = 0; i + 1 < 8; i += 2) {
            double x = number(quad.get(i)), y = number(quad.get(i + 1));
            minX = Math.min(minX, x); maxX = Math.max(maxX, x);
            minY = Math.min(minY, y); maxY = Math.max(maxY, y);
        }
        return new double[]{minX, minY, Math.max(0, maxX - minX), Math.max(0, maxY - minY)};
    }

    /** 结构化引用：{@code @page[role:"文本" selector="选择器"]}；文本 / 选择器引号转义、超长截断 */
    public String reference() {
        return formatReference(role, text, selector);
    }

    public static String formatReference(String role, String text, String selector) {
        String safeRole = sanitizeRole(role);
        if (safeRole.isEmpty()) safeRole = "element";
        String shownText = sanitize(text, MAX_TEXT);
        if (shownText.isEmpty()) shownText = "";
        String shownSelector = sanitize(selector, MAX_SELECTOR);
        if (shownSelector.isEmpty()) shownSelector = "*";
        return "@page[" + safeRole + ":\"" + escapeQuoted(shownText)
                + "\" selector=\"" + escapeQuoted(shownSelector) + "\"]";
    }

    /** 面板展示用：button「导出Excel」 · #btnExport */
    public String displayLabel() {
        StringBuilder out = new StringBuilder();
        out.append(role == null || role.isEmpty() ? "element" : role);
        if (!text.isEmpty()) out.append("「").append(text).append("」");
        if (!selector.isEmpty()) out.append(" · ").append(selector);
        return out.toString();
    }

    static String sanitizeRole(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "");
        return s.length() > 24 ? s.substring(0, 24) : s;
    }

    static String sanitize(String raw, int max) {
        if (raw == null) return "";
        String s = raw.replaceAll("[\\p{Cc}\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]", " ")
                .replaceAll("\\s+", " ").trim();
        return cut(s, max);
    }

    private static String escapeQuoted(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String cssString(String raw) {
        String s = sanitize(raw, MAX_SELECTOR - 16);
        return escapeQuoted(s);
    }

    private static String cut(String s, int max) {
        if (s.length() <= max) return s;
        int end = Math.max(0, max - 1);
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }

    private static String string(JsonObject o, String key) {
        if (o == null || !o.has(key)) return "";
        JsonElement v = o.get(key);
        try { return v != null && v.isJsonPrimitive() ? v.getAsString() : ""; }
        catch (RuntimeException bad) { return ""; }
    }

    private static double number(JsonElement e) {
        try { return e != null && e.isJsonPrimitive() ? e.getAsDouble() : 0; }
        catch (RuntimeException bad) { return 0; }
    }

    private static double finite(double v) { return Double.isNaN(v) || Double.isInfinite(v) ? 0 : v; }
}
