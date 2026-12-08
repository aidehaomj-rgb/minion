package com.minion.gui.chat;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.text.TextFlow;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class BlockNodeFactoryTest {
    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    static void onFx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(15, TimeUnit.SECONDS);
    }

    static List<Hyperlink> links(Node node) {
        List<Hyperlink> out = new ArrayList<Hyperlink>();
        if (node instanceof Hyperlink) out.add((Hyperlink) node);
        else if (node instanceof Parent) {
            for (Node child : ((Parent) node).getChildrenUnmodifiable()) out.addAll(links(child));
        }
        return out;
    }

    static void requestMenu(Hyperlink link) {
        link.fireEvent(new ContextMenuEvent(ContextMenuEvent.CONTEXT_MENU_REQUESTED, 0, 0, 10, 10, false, null));
    }

    @Test public void paragraphClickAndLazyMenuReceiveExactOriginalHref() throws Exception {
        onFx(() -> {
            String href = "file:///D:/中文%20目录/报告.pdf";
            List<String> clicked = new ArrayList<String>();
            List<String> menus = new ArrayList<String>();
            ContextMenu menu = new ContextMenu(new MenuItem("主流程菜单"));
            Node node = BlockNodeFactory.create(MarkdownRenderer.parse("[报告](" + href + ")").get(0),
                    clicked::add, target -> { menus.add(target); return menu; });
            Hyperlink link = links(node).get(0);
            assertEquals("报告", link.getText());
            assertEquals(href, link.getUserData());
            assertEquals(href, link.getTooltip().getText());
            assertTrue(menus.isEmpty());
            link.fire();
            assertEquals(java.util.Arrays.asList(href), clicked);
            requestMenu(link);
            assertEquals(java.util.Arrays.asList(href), menus);
            assertSame(menu, link.getContextMenu());
        });
    }

    @Test public void listsHeadingsQuotesAndTablesUseRealHyperlinks() throws Exception {
        onFx(() -> {
            String[] blocks = {"- [清单](<D:/科室/报告 终稿.pdf>)", "# [标题](<D:/科室/报告 终稿.pdf>)",
                    "> [引用](<D:/科室/报告 终稿.pdf>)",
                    "| [表头](<D:/科室/报告 终稿.pdf>) |\n|---|\n| [表格](<D:/科室/报告 终稿.pdf>) |"};
            for (String md : blocks) {
                List<String> clicked = new ArrayList<String>();
                List<Hyperlink> controls = links(BlockNodeFactory.create(MarkdownRenderer.parse(md).get(0), clicked::add, null));
                assertFalse(md, controls.isEmpty());
                for (Hyperlink link : controls) {
                    link.fire();
                    assertEquals("D:/科室/报告 终稿.pdf", clicked.get(clicked.size() - 1));
                }
            }
        });
    }

    @Test public void nestedStylesRemainOnLinkedSpansAndOldCreateIsSafe() throws Exception {
        onFx(() -> {
            Node node = BlockNodeFactory.create(MarkdownRenderer.parse("[**加粗** *斜体* `代码`](D:/报告.pdf)").get(0));
            List<Hyperlink> controls = links(node);
            assertTrue(controls.size() >= 3);
            assertTrue(controls.get(0).getFont().getStyle().contains("Bold"));
            for (Hyperlink link : controls) {
                assertEquals("D:/报告.pdf", link.getUserData());
                link.fire();
                requestMenu(link);
                assertNull(link.getContextMenu());
            }
            assertTrue(BlockNodeFactory.create(MarkdownRenderer.parse("# 原标题").get(0)) instanceof Label);
            assertTrue(links(BlockNodeFactory.create(MarkdownRenderer.parse("正文 `代码`").get(0))).isEmpty());
        });
    }

    @Test public void menuFactoryMayReturnNullWithoutUsingStaleMenu() throws Exception {
        onFx(() -> {
            final boolean[] enabled = {true};
            ContextMenu menu = new ContextMenu();
            Hyperlink link = links(BlockNodeFactory.create(MarkdownRenderer.parse("[文件](D:/报告.pdf)").get(0),
                    null, href -> enabled[0] ? menu : null)).get(0);
            requestMenu(link);
            assertSame(menu, link.getContextMenu());
            enabled[0] = false;
            requestMenu(link);
            assertNull(link.getContextMenu());
        });
    }

    @Test public void codeBlockRendersModernCardWithLangHeaderAndCopyButton() throws Exception {
        onFx(() -> {
            Node node = BlockNodeFactory.create(MarkdownRenderer.parse("```java\nint x = 1;\n```").get(0));
            assertTrue("代码块应渲染为卡片容器", node.getStyleClass().contains("md-code-card"));
            assertTrue(node instanceof javafx.scene.layout.VBox);
            javafx.scene.layout.VBox card = (javafx.scene.layout.VBox) node;
            assertEquals(2, card.getChildren().size());
            assertTrue(card.getChildren().get(0).getStyleClass().contains("md-code-header"));
            assertTrue(card.getChildren().get(1).getStyleClass().contains("md-code-body"));
            Node body = card.getChildren().get(1);
            assertTrue("代码正文应为可高亮 TextFlow", body instanceof TextFlow);
            assertTrue(body.getStyleClass().contains("md-code-body"));
        });
    }

    @Test public void markdownBlocksUseThemeClassesWithoutHardcodedDarkFills() throws Exception {
        onFx(() -> {
            Node heading = BlockNodeFactory.create(MarkdownRenderer.parse("## 标题").get(0));
            assertTrue(heading.getStyleClass().contains("md-heading"));
            assertFalse("标题不应硬编码深色文字色", heading.getStyle().contains("#e6e8ee"));

            Node quote = BlockNodeFactory.create(MarkdownRenderer.parse("> 引用内容").get(0));
            assertTrue(quote.getStyleClass().contains("md-quote"));
            assertFalse("引用块不应硬编码边框色", quote.getStyle().contains("#4f8cff"));

            Node table = BlockNodeFactory.create(MarkdownRenderer.parse("| A | B |\n|---|---|\n| 1 | 2 |").get(0));
            assertTrue(table.getStyleClass().contains("md-table"));

            TextFlow paragraph = (TextFlow) BlockNodeFactory.create(
                    MarkdownRenderer.parse("默认正文应使用更大的字号").get(0));
            assertTrue(((javafx.scene.text.Text) paragraph.getChildren().get(0))
                    .getFont().getSize() >= 16);
        });
    }

    // ==================== W14：代码卡的行号栏 ====================

    private static javafx.scene.control.Button headerButton(Node card, String text) {
        Node header = ((javafx.scene.layout.VBox) card).getChildren().get(0);
        for (Node child : ((Parent) header).getChildrenUnmodifiable())
            if (child instanceof javafx.scene.control.Button && text.equals(((javafx.scene.control.Button) child).getText()))
                return (javafx.scene.control.Button) child;
        return null;
    }

    private static void collect(Node node, List<String> classes, StringBuilder text) {
        if (node instanceof javafx.scene.text.Text) {
            text.append(((javafx.scene.text.Text) node).getText());
            for (String style : node.getStyleClass()) if (style.startsWith("md-token-")) classes.add(style);
        } else if (node instanceof Parent)
            for (Node child : ((Parent) node).getChildrenUnmodifiable()) collect(child, classes, text);
    }

    private static List<String> tokenKinds(Node body) {
        List<String> classes = new ArrayList<String>();
        collect(body, classes, new StringBuilder());
        List<String> kinds = new ArrayList<String>(new java.util.TreeSet<String>(classes));
        return kinds;
    }

    /** 行号栏正文里每一行的代码文字；空行用一个空格占位 */
    private static List<String> numberedLines(Node body) {
        List<String> lines = new ArrayList<String>();
        for (Node row : ((Parent) body).getChildrenUnmodifiable()) {
            StringBuilder text = new StringBuilder();
            collect(((Parent) row).getChildrenUnmodifiable().get(1), new ArrayList<String>(), text);
            lines.add(text.toString());
        }
        return lines;
    }

    private static List<String> numbers(Node body) {
        List<String> out = new ArrayList<String>();
        for (Node row : ((Parent) body).getChildrenUnmodifiable())
            out.add(((javafx.scene.control.Label) ((Parent) row).getChildrenUnmodifiable().get(0)).getText());
        return out;
    }

    @Test public void codeCardsOfferAnOptionalLineNumberGutter() throws Exception {
        onFx(() -> {
            BlockNodeFactory.wantLineNumbers(BlockNodeFactory.LINE_NUMBERS_BY_DEFAULT);
            try {
                String code = "int x = 1;\n\n/* 多行\n   注释 */\nreturn x; // 末尾\n";
                MarkdownRenderer.Block block = MarkdownRenderer.parse("```java\n" + code + "```").get(0);
                Node card = BlockNodeFactory.create(block);
                javafx.scene.layout.VBox box = (javafx.scene.layout.VBox) card;
                assertFalse("行号栏是可选项：默认不带（开发说明 W14）", BlockNodeFactory.LINE_NUMBERS_BY_DEFAULT);
                assertEquals("卡片还是头 + 正文两部分", 2, box.getChildren().size());
                Node plainBody = box.getChildren().get(1);
                assertTrue("默认不带行号：还是整块正文", plainBody instanceof TextFlow);
                List<String> expected = new ArrayList<String>();
                for (String line : com.minion.core.diff.LineDiff.lines(block.text)) expected.add(line.isEmpty() ? " " : line);
                assertEquals(5, expected.size());

                javafx.scene.control.Button toggle = headerButton(card, "行号");
                assertNotNull("头部有「行号」开关", toggle);
                assertNotNull("复制按钮还在", headerButton(card, "复制"));
                assertFalse(toggle.isDisable());
                toggle.fire();
                assertEquals("隐藏行号", toggle.getText());
                Node numbered = box.getChildren().get(1);
                assertTrue("点了「行号」：正文变成一行一个容器", numbered instanceof javafx.scene.layout.VBox);
                assertTrue(numbered.getStyleClass().containsAll(java.util.Arrays.asList("code-block", "md-code-body")));
                assertEquals("1 到 5", java.util.Arrays.asList("1", "2", "3", "4", "5"), numbers(numbered));
                assertEquals("行号与代码一行对一行（跨行注释、空行都对得上）", expected, numberedLines(numbered));
                assertEquals("带行号时高亮不掉：token 种类与整块正文一致", tokenKinds(plainBody), tokenKinds(numbered));
                assertTrue("选择记住了：之后新建的卡也带行号", BlockNodeFactory.lineNumbersWanted());

                Node next = BlockNodeFactory.create(MarkdownRenderer.parse("```\na\nb\n```").get(0));
                assertTrue(((javafx.scene.layout.VBox) next).getChildren().get(1) instanceof javafx.scene.layout.VBox);
                headerButton(card, "隐藏行号").fire();
                assertEquals("行号", toggle.getText());
                assertTrue("再点一下回到整块正文", box.getChildren().get(1) instanceof TextFlow);
                assertFalse(BlockNodeFactory.lineNumbersWanted());
            } finally { BlockNodeFactory.wantLineNumbers(BlockNodeFactory.LINE_NUMBERS_BY_DEFAULT); }
        });
    }

    @Test public void cardsWithTooManyLinesKeepThePlainBodyAndSayWhy() throws Exception {
        onFx(() -> {
            BlockNodeFactory.wantLineNumbers(BlockNodeFactory.LINE_NUMBERS_BY_DEFAULT);
            try {
                StringBuilder fence = new StringBuilder("```\n");
                for (int i = 0; i <= BlockNodeFactory.MAX_NUMBERED_LINES; i++) fence.append("line ").append(i).append('\n');
                fence.append("```");
                Node card = BlockNodeFactory.create(MarkdownRenderer.parse(fence.toString()).get(0));
                javafx.scene.control.Button toggle = headerButton(card, "行号");
                assertNotNull(toggle);
                assertTrue("行数太多的卡排不了行号（一行一个容器太慢）", toggle.isDisable());
                assertFalse(((javafx.scene.layout.VBox) card).getChildren().get(1) instanceof javafx.scene.layout.VBox);
                BlockNodeFactory.wantLineNumbers(true);
                Node again = BlockNodeFactory.create(MarkdownRenderer.parse(fence.toString()).get(0));
                assertFalse("即使选了带行号，太多行的卡也保持整块正文",
                        ((javafx.scene.layout.VBox) again).getChildren().get(1) instanceof javafx.scene.layout.VBox);
                Node small = BlockNodeFactory.create(MarkdownRenderer.parse("```\na\n```").get(0));
                assertEquals(java.util.Collections.singletonList("1"), numbers(((javafx.scene.layout.VBox) small).getChildren().get(1)));
            } finally { BlockNodeFactory.wantLineNumbers(BlockNodeFactory.LINE_NUMBERS_BY_DEFAULT); }
        });
    }
}
