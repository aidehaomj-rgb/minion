package com.minion.core.agent;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class DeliverableScannerTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    @Test public void scanFindsDeliverablesAndExcludesInternal()throws Exception{
        Path root=temp.newFolder().toPath();
        Files.createFile(root.resolve("报告.docx"));
        Path sub=Files.createDirectories(root.resolve("sub"));
        Files.createFile(sub.resolve("数据.xlsx"));
        Files.createFile(sub.resolve("笔记.txt"));
        Files.createFile(sub.resolve("脚本.py"));
        Path deep=Files.createDirectories(sub.resolve("deep"));
        Files.createFile(deep.resolve("图.png"));
        for(String internal:new String[]{".git",".minion",".session"}){
            Path d=Files.createDirectory(root.resolve(internal));
            Files.createFile(d.resolve("隐藏.docx"));
        }
        List<String> names=DeliverableScanner.scan(root).stream()
                .map(p->p.getFileName().toString()).collect(Collectors.toList());
        assertEquals(Arrays.asList("图.png","报告.docx","数据.xlsx","笔记.txt"),names);
    }

    @Test public void scanKnowsOfdGdAndTheOtherUserFacingFormats()throws Exception{
        Path root=temp.newFolder().toPath();
        String[] deliverables={"报关单.ofd","书生.gd","合同.RTF","台账.ods","幻灯.odp","说明.markdown","网页.html","网页.htm","图.gif","图.bmp"};
        for(String name:deliverables)Files.createFile(root.resolve(name));
        Files.createFile(root.resolve("archive.zip"));
        Files.createFile(root.resolve("脚本.py"));
        List<String> names=DeliverableScanner.scan(root).stream()
                .map(p->p.getFileName().toString()).collect(Collectors.toList());
        assertEquals(new TreeSet<String>(Arrays.asList(deliverables)),new TreeSet<String>(names));
    }

    @Test public void scanDepthCappedAtThree()throws Exception{
        Path root=temp.newFolder().toPath();
        Path d3=Files.createDirectories(root.resolve("a").resolve("b").resolve("c"));
        Files.createFile(d3.resolve("三层.docx"));
        Path d4=Files.createDirectories(d3.resolve("d"));
        Files.createFile(d4.resolve("四层.docx"));
        List<String> names=DeliverableScanner.scan(root).stream()
                .map(p->p.getFileName().toString()).collect(Collectors.toList());
        assertEquals(Collections.singletonList("三层.docx"),names);
    }

    @Test public void scanCollectCappedAt400()throws Exception{
        Path root=temp.newFolder().toPath();
        for(int i=0;i<405;i++)Files.createFile(root.resolve(i+".docx"));
        assertEquals(400,DeliverableScanner.scan(root).size());
    }
}
