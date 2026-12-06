package com.minion.core.tools.data;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.*;

public class PdfPageEditorTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path source()throws Exception{
        Path file=tmp.getRoot().toPath().resolve("source.pdf");
        try(PDDocument doc=new PDDocument()){
            for(String text:new String[]{"First","Second","Third"}){
                PDPage page=new PDPage();doc.addPage(page);
                try(PDPageContentStream content=new PDPageContentStream(doc,page)){
                    content.beginText();content.setFont(PDType1Font.HELVETICA,12);content.newLineAtOffset(20,700);content.showText(text);content.endText();
                }
            }
            doc.save(file.toFile());
        }return file;
    }
    private JsonObject args(String action,String data,String output){
        JsonObject args=new JsonObject();args.addProperty("action",action);args.addProperty("path","source.pdf");
        args.addProperty("outputPath",output);args.addProperty("data",data);return args;
    }
    @Test public void rotateCropDeleteAndReorderPreservePageContent()throws Exception{
        source();DocumentTool tool=new DocumentTool(new Workspace(tmp.getRoot().getPath()),null,null);
        String data="{\"rotate\":[{\"pages\":[1],\"angle\":90}],\"crop\":[{\"pages\":[1],\"x\":10,\"y\":20,\"width\":500,\"height\":750}],\"deletePages\":[2],\"order\":[3,1]}";
        ToolResult result=tool.execute(args("pdf_pages",data,"edited.pdf"));assertTrue(result.output,result.ok);
        try(PDDocument doc=PDDocument.load(tmp.getRoot().toPath().resolve("edited.pdf").toFile())){
            assertEquals(2,doc.getNumberOfPages());
            PDFTextStripper stripper=new PDFTextStripper();
            stripper.setStartPage(1);stripper.setEndPage(1);assertTrue(stripper.getText(doc).contains("Third"));
            stripper.setStartPage(2);stripper.setEndPage(2);String second=stripper.getText(doc);assertTrue(second,second.replaceAll("\\s+","").contains("First"));
            assertEquals(90,doc.getPage(1).getRotation());assertEquals(500,doc.getPage(1).getCropBox().getWidth(),0.01);
            assertEquals(10,doc.getPage(1).getCropBox().getLowerLeftX(),0.01);
        }
    }
    @Test public void invalidOrderAndDeleteAllFailWithoutPartialOutput()throws Exception{
        source();DocumentTool tool=new DocumentTool(new Workspace(tmp.getRoot().getPath()),null,null);
        try{tool.execute(args("pdf_pages","{\"order\":[1,2]}","bad.pdf"));fail("must reject incomplete order");}
        catch(IllegalArgumentException expected){assertTrue(expected.getMessage().contains("order"));}
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("bad.pdf")));
        try{tool.execute(args("pdf_pages","{\"deletePages\":[1,2,3]}","empty.pdf"));fail("must reject empty PDF");}
        catch(IllegalArgumentException expected){assertTrue(expected.getMessage().contains("全部"));}
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("empty.pdf")));
    }
    @Test public void ocrTsvUsesCoordinatesAndConfidenceThreshold(){
        String tsv="level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
                +"5\t1\t1\t1\t1\t1\t10\t20\t30\t12\t91.5\tHello\n"
                +"5\t1\t1\t1\t1\t2\t50\t20\t30\t12\t20\tNoise\n";
        assertEquals(1,PdfOcr.parseTsv(tsv,50).size());assertEquals("Hello",PdfOcr.parseTsv(tsv,50).get(0).text);
        assertEquals(2,PdfOcr.parseTsv(tsv,0).size());
    }
    @Test public void ocrOrientationRestoresOriginalPixelCoordinates(){
        PdfOcr.Word source=new PdfOcr.Word();source.left=40;source.top=20;source.width=10;source.height=5;source.text="x";
        PdfOcr.Word word=PdfOcr.restoreCoordinates(java.util.Collections.singletonList(source),90,200,100).get(0);
        assertEquals(20,word.left);assertEquals(150,word.top);assertEquals(5,word.width);assertEquals(10,word.height);
        word=PdfOcr.restoreCoordinates(java.util.Collections.singletonList(source),180,200,100).get(0);
        assertEquals(150,word.left);assertEquals(75,word.top);assertEquals(10,word.width);assertEquals(5,word.height);
        word=PdfOcr.restoreCoordinates(java.util.Collections.singletonList(source),270,200,100).get(0);
        assertEquals(75,word.left);assertEquals(40,word.top);assertEquals(5,word.width);assertEquals(10,word.height);
        java.awt.image.BufferedImage image=new java.awt.image.BufferedImage(2,3,java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(0,0,0xff0000);
        assertEquals(0xff0000,PdfOcr.rotate(image,90).getRGB(2,0)&0xffffff);
        assertEquals(0xff0000,PdfOcr.rotate(image,180).getRGB(1,2)&0xffffff);
        assertEquals(0xff0000,PdfOcr.rotate(image,270).getRGB(0,1)&0xffffff);
    }
    @Test public void invisibleOcrLayerIsSearchableWithoutExternalEngine()throws Exception{
        Path file=tmp.getRoot().toPath().resolve("layer.pdf");
        try(PDDocument doc=new PDDocument()){
            PDPage page=new PDPage();doc.addPage(page);
            PdfOcr.Word word=new PdfOcr.Word();word.left=20;word.top=30;word.width=80;word.height=20;word.text="SEARCHABLE";
            int written=PdfOcr.appendTextLayer(doc,page,new java.awt.image.BufferedImage(612,792,java.awt.image.BufferedImage.TYPE_INT_RGB),
                    72,java.util.Collections.singletonList(word),PDType1Font.HELVETICA);
            assertEquals(1,written);doc.save(file.toFile());
        }
        try(PDDocument doc=PDDocument.load(file.toFile())){
            assertTrue(new PDFTextStripper().getText(doc).contains("SEARCHABLE"));
        }
    }
}
