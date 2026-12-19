package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 浏览器动作工具的页签作用域（2026-12-09 审计 P1 #23）。用 MockWebServer 模拟浏览器级调试端点，
 * 假浏览器开着两个页签（P1、P2），两个 minion 会话各绑一个。这里既不冒充 Chrome，也不代表 Win7 实机通过。
 */
public class BrowserActionToolTabScopeTest {
    static final class Cmd {
        final String sessionId, method;
        final JsonObject params;
        Cmd(String sessionId, String method, JsonObject params) { this.sessionId = sessionId; this.method = method; this.params = params; }
    }

    /** 两个页签：P1 是 http://oa/one，P2 是 http://oa/two；页签上没有 #done 这个元素 */
    private final class FakeBrowser extends WebSocketListener {
        final List<Cmd> commands = Collections.synchronizedList(new ArrayList<Cmd>());
        final List<String> pages = new ArrayList<String>(Arrays.asList("P1", "P2"));
        volatile int uploads;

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
            resp.add("result", answer(sessionId, method, params));
            ws.send(resp.toString());
        }

        private String name(String sessionId) { return "S-P2".equals(sessionId) ? "two" : "one"; }

        private JsonObject answer(String sessionId, String method, JsonObject params) {
            JsonObject r = new JsonObject();
            if ("Target.getTargets".equals(method)) {
                JsonArray infos = new JsonArray();
                synchronized (pages) {
                    for (String id : pages) {
                        JsonObject o = new JsonObject(); o.addProperty("targetId", id); o.addProperty("type", "page"); o.addProperty("url", "about:blank");
                        infos.add(o);
                    }
                }
                r.add("targetInfos", infos);
            } else if ("Target.attachToTarget".equals(method)) {
                r.addProperty("sessionId", "S-" + params.get("targetId").getAsString());
            } else if ("Target.closeTarget".equals(method)) {
                r.addProperty("success", true);
            } else if ("Page.navigate".equals(method)) {
                r.addProperty("frameId", "F-" + name(sessionId));
            } else if ("Page.getFrameTree".equals(method)) {
                JsonObject frame = new JsonObject();
                frame.addProperty("id", "F-" + name(sessionId)); frame.addProperty("url", "http://oa/" + name(sessionId));
                JsonObject tree = new JsonObject(); tree.add("frame", frame);
                r.add("frameTree", tree);
            } else if ("Runtime.evaluate".equals(method)) {
                String expression = params.has("expression") ? params.get("expression").getAsString() : "";
                JsonObject result = new JsonObject();
                if (expression.contains("hitText") && expression.contains("hitSelector")) {
                    JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                    probe.addProperty("text", "选择文件"); probe.addProperty("hitText", "");
                    probe.addProperty("hitSelector", ""); probe.addProperty("submission", false);
                    result.add("value", probe);
                } else if (expression.contains("return info;")) {
                    // 探测脚本里也有 location.href（version() 用它拼版本），所以先认探针
                    JsonObject scene = new JsonObject();
                    scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "t"); scene.addProperty("url", "http://oa/" + name(sessionId));
                    boolean present = !expression.contains("\"#done\"");   // 页签上没有 #done
                    scene.addProperty("visible", present); scene.addProperty("interactive", present); scene.addProperty("matches", present ? 1 : 0);
                    scene.addProperty("disabled", false); scene.addProperty("authRequired", false);
                    scene.addProperty("text", present ? "init" : "");
                    result.add("value", scene);
                } else if (expression.contains("document.readyState")) result.addProperty("value", "complete");
                else if (expression.contains("location.href")) result.addProperty("value", "http://oa/" + name(sessionId));
                else result.addProperty("value", true);
                r.add("result", result);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                JsonObject node = new JsonObject();
                node.addProperty("nodeId", "n1"); node.addProperty("ignored", false);
                JsonObject role = new JsonObject(); role.addProperty("value", "button"); node.add("role", role);
                JsonObject name = new JsonObject(); name.addProperty("value", "选择文件"); node.add("name", name);
                node.addProperty("backendDOMNodeId", 21);
                JsonArray nodes = new JsonArray(); nodes.add(node);
                JsonObject tree = new JsonObject(); tree.add("nodes", nodes);
                r = tree;
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject(); viewport.addProperty("clientWidth", 1280); viewport.addProperty("clientHeight", 720);
                r.add("cssLayoutViewport", viewport);
            } else if ("DOM.resolveNode".equals(method)) {
                JsonObject object = new JsonObject(); object.addProperty("objectId", "obj-" + params.get("backendNodeId").getAsInt());
                r.add("object", object);
            } else if ("DOM.setFileInputFiles".equals(method)) {
                uploads++;
            } else if ("Runtime.callFunctionOn".equals(method)) {
                String fn = params.get("functionDeclaration").getAsString();
                JsonObject value = new JsonObject();
                if (fn.startsWith("function(){return {version:")) value.addProperty("version", "v1");
                else if (fn.contains("docVersion:(")) { value.addProperty("executed", true); value.addProperty("docVersion", "v1"); }
                else if (fn.contains("focused:")) {
                    value.addProperty("executed", true);
                    JsonObject rect = new JsonObject(); rect.addProperty("x", 100); rect.addProperty("y", 50); rect.addProperty("width", 80); rect.addProperty("height", 20);
                    value.add("rect", rect);
                } else value.addProperty("executed", true);
                JsonObject result = new JsonObject(); result.add("value", value);
                r.add("result", result);
            }
            return r;
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private MockWebServer browser;
    private FakeBrowser fake;
    private BrowserSession session;
    private BrowserManager manager;
    private Workspace workspace;
    private Path uploadFile;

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
        manager = BrowserManager.ofSession(session);
        Path workDir = tmp.newFolder("ws").toPath();
        workspace = new Workspace(workDir.toString());
        uploadFile = workDir.resolve("上传.txt");
        Files.write(uploadFile, "hello".getBytes("UTF-8"));
    }

    @After public void disconnect() throws Exception { session.close(); browser.shutdown(); }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static JsonObject parse(ToolResult r) {
        assertTrue("应当成功: " + r.output, r.ok);
        return new JsonParser().parseString(r.output).getAsJsonObject();
    }

    private BrowserActionTool tool(BrowserTabHandle handle) { return new BrowserActionTool(manager, workspace, handle); }

    private static String pageUrl(ToolResult status) { return parse(status).getAsJsonObject("page").get("url").getAsString(); }

    private ToolResult resume(BrowserTabHandle handle, String token) {
        JsonObject a = json("action", "resume", "selector", "#log", "resumeToken", token);
        a.addProperty("userConfirmed", true);
        return tool(handle).execute(a);
    }

    /** 会话 A 绑在默认页签 P1 上，会话 B 指定用 P2 */
    private BrowserTabHandle[] twoSessions() {
        BrowserTabHandle a = new BrowserTabHandle(), b = new BrowserTabHandle();
        assertEquals("http://oa/one", pageUrl(tool(a).execute(json("action", "status"))));
        assertEquals("http://oa/two", pageUrl(tool(b).execute(json("action", "status", "targetId", "P2"))));
        return new BrowserTabHandle[]{a, b};
    }

    @Test public void statusAndResumeStayOnTheTabBoundToTheirOwnSession() throws Exception {
        BrowserTabHandle[] sessions = twoSessions();
        // 会话的当前页签刚被 B 用过（是 P2）；A 查状态、人工接管、恢复都落在 A 自己的页签上
        assertEquals("http://oa/one", pageUrl(tool(sessions[0]).execute(json("action", "status"))));
        JsonObject paused = parse(tool(sessions[0]).execute(json("action", "manual_takeover", "value", "请登录")));
        assertEquals("waiting_user", paused.get("status").getAsString());
        assertEquals("A 接管的是自己的页签", "P1", session.automationState().get("tab").getAsString());
        JsonObject state = parse(tool(sessions[0]).execute(json("action", "status")));
        assertEquals("waiting_user", state.get("status").getAsString());
        assertEquals("http://oa/one", state.getAsJsonObject("page").get("url").getAsString());
        assertTrue(resume(sessions[0], paused.get("resumeToken").getAsString()).ok);
        assertEquals("ready", session.automationState().get("status").getAsString());
    }

    @Test public void aPauseOnOneTabDoesNotLockTheOtherSessions() throws Exception {
        BrowserTabHandle[] sessions = twoSessions();
        BrowserTabHandle a = sessions[0], b = sessions[1];
        JsonObject paused = parse(tool(b).execute(json("action", "manual_takeover", "targetId", "P2", "value", "请登录")));
        String token = paused.get("resumeToken").getAsString();
        // A 的页签照常可用
        assertTrue(tool(a).execute(json("action", "ax_snapshot")).ok);
        assertTrue(tool(a).execute(json("action", "snapshot", "selector", "#log")).ok);
        // A 上的动作照常往下走：卡住它的是它自己的参数检查，不是 B 页签的暂停
        assertTrue(tool(a).execute(json("action", "click", "selector", "#log", "receiptSelector", "#done")).output.contains("expectedVersion"));
        // B 的页签被挡住：读页面也不行，更不能动作
        ToolResult blocked = tool(b).execute(json("action", "snapshot", "selector", "#log"));
        assertFalse(blocked.output, blocked.ok);
        assertTrue(blocked.output, blocked.output.contains("waiting_user"));
        assertFalse(tool(b).execute(json("action", "ax_snapshot")).ok);
        // 也挡住 B 的页签管理动作：暂停着的时候不能靠新建 / 切换 / 关闭页签绕开（按它自己绑定的那个页签判）
        int before = fake.commands.size();
        for (String management : new String[]{"new_tab", "switch_tab", "close_tab"}) {
            JsonObject args = json("action", management, "targetId", "P1", "value", "about:blank");
            ToolResult stillBlocked = tool(b).execute(args);
            assertFalse(management, stillBlocked.ok);
            assertTrue(management, stillBlocked.output.contains("waiting_user"));
        }
        for (int i = before; i < fake.commands.size(); i++)
            assertFalse("被挡住的页签管理动作不该发到浏览器上: " + fake.commands.get(i).method,
                    fake.commands.get(i).method.startsWith("Target.createTarget")
                            || fake.commands.get(i).method.startsWith("Target.closeTarget"));
        assertEquals(Arrays.asList("P1", "P2"), fake.pages);
        // 人工确认之后只解开 B 的页签
        assertTrue(resume(b, token).ok);
        assertTrue(tool(b).execute(json("action", "ax_snapshot")).ok);
        assertTrue("A 的页签一直可用", tool(a).execute(json("action", "ax_snapshot")).ok);
    }

    /** 2026-12-10 复核：上面的用例只覆盖了「B 暂停自己的页签」。反过来——A 暂停的是会话当前页签 P1——
     *  以前 B 在自己没暂停的 P2 上做什么都被挡：切到 B 的页签之前，工具先查了一次会话当前页签的闩锁 */
    @Test public void aPauseOnTheSharedCurrentTabDoesNotLockAnotherSessionsOwnTab() throws Exception {
        BrowserTabHandle[] sessions = twoSessions();
        BrowserTabHandle a = sessions[0], b = sessions[1];
        JsonObject paused = parse(tool(a).execute(json("action", "manual_takeover", "value", "请登录")));
        assertEquals("A 接管的是会话当前页签", "P1", session.automationState().get("tab").getAsString());
        assertEquals("waiting_user", session.automationState().get("status").getAsString());
        // B 的页签没暂停：读页面、动作、页签管理都照常
        assertTrue(tool(b).execute(json("action", "ax_snapshot")).ok);
        assertTrue(tool(b).execute(json("action", "snapshot", "selector", "#log")).ok);
        assertTrue(tool(b).execute(json("action", "click", "selector", "#log", "receiptSelector", "#done")).output.contains("expectedVersion"));
        assertTrue(tool(b).execute(json("action", "new_tab", "value", "about:blank")).ok);
        assertTrue(tool(b).execute(json("action", "switch_tab", "targetId", "P2")).ok);
        // A 的页签照旧被挡，要人工确认过才解得开
        ToolResult blocked = tool(a).execute(json("action", "ax_snapshot"));
        assertFalse(blocked.output, blocked.ok);
        assertTrue(blocked.output, blocked.output.contains("waiting_user"));
        assertTrue(resume(a, paused.get("resumeToken").getAsString()).ok);
        assertTrue(tool(a).execute(json("action", "ax_snapshot")).ok);
    }

    @Test public void anUnknownTargetIdLeavesTheValidBindingAlone() throws Exception {
        BrowserTabHandle[] sessions = twoSessions();
        BrowserTabHandle a = sessions[0];
        // 会话的当前页签是 P2（B 刚用过）；A 手误写了一个不存在的页签
        ToolResult bad = tool(a).execute(json("action", "ax_snapshot", "targetId", "P-GONE"));
        assertFalse(bad.output, bad.ok);
        assertTrue(bad.output, bad.output.contains("标签页不存在"));
        assertEquals("原来绑定的页签还在", "P1", a.targetId());
        assertTrue(a.bound());
        assertEquals("下一次调用仍然在自己的页签上", "http://oa/one", pageUrl(tool(a).execute(json("action", "status"))));
        // 查状态时写了不存在的页签同样是报错，不是悄悄查别的页签
        ToolResult badStatus = tool(a).execute(json("action", "status", "targetId", "P-GONE"));
        assertFalse(badStatus.output, badStatus.ok);
        assertTrue(badStatus.output, badStatus.output.contains("标签页不存在"));
        // 页签确实存在时，绑定照常改过去
        assertEquals("http://oa/two", pageUrl(tool(a).execute(json("action", "status", "targetId", "P2"))));
        assertEquals("P2", a.targetId());
    }

    @Test public void anUploadWhoseReceiptNeverComesStaysLockedUntilSomeoneResumes() throws Exception {
        BrowserTabHandle a = twoSessions()[0];
        JsonObject snapshot = parse(tool(a).execute(json("action", "ax_snapshot")));
        ToolResult r = tool(a).execute(json("action", "upload", "ref", "@e1", "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "path", uploadFile.toString(), "receiptSelector", "#done", "receiptText", "uploaded", "timeoutMs", "300"));
        assertFalse(r.output, r.ok);
        assertEquals("文件已经选上去了", 1, fake.uploads);
        JsonObject state = session.automationState();
        assertEquals("回执没等到要留着等人工，不能让模型当成没传再来一遍", "waiting_user", state.get("status").getAsString());
        assertTrue(state.get("reason").getAsString(), state.get("reason").getAsString().contains("没有等到页面回执"));
        assertFalse(tool(a).execute(json("action", "upload", "ref", "@e1", "expectedVersion", snapshot.get("snapshotVersion").getAsString(),
                "path", uploadFile.toString())).ok);
        // 人工核对之后可以恢复
        assertTrue(resume(a, state.get("resumeToken").getAsString()).ok);
        assertEquals("ready", session.automationState().get("status").getAsString());
    }
}
