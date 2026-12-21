package com.minion.core.agent;

import com.minion.core.tools.ToolResult;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public class StopGateTestEvidenceStateTest {
    private static StopGate.Receipt receipt(String id,String tool,String args,boolean ok) {
        return new StopGate.Receipt(id,tool,args,ok?ToolResult.success("passed"):ToolResult.error("failed"));
    }
    private static StopGate.Snapshot snapshot(String goal,List<StopGate.Receipt> receipts) {
        return new StopGate.Snapshot("t",goal,Collections.<String>emptyList(),new com.google.gson.JsonObject(),receipts,"done","");
    }
    @Test public void testsRequireAPassingRunAfterTheLatestCodeEdit() {
        StopGate.Receipt write=receipt("w","Write","{\"path\":\"src/Main.java\",\"content\":\"x\"}",true);
        StopGate.Receipt pass=receipt("p","Bash","{\"command\":\"mvn test\"}",true);
        assertFalse(snapshot("编写代码并运行测试",Collections.singletonList(write)).deliverablesSatisfied("done"));
        assertTrue(snapshot("编写代码并运行测试",Arrays.asList(write,pass)).deliverablesSatisfied("done"));
        assertTrue("Build 的真实测试回执同样有效",snapshot("编写代码并运行测试",Arrays.asList(write,
                receipt("build","Build","{\"action\":\"test\"}",true))).deliverablesSatisfied("done"));
        StopGate.Snapshot stale=snapshot("编写代码并运行测试",Arrays.asList(write,pass,
                receipt("w2","Edit","{\"path\":\"src/Main.java\",\"old\":\"x\",\"new\":\"y\"}",true)));
        assertFalse(stale.deliverablesSatisfied("done"));
        StopGate.Snapshot.TestState state=stale.evaluateTestState();assertTrue(state.testsStale);assertFalse(state.testRunPassed);
        assertTrue(stale.missingDeliverables().get(0).contains("已过期"));
        StopGate.Snapshot twiceEdited=snapshot("编写代码并运行测试",Arrays.asList(write,pass,
                receipt("w2","Edit","{\"path\":\"src/Main.java\",\"old\":\"x\",\"new\":\"y\"}",true),
                receipt("w3","Edit","{\"path\":\"src/Main.java\",\"old\":\"y\",\"new\":\"z\"}",true)));
        assertTrue("后续编辑不能清除已有的过期状态",twiceEdited.evaluateTestState().testsStale);
    }
    @Test public void latestFailedRunAlwaysBlocksUntilANewPass() {
        StopGate.Receipt pass=receipt("p","Bash","{\"command\":\"mvn test\"}",true);
        StopGate.Receipt fail=receipt("f","Bash","{\"command\":\"mvn test\"}",false);
        StopGate.Snapshot failed=snapshot("运行测试",Arrays.asList(pass,fail));
        assertFalse(failed.deliverablesSatisfied("done"));assertTrue(failed.evaluateTestState().lastTestFailed);
        assertTrue(failed.missingDeliverables().get(0).contains("失败"));
        assertTrue(snapshot("运行测试",Arrays.asList(pass,fail,receipt("p2","Bash","{\"command\":\"mvn test\"}",true)))
                .deliverablesSatisfied("done"));
    }
    @Test public void explicitWriteOnlyTestRequestDoesNotRequireExecution() {
        for(String goal:new String[]{"只写测试不用跑","只写测试，不用运行"}) {
        assertTrue(DeliverableContract.from(goal,null).tests);
        assertFalse(DeliverableContract.from(goal,null).testRunRequired);
        StopGate.Receipt testFile=receipt("w","Write","{\"path\":\"src/test/MainTest.java\",\"content\":\"x\"}",true);
        assertTrue(snapshot(goal,Collections.singletonList(testFile)).deliverablesSatisfied("done"));
        assertFalse(snapshot("编写并运行测试",Collections.singletonList(testFile)).deliverablesSatisfied("done"));
        }
        assertFalse("取消测试不能重新激活测试交付要求",DeliverableContract.from("不要写测试",null).tests);
        assertFalse(DeliverableContract.from("编写测试",Collections.singletonList("不要写测试")).tests);
    }
    @Test public void editsWithoutAnyPriorTestRunAreMissingNotStale() {
        StopGate.Receipt write=receipt("w","Write","{\"path\":\"src/Main.java\",\"content\":\"x\"}",true);
        StopGate.Snapshot snapshot=snapshot("编写代码并运行测试",Collections.singletonList(write));
        StopGate.Snapshot.TestState state=snapshot.evaluateTestState();
        assertFalse(state.testsStale);assertFalse(state.testRunPassed);assertFalse(state.satisfied);
        assertTrue(snapshot.missingDeliverables().get(0).contains("尚无可核验"));
        assertFalse(snapshot.missingDeliverables().get(0).contains("已过期"));
    }
    @Test public void jdbcCsvExportIsMutationEvidenceButQueriesRemainReadOnly() {
        for(String tool:new String[]{"DbMysql","DbPostgres","DbOracle"}) {
            com.google.gson.JsonObject args=new com.google.gson.JsonObject();args.addProperty("action","export");
            assertTrue(StopGate.mutationEvidence(tool,args));args.addProperty("action","query");assertFalse(StopGate.mutationEvidence(tool,args));
        }
    }
}
