package com.minion.gui;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class WorkspaceChangesPaneTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void nulStatusParsesChineseAndSpacePathsWithoutQuoting(){
        Path root=tmp.getRoot().toPath().toAbsolutePath().normalize();
        String raw=" M 目录/中文 文件.txt\0?? new file.md\0";
        List<WorkspaceChangesPane.Change> rows=WorkspaceChangesPane.parseStatus(
                raw.getBytes(StandardCharsets.UTF_8),root,root);
        assertEquals(2,rows.size());
        assertTrue(rows.get(0).label().contains("中文 文件.txt"));
        assertTrue(rows.get(1).label().contains("new file.md"));
    }

    @Test public void statusOutsideCurrentSubprojectIsDropped()throws Exception{
        Path repo=tmp.getRoot().toPath().toAbsolutePath().normalize();
        Path work=repo.resolve("sub");
        java.nio.file.Files.createDirectories(work);
        java.nio.file.Files.write(work.resolve("inside.txt"),new byte[]{1});
        String raw=" M ../outside.txt\0 M sub/inside.txt\0";
        List<WorkspaceChangesPane.Change> rows=WorkspaceChangesPane.parseStatus(
                raw.getBytes(StandardCharsets.UTF_8),repo,work);
        assertEquals(1,rows.size());
        assertTrue(rows.get(0).repoRelative.endsWith("inside.txt"));
    }
}
