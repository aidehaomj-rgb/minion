package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class AgentRunBudgetWiringTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private static JsonObject json(String raw){return JsonParser.parseString(raw).getAsJsonObject();}

    private AgentLoop loop(FakeLlmClient llm) {
        Workspace ws=new Workspace(tmp.getRoot().toString());
        return new AgentLoop(llm,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,ws,Session.create(ws.workDir(),"parent"));
    }

    @Test public void requestBoundaryPausesBeforeAnotherModelCall()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        llm.addTurn("我先检查，再处理。");
        llm.addTurn("不应发送第二轮。"+AgentLoop.TASK_COMPLETE_MARKER);
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        Session session=Session.create(ws.workDir(),"test");
        AgentLoop loop=new AgentLoop(llm,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),
                        new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,ws,session);
        loop.runBudget=AgentRunBudget.of(0,0,1,0,0);
        try{
            loop.runUserTurn("继续检查");
            assertEquals("达到请求预算后不得再发模型请求",1,llm.requests.size());
            assertFalse(loop.lastTurnSucceeded());
            assertEquals("task_budget",session.taskState.pauseCode);
            assertEquals("paused_budget",session.taskState.executionPhase());
            assertNotNull(session.taskState.pauseReason);
        }finally{loop.shutdown();}
    }

    /** 上限 1：第 1 个子 Agent 必须真的跑完并正常返回，第 2 个才被拒绝；名额用完之后主 Agent 照常工作。
     *  2026-12-04 之前 tryStartChild 放行了它，SubAgentLoop 随后又用 children >= maxChildren 把它判成预算耗尽，
     *  主 Agent 下一轮也跟着以 task_budget 整轮暂停。只看计数的单元测试发现不了 */
    @Test public void withLimitOneTheFirstChildReallyRunsAndOnlyTheSecondIsRefused()throws Exception{
        FakeLlmClient parent=new FakeLlmClient(),child=new FakeLlmClient(); child.addTurn("子任务已完成");
        AgentLoop loop=loop(parent);
        loop.setAgentRuntimeFactory((name,id)->new AgentRuntime(child,name==null?"parent":name,60000,.8,new ToolRegistry(),loop.workspace(),true));
        loop.runBudget=AgentRunBudget.of(0,0,0,1,0);
        try{
            String first=loop.runSubAgent(json("{\"description\":\"唯一的一个\",\"mode\":\"explore\"}"));
            assertTrue(first,first.contains("已返回"));
            assertTrue("拿到名额的子 Agent 必须真的发过模型请求",child.requests.size()>=1);
            assertNull("上限内的子 Agent 跑完后不算预算耗尽",loop.runBudget.exhaustedReason());
            int requests=child.requests.size();
            String second=loop.runSubAgent(json("{\"description\":\"超出的那个\",\"mode\":\"explore\"}"));
            assertTrue(second,second.contains("子 Agent 数达到上限"));
            assertEquals("被拒绝的启动不该再发模型请求",requests,child.requests.size());
            assertEquals(1,loop.runBudget.children());

            parent.addTurn("收尾完成。"+AgentLoop.TASK_COMPLETE_MARKER);
            loop.runUserTurn("继续收尾");
            assertFalse("名额用完之后主 Agent 仍要能发模型请求",parent.requests.isEmpty());
            assertNotEquals("名额用完不是预算耗尽，主 Agent 不能整轮暂停","task_budget",String.valueOf(loop.session().taskState.pauseCode));
        }finally{loop.shutdown();}
    }

    @Test public void withLimitTwoBothChildrenRunAndOnlyTheThirdIsRefused()throws Exception{
        FakeLlmClient child=new FakeLlmClient(); child.addTurn("第一个完成"); child.addTurn("第二个完成");
        AgentLoop loop=loop(new FakeLlmClient());
        loop.setAgentRuntimeFactory((name,id)->new AgentRuntime(child,name==null?"parent":name,60000,.8,new ToolRegistry(),loop.workspace(),true));
        loop.runBudget=AgentRunBudget.of(0,0,0,2,0);
        try{
            assertTrue(loop.runSubAgent(json("{\"description\":\"一\",\"mode\":\"explore\"}")).contains("已返回"));
            String second=loop.runSubAgent(json("{\"description\":\"二\",\"mode\":\"explore\"}"));
            assertTrue("上限 2 时第 2 个也必须真的执行",second.contains("已返回"));
            assertTrue(loop.runSubAgent(json("{\"description\":\"三\",\"mode\":\"explore\"}")).contains("子 Agent 数达到上限"));
            assertEquals(2,loop.runBudget.children());
            assertNull(loop.runBudget.exhaustedReason());
        }finally{loop.shutdown();}
    }

    /** 文案要说清是哪个上限、当前计数、怎么调（Win7 内网适配开发文档 T2 验收：第 25 个被拒） */
    @Test public void theTwentyFifthChildIsRefusedWithLimitAndCountInTheMessage()throws Exception{
        FakeLlmClient child=new FakeLlmClient(); for(int i=0;i<24;i++)child.addTurn("子任务已完成");
        AgentLoop loop=loop(new FakeLlmClient());
        loop.setAgentRuntimeFactory((name,id)->new AgentRuntime(child,name==null?"parent":name,60000,.8,new ToolRegistry(),loop.workspace(),true));
        loop.runBudget=AgentRunBudget.of(0,0,0,24,0);
        try{
            for(int i=0;i<24;i++){
                String result=loop.runSubAgent(json("{\"description\":\"第 "+(i+1)+" 个\",\"mode\":\"explore\"}"));
                assertTrue(result,result.contains("已返回"));
            }
            int requests=child.requests.size();
            String refused=loop.runSubAgent(json("{\"description\":\"第 25 个\",\"mode\":\"explore\"}"));
            assertTrue(refused,refused.contains("子 Agent 数达到上限"));
            assertTrue("文案要说清是哪个上限、已启动多少、怎么调: "+refused,refused.contains("agent.run.maxChildren=24")
                    &&refused.contains("已启动 24 个")&&refused.contains("config.properties"));
            assertEquals("被拒绝的启动不该再发模型请求",requests,child.requests.size());
            assertEquals(24,loop.runBudget.children());
            assertNull("准入上限不等于预算耗尽",loop.runBudget.exhaustedReason());
        }finally{loop.shutdown();}
    }

    /** 上限 1 次手工重试：获准的那一次必须真的执行，第二次才被拒绝 */
    @Test public void approvedManualRetryReallyRuns()throws Exception{
        FakeLlmClient child=new FakeLlmClient(); child.addTurn("重试已完成");
        AgentLoop loop=loop(new FakeLlmClient());
        loop.setAgentRuntimeFactory((name,id)->new AgentRuntime(child,name==null?"parent":name,60000,.8,new ToolRegistry(),loop.workspace(),true));
        loop.runBudget=AgentRunBudget.of(0,0,0,0,1);
        loop.session().taskState.begin("主任务",false);
        TaskState.Child failed=loop.session().taskState.startChild("失败的分工");
        loop.session().taskState.configureChild(failed.id,"explore","Read",null,"old-record.json");
        try{
            String retried=loop.resumeSubAgent(failed.id,true);
            assertTrue(retried,retried.contains("已返回"));
            assertEquals(1,loop.runBudget.manualRetries());
            int requests=child.requests.size();
            String refused=loop.resumeSubAgent(failed.id,true);
            assertTrue(refused,refused.contains("手工重试数达到上限"));
            assertTrue("文案要说清是哪个上限、已用多少、怎么调: "+refused,refused.contains("agent.run.maxManualRetries=1")
                    &&refused.contains("已重试 1 次")&&refused.contains("config.properties"));
            assertEquals("被拒绝的重试不该再发模型请求",requests,child.requests.size());
        }finally{loop.shutdown();}
    }

    private static final long WALL_LIMIT_MILLIS=1500;
    private static final long USER_AWAY_MILLIS=2500;

    @Test public void timeSpentWaitingForAConfirmationDoesNotCountAgainstTheWallClock()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        com.minion.core.llm.ToolCall bash=new com.minion.core.llm.ToolCall();
        bash.id="dangerous";bash.name="Bash";bash.arguments="{\"command\":\"rm -rf build\"}";
        llm.stopKind="task";
        llm.addTurnWithTools(java.util.Collections.singletonList(bash),null);
        llm.addTurn("已处理。"+AgentLoop.TASK_COMPLETE_MARKER);
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        Config config=Config.load(tmp.getRoot().toPath());
        ToolRegistry registry=new ToolRegistry();
        registry.register(new com.minion.core.tools.BashTool(ws,null,config));
        final java.util.concurrent.atomic.AtomicInteger asks=new java.util.concurrent.atomic.AtomicInteger();
        ConfirmUi slowUser=new ConfirmUi(){
            @Override public Decision ask(String message){
                asks.incrementAndGet();
                try{Thread.sleep(USER_AWAY_MILLIS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                return Decision.APPROVE;
            }
        };
        Session session=Session.create(ws.workDir(),"test");
        AgentLoop loop=new AgentLoop(llm,registry,new SystemPromptBuilder(null),
                new ConfirmGate(config,slowUser),new AgentUi(){},null,ws,session);
        loop.runBudget=AgentRunBudget.of(0,WALL_LIMIT_MILLIS,0,0,0);
        try{
            loop.runUserTurn("清理 build 目录");
            assertEquals("用例前提：确认卡确实弹出并被批准",1,asks.get());
            assertNotEquals("等用户确认的时间不算运行时间，批准之后不能以 task_budget 暂停",
                    "task_budget",String.valueOf(session.taskState.pauseCode));
            assertTrue("批准之后主 Agent 要能接着发请求，实际请求次数="+llm.requests.size(),llm.requests.size()>=2);
        }finally{loop.shutdown();}
    }

    @Test public void timeSpentWaitingForAnAnswerDoesNotCountAgainstTheWallClock()throws Exception{
        final FakeLlmClient llm=new FakeLlmClient();
        com.minion.core.llm.ToolCall ask=new com.minion.core.llm.ToolCall();
        ask.id="q1";ask.name="AskUserQuestion";ask.arguments="{\"question\":\"用哪个目录？\"}";
        llm.stopKind="task";
        llm.addTurnWithTools(java.util.Collections.singletonList(ask),null);
        llm.addTurn("已处理。"+AgentLoop.TASK_COMPLETE_MARKER);
        final AgentLoop loop=loop(llm);
        final Session session=loop.session();
        loop.runBudget=AgentRunBudget.of(0,WALL_LIMIT_MILLIS,0,0,0);
        Thread answerer=new Thread(new Runnable(){
            @Override public void run(){
                long deadline=System.currentTimeMillis()+30000;
                while(loop.pendingAskUserId()==null&&System.currentTimeMillis()<deadline){
                    try{Thread.sleep(20);}catch(InterruptedException e){return;}
                }
                try{Thread.sleep(USER_AWAY_MILLIS);}catch(InterruptedException e){Thread.currentThread().interrupt();return;}
                loop.answerAskUser("用默认目录");
            }
        },"test-answerer");
        answerer.setDaemon(true);
        try{
            answerer.start();
            loop.runUserTurn("开始整理");
            assertTrue("用例前提：提问确实挂起并拿到了用户的回答: "+toolResultText(session,"AskUserQuestion"),
                    toolResultText(session,"AskUserQuestion").contains("用默认目录"));
            assertNotEquals("等用户回答的时间不算运行时间，回答之后不能以 task_budget 暂停",
                    "task_budget",String.valueOf(session.taskState.pauseCode));
            assertTrue("回答之后主 Agent 要能接着发请求，实际请求次数="+llm.requests.size(),llm.requests.size()>=2);
        }finally{answerer.interrupt();loop.shutdown();}
    }

    /** 2026-12-10 审计 P1 #26：根回合在跑的时候，子 Agent 等用户不暂停根任务的墙钟；回合之外（整个任务停在等用户上）照旧暂停。
     *  根回合的前后由 TurnDriver 打标记——这里从根回合里面的一个工具调用处看预算的状态 */
    @Test public void whileARootTurnIsRunningAChildsWaitDoesNotPauseTheWallClock()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        com.minion.core.llm.ToolCall probe=new com.minion.core.llm.ToolCall();
        probe.id="p1";probe.name="probe";probe.arguments="{}";
        llm.stopKind="task";
        llm.addTurnWithTools(java.util.Collections.singletonList(probe),null);
        llm.addTurn("看完了。"+AgentLoop.TASK_COMPLETE_MARKER);
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        final AgentRunBudget budget=AgentRunBudget.of(0,WALL_LIMIT_MILLIS*20,0,0,0);
        final java.util.List<String> seen=new java.util.ArrayList<String>();
        ToolRegistry registry=new ToolRegistry();
        registry.register(new com.minion.core.tools.Tool(){
            @Override public String name(){return "probe";}
            @Override public String description(){return "看一眼预算的状态";}
            @Override public JsonObject schema(){return new JsonObject();}
            @Override public com.minion.core.tools.ToolResult execute(JsonObject args){
                budget.childWait(true);
                try{seen.add("根回合里，子 Agent 在等用户：墙钟暂停="+budget.wallClockPaused());}
                finally{budget.childWait(false);}
                return com.minion.core.tools.ToolResult.success("ok");
            }
        });
        Session session=Session.create(ws.workDir(),"test");
        AgentLoop loop=new AgentLoop(llm,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,ws,session);
        loop.runBudget=budget;
        try{
            loop.runUserTurn("看一下");
            assertEquals(java.util.Collections.singletonList("根回合里，子 Agent 在等用户：墙钟暂停=false"),seen);
            budget.childWait(true);
            assertTrue("回合已经结束：整个任务停在等用户上，墙钟暂停",budget.wallClockPaused());
            budget.childWait(false);
            assertFalse(budget.wallClockPaused());
        }finally{loop.shutdown();}
    }

    private static String toolResultText(Session session,String toolName){
        for(com.minion.core.llm.Message message:session.messages)
            if(message.role==com.minion.core.llm.Message.Role.TOOL&&toolName.equals(message.name))
                return String.valueOf(message.content);
        return "(没有 "+toolName+" 工具结果)";
    }
}
