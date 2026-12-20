package com.minion.gui;

import com.minion.core.tools.browser.BrowserReceiptThumbnails;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.image.ImageView;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** M4-A：回执缩略图折叠条（默认为空时隐藏，有回执显示数量，展开才显示内存缩略图） */
public class BrowserReceiptStripFxTest {
    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> call) throws Exception {
        FutureTask<T> task = new FutureTask<T>(call);
        Platform.runLater(task);
        return task.get(30, TimeUnit.SECONDS);
    }

    private static byte[] png(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    @Test public void collapsedByDefaultAndExpandsToShowThumbnails() throws Exception {
        final BrowserReceiptThumbnails.Store store = new BrowserReceiptThumbnails.Store();
        final byte[] bytes = png(160, 90);
        store.add("click", "导出Excel", "T1", bytes, 160, 90);
        store.add("type", "查询", "T1", bytes, 160, 90);
        final BrowserReceiptStrip strip = fx(() -> new BrowserReceiptStrip());
        assertFalse("没有回执时隐藏", fx(strip::isVisible));
        assertFalse(fx(strip::isManaged));
        fx(() -> { strip.setReceipts(store.recent()); return null; });
        assertTrue(fx(strip::isVisible));
        assertTrue(fx(strip::isManaged));
        assertEquals("浏览器回执（2）", fx(() -> strip.toggleButton().getText()));
        assertFalse("默认折叠", fx(strip::isExpanded));
        assertFalse(fx(() -> strip.imagesPane().isVisible()));
        assertEquals(0, (int) fx(() -> strip.imagesPane().getChildren().size()));
        fx(() -> { strip.toggleButton().fire(); return null; });
        assertTrue("点开后展开", fx(strip::isExpanded));
        assertTrue(fx(() -> strip.imagesPane().isVisible()));
        assertEquals(2, (int) fx(() -> strip.imagesPane().getChildren().size()));
        Boolean fits = fx(() -> {
            for (Node node : strip.imagesPane().getChildren()) {
                if (!(node instanceof ImageView)) return false;
                if (((ImageView) node).getFitWidth() > 240) return false;
            }
            return true;
        });
        assertTrue("缩略图是 ImageView 且宽度有界", fits);
        fx(() -> { strip.setReceipts(Collections.<BrowserReceiptThumbnails.Receipt>emptyList()); return null; });
        assertFalse("清空后隐藏", fx(strip::isVisible));
        assertFalse(fx(strip::isManaged));
    }
}
