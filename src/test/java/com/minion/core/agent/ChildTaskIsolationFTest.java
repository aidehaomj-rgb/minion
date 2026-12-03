package com.minion.core.agent;

import java.nio.file.*;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.*;

public class ChildTaskIsolationFTest {
    @Test public void cleanRegisteredWorktreeCanBeRemovedWithoutTouchingParent()throws Exception{
        Path root=FGitFixture.create();FGitFixture.write(root.resolve("unrelated.txt"),"user");ChildTaskIsolation service=new ChildTaskIsolation(root);ChildTaskIsolation.Record r=service.create("task","step","clean",Collections.singletonList("a.txt"));assertEquals("ready",r.status);assertTrue(Files.exists(Paths.get(r.worktree).resolve("a.txt")));assertEquals(r.baseline.get("a.txt"),service.expectedTargetHash(r,"a.txt"));service.remove("clean");assertEquals("removed",service.load("clean").status);assertTrue(Files.exists(root.resolve("unrelated.txt")));assertFalse(Files.exists(Paths.get(r.worktree)));
    }
    @Test public void refusesDirtyScopeAndDoesNotCleanDirtyWorktree()throws Exception{
        Path root=FGitFixture.create();FGitFixture.write(root.resolve("a.txt"),"user edit");ChildTaskIsolation service=new ChildTaskIsolation(root);
        try{service.create("task","step","blocked",Collections.singletonList("a.txt"));fail();}catch(java.io.IOException expected){}assertFalse(Files.exists(root.resolve(".minion/git-worktrees/blocked")));
        Path clean=FGitFixture.create();service=new ChildTaskIsolation(clean);ChildTaskIsolation.Record r=service.create("task","step","dirty",Collections.singletonList("a.txt"));FGitFixture.write(Paths.get(r.worktree).resolve("a.txt"),"child code");try{service.remove("dirty");fail();}catch(java.io.IOException expected){}assertTrue(Files.exists(Paths.get(r.worktree).resolve("a.txt")));
    }
    @Test public void baselineCannotBeWashedByFreshPreviewAndOutOfScopeIsRefused()throws Exception{
        Path root=FGitFixture.create();ChildTaskIsolation service=new ChildTaskIsolation(root);ChildTaskIsolation.Record r=service.create("task","step","baseline",Collections.singletonList("a.txt"));FGitFixture.write(root.resolve("a.txt"),"user newer");
        try{service.expectedTargetHash(r,"a.txt");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("基线"));}
        try{service.expectedTargetHash(r,"other.txt");fail();}catch(java.io.IOException expected){}assertEquals("user newer",new String(Files.readAllBytes(root.resolve("a.txt")),java.nio.charset.StandardCharsets.UTF_8));
    }
    @Test public void headAdvanceInvalidatesBaselineAndIgnoredBuildOutputDoesNotBlockRemoval()throws Exception{
        Path root=FGitFixture.create();ChildTaskIsolation service=new ChildTaskIsolation(root);ChildTaskIsolation.Record r=service.create("task","step","head",Collections.singletonList("a.txt"));FGitFixture.advanceHead(root);try{service.expectedTargetHash(r,"a.txt");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("HEAD"));}
        // 2026-12-02：“干净”按 git 自己的口径（与 Claude Code 的 ExitWorktree 一致）：被 .gitignore 忽略的构建产物不算改动。
        // 以前连 ignored 文件也算脏，子任务在 worktree 里编译一次就永远清不掉
        Path other=FGitFixture.create();ChildTaskIsolation second=new ChildTaskIsolation(other);ChildTaskIsolation.Record built=second.create("task","step","ignored",Collections.singletonList("a.txt"));FGitFixture.write(other.resolve(".git/info/exclude"),"target/\n");FGitFixture.write(Paths.get(built.worktree).resolve("target/classes/A.class"),"build output");second.remove("ignored");
        assertEquals("removed",second.load("ignored").status);assertFalse(Files.exists(Paths.get(built.worktree)));
    }
    /** 合并已联合验证通过、HEAD 没动、残留改动都在登记范围内：都是子任务的产物，不用确认就能清理（以前这里是个死胡同） */
    @Test public void validatedMergeLeftoversInsideScopeAreRemovableButNotBeforeValidation()throws Exception{
        Path root=FGitFixture.create();FGitFixture.write(root.resolve(".git/info/exclude"),"target/\n");ChildTaskIsolation service=new ChildTaskIsolation(root);   // 构建产物按 git 的口径忽略
        ChildTaskIsolation.Record r=service.create("task","step","validated",Collections.singletonList("src/"));
        FGitFixture.write(Paths.get(r.worktree).resolve("src/a.txt"),"child code");FGitFixture.write(Paths.get(r.worktree).resolve("target/classes/A.class"),"build output");
        try{service.remove("validated");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("dirty"));}
        r=service.start(r);r=service.returned(r,true);r=service.reviewFromParent(r,"已读产物");
        service.expectedTargetHash(r,"src/a.txt");service.markMerged(r);service.validateFromParent(r,true,"测试通过");
        service.remove("validated");assertEquals("removed",service.load("validated").status);assertFalse(Files.exists(Paths.get(r.worktree)));
        // 范围外还有改动：合并验收没有覆盖到，仍然保留
        ChildTaskIsolation.Record wide=service.create("task","step","wide",Collections.singletonList("src/"));
        FGitFixture.write(Paths.get(wide.worktree).resolve("src/a.txt"),"child code");FGitFixture.write(Paths.get(wide.worktree).resolve("notes.txt"),"extra");
        wide=service.start(wide);wide=service.returned(wide,true);wide=service.reviewFromParent(wide,"已读产物");
        service.expectedTargetHash(wide,"src/a.txt");service.markMerged(wide);service.validateFromParent(wide,true,"测试通过");
        try{service.remove("wide");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("notes.txt"));}
        assertTrue(Files.exists(Paths.get(wide.worktree)));
    }
    /** 有未提交改动或新提交：默认拒绝并列出来；调用方已得到用户确认（discard=true）才丢弃 */
    @Test public void uncommittedChangesOrNewCommitsNeedAnExplicitDiscard()throws Exception{
        Path root=FGitFixture.create();ChildTaskIsolation service=new ChildTaskIsolation(root);
        ChildTaskIsolation.Record dirty=service.create("task","step","dirty",Collections.singletonList("a.txt"));
        FGitFixture.write(Paths.get(dirty.worktree).resolve("a.txt"),"child code");
        try{service.remove("dirty");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("a.txt"));}
        service.remove("dirty",true);assertFalse(Files.exists(Paths.get(dirty.worktree)));
        ChildTaskIsolation.Record committed=service.create("task","step","committed",Collections.singletonList("a.txt"));
        FGitFixture.git(Paths.get(committed.worktree),"-c","user.name=t","-c","user.email=t@invalid","commit","--allow-empty","-m","child");
        try{service.remove("committed");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("HEAD"));}
        service.remove("committed",true);assertFalse(Files.exists(Paths.get(committed.worktree)));
    }
    /** 2026-12-03：创建失败（建不了目录 / git 报错 / 超时）不再留下停在 creating 的登记；半成品当场清理，remove 可直接收口 */
    @Test public void creationFailureLeavesNoStuckRecordOrHalfMadeWorktree()throws Exception{
        Path root=FGitFixture.create();FGitFixture.write(root.resolve(".minion/git-worktrees"),"not a directory");   // 让 worktree 目录建不出来
        ChildTaskIsolation service=new ChildTaskIsolation(root);
        try{service.create("task","step","stuck",Collections.singletonList("a.txt"));fail();}catch(java.io.IOException expected){}
        assertEquals("以前停在 creating，永远清不掉", "creation_failed",service.load("stuck").status);
        assertTrue(service.load("stuck").error,service.load("stuck").error.contains("已清理"));
        service.remove("stuck");assertEquals("removed",service.load("stuck").status);
    }
    /** creating 只应持续一次 create 调用：登记停滞十分钟以上即视为创建它的进程已不在，remove 清掉半成品；新鲜的 creating 仍拒绝 */
    @Test public void staleCreatingRecordIsCleanedUpAfterTenMinutes()throws Exception{
        Path root=FGitFixture.create();ChildTaskIsolation service=new ChildTaskIsolation(root);
        ChildTaskIsolation.Record r=service.create("task","step","crashed",Collections.singletonList("a.txt"));
        Path recordFile=root.resolve(".minion/git-worktree-records/crashed.json");
        String json=new String(Files.readAllBytes(recordFile),java.nio.charset.StandardCharsets.UTF_8).replace("\"ready\"","\"creating\"");
        Files.write(recordFile,json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try{service.remove("crashed");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("正在创建中"));}
        Files.setLastModifiedTime(recordFile,java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofMinutes(11))));
        service.remove("crashed");
        assertEquals("removed",service.load("crashed").status);assertTrue(service.load("crashed").error,service.load("crashed").error.contains("半成品已清理"));
        assertFalse(Files.exists(Paths.get(r.worktree)));
    }
}
