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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 完成合同里的交付物（开发说明 §10.3 第 4–6 步，2026-12-17 审计修复第三批）：用户点名要的交付物。
 *  以前只看「要不要操作、要不要改东西」两个布尔值——多文件交付缺一个、要了测试没测试、说好分几部分只给了一段，
 *  一个成功回执就能走不经核验的快路径直出完成。现在：点名要的文件 / 测试没有证据、分几部分的回答不够数，三条不经核验的快路径
 *  （本轮有变更证据直接交付、本地强证据复用、核验器故障时纯回答按本地回答完成）都不放行，往下交给核验器按语义核对；
 *  核验器的输入里带逐项的 accounted 标记。目标里的文件名常是随口说的，核验器说完成时程序不按字面改判。 */
public class MultiDeliverableCompletionTest {
    private static final String GOAL="生成 a.md 和 b.md 并核对内容";
    private static final String CLAIM="a.md 和 b.md 都已生成并交付。";
    private static final String WRITE_A="{\"path\":\"C:/ws/a.md\",\"content\":\"A 的内容\"}";
    private static final String WRITE_B="{\"path\":\"C:/ws/b.md\",\"content\":\"B 的内容\"}";
    private int id;

    // ---------- StopGate 一层 ----------

    private JsonObject facts(long revision) {
        JsonObject facts=new JsonObject();facts.addProperty("instructionRevision",revision);return facts;
    }
    private JsonObject present(String path) {
        JsonObject file=new JsonObject();file.addProperty("path",path);file.addProperty("status","present");
        file.addProperty("recordedSha256","h1");file.addProperty("actualSha256","h1");return file;
    }
    private StopGate.Snapshot snapshot(String goal,List<StopGate.Receipt> receipts,JsonObject facts,String candidate) {
        return new StopGate.Snapshot("task",goal,Collections.<String>emptyList(),facts,receipts,candidate,"");
    }
    private StopGate.Snapshot snapshot(List<StopGate.Receipt> receipts,JsonObject facts) {
        return snapshot(GOAL,receipts,facts,CLAIM);
    }
    private StopGate.Receipt receipt(String tool,String args,long revision,boolean mutation,ToolResult result) {
        StopGate.Receipt r=new StopGate.Receipt("tool:"+(++id),tool,args,result,Boolean.valueOf(mutation));r.revision=revision;return r;
    }
    private StopGate.Receipt ok(String tool,String args,long revision,boolean mutation) {
        return receipt(tool,args,revision,mutation,ToolResult.success("完成"));
    }
    private JsonObject review(StopGate.Snapshot s,String status,String kind,String... refs) {
        JsonObject o=new JsonObject();o.addProperty("taskId",s.id);o.addProperty("ticket",s.ticket);o.addProperty("version",s.version);
        o.addProperty("status",status);o.addProperty("kind",kind);o.addProperty("reason","脚本核验");o.addProperty("nextStep","核对文件");
        JsonArray evidence=new JsonArray();for(String ref:refs)evidence.add(ref);o.add("evidence",evidence);return o;
    }

    @Test public void aNamedFileWithoutAnyEvidenceClosesTheLocalEvidenceFastPath() {
        StopGate.Snapshot one=snapshot(Collections.singletonList(ok("Write",WRITE_A,1,true)),facts(1));
        assertEquals(1,one.missingDeliverables().size());
        assertTrue(one.missingDeliverables().get(0),one.missingDeliverables().get(0).startsWith("文件 b.md"));
        assertFalse(one.deliverablesSatisfied(CLAIM));
        // 本地强证据快路径（「当前修订的验收证据仍有效，直接复用」）同样过不了
        assertNull(StopGate.locallyCompleted(one,Collections.singletonList("proof")));
        // b.md 有了证据：这一道过了，原来怎么走还怎么走
        StopGate.Snapshot both=snapshot(Arrays.asList(ok("Write",WRITE_A,1,true),ok("Write",WRITE_B,1,true)),facts(1));
        assertTrue(both.missingDeliverables().isEmpty());assertTrue(both.deliverablesSatisfied(CLAIM));
        assertNotNull(StopGate.locallyCompleted(both,Collections.singletonList("proof")));
    }

