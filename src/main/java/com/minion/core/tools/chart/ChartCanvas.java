package com.minion.core.tools.chart;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;

/** 同一套绘图指令的两种落点：位图（Java2D，按 scale 放大）与 SVG 文本。坐标都是逻辑像素，两边画出来的几何完全一致。 */
abstract class ChartCanvas {
    enum Align { LEFT, CENTER, RIGHT }

    abstract void rect(double x, double y, double w, double h, String fill);
    abstract void line(double x1, double y1, double x2, double y2, String color, double width);
    abstract void polygon(double[] xs, double[] ys, String fill);
    /** (x, y) 是文字锚点：按 align 水平对齐，竖直居中 */
    abstract void text(String text, double x, double y, double size, String color, boolean bold, Align align);
    /** 文字渲染后的宽度（逻辑像素），用来判断标签放不放得下 */
    abstract double width(String text, double size, boolean bold);

    private static final String[] CANDIDATES = {"Microsoft YaHei", "微软雅黑", "SimHei", "黑体", "PingFang SC", "Noto Sans CJK SC", "WenQuanYi Micro Hei"};

    /** 第一个能显示中文的字体（微软雅黑 → 黑体 → …），都没有就退到 Dialog。 */
    static final String FONT = pickFont();

    private static String pickFont() {
        try {
            java.util.Set<String> families = new java.util.HashSet<String>(
                    java.util.Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
            for (String candidate : CANDIDATES)
                if (families.contains(candidate) && new Font(candidate, Font.PLAIN, 12).canDisplayUpTo("中文图表数据分析") < 0) return candidate;
        } catch (Throwable headless) { }
        return "Dialog";
    }

    static Color color(String hex) {
        return new Color(Integer.parseInt(hex.substring(1), 16));
    }

    static Font font(double size, boolean bold) {
        return new Font(FONT, bold ? Font.BOLD : Font.PLAIN, (int) Math.round(size));
    }

    /** 实心圆（多边形逼近），两种画布共用 */
    static void circle(ChartCanvas canvas, double cx, double cy, double radius, String fill) {
        double[] xs = new double[12], ys = new double[12];
        for (int i = 0; i < 12; i++) {
            double angle = Math.PI * 2 * i / 12;
            xs[i] = cx + Math.cos(angle) * radius;
            ys[i] = cy + Math.sin(angle) * radius;
        }
        canvas.polygon(xs, ys, fill);
    }

    static final class Raster extends ChartCanvas {
        final BufferedImage image;
        private final Graphics2D g;
        private final FontRenderContext frc;

        Raster(int width, int height, int scale) {
            image = new BufferedImage(width * scale, height * scale, BufferedImage.TYPE_INT_RGB);
            g = image.createGraphics();
            frc = g.getFontRenderContext();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            g.scale(scale, scale);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        }

        @Override void rect(double x, double y, double w, double h, String fill) {
            g.setColor(color(fill));
            g.fill(new Rectangle2D.Double(x, y, w, h));
        }

        @Override void line(double x1, double y1, double x2, double y2, String color, double width) {
            g.setColor(color(color));
            g.setStroke(new BasicStroke((float) width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new Line2D.Double(x1, y1, x2, y2));
        }

        @Override void polygon(double[] xs, double[] ys, String fill) {
            Path2D path = new Path2D.Double();
            path.moveTo(xs[0], ys[0]);
            for (int i = 1; i < xs.length; i++) path.lineTo(xs[i], ys[i]);
            path.closePath();
            g.setColor(color(fill));
            g.fill(path);
        }

        @Override void text(String text, double x, double y, double size, String color, boolean bold, Align align) {
            TextLayout layout = new TextLayout(text, font(size, bold), frc);
            Rectangle2D bounds = layout.getBounds();
            double dx = align == Align.LEFT ? 0 : align == Align.CENTER ? -bounds.getWidth() / 2 : -bounds.getWidth();
            g.setColor(color(color));
            layout.draw(g, (float) (x + dx - bounds.getX()), (float) (y - bounds.getCenterY()));
        }

        @Override double width(String text, double size, boolean bold) {
            return new TextLayout(text, font(size, bold), frc).getBounds().getWidth();
        }

        /** 非白像素的个数——测试用来确认图真的画上了东西 */
        long inked() {
            long count = 0;
            for (int y = 0; y < image.getHeight(); y += 2)
                for (int x = 0; x < image.getWidth(); x += 2)
                    if ((image.getRGB(x, y) & 0xFFFFFF) != 0xFFFFFF) count++;
            return count;
        }

        Rectangle bounds() { return new Rectangle(image.getWidth(), image.getHeight()); }
    }

    static final class Svg extends ChartCanvas {
        private final StringBuilder body = new StringBuilder();
        private final int width, height;

        Svg(int width, int height) { this.width = width; this.height = height; }

        String svg() {
            return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"" + width + "\" height=\"" + height + "\" viewBox=\"0 0 " + width + " " + height
                    + "\" font-family=\"" + FONT + "\">\n<rect width=\"100%\" height=\"100%\" fill=\"#FFFFFF\"/>\n" + body + "</svg>\n";
        }

        private static String n(double value) {
            return value == Math.rint(value) ? Long.toString((long) value) : String.format(java.util.Locale.ROOT, "%.2f", value);
        }

        @Override void rect(double x, double y, double w, double h, String fill) {
            body.append("<rect x=\"").append(n(x)).append("\" y=\"").append(n(y)).append("\" width=\"").append(n(w)).append("\" height=\"").append(n(h))
                    .append("\" fill=\"").append(fill).append("\"/>\n");
        }

        @Override void line(double x1, double y1, double x2, double y2, String color, double width) {
            body.append("<line x1=\"").append(n(x1)).append("\" y1=\"").append(n(y1)).append("\" x2=\"").append(n(x2)).append("\" y2=\"").append(n(y2))
                    .append("\" stroke=\"").append(color).append("\" stroke-width=\"").append(n(width)).append("\" stroke-linecap=\"round\"/>\n");
        }

        @Override void polygon(double[] xs, double[] ys, String fill) {
            body.append("<polygon points=\"");
            for (int i = 0; i < xs.length; i++) {
                if (i > 0) body.append(' ');
                body.append(n(xs[i])).append(',').append(n(ys[i]));
            }
            body.append("\" fill=\"").append(fill).append("\"/>\n");
        }

        @Override void text(String text, double x, double y, double size, String color, boolean bold, Align align) {
            String anchor = align == Align.LEFT ? "start" : align == Align.CENTER ? "middle" : "end";
            body.append("<text x=\"").append(n(x)).append("\" y=\"").append(n(y)).append("\" text-anchor=\"").append(anchor)
                    .append("\" dominant-baseline=\"central\" font-size=\"").append(n(size)).append("\"").append(bold ? " font-weight=\"bold\"" : "")
                    .append(" fill=\"").append(color).append("\">").append(escape(text)).append("</text>\n");
        }

        @Override double width(String text, double size, boolean bold) {
            double units = 0;
            for (int i = 0; i < text.length(); i++) units += text.charAt(i) < 0x2E80 ? 0.56 : 1.0;   // CJK 各部首从 U+2E80 起
            return units * size * (bold ? 1.05 : 1);
        }

        static String escape(String text) {
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        }
    }
}
