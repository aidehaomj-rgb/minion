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
 * 直连（只连单个页面的调试端点，命令不带会话 id）下的跨 frame 原生点击（2026-12-09 审计 P1 #21）。
 * 直连时页签没有会话 id，进程内子 frame 也没有：frame 坐标换算里拿它们做比较不能因此抛空指针。
 * 以前一抛就被当成「取不到 frame 的位置」，退回脚本 click()，主文档那一层的遮挡核对也跟着跳过。
 *
 * <p>用 MockWebServer 假装页面端点，不是真实 Chrome；Win7 + Chrome 109 的实机验收另行进行。</p>
 */
public class BrowserDirectSessionTest {
    /** 记下的一条 CDP 命令：会话、方法、参数 */
    private static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    /**
     * 假页面：主框架 F-P1（「提交」按钮 11）+ 进程内子 frame F1（「姓名」输入框 21、「保存」按钮 22）。
     * 主文档里 iframe 元素占 [500,200]-[800,500]；F1 里那个按钮的盒模型 [100,50]-[180,70]。
     */
    private final class FakePage extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        /** 主文档在 (140,60) 上是不是正好是那个 iframe 元素 */
        volatile boolean ownerHit = true;
        volatile boolean clicked, scriptClicked;

        @Override public void onOpen(WebSocket ws, Response response) { }

        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") && !msg.get("sessionId").isJsonNull() ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(new Cmd(sessionId, method, params));
            JsonObject resp = new JsonObject();
            resp.addProperty("id", msg.get("id").getAsInt());
            resp.add("result", answer(method, params));
            ws.send(resp.toString());
        }

        private JsonObject answer(String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F-P1");
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-P1"); frame.addProperty("url", "http://oa/top");
                JsonObject child = new JsonObject(); child.addProperty("id", "F1"); child.addProperty("url", "http://oa/frame");
                JsonObject childNode = new JsonObject(); childNode.add("frame", child);
                JsonArray children = new JsonArray(); children.add(childNode);
                JsonObject tree = new JsonObject(); tree.add("frame", frame); tree.add("childFrames", children);
                r.add("frameTree", tree);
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
                else if (expression.contains("location.href")) result.addProperty("value", "http://oa/top");
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                if (params.has("frameId")) r = ax(new String[][]{{"c1", "textbox", "姓名", "21"}, {"c2", "button", "保存", "22"}});
                else r = ax(new String[][]{{"m1", "button", "提交", "11"}});
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 1280); viewport.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", viewport);
            } else if ("DOM.resolveNode".equals(method)) {
                JsonObject object = new JsonObject(); object.addProperty("objectId", "obj-" + params.get("backendNodeId").getAsInt());
                r.add("object", object);
            } else if ("Runtime.callFunctionOn".equals(method)) {
                String fn = params.get("functionDeclaration").getAsString();
                JsonObject value = new JsonObject();
                if (fn.startsWith("function(){return {version:")) value.addProperty("version", "v1");
                else if (fn.contains("docVersion:(")) { value.addProperty("executed", true); value.addProperty("docVersion", "v1"); }
                else if (fn.contains("focused:")) {
                    value.addProperty("executed", true);
                    JsonObject rect = new JsonObject(); rect.addProperty("x", 100); rect.addProperty("y", 50); rect.addProperty("width", 80); rect.addProperty("height", 20);
                    value.add("rect", rect);
                } else if (fn.contains("__minionMouseArmed")) value.addProperty("armed", true);         // 鼠标探测：装得上
                else if (fn.contains("__minionMouseHit")) value.addProperty("hit", true);                 // 鼠标探测：事件进得了 frame
                else if (fn.contains("elementFromPoint(Number(x)")) value.addProperty("hit", true);   // frame 内的命中
                else if (fn.contains("return {hit:h===this}")) value.addProperty("hit", ownerHit);       // 主文档里的命中
                else { value.addProperty("executed", true); value.addProperty("text", "保存"); clicked = true; scriptClicked = true; }
                JsonObject result = new JsonObject(); result.add("value", value);
                r.add("result", result);
            } else if ("DOM.getBoxModel".equals(method)) {
                int[] quad = {100, 50, 180, 50, 180, 70, 100, 70};
                JsonArray content = new JsonArray(); for (int v : quad) content.add(v);
                JsonObject model = new JsonObject(); model.add("content", content);
                r.add("model", model);
            } else if ("DOM.getFrameOwner".equals(method)) {
                r.addProperty("backendNodeId", 900); r.addProperty("nodeId", 1);
            } else if ("Input.dispatchMouseEvent".equals(method)) {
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

    private MockWebServer page;
    private FakePage fake;
    private BrowserSession session;

    @Before public void connectToFakePage() throws Exception {
        page = new MockWebServer();
        fake = new FakePage();
        page.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        page.start();
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            /** 拿不到浏览器级端点：会话退回直连单个页面（没有会话 id） */
            @Override public String browserEndpoint() { return null; }
            @Override public String pageEndpoint() { return "ws://127.0.0.1:" + page.getPort() + "/devtools/page/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假页面不提供 /json"); }
        }, new CdpClient(3000, 3000));
    }

    @After public void disconnect() throws Exception { session.close(); page.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private int mark() { synchronized (fake.commands) { return fake.commands.size(); } }

    /** mark 之后记录的命令（快照阶段也会发 resolveNode 取 frame 版本，断言动作时要跳过它） */
    private List<Cmd> commandsSince(int mark, String method) {
        List<Cmd> out = new ArrayList<Cmd>();
        synchronized (fake.commands) {
            for (int i = mark; i < fake.commands.size(); i++) if (fake.commands.get(i).method.equals(method)) out.add(fake.commands.get(i));
        }
        return out;
    }

    private JsonObject snapshot() throws IOException {
        assertFalse("这里要的是直连", session.isFlatten());
        session.open("http://oa/top");
        JsonObject snap = session.accessibilitySnapshot();
        String tree = snap.get("tree").getAsString();
        assertTrue(tree, tree.contains("[frame f1 http://oa/frame]"));
        assertTrue(tree, tree.contains("[f1:e3] button \"保存\""));
        return snap;
    }

    private JsonObject clickSave(JsonObject snap) throws IOException {
        return session.accessibilityAction("click", json("action", "click", "ref", "@f1:e3",
                "expectedVersion", snap.get("snapshotVersion").getAsString(), "receiptSelector", "#done", "receiptText", "saved"));
    }

    @Test public void clickOnAnInProcessFrameStaysNativeOnThePageConnection() throws Exception {
        JsonObject snap = snapshot();
        int mark = mark();
        JsonObject out = clickSave(snap);
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("直连没有会话 id，不能因此退回脚本点击", "native", out.get("input").getAsString());
        // 进程内 frame 的盒模型本来就是主视口坐标：(140,60)
        List<Cmd> mouse = commandsSince(mark, "Input.dispatchMouseEvent");
        // 第一条鼠标移动是「事件进得了这个 frame」的确认，确认之后才是正式的移动、按下、抬起
        assertEquals(4, mouse.size());
        assertEquals(140.0, mouse.get(0).params.get("x").getAsDouble(), 0.001);
        assertEquals(60.0, mouse.get(0).params.get("y").getAsDouble(), 0.001);
        String[] types = new String[4];
        for (int i = 0; i < 4; i++) types[i] = mouse.get(i).params.get("type").getAsString();
        assertEquals(Arrays.asList("mouseMoved", "mouseMoved", "mousePressed", "mouseReleased"), Arrays.asList(types));
        for (Cmd c : mouse) assertEquals("直连的命令不带会话 id", "", c.sessionId);
        // 主文档那一层的遮挡核对照做：坐标换算取一次 iframe 元素、遮挡核对再取一次，然后解析、在页签连接上命中
        assertEquals(2, commandsSince(mark, "DOM.getFrameOwner").size());
        assertEquals("目标节点一次、iframe 元素一次", 2, commandsSince(mark, "DOM.resolveNode").size());
        assertFalse("原生点击发出去了就不该再走脚本", fake.scriptClicked);
    }

    @Test public void aCoveringElementInTheMainDocumentStillBlocksTheClick() throws Exception {
        JsonObject snap = snapshot();
        fake.ownerHit = false;
        int mark = mark();
        try {
            clickSave(snap);
            fail("主文档里 iframe 上面盖着别的东西就不该点");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("covered"));
        }
        assertTrue(commandsSince(mark, "Input.dispatchMouseEvent").isEmpty());
        assertFalse("被挡住的时候不能改用脚本点击绕过去", fake.scriptClicked);
        assertFalse(fake.clicked);
        assertEquals("没发出去就是明确未执行，不能留在等人工的状态", "ready", session.automationState().get("status").getAsString());
    }
}
