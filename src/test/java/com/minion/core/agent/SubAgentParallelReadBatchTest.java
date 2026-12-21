package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class SubAgentParallelReadBatchTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final class ProbedRead implements Tool {
        final CyclicBarrier barrier;final AtomicInteger active=new AtomicInteger(),maximum=new AtomicInteger();
        ProbedRead(CyclicBarrier barrier){this.barrier=barrier;}
        public String name(){return "Read";}public String description(){return "test";}public JsonObject schema(){return new JsonObject();}
        public boolean isReadOnly(JsonObject args){return true;}
        public ToolResult execute(JsonObject args) throws Exception {
            int now=active.incrementAndGet();maximum.getAndUpdate(v->Math.max(v,now));
            try {if(barrier!=null)barrier.await(3,TimeUnit.SECONDS);return ToolResult.success(args.get("path").getAsString());}
            finally{active.decrementAndGet();}
        }
    }
    private static ToolCall read(String id,String path){ToolCall c=new ToolCall();c.id=id;c.name="Read";c.arguments="{\"path\":\""+path+"\"}";return c;}
    @Test public void independentReadsRunInParallelAndResultsKeepCallOrder() throws Exception {
        ProbedRead read=new ProbedRead(new CyclicBarrier(2));ToolRegistry registry=new ToolRegistry();registry.register(read);
        FakeLlmClient model=new FakeLlmClient();model.addTurnWithTools(Arrays.asList(read("b","b.txt"),read("a","a.txt")),null);model.addTurn("读取完成");
        SubAgentLoop child=new SubAgentLoop("系统","并行读取",tmp.getRoot().toString(),model,registry,
                new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new RecordingUi());
        assertEquals("读取完成",child.run());assertEquals(2,read.maximum.get());
        List<Message> request=model.requests.get(1).messages;int b=-1,a=-1;
        for(int i=0;i<request.size();i++){Message m=request.get(i);if(m.role==Message.Role.TOOL){if("b".equals(m.toolCallId))b=i;if("a".equals(m.toolCallId))a=i;}}
        assertTrue(b>=0&&a==b+1);assertTrue(request.get(b).content.contains("b.txt"));assertTrue(request.get(a).content.contains("a.txt"));
    }
    @Test public void schedulerDoesNotParallelizeWritesOrBrowserCalls() {
        ToolBatchScheduler scheduler=new ToolBatchScheduler(new ToolSchedulingPolicy(2,1000,2));
        ToolCall browser=read("w","x");browser.name="BrowserAction";browser.arguments="{\"action\":\"status\"}";
        assertEquals(3,scheduler.plan(Arrays.asList(read("r1","a"),browser,read("r2","b"))).size());
        ToolCall write=read("w2","x");write.name="Write";
        assertEquals(3,scheduler.plan(Arrays.asList(read("r1","a"),write,read("r2","b"))).size());
    }
}
