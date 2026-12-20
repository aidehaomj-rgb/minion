package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

/** {@link BrowserKeys}：press_key 的按键表（内网浏览器方案 BR5）。纯函数，不碰浏览器 */
public class BrowserKeysTest {
    private static JsonObject down(String key, String modifiers) throws IOException { return BrowserKeys.parse(key, modifiers).down; }

    private static JsonObject up(String key, String modifiers) throws IOException { return BrowserKeys.parse(key, modifiers).up; }

    private static String str(JsonObject o, String k) { return o.get(k).getAsString(); }

    private static IOException refused(String key, String modifiers) {
        try { BrowserKeys.parse(key, modifiers); return null; }
        catch (IOException e) { return e; }
    }

    @Test public void namedKeysMapToTheirVirtualKeyCodes() throws Exception {
        JsonObject enter = down("Enter", null);
        assertEquals("keyDown", str(enter, "type"));
        assertEquals("Enter", str(enter, "key"));
        assertEquals("Enter", str(enter, "code"));
        assertEquals(13, enter.get("windowsVirtualKeyCode").getAsInt());
        assertEquals(13, enter.get("nativeVirtualKeyCode").getAsInt());
        assertEquals("\r", str(enter, "text"));
        assertEquals("\r", str(enter, "unmodifiedText"));
        assertEquals(0, enter.get("modifiers").getAsInt());
        JsonObject tab = down("tab", "");
        assertEquals("Tab", str(tab, "key"));
        assertEquals(9, tab.get("windowsVirtualKeyCode").getAsInt());
        assertFalse("Tab 不带文本", tab.has("text"));
        assertEquals("Escape", str(down("ESC", ""), "key"));
        assertEquals(27, down("Escape", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals("Enter", str(down("return", ""), "key"));
        assertEquals("ArrowUp", str(down("up", ""), "key"));
        assertEquals(38, down("ArrowUp", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals("ArrowDown", str(down("DOWN", ""), "key"));
        assertEquals(40, down("down", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(37, down("left", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(39, down("right", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals("Delete", str(down("del", ""), "key"));
        assertEquals(46, down("Delete", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(8, down("Backspace", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(36, down("Home", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(35, down("End", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(33, down("pgup", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(34, down("PageDown", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(112, down("F1", "").get("windowsVirtualKeyCode").getAsInt());
        assertEquals(123, down("f12", "").get("windowsVirtualKeyCode").getAsInt());
        JsonObject space = down("spacebar", "");
        assertEquals(" ", str(space, "key"));
        assertEquals("Space", str(space, "code"));
        assertEquals(" ", str(space, "text"));
    }

    @Test public void keyUpCarriesTheSameKeyButNoText() throws Exception {
        JsonObject up = up("Enter", "shift");
        assertEquals("keyUp", str(up, "type"));
        assertEquals("Enter", str(up, "key"));
        assertEquals("Enter", str(up, "code"));
        assertEquals(13, up.get("windowsVirtualKeyCode").getAsInt());
        assertEquals(8, up.get("modifiers").getAsInt());
        assertFalse(up.has("text"));
        assertFalse(up.has("unmodifiedText"));
    }

    @Test public void lettersAndDigitsCarryTextUnlessAModifierMakesThemAShortcut() throws Exception {
        JsonObject a = down("a", "");
        assertEquals("a", str(a, "key"));
        assertEquals("KeyA", str(a, "code"));
        assertEquals(65, a.get("windowsVirtualKeyCode").getAsInt());
        assertEquals("a", str(a, "text"));
        BrowserKeys.Press shifted = BrowserKeys.parse("a", "shift");
        assertEquals("A", str(shifted.down, "key"));
        assertEquals("A", str(shifted.down, "text"));
        assertEquals(8, shifted.modifiers);
        assertEquals("shift", shifted.modifierNames());
        JsonObject five = down("5", null);
        assertEquals("Digit5", str(five, "code"));
        assertEquals(53, five.get("windowsVirtualKeyCode").getAsInt());
        assertEquals("5", str(five, "text"));
        JsonObject ctrl = down("a", "ctrl");
        assertEquals("a", str(ctrl, "key"));
        assertFalse("Ctrl+a 是快捷键，不打字", ctrl.has("text"));
        assertEquals(2, ctrl.get("modifiers").getAsInt());
        BrowserKeys.Press both = BrowserKeys.parse("a", "ctrl,shift");
        assertEquals("A", str(both.down, "key"));
        assertFalse(both.down.has("text"));
        assertEquals(10, both.modifiers);
        assertEquals("shift,ctrl", both.modifierNames());
        JsonObject at = down("@", "");
        assertEquals("@", str(at, "key"));
        assertEquals("", str(at, "code"));
        assertEquals(0, at.get("windowsVirtualKeyCode").getAsInt());
        assertEquals("@", str(at, "text"));
        assertEquals("", BrowserKeys.parse("Enter", "").modifierNames());
    }

    @Test public void modifiersAreParsedCaseInsensitivelyAndUnknownOnesAreRefused() throws Exception {
        assertEquals(10, BrowserKeys.modifiers("Shift, CTRL"));
        assertEquals(5, BrowserKeys.modifiers("alt+meta"));
        assertEquals(8, BrowserKeys.modifiers(" shift "));
        assertEquals(0, BrowserKeys.modifiers(null));
        assertEquals(0, BrowserKeys.modifiers("  "));
        IOException unknown = refused("Enter", "hyper");
        assertNotNull(unknown);
        assertTrue(unknown.getMessage(), unknown.getMessage().contains("不认识的修饰键") && unknown.getMessage().contains("hyper"));
    }

    @Test public void enterKeyIsRecognisedAcrossAllAliasesAndLineBreakSpellings() {
        for (String enter : new String[]{"Enter", "enter", "ENTER", "Return", "return", "RETURN", "NumpadEnter",
                "numpadenter", "kp_enter", "\n", "\r", "cr", "lf", "  Enter  "}) {
            assertTrue("应认作回车：「" + enter + "」", BrowserKeys.isEnterKey(enter));
        }
        for (String other : new String[]{"Tab", "Escape", "a", " ", "", null, "Esc"}) {
            assertFalse("不是回车：" + other, BrowserKeys.isEnterKey(other));
        }
        assertTrue("原文含换行也按回车处理", BrowserKeys.isEnterKey("a\nb"));
    }

    @Test public void submitModifierFlagsCtrlAltMetaAndInvalidButAllowsShiftOrNone() throws Exception {
        for (String mods : new String[]{"ctrl", "Alt", "meta", "cmd", "control", "ctrl+shift", "alt,shift", "hyper", "ctrl+"}) {
            assertTrue("应视为提交类修饰键（含非法修饰键 fail-closed）：「" + mods + "」", BrowserKeys.hasSubmitModifier(mods));
        }
        for (String mods : new String[]{null, "", "  ", "shift", "Shift", " shift "}) {
            assertFalse("只允许无修饰或仅 shift：「" + mods + "」", BrowserKeys.hasSubmitModifier(mods));
        }
    }

    @Test public void keysItCannotSendAreRefusedWithTheListItDoesSupport() {
        IOException modifierAlone = refused("Shift", "");
        assertNotNull("单独按一个修饰键不认", modifierAlone);
        assertTrue(modifierAlone.getMessage(), modifierAlone.getMessage().contains("不认识的按键") && modifierAlone.getMessage().contains("Enter"));
        IOException chinese = refused("确", "");
        assertNotNull(chinese);
        assertTrue(chinese.getMessage(), chinese.getMessage().contains("不认识的按键"));
        IOException combo = refused("ctrl+a", "");
        assertNotNull(combo);
        assertTrue(combo.getMessage(), combo.getMessage().contains("不认识的按键"));
        IOException empty = refused("  ", "");
        assertNotNull(empty);
        assertTrue(empty.getMessage(), empty.getMessage().contains("需要 key"));
    }
}
