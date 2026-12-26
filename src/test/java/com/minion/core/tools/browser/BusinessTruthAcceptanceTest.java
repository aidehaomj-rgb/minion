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
 * 协调统筹锁定的 P0-1 生产验收测试：全部通过 BrowserActionTool.execute 真实生产入口驱动。
 * 模拟会话在 click 真正执行时才追加 Network.responseReceived 事件（序号递增），
 * 严格检验「动作前取游标、只读本页签游标后事件、responseBody 读取、降级与严格模式人工恢复」。
 * 开发 worker 禁止修改、删除或绕过本测试类。
 */
public class BusinessTruthAcceptanceTest {
    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    private static final class TruthSession extends BrowserSession {
        boolean failAction, noReceipt, clicked, neverVisible, extraResponseOnAction, alsoEmitImageOnAction, bodyThrows;
        int actions, probes, responseBodyCalls, lastMaxChars = -1, lastCursorArg = -1;
        String version = "v1", nextUrl = "http://127.0.0.1/api/save", nextType = "XHR", nextBody = "{\"ok\":true,\"id\":\"B123\"}";
        int nextStatus = 200;
        long seq = 100L;
        final List<JsonObject> simEvents = new ArrayList<JsonObject>();
        final Map<String, String> bodies = new HashMap<String, String>();
        final List<String> emittedIds = new ArrayList<String>();

        TruthSession() { super(null, new CdpClient(100, 100)); }

        @Override public BrowserSite currentSite() { return null; }

        private void emitResponse(int status, String type, String url, String body) {
            String rid = "req-" + (++seq);
            long eventSeq = seq;
            JsonObject r = new JsonObject();
            r.addProperty("url", url); r.addProperty("status", status); r.addProperty("statusText", status == 200 ? "OK" : "Internal Server Error");
            JsonObject p = new JsonObject();
            p.addProperty("requestId", rid); p.add("response", r); p.addProperty("type", type);
            JsonObject ev = new JsonObject();
            ev.addProperty("method", "Network.responseReceived");
            ev.addProperty("__minionSequence", eventSeq);
            ev.add("params", p);
            simEvents.add(ev);
            bodies.put(rid, body);
            emittedIds.add(rid);
        }

        @Override synchronized String inspect(String expression) throws IOException {
            if (expression.contains("e.click();") || expression.contains("pd.set")) {
                actions++;
                if (failAction) throw new IOException("CDP命令超时，服务端可能已执行");
                clicked = true;
                if (alsoEmitImageOnAction) emitResponse(200, "Image", "http://127.0.0.1/pixel.png", "");
                emitResponse(nextStatus, nextType, nextUrl, nextBody);
                if (extraResponseOnAction) emitResponse(nextStatus, nextType, nextUrl, nextBody);
                return "{\"executed\":true}";
            }
            probes++;
            boolean done = expression.contains("deepQueryAll(d,\"#done\")");
            boolean visible = !neverVisible && (done ? clicked && !noReceipt : probes > 0);
            JsonObject o = new JsonObject();
            o.addProperty("pageVersion", version); o.addProperty("visible", visible); o.addProperty("interactive", visible);
            o.addProperty("disabled", false); o.addProperty("matches", visible ? 1 : 0); o.addProperty("authRequired", false);
            o.addProperty("text", done ? "saved" : "anchor"); o.addProperty("url", "http://127.0.0.1/site");
            return o.toString();
        }

        @Override public long truthEventCursor() { return seq; }

        @Override public List<JsonObject> truthEventsSince(long cursor) {
            lastCursorArg = (int) cursor;
            List<JsonObject> out = new ArrayList<JsonObject>();
            for (JsonObject e : simEvents) {
                if (e.get("__minionSequence").getAsLong() > cursor) out.add(e.deepCopy());
            }
            return out;
        }

        @Override public String responseBody(String requestId, int maxChars) throws IOException {
            responseBodyCalls++;
            lastMaxChars = maxChars;
            if (bodyThrows) throw new IOException("simulated Chrome74 Network.getResponseBody unsupported");
            String body = bodies.containsKey(requestId) ? bodies.get(requestId) : "";
            boolean truncated = body.length() > maxChars;
            String shown = truncated ? body.substring(0, maxChars) : body;
            JsonObject o = new JsonObject();
            o.addProperty("requestId", requestId); o.addProperty("body", shown);
            o.addProperty("truncated", truncated); o.addProperty("base64Encoded", false);
            return o.toString();
        }
    }

