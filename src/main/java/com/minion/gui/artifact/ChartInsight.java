package com.minion.gui.artifact;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 表格的图表洞察（路线图 T07，纯函数、可单测）：识别表头与数值列、自动挑分类列、建议图型、算 KPI。
 * 不依赖 JavaFX；界面部分在 {@link ChartInsightView}。
 */
public final class ChartInsight {

    public enum ChartType {
        BAR("柱状图"), LINE("折线图"), PIE("饼图"), STACKED_AREA("堆积面积图");

        public final String label;
        ChartType(String label) { this.label = label; }
    }

    public enum ColumnType { NUMBER, TEXT, EMPTY }

    /** 一张识别好的表 */
    public static final class Table {
        public final String title;
        /** 每列名称：有表头就是表头文字，没有就是列字母 */
        public final List<String> headers;
        /** 数据行（不含表头） */
        public final List<List<String>> rows;
        public final List<ColumnType> types;
        /** 自动挑的分类列；-1 = 没有合适的，按行号分类 */
        public final int categoryColumn;
        /** 数值列下标（含被当作分类列的那一列） */
        public final List<Integer> numericColumns;
        /** 建议图型；没有可画的数值时为 null */
        public final ChartType suggested;
        /** 识别前的原始行（含表头行）：用户改“首行是不是表头”时据此重新识别 */
        public final List<List<String>> source;
        /** 首行是否被当作表头 */
        public final boolean header;

        Table(String title, List<String> headers, List<List<String>> rows, List<ColumnType> types,
              int categoryColumn, List<Integer> numericColumns, ChartType suggested,
              List<List<String>> source, boolean header) {
            this.title = title;
            this.headers = Collections.unmodifiableList(new ArrayList<String>(headers));
            this.rows = rows;
            this.types = Collections.unmodifiableList(new ArrayList<ColumnType>(types));
            this.categoryColumn = categoryColumn;
            this.numericColumns = Collections.unmodifiableList(new ArrayList<Integer>(numericColumns));
            this.suggested = suggested;
            this.source = source;
            this.header = header;
        }

        public int width() { return headers.size(); }

        /** 某行某一格的数值；不是数值时为 NaN */
        public double number(int row, int column) {
            String cell = cell(row, column);
            return cell == null ? Double.NaN : parseNumber(cell);
        }

        /** 某一行的分类文字；没有分类列时是行号 */
        public String category(int row) {
            if (categoryColumn < 0) return String.valueOf(row + 1);
            String cell = cell(row, categoryColumn);
            String text = cell == null ? "" : cell.trim();
            return text.isEmpty() ? "（空）" : text;
        }

        /** 可以当作系列来画的数值列（不含分类列） */
        public List<Integer> seriesColumns() {
            List<Integer> out = new ArrayList<Integer>(numericColumns);
            out.remove(Integer.valueOf(categoryColumn));
            return out;
        }

        public int distinctCategories() {
            Set<String> seen = new LinkedHashSet<String>();
            for (int row = 0; row < rows.size(); row++) seen.add(category(row));
            return seen.size();
        }

        private String cell(int row, int column) {
            if (row < 0 || row >= rows.size()) return null;
            List<String> line = rows.get(row);
            return column >= 0 && column < line.size() ? line.get(column) : null;
        }
    }

    /** 一个数值列的统计 */
    public static final class Kpi {
        public final String name;
        public final int count;
        public final double sum, mean, min, max;

        Kpi(String name, int count, double sum, double min, double max) {
            this.name = name;
            this.count = count;
            this.sum = sum;
            this.mean = count == 0 ? Double.NaN : sum / count;
            this.min = min;
            this.max = max;
        }
    }

    /** 分类列最多接受这么多不同取值 */
    static final int MAX_CATEGORIES = 60;

    private ChartInsight() { }

    /** 自动判断首行是不是表头 */
    public static Table detect(String title, List<List<String>> raw) {
        return detect(title, raw, null);
    }

