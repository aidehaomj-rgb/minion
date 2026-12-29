package com.minion.core.agent;

import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserFlow;
import com.minion.core.tools.browser.BrowserFlowStore;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** 2.4.45 C1：流程提示经 PromptAssembler 的真实召回进入请求；只读、不执行，开关关闭后提示词里不再出现。 */
public class ProcedureRecallPromptTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private int flowDirs;
    private static final String SECRET="fill password with hunter2 at https://portal.example.com/list?token=abc123";

    private AgentLoop loop(Path project,FakeLlmClient llm,BrowserFlowStore flows){
        Workspace ws=new Workspace(project.toString());
        AgentLoop loop=new AgentLoop(llm,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,ws,Session.create(ws.workDir(),"fake"));
        loop.promptAssembler.flowStore=flows;
        return loop;
    }
    private BrowserFlowStore flows(String name,String notes)throws Exception{
        BrowserFlow flow=new BrowserFlow();flow.id="portal-orders";flow.name=name;flow.site="portal";flow.notes=notes;
        flow.steps.add(new JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"https://portal.example.com/list?token=abc123\",\"note\":\""+SECRET+"\"}").getAsJsonObject());
        BrowserFlow.Input in=new BrowserFlow.Input();in.name="account";in.description="登录账号";flow.inputs.add(in);
        BrowserFlowStore store=new BrowserFlowStore(tmp.newFolder("flows"+(++flowDirs)).toPath());store.save(flow);return store;
    }
    private static int hintsIn(Message m){if(m.content==null)return 0;return m.content.split("\\[流程提示 ",-1).length-1;}
    private static int hints(FakeLlmClient client,int index){
        int count=0;for(Message message:client.requests.get(index).messages)if(message.content!=null)
            count+=message.content.split("\\[流程提示 ",-1).length-1;return count;
    }
    private static String content(FakeLlmClient client){
        StringBuilder out=new StringBuilder();
        for(Message message:client.requests.get(0).messages)if(message.content!=null)out.append(message.content).append('\n');
        return out.toString();
    }

    @Test public void hintReachesTheRequestWithoutStepsOrSecretsAndNothingIsExecuted()throws Exception{
        Path project=tmp.newFolder("project").toPath();BrowserFlowStore store=flows("订单导出","每月五号前导出");
        byte[] before=Files.readAllBytes(store.fileOf("portal-orders"));
        FakeLlmClient model=new FakeLlmClient();model.addTurn("收到");
        AgentLoop loop=loop(project,model,store);
        try{
            loop.runUserTurn("帮我在 portal 上把订单导出来");
            String request=content(model);
            assertTrue(request,request.contains("[流程提示 portal-orders / 订单导出 / 站点 portal / 更新 "));
            assertTrue(request,request.contains("] 可能已有流程 portal-orders；先 flow_get 核对，再决定是否 flow_run。"));
            assertTrue(request,request.contains("/ 依据 站点别名+流程名称+流程备注]"));
            for(String secret:new String[]{"hunter2","abc123","token","password","登录账号","account"})
                assertFalse(secret,request.contains(secret));
            // 之后的每个请求里提示也只出现一次
            for(int i=1;i<model.requests.size();i++)assertEquals(1,hints(model,i));
        }finally{loop.shutdown();}
        // 只读：流程文件一个字节都没变，也没有新建别的流程
        assertArrayEquals(before,Files.readAllBytes(store.fileOf("portal-orders")));assertEquals(1,store.list().size());
    }

    @Test public void unrelatedRequestsGetNoHintAndTheSwitchTurnsRecallOff()throws Exception{
        Path project=tmp.newFolder("project").toPath();
        FakeLlmClient poem=new FakeLlmClient();poem.addTurn("收到");
        AgentLoop unrelated=loop(project,poem,flows("订单导出",""));
        try{unrelated.runUserTurn("写一首关于春天的诗");assertFalse(content(poem).contains("流程提示"));}finally{unrelated.shutdown();}

        FakeLlmClient off=new FakeLlmClient();off.addTurn("收到");
        AgentLoop offLoop=loop(project,off,flows("订单导出",""));
        offLoop.confirmGate.config().set("memory.procedureRecall.enabled","false");assertFalse(offLoop.confirmGate.config().procedureRecallEnabled());
        try{
            offLoop.runUserTurn("帮我在 portal 上把订单导出来");
            String request=content(off);
            assertFalse(request,request.contains("流程提示"));assertFalse(request,request.contains("flow_get 核对，再决定是否 flow_run"));
        }finally{offLoop.shutdown();}

        FakeLlmClient empty=new FakeLlmClient();empty.addTurn("收到");
        AgentLoop none=loop(project,empty,new BrowserFlowStore(tmp.newFolder("no-flows").toPath()));
        try{none.runUserTurn("帮我在 portal 上把订单导出来");assertFalse(content(empty).contains("流程提示"));}finally{none.shutdown();}
    }

    @Test public void anUpdatedFlowIsHintedOnceWithItsNewUpdateTime()throws Exception{
        Path project=tmp.newFolder("project").toPath();BrowserFlowStore store=flows("订单导出","");
        Thread.sleep(1100);
        BrowserFlow flow=store.get("portal-orders");flow.name="订单导出（含本月）";store.save(flow);
        flow=store.get("portal-orders");
        List<String> lines=new ArrayList<String>();
        FakeLlmClient model=new FakeLlmClient();model.addTurn("收到");
        AgentLoop loop=loop(project,model,store);
        try{
            loop.runUserTurn("把 portal 的订单导出，订单导出范围是本月，订单导出后告诉我");
            for(String line:content(model).split("\n"))if(line.contains("[流程提示 "))lines.add(line);
            assertEquals(1,lines.size());
            assertTrue(lines.get(0),lines.get(0).startsWith("[流程提示 portal-orders / 订单导出（含本月） / 站点 portal / 更新 "+flow.updatedAt+" / "));
        }finally{loop.shutdown();}
    }
}
