package com.minion.core.agent;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Workspace;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.minion.core.agent.AutomationRun.ABANDONED;
import static com.minion.core.agent.AutomationRun.ADMITTED;
import static com.minion.core.agent.AutomationRun.CANCELLED;
import static com.minion.core.agent.AutomationRun.COMPLETED;
import static com.minion.core.agent.AutomationRun.EXECUTION_FAILED;
import static com.minion.core.agent.AutomationRun.FAILED;
import static com.minion.core.agent.AutomationRun.MISSED;
import static com.minion.core.agent.AutomationRun.NOT_STARTED;
import static com.minion.core.agent.AutomationRun.PERMANENT_DEFINITION;
import static com.minion.core.agent.AutomationRun.RETRY_WAIT;
import static com.minion.core.agent.AutomationRun.RUNNING;
import static com.minion.core.agent.AutomationRun.SKIPPED;
import static com.minion.core.agent.AutomationRun.SUCCEEDED;
import static com.minion.core.agent.AutomationRun.TRANSIENT_DISPATCH;
import static com.minion.core.agent.AutomationRun.UNKNOWN;
import static com.minion.core.agent.AutomationRun.USER_CANCELLED;
import static org.junit.Assert.*;

/**
 * WP14 运行台账与状态机（账本这一层）：先落盘再派发、稳定的 runId、只认本实例的回执、分类重试、显式结算、取消、
 * 崩溃对账、手动运行不动时间表、misfire 宽限、间隔锚点、Cron 时区、旧文件先备份再改写。
 * 时刻全部由调用方传入，不睡等；断言直接读磁盘上的 jobs.json，不再开一个实例去读（那会把进行中的运行当成崩溃残留对账掉）。
 */
