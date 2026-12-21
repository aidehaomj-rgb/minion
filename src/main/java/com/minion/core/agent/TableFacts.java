package com.minion.core.agent;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

/** Bounded CSV/OOXML audit, no formula evaluation or macro execution. */
public final class TableFacts {
    public final List<String> headers=new ArrayList<String>();
    public final List<List<String>> rows=new ArrayList<List<String>>();
    public static TableFacts read(Path p,String sheet)throws Exception {
        TableFacts t=new TableFacts();String name=p.toString().toLowerCase(Locale.ROOT);
        if(name.endsWith(".csv")){
            if(Files.size(p)>10*1024*1024)throw new IOException("CSV超过10MB");
            parseCsv(decodeCsv(Files.readAllBytes(p)),t);return t;
        }
        if(!name.endsWith(".xlsx"))throw new IOException("表格验收只支持CSV（UTF-8/GB18030）和XLSX");
        try(ZipFile zip=new ZipFile(p.toFile())) {
            String rid=sheetRelationId(zip,sheet);String target=sheetTarget(zip,rid);
            List<String> shared=sharedStrings(zip);
            readSheet(zip,target,shared,t);
        }
        return t;
    }
    private static String decodeCsv(byte[] bytes)throws IOException {
        int offset=bytes.length>=3&&(bytes[0]&255)==0xef&&(bytes[1]&255)==0xbb&&(bytes[2]&255)==0xbf?3:0;
        try {return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBufferHolder.wrap(bytes,offset)).toString();}
        catch(java.nio.charset.CharacterCodingException notUtf8){return new String(bytes,offset,bytes.length-offset,Charset.forName("GB18030"));}
    }
    private static final class ByteBufferHolder {
        static java.nio.ByteBuffer wrap(byte[] bytes,int offset){return java.nio.ByteBuffer.wrap(bytes,offset,bytes.length-offset);}
    }
    private static final class Xml implements Closeable {
        final XMLStreamReader reader;final InputStream input;
        Xml(XMLStreamReader reader,InputStream input){this.reader=reader;this.input=input;}
        int next()throws Exception {int event=reader.next();if(event==XMLStreamConstants.DTD)throw new IOException("不允许 DOCTYPE");return event;}
        public void close() {try{reader.close();}catch(Exception ignored){}try{input.close();}catch(Exception ignored){}}
    }
    private static Xml xml(ZipFile zip,String path)throws Exception {
        ZipEntry entry=zip.getEntry(path);if(entry==null)throw new IOException("缺少OOXML: "+path);
        InputStream input=new LimitedInputStream(zip.getInputStream(entry),10*1024*1024);
        XMLInputFactory factory=XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD,Boolean.FALSE);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,Boolean.FALSE);
        try {return new Xml(factory.createXMLStreamReader(input),input);}catch(Exception bad){input.close();throw bad;}
    }
    private static final class LimitedInputStream extends FilterInputStream {
        long left;LimitedInputStream(InputStream in,long limit){super(in);left=limit+1;}
        public int read()throws IOException{if(left<=0)throw new IOException("XML解压超过10MB");int b=super.read();if(b>=0)left--;return b;}
        public int read(byte[] b,int off,int len)throws IOException{if(left<=0)throw new IOException("XML解压超过10MB");int n=super.read(b,off,(int)Math.min(len,left));if(n>0)left-=n;return n;}
    }
    private static String attribute(XMLStreamReader r,String name) {
        for(int i=0;i<r.getAttributeCount();i++)if(name.equals(r.getAttributeLocalName(i)))return r.getAttributeValue(i);
        return "";
    }
    private static String sheetRelationId(ZipFile zip,String sheet)throws Exception {
        try(Xml xml=xml(zip,"xl/workbook.xml")) {
            boolean inSheets=false;
            while(xml.reader.hasNext()) {
                int event=xml.next();
                if(event==XMLStreamConstants.START_ELEMENT) {
                    String local=xml.reader.getLocalName();if("sheets".equals(local))inSheets=true;
                    if(inSheets&&"sheet".equals(local)&&(sheet.isEmpty()||sheet.equals(attribute(xml.reader,"name"))))return attribute(xml.reader,"id");
                } else if(event==XMLStreamConstants.END_ELEMENT&&"sheets".equals(xml.reader.getLocalName()))inSheets=false;
            }
        }
        throw new IOException("找不到sheet");
    }
    private static String sheetTarget(ZipFile zip,String rid)throws Exception {
        try(Xml xml=xml(zip,"xl/_rels/workbook.xml.rels")) {
            while(xml.reader.hasNext()) {
                if(xml.next()!=XMLStreamConstants.START_ELEMENT||!"Relationship".equals(xml.reader.getLocalName()))continue;
                if(rid.equals(attribute(xml.reader,"Id"))) {
                    if("External".equals(attribute(xml.reader,"TargetMode")))throw new IOException("不允许外部sheet");
                    String target=attribute(xml.reader,"Target");if(target.startsWith("/"))target=target.substring(1);else target="xl/"+target;
                    if(target.contains("..")||target.contains("\\"))throw new IOException("sheet路径非法");return target;
                }
            }
        }
        throw new IOException("sheet关系缺失");
    }
    private static List<String> sharedStrings(ZipFile zip)throws Exception {
        List<String> out=new ArrayList<String>();if(zip.getEntry("xl/sharedStrings.xml")==null)return out;
        try(Xml xml=xml(zip,"xl/sharedStrings.xml")) {
            StringBuilder current=null;boolean text=false;
            while(xml.reader.hasNext()) {
                int event=xml.next();String local=event==XMLStreamConstants.START_ELEMENT||event==XMLStreamConstants.END_ELEMENT?xml.reader.getLocalName():"";
                if(event==XMLStreamConstants.START_ELEMENT&&"si".equals(local))current=new StringBuilder();
                else if(current!=null&&event==XMLStreamConstants.START_ELEMENT&&"t".equals(local))text=true;
                else if(current!=null&&text&&(event==XMLStreamConstants.CHARACTERS||event==XMLStreamConstants.CDATA))current.append(xml.reader.getText());
                else if(event==XMLStreamConstants.END_ELEMENT&&"t".equals(local))text=false;
                else if(event==XMLStreamConstants.END_ELEMENT&&"si".equals(local)){out.add(current.toString());current=null;text=false;}
            }
        }
        return out;
    }
    private static void readSheet(ZipFile zip,String path,List<String> shared,TableFacts facts)throws Exception {
        try(Xml xml=xml(zip,path)) {
            int rowCount=0;List<String> row=null;String ref="",type="",value=null;StringBuilder inline=null;boolean inValue=false,inInlineText=false;
            while(xml.reader.hasNext()) {
                int event=xml.next();String local=event==XMLStreamConstants.START_ELEMENT||event==XMLStreamConstants.END_ELEMENT?xml.reader.getLocalName():"";
                if(event==XMLStreamConstants.START_ELEMENT) {
                    if("row".equals(local)){row=new ArrayList<String>();}
                    else if("c".equals(local)&&row!=null){ref=attribute(xml.reader,"r");type=attribute(xml.reader,"t");value=null;inline=new StringBuilder();}
                    else if("v".equals(local)&&row!=null)inValue=true;
                    else if("t".equals(local)&&inline!=null)inInlineText=true;
                } else if((event==XMLStreamConstants.CHARACTERS||event==XMLStreamConstants.CDATA)&&row!=null) {
                    if(inValue)value=(value==null?"":value)+xml.reader.getText();else if(inline!=null&&inInlineText)inline.append(xml.reader.getText());
                } else if(event==XMLStreamConstants.END_ELEMENT) {
                    if("v".equals(local))inValue=false;
                    else if("t".equals(local))inInlineText=false;
                    else if("c".equals(local)&&row!=null) {
                        int idx=columnIndex(ref);while(row.size()<idx)row.add("");
                        String cell="inlineStr".equals(type)?inline.toString():value==null?"":value;
                        if("s".equals(type)&&!cell.isEmpty()) {
                            try{cell=shared.get(Integer.parseInt(cell));}catch(NumberFormatException|IndexOutOfBoundsException bad){throw new IOException("共享字符串索引非法");}
                        }
                        row.set(idx-1,cell);ref="";type="";value=null;inline=null;inInlineText=false;
                    } else if("row".equals(local)&&row!=null){if(++rowCount>200000)throw new IOException("行数超过20万");add(facts,row);row=null;}
                }
            }
        }
    }
    private static int columnIndex(String ref)throws IOException {
        int index=0;for(char c:ref.toCharArray()){if(c<'A'||c>'Z')break;index=index*26+c-'A'+1;}
        if(index<1||index>16384)throw new IOException("单元格坐标非法");return index;
    }
    private static void add(TableFacts t,List<String> row){if(row.stream().allMatch(String::isEmpty))return;if(t.headers.isEmpty()){if(!row.isEmpty())row.set(0,row.get(0).replace("\uFEFF",""));t.headers.addAll(row);}else t.rows.add(row);}
    private static void parseCsv(String text,TableFacts t)throws IOException {
        List<String> row=new ArrayList<String>();StringBuilder cell=new StringBuilder();boolean quote=false;
        for(int i=0;i<text.length();i++){char c=text.charAt(i);if(c=='"'){if(quote&&i+1<text.length()&&text.charAt(i+1)=='"'){cell.append('"');i++;}else quote=!quote;}
            else if(!quote&&(c==','||c=='\n'||c=='\r')){row.add(cell.toString());cell.setLength(0);if(c!=','){add(t,row);row=new ArrayList<String>();if(c=='\r'&&i+1<text.length()&&text.charAt(i+1)=='\n')i++;}}else cell.append(c);}
        if(quote)throw new IOException("CSV引号未闭合");if(cell.length()>0||!row.isEmpty()){row.add(cell.toString());add(t,row);}
    }
}
