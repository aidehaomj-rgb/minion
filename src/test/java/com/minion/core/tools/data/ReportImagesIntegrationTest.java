package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.agent.StopGate;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.chart.ChartTool;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/** 路线图 T21 的后半段：Chart 生成的 PNG 嵌入 docx_report / pptx_report。需要显式给出带 python-docx / python-pptx 的解释器
 *  （-Dminion.test.python=…），没有就跳过。 */
public class ReportImagesIntegrationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private PythonRuntime python;
    private Workspace ws;

    @Before public void setup() throws Exception {
        String exe = System.getProperty("minion.test.python", "");
        Assume.assumeTrue("Python integration requires explicit runtime", Files.isRegularFile(Paths.get(exe)));
        python = new PythonRuntime(exe);
        ws = new Workspace(tmp.getRoot().toString());
        PythonRuntime.RunResult r = python.runCode("import docx, pptx", ws.cwd(), 30);
        Assume.assumeTrue("missing python-docx / python-pptx: " + r.output, r.ok());
    }

    private void fixture(String code) throws Exception {
        PythonRuntime.RunResult r = python.runCode(code, ws.cwd(), 30);
        assertTrue(r.output, r.ok());
    }

    private static JsonObject action(String action, String... pairs) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    @Test public void chartsAreEmbeddedIntoWordAndPowerPointReports() throws Exception {
        String data = "[{\"月份\":\"1月\",\"销售额\":120},{\"月份\":\"2月\",\"销售额\":135},{\"月份\":\"3月\",\"销售额\":108}]";
        ToolResult chart = new ChartTool(ws, null).execute(action("render", "data", data, "title", "季度销售额", "outputPath", "chart.png"));
        assertTrue(chart.output, chart.ok);

        DocumentTool document = new DocumentTool(ws, python, null);
        String word = "{\"title\":\"销售分析\",\"sections\":[{\"heading\":\"一、总体\",\"status\":\"分析\",\"paragraphs\":[\"见图1。\"],"
                + "\"images\":[{\"path\":\"chart.png\",\"caption\":\"图1 季度销售额\",\"widthCm\":12}]}]}";
        ToolResult docx = document.execute(action("docx_report", "outputPath", "report.docx", "data", word));
        assertTrue(docx.output, docx.ok);
        fixture("from docx import Document\nd=Document('report.docx')\nassert len(d.inline_shapes)==1\n"
                + "assert any(p.text=='图1 季度销售额' for p in d.paragraphs)\nassert any('见图1。' in p.text for p in d.paragraphs)");
        assertTrue(Files.exists(ws.cwd().resolve("report.docx.material-state.json")));

        String deck = "{\"title\":\"销售分析\",\"subtitle\":\"2026 年度\",\"sections\":[{\"heading\":\"一、总体\",\"bullets\":[\"三月最高\",\"见图\"],"
                + "\"tables\":[[[\"月份\",\"销售额\"],[\"1月\",120]]],\"images\":[\"chart.png\"]}]}";
        ToolResult pptx = document.execute(action("pptx_report", "outputPath", "deck.pptx", "data", deck));
        assertTrue(pptx.output, pptx.ok && pptx.output.contains("共 3 页"));
        fixture("from pptx import Presentation\np=Presentation('deck.pptx')\nassert len(p.slides)==3\n"
                + "assert p.slides[0].shapes.title.text=='销售分析' and p.slides[1].placeholders[1].text_frame.text=='三月最高\\n见图'\n"
                + "assert any(sh.has_table for sh in p.slides[1].shapes)\nassert any(sh.shape_type==13 for sh in p.slides[2].shapes)");
    }

    @Test public void imagesOutsideTheWorkspaceOrNotPicturesAreRefusedAndNothingIsWritten() throws Exception {
        Files.write(ws.cwd().resolve("chart.png"), new byte[] {1});
        Files.write(ws.cwd().resolve("notes.txt"), "x".getBytes(StandardCharsets.UTF_8));
        Path outside = tmp.getRoot().toPath().getParent().resolve("outside-" + System.nanoTime() + ".png");
        Files.write(outside, new byte[] {1});
        DocumentTool document = new DocumentTool(ws, python, null);
        String section = "{\"title\":\"t\",\"sections\":[{\"heading\":\"h\",\"images\":[%s]}]}";
        for (String image : new String[] {"\"../" + outside.getFileName() + "\"", "\"notes.txt\"", "\"missing.png\""})
            assertFalse(image, document.execute(action("docx_report", "outputPath", "r.docx", "data", String.format(section, image))).ok);
        assertFalse(Files.exists(ws.cwd().resolve("r.docx")));
        Files.deleteIfExists(outside);
    }

    @Test public void reportActionsAreClassifiedAsMutationsAndValidateTheOutputExtension() throws Exception {
        DocumentTool document = new DocumentTool(ws, python, null);
        assertFalse(DocumentTool.readOnlyAction("pptx_report"));
        assertTrue(StopGate.mutationEvidence("Document", action("pptx_report", "outputPath", "a.pptx")));
        assertFalse("输出到新文件不弹确认（和 docx_report 一致：落盘前先做检查点）", document.isHighRisk(action("pptx_report", "outputPath", "fresh.pptx")));
        Files.write(ws.cwd().resolve("exists.pptx"), new byte[] {1});
        assertTrue("会覆盖已有文件才要确认", document.isHighRisk(action("pptx_report", "outputPath", "exists.pptx")));
        assertFalse(document.execute(action("pptx_report", "outputPath", "wrong.docx", "data", "{\"title\":\"t\"}")).ok);
        assertFalse(Files.exists(ws.cwd().resolve("wrong.docx")));
    }
}
