package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * WP13 §6.6-7 / §6.6-9（SDK 双向协议）：子 Agent 返回触发的续接轮排在跑用户回合的同一个队列上。
 * 引擎是脚本（不接真实会话），只看协议层的三件事：同一时刻只有一个回合、重复唤醒只开一轮、用户新输入优先。
 * 等事件靠帧计数和闸门，不靠计时。
 */
public class SdkDuplexResumeTest {
    /** 脚本引擎：记下用户回合和续接轮（续接带执行代际），可以卡住来观察在途 */
    private static final class Engine implements SdkDuplex.TurnEngine {
        final List<String> prompts = new CopyOnWriteArrayList<String>();
        final List<Long> resumes = new CopyOnWriteArrayList<Long>();
        final CountDownLatch userStarted = new CountDownLatch(1), resumeStarted = new CountDownLatch(1);
        final AtomicInteger inFlight = new AtomicInteger(), widest = new AtomicInteger();
        volatile CountDownLatch blockUserTurnOn, blockResumeOn;
        volatile boolean available = true;
        /** 2026-12-17 审计 P1-2：用户回合收尾、返回之前（这一轮的 Future 还没结束）要办的事 */
        volatile Runnable beforeUserTurnEnds;
        /** 2026-12-17 审计 P1-2：这一轮的 Future 结束之后协议层会来补问——这里直接再请求一次续接（真实装配里是核心来问） */
        volatile java.util.function.LongConsumer retry = generation -> { };
        /** 2026-12-17 复核：这一轮续接收尾、返回之前要办的事（子 Agent 在它最后一个安全点之后返回，就落在这里） */
        volatile Runnable beforeResumeTurnEnds;
        /** 核心里每个任务的续接上限（TaskState.NOTIFICATION_CONTINUATION_LIMIT）；默认不设限，已有的用例不受影响 */
        volatile int continuationLimit = Integer.MAX_VALUE;
        /** P2-5：空闲排空在哪条线程上被调了几次 */
        final List<Thread> drains = new CopyOnWriteArrayList<Thread>();

        private void enter() { widest.getAndUpdate(w -> Math.max(w, inFlight.incrementAndGet())); }
        private void exit() { inFlight.decrementAndGet(); }

        @Override public String sessionId() { return "sess-test"; }
        @Override public void runUserTurn(String prompt) throws Exception {
            prompts.add(prompt);
            userStarted.countDown();
            enter();
            try { if (blockUserTurnOn != null) blockUserTurnOn.await(20, TimeUnit.SECONDS); }
            finally { exit(); }
            if (beforeUserTurnEnds != null) beforeUserTurnEnds.run();
        }
        @Override public void retryParentResumeAfterIdle() { retry.accept(0); }
        @Override public boolean lastTurnSucceeded() { return true; }
        @Override public int lastTurnToolRounds() { return 1; }
        @Override public String pauseCode() { return null; }
        @Override public void interrupt() { }
        @Override public void drainControlNoticesWhenIdle() { drains.add(Thread.currentThread()); }
        @Override public String setPermissionMode(String mode) { return null; }
        @Override public String setModel(String model) { return null; }
        @Override public boolean notificationContinuationAvailable() { return available && resumes.size() < continuationLimit; }
        @Override public boolean runNotificationContinuationTurn(long generation) {
            resumes.add(generation);
            resumeStarted.countDown();
            enter();
            try { if (blockResumeOn != null) blockResumeOn.await(20, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exit(); }
            if (beforeResumeTurnEnds != null) beforeResumeTurnEnds.run();
            return true;
        }
    }

    private static final class Run {
        final Engine engine = new Engine();
        final SdkDuplexTest.ScriptedStdin in = new SdkDuplexTest.ScriptedStdin();
        final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        final AtomicReference<Throwable> driverFailure = new AtomicReference<Throwable>();
        final StreamJsonProtocol protocol = new StreamJsonProtocol(new PrintStream(captured, true, "UTF-8"), true);
        final SdkDuplex duplex = new SdkDuplex(protocol, engine, new SdkHostBridge(protocol, 1000));

