package com.minion.core.tools.dev;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.TableFacts;
import com.minion.core.tools.db.SqlGuard;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * P1-C 数据交付双核验：独立 SQL 聚合 / 预计算真值 + 生成 DOCX/PPTX/XLSX 产物解析核对。
 * 不轻信模型自报数字；行数、小计、总计独立计算（BigDecimal 精确求和），并显式区分边界状态码。
 *
 * <p>状态判定优先级（高 → 低）：
 * PREREQUISITE_MISSING → MISSING_COLUMN（含报告缺列/缺关键项/缺目标单元格）与 INVALID_NUMERIC_VALUE
 * → EMPTY_TABLE → PLACEHOLDER_PRESENT → FORMULA_NOT_CACHED → ARTIFACT_UNREADABLE / MISMATCH → VERIFIED。
 * 只有 VERIFIED 返回 verified=true；其余状态 verified 一律为 false，误报完成 0。
 */
public final class DataDeliveryVerifier {

    public enum Status {
        VERIFIED,
        MISMATCH,
        EMPTY_TABLE,
        MISSING_COLUMN,
        PLACEHOLDER_PRESENT,
        FORMULA_NOT_CACHED,
        PREREQUISITE_MISSING,
        INVALID_NUMERIC_VALUE,
        ARTIFACT_UNREADABLE
    }

    private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final List<String> DEFAULT_PLACEHOLDERS = Arrays.asList(
            "待填", "待补充", "待定", "TODO", "TBD", "PLACEHOLDER");

    /** 核验参数。 */
    public static final class Spec {
        /** docx / xlsx / pptx / text */
        public String artifactKind = "docx";
        public String sheetName = "";
        /** 必须存在于源数据表头的列；checkReportHeaders=true 时也必须在报告表头出现。 */
        public List<String> requiredColumns = new ArrayList<String>();
        public boolean checkReportHeaders = false;
        public String rowCountLabel = "行数";
        public String totalLabel = "总计";
        /** 要求报告包含各分组小计（默认 true）。 */
        public boolean requireSubtotalsInReport = true;
        /** 小数舍入容差（默认 0.01，覆盖两位小数四舍五入；精确核对可设为 BigDecimal.ZERO）。 */
        public BigDecimal tolerance = new BigDecimal("0.01");
        public List<String> placeholders = new ArrayList<String>(DEFAULT_PLACEHOLDERS);
        /** XLSX 目标单元格地址映射：键为 "rowCount"、"total"、"subtotal:<组名>"，值为如 "B2"、"B6"。 */
        public Map<String, String> xlsxCells = new LinkedHashMap<String, String>();
        /** 外部环境前置条件缺失原因（如 Python pandas/openpyxl 缺失）；非 null 时直接返回 PREREQUISITE_MISSING。 */
        public String prerequisiteMissing;
    }

    /** 独立真值（来源：CSV 预计算、JDBC 独立 SQL 聚合或显式行预计算）。 */
    public static final class Truth {
        public List<String> headers = new ArrayList<String>();
        public long rowCount;
        public BigDecimal total;
        public Map<String, BigDecimal> subtotals = new TreeMap<String, BigDecimal>();
        public String valueColumn;
        public String groupColumn;
        public List<String> invalidNumericCells = new ArrayList<String>();
        public String truthSource;
        public String sourceEncoding;
        public List<String> truthSql = new ArrayList<String>();
    }

    /** 核验报告。 */
    public static final class Report {
        public Status status;
        public boolean verified;
        public boolean prerequisiteMet = true;
        public long truthRowCount;
        public Long reportedRowCount;
        public String expectedTotal;
        public String reportedTotal;
        public Map<String, String> expectedSubtotals = new TreeMap<String, String>();
        public Map<String, String> reportedSubtotals = new TreeMap<String, String>();
        public List<String> missingColumns = new ArrayList<String>();
        public List<String> differences = new ArrayList<String>();
        public List<String> matchedPlaceholders = new ArrayList<String>();
        public List<String> uncachedFormulas = new ArrayList<String>();
        public List<String> truthSql = new ArrayList<String>();
        public String truthSource, sourceEncoding, detail;
        public String officeVerifierStatus;

        public String code() { return status.name(); }
        /** 误报完成口径：非 VERIFIED 却判 verified=true 记一次；正确实现恒为 0。 */
        public boolean falseCompletion() { return status != Status.VERIFIED && verified; }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("status", code());
            o.addProperty("verified", verified);
            o.addProperty("prerequisiteMet", prerequisiteMet);
            o.addProperty("truthRowCount", truthRowCount);
            if (reportedRowCount != null) o.addProperty("reportedRowCount", reportedRowCount);
            o.addProperty("expectedTotal", expectedTotal);
            o.addProperty("reportedTotal", reportedTotal);
            o.add("expectedSubtotals", mapJson(expectedSubtotals));
            o.add("reportedSubtotals", mapJson(reportedSubtotals));
            o.add("missingColumns", stringJson(missingColumns));
            o.add("differences", stringJson(differences));
            o.add("matchedPlaceholders", stringJson(matchedPlaceholders));
            o.add("uncachedFormulas", stringJson(uncachedFormulas));
            o.add("truthSql", stringJson(truthSql));
            o.addProperty("truthSource", truthSource);
            o.addProperty("sourceEncoding", sourceEncoding);
            o.addProperty("officeVerifierStatus", officeVerifierStatus);
            o.addProperty("detail", detail);
            return o;
        }

