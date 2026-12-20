package com.minion.core.tools.browser;

import com.google.gson.JsonObject;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 面板用户输入到 CDP 的纯转换；不包含模型动作，也不产生模型完成回执。 */
public final class BrowserInput {
    private BrowserInput() { }

    static final class Call {
        final String method;
        final JsonObject params;
        Call(String method, JsonObject params) { this.method = method; this.params = params; }
    }

    static List<Call> calls(JsonObject event) {
        if (event == null) return Collections.emptyList();
        String action = text(event, "action");
        if ("insertText".equals(action)) {
            String value = text(event, "text");
            if (value.isEmpty() || value.length() > 10000) return Collections.emptyList();
            JsonObject p = new JsonObject(); p.addProperty("text", value);
            return Collections.singletonList(new Call("Input.insertText", p));
        }
        if ("keyDown".equals(action) || "keyUp".equals(action)) {
            int vk = virtualKey(text(event, "code"));
            if (vk == 0) return Collections.emptyList();
            JsonObject p = base(event);
            boolean enter = vk == 13 && "keyDown".equals(action);
            p.addProperty("type", enter ? "keyDown" : "keyDown".equals(action) ? "rawKeyDown" : "keyUp");
            p.addProperty("windowsVirtualKeyCode", vk); p.addProperty("nativeVirtualKeyCode", vk);
            p.addProperty("key", keyName(text(event, "code"), shift(p))); p.addProperty("code", w3cCode(text(event, "code")));
            if (enter) { p.addProperty("text", "\r"); p.addProperty("unmodifiedText", "\r"); }
            return Collections.singletonList(new Call("Input.dispatchKeyEvent", p));
        }
        if ("mouseWheel".equals(action)) {
            if (!validNumber(event, "deltaX") || !validNumber(event, "deltaY")) return Collections.emptyList();
            JsonObject p = mouse(event);
            if (p == null) return Collections.emptyList();
            p.addProperty("type", action); p.addProperty("deltaX", number(event, "deltaX"));
            p.addProperty("deltaY", number(event, "deltaY"));
            return Collections.singletonList(new Call("Input.dispatchMouseEvent", p));
        }
        if ("mouseMoved".equals(action) || "mousePressed".equals(action) || "mouseReleased".equals(action)) {
            JsonObject p = mouse(event);
            if (p == null) return Collections.emptyList();
            p.addProperty("type", action); p.addProperty("button", button(text(event, "button")));
            p.addProperty("clickCount", "mouseMoved".equals(action) ? 0 : Math.max(1, Math.min(2, integer(event, "clickCount", 1))));
            return Collections.singletonList(new Call("Input.dispatchMouseEvent", p));
        }
        return Collections.emptyList();
    }

    /** ImageView 的 preserveRatio 内容区到 CSS 视口；留白、越界和非法尺寸返回 null。 */
    public static double[] map(double viewWidth, double viewHeight, double imageWidth, double imageHeight,
                               double cssWidth, double cssHeight, double x, double y) {
        if (viewWidth <= 0 || viewHeight <= 0 || imageWidth <= 0 || imageHeight <= 0 || cssWidth <= 0 || cssHeight <= 0)
            return null;
        double scale = Math.min(viewWidth / imageWidth, viewHeight / imageHeight);
        double width = imageWidth * scale, height = imageHeight * scale;
        double left = (viewWidth - width) / 2, top = (viewHeight - height) / 2;
        if (x < left || y < top || x >= left + width || y >= top + height) return null;
        return new double[]{(x - left) * cssWidth / width, (y - top) * cssHeight / height};
    }

