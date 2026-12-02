package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 子 Agent 并行执行的健壮性（2026-12-02，对照 Claude Code / ZCode / Codex / OpenCode 的五路审查后修复）：
 *  取消与超时要说清原因、压缩期间被取消不再多发一轮请求、续接到限按部分结果交回、断流续接、
 *  连续被拒提前结束、worktree 子任务的 Bash 不能带着主目录路径、取消不作废已返回结果、放弃级联到被连带取消的下游。 */
public class SubAgentRobustnessTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static ConfirmGate gate(java.nio.file.Path dir,ConfirmUi ui){return new ConfirmGate(Config.load(dir),ui);}

    /** 中断原因进入回执：主 Agent 能分清“到时限了”还是“被取消了”（ZCode / Codex 都区分这两种终态） */
    @Test public void interruptReasonIsReportedInsteadOfAGenericInterrupted()throws Exception{
        FakeLlmClient slow=new FakeLlmClient(){
            @Override public void streamChat(List<Message> messages,List<JsonObject> tools,StreamHandler handler)throws LlmException{
                try{Thread.sleep(5000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new LlmException(LlmException.Type.TIMEOUT,"interrupted",false);}
            }
        };
        SubAgentLoop sub=new SubAgentLoop("系统","长任务",tmp.getRoot().toString(),slow,new ToolRegistry(),
                gate(tmp.getRoot().toPath(),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        final String[] result=new String[1];
        Thread runner=new Thread(()->result[0]=sub.run());runner.start();
        Thread.sleep(200);sub.interrupt("子 agent 执行超时，未完成");runner.join(5000);
        assertFalse(runner.isAlive());assertTrue(result[0],result[0].contains("执行超时"));
    }

    /** 轮首压缩期间被取消：压缩那次请求已被取消，之后不能再发新的模型请求（以前会再完整跑一轮才退出） */
    @Test public void cancelDuringCompactionSendsNoFurtherModelRequest()throws Exception{
        CountDownLatch inCompress=new CountDownLatch(1),release=new CountDownLatch(1);
        FakeLlmClient llm=new FakeLlmClient(){
            @Override public String completeChat(List<Message> messages,String systemPrompt)throws LlmException{
                if(systemPrompt.startsWith(StopGate.SYSTEM))return super.completeChat(messages,systemPrompt);
                inCompress.countDown();
                try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                throw new LlmException(LlmException.Type.TIMEOUT,"cancelled",false);   // llm.cancel() 之后压缩请求的结局
            }
        };
        StringBuilder assignment=new StringBuilder("任务");
        for(int i=0;i<3000;i++)assignment.append('长');
        SubAgentLoop sub=new SubAgentLoop("系统",assignment.toString(),tmp.getRoot().toString(),llm,new ToolRegistry(),
                gate(tmp.getRoot().toPath(),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        sub.setContextWindow(1200,0.5);
        final String[] result=new String[1];
        Thread runner=new Thread(()->result[0]=sub.run());runner.start();
        assertTrue("应进入轮首压缩",inCompress.await(5,TimeUnit.SECONDS));
        sub.interrupt("用户停止");release.countDown();runner.join(5000);
        assertFalse(runner.isAlive());
        assertEquals("压缩被取消后不得再发模型请求",0,llm.requests.size());
        assertTrue(result[0],result[0].contains("用户停止"));
    }

    /** 连续 12 次长度续接到限：按可识别的部分结果交回（含第 13 段），不再把已产出的内容标成“失败/中断” */
    @Test public void lengthContinuationCapReturnsTheProducedTextAsAResultNeedingReview()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        for(int i=1;i<=13;i++)llm.addTurnLength(null,"第"+i+"段正文",null);
        llm.addTurn("不该被请求到");
        SubAgentLoop sub=new SubAgentLoop("系统","写长文",tmp.getRoot().toString(),llm,new ToolRegistry(),
                gate(tmp.getRoot().toPath(),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        String result=sub.run();
        assertTrue(result,result.contains("output_limit")&&result.contains("第13段正文"));
        assertTrue("已产出的内容按“已返回待复核”登记，主 Agent 核对后接手",sub.succeeded());
        assertEquals(13,llm.requests.size());
    }

    /** 流在首个增量之后断开（finish=incomplete）且有半截正文：续接，而不是把半截回答当最终回答 */
    @Test public void incompleteStreamWithTextContinuesInsteadOfFinishing()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        llm.addTurnWithFinish(null,"半截正文","incomplete");
        llm.addTurn("半截正文，补完的整句");
        SubAgentLoop sub=new SubAgentLoop("系统","回答问题",tmp.getRoot().toString(),llm,new ToolRegistry(),
                gate(tmp.getRoot().toPath(),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        String result=sub.run();
        assertEquals("断流后应续接一次",2,llm.requests.size());
        assertTrue(result,result.contains("补完的整句"));assertTrue(sub.succeeded());
    }

    /** 非交互下连续 3 次被权限/策略拒绝：子 Agent 明确结束并把原因交回主 Agent，而不是撞墙到轮数用尽 */
    @Test public void threeConsecutiveRefusalsEndTheChildWithTheReason()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        ToolRegistry registry=new ToolRegistry();registry.register(new com.minion.core.tools.Tool(){
            public String name(){return "risky";}
            public String description(){return "always asks";}
            public JsonObject schema(){return new JsonObject();}
            public boolean isHighRisk(JsonObject args){return true;}
            public ToolResult execute(JsonObject args){return ToolResult.success("should not run");}
        });
        for(int i=0;i<6;i++){
            com.minion.core.llm.ToolCall call=new com.minion.core.llm.ToolCall();call.id="r"+i;call.name="risky";call.arguments="{}";
            llm.addTurnWithTools(Collections.singletonList(call),null);
        }
        SubAgentLoop sub=new SubAgentLoop("系统","需要授权的任务",tmp.getRoot().toString(),llm,registry,
                gate(tmp.getRoot().toPath(),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        String result=ConfirmGate.nonInteractiveWithin(null,sub::run);
        assertTrue(result,result.contains("被权限/策略拒绝")&&result.contains("risky"));
        assertEquals("第 3 次被拒就结束，不发第 4 次请求",3,llm.requests.size());
        assertFalse(sub.succeeded());
    }

    /** worktree 子任务的 Bash：命令里带着“回到主目录”的路径就不放行；worktree 内的相对路径照常 */
    @Test public void worktreeBashCannotCarryPathsBackIntoTheMainDirectory()throws Exception{
        Path main=tmp.newFolder("proj").toPath(),worktree=main.resolve(".minion/git-worktrees/child-1");
        String w=worktree.toString().replace('\\','/'),m=main.toString().replace('\\','/');
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory("cd ../../.. && mvn -q clean package",w,m));
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory("sed -i 's/a/b/' \""+m+"/src/Main.java\"",w,m));
        assertTrue(WorktreeCommandPolicy.touchesMainDirectory("echo x > \""+m+"/out.txt\"",w,m));
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("mvn -q test",w,m));
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("git status",w,m));
        assertFalse(WorktreeCommandPolicy.touchesMainDirectory("echo > ../../../../../elsewhere.txt",w,m));
        JsonObject args=(JsonObject)JsonParser.parseString("{\"command\":\"cd ../../.. && mvn -q clean package\"}");
        assertFalse(WorktreeCommandPolicy.permits("Bash",args,w,m));
        assertTrue(WorktreeCommandPolicy.permits("Bash",(JsonObject)JsonParser.parseString("{\"command\":\"mvn -q test\"}"),w,m));
    }

    /** 只读 / 隔离子任务：带导出路径的“只读”动作只能在隔离目录里写；explore 直接拒 */
    @Test public void exportPathMustStayInsideTheIsolatedDirectory()throws Exception{
        Path isolated=tmp.newFolder("isolated").toPath();
        JsonObject args=(JsonObject)JsonParser.parseString("{\"action\":\"gd_view\",\"path\":\"x.gd\",\"exportPath\":\""+isolated.toString().replace('\\','/')+"/out.txt\"}");
        assertFalse(new AgentToolPolicy(true,"").permits("Document",args));
        assertTrue(new AgentToolPolicy(false,"",isolated.toString()).permits("Document",args));
        JsonObject outside=(JsonObject)JsonParser.parseString("{\"action\":\"gd_view\",\"path\":\"x.gd\",\"exportPath\":\""+tmp.getRoot().toString().replace('\\','/')+"/out.txt\"}");
        assertFalse(new AgentToolPolicy(false,"",isolated.toString()).permits("Document",outside));
    }

    /** 用户停止 / 取消全部：已返回待复核的结果不作废，仍可 child_review；放弃一条失败记录时，被它连带取消的下游一并视为放弃 */
    @Test public void cancelAllKeepsReturnedResultsAndDismissCascadesToDependencyCancelledRecords()throws Exception{
        Path root=tmp.newFolder("cancel-all").toPath();
        TaskState state=new TaskState();state.begin("并行任务",true);
        CountDownLatch slowEntered=new CountDownLatch(1),release=new CountDownLatch(1);
        ChildTaskCoordinator.Runner runner=(assignment,cancel)->{
            if("slow".equals(assignment.stepId)){
                slowEntered.countDown();
                while(release.getCount()>0)try{release.await();}catch(InterruptedException ignored){}
                return ChildTaskCoordinator.Outcome.failed("用户停止");
            }
            if("boom".equals(assignment.stepId))return ChildTaskCoordinator.Outcome.failed("模型 401");
            Path proof=root.resolve(assignment.stepId+".txt");
            Files.write(proof,assignment.stepId.getBytes(StandardCharsets.UTF_8));
            return ChildTaskCoordinator.Outcome.returned("done","verified",Collections.singletonList(proof.toString()));
        };
        try(ChildTaskHost host=new ChildTaskHost(root,"cancel-session",state,3,runner,()->{})){
            assertTrue(host.submit(assignment("fast",state.revision())).ok);
            assertTrue(host.submit(assignment("slow",state.revision())).ok);
            assertTrue(host.submit(assignment("boom",state.revision())).ok);
            JsonObject downstream=assignment("after-boom",state.revision());
            downstream.add("dependsOn",JsonParser.parseString("[\"boom\"]").getAsJsonArray());
            assertTrue(host.submit(downstream).ok);
            assertTrue(slowEntered.await(3,TimeUnit.SECONDS));
            awaitStatus(host,"fast","returned_needs_review");awaitStatus(host,"after-boom","cancelled");
            host.cancelAll("用户停止主任务");
            assertEquals("已返回的结果不因取消全部而作废","returned_needs_review",record(host.status(0,8),"fast").get("status").getAsString());
            assertEquals("cancelled",record(host.status(0,8),"slow").get("status").getAsString());
            assertTrue(host.blocking()!=null);
            ToolResult dismissed=host.control(control("child_dismiss","boom","放弃 401 的那一步"));
            assertTrue(dismissed.output,dismissed.ok);
            assertTrue("连带取消的下游一并放弃",record(host.status(0,8),"after-boom").get("error").getAsString().startsWith("主Agent放弃"));
            String pending=host.blocking();
            assertNotNull("已返回待复核的 fast 仍需处理",pending);
            assertTrue(pending,pending.contains("fast")&&!pending.contains("boom")&&!pending.contains("after-boom")&&!pending.contains("slow"));
            try{host.control(control("child_cancel","boom","再取消一次"));fail("对已终态记录的 child_cancel 应明确报错，而不是返回成功");}
            catch(java.io.IOException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("已是终态"));}
        }finally{release.countDown();}
    }

    private static JsonObject control(String action,String step,String note){
        JsonObject args=new JsonObject();args.addProperty("action",action);args.addProperty("stepId",step);args.addProperty("attempt",1);args.addProperty("note",note);
        if("child_dismiss".equals(action)||"child_retry".equals(action))args.addProperty("sideEffectsChecked",true);return args;
    }
    private static JsonObject assignment(String step,long revision){
        JsonObject args=new JsonObject();args.addProperty("stepId",step);args.addProperty("description",step);
        args.addProperty("acceptance","file exists");args.addProperty("mode","explore");
        args.add("scope",JsonParser.parseString("[\".\"]").getAsJsonArray());
        args.add("dependsOn",JsonParser.parseString("[]").getAsJsonArray());
        args.addProperty("revision",revision);return args;
    }
    private static JsonObject record(JsonObject status,String step){
        for(com.google.gson.JsonElement item:status.getAsJsonArray("records")){
            JsonObject record=item.getAsJsonObject();
            if(step.equals(record.get("stepId").getAsString()))return record;
        }
        throw new AssertionError("no record for "+step+": "+status);
    }
    private static void awaitStatus(ChildTaskHost host,String step,String status)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(System.nanoTime()<end){
            if(status.equals(record(host.status(0,8),step).get("status").getAsString()))return;
            Thread.sleep(20);
        }
        throw new AssertionError(step+" did not reach "+status+": "+host.status(0,8));
    }
}
