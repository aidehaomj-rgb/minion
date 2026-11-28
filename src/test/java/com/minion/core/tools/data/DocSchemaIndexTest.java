package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

/** 路线图 T18：DocSchemaIndex——Word 章节树、Excel 表头与列类型、PDF 书签、PPT 标题；缓存、目录摘要、工具入口与预热。 */
public class DocSchemaIndexTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String DOCREL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    private Path zip(String name, Map<String, String> entries, Map<String, byte[]> binaries) throws IOException {
        Path file = tmp.getRoot().toPath().resolve(name);
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, String> e : entries.entrySet()) put(out, e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
            if (binaries != null) for (Map.Entry<String, byte[]> e : binaries.entrySet()) put(out, e.getKey(), e.getValue());
        }
        return file;
    }
    private static void put(ZipOutputStream out, String name, byte[] data) throws IOException {
        out.putNextEntry(new ZipEntry(name)); out.write(data); out.closeEntry();
    }

    private Path docx(String name, String body, String styles, int images) throws IOException {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"
                + body + "</w:body></w:document>");
        if (styles != null) entries.put("word/styles.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" + styles + "</w:styles>");
        Map<String, byte[]> binaries = new HashMap<String, byte[]>();
        for (int i = 1; i <= images; i++) binaries.put("word/media/image" + i + ".png", new byte[] {1, 2, 3});
        return zip(name, entries, binaries);
    }
    private static String p(String style, String text) {
        String pr = style == null ? "" : "<w:pPr><w:pStyle w:val=\"" + style + "\"/></w:pPr>";
        return "<w:p>" + pr + "<w:r><w:t>" + text + "</w:t></w:r></w:p>";
    }

    @Test public void wordHeadingsComeFromStyleNamesOrOutlineLevels() throws Exception {
        String styles = "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>"
                + "<w:style w:type=\"paragraph\" w:styleId=\"cn2\"><w:name w:val=\"标题 2\"/></w:style>"
                + "<w:style w:type=\"paragraph\" w:styleId=\"lvl3\"><w:name w:val=\"My Own Level\"/><w:pPr><w:outlineLvl w:val=\"2\"/></w:pPr></w:style>";
        String body = p("Heading1", "一、项目背景") + p("cn2", "（一）现状") + p(null, "正文段落")
                + "<w:tbl><w:tr><w:tc>" + p(null, "单元格") + "</w:tc></w:tr></w:tbl>" + p("lvl3", "自定义级别三");
        Path file = docx("报告.docx", body, styles, 2);
        String text = DocSchemaIndex.describe(file);
        assertTrue(text, text.startsWith("【Word】章节 3 · 段落 5 · 表格 1 · 图片 2"));
        assertTrue(text, text.contains("\n  H1 一、项目背景"));
        assertTrue(text, text.contains("\n    H2 （一）现状"));
        assertTrue(text, text.contains("\n      H3 自定义级别三"));
        assertFalse("正文段落不是标题", text.contains("正文段落"));
    }

    @Test public void wordWithoutHeadingStylesSaysSoAndClipsLongHeadings() throws Exception {
        Path plain = docx("plain.docx", p(null, "只有正文") + p(null, "第二段"), null, 0);
        String text = DocSchemaIndex.describe(plain);
        assertTrue(text, text.contains("未检测到标题样式") && text.contains("首段：只有正文"));
        String longTitle = "这是一个特别特别长的标题需要被截断掉后面多余的部分以保持大纲紧凑";
        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= DocSchemaReader.MAX_HEADINGS + 5; i++) many.append(p("Heading1", i % 7 == 0 ? longTitle + longTitle + longTitle : "标题" + i));
        String clipped = DocSchemaIndex.describe(docx("many.docx", many.toString(), "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>", 0));
        assertTrue(clipped, clipped.contains("章节 " + (DocSchemaReader.MAX_HEADINGS + 5) + " "));
        assertTrue(clipped, clipped.contains("只列前 " + DocSchemaReader.MAX_HEADINGS + " 条"));
        assertTrue(clipped, clipped.contains("…"));
        for (String line : clipped.split("\n")) assertTrue("条目最多 80 个字符: " + line, line.length() <= "  H1 ".length() + 80);
        assertEquals(DocSchemaReader.MAX_HEADINGS + 1, clipped.split("\n").length);     // 说明行 + 400 条
    }

    @Test public void excelHeaderAndColumnTypesFollowCellCoordinatesNotCellOrder() throws Exception {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("xl/workbook.xml", "<workbook xmlns=\"" + MAIN + "\" xmlns:r=\"" + DOCREL + "\"><sheets><sheet name=\"销售明细\" sheetId=\"1\" r:id=\"rId1\"/><sheet name=\"空表\" sheetId=\"2\" r:id=\"rId2\"/></sheets></workbook>");
        entries.put("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Target=\"worksheets/sheet1.xml\"/><Relationship Id=\"rId2\" Target=\"worksheets/sheet2.xml\"/></Relationships>");
        entries.put("xl/styles.xml", "<styleSheet xmlns=\"" + MAIN + "\"><numFmts count=\"1\"><numFmt numFmtId=\"164\" formatCode=\"yyyy\\-mm\\-dd\"/></numFmts>"
                + "<cellXfs count=\"3\"><xf numFmtId=\"0\"/><xf numFmtId=\"164\"/><xf numFmtId=\"4\"/></cellXfs></styleSheet>");
        entries.put("xl/sharedStrings.xml", "<sst xmlns=\"" + MAIN + "\"><si><t>日期</t></si><si><t>金额</t></si><si><t>备注</t></si><si><t>2024-01-05</t></si></sst>");
        entries.put("xl/worksheets/sheet1.xml", "<worksheet xmlns=\"" + MAIN + "\"><sheetData>"
                + "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c><c r=\"D1\" t=\"s\"><v>2</v></c></row>"
                + "<row r=\"2\"><c r=\"A2\" s=\"1\"><v>45296</v></c><c r=\"B2\" s=\"2\"><v>1200.5</v></c><c r=\"D2\" t=\"s\"><v>3</v></c></row>"
                + "<row r=\"3\"><c r=\"A3\" s=\"1\"><v>45297</v></c><c r=\"B3\"><v>3</v></c></row>"
                + "</sheetData></worksheet>");
        entries.put("xl/worksheets/sheet2.xml", "<worksheet xmlns=\"" + MAIN + "\"><sheetData/></worksheet>");
        Path file = zip("销售.xlsx", entries, null);
        String text = DocSchemaIndex.describe(file);
        assertTrue(text, text.startsWith("【Excel】2 个工作表"));
        assertTrue(text, text.contains("销售明细（3 行，表头 4 列）"));
        assertTrue(text, text.contains("A 日期 [日期] 如：45296"));
        assertTrue(text, text.contains("B 金额 [整数（混合）] 如：1200.5"));
        assertTrue(text, text.contains("C (无表头) [空]"));                      // C 列整列没内容
        assertTrue(text, text.contains("D 备注 [文本] 如：2024-01-05"));
        assertTrue(text, text.contains("空表（0 行，空表）"));
    }

    @Test public void pdfReportsPagesTextLayerAndBookmarksWithPageNumbers() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("spec.pdf");
        try (PDDocument doc = new PDDocument()) {
            for (int i = 1; i <= 3; i++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                if (i != 2) {
                    try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                        stream.beginText(); stream.setFont(PDType1Font.HELVETICA, 12); stream.newLineAtOffset(50, 700);
                        stream.showText("page " + i + " body text"); stream.endText();
                    }
                }
            }
            PDDocumentOutline outline = new PDDocumentOutline();
            doc.getDocumentCatalog().setDocumentOutline(outline);
            PDOutlineItem chapter = new PDOutlineItem(); chapter.setTitle("Chapter One"); chapter.setDestination(doc.getPage(1));
            PDOutlineItem section = new PDOutlineItem(); section.setTitle("1.1 Section"); section.setDestination(doc.getPage(2));
            chapter.addLast(section);
            outline.addLast(chapter);
            PDOutlineItem second = new PDOutlineItem(); second.setTitle("Chapter Two"); second.setDestination(doc.getPage(2));
            outline.addLast(second);
            chapter.openNode();
            doc.save(file.toFile());
        }
        String text = DocSchemaIndex.describe(file);
        assertTrue(text, text.startsWith("【PDF】3 页 · 有文字层 · 书签 3 条"));
        assertTrue(text, text.contains("\n  L1 Chapter One (p2)"));
        assertTrue(text, text.contains("\n    L2 1.1 Section (p3)"));
        assertTrue(text, text.contains("\n  L1 Chapter Two (p3)"));

        Path scanned = tmp.getRoot().toPath().resolve("scan.pdf");
        try (PDDocument doc = new PDDocument()) { doc.addPage(new PDPage(PDRectangle.A4)); doc.save(scanned.toFile()); }
        String scan = DocSchemaIndex.describe(scanned);
        assertTrue(scan, scan.contains("无文字层（可能是扫描件）") && scan.contains("书签 0 条"));
    }

    @Test public void powerPointListsSlidesInNumericOrderPreferringTitlePlaceholders() throws Exception {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        String draw = "http://schemas.openxmlformats.org/drawingml/2006/main", pres = "http://schemas.openxmlformats.org/presentationml/2006/main";
        String body = "<p:sp><p:nvSpPr><p:nvPr/></p:nvSpPr><p:txBody><a:p><a:r><a:t>副标题文字</a:t></a:r></a:p></p:txBody></p:sp>";
        String title = "<p:sp><p:nvSpPr><p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>封面标题</a:t></a:r></a:p></p:txBody></p:sp>";
        entries.put("ppt/slides/slide10.xml", "<p:sld xmlns:a=\"" + draw + "\" xmlns:p=\"" + pres + "\"><p:cSld><p:spTree>" + body + title + "</p:spTree></p:cSld></p:sld>");
        entries.put("ppt/slides/slide2.xml", "<p:sld xmlns:a=\"" + draw + "\" xmlns:p=\"" + pres + "\"><p:cSld><p:spTree>" + body + "</p:spTree></p:cSld></p:sld>");
        String text = DocSchemaIndex.describe(zip("方案.pptx", entries, null));
        assertTrue(text, text.startsWith("【PPT】2 页"));
        assertTrue(text, text.contains("\n  P1 副标题文字"));
        assertTrue(text, text.contains("\n  P2 封面标题"));                    // 没有 presentation.xml：按部件序号排；标题占位符优先于第一个有字的形状
        // 有 presentation.xml：按 sldIdLst 的页序（重排过页的 PPT 里部件序号不等于页码）
        entries.put("ppt/presentation.xml", "<p:presentation xmlns:p=\"" + pres + "\" xmlns:r=\"" + DOCREL + "\"><p:sldIdLst>"
                + "<p:sldId id=\"256\" r:id=\"rId10\"/><p:sldId id=\"257\" r:id=\"rId2\"/></p:sldIdLst></p:presentation>");
        entries.put("ppt/_rels/presentation.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId2\" Target=\"slides/slide2.xml\"/><Relationship Id=\"rId10\" Target=\"slides/slide10.xml\"/></Relationships>");
        text = DocSchemaIndex.describe(zip("重排.pptx", entries, null));
        assertTrue(text, text.contains("\n  P1 封面标题") && text.contains("\n  P2 副标题文字"));
        entries.put("ppt/_rels/presentation.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId2\" Target=\"../outside.xml\"/><Relationship Id=\"rId10\" Target=\"slides/slide10.xml\"/></Relationships>");
        text = DocSchemaIndex.describe(zip("越界.pptx", entries, null));     // 一页的关系目标越界：只丢这一页
        assertTrue(text, text.contains("1 页") && text.contains("\n  P1 封面标题"));
    }

    @Test public void cacheIsKeyedByPathSizeAndMtimeAndEvictsOldest() throws Exception {
        Path cache = tmp.newFolder("cache").toPath();
        Path file = docx("a.docx", p("Heading1", "版本一"), "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>", 0);
        String first = DocSchemaIndex.cached(file, cache);
        assertEquals(1, Files.list(cache).count());
        long size = Files.size(file), mtime = Files.getLastModifiedTime(file).toMillis();
        // 同样大小、把修改时间也改回去：键没变，仍返回缓存里的旧大纲（二进制文档不读内容算哈希）
        byte[] same = Files.readAllBytes(file); same[same.length - 6] ^= 1;
        Files.write(file, same); Files.setLastModifiedTime(file, FileTime.fromMillis(mtime));
        assertEquals(size, Files.size(file));
        assertEquals(first, DocSchemaIndex.cached(file, cache));
        // 修改时间变了即重新提取；文件本身已损坏 → 一句可读的“文档无法解析”，而不是底层 zip 的原始报错
        Files.setLastModifiedTime(file, FileTime.fromMillis(mtime + 2000));
        try { DocSchemaIndex.cached(file, cache); fail("损坏的文件应报错"); }
        catch (IOException unreadable) { assertTrue(unreadable.getMessage(), unreadable.getMessage().startsWith("文档无法解析")); }
        Path fresh = tmp.getRoot().toPath().resolve("fresh.docx");
        Files.copy(docx("fresh.docx", p("Heading1", "版本二"), "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>", 0), fresh);
        assertFalse(first.equals(DocSchemaIndex.cached(fresh, cache)));
        int extra = DocSchemaIndex.MAX_CACHE_FILES + 10;
        for (int i = 0; i < extra; i++) {
            Path p = cache.resolve(String.format("old%03d.txt", i));
            Files.write(p, new byte[] {1});
            Files.setLastModifiedTime(p, FileTime.fromMillis(1000 * i));
        }
        Path stale = cache.resolve("doc-schema-crashed.tmp");
        Files.write(stale, new byte[] {1});
        Files.setLastModifiedTime(stale, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1)));   // 崩溃留下的：早就没人写它了
        Path writing = cache.resolve("doc-schema-writing.tmp");
        Files.write(writing, new byte[] {1});                                                                             // 另一个线程正在写
        DocSchemaIndex.evict(cache);
        assertEquals(DocSchemaIndex.MAX_CACHE_FILES + 1, Files.list(cache).count());   // 多出的 1 个是正在写的临时文件
        assertFalse("最旧的被删", Files.exists(cache.resolve("old000.txt")));
        assertTrue(Files.exists(cache.resolve(String.format("old%03d.txt", extra - 1))));
        assertFalse("上次写缓存时崩溃留下的临时文件被清掉", Files.exists(stale));
        assertTrue("别的线程正在写的临时文件不动（删了它，那次缓存写入就白做了）", Files.exists(writing));
        Files.delete(writing);
        assertTrue("损坏的缓存文件视同未命中", DocSchemaIndex.decode("garbage") == null);
        DocSchemaReader.Outline outline = new DocSchemaReader.Outline(
                "Excel", "2 个工作表", java.util.Collections.singletonList(new String[] {"1", "销售明细（3 行）\n      A 日期 [日期] 如：45296\t制表符"}));
        String encoded = DocSchemaIndex.encode(outline);
        assertTrue("版本行在最前", encoded.startsWith("#minion-doc-schema 1\n"));
        assertEquals("销售明细（3 行）\n      A 日期 [日期] 如：45296\t制表符", DocSchemaIndex.decode(encoded).entries.get(0)[1]);
        assertNull("没有结束行 = 写到一半", DocSchemaIndex.decode(encoded.substring(0, encoded.length() - "#end".length())));
    }

    @Test public void directorySummaryListsEveryDocumentWithItsTopLevelStructure() throws Exception {
        Path root = tmp.newFolder("ws").toPath();
        Files.createDirectories(root.resolve("docs")); Files.createDirectories(root.resolve(".minion/cache"));
        String h1 = "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>";
        Files.copy(docx("r.docx", p("Heading1", "一、背景") + p("Heading1", "二、方案") + p("Heading1", "三、实施"), h1, 0), root.resolve("docs/报告.docx"));
        Files.copy(docx("ignored.docx", p("Heading1", "不应出现"), h1, 0), root.resolve(".minion/cache/ignored.docx"));
        Files.write(root.resolve("旧档案.doc"), new byte[] {1, 2, 3});
        Files.write(root.resolve("坏文件.pdf"), new byte[] {'n', 'o', 't'});
        String text = DocSchemaIndex.summarize(root, DocSchemaIndex.cacheDir(root));
        assertTrue(text, text.startsWith("文档结构索引：2 份"));
        assertTrue(text, text.contains("【Word】章节 3 · 段落 3 · 表格 0 · 图片 0 — docs/报告.docx"));
        assertTrue(text, text.contains("\n    一、背景\n    二、方案\n    三、实施"));
        assertFalse(text, text.contains("不应出现"));
        assertTrue(text, text.contains("【读取失败】") && text.contains("坏文件.pdf"));
        assertTrue(text, text.contains("1 份文档读取失败"));
        assertEquals("空目录也有话可说", "文档结构索引：0 份。目录里没有 Word / Excel / PDF / PPT；旧版 .doc/.xls/.ppt 读不出结构，请先另存为新格式。",
                DocSchemaIndex.summarize(tmp.newFolder("empty").toPath(), tmp.newFolder("c2").toPath()));
    }

    @Test public void documentToolExposesSchemaAsAReadOnlyAction() throws Exception {
        Path root = tmp.getRoot().toPath();
        Workspace workspace = new Workspace(root.toString());
        Files.createDirectories(root.resolve("docs"));
        Files.copy(docx("r.docx", p("Heading1", "一、背景"), "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>", 0), root.resolve("docs/r.docx"));
        Files.write(root.resolve("legacy.doc"), new byte[] {1});
        DocumentTool tool = new DocumentTool(workspace, null, null);
        JsonObject file = new JsonObject(); file.addProperty("action", "schema"); file.addProperty("path", "docs/r.docx");
        ToolResult one = tool.execute(file);
        assertTrue(one.output, one.ok && one.output.startsWith("【Word】"));
        JsonObject dir = new JsonObject(); dir.addProperty("action", "schema"); dir.addProperty("path", "docs");
        ToolResult summary = tool.execute(dir);
        assertTrue(summary.output, summary.ok && summary.output.startsWith("文档结构索引：1 份"));
        JsonObject legacy = new JsonObject(); legacy.addProperty("action", "schema"); legacy.addProperty("path", "legacy.doc");
        ToolResult old = tool.execute(legacy);
        assertFalse(old.ok); assertTrue(old.output, old.output.contains("另存为"));
        JsonObject missing = new JsonObject(); missing.addProperty("action", "schema"); missing.addProperty("path", "nope.docx");
        assertFalse(tool.execute(missing).ok);
        JsonObject guard = new JsonObject(); guard.addProperty("action", "schema");
        assertTrue(ToolExecutionGuard.readOnly("Document", guard));
        assertTrue(DocumentTool.readOnlyAction("schema"));
    }

    @Test public void prewarmFillsTheCacheInTheBackgroundWithoutThrowing() throws Exception {
        Path root = tmp.newFolder("warm").toPath();
        Files.copy(docx("w.docx", p("Heading1", "预热"), "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>", 0), root.resolve("w.docx"));
        Path cache = DocSchemaIndex.cacheDir(root);
        DocSchemaIndex.prewarm(root, cache);
        DocSchemaIndex.prewarm(root, cache);                     // 同一根目录不重复预热
        // 写入是“建目录 → 写 .tmp → 原子改名”：要等到改名后的文件出现，不能只等目录（机器慢时目录先建好、文件还没落盘）
        long until = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(15);
        java.util.List<Path> outlines = new java.util.ArrayList<Path>();
        while (System.currentTimeMillis() < until && outlines.isEmpty()) {
            outlines = writtenOutlines(cache);
            if (outlines.isEmpty()) Thread.sleep(20);
        }
        assertEquals("后台应把大纲写进缓存（只写这一份）", 1, outlines.size());
        assertTrue(new String(Files.readAllBytes(outlines.get(0)), StandardCharsets.UTF_8).startsWith("#minion-doc-schema 1\nWord\t"));
        assertEquals("【Word】章节 1", DocSchemaIndex.cached(root.resolve("w.docx"), cache).substring(0, "【Word】章节 1".length()));
        DocSchemaIndex.prewarm(root.resolve("missing"), null);  // 不存在的根目录 / 没有缓存目录：静默
        DocSchemaIndex.prewarm(null, cache);
    }

    /** 缓存目录里已落盘的大纲文件（忽略还在写的 .tmp）；目录不存在或一个都没有时返回空列表 */
    private static java.util.List<Path> writtenOutlines(Path cache) throws IOException {
        java.util.List<Path> out = new java.util.ArrayList<Path>();
        if (!Files.isDirectory(cache)) return out;
        try (java.util.stream.Stream<Path> files = Files.list(cache)) {
            for (java.util.Iterator<Path> it = files.iterator(); it.hasNext(); ) {
                Path p = it.next();
                if (!p.getFileName().toString().endsWith(".tmp")) out.add(p);
            }
        }
        return out;
    }

    @Test public void wordHeadingLevelIsInheritedThroughBasedOn() throws Exception {
        String styles = "<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/></w:style>"
                + "<w:style w:type=\"paragraph\" w:styleId=\"GongWen\"><w:name w:val=\"公文一级标题\"/><w:basedOn w:val=\"Heading1\"/></w:style>"
                + "<w:style w:type=\"paragraph\" w:styleId=\"Loop\"><w:name w:val=\"环\"/><w:basedOn w:val=\"Loop2\"/></w:style>"
                + "<w:style w:type=\"paragraph\" w:styleId=\"Loop2\"><w:name w:val=\"环二\"/><w:basedOn w:val=\"Loop\"/></w:style>";
        String text = DocSchemaIndex.describe(docx("公文.docx", p("GongWen", "第一章 总则") + p("Loop", "不是标题"), styles, 0));
        assertTrue(text, text.contains("\n  H1 第一章 总则"));
        assertFalse("basedOn 成环且谁都没有层级：不当标题，也不死循环", text.contains("不是标题"));
    }

    @Test public void excelColumnTypesIgnoreBracketsInNumberFormatsAndKnowEastAsianDates() throws Exception {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("xl/workbook.xml", "<workbook xmlns=\"" + MAIN + "\" xmlns:r=\"" + DOCREL + "\"><sheets><sheet name=\"台账\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
        entries.put("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
        entries.put("xl/styles.xml", "<styleSheet xmlns=\"" + MAIN + "\"><numFmts count=\"1\"><numFmt numFmtId=\"164\" formatCode=\"0.00_);[Red](0.00)\"/></numFmts>"
                + "<cellXfs count=\"3\"><xf numFmtId=\"164\"/><xf numFmtId=\"58\"/><xf numFmtId=\"0\"/></cellXfs></styleSheet>");
        StringBuilder rows = new StringBuilder("<row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>金额</t></is></c><c r=\"B1\" t=\"inlineStr\"><is><t>日期</t></is></c></row>");
        for (int i = 2; i <= DocSchemaReader.MAX_SHEET_ROWS + 50; i++) {
            rows.append("<row r=\"").append(i).append("\"><c r=\"A").append(i).append("\" s=\"0\"><v>").append(i).append(".5</v></c>")
                    .append("<c r=\"B").append(i).append("\" s=\"1\"><v>4529").append(i % 10).append("</v></c>")
                    .append("<c t=\"inlineStr\"><is><t>项").append(i).append("</t><rPh sb=\"0\" eb=\"1\"><t>クシ</t></rPh></is></c></row>");
            if (i == 2) rows.replace(rows.length() - "</row>".length(), rows.length(), "<c r=\"AO2\"><v>1</v></c></row>");   // 第 41 列
        }
        entries.put("xl/worksheets/sheet1.xml", "<worksheet xmlns=\"" + MAIN + "\"><sheetData>" + rows + "</sheetData></worksheet>");
        Path file = zip("台账.xlsx", entries, null);
        String text = DocSchemaIndex.describe(file);
        int total = DocSchemaReader.MAX_SHEET_ROWS + 50;
        assertTrue(text, text.contains("台账（" + total + " 行，表头 3 列（" + DocSchemaReader.MAX_COLUMNS + " 列之后的内容未列出），类型按前 "
                + DocSchemaReader.MAX_SHEET_ROWS + " 行推断）"));                       // 200 行之后的行只计数
        assertTrue("[Red] 里的 d 不是日期格式字母", text.contains("\n      A 金额 [小数] 如：2.5"));
        assertTrue("内置的东亚日期格式（58）也算日期", text.contains("\n      B 日期 [日期] 如：45292"));
        assertTrue("没有 r 属性的单元格接着上一个单元格排；注音文字不算单元格内容", text.contains("\n      C (无表头) [文本] 如：项2"));
        assertFalse(text, text.contains("クシ"));
    }

    @Test public void oneBrokenSheetDoesNotHideTheOthers() throws Exception {
        Map<String, String> entries = new LinkedHashMap<String, String>();
        entries.put("xl/workbook.xml", "<workbook xmlns=\"" + MAIN + "\" xmlns:r=\"" + DOCREL + "\"><sheets><sheet name=\"好表\" sheetId=\"1\" r:id=\"rId1\"/>"
                + "<sheet name=\"坏表\" sheetId=\"2\" r:id=\"rId2\"/></sheets></workbook>");
        entries.put("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Target=\"worksheets/sheet1.xml\"/><Relationship Id=\"rId2\" Target=\"../outside.xml\"/></Relationships>");
        entries.put("xl/worksheets/sheet1.xml", "<worksheet xmlns=\"" + MAIN + "\"><sheetData><row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>甲</t></is></c></row></sheetData></worksheet>");
        String text = DocSchemaIndex.describe(zip("混合.xlsx", entries, null));
        assertTrue(text, text.startsWith("【Excel】2 个工作表"));
        assertTrue(text, text.contains("\n  好表（1 行，表头 1 列）"));
        assertTrue(text, text.contains("\n  坏表（读取失败：OOXML 部件路径越界。）"));
    }
}
