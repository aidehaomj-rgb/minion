package com.minion.gui.dialog;

import javafx.scene.input.KeyCode;
import org.junit.Test;

import static org.junit.Assert.*;

/** 确认卡的键盘规则：卡片里的输入框要能打字，卡片外的按键仍然拦掉 */
public class ConfirmSheetKeysTest {
    @Test public void typingInsideTheCardIsNotBlocked() {
        for (KeyCode code : new KeyCode[]{KeyCode.A, KeyCode.DIGIT1, KeyCode.BACK_SPACE, KeyCode.DELETE, KeyCode.LEFT,
                KeyCode.SPACE, KeyCode.SHIFT, KeyCode.UNDEFINED})
            assertFalse(code + " 在卡片里不应被拦", ConfirmSheet.blocksKey(code, true));
        assertTrue("卡片外的按键照常拦掉", ConfirmSheet.blocksKey(KeyCode.A, false));
        // Esc / Tab / Enter 另有处理
        assertFalse(ConfirmSheet.blocksKey(KeyCode.ESCAPE, false));
        assertFalse(ConfirmSheet.blocksKey(KeyCode.TAB, false));
        assertFalse(ConfirmSheet.blocksKey(KeyCode.ENTER, false));
    }
}
