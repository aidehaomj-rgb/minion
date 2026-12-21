package com.minion.core.agent;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.junit.Assert.*;

public class TableFactsEncodingAndStaxTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void csvDetectsUtf8BomStrictUtf8AndGb18030() throws Exception {
        Path utf=tmp.getRoot().toPath().resolve("utf.csv");Files.write(utf,"姓名,数值\n张三,-1\n".getBytes(StandardCharsets.UTF_8));
        TableFacts a=TableFacts.read(utf,"");assertEquals("张三",a.rows.get(0).get(0));assertEquals("-1",a.rows.get(0).get(1));
        Path gb=tmp.getRoot().toPath().resolve("gb.csv");Files.write(gb,"姓名,备注\n李四,中文\n".getBytes(Charset.forName("GB18030")));
        assertEquals("李四",TableFacts.read(gb,"").rows.get(0).get(0));
        Path bom=tmp.getRoot().toPath().resolve("bom.csv");byte[] body="姓名\n王五\n".getBytes(StandardCharsets.UTF_8);byte[] all=new byte[body.length+3];
        all[0]=(byte)0xef;all[1]=(byte)0xbb;all[2]=(byte)0xbf;System.arraycopy(body,0,all,3,body.length);Files.write(bom,all);
        assertEquals("姓名",TableFacts.read(bom,"").headers.get(0));
    }
    @Test public void xlsxUsesStreamingSharedStringsAndRejectsDoctype() throws Exception {
        Path file=tmp.getRoot().toPath().resolve("facts.xlsx");writeXlsx(file,false);
        TableFacts facts=TableFacts.read(file,"数据");assertEquals(Arrays.asList("名称","值"),facts.headers);
        assertEquals("inlineStr 只能累加 t 文本",Arrays.asList("中文","42"),facts.rows.get(0));
        Path doctype=tmp.getRoot().toPath().resolve("doctype.xlsx");writeXlsx(doctype,true);
        try {TableFacts.read(doctype,"数据");fail("DTD must be rejected");}catch(Exception expected){}
    }
    private static void writeXlsx(Path file,boolean doctype) throws Exception {
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(file))) {
            String prefix=doctype?"<?xml version=\"1.0\"?><!DOCTYPE workbook [<!ENTITY x SYSTEM \"file:///secret\">]>":"";
            add(zip,"xl/workbook.xml",prefix+"<workbook xmlns:r=\"urn:r\"><sheets><sheet name=\"数据\" r:id=\"r1\"/></sheets></workbook>");
            add(zip,"xl/_rels/workbook.xml.rels","<Relationships><Relationship Id=\"r1\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
            add(zip,"xl/sharedStrings.xml","<sst><si><t>名称</t></si><si><t>值</t></si><si><t>中文</t></si></sst>");
            add(zip,"xl/worksheets/sheet1.xml","<worksheet><sheetData><row><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row><row><c r=\"A2\" t=\"s\"><v>2</v></c><c r=\"B2\" t=\"inlineStr\"><is><noise>IGNORE</noise><t>42</t></is></c></row></sheetData></worksheet>");
        }
    }
    private static void add(ZipOutputStream zip,String name,String text)throws Exception {zip.putNextEntry(new ZipEntry(name));zip.write(text.getBytes(StandardCharsets.UTF_8));zip.closeEntry();}
}
