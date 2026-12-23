package com.minion.core.tools.dev;

import com.minion.core.tools.db.SqlGuard;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.Charset;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class DataDeliveryVerifierTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> HEADERS = Arrays.asList("品名", "类别", "金额");
    private static final List<List<String>> ROWS = Arrays.asList(
            Arrays.asList("电路板", "华东", "100.25"),
            Arrays.asList("连接器", "华东", "20.75"),
            Arrays.asList("电源", "华南", "50.00"),
            Arrays.asList("传感器", "华南", "-10.00"));

    private Path csv(String name, Charset charset, boolean bom, List<String> headers, List<List<String>> rows) throws Exception {
        Path p = tmp.newFolder().toPath().resolve(name);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (bom) bos.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(",", headers)).append("\r\n");
        for (List<String> r : rows) sb.append(String.join(",", r)).append("\r\n");
        bos.write(sb.toString().getBytes(charset));
        Files.write(p, bos.toByteArray());
        return p;
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private Path zip(String ext, String... entries) throws Exception {
        Path p = tmp.newFile().toPath().resolveSibling("artifact-" + System.nanoTime() + "-" + Math.abs(entries.hashCode()) + "." + ext);
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(p))) {
            for (int i = 0; i < entries.length; i += 2) {
                z.putNextEntry(new ZipEntry(entries[i]));
                z.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return p;
    }

    private Path docx(List<String> paragraphs, String[]... tableRows) throws Exception {
        StringBuilder body = new StringBuilder();
        for (String p : paragraphs) body.append("<w:p><w:r><w:t xml:space='preserve'>").append(xmlEscape(p)).append("</w:t></w:r></w:p>");
        if (tableRows != null && tableRows.length > 0) {
            body.append("<w:tbl>");
            for (String[] row : tableRows) {
                body.append("<w:tr>");
                for (String c : row) body.append("<w:tc><w:p><w:r><w:t>").append(xmlEscape(c)).append("</w:t></w:r></w:p></w:tc>");
                body.append("</w:tr>");
            }
            body.append("</w:tbl>");
        }
        return zip("docx", "word/document.xml",
                "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:body>"
                        + body + "</w:body></w:document>");
    }

    private static final String S_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    private Path xlsx(String sheetName, Map<String, String> cells) throws Exception {
        StringBuilder rowsXml = new StringBuilder("<sheetData>");
        Map<String, List<String>> byRow = new java.util.TreeMap<String, List<String>>();
        for (Map.Entry<String, String> e : cells.entrySet()) {
            String ref = e.getKey();
            int rowNum = Integer.parseInt(ref.replaceAll("[A-Z]", ""));
            byRow.computeIfAbsent(String.format("%04d", rowNum), k -> new ArrayList<String>()).add(e.getValue());
        }
        rowsXml = new StringBuilder("<sheetData>");
        for (List<String> rowXmls : byRow.values()) {
            rowsXml.append("<row>");
            for (String rx : rowXmls) rowsXml.append(rx);
            rowsXml.append("</row>");
        }
        rowsXml.append("</sheetData>");
        String sheetXml = "<worksheet xmlns='" + S_NS + "'>" + rowsXml + "</worksheet>";
        return zip("xlsx",
                "xl/workbook.xml", "<workbook xmlns='" + S_NS + "' xmlns:r='" + R_NS + "'><sheets><sheet name='" + xmlEscape(sheetName) + "' r:id='r1'/></sheets></workbook>",
                "xl/_rels/workbook.xml.rels", "<Relationships xmlns='http://schemas.openxmlformats.org/package/2006/relationships'><Relationship Id='r1' Type='" + R_NS + "/worksheet' Target='worksheets/sheet1.xml'/></Relationships>",
                "xl/worksheets/sheet1.xml", sheetXml);
    }

    private static String cellNum(String ref, String value) {
        return "<c r='" + ref + "'><v>" + xmlEscape(value) + "</v></c>";
    }
    private static String cellStr(String ref, String value) {
        return "<c r='" + ref + "' t='inlineStr'><is><t>" + xmlEscape(value) + "</t></is></c>";
    }

    private Path pptx(List<String> lines) throws Exception {
        StringBuilder body = new StringBuilder();
        for (String line : lines) body.append("<a:p><a:r><a:t>").append(xmlEscape(line)).append("</a:t></a:r></a:p>");
        return zip("pptx", "ppt/slides/slide1.xml",
                "<p:sld xmlns:p='http://schemas.openxmlformats.org/presentationml/2006/main' xmlns:a='http://schemas.openxmlformats.org/drawingml/2006/main'><p:cSld><p:spTree>"
                        + body + "</p:spTree></p:cSld></p:sld>");
    }

    private static DataDeliveryVerifier.Spec docxSpec() {
        DataDeliveryVerifier.Spec s = new DataDeliveryVerifier.Spec();
        s.artifactKind = "docx";
        s.requiredColumns = new ArrayList<String>(Arrays.asList("品名", "类别", "金额"));
        s.checkReportHeaders = true;
        s.tolerance = new BigDecimal("0.001");
        return s;
    }

    private static List<String> goodDocLines(DataDeliveryVerifier.Truth t) {
        List<String> lines = new ArrayList<String>();
        lines.add("销售统计报告");
        lines.add("行数: " + t.rowCount);
        lines.add("总计: " + t.total.stripTrailingZeros().toPlainString());
        for (Map.Entry<String, BigDecimal> e : t.subtotals.entrySet())
            lines.add(e.getKey() + "小计: " + e.getValue().stripTrailingZeros().toPlainString());
        return lines;
    }

    @Test public void consistentCsvAgainstDocxXlsxAndPptxAllVerified() throws Exception {
        Path csv = csv("sales.csv", StandardCharsets.UTF_8, true, HEADERS, ROWS);
        DataDeliveryVerifier.Truth truth = DataDeliveryVerifier.truthFromCsv(csv, "金额", "类别");
        assertEquals(4, truth.rowCount);
        assertEquals(0, new BigDecimal("161").compareTo(truth.total));
        assertEquals(0, new BigDecimal("121").compareTo(truth.subtotals.get("华东")));
        assertEquals(0, new BigDecimal("40").compareTo(truth.subtotals.get("华南")));
        assertEquals("UTF-8-BOM", truth.sourceEncoding);

        String[] table = {"品名", "类别", "金额"};
        Path d1 = docx(goodDocLines(truth), new String[]{"品名", "类别", "金额"}, new String[]{"电路板", "华东", "100.25"});
        DataDeliveryVerifier.Report r1 = DataDeliveryVerifier.verifyArtifact(truth, d1, docxSpec());
        assertTrue(r1.toJson().toString(), r1.verified && r1.status == DataDeliveryVerifier.Status.VERIFIED);
        assertEquals("passed", r1.officeVerifierStatus);

        DataDeliveryVerifier.Spec xs = new DataDeliveryVerifier.Spec();
        xs.artifactKind = "xlsx"; xs.sheetName = "汇总";
        xs.requiredColumns = Arrays.asList("品名", "类别", "金额"); xs.checkReportHeaders = false;
        xs.xlsxCells.put("rowCount", "B1"); xs.xlsxCells.put("total", "B2");
        xs.xlsxCells.put("subtotal:华东", "B3"); xs.xlsxCells.put("subtotal:华南", "B4");
        Map<String, String> cells = new LinkedHashMap<String, String>();
        cells.put("A1", cellStr("A1", "指标")); cells.put("B1", cellNum("B1", "4"));
        cells.put("A2", cellStr("A2", "总计")); cells.put("B2", "<c r='B2'><f>SUM(B5:B8)</f><v>161</v></c>");
        cells.put("A3", cellStr("A3", "华东")); cells.put("B3", cellNum("B3", "121"));
        cells.put("A4", cellStr("A4", "华南")); cells.put("B4", cellNum("B4", "40"));
        Path x1 = xlsx("汇总", cells);
        DataDeliveryVerifier.Report r2 = DataDeliveryVerifier.verifyArtifact(truth, x1, xs);
        assertTrue(r2.toJson().toString(), r2.verified && r2.status == DataDeliveryVerifier.Status.VERIFIED);
        assertEquals("passed", r2.officeVerifierStatus);

        Path p1 = pptx(goodDocLines(truth));
        DataDeliveryVerifier.Spec ps = new DataDeliveryVerifier.Spec(); ps.artifactKind = "pptx";
        DataDeliveryVerifier.Report r3 = DataDeliveryVerifier.verifyArtifact(truth, p1, ps);
        assertTrue(r3.toJson().toString(), r3.verified && r3.status == DataDeliveryVerifier.Status.VERIFIED);
    }

    @Test public void tamperedTotalsDetected100PercentAndZeroFalseCompletion() throws Exception {
        Path csv = csv("sales.csv", StandardCharsets.UTF_8, false, HEADERS, ROWS);
        DataDeliveryVerifier.Truth truth = DataDeliveryVerifier.truthFromCsv(csv, "金额", "类别");
        int cases = 0, caught = 0, falseCompleted = 0;

        for (int i = 0; i < 10; i++) {
            List<String> lines = goodDocLines(truth);
            lines.set(2, "总计: " + (1000 + i * 37) + ".99"); // 篡改总计
            Path d = docx(lines, new String[]{"品名", "类别", "金额"});
            DataDeliveryVerifier.Report r = DataDeliveryVerifier.verifyArtifact(truth, d, docxSpec());
            cases++; if (r.status == DataDeliveryVerifier.Status.MISMATCH) caught++;
            if (r.falseCompletion()) falseCompleted++;

            DataDeliveryVerifier.Spec xs = new DataDeliveryVerifier.Spec();
            xs.artifactKind = "xlsx"; xs.sheetName = "汇总"; xs.checkReportHeaders = false;
            xs.xlsxCells.put("rowCount", "B1"); xs.xlsxCells.put("total", "B2");
            xs.xlsxCells.put("subtotal:华东", "B3"); xs.xlsxCells.put("subtotal:华南", "B4");
            Map<String, String> cells = new LinkedHashMap<String, String>();
            cells.put("A1", cellStr("A1", "行数")); cells.put("B1", cellNum("B1", i % 2 == 0 ? "4" : "99"));
            cells.put("A2", cellStr("A2", "总计")); cells.put("B2", cellNum("B2", i % 2 == 0 ? "1" + i : "161"));
            cells.put("A3", cellStr("A3", "华东")); cells.put("B3", cellNum("B3", i % 2 == 0 ? "121" : "999"));
            cells.put("A4", cellStr("A4", "华南")); cells.put("B4", cellNum("B4", "40"));
            DataDeliveryVerifier.Report rx = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", cells), xs);
            cases++; if (rx.status == DataDeliveryVerifier.Status.MISMATCH) caught++;
            if (rx.falseCompletion()) falseCompleted++;

            List<String> plines = goodDocLines(truth);
            if (i % 2 == 0) plines.set(3, "华东小计: 777"); else plines.set(1, "行数: 3");
            DataDeliveryVerifier.Spec ps = new DataDeliveryVerifier.Spec(); ps.artifactKind = "pptx";
            DataDeliveryVerifier.Report rp = DataDeliveryVerifier.verifyArtifact(truth, pptx(plines), ps);
            cases++; if (rp.status == DataDeliveryVerifier.Status.MISMATCH) caught++;
            if (rp.falseCompletion()) falseCompleted++;
        }
        assertEquals(30, cases);
        assertEquals("篡改检出率须 100%", cases, caught);
        assertEquals("误报完成 0", 0, falseCompleted);

        Properties p = new Properties();
        p.setProperty("tamper.cases", String.valueOf(cases));
        p.setProperty("tamper.detected", String.valueOf(caught));
        p.setProperty("tamper.detectionRatePercent", String.valueOf(caught * 100.0 / cases));
        p.setProperty("tamper.falseCompletion", String.valueOf(falseCompleted));
        ReadWriteOrderedConcurrencyTestBridge.save(p, "data-verification.properties");
    }

    @Test public void emptyMissingColumnNegativeDecimalAndMixedEncodingBoundaries() throws Exception {
        Path emptyCsv = csv("empty.csv", StandardCharsets.UTF_8, false, HEADERS, new ArrayList<List<String>>());
        DataDeliveryVerifier.Truth emptyTruth = DataDeliveryVerifier.truthFromCsv(emptyCsv, "金额", "类别");
        Path dEmpty = docx(Arrays.asList("行数: 0", "总计: 0", "华东: 0", "华南: 0"), new String[]{"品名", "类别", "金额"});
        DataDeliveryVerifier.Report re = DataDeliveryVerifier.verifyArtifact(emptyTruth, dEmpty, docxSpec());
        assertEquals(DataDeliveryVerifier.Status.EMPTY_TABLE, re.status);
        assertFalse(re.verified);
        assertFalse(re.falseCompletion());

        // 源缺少必需列 单价
        DataDeliveryVerifier.Spec reqPrice = docxSpec();
        reqPrice.requiredColumns = Arrays.asList("品名", "单价", "金额");
        Path csvNoPrice = csv("no-price.csv", StandardCharsets.UTF_8, false, HEADERS, ROWS);
        DataDeliveryVerifier.Report rm1 = DataDeliveryVerifier.verifyArtifact(
                DataDeliveryVerifier.truthFromCsv(csvNoPrice, "金额", "类别"), docx(goodDocLines(
                        DataDeliveryVerifier.truthFromCsv(csvNoPrice, "金额", "类别")),
                        new String[]{"品名", "类别", "金额"}), reqPrice);
        assertEquals(DataDeliveryVerifier.Status.MISSING_COLUMN, rm1.status);
        assertFalse(rm1.verified);

        // 报告表格缺「金额」列（文档缺列误报完成 0）
        Path csvFull = csv("full.csv", StandardCharsets.UTF_8, false, HEADERS, ROWS);
        DataDeliveryVerifier.Truth fullTruth = DataDeliveryVerifier.truthFromCsv(csvFull, "金额", "类别");
        Path dMissingHeader = docx(goodDocLines(fullTruth), new String[]{"品名", "类别"}, new String[]{"电路板", "华东"});
        DataDeliveryVerifier.Report rm2 = DataDeliveryVerifier.verifyArtifact(fullTruth, dMissingHeader, docxSpec());
        assertEquals(DataDeliveryVerifier.Status.MISSING_COLUMN, rm2.status);
        assertFalse(rm2.verified);

        // 报告缺总计数字
        Path dNoTotal = docx(Arrays.asList("行数: 4"), new String[]{"品名", "类别", "金额"});
        DataDeliveryVerifier.Report rm3 = DataDeliveryVerifier.verifyArtifact(fullTruth, dNoTotal, docxSpec());
        assertEquals(DataDeliveryVerifier.Status.MISSING_COLUMN, rm3.status);

        // 负数与小数舍入
        List<List<String>> negRows = Arrays.asList(
                Arrays.asList("退货A", "退款", "-12.345"),
                Arrays.asList("退货B", "退款", "-30.00"),
                Arrays.asList("销售C", "正常", "100.10"));
        Path negCsv = csv("neg.csv", StandardCharsets.UTF_8, false, Arrays.asList("品名", "类别", "金额"), negRows);
        DataDeliveryVerifier.Truth negTruth = DataDeliveryVerifier.truthFromCsv(negCsv, "金额", "类别");
        assertEquals(0, new BigDecimal("57.755").compareTo(negTruth.total));
        // 报告四舍五入保留两位：57.76 vs 57.755 差 0.005（容差 0.01 内）
        DataDeliveryVerifier.Spec ns = docxSpec();
        ns.requiredColumns = Arrays.asList("品名", "类别", "金额");
        ns.tolerance = new BigDecimal("0.01");
        Path dNegRounded = docx(Arrays.asList("行数: 3", "总计: 57.76", "退款小计: -42.35", "正常小计: 100.1"),
                new String[]{"品名", "类别", "金额"});
        DataDeliveryVerifier.Report rn1 = DataDeliveryVerifier.verifyArtifact(negTruth, dNegRounded, ns);
        assertEquals(rn1.differences.toString(), DataDeliveryVerifier.Status.VERIFIED, rn1.status);
        // 精确容差 0 下四舍五入差 0.005 判不一致
        ns.tolerance = BigDecimal.ZERO;
        DataDeliveryVerifier.Report rn2 = DataDeliveryVerifier.verifyArtifact(negTruth, dNegRounded, ns);
        assertEquals(DataDeliveryVerifier.Status.MISMATCH, rn2.status);
        assertFalse(rn2.verified);

        // 三种编码：UTF-8 无 BOM、UTF-8 BOM、GBK
        for (Object[] cfg : new Object[][]{
                {StandardCharsets.UTF_8, false, "UTF-8"},
                {StandardCharsets.UTF_8, true, "UTF-8-BOM"},
                {Charset.forName("GBK"), false, "GBK/GB18030"}}) {
            Path encCsv = csv("enc.csv", (Charset) cfg[0], (Boolean) cfg[1], HEADERS, ROWS);
            DataDeliveryVerifier.Truth et = DataDeliveryVerifier.truthFromCsv(encCsv, "金额", "类别");
            assertEquals(cfg[2], et.sourceEncoding);
            assertEquals(0, new BigDecimal("161").compareTo(et.total));
            DataDeliveryVerifier.Report rr = DataDeliveryVerifier.verifyArtifact(et,
                    docx(goodDocLines(et), new String[]{"品名", "类别", "金额"}), docxSpec());
            assertTrue("编码 " + cfg[2] + ": " + rr.differences, rr.verified);
        }
    }

    @Test public void placeholderFormulaUncachedAndPrerequisiteMissingExplicitStatuses() throws Exception {
        Path csv = csv("sales.csv", StandardCharsets.UTF_8, false, HEADERS, ROWS);
        DataDeliveryVerifier.Truth truth = DataDeliveryVerifier.truthFromCsv(csv, "金额", "类别");

        // DOCX 占位文本（总计处直接写「待填」）
        Path dPh = docx(Arrays.asList("行数: 4", "总计: 待填", "华东: 121", "华南: 40"), new String[]{"品名", "类别", "金额"});
        DataDeliveryVerifier.Report rph1 = DataDeliveryVerifier.verifyArtifact(truth, dPh, docxSpec());
        assertEquals(DataDeliveryVerifier.Status.PLACEHOLDER_PRESENT, rph1.status);
        assertFalse(rph1.verified);

        // XLSX 占位文本单元格
        DataDeliveryVerifier.Spec xs = new DataDeliveryVerifier.Spec();
        xs.artifactKind = "xlsx"; xs.sheetName = "汇总";
        xs.xlsxCells.put("rowCount", "B1"); xs.xlsxCells.put("total", "B2");
        xs.xlsxCells.put("subtotal:华东", "B3"); xs.xlsxCells.put("subtotal:华南", "B4");
        Map<String, String> phCells = new LinkedHashMap<String, String>();
        phCells.put("B1", cellNum("B1", "4")); phCells.put("B2", cellStr("B2", "TODO 待补充"));
        phCells.put("B3", cellNum("B3", "121")); phCells.put("B4", cellNum("B4", "40"));
        DataDeliveryVerifier.Report rph2 = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", phCells), xs);
        assertEquals(DataDeliveryVerifier.Status.PLACEHOLDER_PRESENT, rph2.status);

        // PPTX 占位文本
        List<String> plines = goodDocLines(truth); plines.add("说明: TBD");
        DataDeliveryVerifier.Spec ps = new DataDeliveryVerifier.Spec(); ps.artifactKind = "pptx";
        DataDeliveryVerifier.Report rph3 = DataDeliveryVerifier.verifyArtifact(truth, pptx(plines), ps);
        assertEquals(DataDeliveryVerifier.Status.PLACEHOLDER_PRESENT, rph3.status);

        // XLSX 公式未缓存（B2 有 <f> 无 <v>）
        Map<String, String> noCache = new LinkedHashMap<String, String>();
        noCache.put("B1", cellNum("B1", "4")); noCache.put("B2", "<c r='B2'><f>SUM(1,2)</f></c>");
        noCache.put("B3", cellNum("B3", "121")); noCache.put("B4", cellNum("B4", "40"));
        DataDeliveryVerifier.Report rfc = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", noCache), xs);
        assertEquals(rfc.detail + " / " + rfc.uncachedFormulas, DataDeliveryVerifier.Status.FORMULA_NOT_CACHED, rfc.status);
        assertFalse(rfc.verified);

        // 前置条件未满足（模拟 Python openpyxl 缺失）：单列状态，不算应用误判（MISMATCH），也不算通过
        DataDeliveryVerifier.Spec pre = new DataDeliveryVerifier.Spec();
        pre.prerequisiteMissing = "前置条件未满足：本机 Python 缺少 openpyxl/pandas 第三方库";
        DataDeliveryVerifier.Report rpre = DataDeliveryVerifier.verifyArtifact(truth, dPh, pre);
        assertEquals(DataDeliveryVerifier.Status.PREREQUISITE_MISSING, rpre.status);
        assertFalse(rpre.verified);
        assertFalse(rpre.prerequisiteMet);
        assertFalse(rpre.falseCompletion());
        assertTrue(rpre.differences.isEmpty());
    }

    @Test public void independentJdbcAggregateSqlIsReadOnlyAndChecksDocument() throws Exception {
        final List<String> executedSql = new ArrayList<String>();
        final AtomicInteger statementsCreated = new AtomicInteger(), readOnlyMarked = new AtomicInteger();
        final List<List<String>> rows = ROWS;
        final List<String> headers = Arrays.asList("品名", "类别", "金额");
        final JdbcTrace trace = new JdbcTrace(false);

        Connection conn = fakeConnection(headers, rows, trace);
        DataDeliveryVerifier.Truth truth = DataDeliveryVerifier.truthFromJdbcAggregate(conn, "sales", "金额", "类别");
        executedSql.addAll(trace.sql);
        statementsCreated.set(trace.statementsCreated.get());
        readOnlyMarked.set(java.util.Collections.frequency(trace.readOnlyWrites, true));
        assertEquals("JDBC_SQL", truth.truthSource);
        assertEquals(4, truth.rowCount);
        assertEquals(0, new BigDecimal("161").compareTo(truth.total));
        assertEquals(0, new BigDecimal("121").compareTo(truth.subtotals.get("华东")));
        assertTrue(executedSql.size() >= 3);
        assertTrue(executedSql.toString(), executedSql.stream().allMatch(sql -> sql.startsWith("SELECT ") && SqlGuard.check(sql) == null));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.contains("COUNT(*)") && sql.contains("SUM(")));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.contains("GROUP BY")));
        assertTrue(readOnlyMarked.get() >= 1);
        assertTrue(statementsCreated.get() >= 3);

        DataDeliveryVerifier.Spec spec = docxSpec();
        spec.requiredColumns = Arrays.asList("品名", "类别", "金额");
        Path good = docx(goodDocLines(truth), new String[]{"品名", "类别", "金额"});
        assertEquals(DataDeliveryVerifier.Status.VERIFIED, DataDeliveryVerifier.verifyArtifact(truth, good, spec).status);
        List<String> badLines = goodDocLines(truth); badLines.set(2, "总计: 1610");
        Path bad = docx(badLines, new String[]{"品名", "类别", "金额"});
        DataDeliveryVerifier.Report rb = DataDeliveryVerifier.verifyArtifact(truth, bad, spec);
        assertEquals(DataDeliveryVerifier.Status.MISMATCH, rb.status);
        assertFalse(rb.verified);
    }

    // ---------- 总审返工 P1-4：标签锚定、XLSX 默认、JDBC 细节 ----------

    private DataDeliveryVerifier.Truth salesTruth() throws Exception {
        return DataDeliveryVerifier.truthFromCsv(csv("sales.csv", StandardCharsets.UTF_8, false, HEADERS, ROWS), "金额", "类别");
    }

    private static DataDeliveryVerifier.Spec sourceOnlySpec() {
        DataDeliveryVerifier.Spec s = new DataDeliveryVerifier.Spec();
        s.requiredColumns = new ArrayList<String>(HEADERS);
        return s;
    }

    private static List<List<String>> manyRows(int count) {
        List<List<String>> rows = new ArrayList<List<String>>();
        for (int i = 0; i < count; i++) rows.add(Arrays.asList("品" + i, i % 2 == 0 ? "华东" : "华南", "1.5"));
        return rows;
    }

    @Test public void bareGroupSubstringCoincidenceNoLongerVerifiesTamperedSubtotal() throws Exception {
        DataDeliveryVerifier.Truth truth = salesTruth();
        String[] header = {"品名", "类别", "金额"};
        // 审查举例：前文「分组 华东 的计划数为 121」只是正文引用，真正的小计行写错成 999
        List<String> lines = Arrays.asList("行数: 4", "分组 华东 的计划数为 121（见附表）", "总计: 161",
                "华东小计: 999", "华南小计: 40");
        DataDeliveryVerifier.Report r = DataDeliveryVerifier.verifyArtifact(truth, docx(lines, header), docxSpec());
        assertEquals(r.toJson().toString(), DataDeliveryVerifier.Status.MISMATCH, r.status);
        assertFalse(r.verified);
        assertFalse(r.falseCompletion());
        assertEquals(r.differences.toString(), "999", r.reportedSubtotals.get("华东"));
        assertEquals(r.differences.toString(), "40", r.reportedSubtotals.get("华南"));
        // 裸分组名行不当作小计：没有完整小计标签就判缺项，不拿裸分组行凑数
        List<String> bare = Arrays.asList("行数: 4", "总计: 161", "华东: 999", "华南: 40");
        DataDeliveryVerifier.Report rb = DataDeliveryVerifier.verifyArtifact(truth, docx(bare, header), docxSpec());
        assertEquals(rb.toJson().toString(), DataDeliveryVerifier.Status.MISSING_COLUMN, rb.status);
        assertFalse(rb.verified);
        assertTrue(rb.missingColumns.toString(), rb.missingColumns.toString().contains("华东"));
    }

    @Test public void labelMatchIsAnchoredToLineOrCellAndConflictingDuplicatesMismatch() throws Exception {
        DataDeliveryVerifier.Truth truth = salesTruth();
        DataDeliveryVerifier.Spec spec = sourceOnlySpec();
        String[][] summary = {{"指标", "数值"}, {"行数", "4"}, {"总计", "161"}, {"华东小计", "121"}, {"华南小计", "40"}};
        // 表格单元格形式：标签单元格后第一个非空单元格是纯数字
        DataDeliveryVerifier.Report table = DataDeliveryVerifier.verifyArtifact(truth, docx(Arrays.asList("销售统计报告"), summary), spec);
        assertTrue(table.toJson().toString(), table.verified);
        // 标签与数字之间隔了别的文字、数字后面拖了别的文字：都不算标签行
        List<String> prose = Arrays.asList("行数: 4", "总计 161（见附表）", "华东小计参考 121", "华南小计: 40");
        DataDeliveryVerifier.Report miss = DataDeliveryVerifier.verifyArtifact(truth, docx(prose, summary[0]), spec);
        assertEquals(miss.toJson().toString(), DataDeliveryVerifier.Status.MISSING_COLUMN, miss.status);
        assertFalse(miss.verified);
        // 同一标签多处出现且数值不一致：判不一致，不取首个
        List<String> conflict = Arrays.asList("行数: 4", "总计: 161", "华东小计: 121", "华南小计: 40", "附表摘要", "总计: 1610");
        DataDeliveryVerifier.Report bad = DataDeliveryVerifier.verifyArtifact(truth, docx(conflict, summary[0]), spec);
        assertEquals(bad.toJson().toString(), DataDeliveryVerifier.Status.MISMATCH, bad.status);
        assertFalse(bad.falseCompletion());
        assertTrue(bad.differences.toString(),
                bad.differences.toString().contains("总计") && bad.differences.toString().contains("不一致"));
        String[][] twoTotals = {{"指标", "数值"}, {"行数", "4"}, {"总计", "161"}, {"总计", "1610"},
                {"华东小计", "121"}, {"华南小计", "40"}};
        DataDeliveryVerifier.Report tb = DataDeliveryVerifier.verifyArtifact(truth, docx(Arrays.asList("销售统计报告"), twoTotals), spec);
        assertEquals(tb.toJson().toString(), DataDeliveryVerifier.Status.MISMATCH, tb.status);
        // 多处出现但数值一致：照常通过
        List<String> same = Arrays.asList("行数: 4", "总计: 161", "华东小计: 121", "华南小计: 40", "总计: 161");
        DataDeliveryVerifier.Report ok = DataDeliveryVerifier.verifyArtifact(truth, docx(same, summary[0]), spec);
        assertTrue(ok.toJson().toString(), ok.verified);
    }

    @Test public void xlsxDefaultWithoutCellMappingVerifiesStandardSummaryAndDetectsWrongValue() throws Exception {
        DataDeliveryVerifier.Truth truth = salesTruth();
        DataDeliveryVerifier.Spec spec = new DataDeliveryVerifier.Spec();
        spec.artifactKind = "xlsx"; spec.sheetName = "汇总";
        assertTrue("默认不带单元格映射", spec.xlsxCells.isEmpty());
        Map<String, String> good = new LinkedHashMap<String, String>();
        good.put("A1", cellStr("A1", "指标")); good.put("B1", cellStr("B1", "数值"));
        good.put("A2", cellStr("A2", "行数")); good.put("B2", cellNum("B2", "4"));
        good.put("A3", cellStr("A3", "总计")); good.put("B3", "<c r='B3'><f>SUM(B5:B8)</f><v>161</v></c>");
        good.put("A4", cellStr("A4", "华东小计")); good.put("B4", cellNum("B4", "121"));
        good.put("A5", cellStr("A5", "华南小计")); good.put("B5", cellNum("B5", "40"));
        DataDeliveryVerifier.Report ok = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", good), spec);
        assertTrue(ok.toJson().toString(), ok.verified);
        assertEquals(Long.valueOf(4), ok.reportedRowCount);
        assertEquals("161", ok.reportedTotal);

        Map<String, String> bad = new LinkedHashMap<String, String>(good);
        bad.put("B3", cellNum("B3", "1610"));
        DataDeliveryVerifier.Report tampered = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", bad), spec);
        assertEquals(tampered.toJson().toString(), DataDeliveryVerifier.Status.MISMATCH, tampered.status);
        assertFalse(tampered.falseCompletion());
        assertEquals("1610", tampered.reportedTotal);

        // 既没有行标签也没有映射：判缺项，并说明要传什么参数
        Map<String, String> bare = new LinkedHashMap<String, String>();
        bare.put("B1", cellNum("B1", "4")); bare.put("B2", cellNum("B2", "161"));
        bare.put("B3", cellNum("B3", "121")); bare.put("B4", cellNum("B4", "40"));
        DataDeliveryVerifier.Report miss = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", bare), spec);
        assertEquals(miss.toJson().toString(), DataDeliveryVerifier.Status.MISSING_COLUMN, miss.status);
        assertFalse(miss.verified);
        assertTrue(miss.missingColumns.toString(), miss.missingColumns.toString().contains("xlsxCells"));

        // 映射地址写错：点名哪个键、要什么格式
        DataDeliveryVerifier.Spec badAddr = new DataDeliveryVerifier.Spec();
        badAddr.artifactKind = "xlsx"; badAddr.sheetName = "汇总";
        badAddr.xlsxCells.put("rowCount", "b2");
        DataDeliveryVerifier.Report badCell = DataDeliveryVerifier.verifyArtifact(truth, xlsx("汇总", good), badAddr);
        assertEquals(badCell.toJson().toString(), DataDeliveryVerifier.Status.MISSING_COLUMN, badCell.status);
        assertTrue(badCell.missingColumns.toString(),
                badCell.missingColumns.toString().contains("rowCount") && badCell.missingColumns.toString().contains("b2"));
    }

    @Test public void jdbcRestoresCallerReadOnlyState() throws Exception {
        // 调用方连接原本不是只读：核验期间置只读，结束后恢复成原样
        JdbcTrace plain = new JdbcTrace(false);
        DataDeliveryVerifier.Truth t1 = DataDeliveryVerifier.truthFromJdbcAggregate(fakeConnection(HEADERS, manyRows(5000), plain), "sales", "金额", "类别");
        assertEquals(plain.readOnlyWrites.toString(), Arrays.asList(Boolean.TRUE, Boolean.FALSE), plain.readOnlyWrites);
        assertFalse(plain.connReadOnly[0]);
        assertEquals(5000, t1.rowCount);
        assertEquals(0, new BigDecimal("7500").compareTo(t1.total));
        assertTrue(t1.invalidNumericCells.toString(), t1.invalidNumericCells.isEmpty());

        // 调用方连接本来就是只读：不被改成可写
        JdbcTrace ro = new JdbcTrace(true);
        DataDeliveryVerifier.truthFromJdbcAggregate(fakeConnection(HEADERS, ROWS, ro), "sales", "金额", "类别");
        assertTrue(ro.readOnlyWrites.toString(), ro.readOnlyWrites.isEmpty());
        assertTrue(ro.connReadOnly[0]);

        // 数据库报错：异常照抛，只读状态照样恢复
        JdbcTrace failing = new JdbcTrace(false);
        failing.failOn = "GROUP BY";
        Connection fc = fakeConnection(HEADERS, ROWS, failing);
        try {
            DataDeliveryVerifier.truthFromJdbcAggregate(fc, "sales", "金额", "类别");
            fail("数据库报错必须抛出");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("模拟数据库报错"));
        }
        assertFalse(failing.readOnlyWrites.toString(), failing.connReadOnly[0]);
    }

    @Test public void jdbcTruthSqlRecordsExecutedStatementsAndDirtyCheckDoesNotPullTheTable() throws Exception {
        // 数值列脏值检查的抽样上限：超过它的表不能整表拉进客户端
        final int sampleLimit = 2000;
        JdbcTrace trace = new JdbcTrace(false);
        DataDeliveryVerifier.Truth truth = DataDeliveryVerifier.truthFromJdbcAggregate(fakeConnection(HEADERS, manyRows(5000), trace), "sales", "金额", "类别");
        // truthSql 与实际执行的 SQL 逐条、按序一致，不含没执行过的语句
        assertEquals(trace.sql.toString(), trace.sql, truth.truthSql);
        assertFalse(truth.truthSql.toString(), truth.truthSql.get(0).startsWith("SELECT *"));
        assertTrue(truth.invalidNumericCells.isEmpty());
        int header = trace.indexOf("SELECT *");
        assertTrue("表头查询只取元数据", header >= 0);
        assertEquals(Integer.valueOf(1), trace.maxRows.get(header));
        assertTrue("表头查询不逐行拉数据: next() " + trace.nextCalls.get(header), trace.nextCalls.get(header) <= 1);
        int sample = trace.indexOf("SELECT 金额 FROM sales");
        assertTrue("数值列检查必须是单列取值语句: " + trace.sql, sample >= 0);
        assertTrue("单列取值语句必须限定行数: " + trace.maxRows.get(sample),
                trace.maxRows.get(sample) > 0 && trace.maxRows.get(sample) <= sampleLimit);
        assertTrue("不能把全表拉进客户端: next() 调用 " + trace.nextCalls.get(sample) + " 次",
                trace.nextCalls.get(sample) <= sampleLimit);
    }

    @Test public void jdbcNullAndNonNumericValuesAreFlaggedBySqlAggregateAndBoundedSample() throws Exception {
        List<List<String>> rows = new ArrayList<List<String>>(ROWS);
        rows.set(1, Arrays.asList("连接器", "华东", null));
        rows.set(2, Arrays.asList("电源", "华南", "待定"));
        JdbcTrace trace = new JdbcTrace(false);
        DataDeliveryVerifier.Truth truth = DataDeliveryVerifier.truthFromJdbcAggregate(fakeConnection(HEADERS, rows, trace), "sales", "金额", "类别");
        // NULL 行数由聚合 SQL 直接数出（COUNT(数值列)），不靠逐行扫
        assertTrue(trace.sql.toString(), trace.sql.get(0).contains("COUNT(金额)"));
        assertTrue(truth.invalidNumericCells.toString(), truth.invalidNumericCells.size() >= 2);
        assertTrue(truth.invalidNumericCells.toString(),
                truth.invalidNumericCells.get(0).contains("NULL") && truth.invalidNumericCells.get(0).contains("1 行"));
        assertTrue(truth.invalidNumericCells.toString(), truth.invalidNumericCells.toString().contains("待定"));
        // 脏源数据不能包装成已验证
        DataDeliveryVerifier.Report r = DataDeliveryVerifier.verifyArtifact(truth,
                docx(goodDocLines(truth), new String[]{"品名", "类别", "金额"}), docxSpec());
        assertEquals(r.toJson().toString(), DataDeliveryVerifier.Status.INVALID_NUMERIC_VALUE, r.status);
        assertFalse(r.verified);
    }

    // ---------- JDBC 动态代理夹具（离线，不连真实数据库） ----------

    private static Connection fakeConnection(final List<String> headers, final List<List<String>> rows, final JdbcTrace trace) {
        return (Connection) Proxy.newProxyInstance(DataDeliveryVerifierTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("setReadOnly".equals(method.getName())) {
                            trace.connReadOnly[0] = (Boolean) args[0];
                            trace.readOnlyWrites.add(trace.connReadOnly[0]);
                            return null;
                        }
                        if ("isReadOnly".equals(method.getName())) return trace.connReadOnly[0];
                        if ("createStatement".equals(method.getName())) {
                            trace.statementsCreated.incrementAndGet();
                            return statement(headers, rows, trace);
                        }
                        return defaultValue(method.getReturnType());
                    }
                });
    }

    /** 记录连接只读状态，以及每个语句实际执行的 SQL、setMaxRows 值、结果集 next() 次数（后三者同序）。 */
    private static final class JdbcTrace {
        final List<String> sql = new ArrayList<String>();
        final List<Integer> maxRows = new ArrayList<Integer>();
        final List<Integer> nextCalls = new ArrayList<Integer>();
        final List<Boolean> readOnlyWrites = new ArrayList<Boolean>();
        final AtomicInteger statementsCreated = new AtomicInteger();
        final boolean[] connReadOnly;
        /** 非空时：SQL 含该片段就在执行时抛 SQLException，模拟数据库报错。 */
        String failOn;
        JdbcTrace(boolean initiallyReadOnly) { connReadOnly = new boolean[]{initiallyReadOnly}; }
        int indexOf(String fragment) {
            for (int i = 0; i < sql.size(); i++) if (sql.get(i).contains(fragment)) return i;
            return -1;
        }
    }

    private static Statement statement(final List<String> headers, final List<List<String>> rows, final JdbcTrace trace) {
        final int[] pendingMaxRows = {-1};
        return (Statement) Proxy.newProxyInstance(DataDeliveryVerifierTest.class.getClassLoader(),
                new Class<?>[]{Statement.class}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("setMaxRows".equals(name)) { pendingMaxRows[0] = (Integer) args[0]; return null; }
                        if ("executeQuery".equals(name)) {
                            String sql = (String) args[0];
                            assertTrue("必须 setReadOnly(true) 后才执行查询", trace.connReadOnly[0]);
                            assertNull("必须过 SqlGuard 只读校验: " + sql, SqlGuard.check(sql));
                            trace.sql.add(sql); trace.maxRows.add(pendingMaxRows[0]); trace.nextCalls.add(0);
                            if (trace.failOn != null && sql.contains(trace.failOn))
                                throw new SQLException("模拟数据库报错: " + trace.failOn);
                            return resultSet(answer(headers, rows, sql), headers, trace);
                        }
                        return defaultValue(method.getReturnType());
                    }
                });
    }

    private static BigDecimal numericCell(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        return s.matches("-?\\d+(?:\\.\\d+)?") ? new BigDecimal(s) : null;
    }

    private static List<List<Object>> answer(List<String> headers, List<List<String>> rows, String sql) {
        List<List<Object>> out = new ArrayList<List<Object>>();
        if (sql.startsWith("SELECT *")) {
            for (List<String> r : rows) out.add(new ArrayList<Object>(r));
            return out;
        }
        if (sql.contains("GROUP BY")) {
            Map<String, BigDecimal> sums = new TreeMapHelper().compute(headers, rows);
            for (Map.Entry<String, BigDecimal> e : sums.entrySet())
                out.add(Arrays.<Object>asList(e.getKey(), 1L, e.getValue()));
            return out;
        }
        if (sql.matches("SELECT \\S+ FROM \\S+")) {
            // 单列取值（数值列脏值抽样）：逐行返回该列原始单元格
            int ci = headers.indexOf(sql.substring("SELECT ".length(), sql.indexOf(" FROM")));
            for (List<String> r : rows) out.add(Arrays.<Object>asList(ci < 0 ? null : r.get(ci)));
            return out;
        }
        BigDecimal sum = BigDecimal.ZERO;
        long nonNull = 0;
        int vi = headers.indexOf("金额");
        for (List<String> r : rows) {
            // COUNT(列) 数的是非 NULL 行；SUM 对非数值文本按 0 计（同 MySQL 的隐式转换）
            if (r.get(vi) != null) nonNull++;
            BigDecimal v = numericCell(r.get(vi));
            if (v != null) sum = sum.add(v);
        }
        if (sql.contains("SUM(")) out.add(Arrays.<Object>asList((long) rows.size(), sum, nonNull));
        else out.add(Arrays.<Object>asList((long) rows.size()));
        return out;
    }

    private static final class TreeMapHelper {
        Map<String, BigDecimal> compute(List<String> headers, List<List<String>> rows) {
            int gi = headers.indexOf("类别"), vi = headers.indexOf("金额");
            Map<String, BigDecimal> map = new java.util.TreeMap<String, BigDecimal>();
            for (List<String> r : rows) {
                BigDecimal v = numericCell(r.get(vi));
                if (v == null) continue;
                String k = r.get(gi);
                map.put(k, map.containsKey(k) ? map.get(k).add(v) : v);
            }
            return map;
        }
    }

    private static ResultSet resultSet(final List<List<Object>> data, final List<String> headers, final JdbcTrace trace) {
        final int[] cursor = {-1};
        return (ResultSet) Proxy.newProxyInstance(DataDeliveryVerifierTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "next":
                                int n = trace.nextCalls.size() - 1;
                                trace.nextCalls.set(n, trace.nextCalls.get(n) + 1);
                                cursor[0]++; return cursor[0] < data.size();
                            case "getLong": return ((Number) cell(data, cursor[0], (Integer) args[0])).longValue();
                            case "getBigDecimal":
                                Object b = cell(data, cursor[0], (Integer) args[0]);
                                return b instanceof BigDecimal ? b : new BigDecimal(String.valueOf(b));
                            case "getObject": return cell(data, cursor[0], (Integer) args[0]);
                            case "getMetaData":
                                return Proxy.newProxyInstance(getClass().getClassLoader(),
                                        new Class<?>[]{ResultSetMetaData.class}, new InvocationHandler() {
                                            @Override public Object invoke(Object p, Method m, Object[] a) {
                                                if ("getColumnCount".equals(m.getName())) return headers.size();
                                                if ("getColumnLabel".equals(m.getName())) return headers.get((Integer) a[0] - 1);
                                                return defaultValue(m.getReturnType());
                                            }
                                        });
                            default: return defaultValue(method.getReturnType());
                        }
                    }
                });
    }

    private static Object cell(List<List<Object>> data, int row, int colOneBased) {
        return data.get(row).get(colOneBased - 1);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }

    private static final class ReadWriteOrderedConcurrencyTestBridge {
        static void save(Properties p, String name) throws Exception {
            java.io.File dir = new java.io.File("target", "p1c-metrics");
            if (!dir.isDirectory()) dir.mkdirs();
            Writer w = new OutputStreamWriter(new java.io.FileOutputStream(new java.io.File(dir, name)), StandardCharsets.UTF_8);
            try { p.store(w, "P1-C data verification"); } finally { w.close(); }
        }
    }
}
