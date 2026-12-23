package com.minion.core.tools.browser.cursor;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserScreenshotTool;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 源埋点是真的从 {@code BrowserSession} 的动作链路上发出来的（可视化光标事件流，2026-12-23）。
 * 浏览器是 {@link CdpClient} 的替身：不启动 Chrome，但发给页面的每一条 Input.* 都原样记下来——
 * 装了监听和没装监听，发给页面的输入必须一模一样。
 */
public class BrowserAgentActionSourceTest {
    private static final String PAGE = "http://oa/top";
    private static final String PNG_1PX = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    private static final String AIM = BrowserAgentActionEvent.AIM, PRESS = BrowserAgentActionEvent.PRESS,
            RELEASE = BrowserAgentActionEvent.RELEASE, SCROLL = BrowserAgentActionEvent.SCROLL,
            STATUS = BrowserAgentActionEvent.STATUS, CLEAR = BrowserAgentActionEvent.CLEAR;
    private static final String PLAN_POINT = BrowserAgentActionEvent.PLAN_POINT,
            RECT_CENTER_ESTIMATE = BrowserAgentActionEvent.RECT_CENTER_ESTIMATE;
    private static final double EPS = 0.0001;

    private static final class Cmd {
        final String method;
        final JsonObject params;
        Cmd(String method, JsonObject params) { this.method = method; this.params = params; }
    }

    /**
     * 假页面（直连）：主框架 F-P1 上有「提交」按钮 11；进程内子 frame F1 里有「姓名」输入框 21、「保存」按钮 22，
     * 按钮的盒模型 [100,50]-[180,70]。选择器路径的 #name / #save 在 [200,100]-[260,120]，#done 是点击后的回执。
     */
    private static final class FakeCdp extends CdpClient {
        /** 发给页面的真实输入（Input.*），原样记录 */
        final List<Cmd> input = Collections.synchronizedList(new ArrayList<Cmd>());
        volatile boolean clicked, scriptClicked, ownerHit = true, receiptReady = true;
        volatile String typed = "";
        /** 设了就对这个方法的第 failOnCall 次调用报错（模拟某条 CDP 命令失败） */
        volatile String failMethod = "";
        volatile int failOnCall = 1;
        private int failCalls;
        /** 看到这一种鼠标事件时，替身顺带报一次主框架导航（模拟点击把页面点走了） */
        volatile String navigateOn = "";
        private CdpClient.NavigationListener navigation;

        FakeCdp() { super(1000, 1000); }

        @Override public boolean isConnected() { return true; }

        @Override public void setNavigationListener(CdpClient.NavigationListener listener) {
            navigation = listener;
            super.setNavigationListener(listener);
        }

        /** 测试线程上替 CDP 读线程报一次当前页签的主框架导航 */
        void mainFrameNavigated(String url) { navigation.mainFrameNavigated(null, "F-P1", url); }

        List<String> inputTrace() {
            List<String> out = new ArrayList<String>();
            synchronized (input) { for (Cmd cmd : input) out.add(cmd.method + " " + cmd.params); }
            return out;
        }

        /** 发给页面的鼠标事件里指定类型的那几条 */
        List<Cmd> mouse(String type) {
            List<Cmd> out = new ArrayList<Cmd>();
            synchronized (input) {
                for (Cmd cmd : input) {
                    if (!"Input.dispatchMouseEvent".equals(cmd.method)) continue;
                    if (type == null || type.equals(text(cmd.params, "type"))) out.add(cmd);
                }
            }
            return out;
        }

        @Override public JsonObject command(String method, JsonObject params) throws IOException {
            if (method.startsWith("Input.")) {
                synchronized (input) { input.add(new Cmd(method, params.deepCopy())); }
                if ("Input.dispatchMouseEvent".equals(method) && "mouseReleased".equals(text(params, "type"))) clicked = true;
                if (navigateOn.length() > 0 && navigateOn.equals(text(params, "type")))
                    navigation.mainFrameNavigated(null, "F-P1", "http://oa/top/next");
            }
            if (fails(method)) throw new IOException("假页面故意不答 " + method);
            return answer(method, params);
        }

