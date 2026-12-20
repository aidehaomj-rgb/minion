package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Locale;

/**
 * 浏览器面板实时 HUD 的一条活动事件（M4-A，2026-12-20）：{@code {action, targetLabel, cssRect, cssPoint}}。
 *
 * <p>目标框和光标点都是 CSS 像素（视口坐标）；拿不到目标框（如整页滚动）时 width/height 为 0，
 * 拿不到坐标时 pointX/pointY 为负数。targetLabel 只取控件的可见名称/角色，不取 type 输入的新值或密码值；
 * 进 HUD 前统一去控制符、压缩空白并截断。纯 Java，不依赖 JavaFX。</p>
 */
public final class BrowserActivity {
    public final String action, targetLabel, targetId;
    public final double x, y, width, height;
    public final double pointX, pointY;

    public BrowserActivity(String action, String targetLabel, double x, double y, double width, double height,
                           double pointX, double pointY, String targetId) {
        this.action = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        this.targetLabel = cleanLabel(targetLabel, 32);
        this.width = finiteNonNegative(width);
        this.height = finiteNonNegative(height);
        this.x = finite(x);
        this.y = finite(y);
        this.pointX = finite(pointX);
        this.pointY = finite(pointY);
        this.targetId = targetId == null ? "" : targetId.trim();
    }

    public boolean hasRect() { return width > 0 && height > 0; }
    public boolean hasPoint() { return pointX >= 0 && pointY >= 0; }
    public double centerX() { return hasRect() ? x + width / 2.0 : pointX; }
    public double centerY() { return hasRect() ? y + height / 2.0 : pointY; }

    /** 选择器路径的探针结果（{@code info.rect / text / tag / role / inputType}）转活动事件 */
    public static BrowserActivity fromSelectorProbe(String action, JsonObject info, String fallbackLabel, String targetId) {
        double rx = 0, ry = 0, rw = 0, rh = 0;
        if (info != null && info.has("rect") && info.get("rect").isJsonObject()) {
            JsonObject r = info.getAsJsonObject("rect");
            rx = number(r, "x"); ry = number(r, "y"); rw = number(r, "width"); rh = number(r, "height");
        }
        String label = labelFromProbe(info, fallbackLabel);
        boolean rect = rw > 0 && rh > 0;
        return new BrowserActivity(action, label, rx, ry, rw, rh,
                rect ? rx + rw / 2.0 : -1, rect ? ry + rh / 2.0 : -1, targetId);
    }

    private static String labelFromProbe(JsonObject info, String fallbackLabel) {
        if (info != null) {
            String text = BrowserReliability.text(info, "text").trim();
            if (!text.isEmpty()) return text;
            String tag = BrowserReliability.text(info, "tag").toUpperCase(Locale.ROOT);
            if ("INPUT".equals(tag) || "TEXTAREA".equals(tag) || "SELECT".equals(tag)) return "输入项";
            String role = BrowserReliability.text(info, "role").trim();
            if (!role.isEmpty()) return role;
            if (!tag.isEmpty()) return tag;
        }
        String fallback = fallbackLabel == null ? "" : fallbackLabel.trim();
        return fallback.isEmpty() ? "页面元素" : fallback;
    }

    /** ref 路径的活动事件（坐标由 planRef 的盒模型/变换给出，单位与选择器探针一致：主视口 CSS 像素） */
    public static BrowserActivity fromRef(String action, AccessibilitySnapshot.Ref target,
                                          double x, double y, double width, double height,
                                          double pointX, double pointY, String targetId) {
        String label = target == null ? "" : (target.name == null ? "" : target.name.trim());
        if (label.isEmpty() && target != null) {
            String role = target.role == null ? "" : target.role.trim();
            label = role.isEmpty() ? "页面元素" : role;
        }
        return new BrowserActivity(action, label, x, y, width, height, pointX, pointY, targetId);
    }

    /** 只有坐标的动作（视觉坐标动作等） */
    public static BrowserActivity point(String action, String targetLabel, double cssX, double cssY, String targetId) {
        return new BrowserActivity(action, targetLabel, 0, 0, 0, 0, cssX, cssY, targetId);
    }

    /** 整页滚动这类没有单一目标框的动作：只显示状态胶囊 */
    public static BrowserActivity page(String action, String targetLabel, String targetId) {
        return new BrowserActivity(action, targetLabel, 0, 0, 0, 0, -1, -1, targetId);
    }

    /** 事件形状（给测试 / 联调 / 日志）：{action, targetLabel, cssRect:{x,y,width,height}, cssPoint:{x,y}} */
    public JsonObject toJson() {
        JsonObject out = new JsonObject();
        out.addProperty("action", action);
        out.addProperty("targetLabel", targetLabel);
        JsonObject rect = new JsonObject();
        rect.addProperty("x", x); rect.addProperty("y", y);
        rect.addProperty("width", width); rect.addProperty("height", height);
        out.add("cssRect", rect);
        JsonObject point = new JsonObject();
        point.addProperty("x", pointX); point.addProperty("y", pointY);
        out.add("cssPoint", point);
        return out;
    }

    /** 左上角状态胶囊文案，例如「Agent: 正在点击「查询」」 */
    public String statusCapsuleText() {
        String verb = verb(action);
        return "Agent: 正在" + verb + (targetLabel.isEmpty() ? "" : "「" + targetLabel + "」");
    }

    static String verb(String action) {
        String a = action == null ? "" : action.toLowerCase(Locale.ROOT);
        if ("click".equals(a) || a.endsWith("_click")) return "点击";
        if ("type".equals(a) || a.endsWith("_type")) return "输入";
        if ("hover".equals(a)) return "悬停";
        if ("scroll".equals(a) || "xy_scroll".equals(a)) return "滚动";
        if ("drag".equals(a) || "xy_drag".equals(a)) return "拖拽";
        if ("scroll_into_view".equals(a)) return "滚动到";
        if ("select".equals(a) || "select_option".equals(a)) return "选择";
        if ("check".equals(a)) return "勾选";
        if ("uncheck".equals(a)) return "取消勾选";
        if ("clear".equals(a)) return "清空";
        if ("press_key".equals(a)) return "按键";
        if ("upload".equals(a)) return "上传";
        return "操作";
    }

    /** 去控制符 / 零宽 / BiDi，压缩空白，限长（避免 HUD 胶囊被长文本撑坏） */
    public static String cleanLabel(String raw, int maxChars) {
        if (raw == null) return "";
        String s = raw.replaceAll("[\\p{Cc}\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]", " ")
                .replaceAll("\\s+", " ").trim();
        if (s.length() <= maxChars) return s;
        int end = Math.max(0, maxChars - 1);
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }

    private static JsonElement primitive(JsonObject o, String key) {
        return o != null && o.has(key) ? o.get(key) : null;
    }

    private static double number(JsonObject o, String key) {
        JsonElement v = primitive(o, key);
        try { return v != null && v.isJsonPrimitive() ? v.getAsDouble() : 0; }
        catch (RuntimeException invalid) { return 0; }
    }

    private static double finite(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? 0 : v;
    }

    private static double finiteNonNegative(double v) {
        return Math.max(0, finite(v));
    }
}
