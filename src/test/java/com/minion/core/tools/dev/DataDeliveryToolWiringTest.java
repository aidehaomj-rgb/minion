package com.minion.core.tools.dev;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/**
 * 总审返工 P1-4 生产接线：模型入口 ArtifactVerification action=data，
 * 由工具自己的 execute 调到 ArtifactVerifier.data 再到 DataDeliveryVerifier（测试只调工具的 execute）。
 */
public class DataDeliveryToolWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String GOOD = "销售统计报告\n行数: 4\n总计: 161\n华东小计: 121\n华南小计: 40";
    private static final String SPEC = "行数=4;总计=161;华东=121;华南=40";
    private static final String S_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    private Path root;
    private Workspace workspace;
    private ArtifactVerificationTool tool;

    private void setup() throws Exception {
        root = tmp.newFolder().toPath();
        workspace = new Workspace(root.toString());
        tool = new ArtifactVerificationTool(workspace);
    }

    private Path docx(String name, String paragraphs) throws IOException {
        StringBuilder body = new StringBuilder();
        for (String p : paragraphs.split("\n"))
            body.append("<w:p><w:r><w:t xml:space='preserve'>").append(esc(p)).append("</w:t></w:r></w:p>");
        return zip(name, "word/document.xml",
                "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'><w:body>" + body + "</w:body></w:document>");
    }

    private Path xlsx(String name, String sheet, String[][] rows) throws IOException {
        StringBuilder data = new StringBuilder("<sheetData>");
        for (int r = 0; r < rows.length; r++) {
            data.append("<row>");
            for (int c = 0; c < rows[r].length; c++) {
                String ref = "" + (char) ('A' + c) + (r + 1), v = rows[r][c];
                data.append("<c r='").append(ref).append("'").append(v.matches("-?\\d+(?:\\.\\d+)?") ? "" : " t='inlineStr'").append(">");
                data.append(v.matches("-?\\d+(?:\\.\\d+)?") ? "<v>" + v + "</v>" : "<is><t>" + esc(v) + "</t></is>");
                data.append("</c>");
            }
            data.append("</row>");
        }
        data.append("</sheetData>");
        return zip(name,
                "xl/workbook.xml", "<workbook xmlns='" + S_NS + "' xmlns:r='" + R_NS + "'><sheets><sheet name='" + sheet + "' r:id='r1'/></sheets></workbook>",
                "xl/_rels/workbook.xml.rels", "<Relationships xmlns='http://schemas.openxmlformats.org/package/2006/relationships'><Relationship Id='r1' Type='" + R_NS + "/worksheet' Target='worksheets/sheet1.xml'/></Relationships>",
                "xl/worksheets/sheet1.xml", "<worksheet xmlns='" + S_NS + "'>" + data + "</worksheet>");
    }

    private Path zip(String name, String... entries) throws IOException {
        Path file = root.resolve(name);
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(file))) {
            for (int i = 0; i < entries.length; i += 2) {
                z.putNextEntry(new ZipEntry(entries[i]));
                z.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return file;
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static JsonObject args(String path, String spec) {
        JsonObject a = new JsonObject();
        a.addProperty("action", "data");
        a.addProperty("path", path);
        a.addProperty("stableMs", 100);
        if (spec != null) a.addProperty("expectedText", spec);
        return a;
    }

    private static JsonObject run(ArtifactVerificationTool tool, JsonObject args) {
        ToolResult r = tool.execute(args);
        JsonObject out = new JsonParser().parseString(r.output).getAsJsonObject();
        out.addProperty("okInTest", r.ok);
        return out;
    }

    private static String status(JsonObject out) { return out.get("status").getAsString(); }
    private static JsonObject facts(JsonObject out) { return out.getAsJsonObject("facts"); }
    private static JsonObject data(JsonObject out) { return facts(out).getAsJsonObject("data"); }

    @Test public void explicitExpectationsAreCheckedByTheVerifierBehindTheToolEntry() throws Exception {
        setup();
        Path good = docx("报告.docx", GOOD);
        JsonObject ok = run(tool, args("报告.docx", SPEC));
        assertTrue(ok.toString(), ok.get("okInTest").getAsBoolean());
        assertEquals("passed", status(ok));
        assertEquals("VERIFIED", data(ok).get("status").getAsString());
        assertEquals("161", data(ok).get("reportedTotal").getAsString());
        assertEquals("121", data(ok).getAsJsonObject("reportedSubtotals").get("华东").getAsString());
        // 回执绑定的是核验时的那个文件版本
        assertEquals(ArtifactVerifier.sha256(good), facts(ok).get("sha256").getAsString());
        assertEquals("data_report_core_numbers_vs_independent_truth", facts(ok).get("scope").getAsString());

        // 篡改总计：工具回执是失败，不是通过
        docx("篡改.docx", GOOD.replace("总计: 161", "总计: 1610"));
        JsonObject tampered = run(tool, args("篡改.docx", SPEC));
        assertFalse(tampered.toString(), tampered.get("okInTest").getAsBoolean());
        assertEquals("failed", status(tampered));
        assertEquals("MISMATCH", data(tampered).get("status").getAsString());
        assertTrue(data(tampered).get("differences").toString(), data(tampered).get("differences").toString().contains("总计"));

        // 小计行缺失：不因为只给了期望就放过
        docx("缺小计.docx", GOOD.replace("\n华南小计: 40", ""));
        JsonObject missing = run(tool, args("缺小计.docx", SPEC));
        assertFalse(missing.toString(), missing.get("okInTest").getAsBoolean());
        assertEquals("MISSING_COLUMN", data(missing).get("status").getAsString());
    }

    @Test public void csvTruthIsRecomputedByTheHostAndSubstringCoincidenceNeverPasses() throws Exception {
        setup();
        Files.write(root.resolve("sales.csv"), ("品名,类别,金额\r\n电路板,华东,100.25\r\n连接器,华东,20.75\r\n"
                + "电源,华南,50.00\r\n传感器,华南,-10.00\r\n").getBytes(StandardCharsets.UTF_8));
        docx("报告.docx", GOOD);
        JsonObject ok = run(tool, args("报告.docx", "csv:sales.csv,金额,类别"));
        assertTrue(ok.toString(), ok.get("okInTest").getAsBoolean());
        assertEquals("VERIFIED", data(ok).get("status").getAsString());
        assertEquals("CSV", data(ok).get("truthSource").getAsString());

        // 审查举例：前文引用的 121 不能替下一行写错的「华东小计: 999」过关
        docx("假阳性.docx", "销售统计报告\n行数: 4\n分组 华东 的计划数为 121（见附表）\n总计: 161\n华东小计: 999\n华南小计: 40");
        JsonObject trick = run(tool, args("假阳性.docx", "csv:sales.csv,金额,类别"));
        assertFalse(trick.toString(), trick.get("okInTest").getAsBoolean());
        assertEquals("MISMATCH", data(trick).get("status").getAsString());
        assertEquals("999", data(trick).getAsJsonObject("reportedSubtotals").get("华东").getAsString());

        // 源表在工作区外：拒绝，不读外部文件
        Path outside = tmp.newFolder().toPath().resolve("outside.csv");
        Files.write(outside, "品名,类别,金额\r\nx,华东,1\r\n".getBytes(StandardCharsets.UTF_8));
        JsonObject escaped = run(tool, args("报告.docx", "csv:" + outside.toString().replace('\\', '/') + ",金额,类别"));
        assertFalse(escaped.toString(), escaped.get("okInTest").getAsBoolean());
        assertEquals("unknown", status(escaped));
        assertTrue(escaped.toString(), !escaped.has("facts") || !facts(escaped).has("data"));
        assertTrue(escaped.get("reason").getAsString(), escaped.get("reason").getAsString().contains("路径未获授权"));
    }

    @Test public void missingOrMalformedSpecReturnsTheUsageInsteadOfPassing() throws Exception {
        setup();
        docx("报告.docx", GOOD);
        JsonObject none = run(tool, args("报告.docx", null));
        assertFalse(none.toString(), none.get("okInTest").getAsBoolean());
        assertEquals("unknown", status(none));
        assertTrue(none.get("reason").getAsString(), none.get("reason").getAsString().contains("行数=4")
                && none.get("reason").getAsString().contains("csv:"));
        String[] bad = {"随便写的", "总计=161", "行数=四"};
        String[] expected = {"标签=数值", "行数", "数字"};
        for (int i = 0; i < bad.length; i++) {
            JsonObject out = run(tool, args("报告.docx", bad[i]));
            assertFalse(out.toString(), out.get("okInTest").getAsBoolean());
            assertTrue(out.get("reason").getAsString(), out.get("reason").getAsString().contains(expected[i]));
            assertTrue(out.toString(), !out.has("facts") || !facts(out).has("data"));
        }
    }

    @Test public void dataActionIsReadOnlyAndNotHighRisk() throws Exception {
        assertTrue(ArtifactVerificationTool.readOnlyAction("data"));
        JsonObject args = args("报告.docx", SPEC);
        assertFalse(new ArtifactVerificationTool(new Workspace(tmp.newFolder().toPath().toString())).isHighRisk(args));
        assertTrue(ToolExecutionGuard.readOnly("ArtifactVerification", args));
    }

    @Test public void xlsxLabelRowsVerifyThroughTheToolWithoutCellMapping() throws Exception {
        setup();
        xlsx("汇总.xlsx", "汇总", new String[][]{
                {"指标", "数值"}, {"行数", "4"}, {"总计", "161"}, {"华东小计", "121"}, {"华南小计", "40"}});
        JsonObject ok = run(tool, args("汇总.xlsx", SPEC + ";sheet=汇总"));
        assertTrue(ok.toString(), ok.get("okInTest").getAsBoolean());
        assertEquals("VERIFIED", data(ok).get("status").getAsString());
        assertEquals(Long.valueOf(4), Long.valueOf(data(ok).get("reportedRowCount").getAsLong()));

        xlsx("错值.xlsx", "汇总", new String[][]{
                {"指标", "数值"}, {"行数", "4"}, {"总计", "161"}, {"华东小计", "999"}, {"华南小计", "40"}});
        JsonObject bad = run(tool, args("错值.xlsx", SPEC));
        assertFalse(bad.toString(), bad.get("okInTest").getAsBoolean());
        assertEquals("MISMATCH", data(bad).get("status").getAsString());
    }
}
