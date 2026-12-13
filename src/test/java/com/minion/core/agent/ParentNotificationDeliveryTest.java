package com.minion.core.agent;

import com.google.gson.Gson;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP13 §6.4「失败与恢复」：通知进了对话之后的几种落盘故障，都不许把同一条结果注入第二遍，也不许静默丢掉。
 * 故障是确定性的（把台账文件换成非空目录、让写前日志在某一条上抛错），不靠时序。
 */
public class ParentNotificationDeliveryTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static final class RecordingUi implements AgentUi {
        final List<String> warnings=new ArrayList<String>();
        @Override public void onWarning(String message){warnings.add(message);}
    }

    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();

    private AgentLoop newLoop() {
        ToolRegistry registry=new ToolRegistry();
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(),null,ws,Session.create(tmp.getRoot().getPath(),"test-model"));
        loops.add(loop);
        return loop;
    }

    @After public void cleanup(){for(AgentLoop loop:loops)loop.shutdown();}

    private static String taskId(AgentLoop loop){return loop.session().taskState.id;}
    private static long revision(AgentLoop loop){return loop.session().taskState.revision();}

    private static int countContaining(List<Message> messages,String text){
        int n=0;for(Message m:messages)if(m.content!=null&&m.content.contains(text))n++;return n;
    }

    private static String text(com.google.gson.JsonObject frame,String key){
        return frame.has(key)&&frame.get(key).isJsonPrimitive()?frame.get(key).getAsString():null;
    }

    private static List<Message> deliveredNotices(AgentLoop loop){
        List<Message> out=new ArrayList<Message>();
        for(Message m:loop.session().messages)if(m.noticeIds!=null&&!m.noticeIds.isEmpty())out.add(m);
        return out;
    }

    /** 把盘上的台账改回「进程在 promoted 写盘之前退出」时的样子：那条通知还是 admitted */
    private static void rewindLedgerToTheCrashWindow(AgentLoop loop,final int index)throws IOException{
        Path file=loop.childNotifications.file();
        Gson gson=new Gson();
        ParentNotificationStore.Notice[] saved=gson.fromJson(new String(Files.readAllBytes(file),StandardCharsets.UTF_8),
                ParentNotificationStore.Notice[].class);
        saved[index].state=ParentNotificationStore.ADMITTED;saved[index].promotedMessageId=null;
        Files.write(file,gson.toJson(saved).getBytes(StandardCharsets.UTF_8));
    }

    /** 让台账写不了盘：台账文件换成一个非空目录。会话写前日志不受影响。 */
    private static void blockLedger(AgentLoop loop)throws IOException{
        Path file=loop.childNotifications.file();
        Files.deleteIfExists(file);
        Files.createDirectories(file.resolve("occupied"));
        Files.write(file.resolve("occupied").resolve("keep"),"x".getBytes(StandardCharsets.UTF_8));
    }
    private static void unblockLedger(AgentLoop loop)throws IOException{
        Path file=loop.childNotifications.file();
        Files.deleteIfExists(file.resolve("occupied").resolve("keep"));
        Files.deleteIfExists(file.resolve("occupied"));
        Files.deleteIfExists(file);
    }

    /** §6.4：会话写前日志成功、promoted 写失败——极端重放窗口。通知只在对话里出现一次，台账恢复后补记。 */
    @Test public void aNoticeIsNotInjectedTwiceWhenThePromotedMarkCannotBeWritten()throws Exception{
        AgentLoop loop=newLoop();
        SessionStore sessions=new SessionStore(tmp.newFolder("sessions").toPath());
        loop.setSessionStore(sessions);
        loop.session().taskState.begin("处理子任务结果",true);
        String task=taskId(loop);long rev=revision(loop);
        ParentNotificationStore.Notice notice=loop.childNotifications.publish(task,rev,"execution-1","child-1",
                "returned_needs_review","[后台子Agent返回] childId=child-1 结果甲",null,task,rev);
        blockLedger(loop);

        loop.drainControlNotices();
        assertEquals("写前日志成功：通知已在对话里",1,countContaining(loop.session().messages,"结果甲"));
        assertEquals(java.util.Collections.singletonList(notice.id),deliveredNotices(loop).get(0).noticeIds);
        assertTrue("内存里已是 promoted，不会再被当成待处理",loop.childNotifications.pending(task,rev).isEmpty());
        assertTrue(loop.childNotifications.dirty());

        loop.drainControlNotices();
        loop.drainControlNotices();
        assertEquals("台账写不上也不能注入第二遍",1,countContaining(loop.session().messages,"结果甲"));

        unblockLedger(loop);
        loop.drainControlNotices();
        assertFalse("恢复后补写",loop.childNotifications.dirty());
        ParentNotificationStore onDisk=new ParentNotificationStore(tmp.getRoot().toPath(),loop.session().id);
        assertTrue(onDisk.pending(task,rev).isEmpty());
        assertEquals(ParentNotificationStore.PROMOTED,onDisk.snapshot().get(0).state);
        assertEquals(deliveredNotices(loop).get(0).eventId,onDisk.snapshot().get(0).promotedMessageId);
        assertEquals(1,countContaining(loop.session().messages,"结果甲"));
    }

    /** §6.4：会话消息落盘失败——不能先把队列全部取走再丢。没写进去的留在队列里，下一个安全点重试，且只交付一次。 */
    @Test public void queuedNoticesSurviveAFailedJournalWriteAndAreDeliveredOnce()throws Exception{
        AgentLoop loop=newLoop();
        final java.util.concurrent.atomic.AtomicBoolean failing=new java.util.concurrent.atomic.AtomicBoolean(true);
        SessionStore sessions=new SessionStore(tmp.newFolder("sessions").toPath()){
            @Override public void appendMessage(Session session,Message message)throws IOException{
                if(failing.get()&&message.content!=null&&message.content.contains("第二条"))
                    throw new IOException("磁盘已满");
                super.appendMessage(session,message);
            }
        };
        loop.setSessionStore(sessions);
        loop.queueControlNotice(Message.taskControl("[内存通道] 第一条"));
        loop.queueControlNotice(Message.taskControl("[内存通道] 第二条"));
        loop.queueControlNotice(Message.taskControl("[内存通道] 第三条"));

        try{loop.drainControlNotices();fail("写不进去必须让调用方知道");}
        catch(IllegalStateException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("会话事件记录失败"));}
        assertEquals(1,countContaining(loop.session().messages,"第一条"));
        assertEquals("失败的那一条和它后面的都还在队列里",2,loop.pendingControlNoticeCount());

        failing.set(false);
        loop.drainControlNotices();
        assertEquals(0,loop.pendingControlNoticeCount());
        assertEquals(1,countContaining(loop.session().messages,"第一条"));
        assertEquals(1,countContaining(loop.session().messages,"第二条"));
        assertEquals(1,countContaining(loop.session().messages,"第三条"));
    }

    /** §6.6-11：崩溃恢复。盘上还是 admitted、对话里已经有那条通知——恢复后补记 promoted，不重复注入，也不自动开轮。 */
    @Test public void aRestoredSessionDoesNotInjectANoticeThatIsAlreadyInTheConversation()throws Exception{
        Path sessionsDir=tmp.newFolder("sessions").toPath();
        AgentLoop first=newLoop();
        SessionStore sessions=new SessionStore(sessionsDir);
        first.setSessionStore(sessions);
        first.session().taskState.begin("恢复对账",true);
        String task=taskId(first),id=first.session().id;long rev=revision(first);
        ParentNotificationStore.Notice notice=first.childNotifications.publish(task,rev,"execution-1","child-1",
                "returned_needs_review","[后台子Agent返回] childId=child-1 结果乙",null,task,rev);
        first.drainControlNotices();
        first.persistSession();
        assertEquals(1,countContaining(first.session().messages,"结果乙"));
        rewindLedgerToTheCrashWindow(first,0);

        AgentLoop restored=newLoop();
        restored.setSessionStore(sessions);
        restored.restoreSession(sessions.load(id));
        assertEquals("对账补记 promoted",ParentNotificationStore.PROMOTED,restored.childNotifications.snapshot().get(0).state);
        assertTrue(restored.childNotifications.pending(task,rev).isEmpty());
        restored.drainControlNotices();
        assertEquals("对话里已有的通知不再注入第二遍",1,countContaining(restored.session().messages,"结果乙"));
        assertEquals(java.util.Collections.singletonList(notice.id),deliveredNotices(restored).get(0).noticeIds);
    }

    /** §6.6-14：单次运行（-p）结束时还有子 Agent 结果没进对话——没有在跑的子 Agent、台账里有一条没处理的：明说，
     *  给出接着办的办法；没有可报的就不发这一帧。 */
    @Test public void aSingleRunThatEndsBeforeAResultReachedTheConversationSaysSo()throws Exception{
        AgentLoop loop=newLoop();
        com.minion.core.cli.StreamJsonProtocol protocol=new com.minion.core.cli.StreamJsonProtocol(
                new java.io.PrintStream(new java.io.ByteArrayOutputStream(),true,"UTF-8"),true);
        assertEquals("没有可报的不发帧",0,com.minion.core.cli.HeadlessRunner.reportUndeliveredChildResults(protocol,loop,loop.session()));
        loop.session().taskState.begin("处理子任务结果",true);
        String task=taskId(loop);long rev=revision(loop);
        loop.childNotifications.publish(task,rev,"execution-1","child-1","returned_needs_review",
                "[后台子Agent返回] childId=child-1 结果丙",null,task,rev);

        java.io.ByteArrayOutputStream stdout=new java.io.ByteArrayOutputStream(),stderr=new java.io.ByteArrayOutputStream();
        java.io.PrintStream originalOut=System.out,originalErr=System.err;
        int reported;
        try{
            System.setOut(new java.io.PrintStream(stdout,true,"UTF-8"));
            System.setErr(new java.io.PrintStream(stderr,true,"UTF-8"));
            reported=com.minion.core.cli.HeadlessRunner.reportUndeliveredChildResults(
                    new com.minion.core.cli.StreamJsonProtocol(new java.io.PrintStream(stdout,true,"UTF-8"),true),loop,loop.session());
        }finally{System.setOut(originalOut);System.setErr(originalErr);}
        assertEquals(1,reported);
        String output=stdout.toString("UTF-8"),errors=stderr.toString("UTF-8");
        com.google.gson.JsonObject frame=null;
        for(String line:output.split("\r?\n")){
            if(line.trim().isEmpty())continue;
            com.google.gson.JsonObject parsed=new Gson().fromJson(line,com.google.gson.JsonObject.class);
            if("system".equals(text(parsed,"type"))&&"capability_limit".equals(text(parsed,"subtype")))frame=parsed;
        }
        assertNotNull("能力限制要明确输出一帧："+output,frame);
        String message=frame.get("message").getAsString();
        assertTrue(message,message.contains("单次运行（-p）到此结束")&&message.contains("还有 1 条子 Agent 结果没处理"));
        assertFalse("没有在跑的子 Agent 就不这么说",message.contains("没返回"));
        assertTrue("给出接着办的办法（会话 id）",message.contains("-r "+loop.session().id)&&message.contains("SDK 双向模式"));
        assertEquals(loop.session().id,frame.get("session_id").getAsString());
        assertTrue("stderr 也要说",errors.contains("[minion] 能力限制：单次运行（-p）到此结束"));
        assertEquals("只是报告：不开模型轮、不动台账",1,loop.undeliveredChildNotices());
        assertEquals(0,loop.pendingControlNoticeCount());
    }
}