    @Test public void onlyRealEvidenceOfTheFileCounts() {
        StopGate.Receipt wroteA=ok("Write",WRITE_A,1,true);
        List<StopGate.Receipt> onlyA=Collections.singletonList(wroteA);
        // 读回来、子 Agent 的结果里点到、登记了文件版本的历史回执：算
        assertTrue(snapshot(Arrays.asList(wroteA,ok("Read","{\"path\":\"C:/ws/b.md\"}",1,false)),facts(1)).missingDeliverables().isEmpty());
        assertTrue(snapshot(Arrays.asList(wroteA,receipt("task","{\"assignment\":\"生成 a.md 和 b.md\"}",1,false,
                ToolResult.success("子任务完成，已写入 C:/ws/b.md"))),facts(1)).missingDeliverables().isEmpty());
        StopGate.Receipt registered=receipt("Write","",1,true,ToolResult.success("ok"));
        registered.file=new FileEvidence();registered.file.path="C:/ws/b.md";registered.file.sha256="h1";
        assertTrue(snapshot(Arrays.asList(wroteA,registered),facts(1)).missingDeliverables().isEmpty());
        // 派活的参数里带到（任务说明把目标原样带一遍）、写进别的文件的正文里、读出来的正文里提到、别的名字的一部分（data.md 不是 a.md）、失败的收据：都不算
        assertEquals(1,snapshot(Arrays.asList(wroteA,ok("task","{\"assignment\":\"生成 a.md 和 b.md\"}",1,false)),facts(1)).missingDeliverables().size());
        assertEquals(1,snapshot(Arrays.asList(wroteA,ok("Write","{\"path\":\"C:/ws/a.md\",\"content\":\"详细内容见 b.md\"}",1,true)),facts(1)).missingDeliverables().size());
        assertEquals(1,snapshot(Arrays.asList(wroteA,receipt("Read","{\"path\":\"C:/ws/a.md\"}",1,false,ToolResult.success("A 的内容，详见 b.md"))),
                facts(1)).missingDeliverables().size());
        assertEquals(1,snapshot("生成 a.md 并核对内容",Collections.singletonList(ok("Write","{\"path\":\"C:/ws/data.md\",\"content\":\"A\"}",1,true)),
                facts(1),"a.md 已生成。").missingDeliverables().size());
        assertEquals(1,snapshot(Arrays.asList(wroteA,receipt("Read","{\"path\":\"C:/ws/b.md\"}",1,false,ToolResult.error("文件不存在"))),
                facts(1)).missingDeliverables().size());
        // 此刻在磁盘上的文件事实：算
        JsonObject facts=facts(1);JsonArray outputs=new JsonArray();outputs.add(present("C:\\ws\\b.md"));facts.add("outputFiles",outputs);
        assertTrue(snapshot(onlyA,facts).missingDeliverables().isEmpty());
    }

    @Test public void evidenceFromBeforeAScopeReplacementDoesNotAccountForTheNewDeliverables() {
        // 当前修订 2，b.md 只在修订 1 动过，之后用户换过范围：不算；文件此刻在磁盘上才算
        JsonObject facts=facts(2);facts.addProperty("scopeReplacedAtRevision",2);
        List<StopGate.Receipt> receipts=Arrays.asList(ok("Write",WRITE_A,2,true),ok("Write",WRITE_B,1,true));
        StopGate.Snapshot stale=snapshot("改为生成 a.md 和 b.md",receipts,facts,CLAIM);
        assertEquals(1,stale.missingDeliverables().size());assertTrue(stale.missingDeliverables().get(0).contains("b.md"));
        JsonArray outputs=new JsonArray();outputs.add(present("C:/ws/b.md"));facts.add("outputFiles",outputs);
        assertTrue(snapshot("改为生成 a.md 和 b.md",receipts,facts,CLAIM).missingDeliverables().isEmpty());
    }

