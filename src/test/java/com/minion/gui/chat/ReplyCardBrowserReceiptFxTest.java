package com.minion.gui.chat;

import com.minion.core.tools.browser.BrowserReceiptThumbnails;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** M4-A：回复卡折叠展示浏览器回执缩略图；没有回执时不占位 */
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

    @Test public void replyCardShowsCollapsedBrowserReceiptsWhenProvided() throws Exception {
        final byte[] bytes = png();
        BrowserReceiptThumbnails.Store store = new BrowserReceiptThumbnails.Store();
        store.add("click", "导出Excel", "T1", bytes, 120, 60);
        final List<BrowserReceiptThumbnails.Receipt> list = store.recent();
        final TranscriptModel.ReplyBlock plain = new TranscriptModel.ReplyBlock();
        plain.text = "已处理完。";
        plain.finalized = true;
        final ReplyCard card = fx(() -> new ReplyCard(plain));
        fx(() -> {
            card.setBrowserReceipts(() -> list);
            card.update(false);
            return null;
        });
        assertTrue("有回执时折叠条出现", fx(() -> card.browserReceiptStrip().isVisible()));
        assertEquals("浏览器回执（1）", fx(() -> card.browserReceiptStrip().toggleButton().getText()));
        assertFalse("默认折叠", fx(() -> card.browserReceiptStrip().isExpanded()));
        fx(() -> { card.browserReceiptStrip().toggleButton().fire(); return null; });
        assertTrue(fx(() -> card.browserReceiptStrip().isExpanded()));
        assertEquals(1, (int) fx(() -> card.browserReceiptStrip().imagesPane().getChildren().size()));

        final ReplyCard none = fx(() -> new ReplyCard(plain));
        fx(() -> {
            none.setBrowserReceipts(Collections::<BrowserReceiptThumbnails.Receipt>emptyList);
            none.update(false);
            return null;
        });
        assertFalse("没有回执不占位置", fx(() -> none.browserReceiptStrip().isVisible()));
        assertFalse(fx(() -> none.browserReceiptStrip().isManaged()));
    }
}
