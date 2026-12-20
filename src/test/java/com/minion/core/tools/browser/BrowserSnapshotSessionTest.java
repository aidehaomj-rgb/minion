package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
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
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 2026-12-20 对标优化在会话这一层的行为：ax_snapshot 的增量输出（diff=true）、焦点 / 可滚动标注的探测，
 * 以及按引用 type 的 mode=append / submit=true。浏览器是 MockWebServer 上的假调试端点（同 BrowserFlattenSessionTest 的做法），
 * 不需要真实 Chrome，也不代表 Win7 实机通过。
 */
public class BrowserSnapshotSessionTest {
    /** 记下的一条 CDP 命令 */
    private static final class Cmd {
        final String method;
        final JsonObject params;
        Cmd(String method, JsonObject params) { this.method = method; this.params = params; }
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject scroll(int up, int down) {
        JsonObject o = new JsonObject();
        o.addProperty("up", up);
        o.addProperty("down", down);
        o.addProperty("left", 0);
        o.addProperty("right", 0);
        return o;
    }

    /** 假浏览器：一个页签 P1、主框架 F-P1；控件树和文档 id 可以换（模拟页面变化 / 跳转） */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        volatile String[][] nodes = {{"k", "textbox", "关键字", "102"}, {"q", "button", "查询", "101"}};
        volatile String docId = "doc-1";
        volatile boolean dateField;
        volatile String prepareScript = "", finishExpected = "";

        @Override public void onOpen(WebSocket ws, Response response) { }

        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(new Cmd(method, params));
            JsonObject resp = new JsonObject();
            resp.addProperty("id", msg.get("id").getAsInt());
            if (!sessionId.isEmpty()) resp.addProperty("sessionId", sessionId);
            resp.add("result", answer(method, params));
            ws.send(resp.toString());
        }

