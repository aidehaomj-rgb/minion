package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 虚拟滚动采集在本机真实 Chrome 上，从生产入口 {@code BrowserAction action=paginate}（{@code virtualScroll=true}）进：
 * 夹具页 {@code virtual-list.html} 的 DOM 里永远只有 12 个行节点，滚动时回收复用它们（只改文字和 data-key）。
 * 断言按业务键只收唯一记录、回收的节点不串行、到下界才是 passed、开关关着时明确拒绝。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例（临时 profile），不碰用户自己的 Chrome；输出都写在临时目录里。
 * 没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserVirtualHarvestRealTest {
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

    private BrowserManager manager;
    private BrowserActionTool tool;
    private BrowserTool browser;
    private Path workspaceDir;

    @After public void close() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    /** 每个用例自己的一套工具和工作区；enabled = tools.json 的 browser.virtualScrollHarvest */
    private void open(String query, boolean enabled) throws Exception {
        workspaceDir = Files.createTempDirectory("minion-virtual-ws");
        BrowserConfig config = chrome.config();
        config.virtualScrollHarvest = enabled;
        manager = new BrowserManager(config);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        browser = new BrowserTool(manager);
        assertTrue(browser.execute(json("action", "open", "url", fixtures.url("/virtual-list.html" + query))).ok);
    }

    private ToolResult paginate(Object... pairs) {
        JsonObject args = json("action", "paginate", "virtualScroll", true, "selector", "#scroller", "rowSelector", "tr.row", "maxBatches", 60);
        for (int i = 0; i < pairs.length; i += 2) args.remove(String.valueOf(pairs[i]));
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            if (value instanceof Boolean) args.addProperty(String.valueOf(pairs[i]), (Boolean) value);
            else if (value instanceof Number) args.addProperty(String.valueOf(pairs[i]), (Number) value);
            else args.addProperty(String.valueOf(pairs[i]), String.valueOf(value));
        }
        return tool.execute(args);
    }

    private static String status(JsonObject report) { return report.get("status").getAsString(); }

    private static JsonObject result(ToolResult r) {
        assertTrue(r.output, r.output != null && r.output.trim().startsWith("{"));
        JsonObject report = new JsonParser().parse(r.output).getAsJsonObject();
        // 和翻页采集一个约定：只有 passed 算成功；partial / failed 带着完整结论回错误结果
        assertEquals("只有 passed 才算成功：" + (r.output.length() > 300 ? r.output.substring(0, 300) : r.output), "passed".equals(status(report)), r.ok);
        return report;
    }

    @Test public void collectsEachBusinessKeyOnceWhileNodesAreRecycled() throws Exception {
        open("?count=200", true);
        JsonObject report = result(paginate("keySelector", "td:first-child"));
        assertEquals("passed", report.get("status").getAsString());
        assertTrue(report.get("exhausted").getAsBoolean());
        assertEquals("business_key", report.get("identity").getAsString());
        assertEquals(200, report.get("uniqueRecords").getAsInt());
        assertEquals("R1000", report.get("firstKey").getAsString());
        assertEquals("R1199", report.get("lastKey").getAsString());
        assertEquals(0, report.get("changedRecords").getAsInt());
        assertEquals("asserted_range_observed", report.get("coverage").getAsString());
        assertTrue("12 个节点要采十几批才够 200 条", report.get("observedBatches").getAsInt() >= 15);
        java.util.Set<String> keys = new java.util.HashSet<String>();
        for (com.google.gson.JsonElement r : report.getAsJsonArray("records")) {
            JsonObject record = r.getAsJsonObject();
            keys.add(record.get("key").getAsString());
            assertTrue("回收的节点不能把别的行的文字算到这一行", record.get("text").getAsString().startsWith(record.get("key").getAsString()));
        }
        assertEquals(200, keys.size());
    }

    @Test public void theSwitchOffByDefaultRefusesInsteadOfFallingBackToClickingNext() throws Exception {
        open("?count=200", false);
        ToolResult r = paginate("keySelector", "td:first-child");
        assertFalse(r.ok);
        assertTrue(r.output, r.output.contains("virtualScrollHarvest"));
        assertTrue("没有动页面", r.noSideEffect);
    }

    @Test public void withoutABusinessKeyTheResultIsPartial() throws Exception {
        open("?count=200", true);
        JsonObject report = result(paginate());
        assertEquals("partial", report.get("status").getAsString());
        assertEquals("text_hash_identity", report.get("reason").getAsString());
        assertEquals(200, report.get("uniqueRecords").getAsInt());
        assertEquals("not_proven_complete", report.get("coverage").getAsString());
    }

    @Test public void rowsThatKeepChangingAreReportedNotSilentlyReRecorded() throws Exception {
        open("?count=200&mutate=1", true);
        JsonObject report = result(paginate("keySelector", "td:first-child"));
        int changed = report.get("changedRecords").getAsInt();
        assertTrue("相邻两批重叠的行第二次采到时文字变了：" + changed, changed >= 1);
        assertEquals(200, report.get("uniqueRecords").getAsInt());
        assertTrue(report.getAsJsonArray("changedKeys").size() >= 1);
        for (com.google.gson.JsonElement r : report.getAsJsonArray("records"))
            if ("R1007".equals(r.getAsJsonObject().get("key").getAsString()))
                // 留下的是第一次采到时的文字（第二批里它换了个写法，只计进 changedRecords，不悄悄改写这一条）
                assertTrue(r.getAsJsonObject().get("text").getAsString(), r.getAsJsonObject().get("text").getAsString().endsWith("名称7#1"));
    }

    @Test public void aListThatLoadsMoreAsYouScrollIsCollectedToTheEnd() throws Exception {
        open("?async=1&end=1", true);
        JsonObject report = result(paginate("keySelector", "td:first-child"));
        assertEquals("passed", report.get("status").getAsString());
        assertTrue(report.get("exhausted").getAsBoolean());
        assertEquals(200, report.get("uniqueRecords").getAsInt());
    }

    @Test public void aListThatKeepsLoadingIsPartialNotComplete() throws Exception {
        open("?stuck=1", true);
        JsonObject report = result(paginate("keySelector", "td:first-child", "maxBatches", 4));
        assertEquals("partial", report.get("status").getAsString());
        assertEquals("max_batches", report.get("reason").getAsString());
        assertFalse(report.get("exhausted").getAsBoolean());
        assertEquals(4, report.get("observedBatches").getAsInt());
        assertTrue(report.getAsJsonObject("checkpoint").get("nextAction").getAsString().contains("maxBatches"));
    }

    @Test public void aContainerThatIsNotTheScrollerIsNeverCalledComplete() throws Exception {
        open("?count=200", true);
        JsonObject report = result(paginate("selector", "#pool", "keySelector", "td:first-child"));
        assertEquals("partial", report.get("status").getAsString());
        assertEquals("container_not_scrollable", report.get("reason").getAsString());
        assertEquals("只收到 DOM 里挂着的那几行", 12, report.get("uniqueRecords").getAsInt());
    }

    @Test public void aContainerThatThePageMovesOnItsOwnIsNeverCalledComplete() throws Exception {
        open("?count=200&jump=1", true);
        JsonObject report = result(paginate("keySelector", "td:first-child"));
        assertEquals("partial", status(report));
        assertEquals("container_moved", report.get("reason").getAsString());
        assertFalse(report.get("exhausted").getAsBoolean());
        assertTrue("跳过去的行不在结论里", report.get("uniqueRecords").getAsInt() < 200);
    }

    @Test public void expectedRecordsIsCheckedAgainstWhatWasCollected() throws Exception {
        open("?count=200", true);
        JsonObject report = result(paginate("keySelector", "td:first-child", "expectedRecords", 150));
        assertEquals("failed", report.get("status").getAsString());
        assertEquals("record_count_mismatch", report.get("reason").getAsString());
        assertEquals(200, report.get("uniqueRecords").getAsInt());
    }

    @Test public void csvHoldsOnlyTheVerifiedUniqueRecords() throws Exception {
        open("?count=200", true);
        JsonObject report = result(paginate("keySelector", "td:first-child", "format", "csv", "outputPath", "out/virtual.csv"));
        JsonObject csv = report.getAsJsonObject("csv");
        assertTrue(csv.get("written").getAsBoolean());
        assertEquals(200, csv.get("rows").getAsInt());
        List<String> lines = Files.readAllLines(workspaceDir.resolve("out/virtual.csv"), StandardCharsets.UTF_8);
        assertEquals(201, lines.size());
        assertTrue(lines.get(0), lines.get(0).contains("工号") && lines.get(0).contains("姓名") && !lines.get(0).contains("R1000"));
        assertTrue(lines.get(1), lines.get(1).startsWith("R1000") || lines.get(1).startsWith("\"R1000\""));
        assertTrue(Files.isRegularFile(workspaceDir.resolve("out/virtual.json")));
    }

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
}
