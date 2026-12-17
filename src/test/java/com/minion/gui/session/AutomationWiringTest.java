package com.minion.gui.session;

import com.minion.core.agent.AutomationRun;
import com.minion.core.agent.AutomationScheduler;
import com.minion.core.agent.LocalJobs;
import com.minion.core.agent.ModelProbe;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.StreamHandler;
import com.minion.core.llm.Usage;
import com.minion.core.skills.Skill;
import com.minion.core.tools.Workspace;
import com.google.gson.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static com.minion.core.agent.AutomationRun.CANCELLED;
import static com.minion.core.agent.AutomationRun.COMPLETED;
import static com.minion.core.agent.AutomationRun.EXECUTION_FAILED;
import static com.minion.core.agent.AutomationRun.FAILED;
import static com.minion.core.agent.AutomationRun.RUNNING;
import static com.minion.core.agent.AutomationRun.SUCCEEDED;
import static com.minion.core.agent.AutomationRun.USER_CANCELLED;
import static org.junit.Assert.*;

/**
 * WP14 界面接线：到点的任务经调度器排进会话自己的串行队列，回合结束由会话线程按出口记录显式结算（不等下一拍猜）；
 * 「停止当前运行」只中断那一条运行的那一轮，定义不暂停；立即运行排在当前任务之后、不动定时的那一次。
 * 调度器用可拨的钟；等会话线程把事情做完靠有界等待（条件由别的事件推进），不靠计时断言。
 */