    private static BrowserConfig cfg(boolean enabled, boolean strict) {
        BrowserConfig c = new BrowserConfig();
        c.truthReceiptEnabled = enabled;
        c.truthReceiptStrict = strict;
        c.truthReceiptMaxBodyChars = 4096;
        c.receiptTimeoutPause = false;
        return c;
    }

    private static BrowserActionTool tool(TruthSession s, BrowserConfig c) {
        s.adoptConfig(c);
        BrowserActionTool t = new BrowserActionTool(s);
        t.setClosedLoopConfig(c);
        return t;
    }

    private static JsonObject clickArgs() {
        return args("{action:'click',selector:'#submit',expectedVersion:'v1',receiptSelector:'#done',receiptText:'saved',timeoutMs:200,truthUrlContains:'/api/save'}");
    }

    private static JsonObject truth(ToolResult r) {
        assertNotNull("结果不应为 null", r);
        assertNotNull(r.output);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue("返回 JSON 必须包含 businessTruth 子对象（实际输出：" + r.output + "）", o.has("businessTruth") && o.get("businessTruth").isJsonObject());
        return o.getAsJsonObject("businessTruth");
    }

    @Test public void defaultOffProducesBaselineWithoutTruthFieldOrBodyReads() {
        TruthSession s = new TruthSession();
        JsonObject a = clickArgs();
        a.addProperty("truthSuccessText", "B123"); a.addProperty("truthFailText", "FAIL");
        ToolResult r = tool(s, cfg(false, false)).execute(a);
        assertTrue(r.output, r.ok);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertFalse(o.has("businessTruth")); assertFalse(o.has("truthReceipt"));
        assertEquals(0, s.responseBodyCalls); assertEquals(1, s.actions);
        assertEquals("ready", s.automationState().get("status").getAsString());
    }

    @Test public void defaultOffRemainsCleanWhenClosedLoopDiagnosticsOff() {
        TruthSession s = new TruthSession();
        BrowserConfig c = cfg(false, false); c.closedLoopDiagnostics = false;
        ToolResult r = tool(s, c).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertFalse(o.has("businessTruth")); assertFalse(o.has("truthReceipt"));
        assertEquals(0, s.responseBodyCalls);
    }

    @Test public void http200WithoutSuccessMarkerIsBusinessConfirmed() {
        TruthSession s = new TruthSession();
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", bt.get("truthStatus").getAsString());
        assertEquals(200, bt.get("httpStatus").getAsInt());
        assertEquals("ok", bt.get("serverState").getAsString());
        assertTrue(bt.get("actionId").getAsString().length() >= 20);
        assertTrue(bt.get("capturedAt").isJsonPrimitive() && bt.get("capturedAt").getAsLong() > 0L);
        assertEquals("", bt.get("degradeReason").getAsString());
        assertTrue(bt.has("targetId"));
    }

    @Test public void http200WithMatchingSuccessTextIsBusinessConfirmed() {
        TruthSession s = new TruthSession();
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", bt.get("truthStatus").getAsString());
        assertEquals(1, s.responseBodyCalls);
        assertTrue(s.lastMaxChars > 0 && s.lastMaxChars <= 16000);
    }

    @Test public void http500IsBusinessUnconfirmedHttpError() {
        TruthSession s = new TruthSession(); s.nextStatus = 500;
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("businessUnconfirmed", bt.get("truthStatus").getAsString());
        assertEquals(500, bt.get("httpStatus").getAsInt());
        assertEquals("http_error", bt.get("serverState").getAsString());
        assertEquals("ready", s.automationState().get("status").getAsString());
    }

    @Test public void failTextMatchOn200IsBusinessUnconfirmedBizRejected() {
        TruthSession s = new TruthSession(); s.nextBody = "{\"ok\":false,\"msg\":\"BIZ_FAIL\"}";
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "BIZ_FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("businessUnconfirmed", bt.get("truthStatus").getAsString());
        assertEquals("biz_rejected", bt.get("serverState").getAsString());
    }

