package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.RuntimeJobsTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.sun.net.httpserver.HttpServer;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * P0-3 功能 A：RuntimeJobsTool 外层挂接外部提供方探针。
 * 标了「基线」的常量取自接线之前的提交（022c5ea4）上同一份夹具的输出，只归一了每次运行必然不同的值
 * （UUID、时间戳、本机路径）；其余逐字节相等。
 */
public class RuntimeJobsToolProviderTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    private static final String CONTENT="real saved result";
    private static final String SHA="219940bcb0e6c91cfe74af4017fd019cbd03b3bae6ed9e43ec0b5fa550f85288";
    private static final String SCHEMA="{\"type\":\"object\",\"description\":\"后台作业管理\",\"properties\":{\"action\":{\"type\":\"string\",\"enum\":[\"list\",\"inspect\",\"reconcile\"]},\"jobId\":{\"type\":\"string\"},\"previousSha256\":{\"type\":\"string\"},\"expectedExternalId\":{\"type\":\"string\"},\"offset\":{\"type\":\"integer\",\"minimum\":0},\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50}},\"required\":[\"action\"],\"additionalProperties\":false}";
    private static final String DESCRIPTION="Read-only runtime jobs: list(offset/limit, newest first, metadata only), inspect, reconcile authorized existing resultPath hashes and ledger external IDs. Audit bodies omitted from model context. Never reconnect, retry, cancel or promote UNKNOWN to completed.";
    private static final String INSPECT="{\"file\":{\"state\":\"not_checked\",\"size\":0,\"modifiedAt\":<time>,\"observedAt\":<time>,\"stableDuringRead\":false,\"sameAsPrevious\":false},\"boundary\":\"waiting_user_execution_unverifiable\",\"externalIdCheck\":\"unverified_no_provider_contact\",\"executionReattachAllowed\":false,\"completionProven\":false,\"humanReviewEligible\":true,\"warning\":\"UNKNOWN remains UNKNOWN. Stable bytes do not prove completion or producer identity.\",\"job\":{\"jobId\":\"<uuid>\",\"taskId\":\"task\",\"kind\":\"sql\",\"description\":\"external job\",\"externalInstanceId\":\"external-42\",\"resultPath\":\"<local>\",\"ownerEpoch\":\"<uuid>\",\"revision\":2,\"createdAt\":<time>,\"updatedAt\":<time>,\"finishedAt\":<time>,\"version\":3,\"attempt\":3,\"status\":\"unknown\",\"waitForCompletion\":true,\"cancelRequested\":false,\"fenced\":true,\"recovered\":true,\"lateResult\":false,\"fenceReason\":\"restart: execution identity cannot be safely reattached\",\"detail\":\"No PID replay or automatic resubmission\",\"cancelRequestedAt\":<time>,\"observedAt\":<time>,\"historyEntryCount\":2,\"historyOmitted\":true,\"recoveryReviewCount\":0,\"metadataExcerpt\":true}}";
    private static final String RECONCILE="{\"file\":{\"state\":\"stable_observation\",\"sha256\":\"219940bcb0e6c91cfe74af4017fd019cbd03b3bae6ed9e43ec0b5fa550f85288\",\"fileKey\":\"<local>\",\"size\":17,\"modifiedAt\":<time>,\"observedAt\":<time>,\"stableDuringRead\":true,\"sameAsPrevious\":false},\"boundary\":\"evidence_available_waiting_user_not_execution_recoverable\",\"externalIdCheck\":\"unverified_no_provider_contact\",\"executionReattachAllowed\":false,\"completionProven\":false,\"humanReviewEligible\":true,\"warning\":\"UNKNOWN remains UNKNOWN. Stable bytes do not prove completion or producer identity.\",\"job\":{\"jobId\":\"<uuid>\",\"taskId\":\"task\",\"kind\":\"sql\",\"description\":\"external job\",\"externalInstanceId\":\"external-42\",\"resultPath\":\"<local>\",\"ownerEpoch\":\"<uuid>\",\"revision\":2,\"createdAt\":<time>,\"updatedAt\":<time>,\"finishedAt\":<time>,\"version\":3,\"attempt\":3,\"status\":\"unknown\",\"waitForCompletion\":true,\"cancelRequested\":false,\"fenced\":true,\"recovered\":true,\"lateResult\":false,\"fenceReason\":\"restart: execution identity cannot be safely reattached\",\"detail\":\"No PID replay or automatic resubmission\",\"cancelRequestedAt\":<time>,\"observedAt\":<time>,\"historyEntryCount\":2,\"historyOmitted\":true,\"recoveryReviewCount\":0,\"metadataExcerpt\":true}}";
    private static final String RECONCILE_MATCH="{\"file\":{\"state\":\"stable_observation\",\"sha256\":\"219940bcb0e6c91cfe74af4017fd019cbd03b3bae6ed9e43ec0b5fa550f85288\",\"previousSha256\":\"219940bcb0e6c91cfe74af4017fd019cbd03b3bae6ed9e43ec0b5fa550f85288\",\"fileKey\":\"<local>\",\"size\":17,\"modifiedAt\":<time>,\"observedAt\":<time>,\"stableDuringRead\":true,\"sameAsPrevious\":true},\"boundary\":\"evidence_available_waiting_user_not_execution_recoverable\",\"externalIdCheck\":\"matches_ledger_only_not_provider_verified\",\"executionReattachAllowed\":false,\"completionProven\":false,\"humanReviewEligible\":true,\"warning\":\"UNKNOWN remains UNKNOWN. Stable bytes do not prove completion or producer identity.\",\"job\":{\"jobId\":\"<uuid>\",\"taskId\":\"task\",\"kind\":\"sql\",\"description\":\"external job\",\"externalInstanceId\":\"external-42\",\"resultPath\":\"<local>\",\"ownerEpoch\":\"<uuid>\",\"revision\":2,\"createdAt\":<time>,\"updatedAt\":<time>,\"finishedAt\":<time>,\"version\":3,\"attempt\":3,\"status\":\"unknown\",\"waitForCompletion\":true,\"cancelRequested\":false,\"fenced\":true,\"recovered\":true,\"lateResult\":false,\"fenceReason\":\"restart: execution identity cannot be safely reattached\",\"detail\":\"No PID replay or automatic resubmission\",\"cancelRequestedAt\":<time>,\"observedAt\":<time>,\"historyEntryCount\":2,\"historyOmitted\":true,\"recoveryReviewCount\":0,\"metadataExcerpt\":true}}";
    private static final String RECONCILE_MISMATCH="{\"file\":{\"state\":\"stable_observation\",\"sha256\":\"219940bcb0e6c91cfe74af4017fd019cbd03b3bae6ed9e43ec0b5fa550f85288\",\"fileKey\":\"<local>\",\"size\":17,\"modifiedAt\":<time>,\"observedAt\":<time>,\"stableDuringRead\":true,\"sameAsPrevious\":false},\"boundary\":\"evidence_available_waiting_user_not_execution_recoverable\",\"externalIdCheck\":\"mismatch\",\"executionReattachAllowed\":false,\"completionProven\":false,\"humanReviewEligible\":true,\"warning\":\"UNKNOWN remains UNKNOWN. Stable bytes do not prove completion or producer identity.\",\"job\":{\"jobId\":\"<uuid>\",\"taskId\":\"task\",\"kind\":\"sql\",\"description\":\"external job\",\"externalInstanceId\":\"external-42\",\"resultPath\":\"<local>\",\"ownerEpoch\":\"<uuid>\",\"revision\":2,\"createdAt\":<time>,\"updatedAt\":<time>,\"finishedAt\":<time>,\"version\":3,\"attempt\":3,\"status\":\"unknown\",\"waitForCompletion\":true,\"cancelRequested\":false,\"fenced\":true,\"recovered\":true,\"lateResult\":false,\"fenceReason\":\"restart: execution identity cannot be safely reattached\",\"detail\":\"No PID replay or automatic resubmission\",\"cancelRequestedAt\":<time>,\"observedAt\":<time>,\"historyEntryCount\":2,\"historyOmitted\":true,\"recoveryReviewCount\":0,\"metadataExcerpt\":true}}";

    /** 一份已退出的进程留下的账本：一条带外部实例号 external-42 的作业和它的结果文件（内容固定，哈希稳定）。 */
    private static final class Seeded {
        final Path root,ledger;
        final String jobId;
        Seeded(Path root) throws IOException {
            this.root=root;ledger=root.resolve("jobs.json");
            Path result=root.resolve("result.csv");
            Files.write(result,CONTENT.getBytes(StandardCharsets.UTF_8));
            String id;
            try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(ledger)){
                RuntimeJobRegistry.Handle h=jobs.register("task",2,3,"sql","external job",result.toString(),true);
                jobs.publish(h,RuntimeJobRegistry.Status.RUNNING,"external-42",null,null,"accepted not completed");id=h.jobId;
            }
            jobId=id;
        }
        RuntimeJobsTool tool(RuntimeJobRegistry jobs) throws IOException{
            return new RuntimeJobsTool(new RuntimeJobRecovery(jobs,Collections.singletonList(root),root));
        }
    }

    /** 回环服务：记请求数和目标，应答内容是固定的 JSON。 */
    private static final class Server implements AutoCloseable {
        final HttpServer http;
        final AtomicInteger hits=new AtomicInteger();
        final List<String> targets=Collections.synchronizedList(new ArrayList<String>());
        volatile String body="{\"status\":\"success\"}";
        Server() throws IOException {
            http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            http.setExecutor(Executors.newCachedThreadPool(r->{Thread t=new Thread(r,"probe-fixture");t.setDaemon(true);return t;}));
            http.createContext("/",ex->{
                hits.incrementAndGet();targets.add(ex.getRequestURI().getRawPath());
                byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type","application/json");
                ex.sendResponseHeaders(200,bytes.length);
                try(OutputStream out=ex.getResponseBody()){out.write(bytes);}finally{ex.close();}
            });
            http.start();
        }
        String template(String path){return "http://127.0.0.1:"+http.getAddress().getPort()+path;}
        @Override public void close(){http.stop(0);}
    }

    private static JsonObject call(String... kv){
        JsonObject o=new JsonObject();for(int i=0;i<kv.length;i+=2)o.addProperty(kv[i],kv[i+1]);return o;
    }

    /** 归一每次运行必然不同的值；别的一个字节不动。 */
    private static String stable(String json){
        return json.replaceAll("\"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\"","\"<uuid>\"")
                .replaceAll("\"(createdAt|updatedAt|finishedAt|observedAt|modifiedAt|cancelRequestedAt)\":\\d+","\"$1\":<time>")
                .replaceAll("\"(resultPath|fileKey)\":\"[^\"]*\"","\"$1\":\"<local>\"");
    }

    private static JsonObject object(ToolResult result){
        assertTrue(result.output,result.ok);
        return JsonParser.parseString(result.output).getAsJsonObject();
    }

    @Test public void withoutProbeInspectAndReconcileMatchThePreWiringBaselineByteForByte() throws Exception {
        Seeded seeded=new Seeded(temp.newFolder().toPath().toRealPath());
        assertEquals("夹具结果文件的哈希就是基线里那个",SHA,sha(CONTENT));
        try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
            for(RuntimeJobsTool tool:new RuntimeJobsTool[]{seeded.tool(jobs),seeded.tool(jobs).withExternalJobProbe(null)}){
                ToolResult inspect=tool.execute(call("action","inspect","jobId",seeded.jobId));
                ToolResult reconcile=tool.execute(call("action","reconcile","jobId",seeded.jobId));
                ToolResult match=tool.execute(call("action","reconcile","jobId",seeded.jobId,
                        "expectedExternalId","external-42","previousSha256",SHA));
                ToolResult mismatch=tool.execute(call("action","reconcile","jobId",seeded.jobId,"expectedExternalId","other-7"));
                for(ToolResult result:new ToolResult[]{inspect,reconcile,match,mismatch}){
                    assertTrue(result.output,result.ok);
                    assertFalse("不挂探针就没有 providerCheck 键",result.output.contains("providerCheck"));
                }
                assertEquals(INSPECT,stable(inspect.output));
                assertEquals(RECONCILE,stable(reconcile.output));
                assertEquals(RECONCILE_MATCH,stable(match.output));
                assertEquals(RECONCILE_MISMATCH,stable(mismatch.output));
            }
        }
    }

    @Test public void reconcileCarriesProviderCheckWhileExternalIdCheckKeepsItsLedgerMeaning() throws Exception {
        Seeded seeded=new Seeded(temp.newFolder().toPath().toRealPath());
        List<String[]> seen=Collections.synchronizedList(new ArrayList<String[]>());
        ExternalJobProbe probe=(externalId,kind)->{
            seen.add(new String[]{externalId,kind});
            return ExternalJobProbe.Result.of("confirmed_done","Success","provider_done",1234567890123L);
        };
        try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
            RuntimeJobsTool tool=seeded.tool(jobs).withExternalJobProbe(probe);
            JsonObject out=object(tool.execute(call("action","reconcile","jobId",seeded.jobId,"expectedExternalId","external-42","previousSha256",SHA)));
            JsonObject check=out.getAsJsonObject("providerCheck");
            assertEquals("providerCheck 只有这四个成员",4,check.entrySet().size());
            assertEquals("confirmed_done",check.get("state").getAsString());
            assertEquals("Success",check.get("providerState").getAsString());
            assertEquals("provider_done",check.get("reason").getAsString());
            assertEquals(1234567890123L,check.get("observedAt").getAsLong());
            assertEquals(1,seen.size());
            assertEquals("拿的是账本里的外部实例号（置 null 之前的 job）","external-42",seen.get(0)[0]);
            assertEquals("作业种类原样传给探针","sql",seen.get(0)[1]);
            out.remove("providerCheck");
            assertEquals("除了多出的 providerCheck，其余与基线逐字节相同",RECONCILE_MATCH,stable(out.toString()));
            assertEquals("externalIdCheck 还是只说账本这一层","matches_ledger_only_not_provider_verified",
                    out.get("externalIdCheck").getAsString());
            assertEquals("提供方说完成也不改本地的完成判定",false,out.get("completionProven").getAsBoolean());

            JsonObject mismatched=object(tool.execute(call("action","reconcile","jobId",seeded.jobId,"expectedExternalId","other-7")));
            assertEquals("mismatch",mismatched.get("externalIdCheck").getAsString());
            assertEquals("外部真值由 providerCheck 承载","confirmed_done",mismatched.getAsJsonObject("providerCheck").get("state").getAsString());
            assertEquals(RECONCILE_MISMATCH,stable(withoutProviderCheck(mismatched)));
            assertEquals(2,seen.size());
        }
    }

    @Test public void inspectAndListNeverRunTheProbe() throws Exception {
        Seeded seeded=new Seeded(temp.newFolder().toPath().toRealPath());
        AtomicInteger calls=new AtomicInteger();
        ExternalJobProbe probe=(externalId,kind)->{calls.incrementAndGet();return ExternalJobProbe.Result.unverifiable("probe_error",1L);};
        try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
            RuntimeJobsTool tool=seeded.tool(jobs).withExternalJobProbe(probe);
            ToolResult inspect=tool.execute(call("action","inspect","jobId",seeded.jobId));
            ToolResult list=tool.execute(call("action","list"));
            assertTrue(inspect.output,inspect.ok);assertTrue(list.output,list.ok);
            assertEquals("挂了探针，inspect 的输出仍与基线逐字节相同",INSPECT,stable(inspect.output));
            assertFalse(inspect.output.contains("providerCheck"));assertFalse(list.output.contains("providerCheck"));
            assertEquals("inspect 和 list 都不碰探针",0,calls.get());
            assertTrue(tool.execute(call("action","reconcile","jobId",seeded.jobId)).ok);
            assertEquals("只有 reconcile 跑探针",1,calls.get());
        }
    }

    @Test public void aFailingProbeNeverCostsLocalEvidenceOrSuccess() throws Exception {
        Seeded seeded=new Seeded(temp.newFolder().toPath().toRealPath());
        ExternalJobProbe[] broken={
                (externalId,kind)->{throw new IllegalStateException("boom http://provider.intra/secret?token=abc");},
                (externalId,kind)->null,
                (externalId,kind)->{throw new UnsupportedOperationException("nope");},
                (externalId,kind)->ExternalJobProbe.Result.of("done!","success","provider_done",1L)};
        String[] labels={"抛运行时异常","返回 null","抛不支持异常","报了一个认不得的状态"};
        for(int i=0;i<broken.length;i++){
            ExternalJobProbe probe=broken[i];String label=labels[i];
            try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
                ToolResult result=seeded.tool(jobs).withExternalJobProbe(probe).execute(call("action","reconcile","jobId",seeded.jobId));
                JsonObject out=object(result);
                assertEquals(label,"unverifiable",out.getAsJsonObject("providerCheck").get("state").getAsString());
                assertEquals(label,4,out.getAsJsonObject("providerCheck").entrySet().size());
                assertFalse("探针抛的异常原文不进模型上下文",result.output.contains("boom")||result.output.contains("secret"));
                out.remove("providerCheck");
                assertEquals("本地证据与基线逐字节相同",RECONCILE,stable(out.toString()));
                assertEquals("stable_observation",out.getAsJsonObject("file").get("state").getAsString());
                assertEquals(SHA,out.getAsJsonObject("file").get("sha256").getAsString());
                assertEquals(seeded.jobId,out.getAsJsonObject("job").get("jobId").getAsString());
                assertEquals("external-42",out.getAsJsonObject("job").get("externalInstanceId").getAsString());
                assertEquals("unknown",out.getAsJsonObject("job").get("status").getAsString());
                assertEquals(false,out.get("completionProven").getAsBoolean());
            }
        }
    }

    @Test public void theModelCannotSupplyAnyAddressOrExtraArgument() {
        AtomicInteger opened=new AtomicInteger(),probed=new AtomicInteger();
        RuntimeJobsTool tool=new RuntimeJobsTool(()->{opened.incrementAndGet();throw new IOException("ledger must not be opened");})
                .withExternalJobProbe((externalId,kind)->{probed.incrementAndGet();return ExternalJobProbe.Result.unverifiable("probe_error",1L);});
        for(String key:new String[]{"url","providerUrl","callbackUrl","template","endpoint","probeUrl","job.probe.urlTemplate",
                "providerCheck","timeoutMs","method"}){
            ToolResult result=tool.execute(call("action","reconcile","jobId","job",key,"http://127.0.0.1:1/x"));
            assertFalse(key,result.ok);
            assertTrue(key+" -> "+result.output,result.output.contains("unsupported argument: "+key));
        }
        assertEquals("参数被拒时不开账本",0,opened.get());
        assertEquals("参数被拒时不碰探针",0,probed.get());
    }

    @Test public void writeLikeActionsStayUnavailableToTheModel() {
        AtomicInteger opened=new AtomicInteger(),probed=new AtomicInteger();
        RuntimeJobsTool tool=new RuntimeJobsTool(()->{opened.incrementAndGet();throw new IOException("ledger must not be opened");})
                .withExternalJobProbe((externalId,kind)->{probed.incrementAndGet();return ExternalJobProbe.Result.unverifiable("probe_error",1L);});
        for(String action:new String[]{"retry","cancel","acknowledge","write","resubmit","kill","probe","promote","Reconcile","RECONCILE",""}){
            ToolResult result=tool.execute(call("action",action,"jobId","job"));
            assertFalse(action,result.ok);
            assertTrue(action+" -> "+result.output,result.output.contains("action must be list/inspect/reconcile"));
        }
        assertEquals(0,opened.get());assertEquals(0,probed.get());
        JsonArray actionArray=new JsonArray();actionArray.add("reconcile");
        JsonObject arrayAction=call("jobId","job");arrayAction.add("action",actionArray);
        assertFalse("数组形式的 action 也拒",tool.execute(arrayAction).ok);
        assertEquals(0,opened.get());assertEquals(0,probed.get());
    }

    @Test public void schemaAndDescriptionAreByteIdenticalToThePreWiringBaseline() {
        RuntimeJobsTool.Factory untouched=()->{throw new IllegalStateException("not reached");};
        RuntimeJobsTool tool=new RuntimeJobsTool(untouched);
        assertEquals(SCHEMA,tool.schema().toString());
        assertEquals(DESCRIPTION,tool.description());
        assertEquals("挂探针不改 Schema",SCHEMA,tool.withExternalJobProbe((a,b)->null).schema().toString());
        ToolRegistry registry=new ToolRegistry();
        RuntimeJobsTool.registerForMainAgent(registry,untouched);
        assertEquals(SCHEMA,registry.get("RuntimeJobs").schema().toString());
        assertEquals(DESCRIPTION,registry.get("RuntimeJobs").description());
    }

    @Test public void assembledFromConfigTheToolReallyAsksTheProvider() throws Exception {
        try(Server provider=new Server()){
            Config config=Config.load(temp.newFolder().toPath());
            assertNull("出厂配置装配不出探针",HttpExternalJobProbe.fromConfig(config));
            config.set("job.probe.enabled","true");
            config.set("job.probe.urlTemplate",provider.template("/jobs/{externalInstanceId}"));
            HttpExternalJobProbe probe=HttpExternalJobProbe.fromConfig(config);
            assertNotNull(probe);
            Seeded seeded=new Seeded(temp.newFolder().toPath().toRealPath());
            try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
                RuntimeJobsTool tool=seeded.tool(jobs).withExternalJobProbe(probe);
                JsonObject out=object(tool.execute(call("action","reconcile","jobId",seeded.jobId,"expectedExternalId","external-42","previousSha256",SHA)));
                JsonObject check=out.getAsJsonObject("providerCheck");
                assertEquals("confirmed_done",check.get("state").getAsString());
                assertEquals("provider_done",check.get("reason").getAsString());
                assertEquals("success",check.get("providerState").getAsString());
                assertEquals("matches_ledger_only_not_provider_verified",out.get("externalIdCheck").getAsString());
                out.remove("providerCheck");
                assertEquals(RECONCILE_MATCH,stable(out.toString()));
            }
            assertEquals(1,provider.hits.get());
            assertEquals("/jobs/external-42",provider.targets.get(0));
            provider.body="{\"status\":\"failed\"}";
            try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
                JsonObject check=object(seeded.tool(jobs).withExternalJobProbe(probe).execute(call("action","reconcile","jobId",seeded.jobId)))
                        .getAsJsonObject("providerCheck");
                assertEquals("unverifiable",check.get("state").getAsString());
                assertEquals("failed",check.get("providerState").getAsString());
            }
            assertEquals(2,provider.hits.get());
            String noExternalId;
            try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
                RuntimeJobRegistry.Handle h=jobs.register("task2",1,1,"sql","no external id",null,false);
                jobs.publish(h,RuntimeJobRegistry.Status.RUNNING,null,null,null,"accepted not completed");noExternalId=h.jobId;
            }
            try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(seeded.ledger)){
                JsonObject out=object(seeded.tool(jobs).withExternalJobProbe(probe).execute(call("action","reconcile","jobId",noExternalId)));
                assertEquals("unverifiable",out.getAsJsonObject("providerCheck").get("state").getAsString());
                assertEquals("missing_external_id",out.getAsJsonObject("providerCheck").get("reason").getAsString());
                assertEquals("no_result_path",out.getAsJsonObject("file").get("state").getAsString());
            }
            assertEquals("账本里没有外部实例号：经真实装配也不向提供方发请求",2,provider.hits.get());
        }
    }

    @Test public void theRealAgentLoopWiresTheProbeOnlyWhenConfigured() throws Exception {
        try(Server provider=new Server()){
            provider.body="{\"status\":\"running\"}";
            ToolResult off=reconcileThroughAgentLoop(temp.newFolder("quiet").toPath(),null);
            assertFalse("出厂配置：真实接线下也没有 providerCheck",off.output.contains("providerCheck"));
            assertEquals("unverified_no_provider_contact",object(off).get("externalIdCheck").getAsString());
            assertEquals("出厂配置：提供方收不到任何请求",0,provider.hits.get());

            Path loud=temp.newFolder("loud").toPath();
            Config config=Config.load(loud);
            config.set("job.probe.enabled","true");
            config.set("job.probe.urlTemplate",provider.template("/jobs/{externalInstanceId}"));
            JsonObject on=object(reconcileThroughAgentLoop(loud,config));
            JsonObject check=on.getAsJsonObject("providerCheck");
            assertEquals("still_running",check.get("state").getAsString());
            assertEquals("provider_running",check.get("reason").getAsString());
            assertEquals("running",check.get("providerState").getAsString());
            assertEquals("external-42",on.getAsJsonObject("job").get("externalInstanceId").getAsString());
            assertEquals("打开开关：真实接线打到了测试用的回环服务",1,provider.hits.get());
            assertEquals("/jobs/external-42",provider.targets.get(0));
            assertFalse("模型看不到地址",on.toString().contains("127.0.0.1"));
        }
    }

    /** 与 RuntimeWorkbenchWiringTest 同一套夹具：真实 AgentLoop 装配工具表，从表里取 RuntimeJobs 执行 reconcile。 */
    private ToolResult reconcileThroughAgentLoop(Path root,Config config) throws Exception {
        ToolRegistry registry=new ToolRegistry();
        Session session=Session.create(root.toString(),"fake");
        session.taskState.begin("核对原始作业",true);
        String jobId;
        try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(root.resolve(".minion/runtime-jobs/"+session.id+".json"))){
            RuntimeJobRegistry.Handle h=jobs.register("task",2,3,"sql","external job",null,false);
            jobs.publish(h,RuntimeJobRegistry.Status.RUNNING,"external-42",null,null,"accepted not completed");jobId=h.jobId;
        }
        AgentLoop loop=new AgentLoop(new FakeLlmClient(),registry,new SystemPromptBuilder(null),
                new ConfirmGate(config==null?Config.load(root):config,new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(),null,new Workspace(root.toString()),session);
        try{
            ToolResult result=registry.get("RuntimeJobs").execute(call("action","reconcile","jobId",jobId));
            assertNotNull("账本由循环自己打开",loop.peekRuntimeJobs());
            return result;
        }finally{loop.shutdown();}
    }

    private static String withoutProviderCheck(JsonObject out){
        out.remove("providerCheck");return stable(out.toString());
    }

    private static String sha(String text) throws Exception {
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder out=new StringBuilder();for(byte b:digest)out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
}
