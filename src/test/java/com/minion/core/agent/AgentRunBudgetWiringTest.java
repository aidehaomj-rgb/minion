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
}
