package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

public class ChildContinueTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private AgentLoop loop(FakeLlmClient child){
        Workspace workspace=new Workspace(tmp.getRoot().getPath());
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,workspace,Session.create(workspace.workDir(),"test-model"));
        loop.session().taskState.begin("主任务",false);
        loop.setAgentRuntimeFactory((model,id)->new AgentRuntime(child,"test-model",60000,.8,new ToolRegistry(),workspace,true));
        return loop;
    }
    private static JsonObject json(String raw){return JsonParser.parseString(raw).getAsJsonObject();}
    private static JsonObject continueCall(String id,String note){
        JsonObject args=json("{\"action\":\"child_continue\",\"childId\":\""+id+"\",\"note\":\""+note+"\"}");return args;
    }

    @Test public void returnedChildContinuesTheSameTranscriptWithoutUsingManualRetry()throws Exception{
        FakeLlmClient childModel=new FakeLlmClient();childModel.addTurn("第一版结论");childModel.addTurn("补充后的结论");
        AgentLoop loop=loop(childModel);
        loop.runBudget=AgentRunBudget.of(0,0,0,10,10);
        try{
            String first=loop.runSubAgent(json("{\"description\":\"只读调查\",\"mode\":\"explore\"}"));
            assertTrue(first,first.contains("已返回"));
            TaskState.Child child=loop.session().taskState.childSnapshot().get(0);
            String transcript=child.transcript;long retries=loop.runBudget.manualRetries();
            ToolResult continued=loop.controlChildren(continueCall(child.id,"再补充两条风险"));
            assertTrue(continued.output,continued.ok);
            assertEquals("必须复用同一个childId",1,loop.session().taskState.childSnapshot().size());
            assertEquals(child.id,loop.session().taskState.childSnapshot().get(0).id);
            assertEquals("必须复用原转录",transcript,child.transcript);
            assertEquals("continue不是手工重试",retries,loop.runBudget.manualRetries());
            assertEquals("每次继续仍受子Agent准入计数约束",2L,loop.runBudget.children());
            assertEquals(2,childModel.requests.size());
            boolean delivered=false;
            for(Message message:childModel.requests.get(1).messages)
                if(message.content!=null&&message.content.contains("再补充两条风险"))delivered=true;
            assertTrue("补充必须在续跑请求前送达",delivered);
            String stored=new String(Files.readAllBytes(Paths.get(transcript)),StandardCharsets.UTF_8);
            assertTrue(stored,stored.contains("第一版结论")&&stored.contains("补充后的结论"));
            assertTrue("继续次数需要持久化",new Gson().toJson(loop.session().taskState.child(child.id)).contains("\"continuations\":1"));
        }finally{loop.shutdown();}
    }

    @Test public void invalidContinuationNeverStartsAnotherRequest()throws Exception{
        FakeLlmClient childModel=new FakeLlmClient();childModel.addTurn("第一版结论");childModel.addTurn("不应调用");
        AgentLoop loop=loop(childModel);
        try{
            loop.runSubAgent(json("{\"description\":\"只读调查\",\"mode\":\"explore\"}"));
            TaskState.Child child=loop.session().taskState.childSnapshot().get(0);int requests=childModel.requests.size();
            assertFalse(loop.controlChildren(continueCall(child.id,"")).ok);
            loop.session().taskState.finishChild(child.id,"失败",false,child.transcript);
            assertFalse(loop.controlChildren(continueCall(child.id,"失败不能continue")).ok);
            loop.session().taskState.coordinateChild(child.id,"step-1");
            loop.session().taskState.setChildStatus(child.id,"returned_needs_review");
            assertFalse(loop.controlChildren(continueCall(child.id,"协调记录不能绕过attempt")).ok);
            assertEquals(requests,childModel.requests.size());
            assertEquals(0,loop.runBudget.manualRetries());
        }finally{loop.shutdown();}
    }
}
