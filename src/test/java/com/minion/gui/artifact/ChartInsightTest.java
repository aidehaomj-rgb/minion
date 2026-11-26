package com.minion.gui.artifact;

import com.minion.gui.artifact.ChartInsight.ChartType;
import com.minion.gui.artifact.ChartInsight.ColumnType;
import com.minion.gui.artifact.ChartInsight.Kpi;
import com.minion.gui.artifact.ChartInsight.Table;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 表格的图表洞察——数据识别（路线图 T07）：表头、数值解析、分类列与数值列、图型建议、KPI，纯函数 */
public class ChartInsightTest {
    private static List<List<String>> rows(String... lines) {
        List<List<String>> out = new ArrayList<List<String>>();
        for (String line : lines) out.add(new ArrayList<String>(Arrays.asList(line.split("\\|", -1))));
        return out;
    }

    @Test public void numbersAllowThousandsSeparatorsPercentCurrencyAndParenthesisedNegatives() {
        assertEquals(1234.5, ChartInsight.parseNumber("1,234.5"), 0.0001);
        assertEquals(12, ChartInsight.parseNumber("12%"), 0.0001);
        assertEquals(88, ChartInsight.parseNumber("¥88"), 0.0001);
        assertEquals(-3, ChartInsight.parseNumber("(3)"), 0.0001);
        assertEquals(1000, ChartInsight.parseNumber("1e3"), 0.0001);
        assertTrue(Double.isNaN(ChartInsight.parseNumber("abc")));
        assertTrue(Double.isNaN(ChartInsight.parseNumber("")));
        assertTrue(Double.isNaN(ChartInsight.parseNumber(null)));
        assertTrue(Double.isNaN(ChartInsight.parseNumber("12%增长")));
        assertTrue("浮点后缀不当数值", Double.isNaN(ChartInsight.parseNumber("12f")));
    }

    @Test public void aTextHeaderRowIsRecognisedAndNamedColumns() {
        Table table = ChartInsight.detect("销售", rows("大区|销售额|同比", "华东|128.6|+12%", "华北|96.1|", "华南|70|5%"));
        assertEquals(Arrays.asList("大区", "销售额", "同比"), table.headers);
        assertEquals(3, table.rows.size());
        assertEquals(Arrays.asList(ColumnType.TEXT, ColumnType.NUMBER, ColumnType.NUMBER), table.types);
        assertEquals("第一个文本列当分类", 0, table.categoryColumn);
        assertEquals(Arrays.asList(1, 2), table.numericColumns);
        assertEquals(128.6, table.number(0, 1), 0.0001);
        assertTrue("空格子不是数值", Double.isNaN(table.number(1, 2)));
        assertEquals("少量分类 + 两条系列 → 柱状图", ChartType.BAR, table.suggested);
    }

    @Test public void aTableWithoutAHeaderUsesColumnLettersAndAllRowsAsData() {
        Table table = ChartInsight.detect("x", rows("1|10", "2|20", "3|30"));
        assertEquals(Arrays.asList("A", "B"), table.headers);
        assertEquals(3, table.rows.size());
        assertEquals(Arrays.asList(ColumnType.NUMBER, ColumnType.NUMBER), table.types);
        assertEquals("没有文本列：第一列是编号类数值，拿来当分类", 0, table.categoryColumn);
        assertEquals(Arrays.asList(1), table.seriesColumns());
    }

    @Test public void theSuggestedChartFollowsTheShapeOfTheData() {
        List<List<String>> pie = new ArrayList<List<String>>();
        pie.add(new ArrayList<String>(Arrays.asList("分类", "数值")));
        for (int i = 0; i < 4; i++) pie.add(new ArrayList<String>(Arrays.asList("甲乙丙丁".substring(i, i + 1), String.valueOf(i + 1))));
        assertEquals("一条系列、分类不超过 8 个 → 饼图", ChartType.PIE, ChartInsight.detect("p", pie).suggested);
        List<List<String>> trend = new ArrayList<List<String>>();
        trend.add(new ArrayList<String>(Arrays.asList("月份", "销量")));
        for (int i = 1; i <= 24; i++) trend.add(new ArrayList<String>(Arrays.asList(i + "月", String.valueOf(i * 3))));
        assertEquals("行数多 → 折线图", ChartType.LINE, ChartInsight.detect("t", trend).suggested);
        Table flat = ChartInsight.detect("f", rows("名称|数量", "甲|1", "乙|2"));
        assertEquals("两行数据 → 柱状图（分类太少不画饼）", ChartType.BAR, flat.suggested);
        assertEquals(2, flat.distinctCategories());
    }

    @Test public void aTableWithoutNumbersHasNothingToPlot() {
        Table table = ChartInsight.detect("备注", rows("名称|说明", "甲|完成", "乙|进行中"));
        assertTrue(table.numericColumns.isEmpty());
        assertNull(table.suggested);
        assertTrue(table.seriesColumns().isEmpty());
        assertEquals("分类列还是能挑出来", 0, table.categoryColumn);
    }

    @Test public void mostlyNumericColumnsCountAsNumbersAndGapsAreSkipped() {
        Table table = ChartInsight.detect("d", rows("季度|收入", "Q1|100", "Q2|200", "Q3|300", "Q4|400", "Q5|500", "Q6|小计待定"));
        assertEquals(ColumnType.NUMBER, table.types.get(1));
        List<Kpi> kpis = ChartInsight.kpis(table, Arrays.asList(1));
        assertEquals(1, kpis.size());
        assertEquals("空值和文字都不计入", 5, kpis.get(0).count);
        assertEquals(1500, kpis.get(0).sum, 0.0001);
        assertEquals(300, kpis.get(0).mean, 0.0001);
        assertEquals(100, kpis.get(0).min, 0.0001);
        assertEquals(500, kpis.get(0).max, 0.0001);
    }

    @Test public void numbersAreShownWithoutUselessDecimalsAndWithGrouping() {
        assertEquals("1,234", ChartInsight.format(1234));
        assertEquals("12.35", ChartInsight.format(12.345));
        assertEquals("0", ChartInsight.format(0));
        assertEquals("-", ChartInsight.format(Double.NaN));
    }

    @Test public void duplicateHeadersGetDistinctNamesAndBlankHeadersFallBackToLetters() {
        Table table = ChartInsight.detect("d", rows("金额||金额", "1|2|3", "4|5|6"));
        assertEquals("金额", table.headers.get(0));
        assertEquals("B", table.headers.get(1));
        assertEquals("金额 · C", table.headers.get(2));
    }

    @Test public void withoutACategoryColumnRowsAreNumbered() {
        Table table = ChartInsight.detect("n", rows("数量", "1", "2"));
        assertEquals(-1, table.categoryColumn);
        assertEquals("1", table.category(0));
        assertEquals("2", table.category(1));
        assertEquals(2, table.number(1, 0), 0.0001);
        assertTrue("越界读数不抛异常", Double.isNaN(table.number(9, 9)));
    }
}
