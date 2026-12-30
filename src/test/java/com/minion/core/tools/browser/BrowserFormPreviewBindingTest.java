package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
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
 * 组合 2 第二批：表单预演的确认卡正文与执行前绑定核对。走真实的 {@link BrowserActionTool#execute} 入口和真实快照对象；
 * 浏览器是 MockWebServer 上的假调试端点（搭法同 BrowserEnterRiskTest），AX 节点按测试写好的返回，不需要真实 Chrome。
 */
public class BrowserFormPreviewBindingTest {
    private static final String TARGET_PAGE = "http://oa/apply?token=secret-token-123";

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

    /** 假浏览器：一个页签 P1、主框架 F-P1；AX 节点、页面地址、文档号可按测试切换 */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        volatile AxNode[] nodes = new AxNode[0];
        volatile String url = TARGET_PAGE;
        volatile String docId = "doc-1";
        /** 设了就让取 AX 树的 CDP 命令直接报错（模拟超时 / 断线 / 页签关闭） */
        volatile String axCdpError;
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
            if ("Accessibility.getFullAXTree".equals(method) && axCdpError != null) {
                JsonObject error = new JsonObject();
                error.addProperty("code", -32000);
                error.addProperty("message", axCdpError);
                resp.add("error", error);
                ws.send(resp.toString());
                return;
            }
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
                page.addProperty("url", url);
                infos.add(page);
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) r.addProperty("sessionId", "S-P1");
            else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-P1");
                frame.addProperty("url", url);
                JsonObject tree = new JsonObject();
                tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                JsonArray list = new JsonArray();
                for (AxNode node : nodes) list.add(node.json());
                r.add("nodes", list);
            } else if ("DOM.resolveNode".equals(method)) {
                JsonObject object = new JsonObject();
                object.addProperty("objectId", "obj-" + params.get("backendNodeId").getAsInt());
                r.add("object", object);
            } else if ("DOM.describeNode".equals(method)) {
                JsonObject node = new JsonObject();
                node.addProperty("backendNodeId", params.has("backendNodeId") ? params.get("backendNodeId").getAsInt() : 101);
                r.add("node", node);
            } else if ("Runtime.getProperties".equals(method)) {
                r.add("result", new JsonArray());
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject result = new JsonObject();
                if (expression.contains("return info;")) result.add("value", scene());
                else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
                else if (expression.contains("location.href")) result.addProperty("value", url);
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Runtime.callFunctionOn".equals(method)) {
                String fn = params.get("functionDeclaration").getAsString();
                JsonArray callArgs = params.has("arguments") && params.get("arguments").isJsonArray()
                        ? params.getAsJsonArray("arguments") : new JsonArray();
                String what = callArgs.size() > 0 && callArgs.get(0).isJsonObject()
                        && callArgs.get(0).getAsJsonObject().has("value") ? callArgs.get(0).getAsJsonObject().get("value").getAsString() : "";
                JsonObject value = new JsonObject();
                if (fn.contains("docVersion:(")) {
                    value.addProperty("executed", true);
                    value.addProperty("docVersion", "v1");
                } else if (fn.startsWith("function(){return {version:")) {
                    value.addProperty("version", "v1");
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
            s.addProperty("title", "申请页");
            s.addProperty("url", url);
            s.addProperty("visible", true);
            s.addProperty("interactive", true);
            s.addProperty("matches", 1);
            s.addProperty("disabled", false);
            s.addProperty("authRequired", false);
            s.addProperty("text", "申请");
            return s;
        }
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
        tool = new BrowserActionTool(manager, new Workspace(tmp.getRoot().toPath().toString()), new BrowserTabHandle(), null);
    }

    @After public void tearDown() throws Exception {
        if (session != null) session.close();
        if (server != null) server.shutdown();
    }

    private static JsonObject args(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static AxNode field(String id, String name, String value, int backend) {
        AxNode n = new AxNode(id, "textbox", name, backend);
        n.value = value;
        return n;
    }

    /** 表单页：申请人 = 张三、金额 = 10、密码 = p-1 */
    private AxNode[] form(String applicant, String amount) {
        return new AxNode[]{field("a", "申请人", applicant, 101), field("b", "金额", amount, 102), field("c", "密码", "p-1", 103)};
    }

    private void snapshot(AxNode... nodes) throws IOException {
        fake.nodes = nodes;
        session.accessibilitySnapshot();
    }

    private int count(String method) {
        int n = 0;
        synchronized (fake.commands) {
            for (Cmd cmd : fake.commands) if (cmd.method.equals(method)) n++;
        }
        return n;
    }

    /** 这一次执行发出了多少浏览器写命令（按键、输入文字） */
    private int writes() { return count("Input.dispatchKeyEvent") + count("Input.insertText"); }

    /** 页面函数调用也一次都不该有（核对只读快照，不往页面里注入动作） */
    private int pageCalls() { return count("Runtime.callFunctionOn"); }

    private JsonObject typeSubmit(String value) {
        return args("action", "type", "ref", "@e2", "expectedVersion", "ax-" + session.enterContext("").snapshotVersion,
                "value", value, "submit", "true");
    }

    private JsonObject enter() {
        return args("action", "press_key", "key", "Enter", "ref", "@e2", "expectedVersion", "ax-" + session.enterContext("").snapshotVersion, "timeoutMs", "1000");
    }

    // ==================== 确认卡正文 ====================

    @Test public void submitAndEnterCardsCarryTheBaseSentenceAndThePreview() throws Exception {
        snapshot(form("张三", "10"));
        String type = tool.riskDetail(typeSubmit("20"));
        assertTrue(type, type.startsWith("在网页里输入文字后按回车（可能提交表单或发送内容）\n表单预演（targetId=P1，文档="));
        assertTrue(type, type.contains("字段「金额」: \"10\" → \"20\""));
        assertTrue(type, type.contains("以上是按最近一次 AX 快照预演的输入结果，尚未输入"));
        String append = tool.riskDetail(args("action", "type", "ref", "@e2", "expectedVersion", "ax-1", "value", "5", "submit", "true", "mode", "append"));
        assertTrue(append, append.contains("字段「金额」: \"10\" → \"105\""));
        String enter = tool.riskDetail(enter());
        assertTrue(enter, enter.startsWith("在网页上按回车（可能提交表单或激活按钮）\n表单预演（"));
        assertTrue(enter, enter.contains("字段「申请人」: 当前值 \"张三\""));
        assertTrue(enter, enter.contains("字段「金额」: 当前值 \"10\""));
        assertTrue(enter, enter.contains("回车提交预演（基于最近一次 AX 快照，执行前将重新核对页面字段未变）"));
    }

    @Test public void passwordAndUrlTokenNeverReachTheCard() throws Exception {
        snapshot(form("张三", "10"));
        String enter = tool.riskDetail(enter());
        assertTrue(enter, enter.contains("字段「密码」: 当前值 \"***\""));
        assertFalse(enter, enter.contains("p-1"));
        assertFalse(enter, enter.contains("secret-token-123"));
        assertFalse(enter, enter.contains("token="));
    }

    @Test public void cardsWithoutUsableSnapshotAreWordForWordTheBaseline() throws Exception {
        // 没有快照
        assertEquals("在网页里输入文字后按回车（可能提交表单或发送内容）", tool.riskDetail(typeSubmit("20")));
        assertEquals("在网页上按回车（可能提交表单或激活按钮）", tool.riskDetail(enter()));
        assertEquals("上传本机文件到当前网页（可能把本地文件内容发送给站点）", tool.riskDetail(args("action", "upload", "path", "a.txt")));
        // 快照之后页签地址变了：快照不再属于当前页
    }

    @Test public void lowRiskCallsStillReturnNullAndRiskJudgementIsUntouched() throws Exception {
        snapshot(form("张三", "10"));
        assertNull(tool.riskDetail(args("action", "type", "selector", "#kw", "value", "x")));
        assertNull(tool.riskDetail(args("action", "press_key", "key", "Tab")));
        assertNull(tool.riskDetail(args("action", "click", "selector", "#ok")));
        assertTrue(tool.isHighRisk(typeSubmit("20")));
        assertTrue(tool.isHighRisk(args("action", "press_key", "key", "Return")));
        assertTrue(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "x", "submit", "true")));
        assertFalse(tool.isHighRisk(args("action", "type", "selector", "#kw", "value", "x", "submit", "false")));
        assertFalse(tool.isHighRisk(args("action", "press_key", "key", "Tab")));
        assertTrue(tool.isHighRisk(args("action", "upload", "path", "a.txt")));
    }

    // ==================== 执行前绑定核对 ====================

    @Test public void unchangedPageRunsTheWriteExactlyOnce() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        String card = tool.riskDetail(type);
        assertTrue(card.contains("\"10\" → \"20\""));
        long versionBefore = session.enterContext("").snapshotVersion, epochBefore = session.observationEpoch();
        int before = writes();
        ToolResult result = tool.execute(type);
        assertTrue(result.output, result.ok);
        assertTrue(writes() - before > 0);
        // 执行前的核对不算一次新观察：快照版本号和观察代数都没动，模型手里的 ref + expectedVersion 一直有效
        assertEquals(versionBefore, session.enterContext("").snapshotVersion);
        assertEquals(epochBefore, session.observationEpoch());

        snapshot(form("张三", "10"));
        JsonObject enter = enter();
        tool.riskDetail(enter);
        before = writes();
        ToolResult ranenter = tool.execute(enter);
        assertTrue(ranenter.output, ranenter.ok);
        assertEquals("按下 + 抬起", 2, writes() - before);
    }

    @Test public void fieldChangedAfterTheCardRefusesBeforeAnyWrite() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        tool.riskDetail(type);
        // 用户或脚本在确认之后改了另一个字段
        fake.nodes = form("李四", "10");
        int before = writes();
        int pageCallsBefore = pageCalls();
        ToolResult refused = tool.execute(type);
        assertFalse(refused.output, refused.ok);
        assertTrue("明确未执行：" + refused.output, refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("表单预演") && refused.output.contains("已变化") && refused.output.contains("未执行"));
        assertEquals("写动作一次都不能发", 0, writes() - before);
        assertEquals("核对只读快照，不往页面里注入任何函数调用", 0, pageCalls() - pageCallsBefore);

        // 回车同样被拦
        fake.nodes = form("张三", "10");
        snapshot(form("张三", "10"));
        JsonObject enter = enter();
        tool.riskDetail(enter);
        fake.nodes = form("张三", "11");
        before = writes();
        ToolResult refusedEnter = tool.execute(enter);
        assertFalse(refusedEnter.output, refusedEnter.ok);
        assertTrue(refusedEnter.noSideEffect);
        assertTrue(refusedEnter.output, refusedEnter.output.contains("未执行"));
        assertEquals(0, writes() - before);

        // 重新观察、看了新的预演卡之后再提交：放行
        snapshot(form("张三", "11"));
        JsonObject fresh = enter();
        String newCard = tool.riskDetail(fresh);
        assertTrue(newCard, newCard.contains("当前值 \"11\""));
        before = writes();
        ToolResult ranfresh = tool.execute(fresh);
        assertTrue(ranfresh.output, ranfresh.ok);
        assertEquals("只执行了那一次", 2, writes() - before);
    }

    @Test public void reobserveDoesNotResendAfterAPreviewRefusal() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject withReobserve = args("action", "type", "ref", "@e2", "expectedVersion", "ax-" + session.enterContext("").snapshotVersion,
                "value", "20", "submit", "true", "reobserve", "true");
        tool.riskDetail(withReobserve);
        fake.nodes = form("张三", "12");
        long versionBefore = session.enterContext("").snapshotVersion, epochBefore = session.observationEpoch();
        int before = writes();
        int axBefore = count("Accessibility.getFullAXTree");
        ToolResult refused = tool.execute(withReobserve);
        assertFalse(refused.ok);
        assertTrue(refused.output, refused.noSideEffect);
        assertEquals(0, writes() - before);
        // 拒绝不是「观察过期」：闭环不会替它重新观察再重发，快照版本和观察代数都没动
        assertEquals("核对只读了一次 AX 树", 1, count("Accessibility.getFullAXTree") - axBefore);
        assertEquals(versionBefore, session.enterContext("").snapshotVersion);
        assertEquals(epochBefore, session.observationEpoch());
    }

    @Test public void navigationOrAddressChangeAfterTheCardRefuses() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        tool.riskDetail(type);
        fake.docId = "doc-2";
        int before = writes();
        ToolResult refused = tool.execute(type);
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("已变化") && refused.output.contains("未执行"));
        assertEquals(0, writes() - before);

        // 同一文档、只是修订号变了，字段也没变：不算变化
        fake.docId = "doc-1";
        snapshot(form("张三", "10"));
        JsonObject same = typeSubmit("20");
        tool.riskDetail(same);
        before = writes();
        assertTrue(tool.execute(same).ok);
        assertTrue(writes() - before > 0);

        // 地址变了（跳到别处）
        snapshot(form("张三", "10"));
        JsonObject moved = enter();
        tool.riskDetail(moved);
        fake.url = "http://oa/apply-done";
        before = writes();
        ToolResult refusedUrl = tool.execute(moved);
        assertFalse(refusedUrl.output, refusedUrl.ok);
        assertTrue(refusedUrl.noSideEffect);
        assertTrue(refusedUrl.output, refusedUrl.output.contains("未执行"));
        assertEquals(0, writes() - before);
    }

    @Test public void callNamingAnUnknownTabGetsThePlainCardAndIsStillRefused() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject elsewhere = args("action", "type", "ref", "@e2", "expectedVersion", "ax-" + session.enterContext("").snapshotVersion,
                "value", "20", "submit", "true", "targetId", "P9");
        // 参数点名的是不存在的页签：没有可预演的快照，卡片与原先一字不差，也不登记令牌
        assertEquals("在网页里输入文字后按回车（可能提交表单或发送内容）", tool.riskDetail(elsewhere));
        int before = writes();
        ToolResult refused = tool.execute(elsewhere);
        assertFalse(refused.output, refused.ok);
        assertEquals(0, writes() - before);
    }

    @Test public void unreadableFreshSnapshotRefusesClosed() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        tool.riskDetail(type);
        fake.axCdpError = "CDP 命令超时";
        int before = writes();
        ToolResult refused = tool.execute(type);
        assertFalse(refused.output, refused.ok);
        assertTrue(refused.noSideEffect);
        assertTrue(refused.output, refused.output.contains("无法读取最新表单快照") && refused.output.contains("未执行"));
        assertEquals(0, writes() - before);
    }

    @Test public void usedTokenIsNotReused() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        tool.riskDetail(type);
        fake.nodes = form("李四", "10");
        assertTrue(tool.execute(type).noSideEffect);
        // 令牌核对时已经取走：同一份参数再来，没有令牌可用，不会拿旧令牌再核对一次，也不会拿它拦第二次
        fake.nodes = form("张三", "10");
        int before = writes();
        assertTrue(tool.execute(type).ok);
        assertTrue(writes() - before > 0);
    }

    @Test public void callsWithoutACardRunExactlyAsBefore() throws Exception {
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        int before = writes();
        assertTrue(tool.execute(type).ok);
        assertTrue(writes() - before > 0);
        // 上传不绑定
        assertEquals("上传本机文件到当前网页（可能把本地文件内容发送给站点）", tool.riskDetail(args("action", "upload", "path", "a.txt")));
    }

    @Test public void switchOffRestoresTheBaselineCardAndExecution() throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        config.set("evidence.formPreview.enabled", "false");
        BrowserActionTool off = new BrowserActionTool(manager, new Workspace(tmp.getRoot().toPath().toString()),
                new BrowserTabHandle(), new ConfirmGate(config, null));
        snapshot(form("张三", "10"));
        JsonObject type = typeSubmit("20");
        assertEquals("在网页里输入文字后按回车（可能提交表单或发送内容）", off.riskDetail(type));
        assertEquals("在网页上按回车（可能提交表单或激活按钮）", off.riskDetail(enter()));
        // 开关关着时没有登记令牌：页面变了也照原流程执行
        fake.nodes = form("李四", "10");
        int before = writes();
        assertTrue(off.execute(type).ok);
        assertTrue(writes() - before > 0);
    }

    @Test public void previewIsBoundedForTheGateLog() throws Exception {
        List<AxNode> many = new ArrayList<AxNode>();
        for (int i = 0; i < 30; i++) many.add(field("f" + i, "字段" + i, repeat('值', 120), 200 + i));
        snapshot(many.toArray(new AxNode[0]));
        String enter = tool.riskDetail(enter());
        assertTrue(enter, enter.length() <= 1500);
        int lines = enter.split("\n").length;
        assertTrue(enter, lines <= 12);
        assertTrue(enter, enter.contains("…另有 "));
        assertFalse(enter, enter.contains(repeat('值', 41)));
    }

    private static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }
}