        private synchronized boolean fails(String method) {
            if (!method.equals(failMethod)) return false;
            return ++failCalls >= failOnCall;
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
                JsonObject result = new JsonObject();
                result.add("value", evaluate(params.has("expression") ? params.get("expression").getAsString() : ""));
                r.add("result", result);
            } else if ("Accessibility.getFullAXTree".equals(method)) {
                r = ax(params.has("frameId")
                        ? new String[][]{{"c1", "textbox", "姓名", "21"}, {"c2", "button", "保存", "22"}}
                        : new String[][]{{"m1", "button", "提交", "11"}});
            } else if ("Page.getLayoutMetrics".equals(method)) {
                JsonObject viewport = new JsonObject();
                viewport.addProperty("clientWidth", 100); viewport.addProperty("clientHeight", 80);
                r.add("cssLayoutViewport", viewport);
            } else if ("DOM.resolveNode".equals(method)) {
                JsonObject object = new JsonObject();
                object.addProperty("objectId", "obj-" + params.get("backendNodeId").getAsInt());
                r.add("object", object);
            } else if ("Runtime.callFunctionOn".equals(method)) {
                r.add("result", callOn(params.get("functionDeclaration").getAsString()));
            } else if ("DOM.getBoxModel".equals(method)) {
                int[] quad = {100, 50, 180, 50, 180, 70, 100, 70};
                JsonArray content = new JsonArray();
                for (int v : quad) content.add(v);
                JsonObject model = new JsonObject(); model.add("content", content);
                r.add("model", model);
            } else if ("DOM.getFrameOwner".equals(method)) {
                r.addProperty("backendNodeId", 900); r.addProperty("nodeId", 1);
            } else if ("Page.captureScreenshot".equals(method)) {
                r.addProperty("data", PNG_1PX);
            }
            return r;
        }

        private JsonObject callOn(String fn) {
            JsonObject value = new JsonObject();
            if (fn.startsWith("function(){return {version:")) value.addProperty("version", "v1");
            else if (fn.contains("docVersion:(")) { value.addProperty("executed", true); value.addProperty("docVersion", "v1"); }
            else if (fn.contains("focused:")) {   // type 的准备步骤：聚不上焦（走脚本赋值），带着元素框
                value.addProperty("executed", true);
                JsonObject rect = new JsonObject();
                rect.addProperty("x", 100); rect.addProperty("y", 50); rect.addProperty("width", 80); rect.addProperty("height", 20);
                value.add("rect", rect);
            } else if (fn.contains("__minionMouseArmed")) value.addProperty("armed", true);         // 鼠标探测：装得上
            else if (fn.contains("__minionMouseHit")) value.addProperty("hit", true);                 // 鼠标探测：事件进得了 frame
            else if (fn.contains("elementFromPoint(Number(x)")) value.addProperty("hit", true);   // frame 内的命中
            else if (fn.contains("return {hit:h===this}")) value.addProperty("hit", ownerHit);       // 主文档里的命中
            else {   // 脚本动作（脚本点击、脚本赋值、滚动到可见……）
                value.addProperty("executed", true); value.addProperty("text", "保存");
                clicked = true; scriptClicked = true;
            }
            JsonObject result = new JsonObject();
            result.add("value", value);
            return result;
        }

        /** 页面脚本按内容回什么 */
        private JsonElement evaluate(String expression) {
            if (expression.contains("hitText") && expression.contains("hitSelector")) {
                JsonObject probe = new JsonObject(); probe.addProperty("executed", true);
                probe.addProperty("text", ""); probe.addProperty("hitText", ""); probe.addProperty("hitSelector", ""); probe.addProperty("submission", false);
                return probe;
            }
            if (expression.contains("minionNewWindow")) {
                JsonObject none = new JsonObject(); none.addProperty("minionNewWindow", "");
                return none;
            }
            if (expression.contains("return info;")) return scene(expression);
            if (expression.contains("document.readyState")) return new JsonPrimitive("complete");
            // 选择器路径的动作脚本：脚本点击 / 脚本赋值已经做了（这类脚本里也引用了页面地址，所以要先认它）
            if (expression.contains("e.click();") || expression.contains("e.value=")) {
                if (expression.contains("e.click();")) clicked = true;
                if (expression.contains("e.value=")) {
                    int at = expression.indexOf("e.value=") + "e.value=".length(), end = expression.indexOf(';', at);
                    typed = new JsonParser().parseString(expression.substring(at, end)).getAsString();
                }
                JsonObject done = new JsonObject();
                done.addProperty("executed", true);
                return done;
            }
            if (expression.contains("location.href")) return new JsonPrimitive("http://oa/top");
            return new JsonPrimitive(true);
        }