        Run() throws java.io.UnsupportedEncodingException { }

        void waitFor(String needle, int expected) throws Exception {
            long deadline = System.currentTimeMillis() + 15000;
            while (System.currentTimeMillis() < deadline) {
                String text = captured.toString("UTF-8");
                int count = 0;
                for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) count++;
                if (count >= expected) return;
                Thread.sleep(20);
            }
            throw new AssertionError("超时：没等到 " + expected + " 个 " + needle + "：" + captured.toString("UTF-8"));
        }

        /** 等轮次队列里排在它前面的任务都跑完：之后引擎的记录就是最终结果（没有还排着没开始的续接） */
        void awaitTurnQueueDrained() throws Exception {
            duplex.turnQueueForTest().submit(() -> { }).get(5, TimeUnit.SECONDS);
        }

        /** 在另一个线程里按脚本驱动宿主，本线程跑协议主循环 */
        int drive(final Script script) throws Exception {
            Thread driver = new Thread(() -> {
                try { script.run(this); }
                catch (Throwable failure) { driverFailure.set(failure); }
                finally { in.finish(); }
            }, "sdk-resume-test-driver");
            driver.start();
            int exit = duplex.run(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
            driver.join(30000);
            assertFalse("驱动线程要结束", driver.isAlive());
            if (driverFailure.get() != null) throw new AssertionError(captured.toString("UTF-8"), driverFailure.get());
            return exit;
        }

        List<JsonObject> results() throws Exception {
            List<JsonObject> out = new ArrayList<JsonObject>();
            for (JsonObject frame : frames()) if ("result".equals(string(frame, "type"))) out.add(frame);
            return out;
        }

        List<String> states() throws Exception {
            List<String> out = new ArrayList<String>();
            for (JsonObject frame : frames())
                if ("system".equals(string(frame, "type")) && frame.has("state")) out.add(string(frame, "state"));
            return out;
        }

        /** 状态变化（连着重复的并成一次：协议层和回合各报一次 running） */
        List<String> transitions() throws Exception {
            List<String> out = new ArrayList<String>();
            for (String state : states()) if (out.isEmpty() || !out.get(out.size() - 1).equals(state)) out.add(state);
            return out;
        }

        List<JsonObject> frames() throws Exception {
            List<JsonObject> out = new ArrayList<JsonObject>();
            for (String line : captured.toString("UTF-8").split("\r?\n")) {
                if (line.trim().isEmpty()) continue;
                try { out.add(JsonParser.parseString(line).getAsJsonObject()); }
                catch (RuntimeException notJson) { fail("stdout 出现非协议行: " + line); }
            }
            return out;
        }
    }

    private interface Script { void run(Run run) throws Exception; }

    private static String string(JsonObject frame, String key) {
        return frame.has(key) && frame.get(key).isJsonPrimitive() ? frame.get(key).getAsString() : null;
    }

    private static void initialize(Run run) throws Exception {
        run.in.send("{\"type\":\"initialize\",\"protocolVersion\":1}");
        run.waitFor("\"state\":\"idle\"", 1);
    }