    @Test public void requiredTestsNeedATestReceiptNotAMention() {
        String goal="修复登录 bug 并编写测试";
        StopGate.Receipt edit=ok("Edit","{\"path\":\"C:/ws/src/login.py\",\"oldText\":\"a\",\"newText\":\"b\"}",1,true);
        StopGate.Snapshot s=snapshot(goal,Collections.singletonList(edit),facts(1),"登录 bug 已修复。");
        assertEquals(1,s.missingDeliverables().size());assertTrue(s.missingDeliverables().get(0).startsWith("测试"));
        assertFalse(s.deliverablesSatisfied("登录 bug 已修复。"));
        assertNull(StopGate.locallyCompleted(s,Collections.singletonList("proof")));
        // 代码修改后的通过运行回执才算；只写测试但未获明确豁免仍不算
        for(StopGate.Receipt test:Arrays.asList(
                ok("Bash","{\"command\":\"mvn test\"}",1,false),
                ok("Bash","{\"command\":\"python -m pytest tests/\"}",1,false)))
            assertTrue(snapshot(goal,Arrays.asList(edit,test),facts(1),"登录 bug 已修复。").missingDeliverables().isEmpty());
        StopGate.Receipt writeOnly=ok("Write","{\"path\":\"C:/ws/tests/test_login.py\",\"content\":\"def test_login(): pass\"}",1,true);
        assertFalse(snapshot(goal,Arrays.asList(edit,writeOnly),facts(1),"登录 bug 已修复。").deliverablesSatisfied("登录 bug 已修复。"));
        // 正文里提到测试（哪怕提到 tests/ 目录的路径）、列了目录：不算
        for(StopGate.Receipt notTest:Arrays.asList(
                ok("Write","{\"path\":\"C:/ws/README.md\",\"content\":\"运行 pytest tests/\"}",1,true),
                ok("Write","{\"path\":\"C:/ws/README.md\",\"content\":\"单元测试放在 src/tests/ 下，用 pytest 跑\"}",1,true),
                ok("Write","{\"path\":\"C:/ws/notes.md\",\"content\":\"见 tests/foo.py\"}",1,true),
                ok("Bash","{\"command\":\"ls\"}",1,false)))
            assertEquals(1,snapshot(goal,Arrays.asList(edit,notTest),facts(1),"登录 bug 已修复。").missingDeliverables().size());
    }

    @Test public void theReviewerGetsTheListAndIsNotOverruledOnFileNames() {
        StopGate.Receipt wroteA=ok("Write",WRITE_A,1,true);
        StopGate.Snapshot one=snapshot(Collections.singletonList(wroteA),facts(1));
        JsonObject contract=JsonParser.parseString(one.input).getAsJsonObject().getAsJsonObject("completionContract");
        assertNotNull("核验器输入里要有交付物清单",contract.get("deliverables"));
        JsonObject deliverables=contract.getAsJsonObject("deliverables");
        assertEquals("[{\"name\":\"a.md\",\"accounted\":true},{\"name\":\"b.md\",\"accounted\":false}]",deliverables.get("files").toString());
        assertFalse(deliverables.get("tests").getAsBoolean());
        // 程序不按字面改判核验器（目标里的文件名可能是随口说的）：核验器说完成就是完成，它得自己按 accounted 标记核对
        StopGate.Decision done=StopGate.parse(one,review(one,"completed","task",wroteA.ref,"reply").toString());
        assertEquals("completed",done.status);assertTrue(done.valid);assertEquals("reviewer",done.source);
        // 要了测试：清单里写明有没有测试证据
        StopGate.Snapshot tests=snapshot("修复登录 bug 并编写测试",Collections.singletonList(
                ok("Edit","{\"path\":\"C:/ws/src/login.py\"}",1,true)),facts(1),"登录 bug 已修复。");
        assertEquals("{\"files\":[],\"tests\":true,\"testRunRequired\":true,\"testRunPassed\":false,\"testsStale\":false,\"lastTestFailed\":false,\"testsEvidenced\":false}",JsonParser.parseString(tests.input).getAsJsonObject()
                .getAsJsonObject("completionContract").getAsJsonObject("deliverables").toString());
        // 说了数量的：只列出来
        StopGate.Snapshot counted=snapshot("生成三个文件",new ArrayList<StopGate.Receipt>(),facts(1),"三个文件已生成。");
        assertEquals("{\"files\":[],\"fileCount\":3,\"tests\":false}",JsonParser.parseString(counted.input).getAsJsonObject()
                .getAsJsonObject("completionContract").getAsJsonObject("deliverables").toString());
        StopGate.Snapshot parts=snapshot("分三项解释，不要修改文件",new ArrayList<StopGate.Receipt>(),facts(1),"三项说明。");
        assertEquals("{\"files\":[],\"answerParts\":3,\"tests\":false}",JsonParser.parseString(parts.input).getAsJsonObject()
                .getAsJsonObject("completionContract").getAsJsonObject("deliverables").toString());
        assertTrue(StopGate.SYSTEM.contains("completionContract.deliverables"));
        assertTrue(StopGate.SYSTEM.contains("不扩大范围"));
    }