    /** 同 map，只是落在画面外面的点夹回画面边缘（留白和四边之外都算）：鼠标在画面里按下、拖到画面外才松开时，
     *  「松开」必须送得到页面，不然页面一直当它按着。尺寸非法时同样返回 null */
    public static double[] mapClamped(double viewWidth, double viewHeight, double imageWidth, double imageHeight,
                                      double cssWidth, double cssHeight, double x, double y) {
        if (viewWidth <= 0 || viewHeight <= 0 || imageWidth <= 0 || imageHeight <= 0 || cssWidth <= 0 || cssHeight <= 0)
            return null;
        double scale = Math.min(viewWidth / imageWidth, viewHeight / imageHeight);
        double width = imageWidth * scale, height = imageHeight * scale;
        double left = (viewWidth - width) / 2, top = (viewHeight - height) / 2;
        double insideX = Math.max(left, Math.min(x, left + width)), insideY = Math.max(top, Math.min(y, top + height));
        return new double[]{(insideX - left) * cssWidth / width, (insideY - top) * cssHeight / height};
    }

    public static int modifiers(boolean alt, boolean control, boolean meta, boolean shift) {
        return (alt ? 1 : 0) | (control ? 2 : 0) | (meta ? 4 : 0) | (shift ? 8 : 0);
    }

    /** 需要 rawKeyDown 的导航/编辑键；普通可打印字符由 insertText 输入，避免重复。 */
    public static boolean specialKey(String code) {
        String value = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        boolean printable = value.length() == 1 || value.length() == 2 && value.charAt(0) == 'D' && Character.isDigit(value.charAt(1))
                || value.startsWith("DIGIT") || value.startsWith("NUMPAD");
        return virtualKey(value) != 0 && !printable;
    }

    static int virtualKey(String raw) {
        String code = canonical(raw);
        if (code.length() == 1 && code.charAt(0) >= 'A' && code.charAt(0) <= 'Z') return code.charAt(0);
        if (code.length() == 2 && code.charAt(0) == 'D' && code.charAt(1) >= '0' && code.charAt(1) <= '9') return code.charAt(1);
        if (code.matches("DIGIT[0-9]")) return code.charAt(5);
        if (code.matches("NUMPAD[0-9]")) return 96 + code.charAt(6) - '0';
        if (code.matches("F([1-9]|1[0-2])")) return 111 + Integer.parseInt(code.substring(1));
        if ("ENTER".equals(code) || "RETURN".equals(code)) return 13; if ("ESCAPE".equals(code) || "ESC".equals(code)) return 27;
        if ("TAB".equals(code)) return 9; if ("BACK_SPACE".equals(code) || "BACKSPACE".equals(code)) return 8;
        if ("DELETE".equals(code) || "DEL".equals(code)) return 46;
        if ("LEFT".equals(code) || "ARROWLEFT".equals(code)) return 37; if ("UP".equals(code) || "ARROWUP".equals(code)) return 38;
        if ("RIGHT".equals(code) || "ARROWRIGHT".equals(code)) return 39; if ("DOWN".equals(code) || "ARROWDOWN".equals(code)) return 40;
        if ("HOME".equals(code)) return 36; if ("END".equals(code)) return 35;
        if ("PAGE_UP".equals(code) || "PAGEUP".equals(code)) return 33; if ("PAGE_DOWN".equals(code) || "PAGEDOWN".equals(code)) return 34;
        if ("SHIFT".equals(code)) return 16; if ("CONTROL".equals(code) || "CTRL".equals(code)) return 17;
        if ("ALT".equals(code)) return 18; if ("META".equals(code) || "COMMAND".equals(code)) return 91;
        if ("SPACE".equals(code)) return 32;
        return 0;
    }

    private static String canonical(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
    }

    private static String keyName(String raw, boolean shift) {
        String code = canonical(raw);
        String named = NAMED_KEY.get(code);
        if (named != null) return named;
        if (code.length() == 1) return shift ? code : code.toLowerCase(Locale.ROOT);
        if (code.length() == 2 && code.charAt(0) == 'D') return code.substring(1);
        if (code.startsWith("DIGIT") || code.startsWith("NUMPAD")) return code.substring(code.length() - 1);
        return code.charAt(0) + code.substring(1).toLowerCase(Locale.ROOT);
    }

