package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import com.minion.core.tools.dev.BuildTool;
import com.minion.core.tools.python.PythonRuntime;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Exercises the registered task -> actual AgentLoop/SubAgentLoop -> scoped tools -> parent receipts path. */
public class CoordinatedChildHostTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();
    private AgentLoop loop;private Workspace workspace;private ToolRegistry tools;private ConfirmGate confirm;private FakeLlmClient parent;
    private JsonObject json(String s){return JsonParser.parseString(s).getAsJsonObject();}
    private AgentLoop create(Path root)throws Exception{
        workspace=new Workspace(root.toString());tools=new ToolRegistry();tools.register(new ReadTool(workspace));tools.register(new WriteTool(workspace));
        confirm=new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE));parent=new FakeLlmClient();
        AgentLoop result=new AgentLoop(parent,tools,new SystemPromptBuilder(root.resolve("project.md").toString()),confirm,new AgentUi(){},null,workspace,Session.create(root.toString(),"same-model"));
        result.session().taskState.begin("处理多个分块，仅完成当前任务",true);loops.add(result);loop=result;return result;
    }
    @After public void close(){for(AgentLoop l:loops){l.interrupt();l.shutdown();}}
    private JsonObject task(String step,String path,String...deps){
        JsonObject a=new JsonObject();a.addProperty("description","处理 "+step);a.addProperty("stepId",step);a.addProperty("revision",loop.session().taskState.revision());
        a.addProperty("mode","worker");a.addProperty("acceptance","指定范围文件内容为done，并提供实际路径");
        a.add("scope",new Gson().toJsonTree(Collections.singletonList(path)));a.add("dependsOn",new Gson().toJsonTree(Arrays.asList(deps)));return a;
    }
    private ToolCall call(String name,JsonObject args){ToolCall call=new ToolCall();call.id=UUID.randomUUID().toString();call.name=name;call.arguments=args.toString();return call;}
    private ToolResult runRoot(String name,JsonObject args)throws Exception{
        java.lang.reflect.Method method=AgentLoop.class.getDeclaredMethod("runOneTool",ToolCall.class);method.setAccessible(true);
        return (ToolResult)method.invoke(loop,call(name,args));
    }
    private ToolResult submit(JsonObject args)throws Exception{return tools.get("task").execute(args);}
    private JsonObject record(String step)throws Exception{
        ToolResult result=loop.controlChildren(json("{\"action\":\"child_status\",\"limit\":16}"));assertTrue(result.output,result.ok);
        for(JsonElement e:json(result.output).getAsJsonArray("records"))if(step.equals(e.getAsJsonObject().get("stepId").getAsString()))return e.getAsJsonObject();return null;
    }
    private JsonObject await(String step,String status)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);JsonObject r;
        while((r=record(step))==null||!status.equals(r.get("status").getAsString())){
            // 超时的时候把完整的 child_status 一起打出来：单独一条记录看不出协调器有没有报 controlError
            if(System.nanoTime()>until)fail("未达到 "+status+": "+r+"\nchild_status: "
                    +loop.controlChildren(json("{\"action\":\"child_status\",\"limit\":16}")).output);Thread.sleep(25);
        }return r;
    }
    private String parentRead(Path file)throws Exception{
        JsonObject a=new JsonObject();a.addProperty("path",file.toString());ToolResult result=runRoot("Read",a);assertTrue(result.output,result.ok);
        List<TaskState.Evidence> evidence=loop.session().taskState.evidence;return evidence.get(evidence.size()-1).id;
    }
    private ToolResult review(String step,String ref){
        JsonObject a=json("{\"action\":\"child_review\",\"attempt\":1,\"note\":\"实际读取产物并核对验收约定\"}");a.addProperty("stepId",step);a.addProperty("receiptIds",ref);return loop.controlChildren(a);
    }
    private FakeLlmClient writer(Path target){FakeLlmClient child=new FakeLlmClient();JsonObject a=new JsonObject();a.addProperty("path",target.toString());a.addProperty("content","done");
        child.addTurnWithTools(Collections.singletonList(call("Write",a)),null);child.addTurn("已完成分工，输出文件为 "+target);return child;}
    private void rootedFactory(java.util.function.Function<Path,FakeLlmClient> client){
        loop.setRootedRuntimeFactory((model,id,root)->{assertNull("子模型必须继承，不接受另选模型",model);Workspace w=new Workspace(root==null?workspace.workDir():root);
            ToolRegistry registry=new ToolRegistry();registry.register(new ReadTool(w));registry.register(new WriteTool(w));
            return new AgentRuntime(client.apply(Paths.get(w.workDir())),"same-model",1000000,.9,8192,0,registry,w,true);});   // 自动压缩点传原始值（0 = 留空），不传已代入默认的 150K
    }
    @Test public void startupIsLazyAndModelOverrideCannotCreateAQueue()throws Exception{
        Path root=tmp.newFolder("lazy").toPath();create(root);assertFalse(Files.exists(root.resolve(".minion/child-coordination")));
        JsonObject a=task("p","p.txt");a.addProperty("model","different");assertFalse(submit(a).ok);assertFalse(Files.exists(root.resolve(".minion/child-coordination")));
    }
    @Test public void actualWritesAndParentReadReceiptsGateDependencyRelease()throws Exception{
        Path root=tmp.newFolder("receipts").toPath();create(root);AtomicInteger number=new AtomicInteger();
        rootedFactory(r->writer(r.resolve(number.incrementAndGet()==1?"a.txt":"b.txt")));
        assertTrue(submit(task("a","a.txt")).ok);assertTrue(submit(task("b","b.txt","a")).ok);
        JsonObject a=await("a","returned_needs_review");assertEquals("queued",record("b").get("status").getAsString());
        assertEquals("done",new String(Files.readAllBytes(root.resolve("a.txt")),"UTF-8"));
        assertFalse(review("a","").ok);assertFalse(review("a",loop.session().taskState.evidence.get(0).id).ok);
        String ref=parentRead(root.resolve("a.txt"));ToolResult review=review("a",ref);assertTrue(review.output,review.ok);
        await("b","returned_needs_review");assertEquals(2,number.get());
        assertTrue(review("b",parentRead(root.resolve("b.txt"))).ok);
        assertEquals("same-model",loop.session().taskState.child(a.get("childId").getAsString()).model);
    }
    @Test public void scopedWorkerCannotWriteAnotherWorkersFile()throws Exception{
        Path root=tmp.newFolder("scope").toPath();create(root);
        rootedFactory(r->{FakeLlmClient child=writer(r.resolve("not-allowed.txt"));JsonObject good=new JsonObject();good.addProperty("path",r.resolve("allowed.txt").toString());good.addProperty("content","done");child.addTurnWithTools(Collections.singletonList(call("Write",good)),null);child.addTurn("只完成allowed范围");return child;});
        // The scripted terminal candidate after a rejected write is not proof; inspect the actual filesystem/transcript.
        assertTrue(submit(task("a","allowed.txt")).ok);JsonObject r=await("a","returned_needs_review");assertFalse(Files.exists(root.resolve("not-allowed.txt")));
        Path transcript=Paths.get(loop.session().taskState.child(r.get("childId").getAsString()).transcript);
        assertTrue(new String(Files.readAllBytes(transcript),"UTF-8").contains("未执行"));
    }
    @Test public void rootScopeCannotRewriteCoordinatorOrGitMetadata()throws Exception{
        Path root=tmp.newFolder("metadata").toPath();create(root);rootedFactory(r->writer(r.resolve(".minion/forged-record.txt")));
        assertTrue(submit(task("wide",".")).ok);JsonObject r=await("wide","failed");
        assertFalse(Files.exists(root.resolve(".minion/forged-record.txt")));
    }
    private FakeLlmClient waiting(CountDownLatch entered,CountDownLatch release){return new FakeLlmClient(){
        @Override public void streamChat(List<Message> messages,List<JsonObject> schemas,StreamHandler handler)throws LlmException{
            entered.countDown();try{release.await(20,TimeUnit.SECONDS);handler.onContent("仅返回观察结果");handler.onFinish("stop",new Usage(),null);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        }};}
    @Test public void cancellationReachesIndependentConnectionAndParentMutationWaits()throws Exception{
        Path root=tmp.newFolder("cancel").toPath();create(root);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);rootedFactory(r->waiting(entered,release));
        try{assertTrue(submit(task("a","a.txt")).ok);assertTrue(entered.await(3,TimeUnit.SECONDS));
            JsonObject write=json("{\"content\":\"must not run\"}");write.addProperty("path",root.resolve("root.txt").toString());ToolResult denied=runRoot("Write",write);assertFalse(denied.ok);assertFalse(Files.exists(root.resolve("root.txt")));
            // 办公室实测（2026-12-01）：被拦住时提示只让查/登记/等，没说可以取消；现在必须把出路写出来
            assertTrue(denied.output,denied.output.contains("child_cancel"));
            loop.interrupt();await("a","cancelled");
        }finally{release.countDown();}
    }
    @Test public void latestRevisionRetiresOldChildrenInsteadOfRevivingOldInstructions()throws Exception{
        Path root=tmp.newFolder("revision").toPath();create(root);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);rootedFactory(r->waiting(entered,release));
        try{assertTrue(submit(task("old","old.txt")).ok);assertTrue(entered.await(3,TimeUnit.SECONDS));
            TaskState state=loop.session().taskState;String id=state.id;state.addGuidance("改为只分析，不再生成旧文件");
            ToolResult current=loop.controlChildren(json("{\"action\":\"child_status\"}"));assertTrue(current.output,current.ok);
            assertEquals(id,state.id);assertTrue(state.childSnapshot().isEmpty());assertFalse(Files.exists(root.resolve("old.txt")));
            TaskState.Child old=state.children.get(0);state.begin("全新的另一个任务",true);state.recordEvidence(old.id,"Read",true,"late result",null,false);
            assertEquals(id,state.evidence.get(state.evidence.size()-1).taskId);
        }finally{release.countDown();}
    }
    @Test public void worktreeUsesActualIsolatedToolsAndRequiresJointValidation()throws Exception{
        Path root=FGitFixture.create();create(root);
        rootedFactory(r->{if(r.equals(root.toAbsolutePath()))return writer(r.resolve("b.txt"));FakeLlmClient child=new FakeLlmClient();JsonObject read=new JsonObject();read.addProperty("path",r.resolve("a.txt").toString());
            JsonObject write=read.deepCopy();write.addProperty("content","done");child.addTurnWithTools(Collections.singletonList(call("Read",read)),null);child.addTurnWithTools(Collections.singletonList(call("Write",write)),null);child.addTurn("a.txt已更新，等待主Agent合并验收");return child;});
        JsonObject request=task("code","a.txt");request.addProperty("requiresMerge",true);assertTrue(submit(request).ok);
        assertTrue(submit(task("after-code","b.txt","code")).ok);
        JsonObject returned=await("code","returned_needs_review");Path execution=Paths.get(returned.get("executionRoot").getAsString());
        assertNotEquals(root.toRealPath(),execution.toRealPath());assertEquals("base\n",new String(Files.readAllBytes(root.resolve("a.txt")),"UTF-8"));
        assertTrue(review("code",parentRead(execution.resolve("a.txt"))).ok);
        TaskState.Child child=loop.session().taskState.child(returned.get("childId").getAsString());
        com.minion.core.checkpoint.CheckpointStore checkpoints=new com.minion.core.checkpoint.CheckpointStore(root,root.resolve(".minion/checkpoints/test"));
        OutputMerge merge=new OutputMerge(workspace,checkpoints);OutputMerge.Plan plan=merge.inspect(child,"a.txt","a.txt");merge.apply(plan,loop.session().taskState);
        assertEquals("done",new String(Files.readAllBytes(root.resolve("a.txt")),"UTF-8"));assertEquals("reviewed",record("code").get("status").getAsString());
        assertEquals("merged_needs_validation",loop.session().taskState.child(child.id).status);
        String executable=System.getProperty("minion.validation.python","");Assume.assumeTrue(Files.isRegularFile(Paths.get(executable)));
        tools.register(new BuildTool(workspace,new PythonRuntime(executable)));JsonObject command=json("{\"action\":\"command\",\"timeoutSeconds\":30}");
        command.addProperty("command","\""+executable+"\" -c \"assert open('a.txt').read() == 'done'\"");ToolResult check=runRoot("Build",command);assertTrue(check.output,check.ok);
        String ref=loop.session().taskState.evidence.get(loop.session().taskState.evidence.size()-1).id;
        JsonObject validation=json("{\"action\":\"validate_merge\",\"validationKind\":\"command\",\"note\":\"实际Python断言检查合并后的文件内容，非单元测试\"}");validation.addProperty("childId",child.id);validation.addProperty("receiptIds",ref);
        ToolResult validated=tools.get("AgentControl").execute(validation);assertTrue(validated.output,validated.ok);assertEquals("validated",record("code").get("status").getAsString());
        await("after-code","returned_needs_review");assertEquals("done",new String(Files.readAllBytes(root.resolve("b.txt")),"UTF-8"));
    }
    /** 2026-12-02：worktree 子任务可以在自己的 worktree 里编译 / 测试自测；提交、联网仍被拒，主仓库与 worktree 的 HEAD 都不动 */
    @Test public void worktreeChildCanSelfCheckButCannotCommitOrReachTheNetwork()throws Exception{
        Path root=FGitFixture.create();create(root);String base=FGitFixture.git(root,"rev-parse","HEAD").trim();
        selfCheckFactory(r->{if(r.toAbsolutePath().normalize().equals(root.toAbsolutePath().normalize()))return writer(r.resolve("b.txt"));
            FakeLlmClient child=new FakeLlmClient();JsonObject read=new JsonObject();read.addProperty("path",r.resolve("a.txt").toString());
            JsonObject write=read.deepCopy();write.addProperty("content","done");
            child.addTurnWithTools(Collections.singletonList(call("Read",read)),null);
            child.addTurnWithTools(Collections.singletonList(call("Write",write)),null);
            child.addTurnWithTools(Collections.singletonList(call("Bash",json("{\"command\":\"git status --porcelain\"}"))),null);
            child.addTurnWithTools(Collections.singletonList(call("Bash",json("{\"command\":\"git commit -am child\"}"))),null);
            child.addTurnWithTools(Collections.singletonList(call("Bash",json("{\"command\":\"curl http://example.invalid/\"}"))),null);
            child.addTurnWithTools(Collections.singletonList(call("Bash",json("{\"command\":\"touch build-marker.txt\"}"))),null);
            child.addTurn("a.txt已更新并自测，等待主Agent合并验收");return child;});
        JsonObject request=task("code","a.txt");request.addProperty("requiresMerge",true);assertTrue(submit(request).ok);
        JsonObject returned=await("code","returned_needs_review");Path execution=Paths.get(returned.get("executionRoot").getAsString());
        assertTrue("自测命令真的在 worktree 里跑了",Files.exists(execution.resolve("build-marker.txt")));
        assertEquals("worktree 里没有提交",base,FGitFixture.git(execution,"rev-parse","HEAD").trim());
        assertEquals("主仓库 HEAD 不动",base,FGitFixture.git(root,"rev-parse","HEAD").trim());
        String transcript=new String(Files.readAllBytes(Paths.get(loop.session().taskState.child(returned.get("childId").getAsString()).transcript)),java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("git status 的真实输出进了记录",transcript.contains("M a.txt"));
        int refused=0;for(int at=transcript.indexOf("子Agent工具权限拒绝: Bash");at>=0;at=transcript.indexOf("子Agent工具权限拒绝: Bash",at+1))refused++;
        assertEquals("提交与联网各被拒一次",2,refused);
        assertFalse(Files.exists(root.resolve("build-marker.txt")));
    }
    /** 没有 worktree 的范围 worker 不放开命令：它的命令会落到主目录、超出登记范围 */
    @Test public void scopedWorkerWithoutWorktreeStillCannotRunCommands()throws Exception{
        Path root=tmp.newFolder("plain").toPath();create(root);
        selfCheckFactory(r->{FakeLlmClient child=new FakeLlmClient();JsonObject write=new JsonObject();write.addProperty("path",r.resolve("a.txt").toString());write.addProperty("content","done");
            child.addTurnWithTools(Collections.singletonList(call("Bash",json("{\"command\":\"touch escaped.txt\"}"))),null);
            child.addTurnWithTools(Collections.singletonList(call("Write",write)),null);
            child.addTurn("只完成a.txt范围");return child;});
        assertTrue(submit(task("plain","a.txt")).ok);JsonObject returned=await("plain","returned_needs_review");
        assertEquals("done",new String(Files.readAllBytes(root.resolve("a.txt")),"UTF-8"));
        assertFalse(Files.exists(root.resolve("escaped.txt")));
        String transcript=new String(Files.readAllBytes(Paths.get(loop.session().taskState.child(returned.get("childId").getAsString()).transcript)),java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(transcript.contains("子Agent工具权限拒绝: Bash"));
        assertTrue("提示仍是普通范围 worker 的说法，不提 worktree 自测",transcript.contains("只读模式禁止写入"));
    }
    /** 子 Agent 运行时多注册一个 Bash：工具在不在注册表里不是关键，能不能被调用由策略决定 */
    private void selfCheckFactory(java.util.function.Function<Path,FakeLlmClient> client){
        loop.setRootedRuntimeFactory((model,id,root)->{assertNull(model);Workspace w=new Workspace(root==null?workspace.workDir():root);
            ToolRegistry registry=new ToolRegistry();registry.register(new ReadTool(w));registry.register(new WriteTool(w));registry.register(new BashTool(w));
            return new AgentRuntime(client.apply(Paths.get(w.workDir())),"same-model",1000000,.9,8192,0,registry,w,true);});
    }
    @Test public void explicitRetryKeepsOldAttemptButOnlyCurrentChildBlocksCompletion()throws Exception{
        Path root=tmp.newFolder("retry").toPath();create(root);AtomicInteger attempts=new AtomicInteger();
        rootedFactory(r->{if(attempts.incrementAndGet()==1)throw new IllegalStateException("injected factory failure");return writer(r.resolve("a.txt"));});
        assertTrue(submit(task("a","a.txt")).ok);JsonObject old=await("a","failed");
        JsonObject retry=json("{\"action\":\"child_retry\",\"stepId\":\"a\",\"attempt\":1,\"note\":\"核对目录未写入，连接创建失败，可重新派发\"}");
        assertFalse(loop.controlChildren(retry).ok);retry.addProperty("sideEffectsChecked",true);assertTrue(loop.controlChildren(retry).ok);
        JsonObject current=await("a","returned_needs_review");assertEquals(2,current.get("attempt").getAsInt());assertNotEquals(old.get("childId"),current.get("childId"));
        assertEquals(2,loop.session().taskState.children.size());assertEquals(1,loop.session().taskState.childSnapshot().size());
        String id=parentRead(root.resolve("a.txt"));JsonObject review=json("{\"action\":\"child_review\",\"stepId\":\"a\",\"attempt\":2,\"note\":\"实际核对新尝试输出\"}");review.addProperty("receiptIds",id);assertTrue(loop.controlChildren(review).ok);
    }
    /** 状态同步拿的是加锁前的快照：子线程刚收尾（已返回）时，旧快照里的 running 不得把它拉回去——
     *  子线程收尾后会再读一次状态，被拉回去就会把自己判成失败（曾表现为本类用例偶发“未达到 returned_needs_review”） */
    @Test public void aStaleSnapshotCannotPullAFinishedChildBackToRunning()throws Exception{
        Path root=tmp.newFolder("stale-snapshot").toPath();create(root);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);rootedFactory(r->waiting(entered,release));
        try{
            assertTrue(submit(task("a","a.txt")).ok);assertTrue(entered.await(3,TimeUnit.SECONDS));
            TaskState state=loop.session().taskState;JsonObject running=record("a");
            assertEquals("running",running.get("status").getAsString());String childId=running.get("childId").getAsString();
            state.finishChild(childId,"子Agent已返回",true,null);   // 模拟子线程在这一瞬间收尾：协调记录还是 running
            assertEquals("returned_needs_review",state.child(childId).status);
            assertTrue(loop.controlChildren(json("{\"action\":\"child_status\",\"limit\":16}")).ok);   // 走 sync()
            assertEquals("旧快照不得把已返回拉回 running","returned_needs_review",state.child(childId).status);
        }finally{release.countDown();}
    }
    @Test public void restoredQueueDoesNotRunUntilExplicitRecoveryAndNeverReplaysAnUncertainWorker()throws Exception{
        Path root=tmp.newFolder("recovery").toPath();TaskState state=new TaskState();state.begin("只测试协调记录恢复",true);AtomicInteger executions=new AtomicInteger();
        ChildTaskCoordinator.Runner runner=(a,c)->{executions.incrementAndGet();Path proof=root.resolve("proof.txt");Files.write(proof,"proof".getBytes("UTF-8"));return ChildTaskCoordinator.Outcome.returned("返回","仅测试fixture",Collections.singletonList(proof.toString()));};
        ChildTaskHost first=new ChildTaskHost(root,"recovery-session",state,1,runner,()->{});first.coordinator().setCapacity(0);
        JsonObject assignment=json("{\"stepId\":\"one\",\"description\":\"读取测试资料\",\"acceptance\":\"记录证据\",\"scope\":[\".\"],\"dependsOn\":[],\"mode\":\"explore\",\"revision\":1}");assertTrue(first.submit(assignment).ok);
        ChildTaskCoordinator.Snapshot persisted=first.coordinator().snapshotCopy();first.close();
        ChildTaskCoordinator.Record uncertain=new Gson().fromJson(new Gson().toJson(persisted.records.get(0)),ChildTaskCoordinator.Record.class);
        uncertain.id=UUID.randomUUID().toString();uncertain.assignment.stepId="uncertain";uncertain.status="running";persisted.records.add(uncertain);
        Path journal=root.resolve(".minion/child-coordination/recovery-session").resolve(state.id+"-r1.json");Files.write(journal,new Gson().toJson(persisted).getBytes("UTF-8"));
        try(ChildTaskHost restored=new ChildTaskHost(root,"recovery-session",state,1,runner,()->{})){
            Thread.sleep(150);assertEquals(0,executions.get());assertTrue(restored.status(0,8).get("recoveryHold").getAsBoolean());
            assertTrue(restored.control(json("{\"action\":\"child_resume_queue\",\"note\":\"测试旧协调器已关闭，队列从未执行\"}")).ok);
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(executions.get()==0&&System.nanoTime()<end)Thread.sleep(20);assertEquals(1,executions.get());
            Thread.sleep(100);assertEquals(1,executions.get());assertEquals("interrupted_needs_review",restored.coordinator().record("uncertain").status);
        }
    }
    @Test public void parentWaitsWithoutModelPollingOrSpendingAnotherToolRound()throws Exception{
        Path root=tmp.newFolder("no-spin").toPath();create(root);CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);rootedFactory(r->waiting(entered,release));
        JsonObject assignment=task("one","one.txt");assignment.addProperty("mode","explore");parent.addTurnWithTools(Collections.singletonList(call("task",assignment)),null);loop.roundLimit=1;
        ExecutorService worker=Executors.newSingleThreadExecutor();try{
            Future<?> job=worker.submit(()->loop.runUserTurn("按当前要求继续处理",null,true));assertTrue(entered.await(3,TimeUnit.SECONDS));
            Thread.sleep(150);
            String stopped="";
            if(job.isDone())try{job.get();stopped="result=completed";}catch(Exception failed){stopped="error="+failed;}
            String state="phase="+loop.session().taskState.executionPhase()+" status="+loop.session().taskState.status
                    +" pause="+loop.session().taskState.pauseCode+" requests="+parent.requests.size()
                    +" children="+loop.controlChildren(json("{\"action\":\"child_status\"}")).output
                    +" stop="+loop.session().taskState.stopDecision+" "+stopped;
            assertFalse("等待子结果不应错误停止主任务: "+state,job.isDone());
            assertEquals(state,1,parent.requests.size());
            release.countDown();job.get(10,TimeUnit.SECONDS);assertEquals(1,parent.requests.size());assertEquals("paused_budget",loop.session().taskState.executionPhase());
        }finally{release.countDown();worker.shutdownNow();}
    }
    /** 2026-12-03：指令修订后旧子任务的回执不再从模型视野消失——退役旧协调时把已返回 / 已结束的记录压成一条控制通知排空进历史；
     *  没有可交代的记录（都还在排队 / 运行）就不发。 */
    @Test public void retiredCoordinationLeavesOldReceiptsInTheModelView()throws Exception{
        Path root=tmp.newFolder("retired").toPath();create(root);
        rootedFactory(r->writer(r.resolve("a.txt")));
        assertTrue(submit(task("a","a.txt")).ok);
        await("a","returned_needs_review");
        loop.session().taskState.addGuidance("补充：改成同时输出 b.txt");
        java.lang.reflect.Method retire=AgentLoop.class.getDeclaredMethod("retireOutdatedCoordination");retire.setAccessible(true);
        java.lang.reflect.Field field=AgentLoop.class.getDeclaredField("pendingControlNotices");field.setAccessible(true);
        @SuppressWarnings("unchecked") java.util.concurrent.ConcurrentLinkedQueue<Message> notices=(java.util.concurrent.ConcurrentLinkedQueue<Message>)field.get(loop);
        notices.clear();
        retire.invoke(loop);
        Message notice=null;for(Message m:notices)if(m.content!=null&&m.content.startsWith("[旧分工回执"))notice=m;
        assertNotNull("修订后旧回执要以控制通知进历史，实际: "+notices,notice);
        assertTrue(notice.content,notice.content.contains("a [returned_needs_review] attempt 1"));
        assertTrue(notice.content,notice.content.contains("不要重复做"));

        // 都在排队、没有结果：退役时不发空通知
        Path quiet=tmp.newFolder("retired-quiet").toPath();create(quiet);
        final java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        rootedFactory(r->{try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException ignored){}return writer(r.resolve("a.txt"));});
        assertTrue(submit(task("q","a.txt")).ok);
        loop.session().taskState.addGuidance("补充：再想想");
        notices.clear();retire.invoke(loop);
        for(Message m:notices)assertFalse("没有已结束记录不该发通知: "+m.content,m.content.startsWith("[旧分工回执"));
        release.countDown();
    }
}
