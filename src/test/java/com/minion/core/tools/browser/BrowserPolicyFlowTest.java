package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 站点策略在会话里的把关，用 MockWebServer 模拟「浏览器级调试端点」回放 CDP（内网浏览器方案 BR8）：不连真实 Chrome、不访问外网。
 * 这里验的是真实 Chrome 上碰不稳定的那几样：一连上就在被拒的站点上、导航事件和子框架 / 跨进程 iframe 的会话、
 * 重定向之后落地地址的把关、切页签之前的把关、CdpClient 只把主框架的导航告诉监听者。真实浏览器上的端到端结果在 BrowserSitePolicyTest。
 */
public class BrowserPolicyFlowTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String GOOD = "http://oa.corp/", EVIL = "http://evil.corp/x";
    private MockWebServer cdp;
    private FakeBrowser browser;
    private BrowserSession session;
    private CdpClient client;

    /** 假浏览器：两个页签 P1 / P2（各带一个跨进程 iframe 的会话）。地址按 {@link #urlOf} 给，location.href 按 {@link #location} 给 */
    private final class FakeBrowser extends WebSocketListener {
        final Map<String, String> urlOf = Collections.synchronizedMap(new LinkedHashMap<String, String>());
        volatile String location = GOOD;
        /** Page.navigate 之后 location.href 变成它（模拟重定向）；null = 不变 */
        volatile String navigateLandsOn;
        final List<String> commands = Collections.synchronizedList(new ArrayList<String>());
        volatile WebSocket socket;
        /** 服务端这一侧的握手完成了（客户端 connect 回来的时候这边不一定已经 onOpen） */
        final CountDownLatch opened = new CountDownLatch(1);
        FakeBrowser() { urlOf.put("P1", GOOD); urlOf.put("P2", GOOD + "two"); }
        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; opened.countDown(); }
        void awaitOpen() throws InterruptedException { assertTrue("假浏览器没有接下这条连接", opened.await(5, TimeUnit.SECONDS)); }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") && !msg.get("sessionId").isJsonNull() ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(sessionId + "|" + method);
            JsonObject resp = new JsonObject();
            resp.addProperty("id", msg.get("id").getAsInt());
            resp.add("result", answer(sessionId, method, params, ws));
            ws.send(resp.toString());
        }
        JsonObject answer(String sessionId, String method, JsonObject params, WebSocket ws) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                synchronized (urlOf) { for (Map.Entry<String, String> e : urlOf.entrySet()) infos.add(info(e.getKey(), e.getValue())); }
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            } else if ("Target.setAutoAttach".equals(method)) {
                // 浏览器把这个页签的跨进程 iframe 挂上来：它有自己的会话 S-IF1，target 的类型是 iframe（不是 page）——
                // BrowserSession 只把 iframe 类型的会话登记到页签名下，报成 page 的话这个会话它根本不认
                JsonObject event = new JsonObject();
                event.addProperty("method", "Target.attachedToTarget");
                event.addProperty("sessionId", sessionId);
                JsonObject p = new JsonObject(); p.addProperty("sessionId", "S-IF1"); p.add("targetInfo", info("IF1", "about:blank", "iframe"));
                event.add("params", p);
                ws.send(event.toString());
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject value = new JsonObject();
                if (expression.contains("location.href")) value.addProperty("value", location);
                else if (expression.contains("readyState")) value.addProperty("value", "complete");
                else value.addProperty("value", 1);
                r.add("result", value);
            } else if ("Page.navigate".equals(method) && navigateLandsOn != null) location = navigateLandsOn;
            return r;
        }
        JsonObject info(String id, String url) { return info(id, url, "page"); }
        JsonObject info(String id, String url, String type) {
            JsonObject o = new JsonObject(); o.addProperty("targetId", id); o.addProperty("type", type); o.addProperty("url", url);
            return o;
        }
        /** 一条页面事件（带会话 id；单引号写 JSON） */
        void event(String sessionId, String method, String params) {
            JsonObject o = new JsonObject();
            o.addProperty("method", method);
            o.addProperty("sessionId", sessionId);
            o.add("params", JsonParser.parseString(params.replace("'", "\"")).getAsJsonObject());
            socket.send(o.toString());
        }
        int count(String command) {
            int n = 0;
            synchronized (commands) { for (String c : commands) if (c.equals(command)) n++; }
            return n;
        }
    }

    private String endpoint() { return cdp.url("/devtools/browser/b1").toString().replace("http:", "ws:"); }

    /** 连到假浏览器的启动器：/json 列表按假浏览器里的地址给 */
    private ChromeLauncher launcher() {
        return new ChromeLauncher("", 1, tmp.getRoot().toPath().toAbsolutePath(), false, 100) {
            @Override public String browserEndpoint() { return endpoint(); }
            @Override public String pagesJson() {
                JsonArray pages = new JsonArray();
                synchronized (browser.urlOf) {
                    for (Map.Entry<String, String> e : browser.urlOf.entrySet()) {
                        JsonObject p = new JsonObject(); p.addProperty("id", e.getKey()); p.addProperty("type", "page");
                        p.addProperty("url", e.getValue()); p.addProperty("title", e.getKey()); p.addProperty("webSocketDebuggerUrl", "ws://x/devtools/page/" + e.getKey());
                        pages.add(p);
                    }
                }
                return pages.toString();
            }
        };
    }

    @Before public void setup() throws Exception {
        browser = new FakeBrowser();
        cdp = new MockWebServer();
        cdp.enqueue(new MockResponse().withWebSocketUpgrade(browser));
        cdp.start();
        client = new CdpClient(3000, 3000);
        session = new BrowserSession(launcher(), client);
    }

    @After public void teardown() throws Exception { client.disconnect(); cdp.shutdown(); }

    /** 发一条事件，再等一条命令往返：事件的回包排在命令前面，命令回来时事件一定处理过了 */
    private void emit(String sessionId, String method, String params) throws Exception {
        browser.awaitOpen();
        browser.event(sessionId, method, params);
        client.command(CdpClient.BROWSER, "Browser.getVersion", new JsonObject());
    }

    private void policy(String allowed) { session.setPolicy(BrowserPolicy.parse(allowed, "", "")); }

    /**
     * open 的回执（浏览器对标优化 P0-4，2026-12-25）：第一行还是原来那句「已打开: 地址」——地址是真正落地的那个；
     * 第二行是结构化的落地信息（status / url / targetId / readyState …）。站点策略那几条断言原样不动
     */
    private static void assertOpened(String landed, String opened) {
        String[] lines = opened.split("\n");
        assertEquals("已打开: " + landed, lines[0]);
        JsonObject receipt = JsonParser.parseString(lines[lines.length - 1]).getAsJsonObject();
        assertEquals("opened", receipt.get("status").getAsString());
        assertEquals(landed, receipt.get("url").getAsString());
        assertEquals("动作落在哪个页签上要写明", "P1", receipt.get("targetId").getAsString());
        assertTrue(receipt.toString(), receipt.get("complete").getAsBoolean());
    }

    private static void assertRefused(IOException e, String... words) {
        for (String word : words) assertTrue(e.getMessage(), e.getMessage().contains(word));
    }

    // ===================== CdpClient：只报主框架 =====================

    @Test public void onlyMainFrameNavigationsReachTheListenerAndEventsAreStillBuffered() throws Exception {
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch got = new CountDownLatch(2);
        client.setNavigationListener(new CdpClient.NavigationListener() {
            @Override public void mainFrameNavigated(String sessionId, String frameId, String url) { seen.add(sessionId + "|" + frameId + "|" + url); got.countDown(); }
        });
        client.connect(endpoint());
        browser.awaitOpen();
        client.setDefaultSession("S-P1");   // 事件查询只看默认会话的
        browser.event("S-P1", "Page.frameNavigated", "{'frame':{'id':'F1','url':'http://a.corp/one'}}");
        browser.event("S-P1", "Page.frameNavigated", "{'frame':{'id':'F2','parentId':'F1','url':'http://b.corp/two'}}");   // 子框架
        browser.event("S-P1", "Page.navigatedWithinDocument", "{'frameId':'F1','url':'http://a.corp/one#x'}");
        browser.event("S-P1", "Page.frameNavigated", "{'frame':{'id':'F3','url':''}}");                                      // 没地址
        browser.event("S-P1", "Page.frameNavigated", "{'frame':{'id':'F4','url':'http://c.corp/four'}}");
        assertTrue("两条主框架的导航到了", got.await(5, TimeUnit.SECONDS));
        client.command(CdpClient.BROWSER, "Browser.getVersion", new JsonObject());
        assertEquals(Arrays.asList("S-P1|F1|http://a.corp/one", "S-P1|F4|http://c.corp/four"), seen);
        assertEquals("四条导航事件（含子框架的和没地址的）照旧进事件缓冲", 4, client.events("Page.frameNavigated").size());
    }

    @Test public void aListenerThatThrowsDoesNotBreakTheReaderThread() throws Exception {
        client.setNavigationListener(new CdpClient.NavigationListener() {
            @Override public void mainFrameNavigated(String sessionId, String frameId, String url) { throw new IllegalStateException("bug"); }
        });
        client.connect(endpoint());
        browser.awaitOpen();
        browser.event("S-P1", "Page.frameNavigated", "{'frame':{'id':'F1','url':'http://a.corp/'}}");
        assertNotNull("读线程还活着：后面的命令照常回来", client.command(CdpClient.BROWSER, "Browser.getVersion", new JsonObject()));
    }

    // ===================== 会话：地址跟着页签走 =====================

    @Test public void theFirstActionOnATabThatIsAlreadyOnADeniedOriginIsRefused() throws Exception {
        browser.urlOf.put("P1", EVIL);
        policy(GOOD);
        try { session.evaluate("1"); fail("一连上就在被拒的站点上：第一个动作就该被拒"); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝", "http://evil.corp"); }
        // 离开的路一直在：open 到清单里的站点照常，之后的动作也照常
        browser.location = GOOD + "home";
        assertOpened(GOOD + "home", session.open(GOOD + "away"));
        assertEquals("1", session.evaluate("1"));
    }

    @Test public void mainFrameNavigationEventsMoveTheTabAndSubFramesDoNot() throws Exception {
        policy(GOOD);
        assertEquals("1", session.evaluate("1"));
        // 跨进程 iframe 的会话上来了（S-IF1，登记在 P1 名下）：它自己的「主框架」导航不算页签换站点
        assertTrue(browser.commands.contains("S-P1|Target.setAutoAttach"));
        emit("S-IF1", "Page.frameNavigated", "{'frame':{'id':'IF-F1','url':'" + EVIL + "'}}");
        emit("S-P1", "Page.frameNavigated", "{'frame':{'id':'F-SUB','parentId':'F1','url':'" + EVIL + "'}}");   // 进程内子框架
        assertEquals("子框架换了地址，页签还在清单里的站点上", "1", session.evaluate("1"));
        emit("S-P1", "Page.frameNavigated", "{'frame':{'id':'F1','url':'" + EVIL + "'}}");
        try { session.evaluate("1"); fail("页签主框架换到了清单之外"); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝", "http://evil.corp", "allowedOrigins"); }
        assertEquals("http://evil.corp", session.currentOrigin());
        // 只读的 status 不受限制，并把原因带出来
        assertTrue(session.pageInfo(), session.pageInfo().contains("站点策略拒绝") && session.pageInfo().contains("http://evil.corp"));
        String refusal = session.policyRefusal();
        assertNotNull("被拒的页面在 status 里带着原因", refusal);
        assertEquals("站点策略拒绝：当前站点 http://evil.corp 不在 browser.allowedOrigins 里", refusal.replaceAll("（.*$", ""));
        emit("S-P1", "Page.frameNavigated", "{'frame':{'id':'F1','url':'" + GOOD + "'}}");
        assertEquals("1", session.evaluate("1"));
    }

    @Test public void targetInfoChangesAlsoMoveTheTab() throws Exception {
        policy(GOOD);
        assertEquals("1", session.evaluate("1"));
        emit("", "Target.targetInfoChanged", "{'targetInfo':{'targetId':'P1','type':'page','url':'" + EVIL + "'}}");
        try { session.evaluate("1"); fail(); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝"); }
    }

    @Test public void aRedirectThatLandsOutsideTheAllowListRefusesTheOpenAndFreezesThePage() throws Exception {
        policy(GOOD);
        browser.navigateLandsOn = EVIL;
        try { session.open(GOOD + "login"); fail("重定向到了清单之外"); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝", "http://evil.corp", "allowedOrigins"); }
        try { session.evaluate("1"); fail(); }
        catch (IOException frozen) { assertRefused(frozen, "站点策略拒绝"); }
        // 从被拒的页面上 open 离开照常；清单之内的重定向、不重定向的 open 都照常
        browser.navigateLandsOn = GOOD + "home";
        assertOpened(GOOD + "home", session.open(GOOD + "away"));
        assertEquals("1", session.evaluate("1"));
    }

    @Test public void openToADeniedAddressNeverReachesTheBrowser() throws Exception {
        policy(GOOD);
        try { session.open(EVIL); fail(); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝", "http://evil.corp"); }
        try { session.createTab(EVIL); fail(); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝"); }
        assertEquals("没有发出导航、也没有开新页签，连浏览器都还没连", 0, browser.commands.size());
        assertEquals("1", session.evaluate("1"));
    }

    @Test public void switchingToATabKnownToBeDeniedIsRefusedBeforeSwitching() throws Exception {
        policy(GOOD);
        assertEquals("1", session.evaluate("1"));
        int attaches = browser.count("|Target.attachToTarget");
        browser.urlOf.put("P2", EVIL);
        emit("", "Target.targetInfoChanged", "{'targetInfo':{'targetId':'P2','type':'page','url':'" + EVIL + "'}}");
        try { session.switchTab("P2"); fail(); }
        catch (IOException refused) { assertRefused(refused, "站点策略拒绝", "http://evil.corp"); }
        assertEquals("没切过去：没有附着 P2", attaches, browser.count("|Target.attachToTarget"));
        assertEquals("1", session.evaluate("1"));
        String tabs = session.tabs();
        assertTrue(tabs, tabs.contains(EVIL) && tabs.contains("站点策略拒绝"));
        assertEquals("P1 那一行不带标记", 1, tabs.split("站点策略拒绝", -1).length - 1);
    }

    @Test public void withoutAPolicyEverythingIsOpenIncludingAnUnknownAddress() throws Exception {
        assertEquals("1", session.evaluate("1"));
        emit("S-P1", "Page.frameNavigated", "{'frame':{'id':'F1','url':'" + EVIL + "'}}");
        assertEquals("1", session.evaluate("1"));
        browser.navigateLandsOn = EVIL;
        assertOpened(GOOD + "x", session.open(GOOD + "x"));
        assertEquals("1", session.evaluate("1"));
        assertFalse(session.pageInfo().contains("站点策略"));
        assertNull(session.policyRefusal());
    }
}
