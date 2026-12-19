package com.minion.core.tools.browser;

/** 只读取 JPEG SOF0–2 的尺寸，不解码整帧。 */
final class JpegInfo {
    private JpegInfo() { }

    static int[] dimensions(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 11 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) return null;
        int offset = 2;
        while (offset + 3 < jpeg.length) {
            if ((jpeg[offset] & 0xFF) != 0xFF) return null;
            while (offset < jpeg.length && (jpeg[offset] & 0xFF) == 0xFF) offset++;
            if (offset >= jpeg.length) return null;
            int marker = jpeg[offset++] & 0xFF;
            if (marker == 0xD9 || marker == 0xDA) return null;
            if (marker >= 0xD0 && marker <= 0xD7 || marker == 0x01) continue;
            if (offset + 1 >= jpeg.length) return null;
            int length = ((jpeg[offset] & 0xFF) << 8) | (jpeg[offset + 1] & 0xFF);
            if (length < 2 || offset + length > jpeg.length) return null;
            if (marker >= 0xC0 && marker <= 0xC2) {
                if (length < 7) return null;
                int height = ((jpeg[offset + 3] & 0xFF) << 8) | (jpeg[offset + 4] & 0xFF);
                int width = ((jpeg[offset + 5] & 0xFF) << 8) | (jpeg[offset + 6] & 0xFF);
                return width > 0 && height > 0 ? new int[]{width, height} : null;
            }
            offset += length;
        }
        return null;
    }

    static boolean aspectMatches(byte[] jpeg, int cssWidth, int cssHeight) {
        int[] dimensions = dimensions(jpeg);
        if (dimensions == null) return false;
        if (cssWidth <= 0 || cssHeight <= 0) return true;
        double actual = dimensions[0] / (double) dimensions[1], expected = cssWidth / (double) cssHeight;
        return Math.abs(actual - expected) / expected <= 0.05;
    }
}
