package com.minion.core.tools.chart;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

import javax.imageio.ImageIO;

/** 把 ChartData 画成柱状 / 折线 / 饼图：高分辨率 PNG（逻辑尺寸 × scale）+ 同几何的 SVG + 报告。Java2D，零依赖，不需要 JavaFX 或 Python。 */
final class ChartRenderer {
    static final String[] COLORS = {"#2F6FED", "#22A06B", "#E8A33D", "#D9534F", "#8E6BD6", "#2BB3C0", "#E06C9F", "#7A8B99",
            "#B5A642", "#5C8A3A", "#C0622B", "#4B6CB7", "#3E8E7E", "#9B59B6", "#D4A017", "#5D6D7E", "#A04000", "#1E8449", "#B03A2E", "#2874A6"};
    static final int DEFAULT_WIDTH = 1200, DEFAULT_HEIGHT = 675, MAX_SIDE = 4000, MAX_SCALE = 4;
    static final long MAX_PIXELS = 16000000L;
    private static final String TEXT = "#1F2329", GRID = "#E6E8EB", AXIS = "#9AA0A6";

    static final class Result {
        final byte[] png;
        final String svg;
        final JsonObject report;
        Result(byte[] png, String svg, JsonObject report) { this.png = png; this.svg = svg; this.report = report; }
    }

    Result render(ChartData data, int width, int height, int scale) throws IOException {
        if (width < 400 || height < 300 || width > MAX_SIDE || height > MAX_SIDE) throw new IllegalArgumentException("width/height 须在 400–4000 像素之间");
        if (scale < 1 || scale > MAX_SCALE) throw new IllegalArgumentException("scale 须在 1–4 之间");
        if ((long) width * scale * height * scale > MAX_PIXELS) throw new IllegalArgumentException("放大后超过 1600 万像素，请降低 scale 或尺寸");
        ChartCanvas.Raster raster = new ChartCanvas.Raster(width, height, scale);
        ChartCanvas.Svg svg = new ChartCanvas.Svg(width, height);
        for (ChartCanvas canvas : new ChartCanvas[] {raster, svg}) draw(canvas, data, width, height);
        BufferedImage image = raster.image;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        JsonObject report = new JsonObject();
        report.addProperty("type", data.type);
        report.addProperty("rows", data.rows());
        report.addProperty("missingValues", data.missing);
        report.addProperty("font", ChartCanvas.FONT);
        report.addProperty("width", width);
        report.addProperty("height", height);
        report.addProperty("scale", scale);
        report.addProperty("pixelWidth", image.getWidth());
        report.addProperty("pixelHeight", image.getHeight());
        JsonArray series = new JsonArray();
        for (int s = 0; s < data.series.size(); s++) {
            JsonObject item = new JsonObject();
            item.addProperty("name", data.seriesNames.get(s));
            JsonArray values = new JsonArray();
            for (Double v : data.series.get(s)) values.add(v);
            item.add("values", values);
            series.add(item);
        }
        report.add("series", series);
        report.add("categories", new JsonArray());
        for (String category : data.categories) report.getAsJsonArray("categories").add(category);
        return new Result(out.toByteArray(), svg.svg(), report);
    }

    private static void draw(ChartCanvas canvas, ChartData data, int width, int height) {
        if (!data.title.isEmpty()) canvas.text(data.title, width / 2.0, 30, 20, TEXT, true, ChartCanvas.Align.CENTER);
        if ("pie".equals(data.type)) pie(canvas, data, width, height);
        else axes(canvas, data, width, height);
    }

    // ---------------------------------------------------------------- 柱状 / 折线

    private static void axes(ChartCanvas canvas, ChartData data, int width, int height) {
        int left = 90, right = width - 30, top = data.series.size() > 1 ? 88 : 76, bottom = height - 58;
        double plotW = right - left, plotH = bottom - top;
        double low = 0, high = 0;
        for (List<Double> series : data.series)
            for (Double v : series) if (v != null) { low = Math.min(low, v); high = Math.max(high, v); }
        if (low == high) high = low + 1;
        double step = niceStep((high - low) / 5);
        low = Math.floor(low / step) * step;
        high = Math.ceil(high / step) * step;
        if (high == low) high = low + step;
        for (double v = low; v <= high + step / 2; v += step) {
            double y = bottom - (v - low) / (high - low) * plotH;
            canvas.line(left, y, right, y, GRID, 1);
            canvas.text(format(v), left - 8, y, 12, AXIS, false, ChartCanvas.Align.RIGHT);
        }
        canvas.line(left, top, left, bottom, AXIS, 1);
        canvas.line(left, bottom, right, bottom, AXIS, 1);
        int n = data.rows();
        double slot = plotW / n;
        String widest = "";
        for (String category : data.categories) if (category.length() > widest.length()) widest = category;
        int every = 1;
        while (every < n && slot * every < canvas.width(widest, 12, false) + 8) every *= 2;   // 放不下就隔一个标一个
        for (int i = 0; i < n; i += every)
            canvas.text(data.categories.get(i), left + slot * (i + 0.5), bottom + 20, 12, TEXT, false, ChartCanvas.Align.CENTER);
        if ("bar".equals(data.type)) bars(canvas, data, left, bottom, slot, plotH, low, high);
        else lines(canvas, data, left, bottom, slot, plotH, low, high);
        if (data.series.size() > 1) legend(canvas, data.seriesNames, width / 2.0, 62);
    }

    private static double yOf(double value, double bottom, double plotH, double low, double high) {
        return bottom - (value - low) / (high - low) * plotH;
    }

