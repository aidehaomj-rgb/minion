package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP13 §6.5-7 可观测性：通知台账、空闲续接、无进展提醒、后台等待都记诊断事件。
 * 事件带的是短 ID、计数和时长，不带通知正文、分工正文，也不带完整的 ID。诊断日志平时在单测里不落文件，这里指到临时目录再读回来。
 */
public class Wp13ObservabilityLogTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();
    private final List<String> warnings=new ArrayList<String>();
    private Path previousLogFile;
    private Field logFileField;

    @Before public void logToTemporaryFolder() throws Exception {
        logFileField=DiagnosticLog.class.getDeclaredField("file");
        logFileField.setAccessible(true);
        previousLogFile=DiagnosticLog.file();
        DiagnosticLog.initialize(tmp.getRoot().toPath());
    }

    @After public void cleanup() throws Exception {
        for(AgentLoop loop:loops)loop.shutdown();
        logFileField.set(null,previousLogFile);   // 还原：别的测试本来不写诊断文件
    }

    private AgentLoop newLoop(){
        ToolRegistry registry=new ToolRegistry();
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){ @Override public void onWarning(String message){warnings.add(message);} },
                null,ws,Session.create(tmp.getRoot().getPath(),"test-model"));
        loops.add(loop);
        return loop;
    }

    private static String diagnosticLog() throws Exception { return String.join("\n",DiagnosticLog.tail(400)); }

    private static void assertEvent(String log,String... fragments){
        for(String line:log.split("\n"))
            if(line.contains("["+fragments[0]+"]")){
                boolean all=true;
                for(String fragment:fragments) if(!line.contains(fragment)) all=false;
                if(all) return;
            }
        fail("诊断日志里没有这样一行 "+java.util.Arrays.toString(fragments)+"：\n"+log);
    }

    @Test public void noticeResumeReminderAndWaitEventsCarryShortIdsAndCountsNotBodies() throws Exception {
        AgentLoop loop=newLoop();
        loop.setSessionStore(new SessionStore(tmp.newFolder("sessions").toPath()));
        loop.session().taskState.begin("可观测",true);
        String task=loop.session().taskState.id;
        long revision=loop.session().taskState.revision();
        String body="子任务结论正文里有一段不该进诊断日志的内容XYZ123";
        ParentNotificationStore.Notice notice=loop.childNotifications.publish(task,revision,"exec-0123456789abcdef",
                "child-0123456789abcdef","returned_needs_review","[后台子Agent返回] childId=child-0123456789abcdef "+body,
                null,task,revision);
        loop.resumeOnChildReturn=true;
        loop.setParentResumeRequester((sessionId,generation) -> { return true; });
        loop.session().taskState.finish(false,"停一下","stream_incomplete");
        loop.requestParentResume();

        String assignment="分工正文也不该进诊断日志";
        loop.configureNoProgressReminder("ui",15,240);
        TaskState.Child child=loop.session().taskState.startChild(assignment);
        SubAgentLoop sub=new SubAgentLoop("系统提示",assignment,loop.workspace.workDir(),new FakeLlmClient(),
                new ToolRegistry(),new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() { });
        loop.activeChildren.put(child.id,sub);
        long t0=System.currentTimeMillis();
        loop.session().taskState.childProgress(child.id,t0,0);
        loop.checkNoProgress(t0+15*60_000L);
        assertEquals("界面提醒照常发出",1,warnings.size());

        loop.childOrchestrationFacade.waitBackgroundChildren(0);      // 没有在跑的后台子 Agent：立刻返回
        loop.drainControlNotices();

        String log=diagnosticLog();
        assertEvent(log,"child-notice","state=admitted","notification="+notice.id.substring(0,8),"execution=exec-01",
                "child=child-01","task="+task.substring(0,8),"revision="+revision);
        assertEvent(log,"child-notice","state=promoted","notification="+notice.id.substring(0,8));
        assertEvent(log,"child-notice","event=batch count=1");
        assertEvent(log,"parent-resume","event=requested","generation=");
        assertEvent(log,"child-no-progress","child="+child.id.substring(0,8),"ordinal=1","idleMs=900000","nextMs=900000","mode=ui");
        assertEvent(log,"child-wait","scope=background","budgetMs=0","waitedMs=","reason=settled");

        assertFalse("不记通知正文",log.contains(body));
        assertFalse("不记分工正文",log.contains(assignment));
        assertFalse("ID 只记前 8 位",log.contains("0123456789abcdef"));
    }

    @Test public void aSkippedResumeIsRecordedWithItsReason() throws Exception {
        AgentLoop loop=newLoop();
        loop.resumeOnChildReturn=true;
        loop.session().taskState.begin("可观测",true);
        String task=loop.session().taskState.id;
        loop.childNotifications.publish(task,loop.session().taskState.revision(),"exec-late","child-late",
                "returned_needs_review","迟到的结果",null,task,loop.session().taskState.revision());
        loop.session().taskState.finish(true,"做完了");
        assertFalse("已完成的任务不因为迟到的子结果重开",loop.runNotificationContinuationTurn(loop.executionGeneration.get()));
        assertEvent(diagnosticLog(),"parent-resume","event=skipped","reason=task_not_resumable","status=completed");
    }
}
