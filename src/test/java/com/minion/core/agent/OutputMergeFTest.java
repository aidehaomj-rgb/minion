package com.minion.core.agent;

import com.minion.core.tools.Workspace;
import com.minion.core.checkpoint.CheckpointStore;
import java.nio.file.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class OutputMergeFTest {
    private static final class Fixture {
        Path root,output;TaskState state=new TaskState();String child;OutputMerge merge;
        Fixture()throws Exception{root=Files.createTempDirectory("minion-f-merge-");output=root.resolve(".minion/output");Files.createDirectories(output);FGitFixture.write(output.resolve("piece.txt"),"child");state.begin("parent",true); TaskState.Child c=state.startChild("piece");child=c.id;state.isolateChild(child,output.toString());state.finishChild(child,"returned",true,"record");assertTrue(state.reviewChild(child));merge=new OutputMerge(new Workspace(root.toString()),new CheckpointStore(root,root.resolve(".minion/checkpoints")));}  // 2026-12-03：目标 report.txt 原本不存在（非隔离输出没有派发基线，已存在的不同内容不再被整文件覆盖）
        OutputMerge.Plan plan()throws Exception{return merge.inspect(state.child(child),"piece.txt","report.txt");}
    }
    @Test public void targetSourceAndOutputRootChangesInvalidatePreview()throws Exception{
        Fixture f=new Fixture();OutputMerge.Plan p=f.plan();FGitFixture.write(f.root.resolve("report.txt"),"user newer");try{f.merge.apply(p,f.state);fail();}catch(java.io.IOException expected){}assertEquals("user newer",new String(Files.readAllBytes(f.root.resolve("report.txt")),java.nio.charset.StandardCharsets.UTF_8));
        p=f.plan();FGitFixture.write(f.output.resolve("piece.txt"),"child newer");try{f.merge.apply(p,f.state);fail();}catch(java.io.IOException expected){}
        p=f.plan();f.state.isolateChild(f.child,f.root.resolve("other-output").toString());try{f.merge.apply(p,f.state);fail();}catch(java.io.IOException expected){}
    }
    @Test public void forgedModifiedAndConsumedPlansCannotWrite()throws Exception{
        Fixture f=new Fixture();try{f.merge.apply(new OutputMerge.Plan(),f.state);fail();}catch(java.io.IOException expected){}
        OutputMerge.Plan p=f.plan();p.target=f.root.resolve("other.txt");try{f.merge.apply(p,f.state);fail();}catch(java.io.IOException expected){}assertFalse(Files.exists(f.root.resolve("other.txt")));
        p=f.plan();String applied=f.merge.apply(p,f.state);assertTrue(applied,applied.contains("merged_needs_validation"));try{f.merge.apply(p,f.state);fail();}catch(java.io.IOException expected){}
        OutputMerge.Plan duplicate=f.plan();try{f.merge.apply(duplicate,f.state);fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("重复"));}
    }
    @Test public void mergeNeedsFreshActualParentReceiptAndUnchangedFiles()throws Exception{
        Fixture f=new Fixture();f.state.recordEvidence("root","Build",true,"old test",null);String old=f.state.evidence.get(f.state.evidence.size()-1).id;Thread.sleep(5);f.merge.apply(f.plan(),f.state);assertEquals("merged_needs_validation",f.state.child(f.child).status);
        try{f.merge.validateFromParent(f.child,f.state,true,"tests pass",Collections.singletonList(old));fail();}catch(java.io.IOException expected){}
        f.state.recordEvidence("root","Build",true,"joint tests pass",null);String fresh=f.state.evidence.get(f.state.evidence.size()-1).id;assertEquals("validated",f.merge.validateFromParent(f.child,f.state,true,"joint tests pass",Collections.singletonList(fresh)).status);assertEquals("validated",f.state.child(f.child).status);
        Fixture changed=new Fixture();changed.merge.apply(changed.plan(),changed.state);FGitFixture.write(changed.root.resolve("report.txt"),"user after merge");changed.state.recordEvidence("root","Build",true,"pass",null);String receipt=changed.state.evidence.get(changed.state.evidence.size()-1).id;try{changed.merge.validateFromParent(changed.child,changed.state,true,"pass",Collections.singletonList(receipt));fail();}catch(java.io.IOException expected){}
    }
    /** 2026-12-03（开发说明 §5）：代码 worktree 的合并走三方合并——base = 派发提交里的目标，ours = 主目录当前，theirs = 子 Agent 产物。
     *  用户改了同一行 → 冲突不写入；改了不同行 → 自动合并；子 Agent 没改 → 保留主目录。HEAD 基线变化仍拒绝。 */
    @Test public void codeWorktreeMergeUsesThreeWayMergeInsteadOfOverwrite()throws Exception{
        Path root=FGitFixture.create();
        FGitFixture.write(root.resolve("a.txt"),"l1\nl2\nl3\nl4\n");   // 基线 4 行：两边改不同行才可能自动合并
        FGitFixture.git(root,"-c","user.name=t","-c","user.email=t@invalid","commit","--allow-empty","-m","base");FGitFixture.git(root,"add","a.txt");FGitFixture.git(root,"-c","user.name=t","-c","user.email=t@invalid","commit","-m","4 lines");
        TaskState state=new TaskState();state.begin("code",true);TaskState.Child child=state.startChild("code");ChildTaskIsolation service=new ChildTaskIsolation(root);ChildTaskIsolation.Record isolated=service.create(state.id,"step","code",Collections.singletonList("a.txt"));state.isolateChild(child.id,isolated.worktree);state.finishChild(child.id,"returned",true,"record");state.reviewChild(child.id);
        OutputMerge merge=new OutputMerge(new Workspace(root.toString()),new CheckpointStore(root,root.resolve(".minion/checkpoints")));
        FGitFixture.write(Paths.get(isolated.worktree).resolve("a.txt"),"child l1\nl2\nl3\nl4\n");FGitFixture.write(root.resolve("a.txt"),"user l1\nl2\nl3\nl4\n");
        OutputMerge.Plan conflict=merge.inspect(state.child(child.id),"a.txt","a.txt");
        assertEquals("CONFLICT",conflict.mergeStatus);assertTrue(conflict.preview,conflict.preview.contains("<<<<<<< ours"));
        try{merge.apply(conflict,state);fail("同一行两边都改，不得覆盖");}catch(java.io.IOException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("冲突"));}
        assertEquals("user l1\nl2\nl3\nl4\n",new String(Files.readAllBytes(root.resolve("a.txt")),java.nio.charset.StandardCharsets.UTF_8));
        // 用户改的是另一行（第 1 行，子 Agent 改第 4 行）：自动合并
        FGitFixture.write(root.resolve("a.txt"),"user l1\nl2\nl3\nl4\n");FGitFixture.write(Paths.get(isolated.worktree).resolve("a.txt"),"l1\nl2\nl3\nchild l4\n");
        OutputMerge.Plan merged=merge.inspect(state.child(child.id),"a.txt","a.txt");
        assertEquals(merged.preview,"MERGED",merged.mergeStatus);
        String result=merge.apply(merged,state);assertTrue(result,result.contains("已合并"));
        assertEquals("user l1\nl2\nl3\nchild l4\n",new String(Files.readAllBytes(root.resolve("a.txt")),java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("merged_needs_validation",state.child(child.id).status);
        FGitFixture.git(root,"add","a.txt");FGitFixture.git(root,"-c","user.name=t","-c","user.email=t@invalid","commit","-m","merged");
        // 子 Agent 没改这个文件（产物等于基线）：保留主目录
        ChildTaskIsolation.Record second=service.create(state.id,"step2","code2",Collections.singletonList("a.txt"));TaskState.Child child2=state.startChild("code2");state.isolateChild(child2.id,second.worktree);state.finishChild(child2.id,"returned",true,"record");state.reviewChild(child2.id);
        FGitFixture.write(root.resolve("a.txt"),"user l1\nl2\nl3\nchild l4\nuser again\n");
        OutputMerge.Plan keepOurs=merge.inspect(state.child(child2.id),"a.txt","a.txt");assertEquals("KEEP_OURS",keepOurs.mergeStatus);
        assertTrue(merge.apply(keepOurs,state).contains("无需合并"));
        assertEquals("user l1\nl2\nl3\nchild l4\nuser again\n",new String(Files.readAllBytes(root.resolve("a.txt")),java.nio.charset.StandardCharsets.UTF_8));
        // HEAD 基线变化（主仓库有新提交）：拒绝合并
        FGitFixture.git(root,"add","a.txt");FGitFixture.git(root,"-c","user.name=t","-c","user.email=t@invalid","commit","-m","user again");
        ChildTaskIsolation.Record third=service.create(state.id,"step3","code3",Collections.singletonList("a.txt"));TaskState.Child child3=state.startChild("code3");state.isolateChild(child3.id,third.worktree);state.finishChild(child3.id,"returned",true,"record");state.reviewChild(child3.id);
        FGitFixture.write(Paths.get(third.worktree).resolve("a.txt"),"third\nl2\nl3\nl4\n");FGitFixture.advanceHead(root);
        try{merge.inspect(state.child(child3.id),"a.txt","a.txt");fail();}catch(java.io.IOException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("HEAD"));}
    }
}
