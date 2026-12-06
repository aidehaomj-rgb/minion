package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class PdfEnhancementsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path source() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("source.pdf");
        try (PDDocument doc = new PDDocument()) {
            for (String text : new String[]{"SECRET first", "PUBLIC second"}) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                    content.beginText();
                    content.setFont(PDType1Font.HELVETICA, 12);
                    content.newLineAtOffset(20, 700);
                    content.showText(text);
                    content.endText();
                }
            }
            BufferedImage image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
            image.setRGB(1, 1, 0xff0000);
            PDImageXObject embedded = LosslessFactory.createFromImage(doc, image);
            try (PDPageContentStream content = new PDPageContentStream(doc, doc.getPage(0),
                    PDPageContentStream.AppendMode.APPEND, true, true)) {
                content.drawImage(embedded, 20, 600, 30, 20);
            }
            doc.save(file.toFile());
        }
        return file;
    }

    private JsonObject args(String action, String output, String data) {
        JsonObject args = new JsonObject();
        args.addProperty("action", action);
        args.addProperty("path", "source.pdf");
        args.addProperty("outputPath", output);
        args.addProperty("data", data);
        return args;
    }

    @Test public void bookmarksPointToRequestedPagesWithoutChangingSource() throws Exception {
        Path source = source();
        byte[] before = Files.readAllBytes(source);
        DocumentTool tool = new DocumentTool(new Workspace(tmp.getRoot().getPath()), null, null);
        ToolResult result = tool.execute(args("pdf_bookmarks", "bookmarked.pdf",
                "{\"items\":[{\"title\":\"第一章\",\"page\":1},{\"title\":\"第二章\",\"page\":2}]}"));
        assertTrue(result.output, result.ok);
        assertArrayEquals(before, Files.readAllBytes(source));
        try (PDDocument doc = PDDocument.load(tmp.getRoot().toPath().resolve("bookmarked.pdf").toFile())) {
            PDOutlineItem first = doc.getDocumentCatalog().getDocumentOutline().getFirstChild();
            assertEquals("第一章", first.getTitle());
            assertEquals(doc.getPage(0), first.findDestinationPage(doc));
            assertEquals("第二章", first.getNextSibling().getTitle());
            assertEquals(doc.getPage(1), first.getNextSibling().findDestinationPage(doc));
        }
    }

    @Test public void embeddedImagesAreExtractedWithoutDuplicates() throws Exception {
        source();
        DocumentTool tool = new DocumentTool(new Workspace(tmp.getRoot().getPath()), null, null);
        ToolResult result = tool.execute(args("pdf_extract_images", "images", "{\"pages\":[1]}"));
        assertTrue(result.output, result.ok);
        assertTrue(result.output.contains("已提取 1 张"));
        assertTrue(Files.size(tmp.getRoot().toPath().resolve("images/page-0001-image-001.png")) > 0);
        try {
            tool.execute(args("pdf_extract_images", "images", "{\"pages\":[1]}"));
            fail("default conflict must fail");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("默认不覆盖"));
        }
        result = tool.execute(args("pdf_extract_images", "images", "{\"pages\":[1],\"overwrite\":true}"));
        assertTrue(result.output, result.ok);
    }

    @Test public void redactionRemovesTextLayerOnEveryPageNotJustVisualOverlay() throws Exception {
        source();
        DocumentTool tool = new DocumentTool(new Workspace(tmp.getRoot().getPath()), null, null);
        ToolResult result = tool.execute(args("pdf_redact", "redacted.pdf",
                "{\"dpi\":72,\"regions\":[{\"pages\":[1],\"x\":10,\"y\":690,\"width\":200,\"height\":30}]}"));
        assertTrue(result.output, result.ok);
        assertTrue(result.output.contains("全部页面已重栅格化"));
        try (PDDocument doc = PDDocument.load(tmp.getRoot().toPath().resolve("redacted.pdf").toFile())) {
            assertEquals(2, doc.getNumberOfPages());
            String text = new PDFTextStripper().getText(doc);
            assertFalse(text.contains("SECRET"));
            assertFalse("unselected pages must also lose the original removable text layer", text.contains("PUBLIC"));
            assertTrue(doc.getPage(0).getResources().getXObjectNames().iterator().hasNext());
        }
        try (PDDocument original = PDDocument.load(tmp.getRoot().toPath().resolve("source.pdf").toFile())) {
            assertTrue(new PDFTextStripper().getText(original).contains("SECRET"));
        }
    }

    @Test public void invalidRedactionProducesNoOutput() throws Exception {
        source();
        DocumentTool tool = new DocumentTool(new Workspace(tmp.getRoot().getPath()), null, null);
        try {
            tool.execute(args("pdf_redact", "invalid.pdf",
                    "{\"regions\":[{\"pages\":[1],\"x\":-1,\"y\":0,\"width\":20,\"height\":20}]}"));
            fail("invalid region must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("cropBox"));
        }
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("invalid.pdf")));
    }

    @Test public void coordinateTableExtractionOutputsTopDownCsv() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("table.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                for (String[] cell : new String[][]{{"TopLeft", "50", "150"}, {"TopRight", "150", "150"},
                        {"BL", "50", "50"}, {"BR", "150", "50"}}) {
                    content.beginText();
                    content.setFont(PDType1Font.HELVETICA, 12);
                    content.newLineAtOffset(Float.parseFloat(cell[1]), Float.parseFloat(cell[2]));
                    content.showText(cell[0]);
                    content.endText();
                }
            }
            doc.save(file.toFile());
        }
        JsonObject args = args("pdf_table", "table.csv",
                "{\"regions\":[{\"page\":1,\"rowBoundaries\":[0,100,200],\"columnBoundaries\":[0,100,200]}]}");
        args.remove("path");
        args.addProperty("path", "table.pdf");
        DocumentTool tool = new DocumentTool(new Workspace(tmp.getRoot().getPath()), null, null);
        ToolResult result = tool.execute(args);
        assertTrue(result.output, result.ok);
        String csv = new String(Files.readAllBytes(tmp.getRoot().toPath().resolve("table.csv")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv, csv.indexOf("TopLeft") < csv.indexOf("BL"));
        assertTrue(csv.contains("\"TopLeft\",\"TopRight\""));
        assertTrue(csv.contains("\"BL\",\"BR\""));
    }
}