public class AutomationWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    static final long MINUTE = 60_000L;

    /** 可拨的钟：从真实当前时刻起（账本里的时间戳都拿它当“现在”） */
    private static final class Clock implements LongSupplier {
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());

        @Override public long getAsLong() { return now.get(); }
    }

    private final class Manager extends SessionManager {
        private final FakeLlmClient model;

        Manager(Config config, Path jar, WorkspaceManager workspaces, ModelManager models, FakeLlmClient model) {
            super(new com.minion.core.tools.confirm.ConfirmUi() {
                @Override public Decision ask(String message) { return Decision.REJECT; }
            }, config, jar, workspaces, models, new ArrayList<Skill>(), null, null);
            this.model = model;
        }

        @Override public LlmClient newLlm(ModelConfig mc) { return model; }
    }

    private Path jar, project;

    /** 项目放在临时目录里，不落在仓库工作区；模型是假的，不连任何网络 */
    private Manager manager(FakeLlmClient model) throws Exception {
        jar = tmp.newFolder("jar").toPath();project = tmp.newFolder("project").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.update("default", project.toString(), null, null));
        return new Manager(Config.load(jar), jar, workspaces, ModelManager.load(jar), model);
    }

    /** 这个会话的账本；读不出来直接算测试失败（等待条件里没法抛受检异常） */
    private static LocalJobs ledger(Manager manager, SessionHandle h) {
        try { return manager.jobs(h); }
        catch (java.io.IOException unreadable) { throw new AssertionError(unreadable); }
    }

    /** 用假的钟装配调度器（和生产装配只差一个钟和一个执行器），登记成这个会话的调度器。返回记锚点的时刻 */
    private long assemble(Manager manager, SessionHandle h, Clock clock) throws Exception {
        AutomationScheduler scheduler = new AutomationScheduler(ledger(manager, h), clock, Runnable::run, (delayMillis, wake) -> { });
        scheduler.start(manager.runtimeConfigurer.automationHost(h));
        manager.automationSchedulers.put(h, scheduler);
        return clock.now.get();
    }

    /** 一项已启用的任务（每分钟），返回它的 id */
    private static String job(Manager manager, SessionHandle h) throws Exception {
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "巡检";form.prompt = "执行巡检";form.kind = "timer";form.intervalMinutes = 1;
        ledger(manager, h).saveJob(null, form, "model");
        LocalJobs.Job saved = ledger(manager, h).snapshot().get(0);
        ledger(manager, h).setEnabled(saved.id, true, ModelProbe.fingerprint(manager.modelForSession(h)));
        return saved.id;
    }

    /** 最近的一条运行记录（进行中的那一条也算）；还没有时为 null */
    private static AutomationRun latest(Manager manager, SessionHandle h, String id) {
        List<AutomationRun> history = ledger(manager, h).history(id);
        return history.isEmpty() ? null : history.get(0);
    }

    /** 最近的一条运行已经到了终态，而且没有别的运行占着这项任务 */
    private static boolean settled(Manager manager, SessionHandle h, String id) {
        AutomationRun run = latest(manager, h, id);
        return run != null && run.terminal() && ledger(manager, h).activeRun(id) == null;
    }

    private static LocalJobs.Job definition(Manager manager, SessionHandle h, String id) {
        for (LocalJobs.Job job : ledger(manager, h).snapshot()) if (job.id.equals(id)) return job;
        throw new AssertionError("没有这项任务: " + id);
    }

    private static boolean executing(Manager manager, SessionHandle h, String id) {
        AutomationRun active = ledger(manager, h).activeRun(id);
        return active != null && RUNNING.equals(active.executionState);
    }

    /** 等到某个条件成立（有界；条件由别的事件推进，不是计时断言） */
    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("超时：" + what);
    }

    /** 一调用模型就卡住的假模型：直到有人放行，或者这一轮被中断 */
    private static FakeLlmClient blocking(CountDownLatch entered, CountDownLatch release) {
        return new FakeLlmClient() {
            @Override public void streamChat(List<Message> messages, List<JsonObject> schemas, StreamHandler handler) throws LlmException {
                entered.countDown();
                try { release.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException cut) { Thread.currentThread().interrupt(); }
                handler.onContent("巡检还没做完");handler.onFinish("stop", new Usage(), null);
            }
        };
    }

    /** 会照常做完的假模型：先用只读工具看一眼，再回结论；完成门禁的核验按脚本放行（和其它会话级测试一个配法） */
    private static FakeLlmClient replying() {
        FakeLlmClient model = new FakeLlmClient();
        com.minion.core.llm.ToolCall look = new com.minion.core.llm.ToolCall();
        look.id = "look-1";look.name = "Glob";look.arguments = "{\"pattern\":\"**/*\"}";
        model.addTurnWithTools(java.util.Collections.singletonList(look), null);
        model.addTurn("巡检完成：没有异常，文件已核对。");
        model.stopKind = "task";
        model.stopStatuses.add("completed");
        return model;
    }

    @Test public void aDueJobRunsOnTheSessionQueueAndSettlesItselfFromTheTurnRecord() throws Exception {
        Manager manager = manager(replying());
        try {
            SessionHandle h = manager.createSession("巡检");manager.activateSession(h);
            String id = job(manager, h);
            Clock clock = new Clock();
            long anchor = assemble(manager, h, clock);
            assertNull(ledger(manager, h).activeRun(id));                       // 第一眼只记锚点
            clock.now.addAndGet(MINUTE);
            manager.automationScheduler(h).requestTick();                    // 到点：认领落盘，再排进这个会话的队列
            AutomationRun active = ledger(manager, h).activeRun(id);
            assertNotNull("到点的运行应已认领", active);
            assertEquals(id + "-" + (anchor + MINUTE) + "-schedule", active.runId);
            await(() -> settled(manager, h, id), "这一轮在会话线程上跑完并结算");
            AutomationRun run = latest(manager, h, id);
            assertEquals(run.label() + " ref=" + run.resultRef + " summary=" + run.errorSummary, COMPLETED, run.dispatchState);
            assertEquals(SUCCEEDED, run.executionState);
            assertEquals(1, run.attempt);
            assertTrue(String.valueOf(run.resultRef), run.resultRef.startsWith("completed/"));   // 结果引用 = 出口记录，不是正文
            assertEquals("completed", definition(manager, h, id).status);
            assertTrue(definition(manager, h, id).enabled);
            assertNull(manager.runtimeConfigurer.runningAutomationRuns.get(h));   // 跑完就不占「正在跑」的位子
        } finally { manager.shutdown(); }
    }

    @Test public void stoppingTheCurrentRunInterruptsOnlyThatTurnAndTheDefinitionStaysArmed() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Manager manager = manager(blocking(entered, release));
        try {
            SessionHandle h = manager.createSession("巡检");manager.activateSession(h);
            String id = job(manager, h);
            Clock clock = new Clock();
            long anchor = assemble(manager, h, clock);
            clock.now.addAndGet(MINUTE);
            manager.automationScheduler(h).requestTick();
            String first = ledger(manager, h).activeRun(id).runId;
            await(() -> executing(manager, h, id), "这一轮开始执行");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            AutomationRun cancelled = manager.automationScheduler(h).cancel(id, "用户在自动化窗口停止");
            assertEquals(first, cancelled.runId);
            assertEquals(CANCELLED, cancelled.dispatchState);
            assertEquals("cancelled", cancelled.executionState);            // 已经交给执行了：宿主确实去停了它
            assertTrue("停止当前运行要真的去中断正在跑的那一轮", h.loop.wasInterrupted());
            await(() -> settled(manager, h, id), "被停的这一轮结束");
            assertEquals(CANCELLED, latest(manager, h, id).dispatchState);
            assertEquals(USER_CANCELLED, latest(manager, h, id).failureKind);
            assertEquals("用户在自动化窗口停止", latest(manager, h, id).errorSummary);
            LocalJobs.Job after = definition(manager, h, id);
            assertTrue(after.enabled);                                       // 取消当前运行 ≠ 暂停定义
            assertEquals("armed", after.status);
            // 定义还开着：等被停的那一轮从会话线程上退下来（宿主空了才认领），下一次到点照常跑（这次没人打断）
            release.countDown();
            await(manager.runtimeConfigurer.automationHost(h)::hostIdle, "被停的那一轮从会话线程上退下来");
            clock.now.addAndGet(MINUTE);
            manager.automationScheduler(h).requestTick();
            String second = ledger(manager, h).activeRun(id).runId;
            assertEquals(id + "-" + (anchor + 2 * MINUTE) + "-schedule", second);
            await(() -> settled(manager, h, id) && ledger(manager, h).history(id).size() == 2, "第二次运行跑完");
            assertEquals(second, latest(manager, h, id).runId);              // 第二次确实派出去并跑完了（结局看那个假模型）
        } finally { release.countDown();manager.shutdown(); }
    }

    @Test public void aScheduledTurnStoppedWithTheSessionStopButtonIsRecordedAsCancelledNotFailed() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Manager manager = manager(blocking(entered, release));
        try {
            SessionHandle h = manager.createSession("巡检");manager.activateSession(h);
            String id = job(manager, h);
            Clock clock = new Clock();assemble(manager, h, clock);
            clock.now.addAndGet(MINUTE);
            manager.automationScheduler(h).requestTick();
            String runId = ledger(manager, h).activeRun(id).runId;
            await(() -> executing(manager, h, id), "这一轮开始执行");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            manager.sessionDispatcher.stop(h);                               // 对话自己的「停止」按钮：不经过调度器
            release.countDown();                                          // 假模型不像真连接那样能被取消：放行后它带着「已被中断」回来
            await(() -> settled(manager, h, id), "被停的这一轮结束");
            AutomationRun run = latest(manager, h, id);
            assertEquals(runId, run.runId);
            assertEquals(CANCELLED, run.dispatchState);
            assertEquals(USER_CANCELLED, run.failureKind);
            assertEquals("用户停止了这一轮", run.errorSummary);
            assertTrue(definition(manager, h, id).enabled);
            assertEquals("armed", definition(manager, h, id).status);
        } finally { release.countDown();manager.shutdown(); }
    }

    @Test public void aScheduledTurnThatFailsPausesTheDefinitionAndRecordsWhy() throws Exception {
        FakeLlmClient model = new FakeLlmClient();
        model.addTurnThrow(new LlmException(LlmException.Type.AUTH, "模型密钥不对", false));
        Manager manager = manager(model);
        try {
            SessionHandle h = manager.createSession("巡检");manager.activateSession(h);
            String id = job(manager, h);
            Clock clock = new Clock();assemble(manager, h, clock);
            clock.now.addAndGet(MINUTE);
            manager.automationScheduler(h).requestTick();
            assertNotNull(ledger(manager, h).activeRun(id));
            await(() -> settled(manager, h, id), "失败的这一轮结束");
            AutomationRun run = latest(manager, h, id);
            assertEquals(FAILED, run.dispatchState);
            assertEquals(EXECUTION_FAILED, run.failureKind);
            assertTrue(run.errorSummary, run.errorSummary.startsWith("这一轮没有完成"));
            assertTrue(definition(manager, h, id).status, definition(manager, h, id).status.startsWith("paused: 上次运行未完成"));
            assertFalse(definition(manager, h, id).enabled);
        } finally { manager.shutdown(); }
    }

    @Test public void runNowFromTheAutomationWindowQueuesAManualRunWithoutTouchingTheSchedule() throws Exception {
        Manager manager = manager(replying());
        try {
            SessionHandle h = manager.createSession("巡检");manager.activateSession(h);
            String id = job(manager, h);
            AutomationScheduler scheduler = manager.automationScheduler(h);  // 生产装配：系统时钟 + 会话管理器自己的定时线程
            await(() -> ledger(manager, h).nextFireAt(id) > System.currentTimeMillis(), "调度器看了第一眼");
            long scheduled = ledger(manager, h).nextFireAt(id);
            AutomationRun manual = scheduler.runNow(id);                     // 用户点「立即运行」
            assertEquals("manual", manual.trigger);
            assertTrue(manual.runId, manual.runId.endsWith("-manual"));
            await(() -> settled(manager, h, id), "手动运行跑完");
            assertEquals(manual.runId, latest(manager, h, id).runId);
            assertEquals(COMPLETED, latest(manager, h, id).dispatchState);
            assertEquals(scheduled, ledger(manager, h).nextFireAt(id));         // 定时的那一次没被推走
            assertEquals(0L, definition(manager, h, id).lastRun);            // 手动运行不计入时间表
            try { scheduler.runNow("no-such-job"); fail(); }
            catch (IllegalArgumentException missing) { assertTrue(missing.getMessage().contains("任务已不存在")); }
        } finally { manager.shutdown(); }
    }

    @Test public void shutdownWhileARunIsExecutingLeavesItForTheNextStartToCallItUnknownAndFreesTheLock() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Manager manager = manager(blocking(entered, release));
        String sessionId;
        Workspace workspace;
        try {
            SessionHandle h = manager.createSession("巡检");manager.activateSession(h);
            sessionId = h.id;
            workspace = manager.ctxByName.get(h.workspaceName).workspace;
            String id = job(manager, h);
            Clock clock = new Clock();assemble(manager, h, clock);
            clock.now.addAndGet(MINUTE);
            manager.automationScheduler(h).requestTick();
            await(() -> executing(manager, h, id), "这一轮开始执行");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertNotNull("测试前提：这一轮确实在跑", definition(manager, h, id).activeRunId);
        } finally { release.countDown();manager.shutdown(); }
        // 关程序时它还在跑：不伪报结果。调度锁已经放开（同一个进程里马上能再开）；这份账本 = 状态未知、暂停等人工
        LocalJobs reopened = new LocalJobs(workspace, Paths.get(project.toString(), ".minion", "reliability", sessionId));
        LocalJobs.Job stored = reopened.snapshot().get(0);
        assertNull(stored.activeRunId);
        assertEquals("paused: 上次执行状态未知，请人工检查", stored.status);
        assertEquals("unknown", reopened.history(stored.id).get(0).dispatchState);
        // 调度锁确实放开了：同一个进程里对这份账本再装配一个调度器，马上拿得到锁（锁没放开的话它只能是旁观者）
        AutomationScheduler again = new AutomationScheduler(reopened, System::currentTimeMillis, Runnable::run, (delayMillis, wake) -> { });
        again.start(new AutomationScheduler.Dispatcher() {
            @Override public boolean hostIdle() { return false; }
            @Override public String fingerprint() { return "model"; }
            @Override public AutomationScheduler.Rejection dispatch(LocalJobs.Job job, AutomationRun run) { return null; }
            @Override public void stop(String runId) { }
        });
        try { assertTrue("关程序之后调度锁应该已经放开", again.ownsScheduling()); }
        finally { again.close(); }
    }

    /** 2026-12-17 审计修复第四批：账本核对出冲突（别的进程刚改过、这次修改没存上）时，主窗口里的提示按实际发生的事说，不说「已暂停」 */
    @Test public void aLedgerConflictIsNotReportedAsPaused() {
        assertEquals(LocalJobs.CONFLICT, RuntimeConfigurer.jobErrorNotice(LocalJobs.CONFLICT));
        assertEquals("本地计划任务已暂停，请检查配置: 写不进去", RuntimeConfigurer.jobErrorNotice("写不进去"));
    }
}
