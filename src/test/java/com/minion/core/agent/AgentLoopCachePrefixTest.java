package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class AgentLoopCachePrefixTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    @Test public void dynamicTaskStateStaysAfterStableHistoryPrefix()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        ToolRegistry tools=new ToolRegistry();tools.register(new com.minion.core.tools.example.ExampleTool());
        AgentLoop loop=new AgentLoop(llm,tools,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),
                        new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,
                ws,Session.create(ws.workDir(),"model"));
        ToolCall one=new ToolCall();one.id="a";one.name="example";one.arguments="{\"text\":\"one\"}";
        ToolCall two=new ToolCall();two.id="b";two.name="example";two.arguments="{\"text\":\"two\"}";
        llm.addTurnWithTools(Collections.singletonList(one),null);
        llm.addTurnWithTools(Collections.singletonList(two),null);
        llm.addTurn("核对完成。"+AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("核对两个分块");
        assertTrue(llm.requests.size()>=3);
        assertEquals(llm.requests.get(0).messages.get(0).content,llm.requests.get(1).messages.get(0).content);
        assertEquals(llm.requests.get(0).messages.get(1).content,llm.requests.get(1).messages.get(1).content);
        assertFalse(llm.requests.get(0).messages.get(0).content.contains("当前任务快照"));
        loop.shutdown();
    }

    @Test public void toolTailCarriesRequestControlWithoutRewritingAssistantCall()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        ToolRegistry tools=new ToolRegistry();tools.register(new com.minion.core.tools.example.ExampleTool());
        AgentLoop loop=new AgentLoop(llm,tools,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),
                        new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,
                ws,Session.create(ws.workDir(),"model"));
        ToolCall one=new ToolCall();one.id="a";one.name="example";one.arguments="{\"text\":\"one\"}";
        llm.addTurnWithTools(Collections.singletonList(one),null);
        llm.addTurn("核对完成。"+AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("核对");
        java.util.List<Message> second=llm.requests.get(1).messages;
        Message tail=second.get(second.size()-1);
        assertEquals(Message.Role.TOOL,tail.role);
        assertTrue(tail.content.contains("<minion_context>"));
        Message invocation=second.get(second.size()-2);
        assertEquals(Message.Role.ASSISTANT,invocation.role);
        assertNull("请求控制不得改写 assistant(tool_calls)",invocation.content);
        loop.shutdown();
    }

    @Test public void editDiagnosticsRideTheNextToolRequestInsteadOfBecomingAUserMessage()throws Exception{
        FakeLlmClient llm=new FakeLlmClient();
        java.nio.file.Path source=tmp.getRoot().toPath().resolve("Broken.java");
        java.nio.file.Files.write(source,"class Broken {\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Workspace ws=new Workspace(tmp.getRoot().getPath());
        ToolRegistry tools=new ToolRegistry();
        tools.register(new com.minion.core.tools.Tool(){
            public String name(){return "Write";}
            public String description(){return "write fixture";}
            public JsonObject schema(){return new JsonObject();}
            public boolean isHighRisk(JsonObject args){return false;}
            public com.minion.core.tools.ToolResult execute(JsonObject args){
                return com.minion.core.tools.ToolResult.success("written");
            }
        });
        AgentLoop loop=new AgentLoop(llm,tools,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),
                        new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,
                ws,Session.create(ws.workDir(),"model"));
        ToolCall write=new ToolCall();write.id="w";write.name="Write";
        write.arguments="{\"path\":\""+source.toString().replace("\\","\\\\")+"\",\"content\":\"class Broken {\"}";
        llm.addTurnWithTools(Collections.singletonList(write),null);
        llm.addTurn("修复完成。"+AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("修复 Java 文件");
        List<Message> second=llm.requests.get(1).messages;
        Message tail=second.get(second.size()-1);
        assertEquals(Message.Role.TOOL,tail.role);
        assertTrue("诊断应附在下一轮 TOOL 请求副本",tail.content.contains("[编辑后自动诊断"));
        assertFalse("诊断不得写成会话 USER 消息",
                loop.messages().stream().anyMatch(m->m.role==Message.Role.USER
                        &&m.content!=null&&m.content.contains("[编辑后自动诊断")));
        loop.shutdown();
    }
}
