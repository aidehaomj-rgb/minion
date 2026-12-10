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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 跨进程 iframe 的嵌套，以及点击前的两个确认（2026-12-09 审计 P1 #22）。用 MockWebServer 模拟浏览器级调试端点：
 * <pre>
 * 页签 P1（主框架，一个「提交」按钮）
 *   └ IF1 跨进程 iframe（自己的会话 S-IF1）
 *       ├ IFC 进程内 iframe（与 IF1 同源、共用 S-IF1，不是这个会话的根）
 *       └ IF2 跨进程 iframe（自己的会话 S-IF2；要等 S-IF1 上也请求过自动挂接才挂上来）
 * </pre>
 * 真实浏览器上的端到端结果在 BrowserIframeAndCdpInputTest；这里既不冒充 Chrome，也不代表 Win7 实机通过。
 */
public class BrowserNestedFramesTest {
    /** 记下的一条 CDP 命令：会话、方法、参数 */
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        /** 页面画到新位置了没有：假浏览器在收到「等绘制」的求值之后才算画完 */
        volatile boolean painted;
        /** 鼠标事件进不进得了子 frame：要等画完；routed=false 时永远进不去 */
        volatile boolean routed = true;
        volatile boolean probeHit;
        volatile int targetId;
        /** 被原生鼠标点过的按钮（backend id） */
        final Set<Integer> clicked = new HashSet<Integer>();
        volatile boolean scriptClicked;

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

        private void attach(WebSocket ws, String parent, String session, String target) {
            JsonObject event = new JsonObject();
            event.addProperty("method", "Target.attachedToTarget");
            event.addProperty("sessionId", parent);
            JsonObject p = new JsonObject(); p.addProperty("sessionId", session);
            JsonObject info = new JsonObject(); info.addProperty("targetId", target); info.addProperty("type", "iframe");
            p.add("targetInfo", info);
            event.add("params", p);
            ws.send(event.toString());
        }

        /** Page.getFrameTree 的一个 frame 节点 */
        private JsonObject node(String id, String parentId, String url) {
            JsonObject frame = new JsonObject();
            frame.addProperty("id", id); frame.addProperty("url", url);
            if (!parentId.isEmpty()) frame.addProperty("parentId", parentId);
            JsonObject node = new JsonObject(); node.add("frame", frame);
            return node;
        }

        private JsonObject tree(String id, String parentId, String url, JsonObject... children) {
            JsonObject tree = new JsonObject(); tree.add("frame", node(id, parentId, url).getAsJsonObject("frame"));
            if (children.length > 0) {
                JsonArray kids = new JsonArray(); for (JsonObject child : children) kids.add(child);
                tree.add("childFrames", kids);
            }
            JsonObject r = new JsonObject(); r.add("frameTree", tree);
            return r;
        }

        /** 某个根文档里的回执文字：被点过的按钮后面跟 done */
        private String outerText() { return "外层-" + (clicked.contains(31) ? "done" : "init"); }
        private String innerText() { return "里层-" + (clicked.contains(42) ? "done" : "init"); }
        private String deepestText() { return "最里-" + (clicked.contains(51) ? "done" : "init"); }

