package com.minion.gui.chat;

import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 2026-12-03（用户定）：新对话界面回复卡的正文与中间正文同为 19px。
 *  2.4.14 调大正文（用户气泡、输入框 19px）、12-02 调大侧栏与顶栏时，回复卡不走 .log-body，仍是 16px，比侧栏还小一号。
 *  富视图的字号由 BlockNodeFactory 按入参显式设字体，所以原文与排版两种视图都要量。 */
public class ReplyCardFontSizeFxTest {
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); Platform.setImplicitExit(false); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(30, TimeUnit.SECONDS); }

    @Test public void replyBodyMatchesTheConversationFontSizeInBothViews() throws Exception {
        fx(() -> {
            double expected = ReplyCard.READING_SIZE;   // 与阅读列同一口径（19）
            assertEquals(19, expected, 0.01);

            // 排版视图：标题 + 段落
            TranscriptModel.ReplyBlock rich = new TranscriptModel.ReplyBlock();
            rich.text = "## 要点\n\n这是回复卡的正文段落，应当与用户气泡同号。";
            rich.finalized = true;
            ReplyCard richCard = new ReplyCard(rich);
            richCard.update(false);
            VBox root = new VBox(10, richCard);
            root.getStyleClass().addAll("minion-workbench", "theme-" + Theme.Variant.OBSIDIAN.id);
            Scene scene = new Scene(root, 900, 600);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            root.resize(900, 600); root.applyCss(); root.layout(); root.applyCss(); root.layout();

            assertTrue("带标题的定稿回复应切到排版视图", richCard.isRichShown());
            Node paragraph = richCard.lookup(".md-paragraph");
            assertNotNull("排版视图应已渲染段落", paragraph);
            boolean found = false;
            for (Node node : richCard.lookupAll(".md-text")) if (node instanceof Text) {
                assertEquals("排版视图正文字号", expected, ((Text) node).getFont().getSize(), 0.01);
                found = true;
            }
            assertTrue("段落里应有 .md-text 文本节点", found);
            Node heading = richCard.lookup(".md-heading");
            assertNotNull(heading);
            assertTrue("标题按级别比正文大", ((javafx.scene.control.Labeled) heading).getFont().getSize() > expected);

            // 原文视图：纯段落文本保持文本区
            TranscriptModel.ReplyBlock plain = new TranscriptModel.ReplyBlock();
            plain.text = "只有一段话的回复，不切排版视图。";
            plain.finalized = true;
            ReplyCard plainCard = new ReplyCard(plain);
            plainCard.update(false);
            root.getChildren().setAll(plainCard);
            root.applyCss(); root.layout(); root.applyCss(); root.layout();
            assertFalse(plainCard.isRichShown());
            assertTrue("原文文本区应带 .log-body", plainCard.textPane().contentArea().getStyleClass().contains("log-body"));
            assertEquals("原文视图正文字号", expected, plainCard.textPane().contentArea().getFont().getSize(), 0.01);
            return null;
        });
    }
}
