package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.config.Config;
import com.minion.core.tools.BackgroundWorkLedger;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.*;

/**
 * 批量作业的入口（内网浏览器方案 BR17）：start 之前先要用户说清、再弹一张卡（整批只问这一次）；用户不同意就不跑；
 * 一次只跑一个；stop、续跑（只跑没跑过的行）、status（程序关过之后说「中断」）、list；输入表和流程的问题在任何卡之前报出来；
 * 每一步过本会话的确认规则（deny 的那一行失败，不弹卡）；危险点击在批量里默认不放行、会话自动批准时放行；
 * 别的会话占着浏览器时排队；账本登记。不要 Chrome：步骤工具是替身（{@link BatchStandIns}），确认卡是 {@link FakeConfirmUi}。
 */
public class BrowserBatchToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserActionTool action;
    private BrowserSiteStore sites;
    private BrowserFlowStore store;
    private Workspace workspace;
    private Path stateDir;
    private FakeConfirmUi ui;
    private ConfirmGate gate;
    private final List<String> trace = new ArrayList<String>();
    private BrowserBatchTool tool;
    private final Ledger ledger = new Ledger();

    /** 记下账本收到什么 */
    private static final class Ledger implements BackgroundWorkLedger {
        final List<String> events = new ArrayList<String>();
        @Override public Object started(String kind, String description, String externalId, String resultPath, String status, String detail) {
            events.add("started " + kind + " " + externalId + " " + status + " " + detail);
            return new Object();
        }
        @Override public void update(Object ticket, String status, String resultPath, String detail) { events.add("update " + status + " " + resultPath + " " + detail); }
    }

    @Before public void setUp() throws Exception {
        BrowserConfig config = new BrowserConfig();
        config.path = tmp.getRoot().toPath().resolve("no-such-chrome.exe").toString();
        manager = new BrowserManager(config);
        sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        manager.setSites(sites);
        manager.setFlows(store);
        Path ws = tmp.getRoot().toPath().resolve("ws");
        Files.createDirectories(ws);
        workspace = new Workspace(ws.toString());
        stateDir = tmp.getRoot().toPath().resolve("batches");
        ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui).forSession("sess-batch");
        action = new BrowserActionTool(manager, workspace, new BrowserTabHandle(), gate);
        BatchStandIns.reset();
        action.bindFlowTools(new BatchStandIns.Browser(trace), new BatchStandIns.Shot(trace), new BatchStandIns.Debug(trace));
        BrowserFlow flow = BrowserFlow.of("g", "批量用例");
        BrowserFlow.Input month = new BrowserFlow.Input();
        month.name = "month";
        flow.inputs.add(month);
        flow.steps.add(new JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}").getAsJsonObject());
        flow.steps.add(new JsonParser().parse("{\"tool\":\"BrowserScreenshot\",\"path\":\"shot-${month}.png\"}").getAsJsonObject());
        flow.outputs.put("shot", "${out}/${month}.png");
        store.save(flow);
        tool = new BrowserBatchTool(action, sites, store, workspace, gate, stateDir, new BrowserBatchTool.Limits(), null);
        tool.bindBackgroundLedger(ledger);
    }

    @After public void tearDown() throws Exception {
        BatchStandIns.tearDown();
        BrowserBatchRunnerTest.await(() -> BrowserBatches.current() == null, 15000);
        if (manager != null) manager.shutdown();
    }

    // ==================== 夹具 ====================

    /** 键值对（值是字符串 / 布尔 / 数字）拼一个 JSON 对象 */
    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else if (value instanceof Number) o.addProperty(String.valueOf(pairs[i]), (Number) value);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        try { return new JsonParser().parse(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private Path input(String body) throws IOException {
        Path file = workspace.cwd().resolve("in.csv");
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static final String FOUR = "month\n01\n02\n03\n04\n";

    private ToolResult start(Object... extra) throws Exception {
        JsonObject a = json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true);
        for (int i = 0; i < extra.length; i += 2) a.addProperty(String.valueOf(extra[i]), String.valueOf(extra[i + 1]));
        return tool.execute(a);
    }

    /** 开跑一批（用户同意），等它跑完，回批次 id */
    private String runToTheEnd(String body) throws Exception {
        input(body);
        ToolResult started = start();
        assertTrue(started.output, started.ok);
        String id = parse(started).get("batchId").getAsString();
        assertTrue("批次在时限内跑完", BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        return id;
    }

    private JsonObject status(String id) throws Exception { return parse(tool.execute(json("action", "status", "batchId", id))); }

    private static void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    // ==================== 开跑之前 ====================

    @Test public void theModelMustTellTheUserFirst_thenThereIsOneCardForTheWholeBatch() throws Exception {
        input(FOUR);
        assertRefused(tool.execute(json("action", "start", "flow", "g", "input", "in.csv")),
                "批量作业没有启动", "流程「批量用例」（g）", "4 行", "输入表 in.csv", "结果表", "危险点击默认不放行", "userConfirmed=true");
        assertTrue("模型还没说清就不弹卡", ui.asked.isEmpty());
        assertEquals(0, BatchStandIns.RUNS.get());
        ToolResult started = start();
        assertTrue(started.output, started.ok);
        JsonObject report = parse(started);
        assertEquals("running", report.get("status").getAsString());
        assertEquals(4, report.get("total").getAsInt());
        assertTrue(report.get("resultFile").getAsString().replace('\\', '/').endsWith(".csv"));
        assertTrue(report.get("resultFile").getAsString().replace('\\', '/').contains("/browser-batch/g-"));
        String id = report.get("batchId").getAsString();
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        JsonObject done = status(id);
        assertEquals("completed", done.get("status").getAsString());
        assertEquals("4 / 4 行，失败 0、超时 0、中断 0", done.get("progress").getAsString());
        assertEquals("跑完 4 / 4 行，失败 0、超时 0、中断 0", done.get("note").getAsString());
        assertTrue(Files.isRegularFile(Paths.get(report.get("resultFile").getAsString())));
        assertTrue("断点文件在给定的目录下", Files.isRegularFile(stateDir.resolve(id + ".state.json")));
        assertEquals("整批只弹了这一张卡（8 步一步一张都没有）", 1, ui.asked.size());
        String card = ui.asked.get(0);
        assertTrue(card, card.contains("流程「批量用例」（g）") && card.contains("4 行") && card.contains("输入表 in.csv")
                && card.contains(report.get("resultFile").getAsString()) && card.contains("危险点击默认不放行"));
    }

    @Test public void whenTheUserRejectsTheCardNothingRuns() throws Exception {
        ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui).forSession("sess-batch");
        tool = new BrowserBatchTool(action, sites, store, workspace, gate, stateDir, new BrowserBatchTool.Limits(), null);
        input("month\n01\n02\n");
        assertRefused(start(), "用户没有在确认卡上同意");
        assertEquals(1, ui.asked.size());
        assertEquals(0, BatchStandIns.RUNS.get());
        assertNull("没有批次在跑", BrowserBatches.current());
        assertEquals("没有留下断点", 0, filesUnder(stateDir));
        assertEquals("工作区里没有建批量作业的文件夹", 0, filesUnder(workspace.cwd().resolve("browser-batch")));
    }

    @Test public void withoutAConfirmationChannelNoBatchStarts() throws Exception {
        input("month\n01\n");
        BrowserBatchTool bare = new BrowserBatchTool(action, sites, store, workspace, null, stateDir, new BrowserBatchTool.Limits(), null);
        assertRefused(bare.execute(json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true)), "没有用户确认通道");
        assertEquals(0, BatchStandIns.RUNS.get());
        BrowserBatchTool noWorkspace = new BrowserBatchTool(action, sites, store, null, gate, stateDir, new BrowserBatchTool.Limits(), null);
        assertRefused(noWorkspace.execute(json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true)), "功能未配置工作区");
    }

    @Test public void problemsWithTheFlowOrTheInputAreReportedBeforeAnyCard() throws Exception {
        input("month\n01\n02\n03\n");
        assertRefused(tool.execute(json("action", "start", "input", "in.csv", "userConfirmed", true)), "start 需要 flow");
        assertRefused(tool.execute(json("action", "start", "flow", "nope", "input", "in.csv", "userConfirmed", true)), "没有这个流程：nope");
        assertRefused(tool.execute(json("action", "start", "flow", "g", "userConfirmed", true)), "start 需要 input");
        assertRefused(tool.execute(json("action", "start", "flow", "g", "input", "missing.csv", "userConfirmed", true)), "找不到输入表");
        tool = new BrowserBatchTool(action, sites, store, workspace, gate, stateDir, new BrowserBatchTool.Limits(), null);
        BrowserBatchTool.Limits small = new BrowserBatchTool.Limits();
        small.maxRows = 2;
        BrowserBatchTool limited = new BrowserBatchTool(action, sites, store, workspace, gate, stateDir, small, null);
        assertRefused(limited.execute(json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true)), "超过单批上限 2 行");
        input("note\na\nb\n");
        assertRefused(tool.execute(json("action", "start", "flow", "g", "input", "in.csv", "userConfirmed", true)), "没有流程要的参数「month」这一列");
        assertTrue("这些都是开跑之前的问题：不弹卡", ui.asked.isEmpty());
        assertEquals(0, BatchStandIns.RUNS.get());
        assertEquals(0, filesUnder(workspace.cwd().resolve("browser-batch")));
    }

    // ==================== 跑着的时候 ====================

    @Test public void onlyOneBatchRunsAtATime() throws Exception {
        input(FOUR);
        BatchStandIns.blockOn = "shot-02.png";
        ToolResult first = start();
        assertTrue(first.output, first.ok);
        String id = parse(first).get("batchId").getAsString();
        assertTrue(BrowserBatchRunnerTest.await(() -> BatchStandIns.RUNS.get() >= 2, 10000));
        assertRefused(start(), "已有一个批量作业在跑", id);
        assertRefused(tool.execute(json("action", "start", "flow", "g", "input", "in.csv", "resume", id, "userConfirmed", true)), "这个批次还在跑");
        assertEquals("被拒的那一次不弹卡", 1, ui.asked.size());
        assertTrue(BrowserBatchTool.stop(id));
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        assertFalse("已经结束的批次停不了", BrowserBatchTool.stop(id));
        assertRefused(tool.execute(json("action", "stop", "batchId", id)), "不在运行");
    }

    @Test public void stopEndsTheBatchAfterTheCurrentRow_andResumeRunsOnlyTheRowsNeverRun() throws Exception {
        input(FOUR);
        BatchStandIns.blockOn = "shot-02.png";
        ToolResult started = start();
        String id = parse(started).get("batchId").getAsString();
        assertTrue(BrowserBatchRunnerTest.await(() -> BatchStandIns.RUNS.get() >= 2, 10000));
        ToolResult stopped = tool.execute(json("action", "stop", "batchId", id));
        assertTrue(stopped.output, stopped.ok);
        assertTrue(stopped.output, stopped.output.contains("按「中断」记") && stopped.output.contains("resume=" + id));
        JsonObject whileStopping = status(id);
        assertTrue(whileStopping.get("note").getAsString(), whileStopping.get("note").getAsString().contains("已经要它停了"));
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        JsonObject after = status(id);
        assertEquals("cancelled", after.get("status").getAsString());
        assertEquals(1, after.get("completed").getAsInt());
        assertEquals(1, after.get("aborted").getAsInt());
        assertEquals(2, after.get("pending").getAsInt());
        JsonArray left = after.getAsJsonArray("notCompleted");
        assertEquals("没做完的行都列出来，中断的那一行带着原因", 3, left.size());
        assertEquals("中断", left.get(0).getAsJsonObject().get("status").getAsString());
        assertTrue(left.get(0).getAsJsonObject().get("error").getAsString().contains("结果不确定"));
        // 续跑：放行替身，带着上次的批次 id 再 start
        BatchStandIns.release.countDown();
        BatchStandIns.blockOn = "";
        trace.clear();
        int cards = ui.asked.size();
        ToolResult resumed = start("resume", id);
        assertTrue(resumed.output, resumed.ok);
        assertEquals("续跑也要用户在这张卡上点一次头", cards + 1, ui.asked.size());
        String card = ui.asked.get(cards);
        assertTrue(card, card.contains("续跑批量作业 " + id) && card.contains("2 行没跑过") && card.contains("中断 1"));
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        JsonObject done = status(id);
        assertEquals("completed", done.get("status").getAsString());
        assertEquals(3, done.get("completed").getAsInt());
        assertEquals("中断的那一行原样留着，不重做", 1, done.get("aborted").getAsInt());
        List<String> shots = new ArrayList<String>();
        for (String line : trace) if (line.startsWith("Screenshot")) shots.add(line);
        assertEquals("续跑只跑了没跑过的两行", java.util.Arrays.asList("Screenshot shot-03.png", "Screenshot shot-04.png"), shots);
    }

    @Test public void resumeIsRefusedWhenTheInputChanged_whenTheBatchIsUnknown_orWhenNothingIsLeftToRun() throws Exception {
        String id = runToTheEnd("month\n01\n02\n");
        int made = filesUnder(workspace.cwd().resolve("browser-batch"));
        assertRefused(start("resume", id), "不能续跑", "没有没跑过的行了");
        assertRefused(start("resume", "b-nope"), "没有这个批次：b-nope");
        assertRefused(start("resume", "../x"), "批次 id 写法不对");
        input("month\n01\n02\n03\n");
        assertRefused(start("resume", id), "不能续跑", "输入表和存下这份断点时不是同一份");
        assertRefused(tool.execute(json("action", "status", "batchId", "b-nope")), "没有这个批次：b-nope");
        assertRefused(tool.execute(json("action", "status")), "status 需要 batchId");
        assertEquals("被拒的续跑没有新建任何东西", made, filesUnder(workspace.cwd().resolve("browser-batch")));
    }

    @Test public void aBatchThatDiedWithTheProgramSaysSo_andItsHalfRunRowCountsAsAborted() throws Exception {
        input("month\n01\n02\n03\n");
        BrowserBatchState dead = BrowserBatchState.create(stateDir, "b-dead", store.get("g"), "d",
                BrowserBatchInput.read(workspace.cwd().resolve("in.csv"), null, store.get("g"), 500), "result.csv");
        dead.rows.get(0).status = BrowserBatchState.ROW_COMPLETED;
        dead.rows.get(1).status = BrowserBatchState.ROW_RUNNING;
        dead.save();
        JsonObject status = status("b-dead");
        assertEquals("interrupted", status.get("status").getAsString());
        assertTrue(status.get("note").getAsString(), status.get("note").getAsString().contains("程序关闭") && status.get("note").getAsString().contains("resume=b-dead"));
        assertEquals("崩的时候正在跑的那一行按中断记", 1, status.get("aborted").getAsInt());
        assertEquals("没跑过的那一行还能续", 1, status.get("pending").getAsInt());
        assertEquals("2 / 3 行，失败 0、超时 0、中断 1", status.get("progress").getAsString());
    }

    @Test public void listShowsTheRecentBatches() throws Exception {
        JsonObject empty = parse(tool.execute(json("action", "list")));
        assertEquals(0, empty.getAsJsonArray("batches").size());
        String id = runToTheEnd("month\n01\n02\n");
        JsonObject listed = parse(tool.execute(json("action", "list")));
        JsonArray ones = listed.getAsJsonArray("batches");
        assertEquals(1, ones.size());
        assertEquals(id, ones.get(0).getAsJsonObject().get("batchId").getAsString());
        assertEquals("completed", ones.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("2 / 2 行，失败 0、超时 0、中断 0", ones.get(0).getAsJsonObject().get("progress").getAsString());
    }

    @Test public void theLedgerGetsTheStartTheProgressAndTheEnd() throws Exception {
        input("month\n01\n02\n");
        ToolResult started = start();
        String id = parse(started).get("batchId").getAsString();
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        List<String> events = ledger.events;
        assertEquals("started " + BrowserBatchTool.JOB_KIND + " " + id + " running 0 / 2 行，失败 0、超时 0、中断 0", events.get(0));
        assertTrue(events.get(1), events.get(1).startsWith("update running ") && events.get(1).endsWith("1 / 2 行，失败 0、超时 0、中断 0"));
        assertTrue(events.get(2), events.get(2).startsWith("update running ") && events.get(2).endsWith("2 / 2 行，失败 0、超时 0、中断 0"));
        assertTrue(events.get(events.size() - 1), events.get(events.size() - 1).startsWith("update completed "));
        assertEquals(4, events.size());
    }

    // ==================== 每一步的把关 ====================

    @Test public void aBrowserThatNeedsAHumanMakesTheBatchWaitWithoutRunningAnything() throws Exception {
        input("month\n01\n02\n");
        action.sessionOf().reliability().pause("人工核对：登录");   // 浏览器的闩锁落下了（不要 Chrome：只动内存里的那一位）
        ToolResult started = start();
        assertTrue(started.output, started.ok);
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.current() == null, 15000));
        JsonObject waiting = status(parse(started).get("batchId").getAsString());
        assertEquals(waiting.toString(), BrowserBatchState.WAITING, waiting.get("status").getAsString());
        assertEquals(2, waiting.get("pending").getAsInt());
        assertTrue(waiting.get("note").getAsString(), waiting.get("note").getAsString().contains("人工核对：登录") && waiting.get("note").getAsString().contains("停在输入表第 1 行之前"));
        assertEquals("一步都没有跑", 0, BatchStandIns.RUNS.get());
        assertTrue(ledger.events.get(ledger.events.size() - 1), ledger.events.get(ledger.events.size() - 1).startsWith("update waiting_external "));
        assertRefused(tool.execute(json("action", "stop", "batchId", parse(started).get("batchId").getAsString())), "不在运行");
        // 浏览器还暂停着就去续跑：照样停在第一行之前（不替用户解除闩锁）
        ToolResult again = start("resume", parse(started).get("batchId").getAsString());
        assertTrue(again.output, again.ok);
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.current() == null, 15000));
        assertEquals(BrowserBatchState.WAITING, status(parse(started).get("batchId").getAsString()).get("status").getAsString());
        assertEquals(0, BatchStandIns.RUNS.get());
    }

    @Test public void aStepDeniedByTheSessionsRulesFailsThatRowWithoutAnyCard() throws Exception {
        Path settings = tmp.getRoot().toPath().resolve("settings.json");
        Files.write(settings, "{\"permissions\":{\"deny\":[\"BrowserScreenshot\"]}}".getBytes(StandardCharsets.UTF_8));
        gate.setProjectSettings(settings, tmp.getRoot().toPath().resolve("settings.local.json"));
        String id = runToTheEnd("month\n01\n02\n");
        JsonObject done = status(id);
        assertEquals("批次跑完了，两行都失败", 2, done.get("failed").getAsInt());
        JsonArray left = done.getAsJsonArray("notCompleted");
        assertTrue(left.get(0).getAsJsonObject().get("error").getAsString(), left.get(0).getAsJsonObject().get("error").getAsString().contains("BrowserScreenshot")
                && left.get(0).getAsJsonObject().get("error").getAsString().contains("被本会话的确认规则拦下") && left.get(0).getAsJsonObject().get("error").getAsString().contains("不逐行弹确认卡"));
        assertEquals("deny 规则不弹卡：整批只有那一张总确认", 1, ui.asked.size());
        assertEquals("被拦下的那一步（和失败截图）都没有执行", 0, BatchStandIns.RUNS.get());
    }

    /** 在批量的作用域里、非交互地跑一段（和批量线程上的一行一个样子）；里面抛的检查异常原样带出来 */
    private static <T> T inBatch(String batchId, java.util.concurrent.Callable<T> body) throws Exception {
        return nonInteractive(() -> BrowserBatchScope.within(batchId, body));
    }

    private static <T> T nonInteractive(java.util.concurrent.Callable<T> body) throws Exception {
        try {
            return ConfirmGate.nonInteractive(() -> {
                try { return body.call(); }
                catch (RuntimeException blown) { throw blown; }
                catch (Exception problem) { throw new Wrapped(problem); }
            });
        } catch (Wrapped wrapped) { throw wrapped.problem; }
    }

    private static final class Wrapped extends RuntimeException {
        final Exception problem;
        Wrapped(Exception problem) { super(problem); this.problem = problem; }
    }

    @Test public void anAskRuleOnAStepIsRefusedInABatchWithoutAnyCard() throws Exception {
        Path settings = tmp.getRoot().toPath().resolve("settings.json");
        Files.write(settings, "{\"permissions\":{\"ask\":[\"BrowserScreenshot\"]}}".getBytes(StandardCharsets.UTF_8));
        gate.setProjectSettings(settings, tmp.getRoot().toPath().resolve("settings.local.json"));
        String id = runToTheEnd("month\n01\n02\n");
        JsonObject done = status(id);
        assertEquals("要确认的规则在批量里按拒绝：两行都失败", 2, done.get("failed").getAsInt());
        assertTrue(done.getAsJsonArray("notCompleted").get(0).getAsJsonObject().get("error").getAsString(),
                done.getAsJsonArray("notCompleted").get(0).getAsJsonObject().get("error").getAsString().contains("被本会话的确认规则拦下"));
        assertEquals("不逐行弹卡：整批只有那一张总确认", 1, ui.asked.size());
        assertEquals(0, BatchStandIns.RUNS.get());
    }

    @Test public void aDangerousClickIsRefusedByDefaultInABatch_andRunsWhenTheSessionAutoApproves() throws Exception {
        BrowserDanger.Hit hit = new BrowserDanger.Hit("提交", "提交", false);
        JsonObject confirmed = json("userConfirmed", true);
        try {
            inBatch("b1", () -> { BrowserDanger.guard("http://oa/", hit, confirmed, gate, "browser.dangerousPatterns"); return null; });
            fail("批量里默认不放行危险点击");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("危险动作被拒绝") && refused.getMessage().contains(BrowserDanger.BATCH_REFUSED));
            assertFalse(refused.getMessage(), refused.getMessage().contains("后台子 Agent"));
        }
        assertTrue("批量里不逐行弹卡", ui.asked.isEmpty());
        // 流程那一步没写 userConfirmed：话说清在批量里要怎样才会执行
        try {
            inBatch("b1", () -> { BrowserDanger.guard("http://oa/", hit, json(), gate, "browser.dangerousPatterns"); return null; });
            fail("没有 userConfirmed 不执行");
        } catch (IOException notConfirmed) {
            assertTrue(notConfirmed.getMessage(), notConfirmed.getMessage().contains("危险动作未执行") && notConfirmed.getMessage().contains(BrowserDanger.BATCH_STEP_HINT));
        }
        // 不在批量里：原来的话一字不变（非交互作用域里是「后台子 Agent」那一句）
        try {
            nonInteractive(() -> { BrowserDanger.guard("http://oa/", hit, confirmed, gate, "browser.dangerousPatterns"); return null; });
            fail("非交互里没有确认通道");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("后台子 Agent 的危险点击一律不执行"));
            assertFalse(refused.getMessage().contains("批量作业"));
        }
        // 不在批量里、交互式：弹卡，用户点头就过
        BrowserDanger.guard("http://oa/", hit, confirmed, gate, "browser.dangerousPatterns");
        assertEquals(1, ui.asked.size());
        // 批量里、会话处在自动批准：放行，不弹卡
        gate.setSessionAutoApprove(true);
        inBatch("b1", () -> { BrowserDanger.guard("http://oa/", hit, confirmed, gate, "browser.dangerousPatterns"); return null; });
        assertEquals("自动批准不弹卡", 1, ui.asked.size());
        // 自动批准的时候总确认卡上写明危险点击会直接执行
        input("month\n01\n");
        assertRefused(tool.execute(json("action", "start", "flow", "g", "input", "in.csv")), "危险点击会直接执行");
    }

    @Test public void whileAnotherSessionUsesTheBrowserTheStepsWaitTheirTurn() throws Exception {
        input("month\n01\n02\n");
        ToolExecutionGuard guard = new ToolExecutionGuard(workspace, false);
        tool = new BrowserBatchTool(action, sites, store, workspace, gate, stateDir, new BrowserBatchTool.Limits(), guard);
        // 「另一个会话」：一条线程握着浏览器锁不放（守卫只认工具名——叫 Browser 的都占锁）
        CountDownLatch held = new CountDownLatch(1), letGo = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            try {
                guard.execute(new Tool() {
                    @Override public String name() { return "Browser"; }
                    @Override public String description() { return "另一个会话的浏览器调用"; }
                    @Override public JsonObject schema() { return new JsonObject(); }
                    @Override public ToolResult execute(JsonObject args) throws Exception {
                        held.countDown();
                        letGo.await();
                        return ToolResult.success("{}");
                    }
                }, new JsonObject());
            } catch (Exception ignored) { /* 测试收尾时被中断 */ }
        }, "other-session");
        other.setDaemon(true);
        other.start();
        assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS));
        ToolResult started = start();
        assertTrue(started.output, started.ok);
        String id = parse(started).get("batchId").getAsString();
        // 锁还被占着：这一步在排队（排了两个轮询以上），没有按失败记
        Thread.sleep(700);
        assertNotNull("浏览器被占着的时候批次还在等，没有结束", BrowserBatches.get(id));
        assertEquals(0, BatchStandIns.RUNS.get());
        letGo.countDown();
        other.join(10000);
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        JsonObject done = status(id);
        assertEquals(done.toString(), "completed", done.get("status").getAsString());
        assertEquals("排到了之后照常做完", 2, done.get("completed").getAsInt());
    }

    /**
     * 守卫说「浏览器被占」的那一下没有副作用，可以再试——排队循环单独核（不用真的占着浏览器锁；上面那个用例里锁不到两秒就放了，
     * 守卫自己那两秒的等待就够用，走不到这个循环）。各种等待时长都给 0 或用很快放行的尝试，不靠计时
     */
    @Test public void whileTheBrowserIsBusyItTriesAgainUntilTheWaitRunsOut() throws Exception {
        java.util.concurrent.atomic.AtomicInteger tries = new java.util.concurrent.atomic.AtomicInteger();
        ToolResult twiceBusy = BrowserBatchTool.whenBrowserFree(() -> tries.incrementAndGet() <= 2
                ? ToolResult.errorWithoutSideEffects(BrowserBatchTool.BUSY) : ToolResult.success("做了"), 60000, 1);
        assertTrue("被占了两下，第三下做成：" + twiceBusy.output, twiceBusy.ok);
        assertEquals(3, tries.get());

        tries.set(0);
        ToolResult gaveUp = BrowserBatchTool.whenBrowserFree(() -> { tries.incrementAndGet(); return ToolResult.errorWithoutSideEffects(BrowserBatchTool.BUSY); }, 0, 1);
        assertFalse(gaveUp.ok);
        assertTrue(gaveUp.output, gaveUp.output.contains("浏览器被另一个会话占着，排了 0 秒还没排到") && gaveUp.output.contains("这一步没有执行"));
        assertEquals("等的时间用完就不再试", 1, tries.get());

        tries.set(0);
        ToolResult real = BrowserBatchTool.whenBrowserFree(() -> { tries.incrementAndGet(); return ToolResult.error("元素没找到"); }, 0, 1);
        assertEquals("不是「被占」的失败原样返回，不重试", "元素没找到", real.output);
        assertEquals(1, tries.get());

        tries.set(0);
        ToolResult sideEffect = BrowserBatchTool.whenBrowserFree(() -> { tries.incrementAndGet(); return ToolResult.error(BrowserBatchTool.BUSY); }, 0, 1);
        assertEquals("话一样、但不是「本次未执行」的那种结果：不重试（重试可能把事情做两遍）", BrowserBatchTool.BUSY, sideEffect.output);
        assertEquals(1, tries.get());
    }

    @Test public void theRowsOutputsAndFailureScreenshotsGoUnderTheBatchFolder() throws Exception {
        input("month\n01\n02\n");
        BatchStandIns.failOn = "shot-02.png";
        ToolResult started = start();
        String id = parse(started).get("batchId").getAsString();
        assertTrue(BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 15000));
        String result = status(id).get("resultFile").getAsString();
        Path folder = Paths.get(result).resolveSibling(Paths.get(result).getFileName().toString().replaceAll("\\.csv$", "")).toAbsolutePath().normalize();
        assertTrue("结果表旁边是这一批的文件夹：" + folder, Files.isDirectory(folder));
        BrowserBatchState state = BrowserBatchState.load(stateDir, id);
        // 每一行的输出目录、失败截图的目录，都是这一批文件夹的直接子目录（不能只是前缀像：流程自己也会按时间戳建文件夹，
        // 同一秒里名字的前缀正好一样；要比它的上一级是不是这一批的文件夹）
        Path rowOutputs = Paths.get(state.rows.get(0).outputs.get("shot").getAsString()).toAbsolutePath().normalize().getParent();
        Path failedShot = Paths.get(state.rows.get(1).screenshot).toAbsolutePath().normalize().getParent();
        assertEquals("第 1 行的输出目录在批次文件夹里：" + rowOutputs, folder, rowOutputs.getParent());
        assertEquals("失败截图的目录也在批次文件夹里：" + failedShot, folder, failedShot.getParent());
        assertNotEquals("每一行有自己的子文件夹", rowOutputs, failedShot);
    }

    private static int filesUnder(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return 0;
        int n = 0;
        try (java.nio.file.DirectoryStream<Path> kids = Files.newDirectoryStream(dir)) { for (Path ignored : kids) n++; }
        return n;
    }
}
