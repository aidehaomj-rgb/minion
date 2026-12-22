package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.P0LedgerToolRun;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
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
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * P1-1 回归（2026-12-22 审查返工）：浏览器写动作失败之后，「没发出」只认写前预检自带的证据。
 *
 * <p>每条用例都走真实触发路径：生产装配的 {@code ToolExecutor}（账本的 before / after 挂载点都在里面）→
 * {@code BrowserActionTool.execute} → {@code BrowserSession} / {@code BrowserReliability} 真实的动作流程 →
 * {@code closedLoopAfterRun} → {@code RecoverySupport.afterToolExecution} → {@code ActionLedger}。
 * 浏览器是 MockWebServer 上的假 CDP 端点（录制夹具）：页面脚本的真实回包由它照脚本给，不启动 Chrome。
 * 这里不冒充 Chrome；真实浏览器上的那一份在 BrowserClosedLoopDispatchedFailureRealTest。</p>
 */
public class BrowserClosedLoopNotSentRegressionTest {
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    /**
     * 一个页签（http://oa/form）：{@code #editor} 是空的 contenteditable，{@code #sticky} / {@code #sticky2} 是清不掉的 contenteditable，
     * {@code #del} 是文字带「删除」的按钮。
     */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        /** 页面收到的 Input.insertText 次数（打字发出去了几次） */
        volatile int inserts;
        volatile String insertedText = "";
        /** typeFinish 的回读是不是空的（页面把输入拦下了） */
        volatile boolean readbackEmpty = true;
        volatile String editorValue = "";
        /** 页面收到的点击脚本次数 */
        volatile int clicks;

