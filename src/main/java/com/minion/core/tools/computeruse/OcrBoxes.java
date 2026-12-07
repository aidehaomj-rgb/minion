package com.minion.core.tools.computeruse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Tesseract TSV（level=5 的词框）→ 按行聚合的文字与坐标（路线图 T20 / 三批 C1）。纯函数：不碰 OCR、不碰 AWT。 */
final class OcrBoxes {
    private OcrBoxes() { }

    static final class Word {
        final int block, par, line, left, top, width, height;
        final String text;
        Word(int block, int par, int line, int left, int top, int width, int height, String text) {
            this.block = block; this.par = par; this.line = line;
            this.left = left; this.top = top; this.width = width; this.height = height; this.text = text;
        }
    }

    static final class Line {
        final String text;
        final int left, top, width, height;
        final int cx, cy;                                   // 中心点
        Line(String text, int left, int top, int width, int height) {
            this.text = text; this.left = left; this.top = top; this.width = width; this.height = height;
            this.cx = left + width / 2; this.cy = top + height / 2;
        }
    }

    /** 只取 level=5（词）且文字非空的行；表头不全或某行是坏的，跳过而不是整份作废。 */
    static List<Word> parse(String tsv) {
        List<Word> out = new ArrayList<Word>();
        if (tsv == null) return out;
        String[] rows = tsv.split("\\r?\\n");
        if (rows.length == 0) return out;
        Map<String, Integer> column = new HashMap<String, Integer>();
        String[] header = rows[0].split("\\t");
        for (int i = 0; i < header.length; i++) column.put(header[i].trim(), i);
        if (!column.keySet().containsAll(Arrays.asList("level", "block_num", "par_num", "line_num", "left", "top", "width", "height", "text"))) return out;
        for (int i = 1; i < rows.length; i++) {
            String[] cells = rows[i].split("\\t", -1);
            if (cells.length < header.length) continue;
            try {
                if (number(cells, column, "level") != 5) continue;
                String text = cells[column.get("text")].trim();
                if (text.isEmpty()) continue;
                out.add(new Word(number(cells, column, "block_num"), number(cells, column, "par_num"), number(cells, column, "line_num"),
                        number(cells, column, "left"), number(cells, column, "top"), number(cells, column, "width"), number(cells, column, "height"), text));
            } catch (NumberFormatException | NullPointerException broken) { }
        }
        return out;
    }

    private static int number(String[] cells, Map<String, Integer> column, String name) {
        return Integer.parseInt(cells[column.get(name)].trim());
    }

    /** 按 (block, par, line) 聚合成行，行内按 left 排序；行的框是词框的外接矩形。
     *  中文被切成一个个字时中间没有空隙，不留空格；拉丁词之间、或间距明显大于半个字高时才补空格。 */
    static List<Line> lines(List<Word> words) {
        Map<String, List<Word>> groups = new LinkedHashMap<String, List<Word>>();
        for (Word w : words) {
            String key = w.block + "/" + w.par + "/" + w.line;
            List<Word> group = groups.get(key);
            if (group == null) groups.put(key, group = new ArrayList<Word>());
            group.add(w);
        }
        List<Line> out = new ArrayList<Line>();
        for (List<Word> group : groups.values()) {
            group.sort((a, b) -> Integer.compare(a.left, b.left));
            StringBuilder text = new StringBuilder();
            int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE, right = Integer.MIN_VALUE, bottom = Integer.MIN_VALUE;
            Word previous = null;
            for (Word w : group) {
                if (previous != null && separated(previous, w)) text.append(' ');
                text.append(w.text);
                left = Math.min(left, w.left); top = Math.min(top, w.top);
                right = Math.max(right, w.left + w.width); bottom = Math.max(bottom, w.top + w.height);
                previous = w;
            }
            out.add(new Line(text.toString(), left, top, right - left, bottom - top));
        }
        return out;
    }

    private static boolean separated(Word a, Word b) {
        int gap = b.left - (a.left + a.width);
        if (gap > Math.max(a.height, b.height) / 2) return true;
        return latin(a.text) && latin(b.text);
    }

    private static boolean latin(String s) {
        return !s.isEmpty() && s.codePointAt(0) < 0x2E80;   // CJK 各部首从 U+2E80 起
    }

    /** 给模型看的清单：每行文字 + 两份中心坐标（屏幕：Mouse 直接用；截图：本图的像素坐标，乘 scale 再传 Mouse）。 */
    static String render(List<Line> lines, int originX, int originY, double scale, double dpiScale) {
        StringBuilder out = new StringBuilder("OCR 识别到 ").append(lines.size()).append(" 行文字。每行给两份中心坐标：")
                .append("屏幕=屏幕坐标（Mouse 可直接用，传 scale=1）；截图=本次截图的像素坐标（把本结果的 scale 传给 Mouse）。")
                .append("dpiScale=").append(String.format(Locale.ROOT, "%.2f", dpiScale))
                .append("（物理像素/逻辑像素，仅作说明；上面两份坐标都已换算好，直接用）").append('\n');
        int i = 1;
        for (Line line : lines) {
            out.append(i++).append(". 屏幕=").append(originX + line.cx).append(',').append(originY + line.cy)
                    .append("  截图=").append(Math.round(line.cx / scale)).append(',').append(Math.round(line.cy / scale))
                    .append("  框=").append(line.left).append(',').append(line.top).append(' ').append(line.width).append('x').append(line.height)
                    .append("  「").append(line.text).append("」\n");
            if (out.length() > 24000) { out.append("…（行数过多，已截断；可缩小 x/y/w/h 区域分批识别）"); break; }
        }
        return out.toString();
    }
}
