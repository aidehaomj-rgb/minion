package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

/**
 * context.preservePrefixCache / tools.schemaRouter.enabled（2026-12-07）：在真实 HTTP 序列化层面核对请求前缀。
 * 推理服务的前缀缓存只认逐字节相同，所以这里比较的是发到 MockWebServer 的请求体本身。
 */
public class AgentHttpCachePrefixTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final String MODEL="deepseek-v4-flash-0731";
    private static final String MEMORY_MARK="已验证项目记忆索引";

    /** 每次返回同样的 1500 字：旧投影会从第 2 次出现起改写前面那一条（重复工具输出去重） */
    private static final class BigTool implements Tool {
        @Override public String name(){return "big";}
        @Override public String description(){return "返回一段固定长文本（测试用）";}
        @Override public JsonObject schema(){return SchemaGenerator.objectSchema("大输出",new String[0],new String[0]);}
        @Override public ToolResult execute(JsonObject args){
            StringBuilder sb=new StringBuilder();for(int i=0;i<1500;i++)sb.append('z');
            return ToolResult.success(sb.toString());
        }
    }

    /** 名字落在 ToolSchemaRouter 的“办公”重型工具里：路由开着时，任务文本不带 excel 就不发它的 schema */
    private static final class HeavyTool implements Tool {
        @Override public String name(){return "excel";}
        @Override public String description(){return "表格处理（测试用）";}
        @Override public JsonObject schema(){return SchemaGenerator.objectSchema("表格",new String[0],new String[0]);}
        @Override public ToolResult execute(JsonObject args){return ToolResult.success("ok");}
    }

    /** 流式请求按脚本回；非流式的结束核验交给现成的 StopReviewDispatcher；每个流式请求体留一份 */
    private static final class Script extends Dispatcher {
        final StopReviewDispatcher reviews=new StopReviewDispatcher();
        final List<JsonObject> streams=new ArrayList<JsonObject>();
        final List<Integer> projectionsAtRequest=new ArrayList<Integer>();
        final Queue<MockResponse> queue=new LinkedList<MockResponse>();
        volatile Runnable beforeStream;
        volatile AgentLoop loop;
        @Override public MockResponse dispatch(RecordedRequest request){
            JsonObject body=JsonParser.parseString(request.getBody().clone().readUtf8()).getAsJsonObject();
            if(body.has("stream")&&!body.get("stream").getAsBoolean())return reviews.dispatch(request);
            streams.add(body);
            if(loop!=null)projectionsAtRequest.add(loop.contextManager().projectionComputations());
            Runnable hook=beforeStream;beforeStream=null;
            if(hook!=null)hook.run();
            MockResponse next=queue.poll();
            return next!=null?next:text("已核对并交付。"+AgentLoop.TASK_COMPLETE_MARKER);
        }
    }

    @Test(timeout=30000) public void preserveModeKeepsSystemToolsAndHistoryByteIdentical() throws Exception {
        Script script=new Script();
        AgentLoop loop=loop(script,true,false);
        try {
            for(int i=0;i<4;i++)script.queue.add(tool("call-"+i,"big"));
            // 第 3 个请求发出前项目记忆被写入：system 不能因此变化
            script.beforeStream=writeMemory("# 项目记忆\n- 提交前跑全量测试\n");
            loop.runUserTurn("检查数据");
            assertTrue(loop.lastTurnSucceeded());
            assertEquals(5,script.streams.size());
            assertPrefixStable(script.streams);
            String firstSystem=wire(messages(script.streams.get(0)).get(0));
            for(JsonObject request:script.streams)
                assertEquals("system 逐字节不变",firstSystem,wire(messages(request).get(0)));
            assertFalse("记忆索引不进 system",firstSystem.contains(MEMORY_MARK));
            assertTrue("记忆索引在请求尾部的动态控制块里",
                    wire(last(messages(script.streams.get(2)))).contains("提交前跑全量测试"));
            // 每轮只剩两次状态行估算（assistant 入历史后、工具结果入历史后，是两个不同的历史）；
            // 建请求本身命中缓存，不再重算。没有缓存时同一轮要算 5 次以上（状态行 3 次 + 循环头 / 建请求 / requestOverhead）
            assertEquals("首个请求前只投影一次",Integer.valueOf(1),script.projectionsAtRequest.get(0));
            for(int k=1;k<script.projectionsAtRequest.size();k++)
                assertTrue("第 "+(k+1)+" 个请求前多算的投影只有状态行那两次，实际 "
                                + (script.projectionsAtRequest.get(k)-script.projectionsAtRequest.get(k-1)),
                        script.projectionsAtRequest.get(k)-script.projectionsAtRequest.get(k-1)<=2);
        } finally {close(loop,script);}
    }

    @Test(timeout=30000) public void legacyProjectionRewritesSentHistoryOnRepeatedToolOutput() throws Exception {
        Script script=new Script();
        AgentLoop loop=loop(script,false,true);
        try {
            for(int i=0;i<4;i++)script.queue.add(tool("call-"+i,"big"));
            loop.runUserTurn("检查数据");
            assertTrue(loop.lastTurnSucceeded());
            assertEquals(5,script.streams.size());
            assertTrue("对照组：旧投影会改写已发出去的历史（重复工具输出去重）",prefixRewritten(script.streams));
        } finally {close(loop,script);}
    }

    @Test(timeout=30000) public void legacySystemAbsorbsTheMemoryIndex() throws Exception {
        Script script=new Script();
        AgentLoop loop=loop(script,false,true);
        try {
            for(int i=0;i<2;i++)script.queue.add(tool("call-"+i,"big"));
            script.beforeStream=writeMemory("# 项目记忆\n- 提交前跑全量测试\n");
            loop.runUserTurn("检查数据");
            assertTrue(loop.lastTurnSucceeded());
            assertEquals(3,script.streams.size());
            assertFalse("对照组：旧布局把记忆索引拼进 system，记忆一变 system 就变",
                    wire(messages(script.streams.get(0)).get(0)).equals(wire(messages(script.streams.get(2)).get(0))));
        } finally {close(loop,script);}
    }

    @Test(timeout=30000) public void schemaRouterOffKeepsTheToolsArrayStableAcrossTasks() throws Exception {
        List<String> routed=toolsPerTask(true);
        assertEquals("对照组：路由开着时任务文本一变，tools 数组就变",2,new HashSet<String>(routed).size());
        List<String> stable=toolsPerTask(false);
        assertEquals("路由关掉：两个任务的 tools 数组逐字节相同",1,new HashSet<String>(stable).size());
        assertTrue("全量已启用工具都在",stable.get(0).contains("\"excel\""));
    }

    /** 跑两个任务（一个带 excel 关键词、一个不带），各调一次工具再收尾；返回每次请求的 tools 数组（每轮两条） */
    private List<String> toolsPerTask(boolean router) throws Exception {
        Script script=new Script();
        AgentLoop loop=loop(script,false,router);
        try {
            script.queue.add(tool("call-a","example"));
            loop.runUserTurn("整理 excel 表格并汇总");
            succeeded(loop);
            script.queue.add(tool("call-b","example"));
            loop.runUserTurn("读一下 README");
            succeeded(loop);
            List<String> out=new ArrayList<String>();
            for(JsonObject request:script.streams)out.add(request.getAsJsonArray("tools").toString());
            assertEquals(4,out.size());
            return out;
        } finally {close(loop,script);}
    }

    private void succeeded(AgentLoop loop){
        assertTrue("任务应成功结束；循环给出的提示: "+warnings+"; 最后几条消息: "+tail(loop),loop.lastTurnSucceeded());
    }

    private static List<String> tail(AgentLoop loop){
        List<String> out=new ArrayList<String>();
        List<Message> all=loop.messages();
        for(int i=Math.max(0,all.size()-3);i<all.size();i++){
            Message m=all.get(i);
            String text=m.role+(m.content==null?"":":"+m.content);
            out.add(text.substring(0,Math.min(160,text.length())));
        }
        return out;
    }

    // ==================== 组装与断言 ====================

    private final List<String> warnings=new ArrayList<String>();

    private Runnable writeMemory(String text){
        final java.nio.file.Path memory=tmp.getRoot().toPath().resolve(".minion").resolve("memory").resolve("MEMORY.md");
        return ()->{
            try {
                Files.createDirectories(memory.getParent());
                Files.write(memory,text.getBytes(StandardCharsets.UTF_8));
            } catch(java.io.IOException e){throw new UncheckedIOException(e);}
        };
    }

    private AgentLoop loop(Script script,boolean preserve,boolean router) throws Exception {
        MockWebServer server=new MockWebServer();server.start();
        servers.add(server);
        java.nio.file.Path root=tmp.getRoot().toPath();
        DeepSeekClient client=new DeepSeekClient(server.url("/").toString(),"test-key",MODEL,true,"high","deepseek");
        clients.add(client);
        Workspace ws=new Workspace(root.toString());ToolRegistry registry=new ToolRegistry();
        registry.register(new BigTool());
        registry.register(new HeavyTool());
        registry.register(new com.minion.core.tools.example.ExampleTool());
        ContextManager context=new ContextManager(900000,.9,50,client,0);
        context.setPreservePrefixCache(preserve);
        AgentLoop loop=new AgentLoop(client,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){
                    @Override public void onWarning(String s){warnings.add(s);}
                    @Override public void onError(String s){warnings.add("error: "+s);}
                },context,ws,Session.create(ws.workDir(),MODEL));
        loop.retryPolicy=new RetryPolicy(0,0,0,200);
        loop.setSchemaRouterEnabled(router);
        script.loop=loop;
        server.setDispatcher(script);
        return loop;
    }

    private final List<MockWebServer> servers=new ArrayList<MockWebServer>();
    private final List<DeepSeekClient> clients=new ArrayList<DeepSeekClient>();

    @After public void shutdownServers() throws Exception {
        for(MockWebServer server:servers)server.shutdown();
        servers.clear();clients.clear();
    }

    private static void close(AgentLoop loop,Script script){loop.shutdown();}

    /** 最后一条消息带着尾部的动态控制块，每轮都会变；它前面的都应当逐字节不变 */
    private static void assertPrefixStable(List<JsonObject> requests){
        for(int k=0;k+1<requests.size();k++){
            JsonArray earlier=messages(requests.get(k)),later=messages(requests.get(k+1));
            assertEquals("tools 数组不应随轮次变化（第 "+(k+1)+" 轮）",
                    requests.get(k).getAsJsonArray("tools").toString(),requests.get(k+1).getAsJsonArray("tools").toString());
            int stable=earlier.size()-1;
            assertTrue(later.size()>=stable);
            for(int i=0;i<stable;i++)
                assertEquals("第 "+(k+1)+" 轮请求的第 "+i+" 条消息在下一轮被改写了",wire(earlier.get(i)),wire(later.get(i)));
        }
    }

    private static boolean prefixRewritten(List<JsonObject> requests){
        for(int k=0;k+1<requests.size();k++){
            JsonArray earlier=messages(requests.get(k)),later=messages(requests.get(k+1));
            int stable=earlier.size()-1;
            if(later.size()<stable)return true;
            for(int i=0;i<stable;i++)if(!wire(earlier.get(i)).equals(wire(later.get(i))))return true;
        }
        return false;
    }

    private static JsonArray messages(JsonObject request){return request.getAsJsonArray("messages");}
    private static JsonElement last(JsonArray array){return array.get(array.size()-1);}
    private static String wire(JsonElement element){return element.toString();}

    private static MockResponse text(String text){
        JsonObject delta=new JsonObject();delta.addProperty("content",text);
        return response(delta,"stop");
    }

    private static MockResponse tool(String id,String name){
        JsonObject delta=new JsonObject();
        JsonArray calls=new JsonArray();JsonObject call=new JsonObject();
        call.addProperty("index",0);call.addProperty("id",id);call.addProperty("type","function");
        JsonObject fn=new JsonObject();fn.addProperty("name",name);fn.addProperty("arguments","{}");
        call.add("function",fn);calls.add(call);delta.add("tool_calls",calls);
        return response(delta,"tool_calls");
    }

    private static MockResponse response(JsonObject delta,String reason){
        JsonObject root=new JsonObject(),choice=new JsonObject();JsonArray choices=new JsonArray();
        choice.add("delta",delta);choice.addProperty("finish_reason",reason);choices.add(choice);root.add("choices",choices);
        return new MockResponse().setHeader("Content-Type","text/event-stream").setBody("data: "+root+"\n\ndata: [DONE]\n\n");
    }
}
