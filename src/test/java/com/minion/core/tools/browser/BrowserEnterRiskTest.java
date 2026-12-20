package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * M0 余项第二批：press_key 回车确认按 fail-closed 白名单收窄（两阶段：阶段一纯内存快照判定，阶段二活 DOM 复核）。
 * 浏览器是 MockWebServer 上的假调试端点（同 BrowserSnapshotSessionTest）：AX 节点属性、实时 active 探针、按键事件都按测试写好的返回，
 * 不需要真实 Chrome；真实假死进程 / Chrome 109 AX multiline 实测不在单测覆盖范围。
 */
public class BrowserEnterRiskTest {
    private static final String TARGET_PAGE = "http://oa/list";

    /** AX 节点（只写测试关心的字段） */
    private static final class AxNode {
        final String id, role, name;
        final int backend;
        String value = "";
        boolean focused, multiline, readonly, disabled;
        AxNode(String id, String role, String name, int backend) {
            this.id = id; this.role = role; this.name = name; this.backend = backend;
        }
        JsonObject json() {
            JsonObject node = new JsonObject();
            node.addProperty("nodeId", id);
            node.addProperty("ignored", false);
            node.add("role", val(role));
            node.add("name", val(name));
            if (!value.isEmpty()) node.add("value", val(value));
            node.addProperty("backendDOMNodeId", backend);
            JsonArray props = new JsonArray();
            addProp(props, "focused", focused);
            addProp(props, "multiline", multiline);
            addProp(props, "readonly", readonly);
            addProp(props, "disabled", disabled);
            if (props.size() > 0) node.add("properties", props);
            return node;
        }
        private static void addProp(JsonArray props, String name, boolean on) {
            if (!on) return;
            JsonObject p = new JsonObject();
            p.addProperty("name", name);
            p.add("value", val("true"));
            props.add(p);
        }
    }

    private static JsonObject val(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("value", text);
        return o;
    }

    private static final class Cmd {
        final String method;
        final JsonObject params;
        Cmd(String method, JsonObject params) { this.method = method; this.params = params; }
    }

