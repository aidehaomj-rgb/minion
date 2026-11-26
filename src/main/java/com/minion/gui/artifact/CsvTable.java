package com.minion.gui.artifact;

import java.util.ArrayList;
import java.util.List;

/**
 * CSV/TSV 文本 → 表格（路线图 T07）：自动识别分隔符（逗号 / 分号 / 制表符），支持带引号的字段、
 * 字段内换行与两个双引号转义；与 XLSX 预览用同一种表结构、同样的 200 行 × 30 列上限。纯函数。
 */
public final class CsvTable {
    /** 解析时最多取这么多行、这么多列（同 XlsxPreview） */
    public static final int MAX_ROWS = XlsxPreview.MAX_ROWS;
    public static final int MAX_COLUMNS = XlsxPreview.MAX_COLUMNS;
    /** 判定“够不够格当表格”时只读开头这么多字符 */
    static final int PROBE_CHARS = 64 * 1024;

    private CsvTable() { }

    /** 解析成一张表；解析不出任何内容时返回 null */
    public static XlsxPreview.Sheet parse(String text, String name) {
        Parsed parsed = parseRows(text);
        return parsed.rows.isEmpty() ? null : new XlsxPreview.Sheet(name, parsed.rows, parsed.truncated);
    }

    /** 解析成表格与图表视图（与 XLSX 预览相同的三态视图）；解析不出内容时返回 null */
    public static WorkbookPreviewView view(String text, String name) {
        XlsxPreview.Sheet sheet = parse(text, name);
        return sheet == null ? null : new WorkbookPreviewView(java.util.Collections.singletonList(sheet));
    }

    /** 够不够格当表格看：至少 2 行、2 列，并且至少有一列是数值（图表用得上） */
    /** 只看开头一段（64K 字符）：这个判定在切换视图时同步执行，不跟着文件大小变慢 */
    public static boolean looksTabular(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        Parsed parsed = parseRows(text.length() > PROBE_CHARS ? text.substring(0, PROBE_CHARS) : text);
        if (parsed.rows.size() < 2) return false;
        int width = 0;
        for (List<String> row : parsed.rows) width = Math.max(width, row.size());
        return width >= 2 && !ChartInsight.detect("表", parsed.rows).numericColumns.isEmpty();
    }

    static final class Parsed {
        final List<List<String>> rows;
        final boolean truncated;
        Parsed(List<List<String>> rows, boolean truncated) { this.rows = rows; this.truncated = truncated; }
    }

    /** 切分并裁到上限：最多 MAX_ROWS 行、每行 MAX_COLUMNS 列 */
    static Parsed parseRows(String text) {
        String body = text.startsWith("\uFEFF") ? text.substring(1) : text;
        List<List<String>> all = split(body, detectSeparator(body));
        boolean truncated = all.size() > MAX_ROWS;
        List<List<String>> rows = new ArrayList<List<String>>();
        for (List<String> row : all) {
            if (rows.size() >= MAX_ROWS) break;
            rows.add(row.size() > MAX_COLUMNS ? new ArrayList<String>(row.subList(0, MAX_COLUMNS)) : row);
        }
        return new Parsed(rows, truncated);
    }

    /** 取第一行里引号之外出现最多的那个分隔符；都没有就用逗号 */
    static char detectSeparator(String text) {
        int end = text.indexOf('\n');
        String line = end < 0 ? text : text.substring(0, end);
        char best = ',';
        int bestCount = 0;
        for (char candidate : new char[] {',', ';', '\t'}) {
            int count = 0;
            boolean quoted = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '"') quoted = !quoted;
                else if (c == candidate && !quoted) count++;
            }
            if (count > bestCount) { best = candidate; bestCount = count; }
        }
        return best;
    }

    /** 按带引号的 CSV 规则逐字符切分；整行都是空白或空字段的行不算数据 */
    static List<List<String>> split(String text, char separator) {
        List<List<String>> rows = new ArrayList<List<String>>();
        List<String> row = new ArrayList<String>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false, content = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                    else inQuotes = false;
                } else { cell.append(c); content = true; }
                continue;
            }
            if (c == '"' && cell.length() == 0) { inQuotes = true; continue; }
            if (c == separator) { row.add(cell.toString()); cell.setLength(0); continue; }
            if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                if (content) rows.add(row);
                row = new ArrayList<String>();
                cell.setLength(0);
                content = false;
                continue;
            }
            cell.append(c);
            if (!Character.isWhitespace(c)) content = true;
        }
        row.add(cell.toString());
        if (content) rows.add(row);
        return rows;
    }
}
