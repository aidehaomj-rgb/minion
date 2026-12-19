package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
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
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 新窗口 / popup 跟踪不靠 Chrome 的那部分（内网浏览器方案 BR4）：用 MockWebServer 模拟浏览器级调试端点，走选择器路径的 click。
 * 点「#open」时假浏览器报 Target.targetCreated（带 openerId）、/json 清单里多一个页签；页面上的 window.open 观察器由假端点代答。
 * 盯着的是：点击结果带 newTab、被拦的 window.open 报出来、target=_blank 的链接在选择器路径上被明确拒绝、follow、更晚才开的窗口挂在 status 上、
 * switch_tab 认 opener / index。这里不冒充 Chrome：真实 Chrome 上的那一份在 BrowserPopupTest。
 */
public class BrowserPopupFlowTest {
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    /** 一个页签 P1（http://oa/list）；它打开的新页签叫 POP1（http://oa/detail） */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        volatile WebSocket socket;
        /** 接下来点击时开不开新页签 */
        boolean popupOnClick = true;
        /** 开出来的新页签不带 openerId（noopener） */
        boolean openerless;
        /** 新页签一开出来就自己关了（/json 里都没有它） */
        boolean popupDiesAtOnce;
        /** 接下来点击时浏览器顺带起一个 service worker（发现事件里也有它，不是页签） */
        boolean workerOnClick;
        /** 接下来点击时页面有没有「没开成」的 window.open */
        boolean blockedOpen;
        /** 页面上装不上 window.open 观察器 */
        boolean observerBroken;
        volatile boolean popupOpen;
        /** 观察器里记着的、这次点击的那次 window.open 开没开成 */
        volatile Boolean lastOpen;

        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public synchronized void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(new Cmd(sessionId, method, params));
            reply(ws, msg, sessionId, answer(sessionId, method, params));
            // 回执之后才报「新页签开出来了」：和真实浏览器一样，targetCreated 在点击之后到
            if ("Runtime.evaluate".equals(method) && (popupOnClick || workerOnClick) && expression(params).contains("e.click();")) {
                lastOpen = popupOnClick;
                popupOnClick = false;
                JsonObject created = new JsonObject();
                created.addProperty("method", "Target.targetCreated");
                JsonObject info = new JsonObject();
                info.addProperty("targetId", "POP1"); info.addProperty("type", workerOnClick ? "service_worker" : "page"); info.addProperty("title", "");
                info.addProperty("url", "http://oa/detail"); info.addProperty("openerId", "P1"); info.addProperty("attached", false);
                if (workerOnClick) { info.remove("openerId"); workerOnClick = false; } else popupOpen = true;
                if (openerless) { info.remove("openerId"); openerless = false; }
                JsonObject p = new JsonObject(); p.add("targetInfo", info);
                created.add("params", p);
                ws.send(created.toString());
                if (popupDiesAtOnce) {
                    popupDiesAtOnce = false;
                    popupOpen = false;
                    JsonObject gone = new JsonObject();
                    gone.addProperty("method", "Target.targetDestroyed");
                    JsonObject g = new JsonObject(); g.addProperty("targetId", "POP1");
                    gone.add("params", g);
                    ws.send(gone.toString());
                }
            }
        }

        /** 页面在这次点击之后更晚才开了窗口（定时器里的 window.open） */
        synchronized void openPopupLater() {
            popupOpen = true;
            JsonObject created = new JsonObject();
            created.addProperty("method", "Target.targetCreated");
            JsonObject info = new JsonObject();
            info.addProperty("targetId", "POP1"); info.addProperty("type", "page"); info.addProperty("title", "详情");
            info.addProperty("url", "http://oa/detail"); info.addProperty("openerId", "P1"); info.addProperty("attached", false);
            JsonObject p = new JsonObject(); p.add("targetInfo", info);
            created.add("params", p);
            socket.send(created.toString());
        }

        /** 刚才那个新页签自己关了 */
        synchronized void closePopup() {
            popupOpen = false;
            JsonObject gone = new JsonObject();
            gone.addProperty("method", "Target.targetDestroyed");
            JsonObject p = new JsonObject(); p.addProperty("targetId", "POP1");
            gone.add("params", p);
            socket.send(gone.toString());
        }

        private void reply(WebSocket ws, JsonObject request, String sessionId, JsonObject result) {
            JsonObject resp = new JsonObject();
            resp.addProperty("id", request.get("id").getAsInt());
            if (!sessionId.isEmpty()) resp.addProperty("sessionId", sessionId);
            resp.add("result", result);
            ws.send(resp.toString());
        }

        /** /json 清单（浏览器自己报的那份） */
        synchronized String pages() {
            JsonArray pages = new JsonArray();
            JsonObject p1 = new JsonObject(); p1.addProperty("id", "P1"); p1.addProperty("type", "page"); p1.addProperty("title", "列表"); p1.addProperty("url", "http://oa/list");
            pages.add(p1);
            if (popupOpen) {
                JsonObject pop = new JsonObject(); pop.addProperty("id", "POP1"); pop.addProperty("type", "page"); pop.addProperty("title", "详情"); pop.addProperty("url", "http://oa/detail");
                pages.add(pop);
            }
            return pages.toString();
        }

        private String expression(JsonObject params) {
            return params.has("expression") && !params.get("expression").isJsonNull() ? params.get("expression").getAsString() : "";
        }

        /** CDP 求值的结果体：{result:{value:…}} */
        private JsonObject evaluateValue(JsonElement value) {
            JsonObject result = new JsonObject();
            result.add("value", value);
            JsonObject r = new JsonObject();
            r.add("result", result);
            return r;
        }

        private JsonObject answer(String sessionId, String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                JsonObject o = new JsonObject(); o.addProperty("targetId", "P1"); o.addProperty("type", "page"); o.addProperty("url", "http://oa/list");
                infos.add(o);
                if (popupOpen) { JsonObject pop = new JsonObject(); pop.addProperty("targetId", "POP1"); pop.addProperty("type", "page"); pop.addProperty("url", "http://oa/detail"); pop.addProperty("openerId", "P1"); infos.add(pop); }
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "POP1".equals(params.has("targetId") ? params.get("targetId").getAsString() : "") ? "S-POP1" : "S-P1");
            } else if ("Target.closeTarget".equals(method)) {
                r.addProperty("success", true);
            } else if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F1");
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F1"); frame.addProperty("url", "S-POP1".equals(sessionId) ? "http://oa/detail" : "http://oa/list");
                JsonObject tree = new JsonObject(); tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = expression(params);
                JsonElement value = new JsonPrimitive(true);
                if (expression.contains("__minionOpenLog.slice(")) {            // 读观察器：这次点击之后那次 window.open 开没开成
                    JsonArray calls = new JsonArray();
                    if (blockedOpen || Boolean.TRUE.equals(lastOpen)) {
                        JsonObject call = new JsonObject(); call.addProperty("url", "http://oa/detail"); call.addProperty("opened", !blockedOpen); calls.add(call);
                    }
                    value = calls;
                } else if (expression.contains("window.__minionOpenLog")) {    // 装观察器：回「里面已经有几条」
                    value = new JsonPrimitive(observerBroken ? -1 : 0);
                } else if (expression.contains("e.tagName==='A'")) {           // 选择器点中的是不是会在新窗口打开的链接（只有 #blank 是）
                    JsonObject answerObject = new JsonObject();
                    answerObject.addProperty("minionNewWindow", expression.contains("\"#blank\"") ? "http://oa/detail" : "");
                    value = answerObject;
                } else if (expression.contains("hitText") && expression.contains("hitSelector")) {
                    JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                    probe.addProperty("text", "打开"); probe.addProperty("hitText", "");
                    probe.addProperty("hitSelector", ""); probe.addProperty("submission", false); value = probe;
                } else if (expression.contains("return info;")) {
                    JsonObject scene = new JsonObject();
                    scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "列表"); scene.addProperty("url", "S-POP1".equals(sessionId) ? "http://oa/detail" : "http://oa/list");
                    boolean present = !expression.contains("\"#missing\"");
                    scene.addProperty("visible", present); scene.addProperty("interactive", present); scene.addProperty("matches", present ? 1 : 0);
                    scene.addProperty("disabled", false); scene.addProperty("authRequired", false);
                    scene.addProperty("text", !present ? "" : expression.contains("\"#out\"") ? outcome() : "init");
                    value = scene;
                } else if (expression.contains("document.readyState")) value = new JsonPrimitive("complete");
                else if (expression.contains("e.click();")) { clicked = true; value = executedTrue(); }   // 要排在 location.href 前面：点击脚本里也有它
                else if (expression.contains("location.href")) value = new JsonPrimitive("S-POP1".equals(sessionId) ? "http://oa/detail" : "http://oa/list");
                r = evaluateValue(value);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                JsonObject node = new JsonObject();
                node.addProperty("nodeId", "n1"); node.addProperty("ignored", false);
                JsonObject role = new JsonObject(); role.addProperty("value", "button"); node.add("role", role);
                JsonObject name = new JsonObject(); name.addProperty("value", "打开详情"); node.add("name", name);
                node.addProperty("backendDOMNodeId", 21);
                JsonArray nodes = new JsonArray(); nodes.add(node);
                r.add("nodes", nodes);
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 1280); viewport.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", viewport);
            }
            return r;
        }

        volatile boolean clicked;

        /** 点击脚本的返回：{executed:true} */
        private JsonObject executedTrue() {
            JsonObject value = new JsonObject();
            value.addProperty("executed", true);
            return value;
        }

        /** #out 里的文字：点过之后是 done */
        private String outcome() { return clicked ? "done" : "init"; }

        int count(String needle) {
            int n = 0;
            synchronized (commands) {
                for (Cmd c : commands)
                    if (c.params.has("expression") && c.params.get("expression").getAsString().contains(needle)) n++;
            }
            return n;
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private MockWebServer browser;
    private FakeBrowser fake;
    private BrowserSession session;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @Before public void connectToFakeBrowser() throws Exception {
        browser = new MockWebServer();
        fake = new FakeBrowser();
        browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() { return fake.pages(); }
        }, new CdpClient(3000, 3000));
        manager = BrowserManager.ofSession(session);
        tool = new BrowserActionTool(manager, new Workspace(tmp.newFolder("ws").toString()));
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", "http://oa/list"));
        if (!opened.ok) fail("open: " + opened.output);
    }

    @After public void disconnect() throws Exception { session.close(); browser.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private JsonObject parse(ToolResult r) {
        try { return new JsonParser().parseString(r.output).getAsJsonObject(); }
        catch (RuntimeException notJson) { throw new AssertionError("工具结果不是 JSON: " + r.output, notJson); }
    }

    /** 选择器路径点「#open」，回执要的是 #out 里出现 receiptText */
    private ToolResult click(String selector, String... extra) {
        JsonObject args = json("action", "click", "selector", selector, "expectedVersion", "pv", "receiptSelector", "#out", "receiptText", "done");
        for (int i = 0; i < extra.length; i += 2) args.addProperty(extra[i], extra[i + 1]);
        return tool.execute(args);
    }

    @Test public void aClickThatOpensANewTabReportsItAndTheOpenerStaysPut() {
        String opener = parse(tool.execute(json("action", "status"))).get("tab").getAsString();
        ToolResult clicked = click("#open");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        JsonObject newTab = out.getAsJsonObject("newTab");
        assertNotNull("点击结果要带 newTab：" + clicked.output, newTab);
        assertEquals("POP1", newTab.get("targetId").getAsString());
        assertEquals("http://oa/detail", newTab.get("url").getAsString());
        assertEquals("新页签记得是谁打开的", opener, newTab.get("openerId").getAsString());
        assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("switch_tab"));
        assertFalse("开成了的 window.open 不算被拦：" + clicked.output, out.has("popupBlocked"));
        assertEquals("默认不跟过去", opener, parse(tool.execute(json("action", "status"))).get("tab").getAsString());
        String tabs = tool.execute(json("action", "tabs")).output;
        assertTrue(tabs, tabs.contains("POP1") && tabs.contains("opener=" + opener));
        assertTrue("没带 opener 的页签那一行不多东西：" + tabs, tabs.contains("P1  列表  http://oa/list\n"));
    }

    @Test public void aServiceWorkerThatShowsUpIsNotMistakenForANewTab() {
        // 发现事件里不只有页签（内置扩展的 service worker、地址栏下拉……）：只认 type=page
        fake.popupOnClick = false;
        fake.workerOnClick = true;
        ToolResult clicked = click("#open");
        assertTrue(clicked.output, clicked.ok);
        assertFalse("service worker 不是新页签：" + clicked.output, parse(clicked).has("newTab"));
    }

    @Test public void aNewTabWithoutAnOpenerIsStillReportedWhenItIsTheOnlyNewOne() {
        // rel=noopener 的链接开出来的页签不带 openerId：窗口里只新开了它一个，就算在这次点击头上，但要标明是推断的
        fake.openerless = true;
        ToolResult clicked = click("#open");
        assertTrue(clicked.output, clicked.ok);
        JsonObject newTab = parse(clicked).getAsJsonObject("newTab");
        assertNotNull(clicked.output, newTab);
        assertEquals("POP1", newTab.get("targetId").getAsString());
        assertTrue("没有 openerId，是按「只有它一个」推断的：" + newTab, newTab.get("inferred").getAsBoolean());
        assertFalse(newTab.has("openerId"));
    }

    @Test public void theSameNewTabIsNotReportedTwice() {
        assertTrue(click("#open").ok);
        ToolResult again = click("#open");
        assertTrue(again.output, again.ok);
        assertFalse("同一个新页签只在开出来那次报：" + again.output, parse(again).has("newTab"));
        assertFalse("status 也不重复报", parse(tool.execute(json("action", "status"))).has("newTabs"));
    }

    @Test public void aBlockedWindowOpenIsReportedWithTheNativeClickHint() {
        fake.popupOnClick = false;
        fake.blockedOpen = true;
        ToolResult clicked = click("#open");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        assertFalse(out.has("newTab"));
        JsonArray blocked = out.getAsJsonArray("popupBlocked");
        assertNotNull("被拦的 window.open 要报出来：" + clicked.output, blocked);
        assertEquals(1, blocked.size());
        assertEquals("http://oa/detail", blocked.get(0).getAsJsonObject().get("url").getAsString());
        assertTrue(out.get("popupHint").getAsString(), out.get("popupHint").getAsString().contains("脚本点击") && out.get("popupHint").getAsString().contains("ax_click"));
        assertEquals("点击脚本只发了一次", 1, fake.count("e.click();"));
    }

    @Test public void whenTheObserverCannotBeInstalledNothingIsClaimedAboutBlocking() {
        fake.popupOnClick = false;
        fake.blockedOpen = true;
        fake.observerBroken = true;
        ToolResult clicked = click("#open");
        assertTrue(clicked.output, clicked.ok);
        assertFalse("观察器装不上就不知道有没有被拦，不能瞎报：" + clicked.output, parse(clicked).has("popupBlocked"));
    }

    @Test public void aLinkThatOpensANewWindowIsRefusedOnTheSelectorPath() {
        ToolResult link = click("#blank");
        assertFalse("脚本点击带不动新窗口链接，不能当成成功：" + link.output, link.ok);
        assertTrue(link.output, link.output.contains("target=_blank") && link.output.contains("http://oa/detail") && link.output.contains("ax_click") && link.output.contains("未执行"));
        assertEquals("没有往页面上发点击", 0, fake.count("e.click();"));
        assertEquals("ready", parse(tool.execute(json("action", "status"))).get("status").getAsString());
    }

    @Test public void followSwitchesToTheNewTab() {
        ToolResult clicked = click("#open", "follow", "true");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        assertTrue(out.toString(), out.get("followed").getAsBoolean());
        assertEquals("POP1", parse(tool.execute(json("action", "status"))).get("tab").getAsString());
        assertTrue(new BrowserTool(manager).execute(json("action", "status")).output.contains("http://oa/detail"));
    }

    @Test public void followDoesNotTurnASuccessfulClickIntoAFailureWhenTheNewTabIsAlreadyGone() {
        // 新页签一开出来就自己关了：点击是成功的，只是跟不过去——如实说，不能报成失败让模型再点一遍
        fake.popupDiesAtOnce = true;
        ToolResult clicked = click("#open", "follow", "true");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        JsonObject newTab = out.getAsJsonObject("newTab");
        assertNotNull(out.toString(), newTab);
        assertTrue("要说明它已经关了：" + newTab, newTab.get("closed").getAsBoolean());
        assertTrue(out.get("hint").getAsString(), out.get("hint").getAsString().contains("自己关掉"));
        assertFalse(out.get("followed").getAsBoolean());
        assertTrue(out.toString(), out.get("followError").getAsString().contains("标签页不存在"));
        assertEquals("没有从原来的页签上挪走", "P1", parse(tool.execute(json("action", "status"))).get("tab").getAsString());
    }

    @Test public void aWindowThatOpenedAndClosedBetweenActionsIsNotReportedByStatus() throws Exception {
        // 两次动作之间开了一下又关了的窗口没什么可操作的：status 不拿它打扰模型
        fake.popupOnClick = false;
        assertTrue(click("#open").ok);
        fake.openPopupLater();
        fake.closePopup();
        Thread.sleep(200);
        assertFalse(parse(tool.execute(json("action", "status"))).has("newTabs"));
    }

    @Test public void aPopupThatOpensLaterIsReportedOnceByStatus() throws Exception {
        fake.popupOnClick = false;
        assertTrue(click("#open").ok);
        assertFalse("点的时候没开新页签", parse(click("#open")).has("newTab"));
        fake.openPopupLater();
        // 事件是读线程异步登记的：有上限地等 status 把它报出来
        JsonObject state = null;
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end) {
            state = parse(tool.execute(json("action", "status")));
            if (state.has("newTabs")) break;
            Thread.sleep(20);
        }
        JsonArray late = state == null ? null : state.getAsJsonArray("newTabs");
        assertNotNull("更晚才开的窗口挂在 status 上：" + state, late);
        assertEquals(1, late.size());
        assertEquals("POP1", late.get(0).getAsJsonObject().get("targetId").getAsString());
        assertTrue(state.get("newTabHint").getAsString(), state.get("newTabHint").getAsString().contains("switch_tab"));
        assertFalse("报过一次就不再报", parse(tool.execute(json("action", "status"))).has("newTabs"));
    }

    @Test public void switchTabUnderstandsOpenerAndIndexAndSaysWhatIsMissing() {
        assertTrue(click("#open").ok);
        ToolResult byOpener = tool.execute(json("action", "switch_tab", "opener", "P1"));
        assertTrue(byOpener.output, byOpener.ok);
        assertTrue(byOpener.output, byOpener.output.contains("POP1") && byOpener.output.contains("http://oa/detail"));
        assertEquals("POP1", parse(tool.execute(json("action", "status"))).get("tab").getAsString());
        assertTrue(tool.execute(json("action", "switch_tab", "index", "1")).output.contains("已切换"));
        ToolResult missing = tool.execute(json("action", "switch_tab", "index", "9"));
        assertFalse(missing.output, missing.ok);
        assertTrue(missing.output, missing.output.contains("第 9 个"));
        ToolResult nothing = tool.execute(json("action", "switch_tab", "opener", "nobody"));
        assertFalse(nothing.output, nothing.ok);
        assertTrue(nothing.output, nothing.output.contains("没有由 nobody 打开的新页签"));
        ToolResult neither = tool.execute(json("action", "switch_tab"));
        assertFalse(neither.output, neither.ok);
        assertTrue(neither.output, neither.output.contains("需要 targetId"));
    }

    @Test public void aClickThatOpensNothingCarriesNoPopupFields() {
        fake.popupOnClick = false;
        ToolResult clicked = click("#open");
        assertTrue(clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        assertFalse(out.has("newTab"));
        assertFalse(out.has("popupBlocked"));
        assertFalse(out.has("hint"));
        // 观察器该装的装了、该读的读了（各一次），只是读出来没有「没开成」的调用
        assertEquals(1, fake.count("window.__minionOpenLog.length"));
        assertEquals(1, fake.count("__minionOpenLog.slice("));
    }
}
