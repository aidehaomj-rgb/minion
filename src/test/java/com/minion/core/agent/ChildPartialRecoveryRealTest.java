package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 2.4.45 B2：真实入口（task 登记 → AgentLoop → 子 Agent 读入站点表、写出表格和成果清单 → 协调器核对 → 主 Agent 用 child_review / child_reject 处置）。
 * 两个只读采集子任务一个完整、一个部分返回：主 Agent 先复核部分表再让合并任务生成清单，部分/完整标记不混淆。
 */
public class ChildPartialRecoveryRealTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();
    private Workspace workspace;private ConfirmGate confirm;
    /** 下一个子 Agent 的站点（merge = 合并任务）；子任务按提交顺序启动，所以取值确定。 */
    private volatile String site;

    private JsonObject json(String s){return JsonParser.parseString(s).getAsJsonObject();}
    private static ToolCall call(String name,JsonObject args){ToolCall c=new ToolCall();c.id=UUID.randomUUID().toString();c.name=name;c.arguments=args.toString();return c;}
    private static JsonObject args(String name,String value){JsonObject a=new JsonObject();a.addProperty(name,value);return a;}

    private void create(Path root)throws Exception{
        workspace=new Workspace(root.toString());
        confirm=new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ToolRegistry tools=new ToolRegistry();tools.register(new ReadTool(workspace));
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),tools,new SystemPromptBuilder(root.resolve("project.md").toString()),confirm,new AgentUi(){},null,workspace,Session.create(root.toString(),"same-model"));
        loop.session().taskState.begin("采集 east / west 两站订单并生成合并清单",true);loops.add(loop);
        loop.setRootedRuntimeFactory((model,id,exec)->{Workspace w=new Workspace(exec==null?workspace.workDir():exec);
            ToolRegistry registry=new ToolRegistry();registry.register(new ReadTool(w));registry.register(new WriteTool(w));
            return new AgentRuntime(client(Paths.get(w.workDir())),"same-model",1000000,.9,8192,0,registry,w,true);});
    }

    private static String csv(String...rows){StringBuilder b=new StringBuilder("site,amount\n");for(String r:rows)b.append(r).append('\n');return b.toString();}
    private static JsonObject write(Path path,String content){JsonObject a=args("path",path.toString());a.addProperty("content",content);return a;}
    private static JsonObject read(Path path){return args("path",path.toString());}
    /** 站点表：east 两行齐全；west 的输入说明第 2 页未导出，只有一行 */
    private FakeLlmClient client(Path dir){
        FakeLlmClient child=new FakeLlmClient();
        if("merge".equals(site)){
            Path table=dir.resolve("merge").resolve("merge.csv"),out=dir.resolve("merge").resolve("merge.manifest.json");
            String merged=csv("east,10","east,12","west,7");
            child.addTurnWithTools(Arrays.asList(call("Read",read(dir.resolve("east").resolve("east.csv"))),call("Read",read(dir.resolve("west").resolve("west.csv"))),
                    call("Write",write(table,merged)),call("Write",write(out,manifest(dir,"merge","table","merged","合并清单",table,merged,"complete",false,3).toString()))),null);
            child.addTurn("合并清单已生成：east 2 行 + west 1 行（west 不完整）");return child;
        }
        boolean partial="west".equals(site);String rows=partial?csv("west,7"):csv("east,10","east,12");
        Path input=dir.resolve("inputs").resolve(site+".csv"),table=dir.resolve(site).resolve(site+".csv"),out=dir.resolve(site).resolve(site+".manifest.json");
        child.addTurnWithTools(Arrays.asList(call("Read",read(input)),call("Write",write(table,rows)),
                call("Write",write(out,manifest(dir,site,"table","portal-"+site,site+" 订单导出",table,rows,partial?"partial":"complete",partial,partial?1:2).toString()))),null);
        child.addTurn(partial?"west 只导出第 1 页，第 2 页未导出":"已导出 "+site);return child;
    }
    private static JsonObject manifest(Path dir,String step,String kind,String siteId,String label,Path artifact,String content,String status,boolean truncated,int rows){
        JsonObject m=new JsonObject();
        m.addProperty("schemaVersion",1);m.addProperty("stepId",step);m.addProperty("kind",kind);m.addProperty("siteId",siteId);
        m.addProperty("sourceType","site");m.addProperty("sourceLabel",label);
        m.addProperty("queryDigest",ChildArtifactValidator.queryDigest("month=2026-12; site="+step));
        m.addProperty("artifactPath",artifact.toString());m.addProperty("sha256",FileEvidence.hash(content.getBytes(StandardCharsets.UTF_8)));
        m.addProperty("status",status);m.addProperty("rowCount",rows);m.addProperty("createdAt",1769980800000L);m.addProperty("truncated",truncated);return m;
    }
    private JsonObject task(String step,String...deps){
        JsonObject a=new JsonObject();a.addProperty("description","采集 "+step);a.addProperty("stepId",step);
        a.addProperty("revision",loops.get(0).session().taskState.revision());a.addProperty("mode","worker");
        a.addProperty("acceptance","表与成果清单在指定范围内，行数与文件一致");
        a.add("scope",new Gson().toJsonTree(Arrays.asList(step+"/"+step+".csv",step+"/"+step+".manifest.json")));
        a.add("dependsOn",new Gson().toJsonTree(Arrays.asList(deps)));return a;
    }
    private JsonObject record(String step)throws Exception{
        ToolResult r=loops.get(0).controlChildren(json("{\"action\":\"child_status\",\"limit\":16}"));assertTrue(r.output,r.ok);
        for(JsonElement e:json(r.output).getAsJsonArray("records"))if(step.equals(e.getAsJsonObject().get("stepId").getAsString()))return e.getAsJsonObject();return null;
    }
    private JsonObject await(String step,String status)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);JsonObject r;
        while((r=record(step))==null||!status.equals(r.get("status").getAsString())){
            if(System.nanoTime()>until)fail("未达到 "+status+": "+r);Thread.sleep(25);
        }return r;
    }
    private boolean submit(JsonObject a)throws Exception{
        java.lang.reflect.Method m=AgentLoop.class.getDeclaredMethod("runOneTool",ToolCall.class);m.setAccessible(true);
        ToolResult r=(ToolResult)m.invoke(loops.get(0),call("task",a));assertTrue(r.output,r.ok);return r.ok;
    }
    private ToolResult control(String action,String step,String note){
        JsonObject a=json("{\"action\":\""+action+"\",\"stepId\":\""+step+"\",\"attempt\":1,\"note\":\""+note+"\"}");return loops.get(0).controlChildren(a);
    }
    /** 主 Agent 实际读取证据文件，拿到本次成功动作的回执 */
    private String parentRead(Path file)throws Exception{
        java.lang.reflect.Method m=AgentLoop.class.getDeclaredMethod("runOneTool",ToolCall.class);m.setAccessible(true);
        ToolResult r=(ToolResult)m.invoke(loops.get(0),call("Read",read(file)));assertTrue(r.output,r.ok);
        List<TaskState.Evidence> evidence=loops.get(0).session().taskState.evidence;return evidence.get(evidence.size()-1).id;
    }
    private ChildTaskCoordinator.Record coordinator(String step){return loops.get(0).childHost.coordinator().record(step);}
    private Path inputs(Path root,String site,int pages)throws Exception{
        Path input=root.resolve("inputs").resolve(site+".csv");Files.createDirectories(input.getParent());
        Files.write(input,csv(site.equals("east")?new String[]{"east,10","east,12"}:new String[]{"west,7"}).getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("inputs").resolve(site+".txt"),("站点 "+site+"：共 2 页，已导出 "+pages+" 页").getBytes(StandardCharsets.UTF_8));return input;
    }
    @After public void close(){for(AgentLoop l:loops){l.interrupt();l.shutdown();}}

    @Test public void parentReviewsThePartialTableBeforeTheMergedListIsGenerated()throws Exception{
        Path root=tmp.newFolder("recovery").toPath();create(root);
        inputs(root,"east",2);inputs(root,"west",1);
        for(String s:Arrays.asList("east","west","merge"))Files.createDirectories(root.resolve(s));

        site="east";assertTrue(submit(task("east")));JsonObject east=await("east","returned_needs_review");
        site="west";assertTrue(submit(task("west")));JsonObject west=await("west","partial_needs_review");
        assertTrue(west.toString(),west.get("partial").getAsBoolean());assertFalse(west.get("partialAccepted").getAsBoolean());
        assertFalse(east.has("partial"));
        assertEquals("portal-west · table · 1 行 · partial（已截断） · "+west.get("childId").getAsString()+"/1",west.get("artifactSummary").getAsString());

        // 依赖两个站点的合并任务：部分返回后它既没被取消，也没有开始
        site="merge";assertTrue(submit(task("merge","east","west")));Thread.sleep(400);
        assertEquals("queued",record("merge").get("status").getAsString());assertTrue(record("merge").toString(),record("merge").get("error").isJsonNull());

        // 不读证据不能复核；读了部分表之后明确接受“不完整范围”
        ToolResult blind=loops.get(0).controlChildren(json("{\"action\":\"child_review\",\"stepId\":\"west\",\"attempt\":1,\"note\":\"看起来可以\"}"));assertFalse(blind.output,blind.ok);
        ToolResult accepted=loops.get(0).controlChildren(childReview("west",parentRead(root.resolve("west/west.csv")),"west 第 2 页未导出；接受已导出的 1 行，合并清单标注 west 不完整"));
        assertTrue(accepted.output,accepted.ok);
        ChildTaskCoordinator.Record w=coordinator("west");
        assertEquals("reviewed",w.status);assertTrue(w.partial);assertTrue(w.partialAccepted);
        assertTrue(w.parentReview,w.parentReview.startsWith("[已接受不完整范围] west 第 2 页未导出"));
        JsonObject westAfter=record("west");
        assertEquals("reviewed",westAfter.get("status").getAsString());assertTrue(westAfter.get("partial").getAsBoolean());assertTrue(westAfter.get("partialAccepted").getAsBoolean());
        assertEquals("reviewed",loops.get(0).session().taskState.child(w.childId).status);
        assertEquals("queued",record("merge").get("status").getAsString());

        // 完整的那一个按普通复核处理，不会被带上“已接受不完整范围”
        assertTrue(loops.get(0).controlChildren(childReview("east",parentRead(root.resolve("east/east.csv")),"east 两行与站点一致")).ok);
        ChildTaskCoordinator.Record e=coordinator("east");
        assertEquals("reviewed",e.status);assertFalse(e.partial);assertFalse(e.partialAccepted);assertFalse(e.parentReview.startsWith("[已接受不完整范围]"));

        JsonObject merged=await("merge","returned_needs_review");
        assertFalse(merged.has("partial"));ChildTaskCoordinator.Record m=coordinator("merge");
        assertFalse(m.partial);assertFalse(m.partialAccepted);assertFalse(m.outcome.partial);
        assertEquals("merged · table · 3 行 · complete · "+m.childId+"/1",merged.get("artifactSummary").getAsString());
        assertEquals(3,Files.readAllLines(root.resolve("merge/merge.csv"),StandardCharsets.UTF_8).size()-1);
        assertEquals("complete",m.artifactManifest.status);

        // 部分记录在协调记录落盘后仍是不完整、已接受
        ChildTaskCoordinator.Snapshot snapshot=loops.get(0).childHost.coordinator().snapshot();
        for(ChildTaskCoordinator.Record r:snapshot.records)if("west".equals(r.assignment.stepId)){assertTrue(r.partial);assertTrue(r.partialAccepted);}
    }

    @Test public void rejectingThePartialTableFailsItAndCancelsTheMerge()throws Exception{
        Path root=tmp.newFolder("reject").toPath();create(root);
        inputs(root,"east",2);inputs(root,"west",1);
        for(String s:Arrays.asList("east","west","merge"))Files.createDirectories(root.resolve(s));
        site="east";assertTrue(submit(task("east")));await("east","returned_needs_review");
        site="west";assertTrue(submit(task("west")));await("west","partial_needs_review");
        site="merge";assertTrue(submit(task("merge","east","west")));Thread.sleep(300);
        assertEquals("queued",record("merge").get("status").getAsString());

        ToolResult rejected=control("child_reject","west","west 缺第 2 页，不能用于合并");assertTrue(rejected.output,rejected.ok);
        ChildTaskCoordinator.Record w=coordinator("west");
        assertEquals("failed",w.status);assertFalse(w.partialAccepted);assertEquals("west 缺第 2 页，不能用于合并",w.error);
        JsonObject merge=await("merge","cancelled");assertTrue(merge.toString(),merge.get("error").getAsString().startsWith("依赖未通过: west"));
        assertEquals("returned_needs_review",coordinator("east").status);

        // 重试沿用现有 child_retry：保留上一次的 attempt，重新返回后仍是“部分返回待复核”，不会自动放行
        // 上一次留下的半个表先由主 Agent 清掉（非交互下子 Agent 不能覆盖已有文件），再重取
        Files.delete(root.resolve("west/west.csv"));Files.delete(root.resolve("west/west.manifest.json"));
        site="west";ToolResult retry=loops.get(0).controlChildren(json("{\"action\":\"child_retry\",\"stepId\":\"west\",\"attempt\":1,\"note\":\"目录里只有半个表，重新导出\",\"sideEffectsChecked\":true}"));
        assertTrue(retry.output,retry.ok);
        JsonObject again=await("west","partial_needs_review");
        assertEquals(2,again.get("attempt").getAsInt());assertEquals("portal-west · table · 1 行 · partial（已截断） · "+again.get("childId").getAsString()+"/2",again.get("artifactSummary").getAsString());assertTrue(again.get("partial").getAsBoolean());assertFalse(again.get("partialAccepted").getAsBoolean());
        ChildTaskCoordinator.Record r=coordinator("west");
        assertEquals(1,r.previousAttempts.size());assertEquals("failed",r.previousAttempts.get(0).status);assertEquals(1,r.previousAttempts.get(0).number);
        assertEquals("cancelled",record("merge").get("status").getAsString());
    }

    @Test public void switchOffKeepsThePreviousBehaviourForAPartialManifest()throws Exception{
        Path root=tmp.newFolder("off").toPath();create(root);
        inputs(root,"west",1);Files.createDirectories(root.resolve("west"));
        confirm.config().set("agent.partialResults.enabled","false");assertFalse(confirm.config().partialResultsEnabled());
        site="west";assertTrue(submit(task("west")));
        JsonObject west=await("west","returned_needs_review");
        assertFalse(west.has("partial"));ChildTaskCoordinator.Record w=coordinator("west");
        assertFalse(w.partial);assertFalse(w.outcome.partial);
        assertEquals("portal-west · table · 1 行 · partial（已截断） · "+w.childId+"/1",west.get("artifactSummary").getAsString());
    }

    private JsonObject childReview(String step,String receipt,String note){
        JsonObject a=json("{\"action\":\"child_review\",\"stepId\":\""+step+"\",\"attempt\":1,\"note\":\""+note+"\"}");a.addProperty("receiptIds",receipt);return a;
    }
}
