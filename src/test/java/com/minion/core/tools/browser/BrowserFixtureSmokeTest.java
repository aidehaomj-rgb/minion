package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 夹具页在本机真实 Chrome 上跑通（内网浏览器方案 BR2）：{@link BrowserFixtureServer} 发页面，{@link RealChrome} 起一个无头的
 * 本机 Chrome，走的是正式工具（Browser / BrowserAction）和正式的 CDP 链路。后面的 BR3–BR7 都在这套夹具上写。
 *
 * <p>只访问本机回环；Chrome 是无头实例 + 临时用户目录 + 空闲端口，用完结束进程。没装 Chrome 的机器上整类跳过。
 * Win7 + Chrome 109 的实机验收另行进行，这里不代表它通过。</p>
 */
public class BrowserFixtureSmokeTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static BrowserManager manager;
    private static BrowserActionTool tool;
    private static Path workspaceDir;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        manager = chrome.manager();
        workspaceDir = Files.createTempDirectory("minion-fixture-ws");
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
    }

    @AfterClass public static void stop() throws Exception {
        if (manager != null) manager.shutdown();
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (workspaceDir != null) {
            try (Stream<Path> walk = Files.walk(workspaceDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
            }
        }
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) { return new JsonParser().parseString(r.output).getAsJsonObject(); }

    private static JsonObject openAndSnapshot(String page) throws Exception {
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url(page)));
        assertTrue(opened.output, opened.ok);
        ToolResult r = tool.execute(json("action", "ax_snapshot"));
        assertTrue(r.output, r.ok);
        return parse(r);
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

    /** 页面的回传要经过 Chrome 再回到夹具服务器：有上限地等它到 */
    private static List<String> awaitReport(String name) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && fixtures.reports(name).isEmpty()) Thread.sleep(50);
        return fixtures.reports(name);
    }

    @Test public void aFixturePageOpensAndTheNativeClickIsTrusted() throws Exception {
        fixtures.clearReports();
        JsonObject snapshot = openAndSnapshot("/plain.html");
        String tree = snapshot.get("tree").getAsString();
        assertTrue(tree, tree.contains("heading \"PLAIN\""));
        ToolResult clicked = tool.execute(json("action", "click", "ref", "@" + ref(snapshot, "button", "plain button"),
                "expectedVersion", snapshot.get("snapshotVersion").getAsString(), "receiptSelector", "#log", "receiptText", "clicked|true"));
        assertTrue(clicked.output, clicked.ok);
        assertEquals("走的是 CDP 原生鼠标事件", "native", parse(clicked).get("input").getAsString());
        List<String> reports = awaitReport("plain");
        assertEquals("页面把结果回传给了夹具服务器", java.util.Arrays.asList("clicked|true"), reports);
    }

    @Test public void dialogButtonsAreThereButNothingHasPoppedUpYet() throws Exception {
        JsonObject snapshot = openAndSnapshot("/dialog.html");
        String tree = snapshot.get("tree").getAsString();
        assertTrue(tree, tree.contains("alert") && tree.contains("confirm") && tree.contains("prompt") && tree.contains("挂上离开确认"));
        assertTrue("没点之前不该有回传", fixtures.reports("dialog").isEmpty());
    }

    @Test public void formControlsAreThereWithTheirRoles() throws Exception {
        JsonObject snapshot = openAndSnapshot("/form-controls.html");
        String tree = snapshot.get("tree").getAsString();
        assertTrue(tree, tree.contains("复选框A") && tree.contains("复选框B（初始勾选）") && tree.contains("单选A") && tree.contains("单选B（初始选中）"));
        assertTrue(tree, tree.contains("combobox \"原生下拉\"") && tree.contains("button \"请选择部门\""));
        assertTrue("原生日期控件在 Chrome 159 上是三个数字框", tree.contains("spinbutton \"年 年\""));
        assertFalse("没展开的自定义下拉不在树里", tree.contains("财务部"));
        // contenteditable 的 div 没有角色，不进快照、拿不到引用：BR5 里它只能按选择器操作（本机 Chrome 159 实测）
        assertFalse(tree, tree.contains("可编辑文本"));
        assertTrue(tree, tree.contains("textbox \"文本\"") && tree.contains("textbox \"搜索\""));
    }

    @Test public void popupLinkAndButtonsAreThere() throws Exception {
        JsonObject snapshot = openAndSnapshot("/popup.html");
        String tree = snapshot.get("tree").getAsString();
        assertTrue(tree, tree.contains("新窗口链接") && tree.contains("window.open") && tree.contains("延迟打开"));
        assertTrue(tree, tree.contains("link"));
    }

    @Test public void theInstanceIsHeadlessWithItsOwnPortAndProfile() throws Exception {
        String versionJson = new ChromeLauncher(chrome.path, chrome.port, chrome.profile, true, 3000, true).fetchJson("json/version");
        JsonObject version = new JsonParser().parseString(versionJson).getAsJsonObject();
        // 新版无头模式（--headless=new，109 起）在 /json/version 里报的是 Chrome/…，旧模式才是 HeadlessChrome/…
        assertTrue(version.get("Browser").getAsString(), version.get("Browser").getAsString().matches("(Headless)?Chrome/.*"));
        assertEquals(ChromeLauncher.reportedVersionOf(versionJson), chrome.version);
        String profile = chrome.profile.toAbsolutePath().normalize().toString().toLowerCase(java.util.Locale.ROOT);
        String tmp = new File(System.getProperty("java.io.tmpdir")).toPath().normalize().toString().toLowerCase(java.util.Locale.ROOT);
        assertTrue("用户目录必须在临时目录下，不是谁的 profile: " + profile, profile.startsWith(tmp));
        assertNotEquals("不用默认的调试端口", 9222, chrome.port);
        assertTrue("这条连接挂在浏览器级端点上", manager.session().isFlatten());
    }

    /** BR1 的状态文案：在本机真实 Chrome 上，第一次浏览器调用之后带的是 Chrome 自己报的版本 */
    @Test public void theStatusShowsTheVersionTheRealChromeReports() throws Exception {
        BrowserPlugin plugin = new BrowserPlugin(chrome.config(), manager, null);
        assertTrue(plugin.statusText(), plugin.statusText().endsWith("（Chrome " + chrome.version + "）（附着已有 Chrome）"));
    }

    /** 第二个主机名（localhost）上的夹具也打得开：跨进程 iframe 的夹具要用 */
    @Test public void fixturesLoadFromTheSecondHostNameToo() throws Exception {
        BrowserFixtureServer local = BrowserFixtureServer.start("localhost");
        try {
            ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", local.url("/plain.html")));
            assertTrue(opened.output, opened.ok);
            JsonObject snapshot = parse(tool.execute(json("action", "ax_snapshot")));
            assertTrue(snapshot.get("tree").getAsString(), snapshot.get("tree").getAsString().contains("heading \"PLAIN\""));
        } finally {
            local.stop();
        }
    }
}
