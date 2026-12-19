package com.minion.core.tools.computeruse;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.sun.jna.Platform;
import org.junit.Test;

import java.awt.Rectangle;

import static org.junit.Assert.*;

public class ComputerUseInputSafetyTest {
    private static JsonObject mouseArgs(String action, String observationId) {
        JsonObject args = new JsonObject();
        args.addProperty("action", action);
        args.addProperty("observationId", observationId);
        return args;
    }

    @Test public void clickRejectsMissingAndOutOfRangeCoordinatesBeforeCreatingRobot() {
        ComputerUseSession session = new ComputerUseSession();
        ComputerUseSession.Observation observation = session.observe(new Rectangle(0, 0, 800, 600), 1.0, 400, 300);
        MouseTool mouse = new MouseTool(new ComputerUseConfig(), session);
        ToolResult missing = mouse.execute(mouseArgs("click", observation.id));
        assertFalse(missing.ok);
        assertTrue(missing.noSideEffect);
        assertTrue(missing.output, missing.output.contains("坐标"));
        JsonObject outside = mouseArgs("click", observation.id);
        outside.addProperty("x", 400); outside.addProperty("y", 10);
        ToolResult rejected = mouse.execute(outside);
        assertFalse(rejected.ok);
        assertTrue(rejected.noSideEffect);
        assertTrue(rejected.output, rejected.output.contains("超出观察范围"));
        assertSame("执行前拒绝不能消费有效观察", observation, session.observation(observation.id));
    }

    @Test public void keyboardRequiresTheCurrentWindowTarget() {
        ComputerUseSession session = new ComputerUseSession();
        KeyboardTool keyboard = new KeyboardTool(new AwtClipboard(), 120, session);
        JsonObject args = new JsonObject();
        args.addProperty("action", "type"); args.addProperty("text", "abc");
        ToolResult missing = keyboard.execute(args);
        assertFalse(missing.ok);
        assertTrue(missing.noSideEffect);
        assertTrue(missing.output, missing.output.contains("inputTargetId"));
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        String stale = session.inputTarget().id;
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        args.addProperty("inputTargetId", stale);
        ToolResult old = keyboard.execute(args);
        assertFalse(old.ok);
        assertTrue(old.output, old.output.contains("新的观察"));
    }

    @Test public void unicodeInputDoesNotTouchTheClipboard() {
        ComputerUseSession session = new ComputerUseSession();
        session.observe(new Rectangle(0, 0, 100, 100), 1.0);
        final StringBuilder typed = new StringBuilder();
        final int[] clipboardCalls = {0};
        ClipboardAccess clipboard = new ClipboardAccess() {
            @Override public String readText() { clipboardCalls[0]++; return "secret"; }
            @Override public void writeText(String text) { clipboardCalls[0]++; }
        };
        KeyboardTool.UnicodeWriter writer = new KeyboardTool.UnicodeWriter() {
            @Override public boolean available() { return true; }
            @Override public void type(String text) { typed.append(text); }
        };
        KeyboardTool keyboard = new KeyboardTool(clipboard, 120, session, writer);
        JsonObject args = new JsonObject();
        args.addProperty("action", "type"); args.addProperty("text", "中文😀");
        args.addProperty("inputTargetId", session.inputTarget().id);
        ToolResult result = keyboard.execute(args);
        assertTrue(result.output, result.ok);
        assertEquals("中文😀", typed.toString());
        assertEquals(0, clipboardCalls[0]);
    }

    @Test public void nonTextClipboardIsNeverOverwrittenByTheFallback() {
        ClipboardAccess clipboard = new ClipboardAccess() {
            @Override public String readText() { return null; }
            @Override public void writeText(String text) { fail("非文本剪贴板不得覆盖"); }
            @Override public boolean hasNonTextContent() { return true; }
        };
        final boolean[] pasted = {false};
        try {
            ClipboardPaste.pastePreserving(clipboard, "新文", () -> pasted[0] = true, millis -> { }, 120);
            fail("无法保存的非文本剪贴板必须失败关闭");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("非文本"));
        }
        assertFalse(pasted[0]);
    }

    @Test public void nativeInputStructureMatchesWin32OnBothPointerSizes() {
        assertEquals(Platform.is64Bit() ? 40 : 28, new Win32UnicodeWriter.INPUT().size());
        assertEquals(Platform.is64Bit() ? 24 : 20, new Win32UnicodeWriter.KEYBDINPUT().size());
    }
}
