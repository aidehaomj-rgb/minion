package com.minion.core.tools.browser;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * {@code press_key} 的按键表（内网浏览器方案 BR5，2026-12-15）：按键名字 → CDP {@code Input.dispatchKeyEvent} 的 keyDown / keyUp 两组参数。
 * 纯函数，不碰浏览器。名字不分大小写：Enter / Tab / Escape / Backspace / Delete / Insert / ArrowUp… / Home / End / PageUp / PageDown /
 * Space / F1–F12，或者单个 ASCII 字符（字母、数字、符号）。别的一律明确报错、不发出去——单独按一个修饰键、中文、组合键名都不认。
 *
 * <p>本机探针量过（Chrome 159 无头实例）：按这里发的 keyDown + keyUp，页面收到的 keydown 是 isTrusted、keyCode 与虚拟键码一致；
 * 带 Ctrl / Alt / Meta 时不带文本，不会往输入框里打字。</p>
 */
final class BrowserKeys {
    static final int ALT = 1, CTRL = 2, META = 4, SHIFT = 8;

    /** 一次按键：规范名字、修饰键位、keyDown / keyUp 两组参数 */
    static final class Press {
        final String name;
        final int modifiers;
        final JsonObject down, up;

        Press(String name, int modifiers, JsonObject down, JsonObject up) {
            this.name = name;
            this.modifiers = modifiers;
            this.down = down;
            this.up = up;
        }

        /** 修饰键的名字（shift / ctrl / alt / meta，逗号分隔）；没有就是空串 */
        String modifierNames() {
            StringBuilder out = new StringBuilder();
            if ((modifiers & SHIFT) != 0) out.append("shift");
            if ((modifiers & CTRL) != 0) appendComma(out).append("ctrl");
            if ((modifiers & ALT) != 0) appendComma(out).append("alt");
            if ((modifiers & META) != 0) appendComma(out).append("meta");
            return out.toString();
        }

        private static StringBuilder appendComma(StringBuilder out) {
            if (out.length() > 0) out.append(',');
            return out;
        }
    }

    /** 具名按键：名字 → {key, code, 虚拟键码, 文本（没有就留空）} */
    private static final Map<String, String[]> NAMED = new LinkedHashMap<String, String[]>();
    private static final Map<String, String> ALIAS = new HashMap<String, String>();

    static {
        named("enter", "Enter", "Enter", 13, "\r");
        alias("return", "enter");
        named("tab", "Tab", "Tab", 9, null);
        named("escape", "Escape", "Escape", 27, null);
        alias("esc", "escape");
        named("backspace", "Backspace", "Backspace", 8, null);
        alias("bs", "backspace");
        named("delete", "Delete", "Delete", 46, null);
        alias("del", "delete");
        named("insert", "Insert", "Insert", 45, null);
        alias("ins", "insert");
        named("arrowup", "ArrowUp", "ArrowUp", 38, null);
        alias("up", "arrowup");
        named("arrowdown", "ArrowDown", "ArrowDown", 40, null);
        alias("down", "arrowdown");
        named("arrowleft", "ArrowLeft", "ArrowLeft", 37, null);
        alias("left", "arrowleft");
        named("arrowright", "ArrowRight", "ArrowRight", 39, null);
        alias("right", "arrowright");
        named("home", "Home", "Home", 36, null);
        named("end", "End", "End", 35, null);
        named("pageup", "PageUp", "PageUp", 33, null);
        alias("pgup", "pageup");
        alias("prior", "pageup");
        named("pagedown", "PageDown", "PageDown", 34, null);
        alias("pgdn", "pagedown");
        alias("pgdown", "pagedown");
        alias("next", "pagedown");
        named("space", " ", "Space", 32, " ");
        alias("spacebar", "space");
        for (int i = 1; i <= 12; i++) named("f" + i, "F" + i, "F" + i, 111 + i, null);
    }

    static final String SUPPORTED = "Enter / Tab / Escape / Backspace / Delete / Insert / ArrowUp / ArrowDown / ArrowLeft / ArrowRight / "
            + "Home / End / PageUp / PageDown / Space / F1–F12，或者单个字母、数字、符号";

    private static void named(String name, String key, String code, int vk, String text) {
        NAMED.put(name, new String[]{key, code, String.valueOf(vk), text});
    }

    private static void alias(String from, String to) { ALIAS.put(from, to); }