        @Override public void onOpen(WebSocket ws, Response response) { }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public synchronized void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(new Cmd(sessionId, method, params));
            if ("Input.insertText".equals(method)) { inserts++; insertedText = params.get("text").getAsString(); }
            JsonObject resp = new JsonObject();
            resp.addProperty("id", msg.get("id").getAsInt());
            if (!sessionId.isEmpty()) resp.addProperty("sessionId", sessionId);
            resp.add("result", answer(sessionId, method, params));
            ws.send(resp.toString());
        }

        private JsonObject answer(String sessionId, String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                JsonObject o = new JsonObject(); o.addProperty("targetId", "P1"); o.addProperty("type", "page"); o.addProperty("url", "about:blank");
                infos.add(o);
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "S-P1");
            } else if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F1");
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F1"); frame.addProperty("url", "http://oa/form");
                JsonObject tree = new JsonObject(); tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                r.add("result", evaluateValue(evaluate(expression)));
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 1280); viewport.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", viewport);
            }
            return r;
        }

        /** 页面脚本按调用顺序回什么 */
        private JsonElement evaluate(String expression) {
            if (expression.contains("hitText") && expression.contains("hitSelector")) {
                JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                probe.addProperty("text", "删除订单"); probe.addProperty("hitText", "删除");
                probe.addProperty("hitSelector", ""); probe.addProperty("submission", false);
                return probe;
            }
            if (expression.contains("return info;")) {
                boolean editor = expression.contains("\"#editor");   // #editor / #editor2 / #editor3 都是空的 contenteditable
                boolean sticky = expression.contains("\"#sticky\"") || expression.contains("\"#sticky2\"");
                JsonObject scene = new JsonObject();
                scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "表单"); scene.addProperty("url", "http://oa/form");
                boolean present = editor || sticky;
                scene.addProperty("visible", present); scene.addProperty("interactive", present); scene.addProperty("matches", present ? 1 : 0);
                scene.addProperty("disabled", false); scene.addProperty("authRequired", false);
                scene.addProperty("tag", present ? "DIV" : ""); scene.addProperty("contentEditable", present);
                String value = editor ? editorValue : expression.contains("\"#sticky2\"") ? "请重观察后再试" : expression.contains("\"#sticky\"") ? "未执行" : "";
                scene.addProperty("value", value);
                scene.addProperty("text", value);
                return scene;
            }
            // 选择器路径 type 的第一步：聚焦、全选（之后由原生 insertText 写入）
            if (expression.contains("selectAllChildren(e);return {executed:true,contentEditable:true")) {
                JsonObject op = new JsonObject();
                op.addProperty("executed", true); op.addProperty("contentEditable", true); op.addProperty("before", editorValue);
                return op;
            }
            if (expression.contains(",\"typeFinish\",")) {
                JsonObject finish = new JsonObject();
                String now = readbackEmpty ? "" : insertedText;
                finish.addProperty("executed", true); finish.addProperty("value", now); finish.addProperty("matches", !readbackEmpty);
                if (!readbackEmpty) editorValue = now;
                return finish;
            }
            if (expression.contains(",\"clear\",")) {
                JsonObject cleared = new JsonObject();
                cleared.addProperty("executed", false);
                cleared.addProperty("value", expression.contains("\"#sticky2\"") ? "请重观察后再试" : "未执行");
                cleared.addProperty("contentEditable", true); cleared.addProperty("tag", "DIV");
                return cleared;
            }
            if (expression.contains("document.readyState")) return new JsonPrimitive("complete");
            if (expression.contains("e.click();")) { clicks++; JsonObject done = new JsonObject(); done.addProperty("executed", true); return done; }
            if (expression.contains("location.href")) return new JsonPrimitive("http://oa/form");
            return new JsonPrimitive(true);
        }

        private JsonObject evaluateValue(JsonElement value) {
            JsonObject result = new JsonObject();
            result.add("value", value);
            return result;
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private MockWebServer browser;
    private FakeBrowser fake;
    private BrowserSession session;
    private BrowserManager manager;
    private FakeConfirmUi confirmUi;
    private AgentLoop loop;
    private BrowserActionTool tool;
    /** 动作跑完那一刻会话报出来的闩锁（模拟动作把会话带进了「等人」/「接管」）；null = 真实的 */
    private volatile JsonObject latchAfterAction;

    @Before public void connectThroughTheProductionPath() throws Exception {
        browser = new MockWebServer();
        fake = new FakeBrowser();
        browser.enqueue(new MockResponse().withWebSocketUpgrade(fake));
        browser.start();
        session = new BrowserSession(new ChromeLauncher("", 1, Paths.get("."), false, 1000) {
            @Override public String browserEndpoint() { return "ws://127.0.0.1:" + browser.getPort() + "/devtools/browser/fake"; }
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
        }, new CdpClient(3000, 3000)) {
            @Override public synchronized JsonObject latchState() {
                JsonObject forced = latchAfterAction;
                return forced != null ? forced.deepCopy() : super.latchState();
            }
        };
        manager = BrowserManager.ofSession(session);
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", "http://oa/form"));
        if (!opened.ok) fail("open: " + opened.output);

        Path root = tmp.newFolder("ws").toPath();
        Workspace workspace = new Workspace(root.toString());
        confirmUi = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")), confirmUi).forSession("sess-rework");
        tool = new BrowserActionTool(manager, workspace, null, gate);
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        loop = new AgentLoop(new FakeLlmClient(), registry, new SystemPromptBuilder(null), gate,
                new AgentUi() { }, null, workspace, Session.create(workspace.workDir(), "fake"));
    }

    @After public void disconnect() throws Exception {
        if (loop != null) try { loop.shutdown(); } catch (RuntimeException ignored) { }
        if (session != null) session.close();
        if (browser != null) browser.shutdown();
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    /** 经生产装配的 ToolExecutor 跑一次 BrowserAction（账本的 before / after 挂载点都在这一条路上） */
    private ToolResult run(String callId, JsonObject args) throws Exception {
        return P0LedgerToolRun.run(loop, callId, "BrowserAction", args);
    }

    /** 这次调用在账本里的最新一条 */
    private ActionEvent ledgerRecord(String callId) throws Exception {
        for (ActionEvent e : loop.actionLedger().latestByActionId(loop.session().id).values())
            if (callId.equals(e.getAttributes().get("toolCallId"))) return e;
        throw new AssertionError("账本里没有这次调用: " + callId);
    }

    private static JsonObject closedLoopOf(ToolResult r) {
        assertNotNull(r);
        String s = r.output == null ? "" : r.output.trim();
        if (s.startsWith("{")) {
            JsonObject obj = new JsonParser().parseString(s).getAsJsonObject();
            assertTrue("回执缺少 closedLoop 块: " + r.output, obj.has("closedLoop"));
            return obj.getAsJsonObject("closedLoop");
        }
        int idx = r.output == null ? -1 : r.output.lastIndexOf("[closedLoop] ");
        assertTrue("非 JSON 回执缺少 [closedLoop] 后缀: " + r.output, idx >= 0);
        return new JsonParser().parseString(r.output.substring(idx + "[closedLoop] ".length()).trim()).getAsJsonObject();
    }

    private static String text(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    /** 已发出之后的失败：结果不带 noSideEffect、闭环不说没发出、账本停在 UNKNOWN */
    private void assertDispatchedFailureStaysUnknown(ToolResult r, String callId) throws Exception {
        assertFalse(r.output, r.ok);
        assertFalse("已发出的失败不能带 noSideEffect: " + r.output, r.noSideEffect);
        JsonObject cl = closedLoopOf(r);
        assertEquals("闭环回读: " + cl, "uncertain", text(cl, "readback"));
        assertEquals("闭环状态: " + cl, "unknown", text(cl, "status"));
        ActionEvent ledger = ledgerRecord(callId);
        assertEquals("账本状态", ActionStatus.UNKNOWN, ledger.getStatus());
        assertEquals("receipt_lost", ledger.getAttributes().get("deliveryEvidence"));
    }

    // ==================== a. 已发出输入、回读为空 ====================

    @Test public void typedTextWhoseReadbackComesBackEmptyIsUnknownAndIsNeverRetried() throws Exception {
        JsonObject a = json("action", "type", "selector", "#editor", "expectedVersion", "pv", "value", "要写进去的话");
        ToolResult r = run("call-empty-readback", a);
        assertDispatchedFailureStaysUnknown(r, "call-empty-readback");
        assertTrue("走的要是上游那条真实报错: " + r.output, r.output.contains("文字没有写进"));
        assertEquals("输入确实发出去了（一次）", 1, fake.inserts);

        // 可能已发出的失败之后，宿主不许模型原样再来一次：一模一样的调用到不了页面，两次调用在账本里都不是「没发出」
        ToolResult again = run("call-empty-readback-again", a);
        assertFalse(again.output, again.ok);
        assertFalse("被宿主拦下的重试也不能说成没发出过什么" + again.output, again.noSideEffect || again.output.contains("not_sent"));
        assertEquals("页面没有收到第二次输入", 1, fake.inserts);
        assertNotEquals(ActionStatus.NOT_SENT, ledgerRecord("call-empty-readback-again").getStatus());
    }

    // ==================== c. 报错文字 / 动作后的闩锁都不是「没发出」的证据 ====================

    @Test public void postDispatchFailuresThatMerelyMentionNotExecutedOrReobserveAreNotNotSent() throws Exception {
        ToolResult notExecuted = run("call-sticky", json("action", "clear", "selector", "#sticky", "expectedVersion", "pv"));
        assertDispatchedFailureStaysUnknown(notExecuted, "call-sticky");
        assertTrue(notExecuted.output, notExecuted.output.contains("未执行"));

        ToolResult reobserve = run("call-sticky2", json("action", "clear", "selector", "#sticky2", "expectedVersion", "pv"));
        assertDispatchedFailureStaysUnknown(reobserve, "call-sticky2");
        assertTrue(reobserve.output, reobserve.output.contains("重观察"));
    }

    @Test public void latchStateAfterTheActionDoesNotProveTheActionWasNotDispatched() throws Exception {
        // 动作跑完那一刻会话报「用户正在接管」
        latchAfterAction = json("status", "waiting_user", "reason", "用户正在接管浏览器（右侧面板上点了「接管」）");
        latchAfterAction.addProperty("userTakeover", true);
        assertDispatchedFailureStaysUnknown(run("call-takeover-latch",
                json("action", "type", "selector", "#editor", "expectedVersion", "pv", "value", "接管时的第一次")), "call-takeover-latch");

        // 动作跑完那一刻会话报「停下来等人」（登录暂停）
        latchAfterAction = json("status", "waiting_user", "reason", "需要登录：当前在登录页");
        latchAfterAction.addProperty("resumeToken", "tok");
        assertDispatchedFailureStaysUnknown(run("call-waiting-latch",
                json("action", "type", "selector", "#editor2", "expectedVersion", "pv", "value", "等人时的第一次")), "call-waiting-latch");

        assertEquals("两次调用各打了一次字，都没有自动重发", 2, fake.inserts);
    }

    // ==================== d. 写前拒绝：源头就带证据 ====================

    /** 写前预检拒绝：结果带 noSideEffect、闭环 not_sent、账本 NOT_SENT，页面没收到点击 */
    private void assertRefusedBeforeDispatch(ToolResult r, String callId) throws Exception {
        assertFalse(r.output, r.ok);
        assertTrue("写前预检拒绝要在源头带 noSideEffect: " + r.output, r.noSideEffect);
        JsonObject cl = closedLoopOf(r);
        assertEquals("闭环回读: " + cl, "not_sent", text(cl, "readback"));
        ActionEvent ledger = ledgerRecord(callId);
        assertEquals(ActionStatus.NOT_SENT, ledger.getStatus());
        assertEquals("false", ledger.getAttributes().get("dispatched"));
        assertEquals(0, fake.clicks);
    }

    @Test public void dangerousClickRefusedBeforeDispatchIsNotSent() throws Exception {
        session.setPolicy(BrowserPolicy.parse("", "", "删除"));
        JsonObject unconfirmed = json("action", "click", "selector", "#del", "expectedVersion", "pv", "receiptSelector", "#out", "receiptText", "done");
        ToolResult noConsent = run("call-danger-unconfirmed", unconfirmed);
        assertRefusedBeforeDispatch(noConsent, "call-danger-unconfirmed");
        assertTrue(noConsent.output, noConsent.output.contains("危险动作未执行"));

        // 用户在确认卡上点了拒绝：报错文字里没有「未执行」三个字，也同样是写前拒绝
        JsonObject declined = json("action", "click", "selector", "#del", "expectedVersion", "pv", "receiptSelector", "#out", "receiptText", "done");
        declined.addProperty("userConfirmed", true);
        ToolResult refused = run("call-danger-declined", declined);
        assertRefusedBeforeDispatch(refused, "call-danger-declined");
        assertTrue(refused.output, refused.output.contains("危险动作被拒绝"));
        assertEquals("确认卡问过一次", 1, confirmUi.asked.size());
    }

    @Test public void takeoverOrPauseBeforeTheActionIsStillNotSent() throws Exception {
        JsonObject a = json("action", "type", "selector", "#editor", "expectedVersion", "pv", "value", "要写进去的话");
        session.pauseForUserTakeover();
        assertRefusedBeforeDispatch(run("call-takeover", a), "call-takeover");
        session.resumeFromUserTakeover();

        assertTrue(new BrowserActionTool(manager, tool.workspaceOf()).execute(json("action", "manual_takeover", "value", "请登录")).ok);
        ToolResult paused = run("call-paused", a);
        assertFalse(paused.output, paused.ok);
        assertTrue(paused.output, paused.noSideEffect);
        assertEquals("not_sent", text(closedLoopOf(paused), "readback"));
        assertEquals(ActionStatus.NOT_SENT, ledgerRecord("call-paused").getStatus());
        assertEquals("闸口拦下的调用一个字都没打", 0, fake.inserts);
    }

    // ==================== 对照：正常路径不受影响 ====================

    @Test public void normalTypingIsStillVerifiedOnce() throws Exception {
        fake.readbackEmpty = false;
        ToolResult r = run("call-ok", json("action", "type", "selector", "#editor", "expectedVersion", "pv", "value", "正常写入"));
        assertTrue(r.output, r.ok);
        assertEquals("verified", text(closedLoopOf(r), "readback"));
        assertEquals(1, fake.inserts);
        assertEquals(ActionStatus.OBSERVED, ledgerRecord("call-ok").getStatus());
    }
}