    /** §6.6-7：空闲时子 Agent 返回 → 恰好一轮续接（宿主不发 user 帧），报 running → result → idle；
     *  续接在途时再来几次唤醒（同一代际、别的代际）都不再开第二轮；用户回合没有被重放。 */
    @Test public void aChildReturnStartsExactlyOneResumeTurnOnTheTurnQueue() throws Exception {
        Run run = new Run();
        run.engine.blockResumeOn = new CountDownLatch(1);
        int exit = run.drive(r -> {
            initialize(r);
            r.in.send("{\"type\":\"user\",\"content\":\"第一问\"}");
            r.waitFor("\"type\":\"result\"", 1);
            assertEquals("只有用户的一轮", 1, r.engine.prompts.size());

            r.duplex.resumeOnChildReturn("sess-test", 7);                // 相当于后台子 Agent 线程来请求续接
            assertTrue("续接轮要开起来", r.engine.resumeStarted.await(10, TimeUnit.SECONDS));
            r.duplex.resumeOnChildReturn("sess-test", 7);                // 重复唤醒
            r.duplex.resumeOnChildReturn("sess-test", 8);                // 别的代际：在途时同样不开第二轮
            assertEquals("同一时刻只有一个回合", 1, r.engine.widest.get());

            r.engine.blockResumeOn.countDown();
            r.waitFor("\"type\":\"result\"", 2);
            r.awaitTurnQueueDrained();                                   // 队列里没有第二个续接排在后面
            assertEquals("在途时的重复唤醒一个都没排上", 1, r.engine.resumes.size());
        });
        String output = run.captured.toString("UTF-8");
        assertEquals(output, 0, exit);
        assertEquals("用户回合只有最初那一次", java.util.Collections.singletonList("第一问"), run.engine.prompts);
        assertEquals("只开了一轮续接，带的是请求里的执行代际", java.util.Collections.singletonList(7L), run.engine.resumes);
        assertEquals(2, run.results().size());
        for (JsonObject result : run.results()) assertFalse(result.toString(), result.get("is_error").getAsBoolean());
        assertEquals("两轮之间回到过空闲", Arrays.asList("idle", "running", "idle", "running", "idle"), run.transitions());
        assertEquals("全程串行", 1, run.engine.widest.get());
    }

    /** P2-5：immediate 模式下主 Agent 空闲时有刚入账的通知——排进跑回合的同一个串行队列，只排空、不开续接轮、不报 running；
     *  别的会话的不接，宿主断连后不接。 */
    @Test public void anIdleNoticeDrainRunsOnTheTurnQueueWithoutStartingATurn() throws Exception {
        Run run = new Run();
        int exit = run.drive(r -> {
            initialize(r);
            assertFalse("别的会话的不接", r.duplex.drainNoticesOnQueue("sess-other"));
            assertTrue(r.duplex.drainNoticesOnQueue("sess-test"));
            r.awaitTurnQueueDrained();
            assertEquals("接下的请求跑一次", 1, r.engine.drains.size());
            assertSame("排在跑回合的同一个队列上",
                    r.duplex.turnQueueForTest().submit(() -> Thread.currentThread()).get(5, TimeUnit.SECONDS), r.engine.drains.get(0));
            assertEquals("只排空，不开续接轮", 0, r.engine.resumes.size());
            assertEquals("不动用户回合", 0, r.engine.prompts.size());
        });
        String output = run.captured.toString("UTF-8");
        assertEquals(output, 0, exit);
        assertEquals("排空不报 running、不出 result 帧", java.util.Collections.singletonList("idle"), run.transitions());
        assertEquals(output, 0, run.results().size());
        assertFalse("宿主断连后不接", run.duplex.drainNoticesOnQueue("sess-test"));
    }