public class AutomationRunLedgerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    /** 2026-12-14（周一）09:00:00，系统时区 */
    static final long T0 = ZonedDateTime.of(2026, 12, 14, 9, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
    static final long MINUTE = 60_000L;
    static final String PROMPT = "执行巡检正文";
    static final String FP = "model-a";
    private static final String LEGACY = "[{\"id\":\"timer\",\"title\":\"巡检\",\"kind\":\"timer\",\"prompt\":\"" + PROMPT + "\","
            + "\"modelFingerprint\":\"model-a\",\"watchDir\":\"\",\"status\":\"disabled\",\"lastRun\":0,\"intervalMinutes\":5,"
            + "\"allowedTools\":[\"Read\"],\"watchDepth\":1,\"cron\":\"\",\"grants\":[],\"deliverDir\":\"\"}]";
    private Path root;

    @Before public void setUp() throws Exception { root = tmp.newFolder("project").toPath(); }

    private Path dir() { return Paths.get(root.toString(), ".minion", "reliability", "s1"); }
    private Path file() { return dir().resolve("jobs.json"); }
    private LocalJobs open() throws Exception { return new LocalJobs(new Workspace(root.toString()), dir()); }
    private static String text(Path path) throws IOException { return new String(Files.readAllBytes(path), StandardCharsets.UTF_8); }
    private JsonArray onDisk() throws IOException { return JsonParser.parseString(text(file())).getAsJsonArray(); }
    private static JsonObject job(JsonArray file, int index) { return file.get(index).getAsJsonObject(); }
    private static JsonObject run(JsonArray file, int index) {
        JsonArray runs = job(file, index).getAsJsonArray("runs");
        return runs.get(runs.size() - 1).getAsJsonObject();
    }
    private static boolean absent(JsonObject object, String key) { return object.get(key) == null || object.get(key).isJsonNull(); }
    private static String str(JsonObject object, String key) { return object.get(key).getAsString(); }
    private static long at(JsonObject object, String key) { return object.get(key).getAsLong(); }
    private static int count(String text, String part) {
        int seen = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) seen++;
        return seen;
    }

    /** 一项已启用的定时任务（每 intervalMinutes 分钟） */
    private LocalJobs timerLedger(int intervalMinutes) throws Exception {
        LocalJobs jobs = open();
        jobs.configure("[{\"id\":\"timer\",\"title\":\"巡检\",\"prompt\":\"" + PROMPT + "\",\"intervalMinutes\":" + intervalMinutes + "}]", FP);
        jobs.enable(true);
        return jobs;
    }

    private static LocalJobs.Job form(String kind, String cron) {
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "巡检"; form.kind = kind; form.cron = cron; form.prompt = PROMPT;
        return form;
    }

    /** 定时任务在 at 这一刻认领到的那一次（第一次调用只记锚点） */
    private static LocalJobs.Job claimTimer(LocalJobs jobs, long at) throws Exception {
        assertNull("第一次调用只记锚点", jobs.claimDue(T0, true, FP));
        return jobs.claimDue(at, true, FP);
    }

    private static String runId(LocalJobs.Job claimed) { return claimed.activeRunId; }

    // ==================== 认领：先落盘，再把任务交给派发方 ====================

    @Test public void aClaimIsOnDiskBeforeTheJobIsHandedOverAndOnlyOneRunIsClaimedAtATime() throws Exception {
        LocalJobs jobs = timerLedger(1);
        LocalJobs.Job due = claimTimer(jobs, T0 + MINUTE);
        assertNotNull(due);
        JsonArray file = onDisk();
        JsonObject stored = job(file, 0);
        assertEquals("timer-" + (T0 + MINUTE) + "-schedule", runId(due));   // runId = 任务 + 计划时刻 + 触发方式
        assertEquals(runId(due), str(stored, "activeRunId"));
        assertEquals("dispatched", str(stored, "status"));
        assertEquals(T0 + 2 * MINUTE, at(stored, "nextFireAt"));
        JsonObject run = run(file, 0);
        assertEquals(runId(due), str(run, "runId"));
        assertEquals("claimed", str(run, "dispatchState"));
        assertEquals(NOT_STARTED, str(run, "executionState"));              // 认领了不等于在执行
        assertEquals("schedule", str(run, "trigger"));
        assertEquals(T0 + MINUTE, at(run, "scheduledAt"));
        assertEquals(1, run.get("attempt").getAsInt());
        assertEquals(1, run.get("definitionVersion").getAsInt());
        assertEquals(jobs.ownerEpoch(), str(run, "ownerEpoch"));
        assertEquals(T0 + MINUTE, at(run, "claimedAt"));
        // 同一时刻再来的认领（另一个 tick、另一个入口），以及很久以后：都是这一条在跑，不再给第二条
        assertNull(jobs.claimDue(T0 + MINUTE, true, FP));
        assertNull(jobs.claimDue(T0 + 30 * MINUTE, true, FP));
        assertEquals(1, stored.getAsJsonArray("runs").size());
        assertEquals(runId(due), jobs.activeRun("timer").runId);
    }

    @Test public void aDueJobIsNotClaimedAgainWhileAnEarlierRunOfItIsStillActive() throws Exception {
        LocalJobs jobs = open();                                            // 每分钟的 Cron：上一条还没结束，下一分钟就到点了
        jobs.configure("[{\"id\":\"clock\",\"title\":\"巡检\",\"kind\":\"cron\",\"cron\":\"* * * * *\",\"prompt\":\"" + PROMPT + "\"}]", FP);
        jobs.enable(true);
        jobs.claimDue(T0 - 10_000, true, FP);                               // 第一次见到（8:59:50）：只记时间表——这一分钟的 8:59 那一次在 60 秒宽限里
        String first = runId(jobs.claimDue(T0 + 1_000, true, FP));
        assertEquals("clock-" + (T0 - MINUTE) + "-schedule", first);
        assertEquals(T0 + MINUTE, jobs.nextFireAt("clock"));
        String before = text(file());
        assertNull(jobs.claimDue(T0 + MINUTE + 1_000, true, FP));           // 到点了，但上一条还在：不派第二条，也不写盘
        assertEquals(before, text(file()));
        assertEquals(first, jobs.activeRun("clock").runId);
        assertTrue(jobs.dispatchAccepted(first, jobs.ownerEpoch(), T0 + MINUTE + 2_000));   // 上一条照常往下走
        assertNull(jobs.claimDue(T0 + MINUTE + 3_000, true, FP));
        assertEquals(1, onDisk().get(0).getAsJsonObject().getAsJsonArray("runs").size());
        assertTrue(jobs.onRunFinished(first, jobs.ownerEpoch(), CANCELLED, USER_CANCELLED, "用户停止", null, T0 + MINUTE + 4_000));
        // 上一条结束了：过点的那一次还在宽限里，照常派发
        assertEquals("clock-" + (T0 + MINUTE) + "-schedule", runId(jobs.claimDue(T0 + MINUTE + 5_000, true, FP)));
        assertEquals(2, jobs.history("clock").size());
    }

    @Test public void nothingIsClaimedWhileTheHostIsBusy() throws Exception {
        LocalJobs jobs = timerLedger(1);
        assertNull(jobs.claimDue(T0, false, FP));                          // 用户正在用这个对话：不认领，也还不记锚点
        assertEquals(0, at(job(onDisk(), 0), "nextFireAt"));
        assertNull(jobs.claimDue(T0 + MINUTE, true, FP));                   // 空下来了才从这一刻起算
        assertEquals(T0 + 2 * MINUTE, jobs.nextFireAt("timer"));
        assertEquals(T0 + 2 * MINUTE, at(job(onDisk(), 0), "nextFireAt"));  // 界面上「下一次触发」读的就是它
        assertNull(jobs.claimDue(T0 + 2 * MINUTE - 1, true, FP));
        assertEquals("timer", jobs.claimDue(T0 + 2 * MINUTE, true, FP).id);
    }

    @Test public void theLegacyTickEntryHandsOutJobsThatCountAsExecuting() throws Exception {
        LocalJobs jobs = timerLedger(1);
        assertNull(jobs.tick(T0, false, false, FP));
        assertEquals("timer", jobs.tick(T0 + MINUTE, false, false, FP).id);
        JsonObject run = run(onDisk(), 0);
        assertEquals(ADMITTED, str(run, "dispatchState"));
        assertEquals(RUNNING, str(run, "executionState"));                   // 这个入口不回报「已接受」：交出去就是在执行
        assertEquals("paused: 上次执行状态未知，请人工检查", open().snapshot().get(0).status);   // 跑着跑着退出 = 执行状态未知
    }

    // ==================== 回执：只认带着本实例 ownerEpoch 的，且只认一次 ====================

    @Test public void onlyReceiptsCarryingTheOwnerEpochAreHonouredAndOnlyOnce() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE)), epoch = jobs.ownerEpoch();
        assertFalse(jobs.dispatchAccepted(runId, "another-process", T0 + MINUTE));
        assertEquals("claimed", str(run(onDisk(), 0), "dispatchState"));
        assertTrue(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE + 1_000));
        JsonObject run = run(onDisk(), 0);
        assertEquals(ADMITTED, str(run, "dispatchState"));
        assertEquals(NOT_STARTED, str(run, "executionState"));               // 宿主接受了串行执行，但还没轮到它
        assertEquals(0, at(run, "startedAt"));
        assertTrue(jobs.runStarted(runId, epoch, T0 + MINUTE + 5_000));
        run = run(onDisk(), 0);
        assertEquals(ADMITTED, str(run, "dispatchState"));
        assertEquals(RUNNING, str(run, "executionState"));
        assertEquals(T0 + MINUTE + 5_000, at(run, "startedAt"));
        // 跑着的时候：别的实例的回执、没带实例标记的回执、不是终态的回执——都不认，也不写盘（不能等到它结束了才靠「只认一次」挡住）
        String live = text(file());
        assertFalse(jobs.onRunFinished(runId, "another-process", COMPLETED, null, null, "completed/elsewhere", T0 + MINUTE + 6_000));
        assertFalse(jobs.onRunFinished(runId, null, FAILED, EXECUTION_FAILED, null, null, T0 + MINUTE + 6_000));
        assertFalse(jobs.onRunFinished(runId, epoch, RUNNING, null, null, null, T0 + MINUTE + 6_000));
        assertEquals(live, text(file()));
        assertEquals(RUNNING, jobs.activeRun("timer").executionState);
        assertTrue(jobs.onRunFinished(runId, epoch, COMPLETED, null, null, "completed/reviewer_completed", T0 + MINUTE + 90_000));
        JsonObject stored = job(onDisk(), 0);
        run = run(onDisk(), 0);
        assertEquals(COMPLETED, str(run, "dispatchState"));
        assertEquals(SUCCEEDED, str(run, "executionState"));
        assertEquals("completed/reviewer_completed", str(run, "resultRef"));
        assertEquals(T0 + MINUTE + 90_000, at(run, "finishedAt"));
        assertTrue(absent(stored, "activeRunId"));
        assertEquals(0, at(stored, "retryAt"));
        assertTrue(stored.get("enabled").getAsBoolean());
        assertEquals("completed", str(stored, "status"));
        // 重复的回执、迟到的「开始 / 接受」、别的实例的回执：都不认，也不写盘
        String before = text(file());
        assertFalse(jobs.onRunFinished(runId, epoch, FAILED, EXECUTION_FAILED, null, null, T0 + MINUTE + 100_000));
        assertFalse(jobs.onRunFinished(runId, epoch, UNKNOWN, ABANDONED, null, null, T0 + MINUTE + 100_000));
        assertFalse(jobs.onRunFinished(runId, "another-process", COMPLETED, null, null, null, T0 + MINUTE + 100_000));
        assertFalse(jobs.onRunFinished(runId, null, COMPLETED, null, null, null, T0 + MINUTE + 100_000));
        assertFalse(jobs.onRunFinished(runId, epoch, RUNNING, null, null, null, T0 + MINUTE + 100_000));   // 不是终态
        assertFalse(jobs.runStarted(runId, epoch, T0 + MINUTE + 100_000));
        assertFalse(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE + 100_000));
        assertEquals(before, text(file()));
        assertNull(jobs.activeRun("timer"));
        assertEquals(COMPLETED, jobs.history("timer").get(0).dispatchState);
    }

    @Test public void aReceiptForADeletedJobIsNotWrittenAnywhere() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE)), epoch = jobs.ownerEpoch();
        jobs.cancel(runId, epoch, "用户停止", T0 + MINUTE + 1_000);
        jobs.deleteJob("timer");
        String before = text(file());
        assertFalse(jobs.onRunFinished(runId, epoch, COMPLETED, null, null, null, T0 + MINUTE + 2_000));
        assertEquals(before, text(file()));                                 // 任务都删了：没有地方可写，也不把它复活回来
        assertEquals(0, onDisk().size());
    }

    // ==================== 分类重试 ====================

    @Test public void transientDispatchFailuresBackOffAndGiveUpAfterFiveAttempts() throws Exception {
        LocalJobs jobs = timerLedger(1);
        long now = T0 + MINUTE;
        String runId = runId(claimTimer(jobs, now)), epoch = jobs.ownerEpoch();
        long[] waits = {30_000L, 60_000L, 120_000L, 240_000L};
        for (int failure = 1; failure <= 4; failure++) {
            LocalJobs.Retry retry = jobs.dispatchRejected(runId, epoch, TRANSIENT_DISPATCH, "没有可加载的宿主", now);
            assertNotNull("第 " + failure + " 次失败之后应该还会重试", retry);
            assertEquals(now + waits[failure - 1], retry.retryAt);
            assertEquals(failure + 1, retry.attempt);
            assertEquals(5, retry.maxAttempts);
            JsonObject stored = job(onDisk(), 0);
            JsonObject run = run(onDisk(), 0);
            assertEquals(RETRY_WAIT, str(run, "dispatchState"));
            assertEquals(failure, run.get("attempt").getAsInt());
            assertEquals(NOT_STARTED, str(run, "executionState"));          // 始终没交给执行
            assertEquals(TRANSIENT_DISPATCH, str(run, "failureKind"));
            assertEquals("retry_wait", str(stored, "status"));
            assertEquals(retry.retryAt, at(stored, "retryAt"));
            assertNull(jobs.retryDue(retry.retryAt - 1));                    // 没到重试时刻
            now = retry.retryAt;
            assertEquals(runId, runId(jobs.retryDue(now)));                   // 同一条运行、同一个 runId
            JsonObject again = run(onDisk(), 0);
            assertEquals(failure + 1, again.get("attempt").getAsInt());
            assertEquals("claimed", str(again, "dispatchState"));
            assertEquals("dispatched", str(job(onDisk(), 0), "status"));
        }
        assertNull(jobs.dispatchRejected(runId, epoch, TRANSIENT_DISPATCH, "没有可加载的宿主", now));   // 第 5 次：不再重试
        JsonObject stored = job(onDisk(), 0);
        JsonObject run = run(onDisk(), 0);
        assertEquals(FAILED, str(run, "dispatchState"));
        assertEquals(NOT_STARTED, str(run, "executionState"));
        assertEquals(5, run.get("attempt").getAsInt());
        assertEquals(TRANSIENT_DISPATCH, str(run, "failureKind"));
        assertEquals("连续 5 次没能派发：没有可加载的宿主", str(run, "errorSummary"));
        assertFalse(stored.get("enabled").getAsBoolean());
        assertEquals("paused: 连续 5 次没能派发：没有可加载的宿主", str(stored, "status"));
        assertEquals(0, at(stored, "retryAt"));
        assertEquals(1, stored.getAsJsonArray("runs").size());               // 重试沿用同一条运行记录
        assertNull(jobs.retryDue(now + 10 * MINUTE));
        assertNull(jobs.claimDue(now + 10 * MINUTE, true, FP));              // 停用等人工，不自己再跑
    }

    @Test public void theScheduleCannotBypassARunThatIsWaitingForARetry() throws Exception {
        LocalJobs jobs = open();
        jobs.configure("[{\"id\":\"c\",\"title\":\"巡检\",\"kind\":\"cron\",\"cron\":\"* * * * *\",\"prompt\":\"" + PROMPT + "\"}]", FP);
        jobs.enable(true);
        jobs.claimDue(T0, true, FP);                                         // 第一次只排程：T0 整的这一分钟
        String runId = runId(jobs.claimDue(T0 + 10_000, true, FP));
        assertEquals("c-" + T0 + "-schedule", runId);
        LocalJobs.Retry retry = jobs.dispatchRejected(runId, jobs.ownerEpoch(), TRANSIENT_DISPATCH, "串行队列暂时不可用", T0 + 10_000);
        assertEquals(T0 + 40_000, retry.retryAt);
        assertEquals(T0 + MINUTE, jobs.nextFireAt("c"));                   // 下一分钟；重试没有改写下一次触发的时刻
        // 下一分钟那一次到点了：上一条还在等重试，不能绕过去另起一条
        assertNull(jobs.claimDue(T0 + MINUTE + 20_000, true, FP));
        assertEquals(RETRY_WAIT, jobs.activeRun("c").dispatchState);
        assertEquals(1, jobs.history("c").size());
        assertEquals(runId, runId(jobs.retryDue(retry.retryAt)));
        assertEquals(2, jobs.activeRun("c").attempt);
    }

    @Test public void aPermanentProblemFailsTheRunAtOnceAndPausesTheDefinition() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE));
        assertNull(jobs.dispatchRejected(runId, jobs.ownerEpoch(), PERMANENT_DEFINITION, "授权封条失效", T0 + MINUTE));
        JsonObject stored = job(onDisk(), 0);
        JsonObject run = run(onDisk(), 0);
        assertEquals(FAILED, str(run, "dispatchState"));
        assertEquals(NOT_STARTED, str(run, "executionState"));
        assertEquals(PERMANENT_DEFINITION, str(run, "failureKind"));
        assertEquals("授权封条失效", str(run, "errorSummary"));
        assertEquals(1, run.get("attempt").getAsInt());
        assertFalse(stored.get("enabled").getAsBoolean());
        assertEquals("paused: 授权封条失效", str(stored, "status"));
        assertEquals(0, at(stored, "retryAt"));
        assertNull(jobs.retryDue(T0 + 60 * MINUTE));
        assertNull(jobs.claimDue(T0 + 60 * MINUTE, true, FP));
    }

    @Test public void retryBackoffIsCappedAndOnlyTransientDispatchTroubleIsRetried() {
        assertEquals(30_000L, AutomationRetry.delayMillis(1, 30_000L, 900_000L));
        assertEquals(60_000L, AutomationRetry.delayMillis(2, 30_000L, 900_000L));
        assertEquals(120_000L, AutomationRetry.delayMillis(3, 30_000L, 900_000L));
        assertEquals(240_000L, AutomationRetry.delayMillis(4, 30_000L, 900_000L));
        assertEquals(480_000L, AutomationRetry.delayMillis(5, 30_000L, 900_000L));
        assertEquals(900_000L, AutomationRetry.delayMillis(6, 30_000L, 900_000L));   // 960 秒被 15 分钟封顶
        assertEquals(900_000L, AutomationRetry.delayMillis(50, 30_000L, 900_000L));
        assertEquals(900_000L, AutomationRetry.delayMillis(400, 1L, 900_000L));       // 再多次也不会溢出
        assertEquals(30_000L, AutomationRetry.delayMillis(3, 30_000L, 5_000L));       // 封顶比起始还小：按起始算
        assertEquals(30_000L, AutomationRetry.delayMillis(1, 0, 0));                   // 参数为 0：用默认值
        assertFalse(AutomationRetry.exhausted(4, 5));
        assertTrue(AutomationRetry.exhausted(5, 5));
        assertTrue(AutomationRetry.exhausted(1, 0));
        assertTrue(AutomationRetry.retriable(TRANSIENT_DISPATCH));
        for (String kind : new String[]{PERMANENT_DEFINITION, EXECUTION_FAILED, USER_CANCELLED, ABANDONED, MISSED, null, ""})
            assertFalse("不该重试: " + kind, AutomationRetry.retriable(kind));
    }

    // ==================== 执行失败、取消、停用 ====================

    @Test public void aFailureAfterExecutionStartedPausesTheDefinitionAndIsNeverReplayed() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE)), epoch = jobs.ownerEpoch();
        assertTrue(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE));
        assertTrue(jobs.runStarted(runId, epoch, T0 + MINUTE + 1_000));
        assertTrue(jobs.onRunFinished(runId, epoch, FAILED, EXECUTION_FAILED, "模型调用失败：连接被重置", null, T0 + MINUTE + 40_000));
        JsonObject stored = job(onDisk(), 0);
        JsonObject run = run(onDisk(), 0);
        assertEquals(FAILED, str(run, "dispatchState"));
        assertEquals("failed", str(run, "executionState"));
        assertEquals(EXECUTION_FAILED, str(run, "failureKind"));
        assertEquals("模型调用失败：连接被重置", str(run, "errorSummary"));
        assertFalse(stored.get("enabled").getAsBoolean());
        assertEquals("paused: 上次运行未完成，需人工处理", str(stored, "status"));
        // 之后再到点也不跑：等人工核对之后显式重新启用。只读任务也一样不自动重放
        assertNull(jobs.claimDue(T0 + 30 * MINUTE, true, FP));
        assertNull(jobs.retryDue(T0 + 30 * MINUTE));
        assertEquals(1, jobs.history("timer").size());
    }

    @Test public void cancellingTheCurrentRunKeepsTheDefinitionArmedAndLateReceiptsCannotOverwriteIt() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE)), epoch = jobs.ownerEpoch();
        assertTrue(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE));
        assertTrue(jobs.runStarted(runId, epoch, T0 + MINUTE + 1_000));
        assertNull(jobs.cancel(runId, "another-process", "用户停止", T0 + MINUTE + 2_000));   // 别的实例发来的取消不认
        assertEquals(RUNNING, jobs.activeRun("timer").executionState);
        AutomationRun cancelled = jobs.cancel(runId, epoch, "用户停止", T0 + MINUTE + 2_000);
        assertNotNull(cancelled);
        assertEquals(CANCELLED, cancelled.dispatchState);
        assertEquals("cancelled", cancelled.executionState);                // 已经交给执行了：宿主要去停这一轮
        assertEquals(T0 + MINUTE + 2_000, cancelled.finishedAt);
        JsonObject stored = job(onDisk(), 0);
        assertTrue(stored.get("enabled").getAsBoolean());                    // 取消当前运行 ≠ 暂停定义
        assertEquals("armed", str(stored, "status"));
        assertTrue(absent(stored, "activeRunId"));
        // 迟到的完成 / 失败回执盖不掉「已取消」
        assertFalse(jobs.onRunFinished(runId, epoch, COMPLETED, null, null, null, T0 + MINUTE + 50_000));
        assertFalse(jobs.onRunFinished(runId, epoch, FAILED, EXECUTION_FAILED, null, null, T0 + MINUTE + 50_000));
        assertEquals(CANCELLED, str(run(onDisk(), 0), "dispatchState"));
        assertEquals(USER_CANCELLED, str(run(onDisk(), 0), "failureKind"));
        assertEquals("用户停止", str(run(onDisk(), 0), "errorSummary"));
        // 定义还开着：下一次到点照常派发；针对上一条运行的取消不会误停新来的这一条
        String next = runId(jobs.claimDue(T0 + 2 * MINUTE, true, FP));
        assertEquals("timer-" + (T0 + 2 * MINUTE) + "-schedule", next);
        assertNull(jobs.cancel(runId, epoch, "用户停止", T0 + 2 * MINUTE + 1_000));
        assertEquals(next, jobs.activeRun("timer").runId);
        assertEquals(2, jobs.history("timer").size());
        assertEquals(next, jobs.history("timer").get(0).runId);              // 新的在前
    }

    @Test public void aRunCancelledBeforeItStartedStaysNotStarted() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE));
        AutomationRun cancelled = jobs.cancel(runId, jobs.ownerEpoch(), null, T0 + MINUTE + 1_000);
        assertEquals(NOT_STARTED, cancelled.executionState);                 // 没交给执行：执行状态不能写成失败或取消
        assertEquals("用户停止", cancelled.errorSummary);
        assertFalse(jobs.runStarted(runId, jobs.ownerEpoch(), T0 + MINUTE + 2_000));   // 取消之后宿主说「开始了」：不认
        assertEquals(NOT_STARTED, str(run(onDisk(), 0), "executionState"));
    }

    @Test public void pausingADefinitionCancelsARetryThatWasNeverDispatchedButLeavesARunningRunAlone() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE));
        long retryAt = jobs.dispatchRejected(runId, jobs.ownerEpoch(), TRANSIENT_DISPATCH, "宿主不可用", T0 + MINUTE).retryAt;
        jobs.setEnabled("timer", false, FP);                                 // 用户停用：还没派出去的重试一并取消
        AutomationRun dropped = jobs.history("timer").get(0);
        assertEquals(CANCELLED, dropped.dispatchState);
        assertEquals(NOT_STARTED, dropped.executionState);
        assertEquals(USER_CANCELLED, dropped.failureKind);
        assertTrue(dropped.errorSummary.contains("等待中的重试取消"));
        LocalJobs.Job stored = jobs.snapshot().get(0);
        assertFalse(stored.enabled);
        assertEquals("disabled", stored.status);
        assertNull(stored.activeRunId);
        assertNull(jobs.retryDue(retryAt));
        assertNull(jobs.claimDue(T0 + 20 * MINUTE, true, FP));
        // 重新启用之后照常跑；这次接受了、开始执行了，再停用定义：这一轮不动，恢复标记保留
        jobs.setEnabled("timer", true, FP);
        assertNull(jobs.claimDue(T0 + 39 * MINUTE, true, FP));
        String running = runId(jobs.claimDue(T0 + 40 * MINUTE, true, FP));
        assertTrue(jobs.dispatchAccepted(running, jobs.ownerEpoch(), T0 + 40 * MINUTE));
        assertTrue(jobs.runStarted(running, jobs.ownerEpoch(), T0 + 40 * MINUTE + 1_000));
        jobs.setEnabled("timer", false, FP);
        assertEquals("dispatched", jobs.snapshot().get(0).status);
        assertEquals(RUNNING, jobs.activeRun("timer").executionState);
        assertTrue(jobs.onRunFinished(running, jobs.ownerEpoch(), COMPLETED, null, null, null, T0 + 41 * MINUTE));
        assertEquals("disabled", jobs.snapshot().get(0).status);             // 迟到的回执不把停用的定义重新打开
        assertFalse(jobs.snapshot().get(0).enabled);
    }

    // ==================== 崩溃对账 ====================

    @Test public void aCrashBeforeTheRunWasDispatchedRecordsItAsSkippedAndTheDefinitionCarriesOn() throws Exception {
        claimTimer(timerLedger(1), T0 + MINUTE);                             // 认领之后程序就退出了：没人回报过「已接受」
        LocalJobs reopened = open();
        LocalJobs.Job stored = reopened.snapshot().get(0);
        assertTrue(stored.enabled);
        assertEquals("armed", stored.status);
        assertNull(stored.activeRunId);
        AutomationRun run = reopened.history("timer").get(0);
        assertEquals(SKIPPED, run.dispatchState);
        assertEquals(NOT_STARTED, run.executionState);
        assertEquals(ABANDONED, run.failureKind);
        assertEquals("程序在派发之前退出，这一次没有执行", run.errorSummary);
        assertEquals("armed", str(job(onDisk(), 0), "status"));
        assertNull(reopened.claimDue(T0 + 5 * MINUTE, true, FP));
        assertEquals("timer", reopened.claimDue(T0 + 6 * MINUTE, true, FP).id);   // 重新排程之后照常跑
    }

    @Test public void aCrashWhileARetryWasPendingAlsoCountsAsNotRun() throws Exception {
        LocalJobs first = timerLedger(1);
        String runId = runId(claimTimer(first, T0 + MINUTE));
        first.dispatchRejected(runId, first.ownerEpoch(), TRANSIENT_DISPATCH, "宿主不可用", T0 + MINUTE);
        LocalJobs reopened = open();
        LocalJobs.Job stored = reopened.snapshot().get(0);
        assertTrue(stored.enabled);
        assertEquals("armed", str(job(onDisk(), 0), "status"));               // 不留着「等待重试」的状态
        assertEquals(SKIPPED, reopened.history("timer").get(0).dispatchState);
        assertNull(reopened.retryDue(T0 + MINUTE + 60_000));
    }

    @Test public void aCrashWhileRunningLeavesTheRunUnknownAndPausesTheDefinitionForAHuman() throws Exception {
        LocalJobs first = timerLedger(1);
        String runId = runId(claimTimer(first, T0 + MINUTE)), epoch = first.ownerEpoch();
        assertTrue(first.dispatchAccepted(runId, epoch, T0 + MINUTE));
        assertTrue(first.runStarted(runId, epoch, T0 + MINUTE + 1_000));
        first.heartbeat(runId, epoch, T0 + MINUTE + 40_000);
        LocalJobs reopened = open();
        LocalJobs.Job stored = reopened.snapshot().get(0);
        assertFalse(stored.enabled);
        assertEquals("paused: 上次执行状态未知，请人工检查", stored.status);
        AutomationRun run = reopened.history("timer").get(0);
        assertEquals(UNKNOWN, run.dispatchState);
        assertEquals("unknown", run.executionState);                         // 不伪报成功，也不伪报失败
        assertEquals(ABANDONED, run.failureKind);
        assertTrue(run.errorSummary.contains("结果未知，不自动重放"));
        assertTrue("带上最后一次心跳的时刻: " + run.errorSummary, run.errorSummary.contains("09:01:40"));
        assertNull(reopened.claimDue(T0 + 60 * MINUTE, true, FP));            // 不自动重放，只读任务也一样
        // 旧进程迟到的回执：新实例不认，unknown 不会被改成成功
        assertFalse(reopened.onRunFinished(runId, epoch, COMPLETED, null, null, null, T0 + 60 * MINUTE));
        assertEquals(UNKNOWN, str(run(onDisk(), 0), "dispatchState"));
        assertEquals("paused: 上次执行状态未知，请人工检查", str(job(onDisk(), 0), "status"));
    }

    @Test public void aLeftoverRunOfAnOlderDefinitionOnlyGoesToHistory() throws Exception {
        LocalJobs first = timerLedger(1);
        String runId = runId(claimTimer(first, T0 + MINUTE)), epoch = first.ownerEpoch();
        assertTrue(first.dispatchAccepted(runId, epoch, T0 + MINUTE));
        assertTrue(first.runStarted(runId, epoch, T0 + MINUTE + 1_000));
        // 认领之后定义在别处被改过（版本 1 → 2），状态还留着「运行中」的标记
        JsonArray file = onDisk();
        job(file, 0).addProperty("definitionVersion", 2);
        Files.write(file(), new GsonBuilder().setPrettyPrinting().create().toJson(file).getBytes(StandardCharsets.UTF_8));
        LocalJobs reopened = open();
        LocalJobs.Job stored = reopened.snapshot().get(0);
        assertTrue(stored.enabled);                                           // 旧定义那次运行不拖累新定义
        assertEquals("armed", stored.status);
        assertEquals(2, stored.definitionVersion);
        assertEquals(1, reopened.history("timer").get(0).definitionVersion);
        assertEquals(UNKNOWN, reopened.history("timer").get(0).dispatchState);
        assertNull(reopened.claimDue(T0 + MINUTE, true, FP));
        assertNotNull(reopened.claimDue(T0 + 2 * MINUTE, true, FP));
    }

    // ==================== 手动运行 ====================

    @Test public void aManualRunHasItsOwnIdAndLeavesTheScheduleAlone() throws Exception {
        LocalJobs jobs = timerLedger(1);
        jobs.claimDue(T0, true, FP);
        LocalJobs.Job manual = jobs.claimManual("timer", T0 + 10_000, FP);
        String runId = runId(manual), epoch = jobs.ownerEpoch();
        assertEquals("timer-" + (T0 + 10_000) + "-manual", runId);
        assertEquals("manual", str(run(onDisk(), 0), "trigger"));
        assertEquals(T0 + MINUTE, jobs.nextFireAt("timer"));                 // 下一次定时触发没被推走
        assertEquals(T0 + MINUTE, at(job(onDisk(), 0), "nextFireAt"));
        assertEquals(0, at(job(onDisk(), 0), "lastRun"));                    // 手动运行不计入时间表
        // 手动运行进行中：定时的那一次到点也不双跑，再点一次「立即运行」也不双跑
        assertNull(jobs.claimDue(T0 + MINUTE, true, FP));
        try { jobs.claimManual("timer", T0 + MINUTE + 1_000, FP); fail(); }
        catch (IllegalStateException busy) { assertTrue(busy.getMessage(), busy.getMessage().contains("正在运行")); }
        assertTrue(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE + 2_000));
        assertTrue(jobs.runStarted(runId, epoch, T0 + MINUTE + 3_000));
        assertTrue(jobs.onRunFinished(runId, epoch, COMPLETED, null, null, null, T0 + MINUTE + 4_000));
        assertEquals(0, at(job(onDisk(), 0), "lastRun"));
        assertEquals("armed", str(job(onDisk(), 0), "status"));
        // 错过的那一次定时还在宽限之内：马上派发，按定时运行记
        LocalJobs.Job scheduled = jobs.claimDue(T0 + MINUTE + 5_000, true, FP);
        assertEquals("timer-" + (T0 + MINUTE) + "-schedule", runId(scheduled));
        assertEquals(T0 + MINUTE + 5_000, at(job(onDisk(), 0), "lastRun"));
        assertTrue(jobs.onRunFinished(runId(scheduled), epoch, COMPLETED, null, null, null, T0 + MINUTE + 6_000));
        assertEquals("completed", str(job(onDisk(), 0), "status"));
        assertEquals(2, jobs.history("timer").size());
        assertEquals(runId, jobs.history("timer").get(1).runId);
    }

    @Test public void aManualRunNeedsAnEnabledDefinitionOnTheSameModelAndNoOtherRunInFlight() throws Exception {
        LocalJobs jobs = open();
        jobs.configure("[{\"id\":\"a\",\"title\":\"A\",\"prompt\":\"" + PROMPT + "\",\"intervalMinutes\":1},"
                + "{\"id\":\"b\",\"title\":\"B\",\"prompt\":\"" + PROMPT + "\",\"intervalMinutes\":1}]", FP);
        jobs.enable(true);
        try { jobs.claimManual("a", T0, "model-b"); fail(); }
        catch (IllegalArgumentException changed) { assertTrue(changed.getMessage().contains("模型配置已改变")); }
        jobs.setEnabled("a", false, FP);
        try { jobs.claimManual("a", T0, FP); fail(); }
        catch (IllegalStateException disabled) { assertTrue(disabled.getMessage().contains("已停用")); }
        try { jobs.claimManual("nope", T0, FP); fail(); }
        catch (IllegalArgumentException missing) { assertTrue(missing.getMessage().contains("任务已不存在")); }
        assertEquals("b", jobs.claimManual("b", T0, FP).id);
        try { jobs.claimManual("a", T0, FP); fail(); }                       // a 还停用着，但先查到的是另一项在跑
        catch (IllegalStateException busy) { assertTrue(busy.getMessage(), busy.getMessage().contains("另一项任务正在运行")); }
    }

    @Test public void theNextWakeUpIsTheEarliestPendingMoment() throws Exception {
        LocalJobs jobs = timerLedger(1);
        assertEquals(-1, jobs.nextWakeupMillis(T0));                         // 还没排程：没什么可等的
        jobs.claimDue(T0, true, FP);
        assertEquals(T0 + MINUTE, jobs.nextWakeupMillis(T0 + 10_000));
        assertEquals(-1, jobs.nextWakeupMillis(T0 + MINUTE));                // 到点了：这一拍就该派发，不是「等」
        String runId = runId(claimTimer(jobs, T0 + MINUTE));
        long retryAt = jobs.dispatchRejected(runId, jobs.ownerEpoch(), TRANSIENT_DISPATCH, "宿主不可用", T0 + MINUTE).retryAt;
        assertEquals(retryAt, jobs.nextWakeupMillis(T0 + MINUTE + 5_000));    // 重试时刻早于下一次触发
        assertEquals(T0 + 2 * MINUTE, jobs.nextWakeupMillis(retryAt));
    }

    // ==================== 心跳 ====================

    @Test public void heartbeatsReachDiskAtMostEveryThirtySecondsAndALongRunIsNeverReclaimed() throws Exception {
        LocalJobs jobs = timerLedger(1);
        String runId = runId(claimTimer(jobs, T0 + MINUTE)), epoch = jobs.ownerEpoch();
        assertTrue(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE));
        assertTrue(jobs.runStarted(runId, epoch, T0 + MINUTE + 1_000));
        jobs.heartbeat(runId, epoch, T0 + MINUTE + 20_000);
        assertEquals(T0 + MINUTE + 20_000, at(run(onDisk(), 0), "heartbeatAt"));   // 第一次心跳就落盘
        String flushed = text(file());
        jobs.heartbeat(runId, epoch, T0 + MINUTE + 40_000);
        assertEquals(flushed, text(file()));                                 // 30 秒之内的只记在内存里
        assertEquals(T0 + MINUTE + 40_000, jobs.activeRun("timer").heartbeatAt);
        jobs.heartbeat(runId, epoch, T0 + MINUTE + 51_000);
        assertEquals(T0 + MINUTE + 51_000, at(run(onDisk(), 0), "heartbeatAt"));
        // 跑了两个多小时也不会因为「认领太久」被收回或者标成未知；别的实例发来的心跳不认
        for (int minute = 3; minute <= 120; minute++) jobs.heartbeat(runId, epoch, T0 + MINUTE + minute * MINUTE);
        jobs.heartbeat(runId, "another-process", T0 + MINUTE + 121 * MINUTE);
        AutomationRun active = jobs.activeRun("timer");
        assertEquals(ADMITTED, active.dispatchState);
        assertEquals(RUNNING, active.executionState);
        assertEquals(T0 + MINUTE + 120 * MINUTE, active.heartbeatAt);
        assertEquals(T0 + MINUTE + 120 * MINUTE, at(run(onDisk(), 0), "heartbeatAt"));
        assertNull(jobs.claimDue(T0 + MINUTE + 121 * MINUTE, true, FP));
        assertEquals(1, jobs.history("timer").size());
    }

    // ==================== misfire 宽限与间隔锚点 ====================

    @Test public void aLateDispatchWithinTheGraceKeepsTheAnchorAndOneBeyondItIsSkippedNotCaughtUp() throws Exception {
        LocalJobs jobs = timerLedger(1);
        jobs.claimDue(T0, true, FP);
        // 到点之后 4 分 59 秒宿主才空下来（宽限 5 分钟之内）：照常派发；下一次仍按锚点的整数倍算，不从现在往后加
        LocalJobs.Job late = jobs.claimDue(T0 + MINUTE + 299_000, true, FP);
        assertEquals("timer-" + (T0 + MINUTE) + "-schedule", runId(late));
        assertEquals(T0 + 6 * MINUTE, jobs.nextFireAt("timer"));
        assertEquals(T0 + 6 * MINUTE, at(job(onDisk(), 0), "nextFireAt"));
        assertTrue(jobs.onRunFinished(runId(late), jobs.ownerEpoch(), COMPLETED, null, null, null, T0 + MINUTE + 299_500));
        // 再下一次过了 6 分钟才发现（超出宽限）：记一次「已跳过」、推进到下一个整数倍，不补跑
        assertNull(jobs.claimDue(T0 + 12 * MINUTE, true, FP));
        AutomationRun skipped = jobs.history("timer").get(0);
        assertEquals(SKIPPED, skipped.dispatchState);
        assertEquals(NOT_STARTED, skipped.executionState);
        assertEquals(MISSED, skipped.failureKind);
        assertEquals(T0 + 6 * MINUTE, skipped.scheduledAt);
        assertTrue(skipped.errorSummary, skipped.errorSummary.contains("不补跑"));
        assertEquals(2, jobs.history("timer").size());                       // 错过的几次并成一条，不连发
        assertEquals(T0 + 13 * MINUTE, jobs.nextWakeupMillis(T0 + 12 * MINUTE));
        assertEquals(T0 + 13 * MINUTE, jobs.nextFireAt("timer"));
        assertTrue(jobs.snapshot().get(0).enabled);
        assertEquals("timer-" + (T0 + 13 * MINUTE) + "-schedule", runId(jobs.claimDue(T0 + 13 * MINUTE + 5_000, true, FP)));
    }

    @Test public void aCronFireIsDispatchedWithinItsMinuteButNotCaughtUpOnceClearlyMissed() throws Exception {
        LocalJobs jobs = open();
        jobs.configure("[{\"id\":\"c\",\"title\":\"巡检\",\"kind\":\"cron\",\"cron\":\"0 9 * * *\",\"prompt\":\"" + PROMPT + "\"}]", FP);
        jobs.enable(true);
        jobs.claimDue(T0 - 10_000, true, FP);                                // 第一次见到它：9:00 整那一次在 10 秒之后
        assertEquals(T0, jobs.nextFireAt("c"));
        assertEquals(T0, at(job(onDisk(), 0), "nextFireAt"));
        // 之后宿主一直忙，20 分钟后才空下来：9:00 那一次明显错过了（宽限 5 分钟）。记「已跳过」，等明天 9:00，不补跑
        assertNull(jobs.claimDue(T0 + 20 * MINUTE, true, FP));
        AutomationRun skipped = jobs.history("c").get(0);
        assertEquals(SKIPPED, skipped.dispatchState);
        assertEquals(NOT_STARTED, skipped.executionState);
        assertEquals(MISSED, skipped.failureKind);
        assertEquals(T0, skipped.scheduledAt);
        assertTrue(skipped.errorSummary, skipped.errorSummary.contains("20 分钟"));
        long tomorrow = ZonedDateTime.of(2026, 12, 15, 9, 0, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertEquals(tomorrow, jobs.nextFireAt("c"));
        assertTrue(jobs.snapshot().get(0).enabled);
        assertEquals("armed", jobs.snapshot().get(0).status);
        // 刚跨过那一分钟才第一次见到（9:00:30 启动）：这一分钟的 9:00 照样算数，不推到明天
        LocalJobs.Job lateStart = form("cron", "0 9 * * *");
        jobs.saveJob(null, lateStart, FP);
        String id = jobs.snapshot().get(1).id;
        jobs.setEnabled(id, true, FP);
        jobs.claimDue(T0 + 30_000, true, FP);
        assertEquals(T0, jobs.nextFireAt(id));
        assertEquals(id + "-" + T0 + "-schedule", runId(jobs.claimDue(T0 + 31_000, true, FP)));
    }

    @Test public void anImpossibleCronDateIsPausedWhenFirstSeenAndNothingIsWrittenAsARun() throws Exception {
        LocalJobs jobs = open();
        jobs.configure("[{\"id\":\"c\",\"title\":\"巡检\",\"kind\":\"cron\",\"cron\":\"0 9 30 2 *\",\"prompt\":\"" + PROMPT + "\"}]", FP);
        jobs.enable(true);
        assertNull(jobs.claimDue(T0, true, FP));
        assertEquals("paused: Cron 时间表等不到触发日期", jobs.snapshot().get(0).status);   // 不推到某一年，也不空转
        assertFalse(jobs.snapshot().get(0).enabled);
        assertEquals(0, jobs.history("c").size());
    }

    @Test public void cronJobsRunInTheTimeZoneOnTheJobAndKeepWorkingAcrossDaylightSaving() throws Exception {
        LocalJobs jobs = open();
        LocalJobs.Job utc = form("cron", "30 2 * * *"); utc.timeZone = "UTC";
        jobs.saveJob(null, utc, FP);
        String utcId = jobs.snapshot().get(0).id;                           // 存下来的记录有它自己的 id
        jobs.setEnabled(utcId, true, FP);
        long now = ZonedDateTime.of(2026, 12, 14, 2, 31, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        jobs.claimDue(now, true, FP);
        long utcNext = ZonedDateTime.of(2026, 12, 15, 2, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        assertEquals(utcNext, jobs.nextFireAt(utcId));
        assertEquals("UTC", str(job(onDisk(), 0), "timeZone"));
        // 留着别的实例的标记不影响自己排程（时钟可以拨回过去测夏令时）
        LocalJobs.Job berlin = form("cron", "30 2 * * *"); berlin.timeZone = "Europe/Berlin";
        jobs.saveJob(null, berlin, FP);
        String berlinId = jobs.snapshot().get(1).id;
        jobs.setEnabled(berlinId, true, FP);
        ZoneId zone = ZoneId.of("Europe/Berlin");
        jobs.claimDue(ZonedDateTime.of(2026, 3, 28, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli(), true, FP);
        // 3 月 29 日 02:30 这个时刻不存在（夜里时钟从 02:00 拨到 03:00）：按 03:30（+2）那一次算
        long first = ZonedDateTime.of(2026, 3, 29, 2, 30, 0, 0, zone).toInstant().toEpochMilli();
        assertEquals(first, jobs.nextFireAt(berlinId));
        assertEquals(runId(jobs.claimDue(first, true, FP)), jobs.activeRun(berlinId).runId);
        long second = ZonedDateTime.of(2026, 3, 30, 2, 30, 0, 0, zone).toInstant().toEpochMilli();
        assertEquals(second, jobs.nextFireAt(berlinId));
        assertEquals(utcNext, jobs.nextFireAt(utcId));
        // 不认识的时区存不进去
        LocalJobs.Job bad = form("cron", "30 2 * * *"); bad.timeZone = "Mars/Olympus";
        assertTrue(jobs.problemWith(null, bad).contains("时区不认识"));
    }

    // ==================== 历史：有界、只留摘要 ====================

    @Test public void historyIsBoundedAndKeepsOnlyClippedSummaries() throws Exception {
        LocalJobs jobs = timerLedger(1);
        jobs.tune(LocalJobs.DEFAULT_MISFIRE_GRACE_MILLIS, 30_000L, 900_000L, 5, 3);
        StringBuilder noise = new StringBuilder();
        for (int line = 0; line < 400; line++) noise.append("堆栈行 ").append(line).append('\n');
        String epoch = jobs.ownerEpoch();
        for (int i = 1; i <= 4; i++) {
            String runId = runId(jobs.claimManual("timer", T0 + i * 1_000, FP));
            boolean last = i == 4;
            assertTrue(jobs.onRunFinished(runId, epoch, last ? FAILED : COMPLETED, last ? EXECUTION_FAILED : null, last ? noise.toString() : null, null, T0 + i * 1_000 + 500));
        }
        List<AutomationRun> history = jobs.history("timer");                  // 新的在前
        assertEquals(3, history.size());                                      // 最旧的一条出列
        assertEquals("timer-" + (T0 + 4_000) + "-manual", history.get(0).runId);
        assertEquals("timer-" + (T0 + 2_000) + "-manual", history.get(2).runId);
        assertTrue(history.get(0).errorSummary.length() <= AutomationRun.MAX_SUMMARY);
        assertFalse(history.get(0).errorSummary.contains("\n"));
        String onDisk = text(file());
        assertEquals(1, count(onDisk, PROMPT));                               // 提示词正文只在定义里出现一次：运行记录不带正文
        assertFalse(onDisk.contains("堆栈行 300"));
    }

    // ==================== 只读账本（别的进程在调度） ====================

    @Test public void aLedgerOwnedByAnotherProcessIsReadOnly() throws Exception {
        LocalJobs jobs = timerLedger(1);
        AtomicBoolean mine = new AtomicBoolean(true);
        jobs.ownership(mine::get);
        String runId = runId(claimTimer(jobs, T0 + MINUTE)), epoch = jobs.ownerEpoch();
        mine.set(false);
        String before = text(file());
        try { jobs.claimDue(T0 + 30 * MINUTE, true, FP); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { jobs.claimManual("timer", T0 + MINUTE, FP); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { jobs.setEnabled("timer", false, FP); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { jobs.saveJob("timer", jobs.snapshot().get(0), FP); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { jobs.deleteJob("timer"); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        try { jobs.cancel(runId, epoch, "用户停止", T0 + MINUTE); fail(); }
        catch (IllegalStateException readonly) { assertTrue(readonly.getMessage().contains("另一个 Minion")); }
        assertFalse(jobs.onRunFinished(runId, epoch, COMPLETED, null, null, null, T0 + MINUTE));
        assertFalse(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE));
        jobs.heartbeat(runId, epoch, T0 + MINUTE);
        assertEquals(before, text(file()));
        assertEquals("claimed", jobs.activeRun("timer").dispatchState);
        mine.set(true);                                                       // 又轮到自己调度了：照常
        assertTrue(jobs.dispatchAccepted(runId, epoch, T0 + MINUTE));
    }

    // ==================== 旧文件：先备份、校验，再改写 ====================

    @Test public void aLegacyLedgerIsBackedUpOnceBeforeTheFirstRewriteAndStaysAnArrayWithItsOldFields() throws Exception {
        Files.createDirectories(dir());
        Files.write(file(), LEGACY.getBytes(StandardCharsets.UTF_8));
        LocalJobs jobs = open();
        assertEquals(LEGACY, text(file()));                                   // 只是打开、没有要改的：原文件不动，也还没有副本
        assertFalse(Files.exists(jobs.backupFile()));
        jobs.enable(true);
        assertEquals(LEGACY, text(jobs.backupFile()));
        JsonArray file = onDisk();
        assertTrue(file.isJsonArray());                                       // 顶层数组不变：旧版本照样读得进来（不认识的字段忽略）
        JsonObject migrated = job(file, 0);
        assertEquals("timer", str(migrated, "id"));
        assertEquals(PROMPT, str(migrated, "prompt"));
        assertEquals(5, migrated.get("intervalMinutes").getAsInt());
        assertEquals("Read", migrated.getAsJsonArray("allowedTools").get(0).getAsString());
        assertEquals(1, migrated.get("watchDepth").getAsInt());
        assertEquals("armed", str(migrated, "status"));
        assertEquals(1, migrated.get("definitionVersion").getAsInt());         // 旧文件里没有版本：按 1 算
        assertEquals(0, migrated.getAsJsonArray("runs").size());
        assertTrue(absent(migrated, "activeRunId"));
        assertNull(jobs.claimDue(T0, true, FP));
        String runId = runId(jobs.claimDue(T0 + 5 * MINUTE, true, FP));
        assertTrue(jobs.onRunFinished(runId, jobs.ownerEpoch(), COMPLETED, null, null, null, T0 + 5 * MINUTE + 1_000));
        assertEquals(LEGACY, text(jobs.backupFile()));                        // 副本只留一次，不会被之后的改写覆盖
    }

    @Test public void aLegacyLedgerLeftRunningIsBackedUpBeforeItIsPausedForAHuman() throws Exception {
        Files.createDirectories(dir());
        String leftRunning = LEGACY.replace("\"status\":\"disabled\"", "\"status\":\"dispatched\"").replace("\"lastRun\":0", "\"lastRun\":123");
        Files.write(file(), leftRunning.getBytes(StandardCharsets.UTF_8));
        LocalJobs jobs = open();
        assertEquals(leftRunning, text(jobs.backupFile()));
        assertEquals("paused: 上次执行状态未知，请人工检查", jobs.snapshot().get(0).status);
        assertEquals(123L, jobs.snapshot().get(0).lastRun);
    }

    @Test public void aLegacyLedgerWhoseBackupCannotBeWrittenIsNeverRewritten() throws Exception {
        Files.createDirectories(dir());
        Files.write(file(), LEGACY.getBytes(StandardCharsets.UTF_8));
        LocalJobs jobs = open();
        Path occupied = jobs.backupFile();                                    // 副本的位置被别的目录占住了
        Files.createDirectories(occupied.resolve("occupied"));
        try { jobs.enable(true); fail("副本留不下来就不该改写原文件"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().length() > 0); }
        assertEquals(LEGACY, text(file()));
    }

    @Test public void anEarlierBackupIsNeverOverwrittenByALaterMigration() throws Exception {
        Files.createDirectories(dir());
        String earliest = LEGACY.replace("巡检", "更早的那一份");
        Files.write(file(), LEGACY.getBytes(StandardCharsets.UTF_8));
        Files.write(Paths.get(dir().toString(), "jobs.json.pre-automation.bak"), earliest.getBytes(StandardCharsets.UTF_8));   // 上一次升级前留下的
        LocalJobs jobs = open();
        jobs.enable(true);                                                  // 这份文件又没有版本号（比如中间回退过旧版本）：照常迁移
        assertEquals(earliest, text(jobs.backupFile()));                    // 但最早的那份副本不覆盖
        assertEquals(1, at(job(onDisk(), 0), "definitionVersion"));
    }

    @Test public void aFailedWriteDoesNotAdvanceTheScheduleSoTheOccurrenceIsNotLost() throws Exception {
        LocalJobs jobs = timerLedger(1);
        assertNull(jobs.claimDue(T0, true, FP));                            // 只记锚点：下一次 T0 + 1 分
        Path moved = dir().resolveSibling("s1-moved");                      // 让接下来的一次保存写不成盘：账本目录被挪走，原位置换成一个普通文件
        Files.move(dir(), moved);
        Files.write(dir(), new byte[0]);
        try { jobs.claimDue(T0 + MINUTE, true, FP); fail("写不成盘就不该认领"); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().length() > 0); }
        finally { Files.delete(dir());Files.move(moved, dir()); }
        assertNull(jobs.activeRun("timer"));                                // 盘上没写成：内存里也没认领，时间表没有往前走
        assertEquals(T0 + MINUTE, jobs.nextFireAt("timer"));
        assertEquals(0, onDisk().get(0).getAsJsonObject().getAsJsonArray("runs").size());
        assertEquals("timer-" + (T0 + MINUTE) + "-schedule", runId(jobs.claimDue(T0 + MINUTE + 20_000, true, FP)));   // 目录回来了，这一次照常派出
    }
}
