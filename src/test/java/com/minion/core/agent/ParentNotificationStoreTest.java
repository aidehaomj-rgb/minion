package com.minion.core.agent;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class ParentNotificationStoreTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private ParentNotificationStore store(Path root)throws Exception{return new ParentNotificationStore(root,"session-1");}
    private ParentNotificationStore.Notice publish(ParentNotificationStore store,String task,long revision,String current)throws Exception{
        return store.publish(task,revision,"execution-1","child-1","returned_needs_review","result","transcript.json",current,revision);
    }

    @Test public void admittedSurvivesRestartAndPromotedIsNotInjectedAgain()throws Exception{
        Path root=tmp.newFolder("restart").toPath();
        ParentNotificationStore store=store(root);
        publish(store,"task-1",1,"task-1");
        assertTrue(Files.isRegularFile(store.file()));
        assertEquals(1,store(root).pending("task-1",1).size());

        List<ParentNotificationStore.Notice> pending=store.pending("task-1",1);
        store.promoted(pending,"message-1");
        ParentNotificationStore reloaded=store(root);
        assertTrue(reloaded.pending("task-1",1).isEmpty());
        assertEquals("message-1",reloaded.snapshot().get(0).promotedMessageId);
        assertEquals(ParentNotificationStore.PROMOTED,reloaded.snapshot().get(0).state);
    }

    @Test public void staleRevisionIsDiscardedWithoutEnteringTheNewTask()throws Exception{
        ParentNotificationStore store=store(tmp.newFolder("stale").toPath());
        publish(store,"task-1",1,"task-2");
        assertEquals(0,store.pending("task-2",1).size());
        assertEquals(ParentNotificationStore.DISCARDED,store.snapshot().get(0).state);
        assertEquals("stale_revision",store.snapshot().get(0).reason);
    }

    @Test public void staleAdmissionIsSettledInsteadOfBlockingForever()throws Exception{
        Path root=tmp.newFolder("settle").toPath();
        ParentNotificationStore store=store(root);
        publish(store,"task-1",1,"task-1");
        store.discardStale("task-1",2,"superseded");
        ParentNotificationStore reloaded=store(root);
        assertTrue(reloaded.pending("task-1",1).isEmpty());
        assertTrue(reloaded.pending("task-1",2).isEmpty());
        assertEquals(ParentNotificationStore.DISCARDED,reloaded.snapshot().get(0).state);
    }

    @Test public void oneExecutionCannotPublishDuplicateTerminalNotifications()throws Exception{
        ParentNotificationStore store=store(tmp.newFolder("dedup").toPath());
        assertNotNull(publish(store,"task-1",1,"task-1"));
        assertNull(publish(store,"task-1",1,"task-1"));
        assertEquals(1,store.snapshot().size());
    }

    @Test public void failedAdmissionDoesNotLeaveAnInMemoryOrphan()throws Exception{
        Path root=tmp.newFolder("failure").toPath();
        ParentNotificationStore store=store(root);
        Files.createDirectories(store.file());
        Files.write(store.file().resolve("occupied"),"x".getBytes("UTF-8"));
        try{publish(store,"task-1",1,"task-1");fail("写盘必须失败");}catch(Exception expected){}
        assertTrue(store.snapshot().isEmpty());
        assertEquals(0,store.count(ParentNotificationStore.ADMITTED));
    }

    @Test public void corruptLedgerFailsWithoutOverwritingIt()throws Exception{
        Path root=tmp.newFolder("corrupt").toPath();
        Path file=root.resolve(".minion/control-notices/session-1.json");
        Files.createDirectories(file.getParent());
        Files.write(file,"not-json".getBytes("UTF-8"));
        try{store(root);fail("损坏台账不能静默重建");}catch(Exception expected){}
        assertEquals("not-json",new String(Files.readAllBytes(file),"UTF-8"));
    }

    /** 让台账写不了盘：把台账文件换成一个非空目录（原子写的目标落不下去）。确定性故障，不靠时序。 */
    private static void blockLedger(ParentNotificationStore store)throws Exception{
        Files.deleteIfExists(store.file());
        Files.createDirectories(store.file().resolve("occupied"));
        Files.write(store.file().resolve("occupied").resolve("keep"),"x".getBytes("UTF-8"));
    }
    private static void unblockLedger(ParentNotificationStore store)throws Exception{
        Files.deleteIfExists(store.file().resolve("occupied").resolve("keep"));
        Files.deleteIfExists(store.file().resolve("occupied"));
        Files.deleteIfExists(store.file());
    }

    /** 会话写前日志成功、promoted 写失败：通知已经在对话里，内存不能退回 admitted（否则下一个安全点再注入一遍）。 */
    @Test public void promotedIsNotRolledBackWhenTheLedgerCannotBeWritten()throws Exception{
        ParentNotificationStore store=store(tmp.newFolder("promote-fails").toPath());
        publish(store,"task-1",1,"task-1");
        List<ParentNotificationStore.Notice> pending=store.pending("task-1",1);
        blockLedger(store);

        assertFalse("写盘失败要如实报告",store.promoted(pending,"message-1"));
        assertTrue("这一次迁移还没写上盘",store.dirty());
        assertTrue("内存状态不回退：不会再被当成待处理",store.pending("task-1",1).isEmpty());
        assertEquals(ParentNotificationStore.PROMOTED,store.snapshot().get(0).state);
        assertEquals("message-1",store.snapshot().get(0).promotedMessageId);
        assertNotNull(store.unreportedWriteProblem());
        assertNull("同一种故障只报一次",store.unreportedWriteProblem());

        unblockLedger(store);
        assertTrue(store.flush());
        assertFalse(store.dirty());
        ParentNotificationStore reloaded=store(store.file().getParent().getParent().getParent());
        assertTrue(reloaded.pending("task-1",1).isEmpty());
        assertEquals(ParentNotificationStore.PROMOTED,reloaded.snapshot().get(0).state);
        assertEquals("message-1",reloaded.snapshot().get(0).promotedMessageId);
    }

    @Test public void staleDiscardIsNotRolledBackWhenTheLedgerCannotBeWritten()throws Exception{
        ParentNotificationStore store=store(tmp.newFolder("discard-fails").toPath());
        publish(store,"task-1",1,"task-1");
        blockLedger(store);
        assertFalse(store.discardStale("task-1",2,"superseded"));
        assertTrue(store.dirty());
        assertTrue("作废同样是已经成立的事实",store.pending("task-1",1).isEmpty());
        assertEquals(ParentNotificationStore.DISCARDED,store.snapshot().get(0).state);
        unblockLedger(store);
        assertTrue(store.flush());
        assertTrue(store(store.file().getParent().getParent().getParent()).pending("task-1",1).isEmpty());
    }

    /** 崩溃在「会话写前日志成功、promoted 未写盘」之间：盘上还是 admitted，对话里已经有带通知 ID 的控制消息。 */
    @Test public void restartReconcilesNoticesWhoseMessageAlreadyReachedTheConversation()throws Exception{
        Path root=tmp.newFolder("crash-window").toPath();
        ParentNotificationStore before=store(root);
        ParentNotificationStore.Notice notice=publish(before,"task-1",1,"task-1");
        com.minion.core.llm.Message delivered=com.minion.core.llm.Message.taskControl("[后台子Agent返回] childId=child-1");
        delivered.noticeIds=java.util.Collections.singletonList(notice.id);

        ParentNotificationStore after=store(root);
        assertEquals("盘上仍是 admitted",1,after.pending("task-1",1).size());
        assertEquals(1,after.reconcile(java.util.Arrays.asList(delivered)));

        assertTrue("对话里已有的通知不再注入",after.pending("task-1",1).isEmpty());
        assertEquals(ParentNotificationStore.PROMOTED,after.snapshot().get(0).state);
        assertEquals(delivered.eventId,after.snapshot().get(0).promotedMessageId);
        ParentNotificationStore onDisk=store(root);
        assertEquals("对账结果已落盘",ParentNotificationStore.PROMOTED,onDisk.snapshot().get(0).state);
        assertEquals("重复对账不再有变化",0,after.reconcile(java.util.Arrays.asList(delivered)));
    }

    @Test public void reconcileLeavesNoticesThatNeverReachedTheConversationAdmitted()throws Exception{
        Path root=tmp.newFolder("partly-delivered").toPath();
        ParentNotificationStore store=store(root);
        ParentNotificationStore.Notice delivered=publish(store,"task-1",1,"task-1");
        ParentNotificationStore.Notice notDelivered=store.publish("task-1",1,"execution-2","child-2","failed","结果二","transcript.json","task-1",1);
        com.minion.core.llm.Message message=com.minion.core.llm.Message.taskControl("[后台子Agent返回] childId=child-1");
        message.noticeIds=java.util.Collections.singletonList(delivered.id);

        assertEquals(1,store.reconcile(java.util.Arrays.asList(message)));
        List<ParentNotificationStore.Notice> pending=store.pending("task-1",1);
        assertEquals(1,pending.size());
        assertEquals(notDelivered.id,pending.get(0).id);
        assertEquals(ParentNotificationStore.ADMITTED,store.snapshot().get(1).state);
    }

    /** 控制消息里的通知 ID 只随会话持久化：不进模型请求；请求副本原样带着它。 */
    @Test public void noticeIdsStayOutOfTheModelRequestButSurviveTheRequestCopy(){
        com.minion.core.llm.Message message=com.minion.core.llm.Message.taskControl("x");
        message.noticeIds=java.util.Collections.singletonList("notice-1");
        assertEquals("{\"role\":\"user\",\"content\":\"x\"}",message.toApiJson().toString());
        assertEquals(java.util.Collections.singletonList("notice-1"),message.copyForRequest().noticeIds);
        com.minion.core.llm.Message legacy=new com.google.gson.Gson().fromJson("{\"role\":\"user\",\"content\":\"old\"}",com.minion.core.llm.Message.class);
        assertNull("旧事件不带这个字段",legacy.noticeIds);
        assertTrue(new com.google.gson.Gson().toJson(legacy).contains("\"content\":\"old\""));
    }

    /** 2.4.45 B1：带证据范围与结构化成果清单的通知落盘，重启后仍在；同一执行重复发布不产生第二条。 */
    @Test public void manifestAndEvidencePathsSurviveRestartAndDuplicatePublishIsIgnored()throws Exception{
        Path root=tmp.newFolder("manifest").toPath();
        ChildArtifactManifest manifest=new ChildArtifactManifest();
        manifest.schemaVersion=1;manifest.siteId="portal-east";manifest.kind="table";manifest.status="complete";
        manifest.childId="child-1";manifest.attempt=1;manifest.rowCount=12;manifest.queryDigest=ChildArtifactValidator.queryDigest("region=华东");
        ParentNotificationStore store=store(root);
        ParentNotificationStore.Notice notice=store.publish("task-1",1,"execution-1","child-1","returned_needs_review","result","transcript.json","task-1",1,
                java.util.Arrays.asList("out/east.csv","out/east.manifest.json"),manifest);
        assertNotNull(notice);
        assertEquals(2,notice.evidencePaths.size());
        assertEquals("portal-east",notice.artifactManifest.siteId);
        assertNull("同一执行重复发布不产生第二条",store.publish("task-1",1,"execution-1","child-1","returned_needs_review","result","transcript.json","task-1",1,null,manifest));
        assertEquals(1,store(root).snapshot().size());
        ParentNotificationStore.Notice reloaded=store(root).snapshot().get(0);
        assertEquals(java.util.Arrays.asList("out/east.csv","out/east.manifest.json"),reloaded.evidencePaths);
        assertEquals(12,reloaded.artifactManifest.rowCount);
        assertEquals("child-1",reloaded.artifactManifest.childId);
        assertEquals(ChildArtifactValidator.queryDigest("region=华东"),reloaded.artifactManifest.queryDigest);
    }

    /** 清单字段出现之前写下的台账：读出来两个新字段都是 null，通知照常可以进入对话。 */
    @Test public void noticesWrittenWithoutAManifestStillLoadAndDeliver()throws Exception{
        Path root=tmp.newFolder("legacy-manifest").toPath();
        ParentNotificationStore legacy=store(root);publish(legacy,"task-1",1,"task-1");
        String json=new String(Files.readAllBytes(legacy.file()),java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(json,json.contains("evidencePaths"));assertFalse(json,json.contains("artifactManifest"));
        ParentNotificationStore.Notice old=store(root).snapshot().get(0);
        assertNull(old.evidencePaths);assertNull(old.artifactManifest);
        assertEquals(1,store(root).pending("task-1",1).size());
        ParentNotificationStore.Notice plain=publish(store(root),"task-2",1,"task-2");
        assertNull("不带清单的旧口径发布结果里也没有这两个字段",plain.evidencePaths);assertNull(plain.artifactManifest);
    }
}
