package com.minion.core.agent;

import com.google.gson.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import com.minion.core.tools.dev.ArtifactVerificationTool;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

import static org.junit.Assert.*;

/**
 * 总审返工 P1-4 生产接线（完成证据）：模型经真实 AgentLoop 调 ArtifactVerification action=data，
 * 完成门禁的快路径证据由 StopAdjudicator → CompletionEvidence.deliveredProof 判定。
 * 数据核验没通过的产物不算已核验：核过没过、或核过之后又改过，都不凭别的成果核验回执本地判完成。
 */
public class DataDeliveryCompletionWiringTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final String FILE="销售统计.docx",GOAL="生成并交付销售统计 Word 文件，行数、总计、小计须与数据一致";
    private static final String GOOD="销售统计报告\n行数: 4\n总计: 161\n华东小计: 121\n华南小计: 40";
    private static final String TAMPERED=GOOD.replace("总计: 161","总计: 1610");
    private static final String SPEC="行数=4;总计=161;华东=121;华南=40";
    private Path root;
    private AgentLoop loop;
    private FakeLlmClient llm;
    private int id,writes;

    @Before public void setup() throws Exception {
        root=tmp.newFolder().toPath();
        final Workspace workspace=new Workspace(root.toString());
        llm=new FakeLlmClient();
        ToolRegistry registry=new ToolRegistry();
        registry.register(new ReadTool(workspace));
        registry.register(new ArtifactVerificationTool(workspace));
        registry.register(new Tool() {
            public String name(){return "Document";}
            public String description(){return "";}
            public JsonObject schema(){return new JsonObject();}
            public ToolResult execute(JsonObject args)throws Exception {
                writes++;docx(root.resolve(args.get("outputPath").getAsString()),args.get("lines").getAsString());return ToolResult.success("输出成功");
            }
        });
        loop=new AgentLoop(llm,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),new AgentUi(){},null,
                workspace,Session.create(workspace.workDir(),"fake"));
        loop.requestExecutionMode(ExecutionMode.GOAL);
    }

    @After public void cleanup(){loop.shutdown();}

    private void tool(String name,String arguments) {
        ToolCall call=new ToolCall();call.id="test"+(++id);call.name=name;call.arguments=arguments;
        llm.addTurnWithTools(Collections.singletonList(call),null);
    }
    private void create(String lines){tool("Document","{\"action\":\"docx_report\",\"outputPath\":\""+FILE+"\",\"lines\":\""+lines.replace("\n","\\n")+"\"}");}
    private void dataCheck(){tool("ArtifactVerification","{\"action\":\"data\",\"path\":\""+FILE+"\",\"stableMs\":100,\"expectedText\":\""+SPEC+"\"}");}
    private void officeCheck(){tool("ArtifactVerification","{\"action\":\"docx\",\"path\":\""+FILE+"\",\"stableMs\":100,\"officeChecks\":[{\"expectedText\":\"销售统计报告\"}]}");}
    private void checkpoint(){tool("AgentControl","{\"action\":\"checkpoint\",\"processedRange\":\"全部\",\"files\":\""+FILE+"\",\"nextStep\":\"\"}");}
    private void finalReply(){llm.addTurn(FILE+" 已核验并交付。\n"+AgentLoop.TASK_COMPLETE_MARKER);}
    private String result(){return loop.session().taskState.stopDecision==null?loop.session().taskState.pauseReason:loop.session().taskState.stopDecision.reason;}

    @Test public void verifiedDataCheckIsEnoughEvidenceToCompleteWithoutReviewer() {
        create(GOOD);dataCheck();checkpoint();finalReply();
        llm.stopReviewRaw="should not be called";
        loop.runUserTurn(GOAL);
        assertTrue("result="+result()+" decision="+loop.session().taskState.stopDecision,loop.lastTurnSucceeded());
        assertEquals("local_evidence",loop.session().taskState.stopDecision.source);
        assertEquals(1,writes);assertTrue(llm.stopReviewRequests.isEmpty());
    }

    @Test public void dataCheckFailedOnAnEarlierVersionLeavesTheRewrittenFileToReview() {
        create(TAMPERED);dataCheck();
        create(GOOD);officeCheck();checkpoint();finalReply();
        llm.stopStatuses.add("completed");
        loop.runUserTurn(GOAL);
        assertTrue(result(),loop.lastTurnSucceeded());
        assertEquals("核过没过的产物改完没重核，不能凭 Office 断言本地判完成","reviewer",loop.session().taskState.stopDecision.source);
        assertEquals(1,llm.stopReviewRequests.size());
    }

    @Test public void rewrittenFileThatPassesDataCheckAgainCompletesLocally() {
        create(TAMPERED);dataCheck();
        create(GOOD);dataCheck();checkpoint();finalReply();
        llm.stopReviewRaw="should not be called";
        loop.runUserTurn(GOAL);
        assertTrue("result="+result(),loop.lastTurnSucceeded());
        assertEquals("local_evidence",loop.session().taskState.stopDecision.source);
        assertTrue(llm.stopReviewRequests.isEmpty());
    }

    @Test public void tamperedNumbersDoNotCompleteLocallyEvenWithPassingOfficeAssertion() {
        create(TAMPERED);officeCheck();dataCheck();checkpoint();finalReply();
        llm.stopStatuses.add("completed");
        loop.runUserTurn(GOAL);
        assertTrue(result(),loop.lastTurnSucceeded());
        assertEquals("数据核验未通过，不能凭 Office 断言本地判完成","reviewer",loop.session().taskState.stopDecision.source);
        assertEquals(1,llm.stopReviewRequests.size());
    }

    private static void docx(Path path,String lines)throws IOException {
        StringBuilder body=new StringBuilder();
        for(String line:lines.split("\n"))body.append("<w:p><w:r><w:t xml:space='preserve'>").append(line).append("</w:t></w:r></w:p>");
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"+body
                    +"</w:body></w:document>").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}
