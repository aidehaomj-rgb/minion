package com.minion.core.tools.browser;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 等待类动作在本机真实 Chrome 上（内网浏览器方案 BR6）：{@code delayed.html}（默认 2 秒后才渲染）和 {@code spa.html}（pushState 换路由）。
 * 等到的分支看结果（元素 / 文字 / 地址 / 控件状态）和等了多久；超时的分支用比页面延迟短得多的 timeoutMs，不靠 sleep 对时间。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserWaitActionsTest {
    private static final Pattern REF_LINE = Pattern.compile("^\\s*\\[(e\\d+)\\] (\\w+) \"([^\"]*)\"");

    private static BrowserFixtureServer fixtures;
    private static RealChrome chrome;
    private static Path workspaceDir;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @BeforeClass public static void start() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
        workspaceDir = Files.createTempDirectory("minion-wait-ws");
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

    @Before public void tools() {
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

    private JsonObject probe(String selector) {
        ToolResult r = tool.execute(json("action", "status", "selector", selector));
        assertTrue(r.output, r.ok);
        return parse(r).getAsJsonObject("page");
    }

    private String status() { return parse(tool.execute(json("action", "status"))).get("status").getAsString(); }

    /** 结果里的布尔字段：先看它在不在（不在就是没按说好的回，不能让空指针冒充断言失败） */
    private static boolean flag(JsonObject o, String k) {
        assertTrue("结果里没有 " + k + ": " + o, o.has(k) && !o.get(k).isJsonNull());
        return o.get(k).getAsBoolean();
    }

    /** 结果里的整数（毫秒、个数）：同上 */
    private static long number(JsonObject o, String k) {
        assertTrue("结果里没有 " + k + ": " + o, o.has(k) && !o.get(k).isJsonNull());
        return o.get(k).getAsLong();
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

    /** 按新快照里的「角色 + 名字」原生点击（带上快照版本），回执是 receiptSelector 处出现 receiptText */
    private ToolResult click(String role, String name, String receiptSelector, String receiptText) {
        JsonObject snapshot = parse(tool.execute(json("action", "ax_snapshot")));
        return tool.execute(json("action", "click", "ref", "@" + ref(snapshot, role, name), "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "receiptSelector", receiptSelector, "receiptText", receiptText));
    }

    // ===================== 延迟渲染 =====================

    @Test public void waitSelectorWaitsForAButtonRenderedTwoSecondsLater() {
        open("/delayed.html");                                  // 默认 2 秒后才渲染
        long before = System.nanoTime();
        JsonObject hit = ok("action", "wait_selector", "selector", "#lateBtn");
        long waited = (System.nanoTime() - before) / 1000000L;
        assertTrue("真的等了页面那 2 秒: " + waited + " ms", waited >= 1500);
        assertTrue(flag(hit, "visible"));
        assertTrue(flag(hit, "interactive"));
        assertFalse("老行为的回执没有 elapsedMs", hit.has("elapsedMs"));
    }

    @Test public void waitSelectorReportsATimeoutAndTheSessionStaysUsable() {
        open("/delayed.html");
        String message = error("action", "wait_selector", "selector", "#lateBtn", "timeoutMs", "600");
        assertTrue(message, message.contains("超时") && message.contains("/delayed.html"));
        assertEquals("超时不是暂停", "ready", status());
        ok("action", "wait_selector", "selector", "#lateBtn");     // 2 秒到了就等到
    }

    @Test public void waitTextWaitsForRenderedTextAndReportsHowLongItWaited() {
        open("/delayed.html?ms=1500");
        JsonObject hit = ok("action", "wait_text", "value", "加载完成，共 3 条记录");
        assertTrue(flag(hit, "found"));
        assertEquals("wait_text", text(hit, "action"));
        assertEquals("passed", text(hit, "status"));
        assertTrue("等了至少 1 秒: " + hit, number(hit, "elapsedMs") >= 1000);
        assertTrue(text(hit, "url").endsWith("/delayed.html?ms=1500"));
        assertTrue("页面版本里带地址，可以当 expectedVersion 用", text(hit, "pageVersion").contains("/delayed.html?ms=1500"));
        assertFalse("结果里不带页面文字", hit.has("text"));
        assertEquals("ready", status());
    }

    @Test public void waitTextCanWaitForTextToDisappear() {
        open("/delayed.html?ms=1500");
        JsonObject gone = ok("action", "wait_text", "value", "加载中，请稍候", "gone", "true");
        assertFalse(flag(gone, "found"));
        assertTrue(flag(gone, "gone"));
        assertTrue("等到遮罩没了才回: " + gone, number(gone, "elapsedMs") >= 1000);
    }

    @Test public void waitTextDoesNotSeeTextThatIsNotRendered() {
        open("/delayed.html?ms=300");
        String message = error("action", "wait_text", "value", "隐藏的备注", "timeoutMs", "400");
        assertTrue(message, message.contains("超时") && message.contains("隐藏的备注"));
        assertFalse("从来没显示过的文字已经算「不在」", flag(ok("action", "wait_text", "value", "隐藏的备注", "gone", "true"), "found"));
    }

    @Test public void waitTextSaysWhatItWaitedForWhenItTimesOut() {
        open("/delayed.html?ms=300");
        String message = error("action", "wait_text", "value", "永远不会出现的提示", "timeoutMs", "500");
        assertTrue(message, message.contains("超时") && message.contains("永远不会出现的提示") && message.contains("/delayed.html"));
        assertEquals("ready", status());
    }

    @Test public void waitGoneAcceptsElementsRemovedHiddenOrMadeTransparent() {
        open("/delayed.html?ms=1500");
        JsonObject removed = ok("action", "wait_gone", "selector", "#mask");
        assertEquals(0, number(removed, "matches"));
        assertTrue(number(removed, "elapsedMs") >= 1000);
        JsonObject hidden = ok("action", "wait_gone", "selector", "#spinner");     // 还在文档里，只是不显示了
        assertEquals(1, number(hidden, "matches"));
        assertEquals(0, number(hidden, "shown"));
        assertEquals("wait_gone", text(hidden, "action"));
        JsonObject faded = ok("action", "wait_gone", "selector", "#ghost");        // 变透明：看不见了
        assertEquals(1, number(faded, "matches"));
        assertEquals(0, number(faded, "shown"));
    }

    @Test public void waitGoneTimesOutWhileTheElementStays() {
        open("/delayed.html");
        String message = error("action", "wait_gone", "selector", "#mask", "timeoutMs", "400");
        assertTrue(message, message.contains("超时") && message.contains("#mask") && message.contains("匹配 1 个，看得见 1 个"));
        assertEquals("ready", status());
    }

    @Test public void somethingScrolledOutOfViewIsNotGone() {
        open("/delayed.html?ms=300");
        assertFalse("#below 在视口外，探针说它不可见", flag(probe("#below"), "visible"));
        String message = error("action", "wait_gone", "selector", "#below", "timeoutMs", "400");
        assertTrue(message, message.contains("超时") && message.contains("看得见 1 个"));
    }

    @Test public void waitSelectorCanWaitForEnabledVisibleAndGone() {
        open("/delayed.html?ms=1500");
        JsonObject visible = ok("action", "wait_selector", "selector", "#submit", "state", "visible");    // 看得见，但还不能点
        assertTrue(flag(visible, "visible"));
        assertTrue(flag(visible, "disabled"));
        assertEquals("visible", text(visible, "state"));
        JsonObject enabled = ok("action", "wait_selector", "selector", "#submit", "state", "enabled");
        assertFalse(flag(enabled, "disabled"));
        assertTrue("等到能用了才回: " + enabled, number(enabled, "elapsedMs") >= 300);
        JsonObject gone = ok("action", "wait", "selector", "#spinner", "state", "gone");     // wait 和 wait_selector 是同一个动作
        assertEquals(0, number(gone, "shown"));
        assertEquals("gone", text(gone, "state"));
    }

    @Test public void waitSelectorWithStateTimesOutWhileTheButtonStaysDisabled() {
        open("/delayed.html");
        String message = error("action", "wait_selector", "selector", "#submit", "state", "enabled", "timeoutMs", "400");
        assertTrue(message, message.contains("超时") && message.contains("enabled") && message.contains("disabled=true"));
        assertEquals("ready", status());
    }

    // ===================== SPA 路由 =====================

    @Test public void waitUrlWaitsForTheAddressToChangeAndThePageVersionFollowsIt() {
        open("/spa.html?delay=1200");                           // 1.2 秒之后页面自己换到 /spa/list?page=3，DOM 一个字不动
        String before = text(probe(""), "pageVersion");
        String tooEarly = error("action", "wait_url", "value", "/spa/list", "timeoutMs", "200");
        assertTrue(tooEarly, tooEarly.contains("超时") && tooEarly.contains("/spa.html"));
        JsonObject hit = ok("action", "wait_url", "value", "/spa/list");
        assertTrue(text(hit, "url"), text(hit, "url").endsWith("/spa/list?page=3"));
        assertEquals("passed", text(hit, "status"));
        assertTrue("不是第一轮就等到: " + hit, number(hit, "elapsedMs") >= 100);
        assertEquals("/spa/list", text(hit, "value"));
        assertFalse(flag(hit, "gone"));
        assertEquals("只换了路由，页面内容没动", "首页", text(probe("#view"), "text"));
        assertFalse("页面版本里带地址：只改地址、DOM 不动，版本也变", before.equals(text(hit, "pageVersion")));
        assertEquals("ready", status());
    }

    @Test public void waitUrlMatchesByRegexAndCanWaitForTheAddressToStopMatching() {
        open("/spa.html?delay=300");
        JsonObject hit = ok("action", "wait_url", "value", "^http://127\\.0\\.0\\.1:\\d+/spa/list\\?page=[0-9]+$", "regex", "true");
        assertTrue(text(hit, "url"), text(hit, "url").endsWith("/spa/list?page=3"));
        String still = error("action", "wait_url", "value", "page=", "gone", "true", "timeoutMs", "300");
        assertTrue(still, still.contains("超时") && still.contains("page=") && still.contains("/spa/list?page=3"));
        JsonObject left = ok("action", "wait_url", "value", "spa.html", "gone", "true");     // 早已离开夹具页自己的地址
        assertTrue(flag(left, "gone"));
        assertTrue(error("action", "wait_url", "value", "[", "regex", "true").contains("正则不合法"));
        assertEquals("wait_url 超时、参数不对都不暂停会话", "ready", status());
    }

    @Test public void waitUrlFollowsAFullNavigation() {
        open("/spa.html");
        ToolResult clicked = click("link", "整页跳走", "#title", "PLAIN");     // 同一个页签里的整页跳转：回执在新页面上
        assertTrue(clicked.output, clicked.ok);
        JsonObject hit = ok("action", "wait_url", "value", "/plain.html");
        assertTrue(text(hit, "url"), text(hit, "url").endsWith("/plain.html"));
        assertTrue(text(hit, "pageVersion").contains("/plain.html"));
    }

    @Test public void waitTextSeesWhatASPARouteRenders() {
        open("/spa.html");
        assertTrue(error("action", "wait_text", "value", "列表页第", "timeoutMs", "300").contains("超时"));
        ToolResult clicked = click("link", "去列表", "#row", "列表页");
        assertTrue(clicked.output, clicked.ok);
        assertTrue(flag(ok("action", "wait_text", "value", "列表页第 1 行"), "found"));
        ok("action", "wait_selector", "selector", "#row");
    }
}