    @Test public void anAnswerWithFewerPartsThanAskedIsNotDeliveredDirectly() {
        String goal="分三项解释，不要修改文件";
        String one="第一项：解释机制。",two=one+"\n\n第二项：说明风险。",three=two+"\n\n第三项：给出边界。";
        List<StopGate.Receipt> none=Collections.<StopGate.Receipt>emptyList();
        StopGate.Snapshot s1=snapshot(goal,none,facts(1),one),s2=snapshot(goal,none,facts(1),two),s3=snapshot(goal,none,facts(1),three);
        assertFalse(s3.contract.action);assertEquals(3,s3.deliverables.parts);
        assertTrue(s3.missingDeliverables().isEmpty());            // 数量不在本地硬卡
        assertTrue(s1.answerPartsMissing(one));assertEquals(1,s1.partsSeen(one));
        assertTrue(s2.answerPartsMissing(two));assertEquals(2,s2.partsSeen(two));
        assertFalse(s3.answerPartsMissing(three));assertEquals(3,s3.partsSeen(three));
        assertFalse(s2.deliverablesSatisfied(two));assertTrue(s3.deliverablesSatisfied(three));
        // 核验器故障时的「纯回答按本地回答完成」也不能放行不够数的回答
        assertFalse(StopGate.pureAnswerMayCompleteLocally(s2,two,none,false,true));
        assertTrue(StopGate.pureAnswerMayCompleteLocally(s3,three,none,false,true));
        // 之前已经交付过的部分算数：前两段交过了，这一段是第三段
        JsonObject facts=facts(1);JsonArray earlier=new JsonArray();
        for(String text:new String[]{one,two}) {
            JsonObject part=new JsonObject();part.addProperty("text",text);part.addProperty("truncated",false);earlier.add(part);
        }
        facts.add("earlierDeliveredReplies",earlier);
        StopGate.Snapshot third=snapshot(goal,none,facts,"第三项：给出边界。");
        assertFalse(third.answerPartsMissing("第三项：给出边界。"));assertEquals(3,third.partsSeen("第三项：给出边界。"));
    }

    @Test public void partsAreCountedByHeadingsNumbersBulletsOrParagraphs() {
        assertEquals(3,StopGate.Snapshot.countParts("## 一\n正文\n\n## 二\n正文\n\n## 三\n正文"));
        assertEquals(3,StopGate.Snapshot.countParts("1. 甲\n2. 乙\n3. 丙"));
        assertEquals(2,StopGate.Snapshot.countParts("- 甲\n- 乙"));
        assertEquals(3,StopGate.Snapshot.countParts("甲。\n\n乙。\n\n丙。"));
        assertEquals(1,StopGate.Snapshot.countParts("只有一段。"));
        assertEquals(0,StopGate.Snapshot.countParts(""));
    }

    // ---------- 主循环端到端 ----------

    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path root;
    private AgentLoop loop;
    private FakeLlmClient llm;

    @Before public void setup() throws Exception {
        root=tmp.newFolder("ws").toPath();
        Workspace workspace=new Workspace(root.toString());
        llm=new FakeLlmClient();
        ToolRegistry registry=new ToolRegistry();
        registry.register(new ReadTool(workspace));
        registry.register(new WriteTool(workspace));
        loop=new AgentLoop(llm,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,
                workspace,Session.create(workspace.workDir(),"fake"));
    }
    @After public void cleanup(){loop.shutdown();}

    private static final String DONE=CLAIM+"\n"+AgentLoop.TASK_COMPLETE_MARKER;
    private void tool(String name,String arguments) {
        ToolCall call=new ToolCall();call.id="test"+(++id);call.name=name;call.arguments=arguments;
        llm.addTurnWithTools(Collections.singletonList(call),null);
    }
    private String result() {
        return loop.session().taskState.stopDecision==null?loop.session().taskState.pauseReason:loop.session().taskState.stopDecision.reason;
    }
    private String source(){return loop.session().taskState.stopDecision==null?"":loop.session().taskState.stopDecision.source;}
    private JsonObject reviewInput(int index) {
        return JsonParser.parseString(llm.stopReviewRequests.get(index)).getAsJsonObject();
    }

