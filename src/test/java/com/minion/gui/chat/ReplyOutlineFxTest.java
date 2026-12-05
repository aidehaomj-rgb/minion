package com.minion.gui.chat;

import com.minion.gui.chat.MarkdownRenderer.Block;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * Win7 内网适配开发文档 T11：含 3 个以上标题的定稿回复出现“大纲”入口，点一条跳到对应位置；
 * 流式输出过程中不出现（排版视图定稿后才建，不会闪）；标题不足 3 个或纯段落回复不出入口。
 */
public class ReplyOutlineFxTest {
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); Platform.setImplicitExit(false); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(30, TimeUnit.SECONDS); }

    private static final String LONG = "## 第一节\n\n第一段正文。\n\n### 细则一\n\n细则一的说明。\n\n### 细则二\n\n细则二的说明。\n\n"
            + "## 第二节\n\n第二段正文。\n\n## 第三节\n\n第三段正文。\n";

    private static ReplyCard card(String text, boolean finalized) {
        TranscriptModel.ReplyBlock block = new TranscriptModel.ReplyBlock();
        block.text = text;
        block.finalized = finalized;
        ReplyCard card = new ReplyCard(block);
        card.update(!finalized);
        return card;
    }

    @Test public void outlineListsHeadingsInDocumentOrderAndNeedsThree() {
        List<ReplyOutline.Entry> entries = ReplyOutline.of(MarkdownRenderer.parse(LONG));
        assertEquals(5, entries.size());
        assertEquals(2, entries.get(0).level);
        assertEquals("第一节", entries.get(0).text);
        assertEquals("细则一", entries.get(1).text);
        assertEquals(3, entries.get(1).level);
        assertEquals("第三节", entries.get(4).text);
        assertEquals("菜单里按层级缩进：二级标题缩进一格，全角空格不会被去掉", "\u3000第一节", ReplyOutline.menuText(entries.get(0)));
        assertEquals("三级标题缩进两格", "\u3000\u3000细则一", ReplyOutline.menuText(entries.get(1)));
        assertEquals("一级标题不缩进；四级及更深都按三级算", "总标题", ReplyOutline.menuText(new ReplyOutline.Entry(1, "总标题")));
        assertEquals("\u3000\u3000四节", ReplyOutline.menuText(new ReplyOutline.Entry(4, "四节")));
        assertTrue("代码块里的 # 行不是标题", ReplyOutline.of(MarkdownRenderer.parse("```\n# 不是标题\n```\n")).isEmpty());
        assertTrue("空标题不进大纲", ReplyOutline.of(MarkdownRenderer.parse("#\n\n## \n\n正文\n")).isEmpty());
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 100; i++) many.append("## 第 ").append(i).append(" 节\n\n正文。\n\n");
        assertEquals("条数封顶", ReplyOutline.MAX_ENTRIES, ReplyOutline.of(MarkdownRenderer.parse(many.toString())).size());
    }

    @Test public void outlineButtonAppearsOnlyForFinalizedRichRepliesWithThreeHeadings() throws Exception {
        fx(() -> {
            ReplyCard streaming = card(LONG, false);
            assertTrue("流式过程中不出大纲入口", !streaming.outline().isVisible());
            assertTrue(streaming.outlineEntries().isEmpty());

            ReplyCard finalized = card(LONG, true);
            VBox root = new VBox(10, finalized);
            root.getStyleClass().addAll("minion-workbench", "theme-" + Theme.Variant.OBSIDIAN.id);
            Scene scene = new Scene(root, 900, 600);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            root.resize(900, 600); root.applyCss(); root.layout();
            assertTrue(finalized.isRichShown());
            assertTrue("定稿且有 5 个标题：出现大纲入口", finalized.outline().isVisible() && finalized.outline().isManaged());
            assertEquals(5, finalized.outlineEntries().size());

            ReplyCard shortReply = card("## 只有一个标题\n\n正文。\n\n## 第二个\n\n正文。\n", true);
            root.getChildren().setAll(shortReply);
            root.applyCss(); root.layout();
            assertTrue(shortReply.isRichShown());
            assertFalse("标题不足 3 个不出入口", shortReply.outline().isVisible());

            ReplyCard plain = card("只有一段话的回复。", true);
            root.getChildren().setAll(plain);
            root.applyCss(); root.layout();
            assertFalse(plain.outline().isVisible());

            // 用户切到“原文”：排版视图收起，大纲入口随之消失
            root.getChildren().setAll(finalized);
            root.applyCss(); root.layout();
            finalized.toggle().fire();
            root.applyCss(); root.layout();
            assertFalse("原文视图没有大纲", finalized.outline().isVisible());
            assertTrue(finalized.outlineEntries().isEmpty());
            return null;
        });
    }

    @Test public void jumpingToAHeadingScrollsTheConversationToIt() throws Exception {
        fx(() -> {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < 12; i++) text.append("## 第 ").append(i).append(" 节\n\n").append(i).append(" 节的正文。").append("\n\n");
            ReplyCard reply = card(text.toString(), true);
            VBox content = new VBox(reply);
            content.getStyleClass().addAll("minion-workbench", "theme-" + Theme.Variant.OBSIDIAN.id);
            ScrollPane scroll = new ScrollPane(content);
            scroll.setFitToWidth(true);
            Scene scene = new Scene(scroll, 700, 260);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            scroll.resize(700, 260); scroll.applyCss(); scroll.layout();
            for (int i = 0; i < 4; i++) { scroll.applyCss(); scroll.layout(); }   // 富文本要几轮布局才定高
            assertEquals(12, reply.outlineEntries().size());
            assertEquals(0, scroll.getVvalue(), 1e-9);
            assertTrue(reply.jumpToHeading(9));
            double after = scroll.getVvalue();
            assertTrue("点了第 9 节应向下滚动，vvalue=" + after, after > 0.3);
            assertTrue("上边距 12px：标题略高于视口顶部，而不是被贴边裁掉", scroll.getVvalue() < 0.999);
            assertTrue(reply.jumpToHeading(0));
            assertTrue("跳回第一节：标题回到视口顶部附近（回复卡自己的标题栏在它上面，占几十像素）",
                    scroll.getVvalue() < 0.06 && scroll.getVvalue() < after);
            assertFalse("越界的条目不动作", reply.jumpToHeading(12));
            assertFalse(reply.jumpToHeading(-1));
            return null;
        });
    }
}
