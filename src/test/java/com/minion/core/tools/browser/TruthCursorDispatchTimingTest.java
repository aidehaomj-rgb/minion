package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * P3-2：业务真值回执的事件游标要等定位等待结束、在动作发出之前才取。全部经 {@code new BrowserActionTool(session).execute(...)} 生产入口。
 * 假会话的前几次定位探测「还没准备好」，期间页面自己发了一条同地址的后台轮询响应（序号 101）；探测满足了动作才发出、才有它自己的响应（序号 102）。
 * 游标取在定位之前（旧取点）时轮询那一条会混进候选，两条同地址的响应判成 ambiguous_response；取在发出之前就只认动作自己的那一条。
 */
public class TruthCursorDispatchTimingTest {
    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }
    private static String str(JsonObject o, String k) { return o.get(k).getAsString(); }

    private static final class TimingSession extends BrowserSession {
        /** 前几次目标探测报「还没准备好」 */
        int notReadyProbes = 2;
        /** 回执在动作之前就已经在页面上（already_satisfied 的那种） */
        boolean receiptAlreadyThere;
        /** 本动作真正发出的那次求值里才有的片段 */
        String dispatchMarker = "throw Error('元素不可交互或登录失效')";
        /** truthEventCursor 抛 RuntimeException（游标读不出来） */
        boolean cursorThrows;
        int actions, probes, targetProbes, cursorReads, responseBodyCalls;
        long lastCursorArg = -1L, cursorReadAt = -1L, seq = 100L;
        final List<JsonObject> simEvents = new ArrayList<JsonObject>();
        final Map<String, String> bodies = new HashMap<String, String>();

        TimingSession() { super(null, new CdpClient(100, 100)); }

        @Override public BrowserSite currentSite() { return null; }

        private void emit(String url, String body) {
            String rid = "req-" + (++seq);
            JsonObject r = new JsonObject();
            r.addProperty("url", url); r.addProperty("status", 200); r.addProperty("statusText", "OK");
            JsonObject p = new JsonObject();
            p.addProperty("requestId", rid); p.add("response", r); p.addProperty("type", "XHR");
            JsonObject ev = new JsonObject();
            ev.addProperty("method", "Network.responseReceived");
            ev.addProperty("__minionSequence", seq);
            ev.add("params", p);
            simEvents.add(ev);
            bodies.put(rid, body);
        }

        @Override synchronized String inspect(String expression) throws IOException {
            if (expression.contains(dispatchMarker)) {
                actions++;
                emit("http://127.0.0.1/api/save", "{\"ok\":true,\"id\":\"B102\"}");
                return "{\"executed\":true}";
            }
            probes++;
            boolean target = expression.contains("deepQueryAll(d,\"#submit\")");
            boolean receipt = expression.contains("deepQueryAll(d,\"#done\")");
            boolean ready = true;
            if (target) {
                targetProbes++;
                if (targetProbes <= notReadyProbes) {
                    ready = false;
                    if (targetProbes == 1) emit("http://127.0.0.1/api/save?poll=1", "{\"count\":0}");   // 定位等待期间页面自己的后台轮询
                }
            }
            boolean visible = receipt ? receiptAlreadyThere || actions > 0 : ready;
            JsonObject o = new JsonObject();
            o.addProperty("pageVersion", "v1"); o.addProperty("visible", visible); o.addProperty("interactive", visible);
            o.addProperty("disabled", false); o.addProperty("matches", visible ? 1 : 0); o.addProperty("authRequired", false);
            o.addProperty("text", receipt ? "saved" : "anchor"); o.addProperty("value", ""); o.addProperty("url", "http://127.0.0.1/site");
            return o.toString();
        }

        @Override public long truthEventCursor() {
            cursorReads++;
            if (cursorThrows) throw new IllegalStateException("simulated: event cursor unreadable");
            cursorReadAt = seq;
            return cursorReadAt;
        }

        @Override public List<JsonObject> truthEventsSince(long cursor) {
            lastCursorArg = cursor;
            List<JsonObject> out = new ArrayList<JsonObject>();
            for (JsonObject e : simEvents) {
                if (e.get("__minionSequence").getAsLong() > cursor) out.add(e.deepCopy());
            }
            return out;
        }

        @Override public String responseBody(String requestId, int maxChars) throws IOException {
            responseBodyCalls++;
            JsonObject o = new JsonObject();
            o.addProperty("requestId", requestId); o.addProperty("body", bodies.get(requestId));
            o.addProperty("truncated", false); o.addProperty("base64Encoded", false);
            return o.toString();
        }
    }

    private static BrowserConfig cfg(boolean enabled) {
        BrowserConfig c = new BrowserConfig();
        c.truthReceiptEnabled = enabled;
        c.truthReceiptStrict = false;
        c.truthReceiptMaxBodyChars = 4096;
        c.receiptTimeoutPause = false;
        return c;
    }

    private static BrowserActionTool tool(TimingSession s, BrowserConfig c) {
        s.adoptConfig(c);
        BrowserActionTool t = new BrowserActionTool(s);
        t.setClosedLoopConfig(c);
        return t;
    }

    private static JsonObject truth(ToolResult r) {
        assertNotNull("结果不应为 null", r);
        assertNotNull(r.output);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue("返回 JSON 必须包含 businessTruth 子对象（实际输出：" + r.output + "）", o.has("businessTruth") && o.get("businessTruth").isJsonObject());
        return o.getAsJsonObject("businessTruth");
    }

    private static void assertReady(TimingSession s) { assertEquals("ready", s.automationState().get("status").getAsString()); }

    private static long seqOf(JsonObject event) { return event.get("__minionSequence").getAsLong(); }

    /** 定位等待确实转了几轮、轮询那一条也确实发在动作之前：不然下面的断言证明不了「游标取在定位之后」 */
    private static void assertPollHappenedWhileLocating(TimingSession s) {
        assertTrue("定位等待至少探了 3 次才等到目标（实际 " + s.targetProbes + "）", s.targetProbes >= 3);
        assertEquals(2, s.simEvents.size());
        assertEquals("第一条是定位期间的后台轮询", 101L, seqOf(s.simEvents.get(0)));
        assertEquals("第二条才是本动作自己的响应", 102L, seqOf(s.simEvents.get(1)));
        assertEquals("http://127.0.0.1/api/save?poll=1",
                s.simEvents.get(0).getAsJsonObject("params").getAsJsonObject("response").get("url").getAsString());
    }

    private static void assertCursorTakenAfterThePollingResponse(TimingSession s, ToolResult r) {
        assertTrue(r.output, r.ok);
        assertPollHappenedWhileLocating(s);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("只认本动作自己的那一条响应", "req-102", str(bt, "requestId"));
        assertEquals("游标排在轮询那一条之后", 101L, s.lastCursorArg);
        assertEquals("取游标的那一刻轮询已经发过了", 101L, s.cursorReadAt);
        assertEquals("只在发出前取一次", 1, s.cursorReads);
        assertEquals(1, s.actions);
        assertEquals("ok", str(bt, "serverState"));
        assertReady(s);
    }

    private static JsonObject clickArgs() {
        return args("{action:'click',selector:'#submit',expectedVersion:'v1',receiptSelector:'#done',receiptText:'saved',timeoutMs:5000,truthUrlContains:'/api/save'}");
    }

    /** 选择器 click：定位等待期间的轮询不混进这一次的候选 */
    @Test public void clickTakesTheCursorAfterThePollingThatHappenedWhileLocating() {
        TimingSession s = new TimingSession();
        assertCursorTakenAfterThePollingResponse(s, tool(s, cfg(true)).execute(clickArgs()));
    }

    /** 带了正文里的成功标志：候选只有一条，正文只为 req-102 读一次（两条候选时核验器谁都不读） */
    @Test public void clickWithASuccessMarkerReadsTheBodyOfItsOwnResponseOnly() {
        TimingSession s = new TimingSession();
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B102");
        assertCursorTakenAfterThePollingResponse(s, tool(s, cfg(true)).execute(a));
        assertEquals("候选只有一条，正文只为 req-102 读一次", 1, s.responseBodyCalls);
    }

    /** 选择器 type：同上 */
    @Test public void typeTakesTheCursorAfterThePollingThatHappenedWhileLocating() {
        TimingSession s = new TimingSession();
        JsonObject a = args("{action:'type',selector:'#submit',value:'hello',timeoutMs:5000,truthUrlContains:'/api/save'}");
        assertCursorTakenAfterThePollingResponse(s, tool(s, cfg(true)).execute(a));
    }

    /** 选择器 select：同上 */
    @Test public void selectTakesTheCursorAfterThePollingThatHappenedWhileLocating() {
        TimingSession s = new TimingSession();
        JsonObject a = args("{action:'select',selector:'#submit',value:'a',timeoutMs:5000,truthUrlContains:'/api/save'}");
        assertCursorTakenAfterThePollingResponse(s, tool(s, cfg(true)).execute(a));
    }

    /** 选择器路径的表单动作（clear）走的是 formAction：游标同样取在定位等待之后、转过去之前 */
    @Test public void formActionTakesTheCursorAfterThePollingThatHappenedWhileLocating() {
        TimingSession s = new TimingSession();
        s.dispatchMarker = "(e,\"clear\",";
        JsonObject a = args("{action:'clear',selector:'#submit',timeoutMs:5000,truthUrlContains:'/api/save'}");
        assertCursorTakenAfterThePollingResponse(s, tool(s, cfg(true)).execute(a));
    }

    /** 业务回执关着：不为游标碰会话，动作照常发出 */
    @Test public void truthOffNeverReadsTheCursor() {
        TimingSession s = new TimingSession();
        ToolResult r = tool(s, cfg(false)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        assertFalse(JsonParser.parseString(r.output).getAsJsonObject().has("businessTruth"));
        assertEquals(0, s.cursorReads);
        assertEquals(-1L, s.lastCursorArg);
        assertEquals(0, s.responseBodyCalls);
        assertEquals(1, s.actions);
        assertReady(s);
    }

    /** 写前预检拒掉的（click 没带 expectedVersion）：动作没发出去，不挂回执、不报错，也不去读游标 */
    @Test public void anActionRefusedBeforeDispatchAttachesNoReceipt() {
        TimingSession s = new TimingSession();
        JsonObject a = clickArgs(); a.remove("expectedVersion");
        ToolResult r = tool(s, cfg(true)).execute(a);
        assertFalse(r.output, r.ok);
        assertTrue("写前被拒的结果自带 noSideEffect: " + r.output, r.noSideEffect);
        assertFalse(r.output, r.output.contains("businessTruth"));
        assertTrue(r.output, r.output.contains("expectedVersion"));
        assertEquals("动作没有发出", 0, s.actions);
        assertEquals("没发出就不取游标", 0, s.cursorReads);
        assertTrue("除了定位等待期间那条轮询，没有别的响应（动作自己的没有）: " + s.simEvents.size(), s.simEvents.size() <= 1);
        assertReady(s);
    }

    /** 回执已经在页面上、这一下没有再点（already_satisfied）：没有服务端调用，不挂回执、不报错 */
    @Test public void anAlreadySatisfiedClickAttachesNoReceipt() {
        TimingSession s = new TimingSession(); s.receiptAlreadyThere = true;
        ToolResult r = tool(s, cfg(true)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertEquals("already_satisfied", str(o, "status"));
        assertFalse("没有 businessTruth 子对象: " + r.output, o.has("businessTruth"));
        assertEquals("动作没有发出", 0, s.actions);
        assertEquals("没发出就不取游标", 0, s.cursorReads);
        assertEquals("只有定位期间那一条轮询", 1, s.simEvents.size());
        assertEquals(0, s.responseBodyCalls);
        assertReady(s);
    }

    /** 游标读不出来（truthEventCursor 抛异常）：不能拦住已经过了写前预检的动作；回执按 cursor_not_captured 报 unknown */
    @Test public void anUnreadableCursorDoesNotStopTheAction() {
        TimingSession s = new TimingSession(); s.cursorThrows = true;
        ToolResult r = tool(s, cfg(true)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("cursor_not_captured", str(bt, "degradeReason"));
        assertEquals("动作照常发出", 1, s.actions);
        assertEquals(-1L, s.lastCursorArg);
        assertEquals("负游标不去读缓冲", 0, s.responseBodyCalls);
        assertReady(s);
    }

    /** 直接调带回调的 act：回调自己抛了 RuntimeException 也不拦动作（游标读不出来不算动作的错）；不带回调的三参 act 照旧 */
    @Test public void aThrowingBeforeDispatchCallbackDoesNotStopTheAction() throws Exception {
        TimingSession s = new TimingSession(); s.dispatchMarker = "(e,\"clear\",";
        s.adoptConfig(cfg(true));
        int[] ran = {0};
        JsonObject a = args("{action:'clear',selector:'#submit',timeoutMs:5000}");
        JsonObject out = s.reliability().act("clear", a, 5000, () -> { ran[0]++; throw new IllegalStateException("simulated: event cursor unreadable"); });
        assertEquals("回调运行过一次", 1, ran[0]);
        assertEquals("passed", str(out, "status"));
        assertEquals("动作照常发出", 1, s.actions);
        assertEquals("passed", str(s.reliability().act("clear", a, 5000), "status"));
        assertEquals(2, s.actions);
        assertReady(s);
    }

    /** 直接调带回调的 act：写前预检拒掉的时候回调一次都不运行 */
    @Test public void theBeforeDispatchCallbackDoesNotRunWhenTheActionIsRefused() throws Exception {
        TimingSession s = new TimingSession(); s.adoptConfig(cfg(true));
        int[] ran = {0};
        JsonObject a = clickArgs(); a.remove("expectedVersion");
        try { s.reliability().act("click", a, 5000, () -> ran[0]++); fail("应当在发出之前被拒"); }
        catch (BrowserSession.NotDispatched refused) { assertTrue(refused.getMessage(), refused.getMessage().contains("expectedVersion")); }
        assertEquals(0, ran[0]);
        assertEquals(0, s.actions);
    }
}
