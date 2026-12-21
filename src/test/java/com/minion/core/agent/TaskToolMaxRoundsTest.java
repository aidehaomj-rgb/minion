package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.util.Collections;
import static org.junit.Assert.*;

public class TaskToolMaxRoundsTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void optionalQuotaCapsOnlyThisChildAndRejectsNonScalars() throws Exception {
        FakeLlmClient model=new FakeLlmClient();ToolRegistry tools=new ToolRegistry();tools.register(new com.minion.core.tools.example.ExampleTool());
        AgentLoop loop=new AgentLoop(model,tools,new SystemPromptBuilder(null),new ConfirmGate(Config.load(tmp.getRoot().toPath()),
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi(),null,new Workspace(tmp.getRoot().toString()),Session.create(tmp.getRoot().toString(),"fake"));
        try {
            for(int i=0;i<3;i++){ToolCall call=new ToolCall();call.id="c"+i;call.name="example";call.arguments="{\"text\":\""+i+"\"}";model.addTurnWithTools(Collections.singletonList(call),null);}
            JsonObject args=new JsonObject();args.addProperty("description","测试轮配额");args.addProperty("maxRounds",2);
            String result=loop.runSubAgent(args);assertTrue(result,result.contains("轮数上限"));assertEquals(2,model.requests.size());
            int children=loop.session().taskState.children.size();JsonArray invalid=new JsonArray();invalid.add(2);args.add("maxRounds",invalid);
            assertTrue(loop.runSubAgent(args).contains("maxRounds"));assertEquals(children,loop.session().taskState.children.size());
        } finally {loop.shutdown();}
    }
}
