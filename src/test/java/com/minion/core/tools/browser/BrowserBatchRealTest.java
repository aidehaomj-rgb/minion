package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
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

import static org.junit.Assert.*;

/**
 * 批量作业在本机真实 Chrome 上（内网浏览器方案 BR17）：输入表 5 行里 1 行必失败 → 结果表、断点、状态；整批只确认一次；
 * 流程里的危险点击默认不放行、会话自动批准时放行；某一行的一步结果不确定时批次停下来等人工核对（闩锁不绕过），人工 resume 之后没跑过的行可以续跑、
 * 那一行不重做；停在行中途时那一行按「中断」记、浏览器因此暂停，续跑先停在等人工，人工 resume 之后没跑过的行各跑一次。
 *
 * <p>只访问本机回环（夹具页 {@code flow-form.html}）；Chrome 是 {@link RealChrome} 起的无头实例；档案 / 流程 / 审计 / 结果都在各用例自己的临时目录里
 * （不碰 {@code <程序目录>/.minion}）。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserBatchRealTest {
    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private BrowserManager manager;
    private BrowserActionTool tool;
    private BrowserSiteStore sites;
    private BrowserFlowStore store;
    private Path workspaceDir;
    private Path batches;
    private Path auditFile;
    private FakeConfirmUi ui;
    private ConfirmGate gate;
    private BrowserBatchTool batch;

    @Before public void setUp() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-batch-ws");
        sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        batches = tmp.getRoot().toPath().resolve("batches");
        fixtures.clearReports();
    }

    @After public void tearDown() throws Exception {
        BrowserBatchRunnerTest.await(() -> BrowserBatches.current() == null, 120000);
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    /** 照 BrowserPlugin.createTools 的装配来：几个工具共用一个页签句柄，BrowserAction 上绑着它们；危险清单是「删除」；审计指到自己的临时目录 */
    private void use() {
        if (manager != null) manager.shutdown();
        manager = chrome.manager("", "", "删除");
        manager.setSites(sites);
        manager.setFlows(store);
        auditFile = tmp.getRoot().toPath().resolve("audit").resolve("audit.jsonl");
        manager.bindAudit(new BrowserAudit(auditFile));
        BrowserTabHandle handle = new BrowserTabHandle();
        Workspace workspace = new Workspace(workspaceDir.toString());
        BrowserTool browser = new BrowserTool(manager, handle);
        ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), ui).forSession("sess-batch");
        tool = new BrowserActionTool(manager, workspace, handle, gate);
        tool.bindFlowTools(browser, new BrowserScreenshotTool(manager, workspace, null, null, null, handle), new BrowserDebugTool(manager, handle));
        batch = new BrowserBatchTool(tool, sites, store, workspace, gate, batches, new BrowserBatchTool.Limits(), new ToolExecutionGuard(workspace, false));
    }

    private static JsonObject obj(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i++) {
            Object value = pairs[i + 1];
            String key = String.valueOf(pairs[i]);
            if (value instanceof JsonElement) o.add(key, (JsonElement) value);
            else if (value instanceof Boolean) o.addProperty(key, (Boolean) value);
            else if (value instanceof Number) o.addProperty(key, (Number) value);
            else o.addProperty(key, String.valueOf(value));
            i++;
        }
        return o;
    }

    private static JsonArray arr(JsonElement... items) {
        JsonArray a = new JsonArray();
        for (JsonElement item : items) a.add(item);
        return a;
    }

    private static JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    /** 这个夹具服务器的站点档案：入口就是表单页 */
    private void site() throws Exception {
        BrowserSite s = BrowserSite.of("oa", "办公OA", "http://127.0.0.1:" + fixtures.port());
        s.entryUrl = fixtures.url("/flow-form.html");
        s.paths.put("请假查询", "/flow-form.html");
        sites.save(s);
    }

    /** 存一份流程（用户在确认卡上同意）；返回存完之后问过几张卡（批量自己的那张卡排在它们后面） */
    private int save(JsonObject flow) {
        ToolResult saved = tool.execute(obj("action", "flow_save", "userConfirmed", true, "flow", flow));
        assertTrue(saved.output, saved.ok);
        return ui.asked.size();
    }

    /**
     * 打开表单 → 快照 → 填月份 → 再快照 → 点「查询」→ 导出表（和 BR16 的流程测试是同一串步骤）。
     * 参数 month 是月份；records 是「这张表应当有几行」（含表头）——写错了那一步导出就明确报错，不碰页面上的东西
     */
    private static JsonObject leaveFlow(String id) {
        return obj("id", id, "name", "请假记录导出", "site", "oa",
                "inputs", arr(obj("name", "month", "required", true, "description", "yyyy-MM"),
                        obj("name", "records", "required", true, "description", "这张表应当有几行（含表头），这张夹具表是 3")),
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "snap"),
                        obj("action", "type", "selector", "#month", "value", "${month}"),
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.查询}", "expectedVersion", "${after.snapshotVersion}",
                                "receiptSelector", "#status", "receiptText", "已查询 ${month}", "timeoutMs", 3000),
                        obj("action", "table_export", "selector", "#result", "outputPath", "${out}/leave-${month}.csv", "expectedRecords", "${records}")),
                "outputs", obj("file", "${out}/leave-${month}.csv"));
    }

    /** 打开表单 → 快照 → 点「删除全部」（命中危险清单） */
    private static JsonObject dangerFlow(String id) {
        return obj("id", id, "name", "危险点击", "site", "oa",
                "inputs", arr(obj("name", "month", "required", true)),
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "snap"),
                        obj("action", "click", "selector", "#danger", "expectedVersion", "${snap.pageVersion}", "userConfirmed", true,
                                "receiptSelector", "#status", "receiptText", "点了删除", "timeoutMs", 3000)),
                "outputs", obj());
    }

    private Path input(String body) throws IOException {
        Path file = workspaceDir.resolve("in.csv");
        Files.write(file, body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private JsonObject start(String flow, Object... extra) throws Exception {
        JsonObject a = obj("action", "start", "flow", flow, "input", "in.csv", "userConfirmed", true);
        for (int i = 0; i < extra.length; i += 2) a.addProperty(String.valueOf(extra[i]), String.valueOf(extra[i + 1]));
        return parse(batch.execute(a));
    }

    private String id(JsonObject started) { return started.get("batchId").getAsString(); }

    private JsonObject status(String batchId) throws Exception {
        return parse(batch.execute(obj("action", "status", "batchId", batchId)));
    }

    private JsonObject finished(JsonObject started) throws Exception {
        String id = id(started);
        assertTrue("批次在时限内停下（跑完 / 等人工）", BrowserBatchRunnerTest.await(() -> BrowserBatches.get(id) == null, 120000));
        return status(id);
    }

    /** 结果表的每一行（每一格都带引号、行以 CRLF 分、开头是 BOM） */
    private static List<String[]> resultRows(String resultFile) throws IOException {
        String text = new String(Files.readAllBytes(Paths.get(resultFile)), StandardCharsets.UTF_8);
        assertTrue("UTF-8 BOM 开头", text.startsWith("\uFEFF"));
        List<String[]> out = new ArrayList<String[]>();
        for (String line : text.substring(1).split("\r\n")) {
            List<String> cells = new ArrayList<String>();
            for (String cell : line.split(",", -1)) cells.add(cell.replaceAll("^\"|\"$", "").replace("\"\"", "\""));
            out.add(cells.toArray(new String[0]));
        }
        return out;
    }

    private List<String> auditLines() throws IOException {
        List<String> out = new ArrayList<String>();
        for (String line : new BrowserAudit(auditFile).tail(400)) {
            JsonObject one = new JsonParser().parseString(line).getAsJsonObject();
            out.add(one.get("tool").getAsString() + "." + one.get("action").getAsString() + (one.get("ok").getAsBoolean() ? " ok" : " ✗"));
        }
        return out;
    }

    private static int count(List<String> lines, String line) {
        int n = 0;
        for (String one : lines) if (one.equals(line)) n++;
        return n;
    }

    // ===================== 5 行里 1 行必失败 =====================

    @Test public void fiveRowsWithOneThatMustFail_writeAResultTable_andTheStateAndStatusSayWhatHappened() throws Exception {
        site();
        use();
        int cards = save(leaveFlow("oa-leave"));
        input("month,records,note\n2026-01,3,a\n2026-02,3,b\n2026-03,9,c\n2026-04,3,d\n2026-05,3,e\n");
        JsonObject started = start("oa-leave");
        assertTrue(started.toString(), id(started).matches("b-\\d{8}-\\d{6}-[0-9a-f]{4}"));
        assertEquals("running", started.get("status").getAsString());
        JsonObject done = finished(started);
        assertEquals(done.toString(), "completed", done.get("status").getAsString());
        assertEquals("5 / 5 行，失败 1、超时 0、中断 0", done.get("progress").getAsString());
        assertEquals(4, done.get("completed").getAsInt());
        assertEquals(1, done.get("failed").getAsInt());
        JsonArray left = done.getAsJsonArray("notCompleted");
        assertEquals(left.toString(), 1, left.size());
        JsonObject bad = left.get(0).getAsJsonObject();
        assertEquals(3, bad.get("row").getAsInt());
        assertEquals("失败", bad.get("status").getAsString());
        assertTrue(bad.get("error").getAsString(), bad.get("error").getAsString().contains("期望 9，实际 3"));
        Path screenshot = Paths.get(bad.get("screenshot").getAsString());
        assertTrue("失败截图真的拍了：" + screenshot, Files.isRegularFile(screenshot) && Files.size(screenshot) > 0);

        List<String[]> table = resultRows(done.get("resultFile").getAsString());
        assertEquals(Arrays.asList("month", "records", "note", "状态", "原因", "失败截图", "输出:file"), Arrays.asList(table.get(0)));
        assertEquals(6, table.size());
        assertEquals("2026-01", table.get(1)[0]);
        assertEquals("完成", table.get(1)[3]);
        assertTrue("输出文件真的在：" + table.get(1)[6], Files.isRegularFile(Paths.get(table.get(1)[6])));
        assertEquals("2026-03", table.get(3)[0]);
        assertEquals("失败", table.get(3)[3]);
        assertTrue(table.get(3)[4], table.get(3)[4].contains("期望 9，实际 3"));
        assertEquals("结果表和状态里说的是同一张失败截图", table.get(3)[5], bad.get("screenshot").getAsString());
        assertEquals("", table.get(3)[6]);
        Path result = Paths.get(done.get("resultFile").getAsString());
        assertEquals(workspaceDir.resolve("browser-batch"), result.getParent());
        assertTrue("结果表按「流程id-时间.csv」放在工作区的 browser-batch 下：" + result,
                result.getFileName().toString().matches("oa-leave-\\d{8}-\\d{6}(-\\d+)?\\.csv"));
        assertTrue("结果表旁边是这一批的文件夹（每一行的输出和失败截图都在里面）",
                Files.isDirectory(result.resolveSibling(result.getFileName().toString().replaceAll("\\.csv$", ""))));
        assertTrue("没有往程序目录下写断点", !Files.isDirectory(BrowserBatchState.defaultDir()));

        assertEquals("一行做完再做下一行：五行按顺序、每行只查了一次（不重试）",
                Arrays.asList("查询:2026-01", "查询:2026-02", "查询:2026-03", "查询:2026-04", "查询:2026-05"), fixtures.reports("flow"));
        assertEquals("整批只多问了这一张卡", cards + 1, ui.asked.size());
        String card = ui.asked.get(cards);
        assertTrue(card, card.contains("流程「请假记录导出」（oa-leave）") && card.contains("5 行") && card.contains("站点 「oa」")
                && card.contains("输入表 in.csv") && card.contains("危险点击默认不放行"));
        List<String> audit = auditLines();
        assertEquals(5, count(audit, "Browser.open ok"));
        assertEquals("五次点「查询」都成了（失败的是导出那一步）", 5, count(audit, "BrowserAction.click ok"));
        assertEquals(4, count(audit, "BrowserAction.table_export ok"));
        assertEquals(1, count(audit, "BrowserAction.table_export ✗"));
        BrowserBatchState state = BrowserBatchState.load(batches, id(started));
        assertEquals(BrowserBatchState.COMPLETED, state.status);
        assertEquals(1, state.count(BrowserBatchState.ROW_FAILED));

        // 都跑过了：续跑被拒
        ToolResult again = batch.execute(obj("action", "start", "flow", "oa-leave", "input", "in.csv", "resume", id(started), "userConfirmed", true));
        assertFalse(again.output, again.ok);
        assertTrue(again.output, again.output.contains("没有没跑过的行了"));
        JsonObject listed = parse(batch.execute(obj("action", "list")));
        assertEquals(id(started), listed.getAsJsonArray("batches").get(0).getAsJsonObject().get("batchId").getAsString());
    }

    // ===================== 危险点击 =====================

    @Test public void aDangerousClickInTheFlowIsRefusedInABatch_andRunsWhenTheSessionAutoApproves() throws Exception {
        site();
        use();
        int cards = save(dangerFlow("oa-danger"));
        input("month\n2026-01\n2026-02\n");
        JsonObject refused = finished(start("oa-danger"));
        assertEquals(refused.toString(), 2, refused.get("failed").getAsInt());
        String why = refused.getAsJsonArray("notCompleted").get(0).getAsJsonObject().get("error").getAsString();
        assertTrue(why, why.contains("危险动作被拒绝") && why.contains("删除全部") && why.contains("批量作业不逐行弹确认卡"));
        assertTrue("默认不放行：页面上的「删除全部」一次都没点", fixtures.reports("flow").isEmpty());
        assertEquals(cards + 1, ui.asked.size());

        gate.setSessionAutoApprove(true);
        fixtures.clearReports();
        // 自动批准的时候卡上写明危险点击会直接执行（不带 userConfirmed 调一次，把卡上的话原样要回来；不弹卡、不启动）
        ToolResult words = batch.execute(obj("action", "start", "flow", "oa-danger", "input", "in.csv"));
        assertFalse(words.output, words.ok);
        assertTrue(words.output, words.output.contains("危险点击会直接执行"));
        JsonObject allowed = start("oa-danger");
        JsonObject done = finished(allowed);
        assertEquals(done.toString(), "completed", done.get("status").getAsString());
        assertEquals(2, done.get("completed").getAsInt());
        assertEquals("点了两次、不逐行再问", Arrays.asList("删除", "删除"), fixtures.reports("flow"));
        assertEquals("自动批准：总确认卡也不弹，卡数没有变", cards + 1, ui.asked.size());
    }

    // ===================== 某一步的结果不确定：停下来等人工 =====================

    @Test public void aRowWhoseStepEndsUncertainStopsTheBatchForAHuman_andAfterTheHumanResumesTheRestRunsOnce() throws Exception {
        site();
        use();
        save(leaveFlow("oa-leave"));
        // 第 1 行的月份格式不对：点了「查询」等不到回执——这一步的结果不确定，浏览器闩锁落下
        input("month,records\nbad,3\n2026-02,3\n2026-03,3\n");
        JsonObject started = start("oa-leave");
        JsonObject waiting = finished(started);
        assertEquals(waiting.toString(), BrowserBatchState.WAITING, waiting.get("status").getAsString());
        assertEquals(1, waiting.get("failed").getAsInt());
        assertEquals("后面的两行没有跑", 2, waiting.get("pending").getAsInt());
        assertTrue(waiting.get("note").getAsString(), waiting.get("note").getAsString().contains("要人工处理") && waiting.get("note").getAsString().contains("结果不确定")
                && waiting.get("note").getAsString().contains("停在输入表第 2 行之前") && waiting.get("note").getAsString().contains("resume=" + id(started)));
        assertEquals("只查了一次，没有重试", Arrays.asList("查询:bad"), fixtures.reports("flow"));
        JsonObject latch = parse(tool.execute(obj("action", "status")));
        assertEquals(latch.toString(), "waiting_user", latch.get("status").getAsString());

        // 人工核对：那一下没有生效（页面自己拦下了格式不对的月份）→ resume
        ToolResult resumed = tool.execute(obj("action", "resume", "userConfirmed", true, "resumeToken", latch.get("resumeToken").getAsString(),
                "selector", "#month", "resolution", "not_applied"));
        assertTrue(resumed.output, resumed.ok);
        JsonObject again = start("oa-leave", "resume", id(started));
        JsonObject done = finished(again);
        assertEquals(done.toString(), "completed", done.get("status").getAsString());
        assertEquals("没跑过的两行跑了；不确定的那一行没有重做", 2, done.get("completed").getAsInt());
        assertEquals(1, done.get("failed").getAsInt());
        assertEquals(0, done.get("pending").getAsInt());
        assertEquals(Arrays.asList("查询:bad", "查询:2026-02", "查询:2026-03"), fixtures.reports("flow"));
    }

    // ===================== 停在行中途、人工核对、续跑 =====================

    /**
     * {@link #leaveFlow} 加一个参数 delay：填进夹具页的「回执延迟」，点了「查询」要等这么久才出回执；
     * 点「查询」那一步等回执最多等 20 秒。用它把「一步做到一半」的窗口撑开：停下来正好落在这一步里
     */
    private static JsonObject slowFlow(String id) {
        return obj("id", id, "name", "请假记录导出", "site", "oa",
                "inputs", arr(obj("name", "month", "required", true, "description", "yyyy-MM"),
                        obj("name", "records", "required", true, "description", "这张表应当有几行（含表头），这张夹具表是 3"),
                        obj("name", "delay", "required", true, "description", "回执延迟（毫秒）")),
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "snap"),
                        obj("action", "type", "selector", "#month", "value", "${month}"),
                        obj("action", "type", "selector", "#delay", "value", "${delay}"),
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.查询}", "expectedVersion", "${after.snapshotVersion}",
                                "receiptSelector", "#status", "receiptText", "已查询 ${month}", "timeoutMs", 20000),
                        obj("action", "table_export", "selector", "#result", "outputPath", "${out}/leave-${month}.csv", "expectedRecords", "${records}")),
                "outputs", obj("file", "${out}/leave-${month}.csv"));
    }

    /**
     * 停在行中途（用户按停止的常态）：被打断的那一步结果不确定，浏览器落下暂停（BR6 的规矩，批量不替用户解除）——
     * 那一行按「中断」记；接着续跑，批次先停在等人工；人工核对、在会话里 resume 之后，没跑过的行各跑一次，中断的那一行不重做
     */
    @Test public void stoppingInTheMiddleOfARow_leavesThatRowAborted_andAfterTheHumanResumesTheRestRunsOnce() throws Exception {
        site();
        use();
        save(slowFlow("oa-leave"));
        // 第 3 行的回执要等 6 秒：等「查询」点出去了再要它停，停的一定是这一步做到一半的时候
        input("month,records,delay\n2026-01,3,0\n2026-02,3,0\n2026-03,3,6000\n2026-04,3,0\n2026-05,3,0\n2026-06,3,0\n");
        JsonObject started = start("oa-leave");
        String id = id(started);
        assertTrue("第 3 行的「查询」已经点出去了（回执还没出）",
                BrowserBatchRunnerTest.await(() -> fixtures.reports("flow").contains("查询:2026-03"), 60000));
        ToolResult asked = batch.execute(obj("action", "stop", "batchId", id));
        assertTrue(asked.output, asked.ok && asked.output.contains("浏览器会因此暂停"));
        JsonObject stopped = finished(started);
        assertEquals(stopped.toString(), "cancelled", stopped.get("status").getAsString());
        assertEquals("前两行做完", 2, stopped.get("completed").getAsInt());
        assertEquals("第 3 行做到一半：中断", 1, stopped.get("aborted").getAsInt());
        assertEquals("后三行没有跑", 3, stopped.get("pending").getAsInt());
        assertTrue(stopped.get("note").getAsString(),
                stopped.get("note").getAsString().contains("停在输入表第 3 行中途") && stopped.get("note").getAsString().contains("浏览器因此暂停了"));

        // 续跑：浏览器还暂停着，批次停在下一行之前等人工（不替用户 resume）
        JsonObject resumed = start("oa-leave", "resume", id);
        JsonObject waiting = finished(resumed);
        assertEquals(waiting.toString(), BrowserBatchState.WAITING, waiting.get("status").getAsString());
        assertEquals(2, waiting.get("completed").getAsInt());
        assertEquals(1, waiting.get("aborted").getAsInt());
        assertEquals(3, waiting.get("pending").getAsInt());
        assertTrue(waiting.get("note").getAsString(), waiting.get("note").getAsString().contains("停在输入表第 4 行之前")
                && waiting.get("note").getAsString().contains("结果不确定"));
        assertEquals("中断的那一行没有重做", Arrays.asList("查询:2026-01", "查询:2026-02", "查询:2026-03"), fixtures.reports("flow"));

        // 人工核对：页面上（延迟到了之后）是「已查询 2026-03」——那一下查询其实做了 → 在会话里 resume
        JsonObject latch = parse(tool.execute(obj("action", "status")));
        assertEquals(latch.toString(), "waiting_user", latch.get("status").getAsString());
        ToolResult human = tool.execute(obj("action", "resume", "userConfirmed", true, "resumeToken", latch.get("resumeToken").getAsString(),
                "selector", "#month", "resolution", "applied"));
        assertTrue(human.output, human.ok);
        JsonObject again = start("oa-leave", "resume", id);
        JsonObject done = finished(again);
        assertEquals(done.toString(), "completed", done.get("status").getAsString());
        assertEquals(5, done.get("completed").getAsInt());
        assertEquals(1, done.get("aborted").getAsInt());
        assertEquals(0, done.get("pending").getAsInt());
        assertEquals("每个月份只查了一次：做完的行没有重做，中断的那一行也没有",
                Arrays.asList("查询:2026-01", "查询:2026-02", "查询:2026-03", "查询:2026-04", "查询:2026-05", "查询:2026-06"), fixtures.reports("flow"));
        List<String[]> table = resultRows(done.get("resultFile").getAsString());
        assertEquals(Arrays.asList("month", "records", "delay", "状态", "原因", "失败截图", "输出:file"), Arrays.asList(table.get(0)));
        assertEquals(7, table.size());
        assertEquals("中断", table.get(3)[3]);
        assertTrue(table.get(3)[4], table.get(3)[4].contains("做到一半被中断"));
        for (int i : new int[] {1, 2, 4, 5, 6}) {
            assertEquals("第 " + i + " 行", "完成", table.get(i)[3]);
            assertTrue("输出文件真的在：" + table.get(i)[6], Files.isRegularFile(Paths.get(table.get(i)[6])));
        }
    }
}
