package com.minion.core.tools.chart;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.StopGate;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** 路线图 T21：Chart——真实数据 → 柱 / 折 / 饼图的高分辨率 PNG + SVG；数据校验、缺失值、CSV/TSV 与 GBK、安全护栏。不需要 Python。 */
public class ChartToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SALES = "[{\"月份\":\"1月\",\"销售额\":120.5,\"成本\":80},{\"月份\":\"2月\",\"销售额\":135,\"成本\":null},"
            + "{\"月份\":\"3月\",\"销售额\":\"1,080\",\"成本\":900},{\"月份\":\"4月\",\"销售额\":98,\"成本\":70}]";

    private ChartTool tool() { return new ChartTool(new Workspace(tmp.getRoot().toString()), null); }

    private static JsonObject args(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private Path file(String name) { return tmp.getRoot().toPath().resolve(name); }

    private static String text(Path path) throws Exception { return new String(Files.readAllBytes(path), "UTF-8"); }

    /** 非白像素的抽样个数：确认图上真的画了东西 */
    private static long ink(Path png) throws Exception {
        BufferedImage image = ImageIO.read(png.toFile());
        long count = 0;
        for (int y = 0; y < image.getHeight(); y += 3) for (int x = 0; x < image.getWidth(); x += 3) if ((image.getRGB(x, y) & 0xFFFFFF) != 0xFFFFFF) count++;
        return count;
    }

    @Test public void rendersBarLineAndPieAtTheRequestedScaleWithMatchingSvgAndReport() throws Exception {
        ToolResult bar = tool().execute(args("data", SALES, "type", "bar", "title", "季度销售额", "outputPath", "bar.png", "scale", "2"));
        assertTrue(bar.output, bar.ok && bar.output.contains("缺失值: 1") && bar.output.contains("PNG: ") && bar.output.contains("2400×1350"));
        BufferedImage image = ImageIO.read(file("bar.png").toFile());
        assertEquals(2400, image.getWidth());
        assertEquals(1350, image.getHeight());
        assertTrue("图上要真的画了东西", ink(file("bar.png")) > 2000);
        String svg = text(file("bar.svg"));
        assertTrue(svg, svg.startsWith("<svg") && svg.contains("viewBox=\"0 0 1200 675\"") && svg.contains("季度销售额")
                && svg.contains(">销售额<") && svg.contains(">成本<") && svg.contains(">3月<") && svg.contains("<rect"));
        JsonObject report = new JsonParser().parse(text(file("bar.chart-report.json"))).getAsJsonObject();
        assertEquals("bar", report.get("type").getAsString());
        assertEquals(4, report.get("rows").getAsInt());
        assertEquals(1, report.get("missingValues").getAsInt());
        assertEquals(2, report.getAsJsonArray("series").size());
        assertTrue(report.get("pngPath").getAsString().endsWith("bar.png"));

        ToolResult pie = tool().execute(args("data", SALES, "type", "pie", "series", "销售额", "title", "占比", "outputPath", "pie.png"));
        assertTrue(pie.output, pie.ok);
        String pieSvg = text(file("pie.svg"));                          // 120.5 / 1433.5 = 8.4%
        assertTrue(pieSvg, pieSvg.contains("1月  120.5  8.4%") && pieSvg.contains("3月  1080  75.3%"));

        ToolResult line = tool().execute(args("data", SALES, "type", "line", "title", "趋势", "outputPath", "line.png", "scale", "1", "width", "800", "height", "500"));
        assertTrue(line.output, line.ok);
        BufferedImage small = ImageIO.read(file("line.png").toFile());
        assertEquals(800, small.getWidth());
        assertEquals(500, small.getHeight());
    }

    @Test public void theTypeFollowsTheShapeOfTheDataUnlessToldOtherwise() {
        assertEquals("pie", ChartData.autoType(1, 5));
        assertEquals("line", ChartData.autoType(1, 20));
        assertEquals("bar", ChartData.autoType(1, 12));
        assertEquals("bar", ChartData.autoType(2, 5));
        ToolResult auto = tool().execute(args("data", "[{\"部门\":1,\"人数\":30},{\"部门\":2,\"人数\":45},{\"部门\":3,\"人数\":12}]", "outputPath", "auto.png"));
        assertTrue(auto.output, auto.ok && auto.output.contains("类型: pie"));
    }

    @Test public void messyNumbersAreUnderstoodAndMissingValuesAreCountedNotInvented() {
        assertEquals(1234.5, ChartData.number("1,234.5"), 1e-9);
        assertEquals(12.0, ChartData.number("12%"), 1e-9);
        assertEquals(-3.0, ChartData.number("(3)"), 1e-9);
        assertEquals(88.0, ChartData.number("¥88"), 1e-9);
        for (String blank : new String[] {"", "  ", "-", "—", "null", "N/A"})
            assertTrue(blank, ChartData.blank(blank) && ChartData.number(blank) == null);
        assertEquals("解析不了的值不算空单元格", false, ChartData.blank("abc"));
        assertNull(ChartData.number("abc"));
        assertNull(ChartData.number("NaN"));
        ChartData data = ChartData.fromRows(new JsonParser().parse(SALES).getAsJsonArray(), null, null, null);
        assertEquals(Arrays.asList("1月", "2月", "3月", "4月"), data.categories);
        assertEquals("空单元格不让一列掉出数值列", Arrays.asList("销售额", "成本"), data.seriesNames);
        assertEquals(1, data.missing);
        assertNull("缺失值保持缺失，不补 0", data.series.get(1).get(1));
        assertEquals(1080.0, data.series.get(0).get(2), 1e-9);
        assertEquals("series 只取指定的列", 1, ChartData.fromRows(new JsonParser().parse(SALES).getAsJsonArray(), null, null, "成本").seriesNames.size());
    }

    @Test public void csvAndTsvFilesInGbkAreReadAndTheDelimiterIsSniffed() throws Exception {
        Files.write(file("sales.csv"), "地区,一月,二月\n华北,\"1,200\",900\n华东,1500,\n".getBytes("GBK"));
        ToolResult r = tool().execute(args("path", "sales.csv", "title", "分区销售", "outputPath", "csv.png"));
        assertTrue(r.output, r.ok && r.output.contains("行数: 2") && r.output.contains("缺失值: 1"));
        assertTrue(text(file("csv.svg")).contains("分区销售") && text(file("csv.svg")).contains(">华东<"));
        Files.write(file("sales.tsv"), "地区\t一月\t二月\n华北\t1200\t900\n华南\t800\t-\n".getBytes("UTF-8"));
        ToolResult tabs = tool().execute(args("path", "sales.tsv", "outputPath", "tsv.png"));
        assertTrue(tabs.output, tabs.ok && tabs.output.contains("缺失值: 1"));
        assertEquals("双引号包裹、\"\" 转义一个引号、引号里的逗号不拆列", Arrays.asList("a", "b\"c", "d,e"), ChartData.splitLine("a,\"b\"\"c\",\"d,e\"", ','));
    }

    @Test public void invalidDataIsRejectedBeforeAnythingIsWritten() throws Exception {
        Files.write(file("ragged.csv"), "a,b\n1,2\n3\n".getBytes("UTF-8"));
        Files.write(file("one.csv"), "a,b\n1,2\n".getBytes("UTF-8"));
        List<JsonObject> cases = Arrays.asList(
                args("data", "[{\"a\":1}]", "outputPath", "x.png"),                                               // 只有一列
                args("data", "[{\"a\":\"x\",\"b\":\"not a number\"},{\"a\":\"y\",\"b\":\"-\"}]", "outputPath", "x.png"),   // 没有数值列
                args("data", SALES, "type", "pie", "outputPath", "x.png"),                                        // 饼图只能一个序列
                args("data", SALES, "type", "pie", "series", "销售额,成本", "outputPath", "x.png"),
                args("data", "[{\"a\":\"x\",\"b\":-5},{\"a\":\"y\",\"b\":2},{\"a\":\"z\",\"b\":3}]", "type", "pie", "outputPath", "x.png"),   // 饼图不能有负数
                args("data", SALES, "type", "radar", "outputPath", "x.png"),
                args("data", SALES, "series", "不存在的列", "outputPath", "x.png"),
                args("data", SALES, "scale", "9", "outputPath", "x.png"),
                args("data", SALES, "width", "100", "outputPath", "x.png"),
                args("path", "nope.csv", "outputPath", "x.png"),
                args("path", "ragged.csv", "outputPath", "x.png"),                                               // 各行列数不一致
                args("path", "one.csv", "outputPath", "x.png"),                                                  // 只有一行数据
                args("data", "not json", "outputPath", "x.png"),
                args("data", SALES),                                                                              // 没有 outputPath
                args("data", SALES, "outputPath", "x.jpg"));
        for (JsonObject c : cases) {
            ToolResult r = tool().execute(c);
            assertFalse(c.toString(), r.ok);
            assertTrue(c.toString(), r.output.startsWith("图表生成失败，未写输出"));
            assertTrue("没有副作用", r.noSideEffect);
        }
        assertEquals("被拒绝的调用不能留下任何文件（除了夹具）", 2, Files.list(tmp.getRoot().toPath()).count());
    }

    @Test public void existingOutputsAndPathsOutsideTheWorkspaceAreRefused() throws Exception {
        Files.write(file("x.png"), new byte[] {1});
        assertFalse(tool().execute(args("data", SALES, "outputPath", "x.png")).ok);
        assertEquals("不覆盖已有文件", 1, Files.size(file("x.png")));
        assertFalse(tool().execute(args("data", SALES, "outputPath", "../outside.png")).ok);
        assertFalse(Files.exists(tmp.getRoot().toPath().getParent().resolve("outside.png")));
        ToolResult ok = tool().execute(args("data", SALES, "outputPath", "ok.png"));
        assertTrue(ok.output, ok.ok && ok.output.contains("ok.svg") && ok.output.contains("ok.chart-report.json"));
        assertTrue(Files.exists(file("ok.svg")) && Files.exists(file("ok.chart-report.json")));
    }

    @Test public void metadataIsConservativeAndTheHelpActionIsReadOnly() {
        ChartTool tool = tool();
        assertTrue(ChartTool.readOnlyAction("help") && !ChartTool.readOnlyAction("render"));
        assertTrue(ToolExecutionGuard.readOnly("Chart", args("action", "help")));
        assertFalse(ToolExecutionGuard.readOnly("Chart", args("action", "render", "outputPath", "a.png")));
        assertTrue("画图是对用户文件的变更，可以当完成证据", StopGate.mutationEvidence("Chart", args("action", "render", "outputPath", "a.png")));
        ToolResult help = tool.execute(args("action", "help"));
        assertTrue(help.output, help.ok && help.output.contains("data=[") && help.output.contains("饼图"));
        assertTrue(tool.execute(args("action", "teleport")).output.contains("支持 help/render"));
    }

    @Test public void theSvgEscapesTextAndAxisLabelsAreNiceNumbers() throws Exception {
        assertEquals("1", ChartRenderer.format(1.0));
        assertEquals("1234.5", ChartRenderer.format(1234.5));
        assertEquals("25万", ChartRenderer.format(250000));
        assertEquals("1亿", ChartRenderer.format(100000000));
        assertEquals("-3", ChartRenderer.format(-2.999999));
        assertEquals(2.0, ChartRenderer.niceStep(1.7), 1e-9);
        assertEquals(0.5, ChartRenderer.niceStep(0.42), 1e-9);
        assertEquals(10.0, ChartRenderer.niceStep(9), 1e-9);
        assertEquals("a &amp; b &lt;c&gt;", ChartCanvas.Svg.escape("a & b <c>"));
        ToolResult r = tool().execute(args("data", "[{\"a<b>\":1,\"v\":2},{\"a<b>\":2,\"v\":3}]", "title", "A&B <报告>", "outputPath", "e.png"));
        assertTrue(r.output, r.ok);
        String svg = text(file("e.svg"));
        assertTrue(svg, svg.contains("A&amp;B &lt;报告&gt;") && svg.contains(">1</text>") && svg.contains(">2</text>"));
    }
}
