package com.minion.gui.chat;

import com.minion.core.tools.browser.BrowserReceiptThumbnails;
import com.minion.gui.BrowserReceiptStrip;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Labeled;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 回复卡契约：无论是否有历史回执或回执 supplier，回复卡里都不渲染「浏览器回执」折叠条或缩略图。 */
public class ReplyCardBrowserReceiptFxTest {
    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> call) throws Exception {
        FutureTask<T> task = new FutureTask<T>(call);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static byte[] png() throws Exception {
        BufferedImage image = new BufferedImage(120, 60, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static void assertNoReceiptUi(Node root) {
        assertFalse("回复卡场景树中绝不出现 BrowserReceiptStrip: " + root,
                root instanceof BrowserReceiptStrip);
        if (root instanceof Labeled) {
            Labeled labeled = (Labeled) root;
            String text = labeled.getText();
            if (text != null && text.startsWith("浏览器回执")) {
                assertFalse("不得有可见或 managed 的「浏览器回执」控件", labeled.isVisible() || labeled.isManaged());
            }
        }
        if (root instanceof Parent) {
            for (Node child : ((Parent) root).getChildrenUnmodifiable()) assertNoReceiptUi(child);
        }
    }

    @Test public void replyCardNeverShowsBrowserReceiptsEvenWithNonEmptySupplier() throws Exception {
        final byte[] bytes = png();
        BrowserReceiptThumbnails.Store store = new BrowserReceiptThumbnails.Store();
        store.add("click", "导出Excel", "T1", bytes, 120, 60);
        final List<BrowserReceiptThumbnails.Receipt> list = store.recent();
        assertEquals(1, list.size());

        final TranscriptModel.ReplyBlock plain = new TranscriptModel.ReplyBlock();
        plain.text = "已按要求控制浏览器处理完并核对结果。";
        plain.finalized = true;

        final ReplyCard card = fx(() -> {
            ReplyCard c = new ReplyCard(plain);
            new Scene(c, 720, 480);
            c.update(false);
            return c;
        });
        final AtomicInteger supplierCalls = new AtomicInteger();
        fx(() -> {
            card.setBrowserReceipts(() -> { supplierCalls.incrementAndGet(); return list; });
            for (int i = 0; i < 3; i++) card.update(false);
            assertEquals("回复卡连 supplier 都不需要读取", 0, supplierCalls.get());
            assertEquals("回复卡直接子节点只有 header/plain/rich/stats/changes", 5, card.getChildren().size());
            assertNoReceiptUi(card);
            for (Node child : card.getChildrenUnmodifiable()) assertNoReceiptUi(child);
            return null;
        });

        final ReplyCard none = fx(() -> {
            ReplyCard c = new ReplyCard(plain);
            new Scene(c, 720, 480);
            c.setBrowserReceipts(Collections::<BrowserReceiptThumbnails.Receipt>emptyList);
            c.update(false);
            return c;
        });
        fx(() -> {
            assertNoReceiptUi(none);
            assertEquals(5, none.getChildren().size());
            return null;
        });
    }
}
