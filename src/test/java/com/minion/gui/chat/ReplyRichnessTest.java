package com.minion.gui.chat;

import org.junit.Test;

import static org.junit.Assert.*;

/** 回复定稿后是否切富视图（路线图 T05 的判定，纯函数） */
public class ReplyRichnessTest {
    private static final String STRUCTURED = "## 结论\n\n共 3 个要点：\n\n| 项 | 值 |\n|---|---|\n| A | 1 |\n\n```java\nint x = 1;\n```\n";

    @Test public void structuredMarkdownSwitchesToTheRichView() {
        assertTrue(ReplyRichness.rich(STRUCTURED));
        assertTrue(ReplyRichness.rich("- 第一项\n- 第二项"));
        assertTrue(ReplyRichness.rich("> 引用"));
        assertTrue(ReplyRichness.rich("---"));
    }

    /** 纯段落（哪怕带行内加粗/代码）保持可选中的文本区：JavaFX 8 的富文本节点不能拖选 */
    @Test public void plainParagraphsStaySelectable() {
        assertFalse(ReplyRichness.rich("已完成，共 3 个文件。"));
        assertFalse(ReplyRichness.rich("第一段。\n\n第二段。"));
        assertFalse(ReplyRichness.rich("这是 **加粗** 与 `代码` 的普通回答。"));
        assertFalse(ReplyRichness.rich(""));
        assertFalse(ReplyRichness.rich(null));
    }

    @Test public void repliesLongerThanOnePageStayPlainSoMarkdownBlocksAreNeverCutByPaging() {
        StringBuilder longText = new StringBuilder("## 标题\n\n");
        for (int i = 0; i < 800; i++) longText.append("这是一段很长的说明文字，用来超过一页的长度。").append(i).append('\n');
        assertTrue(longText.length() > MessageTextPane.PAGE_CHARS);
        assertFalse(ReplyRichness.rich(longText.toString()));
    }

    @Test public void theCompletionMarkerIsIgnoredWhenDeciding() {
        assertTrue(ReplyRichness.rich("## 结论\n\n正文" + com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER));
    }

    @Test public void spanBombsFallBackToPlainText() {
        StringBuilder bomb = new StringBuilder("## 标题\n\n");
        for (int i = 0; i < ReplyRichness.MAX_SPANS; i++) bomb.append("`x").append(i).append("` ");
        assertFalse(ReplyRichness.rich(bomb.toString()));
    }
}
