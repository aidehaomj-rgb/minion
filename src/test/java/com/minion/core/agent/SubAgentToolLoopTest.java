package com.minion.core.agent;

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

public class SubAgentToolLoopTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void childUsesTheSameTwoPhaseCircuitBreaker() throws Exception {
        ToolRegistry registry=new ToolRegistry();registry.register(new AgentLoopToolLoopTest.SameRead());FakeLlmClient model=new FakeLlmClient();
        for(int i=0;i<5;i++){ToolCall call=new ToolCall();call.id="r"+i;call.name="Read";call.arguments="{\"path\":\"a.txt\"}";
            model.addTurnWithTools(Collections.singletonList(call),null);}
        SubAgentLoop child=new SubAgentLoop("系统","读取文件",tmp.getRoot().toString(),model,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        String result=child.run();
        assertTrue(result,result.contains("工具循环止损"));
        assertTrue(model.requests.size()<=5);
    }
}
