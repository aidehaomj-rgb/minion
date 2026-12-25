package com.minion.core.tools.browser;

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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 浏览器动作审计在本机真实 Chrome 上（内网浏览器方案 BR8）：五个浏览器工具每调用一次留一行摘要（输入的文字只有长度），
 * 被拒绝的调用也留；BrowserDebug audit 看最近几条；开关现看配置。审计文件指向测试自己的临时目录（「程序目录」的替身）。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserAuditFlowTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static BrowserFixtureServer fixtures, other;
    private static RealChrome chrome;
    private Path auditFile, workspaceDir;
    private BrowserManager manager;
    private BrowserActionTool tool;
    private BrowserTool browser;
    private BrowserEvalTool eval;
    private BrowserDebugTool debug;
    private ConfirmGate gate;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        other = BrowserFixtureServer.start("localhost");   // 第二个源：开新页签去的地方和当前页面不是同一个站点
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (other != null) other.stop();
    }

    @Before public void tools() throws Exception {
        auditFile = tmp.newFolder("program").toPath().resolve(".minion").resolve("browser").resolve("audit.jsonl");
        workspaceDir = Files.createTempDirectory("minion-audit-ws");
        gate = new ConfirmGate(Config.load(tmp.getRoot().toPath()), new FakeConfirmUi(ConfirmUi.Decision.APPROVE)).forSession("sess-审计");
        manager = chrome.manager(auditFile.getParent());
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), null, gate);
        browser = new BrowserTool(manager, null, gate);
        eval = new BrowserEvalTool(manager, null, gate);
        debug = new BrowserDebugTool(manager, null, gate);
    }

    @After public void closeManager() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    private List<JsonObject> entries() throws Exception {
        List<JsonObject> out = new ArrayList<JsonObject>();
        if (!Files.isRegularFile(auditFile)) return out;
        for (String line : Files.readAllLines(auditFile, StandardCharsets.UTF_8))
            if (!line.trim().isEmpty()) out.add(new JsonParser().parseString(line).getAsJsonObject());
        return out;
    }

    private void open(String page) {
        ToolResult opened = browser.execute(json("action", "open", "url", fixtures.url(page)));
        assertTrue(opened.output, opened.ok);
    }

    private static String origin() { return "http://127.0.0.1:" + fixtures.port(); }
    private static String otherOrigin() { return "http://localhost:" + other.port(); }

    @Test public void everyToolCallLeavesOneSummarisedLineAndNothingIsWrittenBeforeThat() throws Exception {
        assertFalse("没调用之前不建文件", Files.exists(auditFile));
        open("/danger.html?id=7&token=abc#frag");
        // 每一次工具调用都是一行（辅助方法不再另发调用，免得数不对）：open → status → 选择器点击 → ax_snapshot → 引用点击 → eval → debug
        JsonObject status = parse(tool.execute(json("action", "status")));
        assertTrue(tool.execute(json("action", "click", "selector", "#save", "receiptSelector", "#status", "receiptText", "点了保存",
                "expectedVersion", status.getAsJsonObject("page").get("pageVersion").getAsString())).ok);
        // 引用路径：快照要重新取（上一步点了之后页面版本变了）
        JsonObject snapshot = parse(tool.execute(json("action", "ax_snapshot")));
        String ref = snapshot.get("tree").getAsString().replaceAll("(?s).*\\[(e\\d+)\\] button \"保存\".*", "$1");
        JsonObject byRef = json("action", "click", "ref", "@" + ref, "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#status", "receiptText", "点了保存");
        ToolResult refClicked = tool.execute(byRef);
        assertTrue(refClicked.output, refClicked.ok);
        assertTrue(eval.execute(json("expression", "document.title")).ok);
        assertTrue(debug.execute(json("action", "page")).ok);
        List<JsonObject> lines = entries();
        assertEquals(lines.toString(), 7, lines.size());
        String[] tools = {"Browser", "BrowserAction", "BrowserAction", "BrowserAction", "BrowserAction", "BrowserEval", "BrowserDebug"};
        for (int i = 0; i < lines.size(); i++) {
            assertEquals(lines.get(i).toString(), tools[i], lines.get(i).get("tool").getAsString());
            assertEquals("sess-审计", lines.get(i).get("session").getAsString());
            assertEquals(origin(), lines.get(i).get("origin").getAsString());
            assertTrue(lines.get(i).toString(), lines.get(i).get("ok").getAsBoolean());
        }
        JsonObject opened = lines.get(0).getAsJsonObject("args");
        assertEquals("open", lines.get(0).get("action").getAsString());
        assertEquals(origin() + "/danger.html?id=7&token=***#***", opened.get("url").getAsString());
        assertEquals("status", lines.get(1).get("action").getAsString());
        JsonObject clicked = lines.get(2).getAsJsonObject("args");
        assertEquals("click", clicked.get("action").getAsString());
        assertEquals("#save", clicked.get("selector").getAsString());
        assertEquals("<len:4>", clicked.get("receiptText").getAsString());
        assertTrue(clicked.get("expectedVersion").getAsString().startsWith("<len:"));
        assertEquals("ax_snapshot", lines.get(3).get("action").getAsString());
        assertEquals("@" + ref, lines.get(4).getAsJsonObject("args").get("ref").getAsString());
        assertEquals("<len:14>", lines.get(5).getAsJsonObject("args").get("expression").getAsString());
        String raw = new String(Files.readAllBytes(auditFile), StandardCharsets.UTF_8);
        assertFalse("票据不落盘", raw.contains("abc#") || raw.contains("token=abc"));
    }

    @Test public void aNewTabRecordsTheAddressItWentToAndScreenshotsAreAuditedToo() throws Exception {
        // 这里的工具都不带句柄：switch=true 的 new_tab 之后，同一条线程上不带句柄的调用跟着切过去的页签（2026-12-25 浏览器对标优化 P0-1：
        // 不再动所有对话共用的当前页签，带句柄的工具靠句柄绑定跟过去，见 BrowserTabLeaseTest）
        // 开一个不切过去的新页签（另一个源上的夹具）：审计记的站点是它去的那个，不是当前页面的
        ToolResult background = tool.execute(json("action", "new_tab", "value", otherOrigin() + "/plain.html?ticket=abc", "switch", "false"));
        assertTrue(background.output, background.ok);
        JsonObject line = entries().get(entries().size() - 1);
        assertEquals("new_tab", line.get("action").getAsString());
        assertEquals("新页签记它去的地址（打码）", otherOrigin() + "/plain.html?ticket=***", line.getAsJsonObject("args").get("value").getAsString());
        assertEquals("站点也是它去的那个", otherOrigin(), line.get("origin").getAsString());
        ToolResult tab = tool.execute(json("action", "new_tab", "value", origin() + "/plain.html?ticket=abc", "switch", "true"));
        assertTrue(tab.output, tab.ok);
        line = entries().get(entries().size() - 1);
        assertEquals(origin() + "/plain.html?ticket=***", line.getAsJsonObject("args").get("value").getAsString());
        assertEquals(origin(), line.get("origin").getAsString());
        Path shot = workspaceDir.resolve("shot.png");
        ToolResult picture = new BrowserScreenshotTool(manager, new Workspace(workspaceDir.toString()), null, gate).execute(json("path", "shot.png"));
        assertTrue(picture.output, picture.ok);
        assertTrue(Files.isRegularFile(shot));
        line = entries().get(entries().size() - 1);
        assertEquals("BrowserScreenshot", line.get("tool").getAsString());
        assertEquals("", line.get("action").getAsString());
        assertEquals("shot.png", line.getAsJsonObject("args").get("path").getAsString());
        assertEquals(origin(), line.get("origin").getAsString());
    }

    @Test public void typedTextIsRecordedByLengthOnly() throws Exception {
        open("/form-controls.html");
        assertTrue(tool.execute(json("action", "type", "selector", "#text", "value", "张三的秘密")).ok);
        JsonObject typed = entries().get(1).getAsJsonObject("args");
        assertEquals("type", typed.get("action").getAsString());
        assertEquals("<len:5>", typed.get("value").getAsString());
        assertFalse(new String(Files.readAllBytes(auditFile), StandardCharsets.UTF_8).contains("张三"));
    }

    @Test public void refusedCallsAreRecordedAsNotOk() throws Exception {
        open("/plain.html");
        int before = entries().size();
        manager.session().setPolicy(BrowserPolicy.parse("", origin(), ""));
        ToolResult refused = browser.execute(json("action", "open", "url", origin() + "/danger.html?x=1"));
        assertFalse(refused.output, refused.ok);
        List<JsonObject> lines = entries();
        assertEquals(lines.toString(), before + 1, lines.size());
        JsonObject last = lines.get(lines.size() - 1);
        assertEquals("open", last.get("action").getAsString());
        assertFalse(last.get("ok").getAsBoolean());
        assertEquals(origin() + "/danger.html?x=1", last.getAsJsonObject("args").get("url").getAsString());
    }

    @Test public void browserDebugAuditShowsTheLastLinesAndIsNotRecordedItself() throws Exception {
        open("/plain.html");
        tool.execute(json("action", "status"));
        tool.execute(json("action", "ax_snapshot"));
        int before = entries().size();
        ToolResult shown = debug.execute(json("action", "audit", "limit", "2"));
        assertTrue(shown.output, shown.ok);
        String[] lines = shown.output.split("\n");
        assertTrue(lines[0], lines[0].startsWith("最近 2 条（") && lines[0].contains(auditFile.toString()));
        assertEquals(3, lines.length);
        assertEquals("ax_snapshot", new JsonParser().parseString(lines[2]).getAsJsonObject().get("action").getAsString());
        assertEquals("看审计自己不留记录", before, entries().size());
        assertTrue(debug.execute(json("action", "audit")).output.startsWith("最近 3 条（"));
    }

    @Test public void theAuditSwitchIsReadEveryTimeAndEarlierLinesStayReadable() throws Exception {
        open("/plain.html");
        assertEquals(1, entries().size());
        manager.config().auditEnabled = false;
        tool.execute(json("action", "status"));
        assertEquals("关掉之后不记", 1, entries().size());
        assertTrue("之前的记录还看得到", debug.execute(json("action", "audit")).output.startsWith("最近 1 条（"));
        manager.config().auditEnabled = true;
        tool.execute(json("action", "status"));
        assertEquals("再打开接着记（不用重建工具）", 2, entries().size());
    }

    @Test public void aManagerWithoutABoundAuditRecordsNothing() throws Exception {
        BrowserManager plain = chrome.manager();
        try {
            assertTrue(new BrowserTool(plain, null, gate).execute(json("action", "open", "url", fixtures.url("/plain.html"))).ok);
            assertTrue(new BrowserActionTool(plain, new Workspace(workspaceDir.toString()), null, gate).execute(json("action", "status")).ok);
            assertFalse("不是插件建出来的、没挂审计的工具什么都不写", Files.exists(auditFile));
        } finally { plain.shutdown(); }
    }
}
