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

import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 站点策略在本机真实 Chrome 上（内网浏览器方案 BR8）：允许清单 / 拒绝清单、重定向到清单之外、页面自己发起的导航、
 * 新页签、子框架换地址。两个源都是本机回环上的夹具服务器（127.0.0.1 和 localhost，端口不同）。
 *
 * <p>只访问本机回环；Chrome 是 {@link RealChrome} 起的无头实例。没装 Chrome 的机器上整类跳过。Win7 + Chrome 109 未实测。</p>
 */
public class BrowserSitePolicyTest {
    private static BrowserFixtureServer a, b;
    private static RealChrome chrome;
    private BrowserManager manager;
    private BrowserTool browser;
    private BrowserActionTool tool;
    private Path workspaceDir;

    @BeforeClass public static void start() throws Exception {
        a = BrowserFixtureServer.start();
        b = BrowserFixtureServer.start("localhost");
        chrome = RealChrome.start();
    }

    @AfterClass public static void stop() throws Exception {
        if (chrome != null) chrome.close();
        if (a != null) a.stop();
        if (b != null) b.stop();
    }

    @Before public void tools() throws Exception {
        manager = chrome.manager();
        browser = new BrowserTool(manager);
        workspaceDir = Files.createTempDirectory("minion-policy-ws");
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
    }

