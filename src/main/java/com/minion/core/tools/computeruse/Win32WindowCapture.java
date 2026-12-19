package com.minion.core.tools.computeruse;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.win32.StdCallLibrary;

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;

/** PrintWindow + GDI 像素读取；失败和黑帧交给调用方回退屏幕截图。 */
final class Win32WindowCapture {
    private Win32WindowCapture() { }

    interface User32 extends StdCallLibrary {
        Pointer GetWindowDC(Pointer hwnd);
        int ReleaseDC(Pointer hwnd, Pointer dc);
        boolean PrintWindow(Pointer hwnd, Pointer dc, int flags);
        boolean GetWindowRect(Pointer hwnd, Win32Gui.RECT rect);
    }
    interface Gdi32 extends StdCallLibrary {
        Pointer CreateCompatibleDC(Pointer dc);
        Pointer CreateCompatibleBitmap(Pointer dc, int width, int height);
        Pointer SelectObject(Pointer dc, Pointer object);
        boolean BitBlt(Pointer target, int x, int y, int width, int height, Pointer source, int sourceX, int sourceY, int operation);
        int GetDIBits(Pointer dc, Pointer bitmap, int start, int lines, byte[] pixels, BitmapInfo info, int usage);
        boolean DeleteDC(Pointer dc);
        boolean DeleteObject(Pointer object);
    }
    public static class BitmapInfo extends Structure {
        public int size = 40, width, height = 1;
        public short planes = 1, bits = 32;
        public int compression, imageSize, xPixelsPerMeter, yPixelsPerMeter, colorsUsed, colorsImportant;
        @Override protected List<String> getFieldOrder() {
            return Arrays.asList("size", "width", "height", "planes", "bits", "compression", "imageSize",
                    "xPixelsPerMeter", "yPixelsPerMeter", "colorsUsed", "colorsImportant");
        }
    }

    static BufferedImage capture(Pointer hwnd) {
        if (hwnd == null) return null;
        final User32 user;
        final Gdi32 gdi;
        try {
            com.minion.core.tools.NativeLibraryBootstrap.prepare();
            user = Native.loadLibrary("user32", User32.class);
            gdi = Native.loadLibrary("gdi32", Gdi32.class);
        } catch (Throwable unavailable) { return null; }
        Win32Gui.RECT rect = new Win32Gui.RECT();
        if (!user.GetWindowRect(hwnd, rect)) return null;
        int width = rect.right - rect.left, height = rect.bottom - rect.top;
        if (width <= 0 || height <= 0 || width > 10000 || height > 10000) return null;
        Pointer window = null, memory = null, bitmap = null, previous = null;
        try {
            window = user.GetWindowDC(hwnd);
            if (window == null) return null;
            memory = gdi.CreateCompatibleDC(window);
            if (memory == null) return null;
            bitmap = gdi.CreateCompatibleBitmap(window, width, height);
            if (bitmap == null) return null;
            previous = gdi.SelectObject(memory, bitmap);
            boolean printed = user.PrintWindow(hwnd, memory, 0);
            boolean copied = gdi.BitBlt(memory, 0, 0, width, height, window, 0, 0, 0x00CC0020);
            if (!printed && !copied) return null;
            byte[] pixels = new byte[width * height * 4];
            BitmapInfo info = new BitmapInfo(); info.width = width; info.height = -height;
            if (gdi.GetDIBits(memory, bitmap, 0, height, pixels, info, 0) == 0) return null;
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                int offset = (y * width + x) * 4;
                int blue = pixels[offset] & 0xFF, green = pixels[offset + 1] & 0xFF, red = pixels[offset + 2] & 0xFF;
                int alpha = pixels[offset + 3] & 0xFF;
                image.setRGB(x, y, (alpha << 24) | (red << 16) | (green << 8) | blue);
            }
            return mostlyBlack(image) ? null : image;
        } catch (Throwable unavailable) {
            return null;
        } finally {
            if (previous != null) gdi.SelectObject(memory, previous);
            if (bitmap != null) gdi.DeleteObject(bitmap);
            if (memory != null) gdi.DeleteDC(memory);
            if (window != null) user.ReleaseDC(hwnd, window);
        }
    }

    static boolean mostlyBlack(BufferedImage image) {
        if (image == null) return true;
        int stepX = Math.max(1, image.getWidth() / 32), stepY = Math.max(1, image.getHeight() / 32);
        for (int y = 0; y < image.getHeight(); y += stepY) for (int x = 0; x < image.getWidth(); x += stepX) {
            int rgb = image.getRGB(x, y);
            if ((rgb & 0xF8F8F8) != 0) return false;
        }
        return true;
    }
}
