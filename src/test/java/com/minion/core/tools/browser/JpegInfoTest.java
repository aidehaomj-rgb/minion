package com.minion.core.tools.browser;

import org.junit.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import static org.junit.Assert.*;

public class JpegInfoTest {
    private static byte[] jpeg(int width, int height) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        return out.toByteArray();
    }

    @Test public void readsRealSofDimensionsAndRejectsBrokenFrames() throws Exception {
        byte[] jpeg = jpeg(800, 600);
        assertArrayEquals(new int[]{800, 600}, JpegInfo.dimensions(jpeg));
        assertTrue(JpegInfo.aspectMatches(jpeg, 800, 600));
        assertTrue("兜底截图没有 CSS 元数据时仍验证 SOF", JpegInfo.aspectMatches(jpeg, 0, 0));
        assertFalse("错宽高比不是合法的新观察", JpegInfo.aspectMatches(jpeg, 1000, 1000));
        assertNull(JpegInfo.dimensions(Arrays.copyOf(jpeg, 12)));
        assertNull(JpegInfo.dimensions(new byte[]{1, 2, 3}));
    }
}
