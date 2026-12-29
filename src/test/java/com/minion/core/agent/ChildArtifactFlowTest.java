package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 2.4.45 B1：真实入口（task 登记 → AgentLoop → 子 Agent 用 Write 写出表格和成果清单 → 协调器核对）。
 * 两个站点各自保留 siteId、queryDigest 与子任务身份；清单不合规时如实写明、不伪报；开关关闭时恢复纯摘要。
 */
public class ChildArtifactFlowTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private final List<AgentLoop> loops=new ArrayList<AgentLoop>();
    private Workspace workspace;private ConfirmGate confirm;private RecordingUi ui;
    /** 下一个子 Agent 采集的站点与清单里的哈希（null = 真实哈希）；两个站点串行登记，所以取值确定。 */
    private volatile String site,shaOverride;

    private static final class RecordingUi implements AgentUi{
        final List<String> events=Collections.synchronizedList(new ArrayList<String>());
        @Override public void onChildEvent(String id,String kind,String text,Object data){events.add(id+"|"+kind+"|"+(text==null?"":text)+"|"+String.valueOf(data));}
    }
    private JsonObject json(String s){return JsonParser.parseString(s).getAsJsonObject();}
    private static ToolCall call(String name,JsonObject args){ToolCall c=new ToolCall();c.id=UUID.randomUUID().toString();c.name=name;c.arguments=args.toString();return c;}

    private void create(Path root,java.util.function.Function<Path,FakeLlmClient> client)throws Exception{
        workspace=new Workspace(root.toString());
        confirm=new ConfirmGate(Config.load(tmp.getRoot().toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        ui=new RecordingUi();
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),new ToolRegistry(),new SystemPromptBuilder(root.resolve("project.md").toString()),confirm,ui,null,workspace,Session.create(root.toString(),"same-model"));
        loop.session().taskState.begin("采集两个站点并合并",true);loops.add(loop);
        loop.setRootedRuntimeFactory((model,id,exec)->{Workspace w=new Workspace(exec==null?workspace.workDir():exec);
            ToolRegistry registry=new ToolRegistry();registry.register(new ReadTool(w));registry.register(new WriteTool(w));
            return new AgentRuntime(client.apply(Paths.get(w.workDir())),"same-model",1000000,.9,8192,0,registry,w,true);});
    }
    private static JsonObject write(Path path,String content){JsonObject a=new JsonObject();a.addProperty("path",path.toString());a.addProperty("content",content);return a;}
    private static String csv(String...rows){StringBuilder b=new StringBuilder("site,amount\n");for(String r:rows)b.append(r).append('\n');return b.toString();}
    /** 子 Agent：用 Write 写出表格和清单两个文件，然后收尾。清单里不写 childId（运行前无从得知），由协调器按记录回填。 */
    private static FakeLlmClient exporter(Path dir,String site,String csv,String status,boolean truncated,String shaOverride){
        String sha=shaOverride==null?FileEvidence.hash(csv.getBytes(StandardCharsets.UTF_8)):shaOverride;
        JsonObject m=new JsonObject();
        m.addProperty("schemaVersion",1);m.addProperty("stepId",site);m.addProperty("kind","table");m.addProperty("siteId","portal-"+site);
        m.addProperty("sourceType","site");m.addProperty("sourceLabel",site+" 订单导出");
        m.addProperty("queryDigest",ChildArtifactValidator.queryDigest("site="+site+"; month=2026-12"));
        m.addProperty("artifactPath",dir.resolve(site).resolve(site+".csv").toString());m.addProperty("sha256",sha);
        m.addProperty("status",status);m.addProperty("rowCount",status=="partial"?1:2);m.addProperty("createdAt",1769980800000L);
        m.addProperty("truncated",truncated);
        FakeLlmClient child=new FakeLlmClient();
        child.addTurnWithTools(Arrays.asList(call("Write",write(dir.resolve(site).resolve(site+".csv"),csv)),call("Write",write(dir.resolve(site).resolve(site+".manifest.json"),m.toString()))),null);
        child.addTurn("已导出 "+site);return child;
    }
    private JsonObject task(String step,String scope){
        JsonObject a=new JsonObject();a.addProperty("description","采集 "+step);a.addProperty("stepId",step);
        a.addProperty("revision",loops.get(0).session().taskState.revision());a.addProperty("mode","worker");
        a.addProperty("acceptance","导出表与成果清单在指定范围内");
        a.add("scope",new Gson().toJsonTree(Arrays.asList(scope+"/"+scope+".csv",scope+"/"+scope+".manifest.json")));a.add("dependsOn",new Gson().toJsonTree(Collections.emptyList()));return a;
    }
    private static List<String> toolResults(List<String> events){
        List<String> out=new ArrayList<String>();for(String e:events)if(e.contains("|TOOL_RESULT|"))out.add(e);return out;
    }
    private JsonObject record(String step)throws Exception{
        ToolResult r=loops.get(0).controlChildren(json("{\"action\":\"child_status\",\"limit\":16}"));assertTrue(r.output,r.ok);
        for(JsonElement e:json(r.output).getAsJsonArray("records"))if(step.equals(e.getAsJsonObject().get("stepId").getAsString()))return e.getAsJsonObject();return null;
    }
    private JsonObject await(String step,String status)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);JsonObject r;
        while((r=record(step))==null||!status.equals(r.get("status").getAsString())){
            if(System.nanoTime()>until)fail("未达到 "+status+": "+r+"\n工具结果: "+toolResults(ui.events));Thread.sleep(25);
        }return r;
    }
    @After public void close(){for(AgentLoop l:loops){l.interrupt();l.shutdown();}}

    @Test public void twoSitesKeepTheirOwnSiteDigestAndChildIdentity()throws Exception{
        Path root=tmp.newFolder("flow").toPath();
        create(root,exec->exporter(exec,site,site.equals("west")?csv("west,7"):csv("east,10","east,12"),
                site.equals("west")?"partial":"complete",site.equals("west"),shaOverride));
        Files.createDirectories(root.resolve("east"));Files.createDirectories(root.resolve("west"));
        site="east";assertTrue(submit(task("east","east")));
        await("east","returned_needs_review");
        site="west";assertTrue(submit(task("west","west")));
        JsonObject east=await("east","returned_needs_review"),west=await("west","partial_needs_review");

        String eastChild=east.get("childId").getAsString(),westChild=west.get("childId").getAsString();
        assertEquals("portal-east · table · 2 行 · complete · "+eastChild+"/1",east.get("artifactSummary").getAsString());
        assertEquals("portal-west · table · 1 行 · partial（已截断） · "+westChild+"/1",west.get("artifactSummary").getAsString());
        assertTrue(east.has("summary")&&east.has("acceptanceReport")&&east.has("evidencePaths"));

        ChildTaskCoordinator.Record e=loops.get(0).childHost.coordinator().record("east"),w=loops.get(0).childHost.coordinator().record("west");
        assertEquals("portal-east",e.artifactManifest.siteId);assertEquals("portal-west",w.artifactManifest.siteId);
        assertEquals(ChildArtifactValidator.queryDigest("site=east; month=2026-12"),e.artifactManifest.queryDigest);
        assertNotEquals(e.artifactManifest.queryDigest,w.artifactManifest.queryDigest);
        assertEquals(eastChild,e.artifactManifest.childId);assertEquals(westChild,w.artifactManifest.childId);
        assertEquals(1,e.artifactManifest.attempt);assertEquals("east",e.artifactManifest.stepId);
        // 清单自报 partial 的站点是部分返回（B2），完整的那个不是
        assertFalse(e.partial);assertTrue(w.partial);assertFalse(w.partialAccepted);assertTrue(west.get("partial").getAsBoolean());
        assertNull(e.artifactProblem);assertNull(w.artifactProblem);
        assertTrue(e.outcome.summary,e.outcome.summary.contains("已导出 east"));

        // 通知台账：带证据范围与清单发布，重启后仍在，同一执行不重复
        ParentNotificationStore store=new ParentNotificationStore(root,loops.get(0).session().id);
        ParentNotificationStore.Notice notice=store.publish(e.taskId,e.revision,"execution-east",e.childId,e.status,"结果","transcript",e.taskId,e.revision,e.outcome.evidencePaths,e.artifactManifest);
        assertNotNull(notice);
        assertNull(store.publish(e.taskId,e.revision,"execution-east",e.childId,e.status,"结果","transcript",e.taskId,e.revision,e.outcome.evidencePaths,e.artifactManifest));
        ParentNotificationStore.Notice reloaded=new ParentNotificationStore(root,loops.get(0).session().id).snapshot().get(0);
        assertEquals("portal-east",reloaded.artifactManifest.siteId);assertEquals(eastChild,reloaded.artifactManifest.childId);
        assertEquals(e.outcome.evidencePaths.size(),reloaded.evidencePaths.size());

        // 只读摘要记在各自的子任务记录上（子任务卡片明细据此显示，见 ChildArtifactCardTest），两个站点互不串
        assertEquals(east.get("artifactSummary").getAsString(),loops.get(0).session().taskState.child(eastChild).artifactSummary);
        assertEquals(west.get("artifactSummary").getAsString(),loops.get(0).session().taskState.child(westChild).artifactSummary);
        // 同一行进入现有子任务卡片的方式见 com.minion.gui.chat.ChildArtifactCardTest
    }

    @Test public void aManifestThatDoesNotMatchTheFileIsReportedAndStillNeedsReview()throws Exception{
        Path root=tmp.newFolder("bad-hash").toPath();
        create(root,exec->exporter(exec,site,csv("east,10","east,12"),"complete",false,shaOverride));
        Files.createDirectories(root.resolve("east"));
        site="east";shaOverride=FileEvidence.hash("not the file".getBytes(StandardCharsets.UTF_8));
        assertTrue(submit(task("east","east")));
        JsonObject east=await("east","returned_needs_review");
        assertEquals("成果清单未采纳：sha256 与成果文件实际内容不一致",east.get("artifactSummary").getAsString());
        ChildTaskCoordinator.Record r=loops.get(0).childHost.coordinator().record("east");
        assertNull(r.artifactManifest);assertEquals("sha256 与成果文件实际内容不一致",r.artifactProblem);
        assertEquals("returned_needs_review",r.status);assertTrue(r.outcome.summary,r.outcome.summary.contains("已导出 east"));
    }

    @Test public void switchOffRestoresSummaryOnlyBehaviour()throws Exception{
        Path root=tmp.newFolder("off").toPath();
        create(root,exec->exporter(exec,site,csv("east,10","east,12"),"complete",false,shaOverride));
        Files.createDirectories(root.resolve("east"));
        site="east";
        confirm.config().set("agent.structuredArtifacts.enabled","false");
        assertFalse(confirm.config().structuredArtifactsEnabled());
        assertTrue(submit(task("east","east")));
        JsonObject east=await("east","returned_needs_review");
        assertTrue(east.toString(),east.has("summary")&&!east.has("artifactSummary"));
        ChildTaskCoordinator.Record r=loops.get(0).childHost.coordinator().record("east");
        assertNull(r.artifactManifest);assertNull(r.artifactProblem);
        assertNull(r.outcome.artifactManifestPath);
        assertNull(loops.get(0).session().taskState.child(r.childId).artifactSummary);
    }

    private boolean submit(JsonObject a)throws Exception{
        java.lang.reflect.Method m=AgentLoop.class.getDeclaredMethod("runOneTool",ToolCall.class);m.setAccessible(true);
        ToolResult r=(ToolResult)m.invoke(loops.get(0),call("task",a));assertTrue(r.output,r.ok);return r.ok;
    }
}
