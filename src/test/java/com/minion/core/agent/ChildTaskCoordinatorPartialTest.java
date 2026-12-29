package com.minion.core.agent;

import org.junit.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** 2.4.45 B2：部分返回走生产协调器 ChildTaskCoordinator——证据照常核对，下游既不自动放行也不自动取消，由主 Agent 明确接受或拒绝。 */
public class ChildTaskCoordinatorPartialTest {
    @Rule public org.junit.rules.TemporaryFolder tmp=new org.junit.rules.TemporaryFolder();
    private final List<ChildTaskCoordinator> open=new ArrayList<ChildTaskCoordinator>();

    private static ChildTaskCoordinator.Assignment task(String id,String...deps){ChildTaskCoordinator.Assignment a=new ChildTaskCoordinator.Assignment();a.stepId=id;a.description="处理"+id;a.acceptance="产出可核对文件";a.scope=Collections.singletonList("pieces/"+id);a.dependsOn=Arrays.asList(deps);return a;}
    private static ChildTaskCoordinator.Outcome done(Path root,String id,String name,String content)throws Exception{Path p=root.resolve(name);Files.createDirectories(p.getParent());Files.write(p,content.getBytes(StandardCharsets.UTF_8));return ChildTaskCoordinator.Outcome.returned("done-"+id,"验收逐项报告",Collections.singletonList(p.toString()));}
    private ChildTaskCoordinator coordinator(Path root,ChildTaskCoordinator.Runner runner,Boolean partialOn)throws Exception{
        AtomicBoolean on=new AtomicBoolean(partialOn==null||partialOn);
        ChildTaskCoordinator c=new ChildTaskCoordinator(root,"parent",1,4,runner,null,null,partialOn==null?null:on::get);open.add(c);return c;
    }
    /** 部分返回：证据真实存在，但只拿到一半 */
    private static ChildTaskCoordinator.Outcome partialOf(Path root)throws Exception{
        Path p=root.resolve("half").resolve("table.csv");Files.createDirectories(p.getParent());
        Files.write(p,"site,amount\nwest,7\n".getBytes(StandardCharsets.UTF_8));
        return ChildTaskCoordinator.Outcome.partial("west 只导出第 1 页","验收报告：第 2 页未导出",Collections.singletonList(p.toString()));}
    private static void waitFor(Callable<Boolean> test,String message)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);while(!test.call()){if(System.nanoTime()>end)fail(message);Thread.sleep(5);}}
    private static void settled(){try{Thread.sleep(250);}catch(InterruptedException e){Thread.currentThread().interrupt();}}

    @Test public void partialWithoutEvidenceOrWithOutOfRangeEvidenceIsRejected()throws Exception{
        Path root=Files.createTempDirectory("minion-partial-evidence-");
        try(ChildTaskCoordinator c=coordinator(root,(a,cancel)->{
            if(a.stepId.equals("none"))return ChildTaskCoordinator.Outcome.partial("只拿到一半","验收报告",Collections.<String>emptyList());
            if(a.stepId.equals("many")){List<String> paths=new ArrayList<String>();for(int i=0;i<129;i++)paths.add("x"+i);return ChildTaskCoordinator.Outcome.partial("s","r",paths);}
            if(a.stepId.equals("outside"))return ChildTaskCoordinator.Outcome.partial("s","r",Collections.singletonList(root.resolve("../outside.txt").toString()));
            if(a.stepId.equals("missing"))return ChildTaskCoordinator.Outcome.partial("s","r",Collections.singletonList(root.resolve("not-there.txt").toString()));
            if(a.stepId.equals("noSummary"))return ChildTaskCoordinator.Outcome.partial(" ","r",Collections.singletonList(root.resolve("noSummary.txt").toString()));
            return done(root,a.stepId,a.stepId+".txt","half");
        },null)){
            c.submitBatch(Arrays.asList(task("none"),task("many"),task("outside"),task("missing"),task("noSummary")));
            for(String id:Arrays.asList("none","many","outside","missing","noSummary")){
                final String step=id;waitFor(()->"failed".equals(c.record(step).status),"未按失败处理: "+step);
                assertNull(step,c.record(step).artifactManifest);assertFalse(step,c.record(step).partial);}
            assertTrue(c.record("none").error,c.record("none").error.contains("1..128"));
            assertTrue(c.record("many").error,c.record("many").error.contains("1..128"));
            assertTrue(c.record("outside").error,c.record("outside").error.contains("证据越界"));
            assertTrue(c.record("missing").error,c.record("missing").error.contains("证据越界"));
            assertTrue(c.record("noSummary").error,c.record("noSummary").error.contains("结果摘要"));
        }
    }

    @Test public void partialKeepsDownstreamQueuedUntilTheParentDecides()throws Exception{
        Path root=Files.createTempDirectory("minion-partial-hold-");
        try(ChildTaskCoordinator c=coordinator(root,(a,cancel)->a.stepId.equals("half")
                ?partialOf(root):done(root,a.stepId,a.stepId+".txt","full"),null)){
            c.submitBatch(Arrays.asList(task("half"),task("after","half"),task("independent")));
            waitFor(()->"partial_needs_review".equals(c.record("half").status),"未进入 partial_needs_review");
            review(c,"independent");
            settled();
            assertEquals("queued",c.record("after").status);assertNull(c.record("after").error);
            ChildTaskCoordinator.Record half=c.record("half");
            assertTrue(half.partial);assertFalse(half.partialAccepted);assertNull(half.error);
            assertEquals(1,half.evidence.size());assertTrue(half.outcome.partial);

            try{c.reviewFromParent("half",2,"过期attempt",Collections.singletonList("receipt"));fail();}catch(java.io.IOException expected){assertEquals("partial_needs_review",c.record("half").status);}
            try{c.reviewFromParent("half",1,"只登记，没有回执",Collections.<String>emptyList());fail();}catch(IllegalArgumentException expected){}
            assertEquals("queued",c.record("after").status);

            c.reviewFromParent("half",1,"west 第2页未导出；接受已导出的1行，汇总时标注不完整",Collections.singletonList("receipt-half"));
            half=c.record("half");
            assertEquals("reviewed",half.status);assertTrue(half.partial);assertTrue(half.partialAccepted);
            assertTrue(half.parentReview,half.parentReview.startsWith("[已接受不完整范围] west 第2页未导出"));
            waitFor(()->"returned_needs_review".equals(c.record("after").status),"接受后下游没有放行");
            assertFalse(c.record("after").partial);assertFalse(c.record("after").partialAccepted);
            assertFalse(c.record("independent").partial);assertFalse(c.record("independent").partialAccepted);
            assertFalse(c.record("independent").parentReview,c.record("independent").parentReview.startsWith("[已接受不完整范围]"));
            // 接受不完整范围不是重试：attempt 不变
            assertEquals(1,c.record("half").attempt);assertTrue(c.record("half").previousAttempts==null||c.record("half").previousAttempts.isEmpty());
        }
    }

    @Test public void rejectingAPartialResultFailsItAndPropagatesToDependents()throws Exception{
        Path root=Files.createTempDirectory("minion-partial-reject-");
        try(ChildTaskCoordinator c=coordinator(root,(a,cancel)->a.stepId.equals("half")
                ?partialOf(root):done(root,a.stepId,a.stepId+".txt","full"),null)){
            c.submitBatch(Arrays.asList(task("half"),task("after","half"),task("later","after"),task("independent")));
            waitFor(()->"partial_needs_review".equals(c.record("half").status),"未进入 partial_needs_review");review(c,"independent");settled();
            assertEquals("queued",c.record("after").status);assertEquals("queued",c.record("later").status);
            c.rejectFromParent("half",1,"west 表缺第2页，不能用于合并");
            assertEquals("failed",c.record("half").status);assertEquals("west 表缺第2页，不能用于合并",c.record("half").error);
            assertFalse(c.record("half").partialAccepted);assertTrue(c.record("half").partial);
            assertEquals("cancelled",c.record("after").status);assertTrue(c.record("after").error,c.record("after").error.startsWith("依赖未通过: half"));
            assertEquals("cancelled",c.record("later").status);assertTrue(c.record("later").error,c.record("later").error.startsWith("依赖未通过: after"));
            assertEquals("reviewed",c.record("independent").status);
            // 已拒绝的记录不能再当作待复核结果接受
            try{c.reviewFromParent("half",1,"改主意了",Collections.singletonList("receipt"));fail();}catch(java.io.IOException expected){}
            assertEquals("failed",c.record("half").status);
        }
    }

    @Test public void retryOnlyAfterRejectionAndKeepsThePriorAttempt()throws Exception{
        Path root=Files.createTempDirectory("minion-partial-retry-");
        try(ChildTaskCoordinator c=coordinator(root,(a,cancel)->a.stepId.equals("half")
                ?partialOf(root):done(root,a.stepId,a.stepId+".txt","full"),null)){
            c.submitBatch(Collections.singletonList(task("half")));
            waitFor(()->"partial_needs_review".equals(c.record("half").status),"未进入 partial_needs_review");
            // 部分返回不会自动重试，也不能直接重试：先接受或拒绝
            try{c.retryFromParent("half",1,"直接重跑",true);fail();}catch(java.io.IOException expected){}
            assertEquals(1,c.record("half").attempt);assertEquals("partial_needs_review",c.record("half").status);
            c.rejectFromParent("half",1,"缺页，重取");assertEquals("failed",c.record("half").status);
            try{c.retryFromParent("half",1,"没核对副作用",false);fail();}catch(java.io.IOException expected){}
            c.retryFromParent("half",1,"目录内只有半个表，重新导出",true);
            ChildTaskCoordinator.Record r=c.record("half");
            assertEquals(2,r.attempt);assertEquals("queued",r.status);
            assertEquals(1,r.previousAttempts.size());
            assertEquals(1,r.previousAttempts.get(0).number);assertEquals("failed",r.previousAttempts.get(0).status);
            assertTrue(r.previousAttempts.get(0).partial);assertFalse(r.previousAttempts.get(0).partialAccepted);
            assertEquals("缺页，重取",r.previousAttempts.get(0).error);assertEquals(1,r.previousAttempts.get(0).evidence.size());
            waitFor(()->"partial_needs_review".equals(c.record("half").status),"重试后应再次返回部分结果");
            assertEquals(2,c.record("half").attempt);assertTrue(c.record("half").partial);assertFalse(c.record("half").partialAccepted);
            assertNull(c.record("half").parentReview);
        }
    }

    @Test public void switchOffTreatsPartialAsIncompleteFailure()throws Exception{
        Path root=Files.createTempDirectory("minion-partial-off-");
        try(ChildTaskCoordinator c=coordinator(root,(a,cancel)->a.stepId.equals("half")
                ?ChildTaskCoordinator.Outcome.partial("只拿到一半","验收报告",Collections.singletonList(root.resolve("half.txt").toString()))
                :done(root,a.stepId,a.stepId+".txt","full"),false)){
            Files.write(root.resolve("half.txt"),"half".getBytes(StandardCharsets.UTF_8));
            c.submitBatch(Arrays.asList(task("half"),task("after","half"),task("full")));
            waitFor(()->"failed".equals(c.record("half").status),"开关关闭时部分返回应按失败处理");
            assertTrue(c.record("half").error,c.record("half").error.contains("agent.partialResults.enabled=false"));
            assertFalse(c.record("half").partial);
            waitFor(()->"cancelled".equals(c.record("after").status),"开关关闭时按现有失败路径传播");
            assertTrue(c.record("after").error,c.record("after").error.startsWith("依赖未通过: half"));
            waitFor(()->"returned_needs_review".equals(c.record("full").status),"完整结果不受影响");
        }
    }

    @Test public void completeResultsAreNeverMarkedPartialAndRestoreKeepsThePartialState()throws Exception{
        Path root=Files.createTempDirectory("minion-partial-complete-");
        ChildTaskCoordinator.Runner runner=(a,cancel)->a.stepId.equals("half")
                ?partialOf(root):done(root,a.stepId,a.stepId+".txt","full");
        try(ChildTaskCoordinator c=coordinator(root,runner,null)){
            c.submitBatch(Arrays.asList(task("half"),task("full")));c.setCapacity(1);
            waitFor(()->"partial_needs_review".equals(c.record("half").status),"未进入 partial_needs_review");
            c.reviewFromParent("half",1,"接受已有的一页",Collections.singletonList("receipt"));
            ChildTaskCoordinator.Snapshot snapshot=c.snapshot();
            assertTrue(snapshot.records.get(0).partialAccepted);
            c.close();open.remove(c);
            try(ChildTaskCoordinator restored=new ChildTaskCoordinator(root,"parent",1,4,runner,null,null,null)){
                restored.restore(snapshot);
                assertTrue(restored.record("half").partialAccepted);assertEquals("reviewed",restored.record("half").status);
                assertTrue(restored.snapshot().records.get(0).partial);
            }
        }
        try(ChildTaskCoordinator c=coordinator(root,runner,null)){
            c.submitBatch(Collections.singletonList(task("full")));
            waitFor(()->"returned_needs_review".equals(c.record("full").status),"完整结果应已返回");
            assertFalse(c.record("full").partial);assertFalse(c.record("full").outcome.partial);
            c.reviewFromParent("full",1,"完整核对通过",Collections.singletonList("receipt"));
            assertFalse(c.record("full").partialAccepted);assertEquals("完整核对通过",c.record("full").parentReview);
        }
    }

    private void review(ChildTaskCoordinator c,String id)throws Exception{waitFor(()->"returned_needs_review".equals(c.record(id).status),"未返回: "+id);c.reviewFromParent(id,1,"主Agent已核对文件及验收契约",Collections.singletonList("receipt-"+id));}
    @After public void close(){for(ChildTaskCoordinator c:open)try{c.close();}catch(Exception ignored){}}
}
