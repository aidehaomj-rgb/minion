package com.minion.core.tools.browser;

/**
 * 浏览器面板实时 HUD 的纯状态 / 几何计算（M4-A，2026-12-20）：不依赖 JavaFX，单测直接验证。
 * 事件显示 1.5s，之后 0.3s 线性淡出；坐标把 CSS 视口里的目标框 / 光标点映射到画面 Canvas 像素
 * （换算公式与 {@link BrowserInput#map} 的 ImageView preserveRatio 内容区一致）。
 */
public final class BrowserHudModel {
    public static final long HOLD_MS = 1500;
    public static final long FADE_MS = 300;
    public static final long TOTAL_MS = HOLD_MS + FADE_MS;

    /** 画面层布局：Canvas 尺寸 + ImageView 在 Canvas 里的位置 / 尺寸 + 图片尺寸 + CSS 视口尺寸 */
    public static final class Layout {
        public final double canvasWidth, canvasHeight;
        public final double viewX, viewY, viewWidth, viewHeight;
        public final double imageWidth, imageHeight, cssWidth, cssHeight;
        public Layout(double canvasWidth, double canvasHeight, double viewX, double viewY,
                      double viewWidth, double viewHeight, double imageWidth, double imageHeight,
                      double cssWidth, double cssHeight) {
            this.canvasWidth = canvasWidth; this.canvasHeight = canvasHeight;
            this.viewX = viewX; this.viewY = viewY; this.viewWidth = viewWidth; this.viewHeight = viewHeight;
            this.imageWidth = imageWidth; this.imageHeight = imageHeight;
            this.cssWidth = cssWidth; this.cssHeight = cssHeight;
        }
    }

    public static final class Rect {
        public final double x, y, width, height;
        public final boolean valid;
        static final Rect NONE = new Rect(0, 0, 0, 0, false);
        Rect(double x, double y, double width, double height, boolean valid) {
            this.x = x; this.y = y; this.width = width; this.height = height; this.valid = valid;
        }
    }

    private BrowserActivity activity;
    private long shownAtNanos;

    public synchronized void show(BrowserActivity event, long nowNanos) {
        if (event == null) { clear(); return; }
        this.activity = event;
        this.shownAtNanos = nowNanos;
    }

    public synchronized void clear() {
        this.activity = null;
        this.shownAtNanos = 0;
    }

    public synchronized BrowserActivity activity() { return activity; }

    /** 1 = 完全显示；1.5s 后开始线性淡出；1.8s 之后为 0 */
    public synchronized double opacity(long nowNanos) {
        if (activity == null) return 0;
        long elapsedMs = Math.max(0L, (nowNanos - shownAtNanos) / 1_000_000L);
        if (elapsedMs <= HOLD_MS) return 1;
        if (elapsedMs >= TOTAL_MS) return 0;
        return 1.0 - (double) (elapsedMs - HOLD_MS) / FADE_MS;
    }

    public synchronized boolean expired(long nowNanos) { return opacity(nowNanos) <= 0; }

    /** 脉冲相位 0..1（给虚拟光标用；只看时间，不阻塞） */
    public synchronized double pulse(long nowNanos) {
        if (activity == null) return 0;
        long ms = Math.max(0L, (nowNanos - shownAtNanos) / 1_000_000L);
        return 0.5 + 0.5 * Math.sin((ms % 1000L) * 2.0 * Math.PI / 1000.0);
    }

    /** 把 CSS 视口坐标点映射到 Canvas 坐标；布局非法返回 null */
    public static double[] mapPoint(Layout layout, double cssX, double cssY) {
        double[] content = content(layout);
        if (content == null) return null;
        double cssW = cssW(layout), cssH = cssH(layout);
        if (cssW <= 0 || cssH <= 0) return null;
        return new double[]{content[0] + cssX * content[2] / cssW, content[1] + cssY * content[3] / cssH};
    }

    /** 把活动事件的光标点映射到 Canvas；没有有效坐标返回 null */
    public static double[] mapPoint(Layout layout, BrowserActivity activity) {
        if (activity == null || !activity.hasPoint()) return null;
        return mapPoint(layout, activity.pointX, activity.pointY);
    }

    /** 把活动事件的目标框映射到 Canvas；没有目标框 / 布局非法返回 invalid */
    public static Rect mapRect(Layout layout, BrowserActivity activity) {
        if (layout == null || activity == null || !activity.hasRect()) return Rect.NONE;
        return mapRect(layout, activity.x, activity.y, activity.width, activity.height);
    }

    /** 把任意 CSS 目标框（x/y/width/height）映射到 Canvas；用于指选高亮等非活动事件 */
    public static Rect mapRect(Layout layout, double cssX, double cssY, double cssWidth, double cssHeight) {
        if (layout == null || !(cssWidth > 0) || !(cssHeight > 0)) return Rect.NONE;
        double[] content = content(layout);
        if (content == null) return Rect.NONE;
        double cssW = cssW(layout), cssH = cssH(layout);
        if (cssW <= 0 || cssH <= 0) return Rect.NONE;
        double x = content[0] + cssX * content[2] / cssW;
        double y = content[1] + cssY * content[3] / cssH;
        double w = cssWidth * content[2] / cssW;
        double h = cssHeight * content[3] / cssH;
        if (w <= 0 || h <= 0) return Rect.NONE;
        return new Rect(x, y, w, h, true);
    }

    private static double[] content(Layout layout) {
        if (layout == null || layout.viewWidth <= 0 || layout.viewHeight <= 0
                || layout.imageWidth <= 0 || layout.imageHeight <= 0) return null;
        double scale = Math.min(layout.viewWidth / layout.imageWidth, layout.viewHeight / layout.imageHeight);
        double width = layout.imageWidth * scale, height = layout.imageHeight * scale;
        double left = layout.viewX + (layout.viewWidth - width) / 2.0;
        double top = layout.viewY + (layout.viewHeight - height) / 2.0;
        return new double[]{left, top, width, height};
    }

    private static double cssW(Layout l) { return l.cssWidth > 0 ? l.cssWidth : l.imageWidth; }
    private static double cssH(Layout l) { return l.cssHeight > 0 ? l.cssHeight : l.imageHeight; }
}
