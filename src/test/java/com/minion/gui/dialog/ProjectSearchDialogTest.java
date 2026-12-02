package com.minion.gui.dialog;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class ProjectSearchDialogTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void ripgrepDotPrefixIsStrippedAndPathStaysInsideProject()throws Exception{
        Path root=tmp.newFolder("project").toPath();
        Path file=root.resolve("目录").resolve("中文 文件.txt");
        Files.createDirectories(file.getParent());
        Files.write(file,"命中".getBytes("UTF-8"));
        ProjectSearchDialog.Hit hit=ProjectSearchDialog.parse(root,
                ".\\目录\\中文 文件.txt:12:命中内容");
        assertNotNull(hit);
        assertEquals(file.toAbsolutePath().normalize(),hit.file);
        assertEquals(12,hit.line);
        assertTrue(hit.display.contains("命中内容"));
    }

    @Test public void parentTraversalResultIsRejected(){
        Path root=tmp.getRoot().toPath();
        assertNull(ProjectSearchDialog.parse(root,"..\\outside.txt:1:secret"));
    }

    /** 有结果时 stderr 只是警告（ripgrep 对读不了的文件报警告，但照常输出匹配），以前结果列出来了却写“搜索失败” */
    @Test public void stderrWithResultsIsAWarningNotAFailure(){
        String partial=ProjectSearchDialog.statusText(12,false,"a.log: 拒绝访问\nb.log: 拒绝访问");
        assertTrue(partial,partial.startsWith("12 条（双击打开）"));
        assertTrue(partial,partial.contains("部分文件未能搜索：a.log: 拒绝访问"));
        assertEquals("300+ 条（双击打开）",ProjectSearchDialog.statusText(300,true,""));
        assertEquals("没有匹配",ProjectSearchDialog.statusText(0,false,""));
        assertEquals("搜索失败: boom",ProjectSearchDialog.statusText(0,false,"boom\nmore"));
    }
}