        /** 探针看到的样子（地址、版本、可见、可交互、回执文字；#name / #save 带着元素框） */
        private JsonObject scene(String expression) {
            boolean done = expression.contains("\"#done\""), name = expression.contains("\"#name\""), save = expression.contains("\"#save\"");
            JsonObject scene = new JsonObject();
            scene.addProperty("pageVersion", "pv"); scene.addProperty("title", "t"); scene.addProperty("url", "http://oa/top");
            scene.addProperty("visible", true); scene.addProperty("interactive", true); scene.addProperty("matches", 1);
            scene.addProperty("disabled", false); scene.addProperty("authRequired", false);
            scene.addProperty("scrollX", 0); scene.addProperty("scrollY", 0);
            scene.addProperty("viewportWidth", 100); scene.addProperty("viewportHeight", 80);
            scene.addProperty("text", done ? (clicked && receiptReady ? "saved" : "anchor") : name ? "姓名" : "保存");
            scene.addProperty("tag", name ? "INPUT" : "BUTTON");
            scene.addProperty("value", name ? typed : "");
            if (name) scene.addProperty("inputType", "text");
            if (name || save) {
                JsonObject rect = new JsonObject();
                rect.addProperty("x", 200); rect.addProperty("y", 100); rect.addProperty("width", 60); rect.addProperty("height", 20);
                scene.add("rect", rect);
            }
            return scene;
        }
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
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

    /** 订阅方：记下事件；顺便盯着回调有没有在会话锁里跑 */
    private static final class Recorder implements BrowserAgentActionListener {
        final List<BrowserAgentActionEvent> events = new ArrayList<BrowserAgentActionEvent>();
        final Object lockToWatch;
        volatile Thread callbackThread;
        volatile boolean calledUnderLock;
        Recorder(Object lockToWatch) { this.lockToWatch = lockToWatch; }

        @Override public void onAgentAction(BrowserAgentActionEvent event) {
            callbackThread = Thread.currentThread();
            if (lockToWatch != null && Thread.holdsLock(lockToWatch)) calledUnderLock = true;
            synchronized (this) { events.add(event); }
        }

        synchronized List<BrowserAgentActionEvent> copy() { return new ArrayList<BrowserAgentActionEvent>(events); }

        List<BrowserAgentActionEvent> of(String kind) {
            List<BrowserAgentActionEvent> out = new ArrayList<BrowserAgentActionEvent>();
            for (BrowserAgentActionEvent e : copy()) if (kind.equals(e.kind)) out.add(e);
            return out;
        }

        void awaitTotal(int expected) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (copy().size() < expected) {
                assertTrue("等订阅方收到 " + expected + " 条事件，超时的时候收到 " + copy().size(), System.nanoTime() < end);
                Thread.sleep(5);
            }
        }

