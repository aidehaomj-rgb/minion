package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 新窗口 / popup 跟踪在本机真实 Chrome 上（内网浏览器方案 BR4）：{@code popup.html} 的 target=_blank 链接和 window.open。
 * 动手前用探针量过（Chrome 159 无头实例）：原生点击里开的 target=_blank 链接和 window.open 都会报 Target.targetCreated、带 openerId；
 * 同一次点击里第二个 window.open 会被拦，被拦时 CDP 没有任何事件；脚本点击（el.click()）带不动 target=_blank 链接、window.open 一律被拦。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserPopupTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path workspaceDir;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        workspaceDir = Files.createTempDirectory("minion-popup-ws");
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
        if (workspaceDir != null) {
            try (Stream<Path> walk = Files.walk(workspaceDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }

    @Before public void openThePopupPage() {
        fixtures.clearReports();
        manager = chrome.manager();
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/popup.html")));
        assertTrue(opened.output, opened.ok);
    }

    /** 每个用例自己的管理器：用完只断开自己的调试连接（页签留给 Chrome，进程在类结束时统一结束） */
    @After public void closeManager() { if (manager != null) manager.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) { return new JsonParser().parseString(r.output).getAsJsonObject(); }

    private JsonObject snapshot() {
        ToolResult r = tool.execute(json("action", "ax_snapshot"));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    private static String ref(JsonObject snapshot, String name) {
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            Matcher m = REF_LINE.matcher(line);
            if (m.find() && m.group(3).equals(name)) return m.group(1);
        }
        fail("快照里没有 \"" + name + "\": " + snapshot.get("tree").getAsString());
        return "";
    }

    /** 按 ref 原生点击那个东西（按钮 / 链接），回执等的是 #log 里出现 receipt；extra 是额外要带的参数 */
    private ToolResult click(String name, String receipt, String... extra) { return click(tool, name, receipt, extra); }

    private ToolResult click(BrowserActionTool on, String name, String receipt, String... extra) {
        JsonObject snapshot = snapshot(on);
        JsonObject args = json("action", "click", "ref", "@" + ref(snapshot, name), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", "#log", "receiptText", receipt, "timeoutMs", "4000");
        for (int i = 0; i < extra.length; i += 2) args.addProperty(extra[i], extra[i + 1]);
        return on.execute(args);
    }

    private JsonObject snapshot(BrowserActionTool on) {
        ToolResult r = on.execute(json("action", "ax_snapshot"));
        assertTrue(r.output, r.ok);
        return parse(r);
    }

    /** 有上限地等某个页签从清单里消失；超时返回最后的清单 */
    private String awaitGone(String targetId) throws Exception {
        String tabs = "";
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) {
            tabs = tool.execute(json("action", "tabs")).output;
            if (!tabs.contains(targetId)) return tabs;
            Thread.sleep(100);
        }
        return tabs;
    }

    /** 现在落在哪个页签上（status 的 tab 字段） */
    private String currentTab() { return parse(tool.execute(json("action", "status"))).get("tab").getAsString(); }

    private String targetOf(JsonObject popup) { return popup.get("targetId").getAsString(); }

    private String urlOf(JsonObject popup) { return popup.get("url").getAsString(); }

    private void close(JsonObject popup) {
        ToolResult closed = tool.execute(json("action", "close_tab", "targetId", targetOf(popup)));
        assertTrue(closed.output, closed.ok);
    }

    /** 有上限地等 status 把更晚才开的新窗口补报出来；超时返回 null */
    private JsonArray awaitLatePopups() throws Exception {
        long end = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < end) {
            JsonObject state = parse(tool.execute(json("action", "status")));
            if (state.has("newTabs")) return state.getAsJsonArray("newTabs");
            Thread.sleep(100);
        }
        return null;
    }

    private List<String> awaitReport(String wanted) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < end && !fixtures.reports("popup").contains(wanted)) Thread.sleep(50);
        return fixtures.reports("popup");
    }

    @Test public void aLinkThatOpensANewTabIsReportedAndTheOpenerStaysPut() throws Exception {
        String opener = currentTab();
        ToolResult clicked = click("新窗口链接", "blank|clicked");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        JsonObject newTab = out.getAsJsonObject("newTab");
        assertNotNull("点击结果要带 newTab：" + clicked.output, newTab);
        assertEquals("新页签记得是谁打开的", opener, newTab.get("openerId").getAsString());
        assertFalse(targetOf(newTab).isEmpty());
        assertTrue("新页签的地址：" + newTab, urlOf(newTab).endsWith("/plain.html"));
        assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("switch_tab"));
        assertEquals("默认不跟过去：还在原来的页签", opener, currentTab());
        String tabs = tool.execute(json("action", "tabs")).output;
        assertTrue("页签清单里能看到它和打开它的页签：" + tabs,
                tabs.contains(targetOf(newTab)) && tabs.contains("opener=" + opener));
        assertEquals(java.util.Arrays.asList("blank|clicked"), awaitReport("blank|clicked"));
        // 跟过去：按 opener 找到它
        ToolResult switched = tool.execute(json("action", "switch_tab", "opener", opener));
        assertTrue(switched.output, switched.ok);
        assertEquals(targetOf(newTab), currentTab());
        assertTrue("新页签里的内容", snapshot().get("tree").getAsString().contains("plain button"));
        // 关掉它之后：清单里没有了，下一次动作落在剩下的页签上，不是报「标签页不存在」
        close(newTab);
        assertTrue("剩下的页签还能用", tool.execute(json("action", "ax_snapshot")).ok);
        assertEquals("关掉跟过去的那个之后落在剩下的页签上", opener, currentTab());
        assertFalse(tool.execute(json("action", "tabs")).output.contains(targetOf(newTab)));
    }

    @Test public void windowOpenInAClickIsReportedAndFollowSwitchesToIt() throws Exception {
        String opener = currentTab();
        ToolResult clicked = click("window.open", "open|opened", "follow", "true");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        JsonObject newTab = out.getAsJsonObject("newTab");
        assertNotNull(out.toString(), newTab);
        assertEquals(opener, newTab.get("openerId").getAsString());
        assertTrue(urlOf(newTab), urlOf(newTab).endsWith("/plain.html"));
        assertTrue("带了 follow 就跟过去", out.get("followed").getAsBoolean());
        assertEquals(targetOf(newTab), currentTab());
        assertEquals(java.util.Arrays.asList("open|opened"), awaitReport("open|opened"));
        int withOpener = 0;
        for (String line : tool.execute(json("action", "tabs")).output.split("\n"))
            if (line.contains("opener=" + opener)) withOpener++;
        assertEquals("只开了一个新页签", 1, withOpener);
        close(newTab);
        assertTrue("关掉跟过去的那个页签之后，下一次动作落在剩下的页签上", tool.execute(json("action", "ax_snapshot")).ok);
    }

    @Test public void theSecondWindowOpenInOneClickIsReportedAsBlocked() throws Exception {
        ToolResult clicked = click("连开两个（第二个被拦）", "nested|opened|blocked");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        JsonObject newTab = out.getAsJsonObject("newTab");
        assertNotNull("第一个开成了：" + out, newTab);
        JsonArray blocked = out.getAsJsonArray("popupBlocked");
        assertNotNull("第二个被拦要报出来：" + out, blocked);
        assertEquals(1, blocked.size());
        assertTrue(blocked.get(0).getAsJsonObject().get("url").getAsString(), blocked.get(0).getAsJsonObject().get("url").getAsString().contains("/plain.html"));
        assertTrue(out.get("popupHint").getAsString(), out.get("popupHint").getAsString().contains("一次用户手势只放行一个"));
        assertEquals(java.util.Arrays.asList("nested|opened|blocked"), awaitReport("nested|opened|blocked"));
        close(newTab);
    }

    @Test public void aPopupOpenedLaterByATimerShowsUpOnTheNextStatus() throws Exception {
        ToolResult clicked = click("延迟打开（定时器）", "delayed|scheduled");
        assertTrue(clicked.output, clicked.ok);
        assertFalse("点下去的时候还没有新页签：" + clicked.output, parse(clicked).has("newTab"));
        // 定时器 1 秒后才开（无头模式下还可能更晚）：status 会把它补报出来，而且只报一次
        JsonArray late = awaitLatePopups();
        assertNotNull("更晚才开的新窗口要挂在 status 上", late);
        assertEquals(1, late.size());
        assertTrue(late.get(0).getAsJsonObject().get("url").getAsString(), late.get(0).getAsJsonObject().get("url").getAsString().contains("/plain.html"));
        assertFalse("报过一次就不再报", parse(tool.execute(json("action", "status"))).has("newTabs"));
        close(late.get(0).getAsJsonObject());
    }

    @Test public void selectorClicksCannotOpenNewWindowsAndSaySo() throws Exception {
        String opener = currentTab();
        String version = parse(tool.execute(json("action", "status", "selector", "#blank"))).getAsJsonObject("page").get("pageVersion").getAsString();
        ToolResult link = tool.execute(json("action", "click", "selector", "#blank", "expectedVersion", version));
        assertFalse("脚本点击带不动 target=_blank 的链接，不能当成成功：" + link.output, link.ok);
        assertTrue(link.output, link.output.contains("target=_blank") && link.output.contains("ax_click") && link.output.contains("未执行"));
        assertTrue("链接没被点：页面没有回传", fixtures.reports("popup").isEmpty());
        ToolResult opened = tool.execute(json("action", "click", "selector", "#open", "expectedVersion", version,
                "receiptSelector", "#log", "receiptText", "open|blocked"));
        assertTrue(opened.output, opened.ok);
        JsonObject out = parse(opened);
        assertFalse("脚本点击开不出新页签", out.has("newTab"));
        JsonArray blocked = out.getAsJsonArray("popupBlocked");
        assertNotNull("window.open 被拦要报出来：" + out, blocked);
        assertEquals(1, blocked.size());
        assertTrue(blocked.get(0).getAsJsonObject().get("url").getAsString().contains("/plain.html"));
        assertTrue(out.get("popupHint").getAsString(), out.get("popupHint").getAsString().contains("脚本点击"));
        assertEquals("页面还在原来的页签上", opener, currentTab());
        assertEquals(java.util.Arrays.asList("open|blocked"), awaitReport("open|blocked"));
    }

    @Test public void aBoundToolWhoseTabClosedItselfLetsGoOfItAndFallsBackToTheDefaultTab() throws Exception {
        BrowserTabHandle handle = new BrowserTabHandle();
        BrowserActionTool bound = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()), handle);
        assertTrue(new BrowserTool(manager, handle).execute(json("action", "open", "url", fixtures.url("/popup.html"))).ok);
        String opener = parse(bound.execute(json("action", "status"))).get("tab").getAsString();
        ToolResult clicked = click(bound, "开完就关", "selfClosing|opened", "follow", "true");
        assertTrue(clicked.output, clicked.ok);
        JsonObject newTab = parse(clicked).getAsJsonObject("newTab");
        assertNotNull(clicked.output, newTab);
        assertEquals("跟着进来的页签就是现在绑定的页签", targetOf(newTab), handle.targetId());
        String tabsAfter = awaitGone(targetOf(newTab));
        assertFalse("新页签自己关掉了：" + tabsAfter, tabsAfter.contains(targetOf(newTab)));
        // 绑定还指着它：这一次报「标签页不存在」并解绑，下一次落在默认页签上
        ToolResult gone = bound.execute(json("action", "status"));
        assertFalse(gone.output, gone.ok);
        assertTrue(gone.output, gone.output.contains("标签页不存在"));
        assertFalse("绑定解开了", handle.bound());
        assertEquals("下一次动作落在默认页签上", opener, parse(bound.execute(json("action", "status"))).get("tab").getAsString());
    }

    @Test public void switchTabTakesAnIndexAndSaysWhenItIsOutOfRange() {
        ToolResult switched = tool.execute(json("action", "switch_tab", "index", "1"));
        assertTrue(switched.output, switched.ok);
        ToolResult missing = tool.execute(json("action", "switch_tab", "index", "99"));
        assertFalse(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("第 99 个"));
        ToolResult nothing = tool.execute(json("action", "switch_tab", "opener", "no-such-tab"));
        assertFalse(nothing.output, nothing.ok);
        assertTrue(nothing.output, nothing.output.contains("没有由 no-such-tab 打开的新页签"));
        ToolResult neither = tool.execute(json("action", "switch_tab"));
        assertFalse(neither.output, neither.ok);
        assertTrue(neither.output, neither.output.contains("需要 targetId"));
    }
}
