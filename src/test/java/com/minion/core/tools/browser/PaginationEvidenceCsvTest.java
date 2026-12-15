package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 分页收下来的记录合并成 CSV 的那部分（内网浏览器方案 BR7）：列按表头的名字对齐、重复的主键不进表、
 * 公式注入的转义和 table_export 同一套、JSON 证据里带上每页的表头和每行的格子。不要 Chrome。
 */
public class PaginationEvidenceCsvTest {
    private static final String[] NAMES = {"工号", "姓名"};

    private static JsonObject page(String marker, String[] header, String[]... rows) {
        JsonObject page = new JsonObject();
        page.addProperty("marker", marker);
        page.addProperty("url", "http://oa/list?page=" + marker);
        JsonArray h = new JsonArray();
        for (String s : header) h.add(s);
        page.add("header", h);
        JsonArray list = new JsonArray();
        for (String[] cells : rows) {
            JsonObject row = new JsonObject();
            row.addProperty("key", cells[0]);
            row.addProperty("text", String.join(" | ", cells));
            JsonArray c = new JsonArray();
            for (String s : cells) c.add(s);
            row.add("cells", c);
            list.add(row);
        }
        page.add("rows", list);
        return page;
    }

    private static List<String> lines(JsonArray table) {
        List<String> out = new ArrayList<String>();
        for (com.google.gson.JsonElement line : table) {
            StringBuilder joined = new StringBuilder();
            for (com.google.gson.JsonElement cell : line.getAsJsonArray()) joined.append(joined.length() > 0 ? "," : "").append(cell.getAsString());
            out.add(joined.toString());
        }
        return out;
    }

    private static JsonArray records(PaginationEvidence evidence, boolean exhausted) throws Exception {
        return evidence.report(exhausted, -1, -1, -1).getAsJsonArray("records");
    }

    @Test public void columnsAreAlignedByHeaderNameAcrossPages() throws Exception {
        PaginationEvidence e = new PaginationEvidence();
        assertTrue(e.add(page("1", NAMES, new String[]{"1", "张三"})));
        assertTrue(e.add(page("2", new String[]{"姓名", "工号"}, new String[]{"李四", "2"})));                         // 第二页的列序反了
        assertTrue(e.add(page("3", new String[]{"工号", "姓名", "备注"}, new String[]{"3", "王五", "新入职"}, new String[]{"4", "赵六", ""})));   // 第三页多一列
        List<String> lines = lines(PaginationEvidence.csvTable(records(e, true)));
        assertEquals(Arrays.asList("工号,姓名,备注", "1,张三,", "2,李四,", "3,王五,新入职", "4,赵六,"), lines);
    }

    @Test public void aRepeatedKeyIsLeftOutOfTheTableAndReported() throws Exception {
        PaginationEvidence e = new PaginationEvidence();
        assertTrue(e.add(page("1", NAMES, new String[]{"1", "张三"})));
        assertFalse("这一页里有重复的主键：不算新增覆盖", e.add(page("2", NAMES, new String[]{"1", "张三（又是他）"}, new String[]{"2", "李四"})));
        JsonObject report = e.report(false, -1, -1, -1);
        assertEquals("duplicate_record", report.get("reason").getAsString());
        assertEquals("[\"1\"]", report.get("duplicateKeys").toString());
        List<String> lines = lines(PaginationEvidence.csvTable(report.getAsJsonArray("records")));
        assertEquals("重复的那行只有第一次收下来的那份；同一页里不重复的照常收", Arrays.asList("工号,姓名", "1,张三", "2,李四"), lines);
    }

    @Test public void withoutAHeaderOrWithMismatchedCellsItRefusesToGuess() throws Exception {
        PaginationEvidence noHeader = new PaginationEvidence();
        assertTrue(noHeader.add(page("1", new String[0], new String[]{"1", "张三"})));
        try { PaginationEvidence.csvTable(records(noHeader, true)); fail("没有表头不该硬合并"); }
        catch (IOException refused) { assertTrue(refused.getMessage(), refused.getMessage().contains("没有表头")); }
        PaginationEvidence mismatched = new PaginationEvidence();
        assertTrue(mismatched.add(page("1", new String[]{"工号"}, new String[]{"1", "张三"})));
        try { PaginationEvidence.csvTable(records(mismatched, true)); fail("表头和格子对不上不该硬合并"); }
        catch (IOException refused) { assertTrue(refused.getMessage(), refused.getMessage().contains("对不上")); }
    }

    @Test public void formulaLikeCellsAreEscapedTheSameWayAsTableExport() throws Exception {
        PaginationEvidence e = new PaginationEvidence();
        assertTrue(e.add(page("1", new String[]{"工号", "部门"}, new String[]{"1", "=SUM(1+1)"}, new String[]{"2", "+86"}, new String[]{"3", "-1"},
                new String[]{"4", "@cmd"}, new String[]{"5", "带,逗号和\"引号\""})));
        String csv = BrowserActionTool.tableCsv(PaginationEvidence.csvTable(records(e, true)));
        assertTrue(csv, csv.contains("\"'=SUM(1+1)\"") && csv.contains("'+86\"") && csv.contains("'-1\"") && csv.contains("'@cmd\""));
        assertTrue(csv, csv.contains("\"带,逗号和\"\"引号\"\"\""));
    }

    @Test public void theJsonEvidenceCarriesTheHeaderOfEachPageAndTheCellsOfEachRow() throws Exception {
        PaginationEvidence e = new PaginationEvidence();
        assertTrue(e.add(page("1", NAMES, new String[]{"1", "张三"})));
        JsonObject report = e.report(true, -1, -1, -1);
        assertEquals("[\"工号\",\"姓名\"]", report.getAsJsonArray("pages").get(0).getAsJsonObject().get("header").toString());
        JsonObject record = report.getAsJsonArray("records").get(0).getAsJsonObject();
        assertEquals("[\"1\",\"张三\"]", record.get("cells").toString());
        assertEquals("[\"工号\",\"姓名\"]", record.get("header").toString());
        assertEquals("原来的文字还在", "1 | 张三", record.get("text").getAsString());
    }
}
