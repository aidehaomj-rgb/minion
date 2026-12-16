package com.minion.gui.session;

import com.google.gson.JsonObject;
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
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserSession;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static com.minion.core.agent.AutomationRun.COMPLETED;
import static com.minion.core.agent.AutomationRun.EXECUTION_FAILED;
import static com.minion.core.agent.AutomationRun.FAILED;
import static com.minion.core.agent.AutomationRun.SUCCEEDED;
import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR18 / P3-4 的界面接线：带浏览器授权的计划任务到点，经调度器排进会话队列、在会话线程上跑；浏览器把这一轮挡住了
 * （没有人就做不到）的时候，运行记录按失败结算、原因写进去，定义暂停，主窗口说一声。浏览器工具是替身，模型是假的，不连任何网络。
 * 调度器用可拨的钟；等会话线程把事情做完靠有界等待，不靠计时断言。
 */
public class BrowserAutomationWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    static final long MINUTE = 60_000L;
    private static final String NO_CHROME = "浏览器启动失败: 端口 1 上没有可附着的 Chrome。请先手工启动带调试端口的 Chrome";

    /** 可拨的钟：从真实当前时刻起 */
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

    /** 只记主窗口收到的错误提示 */
    private static final class Errors implements SessionManager.Listener {
        final List<String> all = Collections.synchronizedList(new ArrayList<String>());
        @Override public void onSessionTitleChanged(SessionHandle h) { }
        @Override public void onSessionRunningChanged(SessionHandle h, boolean running) { }
        @Override public void onSessionActivated(SessionHandle h) { }
        @Override public void onWorkspaceChanged() { }
        @Override public void onError(String message) { all.add(message); }
    }

    /** 浏览器工具的替身：BrowserActionTool 的子类（名字就是 BrowserAction，执行器把它当浏览器工具），每次都回给定的话 */
    private static final class Browser extends BrowserActionTool {
        private final String failure;
        Browser(String failure) { super((BrowserSession) null); this.failure = failure; }
        @Override public ToolResult execute(JsonObject args) {
            return failure == null ? ToolResult.success("{\"status\":\"ready\"}") : ToolResult.error(failure);
        }
    }

    /** 模型（桩）：先看一眼浏览器的状态（status 不算「做了事」，这一轮的结束核验走普通问答那条路），再说一句 */
    private static FakeLlmClient lookingThen(String lastWords) {
        FakeLlmClient model = new FakeLlmClient();
        com.minion.core.llm.ToolCall look = new com.minion.core.llm.ToolCall();
        look.id = "look-1"; look.name = "BrowserAction"; look.arguments = "{\"action\":\"status\"}";
        model.addTurnWithTools(Collections.singletonList(look), null);
        model.addTurn(lastWords);
        model.stopKind = "task";
        model.stopStatuses.add("completed");
        return model;
    }

    private Manager manager(FakeLlmClient model) throws Exception {
        Path jar = tmp.newFolder("jar").toPath(), project = tmp.newFolder("project").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.update("default", project.toString(), null, null));
        return new Manager(Config.load(jar), jar, workspaces, ModelManager.load(jar), model);
    }

    private static LocalJobs ledger(Manager manager, SessionHandle h) {
        try { return manager.jobs(h); }
        catch (java.io.IOException unreadable) { throw new AssertionError(unreadable); }
    }

    private static void assemble(Manager manager, SessionHandle h, Clock clock) throws Exception {
        AutomationScheduler scheduler = new AutomationScheduler(ledger(manager, h), clock, Runnable::run, (delayMillis, wake) -> { });
        scheduler.start(manager.runtimeConfigurer.automationHost(h));
        manager.automationSchedulers.put(h, scheduler);
    }

    /** 一项已启用的任务（每分钟），带着给定的扩展授权（当作用户在卡上点过）；返回它的 id */
    private static String job(Manager manager, SessionHandle h, String... grants) throws Exception {
        LocalJobs.Job form = new LocalJobs.Job();
        form.title = "请假台账"; form.prompt = "打开请假台账的页面看一眼，汇报有没有要补的记录"; form.kind = "timer"; form.intervalMinutes = 1;
        form.grants = new ArrayList<String>(Arrays.asList(grants));
        ledger(manager, h).saveJob(null, form, "model", grants.length > 0);
        LocalJobs.Job saved = ledger(manager, h).snapshot().get(0);
        ledger(manager, h).setEnabled(saved.id, true, ModelProbe.fingerprint(manager.modelForSession(h)));
        return saved.id;
    }

    private static AutomationRun latest(Manager manager, SessionHandle h, String id) {
        List<AutomationRun> history = ledger(manager, h).history(id);
        return history.isEmpty() ? null : history.get(0);
    }

    private static boolean settled(Manager manager, SessionHandle h, String id) {
        AutomationRun run = latest(manager, h, id);
        return run != null && run.terminal() && ledger(manager, h).activeRun(id) == null;
    }

    private static LocalJobs.Job definition(Manager manager, SessionHandle h, String id) {
        for (LocalJobs.Job job : ledger(manager, h).snapshot()) if (job.id.equals(id)) return job;
        throw new AssertionError("没有这项任务: " + id);
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("超时：" + what);
    }

    /** 到点跑一轮，等它结算完 */
    private static AutomationRun dueRun(Manager manager, SessionHandle h, String id, Clock clock) throws Exception {
        clock.now.addAndGet(MINUTE);
        manager.automationScheduler(h).requestTick();
        await(() -> settled(manager, h, id), "这一轮在会话线程上跑完并结算");
        return latest(manager, h, id);
    }

    @Test public void aTurnTheBrowserCouldNotGetThroughIsSettledAsFailedWithTheReason_andTheUserIsTold() throws Exception {
        Manager manager = manager(lookingThen("浏览器没有在运行，这一轮做不了。"));
        try {
            SessionHandle h = manager.createSession("请假台账"); manager.activateSession(h);
            Errors errors = new Errors(); manager.addListener(errors);
            h.loop.registry().register(new Browser(NO_CHROME));
            String id = job(manager, h, "browser.read");
            Clock clock = new Clock();
            assemble(manager, h, clock);

            AutomationRun run = dueRun(manager, h, id, clock);
            assertEquals("模型只是说了句做不了：不能记成跑完——" + run.label() + " summary=" + run.errorSummary,
                    FAILED, run.dispatchState);
            assertEquals(EXECUTION_FAILED, run.failureKind);
            assertTrue(run.errorSummary, run.errorSummary.contains("浏览器要人工处理") && run.errorSummary.contains("浏览器启动失败"));
            LocalJobs.Job definition = definition(manager, h, id);
            assertFalse("失败的定义暂停，不自动重放", definition.enabled);
            assertTrue(definition.status, definition.status.contains("paused: 上次运行未完成"));
            // 运行记录是结算那一刻写下的，提示是紧接着发的：先等会话线程把这一轮收尾（重复的那次回执也在里面），再看提示
            await(manager.runtimeConfigurer.automationHost(h)::hostIdle, "会话线程把这一轮收尾");
            await(() -> !errors.all.isEmpty(), "主窗口收到提示");
            assertTrue("主窗口说了一声，只说一声：" + errors.all,
                    errors.all.size() == 1 && errors.all.get(0).startsWith("计划任务「请假台账」没有完成，已暂停等人工处理：")
                            && errors.all.get(0).contains("浏览器启动失败"));
        } finally { manager.shutdown(); }
    }

    @Test public void aReadOnlyJobThatGetsThroughIsCompleted_andNobodyIsToldAnything() throws Exception {
        Manager manager = manager(lookingThen("请假台账看过了：本月共 3 条记录，没有要补的。"));
        try {
            SessionHandle h = manager.createSession("请假台账"); manager.activateSession(h);
            Errors errors = new Errors(); manager.addListener(errors);
            h.loop.registry().register(new Browser(null));
            String id = job(manager, h, "browser.read");
            Clock clock = new Clock();
            assemble(manager, h, clock);

            AutomationRun run = dueRun(manager, h, id, clock);
            assertEquals(run.label() + " summary=" + run.errorSummary                    + " decision=" + h.loop.terminalDecision(), COMPLETED, run.dispatchState);
            assertEquals(SUCCEEDED, run.executionState);
            assertTrue("做完的定义接着等下一次", definition(manager, h, id).enabled);
            await(manager.runtimeConfigurer.automationHost(h)::hostIdle, "会话线程把这一轮收尾");
            assertTrue("没事就不吭声：" + errors.all, errors.all.isEmpty());
        } finally { manager.shutdown(); }
    }
}
