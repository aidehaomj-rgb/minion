package com.minion.gui.session;

import com.minion.core.agent.Session;
import com.minion.core.agent.TaskState;
import com.minion.core.agent.TitleGenerator;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.mcp.FakeMcpServer;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** SessionManager 纯逻辑测试：会话 CRUD、工作空间切换、标题回调（无 JavaFX/网络） */
public class SessionManagerTest {
    @Test public void backgroundAfterShutdownIsQuietlyRejected() throws Exception {
        Path jar=tmp.newFolder("background-closed").toPath();
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,
                WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        m.shutdown();
        assertFalse(m.background(() -> fail("shutdown 后不得执行后台任务")));
    }
    @Test public void newDefaultAffectsOnlyNewSessionsAndSurvivesRestart() throws Exception {
        Path jar=tmp.newFolder("default-select").toPath();Config cfg=Config.load(jar);WorkspaceManager ws=WorkspaceManager.load(jar);ModelManager models=ModelManager.load(jar);
        SessionManager m=new SessionManager(FAKE_UI,cfg,jar,ws,models,new ArrayList<Skill>(),null,null);
        SessionHandle old=m.createSession("旧会话");LlmClient original=old.llm;String oldModel=old.session.modelDisplayName;
        old.running=true;
        assertTrue(models.setDefault("qwen3-max"));assertSame(original,old.llm);assertTrue(old.running);assertEquals(oldModel,m.modelForSession(old).displayName);
        old.running=false;SessionHandle fresh=m.createSession("新会话");assertEquals("qwen3-max",fresh.session.modelDisplayName);
        assertTrue(m.selectModelForSession(fresh,oldModel));assertEquals("qwen3-max",models.defaultName());m.shutdown();
        SessionManager restored=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try {assertEquals(oldModel,restored.modelForSession(restored.findSession(old.id)).displayName);
            assertEquals(oldModel,restored.modelForSession(restored.findSession(fresh.id)).displayName);
            assertEquals("qwen3-max",restored.createSession("重启后新会话").session.modelDisplayName);
        } finally {restored.shutdown();}
    }
    @Test public void legacySessionWithoutAliasKeepsUniqueOriginalModel() throws Exception {
        Path jar=tmp.newFolder("legacy-model").toPath();WorkspaceManager ws=WorkspaceManager.load(jar);ModelManager models=ModelManager.load(jar);models.setDefault("deepseek-v4-flash");
        Session legacy=Session.create(tmp.getRoot().getPath(),"qwen3-max");legacy.title="旧千问会话";
        new SessionStore(WorkspaceManager.sessionDirFor(jar,ws.currentName())).save(legacy);
        SessionManager restored=new SessionManager(FAKE_UI,Config.load(jar),jar,ws,models,new ArrayList<Skill>(),null,null);
        try {assertEquals("qwen3-max",restored.findSession(legacy.id).session.modelDisplayName);}finally{restored.shutdown();}
    }
    @Test public void v25SwitchToDeepseekClearsOldManualAndLearnedWindowWithoutChangingOtherSessions() throws Exception {
        Path jar=tmp.newFolder("v25-switch").toPath();
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try {
            ModelConfig q=ModelManager.createQwen(); q.displayName="旧千问3.8"; q.modelName="Qwen3.8-27B";
            ModelConfig d=ModelManager.createDeepseek(); d.displayName="千问3.8标识但实际DeepSeek";
            d.modelName="deepseek-v4-flash-0731"; d.maxContextTokens=1000000; d.compressThreshold=0.9;
            m.models().add(q); m.models().add(d);
            SessionHandle a=m.createSession("A"),b=m.createSession("B");
            assertTrue(m.selectModelForSession(a,q.displayName));
            assertEquals(60000,a.loop.contextManager().maxTokens());
            m.configureContext(a,"compact",60000); a.session.observedContextLimit=45000;
            assertTrue(m.selectModelForSession(a,d.displayName));
            assertEquals(0,a.session.preferredContextLimit); assertEquals(0,a.session.observedContextLimit);
            assertEquals(1000000,a.loop.contextManager().maxTokens());
            assertEquals(150000,a.loop.contextManager().autoCompressAtTokens());
            assertEquals("compact",a.session.contextProfile);
            assertNotEquals(d.displayName,b.session.modelDisplayName);
            SessionStore store=new SessionStore(WorkspaceManager.sessionDirFor(jar,a.workspaceName));
            assertEquals(0,store.load(a.id).preferredContextLimit);
        } finally {m.shutdown();}
    }
    @Test public void qwen38FlashUsesConfiguredMillionWindowWithoutLegacy60kCap() throws Exception {
        Path jar=tmp.newFolder("qwen38-flash-window").toPath();
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try {
            ModelConfig q=ModelManager.createQwen();q.displayName="内网千问Flash";
            q.modelName="qwen3.8-flash";q.maxContextTokens=1000000;q.compressThreshold=0.9;
            m.models().add(q);
            SessionHandle h=m.createSession("Flash 会话");
            assertTrue(m.selectModelForSession(h,q.displayName));
            assertEquals(1000000,h.loop.contextManager().maxTokens());
            assertEquals(150000,h.loop.contextManager().autoCompressAtTokens());
            m.configureContext(h,"balanced",60000);
            assertEquals(60000,h.loop.contextManager().maxTokens());
            m.configureContext(h,"balanced",0);
            assertEquals(1000000,h.loop.contextManager().maxTokens());
        } finally {m.shutdown();}
    }
    @Test public void v40MigratesOld150kIntentAndAmbiguous75851LearnedCapOnce() throws Exception {
        Path jar=tmp.newFolder("v40-150k-migration").toPath();
        WorkspaceManager ws=WorkspaceManager.load(jar); ModelManager models=ModelManager.load(jar);
        SessionStore store=new SessionStore(WorkspaceManager.sessionDirFor(jar,ws.currentName()));
        Session old=Session.create(tmp.getRoot().getPath(),"deepseek-v4-flash");
        old.modelDisplayName=models.currentName(); old.context150kMigrationVersion=0;
        old.preferredContextLimit=150000; old.observedContextLimit=75851; store.save(old);
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,ws,models,new ArrayList<Skill>(),null,null);
        try {
            SessionHandle h=m.findSession(old.id);
            assertTrue(m.ensureLoaded(h));
            assertEquals(0,h.session.preferredContextLimit);
            assertEquals(0,h.session.observedContextLimit);
            assertEquals(1,h.session.context150kMigrationVersion);
            assertEquals(900000,h.loop.contextManager().maxTokens());
            assertEquals(150000,h.loop.contextManager().autoCompressAtTokens());
            assertEquals(0,store.load(old.id).preferredContextLimit);
            assertEquals(0,store.load(old.id).observedContextLimit);
        } finally {m.shutdown();}
        // A later explicit overflow must not be silently cleared by a second restart.
        Session saved=store.load(old.id); saved.observedContextLimit=75851; store.save(saved);
        SessionManager again=new SessionManager(FAKE_UI,Config.load(jar),jar,ws,ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try { assertTrue(again.ensureLoaded(again.findSession(old.id)));
            assertEquals(75851,again.findSession(old.id).session.observedContextLimit);
            assertEquals(60680,again.findSession(old.id).loop.contextManager().autoCompressAtTokens()); }
        finally {again.shutdown();}
    }
    @Test public void v40AlsoClearsLegacyFlashObservationWithoutAManualWindow() throws Exception {
        Path jar=tmp.newFolder("v40-flash-150k").toPath();
        WorkspaceManager ws=WorkspaceManager.load(jar); ModelManager models=ModelManager.load(jar);
        ModelConfig flash=ModelManager.createQwen(); flash.displayName="内网Qwen3.8-Flash";
        flash.modelName="qwen3.8-flash"; flash.maxContextTokens=1000000; models.add(flash);
        Session old=Session.create(tmp.getRoot().getPath(),flash.modelName);
        old.modelDisplayName=flash.displayName; old.context150kMigrationVersion=0;
        old.observedContextLimit=75851;
        new SessionStore(WorkspaceManager.sessionDirFor(jar,ws.currentName())).save(old);
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,ws,models,new ArrayList<Skill>(),null,null);
        try { SessionHandle h=m.findSession(old.id);
            assertTrue(m.ensureLoaded(h));
            assertEquals(0,h.session.observedContextLimit);
            assertEquals(150000,h.loop.contextManager().autoCompressAtTokens()); }
        finally {m.shutdown();}
    }
    @Test public void twoMillionWindowModelsKeepSeparateStableWorksetsAcrossSwitches() throws Exception {
        Path jar=tmp.newFolder("per-model-stable").toPath();
        ModelManager models=ModelManager.load(jar);
        ModelConfig pro=models.current().copy();pro.modelName="deepseek-v4-pro";pro.maxContextTokens=1000000;pro.stableContextTokens=180000;models.update(pro);
        ModelConfig flash=ModelManager.createQwen();flash.displayName="内网Flash";flash.modelName="qwen3.8-flash";
        flash.maxContextTokens=1000000;flash.stableContextTokens=80000;models.add(flash);
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),models,new ArrayList<Skill>(),null,null);
        try {
            SessionHandle h=m.createSession("模型切换");
            assertEquals(180000,h.loop.contextManager().autoCompressAtTokens());
            assertTrue(m.selectModelForSession(h,flash.displayName));
            assertEquals(80000,h.loop.contextManager().autoCompressAtTokens());
            assertTrue(m.selectModelForSession(h,pro.displayName));
            assertEquals(180000,h.loop.contextManager().autoCompressAtTokens());
        } finally {m.shutdown();}
    }
    @Test public void v25ThresholdHotUpdateKeepsManualWindowAndSurvivesModelReload() throws Exception {
        Path jar=tmp.newFolder("v25-settings").toPath();
        ModelManager models=ModelManager.load(jar);
        ModelConfig d=models.current().copy(); d.modelName="deepseek-v4-flash-0731"; d.maxContextTokens=1000000; d.compressThreshold=0.9;
        models.update(d);
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),models,new ArrayList<Skill>(),null,null);
        try {
            SessionHandle a=m.createSession("A"),b=m.createSession("B");
            m.configureContext(a,"balanced",800000);
            d.compressThreshold=0.95; d.maxOutputTokens=65536; models.update(d); m.applyModelChanged();
            assertEquals(800000,a.session.preferredContextLimit);
            assertEquals(150000,a.loop.contextManager().autoCompressAtTokens());
            assertEquals(150000,b.loop.contextManager().autoCompressAtTokens());
            ModelConfig reloaded=ModelManager.load(jar).get(d.displayName);
            assertEquals(0.95,reloaded.compressThreshold,0); assertEquals(1000000,reloaded.maxContextTokens);
        } finally {m.shutdown();}
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    @Test public void toolRoundBoundaryAutoResumesWithoutInventingUserMessage() throws Exception {
        Path jar=tmp.newFolder("auto-resume-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        try {
            SessionHandle h=m.createSession("续接测试");FakeLlmClient llm=m.created.get(0);
            h.loop.roundLimit=1;
            Files.write(h.loop.workspace().cwd().resolve("sample.txt"),"可核查证据".getBytes(StandardCharsets.UTF_8));
            ToolCall read=new ToolCall();read.id="read-one";read.name="Read";read.arguments="{\"path\":\"sample.txt\"}";
            llm.addTurnWithTools(java.util.Collections.singletonList(read),null);
            llm.stopKind="task";llm.addTurn("已读取并核查文件，结果已交付。");
            m.send(h,"读取sample.txt并核查内容");h.pool.submit(()->{}).get(10,TimeUnit.SECONDS);
            assertEquals("status="+h.session.taskState.status+" pause="+h.session.taskState.pauseCode
                            +" stop="+h.session.taskState.stopDecision+" evidence="+h.session.taskState.evidence
                            +" requests="+llm.requests.size(),
                    2,llm.requests.size());assertTrue(h.loop.lastTurnSucceeded());
            assertEquals(1,h.session.taskState.automaticContinuations);
            assertEquals("completed",h.session.taskState.status);
            assertEquals(1,h.session.messages.stream().filter(x->x.role==Message.Role.USER&&!x.supplement).count());
        } finally {m.shutdown();}
    }

    @Test public void queuedUserTaskPreventsAutomaticResumptionOfPausedTask() throws Exception {
        Path jar=tmp.newFolder("auto-resume-queue-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        try {
            SessionHandle h=m.createSession("队列边界");FakeLlmClient llm=m.created.get(0);h.loop.roundLimit=1;
            Files.write(h.loop.workspace().cwd().resolve("sample.txt"),"证据".getBytes(StandardCharsets.UTF_8));
            ToolCall read=new ToolCall();read.id="read-one";read.name="Read";read.arguments="{\"path\":\"sample.txt\"}";
            llm.addTurnWithTools(java.util.Collections.singletonList(read),null);
            h.running=true;m.stageGuidance(h,"用户排队的新任务",null);
            m.send(h,"读取sample.txt并核查内容");h.pool.submit(()->{}).get(10,TimeUnit.SECONDS);
            assertEquals(1,llm.requests.size());assertEquals(0,h.session.taskState.automaticContinuations);
            assertEquals("round_limit",h.session.taskState.pauseCode);
            assertEquals(1,h.queuedSnapshot().size());
        } finally {m.shutdown();}
    }

    @Test public void automaticContinuationsStopAtBudgetWithoutClaimingCompletion() throws Exception {
        Path jar=tmp.newFolder("auto-resume-budget-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        try {
            SessionHandle h=m.createSession("预算边界");FakeLlmClient llm=m.created.get(0);h.loop.roundLimit=1;
            Files.write(h.loop.workspace().cwd().resolve("sample.txt"),"证据".getBytes(StandardCharsets.UTF_8));
            for(int i=0;i<TaskState.MAX_AUTOMATIC_CONTINUATIONS+1;i++) {
                ToolCall read=new ToolCall();read.id="read-"+i;read.name="Read";read.arguments="{\"path\":\"sample.txt\"}";
                llm.addTurnWithTools(java.util.Collections.singletonList(read),null);
            }
            m.send(h,"读取sample.txt并核查内容");h.pool.submit(()->{}).get(12,TimeUnit.SECONDS);
            assertEquals(TaskState.MAX_AUTOMATIC_CONTINUATIONS+2,llm.requests.size());
            assertEquals(TaskState.MAX_AUTOMATIC_CONTINUATIONS+1,h.session.taskState.automaticContinuations);
            assertEquals("paused",h.session.taskState.status);
            assertEquals("round_limit",h.session.taskState.pauseCode);
            assertFalse(h.loop.lastTurnSucceeded());
        } finally {m.shutdown();}
    }

    @Test public void writingBeforeRoundBoundaryRetainsMutationProofForNextSegment() throws Exception {
        Path jar=tmp.newFolder("auto-resume-write-jar").toPath();
        // 这个夹具的默认工作区就是进程当前目录：上一次运行留下的 result.txt 会让“新建文件”变成“覆盖已有文件”，
        // read.ccSemantics 默认开启后覆盖须先 Read，用例就失败了。前后都清掉
        Path leftover=java.nio.file.Paths.get("result.txt");Files.deleteIfExists(leftover);
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        try {
            SessionHandle h=m.createSession("写入续接");FakeLlmClient llm=m.created.get(0);h.loop.roundLimit=1;
            ToolCall write=new ToolCall();write.id="write-one";write.name="Write";
            write.arguments="{\"path\":\"result.txt\",\"content\":\"已完成\"}";
            llm.addTurnWithTools(java.util.Collections.singletonList(write),null);
            llm.stopKind="task";llm.addTurn("result.txt 已生成并交付。");
            m.send(h,"生成result.txt文件");h.pool.submit(()->{}).get(10,TimeUnit.SECONDS);
            assertEquals("requests="+llm.requests.size()+" messages="+h.session.messages.size(),2,llm.requests.size());
            assertTrue("status="+h.session.taskState.status+" evidence="+h.session.taskState.evidence.size()
                    +" tools="+h.session.messages.stream().filter(x->x.role==Message.Role.TOOL).map(x->String.valueOf(x.content)).limit(3).collect(java.util.stream.Collectors.joining(" | ")),
                    h.loop.lastTurnSucceeded());
            assertEquals("completed",h.session.taskState.status);
            assertEquals(Boolean.TRUE,h.session.taskState.evidence.get(0).mutation);
            Session saved=new SessionStore(WorkspaceManager.sessionDirFor(jar,h.workspaceName)).load(h.id);
            assertEquals(Boolean.TRUE,saved.taskState.evidence.get(0).mutation);
            assertTrue(Files.isRegularFile(h.loop.workspace().cwd().resolve("result.txt")));
        } finally {m.shutdown();Files.deleteIfExists(leftover);}
    }

    @Test public void stagedGuidanceRunsAsNextTaskWithImages() throws Exception {
        Path jar=tmp.newFolder("queue-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        SessionHandle h=m.createSession("测试"); FakeLlmClient llm=m.created.get(0);
        llm.addTurn("第一项完成"); llm.addTurn("第二项完成");
        ImagePart image=new ImagePart(); image.mime="image/png"; image.base64="QUJD";
        h.running=true; m.stageGuidance(h,"继续解释另一张表",java.util.Collections.singletonList(image));
        assertEquals(1,h.queuedSnapshot().size());
        m.send(h,"先解释A表"); h.pool.submit(() -> {}).get(5,TimeUnit.SECONDS);
        assertFalse(h.running); assertTrue(h.queuedSnapshot().isEmpty());
        assertEquals(2,llm.requests.size());
        assertEquals("继续解释另一张表",h.session.taskState.objective);
        Message user=llm.requests.get(1).messages.stream().filter(x -> x.role==Message.Role.USER
                && x.content!=null&&x.content.startsWith("继续解释另一张表")).findFirst().get();
        assertEquals(1,user.images.size()); assertFalse(user.supplement);
        m.shutdown();
    }

    @Test public void immediateGuideIsNotAlsoRunAsNextTask() throws Exception {
        Path jar=tmp.newFolder("steer-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        SessionHandle h=m.createSession("测试"); FakeLlmClient llm=m.created.get(0); llm.addTurn("完成");
        h.running=true; m.stageGuidance(h,"仅新增列宽要求",null); m.promoteGuidance(h);
        assertTrue(h.queuedSnapshot().isEmpty()); assertEquals(1,h.session.pendingSupplements.size());
        m.send(h,"解释A表"); h.pool.submit(() -> {}).get(5,TimeUnit.SECONDS);
        assertEquals(1,llm.requests.size()); assertEquals("解释A表",h.session.taskState.objective);
        assertTrue(h.session.taskState.guidance.contains("仅新增列宽要求"));
        m.shutdown();
    }

    @Test public void failedTaskKeepsQueueAcrossRestart() throws Exception {
        Path jar=tmp.newFolder("failed-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        SessionHandle h=m.createSession("测试"); FakeLlmClient llm=m.created.get(0);
        llm.addTurnThrow(com.minion.core.llm.LlmException.of(400,"错误的请求"));
        h.running=true; m.stageGuidance(h,"下一项",null);
        m.send(h,"原任务"); h.pool.submit(() -> {}).get(5,TimeUnit.SECONDS);
        assertEquals(1,h.queuedSnapshot().size()); assertFalse(h.loop.lastTurnSucceeded());
        SessionStore store=new SessionStore(WorkspaceManager.sessionDirFor(jar,h.workspaceName));
        Session loaded=store.load(h.id); assertEquals("下一项",loaded.queuedTasks.get(0).text);
        assertEquals("paused",loaded.taskState.status);
        assertEquals(SessionHandle.ActivityState.PAUSED_UNREAD,h.activityState());
        assertFalse(h.completionUnread);
        m.shutdown();
    }
    @Test public void unconfirmedStopNeverStartsQueuedTask() throws Exception {
        Path jar=tmp.newFolder("stop-review-jar").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        try{SessionHandle h=m.createSession("测试");FakeLlmClient llm=m.created.get(0);llm.stopStatuses.add("unknown");llm.addTurn("交付情况不能确认。");
            h.running=true;m.stageGuidance(h,"后续任务",null);m.send(h,"当前任务");h.pool.submit(()->{}).get(5,TimeUnit.SECONDS);
            assertFalse("status="+h.session.taskState.status+" pause="+h.session.taskState.pauseCode
                            +" stop="+h.session.taskState.stopDecision+" requests="+llm.requests.size(),
                    h.loop.lastTurnSucceeded());
            assertEquals(1,h.queuedSnapshot().size());assertEquals(1,llm.requests.size());
            assertEquals("unknown",h.session.taskState.stopDecision.status);
            Session loaded=new SessionStore(WorkspaceManager.sessionDirFor(jar,h.workspaceName)).load(h.id);
            assertEquals("后续任务",loaded.queuedTasks.get(0).text);
        }finally{m.shutdown();}
    }

    private SessionManager newManager() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar); // 默认值资源生成外部配置
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        return new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
    }

    /** 新建会话：无标题 → titlePending */
    @Test
    public void createSession_titlePendingUntilSend() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        assertTrue(h.titlePending);
        assertNull(h.title);
        assertEquals(1, m.sessions().size());
    }

    @Test
    public void draggedSessionOrder_survivesRestartAndNewSession() throws Exception {
        SessionManager m = newManager();
        SessionHandle first = m.createSession("一");
        SessionHandle second = m.createSession("二");
        SessionHandle third = m.createSession("三");
        assertTrue(m.reorderSession(first, third, true));
        assertEquals(first.id, m.sessions().get(0).id);
        assertEquals(third.id, m.sessions().get(1).id);
        assertFalse(m.reorderSession(first, first, true));

        Path jar = tmp.getRoot().toPath().resolve("jar");
        SessionManager restored = new SessionManager(FAKE_UI, Config.load(jar), jar,
                WorkspaceManager.load(jar), ModelManager.load(jar),
                new ArrayList<Skill>(), null, null);
        assertEquals(first.id, restored.sessions().get(0).id);
        assertEquals(third.id, restored.sessions().get(1).id);
        SessionHandle newest = restored.createSession("新");
        assertEquals(newest.id, restored.sessions().get(0).id);
        assertEquals(second.id, restored.sessions().get(3).id);
    }

    @Test public void latestRunInBackgroundProjectPromotesOnlyThatProjectAndOpeningDoesNotPromote() throws Exception {
        Path jar=tmp.newFolder("background-order").toPath();WorkspaceManager ws=WorkspaceManager.load(jar);
        ws.update("default",tmp.newFolder("order-root-a").getPath(),"",null);ws.add("项目乙",tmp.newFolder("order-root-b").getPath(),"",null);
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,ws,ModelManager.load(jar));
        String latestId;
        try{
            SessionHandle a=m.createSession("甲会话");m.activateSession(a);m.switchWorkspace("项目乙");
            SessionHandle first=m.createSession("乙一"),second=m.createSession("乙二"),third=m.createSession("乙三");
            m.created.get(1).addTurn("完成");m.created.get(2).addTurn("完成");
            m.switchWorkspace("default");m.activateSession(a);
            assertTrue(m.reorderSession(first,second,false));m.send(first,"执行乙一");
            first.pool.submit(()->{}).get(10,TimeUnit.SECONDS);assertSame(first,m.sessions("项目乙",false).get(0));
            m.send(second,"执行乙二");second.pool.submit(()->{}).get(10,TimeUnit.SECONDS);
            assertSame(second,m.sessions("项目乙",false).get(0));assertSame(a,m.currentSession());assertEquals("default",ws.currentName());
            m.switchWorkspace("项目乙");m.activateSession(third);assertSame(second,m.sessions().get(0));latestId=second.id;
        }finally{m.shutdown();}
        SessionManager restored=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try{assertEquals(latestId,restored.sessions("项目乙",false).get(0).id);}finally{restored.shutdown();}
    }

    @Test public void runningSessionMovesToTopButPinnedSessionsStayFirst() throws Exception {
        Path jar=tmp.newFolder("running-order").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar));
        try {
            SessionHandle pinned=m.createSession("固定");
            SessionHandle running=m.createSession("执行");
            m.createSession("最新");
            m.setPinned(pinned,true);
            m.created.get(1).addTurn("完成");
            m.send(running,"开始");
            assertEquals(pinned.id,m.sessions().get(0).id);
            assertEquals(running.id,m.sessions().get(1).id);
            running.pool.submit(() -> {}).get(5,TimeUnit.SECONDS);
            assertEquals(running.id,m.sessions().get(1).id);
            assertFalse(m.reorderSession(running,pinned,true));
            m.setPinned(pinned,false);
            assertEquals(pinned.id,m.sessions().get(0).id);
        } finally {m.shutdown();}
        SessionManager restored=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try { assertEquals("固定",restored.sessions().get(0).title); }
        finally {restored.shutdown();}
    }

    @Test
    public void conversationModelSelection_affectsOnlyChosenSessionAndSurvivesRestart() throws Exception {
        SessionManager m = newManager();
        SessionHandle first = m.createSession("第一会话");
        SessionHandle second = m.createSession("第二会话");
        String defaultName = m.models().currentName();
        String alternateName = "qwen3-max".equals(defaultName)
                ? "deepseek-v4-flash" : "qwen3-max";
        assertTrue(m.selectModelForSession(first, alternateName));
        assertEquals(alternateName, m.modelForSession(first).displayName);
        assertEquals(defaultName, m.modelForSession(second).displayName);
        assertEquals(defaultName, m.models().currentName());
        com.google.gson.JsonObject status = new com.google.gson.JsonObject();
        status.addProperty("action", "status");
        assertTrue(first.loop.registry().get("Context").execute(status).output
                .contains("/ " + m.modelForSession(first).maxContextTokens));

        Path jar = tmp.getRoot().toPath().resolve("jar");
        SessionManager restored = new SessionManager(FAKE_UI, Config.load(jar), jar,
                WorkspaceManager.load(jar), ModelManager.load(jar),
                new ArrayList<Skill>(), null, null);
        assertEquals(alternateName, restored.modelForSession(restored.findSession(first.id)).displayName);
        assertEquals(defaultName, restored.modelForSession(restored.findSession(second.id)).displayName);

        restored.models().setCurrent(alternateName);
        restored.applyModelChanged();
        assertEquals(alternateName, restored.modelForSession(restored.findSession(first.id)).displayName);
        assertEquals(defaultName, restored.modelForSession(restored.findSession(second.id)).displayName);
        assertEquals(alternateName, restored.modelForSession(restored.createSession("新会话")).displayName);
    }

    /** 删除会话：从列表移除 */
    @Test
    public void deleteSession_removesFromList() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        m.deleteSession(h);
        assertEquals(0, m.sessions().size());
    }

    /** 重命名：标题更新 + 回调通知 */
    @Test
    public void renameSession_notifiesListener() throws Exception {
        SessionManager m = newManager();
        final List<String> titles = new ArrayList<String>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { titles.add(h.title); }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        SessionHandle h = m.createSession(null);
        m.renameSession(h, "修复登录");
        assertEquals("修复登录", h.title);
        assertEquals("修复登录", titles.get(titles.size() - 1));
    }

    /** 工作空间切换：当前工作空间变化，会话列表按空间隔离 */
    @Test
    public void switchWorkspace_changesContext() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        assertEquals(1, m.sessions().size());
        m.switchWorkspace("projB");
        assertEquals(0, m.sessions().size()); // 每个工作空间独立会话集
        assertEquals("projB", m.workspaces().currentName());
    }

    /** 激活会话：当前会话切换 */
    @Test
    public void activateSession_flipsCurrent() throws Exception {
        SessionManager m = newManager();
        final List<SessionHandle> activated = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { activated.add(h); }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        SessionHandle h1 = m.createSession(null);
        SessionHandle h2 = m.createSession(null);
        m.activateSession(h1);
        m.activateSession(h2);
        assertEquals(2, activated.size());
        assertEquals(h2, m.currentSession());
    }

    /** 同一项目的会话共用工作区（EnterWorktree 真正切换之后，2026-12-02）：切到别的会话不会把它切入的 worktree 带过去，
     *  切回来还在；有会话在跑时它还在用共用的工作区，这时不动 */
    @Test
    public void activatingASessionRestoresItsOwnWorktreeScope() throws Exception {
        SessionManager m = newManager();
        try {
            SessionHandle a = m.createSession("甲"), b = m.createSession("乙");
            m.activateSession(a);
            Path project = a.loop.workspace().cwd().toAbsolutePath().normalize();
            Path worktree = project.resolve(".minion/git-worktrees/wt");
            Files.createDirectories(worktree);
            // 甲会话切入 worktree（EnterWorktree 工具的效果：共用工作区的作用域 + 会话自己的记录）
            assertNotNull(a.loop.workspace().enterWorktree(worktree));
            a.session.worktree = worktree.toString();
            m.activateSession(b);
            assertFalse("乙会话没切入过 worktree", b.loop.workspace().inWorktree());
            assertEquals(project, b.loop.workspace().cwd());
            m.activateSession(a);
            assertTrue("切回甲：甲切入的 worktree 还在", a.loop.workspace().inWorktree());
            assertEquals(worktree, a.loop.workspace().worktreeRoot());
            a.running = true;   // 甲还在后台跑：它仍在用共用的工作区
            try {
                m.activateSession(b);
                assertTrue("有会话在跑时不动共用的工作区", b.loop.workspace().inWorktree());
            } finally { a.running = false; }
            m.activateSession(a);
            m.activateSession(b);
            assertFalse(b.loop.workspace().inWorktree());
        } finally { m.shutdown(); }
    }

    /** 有会话正在跑时装载 / 新建别的会话：共用的工作区（当前目录、切入的 worktree）保持原样，不从正在跑的会话脚下抽走 */
    @Test
    public void loadingOrCreatingAnotherSessionKeepsTheRunningSessionsWorkingDirectory() throws Exception {
        Path jar = tmp.newFolder("worktree-lazy-jar").toPath();
        WorkspaceManager ws = WorkspaceManager.load(jar);
        SessionManager first = new SessionManager(FAKE_UI, Config.load(jar), jar, ws, ModelManager.load(jar),
                new ArrayList<Skill>(), null, null);
        SessionHandle a, c;
        Path project, worktree;
        try {
            a = first.createSession("甲");
            first.activateSession(a);
            project = java.nio.file.Paths.get(a.loop.workspace().workDir()).toAbsolutePath().normalize();
            worktree = project.resolve(".minion/git-worktrees/wt");
            Files.createDirectories(worktree.resolve("sub"));
            assertNotNull(a.loop.workspace().enterWorktree(worktree));
            assertEquals(worktree.resolve("sub").toAbsolutePath().normalize(), a.loop.workspace().cd("sub"));
            a.session.worktree = worktree.toString();   // EnterWorktree 工具的回调
            a.session.cwd = a.loop.workspace().cwd().toString();
            first.saveSettings(a);
            c = first.createSession("丙");
            first.saveSettings(c);
        } finally { first.shutdown(); }
        final Path worktreeDir = worktree, projectDir = project;
        // 重启：会话都是懒装载的
        SessionManager m = new SessionManager(FAKE_UI, Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar),
                new ArrayList<Skill>(), null, null);
        try {
            SessionHandle again = m.findSession(a.id);
            assertFalse(again.isLoaded());
            m.activateSession(again);   // 装载：恢复到甲切入的 worktree 与当前目录
            assertTrue(again.loop.workspace().inWorktree());
            assertEquals(worktreeDir.resolve("sub").toAbsolutePath().normalize(), again.loop.workspace().cwd());
            again.running = true;       // 甲在后台跑
            SessionHandle created = m.createSession("乙");
            assertTrue("新建会话不抽走正在跑的会话的 worktree", again.loop.workspace().inWorktree());
            assertEquals(worktreeDir.resolve("sub").toAbsolutePath().normalize(), again.loop.workspace().cwd());
            SessionHandle other = m.findSession(c.id);
            assertFalse(other.isLoaded());
            m.activateSession(other);   // 装载另一个会话：装完把共用的工作区放回去
            assertTrue(other.isLoaded());
            assertTrue("装载别的会话不抽走正在跑的会话的 worktree", again.loop.workspace().inWorktree());
            assertEquals(worktreeDir.resolve("sub").toAbsolutePath().normalize(), again.loop.workspace().cwd());
            again.running = false;      // 甲跑完了：这时切到哪个会话，工作区就跟哪个会话
            m.activateSession(created);
            assertFalse(created.loop.workspace().inWorktree());
            assertEquals(projectDir, created.loop.workspace().cwd());
            m.activateSession(again);
            assertTrue(again.loop.workspace().inWorktree());
            assertEquals(worktreeDir.resolve("sub").toAbsolutePath().normalize(), again.loop.workspace().cwd());
        } finally { m.shutdown(); }
    }

    /** 看过别的会话之后再给切入过 worktree 的会话发消息：开始一轮之前先回到它自己的 worktree */
    @Test
    public void sendingToASessionRestoresItsWorktreeScopeBeforeTheTurn() throws Exception {
        Path jar = tmp.newFolder("worktree-send-jar").toPath();
        SpyManager m = new SpyManager(FAKE_UI, Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar));
        try {
            SessionHandle a = m.createSession("甲"), b = m.createSession("乙");
            FakeLlmClient llmA = m.created.get(0);
            m.activateSession(a);
            Path project = a.loop.workspace().cwd().toAbsolutePath().normalize();
            Path worktree = project.resolve(".minion/git-worktrees/wt");
            Files.createDirectories(worktree);
            assertNotNull(a.loop.workspace().enterWorktree(worktree));
            a.session.worktree = worktree.toString();
            m.activateSession(b);
            assertFalse(a.loop.workspace().inWorktree());
            llmA.addTurn("完成");
            m.send(a, "继续");
            assertTrue("发消息时先切回甲的 worktree", a.loop.workspace().inWorktree());
            assertEquals(worktree, a.loop.workspace().worktreeRoot());
            a.pool.submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertTrue("一轮跑完仍然在 worktree 里", a.loop.workspace().inWorktree());
        } finally { m.shutdown(); }
    }

    @Test
    public void explicitReactivate_notifiesCurrentSessionWithoutAffectingIdempotentActivation() throws Exception {
        SessionManager m = newManager();
        final java.util.concurrent.atomic.AtomicInteger activated = new java.util.concurrent.atomic.AtomicInteger();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { activated.incrementAndGet(); }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        SessionHandle h = m.createSession("旧对话");
        m.activateSession(h);
        m.activateSession(h);
        assertEquals(1, activated.get());
        m.openSessionAcrossProjects(h, null);
        assertEquals(2, activated.get());
    }

    @Test
    public void activityState_runningCompletedAndViewed() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        assertEquals(SessionHandle.ActivityState.NONE, h.activityState());
        h.running = true;
        assertEquals(SessionHandle.ActivityState.RUNNING, h.activityState());
        h.running = false;
        h.completionUnread = true;
        assertEquals(SessionHandle.ActivityState.COMPLETED_UNREAD, h.activityState());
        m.activateSession(h);
        assertFalse(h.completionUnread);
        assertEquals(SessionHandle.ActivityState.NONE, h.activityState());
    }

    @Test
    public void clickingAlreadyActiveSession_clearsCompletedDot() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        final java.util.concurrent.atomic.AtomicInteger viewed = new java.util.concurrent.atomic.AtomicInteger();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onSessionViewed(SessionHandle h) { viewed.incrementAndGet(); }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        m.activateSession(h);
        h.completionUnread = true;
        m.activateSession(h); // 重复激活仍代表用户点击查看
        assertFalse(h.completionUnread);
        assertEquals(1, viewed.get());
        m.activateSession(h);
        assertEquals(1, viewed.get()); // 已查看后重复点击不产生多余刷新通知
    }

    /** 会话文件位于 jarDir/session/<工作空间名>/ 下 */
    @Test
    public void sessionFilesInWorkspaceDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path f = WorkspaceManager.sessionDirFor(jar, ws.currentName()).resolve(h.id + ".json");
        assertTrue(Files.exists(f));
    }

    /** 启动恢复历史会话：落盘会话进入列表，标题回填且非 titlePending */
    @Test
    public void restore_loadsSessionsFromStore() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        // 预写一个会话文件（模拟上次运行落盘）
        Path dir = WorkspaceManager.sessionDirFor(jar, ws.currentName());
        Files.createDirectories(dir);
        Session s = Session.create(tmp.newFolder("w").getPath(), "deepseek-v4-flash");
        s.title = "已保存的会话";
        s.messages.add(Message.user("你好"));
        new SessionStore(dir).save(s);

        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        assertEquals(1, m.sessions().size());
        assertEquals("已保存的会话", m.sessions().get(0).title);
        assertFalse(m.sessions().get(0).titlePending);
    }

    /** 恢复会话：历史消息灌入 EventList（点击即可重放显示；TOOL 结果→TOOL_RESULT） */
    @Test
    public void restore_replaysHistoryIntoEventList() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        Session s = Session.create(".", "deepseek");
        s.title = "历史会话";
        s.messages.add(Message.user("你好"));
        s.messages.add(Message.assistant("你好，我是助手"));
        s.messages.add(Message.toolResult("tc1", "ReadTool", "file content"));
        Path sdir = WorkspaceManager.sessionDirFor(jar, "default");
        Files.createDirectories(sdir);
        new SessionStore(sdir).save(s);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        assertEquals(1, m.sessions().size());
        SessionHandle h = m.sessions().get(0);
        assertFalse(h.isLoaded());
        assertTrue(h.controller.eventList().snapshot().isEmpty());
        m.activateSession(h);
        List<EventList.Ev> evs = h.controller.eventList().snapshot();
        assertEquals(4, evs.size());
        assertEquals(EventList.Kind.USER_MESSAGE, evs.get(0).kind);
        assertEquals(EventList.Kind.CONTENT, evs.get(1).kind);
        assertEquals(EventList.Kind.RESPONSE_END, evs.get(2).kind);
        assertEquals(EventList.Kind.TOOL_RESULT, evs.get(3).kind);
        assertEquals("ReadTool", evs.get(3).text);
    }

    /** 删除会话：会话文件同步删除（防重启后 restore 复活） */
    @Test
    public void deleteSession_removesSessionFile() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path f = WorkspaceManager.sessionDirFor(jar, ws.currentName()).resolve(h.id + ".json");
        assertTrue(Files.exists(f));
        m.deleteSession(h);
        assertFalse(Files.exists(f));
    }

    /** 删除会话：其临时目录（jarDir/.session/tmp/<id>/）一并删除 */
    @Test
    public void deleteSession_removesTmpDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        SessionHandle h = m.createSession(null);
        Path tmpDir = jar.resolve(".session").resolve("tmp").resolve(h.id);
        Files.createDirectories(tmpDir);
        Files.write(tmpDir.resolve("bash-1.txt"), "x".getBytes(StandardCharsets.UTF_8));
        assertTrue(Files.exists(tmpDir));
        m.deleteSession(h);
        assertFalse("临时目录应随会话删除: " + tmpDir, Files.exists(tmpDir));
    }

    /** 新建工作空间：配置落盘 + 会话上下文可建 */
    @Test
    public void addWorkspace_buildsContext() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.addWorkspace("projX", tmp.newFolder("x").getPath(), "", null);
        m.switchWorkspace("projX");
        SessionHandle h = m.createSession(null);
        assertEquals(1, m.sessions().size());
        assertEquals("projX", m.workspaces().currentName());
    }

    /** 删除工作空间：配置删除 + 会话目录删除 + 当前空间回落 */
    @Test
    public void deleteWorkspace_removesConfigAndDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        Path sessionDir = WorkspaceManager.sessionDirFor(jar, "projA");
        assertTrue(Files.exists(sessionDir));
        Path tmpDir = jar.resolve(".session").resolve("tmp").resolve(h.id);
        Files.createDirectories(tmpDir);
        Files.write(tmpDir.resolve("bash-1.txt"), "x".getBytes(StandardCharsets.UTF_8));

        m.deleteWorkspace("projA");
        assertNull(ws.get("projA"));
        assertFalse(Files.exists(sessionDir));
        assertFalse("工作空间删除后其会话临时目录应清理: " + tmpDir, Files.exists(tmpDir));
        assertNotEquals("projA", m.workspaces().currentName());
        assertEquals(0, m.sessions().size());
    }

    /** 重命名工作空间：配置迁移 + 会话目录迁移 + 会话上下文随新名 */
    @Test
    public void renameWorkspace_migratesSessionDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("default");
        m.createSession(null);
        Path oldDir = WorkspaceManager.sessionDirFor(jar, "default");
        assertTrue(Files.exists(oldDir));

        m.renameWorkspace("default", "主空间");
        assertNull(ws.get("default"));
        assertNotNull(ws.get("主空间"));
        assertFalse(Files.exists(oldDir));
        assertTrue(Files.exists(WorkspaceManager.sessionDirFor(jar, "主空间")));
        assertEquals("主空间", m.workspaces().currentName());
    }

    /** 重命名工作空间后会话 workspaceName 同步：activateSession 守卫「非当前空间不激活」不再拒绝，send/persist 按新名查 ctx 可用 */
    @Test
    public void renameWorkspace_syncsSessionWorkspaceName() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("default");
        SessionHandle h = m.createSession(null);
        assertEquals("default", h.workspaceName);

        m.renameWorkspace("default", "主空间");

        assertEquals("主空间", h.workspaceName); // 会话归属随新名（防激活/发送/落盘按旧名查 ctx 落空）
        m.activateSession(h); // 页签点击路径：不再被当前空间守卫拒绝
        assertEquals(h, m.currentSession());
    }

    /** 修改工作空间：workDir 热更新到运行中会话共享的 workspace 实例（无需重启） */
    @Test
    public void updateWorkspace_hotUpdatesWorkDir() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.createSession(null);
        String oldDir = m.currentWorkspaceDir();
        String newDir = tmp.newFolder("new-root").getPath();

        m.updateWorkspace("default", newDir, "", null);

        assertEquals(newDir, m.currentWorkspaceDir()); // 共享 workspace 实例已换根
        assertNotEquals(oldDir, m.currentWorkspaceDir());
    }

    /** 删除带运行中会话的工作空间：先终止等退出完成再删目录，退出落盘不复活目录（评审 I-1 回归） */
    @Test
    public void deleteWorkspace_runningSession_noDirResurrection() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA"); // 先切换再注册 listener：只捕获删除触发的通知
        final CountDownLatch wsChanged = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { wsChanged.countDown(); }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        final SessionHandle h = m.createSession(null);
        final Path sessionDir = WorkspaceManager.sessionDirFor(jar, "projA");
        final Path sessionFile = sessionDir.resolve(h.id + ".json");
        final CountDownLatch fakePersistDone = new CountDownLatch(1);
        assertTrue(Files.exists(sessionDir));
        // 模拟运行中会话：AgentLoop 退出路径无条件落盘（persistSession → createDirectories+写文件），
        // 且中断不阻断落盘——旧实现先删目录再终止，落盘必然在目录删除后复活它
        h.running = true;
        h.pool.submit(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(200); } catch (InterruptedException e) { /* 落盘不因中断取消 */ }
                try {
                    Files.createDirectories(sessionDir);
                    Files.write(sessionFile, "{\"resurrect\":true}".getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    fail("模拟退出落盘失败: " + e.getMessage());
                } finally {
                    fakePersistDone.countDown(); // 复活尝试已发生，断言目录前必须等它
                }
            }
        });
        assertTrue(m.deleteWorkspace("projA")); // 有运行中会话：后台终止+删除，不阻塞调用线程
        assertTrue("等待复活尝试完成超时", fakePersistDone.await(5, TimeUnit.SECONDS));
        assertTrue("等待后台终止+删除完成超时", wsChanged.await(5, TimeUnit.SECONDS));
        assertNull(ws.get("projA"));
        assertFalse("会话目录被退出落盘复活", Files.exists(sessionDir));
        assertNotEquals("projA", m.workspaces().currentName());
        assertEquals(0, m.sessions().size());
    }

    /** 资源释放：shutdown 关闭全部会话的 LLM 客户端（okhttp 残留修复） */
    @Test
    public void shutdown_closesAllSessionLlms() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        m.createSession(null);
        m.createSession(null);
        assertEquals(2, m.created.size());

        m.shutdown();

        for (FakeLlmClient llm : m.created) {
            assertEquals("shutdown 后会话 LLM 应被关闭", 1, llm.closeCount);
        }
    }

    /** 资源释放：删除会话关闭其 LLM 客户端 */
    @Test
    public void deleteSession_closesItsLlm() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        assertEquals(0, llm.closeCount);

        m.deleteSession(h);

        assertEquals("删除会话后其 LLM 应被关闭", 1, llm.closeCount);
    }

    /** 资源释放：删除工作空间关闭其全部会话的 LLM 客户端 */
    @Test
    public void deleteWorkspace_closesSessionLlms() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        m.switchWorkspace("projA");
        m.createSession(null);
        m.createSession(null);
        assertEquals(2, m.created.size());

        assertTrue(m.deleteWorkspace("projA"));

        for (FakeLlmClient llm : m.created) {
            assertEquals("删除工作空间后其会话 LLM 应被关闭", 1, llm.closeCount);
        }
    }

    /** 需求 8：send 后标题为本地截取的前 20 字（不再走 LLM 摘要） */
    @Test
    public void send_setsLocalTitleSynchronously() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        assertTrue(h.titlePending);
        final CountDownLatch titleSet = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { titleSet.countDown(); }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { } // FakeLlmClient 无脚本 turn 会抛异常，走 onError，忽略
        });
        String longText = "帮我修复登录问题需要修改三个文件的位置和配置";
        m.send(h, longText);
        assertTrue("标题回调超时", titleSet.await(5, TimeUnit.SECONDS));
        assertFalse(h.titlePending);
        assertTrue(h.title.length() <= TitleGenerator.MAX_TITLE_LEN);
        assertEquals(longText.substring(0, 5), h.title.substring(0, 5));
    }

    /** 需求 13：模型变更 propagate——全部会话换新客户端，旧客户端登记待回收不立即 close，删除时全关 */
    @Test
    public void applyModelChanged_replacesLlmAndRetiresOld() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h1 = m.createSession(null);
        SessionHandle h2 = m.createSession(null);
        FakeLlmClient old1 = m.created.get(0);
        FakeLlmClient old2 = m.created.get(1);

        m.applyModelChanged();

        assertEquals(4, m.created.size()); // 两个会话各新建一个
        assertNotSame(old1, h1.llm);
        assertNotSame(old2, h2.llm);
        assertEquals(0, old1.closeCount); // 旧客户端不立即 close（可能 in-flight）
        assertEquals(0, old2.closeCount);

        m.deleteSession(h1); // 删除：当前 + 待回收全部关闭
        assertEquals(1, old1.closeCount);
        assertEquals(1, ((FakeLlmClient) h1.llm).closeCount);
    }

    /** 行为锁：换模型后跑完一轮（running→false），空闲回收路径关闭旧客户端（防回归——删除 closeRetired 调用会漏关 okhttp） */
    @Test
    public void turnCompletion_reclaimsRetiredLlm() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient old1 = m.created.get(0);

        m.applyModelChanged(); // 换模型：旧客户端登记待回收，新客户端接管
        FakeLlmClient fresh = (FakeLlmClient) h.llm;
        fresh.addTurn("完成"); // 无脚本时 FakeLlmClient 取 turns.get(-1) 越界，须先出牌
        assertEquals(0, old1.closeCount); // 换模型不立即关闭（可能 in-flight）

        final CountDownLatch idle = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if (!running) idle.countDown();
            }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        m.send(h, "继续");
        assertTrue("等待会话空闲超时", idle.await(5, TimeUnit.SECONDS));
        assertFalse(h.running);
        assertEquals("空闲回收：换模型遗留的旧客户端应被关闭", 1, old1.closeCount);
        assertEquals(0, fresh.closeCount); // 当前客户端仍在使用，不得关闭
    }

    /** 工作空间排序转发：顺序变化可查；不发通知（拖拽排序不清空右侧） */
    @Test
    public void moveWorkspace_reordersWithoutNotify() throws Exception {
        SessionManager m = newManager();
        // 项目路径必须是已存在文件夹（core 校验），用真实临时目录
        m.addWorkspace("projA", tmp.newFolder("projA-workdir").getAbsolutePath(), "", null);
        final int[] notified = new int[] { 0 };
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { notified[0]++; }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        assertTrue(m.moveWorkspace("projA", 0));
        assertEquals("projA", m.workspaces().list().get(0).workSpaceName);
        assertEquals(0, notified[0]); // 不触发 onWorkspaceChanged
        assertFalse(m.moveWorkspace("nope", 0));
    }

    /** 补充：入挂起队列 + 发 USER_SUPPLEMENT 事件（不触网，真实 SessionManager 即可） */
    @Test
    public void sendSupplement_queuesAndEmitsEvent() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        m.sendSupplement(h, "补充内容");
        assertEquals(1, h.session.pendingSupplements.size());
        assertEquals("补充内容", h.session.pendingSupplements.get(0));
        List<EventList.Ev> evs = h.controller.eventList().snapshot();
        assertEquals(1, evs.size());
        assertEquals(EventList.Kind.USER_SUPPLEMENT, evs.get(0).kind);
    }

    /** 带图发送：入历史 user 消息 images 保留（FakeLlmClient 单回合；SpyManager 模式同 sendAnswer 测试） */
    @Test
    public void send_withImages_keepsImagesInMessage() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        llm.addTurn("看到了");
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        final CountDownLatch idle = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) {
                if (!running) idle.countDown();
            }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
        });
        m.send(h, "看这张图", java.util.Collections.singletonList(img));
        assertTrue("等待会话空闲超时", idle.await(5, TimeUnit.SECONDS));
        // 最后一条 user 消息带图（其后为 assistant 回复）
        Message last = null;
        for (int i = h.session.messages.size() - 1; i >= 0; i--) {
            if (h.session.messages.get(i).role == Message.Role.USER) {
                last = h.session.messages.get(i);
                break;
            }
        }
        assertNotNull(last);
        assertEquals("看这张图", last.content);
        assertEquals(1, last.images.size());
    }

    /** 带图补充：挂起队列 + 事件文本带图片占位 */
    @Test
    public void sendSupplement_withImages_queuesAndEmitsPlaceholder() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        ImagePart img = new ImagePart();
        img.mime = "image/png"; img.base64 = "QUJD"; img.name = "截图.png";
        m.sendSupplement(h, "补充内容", java.util.Collections.singletonList(img));
        assertEquals(1, h.session.pendingSupplements.size());
        assertEquals(1, h.session.pendingSupplementImages.size());
        List<EventList.Ev> evs = h.controller.eventList().snapshot();
        assertEquals(1, evs.size());
        assertEquals(EventList.Kind.USER_SUPPLEMENT, evs.get(0).kind);
        assertEquals("图片：截图.png 补充内容", evs.get(0).text);
    }

    @Test public void sendImageOnlyAnswerResumesAndRejectsInactiveSessions() throws Exception {
        Path jar = tmp.newFolder("image-answer-manager").toPath();
        SpyManager manager = new SpyManager(FAKE_UI, Config.load(jar), jar,
                WorkspaceManager.load(jar), ModelManager.load(jar));
        CountDownLatch waiting = new CountDownLatch(1);
        try {
            SessionHandle h = manager.createSession(null);
            h.controller.setAskStateListener(q -> { h.askPending = q != null; if (q != null) waiting.countDown(); });
            List<ImagePart> images = java.util.Collections.singletonList(
                    com.minion.core.tools.AskUserImageAnswerTest.image("截图.png"));
            assertFalse(manager.sendAnswer(null, "", images));
            assertFalse(manager.sendAnswer(h, "", images));
            FakeLlmClient client = manager.created.get(0);
            com.minion.core.llm.ToolCall q = new com.minion.core.llm.ToolCall();
            q.id = "image-q"; q.name = "AskUserQuestion"; q.arguments = "{\"question\":\"请提供截图\"}";
            client.addTurnWithTools(java.util.Collections.singletonList(q), null);
            client.addTurn("问题原因已说明。"); client.stopStatuses.add("completed");
            manager.send(h, "这个报错是什么原因？");
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            String taskId = h.session.taskState.id;
            String questionId = h.loop.pendingAskUserId();
            assertNotNull(questionId);
            assertFalse(manager.sendAnswer(h, "旧草稿", images, "old-question-id"));
            assertTrue(manager.sendAnswer(h, "", images, questionId));
            long deadline = System.currentTimeMillis() + 10000;
            while (h.running && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertFalse(h.running); assertFalse(h.askPending);
            assertEquals(taskId, h.session.taskState.id);
            assertEquals(1, h.session.messages.stream().filter(m -> "image-q".equals(m.replyToToolCallId)).count());
            assertFalse(manager.sendAnswer(h, "迟到回答", images));
            assertNull(h.pendingGuide());
        } finally { manager.shutdown(); }
    }

    /** AskUserQuestion 挂起 → sendAnswer → 回答入历史继续本轮；ask 状态通知与复位 */
    @Test
    public void sendAnswer_resumesAskUserAndResetsState() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        SpyManager m = new SpyManager(FAKE_UI, config, jar, ws, models);
        final List<Boolean> askStates = new ArrayList<Boolean>();
        final CountDownLatch askStarted = new CountDownLatch(1);
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
            @Override public void onSessionAskChanged(SessionHandle h, boolean asking, String question) {
                if (asking) { askStates.add(true); askStarted.countDown(); }
                else askStates.add(false);
            }
        });
        SessionHandle h = m.createSession(null);
        FakeLlmClient llm = m.created.get(0);
        com.minion.core.llm.ToolCall q = new com.minion.core.llm.ToolCall();
        q.id = "q1";
        q.name = "AskUserQuestion";
        q.arguments = "{\"question\":\"选哪个？\"}";
        llm.addTurnWithTools(java.util.Collections.singletonList(q), null);
        llm.addTurn("按你的选择执行");
        m.send(h, "帮我选一下");
        assertTrue("AskUserQuestion 未挂起", askStarted.await(5, TimeUnit.SECONDS));
        assertTrue(h.askPending);
        assertEquals("选哪个？", h.askQuestion);
        m.sendAnswer(h, "方案B");
        long deadline = System.currentTimeMillis() + 5000;
        while (h.running && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertFalse(h.running);
        assertFalse(h.askPending);
        // 回答作为 TOOL 消息入历史并继续本轮
        Message answer = h.session.messages.get(2);
        assertEquals(Message.Role.TOOL, answer.role);
        assertTrue(answer.content.contains("方案B"));
        assertEquals("按你的选择执行", h.session.messages.get(3).content);
    }

    /** MCP 接线：启用服务器首次建会话触发异步预连接，连接成功后 MCP 工具注册进会话 registry（下一轮 schemas 可见） */
    @Test
    public void createSession_registersMcpToolsAfterConnect() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        McpStore store = McpStore.load(jar);
        McpServer server = new McpServer();
        server.name = "fake";
        server.transport = "stdio";
        server.command = System.getProperty("java.home") + "/bin/java";
        server.args = new ArrayList<String>();
        server.args.add("-cp");
        server.args.add(System.getProperty("java.class.path"));
        server.args.add(FakeMcpServer.class.getName());
        server.enabled = true;
        store.list().add(server);
        McpManager mcp = new McpManager(store);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, mcp);
        SessionHandle h = m.createSession(null);
        // 连接后台异步：轮询等待 MCP 工具注册进 registry
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline && h.loop.registry().get("fake_tool") == null) {
            Thread.sleep(50);
        }
        assertNotNull("MCP 工具应注册进会话 registry", h.loop.registry().get("fake_tool"));
        assertEquals("fake tool desc", h.loop.registry().get("fake_tool").description());
        mcp.shutdown();
    }

    /** 回归：连接断开后重连（设置页重连/调用自动重建），补注册不能把本服务器全部工具计为
     *  skippedTools —— 否则设置页「N 工具」显示 0 而工具实际可用（注册表未清）。 */
    @Test
    public void reconnectMcp_doesNotPolluteSkippedTools() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        McpStore store = McpStore.load(jar);
        McpServer server = new McpServer();
        server.name = "fake";
        server.transport = "stdio";
        server.command = System.getProperty("java.home") + "/bin/java";
        server.args = new ArrayList<String>();
        server.args.add("-cp");
        server.args.add(System.getProperty("java.class.path"));
        server.args.add(FakeMcpServer.class.getName());
        server.enabled = true;
        store.list().add(server);
        McpManager mcp = new McpManager(store);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, mcp);
        SessionHandle h = m.createSession(null);
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline && h.loop.registry().get("fake_tool") == null) {
            Thread.sleep(50);
        }
        assertNotNull("首次连接后工具应注册", h.loop.registry().get("fake_tool"));

        // 断开 → 重连（模拟设置页重连/工具调用自动重建）：注册表保留旧 McpProxyTool
        mcp.disconnect("fake");
        mcp.ensureConnectedAsync("fake");
        deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline
                && (server.state != McpServer.State.CONNECTED || server.tools.isEmpty())) {
            Thread.sleep(50);
        }
        assertEquals("重连应回到 CONNECTED", McpServer.State.CONNECTED, server.state);
        assertEquals("重连注册不得把本服务器工具计为跳过（设置页显示 0 的根因）",
                0, server.skippedTools);
        assertEquals("显示口径：工具数 = listTools 全量", server.tools.size(), server.tools.size() - server.skippedTools);
        assertNotNull("重连后工具应仍可用", h.loop.registry().get("fake_tool"));
        mcp.shutdown();
    }

    /** 页签关闭语义：deactivateSession 取消激活（currentSession 置空），再次 activate 可重新激活 */
    @Test
    public void deactivateSession_clearsCurrentAndAllowsReactivate() throws Exception {
        SessionManager m = newManager();
        final List<SessionHandle> activated = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { activated.add(h); }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
        });
        SessionHandle h = m.createSession(null);
        m.activateSession(h);
        assertEquals(h, m.currentSession());

        m.deactivateSession(h);

        assertNull("取消激活后 currentSession 应置空", m.currentSession());
        m.activateSession(h); // 幂等守卫不再拦截：UI 关闭页签后左侧可重新打开
        assertEquals(h, m.currentSession());
        assertEquals(2, activated.size());
    }

    /** deactivateSession 只取消目标会话：非当前会话调用不误伤 */
    @Test
    public void deactivateSession_nonCurrentNoop() throws Exception {
        SessionManager m = newManager();
        SessionHandle h1 = m.createSession(null);
        SessionHandle h2 = m.createSession(null);
        m.activateSession(h1);

        m.deactivateSession(h2);

        assertEquals(h1, m.currentSession());
    }

    /** deactivateSession 幂等：连续调用无异常、状态不变 */
    @Test
    public void deactivateSession_idempotent() throws Exception {
        SessionManager m = newManager();
        SessionHandle h = m.createSession(null);
        m.activateSession(h);
        m.deactivateSession(h);
        m.deactivateSession(h); // 二次调用不抛异常
        assertNull(m.currentSession());
    }

    /** 删除会话：发 onSessionDeleted 通知（UI 清理页签/缓存） */
    @Test
    public void deleteSession_notifiesDeleted() throws Exception {
        SessionManager m = newManager();
        final List<SessionHandle> deleted = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
            @Override public void onSessionDeleted(SessionHandle h) { deleted.add(h); }
        });
        SessionHandle h = m.createSession(null);
        m.deleteSession(h);
        assertEquals(1, deleted.size());
        assertEquals(h, deleted.get(0));
    }

    /** 删除非当前工作空间：同样发 onSessionDeleted 通知（跨空间死页签清理依赖） */
    @Test
    public void deleteWorkspace_nonCurrent_notifiesDeletedForAll() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ws.add("projB", tmp.newFolder("b").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        m.switchWorkspace("projB"); // 当前空间切走：projA 会话处于「页签保留」状态
        final List<SessionHandle> deleted = new ArrayList<SessionHandle>();
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { fail("不应有错误: " + message); }
            @Override public void onSessionDeleted(SessionHandle h) { deleted.add(h); }
        });

        assertTrue(m.deleteWorkspace("projA")); // 非当前空间删除：无 onWorkspaceChanged，须靠通知清页签

        assertEquals(1, deleted.size());
        assertEquals(h, deleted.get(0));
        assertNull(ws.get("projA"));
    }

    /** findSession：跨工作空间按 id 查找（页签点击路径——页签与工作空间无关） */
    @Test
    public void findSession_acrossWorkspaces() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ws.add("projA", tmp.newFolder("a").getPath(), "", null);
        ModelManager models = ModelManager.load(jar);
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m.switchWorkspace("projA");
        SessionHandle h = m.createSession(null);
        m.switchWorkspace("default");

        assertNull("查不到应返回 null", m.findSession("不存在"));
        assertEquals(h, m.findSession(h.id)); // 跨空间可查
    }

    /** 压缩状态：会话控制器事件 → Listener.onCompressingChanged（携带会话句柄） */
    @Test
    public void compressingChanged_notifiesListener() throws Exception {
        SessionManager m = newManager();
        final java.util.List<Boolean> got = new java.util.ArrayList<Boolean>();
        final SessionHandle[] gotH = new SessionHandle[1];
        m.addListener(new SessionManager.Listener() {
            @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
            @Override public void onSessionTitleChanged(SessionHandle h) { }
            @Override public void onSessionActivated(SessionHandle h) { }
            @Override public void onWorkspaceChanged() { }
            @Override public void onError(String message) { }
            @Override public void onCompressingChanged(SessionHandle h, boolean compressing) {
                gotH[0] = h;
                got.add(compressing);
            }
        });
        SessionHandle h = m.createSession(null);
        h.controller.onCompressingChanged(true);
        h.controller.onCompressingChanged(false);
        assertSame(h, gotH[0]);
        assertEquals(java.util.Arrays.asList(true, false), got);
    }

    /**
     * 造一个「项目目录」：返回 proj 绝对路径，其下 skills/<skillName>/SKILL.md 是一个技能。
     * 调用方把返回值填进 WorkspaceConfig.workDir，技能目录填 proj+"/skills"（或写相对 ./skills）。
     */
    private String projectWithSkill(String folder, String skillName, String desc) throws Exception {
        java.nio.file.Path proj = tmp.newFolder(folder).toPath();
        java.nio.file.Path dir = proj.resolve("skills").resolve(skillName);
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.write(dir.resolve("SKILL.md"),
                ("---\nname: " + skillName + "\ndescription: " + desc + "\n---\n正文")
                        .getBytes("UTF-8"));
        return proj.toString();
    }

    private static java.util.List<String> namesOf(java.util.List<com.minion.core.skills.Skill> skills) {
        java.util.List<String> out = new ArrayList<String>();
        for (com.minion.core.skills.Skill s : skills) out.add(s.name);
        return out;
    }

    /** 两个空间各配不同项目技能目录：技能快照与系统提示词互不含对方内容（切空间/切会话都不串） */
    @Test
    public void projectSkills_isolatedPerWorkspaceAndSession() throws Exception {
        Path jar = tmp.newFolder("jar-iso").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        String projA = projectWithSkill("projA-iso", "deploy-a", "A 部署");
        String projB = projectWithSkill("projB-iso", "deploy-b", "B 部署");
        assertTrue(ws.add("A", projA, "", projA + java.io.File.separator + "skills"));
        assertTrue(ws.add("B", projB, "", projB + java.io.File.separator + "skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);

        m.switchWorkspace("A");
        SessionHandle a = m.createSession(null);
        m.switchWorkspace("B");
        SessionHandle b = m.createSession(null);

        assertEquals(java.util.Arrays.asList("deploy-a"), namesOf(a.loop.allSkills()));
        assertEquals(java.util.Arrays.asList("deploy-b"), namesOf(b.loop.allSkills()));
        assertTrue(a.loop.buildSystemPrompt().contains("deploy-a"));
        assertFalse("A 会话提示词不得含 B 空间技能",
                a.loop.buildSystemPrompt().contains("deploy-b"));
        assertFalse("B 会话提示词不得含 A 空间技能",
                b.loop.buildSystemPrompt().contains("deploy-a"));

        // 激活是 GUI 真实路径：先切回对应空间再激活（activateSession 拒绝跨空间激活）
        m.switchWorkspace("A");
        m.activateSession(a);
        assertEquals(java.util.Arrays.asList("deploy-a"), namesOf(m.currentSkills()));
        m.switchWorkspace("B");
        m.activateSession(b);
        assertEquals(java.util.Arrays.asList("deploy-b"), namesOf(m.currentSkills()));
    }

    /** 相对写法 ./skills 在两个空间各自解析（同一份配置文本不共享同一目录） */
    @Test
    public void relativeSkillsDir_resolvesPerWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar-rel").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        String projA = projectWithSkill("projA-rel", "rel-a", "A");
        String projB = projectWithSkill("projB-rel", "rel-b", "B");
        assertTrue(ws.add("RA", projA, "", "./skills"));
        assertTrue(ws.add("RB", projB, "", "./skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        m.switchWorkspace("RA");
        assertEquals(java.util.Arrays.asList("rel-a"),
                namesOf(m.createSession(null).loop.allSkills()));
        m.switchWorkspace("RB");
        assertEquals(java.util.Arrays.asList("rel-b"),
                namesOf(m.createSession(null).loop.allSkills()));
    }

    /** 改配置只影响新会话：已存在会话保持旧快照（快照语义，不为旧会话做兼容） */
    @Test
    public void updateSkillsDir_affectsOnlyNewSessions() throws Exception {
        Path jar = tmp.newFolder("jar-upd").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        String sep = java.io.File.separator;
        String projOld = projectWithSkill("projU-old", "skill-old", "旧");
        String projNew = projectWithSkill("projU-new", "skill-new", "新");
        assertTrue(ws.add("U", projOld, "", projOld + sep + "skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        m.switchWorkspace("U");
        SessionHandle before = m.createSession(null);
        m.updateWorkspace("U", projNew, "", projNew + sep + "skills");
        assertEquals(java.util.Arrays.asList("skill-old"), namesOf(before.loop.allSkills()));
        assertEquals(java.util.Arrays.asList("skill-new"),
                namesOf(m.createSession(null).loop.allSkills()));
    }

    /** 修复轮 1：无会话时 currentSkills 走空间缓存——补全弹层每次按键不再触发整树扫描；配置变更必须失效缓存 */
    @Test
    public void currentSkills_noSession_invalidatedByUpdateWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar-cache").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        String sep = java.io.File.separator;
        String projOld = projectWithSkill("projC-old", "cache-old", "旧");
        String projNew = projectWithSkill("projC-new", "cache-new", "新");
        assertTrue(ws.add("C", projOld, "", projOld + sep + "skills"));
        SessionManager m = new SessionManager(FAKE_UI, config, jar, ws,
                ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        m.switchWorkspace("C");
        // 无会话：首次读取扫描一次并缓存，连续读取命中缓存且结果一致
        assertEquals(java.util.Arrays.asList("cache-old"), namesOf(m.currentSkills()));
        assertEquals(java.util.Arrays.asList("cache-old"), namesOf(m.currentSkills()));
        // 配置变更必须失效缓存：无会话补全立即反映新目录，而不是旧扫描结果
        m.updateWorkspace("C", projNew, "", projNew + sep + "skills");
        assertEquals(java.util.Arrays.asList("cache-new"), namesOf(m.currentSkills()));
    }

    /** 修复轮 1：恢复会话按空间一次扫描共享快照——同一空间恢复的每个会话都持有正确技能清单 */
    @Test
    public void restoreSessions_shareSnapshotPerWorkspace() throws Exception {
        Path jar = tmp.newFolder("jar-res").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        String proj = projectWithSkill("projR", "restore-skill", "恢复");
        assertTrue(ws.add("R", proj, "", proj + java.io.File.separator + "skills"));
        ModelManager models = ModelManager.load(jar);
        SessionManager m1 = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m1.switchWorkspace("R");
        m1.createSession("会话一");
        m1.createSession("会话二");
        m1.shutdown(); // 会话已即时落盘；shutdown 兜底并释放资源
        SessionManager m2 = new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), null, null);
        m2.switchWorkspace("R");
        List<SessionHandle> restored = m2.sessions();
        assertEquals(2, restored.size());
        for (SessionHandle h : restored) {
            assertTrue(m2.ensureLoaded(h));
            assertEquals("恢复会话的技能快照必须来自该空间的项目技能目录",
                    java.util.Arrays.asList("restore-skill"), namesOf(h.loop.allSkills()));
        }
    }

    /** 间谍子类：拦截 newLlm 注入 FakeLlmClient（真实 DeepSeekClient 构造不连网但无法断言关闭） */
    private static class SpyManager extends SessionManager {
        final List<FakeLlmClient> created = new ArrayList<FakeLlmClient>();
        final List<ModelConfig> createdConfigs = new ArrayList<ModelConfig>();

        SpyManager(ConfirmUi ui, Config config, Path jar, WorkspaceManager ws,
                   ModelManager models) {
            super(ui, config, jar, ws, models, new ArrayList<Skill>(), null, null);
        }

        @Override
        public LlmClient newLlm(ModelConfig mc) {
            FakeLlmClient f = new FakeLlmClient();
            created.add(f);
            createdConfigs.add(mc.copy());
            return f;
        }
    }

    @Test public void v24SettingsArePerSessionAndSurviveRestart() throws Exception {
        Path jar=tmp.newFolder("v24-settings").toPath();
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        SessionHandle a=m.createSession("A"),b=m.createSession("B"); String model=m.models().list().get(1).displayName;
        try { m.configureAgentDefaults(a,model,"explore","Read,Glob"); fail("独立子Agent模型应被拒绝"); }
        catch(IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("锁定")); }
        m.configureAgentDefaults(a,null,"explore","Read,Glob"); m.configureContext(a,"compact",32768);
        assertEquals(32768,a.loop.contextManager().maxTokens()); assertEquals(0,b.session.preferredContextLimit); assertNull(b.session.subAgentModelName);
        SessionStore store=new SessionStore(WorkspaceManager.sessionDirFor(jar,a.workspaceName)); Session saved=store.load(a.id);
        assertEquals("compact",saved.contextProfile); assertEquals(32768,saved.preferredContextLimit); assertNull(saved.subAgentModelName); assertEquals("explore",saved.subAgentMode);
        assertEquals("Read,Glob",saved.subAgentTools); m.shutdown();
    }
    @Test public void modelSwitchIsRejectedWhileTaskRunsAndLegacyChildOverrideIsCleared() throws Exception {
        Path jar=tmp.newFolder("child-model-lock").toPath();
        ModelManager models=ModelManager.load(jar);
        SessionManager m=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),models,new ArrayList<Skill>(),null,null);
        SessionHandle h=m.createSession("A");String before=h.session.modelDisplayName;
        String other=null;for(ModelConfig candidate:models.list())if(!candidate.displayName.equals(before)){other=candidate.displayName;break;}
        assertNotNull(other);
        LlmClient oldClient=h.llm;h.running=true;
        assertFalse(m.selectModelForSession(h,other));
        assertSame(oldClient,h.llm);
        assertEquals(before,h.session.runtimeModelConfig.displayName);
        h.running=false;
        assertTrue(m.selectModelForSession(h,other));
        assertEquals(other,h.session.runtimeModelConfig.displayName);
        h.session.subAgentModelName=before; // Simulate a V37 session file.
        SessionStore store=new SessionStore(WorkspaceManager.sessionDirFor(jar,h.workspaceName));store.save(h.session);
        m.shutdown();
        SessionManager restored=new SessionManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar),new ArrayList<Skill>(),null,null);
        try { assertNull(restored.findSession(h.id).session.subAgentModelName); }
        finally { restored.shutdown(); }
    }
    @Test public void editedModelSettingsDoNotChangeChildRuntimeUntilParentRefreshes() throws Exception {
        Path jar=tmp.newFolder("child-model-snapshot").toPath();
        ModelManager models=ModelManager.load(jar);
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),models);
        try {
            SessionHandle h=m.createSession("A");
            String original=h.session.runtimeModelConfig.modelName;
            ModelConfig edited=models.get(h.session.modelDisplayName).copy();
            edited.modelName="edited-while-running";
            LlmClient active=h.llm;
            h.running=true;
            models.update(edited); m.applyModelChanged();
            assertTrue(h.pendingModelRefresh);
            assertSame(active,h.llm);
            assertEquals(original,h.session.runtimeModelConfig.modelName);
            h.loop.askSideQuestion("检查模型快照",null,"");
            assertEquals(original,m.createdConfigs.get(m.createdConfigs.size()-1).modelName);

            h.running=false;
            java.lang.reflect.Method idle=SessionManager.class.getDeclaredMethod("notifyRunningChanged",SessionHandle.class,boolean.class);
            idle.setAccessible(true); idle.invoke(m,h,false);
            assertFalse(h.pendingModelRefresh);
            assertNotSame(active,h.llm);
            assertEquals(edited.modelName,h.session.runtimeModelConfig.modelName);
            h.loop.askSideQuestion("检查刷新后模型",null,"");
            assertEquals(edited.modelName,m.createdConfigs.get(m.createdConfigs.size()-1).modelName);
            Path saved=WorkspaceManager.sessionDirFor(jar,h.workspaceName).resolve(h.id+".json");
            assertFalse(new String(Files.readAllBytes(saved),StandardCharsets.UTF_8).contains("runtimeModelConfig"));
        } finally { m.shutdown(); }
    }
    @Test public void v24SideQuestionDoesNotChangeRootTaskAndHasHistory() throws Exception {
        Path jar=tmp.newFolder("v24-side").toPath();
        SpyManager m=new SpyManager(FAKE_UI,Config.load(jar),jar,WorkspaceManager.load(jar),ModelManager.load(jar)); SessionHandle h=m.createSession("A");
        h.session.taskState.begin("原目标",false); h.session.messages.add(Message.user("原目标"));
        String before=new com.google.gson.Gson().toJson(h.session); CountDownLatch done=new CountDownLatch(1);
        m.askSideQuestion(h,"解释术语",null,q -> { assertNotNull(q.answer); done.countDown(); });
        assertTrue(done.await(5,TimeUnit.SECONDS)); assertEquals(before,new com.google.gson.Gson().toJson(h.session));
        assertEquals(1,m.sideQuestionHistory(h).size()); assertEquals("解释术语",m.sideQuestionHistory(h).get(0).question);
        assertEquals(2,m.created.size()); assertTrue(m.created.get(0).requests.isEmpty()); m.shutdown();
    }
    @Test public void v24QueueCancellationUsesSnapshotIdentity() throws Exception {
        SessionManager m=newManager(); SessionHandle h=m.createSession("A"); h.enqueue("第一项"); h.enqueue("第二项");
        SessionHandle.QueuedMessage snapshot=h.queuedSnapshot().get(0); h.pollQueued();
        try {m.cancelQueuedTask(h,snapshot); fail("Must not cancel a different queued task");} catch(IllegalArgumentException expected) { }
        assertEquals("第二项",h.queuedSnapshot().get(0).text); m.cancelQueuedTask(h,h.queuedSnapshot().get(0)); assertTrue(h.queuedSnapshot().isEmpty()); m.shutdown();
    }

    /** 带可插拔工具管理器的会话管理器（tools.json 落在临时 jar 目录） */
    private SessionManager newManager(com.minion.core.tools.plugin.ToolPluginManager plugins) throws Exception {
        Path jar = tmp.newFolder("jar-plugins").toPath();
        Config config = Config.load(jar);
        WorkspaceManager ws = WorkspaceManager.load(jar);
        ModelManager models = ModelManager.load(jar);
        return new SessionManager(FAKE_UI, config, jar, ws, models,
                new ArrayList<Skill>(), plugins, null);
    }

    /** 插件工具无条件注册进会话 registry，可见性由 gate 按启用状态决定 */
    @Test
    public void pluginToolsGatedInSessionRegistry() throws Exception {
        Path jar = tmp.newFolder("jar-tools").toPath();
        com.minion.core.tools.plugin.ToolPluginManager plugins =
                new com.minion.core.tools.plugin.ToolPluginManager(
                        com.minion.core.tools.plugin.ToolStore.load(jar));
        SessionManager m = newManager(plugins);
        SessionHandle h = m.createSession(null);
        com.minion.core.tools.ToolRegistry reg = h.loop.registry();

        // 默认全不启用：插件工具一个都不可见，内置工具照常
        assertNull(reg.get("Browser"));
        assertNull(reg.get("DbMysql"));
        assertNull(reg.get("DbPostgres"));
        assertNull(reg.get("DbOracle"));
        assertNotNull("内置工具不受 gate 影响", reg.get("Read"));
        assertNotNull(reg.get("Bash"));

        // 启用后同一个 registry 立即可见（拉模式：无需重建会话）
        plugins.setEnabled("browser", true);
        assertNotNull(reg.get("Browser"));
        assertNotNull(reg.get("BrowserScreenshot"));
        plugins.setEnabled("oracle", true);
        assertNotNull(reg.get("DbOracle"));
        assertNull("未启用的 mysql 仍不可见", reg.get("DbMysql"));

        // schemas 同步反映（这就是「描述词是否注入」的判定处）
        int withBrowserAndOracle = reg.schemas().size();
        plugins.setEnabled("browser", false);
        assertEquals("浏览器插件的 6 个工具（5 个 + 批量作业的入口 BrowserBatch，内网浏览器方案 BR17）一起收起", withBrowserAndOracle - 6, reg.schemas().size());
        assertNull(reg.get("Browser"));
        assertNotNull(reg.get("DbOracle"));
        assertSame("SessionManager 应暴露同一个 plugins 实例", plugins, m.plugins());
    }

    /** 未装配插件管理器（测试/异常路径）：会话照常创建，只有内置工具 */
    @Test
    public void nullPluginManagerStillCreatesSession() throws Exception {
        SessionManager m = newManager((com.minion.core.tools.plugin.ToolPluginManager) null);
        SessionHandle h = m.createSession(null);
        assertNotNull(h.loop.registry().get("Read"));
        assertNull(h.loop.registry().get("Browser"));
        assertNull(m.plugins());
    }
}
