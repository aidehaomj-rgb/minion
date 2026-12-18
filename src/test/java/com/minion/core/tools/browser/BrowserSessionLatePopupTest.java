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
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/**
 * 「上一次动作之后更晚才开的新窗口挂在 status 上」（内网浏览器方案 BR4）里不靠真浏览器的那一段：新页签刚建出来时
 * Chrome 报的地址是空的（{@code Target.targetCreated}），随后 {@code Target.targetInfoChanged} 才补上。
 * status 只补报一次，所以不能拿空地址把这一次用掉——真浏览器上的 BrowserPopupTest.aPopupOpenedLaterByATimerShowsUpOnTheNextStatus
 * 曾经因此偶发失败（2026-12-18，状态里带着 url 为空的新窗口）。这里用 MockWebServer 当浏览器级调试端点，发现事件由用例直接喂给会话。
 */
public class BrowserSessionLatePopupTest {
    private MockWebServer browser;
    private BrowserSession session;
    /** 会话登记在连接上的 target 发现监听（enableTargetDiscovery 里设的那个） */
    private CdpClient.TargetListener discovery;

    /** 最小化的假浏览器：一个页签 P1，打开地址、附着、问 frame 树和页面状态都答得上来 */
    private static final class FakeBrowser extends WebSocketListener {
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            JsonObject result = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                infos.add(page("P1", "http://oa/top", ""));
                result.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                result.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            } else if ("Page.navigate".equals(method)) {
                result.addProperty("frameId", "F-P1");
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-P1");
                frame.addProperty("url", "http://oa/top");
                JsonObject tree = new JsonObject();
                tree.add("frame", frame);
                result.add("frameTree", tree);
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject remote = new JsonObject();
                if (expression.contains("return info;")) {
                    JsonObject scene = new JsonObject();
                    scene.addProperty("pageVersion", "pv");
                    scene.addProperty("title", "t");
                    scene.addProperty("url", "http://oa/top");
                    scene.addProperty("visible", true);
                    scene.addProperty("interactive", true);
                    scene.addProperty("matches", 1);
                    scene.addProperty("disabled", false);
                    scene.addProperty("authRequired", false);
                    scene.addProperty("text", "ok");
                    remote.add("value", scene);
                } else if (expression.contains("document.readyState")) remote.addProperty("value", "complete");
                else if (expression.contains("location.href")) remote.addProperty("value", "http://oa/top");
                else remote.addProperty("value", true);
                result.add("result", remote);
            }
            JsonObject reply = new JsonObject();
            reply.addProperty("id", msg.get("id").getAsInt());
            if (!sessionId.isEmpty()) reply.addProperty("sessionId", sessionId);
            reply.add("result", result);
            ws.send(reply.toString());
        }
    }

    private static JsonObject page(String id, String url, String opener) {
        JsonObject info = new JsonObject();
        info.addProperty("targetId", id);
        info.addProperty("type", "page");
        info.addProperty("url", url);
        info.addProperty("title", "");
        if (!opener.isEmpty()) info.addProperty("openerId", opener);
        return info;
    }

    @Before public void connectToTheFakeBrowser() throws Exception {
        browser = new MockWebServer();
        browser.enqueue(new MockResponse().withWebSocketUpgrade(new FakeBrowser()));
        browser.start();
        CdpClient client = new CdpClient(3000, 3000) {
            @Override public void setTargetListener(TargetListener listener) { discovery = listener; super.setTargetListener(listener); }
        };
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
            @Override public String pageEndpoint() { throw new IllegalStateException("有浏览器级端点时不该退回直连页面端点"); }
        }, client);
        session.open("http://oa/top");
        assertNotNull("连上浏览器级端点时会打开 target 发现", discovery);
        assertEquals("P1", session.currentTabId());
        assertTrue("一开始没有晚开的新窗口", session.pendingPopups().size() == 0);
    }

    @After public void disconnect() throws Exception { session.close(); browser.shutdown(); }

    /** 新页签刚建出来、地址还是空的：这一次 status 先不报它（不把「只报一次」用在一个空地址上）；地址到了再报，而且只报一次 */
    @Test public void aLatePopupIsReportedOnceItsAddressIsKnownAndOnlyOnce() throws Exception {
        discovery.targetCreated(page("P9", "", "P1"));
        assertEquals("地址还没到：先不报", 0, session.pendingPopups().size());

        discovery.targetInfoChanged(page("P9", "http://127.0.0.1:9/plain.html", "P1"));
        JsonArray late = session.pendingPopups();
        assertEquals(1, late.size());
        JsonObject popup = late.get(0).getAsJsonObject();
        assertEquals("P9", popup.get("targetId").getAsString());
        assertEquals("http://127.0.0.1:9/plain.html", popup.get("url").getAsString());
        assertEquals("P1", popup.get("openerId").getAsString());
        assertEquals("报过一次就不再报", 0, session.pendingPopups().size());
    }

    /** 地址已经到了才第一次看到它（点击之后隔了一会儿才 status）：照旧报一次 */
    @Test public void aLatePopupThatAlreadyHasItsAddressIsReportedRightAway() throws Exception {
        discovery.targetCreated(page("P9", "", "P1"));
        discovery.targetInfoChanged(page("P9", "http://127.0.0.1:9/plain.html", "P1"));
        assertEquals(1, session.pendingPopups().size());
        assertEquals(0, session.pendingPopups().size());
    }

    /** 别的页签开的新窗口、不是新窗口的 target：都不算 */
    @Test public void windowsOpenedByOtherTabsAreNotMine() throws Exception {
        discovery.targetCreated(page("P9", "", "P2"));
        discovery.targetInfoChanged(page("P9", "http://127.0.0.1:9/plain.html", "P2"));
        assertEquals(0, session.pendingPopups().size());
    }
}
