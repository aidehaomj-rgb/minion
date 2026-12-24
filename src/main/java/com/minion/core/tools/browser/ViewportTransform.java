package com.minion.core.tools.browser;

/** Shared pure coordinate transform for the mirrored image letterbox. */
public final class ViewportTransform {
    private ViewportTransform() { }

    public static double[] contentRect(double viewWidth, double viewHeight, double imageWidth, double imageHeight) {
        if (!positive(viewWidth) || !positive(viewHeight) || !positive(imageWidth) || !positive(imageHeight)) return null;
        double scale = Math.min(viewWidth / imageWidth, viewHeight / imageHeight);
        double width = imageWidth * scale, height = imageHeight * scale;
        return new double[] {(viewWidth - width) / 2.0, (viewHeight - height) / 2.0, width, height};
    }

    public static double[] viewToCss(double viewWidth, double viewHeight, double imageWidth, double imageHeight,
                                     double cssWidth, double cssHeight, double x, double y) {
        if (!positive(cssWidth) || !positive(cssHeight)) return null;
        double[] r = contentRect(viewWidth, viewHeight, imageWidth, imageHeight);
        if (r == null || x < r[0] || y < r[1] || x >= r[0] + r[2] || y >= r[1] + r[3]) return null;
        return new double[] {(x - r[0]) * cssWidth / r[2], (y - r[1]) * cssHeight / r[3]};
    }

    public static double cssToView(double css, double offset, double content, double cssSize) {
        return offset + css * content / cssSize;
    }

    private static boolean positive(double value) { return value > 0 && !Double.isNaN(value) && !Double.isInfinite(value); }
}