        private JsonObject scene(String url, String text) {
            JsonObject scene = new JsonObject();
            scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "t"); scene.addProperty("url", url);
            scene.addProperty("visible", true); scene.addProperty("interactive", true); scene.addProperty("matches", 1);
            scene.addProperty("disabled", false); scene.addProperty("authRequired", false); scene.addProperty("text", text);
            return scene;
        }

        private JsonObject value(JsonObject value) {
            JsonObject result = new JsonObject(); result.add("value", value);
            JsonObject r = new JsonObject(); r.add("result", result);
            return r;
        }

        private JsonObject answer(String sessionId, String method, JsonObject params, WebSocket ws) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                JsonObject p = new JsonObject(); p.addProperty("targetId", "P1"); p.addProperty("type", "page"); p.addProperty("url", "about:blank");
                infos.add(p);
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            } else if ("Target.setAutoAttach".equals(method)) {
                // 页签那次的请求只挂它的直接下级；嵌在跨进程 iframe 里的，要在那个 iframe 自己的会话上再请求一次
                if ("S-P1".equals(sessionId)) attach(ws, "S-P1", "S-IF1", "IF1");
                else if ("S-IF1".equals(sessionId)) attach(ws, "S-IF1", "S-IF2", "IF2");
            } else if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F-P1");
            } else if ("Page.getFrameTree".equals(method)) {
                if ("S-IF1".equals(sessionId)) r = tree("IF1", "F-P1", "http://localhost/oop",
                        node("IFC", "IF1", "http://localhost/oop/inner"));
                else if ("S-IF2".equals(sessionId)) r = tree("IF2", "IF1", "http://127.0.0.1/deep");
                else r = tree("F-P1", "", "http://oa/top");   // 页签的 frame 树里没有远程 frame
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                if (expression.contains("requestAnimationFrame")) painted = true;   // 等绘制：等到了就算画完
                JsonObject result = new JsonObject();
                if (expression.contains("return info;")) {
                    // 探测脚本里也有 location.href（version() 用它拼版本），所以先认探针
                    boolean done = expression.contains("\"#done\"");
                    JsonObject scene;
                    if ("S-IF1".equals(sessionId)) scene = scene("http://localhost/oop", outerText());
                    else if ("S-IF2".equals(sessionId)) scene = scene("http://127.0.0.1/deep", deepestText());
                    else { scene = scene("http://oa/top", "t"); scene.addProperty("text", done && !clicked.isEmpty() ? "saved" : "anchor"); }
                    result.add("value", scene);
                } else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
                else if (expression.contains("location.href")) result.addProperty("value", "http://oa/" + sessionId);
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                // 不带 frameId 取到的是那个会话根文档的整棵树；进程内 iframe 必须带 frameId
                if ("S-IF2".equals(sessionId)) r = ax(new String[][]{{"d1", "button", "保存-最里", "51"}});
                else if ("S-IF1".equals(sessionId) && "IFC".equals(text(params, "frameId"))) r = ax(new String[][]{{"n1", "textbox", "姓名", "41"}, {"n2", "button", "保存-里", "42"}});
                else if ("S-IF1".equals(sessionId)) r = ax(new String[][]{{"o1", "button", "保存-外", "31"}});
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
                if (fn.contains("docVersion:(")) targetId = Integer.parseInt(objectId.substring(4));   // 发送前的节点检查：记下这次动作的目标
                JsonObject out = new JsonObject();
                if (fn.startsWith("function(){return {version:")) out.addProperty("version", "v1");
                else if (fn.contains("docVersion:(")) { out.addProperty("executed", true); out.addProperty("docVersion", "v1"); }
                else if (fn.contains("focused:")) {
                    out.addProperty("executed", true);
                    JsonObject rect = new JsonObject(); rect.addProperty("x", 100); rect.addProperty("y", 50); rect.addProperty("width", 80); rect.addProperty("height", 20);
                    out.add("rect", rect);
                } else if (fn.contains("__minionMouseArmed")) out.addProperty("armed", true);
                else if (fn.contains("__minionMouseHit")) out.addProperty("hit", probeHit);
                else if (fn.contains("elementFromPoint(Number(x)") || fn.contains("return {hit:h===this}")) out.addProperty("hit", true);
                else if (fn.contains("contentDocument")) {
                    // 借 iframe 元素对象进子文档探测：obj-901 是 IFC 的 iframe 元素
                    JsonObject info = new JsonObject(); info.addProperty("visible", true); info.addProperty("matches", 1);
                    info.addProperty("text", "obj-901".equals(objectId) ? innerText() : "不是这个文档");
                    out.add("info", info);
                } else { out.addProperty("executed", true); out.addProperty("text", "保存"); scriptClicked = true; clicked.add(targetId); }
                r = value(out);
            } else if ("DOM.getBoxModel".equals(method)) {
                int[] quad = {100, 50, 180, 50, 180, 70, 100, 70};
                JsonArray content = new JsonArray(); for (int v : quad) content.add(v);
                JsonObject model = new JsonObject(); model.add("content", content);
                r.add("model", model);
            } else if ("DOM.getFrameOwner".equals(method)) {
                String frameId = text(params, "frameId");
                r.addProperty("backendNodeId", "IFC".equals(frameId) ? 901 : "IF1".equals(frameId) ? 902 : "IF2".equals(frameId) ? 903 : 900);
                r.addProperty("nodeId", 1);
            } else if ("Input.dispatchMouseEvent".equals(method)) {
                String type = text(params, "type");
                if ("mouseMoved".equals(type)) probeHit = painted && routed;
                if ("mouseReleased".equals(type)) clicked.add(targetId);
            }
            return r;
        }
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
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
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
            @Override public String pageEndpoint() { throw new IllegalStateException("有浏览器级端点时不该退回直连页面端点"); }
        }, new CdpClient(3000, 3000));
    }

    @After public void disconnect() throws Exception { session.close(); browser.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private int mark() { synchronized (fake.commands) { return fake.commands.size(); } }

    private List<Cmd> commands(String method) { return commandsSince(0, method); }

    /** mark 之后记录的命令（快照阶段也会发一些命令，断言动作时要跳过它们） */
    private List<Cmd> commandsSince(int mark, String method) {
        List<Cmd> out = new ArrayList<Cmd>();
        synchronized (fake.commands) {
            for (int i = mark; i < fake.commands.size(); i++) if (fake.commands.get(i).method.equals(method)) out.add(fake.commands.get(i));
        }
        return out;
    }

    private static List<String> sessions(List<Cmd> commands) {
        List<String> out = new ArrayList<String>();
        for (Cmd c : commands) out.add(c.sessionId);
        Collections.sort(out);
        return out;
    }

    private JsonObject snapshot() throws IOException {
        session.open("http://oa/top");
        return session.accessibilitySnapshot();
    }

    /** 某个 frame 里指定名字的按钮的引用（按快照正文找， frame 编号不写死） */
    private static String ref(JsonObject snapshot, String frameUrlPart, String buttonName) {
        String label = "";
        for (String line : snapshot.get("tree").getAsString().split("\n")) {
            if (line.startsWith("[frame ")) {
                label = line.contains(frameUrlPart) ? line.substring("[frame ".length(), line.indexOf(' ', "[frame ".length())) : "";
            } else if (!label.isEmpty() && line.contains("button \"" + buttonName + "\"")) {
                int end = line.indexOf(']');
                return line.substring(line.indexOf('[') + 1, end);
            }
        }
        fail("快照里没有 " + frameUrlPart + " 的「" + buttonName + "」:\n" + snapshot.get("tree").getAsString());
        return "";
    }

    /** 点某个 frame 里的按钮，回执到那个 frame 自己的文档里核对 */
    private JsonObject click(JsonObject snapshot, String frameUrlPart, String buttonName, String receiptText) throws IOException {
        String label = "f" + ref(snapshot, frameUrlPart, buttonName).split(":e")[0].substring(1);
        return session.accessibilityAction("click", json("action", "click", "ref", "@" + ref(snapshot, frameUrlPart, buttonName),
                "expectedVersion", snapshot.get("snapshotVersion").getAsString(), "receiptSelector", "#done", "receiptText", receiptText,
                "receiptFrame", label));
    }

    private static int indexOf(List<Cmd> commands, java.util.function.Predicate<Cmd> what) {
        for (int i = 0; i < commands.size(); i++) if (what.test(commands.get(i))) return i;
        return -1;
    }

    @Test public void framesNestedInsideAnOutOfProcessIframeAreAllInTheSnapshotWithTheirOwnTrees() throws Exception {
        JsonObject snap = snapshot();
        assertEquals(3, snap.get("frames").getAsInt());
        String tree = snap.get("tree").getAsString();
        assertTrue(tree, tree.contains("[frame f1 http://localhost/oop]"));
        assertTrue(tree, tree.contains("[f1:e2] button \"保存-外\""));
        assertTrue(tree, tree.contains("[frame f2 http://localhost/oop/inner]"));
        assertTrue(tree, tree.contains("[f2:e3] textbox \"姓名\""));
        assertTrue(tree, tree.contains("[f2:e4] button \"保存-里\""));
        assertTrue(tree, tree.contains("[frame f3 http://127.0.0.1/deep]"));
        assertTrue(tree, tree.contains("[f3:e5] button \"保存-最里\""));
        List<Cmd> trees = commands("Accessibility.getFullAXTree");
        assertEquals(4, trees.size());
        // 跨进程 iframe 的根：在它自己的会话上、不带 frameId；它里面的进程内 iframe：同一个会话、带 frameId；
        // 再嵌一层跨进程 iframe：在它自己的会话上。以前第二类不带 frameId，抓到的是外层的整棵树
        assertEquals("S-IF1", trees.get(1).sessionId);
        assertFalse(trees.get(1).params.has("frameId"));
        assertEquals("S-IF1", trees.get(2).sessionId);
        assertEquals("IFC", trees.get(2).params.get("frameId").getAsString());
        assertEquals("S-IF2", trees.get(3).sessionId);
        assertFalse(trees.get(3).params.has("frameId"));
        // 自动挂接要在每个跨进程 iframe 自己的会话上都请求一次，否则它里面再嵌的挂不上
        assertEquals(Arrays.asList("S-IF1", "S-IF2", "S-P1"), sessions(commands("Target.setAutoAttach")));
    }

    @Test public void clickingANestedSameOriginFrameReadsItsReceiptFromItsOwnDocument() throws Exception {
        JsonObject snap = snapshot();
        JsonObject out = click(snap, "http://localhost/oop/inner", "保存-里", "里层-done");
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("native", out.get("input").getAsString());
        assertEquals("只点了里层那个按钮", Collections.singleton(42), fake.clicked);
        assertFalse("原生点击发出去了就不该再走脚本", fake.scriptClicked);
        // 回执是借 IFC 的 iframe 元素对象、在它所在的会话 S-IF1 上读的
        Cmd ownerLookup = commands("DOM.getFrameOwner").get(commands("DOM.getFrameOwner").size() - 1);
        assertEquals("S-IF1", ownerLookup.sessionId);
        assertEquals("IFC", ownerLookup.params.get("frameId").getAsString());
    }

    @Test public void theOuterRootAndTheNestedOutOfProcessFrameReadTheirOwnDocuments() throws Exception {
        JsonObject snap = snapshot();
        assertEquals("passed", click(snap, "http://localhost/oop]", "保存-外", "外层-done").get("status").getAsString());
        snap = session.accessibilitySnapshot();
        assertEquals("passed", click(snap, "http://127.0.0.1/deep", "保存-最里", "最里-done").get("status").getAsString());
        assertEquals(new HashSet<Integer>(Arrays.asList(31, 51)), fake.clicked);
        assertFalse(fake.scriptClicked);
    }

    @Test public void aClickInsideAFrameIsDispatchedOnlyAfterTheFrameIsPaintedAndReceivesMouseEvents() throws Exception {
        JsonObject snap = snapshot();
        int mark = mark();
        JsonObject out = click(snap, "http://localhost/oop/inner", "保存-里", "里层-done");
        assertEquals("passed", out.get("status").getAsString());
        List<Cmd> all;
        synchronized (fake.commands) { all = new ArrayList<Cmd>(fake.commands.subList(mark, fake.commands.size())); }
        int painted = indexOf(all, c -> "Runtime.evaluate".equals(c.method) && c.params.get("expression").getAsString().contains("requestAnimationFrame"));
        int armed = indexOf(all, c -> "Runtime.callFunctionOn".equals(c.method) && c.params.get("functionDeclaration").getAsString().contains("__minionMouseArmed"));
        int moved = indexOf(all, c -> "Input.dispatchMouseEvent".equals(c.method) && "mouseMoved".equals(text(c.params, "type")));
        int pressed = indexOf(all, c -> "Input.dispatchMouseEvent".equals(c.method) && "mousePressed".equals(text(c.params, "type")));
        assertTrue("先等绘制", painted >= 0);
        assertTrue("再装鼠标探测", armed > painted);
        assertTrue("先发鼠标移动确认进得了 frame", moved > armed);
        assertTrue("确认之后才按下", pressed > moved);
        int presses = 0;
        for (Cmd c : commandsSince(mark, "Input.dispatchMouseEvent")) if ("mousePressed".equals(text(c.params, "type"))) presses++;
        assertEquals("按下只发一次", 1, presses);
    }

    /** 2026-12-10 复核（50a99dd 引入的回归）：主框架自己就在快照的 frame 表里（第 0 个）、frameId 也不为空。
     *  以前按「目标的 frameId 在 frame 表里」判是不是子 frame，主文档上每一次点击都当成子 frame：
     *  多等两轮绘制（后台页签各等满 400ms）、再发鼠标移动去探，探不到就误报 frame_not_ready */
    @Test public void aClickOnTheMainDocumentIsNotTreatedAsBeingInsideAChildFrame() throws Exception {
        JsonObject snap = snapshot();
        fake.routed = false;                     // 鼠标事件「进不了子 frame」——主文档的点击不该受它影响
        String mainRef = "";
        for (String line : snap.get("tree").getAsString().split("\n"))
            if (line.startsWith("[e") && line.contains("button \"提交\"")) { mainRef = line.substring(1, line.indexOf(']')); break; }
        assertFalse("主框架的引用不带 frame 前缀", mainRef.isEmpty());
        int mark = mark();
        JsonObject out = session.accessibilityAction("click", json("action", "click", "ref", "@" + mainRef,
                "expectedVersion", snap.get("snapshotVersion").getAsString(), "receiptSelector", "#done", "receiptText", "saved"));
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("native", out.get("input").getAsString());
        assertEquals(Collections.singleton(11), fake.clicked);
        for (Cmd c : commandsSince(mark, "Runtime.evaluate"))
            assertFalse("主文档的点击不该等子 frame 绘制: " + c.params.get("expression").getAsString(),
                    c.params.get("expression").getAsString().contains("requestAnimationFrame"));
        for (Cmd c : commandsSince(mark, "Runtime.callFunctionOn"))
            assertFalse("主文档的点击不该探测鼠标事件进没进子 frame",
                    c.params.get("functionDeclaration").getAsString().contains("__minionMouse"));
    }

    @Test public void aClickIsNotDispatchedWhileMouseEventsCannotReachTheFrame() throws Exception {
        JsonObject snap = snapshot();
        fake.routed = false;
        int mark = mark();
        try {
            click(snap, "http://localhost/oop/inner", "保存-里", "里层-done");
            fail("鼠标事件进不了 frame 就不该按下");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("frame_not_ready"));
        }
        for (Cmd c : commandsSince(mark, "Input.dispatchMouseEvent"))
            assertFalse("只发了鼠标移动，没有按下", "mousePressed".equals(text(c.params, "type")));
        assertTrue("没有点击落在任何文档上", fake.clicked.isEmpty());
        assertFalse(fake.scriptClicked);
        assertEquals("没发出去就是明确未执行，不能留在等人工的状态", "ready", session.automationState().get("status").getAsString());
    }
}
