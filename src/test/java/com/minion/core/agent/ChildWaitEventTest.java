package com.minion.core.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/**
 * {@code child_wait} 的条件等待（2026-12-13 WP13 第一步）：不再 50ms 轮询，子任务结束 / 线程退出 / 取消 / 协调器里任何
 * 状态变更都直接叫醒等待方；醒来时终态已经固化、物理执行已经登记退出。参数与返回的 JSON 和以前相同。
 * 用闩锁和可控的子任务控制事件顺序；线程状态轮询只用来对齐「等待方已经进到等待里」这个起点，不是正确性依据。
 */
public class ChildWaitEventTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    /** 子任务卡在这把闩锁上；interruptible=false 时连中断也不理（模拟「已取消但线程还没退出」） */
    private static ChildTaskCoordinator.Runner blocking(Path root,CountDownLatch release,boolean interruptible){
        return (assignment,cancel)->{
            while(release.getCount()>0)try{release.await();}catch(InterruptedException interrupted){if(interruptible)throw interrupted;}
            return done(root,assignment.stepId);
        };
    }

    private static ChildTaskCoordinator.Outcome done(Path root,String step)throws Exception{
        Path proof=root.resolve(step+".txt");
        Files.write(proof,step.getBytes(StandardCharsets.UTF_8));
        return ChildTaskCoordinator.Outcome.returned("done","verified",Collections.singletonList(proof.toString()));
    }

    private static JsonObject assignment(String step,long revision){
        JsonObject args=new JsonObject();args.addProperty("stepId",step);args.addProperty("description",step);
        args.addProperty("acceptance","file exists");args.addProperty("mode","explore");
        args.add("scope",JsonParser.parseString("[\".\"]").getAsJsonArray());
        args.add("dependsOn",JsonParser.parseString("[]").getAsJsonArray());
        args.addProperty("revision",revision);return args;
    }

    private static JsonObject wait(int timeout,String mode){
        JsonObject args=new JsonObject();args.addProperty("action","child_wait");
        args.addProperty("timeoutMillis",timeout);args.addProperty("mode",mode);return args;
    }

    private static JsonObject cancel(String step,int attempt){
        JsonObject args=new JsonObject();args.addProperty("action","child_cancel");
        args.addProperty("stepId",step);args.addProperty("attempt",attempt);args.addProperty("note","不再需要");return args;
    }

    /** 记录当前的 attempt（控制类动作要带上它，防止过期控制） */
    private static int attempt(ChildTaskHost host,String step){
        for(JsonElement item:host.status(0,8).getAsJsonArray("records")){
            JsonObject record=item.getAsJsonObject();
            if(step.equals(record.get("stepId").getAsString()))return record.get("attempt").getAsInt();
        }
        return -1;
    }

    private static String status(ChildTaskHost host,String step){
        for(JsonElement item:host.status(0,8).getAsJsonArray("records")){
            JsonObject record=item.getAsJsonObject();
            if(step.equals(record.get("stepId").getAsString()))return record.get("status").getAsString();
        }
        return "（没有这条记录）";
    }

    /** 等到 thread 真的停在协调器的 awaitCondition 里（只用于对齐起点）。wait(时限) 对应的状态是 TIMED_WAITING */
    private static void awaitWaitingIn(Thread thread,String method)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<end){
            if(thread.getState()==Thread.State.WAITING||thread.getState()==Thread.State.TIMED_WAITING)
                for(StackTraceElement frame:thread.getStackTrace())
                    if(method.equals(frame.getMethodName()))return;
            Thread.sleep(5);
        }
        fail("等待线程没有进入 "+method+"，状态 "+thread.getState());
    }

    private static void awaitStatus(ChildTaskHost host,String step,String status)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<end){
            if(status.equals(status(host,step)))return;
            Thread.sleep(10);
        }
        fail("子任务没有到达 "+status+": "+host.status(0,8));
    }

    private static void awaitGone(ChildTaskCoordinator coordinator,String step)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<end){
            if(!coordinator.executionAlive(step))return;
            Thread.sleep(10);
        }
        fail("子任务线程没有退出: "+step);
    }

    @Test public void anyWakesOnTheFirstFinishedChildWhileItsSiblingKeepsRunning()throws Exception{
        Path root=tmp.newFolder("any").toPath();
        TaskState state=new TaskState();state.begin("并行任务",true);
        CountDownLatch releaseA=new CountDownLatch(1),releaseB=new CountDownLatch(1);
        try(ChildTaskHost host=new ChildTaskHost(root,"any-session",state,2,(assignment,cancel)->{
            CountDownLatch release="a".equals(assignment.stepId)?releaseA:releaseB;
            while(release.getCount()>0)try{release.await();}catch(InterruptedException interrupted){throw interrupted;}
            return done(root,assignment.stepId);
        },()->{})){
            assertTrue(host.submit(assignment("a",state.revision())).ok);
            assertTrue(host.submit(assignment("b",state.revision())).ok);
            awaitStatus(host,"a","running");
            awaitStatus(host,"b","running");
            FutureTask<ToolResult> waiting=new FutureTask<>(()->host.control(wait(30000,"any")));
            Thread waiter=new Thread(waiting,"waiter");
            waiter.start();
            awaitWaitingIn(waiter,"awaitCondition");          // 两个都在跑：等待方已经睡着

            releaseA.countDown();                            // a 结束
            ToolResult result=waiting.get(20,TimeUnit.SECONDS);
            assertTrue(result.output,result.ok);
            // 醒来时看到的是已经固化的事实：a 终态、线程已退出；b 还在跑
            assertEquals("returned_needs_review",status(host,"a"));
            assertFalse("a 的物理执行已登记退出",host.coordinator().executionAlive("a"));
            assertTrue("b 还在跑，没有被这次唤醒波及",host.coordinator().executionAlive("b"));
            assertTrue(result.output,result.output.contains("\"stepId\":\"b\"")&&result.output.contains("\"status\":\"running\""));
            releaseB.countDown();
        }finally{releaseA.countDown();releaseB.countDown();}
    }

    @Test public void allKeepsWaitingWhileACancelledThreadHasNotActuallyExited()throws Exception{
        Path root=tmp.newFolder("all").toPath();
        TaskState state=new TaskState();state.begin("并行任务",true);
        CountDownLatch releaseA=new CountDownLatch(1);
        try(ChildTaskHost host=new ChildTaskHost(root,"all-session",state,2,(assignment,cancel)->
                "a".equals(assignment.stepId)?blocking(root,releaseA,false).execute(assignment,cancel):done(root,assignment.stepId),()->{})){
            assertTrue(host.submit(assignment("a",state.revision())).ok);
            assertTrue(host.submit(assignment("b",state.revision())).ok);
            awaitStatus(host,"a","running");
            awaitStatus(host,"b","returned_needs_review");
            assertTrue(host.control(cancel("a",attempt(host,"a"))).ok);   // 已请求取消
            assertEquals("cancelled",status(host,"a"));
            assertTrue("取消请求不等于线程退出",host.coordinator().executionAlive("a"));

            long started=System.nanoTime();
            ToolResult waited=host.control(wait(400,"all"));
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            assertTrue(waited.output,waited.ok);
            assertTrue("线程没退出就不算静止，elapsed="+elapsed,elapsed>=300);
            assertTrue(waited.output,waited.output.contains("\"stepId\":\"a\"")&&waited.output.contains("\"status\":\"cancelled\""));

            releaseA.countDown();                            // 线程真的退出
            awaitGone(host.coordinator(),"a");
            started=System.nanoTime();
            assertTrue(host.control(wait(5000,"all")).ok);    // 静止了：不用等到超时
            assertTrue("静止后应立即返回，elapsed="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),
                    System.nanoTime()-started<TimeUnit.SECONDS.toNanos(4));
        }finally{releaseA.countDown();}
    }

    @Test public void completionBeforeTheWaitZeroMillisAndTimeoutAllKeepTheOldContract()throws Exception{
        Path root=tmp.newFolder("contract").toPath();
        TaskState state=new TaskState();state.begin("合同",true);
        CountDownLatch release=new CountDownLatch(1);
        // 1) wait 之前子任务就完成了：不丢这个事件，不用等到 30 秒
        try(ChildTaskHost host=new ChildTaskHost(root,"contract-session",state,2,(assignment,cancel)->done(root,assignment.stepId),()->{})){
            assertTrue(host.submit(assignment("fast",state.revision())).ok);
            awaitStatus(host,"fast","returned_needs_review");
            long started=System.nanoTime();
            ToolResult done=host.control(wait(30000,"any"));
            assertTrue(done.output,done.ok&&done.output.contains("\"status\":\"returned_needs_review\""));
            assertTrue("不用等到 30 秒",System.nanoTime()-started<TimeUnit.SECONDS.toNanos(5));
        }
        // 2) 还在跑：0ms 只查一次；有时限的等待被叫醒也要接着等，到点才返回
        try(ChildTaskHost host=new ChildTaskHost(tmp.newFolder("contract-running").toPath(),"contract-running",state,2,
                blocking(root,release,true),()->{})){
            assertTrue(host.submit(assignment("slow",state.revision())).ok);
            awaitStatus(host,"slow","running");
            ToolResult zero=host.control(wait(0,"any"));      // 0ms 只查一次
            assertTrue(zero.output,zero.ok&&zero.output.contains("\"status\":\"running\""));

            // 等待期间另一个线程在同一个监视器上连着制造几次「虚假唤醒」（容量没变，但 notifyAll 会叫醒等待方）
            Thread pinger=new Thread(()->{
                try{for(int i=0;i<8;i++){Thread.sleep(30);host.coordinator().setCapacity(host.coordinator().capacity());}}catch(Exception ignored){}
            },"pinger");
            pinger.start();
            long started=System.nanoTime();
            ToolResult timedOut=host.control(wait(300,"any")); // 条件一直为真：被叫醒也要接着等，到点才返回
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            pinger.join(5000);
            assertTrue(timedOut.output,timedOut.ok&&timedOut.output.contains("\"status\":\"running\""));
            assertTrue("到点才返回，elapsed="+elapsed,elapsed>=280);
        }finally{release.countDown();}
    }

    @Test public void interruptingTheWaiterWakesItAndLeavesTheChildrenAlone()throws Exception{
        Path root=tmp.newFolder("interrupt").toPath();
        TaskState state=new TaskState();state.begin("打断",true);
        CountDownLatch release=new CountDownLatch(1);
        try(ChildTaskHost host=new ChildTaskHost(root,"interrupt-session",state,2,blocking(root,release,true),()->{})){
            assertTrue(host.submit(assignment("a",state.revision())).ok);
            awaitStatus(host,"a","running");
            FutureTask<ToolResult> waiting=new FutureTask<>(()->host.control(wait(30000,"any")));
            Thread waiter=new Thread(waiting,"waiter");
            waiter.start();
            awaitWaitingIn(waiter,"awaitCondition");
            waiter.interrupt();                              // 用户打断 / 应用关闭
            try{
                waiting.get(10,TimeUnit.SECONDS);
                fail("被中断的等待应当抛 InterruptedException");
            }catch(ExecutionException expected){
                assertTrue(String.valueOf(expected.getCause()),expected.getCause() instanceof InterruptedException);
            }
            assertTrue("子任务不受等待方被中断的影响",host.coordinator().executionAlive("a"));
            assertTrue(host.control(wait(0,"any")).ok);      // 协调器没有死锁
        }finally{release.countDown();}
    }

    /** 同一个监视器上的状态变化直接叫醒等待方（不是靠 25ms tick，也不是靠超时） */
    @Test public void aStateChangeOnTheSameMonitorWakesTheWaiter()throws Exception{
        Path root=tmp.newFolder("monitor").toPath();
        try(ChildTaskCoordinator coordinator=new ChildTaskCoordinator(root,"wake",1,2,(assignment,cancel)->null)){
            AtomicBoolean condition=new AtomicBoolean(true);
            CountDownLatch entered=new CountDownLatch(1);
            FutureTask<Boolean> waiter=new FutureTask<>(()->{entered.countDown();return coordinator.awaitCondition(()->condition.get(),20000);});
            Thread thread=new Thread(waiter,"waiter");
            thread.start();
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            awaitWaitingIn(thread,"awaitCondition");
            condition.set(false);
            coordinator.setCapacity(coordinator.capacity());  // 不落盘的状态变化：靠它自己的 notifyAll
            assertTrue("被状态变化叫醒：没被叫醒要等满 20 秒，这里 10 秒内必须返回",waiter.get(10,TimeUnit.SECONDS));
        }
    }

    /** 走 persist() 的状态变更（这里是登记一条新记录）同样叫醒等待方：所有状态变更都在那里 notifyAll */
    @Test public void aPersistedChangeWakesTheWaiter()throws Exception{
        Path root=tmp.newFolder("persist").toPath();
        try(ChildTaskCoordinator coordinator=new ChildTaskCoordinator(root,"persist-wake",1,1,(assignment,cancel)->null)){
            coordinator.setCapacity(0);                      // 新登记的只会排队，不会有执行线程来 notifyAll
            CountDownLatch entered=new CountDownLatch(1);
            FutureTask<Boolean> waiter=new FutureTask<>(()->{entered.countDown();return coordinator.awaitCondition(()->coordinator.record("x")==null,20000);});
            Thread thread=new Thread(waiter,"waiter");
            thread.start();
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            awaitWaitingIn(thread,"awaitCondition");
            ChildTaskCoordinator.Assignment x=new ChildTaskCoordinator.Assignment();
            x.stepId="x";x.description="x";x.acceptance="file exists";x.mode="explore";
            x.scope=new java.util.ArrayList<String>(Collections.singletonList("."));x.dependsOn=new java.util.ArrayList<String>();
            coordinator.submitBatch(Collections.singletonList(x));
            assertTrue("登记落盘后应被叫醒：没被叫醒要等满 20 秒，这里 10 秒内必须返回",waiter.get(10,TimeUnit.SECONDS));
        }
    }

    @Test public void coordinatorStateChangesAlsoNotifyTheCompositeBackgroundWaiter()throws Exception{
        Path root=tmp.newFolder("external-wake").toPath();
        CountDownLatch notified=new CountDownLatch(1);
        try(ChildTaskCoordinator coordinator=new ChildTaskCoordinator(root,"external-wake",1,2,(assignment,cancel)->null,
                notified::countDown)){
            coordinator.setCapacity(coordinator.capacity());
            assertTrue("协调状态变化要唤醒后台/协调组合等待",notified.await(5,TimeUnit.SECONDS));
        }
    }

    /** 装配契约：child_wait 不再自己 sleep 轮询，等待统一走协调器的条件等待 */
    @Test public void childWaitGoesThroughTheCoordinatorConditionWait()throws Exception{
        String source=new String(Files.readAllBytes(java.nio.file.Paths.get("src/main/java/com/minion/core/agent/ChildTaskHost.java")),
                StandardCharsets.UTF_8);
        assertTrue(source,source.contains("coordinator.awaitCondition(()->shouldWait(waitMode),timeout);"));
        assertFalse("child_wait 里不应再有 sleep 轮询",source.contains("Thread.sleep(50);}while(System.nanoTime()"));
    }
}
