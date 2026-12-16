package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 可复用流程在本机真实 Chrome 上（内网浏览器方案 BR16）：存进去的流程 flow_run 一步步跑——参数、关联站点的档案、前面步骤的结果
 * 代进每一步；一步做不了就停在那一步，报告里带失败的那一步、原因和截图，后面的不做、不重试；流程里的危险点击每次跑都要用户在确认卡上点头；
 * 人工接管之后流程同样停；每一步在审计里留一行、在运行面板上留一步。
 *
 * <p>只访问本机回环（夹具页 {@code flow-form.html}）；Chrome 是 {@link RealChrome} 起的无头实例；档案 / 流程 / 审计 / 输出都在各用例自己的临时目录里
 * （不碰 {@code <程序目录>/.minion}）。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserFlowRealTest {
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
    private Path auditFile;
    private BrowserTabHandle handle;
    private BrowserActionTool tool;
    private BrowserTool browser;
    private BrowserSiteStore sites;
    private BrowserFlowStore store;
    private Path workspaceDir;

    @Before public void setUp() throws Exception {
        workspaceDir = Files.createTempDirectory("minion-flow-ws");
        sites = new BrowserSiteStore(tmp.getRoot().toPath().resolve("sites"));
        store = new BrowserFlowStore(tmp.getRoot().toPath().resolve("flows"), sites);
        fixtures.clearReports();
    }

    @After public void tearDown() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    /** 照 BrowserPlugin.createTools 的装配来：几个工具共用一个页签句柄，BrowserAction 上绑着它们；危险清单是「删除」；审计指到自己的临时目录 */
    private void use(ConfirmUi confirmUi) {
        if (manager != null) manager.shutdown();
        manager = chrome.manager("", "", "删除");
        manager.setSites(sites);
        manager.setFlows(store);
        auditFile = tmp.getRoot().toPath().resolve("audit").resolve("audit.jsonl");
        manager.bindAudit(new BrowserAudit(auditFile));
        handle = new BrowserTabHandle();
        Workspace workspace = new Workspace(workspaceDir.toString());
        browser = new BrowserTool(manager, handle);
        tool = new BrowserActionTool(manager, workspace, handle, new ConfirmGate(Config.load(tmp.getRoot().toPath()), confirmUi).forSession("sess-flow"));
        tool.bindFlowTools(browser, new BrowserScreenshotTool(manager, workspace, null, null, null, handle), new BrowserDebugTool(manager, handle));
    }

    /** 确认卡的替身：记下问过什么，以及被问到的那一刻运行面板上「正在跑」的是哪一步 */
    private final class WatchingUi extends FakeConfirmUi {
        final List<String> inFlightWhenAsked = new ArrayList<String>();
        WatchingUi(ConfirmUi.Decision decision) { super(decision); }
        @Override public Decision ask(String message) {
            BrowserTabHandle.Step step = handle.inFlight();
            inFlightWhenAsked.add(step == null ? "none" : step.label());
            return super.ask(message);
        }
    }

    /** 这个夹具服务器的站点档案：入口就是表单页，常用路径里记了它 */
    private BrowserSite site() throws Exception {
        BrowserSite s = BrowserSite.of("oa", "办公OA", "http://127.0.0.1:" + fixtures.port());
        s.entryUrl = fixtures.url("/flow-form.html");
        s.paths.put("请假查询", "/flow-form.html");
        sites.save(s);
        return s;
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

    /** 存一份流程（用户在确认卡上同意） */
    private void save(JsonObject flow) {
        ToolResult saved = tool.execute(obj("action", "flow_save", "userConfirmed", true, "flow", flow));
        assertTrue(saved.output, saved.ok);
    }

    private JsonObject run(String id, JsonObject inputs) {
        return parse(tool.execute(obj("action", "flow_run", "flowId", id, "inputs", inputs)));
    }

    private static JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private String statusText() {
        return parse(tool.execute(obj("action", "status", "selector", "#status"))).getAsJsonObject("page").get("text").getAsString();
    }

    private List<String> stepLabels() {
        List<String> out = new ArrayList<String>();
        for (String step : handle.recentSteps()) out.add(step.replaceAll(" [0-9.]+s$", ""));
        return out;
    }

    /** 审计里的每一行：「工具.动作 ok / ✗」 */
    private List<String> auditLines() throws IOException {
        List<String> out = new ArrayList<String>();
        for (String line : new BrowserAudit(auditFile).tail(200)) {
            JsonObject one = new JsonParser().parseString(line).getAsJsonObject();
            out.add(one.get("tool").getAsString() + "." + one.get("action").getAsString() + (one.get("ok").getAsBoolean() ? " ok" : " ✗"));
        }
        return out;
    }

    /** 打开表单 → 快照 → 填月份 → 再快照 → 点「查询」（引用和版本取自第二次快照）→ 导出表 */
    private static JsonObject leaveFlow(String id) {
        return obj("id", id, "name", "请假记录导出", "site", "oa",
                "inputs", arr(obj("name", "month", "required", true, "description", "yyyy-MM")),
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "snap"),
                        obj("action", "type", "selector", "#month", "value", "${month}"),
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.查询}", "expectedVersion", "${after.snapshotVersion}",
                                "receiptSelector", "#status", "receiptText", "已查询 ${month}", "timeoutMs", 3000),
                        obj("action", "table_export", "selector", "#result", "outputPath", "${out}/leave-${month}.csv", "expectedRecords", 3)),
                "outputs", obj("file", "${out}/leave-${month}.csv"));
    }

    private static JsonObject month(String value) { return obj("month", value); }

    private static Path pathOf(JsonObject report, String key) { return java.nio.file.Paths.get(report.get(key).getAsString()); }

    // ===================== 跑通 =====================

    @Test public void aSavedFlowRunsStepByStepWithInputsEarlierResultsAndTheSiteFilledIn() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(leaveFlow("oa-leave"));

        JsonObject report = run("oa-leave", month("2026-11"));
        assertEquals(report.toString(), "completed", report.get("status").getAsString());
        assertEquals("oa-leave", report.get("flow").getAsString());
        assertEquals("请假记录导出", report.get("name").getAsString());
        assertEquals("oa", report.get("site").getAsString());
        assertEquals("跑完的步数", 6, report.get("step").getAsInt());
        JsonArray steps = report.getAsJsonArray("steps");
        assertEquals(6, steps.size());
        String[][] expected = {{"Browser", "open"}, {"BrowserAction", "ax_snapshot"}, {"BrowserAction", "type"}, {"BrowserAction", "ax_snapshot"},
                {"BrowserAction", "click"}, {"BrowserAction", "table_export"}};
        for (int i = 0; i < expected.length; i++) {
            JsonObject one = steps.get(i).getAsJsonObject();
            assertEquals(one.toString(), expected[i][0], one.get("tool").getAsString());
            assertEquals(one.toString(), expected[i][1], one.get("action").getAsString());
            assertEquals(one.toString(), i + 1, one.get("index").getAsInt());
            assertTrue(one.toString(), one.get("ok").getAsBoolean());
            assertTrue("记了用时", one.get("ms").getAsLong() >= 0);
        }
        assertEquals("snap", steps.get(1).getAsJsonObject().get("name").getAsString());
        assertEquals("after", steps.get(3).getAsJsonObject().get("name").getAsString());
        assertFalse("导航那一步没有 name", steps.get(0).getAsJsonObject().has("name"));

        assertTrue("报告里带这一轮的输出目录：" + report, report.has("out"));
        Path out = pathOf(report, "out");
        assertEquals(workspaceDir.resolve("browser-flows").resolve(out.getFileName().toString()), out);
        assertTrue("输出目录按「流程id-时间」建在工作区下（同一秒里再跑会带序号）", out.getFileName().toString().matches("oa-leave-\\d{8}-\\d{6}(-\\d+)?"));
        assertEquals("outputs 里的 ${out} / ${month} 都换掉了", out.resolve("leave-2026-11.csv"),
                java.nio.file.Paths.get(report.getAsJsonObject("outputs").get("file").getAsString()));
        String csv = new String(Files.readAllBytes(out.resolve("leave-2026-11.csv")), StandardCharsets.UTF_8);
        assertTrue(csv, csv.contains("张三") && csv.contains("2026-11-03") && csv.contains("李四") && csv.contains("2026-11-05"));
        assertEquals("页面上是填进去的那个月", "已查询 2026-11", statusText());
        assertEquals("点了一次、只点了一次（不重试）", Arrays.asList("查询:2026-11"), fixtures.reports("flow"));
        assertFalse("没有失败截图", report.has("screenshot") || report.has("screenshotProblem"));
        assertTrue(report.get("elapsedMs").getAsLong() > 0);

        // 再跑一遍、换一个月份：另一份输出目录，页面照着新参数走
        JsonObject again = run("oa-leave", month("2026-12"));
        assertEquals(again.toString(), "completed", again.get("status").getAsString());
        Path out2 = pathOf(again, "out");
        assertFalse("每跑一遍一个输出目录", out2.equals(out));
        assertTrue(Files.isRegularFile(out2.resolve("leave-2026-12.csv")));
        assertEquals("已查询 2026-12", statusText());
        assertEquals(Arrays.asList("查询:2026-11", "查询:2026-12"), fixtures.reports("flow"));
        assertTrue("第一遍的输出还在", Files.isRegularFile(out.resolve("leave-2026-11.csv")));
    }

    /**
     * 回执已经满足时那一步不点（动作那一头的 already_satisfied）：流程接着往下走，但报告里标明这一步其实没有执行——
     * 重跑一个不重载页面的流程，不会把同一个提交再做一遍
     */
    @Test public void aClickWhoseReceiptAlreadyHoldsIsNotRepeatedAndTheReportSaysSo() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(leaveFlow("oa-leave"));
        JsonObject first = run("oa-leave", month("2026-11"));
        assertEquals(first.toString(), "completed", first.get("status").getAsString());
        save(obj("id", "oa-recheck", "name", "再查一次（不重载页面）", "site", "oa",
                "steps", arr(
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.查询}", "expectedVersion", "${after.snapshotVersion}",
                                "receiptSelector", "#status", "receiptText", "已查询 2026-11", "timeoutMs", 3000))));
        JsonObject again = run("oa-recheck", new JsonObject());
        assertEquals(again.toString(), "completed", again.get("status").getAsString());
        JsonArray steps = again.getAsJsonArray("steps");
        assertEquals(2, steps.size());
        assertTrue(again.toString(), steps.get(1).getAsJsonObject().has("alreadySatisfied") && steps.get(1).getAsJsonObject().get("alreadySatisfied").getAsBoolean());
        assertTrue(steps.get(1).getAsJsonObject().get("ok").getAsBoolean());
        assertFalse("别的步骤不带这个标记", steps.get(0).getAsJsonObject().has("alreadySatisfied"));
        assertEquals("查询只做过一次", Arrays.asList("查询:2026-11"), fixtures.reports("flow"));
        List<String> dirs = new ArrayList<String>();
        for (Path p : Files.newDirectoryStream(workspaceDir.resolve("browser-flows"))) dirs.add(p.getFileName().toString());
        assertEquals("没用 ${out}、也没失败的流程不建输出目录（只有第一个流程的那一个）",
                Arrays.asList(pathOf(first, "out").getFileName().toString()), dirs);
    }

    @Test public void aStepThatCannotBeDoneStopsTheFlowThereWithAReportAndAScreenshot() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(obj("id", "oa-broken", "name", "第二步做不了", "site", "oa",
                "inputs", arr(obj("name", "month", "required", true, "description", "yyyy-MM")),
                "steps", arr(
                        obj("action", "open", "url", "${site.origin}${site.paths.请假查询}"),
                        obj("action", "type", "selector", "#no-such-box", "value", "${month}", "timeoutMs", 600),
                        obj("action", "status"))));

        JsonObject report = run("oa-broken", month("2026-11"));
        assertEquals(report.toString(), "failed", report.get("status").getAsString());
        assertEquals("停在第 2 步", 2, report.get("step").getAsInt());
        JsonArray steps = report.getAsJsonArray("steps");
        assertEquals("后面的步骤没有做", 2, steps.size());
        assertTrue(steps.get(0).getAsJsonObject().get("ok").getAsBoolean());
        assertFalse(steps.get(1).getAsJsonObject().get("ok").getAsBoolean());
        assertEquals("type", report.getAsJsonObject("failedStep").get("action").getAsString());
        assertEquals("#no-such-box", report.getAsJsonObject("failedStep").get("selector").getAsString());
        assertTrue("原因照工具报的原样带回来：" + report.get("error").getAsString(), report.get("error").getAsString().contains("超时"));
        assertFalse("没跑完就没有 outputs", report.has("outputs"));
        assertTrue("失败处截了图：" + report, report.has("screenshot") && !report.has("screenshotProblem"));
        Path shot = pathOf(report, "screenshot");
        assertTrue("失败处的截图：" + shot, Files.isRegularFile(shot));
        assertEquals("失败-第2步-type.png", shot.getFileName().toString());
        assertTrue(shot.toString(), shot.getParent().getFileName().toString().matches("oa-broken-\\d{8}-\\d{6}(-\\d+)?")
                && shot.getParent().getParent().equals(workspaceDir.resolve("browser-flows")));
        assertTrue("截图是真图（PNG 的文件头）", Files.size(shot) > 100);
        assertEquals("页面没被点过", "未查询", statusText());
        assertTrue("查询按钮一次都没点", fixtures.reports("flow").isEmpty());
    }

    @Test public void aDangerousClickInsideAFlowStillNeedsTheUsersApprovalOnEveryRun() throws Exception {
        site();
        JsonObject flow = obj("id", "oa-delete", "name", "删除全部", "site", "oa",
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.删除全部}", "expectedVersion", "${after.snapshotVersion}", "userConfirmed", true,
                                "receiptSelector", "#status", "receiptText", "点了删除", "timeoutMs", 3000),
                        obj("action", "status")));
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(flow);

        // 用户不同意：停在那一步，页面没动
        WatchingUi rejecting = new WatchingUi(ConfirmUi.Decision.REJECT);
        use(rejecting);
        JsonObject refused = run("oa-delete", new JsonObject());
        assertEquals(refused.toString(), "failed", refused.get("status").getAsString());
        assertEquals(3, refused.get("step").getAsInt());
        assertEquals("后面的 status 没有做", 3, refused.getAsJsonArray("steps").size());
        String error = refused.get("error").getAsString();
        assertTrue(error, error.contains("危险动作被拒绝") && error.contains("删除全部"));
        assertEquals("弹了一张卡", 1, rejecting.asked.size());
        assertTrue(rejecting.asked.get(0), rejecting.asked.get(0).contains("删除全部"));
        assertEquals("问用户的那一刻，运行面板上正在跑的是流程里的这一步", Arrays.asList("flow_run > click"), rejecting.inFlightWhenAsked);
        assertEquals("未查询", statusText());
        assertTrue(fixtures.reports("flow").isEmpty());

        // 用户同意：这一步做了，后面的一步接着做；再跑一遍会再问一次（不是存的时候同意过就永远同意）
        WatchingUi approving = new WatchingUi(ConfirmUi.Decision.APPROVE);
        use(approving);
        JsonObject done = run("oa-delete", new JsonObject());
        assertEquals(done.toString(), "completed", done.get("status").getAsString());
        assertEquals(4, done.getAsJsonArray("steps").size());
        assertEquals(1, approving.asked.size());
        assertEquals("点了删除", statusText());
        assertEquals(Arrays.asList("删除"), fixtures.reports("flow"));
    }

    /** 步骤里没写 userConfirmed 的危险点击：流程里也一样不执行，告诉模型要先说明、取得同意 */
    @Test public void aDangerousStepWithoutUserConfirmedStopsWithAnExplanationAndNoCard() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(obj("id", "oa-unconfirmed", "name", "没带确认的危险点击", "site", "oa",
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.删除全部}", "expectedVersion", "${after.snapshotVersion}",
                                "receiptSelector", "#status", "receiptText", "点了删除", "timeoutMs", 3000))));
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.APPROVE);
        use(ui);
        JsonObject report = run("oa-unconfirmed", new JsonObject());
        assertEquals(report.toString(), "failed", report.get("status").getAsString());
        assertEquals(3, report.get("step").getAsInt());
        String error = report.get("error").getAsString();
        assertTrue(error, error.contains("危险动作未执行") && error.contains("userConfirmed=true"));
        assertTrue("没带 userConfirmed 就不弹卡", ui.asked.isEmpty());
        assertEquals("未查询", statusText());
        assertTrue(fixtures.reports("flow").isEmpty());
    }

    /** 用户接管（人工暂停）之后：流程的第一步页面动作就被闩锁挡下，流程停在那里，后面的不做 */
    @Test public void aPausedSessionStopsAFlowAtItsFirstPageStep() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        assertTrue(browser.execute(obj("action", "open", "url", fixtures.url("/flow-form.html"))).ok);
        assertTrue(tool.execute(obj("action", "manual_takeover", "value", "用户要自己操作")).ok);
        save(obj("id", "oa-paused", "name", "暂停之后跑", "site", "oa",
                "steps", arr(
                        obj("action", "type", "selector", "#month", "value", "2026-11"),
                        obj("action", "status"))));

        JsonObject report = run("oa-paused", new JsonObject());
        assertEquals(report.toString(), "failed", report.get("status").getAsString());
        assertEquals("停在第一步", 1, report.get("step").getAsInt());
        assertEquals("后面的步骤没有做", 1, report.getAsJsonArray("steps").size());
        String error = report.get("error").getAsString();
        assertTrue(error, error.contains("waiting_user: 用户要自己操作") && error.contains("禁止自动重放"));
        ToolResult stillPaused = tool.execute(obj("action", "type", "selector", "#month", "value", "2026-12"));
        assertFalse("流程没有把暂停解开：模型得先找用户 resume", stillPaused.ok);
        assertTrue(stillPaused.output, stillPaused.output.contains("waiting_user"));
    }

    /**
     * 存的时候查不出来的问题——变量都定义了、写法也对，可跑到那一步才发现快照里没有这个节点：停在那一步，报告里说是哪一步、哪个变量，
     * 模型据此改流程（/flow edit）再存，不用从头盲跑
     */
    @Test public void aReferenceThatIsNotInTheSnapshotStopsTheFlowAtThatStep() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(obj("id", "oa-noref", "name", "引用对不上", "site", "oa",
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("action", "ax_snapshot", "name", "after"),
                        obj("action", "click", "ref", "${after.ref.button.不存在的按钮}", "expectedVersion", "${after.snapshotVersion}",
                                "receiptSelector", "#status", "receiptText", "x", "timeoutMs", 3000),
                        obj("action", "status"))));
        JsonObject report = run("oa-noref", new JsonObject());
        assertEquals(report.toString(), "failed", report.get("status").getAsString());
        assertEquals("停在第 3 步（变量是在这一步代入的）", 3, report.get("step").getAsInt());
        assertEquals(3, report.getAsJsonArray("steps").size());
        assertEquals("click", report.getAsJsonObject("failedStep").get("action").getAsString());
        assertTrue(report.get("error").getAsString(),
                report.get("error").getAsString().contains("第 3 步里的 ${after.ref.button.不存在的按钮}") && report.get("error").getAsString().contains("快照里没有角色是「button」、名字是「不存在的按钮」的节点"));
        assertTrue(report.toString(), report.has("screenshot") && !report.has("screenshotProblem"));
        assertEquals("页面没被点过", "未查询", statusText());
    }

    @Test public void everyStepLeavesItsOwnLineInTheAuditAndItsOwnMarkerInTheRuntimePanel() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(leaveFlow("oa-leave"));
        JsonObject report = run("oa-leave", month("2026-11"));
        assertEquals(report.toString(), "completed", report.get("status").getAsString());
        assertEquals("审计：里面每一步各一行，最后是 flow_run 自己（外面这次调用最后才结束；最前面是存的那次）",
                Arrays.asList("BrowserAction.flow_save ok", "Browser.open ok",
                        "BrowserAction.ax_snapshot ok", "BrowserAction.type ok", "BrowserAction.ax_snapshot ok", "BrowserAction.click ok",
                        "BrowserAction.table_export ok", "BrowserAction.flow_run ok"), auditLines());
        assertEquals("运行面板：每一步一行（带「flow_run >」），最后是 flow_run 自己",
                Arrays.asList("flow_save ✓", "flow_run > open ✓", "flow_run > ax_snapshot ✓", "flow_run > type ✓",
                        "flow_run > ax_snapshot ✓", "flow_run > click ✓", "flow_run > table_export ✓", "flow_run ✓"), stepLabels());
        assertNull("跑完就没有正在跑的了", handle.inFlight());
    }

    @Test public void screenshotAndDebugStepsCallTheSameTools() throws Exception {
        site();
        use(new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        save(obj("id", "oa-shots", "name", "截图和调试", "site", "oa",
                "steps", arr(
                        obj("action", "open", "url", "${site.entryUrl}"),
                        obj("tool", "BrowserScreenshot", "path", "${out}/表单.png"),
                        obj("tool", "BrowserDebug", "action", "page", "name", "info"),
                        obj("tool", "BrowserDebug", "action", "console", "count", 5)),
                "outputs", obj("截图", "${out}/表单.png", "页面信息", "${info.result}")));
        JsonObject report = run("oa-shots", new JsonObject());
        assertEquals(report.toString(), "completed", report.get("status").getAsString());
        JsonArray steps = report.getAsJsonArray("steps");
        assertEquals(4, steps.size());
        assertEquals("screenshot", steps.get(1).getAsJsonObject().get("action").getAsString());
        assertEquals("page", steps.get(2).getAsJsonObject().get("action").getAsString());
        assertEquals("console", steps.get(3).getAsJsonObject().get("action").getAsString());
        assertTrue(report.toString(), report.has("out"));
        Path out = pathOf(report, "out");
        assertTrue("截图存在输出目录里", Files.isRegularFile(out.resolve("表单.png")));
        JsonObject outputs = report.getAsJsonObject("outputs");
        assertEquals("outputs 里的 ${out} 换成了输出目录", out.resolve("表单.png"), java.nio.file.Paths.get(outputs.get("截图").getAsString()));
        assertTrue("调试那一步的结果能当变量用（page 那一步回的是一段文字，包在 result 里）：" + outputs.get("页面信息").getAsString(),
                outputs.get("页面信息").getAsString().contains(fixtures.url("/flow-form.html")));
    }
}
