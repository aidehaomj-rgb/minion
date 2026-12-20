package com.minion.core.tools.browser;

import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import static org.junit.Assert.*;

/** M4-A：写动作回执缩略图（扩边 48px、≤320px 宽、只有内存流、无 rect/坏图安静跳过） */
public class BrowserReceiptThumbnailsTest {
    private static byte[] png(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    @Test public void cropsWith48CssPixelPaddingAndScalesTo320Max() {
        BufferedImage source = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
        BrowserActivity activity = new BrowserActivity("click", "按钮", 100, 100, 200, 100, 200, 150, "");
        BufferedImage cropped = BrowserReceiptThumbnails.crop(source, activity, 800, 600);
        assertNotNull(cropped);
        // 左 100-48=52，右 300+48=348 => 296 宽（未超 320 不放大）；上 52，下 248 => 196
        assertEquals(296, cropped.getWidth());
        assertEquals(196, cropped.getHeight());

        // 高 DPR：800 CSS 宽映射到 1600px 图片；裁出来 592px 宽，缩到 320
        BufferedImage big = new BufferedImage(1600, 1200, BufferedImage.TYPE_INT_RGB);
        BufferedImage scaled = BrowserReceiptThumbnails.crop(big, activity, 800, 600);
        assertNotNull(scaled);
        assertEquals(BrowserReceiptThumbnails.MAX_WIDTH, scaled.getWidth());
        assertEquals(320, scaled.getWidth());
        assertTrue("保持比例", Math.abs(scaled.getHeight() - (int) Math.round(392 * 320.0 / 592.0)) <= 1);
    }

    @Test public void clampsToImageEdgesWhenTargetNearBorder() {
        BufferedImage source = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        BrowserActivity activity = new BrowserActivity("click", "边角", 0, 0, 20, 10, 10, 5, "");
        BufferedImage cropped = BrowserReceiptThumbnails.crop(source, activity, 200, 100);
        assertNotNull(cropped);
        assertEquals("上/左被夹到 0，右边 20+48=68，下边 10+48=58", 68, cropped.getWidth());
        assertEquals(58, cropped.getHeight());
    }

    @Test public void noRectBadBytesNullAndNoTempFile() throws Exception {
        BufferedImage source = new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB);
        assertNull(BrowserReceiptThumbnails.crop(source, BrowserActivity.page("scroll", "页面", ""), 100, 100));
        assertNull(BrowserReceiptThumbnails.crop((BufferedImage) null, new BrowserActivity("click", "a", 1, 1, 5, 5, 3, 3, ""), 100, 100));
        assertNull(BrowserReceiptThumbnails.cropPng(new byte[]{1, 2, 3}, new BrowserActivity("click", "a", 1, 1, 5, 5, 3, 3, ""), 100, 100));
        byte[] png = png(100, 80);
        byte[] thumb = BrowserReceiptThumbnails.cropPng(png, new BrowserActivity("click", "a", 10, 10, 20, 20, 20, 20, ""), 100, 80);
        assertNotNull(thumb);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(thumb));
        assertNotNull(decoded);
        assertTrue(decoded.getWidth() <= 320);
        String text = new String(thumb, "ISO-8859-1");
        assertTrue("内存 PNG 流（非临时文件路径）", text.startsWith("\u0089PNG"));
    }

    @Test public void storeIsBoundedTo20AndNewestFirst() throws Exception {
        BrowserReceiptThumbnails.Store store = new BrowserReceiptThumbnails.Store();
        byte[] png = png(10, 10);
        for (int i = 0; i < 25; i++) assertNotNull(store.add("click", "按钮" + i, "T", png, 10, 10));
        assertEquals(BrowserReceiptThumbnails.MAX_RECEIPTS, store.size());
        assertEquals("按钮24", store.recent().get(0).targetLabel);
        assertNull(store.add("click", "a", "T", null, 10, 10));
    }
}