        private JsonObject answer(String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                JsonObject page = new JsonObject();
                page.addProperty("targetId", "P1");
                page.addProperty("type", "page");
                page.addProperty("url", "about:blank");
                infos.add(page);
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) r.addProperty("sessionId", "S-P1");
            else if ("Page.navigate".equals(method)) r.addProperty("frameId", "F-P1");
            else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-P1");
                frame.addProperty("url", "http://oa/list");
                JsonObject tree = new JsonObject();
                tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Accessibility.getFullAXTree".equals(method)) r = ax();
            else if ("Page.getLayoutMetrics".equals(method)) r.add("cssLayoutViewport", json("clientWidth", "1280", "clientHeight", "720"));
            else if ("DOM.resolveNode".equals(method)) r.add("object", json("objectId", "obj-" + params.get("backendNodeId").getAsInt()));
            else if ("DOM.describeNode".equals(method)) r.add("node", json("backendNodeId", "101"));
            else if ("Runtime.getProperties".equals(method)) {
                JsonArray entries = new JsonArray();
                JsonObject entry = new JsonObject();
                entry.addProperty("name", "1");
                entry.add("value", json("objectId", "scroll-1"));
                entries.add(entry);
                r.add("result", entries);
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject result = new JsonObject();
                if (expression.startsWith("(function(){var d=document,de=d.scrollingElement")) {
                    // 可滚动探测：交回一个数组句柄（第 0 项文档自己，其余是容器元素），不让它按值回传
                    result.addProperty("objectId", "scroll-array");
                } else if (expression.contains("return info;")) {
                    result.add("value", scene());
                } else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
                else if (expression.contains("location.href")) result.addProperty("value", "http://oa/list");
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Runtime.callFunctionOn".equals(method)) {
                String fn = params.get("functionDeclaration").getAsString();
                JsonObject value = new JsonObject();
                if (fn.startsWith("function(){var out={doc:null,items:[]};")) {
                    // 文档还能往下 3250；一个对得上引用 @c…（backend 101）的容器还能往下 1240
                    value.add("doc", scroll(0, 3250));
                    JsonArray items = new JsonArray();
                    JsonObject item = scroll(0, 1240);
                    item.addProperty("tag", "DIV");
                    item.addProperty("id", "dataWrap");
                    item.addProperty("label", "合同列表");
                    items.add(item);
                    value.add("items", items);
                } else if (fn.startsWith("function(){return {version:")) value.addProperty("version", "v1");
                else if (fn.contains("return {executed:true,date:false}")) {
                    value.addProperty("executed", true);
                    value.addProperty("date", dateField);
                    if (dateField) value.addProperty("type", "date");
                } else if (fn.contains("focused:x.activeElement===e")) {
                    prepareScript = fn;
                    value.addProperty("executed", true);
                    value.addProperty("focused", true);
                    value.addProperty("before", "旧值");
                } else if (fn.contains("value_unchanged")) {
                    // 页面接受了输入：回读就是期望值
                    finishExpected = params.getAsJsonArray("arguments").get(0).getAsJsonObject().get("value").getAsString();
                    value.addProperty("executed", true);
                    value.addProperty("value", finishExpected);
                } else if (fn.contains("docVersion:(")) {
                    value.addProperty("executed", true);
                    value.addProperty("docVersion", "v1");
                } else value.addProperty("executed", true);
                JsonObject result = new JsonObject();
                result.add("value", value);
                r.add("result", result);
            }
            return r;
        }

        private JsonObject scene() {
            JsonObject scene = new JsonObject();
            scene.addProperty("pageVersion", docId + "|http://oa/list|3");
            scene.addProperty("title", "台账");
            scene.addProperty("url", "http://oa/list");
            scene.addProperty("visible", true);
            scene.addProperty("interactive", true);
            scene.addProperty("matches", 1);
            scene.addProperty("disabled", false);
            scene.addProperty("authRequired", false);
            scene.addProperty("text", "查询");
            return scene;
        }

        private JsonObject ax() {
            JsonArray list = new JsonArray();
            for (String[] row : nodes) {
                JsonObject node = new JsonObject();
                node.addProperty("nodeId", row[0]);
                node.addProperty("ignored", false);
                node.add("role", json("value", row[1]));
                node.add("name", json("value", row[2]));
                node.addProperty("backendDOMNodeId", Integer.parseInt(row[3]));
                list.add(node);
            }
            JsonObject tree = new JsonObject();
            tree.add("nodes", list);
            return tree;
        }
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
        session.open("http://oa/list");
    }

    @After public void disconnect() throws Exception { session.close(); browser.shutdown(); }

    private int count(String method) {
        int out = 0;
        synchronized (fake.commands) { for (Cmd cmd : fake.commands) if (cmd.method.equals(method)) out++; }
        return out;
    }

    private static String treeOf(JsonObject snapshot) { return snapshot.get("tree").getAsString(); }

    @Test public void theFirstSnapshotIsFullSaysThereIsNothingToDiffAgainstAndCarriesFocusAndScrollInfo() throws Exception {
        JsonObject snap = session.accessibilitySnapshot(true);
        assertFalse(snap.has("diff"));
        assertTrue("要说清为什么没给增量", snap.has("diffUnavailable"));
        assertEquals("这是这个页签的第一份快照，没有可比的上一份：给的是全量", snap.get("diffUnavailable").getAsString());
        assertTrue(treeOf(snap), treeOf(snap).contains("[e1] textbox \"关键字\""));
        assertTrue(treeOf(snap), treeOf(snap).contains("[e2] button \"查询\" scrollable up=0 down=1240"));
        assertTrue(treeOf(snap), treeOf(snap).contains("[scrollable] 文档 up=0 down=3250"));
        // 探测交回的那个容器对得上引用 e2：标在它身上，不再单独列一份（所以只有文档和 e2 两项）
        assertEquals(2, snap.getAsJsonArray("scrollable").size());
        assertEquals("e2", snap.getAsJsonArray("scrollable").get(1).getAsJsonObject().get("ref").getAsString());
        for (Cmd cmd : fake.commands)
            assertFalse("探测只能读：cmd=" + cmd.method, cmd.method.startsWith("Input.") || cmd.method.startsWith("DOM.set") || cmd.method.startsWith("DOM.remove"));
        assertTrue("用完的远程对象要释放", count("Runtime.releaseObjectGroup") >= 1);
    }

    @Test public void aLaterSnapshotOnTheSamePageOnlyListsWhatChangedAndKeepsTheOldRefsUsable() throws Exception {
        JsonObject first = session.accessibilitySnapshot();
        String base = first.get("snapshotVersion").getAsString();
        assertTrue(base, base.matches("ax-[0-9]+"));
        fake.nodes = new String[][]{{"k", "textbox", "关键字", "102"}, {"x", "link", "导出", "100"}, {"q", "button", "查询", "101"}};
        JsonObject diff = session.accessibilitySnapshot(true);
        assertTrue("页面没跳转，应当给增量：" + diff, diff.has("diff"));
        assertFalse(diff.has("diffUnavailable"));
        assertTrue(diff.get("diff").getAsBoolean());
        JsonObject summary = diff.getAsJsonObject("diffSummary");
        assertEquals("增量的基准是上一份快照", base, summary.get("base").getAsString());
        assertEquals(1, summary.get("added").getAsInt());
        assertEquals(0, summary.get("changed").getAsInt());
        assertEquals(0, summary.get("removed").getAsInt());
        assertEquals(2, summary.get("unchanged").getAsInt());
        assertTrue(treeOf(diff), treeOf(diff).contains("+ [e3] link \"导出\""));
        assertFalse("没变的节点不列出来", treeOf(diff).contains("[e2] button \"查询\""));
        // 上一份里的 e2 还是「查询」：模型拿旧引用来点，点的还是同一个节点
        JsonObject found = session.accessibilityFind("查询", 5);
        assertEquals("e2", found.getAsJsonArray("matches").get(0).getAsJsonObject().get("ref").getAsString());
        assertTrue(treeOf(session.accessibilitySubtree("e2")).contains("[e2] button \"查询\""));
    }

    @Test public void afterThePageNavigatedTheDiffIsNotAttemptedAndTheFullTreeComesBack() throws Exception {
        session.accessibilitySnapshot();
        fake.docId = "doc-2";
        JsonObject after = session.accessibilitySnapshot(true);
        assertFalse(after.has("diff"));
        assertTrue(after.has("diffUnavailable"));
        assertTrue(after.get("diffUnavailable").getAsString(), after.get("diffUnavailable").getAsString().contains("跳转"));
        assertTrue(treeOf(after), treeOf(after).contains("[e1] textbox \"关键字\""));
    }

    @Test public void typingByRefAppendsWhenAskedAndPressesEnterOnlyWithSubmit() throws Exception {
        JsonObject snap = session.accessibilitySnapshot();
        String version = snap.get("snapshotVersion").getAsString();
        JsonObject append = json("action", "type", "ref", "@e1", "expectedVersion", version, "value", "合同", "mode", "append", "submit", "true");
        JsonObject receipt = session.accessibilityAction("type", append);
        assertEquals("passed", receipt.get("status").getAsString());
        assertEquals("append", receipt.get("mode").getAsString());
        assertTrue(receipt.get("submitted").getAsBoolean());
        assertTrue("append 不全选旧值，把光标放到末尾", fake.prepareScript.contains("setSelectionRange"));
        assertFalse(fake.prepareScript.contains("e.select()"));
        assertEquals("回读按「原来的 + 新输入的」核对", "旧值合同", fake.finishExpected);
        assertEquals(1, count("Input.insertText"));
        assertEquals("回车 = 按下 + 抬起", 2, count("Input.dispatchKeyEvent"));
    }

    @Test public void typingByRefStillReplacesByDefaultAndDoesNotPressEnter() throws Exception {
        JsonObject snap = session.accessibilitySnapshot();
        JsonObject replace = json("action", "type", "ref", "@e1", "expectedVersion", snap.get("snapshotVersion").getAsString(), "value", "合同");
        JsonObject receipt = session.accessibilityAction("type", replace);
        assertEquals("replace", receipt.get("mode").getAsString());
        assertFalse(receipt.get("submitted").getAsBoolean());
        assertTrue(fake.prepareScript.contains("e.select()"));
        assertEquals("合同", fake.finishExpected);
        assertEquals("不要求 submit 就不按回车", 0, count("Input.dispatchKeyEvent"));
    }

    @Test public void anUnknownModeIsRejectedBeforeAnythingIsTyped() throws Exception {
        JsonObject snap = session.accessibilitySnapshot();
        int before = count("Input.insertText");
        JsonObject bad = json("action", "type", "ref", "@e1", "expectedVersion", snap.get("snapshotVersion").getAsString(), "value", "合同", "mode", "prepend");
        try {
            session.accessibilityAction("type", bad);
            fail("不认识的 mode 必须在输入之前拒绝");
        } catch (IOException rejected) {
            assertTrue(rejected.getMessage(), rejected.getMessage().contains("mode 只能是 replace"));
        }
        assertEquals(before, count("Input.insertText"));
    }

    @Test public void aDateFieldCanBeTypedOnlyAsAWholeReplacement() throws Exception {
        fake.dateField = true;
        JsonObject snap = session.accessibilitySnapshot();
        int before = count("Input.insertText");
        JsonObject append = json("action", "type", "ref", "@e1", "expectedVersion", snap.get("snapshotVersion").getAsString(),
                "value", "2026-12-20", "mode", "append");
        try {
            session.accessibilityAction("type", append);
            fail("日期框的值是整体的，不能追加");
        } catch (IOException rejected) {
            assertTrue(rejected.getMessage(), rejected.getMessage().contains("只能整段替换"));
        }
        assertEquals("拒绝在输入之前", before, count("Input.insertText"));
    }

    @Test public void theDiffSwitchOnTheToolReachesTheSnapshot() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(session);
        assertTrue(tool.execute(json("action", "ax_snapshot")).ok);
        ToolResult out = tool.execute(json("action", "ax_snapshot", "diff", "true"));
        assertTrue(out.output, out.ok);
        JsonObject diff = new JsonParser().parseString(out.output).getAsJsonObject();
        assertTrue("带了 diff=true 就给增量：" + out.output, diff.has("diff"));
        ToolResult plain = tool.execute(json("action", "ax_snapshot"));
        assertFalse("不带 diff 还是全量", new JsonParser().parseString(plain.output).getAsJsonObject().has("diff"));
    }

    @Test public void aTypeThatSubmitsIsHighRiskLikePressingEnter() {
        BrowserActionTool tool = new BrowserActionTool(session);
        assertFalse(tool.isHighRisk(json("action", "type", "selector", "#kw", "value", "合同")));
        assertFalse(tool.isHighRisk(json("action", "type", "selector", "#kw", "value", "合同", "submit", "false")));
        assertTrue("输完按回车可能提交表单", tool.isHighRisk(json("action", "type", "selector", "#kw", "value", "合同", "submit", "true")));
        assertTrue(tool.isHighRisk(json("action", "type", "selector", "#kw", "value", "合同", "mode", "append", "submit", "true")));
        assertEquals("replace", BrowserSession.typeMode(json("action", "type")));
        assertEquals("append", BrowserSession.typeMode(json("mode", "APPEND")));
        assertNull(BrowserSession.typeMode(json("mode", "prepend")));
        assertTrue(BrowserSession.submits(json("submit", "true")));
        assertFalse(BrowserSession.submits(json("action", "type")));
        JsonObject schema = tool.schema();
        assertTrue(schema.getAsJsonObject("properties").has("mode"));
        assertEquals("boolean", schema.getAsJsonObject("properties").getAsJsonObject("submit").get("type").getAsString());
        assertEquals("boolean", schema.getAsJsonObject("properties").getAsJsonObject("diff").get("type").getAsString());
    }
}
