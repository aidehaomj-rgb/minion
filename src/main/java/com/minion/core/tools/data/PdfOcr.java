package com.minion.core.tools.data;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.image.BufferedImage;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;

/** Add an invisible, positioned OCR layer while retaining every scanned page image. */
final class PdfOcr {
    static final class Receipt {
        int pages, words, attempts;
        final List<Integer> emptyPages=new ArrayList<Integer>();
        final java.util.Map<Integer,Integer> orientedPages=new java.util.LinkedHashMap<Integer,Integer>();
        String summary(){return "OCR引擎: 本地Tesseract；处理页数: "+pages+"；识别尝试: "+attempts+"次；写入不可见文字: "+words
                +"词；方向识别页(顺时针角度): "+(orientedPages.isEmpty()?"无":orientedPages)
                +"；未识别页: "+(emptyPages.isEmpty()?"无":emptyPages)+"。方向尝试不等于人工方向验收，置信分不是事实准确率，仍需视觉/人工复核。";}
    }
    static final class Word {
        int left,top,width,height;double confidence;String text;
    }
    private PdfOcr() { }

    static Receipt searchable(Path input,Path output,Path tempDir,String executable,String language,
                              int psm,int dpi,int start,int end,double minConfidence,Path fontPath,
                              boolean autoOrient)throws Exception{
        if(dpi<72||dpi>200)throw new IllegalArgumentException("dpi须在72到200之间");
        if(minConfidence<0||minConfidence>100)throw new IllegalArgumentException("minConfidence须在0到100之间");
        Receipt receipt=new Receipt();Path stage=Files.createTempFile(output.getParent(),".pdf-ocr-",".pdf");
        Files.createDirectories(tempDir);
        try(PDDocument doc=PDDocument.load(input.toFile())){
            if(doc.isEncrypted())throw new IllegalArgumentException("加密PDF须先由用户解密");
            int total=doc.getNumberOfPages();if(start<1||end<start||start>total)throw new IllegalArgumentException("OCR页码范围非法");
            end=Math.min(end,total);if(end-start>=50)throw new IllegalArgumentException("每次最多OCR 50页，请分批处理");
            PDFont font=loadFont(doc,fontPath);
            PDFRenderer renderer=new PDFRenderer(doc);
            for(int number=start;number<=end;number++){
                PDPage page=doc.getPage(number-1);
                if(Math.floorMod(page.getRotation(),360)!=0)
                    throw new IllegalArgumentException("第"+number+"页带旋转，暂不能可靠映射OCR坐标；请先人工校正页面方向");
                PDRectangle box=page.getCropBox();
                double pixels=box.getWidth()*dpi/72.0*box.getHeight()*dpi/72.0;
                if(!Double.isFinite(pixels)||pixels<1||pixels>12000000L)throw new IllegalArgumentException("第"+number+"页渲染像素过大，请降低dpi");
                BufferedImage original=renderer.renderImageWithDPI(number-1,dpi,ImageType.RGB);
                int attempts=0,usedAngle=0;
                attempts++;
                List<Word> words=recognize(original,tempDir,executable,language,psm,minConfidence,number);
                if(words.isEmpty()&&autoOrient){
                    for(int angle:new int[]{90,180,270}){
                        BufferedImage rotated=rotate(original,angle);
                        attempts++;
                        List<Word> candidate=recognize(rotated,tempDir,executable,language,psm,minConfidence,number);
                        if(!candidate.isEmpty()){
                            words=restoreCoordinates(candidate,angle,rotated.getWidth(),rotated.getHeight());
                            usedAngle=angle;break;
                        }
                    }
                }
                if(words.isEmpty()&&autoOrient&&psm!=6){
                    attempts++;
                    words=recognize(original,tempDir,executable,language,6,minConfidence,number);
                }
                receipt.attempts+=attempts;
                if(usedAngle!=0)receipt.orientedPages.put(number,usedAngle);
                if(words.isEmpty()){receipt.emptyPages.add(number);receipt.pages++;continue;}
                receipt.words+=appendTextLayer(doc,page,original,dpi,words,font);
                receipt.pages++;
            }
            doc.save(stage.toFile());
            try{Files.move(stage,output,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
            catch(AtomicMoveNotSupportedException e){Files.move(stage,output,StandardCopyOption.REPLACE_EXISTING);}
            return receipt;
        }finally{Files.deleteIfExists(stage);}
    }

    private static List<Word> recognize(BufferedImage image,Path tempDir,String executable,String language,
            int psm,double minConfidence,int page)throws Exception{
        Path png=Files.createTempFile(tempDir,"pdf-ocr-page-",".png");
        try{
            ImageIO.write(image,"png",png.toFile());
            com.minion.core.tools.ToolResult result=LocalOcr.tsv(executable,language,png,psm);
            if(!result.ok)throw new IllegalArgumentException("第"+page+"页OCR失败: "+result.output);
            return parseTsv(result.output,minConfidence);
        }finally{Files.deleteIfExists(png);}
    }

    static BufferedImage rotate(BufferedImage source,int angle){
        if(angle==0)return source;
        int width=angle==180?source.getWidth():source.getHeight();
        int height=angle==180?source.getHeight():source.getWidth();
        BufferedImage rotated=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics=rotated.createGraphics();
        try{
            if(angle==90){graphics.translate(width,0);graphics.rotate(Math.PI/2);}
            else if(angle==180){graphics.translate(width,height);graphics.rotate(Math.PI);}
            else if(angle==270){graphics.translate(0,height);graphics.rotate(Math.PI*1.5);}
            else throw new IllegalArgumentException("OCR方向仅支持0/90/180/270");
            graphics.drawImage(source,0,0,null);
        }finally{graphics.dispose();}
        return rotated;
    }

    /** Convert recognized boxes in a clockwise-rotated image back to original page pixels. */
    static List<Word> restoreCoordinates(List<Word> words,int angle,int rotatedWidth,int rotatedHeight){
        List<Word> restored=new ArrayList<Word>();
        for(Word source:words){
            Word word=new Word();word.confidence=source.confidence;word.text=source.text;
            if(angle==90){
                word.left=source.top;word.top=rotatedWidth-source.left-source.width;
                word.width=source.height;word.height=source.width;
            }else if(angle==180){
                word.left=rotatedWidth-source.left-source.width;word.top=rotatedHeight-source.top-source.height;
                word.width=source.width;word.height=source.height;
            }else if(angle==270){
                word.left=rotatedHeight-source.top-source.height;word.top=source.left;
                word.width=source.height;word.height=source.width;
            }else throw new IllegalArgumentException("restoreCoordinates方向仅支持90/180/270");
            restored.add(word);
        }
        return restored;
    }

    static int appendTextLayer(PDDocument doc,PDPage page,BufferedImage image,int dpi,
                               List<Word> words,PDFont font)throws Exception{
        PDRectangle box=page.getCropBox();int written=0;
        try(PDPageContentStream content=new PDPageContentStream(doc,page,PDPageContentStream.AppendMode.APPEND,true,true)){
            for(Word word:words){
                if(word.width<=0||word.height<=0)continue;
                float w=word.width*72f/dpi,h=word.height*72f/dpi;
                float x=box.getLowerLeftX()+word.left*72f/dpi;
                float y=box.getLowerLeftY()+(image.getHeight()-word.top-word.height)*72f/dpi;
                float size=Math.max(1f,h*.85f);
                float natural;
                try{natural=font.getStringWidth(word.text)/1000f*size;}catch(IllegalArgumentException unsupported){
                    throw new IllegalArgumentException("OCR含当前字体不支持的文字；请用fontPath指定支持中文的TTF字体",unsupported);
                }
                content.beginText();content.setRenderingMode(RenderingMode.NEITHER);
                content.setFont(font,size);content.newLineAtOffset(x,y);
                if(natural>0)content.setHorizontalScaling(Math.max(1f,Math.min(1000f,100f*w/natural)));
                try{content.showText(word.text);}catch(IllegalArgumentException unsupported){
                    throw new IllegalArgumentException("OCR含当前字体不支持的文字；请用fontPath指定支持中文的TTF字体",unsupported);
                }finally{content.endText();}
                written++;
            }
        }
        return written;
    }

    static List<Word> parseTsv(String tsv,double minConfidence){
        List<Word> words=new ArrayList<Word>();if(tsv==null)return words;
        for(String line:tsv.split("\\r?\\n")){
            String[] columns=line.split("\\t",-1);if(columns.length<12||!"5".equals(columns[0]))continue;
            try{
                Word word=new Word();word.left=Integer.parseInt(columns[6]);word.top=Integer.parseInt(columns[7]);
                word.width=Integer.parseInt(columns[8]);word.height=Integer.parseInt(columns[9]);
                word.confidence=Double.parseDouble(columns[10]);
                StringBuilder text=new StringBuilder(columns[11]);for(int i=12;i<columns.length;i++)text.append('\t').append(columns[i]);
                word.text=text.toString().trim();
                if(!word.text.isEmpty()&&word.confidence>=minConfidence)words.add(word);
            }catch(NumberFormatException ignored){/* diagnostics after the TSV are not words */}
        }
        return words;
    }

    private static PDFont loadFont(PDDocument doc,Path configured)throws Exception{
        if(configured!=null)try(java.io.InputStream stream=Files.newInputStream(configured)){
            return PDType0Font.load(doc,stream,true);
        }
        for(String candidate:new String[]{"C:/Windows/Fonts/simhei.ttf","C:/Windows/Fonts/msyh.ttf",
                "C:/Windows/Fonts/arial.ttf","/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"}){
            Path path=Paths.get(candidate);
            if(Files.isRegularFile(path))try(java.io.InputStream stream=Files.newInputStream(path)){
                return PDType0Font.load(doc,stream,true);
            }
        }
        return PDType1Font.HELVETICA;
    }
}
