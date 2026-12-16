package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/**
 * 批量作业的输入表（内网浏览器方案 BR17）：CSV / XLSX 读成「列名 + 每行一组参数」，以及开跑之前就拦下的几样
 * （缺流程要的参数列、超过单批上限、列名重复或为空、空文件）。不要 Chrome，全在测试自己的临时目录里。
 */
public class BrowserBatchInputTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static BrowserFlow flow(String... inputs) {
        BrowserFlow f = BrowserFlow.of("oa-leave", "OA请假记录导出");
        for (String name : inputs) {
            BrowserFlow.Input in = new BrowserFlow.Input();
            in.name = name;
            in.required = !"note".equals(name);
            f.inputs.add(in);
        }
        return f;
    }

    private Path csv(String name, String body) throws IOException {
        Path file = tmp.getRoot().toPath().resolve(name);
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String message(Path file, BrowserFlow flow, int maxRows, String sheet) {
        try { BrowserBatchInput.read(file, sheet, flow, maxRows); }
        catch (IOException | RuntimeException problem) { return problem.getMessage(); }
        fail("应当拒绝：" + file.getFileName());
        return "";
    }

    private static String quoted(String... cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) sb.append(',');
            String cell = cells[i];
            boolean quote = cell.contains(",") || cell.contains("\"") || cell.contains("\n");
            sb.append(quote ? "\"" + cell.replace("\"", "\"\"") + "\"" : cell);
        }
        return sb.toString();
    }

    @Test public void aCsvIsReadByItsHeaderRow_quotedCellsBomAndLineEndingsAndAll() throws Exception {
        String body = "\uFEFF" + quoted("month", "note") + "\r\n"
                + quoted("01", "带,逗号") + "\r\n"
                + quoted("02", "带\"引号\"") + "\n"
                + quoted("03", "两行\n的字") + "\r\n";
        BrowserBatchInput in = BrowserBatchInput.read(csv("in.csv", body), null, flow("month"), 500);
        assertEquals(Arrays.asList("month", "note"), in.headers);
        assertEquals(3, in.rows.size());
        assertEquals(Arrays.asList("01", "带,逗号"), in.rows.get(0));
        assertEquals("带\"引号\"", in.rows.get(1).get(1));
        assertEquals("两行\n的字", in.rows.get(2).get(1));
        JsonObject inputs = in.inputs(1);
        assertEquals("只有流程的参数列供给参数（note 不是参数，留着带回去）", "{\"month\":\"02\"}", inputs.toString());
        assertEquals("in.csv", in.fileName);
    }

    @Test public void aXlsxIsReadTheSameWay_numbersStayAsWritten() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("in.xlsx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            entry(zip, "xl/workbook.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                    + "<sheets><sheet name=\"数据\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            entry(zip, "xl/_rels/workbook.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
            entry(zip, "xl/sharedStrings.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"3\"><si><t>month</t></si><si><t>note</t></si><si><t>01</t></si></sst>");
            entry(zip, "xl/worksheets/sheet1.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
                    + "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>"
                    + "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>2</v></c><c r=\"B2\"><v>45658</v></c></row>"
                    + "<row r=\"3\"><c r=\"A3\" t=\"inlineStr\"><is><t>03</t></is></c></row>"
                    + "</sheetData></worksheet>");
        }
        BrowserBatchInput in = BrowserBatchInput.read(file, "数据", flow("month"), 500);
        assertEquals(Arrays.asList("month", "note"), in.headers);
        assertEquals(2, in.rows.size());
        assertEquals("数字原样（Excel 的序列数不换算成日期）", "45658", in.rows.get(0).get(1));
        assertEquals("缺的格子补空串", Arrays.asList("03", ""), in.rows.get(1));
        assertEquals("{\"month\":\"01\"}", in.inputs(0).toString());
        assertEquals("不写 sheet 名就用第一张", "01", BrowserBatchInput.read(file, null, flow("month"), 500).inputs(0).get("month").getAsString());
        assertTrue(message(file, flow("month"), 500, "没有这张").contains("找不到sheet"));
    }

    @Test public void blankCellsMeanNotGiven_andUnknownColumnsAreNotInputs() throws Exception {
        BrowserBatchInput in = BrowserBatchInput.read(csv("in.csv", "month,note,extra\n01,x,y\n  ,,\n"), null, flow("month", "note"), 500);
        assertEquals("{\"month\":\"01\",\"note\":\"x\"}", in.inputs(0).toString());
        assertEquals("空格子 = 没给（全空的行不读）", 1, in.rows.size());
    }

    @Test public void aMissingParameterColumnIsRefusedAndSaysWhatTheFlowWants() throws Exception {
        Path file = csv("in.csv", "note\nx\n");
        assertTrue(message(file, flow("month"), 500, null).contains("输入表里没有流程要的参数「month」这一列（它要的是：month（必填）"));
        assertTrue("有这一列就行，不必只有这一列", BrowserBatchInput.read(csv("ok.csv", "note,month\nx,01\n"), null, flow("month"), 500).rows.size() == 1);
    }

    @Test public void moreRowsThanTheLimitAreRefusedBeforeAnythingRuns() throws Exception {
        StringBuilder body = new StringBuilder("month\n");
        for (int i = 0; i < 6; i++) body.append("0").append(i).append('\n');
        Path file = csv("in.csv", body.toString());
        assertTrue(message(file, flow("month"), 5, null).contains("输入表有 6 行数据，超过单批上限 5 行（browser.batchMaxRows）"));
        assertEquals("正好到上限的收下", 5, BrowserBatchInput.read(csv("five.csv", "month\n1\n2\n3\n4\n5\n"), null, flow("month"), 5).rows.size());
    }

    @Test public void duplicateOrMissingHeadersAndEmptyFilesAreRefused() throws Exception {
        assertTrue(message(csv("dup.csv", "month,month\n1,2\n"), flow("month"), 500, null).contains("输入表的列名重复了：「month」"));
        assertTrue(message(csv("nohead.csv", "month,\n1,2\n"), flow("month"), 500, null).contains("输入表第 2 列没有列名"));
        assertTrue(message(csv("empty.csv", ""), flow(), 500, null).contains("输入表是空的"));
        assertTrue(message(csv("only.csv", "month\n"), flow("month"), 500, null).contains("输入表只有列名、没有数据行"));
        assertTrue(message(tmp.getRoot().toPath().resolve("nope.csv"), flow(), 500, null).contains("找不到输入表"));
        assertTrue("只认 CSV 和 XLSX", message(csv("in.txt", "month\n1\n"), flow("month"), 500, null).contains("输入表读不出来"));
        assertTrue("引号没闭合的 CSV 不收", message(csv("bad.csv", "month\n\"01\n"), flow("month"), 500, null).contains("引号未闭合"));
    }

    @Test public void theDigestFollowsTheFileBytes() throws Exception {
        BrowserBatchInput a = BrowserBatchInput.read(csv("a.csv", "month\n01\n"), null, flow("month"), 500);
        BrowserBatchInput b = BrowserBatchInput.read(csv("b.csv", "month\n01\n"), null, flow("month"), 500);
        BrowserBatchInput c = BrowserBatchInput.read(csv("c.csv", "month\n02\n"), null, flow("month"), 500);
        assertEquals("内容一样指纹一样（文件名不同也算一样）", a.digest, b.digest);
        assertEquals(64, a.digest.length());
        assertTrue("内容变了指纹就变", !a.digest.equals(c.digest));
    }

    @Test public void aCellLongerThanTheLimitIsRefused() throws Exception {
        char[] big = new char[BrowserBatchInput.MAX_CELL + 1];
        java.util.Arrays.fill(big, 'x');
        assertTrue(message(csv("big.csv", "month\n" + new String(big) + "\n"), flow("month"), 500, null).contains("超过 " + BrowserBatchInput.MAX_CELL + " 个字符的格子"));
    }

    private static void entry(ZipOutputStream zip, String name, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