    @Test public void missingSuccessMarkerOn200IsBusinessUnconfirmedWithReason() {
        TruthSession s = new TruthSession();
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "NOT_IN_BODY");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("businessUnconfirmed", bt.get("truthStatus").getAsString());
        assertEquals("no_success_marker", bt.get("degradeReason").getAsString());
    }

    @Test public void noMatchingResponseIsUnknownWithReasonNotUiOnly() {
        TruthSession s = new TruthSession();
        JsonObject a = clickArgs(); a.addProperty("truthUrlContains", "/nonexistent-api");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("unknown", bt.get("truthStatus").getAsString());
        assertEquals("no_matching_response", bt.get("degradeReason").getAsString());
    }

    @Test public void multipleCandidateResponsesAreAmbiguousUnknown() {
        TruthSession s = new TruthSession(); s.extraResponseOnAction = true;
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("unknown", bt.get("truthStatus").getAsString());
        assertEquals("ambiguous_response", bt.get("degradeReason").getAsString());
    }

    @Test public void staticImageResponseDoesNotCauseAmbiguity() {
        TruthSession s = new TruthSession(); s.alsoEmitImageOnAction = true;
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", bt.get("truthStatus").getAsString());
    }

    @Test public void cursorCapturedBeforeDispatchIgnoresPreExisting500() {
        TruthSession s = new TruthSession();
        // 动作前 30 秒的一条同 URL 历史 500，序号 50 < 当前游标 100
        JsonObject old = args("{method:'Network.responseReceived',__minionSequence:50,params:{requestId:'old-req',type:'XHR',response:{url:'http://127.0.0.1/api/save',status:500}}}");
        s.simEvents.add(old);
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertEquals(100, s.lastCursorArg);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", bt.get("truthStatus").getAsString());
        assertEquals("req-" + 101, bt.get("requestId").getAsString());
    }

    @Test public void sequentialActionsGetFreshCursorAndFreshActionIds() {
        TruthSession s = new TruthSession();
        BrowserActionTool t = tool(s, cfg(true, false));
        ToolResult r1 = t.execute(clickArgs());
        String aid1 = truth(r1).get("actionId").getAsString();
        s.nextStatus = 500; s.nextBody = "server failed";
        s.clicked = false;
        ToolResult r2 = t.execute(clickArgs());
        JsonObject bt2 = truth(r2);
        assertEquals("businessUnconfirmed", bt2.get("truthStatus").getAsString());
        assertEquals(500, bt2.get("httpStatus").getAsInt());
        assertTrue(bt2.get("actionId").getAsString().length() >= 20);
        assertNotEquals(aid1, bt2.get("actionId").getAsString());
    }

    @Test public void responseBodyFailureDegradesGracefullyWithoutFailingAction() {
        TruthSession s = new TruthSession(); s.bodyThrows = true;
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue("正文读取异常不应弄挂已完成的动作: " + r.output, r.ok);
        JsonObject bt = truth(r);
        assertNotEquals("businessConfirmed", bt.get("truthStatus").getAsString());
        assertFalse(bt.get("degradeReason").getAsString().isEmpty());
        assertEquals("ready", s.automationState().get("status").getAsString());
    }

    @Test public void truthReceiptWorksWhenClosedLoopDiagnosticsOff() {
        TruthSession s = new TruthSession();
        BrowserConfig c = cfg(true, false); c.closedLoopDiagnostics = false;
        ToolResult r = tool(s, c).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", bt.get("truthStatus").getAsString());
    }

    @Test public void strictModePausesOnUnconfirmedAndHumanResumeUnlocks() {
        TruthSession s = new TruthSession(); s.nextStatus = 500;
        BrowserActionTool t = tool(s, cfg(true, true));
        ToolResult first = t.execute(clickArgs());
        assertEquals("businessUnconfirmed", truth(first).get("truthStatus").getAsString());
        assertEquals("waiting_user", s.automationState().get("status").getAsString());
        ToolResult second = t.execute(clickArgs());
        assertFalse(second.ok);
        assertEquals(1, s.actions);
        String token = s.automationState().get("resumeToken").getAsString();
        JsonObject resume = args("{action:'resume',selector:'#loggedIn',userConfirmed:true,resolution:'applied'}");
        resume.addProperty("resumeToken", token);
        ToolResult resumed = t.execute(resume);
        assertTrue(resumed.output, resumed.ok);
        assertEquals("ready", s.automationState().get("status").getAsString());
        s.nextStatus = 200;
        ToolResult third = t.execute(clickArgs());
        assertTrue(third.output, third.ok);
        assertEquals(2, s.actions);
        assertEquals("businessConfirmed", truth(third).get("truthStatus").getAsString());
    }

    @Test public void notExecutedActionNeverGetsBusinessConfirmedNorStrictPause() {
        TruthSession s = new TruthSession(); s.version = "v2";
        BrowserActionTool t = tool(s, cfg(true, true));
        ToolResult r = t.execute(clickArgs());
        assertEquals(0, s.actions);
        if (r.output != null && JsonParser.parseString(r.output).isJsonObject()) {
            JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
            if (o.has("businessTruth")) {
                assertNotEquals("businessConfirmed", o.getAsJsonObject("businessTruth").get("truthStatus").getAsString());
            }
        }
        assertEquals(0, s.responseBodyCalls);
        assertEquals("ready", s.automationState().get("status").getAsString());
    }
}
