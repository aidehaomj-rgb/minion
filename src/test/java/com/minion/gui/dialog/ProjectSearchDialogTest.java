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
}