    /** 2026-12-17 审计 P1-2：用户回合收尾时核心来补问续接（回合 finally 里）——那一刻这一轮的 Future 还没结束，只能先不接；
     *  等这一轮真正结束、队列空下来，协议层让核心补问的那一次要能排上续接轮。 */
    @Test public void aResumeAskedForBeforeTheTurnFutureIsDoneIsTakenAfterItCompletes() throws Exception {
        Run run = new Run();
        final AtomicInteger declinedDuringTurn = new AtomicInteger();
        run.engine.beforeUserTurnEnds = () -> {
            if (!run.duplex.resumeOnChildReturn("sess-test", 5)) declinedDuringTurn.incrementAndGet();
        };
        run.engine.retry = generation -> run.duplex.resumeOnChildReturn("sess-test", 5);
        // 2026-12-17 复核：续接轮收尾之后协议层也会补问。真实核心在这一批通知被接下、处理完之后就不再有待处理的（同一个任务最多 3 次）；
        // 脚本引擎的补问却只会一味再请求，不设上限就会一轮接一轮。这里用「这个任务只续接一次」表示「没有下一批」
        run.engine.continuationLimit = 1;
        int exit = run.drive(r -> {
            initialize(r);
            r.in.send("{\"type\":\"user\",\"content\":\"第一问\"}");
            r.waitFor("\"type\":\"result\"", 2);                    // 用户回合 + 补问排上的续接轮
            r.awaitTurnQueueDrained();
        });
        String output = run.captured.toString("UTF-8");
        assertEquals(output, 0, exit);
        assertEquals("Future 没结束时的那一次没接", 1, declinedDuringTurn.get());
        assertEquals("收尾之后补问的那一次排上了续接轮", java.util.Collections.singletonList(5L), run.engine.resumes);
        assertEquals("用户回合只有最初那一次", java.util.Collections.singletonList("第一问"), run.engine.prompts);
        assertEquals("两轮之间回到过空闲", Arrays.asList("idle", "running", "idle", "running", "idle"), run.transitions());
        assertEquals("全程串行", 1, run.engine.widest.get());
    }

    /** 2026-12-17 复核：子 Agent 分批返回，每一批都落在上一轮的最后一个安全点之后（那一轮收尾时才到）。
     *  续接轮收尾时也要让核心补问一遍（runResumeTurn 的 finally）——以前只有用户回合收尾时补问，第二批之后的通知就留在台账里，
     *  SDK 不再开下一轮。这里四批：第一批落在用户回合的收尾（第一批的 P1-2 修复管它），后三批各落在上一轮续接的收尾；
     *  前三批各续接一轮、全程串行；第 4 批到的时候续接次数已经到了核心的上限（3 次），不再开。 */
    @Test public void eachBatchArrivingAfterAResumesLastSafePointIsResumedInTurnUpToTheLimit() throws Exception {
        Run run = new Run();
        run.engine.continuationLimit = com.minion.core.agent.TaskState.NOTIFICATION_CONTINUATION_LIMIT;
        final AtomicLong arrived = new AtomicLong();
        final AtomicInteger declinedInUserTurn = new AtomicInteger(), declinedInResume = new AtomicInteger();
        run.engine.retry = generation -> run.duplex.resumeOnChildReturn("sess-test", arrived.get());
        run.engine.beforeUserTurnEnds = () -> {                   // 第一批：用户回合的最后一个安全点之后才返回
            arrived.set(1);
            if (!run.duplex.resumeOnChildReturn("sess-test", 1)) declinedInUserTurn.incrementAndGet();
        };
        run.engine.beforeResumeTurnEnds = () -> {                 // 以后每一批：上一轮续接的最后一个安全点之后才返回
            long batch = run.engine.resumes.get(run.engine.resumes.size() - 1) + 1;
            arrived.set(batch);
            if (!run.duplex.resumeOnChildReturn("sess-test", batch)) declinedInResume.incrementAndGet();
        };
        int exit = run.drive(r -> {
            initialize(r);
            r.in.send("{\"type\":\"user\",\"content\":\"第一问\"}");
            r.waitFor("\"type\":\"result\"", 4);                  // 用户回合 + 三轮续接
            r.awaitTurnQueueDrained();
        });
        String output = run.captured.toString("UTF-8");
        assertEquals(output, 0, exit);
        assertEquals("四批里前三批各续接一轮", Arrays.asList(1L, 2L, 3L), run.engine.resumes);
        assertEquals("第一批落在用户回合收尾时：当时接不下，靠用户回合收尾后的补问", 1, declinedInUserTurn.get());
        assertEquals("后三批（2、3、4）落在续接收尾时：当时都接不下，靠续接收尾之后的补问", 3, declinedInResume.get());
        assertEquals("用户回合只有最初那一次", java.util.Collections.singletonList("第一问"), run.engine.prompts);
        assertEquals("用户回合 + 三轮续接各一个结果；第 4 批没有开出第 4 轮", 4, run.results().size());
        for (JsonObject result : run.results()) assertFalse(result.toString(), result.get("is_error").getAsBoolean());
        assertEquals("每两轮之间都回到过空闲", Arrays.asList("idle", "running", "idle", "running", "idle", "running", "idle", "running", "idle"),
                run.transitions());
        assertEquals("全程串行", 1, run.engine.widest.get());
    }