    @After public void closeManager() throws Exception {
        if (manager != null) manager.shutdown();
        if (workspaceDir != null) try (java.util.stream.Stream<Path> walk = Files.walk(workspaceDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        }
    }

    private static String originA() { return "http://127.0.0.1:" + a.port(); }
    private static String originB() { return "http://localhost:" + b.port(); }

    private void policy(String allowed, String denied) {
        manager.shutdown();
        manager = chrome.manager(allowed, denied, "");
        browser = new BrowserTool(manager);
        tool = new BrowserActionTool(manager, new Workspace(workspaceDir.toString()));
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

    private JsonObject status() { return parse(tool.execute(json("action", "status"))); }

    /** status 里的站点策略判定（没带 policy 这个键就是失败，不让它变成空指针） */
    private static JsonObject policy(JsonObject status) {
        assertTrue("status 里没有 policy: " + status, status.has("policy") && status.get("policy").isJsonObject());
        return status.getAsJsonObject("policy");
    }
    private static boolean policyAllowed(JsonObject status) { return policy(status).get("allowed").getAsBoolean(); }

    private static String pageUrl(JsonObject status) { return status.getAsJsonObject("page").get("url").getAsString(); }

    private void assertRefused(ToolResult r, String... words) {
        assertFalse(r.output, r.ok);
        for (String word : words) assertTrue(r.output, r.output.contains(word));
    }

    // ===================== 允许 / 拒绝清单 =====================

    @Test public void anAllowListAdmitsOnlyTheListedOriginAndSaysWhy() {
        policy(originA(), "");
        // 带页签绑定的工具（插件建出来的就是这种）：第一次调用会先连上浏览器再跑动作，所以被拒的地址要在连接之前就拒
        BrowserTool bound = new BrowserTool(manager, new BrowserTabHandle(), null);
        assertRefused(bound.execute(json("action", "open", "url", originB() + "/plain.html")), "站点策略拒绝", originB(), "allowedOrigins");
        assertNull("被拒的地址连浏览器都没有连", manager.reportedVersion());
        assertEquals("被拒的地址根本没有导航：还停在空白页", "about:blank", pageUrl(status()));
        assertTrue(bound.execute(json("action", "open", "url", originA() + "/plain.html")).ok);
        assertTrue(tool.execute(json("action", "ax_snapshot")).ok);
        assertTrue("清单里的站点换路径 / 参数照常放行", browser.execute(json("action", "open", "url", originA() + "/plain.html?x=1#y")).ok);
        assertRefused(browser.execute(json("action", "open", "url", "chrome://version/")), "只允许 http / https");
    }

    @Test public void aDenyListRefusesItsOriginsAndLeavesTheRestAlone() {
        policy("", originB());
        assertRefused(browser.execute(json("action", "open", "url", originB() + "/plain.html")), "站点策略拒绝", originB(), "deniedOrigins");
        assertTrue(browser.execute(json("action", "open", "url", originA() + "/plain.html")).ok);
        assertTrue(browser.execute(json("action", "open", "url", "chrome://version/")).ok);
    }

    @Test public void withoutAnyListNothingIsRefusedAndStatusCarriesNoPolicy() {
        assertTrue(browser.execute(json("action", "open", "url", originA() + "/plain.html")).ok);
        assertTrue(browser.execute(json("action", "open", "url", originB() + "/plain.html")).ok);
        assertFalse(status().has("policy"));
        assertTrue(tool.execute(json("action", "ax_snapshot")).ok);
    }

    @Test public void aBrokenListRefusesEverythingAndExplainsWhatIsWrong() {
        policy("oa.corp", "");
        assertRefused(browser.execute(json("action", "open", "url", originA() + "/plain.html")), "配置有误", "oa.corp", "scheme://host");
        // status 连得上（空白页不算站点）、也不受策略限制，并把哪里写错了带出来
        JsonObject status = status();
        assertTrue(status.toString(), policy(status).get("problem").getAsString().contains("oa.corp"));
        assertTrue(browser.execute(json("action", "status")).output.contains("配置有误"));
    }

    // ===================== 重定向 / 页面自己导航 =====================

    @Test public void aRedirectOutOfTheAllowListIsReportedAndTheLandedPageIsFrozen() throws Exception {
        policy(originA(), "");
        String target = URLEncoder.encode(originB() + "/plain.html", "UTF-8");
        assertRefused(browser.execute(json("action", "open", "url", originA() + "/__redirect?to=" + target)), "站点策略拒绝", originB(), "allowedOrigins");
        // 页面是打开了（请求已经发出去，拦不住），但这个页面上的动作都不执行；status 不受限制，说清楚为什么
        JsonObject status = status();
        assertTrue(status.toString(), pageUrl(status).startsWith(originB()));
        assertFalse(status.toString(), policy(status).get("allowed").getAsBoolean());
        assertTrue(status.toString(), policy(status).get("reason").getAsString().contains(originB()));
        assertRefused(tool.execute(json("action", "ax_snapshot")), "站点策略拒绝", originB());
        assertRefused(new BrowserEvalTool(manager).execute(json("expression", "document.title")), "站点策略拒绝", originB());
        assertTrue(browser.execute(json("action", "status")).output.contains("站点策略拒绝"));
        assertRefused(browser.execute(json("action", "refresh")), "站点策略拒绝");
        // 离开的路一直在：open 回到清单里的站点，之后照常
        assertTrue(browser.execute(json("action", "open", "url", originA() + "/plain.html")).ok);
        assertTrue(policyAllowed(status()));
        assertTrue(tool.execute(json("action", "ax_snapshot")).ok);
    }

    @Test public void aRedirectInsideTheAllowListIsFine() throws Exception {
        policy(originA(), "");
        String target = URLEncoder.encode(originA() + "/plain.html?from=redirect", "UTF-8");
        assertTrue(browser.execute(json("action", "open", "url", originA() + "/__redirect?to=" + target)).output,
                browser.execute(json("action", "open", "url", originA() + "/__redirect?to=" + target)).ok);
        assertTrue(policyAllowed(status()));
    }

    @Test public void aNavigationStartedByThePageItselfIsCaughtByTheNavigationEvent() {
        policy(originA(), "");
        assertTrue(browser.execute(json("action", "open", "url", originA() + "/plain.html")).ok);
        assertTrue(policyAllowed(status()));
        // 页面脚本自己跳到清单之外（没人调用 open）：导航事件把页签的新地址记下来，之后的动作就都被拒
        assertTrue(new BrowserEvalTool(manager).execute(json("expression", "void(location.href='" + originB() + "/plain.html')")).ok);
        JsonObject status = awaitPageUnder(originB());
        assertFalse(status.toString(), policy(status).get("allowed").getAsBoolean());
        assertRefused(tool.execute(json("action", "ax_snapshot")), "站点策略拒绝", originB());
        assertTrue("页签清单里标出来", tool.execute(json("action", "tabs")).output.contains("站点策略拒绝"));
    }

    // ===================== 页签 =====================

    @Test public void newTabsToRefusedOriginsAreNotCreated() {
        policy(originA(), "");
        int before = tool.execute(json("action", "tabs")).output.split("\n").length;   // 同一个 Chrome 实例被多个用例共用：按页签数的增量算
        assertRefused(tool.execute(json("action", "new_tab", "value", originB() + "/plain.html")), "站点策略拒绝", originB());
        assertEquals("被拒的地址没有开新页签", before, tool.execute(json("action", "tabs")).output.split("\n").length);
        assertTrue(tool.execute(json("action", "new_tab", "value", originA() + "/plain.html", "switch", "true")).ok);
        assertTrue(policyAllowed(status()));
    }

    // ===================== 子框架 =====================

    @Test public void anIframeFromAnotherOriginDoesNotChangeTheTabsVerdict() throws Exception {
        policy(originA(), "");
        String src = URLEncoder.encode(originB() + "/plain.html", "UTF-8");
        assertTrue(browser.execute(json("action", "open", "url", originA() + "/embed.html?src=" + src)).ok);
        // 等子框架进快照（跨源 iframe 是另一个进程，地址是它自己的）：页签的主框架还在清单里
        long end = System.currentTimeMillis() + 10000;
        String tree = "";
        while (System.currentTimeMillis() < end) {
            ToolResult r = tool.execute(json("action", "ax_snapshot"));
            assertTrue(r.output, r.ok);
            tree = parse(r).get("tree").getAsString();
            if (tree.contains("[frame f1 " + originB() + "/plain.html]") && tree.contains("PLAIN")) break;
            tool.execute(json("action", "wait_selector", "selector", "iframe", "timeoutMs", "200"));
        }
        assertTrue(tree, tree.contains("[frame f1 " + originB() + "/plain.html]") && tree.contains("[f1:e"));
        JsonObject status = status();
        assertEquals(originA() + "/embed.html?src=" + src, pageUrl(status));
        assertTrue(status.toString(), policy(status).get("allowed").getAsBoolean());
        assertTrue("页签上的动作照常", tool.execute(json("action", "ax_snapshot")).ok);
    }

    /** 有上限地等页签自己换到某个源下面（等不到就带着最后一次的 status 让断言失败） */
    private JsonObject awaitPageUnder(String origin) {
        long end = System.currentTimeMillis() + 10000;
        JsonObject last = status();
        while (System.currentTimeMillis() < end && !pageUrl(last).startsWith(origin)) {
            // 等一小会儿；它自己可能先被策略挡下来（导航事件已经到了、页面还没提交），不要紧，下一轮再看
            tool.execute(json("action", "wait_selector", "selector", "body", "timeoutMs", "300"));
            last = status();
        }
        return last;
    }
}
