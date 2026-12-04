package com.minion.core.tools;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ToolArgumentsTest {
    @Test public void repairsFenceUnquotedKeyAndTrailingComma() {
        assertEquals("a.txt", ToolArguments.parseObject("```json\n{path:\"a.txt\",}\n```").get("path").getAsString());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonObjectGarbage() { ToolArguments.parseObject("not-json"); }

    @Test public void repairsNestedArgumentsMissingBrace() {
        com.google.gson.JsonObject o = ToolArguments.parseObject("{\"arguments\":{\"question\":\"hello?\"}");
        assertEquals("hello?", AskUserQuestionTool.normalize(o).question);
    }
    @Test public void repairsNestedArgumentsMissingQuote() {
        assertEquals("hello", ToolArguments.parseObject("{\"arguments\":{\"question\":\"hello")
                .getAsJsonObject("arguments").get("question").getAsString());
    }
    @Test(expected=IllegalArgumentException.class) public void rejectsOtherTruncation() {
        ToolArguments.parseObject("{\"input\":{\"question\":\"hello");
    }
    @Test public void rejectsMismatchedBracketRepair() {
        org.junit.Assert.assertNull(ToolArguments.closeUnterminated("{\"arguments\":[}"));
    }
    /** 2026-12-05 审查：占位只看标记键在不在。值是 null / 对象 / "false" 都说明模型把占位抄了回来，按布尔去读还会抛异常 */
    @Test public void compactionPlaceholderIsRecognizedByItsMarksWhateverTheValue() {
        for (String value : new String[]{"true", "false", "null", "\"false\"", "0", "{\"a\":1}", "[]"})
            assertTrue(value, ToolArguments.isCompactedPlaceholder(object("{\"_minion_compacted\":" + value + "}")));
        assertTrue(ToolArguments.isCompactedPlaceholder(object("{\"path\":\"a.txt\",\"_do_not_copy\":false}")));
        assertFalse(ToolArguments.isCompactedPlaceholder(object("{\"path\":\"a.txt\"}")));
        assertFalse(ToolArguments.isCompactedPlaceholder(null));
    }
    @Test public void boolAndTextFallBackInsteadOfThrowing() {
        assertEquals(true, ToolArguments.bool(object("{\"a\":true,\"b\":\"True\",\"c\":1}"), "a"));
        assertEquals(true, ToolArguments.bool(object("{\"b\":\"True\"}"), "b"));
        assertEquals(true, ToolArguments.bool(object("{\"c\":1}"), "c"));
        for (String odd : new String[]{"null", "false", "0", "\"no\"", "{}", "[true]", "\"\""})
            assertFalse(odd, ToolArguments.bool(object("{\"a\":" + odd + "}"), "a"));
        assertFalse(ToolArguments.bool(object("{}"), "missing"));
        assertEquals("文本", ToolArguments.text(object("{\"a\":\"文本\"}"), "a", "默认"));
        assertEquals("12", ToolArguments.text(object("{\"a\":12}"), "a", "默认"));
        assertEquals("{\"a\":1}", ToolArguments.text(object("{\"a\":{\"a\":1}}"), "a", "默认"));
        assertEquals("[1,2]", ToolArguments.text(object("{\"a\":[1,2]}"), "a", "默认"));
        assertEquals("默认", ToolArguments.text(object("{\"a\":null}"), "a", "默认"));
        assertEquals("默认", ToolArguments.text(object("{}"), "a", "默认"));
    }
    private static com.google.gson.JsonObject object(String json) {
        return com.google.gson.JsonParser.parseString(json).getAsJsonObject();
    }
}
