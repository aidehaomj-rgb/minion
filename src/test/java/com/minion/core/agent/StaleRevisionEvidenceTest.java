package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.WriteTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** 2026-12-17 审计 P1-1：旧修订的回执不能单独证明新修订已交付。
 *  核验器（这里用脚本让它故意答 completed）拿旧回执当新要求的交付时，程序的兜底要拦下。 */
public class StaleRevisionEvidenceTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path root;
    private AgentLoop loop;
    private FakeLlmClient llm;
    private final Map<Integer,Runnable> beforeRequest=new HashMap<Integer,Runnable>();
    private int id;

    @Before public void setup() throws Exception {
        root=tmp.newFolder("ws").toPath();
        Workspace workspace=new Workspace(root.toString());
        llm=new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages,List<JsonObject> tools,StreamHandler handler)throws LlmException {
                Runnable before=beforeRequest.remove(requests.size());
                if(before!=null)before.run();
                super.streamChat(messages,tools,handler);
            }
        };
        ToolRegistry registry=new ToolRegistry();
        registry.register(new ReadTool(workspace));
        registry.register(new WriteTool(workspace));
        loop=new AgentLoop(llm,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,
                workspace,Session.create(workspace.workDir(),"fake"));
    }

    @After public void cleanup(){loop.shutdown();}

    // ---------- StopGate 一层：统一的适用性判定 ----------

    private JsonObject facts(long revision) {
        JsonObject facts=new JsonObject();facts.addProperty("instructionRevision",revision);return facts;
    }
    private JsonObject file(String key,String path,String recorded,String actual) {
        JsonObject file=new JsonObject();file.addProperty("path",path);file.addProperty("status","present");
        file.addProperty("recordedSha256",recorded);file.addProperty("actualSha256",actual);return file;
    }
    private StopGate.Snapshot snapshot(JsonObject facts,List<StopGate.Receipt> receipts,String goal) {
        return new StopGate.Snapshot("task",goal,Collections.emptyList(),facts,receipts,"B.txt 已生成并交付。","");
    }
    private StopGate.Receipt oldWrite(long revision,String path,String sha) {
        StopGate.Receipt write=new StopGate.Receipt("evidence:0","Write","",ToolResult.success("写入成功"),Boolean.TRUE);
        write.revision=revision;
        if(path!=null){write.file=new FileEvidence();write.file.path=path;write.file.sha256=sha;}
        return write;
    }
    private StopGate.Receipt read(long revision,String path) {
        StopGate.Receipt read=new StopGate.Receipt("tool:read","Read","{\"path\":\""+path+"\"}",ToolResult.success("内容"),Boolean.FALSE);
        read.revision=revision;return read;
    }
    private JsonObject review(StopGate.Snapshot s,String status,String kind,String... refs) {
        JsonObject o=new JsonObject();o.addProperty("taskId",s.id);o.addProperty("ticket",s.ticket);o.addProperty("version",s.version);
        o.addProperty("status",status);o.addProperty("kind",kind);o.addProperty("reason","脚本核验");o.addProperty("nextStep","核对文件");
        JsonArray evidence=new JsonArray();for(String ref:refs)evidence.add(ref);o.add("evidence",evidence);return o;
    }

    /** 审计的复现：当前修订 = 2，只有修订 = 1 的旧 Write 成功回执，核验器答 completed → 以前会得到 completed/valid/reviewer */
    @Test public void anOldWriteAloneCannotProveTheNewRevisionIsComplete() {
        JsonObject facts=facts(2);JsonArray outputs=new JsonArray();outputs.add(file("outputFiles","A.txt","h1","h1"));facts.add("outputFiles",outputs);
        StopGate.Snapshot s=snapshot(facts,Collections.singletonList(oldWrite(1,"A.txt","h1")),"生成 A.txt，之后改为生成 B.txt");
        StopGate.Decision d=StopGate.parse(s,review(s,"completed","task","reply","evidence:0").toString());
        assertEquals("continue",d.status);assertTrue(d.valid);assertEquals("reviewer",d.source);
        assertTrue(d.reason,d.reason.contains("旧修订"));
        assertTrue(d.nextStep,d.nextStep.contains("不要重复执行有副作用的旧操作"));
        assertFalse(s.hasSuccessfulMutation());
    }

    /** 用户明确替换 / 取消了范围：A 还原样在磁盘上也一样不算——新要求得有自己的证据 */
    @Test public void aReplacedScopeInvalidatesEarlierReceiptsEvenWhenTheOldFileIsIntact() {
        JsonObject facts=facts(2);facts.addProperty("scopeReplacedAtRevision",2);
        JsonArray outputs=new JsonArray();outputs.add(file("outputFiles","A.txt","h1","h1"));facts.add("outputFiles",outputs);
        List<StopGate.Receipt> receipts=Arrays.asList(oldWrite(1,"A.txt","h1"),read(2,"A.txt"));
        StopGate.Snapshot s=snapshot(facts,receipts,"生成 A.txt，之后改为生成 B.txt");
        StopGate.Decision d=StopGate.parse(s,review(s,"completed","task","reply","tool:read","evidence:0").toString());
        assertEquals("continue",d.status);assertTrue(d.reason,d.reason.contains("替换或取消范围"));
        assertFalse(s.hasSuccessfulMutation());
    }

    /** 追加式补充：当前修订下已有自己的成功操作，旧写入的文件当前哈希没变 → 旧回执重新算数（不必重写 A） */
    @Test public void anIntactOldWriteCountsAgainUnderAnAdditiveSupplement() {
        JsonObject facts=facts(2);JsonArray outputs=new JsonArray();outputs.add(file("outputFiles","A.txt","h1","h1"));facts.add("outputFiles",outputs);
        List<StopGate.Receipt> receipts=Arrays.asList(oldWrite(1,"A.txt","h1"),read(2,"A.txt"));
        StopGate.Snapshot s=snapshot(facts,receipts,"生成 A.txt 并核对内容");
        StopGate.Decision d=StopGate.parse(s,review(s,"completed","task","reply","evidence:0").toString());
        assertEquals("completed",d.status);assertTrue(s.hasSuccessfulMutation());
        // 同样条件下只是少了当前修订下的操作：旧回执不能单独满足新修订
        assertFalse(snapshot(facts,Collections.singletonList(oldWrite(1,"A.txt","h1")),"生成 A.txt 并核对内容").hasSuccessfulMutation());
    }

    /** 旧写入的文件后来变了：旧回执不再证明任何当前状态 */
    @Test public void anOldWriteWhoseFileChangedIsNotProofAnyMore() {
        JsonObject facts=facts(2);JsonArray known=new JsonArray();known.add(file("knownFiles","A.txt","h1","h2"));facts.add("knownFiles",known);
        List<StopGate.Receipt> receipts=Arrays.asList(oldWrite(1,"A.txt","h1"),read(2,"A.txt"));
        StopGate.Snapshot s=snapshot(facts,receipts,"生成 A.txt 并核对内容");
        StopGate.Decision d=StopGate.parse(s,review(s,"completed","task","reply","evidence:0").toString());
        assertEquals("continue",d.status);assertTrue(d.reason,d.reason.contains("已变更、缺失或无法核验"));
        assertFalse(s.hasSuccessfulMutation());
    }

    /** 普通回答的快路径：本回合里修订号较旧的成功回执不再直接算数 */
    @Test public void theFastPathIgnoresWorkDoneUnderAnEarlierRevision() {
        StopGate.Snapshot s=snapshot(facts(2),Collections.<StopGate.Receipt>emptyList(),"生成 A.txt 并核对内容");
        StopGate.Receipt write=new StopGate.Receipt("tool:write","Write","{\"path\":\"A.txt\"}",ToolResult.success("ok"),Boolean.TRUE);write.revision=1L;
        StopGate.Receipt todo=new StopGate.Receipt("tool:todo","TodoWrite","{}",ToolResult.success("ok"));todo.revision=2L;
        assertFalse(s.hasApplicableSuccessfulWork(Collections.singletonList(write)));
        assertFalse("控制面的调用不算实际操作",s.hasApplicableSuccessfulWork(Collections.singletonList(todo)));
        assertTrue(s.hasApplicableSuccessfulWork(Arrays.asList(write,read(2,"A.txt"))));
        assertTrue("修订没变时照旧",snapshot(facts(1),Collections.<StopGate.Receipt>emptyList(),"生成 A.txt")
                .hasApplicableSuccessfulWork(Collections.singletonList(write)));
    }

    /** 没有修订事实的快照（子 Agent、不带修订的调用方）沿用旧口径：只认同样不带修订号的回执 */
    @Test public void snapshotsWithoutRevisionFactsOnlyTrustReceiptsWithoutARevision() {
        StopGate.Snapshot s=snapshot(new JsonObject(),Collections.<StopGate.Receipt>emptyList(),"生成 A.txt");
        StopGate.Receipt legacy=new StopGate.Receipt("tool:write","Write","{}",ToolResult.success("ok"),Boolean.TRUE);
        assertTrue(s.hasApplicableSuccessfulWork(Collections.singletonList(legacy)));
        assertFalse(s.hasApplicableSuccessfulWork(Collections.singletonList(oldWrite(1,"A.txt","h1"))));
    }

    /** 什么样的补充让此前的回执不再直接算数——只看证据适用性，不动交付合同 */
    @Test public void onlyExplicitReplacementsOrCancellationsSupersedeEarlierEvidence() {
        for(String text:new String[]{"改为生成 B.txt","改成生成 B.txt","任务改为只做 B","取消之前的开发任务",
                "方案 A 不行，改成用 Python 实现","不要 A 了，生成 B","不用写报告了，直接告诉我结论","改用 Chrome 109 验收"})
            assertTrue("「"+text+"」",CompletionContract.supersedesPriorEvidence(text));
        for(String text:new String[]{"另外说明一下内容","不要修改原始数据","注意编码规范","把第二段改一下","再核对一遍","谢谢，辛苦了",
                "不要修改原始数据，只读取分析","标题改成红色"})
            assertFalse("「"+text+"」",CompletionContract.supersedesPriorEvidence(text));
    }

    // ---------- StopAdjudicator 一层：真实的任务台账 ----------

    private StopGate.Snapshot adjudicated(String candidate,List<StopGate.Receipt> current,int historicalCount) throws Exception {
        Method m=AgentLoop.class.getDeclaredMethod("stopSnapshot",String.class,List.class,int.class,int.class);
        m.setAccessible(true);
        return (StopGate.Snapshot)m.invoke(loop,candidate,current,historicalCount,0);
    }
    private JsonObject factsOf(StopGate.Snapshot s) {
        return JsonParser.parseString(s.input).getAsJsonObject().getAsJsonObject("facts");
    }
    private TaskState state(){return loop.session().taskState;}
    private Path file(String name,String content) throws Exception {
        Path p=root.resolve(name);Files.createDirectories(p.getParent());
        Files.write(p,content.getBytes(StandardCharsets.UTF_8));return p;
    }
    private TaskState.Evidence writeEvidence(Path path,long revision) throws Exception {
        TaskState.Evidence e=new TaskState.Evidence();e.taskId=state().id;e.scope="root";e.tool="Write";e.success=true;
        e.result="成功";e.mutation=true;e.revision=revision;e.file=FileEvidence.capture(path);return e;
    }

    @Test public void theAdjudicatorReportsTheReplacedScopeAndTheOldWriteStopsCounting() throws Exception {
        state().begin("生成 A.txt 并交付",false);
        long rev=state().revision();
        state().evidence.add(writeEvidence(file("A.txt","A 的内容"),rev));
        state().addGuidance("改为生成 B.txt。");
        StopGate.Snapshot s=adjudicated("B.txt 已生成并交付。",new ArrayList<StopGate.Receipt>(),1);
        assertEquals(2,factsOf(s).get("scopeReplacedAtRevision").getAsLong());
        assertEquals(2,factsOf(s).get("instructionRevision").getAsLong());
        assertFalse(s.hasSuccessfulMutation());
        s=adjudicated("B.txt 已生成并交付。",Collections.singletonList(read(2,"A.txt")),1);
        assertFalse("当前修订下读过 A 也不行：范围已经替换",s.hasSuccessfulMutation());
    }

    @Test public void theAdjudicatorLetsAnIntactOldWriteCountAgainUnderAnAdditiveSupplement() throws Exception {
        state().begin("生成 A.txt 并交付",false);
        long rev=state().revision();
        Path a=file("A.txt","A 的内容");
        state().evidence.add(writeEvidence(a,rev));
        state().addGuidance("另外说明一下 A 的内容。");
        assertEquals("追加式补充不算替换",0,factsOf(adjudicated("说明",new ArrayList<StopGate.Receipt>(),1)).get("scopeReplacedAtRevision").getAsLong());
        assertFalse("当前修订下还没有任何操作",adjudicated("说明",new ArrayList<StopGate.Receipt>(),1).hasSuccessfulMutation());
        assertTrue("当前修订下读过、文件没变",adjudicated("说明",Collections.singletonList(read(2,"A.txt")),1).hasSuccessfulMutation());
        Files.write(a,"被改过的内容".getBytes(StandardCharsets.UTF_8));
        assertFalse("文件变了就不再算",adjudicated("说明",Collections.singletonList(read(2,"A.txt")),1).hasSuccessfulMutation());
    }

    // ---------- 主循环端到端：审计要求的回归 ----------

    private void tool(String name,String arguments,Runnable before) {
        ToolCall call=new ToolCall();call.id="test"+(++id);call.name=name;call.arguments=arguments;
        if(before!=null)beforeRequest.put(id-1,before);
        llm.addTurnWithTools(Collections.singletonList(call),null);
    }
    private String result(){return loop.session().taskState.stopDecision==null?loop.session().taskState.pauseReason:loop.session().taskState.stopDecision.reason;}

    /** 旧写入 A → 用户改为生成 B → B 没生成 → 核验器误答 completed → 不得 completed */
    @Test public void anOldWriteCannotCompleteAGoalTheUserReplacedMidRun() throws Exception {
        tool("Write","{\"path\":\"A.txt\",\"content\":\"A 的内容\"}",null);
        beforeRequest.put(1,()->loop.offerSupplement("改为生成 B.txt。"));
        for(int i=0;i<8;i++)llm.addTurn("B.txt 已生成并交付。\n"+AgentLoop.TASK_COMPLETE_MARKER);
        for(int i=0;i<8;i++)llm.stopStatuses.add("completed");
        llm.stopKind="task";   // 核验器把旧 Write 的回执当成 B 的交付
        loop.runUserTurn("生成 A.txt 并交付");
        assertFalse(result(),loop.lastTurnSucceeded());
        assertEquals("continue",loop.session().taskState.stopDecision.status);
        assertTrue(result(),result().contains("替换或取消范围"));
        assertEquals(2,state().revision());
        assertTrue(Files.isRegularFile(root.resolve("A.txt")));assertFalse(Files.exists(root.resolve("B.txt")));
    }

    /** 普通回答的快路径（不经核验的直接交付）：只读类目标、修订在回合中途推进——不能凭修订 1 的那次读取直接交付 */
    @Test public void theDirectAnswerPathNeedsWorkFromTheCurrentRevision() throws Exception {
        file("A.txt","A 的内容");
        tool("Read","{\"path\":\"A.txt\"}",null);
        beforeRequest.put(1,()->loop.offerSupplement("另外注意用中文回答。"));
        llm.addTurn("A.txt 的内容已经总结好了。\n"+AgentLoop.TASK_COMPLETE_MARKER);
        llm.addTurn("A.txt 的内容已经总结好了。\n"+AgentLoop.TASK_COMPLETE_MARKER);
        tool("Read","{\"path\":\"A.txt\"}",null);
        llm.addTurn("A.txt 的内容已经总结好了。\n"+AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("读取 A.txt 并总结");
        assertTrue(result(),loop.lastTurnSucceeded());
        assertEquals("修订推进之后、当前修订下还没有操作：没有直接交付，送了核验、被改判继续",1,llm.stopReviewRequests.size());
        assertEquals("normal_answer",loop.session().taskState.stopDecision.source);
        assertEquals(5,llm.requests.size());
    }
}
