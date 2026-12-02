package com.minion.gui;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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

    /** 2026-12-01 审查：旧实现是 `checkout -- <路径>`，只动工作区——已经 git add 暂存的改动原样留下，
     *  界面却提示“已还原”并把条目从列表里删掉。现在工作区和暂存区一起回到最近一次提交，并且先留底 */
    @Test public void restoreDiscardsStagedAndUnstagedChangesAndKeepsABackup()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();   // 一个提交，a.txt = "base\n"
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"staged\n");
        com.minion.core.agent.FGitFixture.git(repo,"add","a.txt");
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"unstaged\n");
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change("MM",repo.resolve("a.txt"),"a.txt");
        String message=WorkspaceChangesPane.restoreFile(change,repo);
        assertTrue(message,message.startsWith("已还原 "));
        assertEquals("base\n",new String(java.nio.file.Files.readAllBytes(repo.resolve("a.txt")),StandardCharsets.UTF_8));
        assertEquals("暂存区也应回到提交版本","",com.minion.core.agent.FGitFixture.git(repo,"status","--porcelain","--","a.txt").trim());
        java.util.List<java.nio.file.Path> backups=new ArrayList<java.nio.file.Path>();
        try(java.util.stream.Stream<java.nio.file.Path> list=java.nio.file.Files.list(repo.resolve(".minion/restore-backup"))){
            list.forEach(backups::add);
        }
        assertEquals(1,backups.size());
        assertTrue(message, message.contains(backups.get(0).toString()));
        assertEquals("留底应是还原前工作区里的内容","unstaged\n",
                new String(java.nio.file.Files.readAllBytes(backups.get(0)),StandardCharsets.UTF_8));
    }

    /** 文件名里的 [ ] 是 Git 的通配符语法：`a[1].txt` 会匹配到 a1.txt。路径必须按字面量匹配，只还原用户选的那个文件 */
    @Test public void restoreTreatsBracketNamesLiterally()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("a[1].txt"),"one\n");
        com.minion.core.agent.FGitFixture.write(repo.resolve("a1.txt"),"uno\n");
        com.minion.core.agent.FGitFixture.git(repo,"add","-A");
        com.minion.core.agent.FGitFixture.git(repo,"-c","user.name=t","-c","user.email=t@invalid","commit","-m","two files");
        com.minion.core.agent.FGitFixture.write(repo.resolve("a[1].txt"),"changed\n");
        com.minion.core.agent.FGitFixture.write(repo.resolve("a1.txt"),"changed too\n");
        WorkspaceChangesPane.Change bracket=new WorkspaceChangesPane.Change(" M",repo.resolve("a[1].txt"),"a[1].txt");
        String message=WorkspaceChangesPane.restoreFile(bracket,repo);
        assertTrue(message,message.startsWith("已还原 "));
        assertEquals("one\n",new String(java.nio.file.Files.readAllBytes(repo.resolve("a[1].txt")),StandardCharsets.UTF_8));
        assertEquals("没选的文件不能被连带还原","changed too\n",
                new String(java.nio.file.Files.readAllBytes(repo.resolve("a1.txt")),StandardCharsets.UTF_8));
        assertEquals(Arrays.asList("--literal-pathspecs","checkout","HEAD","--","a[1].txt"),
                WorkspaceChangesPane.restoreCommand("a[1].txt"));
    }

    /** 还原失败（例如文件只在暂存区里新增、提交里没有）要如实报告 Git 的错误，不能提示已还原 */
    @Test public void aFailedRestoreReportsGitsError()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("only-staged.txt"),"new\n");
        com.minion.core.agent.FGitFixture.git(repo,"add","only-staged.txt");
        WorkspaceChangesPane.Change staged=new WorkspaceChangesPane.Change("A ",repo.resolve("only-staged.txt"),"only-staged.txt");
        String message=WorkspaceChangesPane.restoreFile(staged,repo);
        assertFalse(message,message.startsWith("已还原 "));
        assertTrue(message,message.toLowerCase(java.util.Locale.ROOT).contains("pathspec"));
    }
}
