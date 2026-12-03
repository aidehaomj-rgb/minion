package com.minion.core.agent;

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
}
