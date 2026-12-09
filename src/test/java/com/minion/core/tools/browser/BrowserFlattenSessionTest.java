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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 用 MockWebServer 模拟「浏览器级调试端点」：不需要真实 Chrome 就能验证扁平化附着下的
 * 跨 frame 快照、原生点击的坐标换算、frame 版本拦截与页签绑定。真实浏览器上的端到端结果在
 * BrowserIframeAndCdpInputTest；这里既不冒充 Chrome，也不代表 Win7 实机通过。
 */
public class BrowserFlattenSessionTest {
    /** 记下的一条 CDP 命令：会话、方法、参数 */
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    /**
     * 假浏览器：页签 P1（主框架 F-P1 + 进程内子 frame F1 + 跨进程 iframe IF1）和页签 P2。
     * 主框架一个「提交」按钮(11)，F1 里「姓名」输入框(21)和「保存」按钮(22)，IF1 里「保存」按钮(31)。
     */
    private class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        final List<String> pages = new ArrayList<String>(Arrays.asList("P1", "P2"));
        volatile String frameVersion = "v1";
        volatile boolean clicked;
        private int nextTarget = 3;

        @Override public void onOpen(WebSocket ws, Response response) { }

        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(new Cmd(sessionId, method, params));
            JsonObject resp = new JsonObject();
            resp.addProperty("id", msg.get("id").getAsInt());
            if (!sessionId.isEmpty()) resp.addProperty("sessionId", sessionId);
            resp.add("result", answer(sessionId, method, params, ws));
            ws.send(resp.toString());
        }

        private String targetOf(String sessionId) { return sessionId.substring(2); }

        private JsonObject info(String id, String type) {
            JsonObject o = new JsonObject(); o.addProperty("targetId", id); o.addProperty("type", type); o.addProperty("url", "about:blank");
            return o;
        }

        private JsonObject answer(String sessionId, String method, JsonObject params, WebSocket ws) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                synchronized (pages) { for (String id : pages) infos.add(info(id, "page")); }
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            } else if ("Target.setAutoAttach".equals(method)) {
                // 浏览器把这个页签的跨进程 iframe 挂上来：事件带父会话的 sessionId
                JsonObject event = new JsonObject();
                event.addProperty("method", "Target.attachedToTarget");
                event.addProperty("sessionId", sessionId);
                JsonObject p = new JsonObject(); p.addProperty("sessionId", "S-IF1"); p.add("targetInfo", info("IF1", "iframe"));
                event.add("params", p);
                ws.send(event.toString());
            } else if ("Target.createTarget".equals(method)) {
                String id = "P" + nextTarget++;
                synchronized (pages) { pages.add(id); }
                r.addProperty("targetId", id);
            } else if ("Target.closeTarget".equals(method)) {
                r.addProperty("success", true);
            } else if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F-" + targetOf(sessionId));
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                if ("S-IF1".equals(sessionId)) {
                    // 跨进程 iframe 的根：parentId 指回页签的主框架
                    frame.addProperty("id", "IF1"); frame.addProperty("parentId", "F-P1"); frame.addProperty("url", "http://localhost/oop");
                    JsonObject tree = new JsonObject(); tree.add("frame", frame);
                    r.add("frameTree", tree);
                } else {
                    frame.addProperty("id", "F-" + targetOf(sessionId)); frame.addProperty("url", "http://oa/top");
                    JsonObject child = new JsonObject(); child.addProperty("id", "F1"); child.addProperty("url", "http://oa/frame");
                    JsonObject childNode = new JsonObject(); childNode.add("frame", child);
                    JsonArray children = new JsonArray(); children.add(childNode);
                    JsonObject tree = new JsonObject(); tree.add("frame", frame); tree.add("childFrames", children);
                    r.add("frameTree", tree);
                }
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject result = new JsonObject();
                // 探测脚本里也有 location.href（version() 用它拼版本），所以先认探针
                if (expression.contains("return info;")) {
                    boolean done = expression.contains("\"#done\"");
                    JsonObject scene = new JsonObject();
                    scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "t"); scene.addProperty("url", "http://oa/top");
                    boolean visible = !done || clicked;
                    scene.addProperty("visible", visible); scene.addProperty("interactive", visible); scene.addProperty("matches", 1);
                    scene.addProperty("disabled", false); scene.addProperty("authRequired", false); scene.addProperty("text", done && clicked ? "saved" : "anchor");
                    result.add("value", scene);
                } else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
                else if (expression.contains("location.href")) result.addProperty("value", "http://oa/" + targetOf(sessionId));
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                if ("S-IF1".equals(sessionId)) r = ax(new String[][]{{"o1", "button", "保存", "31"}});
                else if (params.has("frameId")) r = ax(new String[][]{{"c1", "textbox", "姓名", "21"}, {"c2", "button", "保存", "22"}});
                else r = ax(new String[][]{{"m1", "button", "提交", "11"}});
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 1280); viewport.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", viewport);
            } else if ("DOM.resolveNode".equals(method)) {
                JsonObject object = new JsonObject(); object.addProperty("objectId", "obj-" + params.get("backendNodeId").getAsInt());
                r.add("object", object);
            } else if ("Runtime.callFunctionOn".equals(method)) {
                String fn = params.get("functionDeclaration").getAsString();
                String objectId = params.has("objectId") ? params.get("objectId").getAsString() : "";
                JsonObject value = new JsonObject();
                if (fn.startsWith("function(){return {version:")) value.addProperty("version", "v1");
                else if (fn.contains("docVersion:(")) {
                    // F1 里那个「保存」按钮(22) 的文档版本由 frameVersion 控制，别的 frame 一直是 v1
                    value.addProperty("executed", true);
                    value.addProperty("docVersion", "obj-22".equals(objectId) ? frameVersion : "v1");
                } else if (fn.contains("focused:")) {
                    value.addProperty("executed", true);
                    JsonObject rect = new JsonObject(); rect.addProperty("x", 100); rect.addProperty("y", 50); rect.addProperty("width", 80); rect.addProperty("height", 20);
                    value.add("rect", rect);
                } else if (fn.contains("__minionMouseArmed")) value.addProperty("armed", true);         // 鼠标探测：装得上
                else if (fn.contains("__minionMouseHit")) value.addProperty("hit", true);                 // 鼠标探测：事件进得了 frame
                else if (fn.contains("elementFromPoint(Number(x)") || fn.contains("return {hit:h===this}")) value.addProperty("hit", true);
                else { value.addProperty("executed", true); value.addProperty("text", "保存"); clicked = true; }
                JsonObject result = new JsonObject(); result.add("value", value);
                r.add("result", result);
            } else if ("DOM.getBoxModel".equals(method)) {
                // iframe 元素(900) 在页签会话上的内容盒 [500,200]-[800,500]；普通节点 [100,50]-[180,70]
                boolean owner = params.get("backendNodeId").getAsInt() == 900;
                int[] quad = owner ? new int[]{500, 200, 800, 200, 800, 500, 500, 500} : new int[]{100, 50, 180, 50, 180, 70, 100, 70};
                JsonArray content = new JsonArray(); for (int v : quad) content.add(v);
                JsonObject model = new JsonObject(); model.add("content", content);
                r.add("model", model);
            } else if ("DOM.getFrameOwner".equals(method)) {
                r.addProperty("backendNodeId", 900); r.addProperty("nodeId", 1);
            } else if ("Input.dispatchMouseEvent".equals(method)) {
                // 鼠标按下再松开 = 一次点击：之后 #done 出现
                if ("mouseReleased".equals(params.get("type").getAsString())) clicked = true;
            }
            return r;
        }
    }

    private static JsonObject ax(String[][] rows) {
        JsonArray nodes = new JsonArray();
        for (String[] row : rows) {
            JsonObject node = new JsonObject();
            node.addProperty("nodeId", row[0]); node.addProperty("ignored", false);
            JsonObject role = new JsonObject(); role.addProperty("value", row[1]); node.add("role", role);
            JsonObject name = new JsonObject(); name.addProperty("value", row[2]); node.add("name", name);
            node.addProperty("backendDOMNodeId", Integer.parseInt(row[3]));
            nodes.add(node);
        }
        JsonObject tree = new JsonObject(); tree.add("nodes", nodes);
        return tree;
    }

    private MockWebServer browser;
    private FakeBrowser fake;
    private BrowserSession session;

    @Before public void connectToFakeBrowser() throws Exception {
        browser = new MockWebServer();
        fake = new FakeBrowser();
        browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        CdpClient client = new CdpClient(3000, 3000);
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
            @Override public String pageEndpoint() { throw new IllegalStateException("有浏览器级端点时不该退回直连页面端点"); }
        }, client);
    }

    @After public void disconnect() throws Exception { session.close(); browser.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private List<Cmd> commands(String method) { return commandsSince(0, method); }

    /** mark 之后记录的命令（快照阶段也会发 resolveNode 取 frame 版本，断言动作时要跳过它） */
    private List<Cmd> commandsSince(int mark, String method) {
        List<Cmd> out = new ArrayList<Cmd>();
        synchronized (fake.commands) {
            for (int i = mark; i < fake.commands.size(); i++) if (fake.commands.get(i).method.equals(method)) out.add(fake.commands.get(i));
        }
        return out;
    }

    private int mark() { synchronized (fake.commands) { return fake.commands.size(); } }

    private JsonObject snapshot() throws IOException {
        session.open("http://oa/top");
        return session.accessibilitySnapshot();
    }

    @Test public void snapshotSpansInProcessAndOutOfProcessFrames() throws Exception {
        JsonObject snap = snapshot();
        assertEquals(2, snap.get("frames").getAsInt());
        String tree = snap.get("tree").getAsString();
        assertTrue(tree, tree.contains("[e1] button \"提交\""));
        assertTrue(tree, tree.contains("[frame f1 http://oa/frame]"));
        assertTrue(tree, tree.contains("[f1:e2] textbox \"姓名\""));
        assertTrue(tree, tree.contains("[f1:e3] button \"保存\""));
        assertTrue(tree, tree.contains("[frame f2 http://localhost/oop]"));
        assertTrue(tree, tree.contains("[f2:e4] button \"保存\""));
        assertTrue(session.isFlatten());
        // 主树不带 frameId；进程内 frame 带 frameId 在页签会话上取；跨进程 iframe 在它自己的会话上取
        List<Cmd> trees = commands("Accessibility.getFullAXTree");
        assertEquals(3, trees.size());
        assertEquals("S-P1", trees.get(0).sessionId);
        assertFalse(trees.get(0).params.has("frameId"));
        assertEquals("S-P1", trees.get(1).sessionId);
        assertEquals("F1", trees.get(1).params.get("frameId").getAsString());
        assertEquals("S-IF1", trees.get(2).sessionId);
        assertFalse(trees.get(2).params.has("frameId"));
    }

    @Test public void clickInOutOfProcessFrameAddsOwnerOffsetAndDispatchesOnThePageSession() throws Exception {
        JsonObject snap = snapshot();
        int mark = mark();
        JsonObject out = session.accessibilityAction("click", json("action", "click", "ref", "@f2:e4",
                "expectedVersion", snap.get("snapshotVersion").getAsString(), "receiptSelector", "#done", "receiptText", "saved"));
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("native", out.get("input").getAsString());
        assertEquals("f2", out.get("frame").getAsString());
        // iframe 自己坐标里的 [100,50]-[180,70] 加上 iframe 元素的偏移 (500,200)：中心 (640,260)
        List<Cmd> mouse = commandsSince(mark, "Input.dispatchMouseEvent");
        // 第一条鼠标移动是「事件进得了这个 frame」的确认，确认之后才是正式的移动、按下、抬起
        assertEquals(4, mouse.size());
        String[] types = new String[4];
        for (int i = 0; i < 4; i++) {
            assertEquals("鼠标事件一律发在页签会话上", "S-P1", mouse.get(i).sessionId);
            assertEquals(640.0, mouse.get(i).params.get("x").getAsDouble(), 0.001);
            assertEquals(260.0, mouse.get(i).params.get("y").getAsDouble(), 0.001);
            types[i] = mouse.get(i).params.get("type").getAsString();
        }
        assertEquals(Arrays.asList("mouseMoved", "mouseMoved", "mousePressed", "mouseReleased"), Arrays.asList(types));
        // 节点解析与节点盒模型在 iframe 自己的会话上；iframe 元素（frame owner）在页签会话上
        assertEquals("S-IF1", commandsSince(mark, "DOM.resolveNode").get(0).sessionId);
        assertEquals("S-IF1", commandsSince(mark, "DOM.getBoxModel").get(0).sessionId);
        assertEquals("S-P1", commandsSince(mark, "DOM.getFrameOwner").get(0).sessionId);
        assertEquals("S-P1", commandsSince(mark, "DOM.resolveNode").get(1).sessionId);
        assertEquals("S-P1", commandsSince(mark, "DOM.getBoxModel").get(1).sessionId);
    }

    @Test public void clickInInProcessFrameUsesRootCoordinatesWithoutOffset() throws Exception {
        JsonObject snap = snapshot();
        int mark = mark();
        JsonObject out = session.accessibilityAction("click", json("action", "click", "ref", "@f1:e3",
                "expectedVersion", snap.get("snapshotVersion").getAsString(), "receiptSelector", "#done", "receiptText", "saved"));
        assertEquals("native", out.get("input").getAsString());
        // 进程内 frame 的盒模型本来就是主视口坐标：(140,60)，再加偏移就点错了
        List<Cmd> mouse = commandsSince(mark, "Input.dispatchMouseEvent");
        assertEquals(140.0, mouse.get(0).params.get("x").getAsDouble(), 0.001);
        assertEquals(60.0, mouse.get(0).params.get("y").getAsDouble(), 0.001);
        for (Cmd c : commandsSince(mark, "DOM.resolveNode")) assertEquals("S-P1", c.sessionId);
        assertEquals("点进程内 frame 里的节点不需要再附着别的目标", 1, commands("Target.attachToTarget").size());
    }

    @Test public void changedFrameVersionIsRejectedBeforeAnyInput() throws Exception {
        JsonObject snap = snapshot();
        String version = snap.get("snapshotVersion").getAsString();
        fake.frameVersion = "v2";
        try {
            session.accessibilityAction("click", json("action", "click", "ref", "@f1:e3", "expectedVersion", version,
                    "receiptSelector", "#done", "receiptText", "saved"));
            fail("frame 内容变了就不该再按旧快照点击");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("stale_page"));
        }
        assertTrue(commands("Input.dispatchMouseEvent").isEmpty());
        assertEquals("没发出去就是明确未执行，不能留在等人工的状态", "ready", session.automationState().get("status").getAsString());
    }

    @Test public void handlesStayOnTheirOwnTabWhileAnotherSessionSwitches() throws Exception {
        session.open("http://oa/top");
        final BrowserTabHandle a = new BrowserTabHandle(), b = new BrowserTabHandle();
        session.withHandle(a, new BrowserSession.TabCall<String>() {
            @Override public String run() throws IOException { return session.evaluate("document.title"); }
        });
        final String created = session.createTab("http://oa/plain");
        // 工具层的 new_tab switch=true 就是这两步：先把本会话的绑定改成新页签，再切过去
        b.bind(created);
        session.withHandle(b, new BrowserSession.TabCall<String>() {
            @Override public String run() throws IOException { return session.switchTab(created); }
        });
        assertEquals("P1", a.targetId());
        assertEquals(created, b.targetId());
        session.withHandle(a, new BrowserSession.TabCall<String>() {
            @Override public String run() throws IOException { return session.evaluate("document.title"); }
        });
        session.withHandle(b, new BrowserSession.TabCall<String>() {
            @Override public String run() throws IOException { return session.evaluate("document.title"); }
        });
        List<Cmd> titles = new ArrayList<Cmd>();
        for (Cmd c : commands("Runtime.evaluate")) if (c.params.get("expression").getAsString().contains("document.title")) titles.add(c);
        assertEquals(3, titles.size());
        assertEquals("S-P1", titles.get(1).sessionId);
        assertEquals("S-" + created, titles.get(2).sessionId);
        assertEquals("切页签不断线重连，只多了一次附着", 2, commands("Target.attachToTarget").size());

        // 绑定的页签没了：报标签页不存在并自动解绑，下一次调用回到默认页签
        b.bind("P-GONE");
        try {
            session.withHandle(b, new BrowserSession.TabCall<String>() {
                @Override public String run() throws IOException { return session.pageInfo(); }
            });
            fail("不存在的页签不该静默落到别的页签上");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().startsWith("标签页不存在"));
        }
        assertFalse(b.bound());
        session.withHandle(b, new BrowserSession.TabCall<String>() {
            @Override public String run() throws IOException { return session.pageInfo(); }
        });
        assertTrue(b.bound());
    }
}
