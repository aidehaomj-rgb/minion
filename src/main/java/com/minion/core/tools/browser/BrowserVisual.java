package com.minion.core.tools.browser;

import com.minion.core.llm.ImagePart;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

/** 浏览器视觉观察的纯图片部分；落盘证据保持原图，只有送入模型的图片有界缩放。 */
final class BrowserVisual {
    static final int MAX_EDGE = 1568, MAX_PIXELS = 1_150_000;
    private BrowserVisual() { }

    static final class Observation {
        String id, targetId, pageVersion;
        int imageWidth, imageHeight;
        double cssX, cssY, cssWidth, cssHeight;
        double rootCssWidth, rootCssHeight, scrollX, scrollY;
        double cssX(double x) { return cssX + x * cssWidth / imageWidth; }
        double cssY(double y) { return cssY + y * cssHeight / imageHeight; }
    }

    static final class Capture {
        final String caption;
        final ImagePart image;
        Capture(String caption, ImagePart image) { this.caption = caption; this.image = image; }
    }

    static BufferedImage decode(byte[] png) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        if (image == null) throw new IOException("浏览器截图不是可识别的 PNG 图片");
        return image;
    }

    static BufferedImage bounded(BufferedImage source) {
        double scale = Math.min(1.0, Math.min(MAX_EDGE / (double) Math.max(source.getWidth(), source.getHeight()),
                Math.sqrt(MAX_PIXELS / (double) (source.getWidth() * source.getHeight()))));
        if (scale == 1.0) return source;
        return scale(source, Math.max(1, (int) Math.round(source.getWidth() * scale)),
                Math.max(1, (int) Math.round(source.getHeight() * scale)));
    }

    static BufferedImage scale(BufferedImage source, int width, int height) {
        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(source, 0, 0, width, height, null);
        g.dispose();
        return out;
    }

    static BufferedImage crop(BufferedImage source, int x, int y, int width, int height) throws IOException {
        if (x < 0 || y < 0 || width <= 0 || height <= 0 || x + width > source.getWidth() || y + height > source.getHeight())
            throw new IOException("局部放大区域超出当前截图；未执行");
        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(source, 0, 0, width, height, x, y, x + width, y + height, null);
        g.dispose();
        return out;
    }

    static ImagePart png(BufferedImage image) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        ImagePart part = new ImagePart();
        part.mime = "image/png";
        part.base64 = Base64.getEncoder().encodeToString(bytes.toByteArray());
        part.name = "browser-viewport.png";
        return part;
    }
}
