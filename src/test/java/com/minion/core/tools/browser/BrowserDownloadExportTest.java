package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 下载与导出在本机真实 Chrome 上（内网浏览器方案 BR7）：{@code download.html}（带 download 属性的链接）上的下载从开始等到完成，
 * {@code table-pagination.html}（三页、点「下一页」在页面里重新渲染）合并成一份 CSV。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserDownloadExportTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path root;
    /** 每个用例自己的工作区（下载的文件、导出的 CSV 都落在里面） */
    private Path workspaceDir;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        root = Files.createTempDirectory("minion-dl-ws");
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (root != null) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }

    @Before public void tools() throws Exception {
        workspaceDir = Files.createTempDirectory(root, "ws");
        manager = chrome.manager();
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
    }

    /** 每个用例自己的管理器：用完只断开自己的调试连接（页签留给 Chrome，进程在类结束时统一结束） */
    @After public void closeManager() { if (manager != null) manager.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private void open(String path) {
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url(path)));
        assertTrue(opened.output, opened.ok);
    }

    private JsonObject ok(String... pairs) {
        ToolResult r = tool.execute(json(pairs));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    private String error(String... pairs) {
        ToolResult r = tool.execute(json(pairs));
        assertFalse(r.output, r.ok);
        return r.output;
    }

    private static String text(JsonObject o, String k) {
        assertTrue("结果里没有 " + k + ": " + o, o.has(k) && !o.get(k).isJsonNull());
        return o.get(k).getAsString();
    }

    /** 树里某个「角色 + 名字」的引用 */
    private static String ref(JsonObject snapshot, String role, String name) {
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(2).equals(role) && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有 " + role + " \"" + name + "\": " + snapshot.get("tree").getAsString());
        return "";
    }

    /** 原生点击一个下载链接（回执是 #status 变成的那句话） */
    private ToolResult clickLink(String name, String receiptText) {
        JsonObject snapshot = parse(tool.execute(json("action", "ax_snapshot")));
        return tool.execute(json("action", "click", "ref", "@" + ref(snapshot, "link", name), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#status", "receiptText", receiptText));
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = BrowserFixtureServer.class.getClassLoader().getResourceAsStream("browser-fixtures/" + name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }

    // ===================== 下载 =====================

    @Test public void aDownloadIsWaitedForVerifiedAndReportedWithItsHash() throws Exception {
        open("/download.html");
        assertTrue(tool.execute(json("action", "download_setup")).ok);          // 不带 path：工作区下的 browser-downloads
        Path dir = workspaceDir.resolve("browser-downloads");
        assertTrue(Files.isDirectory(dir));
        String tooEarly = error("action", "download_wait", "timeoutMs", "300");   // 还没有下载开始
        assertTrue(tooEarly, tooEarly.contains("unknown") && tooEarly.contains("超时"));
        ToolResult clicked = clickLink("下载报表", "开始下载报表");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = ok("action", "download_wait", "timeoutMs", "15000");
        assertEquals("passed", text(out, "status"));
        Path file = dir.resolve("report.csv");
        byte[] expected = fixture("report.csv"), actual = Files.readAllBytes(file);
        assertArrayEquals("下载下来的就是夹具服务器发的那份", expected, actual);
        JsonObject receipt = out.getAsJsonObject("file");
        assertEquals("浏览器报的和文件对得上", actual.length, receipt.get("size").getAsLong());
        assertEquals(ArtifactVerifier.sha256(file), text(receipt, "sha256"));
        assertFalse("结果里是路径和摘要，不带文件内容", out.toString().contains("张三"));
        assertEquals("guid 是浏览器给的那个", out.get("guid").getAsString(), text(out.getAsJsonObject("download"), "guid"));
    }

    @Test public void downloadWaitTakesTheChosenDirectoryAndAGivenGuid() throws Exception {
        open("/download.html");
        assertTrue(tool.execute(json("action", "download_setup", "path", "exports/今天")).ok);
        ToolResult clicked = clickLink("下载说明", "开始下载说明");
        assertTrue(clicked.output, clicked.ok);
        JsonElement listed = parse(tool.execute(json("action", "download_status", "path", "exports/今天"))).get("downloads");
        // 本机 Chrome 159 对同一次下载报了两次 downloadWillBegin（guid 相同）：清单里是两条，下载只有一次
        java.util.Set<String> guids = new java.util.HashSet<String>();
        for (JsonElement e : listed.getAsJsonArray()) { guids.add(e.getAsJsonObject().get("guid").getAsString()); assertEquals("notes.txt", e.getAsJsonObject().get("suggestedFilename").getAsString()); }
        assertEquals(listed.toString(), 1, guids.size());
        String guid = guids.iterator().next();
        JsonObject out = ok("action", "download_wait", "guid", guid, "path", "exports/今天");
        assertEquals("passed", text(out, "status"));
        assertArrayEquals(fixture("notes.txt"), Files.readAllBytes(workspaceDir.resolve("exports/今天/notes.txt")));
        String unknown = error("action", "download_wait", "guid", "不是这个下载", "path", "exports/今天", "timeoutMs", "300");
        assertTrue(unknown, unknown.contains("unknown") && unknown.contains("超时"));
    }

    @Test public void downloadWaitNeedsAConfiguredDirectoryInsideTheWorkspace() {
        assertTrue(error("action", "download_wait").contains("请先配置受控下载目录"));
        String outside = error("action", "download_setup", "path", "../outside-downloads");
        assertFalse(outside.isEmpty());
        assertTrue(outside, outside.contains("outside-downloads"));
        assertTrue(error("action", "download_wait", "path", "elsewhere/downloads").contains("请先配置受控下载目录"));
    }

    /** 内网浏览器方案 BR11：tools.json 的 browser.downloadDir（会话上设的）配了之后，不带 path 的下载动作都用它；调用时带的 path 仍然优先；空白 = 默认目录 */
    @Test public void theConfiguredDownloadDirIsUsedWhenACallHasNoPath() throws Exception {
        open("/download.html");
        manager.session().setDefaultDownloadDir(" downloads/oa ");
        assertEquals("downloads/oa", manager.session().defaultDownloadDir());
        assertTrue(tool.execute(json("action", "download_setup")).ok);          // 不带 path：用配置的目录
        assertTrue(Files.isDirectory(workspaceDir.resolve("downloads/oa")));
        assertFalse("默认目录没有被建出来", Files.exists(workspaceDir.resolve("browser-downloads")));
        ToolResult clicked = clickLink("下载报表", "开始下载报表");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = ok("action", "download_wait", "timeoutMs", "15000");
        assertEquals("passed", text(out, "status"));
        assertArrayEquals(fixture("report.csv"), Files.readAllBytes(workspaceDir.resolve("downloads/oa/report.csv")));
        // 调用时带的 path 仍然优先于配置：配成别的目录之后，不带 path 的等待解析到的是配置里的目录，和这次 setup 的对不上，被拒
        assertTrue(tool.execute(json("action", "download_setup", "path", "exports")).ok);
        String other = error("action", "download_wait", "timeoutMs", "300");
        assertTrue(other, other.contains("和 download_setup 配置的不一样"));
        // 空白 = 默认
        manager.session().setDefaultDownloadDir("  ");
        assertEquals("browser-downloads", manager.session().defaultDownloadDir());
        manager.session().setDefaultDownloadDir(null);
        assertEquals("browser-downloads", manager.session().defaultDownloadDir());
    }

    // ===================== 分页导出 CSV =====================

    /** 三页表格按主键（第一列）合并成一份 CSV，期望 3 页 5 条 */
    private JsonObject paginate(String output) {
        return parse(tool.execute(json("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "format", "csv", "outputPath", output, "pages", "5", "expectedPages", "3", "expectedRecords", "5")));
    }

    private static String read(Path file) throws IOException {
        assertTrue("没有生成 " + file, Files.isRegularFile(file));
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void paginatedRowsAreMergedIntoOneCsvWithAlignedColumns() throws Exception {
        open("/table-pagination.html");
        Path csv = workspaceDir.resolve("out/人员.csv"), evidence = workspaceDir.resolve("out/人员.json");
        JsonObject out = paginate("out/人员.csv");
        assertEquals("passed", text(out, "status"));
        assertEquals(5, out.get("uniqueRecords").getAsInt());
        String text = read(csv);
        assertTrue(text, text.contains("﻿\"工号\",\"姓名\",\"部门\",\"备注\"\r\n"));
        assertTrue(text, text.contains("\"1001\",\"张三\",\"财务部\",\"\"\r\n"));
        assertTrue(text, text.contains("\"1003\",\"王五\",\"'=SUM(1+1)\",\"\"\r\n"));
        assertTrue(text, text.contains("\"1004\",\"赵六\",\"人力资源部\",\"新入职\"\r\n"));
        assertEquals("表头加 5 行，重复的没有", 6, text.trim().split("\r\n").length);
        JsonObject merged = out.getAsJsonObject("csv");
        assertEquals("5", merged.get("rows").getAsString());
        assertEquals(ArtifactVerifier.sha256(csv), text(merged, "sha256"));
        assertTrue("原来的 JSON 证据还在", Files.isRegularFile(evidence));
        assertTrue(new String(Files.readAllBytes(evidence), StandardCharsets.UTF_8).contains("\"duplicateKeys\":[]"));
    }

    @Test public void aRowThatShowsUpOnTwoPagesStopsTheRunIsReportedAndIsNotDuplicated() throws Exception {
        open("/table-pagination.html?dup=1");
        Path csv = workspaceDir.resolve("out/人员.csv");
        String failed = error("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "format", "csv", "outputPath", "out/人员.csv", "pages", "5", "expectedPages", "3", "expectedRecords", "5");
        JsonObject out = new JsonParser().parseString(failed).getAsJsonObject();
        assertEquals("failed", text(out, "status"));
        assertEquals("duplicate_record", text(out, "reason"));
        assertTrue(failed, failed.contains("\"duplicateKeys\":[\"1001\"]"));
        String text = read(csv);
        // 原来的规矩没变：碰到重复的主键就停，后面的页不再抓（第 3 页没要）；已经收下来的、不重复的 3 行照常给了 CSV
        assertEquals("表头加不重复的 3 行", 4, text.trim().split("\r\n").length);
        assertEquals(1, text.split("1001", -1).length - 1);
        assertEquals(2, out.get("observedPages").getAsInt());
    }

    @Test public void aCsvIsNeverOverwritten() throws Exception {
        open("/table-pagination.html");
        Path csv = workspaceDir.resolve("out/人员.csv");
        assertEquals("passed", text(paginate("out/人员.csv"), "status"));
        String again = error("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "format", "csv", "outputPath", "out/人员.csv", "pages", "5");
        assertTrue(again, again.contains("已存在"));
        assertTrue(error("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child", "nextSelector", "#next",
                "pageSelector", "#page", "format", "csv", "pages", "5").contains("outputPath"));
        assertTrue("不是 .csv 就不导", error("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "format", "csv", "outputPath", "out/人员.txt", "pages", "5").contains(".csv"));
        // JSON 证据还在、CSV 删掉了：再跑一次要在翻页之前就拒绝（不动页面），不是翻完三页才发现
        assertTrue(Files.deleteIfExists(csv));
        open("/table-pagination.html");
        String evidenceThere = error("action", "paginate", "selector", "#tbl", "rowSelector", "tbody tr", "keySelector", "td:first-child",
                "nextSelector", "#next", "pageSelector", "#page", "format", "csv", "outputPath", "out/人员.csv", "pages", "5");
        assertTrue(evidenceThere, evidenceThere.contains("已存在"));
        assertFalse("没有再写 CSV", Files.exists(csv));
        assertEquals("翻页之前就拒绝了：还停在第 1 页", "1", parse(tool.execute(json("action", "status", "selector", "#page"))).getAsJsonObject("page").get("text").getAsString());
    }
}
