package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.hooks.HookSystem;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.security.TrustedExecutable;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * WP21 §10.2 / §10.3：统一出口记录 {@link TerminalDecision} 接在主循环的真实出口上。
 *
 * <p>每个循环都用真的 AgentLoop + 脚本模型，轨迹记录器按 HeadlessRunner / SessionLoader 的方式挂在界面回调旁边。
 * 钉住的是接线，不是分类（分类见 TerminalDecisionTest）：每一轮怎么结束都能在任务状态里读到同一份记录；
 * {@code lastTurnSucceeded} 只有 completed 才为真；TaskCompleted 在出口记录落盘之后才发，StopFailure 的负载里
 * 说得出「等用户」「核验不出结论」和「失败」的差别；被 Hook 拦下、没能记入日志的回合同样留得下记录。</p>
 */
public class TerminalDecisionWiringTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private Path root;
    private FakeLlmClient llm;
    private AgentLoop loop;
    private final List<String> notices = new ArrayList<String>();
    private final List<TerminalDecision> exits = new ArrayList<TerminalDecision>();
    /** 置位后宿主在收到用户消息时抛异常：模拟回合在收尾之前被打出去 */
    private volatile boolean hostThrowsOnUserMessage;

    @Before public void setup() {
        root = tmp.getRoot().toPath();
        llm = new FakeLlmClient();
        loop = loop(root, llm);
        loop.requestExecutionMode(ExecutionMode.GOAL);
    }

    @After public void cleanup() { loop.shutdown(); }

    private AgentLoop loop(Path root, FakeLlmClient llm) {
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new com.minion.core.tools.example.ExampleTool());
        registry.register(new ReadTool(ws));
        Session session = Session.create(ws.workDir(), "fake");
        AgentUi host = new AgentUi() {
            public void onWarning(String s) { notices.add(s); }
            public void onError(String s) { notices.add(s); }
            @Override public void onUserMessage(String s) { if (hostThrowsOnUserMessage) throw new IllegalStateException("界面回调出错（测试）"); }
            @Override public void onTerminalDecision(TerminalDecision decision) { exits.add(decision); }
        };
        return new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                TraceRecorder.attach(host, ws, session, null), null, ws, session);
    }

    private void tool(String id) {
        ToolCall c = new ToolCall(); c.id = id; c.name = "example"; c.arguments = "{\"text\":\"核验产物\"}";
        llm.addTurnWithTools(Collections.singletonList(c), null);
    }

    private static boolean onWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    // ==================== 各出口：任务状态里是同一份记录 ====================

    /** 核验器放行：completed。lastTurnSucceeded 由记录推导，退出码为空，不需要续接 */
    @Test public void approvedTurnIsCompletedAndSuccessIsDerivedFromTheRecord() {
        llm.stopKind = "task";
        tool("output");
        llm.addTurn("文件已生成并核验，不输出旧标记。");
        loop.runUserTurn("生成并核对文件");
        TerminalDecision terminal = loop.terminalDecision();
        assertTrue(loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.COMPLETED, terminal.terminalState);
        assertEquals("reviewer_completed", terminal.reasonCode);
        assertEquals("reviewer", terminal.decisionSource);
        assertEquals(TerminalDecision.RESUME_NONE, terminal.resumePolicy);
        assertNull("完成的回合没有退出码", terminal.exitCode);
        assertEquals("completed", loop.session().taskState.status);
        assertEquals("completed", loop.session().taskState.executionPhase());
        assertEquals(1, exits.size());
        assertSame("界面回调拿到的就是任务状态里那一份", terminal, exits.get(0));
        assertEquals(loop.session().taskState.id, terminal.taskId);
    }

    /** 普通模式下的普通问答（没有核验器参与）同样是 completed，来源记 normal_answer */
    @Test public void plainAnswerIsCompletedWithItsOwnSource() {
        loop.requestExecutionMode(ExecutionMode.NORMAL);
        llm.addTurn("最终答案：42。已完成全部核对。");
        loop.runUserTurn("计算 6×7");
        TerminalDecision terminal = loop.terminalDecision();
        assertTrue(loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.COMPLETED, terminal.terminalState);
        assertEquals("normal_answer", terminal.decisionSource);
        assertEquals("normal_answer", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_NONE, terminal.resumePolicy);
    }

    /** 等用户：是暂停，不是失败；要用户补齐后才能继续 */
    @Test public void waitingUserExitIsAPauseThatNeedsTheUserNotAFailure() {
        llm.stopStatuses.add("waiting_user");
        llm.addTurn("请上传需要核对的证据材料文件。");
        loop.runUserTurn("核对资料");
        TerminalDecision terminal = loop.terminalDecision();
        assertFalse(loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.WAITING_USER, terminal.terminalState);
        assertEquals("waiting_user", terminal.exitCode);
        assertEquals("waiting_user", loop.session().taskState.pauseCode);
        assertEquals("missing_input", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_USER_REQUIRED, terminal.resumePolicy);
        assertTrue(terminal.paused());
        assertEquals("waiting_user", loop.session().taskState.executionPhase());
    }

    /** 同样是等用户：等授权、等选择、缺资料在原因码里分得开 */
    @Test public void waitingForPermissionAndWaitingForAChoiceAreToldApart() {
        llm.addTurn("需要您授权写入系统目录后才能继续。");
        loop.runUserTurn("部署到系统目录");
        assertEquals(TerminalDecision.WAITING_USER, loop.terminalDecision().terminalState);
        assertEquals("permission", loop.terminalDecision().reasonCode);

        llm.addTurn("请选择先做方案 A 还是方案 B 后再继续。");
        loop.runUserTurn("制定改造方案");
        assertEquals(TerminalDecision.WAITING_USER, loop.terminalDecision().terminalState);
        assertEquals("choice", loop.terminalDecision().reasonCode);
    }

    /** WP21 之前存下的会话没有出口记录、判定也没有 waitKind：按 pauseCode / pauseReason 现推；
     *  带固定前缀「等待用户资料/授权/选择：」的 pauseReason 不会被误判成缺权限 */
    @Test public void sessionSavedBeforeThisChangeDerivesItsRecordFromThePauseState() {
        llm.stopStatuses.add("waiting_user");
        llm.addTurn("请上传需要核对的证据材料文件。");
        loop.runUserTurn("核对资料");
        TaskState state = loop.session().taskState;
        assertTrue(state.pauseReason.startsWith("等待用户资料/授权/选择："));
        state.terminalDecision = null;
        state.stopDecision.waitKind = null;
        TerminalDecision terminal = state.terminalDecision();
        assertEquals(TerminalDecision.WAITING_USER, terminal.terminalState);
        assertEquals("missing_input", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_USER_REQUIRED, terminal.resumePolicy);
        assertEquals("waiting_user", state.executionPhase());
    }

    /** 核验器一直给不出合法结论：review_unknown，不再显示成笼统的 blocked */
    @Test public void unconfirmedCompletionEndsAsReviewUnknownInsteadOfGenericBlocked() {
        llm.stopReviewRaw = "not JSON";
        llm.addTurn("我先检查，再生成结果。");
        loop.runUserTurn("生成文件");
        TerminalDecision terminal = loop.terminalDecision();
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("review_unknown", loop.session().taskState.pauseCode);
        assertEquals(TerminalDecision.REVIEW_UNKNOWN, terminal.terminalState);
        assertEquals("malformed", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertTrue(terminal.paused());
        assertEquals("review_unknown", loop.session().taskState.executionPhase());
    }

    /** 无进展预算用尽：带出挡住完成的原因，并且不冒充完成 */
    @Test public void exhaustedProgressBudgetSaysWhatBlockedCompletion() {
        for (int i = 0; i < 6; i++) llm.addTurn("阶段结果已返回。" + AgentLoop.TASK_COMPLETE_MARKER);
        loop.session().taskState.begin("完成整表", false);
        loop.session().todos.replace(Collections.singletonList(new TodoList.TodoItem("汇总整表", false)));
        loop.runUserTurn("继续执行");
        TerminalDecision terminal = loop.terminalDecision();
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("no_progress", loop.session().taskState.pauseCode);
        assertEquals(TerminalDecision.PAUSED_NO_PROGRESS, terminal.terminalState);
        assertEquals("blocked_repeat", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertFalse("挡住完成的原因要带出来", terminal.blockingRefs.isEmpty());
        assertEquals("paused_no_progress", loop.session().taskState.executionPhase());
        assertEquals("paused", loop.session().taskState.status);
    }

    /** 轮数上限：额度用尽的暂停；续接窗口还在就说会自动续接，用完了说只能人工继续 */
    @Test public void roundLimitExitSaysWhetherItWillAutoResume() {
        loop.roundLimit = 1;
        for (int i = 0; i < 6; i++) tool("look-" + i);
        // 续接窗口上限设成 2（和 SessionLoader 用的同一个入口）：两个窗口用完就只能人工继续
        loop.configureTaskBudget(2, 0);
        loop.runUserTurn("整理资料");
        TerminalDecision first = loop.terminalDecision();
        assertFalse(loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.PAUSED_BUDGET, first.terminalState);
        assertEquals("round_limit", first.reasonCode);
        assertEquals(TerminalDecision.RESUME_AUTOMATIC, first.resumePolicy);
        assertEquals("round_limit", loop.session().taskState.pauseCode);
        assertTrue(loop.runContinuationTurn());
        assertEquals("第一个续接窗口之后还能续接", TerminalDecision.RESUME_AUTOMATIC, loop.terminalDecision().resumePolicy);
        assertTrue(loop.runContinuationTurn());
        TerminalDecision last = loop.terminalDecision();
        assertEquals(TerminalDecision.PAUSED_BUDGET, last.terminalState);
        assertEquals(TerminalDecision.RESUME_MANUAL, last.resumePolicy);
        assertFalse("窗口用完不再自动续接", loop.runContinuationTurn());
        assertEquals("三轮各一条记录", 3, exits.size());
    }

    /** 根任务额度用尽：带出那一刻的额度余量，原因码指出是哪一项 */
    @Test public void budgetExitCarriesWhatWasLeft() {
        loop.runBudget = AgentRunBudget.of(0, 0, 1, 0, 0);
        llm.addTurn("我先检查，再处理。");
        llm.addTurn("不应发送第二轮。" + AgentLoop.TASK_COMPLETE_MARKER);
        loop.runUserTurn("继续检查");
        TerminalDecision terminal = loop.terminalDecision();
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("task_budget", loop.session().taskState.pauseCode);
        assertEquals(TerminalDecision.PAUSED_BUDGET, terminal.terminalState);
        assertEquals("requests", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertNotNull("额度用尽的出口要带出那一刻的余量", terminal.budgetRemaining);
        assertTrue(String.valueOf(terminal.budgetRemaining), terminal.budgetRemaining.contains("请求 1/1"));
    }

    /** 用户停止：是取消，不是失败，也不自动恢复 */
    @Test public void userStopIsCancelledNotFailedAndNeverAutoResumes() {
        llm.onStopReview = s -> loop.interrupt();
        llm.addTurn("已完成。");
        loop.runUserTurn("当前任务");
        TerminalDecision terminal = loop.terminalDecision();
        assertFalse(loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.CANCELLED, terminal.terminalState);
        assertEquals("user_stop", terminal.reasonCode);
        assertEquals("interrupted", terminal.exitCode);
        assertTrue(terminal.interrupted);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertFalse(terminal.paused());
    }

    /** 记录随会话落盘：存一次再读出来还是同一份 */
    @Test public void exitRecordSurvivesASessionRoundTrip() throws Exception {
        llm.stopStatuses.add("waiting_user");
        llm.addTurn("请上传需要核对的证据材料文件。");
        loop.runUserTurn("核对资料");
        SessionStore store = new SessionStore(tmp.newFolder("sessions").toPath());
        store.save(loop.session());
        Session loaded = store.load(loop.session().id);
        TerminalDecision terminal = loaded.taskState.terminalDecision();
        assertEquals(TerminalDecision.WAITING_USER, terminal.terminalState);
        assertEquals("missing_input", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_USER_REQUIRED, terminal.resumePolicy);
        assertEquals(loop.session().taskState.id, terminal.taskId);
    }

    /** 任务进行中程序退出：上一轮的记录（可能写着已完成）不能当作当前状态 */
    @Test public void restartInTheMiddleOfATurnDropsThePreviousExitRecord() {
        llm.addTurn("最终答案：42。已完成全部核对。");
        loop.runUserTurn("计算 6×7");
        assertEquals(TerminalDecision.COMPLETED, loop.terminalDecision().terminalState);
        TaskState state = loop.session().taskState;
        state.status = "running";                     // 下一轮进行中程序退出
        state.recoverAfterRestart();
        assertEquals("restart", state.pauseCode);
        TerminalDecision terminal = state.terminalDecision();
        assertEquals(TerminalDecision.UNKNOWN, terminal.terminalState);
        assertEquals("crash", terminal.reasonCode);
        assertFalse(terminal.completed());
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
    }

    /** 回合在收尾之前抛出去了（宿主回调抛异常）：留的是这一轮的失败记录，不是上一轮的「已完成」；异常照原样抛给调用方 */
    @Test public void aTurnThatThrowsBeforeItsEndLeavesItsOwnExitRecordNotThePreviousOne() {
        llm.addTurn("最终答案：42。已完成全部核对。");
        loop.runUserTurn("计算 6×7");
        assertEquals(TerminalDecision.COMPLETED, loop.terminalDecision().terminalState);
        hostThrowsOnUserMessage = true;
        llm.addTurn("不应走到这一轮的结束。");
        try { loop.runUserTurn("再来一轮"); fail("宿主回调的异常应照原样抛给调用方"); }
        catch (IllegalStateException thrown) { assertEquals("界面回调出错（测试）", thrown.getMessage()); }
        hostThrowsOnUserMessage = false;
        assertFalse(loop.lastTurnSucceeded());
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.FAILED, terminal.terminalState);
        assertEquals("exception", terminal.reasonCode);
        assertEquals("exception", terminal.exitCode);
        assertEquals("两轮各一条，第二轮不是沿用第一轮的那条", 2, exits.size());
        assertSame(terminal, exits.get(1));
    }

    // ==================== 没能开始的回合同样留得下记录 ====================

    /** 输入被 UserPromptSubmit Hook 拦下：记 blocked；任务状态不动，不发请求 */
    @Test public void promptBlockedByHookIsRecordedWithoutTouchingTheTask() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        hooks(HookSystem.USER_PROMPT_SUBMIT, "echo blocked-by-policy 1>&2 & exit /b 2");
        llm.addTurn("不应发送这一轮。");
        loop.runUserTurn("导出客户名单");
        assertTrue("被拦下的输入不得发请求", llm.requests.isEmpty());
        assertFalse(loop.lastTurnSucceeded());
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.BLOCKED, terminal.terminalState);
        assertEquals("prompt_blocked", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertEquals("idle", loop.session().taskState.status);
        assertNull(loop.session().taskState.pauseCode);
        assertTrue(notices.stream().anyMatch(s -> s.contains("UserPromptSubmit Hook 阻断")));
        // 没有开头也没有统计行的回合：轨迹里单独成一段，不留一段永远进行中的空任务
        List<String> types = traceTypes();
        assertEquals(Arrays.asList("start", "stop_decision", "end"), types);
        List<JsonObject> lines = readTrace();
        assertEquals("blocked", lines.get(1).get("terminal_state").getAsString());
        assertEquals("user", lines.get(0).get("origin").getAsString());
    }

    /** 排空用户补充时写不进日志：本轮不发请求，记 journal_failed */
    @Test public void supplementThatCannotBeJournaledStopsTheTurnBeforeAnyRequest() throws Exception {
        llm.addTurn("最终答案：42。已完成全部核对。");
        loop.runUserTurn("先做个小任务");
        assertTrue(loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.COMPLETED, loop.terminalDecision().terminalState);
        loop.offerSupplement("补充：顺便看一下附录");
        loop.setSessionStore(new SessionStore(tmp.newFolder("sessions").toPath()) {
            @Override public void appendMessage(Session session, Message message) throws IOException {
                throw new IOException("日志目录只读（测试）");
            }
        });
        llm.addTurn("不应发送这一轮。");
        loop.runUserTurn("继续");
        assertEquals("排空补充失败后不得发请求", 1, llm.requests.size());
        assertFalse(loop.lastTurnSucceeded());
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.FAILED, terminal.terminalState);
        assertEquals("journal_failed", terminal.reasonCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertTrue(notices.stream().anyMatch(s -> s.contains("用户补充尚未安全保存")));
        assertEquals("两轮各一条：先前完成的那条，加上这次没发请求的回合的", 2, exits.size());
        assertSame("界面收到的是任务状态里那一份", terminal, exits.get(1));
    }

    /** 用户自己的输入写不进日志：退出码是原有的 journal_error，记录同样归成「日志写入失败」 */
    @Test public void userInputThatCannotBeJournaledIsRecordedAsJournalFailure() throws Exception {
        loop.setSessionStore(new SessionStore(tmp.newFolder("sessions").toPath()) {
            @Override public void appendMessage(Session session, Message message) throws IOException {
                throw new IOException("日志目录只读（测试）");
            }
        });
        llm.addTurn("不应发送这一轮。");
        loop.runUserTurn("整理资料");
        assertTrue(llm.requests.isEmpty());
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("journal_error", loop.session().taskState.pauseCode);
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.FAILED, terminal.terminalState);
        assertEquals("journal_failed", terminal.reasonCode);
        assertEquals("journal_error", terminal.exitCode);
        assertEquals(TerminalDecision.RESUME_MANUAL, terminal.resumePolicy);
        assertTrue(notices.stream().anyMatch(s -> s.contains("用户输入尚未安全保存")));
        assertEquals("一个请求都没发的回合，照样给界面发这一条出口记录", 1, exits.size());
        assertSame(terminal, exits.get(0));
    }

    // ==================== 先落盘、后通知 ====================

    /** TaskCompleted 发出时，盘上已经是 completed：Hook 进程读到的落盘流水最后一行就是这次的出口记录 */
    @Test public void taskCompletedHookRunsAfterTheExitRecordIsPersisted() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        Path log = tmp.getRoot().toPath().resolve("saves.log"), seen = tmp.getRoot().toPath().resolve("hook-seen.txt");
        loop.setSessionStore(new StampingStore(tmp.newFolder("sessions").toPath(), log));
        hooks(HookSystem.TASK_COMPLETED, "cmd /c findstr . \"" + log + "\" > \"" + seen + "\"");
        llm.stopKind = "task";
        tool("output");
        llm.addTurn("文件已生成并核验，不输出旧标记。");
        loop.runUserTurn("生成并核对文件");
        assertTrue(loop.lastTurnSucceeded());
        assertTrue("TaskCompleted 应触发（Hook 同步执行完才返回）", Files.exists(seen));
        String last = lastLine(seen);
        assertTrue("Hook 看到的落盘流水：" + last, last.contains("state=completed terminal=" + TerminalDecision.COMPLETED));
        assertTrue("盘上那一行自己带着落盘时刻", last.replaceAll("persisted=\\d+", "persisted=<时刻>").contains("persisted=<时刻>"));
        assertTrue("它同时也是最新的一次落盘", lastLine(log).equals(last));
        assertNotNull("收尾落盘成功：记录上有落盘时刻", loop.terminalDecision().persistedAt);
    }

    /** 会话没写进盘：不发 TaskCompleted（重启后任务并不是完成状态，发了就是假通知），内存里的结果不变，并且告诉用户 */
    @Test public void completedTaskWithoutAPersistedStateSendsNoTaskCompleted() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        Path seen = tmp.getRoot().toPath().resolve("hook-seen.txt");
        loop.setSessionStore(new SessionStore(tmp.newFolder("sessions").toPath()) {
            @Override public Path saveState(Session session) throws IOException { throw new IOException("磁盘已满（测试）"); }
        });
        hooks(HookSystem.TASK_COMPLETED, "cmd /c findstr . > \"" + seen + "\"");
        llm.stopKind = "task";
        tool("output");
        llm.addTurn("文件已生成并核验，不输出旧标记。");
        loop.runUserTurn("生成并核对文件");
        assertTrue("落盘失败不改变这一轮在内存里的结果", loop.lastTurnSucceeded());
        assertEquals(TerminalDecision.COMPLETED, loop.terminalDecision().terminalState);
        assertNull("没写进盘：记录不能说自己落过盘", loop.terminalDecision().persistedAt);
        assertFalse("没有落盘就不发 TaskCompleted", Files.exists(seen));
        assertTrue(notices.stream().anyMatch(s -> s.contains("没有发出 TaskCompleted 通知")));
    }

    /** 没完成的出口不管能不能落盘都发 StopFailure：负载里带统一出口记录，说得出差别 */
    @Test public void stopFailurePayloadTellsAPauseFromAFailureEvenWhenPersistenceFails() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        Path seen = tmp.getRoot().toPath().resolve("hook-seen.txt");
        loop.setSessionStore(new SessionStore(tmp.newFolder("sessions").toPath()) {
            @Override public Path saveState(Session session) throws IOException { throw new IOException("磁盘已满（测试）"); }
        });
        hooks(HookSystem.STOP_FAILURE, "cmd /c findstr . >> \"" + seen + "\"");
        llm.stopStatuses.add("waiting_user");
        llm.addTurn("请上传需要核对的证据材料文件。");
        loop.runUserTurn("核对资料");
        assertTrue("未完成的出口照样发 StopFailure", Files.exists(seen));
        assertEquals("一次退出只发一次 StopFailure", 1, lineCount(seen));
        String payload = lastLine(seen);
        for (String field : new String[]{"\"hook_event_name\":\"StopFailure\"", "\"terminal_state\":\"waiting_user\"",
                "\"reason_code\":\"missing_input\"", "\"resume_policy\":\"user_required\"", "\"exit_code\":\"waiting_user\"",
                "\"next_action\":", "\"task_id\":", "\"decision_source\":"})
            assertTrue("Hook 负载缺 " + field + "：" + payload, payload.contains(field));
    }

    /** TaskCompleted 的负载同样带出口记录 */
    @Test public void taskCompletedPayloadCarriesTheExitRecord() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        Path seen = tmp.getRoot().toPath().resolve("hook-seen.txt");
        hooks(HookSystem.TASK_COMPLETED, "cmd /c findstr . >> \"" + seen + "\"");
        llm.addTurn("最终答案：42。已完成全部核对。");
        loop.runUserTurn("计算 6×7");
        assertTrue(Files.exists(seen));
        assertEquals("completed 事件恰好一次", 1, lineCount(seen));
        String payload = lastLine(seen);
        for (String field : new String[]{"\"hook_event_name\":\"TaskCompleted\"", "\"terminal_state\":\"completed\"",
                "\"reason_code\":\"reviewer_completed\"", "\"resume_policy\":\"none\"", "\"exit_code\":\"\"", "\"next_action\":"})
            assertTrue("Hook 负载缺 " + field + "：" + payload, payload.contains(field));
    }

    /** TaskCompleted 发出时执行记录已经写完（和改动之前的顺序一样：落盘 → 执行记录 → 通知，有的完成 Hook 会去找执行记录文件）。
     *  Hook 每被调用一次，就把当时的执行记录目录清单追加下来：第一次（也是唯一一次）被调用时清单里已经有这一轮的执行记录 */
    @Test public void taskCompletedIsSentAfterTheExecutionRecordIsWritten() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        Path seen = tmp.getRoot().toPath().resolve("hook-seen.txt");
        Path reports = root.resolve(".minion").resolve("reports");
        // 分隔标记和重定向写进批处理文件：命令行里带括号和多层引号，Hook 系统解析起来不稳
        Path script = tmp.getRoot().toPath().resolve("hook.cmd");
        Files.write(script, ("@echo off\r\necho --->> \"" + seen + "\"\r\ndir /b \"" + reports + "\" 2>nul >> \"" + seen + "\"\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        hooks(HookSystem.TASK_COMPLETED, "cmd /c \"" + script + "\"");
        llm.stopKind = "task";
        tool("output");
        llm.addTurn("文件已生成并核验，不输出旧标记。");
        loop.runUserTurn("生成并核对文件");
        assertTrue(loop.lastTurnSucceeded());
        List<String> lines = Files.readAllLines(seen, StandardCharsets.ISO_8859_1);
        int calls = 0, endOfFirst = lines.size();
        for (int i = 0; i < lines.size(); i++)
            if (lines.get(i).trim().equals("---")) { calls++; if (calls == 2) { endOfFirst = i; break; } }
        assertEquals("TaskCompleted 恰好一次：" + lines, 1, calls);
        boolean written = false;
        for (int i = 1; i < endOfFirst; i++) if (lines.get(i).trim().endsWith("-task.md")) written = true;
        assertTrue("TaskCompleted 发出时执行记录应当已经写好：" + lines, written);
    }

    // ==================== 轨迹 ====================

    /** 每一轮结束写一行 stop_decision：只有摘要（状态、原因码、续接策略、计数），不带正文，排在任务结束之前 */
    @Test public void everyExitWritesOneStopDecisionLineToTheTrace() throws Exception {
        llm.stopStatuses.add("waiting_user");
        llm.addTurn("请上传需要核对的证据材料文件。");
        loop.runUserTurn("核对资料");
        List<JsonObject> lines = readTrace();
        assertEquals("stop_decision 排在任务结束之前", "end", lines.get(lines.size() - 1).get("e").getAsString());
        int found = 0;
        JsonObject line = null;
        for (JsonObject candidate : lines) {
            if (!"stop_decision".equals(candidate.get("e").getAsString())) continue;
            found++; line = candidate;
        }
        assertEquals(1, found);
        assertEquals("waiting_user", line.get("terminal_state").getAsString());
        assertEquals("missing_input", line.get("reason_code").getAsString());
        assertEquals("user_required", line.get("resume_policy").getAsString());
        assertEquals("local_user_dependency", line.get("decision_source").getAsString());
        assertEquals("最终的 pauseCode 就在出口行里", "waiting_user", line.get("exit_code").getAsString());
        // 门禁那一条判定带着它看的快照版本；出口行里是同一个
        JsonObject gate = null;
        for (JsonObject candidate : lines) if ("stop".equals(candidate.get("e").getAsString())) gate = candidate;
        assertTrue("等用户的出口之前有门禁判定", gate != null);
        assertFalse(gate.get("snapshot_version").getAsString().isEmpty());
        assertEquals(line.get("snapshot_version").getAsString(), gate.get("snapshot_version").getAsString());
        assertFalse("只记摘要，不记正文", line.has("reason"));
        assertFalse(line.has("next_action"));
        String text = TraceTimeline.load(root, loop.session().id).runs.get(0).events.get(lines.indexOf(line)).summary();
        assertEquals("本轮结束 等待用户（missing_input）  等用户", text);
    }

    // ==================== 辅助 ====================

    /** 每次 saveState 之后在流水里追加一行「当时的任务状态 + 出口记录（状态、落盘时刻）」；Hook 进程读到的就是这份流水 */
    private static final class StampingStore extends SessionStore {
        private final Path log;
        StampingStore(Path dir, Path log) { super(dir); this.log = log; }
        @Override public Path saveState(Session session) throws IOException {
            Path target = super.saveState(session);
            TerminalDecision record = session.taskState.terminalDecision;
            String line = "state=" + session.taskState.status + " terminal=" + (record == null ? "none" : record.terminalState)
                    + " persisted=" + (record == null || record.persistedAt == null ? "none" : record.persistedAt) + "\r\n";
            Files.write(log, line.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return target;
        }
    }

    /** 写 cc-hooks.json 并按快照哈希批准（和 UnifiedEndStateMachineTest 同一做法） */
    private void hooks(String... eventCommandPairs) throws Exception {
        JsonObject all = new JsonObject(), hooks = new JsonObject();
        for (int i = 0; i < eventCommandPairs.length; i += 2) {
            JsonArray groups = new JsonArray(), commands = new JsonArray();
            JsonObject group = new JsonObject(), command = new JsonObject();
            command.addProperty("type", "command");
            command.addProperty("command", eventCommandPairs[i + 1]);
            command.addProperty("timeout", 10000);
            commands.add(command);
            group.addProperty("matcher", "");
            group.add("hooks", commands);
            groups.add(group);
            hooks.add(eventCommandPairs[i], groups);
        }
        all.add("hooks", hooks);
        Path cfg = root.resolve(".minion").resolve("cc-hooks.json");
        Files.createDirectories(cfg.getParent());
        Files.write(cfg, GSON.toJson(all).getBytes(StandardCharsets.UTF_8));
        loop.ccHookSystem().approve(TrustedExecutable.sha256Hex(Files.readAllBytes(cfg)));
    }

    /** Hook 进程落盘的 stdin（JSON 一行）。按字节读：字段名和取值都是 ASCII，不受 findstr 的代码页影响 */
    private static String lastLine(Path file) throws Exception {
        assertTrue("Hook 没有落盘: " + file, Files.exists(file));
        String last = "";
        for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
            if (!line.trim().isEmpty()) last = line;
        }
        return last;
    }

    /** Hook 进程被调用了几次（追加写，一次一行） */
    private static int lineCount(Path file) throws Exception {
        assertTrue("Hook 没有落盘: " + file, Files.exists(file));
        int count = 0;
        for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) if (!line.trim().isEmpty()) count++;
        return count;
    }

    private List<JsonObject> readTrace() throws Exception {
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (String line : Files.readAllLines(SessionTrace.file(root, loop.session().id), StandardCharsets.UTF_8)) {
            if (!line.trim().isEmpty()) out.add(new JsonParser().parseString(line).getAsJsonObject());
        }
        return out;
    }

    private List<String> traceTypes() throws Exception {
        List<String> out = new ArrayList<String>();
        for (JsonObject line : readTrace()) out.add(line.get("e").getAsString());
        return out;
    }
}