        private static JsonObject mapJson(Map<String, String> m) {
            JsonObject o = new JsonObject();
            for (Map.Entry<String, String> e : m.entrySet()) o.addProperty(e.getKey(), e.getValue());
            return o;
        }
        private static JsonArray stringJson(List<String> list) {
            JsonArray a = new JsonArray();
            for (String s : list) a.add(s);
            return a;
        }
    }

    private DataDeliveryVerifier() { }

    // ==================== 独立真值构建 ====================

    /** 从 CSV（自动识别 UTF-8 BOM / UTF-8 / GBK(GB18030)）用 BigDecimal 独立计算行数、总计、分组小计。 */
    public static Truth truthFromCsv(Path csvPath, String valueColumn, String groupColumn) throws Exception {
        TableFacts facts = TableFacts.read(csvPath, "");
        String encoding = detectCsvEncoding(Files.readAllBytes(csvPath));
        Truth t = truthFromRows(facts.headers, facts.rows, valueColumn, groupColumn, "CSV", encoding);
        return t;
    }

    /** 从已加载的行预计算独立真值（纯 BigDecimal 精确十进制运算，负数与舍入安全）。 */
    public static Truth truthFromRows(List<String> headers, List<List<String>> rows,
                                      String valueColumn, String groupColumn, String sourceLabel,
                                      String sourceEncoding) {
        Truth t = new Truth();
        t.headers = headers == null ? new ArrayList<String>() : new ArrayList<String>(headers);
        t.valueColumn = emptyToNull(valueColumn);
        t.groupColumn = emptyToNull(groupColumn);
        t.truthSource = sourceLabel == null ? "PRECOMPUTED" : sourceLabel;
        t.sourceEncoding = sourceEncoding;
        List<List<String>> safeRows = rows == null ? Collections.<List<String>>emptyList() : rows;
        t.rowCount = safeRows.size();

        int valueIdx = t.valueColumn == null ? -1 : t.headers.indexOf(t.valueColumn);
        int groupIdx = t.groupColumn == null ? -1 : t.headers.indexOf(t.groupColumn);
        BigDecimal sum = BigDecimal.ZERO;
        Map<String, BigDecimal> subs = new TreeMap<String, BigDecimal>();
        if (valueIdx >= 0) {
            for (int r = 0; r < safeRows.size(); r++) {
                List<String> row = safeRows.get(r);
                String raw = valueIdx < row.size() ? row.get(valueIdx) : "";
                BigDecimal val = parseNumber(raw);
                if (val == null) {
                    t.invalidNumericCells.add("第" + (r + 1) + "行[" + t.valueColumn + "]=" + String.valueOf(raw));
                } else {
                    sum = sum.add(val);
                    if (groupIdx >= 0 && groupIdx < row.size()) {
                        String key = row.get(groupIdx);
                        BigDecimal prior = subs.get(key);
                        subs.put(key, prior == null ? val : prior.add(val));
                    }
                }
            }
            t.total = sum;
        }
        t.subtotals = subs;
        return t;
    }

    /** JDBC 数值列非数值文本的流式抽样行数上限；NULL 行不受此限（由聚合 SQL 直接数出）。 */
    static final int DIRTY_SAMPLE_ROWS = 2000;
    /** 抽样里最多记几条脏值样例（够定位问题即可，不为脏表堆清单）。 */
    private static final int DIRTY_SAMPLE_EXAMPLES = 5;

    /**
     * 经 JDBC 执行独立只读聚合 SQL（COUNT(*) / SUM(...) / GROUP BY）计算真值。
     * 每条 SQL 先过 {@link SqlGuard#check(String)}；连接不是只读时先置只读，结束时恢复调用方原来的状态
     * （本来就只读的连接不动）。{@link Truth#truthSql} 只记实际执行过的 SQL。
     * 表名/列名仅允许字母数字、下划线、点或双引号包围的标识符，防止拼接注入。
     * 数值列脏值不在客户端拉全表：NULL 行数由聚合 SQL 的 COUNT(数值列) 数出，
     * 非数值文本只对前 {@link #DIRTY_SAMPLE_ROWS} 行流式抽样。
     */
    public static Truth truthFromJdbcAggregate(Connection connection, String tableName,
                                               String valueColumn, String groupColumn) throws Exception {
        if (connection == null) throw new IllegalArgumentException("connection 不能为空");
        String table = safeIdentifier(tableName);
        String value = emptyToNull(valueColumn) == null ? null : safeIdentifier(valueColumn);
        String group = emptyToNull(groupColumn) == null ? null : safeIdentifier(groupColumn);
        if (value == null && group != null) throw new IllegalArgumentException("有分组小计必须指定数值列");

        final Truth t = new Truth();
        t.valueColumn = value; t.groupColumn = group;
        t.truthSource = "JDBC_SQL"; t.sourceEncoding = "JDBC";
        String mainSql = value != null
                ? "SELECT COUNT(*) AS minion_row_count, SUM(" + value + ") AS minion_total, COUNT(" + value + ") AS minion_non_null FROM " + table
                : "SELECT COUNT(*) AS minion_row_count FROM " + table;

        Boolean oldReadOnly = null;
        boolean markedReadOnly = false;
        Throwable primary = null;
        try {
            try { oldReadOnly = connection.isReadOnly(); } catch (SQLException ignored) { }
            if (!Boolean.TRUE.equals(oldReadOnly)) {
                try { connection.setReadOnly(true); markedReadOnly = true; } catch (SQLException ignored) { }
            }

            runSelect(connection, t, mainSql, 1, new ResultSetWork() {
                @Override public void use(ResultSet rs) throws SQLException {
                    if (!rs.next()) return;
                    t.rowCount = rs.getLong(1);
                    if (value == null) return;
                    BigDecimal sum = rs.getBigDecimal(2);
                    t.total = sum == null ? BigDecimal.ZERO : sum;
                    long nonNull = rs.getLong(3);
                    if (rs.wasNull()) nonNull = 0;
                    if (nonNull != t.rowCount)
                        t.invalidNumericCells.add("JDBC 数值列 " + value + " 含 NULL: " + (t.rowCount - nonNull) + " 行");
                }
            });
            if (group != null) {
                String subSql = "SELECT " + group + ", COUNT(*) AS minion_group_rows, SUM(" + value + ") AS minion_subtotal FROM "
                        + table + " GROUP BY " + group + " ORDER BY " + group;
                runSelect(connection, t, subSql, 0, new ResultSetWork() {
                    @Override public void use(ResultSet rs) throws SQLException {
                        while (rs.next()) {
                            Object keyObj = rs.getObject(1);
                            String key = keyObj == null ? "" : String.valueOf(keyObj);
                            BigDecimal sub = rs.getBigDecimal(3);
                            t.subtotals.put(key, sub == null ? BigDecimal.ZERO : sub);
                        }
                    }
                });
            }
            runSelect(connection, t, "SELECT * FROM " + table, 1, new ResultSetWork() {
                @Override public void use(ResultSet rs) throws SQLException {
                    ResultSetMetaData md = rs.getMetaData();
                    for (int i = 1; i <= md.getColumnCount(); i++) t.headers.add(md.getColumnLabel(i));
                }
            });
            if (value != null) {
                runSelect(connection, t, "SELECT " + value + " FROM " + table, DIRTY_SAMPLE_ROWS, new ResultSetWork() {
                    @Override public void use(ResultSet rs) throws SQLException {
                        try { rs.setFetchSize(Math.max(1, DIRTY_SAMPLE_ROWS / 20)); } catch (SQLException ignored) { }
                        int seen = 0, dirty = 0;
                        while (seen < DIRTY_SAMPLE_ROWS && dirty < DIRTY_SAMPLE_EXAMPLES && rs.next()) {
                            seen++;
                            Object raw = rs.getObject(1);
                            if (parseNumber(raw == null ? null : String.valueOf(raw)) != null) continue;
                            dirty++;
                            t.invalidNumericCells.add("JDBC 数值列 " + value + " 第 " + seen + " 行含 NULL/非数值: " + raw);
                        }
                    }
                });
            }
            return t;
        } catch (Throwable failed) {
            primary = failed;
            throw failed;
        } finally {
            if (markedReadOnly && oldReadOnly != null) {
                try { connection.setReadOnly(oldReadOnly); }
                catch (SQLException restoreFailed) {
                    if (primary == null) throw restoreFailed;
                    primary.addSuppressed(restoreFailed);
                }
            }
        }
    }

    private interface ResultSetWork { void use(ResultSet rs) throws SQLException; }

    /** 执行一条已过只读守卫的 SELECT，并把实际执行的 SQL 记进 truthSql。 */
    private static void runSelect(Connection connection, Truth t, String sql, int maxRows, ResultSetWork work)
            throws SQLException {
        Statement st = openCheckedSelect(connection, sql, maxRows);
        t.truthSql.add(sql);
        try {
            try (ResultSet rs = st.executeQuery(sql)) { work.use(rs); }
        } finally {
            try { st.close(); } catch (SQLException ignored) { }
        }
    }

    private static Statement openCheckedSelect(Connection connection, String sql, int maxRows) throws SQLException {
        String rejection = SqlGuard.check(sql);
        if (rejection != null) throw new SQLException("SQL 未通过只读守卫: " + rejection);
        Statement st = connection.createStatement();
        try { st.setQueryTimeout(60); } catch (SQLException ignored) { }
        if (maxRows > 0) try { st.setMaxRows(maxRows); } catch (SQLException ignored) { }
        return st;
    }

    private static String safeIdentifier(String raw) {
        if (raw == null) throw new IllegalArgumentException("标识符为空");
        String v = raw.trim();
        if (v.matches("[\\p{L}_][\\p{L}\\p{N}_]*(\\.[\\p{L}_][\\p{L}\\p{N}_]*)*")) return v;
        if (v.matches("\"[^\"]{1,64}\"")) return v;
        throw new IllegalArgumentException("非法标识符（只允许字母数字下划线点或双引号标识符）: " + raw);
    }

    private static BigDecimal parseNumber(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replace(",", "").replace("¥", "");
        if (s.startsWith("+")) s = s.substring(1);
        if (!s.matches("-?\\d+(?:\\.\\d+)?")) return null;
        try { return new BigDecimal(s); } catch (NumberFormatException e) { return null; }
    }

    // ==================== 模型入口的核验规格与回执 ====================

    /** 核验规格写法（ArtifactVerification action=data 的 expectedText）。 */
    public static final String SPEC_USAGE = "expectedText 须给出数据核验规格：期望值形式「行数=4;总计=161;华东=121;华南=40」"
            + "（分组写组名，报告里须有「组名小计」行），或独立真值形式「csv:源表.csv,数值列[,分组列]」；可加「sheet=工作表名」。";

    /**
     * 把模型入口的规格文本变成独立真值：调用方给的行数 / 总计 / 分组小计期望值，或从源 CSV 现算。
     * 规格缺失或写不准时抛参数异常并带上写法说明，不退化成「只看文件在不在」。
     *
     * @param resolveSource 把 CSV 路径解析成可读文件（工作区边界由调用方在这里校验）
     */
    public static Truth truthFromSpec(String spec, java.util.function.Function<String, Path> resolveSource) throws Exception {
        if (spec == null || spec.trim().isEmpty()) throw new IllegalArgumentException(SPEC_USAGE);
        String text = spec.trim();
        if (text.regionMatches(true, 0, "csv:", 0, 4)) {
            String[] parts = text.substring(4).replaceAll("[;；\\s]+$", "").split("[,，]", -1);
            if (parts.length < 2 || parts[0].trim().isEmpty() || parts[1].trim().isEmpty())
                throw new IllegalArgumentException(SPEC_USAGE);
            return truthFromCsv(resolveSource.apply(parts[0].trim()), parts[1].trim(),
                    parts.length > 2 && !parts[2].trim().isEmpty() ? parts[2].trim() : null);
        }
        Truth t = new Truth();
        t.truthSource = "EXPECTATION";
        boolean rows = false;
        for (String token : text.split("[;；\n]")) {
            String item = token.trim();
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1)
                throw new IllegalArgumentException("规格项须为「标签=数值」: " + item + "。" + SPEC_USAGE);
            String label = item.substring(0, eq).trim();
            BigDecimal value = parseNumber(item.substring(eq + 1).trim());
            if (value == null) throw new IllegalArgumentException("规格值须是数字: " + item + "。" + SPEC_USAGE);
            if ("行数".equals(label) || "总行数".equals(label) || "rows".equalsIgnoreCase(label)) {
                if (value.stripTrailingZeros().scale() > 0) throw new IllegalArgumentException("行数须是整数: " + item);
                t.rowCount = value.longValue();
                rows = true;
            } else if ("总计".equals(label) || "合计".equals(label) || "total".equalsIgnoreCase(label)) {
                t.total = value;
            } else {
                if (t.subtotals.containsKey(label)) throw new IllegalArgumentException("规格里分组重复: " + label);
                t.subtotals.put(label, value);
            }
        }
        if (!rows) throw new IllegalArgumentException("规格须给出行数（行数=N）。" + SPEC_USAGE);
        return t;
    }

    /** 工具回执里的数据核验结果。 */
    public static final class DataCheck {
        public String status, path, sha256;
        public boolean verified() { return "VERIFIED".equals(status); }
    }

    /** 从 ArtifactVerification 的 action=data 回执取数据核验结果；不是这种回执或读不出时返回 null。 */
    public static DataCheck dataCheckOf(String tool, String args, String output) {
        if (!"ArtifactVerification".equals(tool) || args == null || output == null) return null;
        try {
            JsonObject call = new JsonParser().parseString(args).getAsJsonObject();
            if (!call.has("action") || !call.get("action").isJsonPrimitive()
                    || !"data".equals(call.get("action").getAsString())) return null;
            JsonObject facts = new JsonParser().parseString(output).getAsJsonObject().getAsJsonObject("facts");
            JsonObject data = facts == null ? null : facts.getAsJsonObject("data");
            if (data == null || !data.has("status") || !data.get("status").isJsonPrimitive()) return null;
            DataCheck out = new DataCheck();
            out.status = data.get("status").getAsString();
            out.path = primitive(facts, "path");
            out.sha256 = primitive(facts, "sha256");
            return out;
        } catch (RuntimeException unreadable) { return null; }
    }

    private static String primitive(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    // ==================== 产物核验 ====================

    public static Report verifyArtifact(Truth truth, Path artifact, Spec spec) {
        Report r = new Report();
        Spec cfg = spec == null ? new Spec() : spec;
        r.truthRowCount = truth.rowCount;
        r.truthSource = truth.truthSource;
        r.sourceEncoding = truth.sourceEncoding;
        r.truthSql = new ArrayList<String>(truth.truthSql);
        r.expectedTotal = decimalText(truth.total);
        for (Map.Entry<String, BigDecimal> e : truth.subtotals.entrySet())
            r.expectedSubtotals.put(e.getKey(), decimalText(e.getValue()));

        // 1. 外部环境前置条件单列：不进入数字比对，不算应用误判也不算通过
        if (cfg.prerequisiteMissing != null && !cfg.prerequisiteMissing.trim().isEmpty()) {
            r.status = Status.PREREQUISITE_MISSING;
            r.prerequisiteMet = false;
            r.verified = false;
            r.detail = cfg.prerequisiteMissing;
            return r;
        }

        // 2. 源必需列与源数值列脏值
        if (truth.valueColumn != null && !truth.headers.contains(truth.valueColumn))
            missing(r, "源缺少数值列: " + truth.valueColumn);
        if (truth.groupColumn != null && !truth.headers.contains(truth.groupColumn))
            missing(r, "源缺少分组列: " + truth.groupColumn);
        for (String col : cfg.requiredColumns) if (!truth.headers.contains(col)) missing(r, "源缺少必需列: " + col);
        if (!r.missingColumns.isEmpty()) {
            r.status = Status.MISSING_COLUMN; r.detail = "必需列缺失"; return finish(r);
        }
        if (!truth.invalidNumericCells.isEmpty()) {
            r.status = Status.INVALID_NUMERIC_VALUE;
            r.differences.addAll(truth.invalidNumericCells);
            r.detail = "源数值列包含非数值或空值，不能包装成已验证"; return finish(r);
        }

        if (artifact == null || !Files.isRegularFile(artifact)) {
            r.status = Status.ARTIFACT_UNREADABLE; r.detail = "产物文件不存在"; return finish(r);
        }

        try {
            String kind = cfg.artifactKind == null ? "docx" : cfg.artifactKind.toLowerCase(Locale.ROOT);
            String reportText;
            List<String> headerCells = new ArrayList<String>();
            Map<String, CellReading> targetCells = new LinkedHashMap<String, CellReading>();
            List<String> conflicts = new ArrayList<String>();

            if ("xlsx".equals(kind)) {
                TableFacts sheet = TableFacts.read(artifact, cfg.sheetName);
                headerCells.addAll(sheet.headers);
                StringBuilder text = new StringBuilder();
                for (String h : sheet.headers) appendText(text, h);
                for (List<String> row : sheet.rows) for (String cell : row) appendText(text, cell);
                reportText = text.toString();

                final Map<String, String> explicit = cfg.xlsxCells == null
                        ? Collections.<String, String>emptyMap() : cfg.xlsxCells;
                List<String> requested = new ArrayList<String>();
                for (String key : lookupKeys(truth)) {
                    String address = explicit.get(key);
                    if (address == null) continue;
                    if (address.matches("[A-Z]{1,3}[1-9][0-9]{0,6}")) requested.add(key);
                    else missing(r, "XLSX " + key + " 单元格地址非法: " + address + "（须形如 B2）");
                }
                if (!requested.isEmpty()) {
                    String sheetName = cfg.sheetName == null || cfg.sheetName.isEmpty()
                            ? firstSheetName(artifact) : cfg.sheetName;
                    JsonObject checksArgs = new JsonObject();
                    JsonArray officeChecks = new JsonArray();
                    List<String> orderedKeys = new ArrayList<String>();
                    for (String key : requested) {
                        String address = explicit.get(key);
                        if (address == null || !address.matches("[A-Z]{1,3}[1-9][0-9]{0,6}")) continue;
                        JsonObject c = new JsonObject();
                        c.addProperty("sheet", sheetName); c.addProperty("cell", address);
                        c.addProperty("expectedValue", "");
                        officeChecks.add(c); orderedKeys.add(key);
                    }
                    checksArgs.add("officeChecks", officeChecks);
                    JsonObject ov = OfficeArtifactVerifier.verify(artifact, "xlsx", checksArgs);
                    JsonArray results = ov.getAsJsonArray("assertions");
                    JsonArray confirmChecks = new JsonArray();
                    for (int i = 0; i < results.size() && i < orderedKeys.size(); i++) {
                        JsonObject item = results.get(i).getAsJsonObject();
                        String key = orderedKeys.get(i);
                        CellReading cr = new CellReading();
                        cr.value = item.get("value").getAsString();
                        cr.formulaCache = item.get("formulaCache").getAsString();
                        cr.missingCell = "missing".equals(item.get("valueType").getAsString());
                        targetCells.put(key, cr);
                        if (!cr.missingCell) {
                            JsonObject confirm = new JsonObject();
                            confirm.addProperty("sheet", item.get("sheet").getAsString());
                            confirm.addProperty("cell", item.get("cell").getAsString());
                            confirm.addProperty("expectedValue", cr.value);
                            confirmChecks.add(confirm);
                        }
                    }
                    if (confirmChecks.size() > 0) {
                        JsonObject confirmArgs = new JsonObject();
                        confirmArgs.add("officeChecks", confirmChecks);
                        r.officeVerifierStatus = OfficeArtifactVerifier.verify(artifact, "xlsx", confirmArgs)
                                .get("status").getAsString();
                    } else {
                        r.officeVerifierStatus = ov.get("status").getAsString();
                    }
                }
                // 没给单元格映射的项：按工作表内「标签单元格 | 数字单元格」行定位
                LabelIndex sheetLabels = LabelIndex.ofRows(sheet.headers, sheet.rows);
                for (String key : lookupKeys(truth)) {
                    if (explicit.get(key) != null) continue;
                    LabelReading lr = sheetLabels.read(labelsFor(key, cfg));
                    if (lr.conflict != null) conflicts.add(lr.conflict);
                    if (lr.value != null) {
                        CellReading cr = new CellReading();
                        cr.value = lr.value.toPlainString(); cr.formulaCache = "";
                        targetCells.put(key, cr);
                    }
                }
            } else if ("docx".equals(kind)) {
                StringBuilder text = new StringBuilder();
                List<String> firstRow = docxTextAndFirstRow(artifact, text);
                headerCells = firstRow;
                reportText = text.toString();
                JsonObject checksArgs = new JsonObject();
                JsonArray officeChecks = new JsonArray();
                // 复用 OfficeArtifactVerifier 的正文断言通道核对总计文本存在性（交叉佐证）
                if (truth.total != null) {
                    JsonObject c = new JsonObject(); c.addProperty("expectedText", plainDecimal(truth.total));
                    officeChecks.add(c);
                }
                if (officeChecks.size() == 0) { JsonObject c = new JsonObject(); c.addProperty("expectedText", String.valueOf(truth.rowCount)); officeChecks.add(c); }
                checksArgs.add("officeChecks", officeChecks);
                try {
                    JsonObject ov = OfficeArtifactVerifier.verify(artifact, "docx", checksArgs);
                    r.officeVerifierStatus = ov.get("status").getAsString();
                } catch (Exception crossErr) {
                    r.officeVerifierStatus = "cross_check_error:" + crossErr.getClass().getSimpleName();
                }
            } else if ("pptx".equals(kind)) {
                reportText = pptxText(artifact);
            } else {
                reportText = new String(Files.readAllBytes(artifact), StandardCharsets.UTF_8);
            }

            // 3. 报告缺列检查（表头列缺失或必需目标单元格/标签缺失在下方判 MISSING_COLUMN）
            if (cfg.checkReportHeaders) {
                for (String col : cfg.requiredColumns) {
                    boolean found = "xlsx".equals(kind) || "docx".equals(kind) ? headerCells.contains(col) : reportText.contains(col);
                    if (!found) missing(r, "报告缺少必需列: " + col);
                }
            }

            if (!"xlsx".equals(kind)) {
                LabelIndex reportLabels = LabelIndex.of(reportText);
                LabelReading rc = reportLabels.read(cfg.rowCountLabel, "总行数");
                if (rc.conflict != null) conflicts.add(rc.conflict);
                if (rc.value != null) r.reportedRowCount = Long.valueOf(rc.value.longValue());
                if (truth.valueColumn != null || truth.total != null) {
                    LabelReading tot = reportLabels.read(cfg.totalLabel, "合计");
                    if (tot.conflict != null) conflicts.add(tot.conflict);
                    r.reportedTotal = decimalText(tot.value);
                }
                for (String group : truth.subtotals.keySet()) {
                    LabelReading sub = reportLabels.read(subtotalLabels(group));
                    if (sub.conflict != null) conflicts.add(sub.conflict);
                    r.reportedSubtotals.put(group, decimalText(sub.value));
                }
            } else {
                CellReading rc = targetCells.get("rowCount");
                if (rc != null) {
                    if (rc.missingCell) missing(r, "XLSX 缺少行数目标单元格: " + cfg.xlsxCells.get("rowCount"));
                    else { BigDecimal n = parseNumber(rc.value); r.reportedRowCount = n == null ? null : n.longValue(); }
                }
                CellReading tot = targetCells.get("total");
                if (tot != null) {
                    if (tot.missingCell) missing(r, "XLSX 缺少总计目标单元格: " + cfg.xlsxCells.get("total"));
                    else { BigDecimal n = parseNumber(tot.value); r.reportedTotal = decimalText(n); }
                }
                for (String group : truth.subtotals.keySet()) {
                    CellReading sub = targetCells.get("subtotal:" + group);
                    if (sub != null) {
                        if (sub.missingCell) missing(r, "XLSX 缺少分组 [" + group + "] 小计单元格");
                        else { BigDecimal n = parseNumber(sub.value); r.reportedSubtotals.put(group, decimalText(n)); }
                    }
                }
            }

            if (!r.missingColumns.isEmpty()) {
                r.status = Status.MISSING_COLUMN; r.detail = "报告缺少必需列或目标单元格"; return finish(r);
            }

            // 4. 空表边界：0 行绝不包装成「已验证通过」
            if (truth.rowCount == 0) {
                r.status = Status.EMPTY_TABLE; r.detail = "源数据为 0 行（空表），不作已验证通过"; return finish(r);
            }

            // 5. 占位文本（优先于缺失数字判定：如「总计: 待填」明确归占位文本）
            String lowerText = reportText.toLowerCase(Locale.ROOT);
            for (String ph : cfg.placeholders) {
                if (ph != null && !ph.isEmpty() && lowerText.contains(ph.toLowerCase(Locale.ROOT)))
                    r.matchedPlaceholders.add(ph);
            }
            if (!r.matchedPlaceholders.isEmpty()) {
                r.status = Status.PLACEHOLDER_PRESENT; r.detail = "报告包含未填占位文本"; return finish(r);
            }

            // 6. 公式未缓存（整簿任一公式单元格缺 <v> 或目标公式单元格 formulaCache=missing）
            List<String> uncached = findUncachedFormulas(artifact, "xlsx".equals(kind));
            for (Map.Entry<String, CellReading> e : targetCells.entrySet())
                if ("missing".equals(e.getValue().formulaCache)) uncached.add("target:" + e.getKey());
            if (!uncached.isEmpty()) {
                r.uncachedFormulas.addAll(uncached);
                r.status = Status.FORMULA_NOT_CACHED; r.detail = "工作簿公式无缓存计算值，不能视为已核验"; return finish(r);
            }

            // 6b. 报告缺行数/总计/小计数字 → 文档缺列/缺关键项，误报完成 0
            String how = "xlsx".equals(kind)
                    ? "；须有「标签 | 数字」行，或用 xlsxCells 指定单元格（如 rowCount=B1、total=B2、subtotal:<组名>=B3）"
                    : "；须是「标签: 数字」整行或「标签 | 数字」表格行";
            if (r.reportedRowCount == null)
                missing(r, "报告未找到行数数字（标签 " + cfg.rowCountLabel + " 或 总行数" + how + "）");
            if ((truth.valueColumn != null || truth.total != null) && r.reportedTotal == null)
                missing(r, "报告未找到总计数字（标签 " + cfg.totalLabel + " 或 合计" + how + "）");
            if (cfg.requireSubtotalsInReport && !truth.subtotals.isEmpty()) {
                for (Map.Entry<String, String> e : r.reportedSubtotals.entrySet())
                    if (e.getValue() == null) missing(r, "报告缺少分组 [" + e.getKey() + "] 小计数字（标签须是 " + e.getKey()
                            + "小计 等完整组合标签，不认裸分组名" + how + "）");
            }
            if (!r.missingColumns.isEmpty()) {
                r.status = Status.MISSING_COLUMN; r.detail = "报告缺少必需列或关键汇总数字"; return finish(r);
            }

            // 7. 同名标签多处出现且数值不一致：判不一致，不取首个
            if (!conflicts.isEmpty()) {
                r.differences.addAll(conflicts);
                r.status = Status.MISMATCH; r.detail = "报告同名标签多处数值不一致"; return finish(r);
            }

            // 8. 核心数字比对（行数、总计、分组小计）
            BigDecimal tol = cfg.tolerance == null ? BigDecimal.ZERO : cfg.tolerance;
            if (truth.rowCount != r.reportedRowCount.longValue()) {
                r.differences.add("行数: 期望 " + truth.rowCount + " 实际 " + r.reportedRowCount
                        + " 差异 " + (r.reportedRowCount - truth.rowCount));
            }
            if (truth.total != null && r.reportedTotal != null) {
                BigDecimal reported = new BigDecimal(r.reportedTotal);
                if (reported.subtract(truth.total).abs().compareTo(tol) > 0) {
                    r.differences.add("总计: 期望 " + decimalText(truth.total) + " 实际 " + r.reportedTotal
                            + " 差异 " + decimalText(reported.subtract(truth.total)));
                }
            }
            for (Map.Entry<String, String> e : r.reportedSubtotals.entrySet()) {
                BigDecimal expected = truth.subtotals.get(e.getKey());
                BigDecimal actual = e.getValue() == null ? null : new BigDecimal(e.getValue());
                if (expected != null && actual != null && actual.subtract(expected).abs().compareTo(tol) > 0) {
                    r.differences.add("分组[" + e.getKey() + "]小计: 期望 " + decimalText(expected) + " 实际 "
                            + e.getValue() + " 差异 " + decimalText(actual.subtract(expected)));
                }
            }
            if (!r.differences.isEmpty()) {
                r.status = Status.MISMATCH; r.detail = "报告核心数字与独立真值不一致"; return finish(r);
            }

            r.status = Status.VERIFIED; r.verified = true; r.detail = "独立真值与产物核心数字一致";
            return finish(r);
        } catch (Exception failed) {
            r.status = Status.ARTIFACT_UNREADABLE;
            r.verified = false;
            r.detail = "产物解析失败: " + failed.getClass().getSimpleName() + ": " + failed.getMessage();
            return finish(r);
        }
    }

    private static Report finish(Report r) {
        r.verified = r.status == Status.VERIFIED;
        return r;
    }

    private static void missing(Report r, String what) { if (!r.missingColumns.contains(what)) r.missingColumns.add(what); }

    private static String firstSheetName(Path xlsx) throws Exception {
        try (ZipFile zip = new ZipFile(xlsx.toFile())) {
            ZipEntry entry = zip.getEntry("xl/workbook.xml");
            if (entry == null) return "Sheet1";
            byte[] bytes = readEntry(zip, entry);
            Document doc = parseXml(bytes);
            NodeList list = doc.getElementsByTagNameNS("*", "sheet");
            if (list.getLength() > 0) return ((Element) list.item(0)).getAttribute("name");
        }
        return "Sheet1";
    }

    private static List<String> docxTextAndFirstRow(Path docx, StringBuilder out) throws Exception {
        try (ZipFile zip = new ZipFile(docx.toFile())) {
            ZipEntry entry = zip.getEntry("word/document.xml");
            if (entry == null) throw new IOException("DOCX 缺少 word/document.xml");
            Document doc = parseXml(readEntry(zip, entry));
            List<String> firstRow = new ArrayList<String>();
            NodeList tables = doc.getElementsByTagNameNS(W_NS, "tbl");
            if (tables.getLength() > 0) {
                NodeList rows = ((Element) tables.item(0)).getElementsByTagNameNS(W_NS, "tr");
                if (rows.getLength() > 0) {
                    NodeList cells = rows.item(0).getChildNodes();
                    for (int i = 0; i < cells.getLength(); i++) {
                        Node n = cells.item(i);
                        if ("tc".equals(n.getLocalName())) firstRow.add(localText(n).trim());
                    }
                }
            }
            appendBlockTexts(doc.getDocumentElement(), W_NS, out, 0);
            return firstRow;
        }
    }

    private static void appendBlockTexts(Node node, String ns, StringBuilder out, int depth) {
        if (node == null || depth > 64) return;
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            String local = child.getLocalName();
            if (local == null) continue;
            if ("p".equals(local) && ns.equals(child.getNamespaceURI())) {
                appendText(out, localText(child));
            } else if ("tr".equals(local) && ns.equals(child.getNamespaceURI())) {
                StringBuilder line = new StringBuilder();
                NodeList tcs = child.getChildNodes();
                for (int j = 0; j < tcs.getLength(); j++) {
                    Node tc = tcs.item(j);
                    if ("tc".equals(tc.getLocalName())) {
                        if (line.length() > 0) line.append(" | ");
                        line.append(localText(tc).trim());
                    }
                }
                appendText(out, line.toString());
            } else if (!"tc".equals(local)) {
                appendBlockTexts(child, ns, out, depth + 1);
            }
        }
    }

    private static String localText(Node node) {
        StringBuilder b = new StringBuilder();
        collectText(node, b);
        return b.toString();
    }

    private static void collectText(Node node, StringBuilder b) {
        if (node == null) return;
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node c = children.item(i);
            String local = c.getLocalName();
            if ("t".equals(local)) b.append(c.getTextContent());
            else collectText(c, b);
        }
    }

    private static void appendText(StringBuilder b, String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (b.length() > 0) b.append('\n');
        b.append(text);
    }

    private static String pptxText(Path pptx) throws Exception {
        StringBuilder out = new StringBuilder();
        try (ZipFile zip = new ZipFile(pptx.toFile())) {
            List<String> names = new ArrayList<String>();
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (name.startsWith("ppt/slides/slide") && name.endsWith(".xml") && !name.contains("..") && !name.startsWith("/"))
                    names.add(name);
            }
            Collections.sort(names, new java.util.Comparator<String>() {
                @Override public int compare(String a, String b) { return a.compareTo(b); }
            });
            for (String name : names) {
                byte[] bytes = readEntry(zip, zip.getEntry(name));
                XMLInputFactory f = secureStax();
                InputStream in = new ByteArrayInputStream(bytes);
                XMLStreamReader reader = null;
                try {
                    reader = f.createXMLStreamReader(in);
                    StringBuilder para = new StringBuilder();
                    while (reader.hasNext()) {
                        int ev = reader.next();
                        if (ev == XMLStreamConstants.DTD) throw new IOException("不允许 DOCTYPE");
                        if (ev == XMLStreamConstants.START_ELEMENT) {
                            if ("p".equals(reader.getLocalName())) para.setLength(0);
                            else if ("t".equals(reader.getLocalName())) {
                                // 读取该 t 元素内文本
                                while (reader.hasNext()) {
                                    int e2 = reader.next();
                                    if (e2 == XMLStreamConstants.CHARACTERS || e2 == XMLStreamConstants.CDATA) para.append(reader.getText());
                                    else if (e2 == XMLStreamConstants.END_ELEMENT && "t".equals(reader.getLocalName())) break;
                                }
                            }
                        } else if (ev == XMLStreamConstants.END_ELEMENT && "p".equals(reader.getLocalName())) {
                            appendText(out, para.toString());
                        }
                    }
                } finally {
                    if (reader != null) try { reader.close(); } catch (Exception ignored) { }
                    in.close();
                }
            }
        }
        return out.toString();
    }

    private static List<String> findUncachedFormulas(Path path, boolean xlsx) throws Exception {
        List<String> out = new ArrayList<String>();
        if (!xlsx) return out;
        try (ZipFile zip = new ZipFile(path.toFile())) {
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (!name.startsWith("xl/worksheets/") || !name.endsWith(".xml") || name.contains("..")) continue;
                byte[] bytes = readEntry(zip, e);
                XMLInputFactory f = secureStax();
                XMLStreamReader reader = null;
                try {
                    reader = f.createXMLStreamReader(new ByteArrayInputStream(bytes));
                    String cellRef = ""; boolean inC = false, hasF = false, hasV = false;
                    while (reader.hasNext()) {
                        int ev = reader.next();
                        if (ev == XMLStreamConstants.DTD) throw new IOException("不允许 DOCTYPE");
                        if (ev == XMLStreamConstants.START_ELEMENT) {
                            String local = reader.getLocalName();
                            if ("c".equals(local)) { inC = true; hasF = false; hasV = false; cellRef = attr(reader, "r"); }
                            else if (inC && "f".equals(local)) hasF = true;
                            else if (inC && "v".equals(local)) hasV = true;
                        } else if (ev == XMLStreamConstants.END_ELEMENT && "c".equals(reader.getLocalName()) && inC) {
                            if (hasF && !hasV) out.add(name + "!" + cellRef);
                            inC = false;
                        }
                    }
                } finally {
                    if (reader != null) try { reader.close(); } catch (Exception ignored) { }
                }
            }
        }
        return out;
    }

    private static String attr(XMLStreamReader r, String name) {
        for (int i = 0; i < r.getAttributeCount(); i++) if (name.equals(r.getAttributeLocalName(i))) return r.getAttributeValue(i);
        return "";
    }

    private static XMLInputFactory secureStax() {
        XMLInputFactory f = XMLInputFactory.newFactory();
        try { f.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE); } catch (Exception ignored) { }
        try { f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE); } catch (Exception ignored) { }
        return f;
    }

    private static Document parseXml(byte[] bytes) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setXIncludeAware(false); f.setExpandEntityReferences(false);
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        if (entry == null) throw new IOException("ZIP 条目缺失");
        if (entry.getName().startsWith("/") || entry.getName().contains("..") || entry.getName().contains("\\"))
            throw new IOException("非法 ZIP 条目名: " + entry.getName());
        if (entry.getSize() > 32L * 1024 * 1024) throw new IOException("ZIP 单条目过大");
        try (InputStream in = zip.getInputStream(entry)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n; long total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n; if (total > 32L * 1024 * 1024) throw new IOException("ZIP 解压超出上限");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** 分组小计只认完整组合标签，不拿裸分组名在全文里找。 */
    private static String[] subtotalLabels(String group) {
        return new String[]{group + "小计", group + " 小计", "小计-" + group, "小计 " + group,
                "小计(" + group + ")", "小计（" + group + "）"};
    }

    /** 报告里要读的四类汇总数字在目标单元格表里的键。 */
    private static List<String> lookupKeys(Truth truth) {
        List<String> keys = new ArrayList<String>();
        keys.add("rowCount");
        if (truth.valueColumn != null || truth.total != null) keys.add("total");
        for (String group : truth.subtotals.keySet()) keys.add("subtotal:" + group);
        return keys;
    }

    private static String[] labelsFor(String key, Spec cfg) {
        if ("rowCount".equals(key)) return new String[]{cfg.rowCountLabel, "总行数"};
        if ("total".equals(key)) return new String[]{cfg.totalLabel, "合计"};
        return subtotalLabels(key.substring("subtotal:".length()));
    }

    /** 一个标签的读数：value 是该标签的读数（多处出现时取第一处）；conflict 非空表示多处出现且数值不一致，调用方按不一致处理。 */
    private static final class LabelReading {
        BigDecimal value;
        String conflict;
    }

    /**
     * 报告的标签读数索引。只收两种行：行首锚定的「标签 [:：] 数字」整行，以及「标签单元格 | 数字单元格」表格行
     * （标签后第一个非空单元格必须是纯数字）；标签与数字之间隔了别的文字、数字后面拖了别的文字都不算。
     * 不提供在整行里找子串的入口，正文里顺带提到的数字碰不上标签。
     */
    private static final class LabelIndex {
        private static final Pattern LABEL_LINE =
                Pattern.compile("^\\s*(\\S.*?)\\s*[:：]?\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");
        private static final Pattern PURE_NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?");
        private final Map<String, List<BigDecimal>> hits = new LinkedHashMap<String, List<BigDecimal>>();

        static LabelIndex of(String text) {
            LabelIndex index = new LabelIndex();
            if (text != null) for (String line : text.split("\\n")) index.addLine(line);
            return index;
        }

        /** 工作表：表头行与数据行都当作结构化行。 */
        static LabelIndex ofRows(List<String> header, List<List<String>> rows) {
            LabelIndex index = new LabelIndex();
            if (header != null) index.addLine(joinCells(header));
            if (rows != null) for (List<String> row : rows) index.addLine(joinCells(row));
            return index;
        }

        private static String joinCells(List<String> cells) {
            StringBuilder b = new StringBuilder();
            for (String c : cells) {
                if (b.length() > 0) b.append(" | ");
                b.append(c == null ? "" : c);
            }
            return b.toString();
        }

        private void addLine(String line) {
            if (line.indexOf('|') >= 0) {
                String[] cells = line.split("\\|", -1);
                for (int j = 0; j < cells.length - 1; j++) {
                    String key = key(cells[j]);
                    if (key.length() == 0 || PURE_NUMBER.matcher(key).matches()) continue;
                    for (int k = j + 1; k < cells.length; k++) {
                        String cell = cells[k].trim();
                        if (cell.length() == 0) continue;
                        if (PURE_NUMBER.matcher(cell).matches()) record(key, cell);
                        break;
                    }
                }
            } else {
                Matcher m = LABEL_LINE.matcher(line);
                if (m.matches()) record(key(m.group(1)), m.group(2));
            }
        }

        private static String key(String raw) {
            String k = raw.trim().replaceAll("\\s+", " ");
            while (k.endsWith(":") || k.endsWith("：")) k = k.substring(0, k.length() - 1).trim();
            return k;
        }

        private void record(String key, String number) {
            BigDecimal v = parseNumber(number);
            if (v == null) return;
            List<BigDecimal> values = hits.get(key);
            if (values == null) { values = new ArrayList<BigDecimal>(); hits.put(key, values); }
            values.add(v);
        }

        /** 按优先级取第一个有命中的标签；它多处出现且数值不一致时不退到次优先级标签。 */
        LabelReading read(String... labels) {
            LabelReading out = new LabelReading();
            for (String label : labels) {
                if (label == null) continue;
                List<BigDecimal> values = hits.get(key(label));
                if (values == null || values.isEmpty()) continue;
                BigDecimal first = values.get(0);
                for (BigDecimal v : values) {
                    if (v.compareTo(first) == 0) continue;
                    out.value = first;
                    out.conflict = "标签「" + key(label) + "」出现 " + values.size() + " 处且数值不一致: "
                            + decimalText(first) + " / " + decimalText(v);
                    return out;
                }
                out.value = first;
                return out;
            }
            return out;
        }
    }

    private static String decimalText(BigDecimal v) { return v == null ? null : v.stripTrailingZeros().toPlainString(); }
    private static String plainDecimal(BigDecimal v) { return v.stripTrailingZeros().toPlainString(); }
    private static String emptyToNull(String s) { return s == null || s.trim().isEmpty() ? null : s.trim(); }

    private static String detectCsvEncoding(byte[] bytes) {
        int offset = bytes.length >= 3 && (bytes[0] & 255) == 0xef && (bytes[1] & 255) == 0xbb && (bytes[2] & 255) == 0xbf ? 3 : 0;
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes, offset, bytes.length - offset));
            return offset == 3 ? "UTF-8-BOM" : "UTF-8";
        } catch (java.nio.charset.CharacterCodingException notUtf8) {
            return "GBK/GB18030";
        }
    }

    private static final class CellReading {
        String value, formulaCache;
        boolean missingCell;
    }
}
