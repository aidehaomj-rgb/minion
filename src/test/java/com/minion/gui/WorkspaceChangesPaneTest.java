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

    /** 2026-12-10 复核：工作区里是符号链接的，留底留的是链接本身（指向哪儿）。
     *  以前顺着链接把它指向的文件内容拷进项目的 .minion/restore-backup 里——链接着项目外面的文件时等于把外面的内容带进了项目 */
    @Test public void aSymlinkIsBackedUpAsALinkNotAsTheFileItPointsTo()throws Exception{
        Path outside=tmp.newFolder("outside").toPath();
        java.nio.file.Files.write(outside.resolve("secret.txt"),"outside the project\n".getBytes(StandardCharsets.UTF_8));
        Path repo=com.minion.core.agent.FGitFixture.create();   // 一个提交，a.txt = "base\n"
        Path link=repo.resolve("a.txt");
        java.nio.file.Files.delete(link);
        try{java.nio.file.Files.createSymbolicLink(link,outside.resolve("secret.txt"));}
        catch(java.io.IOException|UnsupportedOperationException noPrivilege){
            org.junit.Assume.assumeNoException("这台机器上建不了符号链接",noPrivilege);}
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change(" T",link,"a.txt");
        Path backup=WorkspaceChangesPane.backupBeforeRestore(change,repo);
        assertNotNull("链接也要留底",backup);
        String saved=read(backup);
        assertFalse("不能把链接指向的文件内容拷进来: "+saved,saved.contains("outside the project"));
        assertTrue("留的是链接指向哪儿: "+saved,saved.contains("secret.txt"));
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

    // ==================== W14：彩色对照、文件筛选、块级回滚 ====================

    private static String read(Path file)throws Exception{return new String(java.nio.file.Files.readAllBytes(file),StandardCharsets.UTF_8);}

    private static List<com.minion.core.diff.LineDiff.Hunk> hunks(WorkspaceChangesPane.DiffContent content){
        return com.minion.core.diff.LineDiff.of(content.before,content.after).hunks;
    }

    private static List<Path> backups(Path repo)throws Exception{
        List<Path> out=new ArrayList<Path>();
        if(!java.nio.file.Files.isDirectory(repo.resolve(".minion/restore-backup")))return out;   // 还没留过底
        try(java.util.stream.Stream<Path> list=java.nio.file.Files.list(repo.resolve(".minion/restore-backup"))){list.forEach(out::add);}
        return out;
    }

    @Test public void theFileFilterMatchesPathsAndCategories(){
        Path root=tmp.getRoot().toPath();
        WorkspaceChangesPane.Change modified=new WorkspaceChangesPane.Change(" M","M",root.resolve("src/Main.java"),"src/Main.java");
        WorkspaceChangesPane.Change staged=new WorkspaceChangesPane.Change("M ","M",root.resolve("docs/README.md"),"docs/README.md");
        WorkspaceChangesPane.Change fresh=new WorkspaceChangesPane.Change("??","??",root.resolve("notes/new.md"),"notes/new.md");
        WorkspaceChangesPane.Change gone=new WorkspaceChangesPane.Change("D ","D",root.resolve("old.txt"),"old.txt");
        String all=WorkspaceChangesPane.GROUPS.get(0),unstaged=WorkspaceChangesPane.GROUPS.get(1),onlyStaged=WorkspaceChangesPane.GROUPS.get(2),
                untracked=WorkspaceChangesPane.GROUPS.get(3),deleted=WorkspaceChangesPane.GROUPS.get(4);
        for(WorkspaceChangesPane.Change change:Arrays.asList(modified,staged,fresh,gone))assertTrue(WorkspaceChangesPane.visible(change,"",all));
        assertTrue("关键字不分大小写",WorkspaceChangesPane.visible(modified,"main",all));
        assertTrue(WorkspaceChangesPane.visible(modified,"src/",all));
        assertFalse(WorkspaceChangesPane.visible(modified,"README",all));
        assertTrue("空白关键字等于不筛",WorkspaceChangesPane.visible(modified,"  ",all));
        assertTrue(WorkspaceChangesPane.visible(modified,null,all));
        assertTrue("只改了工作区的：算未暂存改动",WorkspaceChangesPane.visible(modified,"",unstaged));
        assertFalse("只在暂存区里的不算未暂存改动",WorkspaceChangesPane.visible(staged,"",unstaged));
        assertTrue(WorkspaceChangesPane.visible(staged,"",onlyStaged));
        assertFalse(WorkspaceChangesPane.visible(modified,"",onlyStaged));
        assertTrue(WorkspaceChangesPane.visible(fresh,"",untracked));
        assertFalse(WorkspaceChangesPane.visible(modified,"",untracked));
        assertTrue(WorkspaceChangesPane.visible(gone,"",deleted));
        assertFalse(WorkspaceChangesPane.visible(fresh,"",deleted));
        assertFalse(WorkspaceChangesPane.visible(null,"",all));
    }

    /** 状态码两列（暂存区 / 工作区）要原样留着：去了空格就分不出“只在暂存区”和“只改了工作区” */
    @Test public void statusRowsKeepTheRawCodeSoStagedAndUnstagedCanBeToldApart(){
        Path root=tmp.getRoot().toPath().toAbsolutePath().normalize();
        List<WorkspaceChangesPane.Change> rows=WorkspaceChangesPane.parseStatus(
                "M  a.txt\0 M b.txt\0MM c.txt\0?? d.txt\0".getBytes(StandardCharsets.UTF_8),root,root);
        assertEquals(4,rows.size());
        assertTrue(rows.get(0).staged());assertFalse(rows.get(0).unstaged());
        assertFalse(rows.get(1).staged());assertTrue(rows.get(1).unstaged());
        assertTrue(rows.get(2).staged());assertTrue(rows.get(2).unstaged());
        assertTrue(rows.get(3).untracked());
        assertEquals("M",rows.get(0).code);
        assertEquals("M  a.txt",rows.get(0).label());
    }

    @Test public void theComparisonUsesTheCommittedVersionNotTheIndex()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();                         // 提交里 a.txt = "base\n"
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"staged\n");
        com.minion.core.agent.FGitFixture.git(repo,"add","a.txt");
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"staged + working\n");
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change("MM",repo.resolve("a.txt"),"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(change,repo);
        assertNull(content.note);
        assertArrayEquals("对照的是提交里的那一份，不是暂存区里的","base\n".getBytes(StandardCharsets.UTF_8),content.head);
        assertEquals(Arrays.asList("staged + working"),content.after);
        assertArrayEquals("staged + working\n".getBytes(StandardCharsets.UTF_8),content.working);
    }

    /** 块级回滚（开发说明点名的 W14 验收项）：只撤销选中的那一处，文件里其它改动保留；动手前留底 */
    @Test public void aHunkCanBeRevertedOnItsOwnWhileTheRestOfTheChangeStays()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"first\nbase\nlast\n");
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change(" M",repo.resolve("a.txt"),"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(change,repo);
        List<com.minion.core.diff.LineDiff.Hunk> hunks=hunks(content);
        assertEquals("顶上插了一行、底下插了一行：两块",2,hunks.size());

        String message=WorkspaceChangesPane.revertHunk(change,repo,hunks.get(1),content.working,content.head);
        assertTrue(message,message.startsWith("已回滚 "));
        assertEquals("只拿掉底下那一处，顶上那一处保留","first\nbase\n",read(repo.resolve("a.txt")));
        List<Path> saved=backups(repo);
        assertEquals(1,saved.size());
        assertTrue(message,message.contains(saved.get(0).toString()));
        assertEquals("留底的是回滚前的内容","first\nbase\nlast\n",read(saved.get(0)));

        WorkspaceChangesPane.DiffContent again=WorkspaceChangesPane.readDiff(change,repo);
        List<com.minion.core.diff.LineDiff.Hunk> rest=hunks(again);
        assertEquals(1,rest.size());
        assertTrue(WorkspaceChangesPane.revertHunk(change,repo,rest.get(0),again.working,again.head).startsWith("已回滚 "));
        assertEquals("两处都回滚后与提交一字不差","base\n",read(repo.resolve("a.txt")));
        assertEquals("Git 也不再把它列为变更","",com.minion.core.agent.FGitFixture.git(repo,"status","--porcelain","--","a.txt").trim());
        assertTrue(WorkspaceChangesPane.readDiff(change,repo).same());
        assertEquals("每回滚一块留一份底",2,backups(repo).size());
    }

    @Test public void aHunkRevertIsRefusedWhenTheFileChangedAfterTheComparison()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"first\nbase\nlast\n");
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change(" M",repo.resolve("a.txt"),"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(change,repo);
        com.minion.core.diff.LineDiff.Hunk hunk=hunks(content).get(0);
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"someone else\nbase\nlast\n");   // 对照之后文件又被改了
        String message=WorkspaceChangesPane.revertHunk(change,repo,hunk,content.working,content.head);
        assertFalse(message,message.startsWith("已回滚 "));
        assertTrue(message,message.contains("对照之后变过"));
        assertEquals("别人刚写的内容不能被旧对照覆盖","someone else\nbase\nlast\n",read(repo.resolve("a.txt")));
        assertTrue("没动文件就不留底",backups(repo).isEmpty());
        assertTrue("没带对照时用的字节串也不动文件",
                WorkspaceChangesPane.revertHunk(change,repo,hunk,null,null).contains("没有可回滚的对照"));
    }

    // ==================== 2026-12-10 审计 P1 #29：写入之前再核一次路径 ====================

    /** 列表是刚才列的，这中间文件可能被换掉；也可能这条记录根本不是从当前项目的列表里来的——项目外的文件不能被回滚碰到 */
    @Test public void aHunkRevertRefusesAFileOutsideTheCurrentProject()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();                         // 提交里 a.txt = "base\n"
        Path elsewhere=tmp.newFolder("elsewhere").toPath();                          // 另一个目录里的同名文件：不在项目里
        java.nio.file.Files.write(elsewhere.resolve("a.txt"),"first\nbase\nlast\n".getBytes(StandardCharsets.UTF_8));
        WorkspaceChangesPane.Change outside=new WorkspaceChangesPane.Change(" M",elsewhere.resolve("a.txt"),"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(outside,repo);
        assertNull("对照本身读得出来（提交里有 a.txt）",content.note);
        String message=WorkspaceChangesPane.revertHunk(outside,repo,hunks(content).get(1),content.working,content.head);
        assertFalse(message,message.startsWith("已回滚 "));
        assertTrue(message,message.contains("没有回滚"));
        assertEquals("项目外的文件一个字没动","first\nbase\nlast\n",read(elsewhere.resolve("a.txt")));
        assertTrue("没动文件就不留底",backups(repo).isEmpty());
    }

    /** 文件在列表里，动手前被换成了链接（哪怕链到项目里的文件）：不跟着链接读写，链接本身也不动。
     *  需要创建符号链接的权限；没有权限的机器上跳过 */
    @Test public void aHunkRevertRefusesAFileThatIsNowASymbolicLink()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        Path real=repo.resolve("real.txt"),link=repo.resolve("a.txt");
        com.minion.core.agent.FGitFixture.write(real,"first\nbase\nlast\n");
        java.nio.file.Files.delete(link);
        try{java.nio.file.Files.createSymbolicLink(link,real);}
        catch(java.io.IOException|UnsupportedOperationException noPrivilege){org.junit.Assume.assumeNoException(noPrivilege);}
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change(" M",link,"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(change,repo);
        assertNull(content.note,content.note);
        String message=WorkspaceChangesPane.revertHunk(change,repo,hunks(content).get(1),content.working,content.head);
        assertFalse(message,message.startsWith("已回滚 "));
        assertTrue(message,message.contains("没有回滚"));
        assertEquals("链接指向的文件一个字没动","first\nbase\nlast\n",read(real));
        assertTrue("链接本身也还在",java.nio.file.Files.isSymbolicLink(link));
        assertTrue("没动文件就不留底",backups(repo).isEmpty());
    }

    /** 工作区文件是 CRLF、提交里是 LF：换回的行跟着文件走，不会混出一半 LF */
    @Test public void revertedLinesFollowTheLineEndingOfTheWorkingFile()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"first\r\nbase\r\nlast\r\n");
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change(" M",repo.resolve("a.txt"),"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(change,repo);
        List<com.minion.core.diff.LineDiff.Hunk> hunks=hunks(content);
        assertEquals(2,hunks.size());
        assertTrue(WorkspaceChangesPane.revertHunk(change,repo,hunks.get(1),content.working,content.head).startsWith("已回滚 "));
        assertEquals("first\r\nbase\r\n",read(repo.resolve("a.txt")));
    }

    /** 工作区文件按 UTF-8 读：系统默认编码不是 UTF-8 时也不能读成乱码 */
    @Test public void contentIsDecodedAsUtf8RegardlessOfThePlatformCharset()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),"第一行\nbase\n");
        WorkspaceChangesPane.Change change=new WorkspaceChangesPane.Change(" M",repo.resolve("a.txt"),"a.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(change,repo);
        assertEquals(Arrays.asList("第一行","base"),content.after);
        assertEquals(Arrays.asList("base"),content.before);
        assertEquals("-1,0 +1,1",hunks(content).get(0).toString());
    }

    @Test public void untrackedBinaryAndOversizedFilesAreHandledWithoutALineByLineComparison()throws Exception{
        Path repo=com.minion.core.agent.FGitFixture.create();
        com.minion.core.agent.FGitFixture.write(repo.resolve("new.txt"),"new\n");
        WorkspaceChangesPane.Change fresh=new WorkspaceChangesPane.Change("??",repo.resolve("new.txt"),"new.txt");
        WorkspaceChangesPane.DiffContent content=WorkspaceChangesPane.readDiff(fresh,repo);
        assertNull("提交里没有这个文件",content.head);
        assertTrue(content.before.isEmpty());
        assertEquals("整个文件都算新增",Arrays.asList("new"),content.after);
        com.minion.core.diff.LineDiff.Hunk whole=com.minion.core.diff.LineDiff.of("","new\n").hunks.get(0);
        String message=WorkspaceChangesPane.revertHunk(fresh,repo,whole,content.working,content.head);
        assertFalse("未跟踪的文件没有可回滚的提交版本",message.startsWith("已回滚 "));
        assertTrue(message,message.contains("没有可回滚的对照"));
        assertEquals("new\n",read(repo.resolve("new.txt")));

        com.minion.core.agent.FGitFixture.write(repo.resolve("bin.dat"),"x\0y\n");
        WorkspaceChangesPane.DiffContent binary=WorkspaceChangesPane.readDiff(new WorkspaceChangesPane.Change(" M",repo.resolve("bin.dat"),"bin.dat"),repo);
        assertTrue(binary.note,binary.note.contains("二进制"));

        char[] big=new char[WorkspaceChangesPane.MAX_DIFF_BYTES+1];
        java.util.Arrays.fill(big,'x');
        com.minion.core.agent.FGitFixture.write(repo.resolve("a.txt"),new String(big));
        WorkspaceChangesPane.DiffContent huge=WorkspaceChangesPane.readDiff(new WorkspaceChangesPane.Change(" M",repo.resolve("a.txt"),"a.txt"),repo);
        assertTrue(huge.note,huge.note.contains("文件太大"));
        assertTrue(WorkspaceChangesPane.binary(new byte[]{'a',0,'b'}));
        assertFalse(WorkspaceChangesPane.binary("只是中文\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(WorkspaceChangesPane.binary(null));
    }
}
