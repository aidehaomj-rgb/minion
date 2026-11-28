package com.minion.core.tools.chart;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** 图表数据：分类列 + 最多 4 个数值序列（缺失值为 null）。解析与校验都是纯函数，方便单测。 */
final class ChartData {
    static final int MAX_ROWS = 2000, MAX_SERIES = 4, MAX_PIE_SLICES = 20, MAX_COLUMNS = 200;
    static final String[] TYPES = {"bar", "line", "pie"};

    final String type, title;
    final List<String> categories, seriesNames;
    /** [序列][分类]，缺失为 null */
    final List<List<Double>> series;
    final int missing;

    private ChartData(String type, String title, List<String> categories, List<String> seriesNames, List<List<Double>> series, int missing) {
        this.type = type; this.title = title; this.categories = categories; this.seriesNames = seriesNames; this.series = series; this.missing = missing;
    }

    int rows() { return categories.size(); }

    /** 自动选型与 T07 的表格图表洞察同一条规则：单序列且 3–8 个分类 → 饼图；≥20 行 → 折线；其余柱状。 */
    static String autoType(int seriesCount, int rows) {
        if (seriesCount == 1 && rows >= 3 && rows <= 8) return "pie";
        return rows >= 20 ? "line" : "bar";
    }

    /** 行对象数组（或其 JSON 文本）：第一个键是分类，其余键里“至少 80% 能当数值”的列是序列；series 可显式指定（逗号分隔）。 */
    static ChartData fromRows(JsonElement data, String type, String title, String seriesSpec) {
        if (data == null || !data.isJsonArray()) throw new IllegalArgumentException("data 须为行对象数组，或用 path 指向 CSV/TSV 文件");
        List<List<String>> table = new ArrayList<List<String>>();
        List<String> header = null;
        int row = 0;
        for (JsonElement element : data.getAsJsonArray()) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("data 的第 " + (row + 1) + " 项不是行对象");
            JsonObject object = element.getAsJsonObject();
            if (header == null) {
                header = new ArrayList<String>();
                for (java.util.Map.Entry<String, JsonElement> e : object.entrySet()) header.add(e.getKey());
                if (header.size() < 2) throw new IllegalArgumentException("至少要有分类列和一个数值列");
                if (header.size() > MAX_COLUMNS) throw new IllegalArgumentException("列数超过 " + MAX_COLUMNS);
                table.add(header);
            }
            List<String> cells = new ArrayList<String>();
            for (String name : header) {
                JsonElement value = object.get(name);
                cells.add(value == null || value.isJsonNull() ? "" : value.isJsonPrimitive() ? value.getAsString() : value.toString());
            }
            table.add(cells);
            row++;
        }
        return fromTable(table, type, title, seriesSpec);
    }

    /** 第一行是表头：第一列是分类，其余同 fromRows。 */
    static ChartData fromTable(List<List<String>> table, String requestedType, String title, String seriesSpec) {
        if (table.size() < 3) throw new IllegalArgumentException("至少要有表头和 2 行数据");
        if (table.size() - 1 > MAX_ROWS) throw new IllegalArgumentException("行数超过 " + MAX_ROWS + "，请先汇总");
        List<String> header = table.get(0);
        int columns = header.size();
        for (List<String> r : table) if (r.size() != columns) throw new IllegalArgumentException("各行列数不一致");
        for (int c = 0; c < columns; c++) header.set(c, header.get(c).trim().isEmpty() ? "列" + (c + 1) : header.get(c).trim());

        // 每列先解析成数值（空值与解析不了的都记为 null，但只有后者才算“不是数值”），再决定哪些列是序列
        List<List<Double>> parsed = new ArrayList<List<Double>>();
        List<Boolean> numeric = new ArrayList<Boolean>();
        for (int c = 1; c < columns; c++) {
            List<Double> values = new ArrayList<Double>();
            boolean usable = true, present = false;
            for (int r = 1; r < table.size(); r++) {
                String cell = table.get(r).get(c);
                Double value = number(cell);
                values.add(value);
                if (value == null) { if (!blank(cell)) usable = false; } else present = true;
            }
            parsed.add(values);
            numeric.add(usable && present);
        }
        List<Integer> chosen = new ArrayList<Integer>();
        if (seriesSpec != null && !seriesSpec.trim().isEmpty()) {
            for (String name : seriesSpec.split("[,，]")) {
                int column = header.indexOf(name.trim());
                if (column < 1) throw new IllegalArgumentException("series 指定的列不存在: " + name.trim());
                if (!chosen.contains(column)) chosen.add(column);
            }
        } else {
            // 空单元格不算“不是数值”：一列里只要没有一个解析不了的非空值，就是数值列
            for (int c = 1; c < columns; c++) if (numeric.get(c - 1)) chosen.add(c);
        }
        if (chosen.isEmpty()) throw new IllegalArgumentException("没有数值列：请检查数据，或用 series 指定数值列名");
        if (chosen.size() > MAX_SERIES) throw new IllegalArgumentException("数值列有 " + chosen.size() + " 个，请用 series 指定最多 " + MAX_SERIES + " 个");

        List<String> categories = new ArrayList<String>(), names = new ArrayList<String>();
        List<List<Double>> series = new ArrayList<List<Double>>();
        int missing = 0;
        for (int r = 1; r < table.size(); r++) {
            String category = table.get(r).get(0).trim();
            categories.add(category.isEmpty() ? "第" + r + "行" : category);
        }
        for (int column : chosen) {
            List<Double> values = parsed.get(column - 1);
            names.add(header.get(column));
            series.add(values);
            for (Double v : values) if (v == null) missing++;
        }
        if (missing == series.size() * categories.size()) throw new IllegalArgumentException("数值列全是空值或非数值");

        String type = requestedType == null || requestedType.trim().isEmpty() ? autoType(series.size(), categories.size())
                : requestedType.trim().toLowerCase(Locale.ROOT);
        if (!Arrays.asList(TYPES).contains(type)) throw new IllegalArgumentException("type 须为 bar / line / pie");
        if ("pie".equals(type)) {
            if (series.size() != 1) throw new IllegalArgumentException("饼图只能画一个序列，请用 series 指定");
            if (categories.size() > MAX_PIE_SLICES) throw new IllegalArgumentException("饼图最多 " + MAX_PIE_SLICES + " 个分类，请先合并小项");
            for (Double v : series.get(0)) if (v != null && v < 0) throw new IllegalArgumentException("饼图不能有负数");
        }
        return new ChartData(type, title == null ? "" : title.trim(), categories, names, series, missing);
    }

    /** 数值单元格：千分位逗号、百分号、货币符号、括号负数都认；空值与占位符（- — null N/A）算缺失。 */
    static Double number(String raw) {
        return blank(raw) ? null : parse(raw.trim());
    }

    /** 空值或占位符：算缺失，但不算“不是数值” */
    static boolean blank(String raw) {
        if (raw == null) return true;
        String s = raw.trim();
        return s.isEmpty() || s.equals("-") || s.equals("—") || s.equalsIgnoreCase("null") || s.equalsIgnoreCase("na") || s.equalsIgnoreCase("n/a");
    }

    private static Double parse(String s) {
        boolean negative = false;
        if (s.startsWith("(") && s.endsWith(")")) { negative = true; s = s.substring(1, s.length() - 1).trim(); }
        s = s.replace(",", "").replace("，", "").replace("¥", "").replace("￥", "").replace("$", "").replace("%", "").replace(" ", "");
        if (s.isEmpty()) return null;
        try {
            double value = Double.parseDouble(s);
            if (Double.isNaN(value) || Double.isInfinite(value)) return null;
            return negative ? -value : value;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /** CSV/TSV 的一行（支持双引号包裹与 "" 转义）。 */
    static List<String> splitLine(String line, char delimiter) {
        List<String> out = new ArrayList<String>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"') { if (i + 1 < line.length() && line.charAt(i + 1) == '"') { cell.append('"'); i++; } else quoted = false; }
                else cell.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == delimiter) { out.add(cell.toString()); cell.setLength(0); }
            else cell.append(ch);
        }
        out.add(cell.toString());
        return out;
    }
}
