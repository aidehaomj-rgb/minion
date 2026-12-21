package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.context.InstructionLoader;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.PromptCacheBreakDetector;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import static org.junit.Assert.*;

public class PromptCachePrefixStabilityTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void rootInstructionsMoveToRequestOneAndSubdirectoryLayersStayDynamic() throws Exception {
        Path root=tmp.getRoot().toPath(),sub=Files.createDirectories(root.resolve("src/module"));
        Files.write(root.resolve("CLAUDE.md"),"ROOT-STABLE".getBytes(StandardCharsets.UTF_8));
        Files.write(sub.resolve("CLAUDE.md"),"SUB-DYNAMIC".getBytes(StandardCharsets.UTF_8));
        InstructionLoader loader=new InstructionLoader(root,root,true);
        String stable=PromptAssembler.instructionText(loader,null,true),dynamic=PromptAssembler.instructionText(loader,sub,false);
        assertTrue(stable.contains("ROOT-STABLE"));assertFalse(stable.contains("SUB-DYNAMIC"));assertTrue(dynamic.contains("SUB-DYNAMIC"));
        FakeLlmClient model=new FakeLlmClient();ToolRegistry tools=new ToolRegistry();tools.register(new com.minion.core.tools.example.ExampleTool());
        AgentLoop loop=new AgentLoop(model,tools,new SystemPromptBuilder(null),new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(),null,new Workspace(root.toString()),Session.create(root.toString(),"fake"));
        try {
            loop.setInstructionLoader(loader);ToolCall call=new ToolCall();call.id="one";call.name="example";call.arguments="{\"text\":\"x\"}";
            model.addTurnWithTools(Collections.singletonList(call),null);model.addTurn("完成");loop.runUserTurn("核对");
            assertTrue(model.requests.get(0).messages.get(1).content.contains("ROOT-STABLE"));
            assertEquals(model.requests.get(0).messages.get(1).content,model.requests.get(1).messages.get(1).content);
        } finally {loop.shutdown();}
    }
    @Test public void cacheAttributionSeparatesSystemProjectAndTools() {
        PromptCacheBreakDetector detector=new PromptCacheBreakDetector();detector.beforeRequest("m","system","project","tools");
        Usage first=usage(9000);detector.afterResponse(first,1000);
        detector.beforeRequest("m","system","project-v2","tools");
        PromptCacheBreakDetector.Break brk=detector.afterResponse(usage(1000),2000);
        assertNotNull(brk);assertTrue(brk.cause,brk.cause.contains("projectCtxHash"));assertFalse(brk.cause.contains("toolsHash"));
    }
    private static Usage usage(int hit){Usage u=new Usage();u.cacheReported=true;u.cacheHitTokens=hit;return u;}
}
