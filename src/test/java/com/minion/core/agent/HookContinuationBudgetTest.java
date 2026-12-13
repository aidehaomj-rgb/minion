package com.minion.core.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.security.TrustedExecutable;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;
import static com.minion.core.agent.HookContinuationBudget.*;

/**
 * WP21 §10.4「Hook 过严」：before_complete 与 Stop Hook 共用每回合续接预算和原因指纹，真实证据变化才开始新评估，
 * 重复相同输出不刷新。前半是纯计数，后半在真的 AgentLoop 上跑（Hook 是 cmd / java 子进程，不出本机）。
 */
public class HookContinuationBudgetTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    // ==================== 纯计数 ====================

    /** 只有 before_complete：自己那层照旧最多续 2 次（第 3 次阻断退出）——只紧不松 */
    @Test public void beforeCompleteAloneKeepsItsOwnLimitOfTwo() {
        HookContinuationBudget budget = new HookContinuationBudget();
        assertTrue(budget.allow(BEFORE_COMPLETE, "缺测试", 0));
        assertTrue(budget.allow(BEFORE_COMPLETE, "缺测试", 0));
        assertFalse("第 3 次：自己这层的上限", budget.allow(BEFORE_COMPLETE, "缺测试", 0));
        assertEquals(3, budget.continuations());
    }

    /** 只有 Stop Hook：以前自己就能续 4 次，现在同一份证据上最多 3 次 */
    @Test public void stopAloneGetsAtMostThreeContinuationsOnTheSameEvidence() {
        HookContinuationBudget budget = new HookContinuationBudget();
        for (int i = 1; i <= MAX_CONTINUATIONS; i++) assertTrue("第 " + i + " 次", budget.allow(STOP, "需人工复核", 0));
        assertFalse("第 4 次：共用预算用完", budget.allow(STOP, "需人工复核", 0));
    }

    /** 两层交替、理由相同：合计不能绕过上限（以前两层各数各的，最多能逼出 6 次） */
    @Test public void alternatingLayersCannotBypassTheSharedBudget() {
        for (String[] order : new String[][]{
                {BEFORE_COMPLETE, STOP, STOP, STOP}, {STOP, BEFORE_COMPLETE, STOP, STOP}, {STOP, STOP, BEFORE_COMPLETE, STOP},
                {BEFORE_COMPLETE, STOP, BEFORE_COMPLETE, STOP}}) {
            HookContinuationBudget budget = new HookContinuationBudget();
            int allowed = 0;
            for (String layer : order) if (budget.allow(layer, "同一个检查没过", 0)) allowed++;
            assertTrue("合计不超过 3：" + String.join(",", order), allowed <= MAX_CONTINUATIONS);
            assertTrue("至少放过前两次（两层各自的第一次）：" + String.join(",", order), allowed >= 2);
        }
    }

    /** 同一个理由重复出现不刷新预算；换了说法也不刷新（只认证据） */
    @Test public void repeatingTheSameReasonOrRephrasingItNeverRefreshesTheBudget() {
        HookContinuationBudget budget = new HookContinuationBudget();
        assertTrue(budget.allow(STOP, "需要 人工 复核", 0));
        assertTrue("只差空白和大小写：同一个理由", budget.repeated(STOP, "  需要   人工 \n 复核 "));
        assertFalse("内容不同就是另一个理由（空白合一，不去掉词间空白）", budget.repeated(STOP, "需要人工复核"));
        assertTrue(budget.allow(STOP, "还需要检查配置", 0));
        assertTrue("放行的同时就记下了这个理由", budget.repeated(STOP, "还需要检查配置"));
        assertTrue(budget.allow(STOP, "换一种说法", 0));
        assertEquals("三个不同的理由，指纹记三条", 3, budget.distinctReasons());
        assertFalse("理由换了也没有新事实：照样用完", budget.allow(STOP, "再换一种说法", 0));
    }

    /** 真实新证据出现才重新评估；证据没变就不重置 */
    @Test public void onlyNewEvidenceStartsANewEvaluation() {
        HookContinuationBudget budget = new HookContinuationBudget();
        for (int i = 0; i < MAX_CONTINUATIONS; i++) assertTrue(budget.allow(STOP, "r", 7));
        assertFalse(budget.allow(STOP, "r", 7));
        assertFalse("同一份证据再来还是不行", budget.allow(STOP, "r", 7));
        assertTrue("证据版本前进（真实新证据）：重新评估", budget.allow(STOP, "r", 8));
        assertTrue(budget.allow(STOP, "r", 8));
        assertTrue(budget.allow(STOP, "r", 8));
        assertFalse(budget.allow(STOP, "r", 8));
        assertTrue(budget.allow(STOP, "r", 9));
    }

    /** 原因指纹：去首尾空白、连续空白合一、不分大小写、太长截断；空理由是空串 */
    @Test public void fingerprintNormalizesWhitespaceCaseAndLength() {
        assertEquals(fingerprint("需要  人工\n复核 "), fingerprint("需要 人工 复核"));
        assertEquals(fingerprint("Review FAILED"), fingerprint("review   failed"));
        assertNotEquals(fingerprint("缺测试"), fingerprint("缺文档"));
        assertEquals("", fingerprint(null));
        assertEquals("", fingerprint("   "));
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 80; i++) longText.append("reason-");
        assertEquals(200, fingerprint(longText.toString()).length());
    }

    /** 预算挂在回合的证据计数器上：看到的是同一个证据版本 */
    @Test public void theBudgetLivesOnTheTurnProgressCounter() {
        StopGate.Progress progress = new StopGate.Progress();
        assertTrue(progress.hooks().allow(STOP, "r", progress.revision()));
        assertTrue(progress.hooks().allow(STOP, "r", progress.revision()));
        assertTrue(progress.hooks().allow(STOP, "r", progress.revision()));
        assertFalse(progress.hooks().allow(STOP, "r", progress.revision()));
        progress.observe(receipt("Write", "a=1"));
        assertEquals("业务工具成功一次：证据版本前进", 1, progress.revision());
        assertTrue("有新证据：重新评估", progress.hooks().allow(STOP, "r", progress.revision()));
        progress.observe(receipt("Write", "a=1"));
        assertEquals("同样的输出不算新证据", 1, progress.revision());
        assertTrue(progress.hooks().allow(STOP, "r", progress.revision()));
        assertTrue(progress.hooks().allow(STOP, "r", progress.revision()));
        assertFalse("新证据之后还是同一份证据：第 4 次用完", progress.hooks().allow(STOP, "r", progress.revision()));
    }

    private static StopGate.Receipt receipt(String tool, String output) {
        return new StopGate.Receipt("ref-" + output, tool, "{\"path\":\"a.txt\"}",
                com.minion.core.tools.ToolResult.success(output));
    }

    // ==================== 真的 AgentLoop ====================

    private FakeLlmClient llm;
    private AgentLoop loop;
    private Path root;
    private static final String ANSWER = "最终答案：42。已完成全部核对。";

    @Before public void setup() {
        llm = new FakeLlmClient();
        root = tmp.getRoot().toPath();
        Workspace ws = new Workspace(root.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadTool(ws));
        loop = new AgentLoop(llm, registry, new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(root), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new AgentUi() {
                    public void onWarning(String s) { }
                    public void onError(String s) { }
                }, new ContextManager(900000, .9, 50, llm, 0), ws,
                Session.create(ws.workDir(), "deepseek-v4-flash-0731"));
    }

    @After public void cleanup() { loop.shutdown(); }

    private static boolean onWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** Stop Hook（CC 语义）每轮都阻断 */
    private void stopHookAlwaysBlocks() throws Exception {
        Path cfg = root.resolve(".minion").resolve("cc-hooks.json");
        Files.createDirectories(cfg.getParent());
        String command = new com.google.gson.Gson().toJson("echo 需人工复核 1>&2 & exit /b 2");
        Files.write(cfg, ("{\"hooks\":{\"Stop\":[{\"matcher\":\"\",\"hooks\":["
                + "{\"type\":\"command\",\"command\":" + command + ",\"timeout\":10000}]}]}}")
                .getBytes(StandardCharsets.UTF_8));
        loop.ccHookSystem().approve(TrustedExecutable.sha256Hex(Files.readAllBytes(cfg)));
    }

    /** before_complete（会话 Hook）：跑 BeforeCompleteRunner，参数传给它；次数记在计数文件里 */
    private void completionHookRuns(String... args) throws Exception {
        JsonObject rule = new JsonObject();
        rule.addProperty("id", "budget-test"); rule.addProperty("event", "before_complete"); rule.addProperty("timeoutMs", 20000);
        JsonArray command = new JsonArray();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp"); command.add(Paths.get("target/test-classes").toAbsolutePath().toString());
        command.add(BeforeCompleteRunner.class.getName());
        for (String arg : args) command.add(arg);
        rule.add("command", command);
        JsonArray hooks = new JsonArray(); hooks.add(rule);
        JsonObject config = new JsonObject(); config.add("hooks", hooks);
        Path hookFile = root.resolve(".minion").resolve("hooks.json");
        Files.createDirectories(hookFile.getParent());
        Files.write(hookFile, config.toString().getBytes(StandardCharsets.UTF_8));
        loop.hooks().approve(JsonParser.parseString(loop.hooks().configurationPreview()).getAsJsonObject().get("hash").getAsString());
    }

    /** before_complete 用的测试 Hook：读空 stdin、回一行结果；前 failTimes 次失败（exit 2），之后放行。次数记在 args[0] */
    public static class BeforeCompleteRunner {
        public static void main(String[] args) throws Exception {
            while (System.in.read() != -1) { }
            System.out.println("hook-result");
            Path counter = Paths.get(args[0]);
            int runs = Files.exists(counter)
                    ? Integer.parseInt(new String(Files.readAllBytes(counter), StandardCharsets.UTF_8).trim()) : 0;
            Files.write(counter, String.valueOf(runs + 1).getBytes(StandardCharsets.UTF_8));
            if (runs < Integer.parseInt(args[1])) System.exit(2);
        }
    }

    /** Stop Hook 每轮都阻断：同一份证据上最多续 3 次（以前 Stop Hook 自己能续 4 次） */
    @Test public void aStopHookThatAlwaysBlocksGetsAtMostThreeContinuations() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        stopHookAlwaysBlocks();
        for (int i = 0; i < 8; i++) llm.addTurn(ANSWER);
        loop.runUserTurn("计算 6×7");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("stop_hook", loop.session().taskState.pauseCode);
        assertEquals("第 1 次请求 + 3 次 Hook 续跑", 4, llm.requests.size());
        TerminalDecision terminal = loop.terminalDecision();
        assertEquals(TerminalDecision.PAUSED_NO_PROGRESS, terminal.terminalState);
        assertEquals("repeated_hook", terminal.reasonCode);
        assertEquals("出口记录：Hook 实际逼出来的续跑次数（不含最后那次停下）", 3, terminal.hookContinuationCount);
    }

    /** 只有 before_complete、每轮都失败：自己这层照旧最多续 2 次，第 3 次退出 hook_failed */
    @Test public void aCompletionHookThatAlwaysFailsKeepsItsOwnLimit() throws Exception {
        completionHookRuns(tmp.getRoot().toPath().resolve("counter.txt").toString(), "99");
        for (int i = 0; i < 8; i++) llm.addTurn(ANSWER);
        loop.runUserTurn("计算 6×7");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("hook_failed", loop.session().taskState.pauseCode);
        assertEquals("第 1 次请求 + 2 次 Hook 续跑", 3, llm.requests.size());
        assertEquals(TerminalDecision.FAILED, loop.terminalDecision().terminalState);
        assertEquals(2, loop.terminalDecision().hookContinuationCount);
    }

    /** 两层都配了同一个检查：before_complete 先失败两次再放行，Stop Hook 每轮阻断。两层合计最多 3 次——
     *  以前各数各的，这种情况会续 2 + 4 = 6 次 */
    @Test public void bothHooksTogetherCannotBypassTheSharedBudget() throws Exception {
        if (!onWindows()) { System.out.println("[skip] 非 Windows：cmd hook 用例跳过"); return; }
        stopHookAlwaysBlocks();
        completionHookRuns(tmp.getRoot().toPath().resolve("counter.txt").toString(), "2");
        for (int i = 0; i < 10; i++) llm.addTurn(ANSWER);
        loop.runUserTurn("计算 6×7");
        assertFalse(loop.lastTurnSucceeded());
        assertEquals("第 4 次阻断来自 Stop Hook：按 stop_hook 暂停", "stop_hook", loop.session().taskState.pauseCode);
        assertEquals("before_complete 2 次 + Stop Hook 2 次（第 2 次已超共用预算）", 4, llm.requests.size());
        assertEquals(3, loop.terminalDecision().hookContinuationCount);
    }
}
