package com.minion.gui.chat;

import com.minion.core.agent.FileEvidence;
import com.minion.core.agent.TaskState;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/** 交付物的元信息（路线图 T06）：格式徽标、体积、结构摘要与“已核验”判定，纯 Java */
public class DeliverableMetaTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void zip(Path file, String... entries) throws Exception {
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file.toFile()))) {
            for (int i = 0; i < entries.length; i += 2) {
                out.putNextEntry(new ZipEntry(entries[i]));
                out.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
    }

    private static String word(String body) {
        return "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>" + body + "</w:body></w:document>";
    }

    @Test public void formatBadgeComesFromTheExtensionAndFallsBackToData() throws Exception {
        assertEquals("DOCX", DeliverableMeta.formatLabel("周报.docx"));
        assertEquals("XLSX", DeliverableMeta.formatLabel("DATA.XLSX".toLowerCase()));
        assertEquals("FILE", DeliverableMeta.formatLabel("README"));
        assertEquals("FILE", DeliverableMeta.formatLabel("archive.bundle"));
        assertEquals("doc", DeliverableMeta.formatClass("a.docx"));
        assertEquals("sheet", DeliverableMeta.formatClass("a.csv"));
        assertEquals("slide", DeliverableMeta.formatClass("a.pptx"));
        assertEquals("pdf", DeliverableMeta.formatClass("a.ofd"));
        assertEquals("data", DeliverableMeta.formatClass("a.json"));
        assertEquals("345 B", DeliverableMeta.size(345));
        assertEquals("12 KB", DeliverableMeta.size(12 * 1024));
        assertEquals("1.2 MB", DeliverableMeta.size(1_234_567));
        assertEquals("", DeliverableMeta.size(-1));
    }

    /** DOCX：表格、标题级别（Word 中文“标题 1”与生成器“Heading1”都认）与段落数；属性节点不算段落 */
    @Test public void docxSummaryCountsTablesHeadingsAndParagraphs() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("周报.docx");
        String body = ""
                + "<w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr><w:r><w:t>一、总览</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>正文</w:t></w:r></w:p>"
                + "<w:p><w:pPr><w:pStyle w:val=\"标题 2\"/></w:pPr><w:r><w:t>华东</w:t></w:r></w:p>"
                + "<w:tbl><w:tblPr><w:tblStyle w:val=\"a\"/></w:tblPr><w:tblGrid><w:gridCol/></w:tblGrid>"
                + "<w:tr><w:tc><w:tcPr/><w:p><w:r><w:t>128.6</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"
                + "<w:p><w:pPr><w:pStyle w:val=\"Normal\"/></w:pPr><w:r><w:t>结尾</w:t></w:r></w:p>";
        zip(file, "[Content_Types].xml", "<Types/>", "word/document.xml", word(body));
        assertEquals("1 张表格 · 2 节 · 5 段", DeliverableMeta.describe(file));
        assertEquals("只统计 <w:p> 与 <w:p …>，不把 <w:pPr>/<w:pStyle> 算进去", 5, DeliverableMeta.countOpens(body, "<w:p"));
    }

    @Test public void xlsxSummaryCountsSheetsAndTheFirstSheetRange() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("销售.xlsx");
        zip(file,
                "xl/workbook.xml", "<workbook><sheets><sheet name=\"明细\" sheetId=\"1\"/><sheet name=\"汇总\" sheetId=\"2\"/></sheets></workbook>",
                "xl/worksheets/sheet1.xml", "<worksheet><dimension ref=\"A1:AA200\"/><sheetData><row r=\"1\"/></sheetData></worksheet>");
        assertEquals("2 张工作表 · 首表 200 行 × 27 列", DeliverableMeta.describe(file));
        assertArrayEquals(new int[] {1, 1}, DeliverableMeta.cellRef("A1"));
        assertArrayEquals(new int[] {0, 0}, DeliverableMeta.cellRef("坏了"));
    }

    @Test public void pptxPdfCsvAndTextSummaries() throws Exception {
        Path pptx = tmp.getRoot().toPath().resolve("汇报.pptx");
        zip(pptx, "ppt/presentation.xml", "<p/>", "ppt/slides/slide1.xml", "<p:sld/>",
                "ppt/slides/slide2.xml", "<p:sld/>", "ppt/slides/_rels/slide1.xml.rels", "<r/>",
                "ppt/slides/slide10.xml", "<p:sld/>");
        assertEquals("3 页", DeliverableMeta.describe(pptx));

        Path pdf = tmp.getRoot().toPath().resolve("通知.pdf");
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.save(pdf.toFile());
        }
        assertEquals("3 页", DeliverableMeta.describe(pdf));

        Path csv = tmp.getRoot().toPath().resolve("data.csv");
        Files.write(csv, "大区,销售额,备注\n华东,128.6,\"含,引号\"\n华北,96.1,无".getBytes(StandardCharsets.UTF_8));
        assertEquals("首行引号里的逗号不算列；末行没有换行符也算一行", "3 行 × 3 列", DeliverableMeta.describe(csv));

        Path text = tmp.getRoot().toPath().resolve("notes.md");
        Files.write(text, "a\nb\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("2 行", DeliverableMeta.describe(text));
        assertEquals("", DeliverableMeta.describe(tmp.getRoot().toPath().resolve("不存在.docx")));
    }

    @Test public void unreadableOrOversizedFilesYieldNoStructureInsteadOfFailing() throws Exception {
        Path broken = tmp.getRoot().toPath().resolve("坏了.docx");
        Files.write(broken, "这不是 zip".getBytes(StandardCharsets.UTF_8));
        assertEquals("", DeliverableMeta.describe(broken));
        assertEquals("", DeliverableMeta.describe(tmp.getRoot().toPath().resolve("图.png")));
        assertTrue(DeliverableMeta.MAX_STRUCTURE_BYTES > 1024 * 1024);
        assertNull("文件不存在时没有卡片", DeliverableMeta.quick(tmp.getRoot().toPath().resolve("没有.xlsx"), null, 0));
    }

    private static TaskState.Evidence verification(String path, boolean success, long time) {
        TaskState.Evidence evidence = new TaskState.Evidence();
        evidence.tool = "ArtifactVerification";
        evidence.success = success;
        evidence.time = time;
        if (path != null) {
            evidence.file = new FileEvidence();
            evidence.file.path = path;
        }
        return evidence;
    }

    /** 校验盾牌只反映真实证据：成功、路径一致、核验时间不早于产物的最近修改时间 */
    @Test public void theShieldRequiresFreshSuccessfulEvidenceForTheSameFile() throws Exception {
        Path file = tmp.newFile("报告.docx").toPath();
        List<TaskState.Evidence> evidence = new ArrayList<TaskState.Evidence>();
        assertFalse("没有证据就没有盾牌", DeliverableMeta.verified(evidence, file, 0));

        evidence.add(verification(file.toString(), true, 100));
        assertTrue(DeliverableMeta.verified(evidence, file, 0));
        assertTrue(DeliverableMeta.verified(evidence, file, 100));
        assertFalse("核验之后文件又改过：旧证据不算", DeliverableMeta.verified(evidence, file, 101));

        List<TaskState.Evidence> other = new ArrayList<TaskState.Evidence>();
        other.add(verification(tmp.newFile("别的.docx").toString(), true, 100));
        assertFalse("证据指向别的文件", DeliverableMeta.verified(other, file, 0));

        List<TaskState.Evidence> failed = new ArrayList<TaskState.Evidence>();
        failed.add(verification(file.toString(), false, 100));
        assertFalse("失败的核验不算", DeliverableMeta.verified(failed, file, 0));

        List<TaskState.Evidence> unrelated = new ArrayList<TaskState.Evidence>();
        TaskState.Evidence write = new TaskState.Evidence();
        write.tool = "Write";
        write.success = true;
        unrelated.add(write);
        assertFalse("别的工具的成功不等于核验过", DeliverableMeta.verified(unrelated, file, 0));
    }

    @Test public void quickInfoCarriesBadgeSizeAndVerificationWhileStructureArrivesLater() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("说明.MD");
        Files.write(file, "a\nb\nc".getBytes(StandardCharsets.UTF_8));
        DeliverableMeta.Info info = DeliverableMeta.quick(file, null, 0);
        assertNotNull(info);
        assertEquals("MD", info.label);
        assertEquals("data", info.styleClass);
        assertEquals("5 B", info.size);
        assertEquals("结构摘要还没算出来时只显示体积", "5 B", info.detail());
        assertFalse(info.verified);

        final String[] structure = new String[1];
        DeliverableMeta.describeAsync(file, value -> structure[0] = value);
        long deadline = System.currentTimeMillis() + 10_000;
        while (structure[0] == null && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertEquals("3 行", structure[0]);
        assertEquals("3 行 · 5 B", new DeliverableMeta.Info(info.path, info.name, info.label, info.styleClass,
                info.size, structure[0], false).detail());
    }
}