    /**
     * 这个 key 是不是回车（权威口径，isHighRisk 与 parse 必须一致）：
     * 覆盖原文含 \r / \n；经与 parse() 相同的 ALIAS 归一后是 enter（Enter / Return 等所有大小写与别名）；
     * 以及防御性覆盖 numpadenter / kp_enter / cr / lf。
     */
    static boolean isEnterKey(String rawKey) {
        if (rawKey == null) return false;
        String trimmed = rawKey.trim();
        if (rawKey.indexOf('\r') >= 0 || rawKey.indexOf('\n') >= 0) return true;
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String name = ALIAS.containsKey(lower) ? ALIAS.get(lower) : lower;
        return "enter".equals(name) || "numpadenter".equals(lower) || "numpad_enter".equals(lower)
                || "kp_enter".equals(lower) || "cr".equals(lower) || "lf".equals(lower);
    }

    /**
     * 修饰键里是否带「提交类」组合（ctrl / alt / meta）或者写错认不得（fail-closed）。
     * 只有不带修饰键或仅 shift 返回 false——Ctrl+Enter / Meta+Enter / Alt+Enter 在富文本与 IM 里常是快捷发送。
     */
    static boolean hasSubmitModifier(String modifiers) {
        if (modifiers == null) return false;
        try {
            int mask = modifiers(modifiers);
            return (mask & ~SHIFT) != 0;
        } catch (IOException invalid) {
            return true;
        }
    }

    /** 解析一次按键：名字不认得、修饰键不认得都抛 IOException（按键还没发出去） */
    static Press parse(String key, String modifiers) throws IOException {
        if (key == null || key.trim().isEmpty())
            throw new IOException("press_key 需要 key（" + SUPPORTED + "）");
        int mask = modifiers(modifiers);
        String trimmed = key.trim();
        if (trimmed.length() == 1) return character(trimmed.charAt(0), mask);
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String name = ALIAS.containsKey(lower) ? ALIAS.get(lower) : lower;
        String[] spec = NAMED.get(name);
        if (spec == null) throw new IOException("不认识的按键「" + key + "」；支持 " + SUPPORTED);
        boolean plain = (mask & (CTRL | ALT | META)) == 0;
        return build(spec[0], spec[1], Integer.parseInt(spec[2]), plain ? spec[3] : null, mask);
    }

    private static Press character(char c, int mask) throws IOException {
        if (c < 0x21 || c > 0x7E) throw new IOException("不认识的按键「" + c + "」；支持 " + SUPPORTED);
        boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        boolean digit = c >= '0' && c <= '9';
        boolean shift = (mask & SHIFT) != 0;
        String key = letter && shift ? String.valueOf(Character.toUpperCase(c)) : String.valueOf(c);
        String code = letter ? "Key" + Character.toUpperCase(c) : digit ? "Digit" + c : "";
        int vk = letter ? Character.toUpperCase(c) : digit ? c : 0;
        boolean plain = (mask & (CTRL | ALT | META)) == 0;
        return build(key, code, vk, plain ? key : null, mask);
    }

    private static Press build(String key, String code, int vk, String text, int mask) {
        JsonObject down = new JsonObject();
        down.addProperty("type", "keyDown");
        down.addProperty("key", key);
        down.addProperty("code", code);
        down.addProperty("windowsVirtualKeyCode", vk);
        down.addProperty("nativeVirtualKeyCode", vk);
        down.addProperty("modifiers", mask);
        if (text != null) {
            down.addProperty("text", text);
            down.addProperty("unmodifiedText", text);
        }
        JsonObject up = new JsonObject();
        up.addProperty("type", "keyUp");
        up.addProperty("key", key);
        up.addProperty("code", code);
        up.addProperty("windowsVirtualKeyCode", vk);
        up.addProperty("nativeVirtualKeyCode", vk);
        up.addProperty("modifiers", mask);
        return new Press(key, mask, down, up);
    }

    /** 修饰键位：shift / ctrl / alt / meta，逗号、加号或空格分隔，不分大小写；认不得的抛 IOException */
    static int modifiers(String text) throws IOException {
        if (text == null) return 0;
        int mask = 0;
        for (String raw : text.trim().split("[,\\s+]+")) {
            String name = raw.toLowerCase(Locale.ROOT);
            if (name.isEmpty()) continue;
            if (name.endsWith("+")) name = name.substring(0, name.length() - 1);
            if (name.isEmpty()) continue;
            if (name.equals("shift")) mask |= SHIFT;
            else if (name.equals("ctrl") || name.equals("control")) mask |= CTRL;
            else if (name.equals("alt") || name.equals("option")) mask |= ALT;
            else if (name.equals("meta") || name.equals("cmd") || name.equals("win") || name.equals("super")) mask |= META;
            else throw new IOException("不认识的修饰键「" + raw + "」；支持 shift / ctrl / alt / meta，逗号分隔");
        }
        return mask;
    }
}
