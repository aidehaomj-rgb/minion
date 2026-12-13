package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Workspace;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Consumer;

import static com.minion.core.agent.AutomationRun.*;
import static org.junit.Assert.*;

/**
 * WP14 调度器：先落盘再交给宿主、宿主回绝才重试、宿主抛异常不算回绝、显式回执结算并立刻派下一项、
 * 立即运行不动时间表、取消只针对那一条运行、同一时刻只有一拍、单一所有者（文件锁）、退出时释放没派出去的认领。
 * 钟是假的、闹钟只记录、不睡等；并发那一项用闩锁。
 */
public class AutomationSchedulerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    static final long T0 = ZonedDateTime.of(2026, 12, 14, 9, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
    static final long MINUTE = 60_000L;
    static final String PROMPT = "执行巡检正文", FP = "model-a";
    private Path root;
    private final List<AutomationScheduler> open = new ArrayList<AutomationScheduler>();
    private final List<ExecutorService> threads = new ArrayList<ExecutorService>();

    @Before public void setUp() throws Exception { root = tmp.newFolder("project").toPath(); }

    @After public void tearDown() throws Exception {
        for (AutomationScheduler scheduler : open) scheduler.close();
        for (ExecutorService worker : threads) { worker.shutdownNow();worker.awaitTermination(5, TimeUnit.SECONDS); }
    }

    /** 可拨的钟；每读一次记一笔（一拍读一次） */
    private static final class Clock implements LongSupplier {
        final AtomicLong now = new AtomicLong(T0);
        final AtomicInteger reads = new AtomicInteger();

        @Override public long getAsLong() { reads.incrementAndGet();return now.get(); }

        void advance(long millis) { now.addAndGet(millis); }
    }

    /** 记录用的假闹钟：不叫醒，只记下「多久之后要醒」 */
    private static final class FakeAlarm implements AutomationScheduler.Alarm {
        final List<Long> delays = new ArrayList<Long>();
        final List<Runnable> wakes = new ArrayList<Runnable>();

        @Override public void set(long delayMillis, Runnable wake) { delays.add(delayMillis);wakes.add(wake); }

        void fire() { wakes.remove(wakes.size() - 1).run(); }
    }

    /** 假宿主：把交过来的运行记下来；接不接、接了之后做什么由每一项测试定 */
    private final class Host implements AutomationScheduler.Dispatcher {
        final List<LocalJobs.Job> jobs = new ArrayList<LocalJobs.Job>();
        final List<AutomationRun> runs = new ArrayList<AutomationRun>();
        final List<String> stopped = new ArrayList<String>();
        volatile boolean idle = true;
        volatile String fingerprint = FP;
        /** 返回 null = 接下了；别的 = 回绝 */
        volatile java.util.function.Function<AutomationRun, AutomationScheduler.Rejection> answer = run -> null;
        /** 交过来那一刻（同步）要做的事：回执、读盘…… */
        volatile Consumer<AutomationRun> onDispatch;

        @Override public boolean hostIdle() { return idle; }

        @Override public String fingerprint() { return fingerprint; }

        @Override public AutomationScheduler.Rejection dispatch(LocalJobs.Job job, AutomationRun run) {
            jobs.add(job);runs.add(run);
            if (onDispatch != null) onDispatch.accept(run);
            return answer.apply(run);
        }

        @Override public void stop(String runId) { stopped.add(runId); }
    }

    private Path dir(String name) { return Paths.get(root.toString(), ".minion", "reliability", name); }
    private LocalJobs openLedger(String name) throws Exception { return new LocalJobs(new Workspace(root.toString()), dir(name)); }
    private AutomationScheduler scheduler(LocalJobs ledger, Clock clock, java.util.concurrent.Executor worker, AutomationScheduler.Alarm alarm) {
        AutomationScheduler scheduler = new AutomationScheduler(ledger, clock, worker, alarm);
        open.add(scheduler);
        return scheduler;
    }
    /** 一项已启用的任务（timer：每 intervalMinutes 分钟；cron：给时间表），账本在 name 目录里 */
    private LocalJobs ledger(String name, String id, String kind, String cron, int intervalMinutes) throws Exception {
        LocalJobs jobs = openLedger(name);
        jobs.configure("[{\"id\":\"" + id + "\",\"title\":\"巡检\",\"prompt\":\"" + PROMPT + "\",\"kind\":\"" + kind + "\",\"cron\":\"" + cron + "\","
                + "\"intervalMinutes\":" + intervalMinutes + "}]", FP);
        jobs.enable(true);
        return jobs;
    }
    private static String status(LocalJobs ledger, String id) {
        for (LocalJobs.Job job : ledger.snapshot()) if (job.id.equals(id)) return job.status;
        throw new AssertionError("没有这项任务: " + id);
    }
    private static JsonObject diskRun(Path dir, String runId) throws IOException {
        JsonArray file = JsonParser.parseString(new String(Files.readAllBytes(dir.resolve("jobs.json")), StandardCharsets.UTF_8)).getAsJsonArray();
        for (com.google.gson.JsonElement element : file)
            for (com.google.gson.JsonElement run : element.getAsJsonObject().getAsJsonArray("runs"))
                if (runId.equals(run.getAsJsonObject().get("runId").getAsString())) return run.getAsJsonObject();
        throw new AssertionError("盘上没有这条运行: " + runId);
    }

    // ==================== 认领先落盘，再交给宿主 ====================

    @Test public void aDueRunIsOnDiskAsClaimedBeforeTheDispatcherSeesItAndIsHandedOverOnce() throws Exception {
        LocalJobs ledger = ledger("claim", "timer", "timer", "", 1);
        Clock clock = new Clock();FakeAlarm alarm = new FakeAlarm();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, alarm);
        scheduler.start(host);
        assertTrue(scheduler.ownsScheduling());
        assertTrue(host.jobs.isEmpty());                                      // 第一次只记锚点
        assertEquals(Arrays.asList(60_000L), alarm.delays);                   // 到下一次触发那一刻叫醒
        clock.advance(MINUTE);
        AtomicReference<String> stateWhenHanded = new AtomicReference<String>();
        host.onDispatch = run -> {
            try { stateWhenHanded.set(diskRun(dir("claim"), run.runId).get("dispatchState").getAsString()); }
            catch (IOException unreadable) { throw new UncheckedIOException(unreadable); }
        };
        scheduler.requestTick();
        assertEquals(1, host.jobs.size());
        assertEquals("claimed", stateWhenHanded.get());                       // 交给宿主的那一刻，盘上已经写好了认领和运行记录
        AutomationRun run = host.runs.get(0);
        assertEquals("timer-" + (T0 + MINUTE) + "-schedule", run.runId);
        assertEquals(NOT_STARTED, run.executionState);
        assertEquals(ledger.ownerEpoch(), run.ownerEpoch);
        assertEquals("timer", host.jobs.get(0).id);
        // 认领之后宿主还没答复：再来的唤醒不会把同一条交第二次
        scheduler.requestTick();scheduler.requestTick();
        assertEquals(1, host.jobs.size());
        assertEquals(Arrays.asList(60_000L, 60_000L), alarm.delays);
    }

    @Test public void aScheduledRunWaitsWhileTheHostIsBusyAndNothingIsClaimed() throws Exception {
        LocalJobs ledger = ledger("busy", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();host.idle = false;
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        assertTrue(host.jobs.isEmpty());
        assertNull(ledger.activeRun("timer"));                                // 到点了但用户正在用这个对话：连认领都不认领
        assertEquals(0, ledger.history("timer").size());
        host.idle = true;                                                     // 空下来了才从这一刻起算
        scheduler.requestTick();
        assertEquals(T0 + 2 * MINUTE, ledger.nextFireAt("timer"));
        clock.advance(MINUTE);scheduler.requestTick();
        assertEquals("timer-" + (T0 + 2 * MINUTE) + "-schedule", host.runs.get(0).runId);
    }

    // ==================== 宿主回绝：只有确认没接下才重试 ====================

    @Test public void aTransientRejectionIsRetriedOnTheSameRunWithBackoffAndGivesUpAfterFiveAttempts() throws Exception {
        LocalJobs ledger = ledger("retry", "timer", "timer", "", 1);
        Clock clock = new Clock();FakeAlarm alarm = new FakeAlarm();Host host = new Host();
        host.answer = run -> AutomationScheduler.Rejection.transiently("没有可加载的宿主");
        List<String> stateWhenHanded = new ArrayList<String>();
        host.onDispatch = run -> {
            try { stateWhenHanded.add(diskRun(dir("retry"), run.runId).get("dispatchState").getAsString()); }
            catch (IOException unreadable) { throw new UncheckedIOException(unreadable); }
        };
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, alarm);
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        assertEquals(1, host.runs.size());
        String runId = host.runs.get(0).runId;
        assertEquals(RETRY_WAIT, ledger.activeRun("timer").dispatchState);
        assertEquals(Long.valueOf(30_000L), alarm.delays.get(alarm.delays.size() - 1));   // 30 秒后再试
        long[] waits = {30_000L, 60_000L, 120_000L, 240_000L};
        for (int attempt = 2; attempt <= 5; attempt++) {
            scheduler.requestTick();                                         // 没到重试时刻：不会再交
            assertEquals(attempt - 1, host.runs.size());
            clock.advance(waits[attempt - 2]);
            alarm.fire();                                                    // 闹钟到点
            assertEquals(attempt, host.runs.size());
            assertEquals(runId, host.runs.get(attempt - 1).runId);           // 同一条运行
            assertEquals(attempt, host.runs.get(attempt - 1).attempt);
            if (attempt < 5) assertEquals(RETRY_WAIT, ledger.activeRun("timer").dispatchState);   // 交出去又被回绝：接着等
        }
        assertEquals(Arrays.asList("claimed", "claimed", "claimed", "claimed", "claimed"), stateWhenHanded);   // 每次交出去之前都先重新认领落盘
        int alarms = alarm.delays.size();
        scheduler.requestTick();                                            // 第 5 次也没派出去：不再重试，也不用等到下一个重试时刻
        assertEquals(5, host.runs.size());
        assertEquals(FAILED, ledger.history("timer").get(0).dispatchState);
        assertEquals(NOT_STARTED, ledger.history("timer").get(0).executionState);
        assertEquals("paused: 连续 5 次没能派发：没有可加载的宿主", status(ledger, "timer"));
        assertEquals(alarms, alarm.delays.size());                           // 没什么可等的了
    }

    @Test public void aPermanentRejectionFailsTheRunAtOnce() throws Exception {
        LocalJobs ledger = ledger("permanent", "timer", "timer", "", 1);
        Clock clock = new Clock();FakeAlarm alarm = new FakeAlarm();Host host = new Host();
        host.answer = run -> AutomationScheduler.Rejection.permanently("模型配置已改变");
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, alarm);
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        assertEquals(1, host.jobs.size());
        clock.advance(10 * MINUTE);scheduler.requestTick();
        assertEquals(1, host.jobs.size());
        assertEquals(FAILED, ledger.history("timer").get(0).dispatchState);
        assertEquals(PERMANENT_DEFINITION, ledger.history("timer").get(0).failureKind);
        assertEquals("paused: 模型配置已改变", status(ledger, "timer"));
    }

    @Test public void aHostThatThrowsWhileDispatchingIsNotAssumedToHaveRefused() throws Exception {
        LocalJobs ledger = ledger("throws", "timer", "timer", "", 1);
        Clock clock = new Clock();FakeAlarm alarm = new FakeAlarm();Host host = new Host();
        host.answer = run -> { throw new IllegalStateException("队列炸了\n第二行"); };
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, alarm);
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        clock.advance(5 * MINUTE);scheduler.requestTick();
        assertEquals(1, host.jobs.size());                                   // 可能已经排进队列了：不能重试（会双跑）
        AutomationRun run = ledger.history("timer").get(0);
        assertEquals(UNKNOWN, run.dispatchState);
        assertEquals(UNCONFIRMED, run.failureKind);
        assertTrue(run.errorSummary, run.errorSummary.contains("无法确认"));
        assertTrue(run.errorSummary, run.errorSummary.contains("队列炸了"));
        assertFalse(run.errorSummary.contains("\n"));
        assertEquals("paused: 上次执行状态未知，请人工检查", status(ledger, "timer"));
    }

    // ==================== 显式回执 ====================

    @Test public void hostReceiptsSettleTheRunAndTheNextJobIsDispatchedRightAway() throws Exception {
        LocalJobs ledger = openLedger("receipts");
        ledger.configure("[{\"id\":\"a\",\"title\":\"A\",\"prompt\":\"" + PROMPT + "\",\"kind\":\"cron\",\"cron\":\"* * * * *\"},"
                + "{\"id\":\"b\",\"title\":\"B\",\"prompt\":\"" + PROMPT + "\",\"kind\":\"cron\",\"cron\":\"* * * * *\"}]", FP);
        ledger.enable(true);
        Clock clock = new Clock();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        scheduler.requestTick();                                             // 两项都在 T0 到点：一次只派一项
        assertEquals(Arrays.asList("a"), ids(host));
        String runId = host.runs.get(0).runId;
        assertFalse(scheduler.hostStarted("not-this-run"));
        assertTrue(scheduler.hostAccepted(runId));
        assertTrue(scheduler.hostStarted(runId));
        assertEquals(RUNNING, ledger.activeRun("a").executionState);
        assertFalse(scheduler.hostAccepted(runId));                          // 已经不是等着派发的那一条了
        int before = clock.reads.get();                                      // 之后每张回执自己读一次钟，每一拍读一次
        assertTrue(scheduler.hostCompleted(runId, "completed/reviewer_completed"));
        assertEquals(before + 2, clock.reads.get());                         // 一张回执 + 结算完立刻看了一眼
        assertEquals(Arrays.asList("a", "b"), ids(host));                    // 下一项马上派出，不等 10 秒
        assertEquals("completed", status(ledger, "a"));
        assertEquals("dispatched", status(ledger, "b"));
        // 重复的回执不认：只多了回执自己读的那三次钟，没有再看一眼
        assertFalse(scheduler.hostCompleted(runId, "completed"));
        assertFalse(scheduler.hostFailed(runId, "迟到的失败", null));
        assertFalse(scheduler.hostStarted(runId));
        assertEquals(before + 5, clock.reads.get());
        assertTrue(scheduler.hostFailed(host.runs.get(1).runId, "模型调用失败", "failed/model_error"));
        assertEquals("paused: 上次运行未完成，需人工处理", status(ledger, "b"));
        assertEquals("failed/model_error", ledger.history("b").get(0).resultRef);
    }

    @Test public void aRunTheHostNeverHeardBackAboutStaysClaimedUntilTheSchedulerCloses() throws Exception {
        LocalJobs ledger = ledger("unconfirmed", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();                    // 接了，但一直没有回执
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        assertEquals(CLAIMED, ledger.activeRun("timer").dispatchState);
        clock.advance(3 * 60 * MINUTE);scheduler.requestTick();
        assertEquals(1, host.jobs.size());                                   // 不会因为「认领太久」再交一次
        assertEquals("claimed", ledger.activeRun("timer").dispatchState);
    }

    // ==================== 立即运行与取消 ====================

    @Test public void runNowClaimsAManualRunAtOnceAndLeavesTheScheduleAlone() throws Exception {
        LocalJobs ledger = ledger("manual", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(10_000);
        AutomationRun manual = scheduler.runNow("timer");
        assertEquals("timer-" + (T0 + 10_000) + "-manual", manual.runId);
        assertEquals(1, host.jobs.size());                                   // 立即唤醒：已经交给宿主
        assertEquals(T0 + MINUTE, ledger.nextFireAt("timer"));               // 定时的那一次没被推走
        try { scheduler.runNow("timer"); fail(); }
        catch (IllegalStateException busy) { assertTrue(busy.getMessage(), busy.getMessage().contains("正在运行")); }
        assertTrue(scheduler.hostAccepted(manual.runId));
        assertTrue(scheduler.hostCompleted(manual.runId, null));
        assertEquals("armed", status(ledger, "timer"));
        clock.advance(50_000);scheduler.requestTick();
        assertEquals(2, host.jobs.size());
        assertEquals("timer-" + (T0 + MINUTE) + "-schedule", host.runs.get(1).runId);
        assertEquals(2, ledger.history("timer").size());
    }

    @Test public void runNowRefusesADisabledJobAChangedModelAndAClosedScheduler() throws Exception {
        LocalJobs ledger = ledger("refuse", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        try { scheduler.runNow("timer"); fail(); }
        catch (IllegalStateException notStarted) { assertTrue(notStarted.getMessage().contains("没有启动")); }
        scheduler.start(host);
        host.fingerprint = "model-b";
        try { scheduler.runNow("timer"); fail(); }
        catch (IllegalArgumentException changed) { assertTrue(changed.getMessage().contains("模型配置已改变")); }
        host.fingerprint = FP;
        ledger.setEnabled("timer", false, FP);
        try { scheduler.runNow("timer"); fail(); }
        catch (IllegalStateException disabled) { assertTrue(disabled.getMessage().contains("已停用")); }
        assertTrue(host.jobs.isEmpty());
        scheduler.close();
        try { scheduler.runNow("timer"); fail(); }
        catch (IllegalStateException notStarted) { assertTrue(notStarted.getMessage().contains("没有启动")); }
        assertTrue(host.jobs.isEmpty());
    }

    @Test public void cancellingStopsOnlyThatRunAndTheDefinitionStaysArmed() throws Exception {
        LocalJobs ledger = ledger("cancel", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        String first = host.runs.get(0).runId;
        assertTrue(scheduler.hostAccepted(first));
        assertTrue(scheduler.hostStarted(first));
        AutomationRun cancelled = scheduler.cancel("timer", "用户停止");
        assertEquals(CANCELLED, cancelled.dispatchState);
        assertEquals("cancelled", cancelled.executionState);
        assertEquals(Collections.singletonList(first), host.stopped);        // 宿主去停这一轮
        assertFalse(scheduler.hostCompleted(first, "completed"));            // 迟到的完成盖不掉
        assertFalse(scheduler.hostStarted(first));                           // 也不许再开始
        assertEquals(CANCELLED, ledger.history("timer").get(0).dispatchState);
        assertTrue(ledger.snapshot().get(0).enabled);                        // 取消当前运行 ≠ 暂停定义
        assertEquals("armed", status(ledger, "timer"));
        clock.advance(MINUTE);scheduler.requestTick();
        assertEquals(2, host.jobs.size());                                   // 下一次到点照常
        String second = host.runs.get(1).runId;
        assertTrue(scheduler.hostAccepted(second));                          // 排着队还没开始的也撤得掉
        AutomationRun queued = scheduler.cancel("timer", null);
        assertEquals(CANCELLED, queued.dispatchState);
        assertEquals(NOT_STARTED, queued.executionState);                  // 排着队、没开始过的：执行状态不变
        assertEquals("用户停止", queued.errorSummary);
        assertEquals(Arrays.asList(first, second), host.stopped);
        assertNull(scheduler.cancel("timer", "已经没有在跑的了"));
    }

    private static List<String> ids(Host host) {
        List<String> ids = new ArrayList<String>();
        for (LocalJobs.Job job : host.jobs) ids.add(job.id);
        return ids;
    }

    // ==================== 同一时刻只有一拍 ====================

    @Test public void onlyOneTickRunsAtATimeAndOverlappingWakesCollapseIntoOneMoreLook() throws Exception {
        LocalJobs ledger = ledger("single", "timer", "timer", "", 1);
        Clock clock = new Clock();FakeAlarm alarm = new FakeAlarm();Host host = new Host();
        ExecutorService worker = Executors.newSingleThreadExecutor();threads.add(worker);
        final CountDownLatch anchored = new CountDownLatch(1);
        AutomationScheduler.Alarm recording = (delayMillis, wake) -> { alarm.set(delayMillis, wake);anchored.countDown(); };
        AutomationScheduler scheduler = scheduler(ledger, clock, worker, recording);
        final CountDownLatch inDispatch = new CountDownLatch(1), release = new CountDownLatch(1);
        host.onDispatch = run -> { inDispatch.countDown();try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException cut) { Thread.currentThread().interrupt(); } };
        scheduler.start(host);
        assertTrue(anchored.await(5, TimeUnit.SECONDS));                     // 第一拍（记锚点）跑完了
        clock.advance(MINUTE);
        scheduler.requestTick();                                             // 第二拍：交给宿主，宿主卡住
        assertTrue(inDispatch.await(5, TimeUnit.SECONDS));
        for (int wake = 0; wake < 5; wake++) scheduler.requestTick();        // 这一拍还没完：五个唤醒只留一个「再看一眼」
        int during = clock.reads.get();
        release.countDown();
        worker.shutdown();
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(during + 1, clock.reads.get());                         // 补跑了一拍
        assertEquals(1, host.jobs.size());
        assertEquals("claimed", ledger.activeRun("timer").dispatchState);
    }

    @Test public void aWakeFromTheAlarmIsJustARequestTickAndTheProductionAlarmRunsIt() throws Exception {
        LocalJobs ledger = ledger("alarm", "timer", "timer", "", 1);
        Clock clock = new Clock();FakeAlarm alarm = new FakeAlarm();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, alarm);
        scheduler.start(new Host());
        clock.advance(MINUTE);
        alarm.fire();                                                        // 闹钟到点 = 请调度器看一眼
        assertEquals(T0 + 2 * MINUTE, ledger.nextFireAt("timer"));
        final CountDownLatch rang = new CountDownLatch(1);
        AutomationScheduler.Alarm real = AutomationScheduler.timerAlarm();
        real.set(600_000L, () -> { throw new AssertionError("被换掉的唤醒不该跑"); });
        real.set(0L, rang::countDown);
        assertTrue(rang.await(5, TimeUnit.SECONDS));
        real.close();
    }

    // ==================== 单一所有者、退出 ====================

    @Test public void aSecondSchedulerOnTheSameLedgerOnlyWatchesUntilTheFirstOneCloses() throws Exception {
        LocalJobs mine = ledger("owner", "timer", "timer", "", 1);           // 第一个窗口的账本
        LocalJobs theirs = openLedger("owner");                              // 第二个窗口打开同一份
        Clock clock = new Clock();
        Host myHost = new Host(), theirHost = new Host();
        AutomationScheduler first = scheduler(mine, clock, Runnable::run, new FakeAlarm());
        AutomationScheduler second = scheduler(theirs, clock, Runnable::run, new FakeAlarm());
        first.start(myHost);second.start(theirHost);
        assertTrue(first.ownsScheduling());
        assertFalse(second.ownsScheduling());
        clock.advance(MINUTE);
        first.requestTick();second.requestTick();
        assertEquals(1, myHost.jobs.size());                                 // 只有一个窗口在派
        assertTrue(theirHost.jobs.isEmpty());
        String runId = myHost.runs.get(0).runId;
        assertTrue(first.hostAccepted(runId));assertTrue(first.hostStarted(runId));
        // 第二个窗口里：改不了、停不了、立即运行不了
        try { theirs.setEnabled("timer", false, FP); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { second.runNow("timer"); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { second.cancel("timer", "用户停止"); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        assertEquals("armed", status(theirs, "timer"));                      // 它还没去看磁盘：还是打开时的样子
        // 但看得到现在的样子：旁观者的一拍把磁盘上的变化读进来（不改盘、不对账）
        second.poll();
        assertEquals(RUNNING, theirs.activeRun("timer").executionState);
        assertEquals(runId, theirs.activeRun("timer").runId);
        assertFalse(second.hostCompleted(runId, "completed"));               // 旁观者的回执不认
        assertEquals(RUNNING, mine.activeRun("timer").executionState);
        // 第一个窗口退出：锁跟着释放，第二个窗口接手——先重新读盘对账。那次运行退出时还在跑：记「状态未知」等人工，不双跑
        first.close();
        second.requestTick();
        assertTrue(second.ownsScheduling());
        assertEquals("paused: 上次执行状态未知，请人工检查", status(theirs, "timer"));
        assertEquals(UNKNOWN, theirs.history("timer").get(0).dispatchState);
        assertEquals("paused: 上次执行状态未知，请人工检查", diskStatus("owner", "timer"));
        assertTrue(theirHost.jobs.isEmpty());
        second.poll();second.requestTick();
        assertTrue(theirHost.jobs.isEmpty());                                // 不自动重放
    }

    @Test public void closingReleasesARunThatWasNeverHandedToExecution() throws Exception {
        LocalJobs ledger = ledger("close-unstarted", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();                    // 接了，但还没排进队列（没有回执）
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        assertEquals(CLAIMED, ledger.activeRun("timer").dispatchState);
        scheduler.close();
        AutomationRun run = ledger.history("timer").get(0);
        assertEquals(SKIPPED, run.dispatchState);
        assertEquals(ABANDONED, run.failureKind);
        assertEquals("程序退出，这一次没有执行", run.errorSummary);
        assertTrue(ledger.snapshot().get(0).enabled);
        assertEquals("armed", status(ledger, "timer"));
        assertEquals("armed", openLedger("close-unstarted").snapshot().get(0).status);   // 下次启动不会被当成崩溃残留
        int ticks = clock.reads.get();scheduler.requestTick();scheduler.poll();
        assertEquals(ticks, clock.reads.get());                              // 关了就不再看
    }

    @Test public void closingWhileARunIsExecutingLeavesItForTheNextStartToCallItUnknown() throws Exception {
        LocalJobs ledger = ledger("close-running", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        String runId = host.runs.get(0).runId;
        assertTrue(scheduler.hostAccepted(runId));assertTrue(scheduler.hostStarted(runId));
        scheduler.close();
        assertEquals(ADMITTED, ledger.activeRun("timer").dispatchState);    // 不伪报完成，也不伪报取消
        LocalJobs reopened = openLedger("close-running");
        assertEquals("paused: 上次执行状态未知，请人工检查", reopened.snapshot().get(0).status);
        assertEquals(UNKNOWN, reopened.history("timer").get(0).dispatchState);
    }

    @Test public void pollHeartbeatsTheActiveRunAndAsksForAnotherLook() throws Exception {
        LocalJobs ledger = ledger("poll", "timer", "timer", "", 1);
        Clock clock = new Clock();Host host = new Host();
        AutomationScheduler scheduler = scheduler(ledger, clock, Runnable::run, new FakeAlarm());
        scheduler.start(host);
        clock.advance(MINUTE);scheduler.requestTick();
        String runId = host.runs.get(0).runId;
        assertTrue(scheduler.hostAccepted(runId));assertTrue(scheduler.hostStarted(runId));
        clock.advance(40_000);
        int ticks = clock.reads.get();
        scheduler.poll();
        assertEquals(T0 + MINUTE + 40_000, diskRun(dir("poll"), runId).get("heartbeatAt").getAsLong());
        assertEquals(ticks + 2, clock.reads.get());                          // 心跳读一次钟，接着看了一眼
    }

    @Test public void exceptionSummariesAreOneLineAndBounded() {
        assertEquals("", AutomationScheduler.brief(null));
        assertEquals("IOException: 路径 不存在", AutomationScheduler.brief(new IOException("路径  不存在\n")));
        StringBuilder longMessage = new StringBuilder();
        for (int i = 0; i < 100; i++) longMessage.append("很长的话");
        String brief = AutomationScheduler.brief(new IllegalStateException(longMessage.toString()));
        assertTrue(brief, brief.length() < 240);
        assertTrue(brief, brief.endsWith("…"));
        assertFalse(AutomationRetry.retriable(UNCONFIRMED));
    }

    private String diskStatus(String dirName, String id) throws IOException {
        JsonArray file = JsonParser.parseString(new String(Files.readAllBytes(
                Paths.get(root.toString(), ".minion", "reliability", dirName, "jobs.json")), StandardCharsets.UTF_8)).getAsJsonArray();
        for (com.google.gson.JsonElement element : file) {
            JsonObject job = element.getAsJsonObject();
            if (id.equals(job.get("id").getAsString())) return job.get("status").getAsString();
        }
        throw new AssertionError("盘上没有这项任务: " + id);
    }

}
