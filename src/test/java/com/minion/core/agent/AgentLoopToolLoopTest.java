package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.util.Collections;
import static org.junit.Assert.*;

public class AgentLoopToolLoopTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    static final class SameRead implements Tool {
        public String name(){return "Read";}public String description(){return "test";}public JsonObject schema(){return new JsonObject();}
        public boolean isReadOnly(JsonObject args){return true;}public ToolResult execute(JsonObject args){return ToolResult.success("same");}
    }
    @Test public void repeatedReadWarnsOnceThenStopsWithToolLoop() throws Exception {
        ToolRegistry registry=new ToolRegistry();registry.register(new SameRead());FakeLlmClient model=new FakeLlmClient();
        for(int i=0;i<5;i++){ToolCall call=new ToolCall();call.id="r"+i;call.name="Read";call.arguments="{\"path\":\"a.txt\"}";
            model.addTurnWithTools(Collections.singletonList(call),null);}
        AgentLoop loop=new AgentLoop(model,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,
                new Workspace(tmp.getRoot().toString()),Session.create(tmp.getRoot().toString(),"fake"));
        try {
            loop.runUserTurn("反复读取这个文件");
            assertNotNull(loop.terminalDecision());assertEquals("tool_loop",loop.terminalDecision().exitCode);
            assertEquals(TerminalDecision.PAUSED_NO_PROGRESS,loop.terminalDecision().terminalState);
            long corrections=0;for(com.minion.core.llm.Message m:loop.session().messages)
                if(m.content!=null&&m.content.contains("工具循环纠偏"))corrections++;
            assertEquals(1,corrections);
        } finally {loop.shutdown();}
    }
}