        /** 等到收满 expected 条收尾事件（结果 / 清屏）：中间的 AIM 可能被合并，按它们等不稳 */
        void awaitTerminals(int expected) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (terminals() < expected) {
                assertTrue("等订阅方收到 " + expected + " 条收尾事件，超时的时候收到 " + copy().size() + " 条事件",
                        System.nanoTime() < end);
                Thread.sleep(5);
            }
        }

        int terminals() {
            int out = 0;
            for (BrowserAgentActionEvent e : copy()) if (e.isTerminal()) out++;
            return out;
        }
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private FakeCdp cdp;
    private BrowserSession session;
    private Recorder recorder;
    private BrowserAgentActionHub.Subscription subscription;

    @After public void disconnect() {
        release();
    }

    private void release() {
        if (session != null) { session.close(); session = null; }
        cdp = null;
        recorder = null;
        subscription = null;
    }

    private void connect(boolean withListener) throws IOException {
        cdp = new FakeCdp();
        session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 1000), cdp);
        if (withListener) {
            recorder = new Recorder(session);
            subscription = session.agentActions().subscribe(recorder);
            assertTrue(subscription.isOpen());
        }
        session.open(PAGE);
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            String key = (String) pairs[i];
            Object value = pairs[i + 1];
            if (value instanceof JsonElement) o.add(key, (JsonElement) value);
            else if (value instanceof Number) o.addProperty(key, (Number) value);
            else o.addProperty(key, String.valueOf(value));
        }
        return o;
    }

    private static List<String> kinds(List<BrowserAgentActionEvent> events) {
        List<String> out = new ArrayList<String>();
        for (BrowserAgentActionEvent e : events) out.add(e.kind);
        return out;
    }

    private static void assertPoint(BrowserAgentActionEvent event, String kind, String positionKind, double x, double y) {
        assertEquals(event.toString(), kind, event.kind);
        assertEquals(event.toString(), positionKind, event.positionKind);
        assertTrue("要带坐标: " + event, event.hasPosition);
        assertEquals(event.toString() + " 的 x", x, event.cssX, EPS);
        assertEquals(event.toString() + " 的 y", y, event.cssY, EPS);
    }

    private static double x(Cmd cmd) { return cmd.params.get("x").getAsDouble(); }
    private static double y(Cmd cmd) { return cmd.params.get("y").getAsDouble(); }

    private JsonObject snapshot() throws IOException {
        JsonObject snap = session.accessibilitySnapshot();
        String tree = snap.get("tree").getAsString();
        assertTrue(tree, tree.contains("[f1:e3] button \"保存\""));
        return snap;
    }

    private JsonObject clickSave(JsonObject snap, int timeoutMs) throws IOException {
        return session.accessibilityAction("click", json("action", "click", "ref", "@f1:e3",
                "expectedVersion", snap.get("snapshotVersion"), "receiptSelector", "#done", "receiptText", "saved",
                "timeoutMs", timeoutMs));
    }

    /** 截一张图拿到视觉观察；observationId / pageVersion 从截图说明里取，和模型拿到的一样 */
    private JsonObject observation() {
        ToolResult shot = new BrowserScreenshotTool(BrowserManager.ofSession(session), new Workspace(tmp.getRoot().toString()), null)
                .execute(json("path", new File(tmp.getRoot(), "view.png").getAbsolutePath()));
        assertTrue(String.valueOf(shot.output), shot.ok);
        return json("observationId", field(shot.output, "observationId"), "expectedVersion", field(shot.output, "pageVersion"));
    }

    private static String field(String caption, String name) {
        String marker = name + "=";
        int at = caption.indexOf(marker);
        assertTrue(caption, at >= 0);
        int end = at + marker.length();
        while (end < caption.length() && "；\n ".indexOf(caption.charAt(end)) < 0) end++;
        return caption.substring(at + marker.length(), end);
    }

    private JsonObject visual(String action, JsonObject extra) throws IOException {
        JsonObject args = observation();
        for (Map.Entry<String, JsonElement> e : extra.entrySet()) args.add(e.getKey(), e.getValue());
        return session.visualAction(action, args);
    }

    private ToolResult selector(String action, String selector, JsonObject extra) {
        JsonObject args = json("action", action, "selector", selector);
        for (Map.Entry<String, JsonElement> e : extra.entrySet()) args.add(e.getKey(), e.getValue());
        return new BrowserActionTool(session).execute(args);
    }

    // ==================== 引用动作（ax_snapshot + ref） ====================

    @Test public void aNativeRefClickEmitsAimPressReleaseAndTheVerifiedResult() throws Exception {
        connect(true);
        JsonObject out = clickSave(snapshot(), 10000);
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("native", out.get("input").getAsString());
        recorder.awaitTotal(4);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(AIM, PRESS, RELEASE, STATUS), kinds(events));
        long actionId = events.get(0).actionId, epoch = events.get(0).sessionEpoch;
        for (BrowserAgentActionEvent e : events) {
            assertTrue(actionId > 0);
            assertEquals("一次动作的事件带同一个 actionId", actionId, e.actionId);
            assertEquals(epoch, e.sessionEpoch);
            assertEquals("点击", e.label);
            assertEquals(STATUS.equals(e.kind) ? BrowserAgentActionEvent.PHASE_DONE : BrowserAgentActionEvent.PHASE_CLICKING, e.phase);
        }
        assertPoint(events.get(0), AIM, PLAN_POINT, 140, 60);
        assertPoint(events.get(1), PRESS, PLAN_POINT, 140, 60);
        assertPoint(events.get(2), RELEASE, PLAN_POINT, 140, 60);
        assertEquals("RELEASE 的时候结果还没核对：不冒充成功", BrowserAgentActionEvent.OUTCOME_PENDING, events.get(2).outcome());
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(3).outcome());
        assertEquals("已验证", events.get(3).statusText);
        // 事件的坐标就是真实发给页面的那一个点
        List<Cmd> pressed = cdp.mouse("mousePressed"), released = cdp.mouse("mouseReleased");
        assertEquals(1, pressed.size());
        assertEquals(1, released.size());
        assertEquals(140, x(pressed.get(0)), EPS);
        assertEquals(60, y(pressed.get(0)), EPS);
        assertEquals(events.get(2).cssX, x(released.get(0)), EPS);
        assertEquals(events.get(2).cssY, y(released.get(0)), EPS);
        assertNotSame("回调不在发动作的线程上", Thread.currentThread(), recorder.callbackThread);
        assertFalse("回调没有在会话锁里跑", recorder.calledUnderLock);
        assertFalse("原生点击发出去了就不该再走脚本", cdp.scriptClicked);
    }

    @Test public void aClickWhoseReceiptNeverShowsUpStaysUnverified() throws Exception {
        connect(true);
        JsonObject snap = snapshot();
        cdp.receiptReady = false;   // 原生点击发得出去，但页面始终不给回执
        try {
            clickSave(snap, 300);
            fail("回执等不到就不该当成功");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("回执等待超时"));
        }
        recorder.awaitTotal(4);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(AIM, PRESS, RELEASE, STATUS), kinds(events));
        assertEquals("按下、松开都真的发生了", 1, cdp.mouse("mousePressed").size());
        BrowserAgentActionEvent result = events.get(3);
        assertEquals("已发出但没有验证", BrowserAgentActionEvent.OUTCOME_PENDING, result.outcome());
        assertFalse(result.verified);
        assertFalse("没有明确的失败证据，不说失败", result.failed);
        assertTrue(result.statusText, result.statusText.contains("可能已执行"));
    }

    @Test public void aCoveredTargetIsReportedAsNotExecutedAndNothingIsDispatched() throws Exception {
        connect(true);
        JsonObject snap = snapshot();
        cdp.ownerHit = false;
        try {
            clickSave(snap, 10000);
            fail("被挡住就不该点");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("covered"));
        }
        recorder.awaitTotal(1);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals("目标确定之前就拒绝了：只有一条结果", Arrays.asList(STATUS), kinds(events));
        BrowserAgentActionEvent result = events.get(0);
        assertEquals(BrowserAgentActionEvent.OUTCOME_FAILED, result.outcome());
        assertTrue(result.failed && !result.verified);
        assertTrue(result.statusText, result.statusText.startsWith("未执行：covered"));
        assertTrue("什么都没发给页面", cdp.inputTrace().isEmpty());
    }

    @Test public void aScriptFallbackClickReportsTheTargetCenterAsAnEstimate() throws Exception {
        connect(true);
        // 主文档那一层的遮挡核对要再取一次 iframe 元素：这一次失败时目标框已经算出来了，于是退回脚本点击
        cdp.failMethod = "DOM.getFrameOwner";
        cdp.failOnCall = 2;
        JsonObject out = clickSave(snapshot(), 10000);
        assertEquals("passed", out.get("status").getAsString());
        assertEquals("这次是脚本点下去的", "js", out.get("input").getAsString());
        recorder.awaitTotal(2);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals("脚本点击没有按下 / 松开", Arrays.asList(AIM, STATUS), kinds(events));
        assertPoint(events.get(0), AIM, RECT_CENTER_ESTIMATE, 140, 60);
        assertTrue("脚本点击不往页面发鼠标事件", cdp.inputTrace().isEmpty());
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(1).outcome());
    }

    @Test public void aScrollIntoViewReportsAScrollWithoutCoordinates() throws Exception {
        connect(true);
        JsonObject snap = snapshot();
        JsonObject out = session.accessibilityAction("scroll_into_view", json("action", "scroll_into_view", "ref", "@f1:e3",
                "expectedVersion", snap.get("snapshotVersion")));
        assertEquals("passed", out.get("status").getAsString());
        recorder.awaitTotal(2);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(SCROLL, STATUS), kinds(events));
        assertEquals(SCROLL, events.get(0).kind);
        assertEquals("滚动是脚本做的：没有滚轮点，就不带坐标", BrowserAgentActionEvent.NONE, events.get(0).positionKind);
        assertFalse(events.get(0).hasPosition);
        assertEquals(0, events.get(0).cssX, 0);
        assertEquals(BrowserAgentActionEvent.PHASE_SCROLLING, events.get(0).phase);
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(1).outcome());
        assertTrue(cdp.inputTrace().isEmpty());
    }

    // ==================== 坐标动作（截图观察 + xy_*） ====================

    @Test public void aCoordinateClickWithoutAResceiptIsReportedAsSentButUnverifiedAtTheRealPoint() throws Exception {
        connect(true);
        JsonObject out = visual("xy_click", json("x", 1, "y", 0));
        assertEquals("executed_unverified", out.get("status").getAsString());
        recorder.awaitTotal(4);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(AIM, PRESS, RELEASE, STATUS), kinds(events));
        Cmd pressed = cdp.mouse("mousePressed").get(0);
        assertPoint(events.get(0), AIM, PLAN_POINT, x(pressed), y(pressed));
        assertPoint(events.get(1), PRESS, PLAN_POINT, x(pressed), y(pressed));
        assertPoint(events.get(2), RELEASE, PLAN_POINT, x(pressed), y(pressed));
        assertTrue("坐标是真的换算过的，不是原样照抄图片像素", x(pressed) > 0);
        assertEquals("executed_unverified 就是已发出但没有验证", BrowserAgentActionEvent.OUTCOME_PENDING, events.get(3).outcome());
        assertFalse(events.get(3).verified);
        assertFalse(events.get(3).failed);
        assertFalse("回调没有在会话锁里跑", recorder.calledUnderLock);
    }

    @Test public void aCoordinateScrollReportsTheWheelPointAndDeltas() throws Exception {
        connect(true);
        visual("xy_scroll", json("x", 0, "y", 0, "deltaX", -20, "deltaY", 300));
        recorder.awaitTotal(2);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(SCROLL, STATUS), kinds(events));
        Cmd wheel = cdp.mouse("mouseWheel").get(0);
        assertPoint(events.get(0), SCROLL, PLAN_POINT, x(wheel), y(wheel));
        assertEquals(-20, events.get(0).deltaX, EPS);
        assertEquals(300, events.get(0).deltaY, EPS);
        assertEquals(BrowserAgentActionEvent.PHASE_SCROLLING, events.get(0).phase);
        assertEquals("滚动没有回执这一说：已发出但没有验证", BrowserAgentActionEvent.OUTCOME_PENDING, events.get(1).outcome());
    }

    @Test public void aDragFollowsTheRealSampledPoints() throws Exception {
        connect(true);
        visual("xy_drag", json("x", 0, "y", 0, "x2", 1, "y2", 1));
        recorder.awaitTerminals(1);   // 起点的 AIM、按下、12 个采样点的 AIM（可能被合并）、松开、结果
        List<BrowserAgentActionEvent> events = recorder.copy();
        List<Cmd> moved = cdp.mouse("mouseMoved"), pressed = cdp.mouse("mousePressed"), released = cdp.mouse("mouseReleased");
        assertEquals("真实拖动：先移到起点、按下、12 次采样移动、松开", 13, moved.size());
        assertEquals(1, pressed.size());
        assertEquals(1, released.size());
        assertEquals(AIM, events.get(0).kind);
        assertPoint(events.get(0), AIM, PLAN_POINT, x(moved.get(0)), y(moved.get(0)));
        assertPoint(events.get(1), PRESS, PLAN_POINT, x(pressed.get(0)), y(pressed.get(0)));
        BrowserAgentActionEvent result = events.get(events.size() - 1);
        BrowserAgentActionEvent release = events.get(events.size() - 2);
        assertEquals(STATUS, result.kind);
        assertEquals(BrowserAgentActionEvent.OUTCOME_PENDING, result.outcome());
        assertPoint(release, RELEASE, PLAN_POINT, x(released.get(0)), y(released.get(0)));
        // 按下和松开之间的都是真实采样点：坐标单调地走向终点，没有一个凭空画出来
        List<double[]> samples = new ArrayList<double[]>();
        for (int i = 1; i < moved.size(); i++) samples.add(new double[]{x(moved.get(i)), y(moved.get(i))});
        int sample = 0;
        for (int i = 2; i < events.size() - 2; i++) {
            BrowserAgentActionEvent e = events.get(i);
            assertEquals(AIM, e.kind);
            while (sample < samples.size() && !(Math.abs(samples.get(sample)[0] - e.cssX) < EPS && Math.abs(samples.get(sample)[1] - e.cssY) < EPS)) sample++;
            assertTrue("采样点里没有这个坐标: " + e, sample < samples.size());
        }
        assertTrue("按下和松开之间至少报了一个真实的采样点", events.size() >= 5);
        assertEquals("一条结果", 1, recorder.terminals());
    }

    @Test public void aDoubleClickIsTwoRealPressReleasePairs() throws Exception {
        connect(true);
        visual("xy_doubleclick", json("x", 0, "y", 0));
        recorder.awaitTotal(6);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(AIM, PRESS, RELEASE, PRESS, RELEASE, STATUS), kinds(events));
        assertEquals(2, cdp.mouse("mousePressed").size());
        assertEquals("双击", events.get(0).label);
    }

    // ==================== 选择器路径（BrowserReliability） ====================

    @Test public void aSelectorTypeReportsTheElementCenterAsAnEstimateAndNeverTheTypedText() throws Exception {
        connect(true);
        ToolResult result = selector("type", "#name", json("value", "张三"));
        assertTrue(result.output, result.ok);
        assertEquals("张三", cdp.typed);
        recorder.awaitTotal(3);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(AIM, STATUS, STATUS), kinds(events));
        assertPoint(events.get(0), AIM, RECT_CENTER_ESTIMATE, 230, 110);
        assertEquals(BrowserAgentActionEvent.PHASE_TYPING, events.get(1).phase);
        assertEquals("输入", events.get(1).label);
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(2).outcome());
        for (BrowserAgentActionEvent e : events)
            assertFalse("事件里不许出现输入的文字: " + e, e.label.contains("张三") || e.statusText.contains("张三"));
        assertTrue("脚本赋值不往页面发输入事件", cdp.inputTrace().isEmpty());
        assertFalse("回调没有在会话锁里跑", recorder.calledUnderLock);
    }

    @Test public void aSelectorClickIsAScriptClickSoItOnlyHasTheEstimatedTarget() throws Exception {
        connect(true);
        ToolResult result = selector("click", "#save", json("expectedVersion", "pv", "receiptSelector", "#done", "receiptText", "saved"));
        assertTrue(result.output, result.ok);
        recorder.awaitTotal(2);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(AIM, STATUS), kinds(events));
        assertPoint(events.get(0), AIM, RECT_CENTER_ESTIMATE, 230, 110);
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(1).outcome());
        assertTrue(cdp.inputTrace().isEmpty());
    }

    @Test public void aTargetInsideAChildFrameCarriesNoCoordinates() throws Exception {
        connect(true);
        ToolResult result = selector("type", "#name", json("value", "李四", "frameSelector", "#fr"));
        assertTrue(result.output, result.ok);
        recorder.awaitTotal(2);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals("子 frame 里量到的框换算不成主视口坐标：不报坐标，只报状态", Arrays.asList(STATUS, STATUS), kinds(events));
        for (BrowserAgentActionEvent e : events) assertFalse(e.toString(), e.hasPosition);
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(1).outcome());
    }

    // ==================== 装了监听，发给页面的输入一条不多、一条不少 ====================

    @Test public void subscribingChangesNothingThatGoesToThePage() throws Exception {
        String[][] steps = {
                {"引用点击（原生鼠标）", "refClick", "moved moved pressed released"},
                {"引用点击（脚本兜底）", "scriptClick", ""},
                {"坐标点击", "visualClick", "moved pressed released"},
                {"坐标双击", "visualDouble", "moved pressed released pressed released"},
                {"坐标拖动", "visualDrag", "moved pressed moved*12 released"},
                {"坐标滚动", "visualScroll", "wheel"},
                {"选择器输入", "selectorType", ""},
                {"选择器点击", "selectorClick", ""},
        };
        for (String[] step : steps) {
            List<String> without = inputTrace(step[1], false), with = inputTrace(step[1], true);
            assertEquals(step[0] + "：装了监听和没装监听，发给页面的输入必须一模一样", without, with);
            assertEquals(step[0] + " 的输入形态", shape(step[2]), shortTrace(with));
        }
    }

    private static List<String> shape(String spec) {
        List<String> out = new ArrayList<String>();
        if (spec.isEmpty()) return out;
        for (String token : spec.split(" ")) {
            int star = token.indexOf('*');
            int times = star < 0 ? 1 : Integer.parseInt(token.substring(star + 1));
            for (int i = 0; i < times; i++) out.add(star < 0 ? token : token.substring(0, star));
        }
        return out;
    }

    private static List<String> shortTrace(List<String> trace) {
        List<String> out = new ArrayList<String>();
        for (String cmd : trace) {
            assertTrue(cmd, cmd.startsWith("Input.dispatchMouseEvent "));
            String type = cmd.replaceAll(".*\"type\":\"mouse([A-Za-z]+)\".*", "$1");
            out.add(type.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private List<String> inputTrace(String step, boolean withListener) throws Exception {
        connect(withListener);
        try {
            run(step);
            return cdp.inputTrace();
        } finally {
            release();
        }
    }

    private void run(String step) throws Exception {
        if ("refClick".equals(step)) clickSave(snapshot(), 10000);
        else if ("scriptClick".equals(step)) { cdp.failMethod = "DOM.getFrameOwner"; cdp.failOnCall = 2; clickSave(snapshot(), 10000); }
        else if ("visualClick".equals(step)) visual("xy_click", json("x", 1, "y", 0));
        else if ("visualDouble".equals(step)) visual("xy_doubleclick", json("x", 0, "y", 0));
        else if ("visualDrag".equals(step)) visual("xy_drag", json("x", 0, "y", 0, "x2", 1, "y2", 1));
        else if ("visualScroll".equals(step)) visual("xy_scroll", json("x", 0, "y", 0, "deltaX", -20, "deltaY", 300));
        else if ("selectorType".equals(step)) selector("type", "#name", json("value", "张三"));
        else if ("selectorClick".equals(step)) selector("click", "#save", json("expectedVersion", "pv", "receiptSelector", "#done", "receiptText", "saved"));
        else throw new AssertionError("不认识的步骤 " + step);
    }

    // ==================== 接管、导航、关闭 ====================

    @Test public void takeoverClearsFirstAndThenTheExistingLatchRefusesTheNextClick() throws Exception {
        connect(true);
        JsonObject snap = snapshot();
        JsonObject state = BrowserAgentActionHub.requestTakeover(session, null);
        assertTrue(state.get("userTakeover").getAsBoolean());
        assertTrue("走的是 BrowserSession 现有的接管闩锁", session.automationState().get("userTakeover").getAsBoolean());
        recorder.awaitTotal(1);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(Arrays.asList(CLEAR), kinds(events));
        assertEquals(BrowserAgentActionHub.LABEL_TAKEOVER, events.get(0).label);
        assertEquals("接管之后模型的动作停在「用户正在接管」", "waiting_user", session.automationState().get("status").getAsString());
        try {
            clickSave(snap, 10000);
            fail("接管之后模型点不了");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("waiting_user"));
        }
        assertTrue("清屏之后没有再冒出任何动作事件", cdp.inputTrace().isEmpty());
    }

    @Test public void aMainFrameNavigationWhileIdleClearsAndAdvancesTheEpoch() throws Exception {
        connect(true);
        clickSave(snapshot(), 10000);
        recorder.awaitTotal(4);
        long before = recorder.copy().get(0).sessionEpoch;
        cdp.mainFrameNavigated("http://oa/top/next");   // CDP 读线程上报的导航
        recorder.awaitTotal(5);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(CLEAR, events.get(4).kind);
        assertEquals("页面跳转", events.get(4).label);
        assertTrue(events.get(4).sessionEpoch > before);
        assertTrue(session.agentActions().epoch() > before);
    }

    @Test public void aNavigationCausedByTheClickItselfDoesNotWipeTheClicksResult() throws Exception {
        connect(true);
        cdp.navigateOn = "mousePressed";   // 按下那一刻页面就跳走了（整页跳转的链接）
        JsonObject out = clickSave(snapshot(), 10000);
        assertEquals("passed", out.get("status").getAsString());
        recorder.awaitTotal(4);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals("动作还在跑：只换代次、不清屏，这次动作的结果照常送到",
                Arrays.asList(AIM, PRESS, RELEASE, STATUS), kinds(events));
        assertEquals(BrowserAgentActionEvent.OUTCOME_VERIFIED, events.get(3).outcome());
        assertTrue(session.agentActions().epoch() > events.get(0).sessionEpoch);
    }

    @Test public void closingTheSessionDeliversOneFinalClear() throws Exception {
        connect(true);
        clickSave(snapshot(), 10000);
        recorder.awaitTotal(4);
        session.close();
        recorder.awaitTotal(5);
        List<BrowserAgentActionEvent> events = recorder.copy();
        assertEquals(CLEAR, events.get(4).kind);
        assertEquals("会话关闭", events.get(4).label);
        assertFalse(subscription.isOpen());
        session = null;
    }
}
