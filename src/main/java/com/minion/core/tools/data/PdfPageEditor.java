package com.minion.core.tools.data;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Bounded, non-destructive PDF page editing. Page numbers in `order` always refer to the source. */
final class PdfPageEditor {
    static final class Receipt {
        int sourcePages, outputPages, rotated, cropped, deleted;
        String summary() {
            return "源页数: "+sourcePages+"；输出页数: "+outputPages+"；旋转: "+rotated
                    +"；裁剪: "+cropped+"；删除: "+deleted+"页。未做视觉核验。";
        }
    }
    private PdfPageEditor() { }

    static Receipt edit(Path input,Path output,JsonObject data)throws Exception{
        if(data==null)throw new IllegalArgumentException("pdf_pages需要data对象");
        Path stage=Files.createTempFile(output.getParent(),".pdf-pages-",".pdf");
        Receipt receipt=new Receipt();
        try(PDDocument source=PDDocument.load(input.toFile());
             PDDocument target=new PDDocument()){
            if(source.isEncrypted())throw new IllegalArgumentException("加密PDF须先由用户解密");
            int count=source.getNumberOfPages();receipt.sourcePages=count;
            if(count<1||count>2000)throw new IllegalArgumentException("PDF页数须为1到2000");
            JsonArray rotations=array(data,"rotate");
            if(rotations!=null)for(JsonElement item:rotations){
                JsonObject op=object(item,"rotate项");int angle=op.get("angle").getAsInt();
                if(angle%90!=0)throw new IllegalArgumentException("旋转angle须为90的倍数");
                for(int page:pages(op.get("pages"),count)){
                    PDPage p=source.getPage(page-1);p.setRotation(Math.floorMod(p.getRotation()+angle,360));receipt.rotated++;
                }
            }
            JsonArray crops=array(data,"crop");
            if(crops!=null)for(JsonElement item:crops){
                JsonObject op=object(item,"crop项");
                for(int page:pages(op.get("pages"),count)){
                    PDPage p=source.getPage(page-1);PDRectangle old=p.getCropBox();
                    float x=number(op,"x"),y=number(op,"y"),w=number(op,"width"),h=number(op,"height");
                    if(w<=0||h<=0||x<0||y<0||x+w>old.getWidth()+0.001||y+h>old.getHeight()+0.001)
                        throw new IllegalArgumentException("裁剪框须位于第"+page+"页cropBox内，坐标单位为PDF点、原点左下");
                    p.setCropBox(new PDRectangle(old.getLowerLeftX()+x,old.getLowerLeftY()+y,w,h));receipt.cropped++;
                }
            }
            Set<Integer> deleted=new HashSet<Integer>();
            if(data.has("deletePages"))for(int page:pages(data.get("deletePages"),count))deleted.add(page);
            receipt.deleted=deleted.size();
            List<Integer> remaining=new ArrayList<Integer>();
            for(int page=1;page<=count;page++)if(!deleted.contains(page))remaining.add(page);
            if(remaining.isEmpty())throw new IllegalArgumentException("不能删除全部页面");
            List<Integer> order=remaining;
            if(data.has("order")){
                order=pages(data.get("order"),count);
                Set<Integer> expected=new HashSet<Integer>(remaining),actual=new HashSet<Integer>(order);
                if(order.size()!=remaining.size()||!actual.equals(expected))
                    throw new IllegalArgumentException("order必须恰好包含删除后保留的所有源页码，每页一次");
            }
            for(int page:order)target.importPage(source.getPage(page-1));
            receipt.outputPages=target.getNumberOfPages();
            target.save(stage.toFile());
            try{Files.move(stage,output,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
            catch(AtomicMoveNotSupportedException e){Files.move(stage,output,StandardCopyOption.REPLACE_EXISTING);}
            return receipt;
        }finally{Files.deleteIfExists(stage);}
    }

    private static JsonArray array(JsonObject data,String key){
        if(!data.has(key)||data.get(key).isJsonNull())return null;
        if(!data.get(key).isJsonArray())throw new IllegalArgumentException(key+"须为数组");
        JsonArray result=data.getAsJsonArray(key);if(result.size()>2000)throw new IllegalArgumentException(key+"项过多");return result;
    }
    private static JsonObject object(JsonElement value,String label){
        if(!value.isJsonObject())throw new IllegalArgumentException(label+"须为对象");return value.getAsJsonObject();
    }
    private static float number(JsonObject data,String key){
        if(!data.has(key))throw new IllegalArgumentException("crop缺少"+key);
        double value=data.get(key).getAsDouble();if(!Double.isFinite(value))throw new IllegalArgumentException("crop数值非法");return (float)value;
    }
    private static List<Integer> pages(JsonElement value,int max){
        if(value==null||!value.isJsonArray())throw new IllegalArgumentException("pages/order须为页码数组");
        JsonArray array=value.getAsJsonArray();if(array.size()==0||array.size()>2000)throw new IllegalArgumentException("页码数组为空或过多");
        List<Integer> pages=new ArrayList<Integer>();Set<Integer> seen=new HashSet<Integer>();
        for(JsonElement item:array){
            int page=item.getAsInt();if(page<1||page>max)throw new IllegalArgumentException("页码超出1.."+max);
            if(!seen.add(page))throw new IllegalArgumentException("同一操作页码不能重复: "+page);pages.add(page);
        }
        return pages;
    }
}