    /** W3C 的 key 值里和规范名不一样的那些（方向键是 ArrowUp 不是 Up，空格是一个空格）；其余和 code 同名 */
    private static final java.util.Map<String, String> NAMED_KEY = new java.util.HashMap<String, String>();
    private static final java.util.Map<String, String> NAMED_CODE = new java.util.HashMap<String, String>();
    static {
        String[][] keys = {
                {"UP", "ArrowUp", "ArrowUp"}, {"DOWN", "ArrowDown", "ArrowDown"}, {"LEFT", "ArrowLeft", "ArrowLeft"}, {"RIGHT", "ArrowRight", "ArrowRight"},
                {"ENTER", "Enter", "Enter"}, {"RETURN", "Enter", "Enter"}, {"ESCAPE", "Escape", "Escape"}, {"ESC", "Escape", "Escape"},
                {"BACK_SPACE", "Backspace", "Backspace"}, {"BACKSPACE", "Backspace", "Backspace"},
                {"PAGE_UP", "PageUp", "PageUp"}, {"PAGEUP", "PageUp", "PageUp"}, {"PAGE_DOWN", "PageDown", "PageDown"}, {"PAGEDOWN", "PageDown", "PageDown"},
                {"TAB", "Tab", "Tab"}, {"DELETE", "Delete", "Delete"}, {"DEL", "Delete", "Delete"}, {"HOME", "Home", "Home"}, {"END", "End", "End"},
                {"SPACE", " ", "Space"}, {"SHIFT", "Shift", "ShiftLeft"}, {"CONTROL", "Control", "ControlLeft"}, {"CTRL", "Control", "ControlLeft"},
                {"ALT", "Alt", "AltLeft"}, {"META", "Meta", "MetaLeft"}, {"COMMAND", "Meta", "MetaLeft"},
        };
        for (String[] key : keys) { NAMED_KEY.put(key[0], key[1]); NAMED_CODE.put(key[0], key[2]); }
    }

    /** W3C 的 code：ArrowUp / KeyA / Digit5 / Numpad5 / Space；认不出的照旧用大写的规范名 */
    static String w3cCode(String raw) {
        String code = canonical(raw);
        String named = NAMED_CODE.get(code);
        if (named != null) return named;
        if (code.length() == 1 && code.charAt(0) >= 'A' && code.charAt(0) <= 'Z') return "Key" + code;
        if (code.length() == 2 && code.charAt(0) == 'D' && code.charAt(1) >= '0' && code.charAt(1) <= '9') return "Digit" + code.charAt(1);
        if (code.matches("DIGIT[0-9]")) return "Digit" + code.charAt(5);
        if (code.matches("NUMPAD[0-9]")) return "Numpad" + code.charAt(6);
        return code;
    }

    private static boolean shift(JsonObject event) { return (integer(event, "modifiers", 0) & 8) != 0; }

    private static JsonObject mouse(JsonObject event) {
        if (!validNumber(event, "x") || !validNumber(event, "y") || event.get("x").getAsDouble() < 0 || event.get("y").getAsDouble() < 0) return null;
        JsonObject p = base(event); p.addProperty("x", number(event, "x")); p.addProperty("y", number(event, "y"));
        p.addProperty("buttons", integer(event, "buttons", 0));
        return p;
    }

    private static JsonObject base(JsonObject event) {
        JsonObject p = new JsonObject(); p.addProperty("modifiers", integer(event, "modifiers", 0)); return p;
    }

    private static String button(String value) {
        return "none".equals(value) || "right".equals(value) || "middle".equals(value) || "back".equals(value) || "forward".equals(value) ? value : "left";
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }
    private static int integer(JsonObject o, String key, int fallback) {
        try { return o.has(key) ? o.get(key).getAsInt() : fallback; } catch (RuntimeException invalid) { return fallback; }
    }
    private static boolean validNumber(JsonObject o, String key) {
        try { return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsJsonPrimitive().isNumber()
                && Double.isFinite(o.get(key).getAsDouble()); }
        catch (RuntimeException invalid) { return false; }
    }
    private static double number(JsonObject o, String key) {
        try {
            double value = o.get(key).getAsDouble();
            return Double.isFinite(value) ? value : 0;
        } catch (RuntimeException invalid) { return 0; }
    }
}
