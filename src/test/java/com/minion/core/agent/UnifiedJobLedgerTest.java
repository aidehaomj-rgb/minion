package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * W13 统一作业账本：协调子任务和自动化回合都登记进会话的 RuntimeJobRegistry，
 * 右侧「运行」面板按账本里的种类一键停止；账本出问题从不拦工作本身。
 */
public class UnifiedJobLedgerTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();
    private AgentLoop loop;private Workspace workspace;private ToolRegistry tools;private ConfirmGate confirm;private FakeLlmClient parent;private RecordingUi ui;
    private int configs;

    private JsonObject json(String s){return JsonParser.parseString(s).getAsJsonObject();}
    private Path configDir()throws Exception{return tmp.newFolder("cfg-"+(configs++)).toPath();}

    // ---------- 协调子任务（ChildTaskCoordinator）----------
    private AgentLoop create(Path root)throws Exception{
        workspace=new Workspace(root.toString());tools=new ToolRegistry();tools.register(new ReadTool(workspace));tools.register(new WriteTool(workspace));
        confirm=new ConfirmGate(Config.load(configDir()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE));parent=new FakeLlmClient();ui=new RecordingUi();
        AgentLoop result=new AgentLoop(parent,tools,new SystemPromptBuilder(root.resolve("project.md").toString()),confirm,ui,null,workspace,Session.create(root.toString(),"same-model"));
        result.session().taskState.begin("处理多个分块，仅完成当前任务",true);loops.add(result);loop=result;return result;
    }
    private JsonObject task(String step,String path,String...deps){
        JsonObject a=new JsonObject();a.addProperty("description","处理 "+step);a.addProperty("stepId",step);a.addProperty("revision",loop.session().taskState.revision());
        a.addProperty("mode","worker");a.addProperty("acceptance","指定范围文件内容为done，并提供实际路径");
        a.add("scope",new Gson().toJsonTree(Collections.singletonList(path)));a.add("dependsOn",new Gson().toJsonTree(Arrays.asList(deps)));return a;
    }
    private ToolResult submit(JsonObject args)throws Exception{return tools.get("task").execute(args);}
    private JsonObject record(String step)throws Exception{
        ToolResult result=loop.controlChildren(json("{\"action\":\"child_status\",\"limit\":16}"));assertTrue(result.output,result.ok);
        for(JsonElement e:json(result.output).getAsJsonArray("records"))if(step.equals(e.getAsJsonObject().get("stepId").getAsString()))return e.getAsJsonObject();return null;
    }
    private JsonObject await(String step,String status)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);JsonObject r;
        while((r=record(step))==null||!status.equals(r.get("status").getAsString())){
            if(System.nanoTime()>until)fail("未达到 "+status+": "+r);Thread.sleep(25);
        }return r;
    }
    private ToolCall call(String name,JsonObject args){ToolCall call=new ToolCall();call.id=UUID.randomUUID().toString();call.name=name;call.arguments=args.toString();return call;}
    private FakeLlmClient writer(Path target){FakeLlmClient child=new FakeLlmClient();JsonObject a=new JsonObject();a.addProperty("path",target.toString());a.addProperty("content","done");
        child.addTurnWithTools(Collections.singletonList(call("Write",a)),null);child.addTurn("已完成分工，输出文件为 "+target);return child;}
    private FakeLlmClient waiting(CountDownLatch entered,CountDownLatch release){return new FakeLlmClient(){
        @Override public void streamChat(List<Message> messages,List<JsonObject> schemas,StreamHandler handler)throws LlmException{
            entered.countDown();try{release.await(20,TimeUnit.SECONDS);handler.onContent("仅返回观察结果");handler.onFinish("stop",new Usage(),null);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        }};}
    private void rootedFactory(java.util.function.Function<Path,FakeLlmClient> client){
        loop.setRootedRuntimeFactory((model,id,root)->{Workspace w=new Workspace(root==null?workspace.workDir():root);
            ToolRegistry registry=new ToolRegistry();registry.register(new ReadTool(w));registry.register(new WriteTool(w));
            return new AgentRuntime(client.apply(Paths.get(w.workDir())),"same-model",1000000,.9,8192,0,registry,w,true);});
    }

    // ---------- 自动化回合（LocalJobs 触发的那种）----------
    private RecordingUi lastUi;
    private AgentLoop automationLoop(FakeLlmClient main)throws Exception{lastUi=new RecordingUi();
        Path root=tmp.newFolder("automation").toPath();Workspace ws=new Workspace(root.toString());
        AgentLoop result=new AgentLoop(main,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(configDir()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,ws,Session.create(root.toString(),"same-model"));
        loops.add(result);return result;
    }
    private FakeLlmClient blocking(CountDownLatch entered,CountDownLatch release){return new FakeLlmClient(){
        @Override public void streamChat(List<Message> messages,List<JsonObject> schemas,StreamHandler handler)throws LlmException{
            entered.countDown();try{release.await(20,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            handler.onContent("自动化还没做完");handler.onFinish("stop",new Usage(),null);
        }};}

    @After public void close(){for(AgentLoop l:loops){l.interrupt();l.shutdown();}}

    /** 账本里某个种类的作业（取最后一条：同一种类可能有多条） */
    private static RuntimeJobRegistry.JobRecord job(AgentLoop target,String kind){
        RuntimeJobRegistry jobs=target.peekRuntimeJobs();assertNotNull("账本应已打开",jobs);
        RuntimeJobRegistry.JobRecord found=null;
        for(RuntimeJobRegistry.JobRecord job:jobs.list())if(kind.equals(job.kind))found=job;
        return found;
    }
    private static RuntimeJobRegistry.JobRecord awaitJob(AgentLoop target,String kind)throws Exception{
        long until=System.currentTimeMillis()+10000;RuntimeJobRegistry.JobRecord job=job(target,kind);
        while(job==null&&System.currentTimeMillis()<until){Thread.sleep(25);job=job(target,kind);}
        assertNotNull("账本里应有 "+kind+" 作业",job);return job;
    }
    private static RuntimeJobRegistry.JobRecord refreshed(AgentLoop target,RuntimeJobRegistry.JobRecord job){
        return target.peekRuntimeJobs().get(job.jobId);
    }

    @Test public void coordinatedChildIsRegisteredAndFinishedAsCompleted()throws Exception{
        Path root=tmp.newFolder("completed").toPath();create(root);rootedFactory(r->writer(r.resolve("a.txt")));
        assertTrue(submit(task("a","a.txt")).ok);JsonObject r=await("a","returned_needs_review");
        RuntimeJobRegistry.JobRecord job=awaitJob(loop,AgentLoop.CHILD_JOB_KIND);
        String childId=r.get("childId").getAsString();
        assertEquals(childId,job.externalInstanceId);
        assertEquals("子任务（第 1 次）：处理 a",job.description);
        assertEquals(RuntimeJobRegistry.Status.COMPLETED,job.status);
        assertEquals("记录路径就是子 Agent 的完整记录",loop.session().taskState.child(childId).transcript,job.resultPath);
        assertTrue(job.detail,job.detail.contains("尚需主 Agent 按验收契约核对"));
        assertEquals("登记的是子任务实际所在的那个任务",loop.session().taskState.id,job.taskId);
        assertFalse("后台工作不等结果：不占前台等待",job.waitForCompletion);
    }

    @Test public void stoppingACoordinatedChildFromItsLedgerRowCancelsIt()throws Exception{
        Path root=tmp.newFolder("stop").toPath();create(root);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);rootedFactory(r->waiting(entered,release));
        try{
            assertTrue(submit(task("a","a.txt")).ok);assertTrue(entered.await(3,TimeUnit.SECONDS));
            RuntimeJobRegistry.JobRecord running=awaitJob(loop,AgentLoop.CHILD_JOB_KIND);
            assertEquals(RuntimeJobRegistry.Status.RUNNING,running.status);
            String reply=loop.stopRuntimeJob(running.jobId);
            assertTrue(reply,reply.contains("已请求停止子任务"));
            assertTrue(reply,reply.contains("处理 a"));
            RuntimeJobRegistry.JobRecord after=refreshed(loop,running);
            assertEquals("用户停的记“已取消”，不当成失败",RuntimeJobRegistry.Status.CANCELLED,after.status);
            assertTrue(after.cancelRequested);assertTrue(after.cancelReason,after.cancelReason.contains("用户手动停止子任务"));
        }finally{release.countDown();}
        long until=System.currentTimeMillis()+20000;String status="";
        while(System.currentTimeMillis()<until){JsonObject r=record("a");status=r==null?"":r.get("status").getAsString();
            if("failed".equals(status)||"cancelled".equals(status))break;Thread.sleep(25);}   // 协调器那边照旧收尾
        assertTrue("子 Agent 被中断后协调器应记终态，实际 "+status,"failed".equals(status)||"cancelled".equals(status));
    }

    @Test public void mainInterruptRecordsTheCoordinatedChildAsCancelled()throws Exception{
        Path root=tmp.newFolder("interrupt").toPath();create(root);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);rootedFactory(r->waiting(entered,release));
        RuntimeJobRegistry.JobRecord running;
        try{
            assertTrue(submit(task("a","a.txt")).ok);assertTrue(entered.await(3,TimeUnit.SECONDS));
            running=awaitJob(loop,AgentLoop.CHILD_JOB_KIND);
            loop.interrupt();await("a","cancelled");
        }finally{release.countDown();}   // 协调器已经记了取消；子 Agent 线程要等模型返回才走到收尾
        long until=System.currentTimeMillis()+20000;RuntimeJobRegistry.Status status=null;
        while(System.currentTimeMillis()<until){status=refreshed(loop,running).status;if(status.settled())break;Thread.sleep(25);}
        assertEquals("主任务停止：子任务记“已取消”，不当成失败 " + " status=" + refreshed(loop,running).status + " fenced=" + refreshed(loop,running).fenced + " cancelRequested=" + refreshed(loop,running).cancelRequested + " version=" + refreshed(loop,running).version + " record=" + record("a")
                + " ui=" + ui.warnings, RuntimeJobRegistry.Status.CANCELLED, status);
        assertTrue(refreshed(loop,running).detail,refreshed(loop,running).detail.contains("被取消"));
    }

    @Test public void aChildThatCannotStartIsRecordedAsFailedWithTheReason()throws Exception{
        Path root=tmp.newFolder("no-runtime").toPath();create(root);   // 没有 rootedRuntimeFactory：需要隔离的子任务起不来
        JsonObject wide=task("wide",".");assertTrue(submit(wide).ok);
        // “.” 这种根范围需要合并的代码子任务要有隔离根运行时
        JsonObject r=await("wide","failed");
        RuntimeJobRegistry.JobRecord job=awaitJob(loop,AgentLoop.CHILD_JOB_KIND);
        assertEquals(RuntimeJobRegistry.Status.FAILED,job.status);
        assertEquals(r.get("childId").getAsString(),job.externalInstanceId);
        assertTrue(job.detail,job.detail.startsWith("子任务没能启动 / 执行出错")||job.detail.startsWith("子 Agent 未能返回"));
    }

    @Test public void scheduledTurnIsRegisteredUnderItsAutomationAndCompletes()throws Exception{
        FakeLlmClient main=new FakeLlmClient();main.addTurn("好的。");
        AgentLoop target=automationLoop(main);
        target.runScheduledTurn("帮我优化一下登录流程",true,Collections.<String>emptySet(),new String[]{"job-1","每日日报"});
        assertTrue("回合应正常结束：" + lastUi.errors + lastUi.warnings, target.lastTurnSucceeded());
        RuntimeJobRegistry.JobRecord job=job(target,AgentLoop.AUTOMATION_JOB_KIND);
        assertNotNull("自动化回合应登记进账本",job);
        assertEquals("job-1",job.externalInstanceId);assertEquals("自动化：每日日报",job.description);
        assertEquals(RuntimeJobRegistry.Status.COMPLETED,job.status);
        assertEquals("登记的是这一回合实际所在的（新）任务",target.session().taskState.id,job.taskId);
        assertTrue(job.detail,job.detail.contains("不替计划任务下结论"));assertFalse(job.waitForCompletion);
    }

    @Test public void scheduledTurnWithoutAnAutomationReferenceRegistersNothing()throws Exception{
        FakeLlmClient main=new FakeLlmClient();main.addTurn("好的。");
        AgentLoop target=automationLoop(main);
        target.runScheduledTurn("帮我优化一下登录流程",true,Collections.<String>emptySet());
        assertTrue(target.lastTurnSucceeded());
        assertTrue("没带计划任务引用的回合不登记",target.peekRuntimeJobs()==null
                ||job(target,AgentLoop.AUTOMATION_JOB_KIND)==null);
    }

    @Test public void stoppingAnAutomationTurnFromTheLedgerCancelsIt()throws Exception{
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);AgentLoop target=automationLoop(blocking(entered,release));
        final Throwable[] failure=new Throwable[1];
        Thread turn=new Thread(()->{try{target.runScheduledTurn("生成日报",true,Collections.<String>emptySet(),new String[]{"job-9","生成日报"});}
            catch(Throwable t){failure[0]=t;}},"automation-turn");
        turn.start();
        try{
            assertTrue(entered.await(3,TimeUnit.SECONDS));
            RuntimeJobRegistry.JobRecord running=awaitJob(target,AgentLoop.AUTOMATION_JOB_KIND);
            assertEquals(RuntimeJobRegistry.Status.RUNNING,running.status);
            String reply=target.stopRuntimeJob(running.jobId);
            assertTrue(reply,reply.contains("已请求停止自动化回合"));assertTrue(reply,reply.contains("已取消"));
            assertFalse(reply,reply.contains("转为暂停"));   // WP14：停当前运行 ≠ 停用计划任务
            RuntimeJobRegistry.JobRecord after=refreshed(target,running);
            assertEquals(RuntimeJobRegistry.Status.CANCELLED,after.status);assertTrue(after.cancelRequested);
        }finally{release.countDown();}
        turn.join(TimeUnit.SECONDS.toMillis(20));
        assertFalse("停下的回合应结束",turn.isAlive());if(failure[0]!=null)throw new AssertionError(failure[0]);
        assertFalse("被停的回合不算成功",target.lastTurnSucceeded());
        assertTrue("停止自动化回合走的是主任务的停止入口",target.wasInterrupted());
        assertEquals(RuntimeJobRegistry.Status.CANCELLED,refreshed(target,job(target,AgentLoop.AUTOMATION_JOB_KIND)).status);
    }

    @Test public void anAutomationTurnThatFailsOnItsOwnIsRecordedAsFailedNotCancelled()throws Exception{
        FakeLlmClient main=new FakeLlmClient(){
            @Override public void streamChat(List<Message> messages,List<JsonObject> schemas,StreamHandler handler)throws LlmException{
                handler.onError(new LlmException(LlmException.Type.AUTH,"fixture",false));   // 不可重试的失败
            }};
        AgentLoop target=automationLoop(main);
        target.runScheduledTurn("生成日报",true,Collections.<String>emptySet(),new String[]{"job-3","生成日报"});
        assertFalse("模型拒绝的回合不算成功",target.lastTurnSucceeded());
        RuntimeJobRegistry.JobRecord job=job(target,AgentLoop.AUTOMATION_JOB_KIND);
        assertNotNull(job);assertEquals("不是用户停的：记失败",RuntimeJobRegistry.Status.FAILED,job.status);
        assertFalse(job.cancelRequested);assertTrue(job.detail,job.detail.contains("计划任务转为暂停"));
    }

    /** WP21 §10.2：等用户而停下的自动化回合，账本里说得出是「等待用户」、为什么、怎么继续，不再只是一句「失败 / 被阻断」 */
    @Test public void anAutomationTurnThatStopsForTheUserSaysSoInTheLedger()throws Exception{
        FakeLlmClient main=new FakeLlmClient();main.addTurn("请上传需要核对的证据材料文件。");
        AgentLoop target=automationLoop(main);
        target.runScheduledTurn("核对资料",true,Collections.<String>emptySet(),new String[]{"job-4","资料核对"});
        assertFalse(target.lastTurnSucceeded());
        RuntimeJobRegistry.JobRecord job=job(target,AgentLoop.AUTOMATION_JOB_KIND);
        assertNotNull(job);
        assertEquals("账本状态口径不变：没完成仍记失败",RuntimeJobRegistry.Status.FAILED,job.status);
        assertFalse(job.cancelRequested);
        assertTrue(job.detail,job.detail.contains("自动化回合没有完成：等待用户（missing_input）"));
        assertTrue(job.detail,job.detail.contains("等用户补齐所缺的资料 / 权限 / 选择后再继续"));
        assertTrue(job.detail,job.detail.contains("计划任务转为暂停"));
        assertFalse("等用户不是故障，不写成失败 / 被阻断",job.detail.contains("失败 / 被阻断"));
    }

    @Test public void browserAndUnknownKindsStopThroughTheLedgerWithoutABoundTool()throws Exception{
        FakeLlmClient main=new FakeLlmClient();main.addTurn("好的。");AgentLoop target=automationLoop(main);
        target.runUserTurn("开始",null,false);
        com.minion.core.tools.BackgroundWorkLedger ledger=target.backgroundWorkLedger();
        Object browser=ledger.started("browser:download","浏览器下载：a.bin","g-1",null,com.minion.core.tools.BackgroundWorkLedger.WAITING_EXTERNAL,"浏览器报告状态：inProgress");
        Object other=ledger.started("other","别的东西","x",null,com.minion.core.tools.BackgroundWorkLedger.RUNNING,null);
        assertNotNull(browser);assertNotNull(other);
        RuntimeJobRegistry.JobRecord download=target.peekRuntimeJobs().list().get(0),plain=target.peekRuntimeJobs().list().get(1);
        String reply=target.stopRuntimeJob(download.jobId);
        assertTrue(reply,reply.contains("浏览器没有连着"));assertEquals(RuntimeJobRegistry.Status.CANCELLED,target.peekRuntimeJobs().get(download.jobId).status);
        String generic=target.stopRuntimeJob(plain.jobId);
        assertTrue(generic,generic.contains("已登记取消请求"));assertTrue(target.peekRuntimeJobs().get(plain.jobId).cancelRequested);
        assertTrue("没登记过的作业",target.stopRuntimeJob("no-such-job").contains("停止失败"));
    }

    @Test public void aBrokenLedgerNeverBlocksTheWork()throws Exception{
        FakeLlmClient main=new FakeLlmClient();main.addTurn("好的。");
        Path root=tmp.newFolder("closed-ledger").toPath();Workspace ws=new Workspace(root.toString());
        RecordingUi ui=new RecordingUi();
        AgentLoop target=new AgentLoop(main,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(configDir()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),ui,null,ws,Session.create(root.toString(),"same-model"));
        loops.add(target);
        target.runUserTurn("开始",null,false);   // 先有一个任务：登记才有归属
        com.minion.core.tools.BackgroundWorkLedger ledger=target.backgroundWorkLedger();
        Object first=ledger.started("other","先把账本打开","x",null,com.minion.core.tools.BackgroundWorkLedger.RUNNING,null);
        assertTrue(ui.warnings.toString(),first!=null);assertTrue(ui.warnings.toString(),ui.warnings.isEmpty());
        target.peekRuntimeJobs().close();   // 账本关掉 / 存储坏了：之后的登记和收尾都失败——只提示，不抛
        Object ticket=ledger.started("child","子任务：x","c-1",null,com.minion.core.tools.BackgroundWorkLedger.RUNNING,null);
        assertNull(ticket);assertEquals(ui.warnings.toString(),1,ui.warnings.size());
        assertTrue(ui.warnings.get(0),ui.warnings.get(0).contains("不影响执行"));
        ledger.update(first,"completed",null,null);
        assertEquals(ui.warnings.toString(),2,ui.warnings.size());assertTrue(ui.warnings.get(1),ui.warnings.get(1).contains("结束状态没有写进"));
        ledger.update(null,"completed",null,null);   // 没登记上的收尾是空操作
        assertEquals("没登记上的收尾不报错",2,ui.warnings.size());
    }

    /** 被取消的子 Agent 线程带着中断标志收尾：账本要写得进去，写完线程的中断标志还在（不能替别人清掉） */
    @Test public void ledgerWritesSucceedOnAnInterruptedThreadAndKeepItsInterruptFlag()throws Exception{
        FakeLlmClient main=new FakeLlmClient();main.addTurn("好的。");
        Path root=tmp.newFolder("interrupted-thread").toPath();Workspace ws=new Workspace(root.toString());
        AgentLoop target=new AgentLoop(main,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(configDir()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,ws,Session.create(root.toString(),"same-model"));
        loops.add(target);target.runUserTurn("开始",null,false);
        final com.minion.core.tools.BackgroundWorkLedger ledger=target.backgroundWorkLedger();
        final Object ticket=ledger.started("other","被中断的线程要写的记录","x",null,com.minion.core.tools.BackgroundWorkLedger.RUNNING,null);
        assertNotNull(ticket);
        final boolean[] flagAfter={false};final Throwable[] failure=new Throwable[1];
        Thread worker=new Thread(()->{try{Thread.currentThread().interrupt();ledger.update(ticket,"completed","C:/out/a.txt","做完了");flagAfter[0]=Thread.currentThread().isInterrupted();}
            catch(Throwable t){failure[0]=t;}},"interrupted-worker");
        worker.start();worker.join(TimeUnit.SECONDS.toMillis(10));
        if(failure[0]!=null)throw new AssertionError(failure[0]);
        RuntimeJobRegistry.JobRecord job=target.peekRuntimeJobs().list().get(0);
        assertEquals("带中断标志的线程也写得进账本",RuntimeJobRegistry.Status.COMPLETED,job.status);
        assertEquals("C:/out/a.txt",job.resultPath);assertEquals("做完了",job.detail);
        assertTrue("写完不替调用线程清掉中断标志",flagAfter[0]);
    }
}