    /** 假浏览器：一个页签 P1、主框架 F-P1；AX 节点 / active 探针可按测试切换 */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        volatile AxNode[] nodes = new AxNode[0];
        volatile String url = TARGET_PAGE;
        volatile String docId = "doc-1";
        volatile JsonObject active = activeTarget("TEXTAREA", "", "备注", false, true, false, false);
        volatile WebSocket socket;

        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }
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
        void sendEvent(String json) { socket.send(json); }

        private JsonObject answer(String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                JsonObject page = new JsonObject();
                page.addProperty("targetId", "P1");
                page.addProperty("type", "page");
                page.addProperty("url", url);
                infos.add(page);
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) r.addProperty("sessionId", "S-P1");
            else if ("Page.navigate".equals(method)) r.addProperty("frameId", "F-P1");
            else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-P1");
                frame.addProperty("url", url);
                JsonObject tree = new JsonObject();
                tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Accessibility.getFullAXTree".equals(method)) r = ax();
            else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject vp = new JsonObject();
                vp.addProperty("clientWidth", 1280);
                vp.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", vp);
            } else if ("DOM.resolveNode".equals(method)) {
                JsonObject object = new JsonObject();
                object.addProperty("objectId", "obj-" + params.get("backendNodeId").getAsInt());
                r.add("object", object);
            } else if ("DOM.describeNode".equals(method)) {
                JsonObject node = new JsonObject();
                node.addProperty("backendNodeId", 101);
                r.add("node", node);
            } else if ("Runtime.getProperties".equals(method)) {
                r.add("result", new JsonArray());
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject result = new JsonObject();
                if (expression.contains(")(e,\"active\"")) {
                    result.add("value", active);
                } else if (expression.contains("return info;")) {
                    result.add("value", scene());
                } else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
                else if (expression.contains("location.href")) result.addProperty("value", url);
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Runtime.callFunctionOn".equals(method)) {
                String fn = params.get("functionDeclaration").getAsString();
                JsonArray args = params.has("arguments") && params.get("arguments").isJsonArray()
                        ? params.getAsJsonArray("arguments") : new JsonArray();
                String what = args.size() > 0 && args.get(0).isJsonObject()
                        && args.get(0).getAsJsonObject().has("value") ? args.get(0).getAsJsonObject().get("value").getAsString() : "";
                JsonObject value = new JsonObject();
                if (fn.contains("docVersion:(")) {
                    value.addProperty("executed", true);
                    value.addProperty("docVersion", "v1");
                } else if (fn.startsWith("function(){return {version:")) {
                    value.addProperty("version", "v1");
                } else if ("active".equals(what)) {
                    value = active;
                } else if ("focus".equals(what)) {
                    value.addProperty("executed", true);
                    value.addProperty("focused", true);
                } else {
                    value.addProperty("executed", true);
                }
                JsonObject result = new JsonObject();
                result.add("value", value);
                r.add("result", result);
            }
            return r;
        }

        private JsonObject scene() {
            JsonObject s = new JsonObject();
            s.addProperty("pageVersion", docId + "|" + url + "|3");
            s.addProperty("title", "台账");
            s.addProperty("url", url);
            s.addProperty("visible", true);
            s.addProperty("interactive", true);
            s.addProperty("matches", 1);
            s.addProperty("disabled", false);
            s.addProperty("authRequired", false);
            s.addProperty("text", "查询");
            return s;
        }

        private JsonObject ax() {
            JsonArray list = new JsonArray();
            for (AxNode node : nodes) list.add(node.json());
            JsonObject tree = new JsonObject();
            tree.add("nodes", list);
            return tree;
        }
    }

    private static JsonObject activeTarget(String tag, String role, String name, boolean ce, boolean multiline,
                                           boolean disabled, boolean readOnly) {
        JsonObject target = new JsonObject();
        target.addProperty("tag", tag);
        target.addProperty("role", role);
        target.addProperty("name", name);
        target.addProperty("id", "f1");
        target.addProperty("type", "TEXTAREA".equals(tag) ? "textarea" : "text");
        target.addProperty("value", "");
        target.addProperty("contentEditable", ce);
        target.addProperty("multiline", multiline);
        target.addProperty("disabled", disabled);
        target.addProperty("readOnly", readOnly);
        target.addProperty("inForm", true);
        JsonObject out = new JsonObject();
        out.addProperty("executed", true);
        out.add("target", target);
        return out;
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private MockWebServer server;
    private FakeBrowser fake;
    private BrowserSession session;
    private BrowserManager manager;
    private BrowserActionTool tool;

    @Before public void setUp() throws Exception {
        server = new MockWebServer();
        fake = new FakeBrowser();
        server.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        server.start();
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + server.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
            @Override public String pageEndpoint() { throw new IllegalStateException("有浏览器级端点时不该退回直连页面端点"); }
        }, new CdpClient(3000, 3000));
        session.open(TARGET_PAGE);
        manager = BrowserManager.ofSession(session);
        tool = new BrowserActionTool(session);
    }

    @After public void tearDown() throws Exception {
        if (session != null) session.close();
        if (server != null) server.shutdown();
    }

    private static JsonObject args(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object v = pairs[i + 1];
            if (v instanceof Boolean) o.addProperty(String.valueOf(pairs[i]), (Boolean) v);
            else if (v instanceof JsonElement) o.add(String.valueOf(pairs[i]), (JsonElement) v);
            else o.addProperty(String.valueOf(pairs[i]), String.valueOf(v));
        }
        return o;
    }

    private static AxNode textarea(String id, String name, int backend, boolean focused) {
        AxNode n = new AxNode(id, "textbox", name, backend);
        n.multiline = true;
        n.focused = focused;
        return n;
    }

    private static AxNode node(String id, String role, String name, int backend, boolean focused) {
        AxNode n = new AxNode(id, role, name, backend);
        n.focused = focused;
        return n;
    }

    private JsonObject snapshot(AxNode... nodes) throws Exception {
        fake.nodes = nodes;
        return session.accessibilitySnapshot();
    }

    private int count(String method) {
        int n = 0;
        synchronized (fake.commands) {
            for (Cmd cmd : fake.commands) if (cmd.method.equals(method)) n++;
        }
        return n;
    }

    private String version() {
        return "ax-" + session.enterContext("").snapshotVersion;
    }

    // ==================== 绕过与版本矩阵 ====================

    @Test public void returnAliasCannotBypassHighRisk() {
        // 没有快照、没有会话上下文：所有回车别名都必须 fail-closed 返回高危
        for (String key : Arrays.asList("Enter", "enter", "ENTER", "Return", "return", "RETURN", "NumpadEnter",
                "numpadenter", "kp_enter", "cr", "lf", "\n", "\r", " Return ")) {
            assertTrue("回车别名「" + key + "」不能绕过确认", tool.isHighRisk(args("action", "press_key", "key", key)));
        }
        assertFalse("非回车键保持原样低危", tool.isHighRisk(args("action", "press_key", "key", "Tab")));
        assertFalse("普通字符保持原样低危", tool.isHighRisk(args("action", "press_key", "key", "a")));
    }

    @Test public void typeSubmitAlwaysHighRiskAndOddSubmitTypesDoNotThrow() {
        assertTrue(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "合同", "submit", true)));
        assertTrue(tool.isHighRisk(args("action", "type", "value", "合同", "submit", "true")));
        assertFalse(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "合同", "submit", false)));
        // submit 传对象 / 数组 / null 不抛类型异常，按默认 false 处理
        assertFalse(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "合同", "submit", new JsonObject())));
        assertFalse(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "合同", "submit", new JsonArray())));
        assertFalse(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "合同", "submit", com.google.gson.JsonNull.INSTANCE)));
    }

    @Test public void safeMultilineWithRefOrUniqueFocusIsExempt() throws Exception {
        AxNode area = textarea("k", "备注", 102, true);
        snapshot(area);
        String version = "ax-" + session.enterContext("").snapshotVersion;
        assertFalse("有效 ref + 匹配 expectedVersion + multiline textarea 可以阶段一放行",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version)));
        assertFalse("无 ref + !focusStale + 唯一 focusedNode 是安全多行文本域也可以阶段一放行",
                tool.isHighRisk(args("action", "press_key", "key", "Return")));
        assertFalse("仅 shift 修饰符仍可放行",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "modifiers", "shift")));
        assertFalse("不带 expectedVersion 以外的合法写法（纯版本号）也接受",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", String.valueOf(session.enterContext("").snapshotVersion))));
    }

    @Test public void ctrlOrMetaEnterRemainsHighRiskEvenInMultilineTextbox() throws Exception {
        snapshot(textarea("k", "备注", 102, true));
        String ver = version();
        for (String mods : Arrays.asList("ctrl", "Alt", "meta", "cmd", "control", "ctrl+shift", "hyper")) {
            assertTrue("修饰键「" + mods + "」必须保持高危",
                    tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", ver, "modifiers", mods)));
        }
        assertFalse(tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", ver, "modifiers", "shift")));
        assertFalse(tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", ver, "modifiers", "")));
    }

    @Test public void singleLineTextboxRemainsHighRisk() throws Exception {
        AxNode single = node("k", "textbox", "关键字", 102, true);   // multiline=false
        snapshot(single);
        assertTrue("单行 <input> 回车会隐式提交表单",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Enter")));
    }

    @Test public void nonTextboxRolesIncludingSearchboxRemainHighRisk() throws Exception {
        AxNode search = node("s", "searchbox", "关键字", 102, true);
        search.multiline = true;
        snapshot(search);
        assertTrue("searchbox 经拍板 D2 不放宽",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        for (String[] role : new String[][]{{"button", "确认"}, {"link", "提交"}, {"checkbox", "同意"}, {"combobox", "部门"}}) {
            AxNode n = node("n", role[0], role[1], 101, true);
            n.multiline = true;
            snapshot(n);
            assertTrue("角色 " + role[0] + " 上的回车必须确认",
                    tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        }
    }

    @Test public void disabledOrReadonlyTextareaRemainsHighRisk() throws Exception {
        AxNode disabled = textarea("k", "备注", 102, true);
        disabled.disabled = true;
        snapshot(disabled);
        assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        AxNode readonly = textarea("k", "备注", 102, true);
        readonly.readonly = true;
        snapshot(readonly);
        assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
    }

    @Test public void selectorAndMissingOrMismatchedSnapshotFallBackToHighRisk() throws Exception {
        assertTrue("selector 路径离线不能确认控件类型，必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "selector", "#kw")));
        assertTrue("没有任何快照时高危", tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", "ax-1")));
        snapshot(textarea("k", "备注", 102, true));
        assertTrue("缺 expectedVersion 必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1")));
        assertTrue("expectedVersion 不匹配必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", "ax-999")));
        assertTrue("ref 不存在必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e9", "expectedVersion", "ax-1")));
        assertTrue("无 ref 但给了 selector 必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "selector", "#kw")));
    }

    @Test public void navigatedPageFallsBackToHighRisk() throws Exception {
        snapshot(textarea("k", "备注", 102, true));
        assertFalse(tool.isHighRisk(args("action", "press_key", "key", "Enter")));
        // 主框架导航事件（同 URL 重新导航也算）：快照仍在，但快照后的焦点/节点已失效
        fake.sendEvent("{\"method\":\"Page.frameNavigated\",\"params\":{\"frame\":{\"id\":\"F-P1\",\"url\":\"" + TARGET_PAGE + "\"}},\"sessionId\":\"S-P1\"}");
        long end = System.currentTimeMillis() + 3000;
        while (!session.enterContext("").navigatedSinceSnapshot && System.currentTimeMillis() < end) Thread.sleep(10);
        assertTrue("假浏览器导航事件应被会话记下", session.enterContext("").navigatedSinceSnapshot);
        assertNotNull("导航事件不直接清快照，靠失效标志 fail-closed", session.enterContext("").snapshot);
        assertTrue("导航后带 ref 回车必须退回确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        assertTrue("导航后无 ref 回车也必须退回确认", tool.isHighRisk(args("action", "press_key", "key", "Enter")));
    }

    @Test public void snapshotUrlMismatchWithTabUrlFallsBackToHighRisk() throws Exception {
        snapshot(textarea("k", "备注", 102, true));
        fake.url = "http://oa/other";   // 页签已换页而快照还是旧地址（未收到 frameNavigated 的窗口）
        fake.sendEvent("{\"method\":\"Target.targetInfoChanged\",\"params\":{\"targetInfo\":{\"targetId\":\"P1\",\"type\":\"page\",\"url\":\"http://oa/other\"}}}");
        long end = System.currentTimeMillis() + 3000;
        while (!session.enterContext("").tabUrl.equals("http://oa/other") && System.currentTimeMillis() < end) Thread.sleep(10);
        // 即使导航标志被单独关掉，URL 不一致也 fail-closed
        assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Enter")));
    }

    @Test public void focusStaleAfterMutationFallsBackToHighRisk() throws Exception {
        snapshot(textarea("k", "备注", 102, true));
        session.markFocusStale();   // 等价于快照后做过 click / type / press_key / select_option / 弹窗处理
        assertTrue("focusStale 后无 ref 回车必须退回确认", tool.isHighRisk(args("action", "press_key", "key", "Enter")));
        assertFalse("带 ref + 匹配 expectedVersion 不依赖 focusStale",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
    }

    @Test public void focusOutsideAndAmbiguousFocusFallBackToHighRisk() throws Exception {
        // 焦点在非语义节点（不在引用列表里）：focusOutside
        AxNode container = node("g", "group", "", 0, true);
        snapshot(container);
        assertTrue("焦点在快照引用之外必须退回确认", tool.isHighRisk(args("action", "press_key", "key", "Enter")));
        // 多个节点同时报 focused：focusedNode 返回 null（不猜唯一）
        AxNode first = textarea("a", "备注", 101, true), second = textarea("b", "说明", 102, true);
        snapshot(first, second);
        assertNull("多个 focused 节点不猜唯一", session.enterContext("").snapshot.focusedNode());
        assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Enter")));
    }

    @Test public void dangerousNamedMultilineTextboxRemainsHighRisk() throws Exception {
        for (String name : Arrays.asList("发送消息", "提交审批", "确认提交", "删除记录", "作废说明", "支付备注",
                "send message", "Submit", "delete note", "pay", "approve", "login", "password")) {
            snapshot(textarea("k", name, 102, true));
            assertTrue("危险名「" + name + "」必须确认",
                    tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
            assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Enter")));
        }
        // 站点 denyClickText（与内置高危词不重名的站点自定义字样）
        BrowserSiteStore store = new BrowserSiteStore(tmp.newFolder("sites").toPath());
        BrowserSite site = BrowserSite.of("oa", "办公OA", "http://oa");
        site.denyClickText = new ArrayList<String>(Collections.singletonList("撤单"));
        store.save(site);
        session.setSites(store);
        snapshot(textarea("k", "撤单备注", 102, true));
        assertTrue("站点 denyClickText 命中必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        // browser.dangerousPatterns 命中
        session.setPolicy(BrowserPolicy.parse("", "", "风险词"));
        snapshot(textarea("k", "风险词备注", 102, true));
        assertTrue("配置 dangerousPatterns 命中必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
        // css= 选择器离线无法确认不命中：fail-closed
        session.setPolicy(BrowserPolicy.parse("", "", "css=#danger"));
        snapshot(textarea("k", "备注", 102, true));
        assertTrue("配置 css 选择器危险动作时离线无法确认不命中，必须确认",
                tool.isHighRisk(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version())));
    }

    @Test public void isHighRiskNeverTriggersChromeDetection() {
        final AtomicInteger detections = new AtomicInteger();
        BrowserManager lazy = new BrowserManager(new BrowserConfig()) {
            @Override protected ChromeLauncher.Detection detectBrowser() {
                detections.incrementAndGet();
                return null;
            }
        };
        BrowserActionTool lazyTool = new BrowserActionTool(lazy, new Workspace(tmp.getRoot().toPath().toString()), new BrowserTabHandle(), null);
        assertTrue(lazyTool.isHighRisk(args("action", "press_key", "key", "Enter")));
        assertTrue(lazyTool.isHighRisk(args("action", "press_key", "key", "Return", "ref", "@e1", "expectedVersion", "ax-1")));
        assertTrue(lazyTool.isHighRisk(args("action", "type", "value", "x", "submit", true)));
        assertTrue(lazyTool.isHighRisk(args("action", "upload", "path", "a.txt")));
        assertNull("existingSession 不建会话", lazy.existingSession());
        assertEquals("高危判定是纯元信息路径，绝不能触发 ChromeLauncher.detect / reg.exe", 0, detections.get());
    }

    @Test public void riskDetailExplainsUploadSubmitAndEnter() {
        assertNotNull(tool.riskDetail(args("action", "upload", "path", "a.txt")));
        assertTrue(tool.riskDetail(args("action", "upload", "path", "a.txt")).contains("上传"));
        String submit = tool.riskDetail(args("action", "type", "selector", "#kw", "value", "x", "submit", true));
        assertNotNull(submit);
        assertTrue(submit, submit.contains("回车") || submit.contains("提交"));
        String enter = tool.riskDetail(args("action", "press_key", "key", "Return"));
        assertNotNull(enter);
        assertTrue(enter, enter.contains("回车"));
        assertNull(tool.riskDetail(args("action", "type", "selector", "#kw", "value", "x")));
        assertNull(tool.riskDetail(args("action", "press_key", "key", "Tab")));
    }

    // ==================== 阶段二：活 DOM TOCTOU 复核 ====================

    @Test public void focusDriftBetweenSnapshotAndExecuteBlocksDispatchBeforeKeySent() throws Exception {
        snapshot(textarea("k", "备注", 102, true));
        // 阶段一放行（快照里是多行文本域）——但执行时实时焦点已经漂到按钮上
        JsonObject noRef = args("action", "press_key", "key", "Enter", "timeoutMs", 1000);
        assertFalse(tool.isHighRisk(noRef));
        fake.active = activeTarget("BUTTON", "", "确认删除", false, false, false, false);
        ToolResult blocked = tool.execute(noRef);
        assertFalse("实时焦点漂移必须阻止执行", blocked.ok);
        assertTrue("明确未执行（noSideEffect）：" + blocked.output, blocked.noSideEffect);
        assertTrue(blocked.output, blocked.output.contains("实时焦点已变化") && blocked.output.contains("阻止免确认回车"));
        assertEquals("dispatchKey 一次都不能发", 0, count("Input.dispatchKeyEvent"));

        // 换一份参数重新走：带 ref 的 Return 同样要经过阶段二复核，实时焦点是单行 input 也要拦住
        fake.active = activeTarget("INPUT", "", "关键字", false, false, false, false);
        JsonObject byRef = args("action", "press_key", "key", "Return", "ref", "@e1", "expectedVersion", version(), "timeoutMs", 1000);
        assertFalse(tool.isHighRisk(byRef));
        ToolResult blockedRef = tool.execute(byRef);
        assertFalse(blockedRef.ok);
        assertTrue(blockedRef.noSideEffect);
        assertTrue(blockedRef.output, blockedRef.output.contains("INPUT"));
        assertEquals("阶段二拦下后不能发键", 0, count("Input.dispatchKeyEvent"));

        // 无漂移：实时焦点确实仍是多行文本域 → 正常发 down+up 两次
        fake.active = activeTarget("TEXTAREA", "", "备注", false, true, false, false);
        JsonObject safe = args("action", "press_key", "key", "Enter", "timeoutMs", 1000);
        assertFalse(tool.isHighRisk(safe));
        ToolResult sent = tool.execute(safe);
        assertTrue("实时焦点仍安全时应正常执行：" + sent.output, sent.ok);
        assertEquals("按下 + 抬起", 2, count("Input.dispatchKeyEvent"));
    }

    @Test public void contentEditableDriftToReadOnlyOrDangerousNameIsBlocked() throws Exception {
        AxNode ce = node("c", "textbox", "意见", 201, true);
        ce.multiline = true;
        snapshot(ce);
        JsonObject args = args("action", "press_key", "key", "Enter", "timeoutMs", 1000);
        assertFalse(tool.isHighRisk(args));
        fake.active = activeTarget("DIV", "textbox", "意见", true, true, false, true);   // readOnly
        ToolResult readOnly = tool.execute(args);
        assertFalse(readOnly.ok);
        assertTrue(readOnly.noSideEffect);
        assertEquals(0, count("Input.dispatchKeyEvent"));
        // 危险词（站点 dangerousPatterns）
        session.setPolicy(BrowserPolicy.parse("", "", "审批"));
        JsonObject again = args("action", "press_key", "key", "Enter", "timeoutMs", 1000);
        // 快照已因上次失败？失败未改焦点但 markFocusStale 没走到；ensure snapshot still valid
        session.accessibilitySnapshot();   // 新快照仍聚焦同一个 contenteditable，但名称本身"意见"不命中危险词
        fake.active = activeTarget("DIV", "textbox", "审批意见", true, true, false, false);
        // 直接驱动阶段二校验入口（不依赖是否阶段一放行）：实际落焦元素的可见名称命中危险词也要拦
        JsonObject live = args("action", "press_key", "key", "Enter", "timeoutMs", 1000);
        assertFalse(tool.isHighRisk(live));
        ToolResult dangerous = tool.execute(live);
        assertFalse("实时焦点名称命中危险词必须拦截：" + dangerous.output, dangerous.ok);
        assertTrue(dangerous.output, dangerous.output.contains("阻止免确认回车"));
        assertEquals(0, count("Input.dispatchKeyEvent"));
    }

    // ==================== 嵌套：batch / flow_run / BrowserBatch ====================

    /** 模拟执行器的确认门：高危（含回车白名单没放行的）一律拦下并记数 */
    private static final class HighRiskGate implements BrowserFlowStepGate {
        final List<String> refused = Collections.synchronizedList(new ArrayList<String>());
        @Override public ToolResult review(Tool tool, JsonObject[] argsInOut) {
            if (tool.isHighRisk(argsInOut[0])) {
                refused.add(argsInOut[0].toString());
                return ToolResult.errorWithoutSideEffects("高危操作需要用户确认（测试门禁拒绝）");
            }
            return null;
        }
    }

    private BrowserActionTool flowTool() throws IOException {
        BrowserFlowStore store = new BrowserFlowStore(tmp.newFolder("flows").toPath(),
                new BrowserSiteStore(tmp.newFolder("flow-sites").toPath()));
        manager.setFlows(store);
        Workspace workspace = new Workspace(tmp.newFolder("ws").toPath().toString());
        return new BrowserActionTool(manager, workspace, new BrowserTabHandle(), null);
    }

    @Test public void nestedBatchAndFlowRunStillRouteReturnThroughGate() throws Exception {
        BrowserActionTool action = flowTool();
        HighRiskGate gate = new HighRiskGate();
        JsonObject batch = args("action", "batch");
        JsonArray steps = new JsonArray();
        steps.add(args("action", "press_key", "key", "Return"));
        steps.add(args("action", "press_key", "key", "Enter"));
        batch.add("steps", steps);
        ToolResult batchResult = BrowserFlowStepGate.around(action, gate, () -> action.execute(batch));
        assertFalse("batch 里的 Return 必须经过门禁被拦下", batchResult.ok);
        assertEquals("第一步就停住，不会绕过确认继续跑后面的自然键", 1, gate.refused.size());
        assertEquals(0, count("Input.dispatchKeyEvent"));

        // 单行文本域上的 Enter（阶段一也不放行）
        snapshot(node("k", "textbox", "关键字", 102, true));
        HighRiskGate singleGate = new HighRiskGate();
        JsonObject single = args("action", "batch");
        JsonArray singleSteps = new JsonArray();
        singleSteps.add(args("action", "press_key", "key", "Enter", "ref", "@e1", "expectedVersion", version()));
        single.add("steps", singleSteps);
        ToolResult singleResult = BrowserFlowStepGate.around(action, singleGate, () -> action.execute(single));
        assertFalse(singleResult.ok);
        assertEquals(1, singleGate.refused.size());
        assertTrue(singleGate.refused.get(0), singleGate.refused.get(0).contains("\"Enter\""));
        assertEquals(0, count("Input.dispatchKeyEvent"));

        // flow_run：存一份含 press_key Return 的流程，经门禁同样被拦
        BrowserFlow flow = BrowserFlow.of("enter-flow", "回车流程");
        flow.steps.add(args("action", "press_key", "key", "Return"));
        BrowserFlowStore store = manager.flows();
        store.save(flow);
        HighRiskGate flowGate = new HighRiskGate();
        JsonObject flowRun = args("action", "flow_run", "flowId", "enter-flow");
        ToolResult flowResult = BrowserFlowStepGate.around(action, flowGate, () -> action.execute(flowRun));
        assertFalse("flow_run 里的 Return 不能绕过确认", flowResult.ok);
        assertEquals(1, flowGate.refused.size());
        assertEquals(0, count("Input.dispatchKeyEvent"));
    }

    @Test public void browserBatchRowsAlsoRouteEnterThroughGate() throws Exception {
        BrowserActionTool action = flowTool();
        BrowserFlow flow = BrowserFlow.of("batch-enter", "批量回车");
        BrowserFlow.Input note = new BrowserFlow.Input();
        note.name = "note";
        flow.inputs.add(note);
        flow.steps.add(args("action", "press_key", "key", "Return"));
        // 一行输入：回车步骤必须先过门禁被拦下（不真的连浏览器执行按键）
        Path csv = tmp.newFile("batch-enter.csv").toPath();
        Files.write(csv, "note\nhello\n".getBytes(StandardCharsets.UTF_8));
        BrowserBatchInput input = BrowserBatchInput.read(csv, null, flow, 500);
        Path batches = tmp.newFolder("batches").toPath();
        BrowserBatchState state = BrowserBatchState.create(batches, "b-enter", flow, "digest", input,
                action.workspaceOf().cwd().resolve("batch-out.csv").toString());
        HighRiskGate gate = new HighRiskGate();
        new BrowserBatchRunner(action, null, action.workspaceOf(), 5000, 0).run(state, flow, input, gate, null);
        assertEquals("回车步骤未确认，这一行按失败记", BrowserBatchState.ROW_FAILED, state.rows.get(0).status);
        assertEquals(1, gate.refused.size());
        assertTrue(gate.refused.get(0), gate.refused.get(0).contains("Return"));
        assertEquals(0, count("Input.dispatchKeyEvent"));
    }

    @Test public void desktopEnterStaysStrictAndNotRelaxed() {
        // 桌面侧本批明确不放宽：KeyboardTool 恒高危（ComputerUseSession 的窗口授权细节由 ComputerUseTypeGrantTest 守着）
        com.minion.core.tools.computeruse.KeyboardTool keyboard = new com.minion.core.tools.computeruse.KeyboardTool();
        assertTrue(keyboard.isHighRisk(args("action", "pressKey", "key", "enter")));
    }
}
