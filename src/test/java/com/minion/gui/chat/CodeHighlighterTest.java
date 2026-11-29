package com.minion.gui.chat;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CodeHighlighterTest {

    @Test public void classifiesJavaKeywordStringAndComment() {
        CodeHighlighter.Result result = CodeHighlighter.highlight("java",
                "public class A { String s = \"x\"; /* note */ }");
        assertFalse(result.simplified);
        assertTrue(has(result, CodeHighlighter.Kind.KEYWORD, "public"));
        assertTrue(has(result, CodeHighlighter.Kind.STRING, "\"x\""));
        assertTrue(has(result, CodeHighlighter.Kind.COMMENT, "/* note */"));
    }

    @Test public void diffLinesKeepAddDeleteKinds() {
        CodeHighlighter.Result result = CodeHighlighter.highlight("diff",
                "-old\n+new\n context\n");
        assertTrue(has(result, CodeHighlighter.Kind.DIFF_DEL, "-old\n"));
        assertTrue(has(result, CodeHighlighter.Kind.DIFF_ADD, "+new\n"));
    }

    @Test public void oversizedCodeFallsBackWithoutLosingText() {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 450; i++) code.append("line ").append(i).append('\n');
        CodeHighlighter.Result result = CodeHighlighter.highlight("java", code.toString());
        assertTrue(result.simplified);
        assertEquals(1, result.tokens.size());
        assertEquals(code.toString(), result.tokens.get(0).text);
    }

    @Test public void pythonBooleansAndCaseSensitiveJavaAreCorrect() {
        CodeHighlighter.Result python = CodeHighlighter.highlight("python", "if True and value is None:\n    pass\n");
        assertTrue(has(python, CodeHighlighter.Kind.KEYWORD, "True"));
        assertTrue(has(python, CodeHighlighter.Kind.KEYWORD, "None"));
        CodeHighlighter.Result java = CodeHighlighter.highlight("java", "class Default { String Return; }");
        assertFalse(has(java, CodeHighlighter.Kind.KEYWORD, "Default"));
        assertFalse(has(java, CodeHighlighter.Kind.KEYWORD, "Return"));
    }

    @Test public void nonCodeCommentMarkersDoNotSwallowRest() {
        CodeHighlighter.Result bash = CodeHighlighter.highlight("bash", "ls /*\necho done\n");
        assertFalse(has(bash, CodeHighlighter.Kind.COMMENT, "/*\necho done\n"));
        CodeHighlighter.Result yaml = CodeHighlighter.highlight("yaml", "note: don't stop\n");
        assertFalse(has(yaml, CodeHighlighter.Kind.STRING, "'t stop\n"));
    }

    private static boolean has(CodeHighlighter.Result result, CodeHighlighter.Kind kind, String text) {
        for (CodeHighlighter.Token token : result.tokens) {
            if (token.kind == kind && token.text.equals(text)) return true;
        }
        return false;
    }
}