    private static void bars(ChartCanvas canvas, ChartData data, double left, double bottom, double slot, double plotH, double low, double high) {
        int series = data.series.size(), n = data.rows();
        double group = slot * (series == 1 ? 0.5 : 0.72), barW = group / series;
        boolean label = n * series <= 12;
        for (int s = 0; s < series; s++)
            for (int i = 0; i < n; i++) {
                Double v = data.series.get(s).get(i);
                if (v == null) continue;
                double y = yOf(v, bottom, plotH, low, high), zero = yOf(0, bottom, plotH, low, high);
                double x = left + slot * i + (slot - group) / 2 + barW * s;
                canvas.rect(x, Math.min(y, zero), barW - 1, Math.max(1, Math.abs(zero - y)), COLORS[s % COLORS.length]);
                if (label) canvas.text(format(v), x + (barW - 1) / 2, y + (v >= 0 ? -10 : 10), 11, TEXT, false, ChartCanvas.Align.CENTER);
            }
    }

    private static void lines(ChartCanvas canvas, ChartData data, double left, double bottom, double slot, double plotH, double low, double high) {
        for (int s = 0; s < data.series.size(); s++) {
            String color = COLORS[s % COLORS.length];
            Double px = null, py = null;                                   // 缺失值把线断开，不跨过去连线
            List<Double> values = data.series.get(s);
            for (int i = 0; i < values.size(); i++) {
                Double v = values.get(i);
                if (v == null) { px = null; continue; }
                double x = left + slot * (i + 0.5), y = yOf(v, bottom, plotH, low, high);
                if (px != null) canvas.line(px, py, x, y, color, 2.5);
                ChartCanvas.circle(canvas, x, y, 4, color);
                px = x; py = y;
            }
        }
    }

    static void legend(ChartCanvas canvas, List<String> names, double centerX, double y) {
        double total = 0;
        for (String name : names) total += 16 + canvas.width(name, 13, false) + 20;
        double x = centerX - total / 2;
        for (int i = 0; i < names.size(); i++) {
            canvas.rect(x, y - 6, 12, 12, COLORS[i % COLORS.length]);
            double w = canvas.width(names.get(i), 13, false);
            canvas.text(names.get(i), x + 16, y, 13, TEXT, false, ChartCanvas.Align.LEFT);
            x += 16 + w + 20;
        }
    }

    // ---------------------------------------------------------------- 饼图

    private static void pie(ChartCanvas canvas, ChartData data, int width, int height) {
        List<Double> values = data.series.get(0);
        double total = 0;
        for (Double v : values) if (v != null && v > 0) total += v;
        if (total <= 0) throw new IllegalArgumentException("饼图的数据全为 0 或缺失，画不出来");
        double cx = width * 0.32, cy = height / 2.0 + 14, r = Math.min(width * 0.24, (height - 110) / 2.0);
        double angle = -Math.PI / 2;
        double lx = width * 0.62, ly = Math.max(70, cy - (data.rows() - 1) * 11.0);
        for (int i = 0; i < values.size(); i++) {
            Double v = values.get(i);
            if (v == null || v <= 0) continue;
            double sweep = v / total * Math.PI * 2, mid = angle + sweep / 2;
            int steps = Math.max(2, (int) Math.ceil(sweep / (Math.PI / 60)));
            double[] xs = new double[steps + 2], ys = new double[steps + 2];
            xs[0] = cx; ys[0] = cy;
            for (int k = 0; k <= steps; k++) {
                double a = angle + sweep * k / steps;
                xs[k + 1] = cx + Math.cos(a) * r;
                ys[k + 1] = cy + Math.sin(a) * r;
            }
            canvas.polygon(xs, ys, COLORS[i % COLORS.length]);
            String percent = String.format(Locale.ROOT, "%.1f%%", v / total * 100);
            if (data.rows() <= 12 && v / total >= 0.03) {
                double cos = Math.cos(mid);
                canvas.text(data.categories.get(i) + " " + percent, cx + cos * (r + 10), cy + Math.sin(mid) * (r + 10), 12, TEXT, false,
                        cos > 0.2 ? ChartCanvas.Align.LEFT : cos < -0.2 ? ChartCanvas.Align.RIGHT : ChartCanvas.Align.CENTER);
            }
            canvas.rect(lx, ly + 22 * i - 6, 12, 12, COLORS[i % COLORS.length]);
            canvas.text(data.categories.get(i) + "  " + format(v) + "  " + percent, lx + 18, ly + 22 * i, 12, TEXT, false, ChartCanvas.Align.LEFT);
            angle += sweep;
        }
    }

    // ---------------------------------------------------------------- 数轴

    /** 把刻度步长取整到 1 / 2 / 2.5 / 5 × 10^n */
    static double niceStep(double rough) {
        if (!(rough > 0) || Double.isInfinite(rough)) return 1;
        double pow = Math.pow(10, Math.floor(Math.log10(rough))), unit = rough / pow;
        return (unit <= 1 ? 1 : unit <= 2 ? 2 : unit <= 2.5 ? 2.5 : unit <= 5 ? 5 : 10) * pow;
    }

    /** 标签用：最多三位小数，去掉结尾的 0；很大的数用“万 / 亿” */
    static String format(double value) {
        double a = Math.abs(value);
        if (a >= 1e8) return trim(value / 1e8) + "亿";
        if (a >= 1e5) return trim(value / 1e4) + "万";
        return trim(value);
    }

    private static String trim(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e15) return Long.toString((long) value);
        return java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
