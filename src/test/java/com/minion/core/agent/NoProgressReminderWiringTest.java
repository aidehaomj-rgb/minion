package com.minion.core.agent;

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

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP13 §6.5-5：无进展提醒接在 AgentLoop 上。时间由测试给（{@code checkNoProgress(手动时钟)}），不 sleep，
 * 也不等 30 秒的节拍真打过来（只有「节拍自己不抛异常」那一条走节拍入口，用的子 Agent 是开关打开时就已经卡住的）。
 */
public class NoProgressReminderWiringTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final long MINUTE=60_000L;

    private static final class RecordingUi implements AgentUi {
        final List<String> warnings=new ArrayList<String>();
        /** 置上后下一次界面回调抛异常（模拟界面那一侧出错） */
        volatile boolean failNext;
        @Override public void onWarning(String message){
            if(failNext){failNext=false;throw new IllegalStateException("界面回调出错（测试）");}
            warnings.add(message);
        }
    }

    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();
    private RecordingUi ui;

    private AgentLoop newLoop() {
        ToolRegistry registry=new ToolRegistry();
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        ui=new RecordingUi();
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                ui,null,ws,Session.create(tmp.getRoot().getPath(),"test-model"));
        loop.session().taskState.begin("调研并整理",true);
        loops.add(loop);
        return loop;
    }

    @After public void cleanup(){for(AgentLoop loop:loops)loop.shutdown();}

    private static int countContaining(List<Message> messages,String text){
        int n=0;for(Message m:messages)if(m.content!=null&&m.content.contains(text))n++;return n;
    }

    /** 一个已经开始执行的子 Agent：任务状态里有记录、它的 SubAgentLoop 已登记并拿到执行范围（心跳能写回任务状态）、心跳已写 */
    private SubAgentLoop executing(AgentLoop loop,String assignment,long progressAt){
        TaskState.Child child=loop.session().taskState.startChild(assignment);
        SubAgentLoop sub=new SubAgentLoop("系统提示",assignment,loop.workspace.workDir(),new FakeLlmClient(),
                new ToolRegistry(),new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),ui);
        sub.setExecutionScope(loop.workspace,loop.session().taskState,child.id,
                new AgentToolPolicy(true,"",null,false));
        loop.activeChildren.put(child.id,sub);
        loop.session().taskState.childProgress(child.id,progressAt,0);
        return sub;
    }

    private static void assertMentions(String warning,String... fragments){
        for(String fragment:fragments)assertTrue(warning,warning.contains(fragment));
    }

    /** ui 档：只在界面提醒，不进对话、不改子 Agent 的状态；15 分钟第一次，之后按退避再来 */
    @Test public void uiModeOnlyWarnsInTheInterface(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("ui",15,240);
        assertTrue("开了提醒才有节拍",loop.noProgressCheckScheduled());
        long t0=System.currentTimeMillis();
        executing(loop,"整理接口清单",t0);
        String childId=loop.session().taskState.children.get(0).id;

        loop.checkNoProgress(t0+14*MINUTE);
        assertTrue("15 分钟之前不提醒",ui.warnings.isEmpty());
        loop.checkNoProgress(t0+15*MINUTE);
        assertEquals(1,ui.warnings.size());
        assertMentions(ui.warnings.get(0),"没有新进展","第 1 次提醒","不是失败","整理接口清单");
        assertFalse("提醒里带分工的首行，不带整段分工",ui.warnings.get(0).contains("系统提示"));
        assertEquals("界面提醒不进对话",0,loop.pendingControlNoticeCount());
        assertEquals("无进展不是失败：子 Agent 照常在跑","running",loop.session().taskState.child(childId).status);

        loop.checkNoProgress(t0+16*MINUTE);
        assertEquals("退避：下一条要等 30 分钟",1,ui.warnings.size());
        loop.checkNoProgress(t0+45*MINUTE);
        assertEquals(2,ui.warnings.size());
        assertMentions(ui.warnings.get(1),"第 2 次提醒");
        assertTrue(loop.session().messages.toString(),countContaining(loop.session().messages,"无进展提醒")==0);
    }

    /** 排队等槽位的子 Agent 没有在执行：等多久都不提醒；真正开始执行后才计时 */
    @Test public void aChildStillWaitingForASlotIsNotReminded(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("ui",15,240);
        long t0=System.currentTimeMillis();
        TaskState.Child queued=loop.session().taskState.startChild("排队中的子任务");
        loop.checkNoProgress(t0);                        // 第一次看到它：还在排队，没有心跳
        loop.checkNoProgress(t0+15*MINUTE);              // 排队 15 分钟不算卡住（在执行的才计时）
        loop.checkNoProgress(t0+9*60*MINUTE);
        assertTrue("状态是 running 但还没开始执行，不算卡住",ui.warnings.isEmpty());

        SubAgentLoop sub=new SubAgentLoop("系统提示","排队中的子任务",loop.workspace.workDir(),new FakeLlmClient(),
                new ToolRegistry(),new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),ui);
        long started=t0+9*60*MINUTE;
        loop.activeChildren.put(queued.id,sub);
        loop.session().taskState.childProgress(queued.id,started,0);
        loop.checkNoProgress(started+14*MINUTE);
        assertTrue(ui.warnings.isEmpty());
        loop.checkNoProgress(started+15*MINUTE);
        assertEquals(1,ui.warnings.size());
    }

    /** 等用户审批不是卡住：等多久都不提醒；批下来之后从那一刻重新计时 */
    @Test public void waitingForTheUsersApprovalIsNotReminded(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("ui",15,240);
        long t0=System.currentTimeMillis();
        SubAgentLoop sub=executing(loop,"等审批的子任务",t0);
        loop.checkNoProgress(t0+5*MINUTE);

        sub.userWaiting(true);
        loop.checkNoProgress(t0+9*60*MINUTE);
        assertTrue(ui.warnings.isEmpty());

        sub.userWaiting(false);   // 批下来：子 Agent 自己会把这一刻记成新进展
        long approved=loop.session().taskState.children.get(0).lastProgressAt;
        loop.checkNoProgress(approved+14*MINUTE);
        assertTrue(ui.warnings.isEmpty());
        loop.checkNoProgress(approved+15*MINUTE);
        assertEquals(1,ui.warnings.size());
    }

    /** model 档（单独 opt-in）：提醒排成控制消息，下一个安全点进对话；这期间有了新进展就撤回，不发 */
    @Test public void modelModeQueuesAReminderThatIsRetractedOnceTheChildMovesOn()throws Exception{
        AgentLoop loop=newLoop();
        loop.setSessionStore(new SessionStore(tmp.newFolder("sessions").toPath()));
        loop.configureNoProgressReminder("model",15,240);
        long t0=System.currentTimeMillis();
        executing(loop,"写一份数据核对说明",t0);
        TaskState task=loop.session().taskState;
        String childId=task.children.get(0).id;

        loop.checkNoProgress(t0+15*MINUTE);
        assertEquals("界面照常提醒",1,ui.warnings.size());
        assertEquals("另排了一条控制消息",1,loop.pendingControlNoticeCount());
        task.childProgress(childId,t0+16*MINUTE,0);
        loop.checkNoProgress(t0+16*MINUTE);
        assertEquals("提醒之后有了新进展：还没进对话的那条撤回",0,loop.pendingControlNoticeCount());

        loop.checkNoProgress(t0+31*MINUTE);
        assertEquals(1,loop.pendingControlNoticeCount());
        loop.drainControlNotices();
        assertEquals("进对话的提醒只有一条",1,countContaining(loop.session().messages,"[子 Agent 无进展提醒]"));
        assertEquals(0,loop.pendingControlNoticeCount());
    }

    /** model 档：子 Agent 结束、被取消、被用户的新补充改到旧修订、或者已经是另一次执行时，排着的提醒作废 */
    @Test public void aQueuedReminderIsDroppedWhenTheChildEndsOrBecomesStale(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("model",15,240);
        long t0=System.currentTimeMillis();
        SubAgentLoop sub=executing(loop,"第一份分工",t0);
        TaskState task=loop.session().taskState;
        String childId=task.children.get(0).id;

        loop.checkNoProgress(t0+15*MINUTE);
        assertEquals(1,loop.pendingControlNoticeCount());
        task.recordChildContinuation(childId,"继续把第二部分补上");   // 同一个子 Agent 的另一次执行
        loop.checkNoProgress(t0+16*MINUTE);
        assertEquals("旧执行的提醒不混进新执行",0,loop.pendingControlNoticeCount());
        loop.checkNoProgress(t0+30*MINUTE);
        assertEquals("新执行从头计时",0,loop.pendingControlNoticeCount());

        loop.checkNoProgress(t0+31*MINUTE);
        assertEquals(1,loop.pendingControlNoticeCount());
        loop.activeChildren.remove(childId);
        task.cancelChild(childId,"测试取消");
        loop.checkNoProgress(t0+32*MINUTE);
        assertEquals("子 Agent 已结束：排着的提醒作废",0,loop.pendingControlNoticeCount());
        loop.checkNoProgress(t0+9*60*MINUTE);
        assertEquals(0,loop.pendingControlNoticeCount());
        assertEquals("结束之后不再提醒（一共只有前面那两条）",2,ui.warnings.size());

        // 用户补充把任务修订推进：旧修订下的子 Agent 不提醒，排着的提醒也作废
        AgentLoop revised=newLoop();
        long r0=System.currentTimeMillis();
        executing(revised,"旧修订下的分工",r0);
        revised.configureNoProgressReminder("model",15,240);
        revised.checkNoProgress(r0+15*MINUTE);
        assertEquals(1,revised.pendingControlNoticeCount());
        revised.session().taskState.addGuidance("另外把附录也核对一遍");
        revised.checkNoProgress(r0+16*MINUTE);
        assertEquals(0,revised.pendingControlNoticeCount());
        revised.checkNoProgress(r0+9*60*MINUTE);
        assertEquals("旧修订：不提醒",0,revised.pendingControlNoticeCount());
        assertEquals(1,ui.warnings.size());
    }

    /** off 和不认识的取值：没有节拍，也不提醒。会话关闭后节拍摘掉 */
    @Test public void offUnknownModesAndClosedSessionsDoNothing(){
        AgentLoop loop=newLoop();
        long t0=System.currentTimeMillis();
        executing(loop,"没人提醒的子任务",t0);
        assertFalse("开关默认关：没有节拍",loop.noProgressCheckScheduled());
        for(String mode:new String[]{"off","","bogus","UI"})
            loop.configureNoProgressReminder(mode,15,240);
        assertFalse(loop.noProgressCheckScheduled());
        loop.checkNoProgress(t0+9*60*MINUTE);
        assertTrue(ui.warnings.isEmpty());

        loop.configureNoProgressReminder("ui",15,240);
        assertTrue(loop.noProgressCheckScheduled());
        loop.shutdown();
        assertFalse("会话关闭后不再占着节拍",loop.noProgressCheckScheduled());
        loop.checkNoProgress(t0+9*60*MINUTE);
        assertTrue(ui.warnings.isEmpty());
    }

    /** 配置的阈值生效：首次 5 分钟、上限 20 分钟 */
    @Test public void theConfiguredThresholdsReachTheReminder(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("ui",5,20);
        long t0=System.currentTimeMillis();
        executing(loop,"阈值核对",t0);
        loop.checkNoProgress(t0+5*MINUTE-1);
        assertTrue(ui.warnings.isEmpty());
        loop.checkNoProgress(t0+5*MINUTE);
        assertEquals(1,ui.warnings.size());
        assertMentions(ui.warnings.get(0),"第 1 次提醒");
        loop.checkNoProgress(t0+10*MINUTE);       // 第 1 次之后等 5 分钟
        assertEquals(2,ui.warnings.size());
        loop.checkNoProgress(t0+20*MINUTE);       // 第 2 次之后等 10 分钟
        assertEquals(3,ui.warnings.size());
        loop.checkNoProgress(t0+40*MINUTE);       // 第 3 次之后等 20 分钟（封顶）
        assertEquals(4,ui.warnings.size());
        loop.checkNoProgress(t0+59*MINUTE);
        assertEquals(4,ui.warnings.size());
    }

    /** 子 Agent 的记录已经不在任务状态里（恢复、整理之后）：它排着的提醒作废，不带进后面的对话 */
    @Test public void aReminderForAChildThatLeftTheTaskStateIsDropped(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("model",15,240);
        long t0=System.currentTimeMillis();
        executing(loop,"记录会被清掉的子任务",t0);
        loop.checkNoProgress(t0+15*MINUTE);
        assertEquals(1,loop.pendingControlNoticeCount());

        TaskState task=loop.session().taskState;
        synchronized (task) { task.children=new ArrayList<TaskState.Child>(); }
        loop.checkNoProgress(t0+16*MINUTE);
        assertEquals("记录已经不在任务状态里：排着的提醒作废",0,loop.pendingControlNoticeCount());
    }

    /** 节拍上那一次评估抛了异常（界面那一侧出错）：异常不能出节拍——出了，周期任务就不再执行，提醒会悄悄没了 */
    @Test public void aFailingWarningSinkDoesNotStopTheReminderTick(){
        AgentLoop loop=newLoop();
        loop.configureNoProgressReminder("ui",15,240);
        executing(loop,"界面回调出错的子任务",System.currentTimeMillis()-16*MINUTE);   // 开开关时它已经卡了 16 分钟：下一拍就到点

        long tick=System.currentTimeMillis();
        ui.failNext=true;
        loop.checkNoProgress();                   // 节拍入口（真实时钟）：界面回调抛异常，节拍自己没有抛
        assertEquals("出错的那一次没有发出去",0,ui.warnings.size());

        loop.checkNoProgress(tick+16*MINUTE);     // 提醒逻辑还在：到了下一个点照常提醒
        assertEquals(1,ui.warnings.size());
        assertMentions(ui.warnings.get(0),"第 2 次提醒");
    }
}