    /** 以前：a.md 刚写完、哈希没变，「本轮已有成功变更证据」就不送核验直接交付，b.md 根本没写。
     *  现在：b.md 没证据，快路径不放行，送核验（核验器拿得到逐项清单）；补写之后才交付 */
    @Test public void anUntouchedNamedFileIsNotDeliveredByTheFastPathUntilItExists() throws Exception {
        tool("Write","{\"path\":\"a.md\",\"content\":\"A 的内容\"}");
        llm.addTurn(DONE);
        tool("Write","{\"path\":\"b.md\",\"content\":\"B 的内容\"}");
        for(int i=0;i<6;i++)llm.addTurn(DONE);
        for(int i=0;i<6;i++)llm.stopStatuses.add("continue");
        llm.stopKind="task";
        loop.runUserTurn(GOAL);
        assertTrue(result(),loop.lastTurnSucceeded());
        assertTrue(Files.isRegularFile(root.resolve("a.md")));assertTrue(Files.isRegularFile(root.resolve("b.md")));
        assertEquals("缺 b.md 的那一次没有走快路径：送了核验、被要求继续，补写 b.md 之后才交付",4,llm.requests.size());
        assertEquals(1,llm.stopReviewRequests.size());
        String contract=reviewInput(0).getAsJsonObject("completionContract").toString();
        assertTrue(contract,contract.contains("\"deliverables\""));
        assertTrue(contract,contract.contains("[{\"name\":\"a.md\",\"accounted\":true},{\"name\":\"b.md\",\"accounted\":false}]"));
    }

    /** 模型一口咬定都交付了、b.md 其实没动、核验器按清单不放行：一直完不成，预算用尽后停下，不标完成 */
    @Test public void aClaimedDeliveryWithAnUntouchedFileNeverCompletesWhileTheReviewerHoldsTheList() throws Exception {
        tool("Write","{\"path\":\"a.md\",\"content\":\"A 的内容\"}");
        for(int i=0;i<8;i++)llm.addTurn(DONE);
        for(int i=0;i<8;i++)llm.stopStatuses.add("continue");
        llm.stopKind="task";
        loop.runUserTurn(GOAL);
        assertFalse(result(),loop.lastTurnSucceeded());
        assertEquals("continue",loop.session().taskState.stopDecision.status);
        assertTrue("每一轮都是核验器按清单不放行（同一份证据上复用它的结论）",
                "reviewer".equals(source())||"unchanged_review".equals(source()));
        assertTrue("每一轮都是核验器按清单不放行",llm.stopReviewRequests.size()>=1);
        String contract=reviewInput(0).get("completionContract").toString();
        assertTrue(contract,contract.contains("{\"name\":\"b.md\",\"accounted\":false}"));
        assertFalse(Files.exists(root.resolve("b.md")));
    }

    /** 说好分三项、每段只给一项：不够数的两段不直接交付、送核验（不强迫调工具）；第三段够了数直接交付 */
    @Test public void anAnswerWithFewerPartsThanAskedIsReviewedUntilThePartsAreThere() throws Exception {
        String one="第一项：解释机制。";
        llm.stopKind="answer";
        llm.stopStatuses.add("continue");llm.stopStatuses.add("continue");llm.stopStatuses.add("completed");
        llm.addTurn(one);
        llm.addTurn(one+"\n\n第二项：说明风险。");
        llm.addTurn(one+"\n\n第二项：说明风险。\n\n第三项：给出边界。");
        loop.runUserTurn("分三项解释，不要修改文件");
        assertTrue(result(),loop.lastTurnSucceeded());
        assertEquals("normal_answer",source());
        assertEquals("不够数的两段各送了一次核验；第三段够了数直接交付",2,llm.stopReviewRequests.size());
        assertEquals("一段一项、不强迫调工具",3,llm.requests.size());
        assertEquals(0,llm.actionRecoveryCalls);
        assertTrue(reviewInput(1).getAsJsonObject("facts").get("earlierDeliveredReplies").toString().contains("第一项"));
    }

    /** 三项一段给全：直接交付，不送核验（和以前一样） */
    @Test public void allPartsInOneReplyCompleteDirectly() throws Exception {
        llm.stopKind="answer";
        llm.addTurn("第一项：解释机制。\n\n第二项：说明风险。\n\n第三项：给出边界。");
        loop.runUserTurn("分三项解释，不要修改文件");
        assertTrue(result(),loop.lastTurnSucceeded());
        assertEquals("normal_answer",source());
        assertEquals(0,llm.stopReviewRequests.size());
        assertEquals(1,llm.requests.size());
    }
}
