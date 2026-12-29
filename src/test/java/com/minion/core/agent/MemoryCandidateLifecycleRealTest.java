package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.context.MemoryTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 2.4.45 C2：真实回合结束时的候选生命周期——未核验不进提示词，核验后可召回，忘记后不可见。 */
public class MemoryCandidateLifecycleRealTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final String CORRECTION="报告格式不对，请改成先写结论再列证据";

    private AgentLoop loop(Path project,FakeLlmClient llm){
        Workspace ws=new Workspace(project.toString());
        return new AgentLoop(llm,new ToolRegistry(),new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi(){},null,ws,Session.create(ws.workDir(),"fake"));
    }
    private static FakeLlmClient reply(){
        FakeLlmClient model=new FakeLlmClient();model.addTurn("收到");model.stopStatuses.add("completed");return model;
    }
    private static String firstRequest(FakeLlmClient model){
        StringBuilder out=new StringBuilder();
        for(Message message:model.requests.get(0).messages)if(message.content!=null)out.append(message.content).append('\n');
        return out.toString();
    }
    private static JsonObject slashMemoryStatus()throws Exception{
        // /memory 斜杠命令的参数由 CommandDispatcher.memoryArgs 生成，这里走同一个函数
        Method args=Class.forName("com.minion.gui.command.CommandDispatcher").getDeclaredMethod("memoryArgs",String[].class);
        args.setAccessible(true);
        return (JsonObject)args.invoke(null,(Object)new String[]{"/memory","status"});
    }

    @Test public void aTurnEndCandidateStaysOutOfThePromptUntilVerifiedAndDisappearsWhenForgotten()throws Exception{
        Path project=tmp.newFolder("project").toPath();
        FakeLlmClient turn=reply();
        AgentLoop loop=loop(project,turn);
        try{loop.runUserTurn(CORRECTION);}finally{loop.shutdown();}
        // 候选提取不调用模型：这一回合只有那一次正常请求
        assertEquals(1,turn.requests.size());
        ProjectMemoryStore memory=new ProjectMemoryStore(project);
        assertEquals(1,memory.list().size());
        ProjectMemoryStore.Entry candidate=memory.list().get(0);
        assertFalse(candidate.verified);assertTrue(candidate.candidate);
        assertEquals("feedback",candidate.type);assertTrue(memory.search("先写结论",5).isEmpty());
        assertFalse("没有常驻索引",Files.exists(project.resolve(".minion/memory/MEMORY.md")));

        FakeLlmClient beforeVerify=reply();
        AgentLoop unverified=loop(project,beforeVerify);
        try{unverified.runUserTurn("报告应该怎么写");}finally{unverified.shutdown();}
        assertFalse(firstRequest(beforeVerify),firstRequest(beforeVerify).contains("先写结论再列证据"));
        assertEquals(1,memory.list().size());

        memory.setVerified(candidate.id,true);
        assertTrue(memory.read(candidate.id).verified);
        FakeLlmClient afterVerify=reply();
        AgentLoop verified=loop(project,afterVerify);
        try{verified.runUserTurn("报告应该怎么写");}finally{verified.shutdown();}
        assertTrue(firstRequest(afterVerify),firstRequest(afterVerify).contains("先写结论再列证据"));

        memory.forget(candidate.id);
        assertTrue(memory.list().isEmpty());assertTrue(memory.search("先写结论",5).isEmpty());
        FakeLlmClient afterForget=reply();
        AgentLoop forgotten=loop(project,afterForget);
        try{forgotten.runUserTurn("报告应该怎么写");}finally{forgotten.shutdown();}
        assertFalse(firstRequest(afterForget),firstRequest(afterForget).contains("先写结论再列证据"));
    }

    @Test public void aProjectThatTurnedExtractionOffGetsNoCandidateAndTheOffFileStays()throws Exception{
        Path project=tmp.newFolder("off").toPath();
        new ProjectMemoryStore(project).setAutoExtractEnabled(false);
        Path flag=project.resolve(".minion/memory/auto-extract.enabled");
        FakeLlmClient turn=reply();
        AgentLoop loop=loop(project,turn);
        try{loop.runUserTurn(CORRECTION);loop.runUserTurn("以后都先核对文件再修改");}finally{loop.shutdown();}
        ProjectMemoryStore memory=new ProjectMemoryStore(project);
        assertTrue(memory.list().isEmpty());assertFalse(memory.autoExtractEnabled());
        assertEquals("off",new String(Files.readAllBytes(flag),StandardCharsets.UTF_8).trim());
        // 没有开关文件的项目照常提取
        Path fresh=tmp.newFolder("fresh").toPath();
        AgentLoop on=loop(fresh,reply());
        try{on.runUserTurn(CORRECTION);}finally{on.shutdown();}
        assertEquals(1,new ProjectMemoryStore(fresh).list().size());
    }

    @Test public void slashMemoryStatusReportsTheRealCounts()throws Exception{
        Path project=tmp.newFolder("status").toPath();
        AgentLoop loop=loop(project,reply());
        try{loop.runUserTurn(CORRECTION);}finally{loop.shutdown();}
        Workspace ws=new Workspace(project.toString());
        Session session=Session.create(ws.workDir(),"fake");
        MemoryTool tool=new MemoryTool(ws,null,null,session.id,session,null);
        String status=tool.execute(slashMemoryStatus()).output;
        assertTrue(status,status.contains("\n待核验候选: 1 条\n已核验: 0 条\n"));
        assertTrue(status,status.contains("\n召回禁用原因: 无"));
        assertTrue(status,status.contains("项目自动候选提取: 开启（仅待核验）"));
    }
}
