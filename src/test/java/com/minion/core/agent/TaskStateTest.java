package com.minion.core.agent;

import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static org.junit.Assert.*;

public class TaskStateTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void automaticContinuationIsBoundedAndNeverCreatesNewGoal() throws Exception {
        TaskState state=new TaskState();state.begin("核查并交付文件",false);String id=state.id;
        state.finish(false,"工具轮数上限（1）已用尽","round_limit");
        assertTrue(state.beginAutomaticContinuation());
        assertEquals(id,state.id);assertEquals("核查并交付文件",state.objective);
        for(int i=1;i<TaskState.MAX_AUTOMATIC_CONTINUATIONS;i++) {
            state.finish(false,"工具轮数上限（1）已用尽","round_limit");
            assertTrue(state.beginAutomaticContinuation());
        }
        state.finish(false,"工具轮数上限（1）已用尽","round_limit");
        assertFalse(state.beginAutomaticContinuation());
        Session session=Session.create(tmp.getRoot().toString(),"fake");session.taskState=state;
        SessionStore store=new SessionStore(tmp.newFolder("auto-continuation").toPath());store.save(session);
        TaskState restored=store.load(session.id).taskState;
        assertEquals(id,restored.id);assertEquals("round_limit",restored.pauseCode);
        assertEquals(TaskState.MAX_AUTOMATIC_CONTINUATIONS,restored.automaticContinuations);
        restored.begin("新的独立任务",true);
        assertEquals(0,restored.automaticContinuations);assertNull(restored.pauseCode);
    }
    @Test public void continuationAndGuidanceNeverReplaceOriginalGoal() {
        TaskState state=new TaskState();
        state.begin("核查A表全部行并生成Excel",false);
        String id=state.id;
        TaskState.Child c=state.startChild("仅核查1-20行");
        state.addGuidance("输出列宽20"); state.progress("已核查前20行");
        state.finishChild(c.id,"命中2行",true,"/tmp/child.json");
        state.begin("继续执行",false);
        assertEquals(id,state.id); assertEquals("核查A表全部行并生成Excel",state.objective);
        String anchor=state.render(new TodoList());
        assertTrue(anchor.contains("输出列宽20")); assertTrue(anchor.contains("命中2行"));
        assertTrue(anchor.contains("returned_needs_review"));
        state.begin("继续执行",true);
        assertNotEquals(id,state.id); assertEquals("继续执行",state.objective);
        assertFalse(state.render(new TodoList()).contains("命中2行"));
    }
    @Test public void migrationSkipsSteeringAndInternalMessages() {
        TaskState state=new TaskState();
        state.restoreFromHistory(Arrays.asList(Message.user("生成报表"),Message.userSupplement("加一列"),
                Message.skill("旧技能"),Message.user("[系统提醒] 继续"),Message.user("继续执行")));
        assertEquals("生成报表",state.objective);
        assertTrue(state.guidance.contains("加一列"));
    }
    @Test public void repeatedResumeDoesNotEvictRealRequirements() {
        TaskState state=new TaskState(); state.begin("生成报表",false);
        state.addGuidance("列宽20，保留原始编号");
        for(int i=0;i<20;i++) state.begin("继续执行",false);
        assertEquals(1,state.guidance.size());
        assertTrue(state.render(new TodoList()).contains("保留原始编号"));
    }
    @Test public void explicitOriginalRequestReferenceKeepsTaskAndRecallsClippedMiddle() {
        TaskState state=new TaskState();StringBuilder original=new StringBuilder();
        for(int i=0;i<9000;i++) original.append('甲');
        original.append("Excel列宽必须固定为20，不能改动原始编号。");
        for(int i=0;i<9000;i++) original.append('乙');
        state.begin(original.toString(),false);String id=state.id;
        assertFalse(state.render(new TodoList()).contains("Excel列宽必须固定为20"));
        state.begin("你是不是忘了最开始说的Excel列宽要求？",false);
        assertEquals(id,state.id);
        assertEquals(1,state.guidance.size());
        assertTrue(state.relevantOriginalExcerpt("最开始说的Excel列宽要求").contains("Excel列宽必须固定为20"));
        assertTrue(state.relevantOriginalExcerpt("最开始说的内容").contains("Excel列宽必须固定为20"));
    }
    @Test public void additiveCorrectionToPausedTaskDoesNotEraseOriginalGoal() {
        TaskState state=new TaskState();state.begin("分析全部Excel并交付结果",false);String id=state.id;
        state.finish(false,"本轮暂停","round_limit");
        state.begin("还有就是，保留原始列名",false);
        assertEquals(id,state.id);
        assertEquals("分析全部Excel并交付结果",state.objective);
        assertTrue(state.guidance.contains("还有就是，保留原始列名"));
        state.finish(true);
        state.begin("另外分析一个新文件",false);
        assertNotEquals(id,state.id);
    }
    @Test public void recentCompletedTaskKeepsCorrectionAsOriginalTask() {
        TaskState state=new TaskState();
        state.begin("修改十个文件并运行测试",false);
        String id=state.id;
        state.finish(true);
        state.begin("还有三个文件没改完，测试也没跑",false);
        assertEquals(id,state.id);
        assertEquals("修改十个文件并运行测试",state.objective);
        assertTrue(state.guidance.contains("还有三个文件没改完，测试也没跑"));
        state.finish(true);
        state.begin("换一个项目做新任务",false);
        assertNotEquals(id,state.id);
    }
    /** 追问不算纠偏：以前“还有”“不对”只要出现就重开刚完成的任务——“还有别的吗”“这样对不对？”也会被拉起来再跑一轮 */
    @Test public void recentCompletedTaskTreatsFollowUpQuestionsAsNewInput() {
        for(String question:new String[]{"还有别的吗","还有没有问题","这样对不对？","这样对不对",
                "是不是还有问题","这个改动对不对呢","还有其它建议吗？","有没有遗漏的地方"}){
            TaskState state=new TaskState();
            state.begin("修改十个文件并运行测试",false);
            String id=state.id;
            state.finish(true);
            state.begin(question,false);
            assertNotEquals(question,id,state.id);
        }
        // 真纠偏仍沿用原任务：明确纠偏词，或只剩弱词但不是在追问
        for(String correction:new String[]{"还有一处要改","第三步不对，应该先备份","测试没跑",
                "还有三个文件没改完，测试也没跑","测试为什么没跑？","漏了导出功能；还有别的吗？"}){
            TaskState state=new TaskState();
            state.begin("修改十个文件并运行测试",false);
            String id=state.id;
            state.finish(true);
            state.begin(correction,false);
            assertEquals(correction,id,state.id);
        }
    }
    @Test public void earlyUsefulCorrectionCanBeRecalledAfterManyLaterSupplements() {
        TaskState state=new TaskState();state.begin("生成Excel",false);
        state.addGuidance("编号列必须保持文本格式，不得转换成数值");
        for(int i=0;i<16;i++)state.addGuidance("第"+i+"轮仅记录进度");
        assertFalse(state.render(new TodoList()).contains("编号列必须保持文本格式"));
        assertTrue(state.relevantGuidanceExcerpts("之前说的编号列格式要求").contains("编号列必须保持文本格式"));
    }
    @Test public void stateAndQueuedImagesSurviveRestart() throws Exception {
        Session s=Session.create(tmp.getRoot().toString(),"fake");
        s.taskState.begin("当前目标",false);
        s.taskState.addGuidance("新的约束");
        SessionStore store=new SessionStore(tmp.newFolder("sessions").toPath()); store.save(s);
        Session.QueuedTask q=new Session.QueuedTask(); q.text="下个任务"; q.guidance=true;
        com.minion.core.llm.ImagePart image=new com.minion.core.llm.ImagePart();
        image.mime="image/png"; image.base64="abc"; q.images.add(image);
        s.queuedTasks.add(q); store.saveQueue(s);
        Session loaded=store.load(s.id);
        assertEquals("当前目标",loaded.taskState.objective);
        assertEquals("下个任务",loaded.queuedTasks.get(0).text);
        assertEquals(1,loaded.queuedTasks.get(0).images.size());
        s.queuedTasks.clear(); store.saveQueue(s);
        assertTrue(store.load(s.id).queuedTasks.isEmpty());
    }
    @Test public void largeOutputStoredWithoutLosingEvidence() throws Exception {
        StringBuilder b=new StringBuilder(); for(int i=0;i<2000;i++) b.append("证据行").append(i).append('\n');
        ToolOutputStore store=new ToolOutputStore(tmp.getRoot().toString(),"safe-scope");
        String preview=store.forContext(b.toString());
        assertTrue(preview.length()<6500); assertTrue(preview.contains("完整内容已保存"));
        java.nio.file.Path dir=tmp.getRoot().toPath().resolve(".minion/tool-results/safe-scope");
        try(java.util.stream.Stream<java.nio.file.Path> files=Files.list(dir)) {
            java.nio.file.Path file=files.findFirst().get();
            assertEquals(b.toString(),new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
            assertTrue(preview.contains(file.toString()));
        }
        assertEquals("短结果",store.forContext("短结果"));
    }
    @Test public void stopDecisionAndReferenceContextSurviveRestart() throws Exception {
        Session s=Session.create(tmp.getRoot().toString(),"fake");s.taskState.begin("按照这个修改",false);
        s.taskState.bindReferenceHistory(Arrays.asList(Message.user("设计结束门禁"),Message.assistant("隔离审核当前目标和实际证据")));
        StopGate.Decision decision=new StopGate.Decision();decision.taskId=s.taskState.id;decision.status="continue";decision.kind="task";
        decision.reason="缺少最终验收";decision.version="version";decision.noProgress=2;s.taskState.recordStop(decision);
        TaskState.Child child=s.taskState.startChild("局部核验");s.taskState.childStop(child.id,decision);
        SessionStore store=new SessionStore(tmp.newFolder("stop-sessions").toPath());store.save(s);Session loaded=store.load(s.id);
        assertEquals("continue",loaded.taskState.stopDecision.status);assertEquals(2,loaded.taskState.stopDecision.noProgress);
        assertTrue(loaded.taskState.referenceContext.get(1).contains("隔离审核"));
        assertEquals("continue",loaded.taskState.child(child.id).stopDecision.status);
        loaded.taskState.recoverAfterRestart();
        assertEquals("paused",loaded.taskState.status);
        loaded.taskState.begin("新的独立任务",true);assertNull(loaded.taskState.stopDecision);assertTrue(loaded.taskState.referenceContext.isEmpty());
    }
    @Test public void concurrentChildLedgerKeepsAllAssignments() throws Exception {
        TaskState s=new TaskState(); s.begin("主任务",false);
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            java.util.List<java.util.concurrent.Future<?>> jobs=new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for(int i=0;i<20;i++) { final int n=i; jobs.add(pool.submit(() -> {
                TaskState.Child c=s.startChild("分工"+n); s.finishChild(c.id,"结果"+n,true,"record"+n);
            })); }
            for(java.util.concurrent.Future<?> job:jobs) job.get();
            assertEquals(20,s.children.size());
            java.util.Set<String> ids=new java.util.HashSet<String>();
            for(TaskState.Child c:s.children) { ids.add(c.id); assertEquals("returned_needs_review",c.status); }
            assertEquals(20,ids.size());
        } finally { pool.shutdownNow(); }
    }
}
