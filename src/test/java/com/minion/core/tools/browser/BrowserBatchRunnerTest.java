package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.system.SleepInhibitor;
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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 批量作业的执行（内网浏览器方案 BR17）：一行做完再做下一行、5 行里 1 行必失败时结果表和断点各说什么、续跑只跑没跑过的行
 * （失败 / 超时 / 中断的不重做）、停下来、单行超时、卡住的那一行让整批停下、每一步都过门禁、每一步走给它的执行方式。不要 Chrome：
 * 三个步骤工具是替身（{@link BatchStandIns}），只有「卡住」的替身会等。
 */
public class BrowserBatchRunnerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserActionTool tool;
    private BrowserSiteStore sites;
    private Workspace workspace;
    private Path batches;
    private BrowserFlowStore store;
    private BrowserFlow flow;
    private final List<String> trace = new ArrayList<String>();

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
        batches = tmp.getRoot().toPath().resolve("batches");
        tool = new BrowserActionTool(manager, workspace, new BrowserTabHandle(),
                new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)));
        BatchStandIns.reset();
        tool.bindFlowTools(new BatchStandIns.Browser(trace), new BatchStandIns.Shot(trace), new BatchStandIns.Debug(trace));
        flow = BrowserFlow.of("g", "批量用例");
        BrowserFlow.Input month = new BrowserFlow.Input();
        month.name = "month";
        flow.inputs.add(month);
        flow.steps.add(new JsonParser().parse("{\"tool\":\"Browser\",\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}").getAsJsonObject());
        flow.steps.add(new JsonParser().parse("{\"tool\":\"BrowserScreenshot\",\"path\":\"shot-${month}.png\"}").getAsJsonObject());
        flow.outputs.put("shot", "browser-flows/${month}.png");
        store.save(flow);
    }

    @After public void tearDown() {
        BatchStandIns.tearDown();
        if (manager != null) manager.shutdown();
    }

    // ==================== 夹具 ====================

    private BrowserBatchInput input(String body) throws IOException {
        Path file = tmp.getRoot().toPath().resolve("in.csv");
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return BrowserBatchInput.read(file, null, flow, 500);
    }

    private BrowserBatchState state(String id, BrowserBatchInput in) {
        return BrowserBatchState.create(batches, id, flow, "digest-g", in,
                workspace.cwd().resolve("browser-batch").resolve(id + ".csv").toString());
    }

    /** 记下「每跑完一行」回调了几次；可以让它在跑满 n 行之后要停 */
    private static final class Ticks implements BrowserBatchRunner.Watch {
        final AtomicInteger progressed = new AtomicInteger();
        volatile int stopAfter = -1;
        @Override public boolean cancelled() { return stopAfter >= 0 && progressed.get() >= stopAfter; }
        @Override public void progressed(BrowserBatchState state) { progressed.incrementAndGet(); }
    }

    private BrowserBatchRunner runner(long rowTimeoutMs) {
        return new BrowserBatchRunner(tool, sites, workspace, rowTimeoutMs, 0);
    }

    /** 替身一共被叫了几次（每行两步里的一次 + 失败之后流程自己拍的那一张） */
    private static int shots() { return BatchStandIns.RUNS.get(); }

    /** 逐条对：以 ~ 开头的只要求「包含」（目录名带时间戳的那些；用 | 隔开的几段都要包含） */
    private void assertTrace(String... expected) {
        List<String> why = new ArrayList<String>();
        for (int i = 0; i < Math.max(expected.length, trace.size()); i++) {
            String want = i < expected.length ? expected[i] : "（没有这一条）";
            String got = i < trace.size() ? trace.get(i) : "（没有这一条）";
            boolean same = true;
            if (want.startsWith("~")) for (String part : want.substring(1).split("\\|")) same &= got.contains(part);
            else same = want.equals(got);
            if (!same) why.add("第 " + (i + 1) + " 条：要 <" + want + ">，是 <" + got + ">");
        }
        assertTrue("步骤的先后不对：\n" + String.join("\n", why) + "\n实际：" + trace, why.isEmpty());
    }

    private static List<String> statuses(BrowserBatchState state) {
        List<String> out = new ArrayList<String>();
        for (BrowserBatchState.Row row : state.rows) out.add(row.status);
        return out;
    }

    /** 读结果表（每一格都带引号、行以 CRLF 分、开头是 BOM——和 tableCsv 写出来的一样） */
    private static List<String[]> csv(Path file) throws IOException {
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertTrue("UTF-8 BOM 开头", text.startsWith("\uFEFF"));
        List<String[]> out = new ArrayList<String[]>();
        for (String line : text.substring(1).split("\r\n")) {
            List<String> cells = new ArrayList<String>();
            for (String cell : line.split(",", -1)) cells.add(cell.replaceAll("^\"|\"$", "").replace("\"\"", "\""));
            out.add(cells.toArray(new String[0]));
        }
        return out;
    }

    private static final List<String> COMPLETED4_FAILED1 = Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_COMPLETED,
            BrowserBatchState.ROW_FAILED, BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_COMPLETED);

    // ==================== 用例 ====================

    @Test public void fiveRowsWithOneThatFails_runOneAtATime_andTheResultAndStateSayWhatHappened() throws Exception {
        BrowserBatchInput in = input("month,note\n01,a\n02,b\n03,c\n04,d\n05,e\n");
        BatchStandIns.failOn = "shot-03.png";
        BrowserBatchState state = state("b1", in);
        Ticks ticks = new Ticks();
        runner(60000).run(state, flow, in, null, ticks);
        assertEquals(BrowserBatchState.COMPLETED, state.status);
        assertEquals(COMPLETED4_FAILED1, statuses(state));
        assertTrue(state.rows.get(2).error, state.rows.get(2).error.contains("截图失败：shot-03.png"));
        assertEquals("每跑完一行回调一回", 5, ticks.progressed.get());
        // 一行做完再做下一行：两步挨着、五行按顺序，中间不穿插别的行；失败的那一行多做一张失败截图（流程自己的规矩）
        assertTrace("Browser open", "Screenshot shot-01.png",
                "Browser open", "Screenshot shot-02.png",
                "Browser open", "Screenshot shot-03.png", "~Screenshot browser-flows/g-|失败-第2步-screenshot.png",
                "Browser open", "Screenshot shot-04.png",
                "Browser open", "Screenshot shot-05.png");
        List<String[]> table = csv(Paths.get(state.resultFile));
        assertEquals(Arrays.asList("month", "note", "状态", "原因", "失败截图", "输出:shot"), Arrays.asList(table.get(0)));
        assertEquals(Arrays.asList("01", "a", "完成", "", "", "browser-flows/01.png"), Arrays.asList(table.get(1)));
        assertEquals("失败的那一行：原因、失败截图在哪", "03", table.get(3)[0]);
        assertEquals("失败", table.get(3)[2]);
        assertEquals("截图失败：shot-03.png", table.get(3)[3]);
        assertTrue(table.get(3)[4], table.get(3)[4].endsWith("失败-第2步-screenshot.png"));
        assertEquals("", table.get(3)[5]);
        assertEquals(6, table.size());
        assertEquals("断点里也记着失败截图", table.get(3)[4], state.rows.get(2).screenshot);
        BrowserBatchState back = BrowserBatchState.load(batches, "b1");
        assertEquals(BrowserBatchState.COMPLETED, back.status);
        assertEquals("跑完 5 / 5 行，失败 1、超时 0、中断 0", back.note);
        assertEquals(1, back.count(BrowserBatchState.ROW_FAILED));
    }

    @Test public void resumingRunsOnlyTheRowsThatWereNeverRun() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n04\n");
        BrowserBatchState state = state("b1", in);
        state.rows.get(0).status = BrowserBatchState.ROW_COMPLETED;   // 上次做完的
        state.rows.get(1).status = BrowserBatchState.ROW_FAILED;      // 上次失败的：做过一部分，不自动重做
        state.status = BrowserBatchState.INTERRUPTED;
        state.save();
        trace.clear();
        runner(60000).run(state, flow, in, null, new Ticks());
        assertEquals(Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_FAILED, BrowserBatchState.ROW_COMPLETED,
                BrowserBatchState.ROW_COMPLETED), statuses(state));
        List<String> shots = new ArrayList<String>();
        for (String line : trace) if (line.startsWith("Screenshot")) shots.add(line);
        assertEquals("上次做完的那一行不再跑；失败过的那一行也不重做；只跑没跑过的", Arrays.asList("Screenshot shot-03.png", "Screenshot shot-04.png"), shots);
        assertEquals("跑完 4 / 4 行，失败 1、超时 0、中断 0", state.note);
    }

    @Test public void aTimedOutRowIsNotRunAgainEither() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n");
        BrowserBatchState state = state("b1", in);
        state.rows.get(0).status = BrowserBatchState.ROW_TIMEOUT;
        state.rows.get(0).error = "超过单行时限 1 ms";
        state.save();
        trace.clear();
        runner(60000).run(state, flow, in, null, new Ticks());
        assertEquals(Arrays.asList(BrowserBatchState.ROW_TIMEOUT, BrowserBatchState.ROW_COMPLETED), statuses(state));
        assertEquals("超时的那一行做过一部分，不重做", Arrays.asList("Browser open", "Screenshot shot-02.png"), trace);
        assertEquals("续跑之后算跑完了；那一行照旧按超时计", BrowserBatchState.COMPLETED, state.status);
        assertEquals("跑完 2 / 2 行，失败 0、超时 1、中断 0", state.note);
        assertEquals("结果表里那一行还是「超时」和原来的原因", Arrays.asList("01", "超时", "超过单行时限 1 ms"),
                Arrays.asList(csv(Paths.get(state.resultFile)).get(1)).subList(0, 3));
    }

    @Test public void stoppingBetweenRowsEndsTheBatchAsCancelled() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n04\n");
        BrowserBatchState state = state("b1", in);
        Ticks ticks = new Ticks();
        ticks.stopAfter = 2;
        runner(60000).run(state, flow, in, null, ticks);
        assertEquals(BrowserBatchState.CANCELLED, state.status);
        assertEquals(Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_COMPLETED, BrowserBatchState.PENDING, BrowserBatchState.PENDING), statuses(state));
        assertTrue(state.note, state.note.contains("停在输入表第 3 行之前"));
        assertEquals(2, shots());
        assertEquals("结果表里没跑的行写着未跑", "未跑", csv(Paths.get(state.resultFile)).get(3)[1]);
    }

    @Test public void stoppingInTheMiddleOfARowLeavesThatRowAborted_andItIsNeverRunAgain() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n");
        BatchStandIns.blockOn = "shot-02.png";
        BrowserBatchState state = state("b1", in);
        // 第二行正等着的时候要停：由另一条线程在它开跑之后置位
        final Ticks ticks = new Ticks();
        Thread stopper = new Thread(() -> {
            long end = System.currentTimeMillis() + 10000;
            while (BatchStandIns.RUNS.get() < 2 && System.currentTimeMillis() < end) {
                try { Thread.sleep(10); } catch (InterruptedException ignored) { return; }
            }
            ticks.stopAfter = 0;
            ticks.progressed.set(1);
        });
        stopper.start();
        runner(60000).run(state, flow, in, null, ticks);
        stopper.join(5000);
        assertEquals(BrowserBatchState.CANCELLED, state.status);
        assertEquals("做到一半被停的那一行按「中断」记，后面没跑的还是没跑", Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_ABORTED, BrowserBatchState.PENDING), statuses(state));
        assertTrue(state.note, state.note.contains("停在输入表第 2 行中途"));
        assertEquals(BrowserBatchRunner.ABORTED_WHILE_RUNNING, state.rows.get(1).error);
        assertEquals("结果表里写着中断", "中断", csv(Paths.get(state.resultFile)).get(2)[1]);
        // 续跑：只跑没跑过的第 3 行；中断的那一行不重做
        trace.clear();
        runner(60000).run(state, flow, in, null, new Ticks());
        assertEquals(Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_ABORTED, BrowserBatchState.ROW_COMPLETED), statuses(state));
        assertEquals("续跑之后算跑完了（中断的那一行原样留着）", BrowserBatchState.COMPLETED, state.status);
        assertTrace("Browser open", "Screenshot shot-03.png");
    }

    /** 停在行中途、被打断的那一步让浏览器落了暂停（真实 Chrome 上的常态）：断点里现在就说清「续跑会先停在等人工」，不等续跑了才发现 */
    @Test public void whenTheStoppedStepLeftTheBrowserPausedTheNoteSaysSo() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n");
        BatchStandIns.blockOn = "shot-02.png";
        BrowserBatchState state = state("b1", in);
        final Ticks ticks = new Ticks();
        final java.util.concurrent.atomic.AtomicBoolean paused = new java.util.concurrent.atomic.AtomicBoolean();
        Thread stopper = new Thread(() -> {
            long end = System.currentTimeMillis() + 10000;
            while (BatchStandIns.RUNS.get() < 2 && System.currentTimeMillis() < end) {
                try { Thread.sleep(10); } catch (InterruptedException ignored) { return; }
            }
            paused.set(true);   // 那一步被打断之后浏览器落了暂停（下一行之前的检查也会看到它）
            ticks.stopAfter = 0;
            ticks.progressed.set(1);
        });
        stopper.start();
        runner(60000).haltWhen(() -> paused.get() ? "浏览器暂停了，要人工处理：AX ref 动作结果不确定" : null).run(state, flow, in, null, ticks);
        stopper.join(5000);
        assertEquals(BrowserBatchState.CANCELLED, state.status);
        assertTrue(state.note, state.note.contains("停在输入表第 2 行中途") && state.note.contains("续跑时不会重做它")
                && state.note.contains("浏览器因此暂停了，续跑之前先人工核对") && state.note.contains("结果不确定"));
        assertEquals("被停的那一行还是按「中断」记", BrowserBatchState.ROW_ABORTED, state.rows.get(1).status);
        assertTrue("原因截到 160 字，断点里的话截到 300 字", state.note.length() <= BrowserBatchState.MAX_ERROR);
    }

    @Test public void aRowTimeoutIsRecordedAndTheBatchGoesOn() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n");
        BatchStandIns.blockOn = "shot-02.png";
        BrowserBatchState state = state("b1", in);
        new BrowserBatchRunner(tool, sites, workspace, 400, 0, 4000).run(state, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.COMPLETED, state.status);
        assertEquals(Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_TIMEOUT, BrowserBatchState.ROW_COMPLETED), statuses(state));
        assertTrue(state.rows.get(1).error, state.rows.get(1).error.contains("超过单行时限 400 ms"));
        assertTrue(state.rows.get(1).error, state.rows.get(1).error.contains("没有自动重做"));
        assertEquals("跑完 3 / 3 行，失败 0、超时 1、中断 0", state.note);
        assertEquals("结果表里写着超时和原因", Arrays.asList("02", "超时", state.rows.get(1).error), Arrays.asList(csv(Paths.get(state.resultFile)).get(2)).subList(0, 3));
    }

    @Test public void aStuckRowStopsTheWholeBatchSoThatTwoRowsNeverDriveTheBrowserAtOnce() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n");
        tool.bindFlowTools(new BatchStandIns.Stuck(), new BatchStandIns.Shot(trace), new BatchStandIns.Debug(trace));
        BrowserBatchState state = state("b1", in);
        new BrowserBatchRunner(tool, sites, workspace, 300, 0, 300).run(state, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.FAILED, state.status);
        assertEquals("卡住的那一行按失败记", Arrays.asList(BrowserBatchState.ROW_FAILED, BrowserBatchState.PENDING, BrowserBatchState.PENDING), statuses(state));
        assertTrue(state.note, state.note.contains("第 1 行到点之后打断，0 秒还没有停下"));
        assertTrue(state.rows.get(0).error, state.rows.get(0).error.contains("还没有停下"));
    }

    @Test public void everyStepOfEveryRowAsksTheGate_andARefusedStepEndsThatRow() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n");
        BrowserBatchState state = state("b1", in);
        final List<String> asked = new ArrayList<String>();
        BrowserFlowStepGate gate = (stepTool, argsInOut) -> { asked.add(stepTool.name() + " " + argsInOut[0]); return null; };
        runner(60000).run(state, flow, in, gate, new Ticks());
        assertEquals("两行、每行两步，每一步都问（没有失败就没有失败截图那一问）", 4, asked.size());
        assertTrue(asked.get(1), asked.get(1).equals("BrowserScreenshot {\"path\":\"shot-01.png\"}"));
        assertTrue(asked.get(3), asked.get(3).equals("BrowserScreenshot {\"path\":\"shot-02.png\"}"));
        BrowserBatchState state2 = state("b2", in);
        int before = shots();
        BrowserFlowStepGate refusing = (stepTool, argsInOut) -> "BrowserScreenshot".equals(stepTool.name())
                ? ToolResult.errorWithoutSideEffects("用户拒绝了该操作（BrowserScreenshot）") : null;
        runner(60000).run(state2, flow, in, refusing, new Ticks());
        assertEquals(Arrays.asList(BrowserBatchState.ROW_FAILED, BrowserBatchState.ROW_FAILED), statuses(state2));
        assertTrue(state2.rows.get(1).error, state2.rows.get(1).error.startsWith("用户拒绝了该操作（BrowserScreenshot"));
        assertEquals("被拒绝的那一步（和失败截图）都没有执行", before, shots());
    }

    @Test public void everyRowRunsInsideTheBatchScope() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n");
        BrowserBatchState state = state("b1", in);
        final List<String> scopes = new ArrayList<String>();
        BrowserFlowStepGate gate = (stepTool, argsInOut) -> { scopes.add(String.valueOf(BrowserBatchScope.current())); return null; };
        runner(60000).run(state, flow, in, gate, new Ticks());
        assertEquals("每一行跑的时候作用域里是这一批的 id（危险点击的话据此说清是批量）", Arrays.asList("b1", "b1", "b1", "b1"), scopes);
        assertNull("批量线程自己不在作用域里", BrowserBatchScope.current());
        try { BrowserBatchScope.within("", () -> null); fail("空的批次 id 不开作用域（「在批量里」得说得出是哪一批）"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("批次 id")); }
    }

    // ==================== 浏览器要人的时候 ====================

    @Test public void whenTheBrowserNeedsAHumanTheBatchStopsThere_andTheRowsAfterStayPending() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n03\n04\n");
        BrowserBatchState state = state("b1", in);
        // 「浏览器要人」在第 2 行做完之后出现（真跑的时候是某一步的结果不确定、登录 / 验证码、人工接管）
        runner(60000).haltWhen(() -> state.count(BrowserBatchState.ROW_COMPLETED) >= 2 ? "浏览器暂停了，要人工处理：登录" : null).run(state, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.WAITING, state.status);
        assertEquals(Arrays.asList(BrowserBatchState.ROW_COMPLETED, BrowserBatchState.ROW_COMPLETED, BrowserBatchState.PENDING, BrowserBatchState.PENDING), statuses(state));
        assertTrue(state.note, state.note.contains("浏览器暂停了，要人工处理：登录") && state.note.contains("停在输入表第 3 行之前")
                && state.note.contains("2 行没有跑") && state.note.contains("resume=b1"));
        assertTrue(state.finished());
        assertEquals("结果表里没跑的行还是未跑", "未跑", csv(Paths.get(state.resultFile)).get(3)[1]);
        // 人工处理之后：接着跑没跑过的两行
        trace.clear();
        runner(60000).haltWhen(() -> null).run(state, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.COMPLETED, state.status);
        assertEquals(4, state.count(BrowserBatchState.ROW_COMPLETED));
        assertTrace("Browser open", "Screenshot shot-03.png", "Browser open", "Screenshot shot-04.png");
    }

    @Test public void whenItCannotBeToldWhetherTheBrowserNeedsAHumanTheBatchStopsToo() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n");
        BrowserBatchState state = state("b1", in);
        runner(60000).haltWhen(() -> { throw new IOException("问不出来"); }).run(state, flow, in, null, new Ticks());
        assertEquals("问不到浏览器的状态就不盲跑", BrowserBatchState.WAITING, state.status);
        assertTrue(state.note, state.note.contains("问不出来"));
        assertEquals(0, shots());
        assertEquals("停在输入表第 1 行之前", state.note.contains("停在输入表第 1 行之前"), true);
    }

    @Test public void withoutAWorkspaceNothingRunsAndTheBatchSaysWhy() throws Exception {
        BrowserBatchInput in = input("month\n01\n");
        BrowserBatchState state = state("b1", in);
        new BrowserBatchRunner(tool, sites, null, 60000, 0).run(state, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.FAILED, state.status);
        assertTrue(state.note, state.note.contains("功能未配置工作区"));
        assertEquals(0, shots());
    }

    // ==================== 一步怎么执行（批量作业：过执行守卫的浏览器锁） ====================

    @Test public void everyStepGoesThroughTheStepCallGiven_withTheToolAndTheFilledArguments() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n");
        BrowserBatchState state = state("b1", in);
        final List<String> asked = new ArrayList<String>();
        BrowserBatchRunner runner = runner(60000).steps((stepTool, args) -> {
            asked.add(stepTool.name() + " " + args[0]);
            return stepTool.execute(args[0]);
        });
        runner.run(state, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.COMPLETED, state.status);
        assertEquals(Arrays.asList("Browser {\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}", "BrowserScreenshot {\"path\":\"shot-01.png\"}",
                "Browser {\"action\":\"open\",\"url\":\"http://127.0.0.1:1/\"}", "BrowserScreenshot {\"path\":\"shot-02.png\"}"), asked);
    }

    @Test public void aStepRefusedByTheStepCallIsTheRowsReason_andItsWordsComeThrough() throws Exception {
        BrowserBatchInput in = input("month\n01\n");
        BrowserBatchState state = state("b1", in);
        runner(60000).steps((stepTool, args) -> ToolResult.error("浏览器被另一个会话占着，这一步没有执行")).run(state, flow, in, null, new Ticks());
        assertEquals("批次跑完了（这一行按失败记）", BrowserBatchState.COMPLETED, state.status);
        assertEquals(BrowserBatchState.ROW_FAILED, state.rows.get(0).status);
        assertTrue(state.rows.get(0).error, state.rows.get(0).error.contains("浏览器被另一个会话占着"));
        // 守卫自己抛出来的时候（IOException 之类）也落成这一行的原因，不往外抛
        BrowserBatchState state2 = state("b2", in);
        runner(60000).steps((stepTool, args) -> { throw new IOException("守卫坏了"); }).run(state2, flow, in, null, new Ticks());
        assertEquals(BrowserBatchState.ROW_FAILED, state2.rows.get(0).status);
        assertTrue(state2.rows.get(0).error, state2.rows.get(0).error.contains("守卫坏了"));
    }

    @Test public void outputsAndFailureScreenshotsGoUnderTheFolderGiven() throws Exception {
        BrowserBatchInput in = input("month\n01\n02\n");
        BatchStandIns.failOn = "shot-02.png";
        BrowserBatchState state = state("b1", in);
        Path out = workspace.cwd().resolve("browser-batch").resolve("g-20261216-120000");
        runner(60000).outParent(out).run(state, flow, in, null, new Ticks());
        assertTrace("Browser open", "Screenshot shot-01.png",
                "Browser open", "Screenshot shot-02.png", "~Screenshot browser-batch/g-20261216-120000/g-|失败-第2步-screenshot.png");
        assertTrue(state.rows.get(1).screenshot, state.rows.get(1).screenshot.replace('\\', '/').startsWith(out.toString().replace('\\', '/')));
        // 做成的那一行记着流程的产出（流程里写的产出路径，变量填上了输入）；失败的那一行没有产出
        assertTrue("做成的那一行记着产出：" + state.rows.get(0).outputs, state.rows.get(0).outputs != null && state.rows.get(0).outputs.has("shot"));
        assertEquals("browser-flows/01.png", state.rows.get(0).outputs.get("shot").getAsString());
        assertTrue("失败的那一行没有产出：" + state.rows.get(1).outputs, state.rows.get(1).outputs == null || !state.rows.get(1).outputs.has("shot"));
    }

    @Test public void batchRunHoldsSleepLeaseDuringRowsAndReleasesAfter() throws Exception {
        BrowserBatchInput in = input("month\n01\n");
        BrowserBatchState state = state("sleep-batch", in);
        final int[] inside = {0};
        runner(60000).run(state, flow, in, null, new BrowserBatchRunner.Watch() {
            @Override public boolean cancelled() { return false; }
            @Override public void progressed(BrowserBatchState progressed) {
                inside[0] = SleepInhibitor.shared().activeCount();
            }
        });
        assertTrue("批量执行期间应持有防休眠计数，实际=" + inside[0], inside[0] > 0);
        assertEquals("批量结束后必须归零", 0, SleepInhibitor.shared().activeCount());
    }

    /** 等到条件成立（最多 timeoutMs）；返回最后成没成 */
    static boolean await(java.util.function.BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() >= end) return false;
            Thread.sleep(10);
        }
        return true;
    }
}
