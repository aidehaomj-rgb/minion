package com.minion.gui.artifact;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** CSV/TSV → 表格（路线图 T07）：分隔符识别、带引号字段、空行、上限，纯函数 */
public class CsvTableTest {
    private static List<String> line(String text, char separator) {
        return CsvTable.split(text, separator).get(0);
    }

    @Test public void commasSemicolonsAndTabsAreToldApart() {
        assertEquals(',', CsvTable.detectSeparator("a,b,c\n1,2,3"));
        assertEquals(';', CsvTable.detectSeparator("a;b\n1;2"));
        assertEquals('\t', CsvTable.detectSeparator("a\tb\tc\n1\t2\t3"));
        assertEquals(',', CsvTable.detectSeparator("a\tb,c\n"));
        assertEquals("引号里的逗号不算，分号才是分隔符", ';', CsvTable.detectSeparator("\"a,b\";c\n"));
    }

    @Test public void quotedFieldsMayContainSeparatorsNewlinesAndDoubledQuotes() {
        assertEquals(Arrays.asList("a", "b,c", "d"), line("a,\"b,c\",d", ','));
        assertEquals(Arrays.asList("he said \"hi\"", "x"), line("\"he said \"\"hi\"\"\",x", ','));
        List<List<String>> rows = CsvTable.split("a,\"l1\nl2\"\nnext,row", ',');
        assertEquals(2, rows.size());
        assertEquals("l1\nl2", rows.get(0).get(1));
        assertEquals(Arrays.asList("next", "row"), rows.get(1));
    }

    @Test public void blankLinesAreSkippedAndLineEndingsDoNotMatter() {
        List<List<String>> rows = CsvTable.split("a,b\r\n\r\n1,2\n   \n3,4\r", ',');
        assertEquals(Arrays.asList(Arrays.asList("a", "b"), Arrays.asList("1", "2"), Arrays.asList("3", "4")), rows);
    }

    @Test public void rowsAndColumnsAreCappedAndMarkedTruncated() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < CsvTable.MAX_ROWS + 5; i++) text.append("r").append(i).append(",1\n");
        XlsxPreview.Sheet sheet = CsvTable.parse(text.toString(), "表");
        assertEquals(CsvTable.MAX_ROWS, sheet.rows.size());
        assertTrue(sheet.truncated);
        StringBuilder wide = new StringBuilder("h");
        for (int i = 0; i < CsvTable.MAX_COLUMNS + 5; i++) wide.append(',').append(i);
        wide.append("\n");
        for (int i = 0; i < 3; i++) wide.append("v").append(i).append(",2,3\n");
        XlsxPreview.Sheet capped = CsvTable.parse(wide.toString(), "宽");
        assertEquals(CsvTable.MAX_COLUMNS, capped.rows.get(0).size());
        assertEquals("列上限只裁列数，不算截断行", false, capped.truncated);
    }

    @Test public void aByteOrderMarkAndEmptyInputAreHandled() {
        assertNull(CsvTable.parse("", "空"));
        assertNull(CsvTable.parse("  \n \n", "空"));
        XlsxPreview.Sheet bom = CsvTable.parse("\uFEFFa,b\n1,2", "空");
        assertEquals("空", bom.name);
        assertEquals("BOM 不进入第一格", Arrays.asList("a", "b"), bom.rows.get(0));
        assertEquals(Arrays.asList("1", "2"), bom.rows.get(1));
    }

    @Test public void tabularMeansSeveralRowsSeveralColumnsAndANumericColumn() {
        assertTrue(CsvTable.looksTabular("月份,销量\n1月,30\n2月,45\n"));
        assertTrue(CsvTable.looksTabular("月份\t销量\n1月\t30\n2月\t45\n"));
        assertFalse("只有一列", CsvTable.looksTabular("just some prose\nsecond line\n"));
        assertFalse("没有数值列", CsvTable.looksTabular("名称,说明\n甲,完成\n乙,进行中\n"));
        assertFalse("只有一行", CsvTable.looksTabular("a,b\n"));
        assertFalse(CsvTable.looksTabular(null));
    }

    @Test public void aParsedSheetFeedsTheChartDetection() {
        XlsxPreview.Sheet sheet = CsvTable.parse("大区,销售额\n华东,128\n华北,96\n华南,70\n", "销售");
        ChartInsight.Table table = ChartInsight.detect(sheet.name, sheet.rows);
        assertEquals(0, table.categoryColumn);
        assertEquals(Arrays.asList(1), table.seriesColumns());
        assertEquals(294, ChartInsight.kpis(table, Arrays.asList(1)).get(0).sum, 0.0001);
    }
}
