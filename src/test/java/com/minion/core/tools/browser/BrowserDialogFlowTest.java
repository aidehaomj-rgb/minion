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
 * 页面弹窗（内网浏览器方案 BR3）不靠 Chrome 的那部分：用 MockWebServer 模拟浏览器级调试端点。
 * 点「确认提交」时页面的脚本弹出对话框——假浏览器先报 Page.javascriptDialogOpening，把那条求值命令扣住不回，
 * 等收到 Page.handleJavaScriptDialog 才报关闭、放行。盯着的是：动作带着弹窗内容回来而不是干等超时、弹窗开着时别的动作被挡、
 * 处理之后接着核对回执、不重复点击、三种策略各走各的；挂了离开确认时导航同样被挡、处理后放行。这里不冒充 Chrome：真实 Chrome 上的那一份在 BrowserDialogTest。
 */
public class BrowserDialogFlowTest {
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    /** 一个页签（http://oa/form）：选择器路径的点击脚本（e.click()）会弹出对话框；挂了离开确认时导航也会弹 */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        volatile WebSocket socket;
        /** 被弹窗扣住的那条命令，和放行时回给它的结果 */
        private JsonObject held, heldReply;
        private String heldSession = "";
        String dialogType = "confirm";
        /** 接下来点击时弹不弹对话框 */
        boolean dialogs = true;
        /** 接下来导航时弹不弹「离开确认」（beforeunload） */
        boolean leaveConfirmation;
        /** 点击脚本跑完了（没弹窗的那条路） */
        volatile boolean clicked;
        /** 页面收到的处理结果：accept → true / dismiss → false；没处理过 = null */
        volatile Boolean accepted;