    /** §6.6-9：续接已经排上、还没开始时宿主发了 user 帧——用户新输入优先，那一轮续接让开（引擎根本没被调用）。 */
    @Test public void aUserFrameQueuedBehindANotYetStartedResumeSupersedesIt() throws Exception {
        Run run = new Run();
        final CountDownLatch occupy = new CountDownLatch(1);
        int exit = run.drive(r -> {
            initialize(r);
            r.duplex.turnQueueForTest().submit(() -> {                   // 先占住轮次线程：排上的续接只能等着
                try { occupy.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            });
            r.duplex.resumeOnChildReturn("sess-test", 3);                // 续接排上了，还没开始
            r.in.send("{\"type\":\"user\",\"content\":\"用户的新指令\"}"); // 宿主的新输入排在它后面
            r.waitFor("\"state\":\"running\"", 1);                       // 读线程已经处理了这一帧（它处理时才把续接标成让开）
            occupy.countDown();
            r.waitFor("\"type\":\"result\"", 1);
            r.awaitTurnQueueDrained();                                   // 让开的那一轮确实没有开
        });
        String output = run.captured.toString("UTF-8");
        assertEquals(output, 0, exit);
        assertEquals("让开的续接没有开轮", java.util.Collections.<Long>emptyList(), run.engine.resumes);
        assertEquals(java.util.Collections.singletonList("用户的新指令"), run.engine.prompts);
        assertEquals("只有用户那一轮的结果", 1, run.results().size());
        assertEquals("没有为让开的续接报过运行", Arrays.asList("idle", "running", "idle"), run.transitions());
    }

    /** 有回合在跑、会话对不上、或者核心说现在不能续接：都不排续接；条件满足时照常排。 */
    @Test public void aResumeIsIgnoredWhileATurnRunsForAnotherSessionOrWhenUnavailable() throws Exception {
        Run run = new Run();
        run.engine.blockUserTurnOn = new CountDownLatch(1);
        int exit = run.drive(r -> {
            initialize(r);
            r.in.send("{\"type\":\"user\",\"content\":\"第一问\"}");
            assertTrue(r.engine.userStarted.await(10, TimeUnit.SECONDS));
            r.duplex.resumeOnChildReturn("sess-test", 1);                // 用户回合在途：活动回合自己在安全点取通知
            r.duplex.resumeOnChildReturn("sess-other", 1);               // 不是这个会话
            r.engine.blockUserTurnOn.countDown();
            r.waitFor("\"type\":\"result\"", 1);

            r.engine.available = false;
            r.duplex.resumeOnChildReturn("sess-test", 2);                // 核心说现在不能续接（没有待处理通知、开关关……）
            r.awaitTurnQueueDrained();
            assertEquals("在途时、别的会话、不能续接：一次都没排上", java.util.Collections.<Long>emptyList(), r.engine.resumes);

            r.engine.available = true;
            r.duplex.resumeOnChildReturn("sess-test", 3);
            r.waitFor("\"type\":\"result\"", 2);
        });
        String output = run.captured.toString("UTF-8");
        assertEquals(output, 0, exit);
        assertEquals(java.util.Collections.singletonList(3L), run.engine.resumes);
        assertEquals(2, run.results().size());
    }
}
