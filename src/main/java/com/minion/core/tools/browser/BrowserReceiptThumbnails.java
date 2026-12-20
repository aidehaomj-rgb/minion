package com.minion.core.tools.browser;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 浏览器写动作后的局部回执缩略图（M4-A，2026-12-20）：按目标 cssRect 四周扩 48 CSS 像素裁切，
 * 缩到最多 320px 宽，PNG 只放在内存里（不向仓库根或工作区写临时文件）。异常 / 无 rect / 无截图返回 null，安静跳过。
 * 纯 Java（AWT 图像），不依赖 JavaFX。
 */
public final class BrowserReceiptThumbnails {
    public static final int PAD_CSS = 48;
    public static final int MAX_WIDTH = 320;
    public static final int MAX_RECEIPTS = 20;

    private BrowserReceiptThumbnails() { }

    public static final class Receipt {
        public final String id, action, targetLabel, targetId;
        public final byte[] png;
        public final int width, height;
        public final long at;
        Receipt(String id, String action, String targetLabel, String targetId, byte[] png, int width, int height, long at) {
            this.id = id;
            this.action = action == null ? "" : action;
            this.targetLabel = targetLabel == null ? "" : targetLabel;
            this.targetId = targetId == null ? "" : targetId;
            this.png = png;
            this.width = width;
            this.height = height;
            this.at = at;
        }
        public String displayText() {
            String verb = BrowserActivity.verb(action);
            return "回执：" + verb + (targetLabel.isEmpty() ? "" : "「" + targetLabel + "」") + "（" + width + "×" + height + "）";
        }
    }

    public static final class Cropped {
        public final byte[] png;
        public final int width, height;
        Cropped(byte[] png, int width, int height) { this.png = png; this.width = width; this.height = height; }
    }

    /** 内存里有界保存最近 20 张（最新在前） */
    public static final class Store {
        private final List<Receipt> items = new ArrayList<Receipt>();
        private long sequence;

        public synchronized Receipt add(String action, String targetLabel, String targetId, byte[] png, int width, int height) {
            if (png == null || png.length == 0 || width <= 0 || height <= 0) return null;
            Receipt receipt = new Receipt("receipt-" + (++sequence), action, targetLabel, targetId, png,
                    width, height, System.currentTimeMillis());
            items.add(receipt);
            while (items.size() > MAX_RECEIPTS) items.remove(0);
            return receipt;
        }

        public synchronized List<Receipt> recent() {
            List<Receipt> copy = new ArrayList<Receipt>(items);
            Collections.reverse(copy);
            return Collections.unmodifiableList(copy);
        }

        public synchronized int size() { return items.size(); }

        public synchronized void clear() { items.clear(); }
    }

    /** 从 PNG 字节裁切并编码成缩放后的 PNG；输入无效 / 解码失败返回 null（不抛） */
    public static byte[] cropPng(byte[] screenshotPng, BrowserActivity activity, double cssWidth, double cssHeight) {
        Cropped cropped = crop(screenshotPng, activity, cssWidth, cssHeight);
        return cropped == null ? null : cropped.png;
    }

    /** 同 {@link #cropPng}，同时给出最终 PNG 的宽高（回执展示用） */
    public static Cropped crop(byte[] screenshotPng, BrowserActivity activity, double cssWidth, double cssHeight) {
        if (screenshotPng == null || screenshotPng.length == 0 || activity == null || !activity.hasRect()) return null;
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(screenshotPng));
            if (source == null) return null;
            BufferedImage image = crop(source, activity, cssWidth, cssHeight);
            if (image == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            return new Cropped(out.toByteArray(), image.getWidth(), image.getHeight());
        } catch (IOException | RuntimeException bad) {
            return null;
        }
    }

    /** 纯裁切 / 缩放（测试直接用 BufferedImage 验证扩边 48px 与最大宽度 320） */
    public static BufferedImage crop(BufferedImage source, BrowserActivity activity, double cssWidth, double cssHeight) {
        if (source == null || activity == null || !activity.hasRect()) return null;
        if (source.getWidth() <= 0 || source.getHeight() <= 0) return null;
        double cssW = cssWidth > 0 ? cssWidth : source.getWidth();
        double cssH = cssHeight > 0 ? cssHeight : source.getHeight();
        double scaleX = source.getWidth() / cssW, scaleY = source.getHeight() / cssH;
        int left = (int) Math.floor((activity.x - PAD_CSS) * scaleX);
        int top = (int) Math.floor((activity.y - PAD_CSS) * scaleY);
        int right = (int) Math.ceil((activity.x + activity.width + PAD_CSS) * scaleX);
        int bottom = (int) Math.ceil((activity.y + activity.height + PAD_CSS) * scaleY);
        left = Math.max(0, Math.min(source.getWidth(), left));
        top = Math.max(0, Math.min(source.getHeight(), top));
        right = Math.max(0, Math.min(source.getWidth(), right));
        bottom = Math.max(0, Math.min(source.getHeight(), bottom));
        if (right <= left || bottom <= top) return null;
        BufferedImage sub = source.getSubimage(left, top, right - left, bottom - top);
        int width = sub.getWidth(), height = sub.getHeight();
        if (width <= MAX_WIDTH) {
            BufferedImage copy = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = copy.createGraphics();
            try { g.drawImage(sub, 0, 0, null); } finally { g.dispose(); }
            return copy;
        }
        int scaledW = MAX_WIDTH;
        int scaledH = Math.max(1, (int) Math.round(height * (MAX_WIDTH / (double) width)));
        BufferedImage scaled = new BufferedImage(scaledW, scaledH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(sub, 0, 0, scaledW, scaledH, null);
        } finally { g.dispose(); }
        return scaled;
    }
}
