package com.minion.gui.chat;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 路线图 T22：对话里的裸文本“路径:行号”链接化（href = 路径#L行号），IDE 已连接时点一下就在 VS Code 里跳到那一行。 */
public class MarkdownRendererLocationTest {
    private static List<MarkdownRenderer.Span> spansOf(String markdown) {
        List<MarkdownRenderer.Span> out = new ArrayList<MarkdownRenderer.Span>();
        for (MarkdownRenderer.Block block : MarkdownRenderer.parse(markdown)) out.addAll(block.spans);
        return out;
    }

    private static List<String> hrefs(String markdown) {
        List<String> out = new ArrayList<String>();
        for (MarkdownRenderer.Span span : spansOf(markdown)) if (span.href != null) out.add(span.href);
        return out;
    }

    private static String text(String markdown) {
        StringBuilder sb = new StringBuilder();
        for (MarkdownRenderer.Span span : spansOf(markdown)) sb.append(span.text);
        return sb.toString();
    }

    @Test public void barePathAndLineReferencesBecomeLinks() {
        String md = "空指针在 AgentLoop.java:120，另一处在 src/a.py:31:5。";
        assertEquals(java.util.Arrays.asList("AgentLoop.java#L120", "src/a.py#L31:5"), hrefs(md));
        assertEquals("原文一字不改", md, text(md));
        assertEquals(java.util.Arrays.asList("D:\\work\\app\\Main.java#L7", "pkg/Service.kt#L42"),
                hrefs("看 D:\\work\\app\\Main.java:7 和 pkg/Service.kt:42"));
    }

    @Test public void timesUrlsAndPlainWordsAreLeftAlone() {
        assertEquals(java.util.Arrays.asList(), hrefs("10:30 开会，http://x:8080/y，a:b，第 12 行没有文件名"));
        assertEquals("没有行号的路径不链接化", java.util.Arrays.asList(), hrefs("见 AgentLoop.java 的说明"));
    }

    @Test public void realLinksAndCodeSpansAreNotTouched() {
        assertEquals(java.util.Arrays.asList("https://example.com/a.java:9"), hrefs("[说明](https://example.com/a.java:9)"));
        assertTrue(hrefs("行内代码 `AgentLoop.java:120` 不动").isEmpty());
        assertTrue("代码块不链接化", hrefs("```\nAgentLoop.java:120\n```").isEmpty());
    }
}