        @Override public void onOpen(WebSocket ws, Response response) { socket = ws; }
        @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }

        @Override public synchronized void onMessage(WebSocket ws, String text) {
            JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
            String method = msg.get("method").getAsString();
            String sessionId = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            commands.add(new Cmd(sessionId, method, params));
            if ("Page.handleJavaScriptDialog".equals(method)) {
                accepted = !params.has("accept") || params.get("accept").getAsBoolean();
                reply(ws, msg, sessionId, new JsonObject());
                JsonObject closed = event(sessionId, "Page.javascriptDialogClosed");
                closed.getAsJsonObject("params").addProperty("result", accepted);
                closed.getAsJsonObject("params").addProperty("userInput", accepted && params.has("promptText") ? params.get("promptText").getAsString() : "");
                ws.send(closed.toString());
                if (held != null) { JsonObject back = held; held = null; reply(ws, back, heldSession, heldReply); }
                return;
            }
            if ("Page.navigate".equals(method) && leaveConfirmation) {
                hold(msg, sessionId, "beforeunload", answer(sessionId, method, params));
                return;
            }
            if ("Runtime.evaluate".equals(method) && dialogs
                    && params.has("expression") && params.get("expression").getAsString().contains("e.click();")) {
                hold(msg, sessionId, dialogType, evaluateValue(executedTrue()));
                return;
            }
            reply(ws, msg, sessionId, answer(sessionId, method, params));
        }

        /** 报弹窗打开，把这条命令扣住不回；等收到 Page.handleJavaScriptDialog 再报关闭、放行 */
        private void hold(JsonObject msg, String sessionId, String type, JsonObject reply) {
            held = msg; heldSession = sessionId; heldReply = reply;
            opened(sessionId, type);
        }

        /** 用户自己在浏览器窗口里点了确定 / 取消：弹窗关了、被扣住的命令放行——但没有 Page.handleJavaScriptDialog，minion 没有参与 */
        synchronized void userAnswers(boolean accept) {
            accepted = accept;
            JsonObject closed = event(heldSession, "Page.javascriptDialogClosed");
            closed.getAsJsonObject("params").addProperty("result", accept);
            socket.send(closed.toString());
            if (held != null) { JsonObject back = held; held = null; reply(socket, back, heldSession, heldReply); }
        }

        /** 页面自己又弹了一个（比如定时器的 alert）：没有命令被扣住 */
        synchronized void pageOpensDialog(String type) { opened(heldSession, type); }

        private void opened(String sessionId, String type) {
            JsonObject opened = event(sessionId, "Page.javascriptDialogOpening");
            JsonObject p = opened.getAsJsonObject("params");
            p.addProperty("type", type);
            p.addProperty("message", "beforeunload".equals(type) ? "离开此页？系统可能不会保存你所做的更改。" : "确认提交吗？");
            p.addProperty("defaultPrompt", "默认原因");
            p.addProperty("url", "http://oa/form"); p.addProperty("hasBrowserHandler", true);
            socket.send(opened.toString());
        }

        private JsonObject event(String sessionId, String method) {
            JsonObject e = new JsonObject();
            e.addProperty("method", method);
            if (!sessionId.isEmpty()) e.addProperty("sessionId", sessionId);
            e.add("params", new JsonObject());
            return e;
        }

        private void reply(WebSocket ws, JsonObject request, String sessionId, JsonObject result) {
            JsonObject resp = new JsonObject();
            resp.addProperty("id", request.get("id").getAsInt());
            if (!sessionId.isEmpty()) resp.addProperty("sessionId", sessionId);
            resp.add("result", result);
            ws.send(resp.toString());
        }

        private JsonObject executedTrue() {
            JsonObject value = new JsonObject();
            value.addProperty("executed", true);
            return value;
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
                JsonObject o = new JsonObject(); o.addProperty("targetId", "P1"); o.addProperty("type", "page"); o.addProperty("url", "about:blank");
                infos.add(o);
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "S-P1");
            } else if ("Target.closeTarget".equals(method)) {
                r.addProperty("success", true);
            } else if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F1");
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F1"); frame.addProperty("url", "http://oa/form");
                JsonObject tree = new JsonObject(); tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonElement value = new JsonPrimitive(true);
                if (expression.contains("hitText") && expression.contains("hitSelector")) {
                    JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                    probe.addProperty("text", "确认提交"); probe.addProperty("hitText", "");
                    probe.addProperty("hitSelector", ""); probe.addProperty("submission", false);
                    value = probe;
                } else if (expression.contains("return info;")) {
                    JsonObject scene = new JsonObject();
                    scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "表单"); scene.addProperty("url", "http://oa/form");
                    boolean present = !expression.contains("\"#missing\"");
                    scene.addProperty("visible", present); scene.addProperty("interactive", present); scene.addProperty("matches", present ? 1 : 0);
                    scene.addProperty("disabled", false); scene.addProperty("authRequired", false);
                    scene.addProperty("text", !present ? "" : expression.contains("\"#out\"") ? outcome() : "init");
                    value = scene;
                } else if (expression.contains("document.readyState")) value = new JsonPrimitive("complete");
                else if (expression.contains("e.click();")) { clicked = true; value = executedTrue(); }   // 要排在 location.href 前面：点击脚本里也有它
                else if (expression.contains("location.href")) value = new JsonPrimitive("http://oa/form");
                r = evaluateValue(value);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                JsonObject node = new JsonObject();
                node.addProperty("nodeId", "n1"); node.addProperty("ignored", false);
                JsonObject role = new JsonObject(); role.addProperty("value", "button"); node.add("role", role);
                JsonObject name = new JsonObject(); name.addProperty("value", "确认提交"); node.add("name", name);
                node.addProperty("backendDOMNodeId", 21);
                JsonArray nodes = new JsonArray(); nodes.add(node);
                r.add("nodes", nodes);
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 1280); viewport.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", viewport);
            }
            return r;
        }

        /** #out 里的文字：对话框处理之后是「类型|结果」，没处理过是 init；不弹对话框的那条路，点完直接是 confirm|true */
        private String outcome() {
            if (!dialogs) return clicked ? "confirm|true" : "init";
            Boolean a = accepted;
            if (a == null) return "init";
            if ("confirm".equals(dialogType)) return "confirm|" + a;
            if ("alert".equals(dialogType)) return "alert|closed";
            return "prompt|typed";
        }

        int count(String needle) {
            int n = 0;
            synchronized (commands) {
                for (Cmd c : commands)
                    if (c.params.has("expression") && c.params.get("expression").getAsString().contains(needle)) n++;
            }
            return n;
        }

        List<String> methods() {
        List<String> out = new ArrayList<String>();
        synchronized (commands) { for (Cmd c : commands) out.add(c.method); }
        return out;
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
            @Override public String pagesJson() throws IOException { throw new IOException("这个假浏览器不提供 /json"); }
        }, new CdpClient(3000, 3000));
        manager = BrowserManager.ofSession(session);
        tool = new BrowserActionTool(manager, new Workspace(tmp.newFolder("ws").toString()));
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", "http://oa/form"));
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

    /** 选择器路径点「确认提交」，回执要的是 #out 里出现 receiptText */
    private ToolResult click(String receiptText) {
        return tool.execute(json("action", "click", "selector", "#confirmBtn", "expectedVersion", "pv", "receiptSelector", "#out", "receiptText", receiptText));
    }

    private ToolResult click() { return click("confirm|true"); }

    /** 这次点击被弹窗打断了：返回的不是成功，是 waiting_user + 弹窗内容 */
    private JsonObject interrupted(ToolResult clicked) {
        assertFalse("不该当成成功：" + clicked.output, clicked.ok);
        JsonObject out = parse(clicked);
        assertEquals(clicked.output, "waiting_user", out.get("status").getAsString());
        assertNotNull("要说明是哪个动作被打断了：" + clicked.output, out.get("interruptedAction"));
        assertEquals("selector_click", out.get("interruptedAction").getAsString());
        assertNotNull("要带回弹窗内容：" + clicked.output, out.get("dialog"));
        return out.getAsJsonObject("dialog");
    }

    /** 弹窗的开关事件是读线程异步登记的：有上限地等到它出现（present）或消失 */
    private JsonObject awaitDialog(boolean present) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end && (session.pendingDialog() != null) != present) Thread.sleep(20);
        return session.pendingDialog();
    }

    @Test public void aClickThatOpensADialogComesBackWithTheDialogInsteadOfWaitingForTheTimeout() {
        long start = System.currentTimeMillis();
        JsonObject dialog = interrupted(click());
        assertTrue("不该等到命令超时（3 秒）：" + (System.currentTimeMillis() - start) + "ms", System.currentTimeMillis() - start < 2000);
        assertEquals("confirm", dialog.get("type").getAsString());
        assertEquals("确认提交吗？", dialog.get("message").getAsString());
        assertEquals(1, fake.count("e.click();"));
    }

    @Test public void whileTheDialogIsOpenNothingElseTouchesThePageAndStatusCarriesTheDialog() throws Exception {
        interrupted(click());
        int probes = fake.count("return info;");
        ToolResult snapshot = tool.execute(json("action", "ax_snapshot"));
        assertFalse(snapshot.output, snapshot.ok);
        assertEquals("waiting_user", parse(snapshot).get("status").getAsString());
        assertEquals("confirm", parse(snapshot).getAsJsonObject("dialog").get("type").getAsString());
        assertFalse("再点一次也不会发到页面上", click().ok);
        ToolResult status = tool.execute(json("action", "status"));
        assertTrue(status.output, status.ok);
        JsonObject state = parse(status);
        assertEquals("确认提交吗？", state.getAsJsonObject("dialog").get("message").getAsString());
        assertFalse("弹窗开着的时候不探页面（探了也只会被挡）", state.has("page"));
        assertEquals(probes, fake.count("return info;"));
        assertEquals("点击脚本只发了一次，没有重复点击", 1, fake.count("e.click();"));
        // 不经工具、直接在会话上发页面命令也一样：不等命令超时，立刻说清楚是弹窗挡着
        long start = System.currentTimeMillis();
        try { session.accessibilitySnapshot(); fail("弹窗开着的时候不该取到快照"); }
        catch (BrowserSession.DialogPending expected) { assertEquals("confirm", expected.dialog.get("type").getAsString()); }
        // 探测（走 cmd 的求值命令）也一样：不等命令超时，立刻说清楚是弹窗挡着
        try { session.receiptProbe(new JsonObject(), "#out", false); fail("弹窗开着的时候求值命令应当立刻被挡，而不是发出去等超时"); }
        catch (BrowserSession.DialogPending expected) { }
        assertTrue("不该等到命令超时：" + (System.currentTimeMillis() - start) + "ms", System.currentTimeMillis() - start < 1000);
        // 导航工具也一样：弹窗开着（不确定闩锁还留着）时 open 不发出去，说的先是弹窗，不是「结果不确定」；status 末尾带一句弹窗
        BrowserTool navigator = new BrowserTool(manager);
        ToolResult navigate = navigator.execute(json("action", "open", "url", "http://oa/next"));
        assertEquals(navigate.output, "waiting_user", parse(navigate).get("status").getAsString());
        assertEquals("open", parse(navigate).get("interruptedAction").getAsString());
        assertEquals("confirm", parse(navigate).getAsJsonObject("dialog").get("type").getAsString());
        ToolResult page = navigator.execute(json("action", "status"));
        assertTrue(page.output, page.ok);
        assertTrue("导航工具的 status 也要说页面停在弹窗上：" + page.output, page.output.contains("confirm") && page.output.contains("弹窗"));
    }

    @Test public void aLeaveConfirmationStopsTheNavigationAndHandlingItLetsTheNavigationGoOn() {
        // 离开确认在导航途中弹出：open 不能干等到命令超时，也不能报「已打开」
        fake.leaveConfirmation = true;
        BrowserTool navigator = new BrowserTool(manager);
        long start = System.currentTimeMillis();
        ToolResult opened = navigator.execute(json("action", "open", "url", "http://oa/next"));
        assertFalse("不能报「已打开」：" + opened.output, opened.ok);
        JsonObject out = parse(opened);
        assertEquals("waiting_user", out.get("status").getAsString());
        assertEquals("beforeunload", out.getAsJsonObject("dialog").get("type").getAsString());
        assertEquals("open", out.get("interruptedAction").getAsString());
        assertTrue("导航没有回执可核对，要说清楚下一步是看当前地址：" + out, out.get("hint").getAsString().contains("status"));
        assertTrue("不该等到命令超时：" + (System.currentTimeMillis() - start) + "ms", System.currentTimeMillis() - start < 2000);
        ToolResult page = navigator.execute(json("action", "status"));
        assertTrue(page.output, page.ok);
        assertTrue(page.output, page.output.contains("beforeunload") && page.output.contains("弹窗"));
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        assertEquals("handled", parse(accepted).get("status").getAsString());
        assertNull("处理之后弹窗没了", session.pendingDialog());
        assertEquals("处理弹窗的命令只发了一次", 1, Collections.frequency(fake.methods(), "Page.handleJavaScriptDialog"));
        assertFalse("之后 status 不再提弹窗", navigator.execute(json("action", "status")).output.contains("弹窗"));
    }

    @Test public void aDialogTheUserClosedByHandIsNotResumedWhenTheNextDialogIsHandled() throws Exception {
        interrupted(click("confirm|true"));
        fake.userAnswers(false);                      // 用户自己在浏览器窗口里点了「取消」：弹窗关了、被扣住的点击命令回来了，minion 没有参与
        assertNull("弹窗关了", awaitDialog(false));
        // 模型没有做别的动作，直接去处理页面后来又弹出来的那一个（比如定时器的 alert）：不该再去续做那条早就没人管的旧记录
        fake.pageOpensDialog("alert");
        assertEquals("alert", awaitDialog(true).get("type").getAsString());
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject out = parse(accepted);
        assertEquals("handled", out.get("status").getAsString());
        assertFalse("旧记录不该被当成刚被打断的动作：" + accepted.output, out.has("action"));
        // 旧记录在这里收的尾：变成可 resume 的暂停，不是没有出路的 waiting_user
        JsonObject state = parse(tool.execute(json("action", "status")));
        assertEquals("waiting_user", state.get("status").getAsString());
        assertNotNull("人工核对后要能 resume：" + state, state.get("resumeToken"));
        assertTrue(state.get("reason").getAsString(), state.get("reason").getAsString().contains("不是 minion 处理的"));
        assertTrue(tool.execute(json("action", "resume", "userConfirmed", "true", "resumeToken", state.get("resumeToken").getAsString(),
                "selector", "#confirmBtn", "resolution", "not_applied")).ok);
        assertEquals("ready", parse(tool.execute(json("action", "status"))).get("status").getAsString());
        assertEquals("点击脚本始终只发了一次", 1, fake.count("e.click();"));
    }

    @Test public void aDialogTheUserClosedByHandBecomesAResumablePauseOnTheNextPageAction() throws Exception {
        interrupted(click("confirm|true"));
        fake.userAnswers(false);
        assertNull("弹窗关了", awaitDialog(false));
        assertFalse("没有待处理的弹窗可处理", tool.execute(json("action", "dialog_accept")).ok);
        // 那次点击到底做没做成没人核对：不能就这么算了，也不能死锁——下一次页面动作要转成带 resumeToken 的暂停
        ToolResult again = click();
        assertFalse("闩锁还在，不能再点", again.ok);
        assertTrue("再点的时候说的是「弹窗不是 minion 处理的、要人工核对」：" + again.output,
                again.output.contains("不是 minion 处理的") && again.output.contains("resume"));
        JsonObject state = parse(tool.execute(json("action", "status")));
        assertEquals("waiting_user", state.get("status").getAsString());
        assertNotNull("人工核对后要能 resume：" + state, state.get("resumeToken"));
        assertTrue(state.get("reason").getAsString(), state.get("reason").getAsString().contains("不是 minion 处理的"));
        assertTrue(tool.execute(json("action", "resume", "userConfirmed", "true", "resumeToken", state.get("resumeToken").getAsString(),
                "selector", "#confirmBtn", "resolution", "not_applied")).ok);
        assertEquals("ready", parse(tool.execute(json("action", "status"))).get("status").getAsString());
        assertEquals("点击脚本始终只发了一次", 1, fake.count("e.click();"));
    }

    @Test public void statusAloneTurnsAManuallyClosedDialogIntoAResumablePause() throws Exception {
        // 模型没有先去点别的，直接看状态：也要看得到 resumeToken（否则不确定闩锁没有出路）
        interrupted(click());
        fake.userAnswers(true);
        assertNull(awaitDialog(false));
        JsonObject state = parse(tool.execute(json("action", "status")));
        assertEquals("waiting_user", state.get("status").getAsString());
        assertNotNull("人工核对后要能 resume：" + state, state.get("resumeToken"));
        assertTrue(state.get("reason").getAsString(), state.get("reason").getAsString().contains("不是 minion 处理的"));
    }

    @Test public void aDialogRecordedForTheTabIsReportedByTheSessionItself() {
        assertEquals("没弹窗时是 null", null, session.pendingDialog());
        interrupted(click());
        assertEquals("confirm", session.pendingDialog().get("type").getAsString());
        assertEquals("ask", session.dialogPolicy());
    }

    @Test public void acceptingTheDialogFinishesTheInterruptedClickAndChecksItsReceipt() {
        interrupted(click());
        ToolResult accepted = tool.execute(json("action", "dialog_accept"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject out = parse(accepted);
        assertEquals("handled", out.get("status").getAsString());
        assertEquals("accept", out.get("handled").getAsString());
        assertEquals("confirm", out.getAsJsonObject("dialog").get("type").getAsString());
        JsonObject action = out.getAsJsonObject("action");
        assertEquals("接着把被打断的点击做完了", "passed", action.get("status").getAsString());
        assertEquals("selector_click", action.get("interruptedAction").getAsString());
        assertEquals("confirm|true", action.getAsJsonObject("receipt").get("text").getAsString());
        // 被扣住的那条点击命令在弹窗处理之后回来了：它的结果原样挂在回执上
        assertNotNull("被打断的命令应当回来", action.get("originalResult"));
        assertTrue(action.get("originalResult").toString(), action.get("originalResult").toString().contains("\"executed\":true"));
        assertEquals("页面状态回到 ready", "ready", parse(tool.execute(json("action", "status"))).get("status").getAsString());
        assertTrue("弹窗没了，页面又能用了", tool.execute(json("action", "snapshot", "selector", "#out")).ok);
        assertEquals("点击脚本始终只发了一次", 1, fake.count("e.click();"));
        assertEquals("处理弹窗的命令只发了一次", 1, Collections.frequency(fake.methods(), "Page.handleJavaScriptDialog"));
    }

    @Test public void dismissingTellsThePageItWasCancelledAndTheReceiptSaysSo() {
        interrupted(click());
        ToolResult dismissed = tool.execute(json("action", "dialog_dismiss"));
        assertEquals(Boolean.FALSE, fake.accepted);
        // 这次点击的回执要的是 confirm|true，页面拿到的是「取消」：按回执不匹配处理——明确停下、给人工核对的令牌，不重复点击
        assertFalse("回执没对上就不能算成功：" + dismissed.output, dismissed.ok);
        JsonObject out = parse(dismissed);
        assertEquals("dismiss", out.get("handled").getAsString());
        assertEquals("uncertain", out.getAsJsonObject("action").get("status").getAsString());
        assertNotNull(out.getAsJsonObject("action").get("resumeToken"));
        assertEquals(1, fake.count("e.click();"));
    }

    @Test public void dismissingWhenTheReceiptWantsACancelPasses() {
        ToolResult clicked = click("confirm|false");
        assertNotNull("要带回弹窗内容：" + clicked.output, parse(clicked).get("dialog"));
        JsonObject dialog = parse(clicked).getAsJsonObject("dialog");
        assertEquals("confirm", dialog.get("type").getAsString());
        ToolResult dismissed = tool.execute(json("action", "dialog_dismiss"));
        assertTrue(dismissed.output, dismissed.ok);
        assertEquals("passed", parse(dismissed).getAsJsonObject("action").get("status").getAsString());
    }

    @Test public void promptTextGoesToThePromptOnlyAndOnlyItsLengthComesBack() {
        fake.dialogType = "prompt";
        ToolResult clicked = click("prompt|typed");
        JsonObject dialog = interrupted(clicked);
        assertEquals("prompt", dialog.get("type").getAsString());
        assertEquals("默认原因", dialog.get("defaultPrompt").getAsString());
        ToolResult misuse = tool.execute(json("action", "dialog_dismiss", "promptText", "不该进来"));
        assertFalse(misuse.output, misuse.ok);
        assertTrue(misuse.output, misuse.output.contains("dialog_dismiss 不接受 promptText"));
        assertNull("没处理掉，页面还等着", fake.accepted);
        ToolResult accepted = tool.execute(json("action", "dialog_accept", "promptText", "系统改造"));
        assertTrue(accepted.output, accepted.ok);
        JsonObject out = parse(accepted);
        assertNotNull("输入的文字只回长度，不回原文", out.get("promptLength"));
        assertEquals(4, out.get("promptLength").getAsInt());
        assertFalse("输入的文字不进结果", accepted.output.contains("系统改造"));
        assertEquals("页面拿到输入之后 #out 的文字对上了", "passed", out.getAsJsonObject("action").get("status").getAsString());
    }

    @Test public void textIsOnlyAcceptedForAPrompt() {
        interrupted(click());
        ToolResult wrongType = tool.execute(json("action", "dialog_accept", "promptText", "不该进来"));
        assertFalse(wrongType.output, wrongType.ok);
        assertTrue(wrongType.output, wrongType.output.contains("只有 prompt 弹窗可以带 promptText"));
        ToolResult plain = tool.execute(json("action", "dialog_accept"));
        assertTrue("弹窗还在，不带文字的接受应当成功：" + wrongType.output + " / " + plain.output, plain.ok);
    }

    @Test public void handlingADialogThatIsNotThereIsAnError() {
        ToolResult none = tool.execute(json("action", "dialog_accept"));
        assertFalse(none.output, none.ok);
        assertTrue(none.output, none.output.contains("没有待处理的弹窗"));
    }

    @Test public void withTheAcceptPolicyTheDialogIsHandledForTheUserAndTheClickJustPasses() {
        session.setDialogPolicy("accept");
        ToolResult clicked = click();
        assertTrue(clicked.output, clicked.ok);
        JsonObject receipt = parse(clicked);
        assertEquals("passed", receipt.get("status").getAsString());
        assertNotNull("替用户处理过的弹窗要带在结果里：" + clicked.output, receipt.get("dialogsHandled"));
        JsonArray handled = receipt.getAsJsonArray("dialogsHandled");
        assertEquals(1, handled.size());
        assertEquals("confirm", handled.get(0).getAsJsonObject().get("type").getAsString());
        assertEquals("accept", handled.get(0).getAsJsonObject().get("handled").getAsString());
        assertEquals(1, fake.count("e.click();"));
    }

    @Test public void aPromptStopsForAnAnswerEvenUnderTheAcceptPolicy() {
        // 自动点「确定」只管确定 / 取消；要用户输入内容的 prompt 停下来问，不替用户往页面里填东西
        session.setDialogPolicy("accept");
        fake.dialogType = "prompt";
        JsonObject dialog = parse(click("prompt|typed")).getAsJsonObject("dialog");
        assertEquals("prompt", dialog.get("type").getAsString());
        assertEquals("没有替用户处理", 0, Collections.frequency(fake.methods(), "Page.handleJavaScriptDialog"));
        assertTrue(tool.execute(json("action", "dialog_accept", "promptText", "人工填写")).ok);
        assertEquals("ready", parse(tool.execute(json("action", "status"))).get("status").getAsString());
    }

    @Test public void withTheDismissPolicyThePageSeesACancel() {
        session.setDialogPolicy("dismiss");
        ToolResult clicked = click("confirm|false");
        assertTrue(clicked.output, clicked.ok);
        assertNotNull("替用户处理过的弹窗要带在结果里：" + clicked.output, parse(clicked).get("dialogsHandled"));
        assertEquals("dismiss", parse(clicked).getAsJsonArray("dialogsHandled").get(0).getAsJsonObject().get("handled").getAsString());
        assertEquals(Boolean.FALSE, fake.accepted);
    }

    @Test public void unknownPoliciesFallBackToAsking() {
        session.setDialogPolicy("yes-please");
        interrupted(click());
        assertEquals("没有替用户处理", 0, Collections.frequency(fake.methods(), "Page.handleJavaScriptDialog"));
    }

    @Test public void thePolicyDefaultsToAskingAndUnknownValuesAreAskingToo() {
        assertEquals("ask", session.dialogPolicy());
        session.setDialogPolicy("accept");
        assertEquals("accept", session.dialogPolicy());
        session.setDialogPolicy("yes-please");
        assertEquals("ask", session.dialogPolicy());
    }

    @Test public void withoutADialogThePageBehavesAsBefore() {
        fake.dialogs = false;
        ToolResult clicked = click();
        assertTrue(clicked.output, clicked.ok);
        JsonObject receipt = parse(clicked);
        assertEquals("passed", receipt.get("status").getAsString());
        assertFalse("没有弹窗就没有 dialogsHandled", receipt.has("dialogsHandled"));
    }
}