    /** header：null = 自动判断；TRUE = 首行是表头；FALSE = 不是（表头是年份这类自动认不出的，由用户在界面上改） */
    public static Table detect(String title, List<List<String>> raw, Boolean header) {
        List<List<String>> rows = raw == null ? new ArrayList<List<String>>() : raw;
        int width = 0;
        for (List<String> row : rows) width = Math.max(width, row.size());
        boolean headerRow = header == null ? hasHeader(rows, width) : header.booleanValue() && !rows.isEmpty();
        List<String> headers = new ArrayList<String>();
        for (int c = 0; c < width; c++)
            headers.add(headerRow ? cell(rows.get(0), c).trim() : columnLetter(c));
        for (int c = 0; c < headers.size(); c++) if (headers.get(c).isEmpty()) headers.set(c, columnLetter(c));
        for (int c = 0; c < headers.size(); c++) {            // 重名列加上列字母，界面上按名字选列才不会歧义
            String name = headers.get(c);
            for (int earlier = 0; earlier < c; earlier++)
                if (name.equals(headers.get(earlier))) { headers.set(c, name + " · " + columnLetter(c)); break; }
        }
        List<List<String>> data = headerRow ? rows.subList(1, rows.size()) : rows;

        List<ColumnType> types = new ArrayList<ColumnType>();
        List<Integer> numeric = new ArrayList<Integer>();
        for (int c = 0; c < width; c++) {
            int filled = 0, numbers = 0;
            for (List<String> row : data) {
                String cell = cell(row, c);
                if (cell == null || cell.trim().isEmpty()) continue;
                filled++;
                if (!Double.isNaN(parseNumber(cell))) numbers++;
            }
            ColumnType type = filled == 0 ? ColumnType.EMPTY : numbers * 5 >= filled * 4 ? ColumnType.NUMBER : ColumnType.TEXT;
            types.add(type);
            if (type == ColumnType.NUMBER) numeric.add(c);
        }

        int category = -1;
        for (int c = 0; c < width; c++) {
            if (types.get(c) != ColumnType.TEXT) continue;
            int distinct = distinct(data, c);
            if (distinct >= 1 && distinct <= MAX_CATEGORIES) { category = c; break; }
        }
        if (category < 0 && numeric.size() > 1 && !data.isEmpty() && types.get(0) != ColumnType.EMPTY
                && distinct(data, 0) <= MAX_CATEGORIES) category = 0;     // 第一列是年份、编号这类：拿来当分类

        List<Integer> series = new ArrayList<Integer>(numeric);
        series.remove(Integer.valueOf(category));
        ChartType suggested;
        int categories = category >= 0 ? distinct(data, category) : 0;
        if (series.isEmpty()) suggested = null;
        else if (series.size() == 1 && categories >= 3 && categories <= 8) {
            suggested = ChartType.PIE;          // 一条系列、分类 3~8 个：饼图（只有两块不画饼）
        } else {
            suggested = data.size() >= 20 ? ChartType.LINE : ChartType.BAR;   // 行数多看趋势，其余比大小
        }
        return new Table(title, headers, data, types, category, numeric, suggested, rows, headerRow);
    }

    /** 首行是不是表头：非空格里至少 60% 不是数值，而且后面至少有一列数值 */
    private static boolean hasHeader(List<List<String>> rows, int width) {
        if (rows.size() < 2 || width == 0) return false;
        int filled = 0, text = 0;
        List<String> first = rows.get(0);
        for (int c = 0; c < width; c++) {
            String cell = cell(first, c);
            if (cell == null || cell.trim().isEmpty()) continue;
            filled++;
            if (Double.isNaN(parseNumber(cell))) text++;
        }
        if (filled == 0 || text * 10 < filled * 6) return false;
        for (int c = 0; c < width; c++) {
            int filledBelow = 0, numbers = 0;
            for (int r = 1; r < rows.size(); r++) {
                String cell = cell(rows.get(r), c);
                if (cell == null || cell.trim().isEmpty()) continue;
                filledBelow++;
                if (!Double.isNaN(parseNumber(cell))) numbers++;
            }
            if (filledBelow > 0 && numbers * 5 >= filledBelow * 4) return true;
        }
        return false;
    }

    private static int distinct(List<List<String>> rows, int column) {
        Set<String> seen = new LinkedHashSet<String>();
        for (List<String> row : rows) {
            String cell = cell(row, column);
            if (cell != null && !cell.trim().isEmpty()) seen.add(cell.trim());
        }
        return seen.size();
    }

    private static String cell(List<String> row, int column) {
        return column >= 0 && column < row.size() ? row.get(column) : null;
    }

    static String columnLetter(int index) {
        StringBuilder name = new StringBuilder();
        int value = index + 1;
        while (value > 0) {
            int remainder = (value - 1) % 26;
            name.insert(0, (char) ('A' + remainder));
            value = (value - 1) / 26;
        }
        return name.toString();
    }

    /** 能不能当数值：支持千分位、百分号、货币符号、括号负数；不是数值返回 NaN */
    public static double parseNumber(String cell) {
        if (cell == null) return Double.NaN;
        String text = cell.trim();
        if (text.isEmpty()) return Double.NaN;
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ',' || c == ' ' || c == '\u00A0' || c == '\u2009' || c == '￥' || c == '¥'
                    || c == '$' || c == '€' || c == '£' || c == '%') continue;
            digits.append(c);
        }
        String value = digits.toString();
        boolean negative = false;
        if (value.startsWith("(") && value.endsWith(")")) { negative = true; value = value.substring(1, value.length() - 1).trim(); }
        if (value.isEmpty() || !value.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")) return Double.NaN;
        double number = Double.parseDouble(value);
        return negative ? -number : number;
    }

    /** 每个数值列的统计：有效值个数、合计、均值、最小、最大 */
    public static List<Kpi> kpis(Table table, List<Integer> columns) {
        List<Kpi> out = new ArrayList<Kpi>();
        for (int column : columns) {
            int count = 0;
            double sum = 0, min = Double.NaN, max = Double.NaN;
            for (int row = 0; row < table.rows.size(); row++) {
                double value = table.number(row, column);
                if (Double.isNaN(value)) continue;
                count++;
                sum += value;
                min = Double.isNaN(min) ? value : Math.min(min, value);
                max = Double.isNaN(max) ? value : Math.max(max, value);
            }
            out.add(new Kpi(table.headers.get(column), count, sum, min, max));
        }
        return out;
    }

    /** 数值的展示：整数不带小数，其余最多两位，千分位分组 */
    public static String format(double value) {
        if (Double.isNaN(value)) return "-";
        if (value == Math.rint(value) && Math.abs(value) < 1e15)
            return String.format(Locale.ROOT, "%,d", (long) value);
        return String.format(Locale.ROOT, "%,.2f", value);
    }
}
