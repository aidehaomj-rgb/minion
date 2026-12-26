package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * P0 统一总审返工第一批（27 号报告 P1-1 / P1-2 / P2-3 / P2-5）的回归：全部经 {@code new BrowserActionTool(session).execute(...)} 生产入口。
 * 假会话照锁定的 BusinessTruthAcceptanceTest 里的 TruthSession 另写一份，多几个旋钮：正文标志（二进制 / 省略 / 截断）、事件缺口、
 * 取点之前的插队（站点锁排队、危险点击探测、重观察探测）。锁定的测试类不动。
 */
public class BusinessTruthReviewFixTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static JsonObject args(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    private static String str(JsonObject o, String k) { return o.get(k).getAsString(); }

    private static String pad(int n) { StringBuilder b = new StringBuilder(); for (int i = 0; i < n; i++) b.append('x'); return b.toString(); }

    /** 超过 4096 上限的长正文：成功标记 id 在前段，tail 落在截断点之后 */
    private static String longBody(String tail) { return "{\"code\":0,\"id\":\"B123\",\"pad\":\"" + pad(4300) + tail + "\"}"; }

    private static final class ReviewSession extends BrowserSession {
        boolean failAction, noReceipt, clicked, neverVisible, extraResponseOnAction, alsoEmitImageOnAction, alsoEmitPreflightOnAction, bodyThrows;
        /** responseBody 的返回标志 */
        boolean base64Body, omittedBody;
        /** truthEventGap 固定报缺口 */
        boolean gap;
        /** truthEventCursor 报负数（取不到有效游标） */
        boolean invalidCursor;
        /** 动作发出之前被别的事情插到前面：序号推到这个值，同时来一条同 URL 的后台轮询响应 */
        long lockBump, selectorProbeBump, refProbeBump;
        /** 第几次探测时来一条后台轮询响应（0 = 从不） */
        int pollAtProbe;
        /** observationEpoch 的替身（null = 真实值） */
        Long epochOverride;
        int actions, axActions, uploads, probes, responseBodyCalls, cursorReads, lastMaxChars = -1;
        long lastCursorArg = -1L, cursorReadAt = -1L;
        String version = "v1", nextUrl = "http://127.0.0.1/api/save", nextType = "XHR", nextBody = "{\"ok\":true,\"id\":\"B123\"}";
        int nextStatus = 200;
        long seq = 100L;
        final List<JsonObject> simEvents = new ArrayList<JsonObject>();
        final Map<String, String> bodies = new HashMap<String, String>();

        ReviewSession() { super(null, new CdpClient(100, 100)); }

        @Override public BrowserSite currentSite() { return null; }

        @Override public long observationEpoch() { return epochOverride == null ? super.observationEpoch() : epochOverride.longValue(); }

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
        }

        private void pollBefore(long to) {
            seq = to - 1;
            emitResponse(200, "XHR", "http://127.0.0.1/api/save?poll=1", "{\"count\":0}");
        }

        private void onDispatch() {
            if (alsoEmitImageOnAction) emitResponse(200, "Image", "http://127.0.0.1/pixel.png", "");
            if (alsoEmitPreflightOnAction) emitResponse(200, "Preflight", nextUrl, "");
            emitResponse(nextStatus, nextType, nextUrl, nextBody);
            if (extraResponseOnAction) emitResponse(nextStatus, nextType, nextUrl, nextBody);
        }

        @Override synchronized String inspect(String expression) throws IOException {
            if (expression.contains("e.click();") || expression.contains("pd.set")) {
                actions++;
                if (failAction) throw new IOException("CDP命令超时，服务端可能已执行");
                clicked = true;
                onDispatch();
                return "{\"executed\":true}";
            }
            probes++;
            if (probes == pollAtProbe) emitResponse(200, "XHR", "http://127.0.0.1/api/save?poll=1", "{\"count\":0}");
            boolean done = expression.contains("deepQueryAll(d,\"#done\")");
            boolean visible = !neverVisible && (done ? clicked && !noReceipt : probes > 0);
            JsonObject o = new JsonObject();
            o.addProperty("pageVersion", version); o.addProperty("visible", visible); o.addProperty("interactive", visible);
            o.addProperty("disabled", false); o.addProperty("matches", visible ? 1 : 0); o.addProperty("authRequired", false);
            o.addProperty("text", done ? "saved" : "anchor"); o.addProperty("url", "http://127.0.0.1/site");
            return o.toString();
        }

        /** 引用路径的动作（click / type / 表单动作 / upload）都从这里发出 */
        @Override public JsonObject accessibilityAction(String action, JsonObject a) throws IOException {
            if ("upload".equals(action)) uploads++; else axActions++;
            if (failAction) throw new IOException("CDP命令超时，服务端可能已执行");
            clicked = true;
            onDispatch();
            JsonObject o = new JsonObject(); o.addProperty("executed", true);
            return o;
        }

        @Override String uploadUnchecked(String selector, String frame, List<String> files) throws IOException {
            uploads++;
            onDispatch();
            return "selected";
        }

        // 取点之前的三个位置：站点锁排队、选择器路径的危险点击探测、引用路径的危险点击探测
        @Override public <T> T onSiteLock(final TabCall<T> call) throws IOException {
            if (lockBump > 0) pollBefore(lockBump);
            return super.onSiteLock(call);
        }
        @Override JsonObject dangerProbeSelector(String selector, String frame) throws IOException {
            if (selectorProbeBump > 0) pollBefore(selectorProbeBump);
            return super.dangerProbeSelector(selector, frame);
        }
        @Override JsonObject dangerProbeRef(String ref) throws IOException {
            if (refProbeBump > 0) pollBefore(refProbeBump);
            return super.dangerProbeRef(ref);
        }

        @Override public long truthEventCursor() {
            cursorReads++;
            cursorReadAt = invalidCursor ? -1L : seq;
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

        @Override public boolean truthEventGap(long cursor) { return gap || super.truthEventGap(cursor); }

        @Override public String responseBody(String requestId, int maxChars) throws IOException {
            responseBodyCalls++;
            lastMaxChars = maxChars;
            if (bodyThrows) throw new IOException("simulated Chrome74 Network.getResponseBody unsupported");
            JsonObject o = new JsonObject();
            o.addProperty("requestId", requestId);
            if (base64Body) {
                o.addProperty("base64Encoded", true); o.addProperty("bodyOmitted", true); o.addProperty("reason", "base64 二进制正文不回显");
                return o.toString();
            }
            if (omittedBody) { o.addProperty("bodyOmitted", true); return o.toString(); }
            String body = bodies.containsKey(requestId) ? bodies.get(requestId) : "";
            boolean truncated = body.length() > maxChars;
            o.addProperty("body", truncated ? body.substring(0, maxChars) : body);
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

    private static BrowserActionTool tool(ReviewSession s, BrowserConfig c) {
        s.adoptConfig(c);
        BrowserActionTool t = new BrowserActionTool(s);
        t.setClosedLoopConfig(c);
        return t;
    }

    /** 上传要先核对文件在工作区里：给它一个临时工作区 */
    private BrowserActionTool uploadTool(ReviewSession s, BrowserConfig c) throws IOException {
        Path root = tmp.newFolder("ws").toPath();
        Files.write(root.resolve("a.txt"), "x".getBytes(StandardCharsets.UTF_8));
        s.adoptConfig(c);
        BrowserActionTool t = new BrowserActionTool(s, new Workspace(root.toString()));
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

    /** 结果里挂的那份回执，按同样的输入再经核验器算出对象（JSON 里不带 confirmed / isSuccess()），并核对两份一致 */
    private static BusinessTruthReceipt asObject(ReviewSession s, JsonObject a, JsonObject attached) {
        BusinessTruthReceipt again = BusinessTruthReceiptVerifier.verify(s, a, s.truthEventsSince(s.lastCursorArg), 4096, s.lastCursorArg);
        JsonObject json = again.toJson(), got = attached.deepCopy();
        // actionId 没传就是每次现生成的，capturedAt 是现取的时间：两份只在这两处不同
        json.remove("capturedAt"); got.remove("capturedAt");
        json.remove("actionId"); got.remove("actionId");
        assertEquals(got, json);
        return again;
    }

    private static void assertReady(ReviewSession s) { assertEquals("ready", s.automationState().get("status").getAsString()); }

    // ===== P1-1 正文没完整读到时不许判成功 =====

    /** 二进制正文被省略 + 只传 truthFailText + HTTP 200：没读到正文，不能靠「前段不含失败字样」确认 */
    @Test public void base64BodyWithOnlyFailTextIsUnknownNotConfirmed() {
        ReviewSession s = new ReviewSession(); s.base64Body = true;
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue("正文读不全不应弄挂已完成的动作: " + r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("body_omitted_or_truncated", str(bt, "degradeReason"));
        assertEquals("unverified", str(bt, "serverState"));
        assertEquals(200, bt.get("httpStatus").getAsInt());
        assertEquals(1, s.responseBodyCalls);
        BusinessTruthReceipt o = asObject(s, a, bt);
        assertFalse(o.confirmed);
        assertFalse(o.isSuccess());
        assertReady(s);
    }

    @Test public void omittedBodyWithOnlyFailTextIsUnknownNotConfirmed() {
        ReviewSession s = new ReviewSession(); s.omittedBody = true;
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("body_omitted_or_truncated", str(bt, "degradeReason"));
        assertEquals("unverified", str(bt, "serverState"));
        BusinessTruthReceipt o = asObject(s, a, bt);
        assertFalse(o.confirmed);
        assertFalse(o.isSuccess());
    }

    /** 正文被截断、成功标记出现在前段：后段没看到，不能判成功 */
    @Test public void truncatedBodyWithSuccessTextInPrefixIsUnknown() {
        ReviewSession s = new ReviewSession(); s.nextBody = longBody("");
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("body_omitted_or_truncated", str(bt, "degradeReason"));
        assertEquals("unverified", str(bt, "serverState"));
        BusinessTruthReceipt o = asObject(s, a, bt);
        assertFalse(o.confirmed);
        assertFalse(o.isSuccess());
    }

    /** 正文被截断、只传 truthFailText、失败字样在截断点之后：前段看不到它，不能靠排除判成功 */
    @Test public void truncatedBodyWithOnlyFailTextIsUnknown() {
        ReviewSession s = new ReviewSession(); s.nextBody = longBody("BIZ_FAIL");
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "BIZ_FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("body_omitted_or_truncated", str(bt, "degradeReason"));
        assertEquals("unverified", str(bt, "serverState"));
        BusinessTruthReceipt o = asObject(s, a, bt);
        assertFalse(o.confirmed);
        assertFalse(o.isSuccess());
    }

    /** 正文被截断、可读的那一段已经命中 truthFailText：确凿的否定 */
    @Test public void truncatedBodyAlreadyHittingFailTextIsBizRejected() {
        ReviewSession s = new ReviewSession(); s.nextBody = "BIZ_FAIL" + pad(5000);
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "BIZ_FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("businessUnconfirmed", str(bt, "truthStatus"));
        assertEquals("biz_rejected", str(bt, "serverState"));
        assertEquals("body_omitted_or_truncated", str(bt, "degradeReason"));
        assertEquals(200, bt.get("httpStatus").getAsInt());
        BusinessTruthReceipt o = asObject(s, a, bt);
        assertFalse(o.confirmed);
        assertFalse(o.isSuccess());
    }

    /** 正文被截断而 HTTP 是 4xx / 5xx：照旧是确凿的否定，原因里写明正文没读全 */
    @Test public void truncatedBodyOnHttp500KeepsHttpErrorWithReason() {
        ReviewSession s = new ReviewSession(); s.nextStatus = 500; s.nextBody = longBody("");
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("businessUnconfirmed", str(bt, "truthStatus"));
        assertEquals("http_error", str(bt, "serverState"));
        assertEquals("body_omitted_or_truncated", str(bt, "degradeReason"));
        assertEquals(500, bt.get("httpStatus").getAsInt());
        assertFalse(asObject(s, a, bt).isSuccess());
    }

    /** 对照组：正文完整、只传 truthFailText、不含失败字样、HTTP 200，照旧确认 */
    @Test public void completeBodyWithOnlyFailTextIsBusinessConfirmed() {
        ReviewSession s = new ReviewSession();
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("ok", str(bt, "serverState"));
        assertEquals("", str(bt, "degradeReason"));
        assertEquals(1, s.responseBodyCalls);
        assertTrue(asObject(s, a, bt).isSuccess());
    }
    // ===== END P1-1 =====

    // ===== P1-2 游标在动作发出前一刻取、查环形缓冲的缺口、排除 Preflight =====

    /** 站点锁排队时页面自己轮询了一次（旧取点之后、新取点之前）：游标要排在站点锁之后，轮询响应不混进来 */
    @Test public void cursorTakenAfterSiteLockQueue() {
        ReviewSession s = new ReviewSession(); s.lockBump = 300L;
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(300L, s.lastCursorArg);
        assertEquals(300L, s.cursorReadAt);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-301", str(bt, "requestId"));
        assertReady(s);
    }

    /** 选择器路径的危险点击探测（确认卡在它后面）时来了轮询：游标排在确认之前发生的响应之后 */
    @Test public void cursorTakenAfterDangerousClickProbe() {
        ReviewSession s = new ReviewSession(); s.selectorProbeBump = 300L;
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(300L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-301", str(bt, "requestId"));
    }

    /** 引用路径的 click：取点在危险点击探测之后、accessibilityAction 之前 */
    @Test public void cursorTakenAfterDangerProbeOnRefPath() {
        ReviewSession s = new ReviewSession(); s.refProbeBump = 300L;
        BrowserConfig c = cfg(true, false); c.closedLoopDiagnostics = false;
        ToolResult r = tool(s, c).execute(args("{action:'click',ref:'@e5',truthUrlContains:'/api/save'}"));
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(300L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-301", str(bt, "requestId"));
        assertEquals(1, s.axActions);
        assertEquals(0, s.actions);
    }

    @Test public void cursorCapturedOnRefFormAction() {
        ReviewSession s = new ReviewSession();
        BrowserConfig c = cfg(true, false); c.closedLoopDiagnostics = false;
        ToolResult r = tool(s, c).execute(args("{action:'clear',ref:'@e9',truthUrlContains:'/api/save'}"));
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(100L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-101", str(bt, "requestId"));
        assertEquals(1, s.axActions);
    }

    @Test public void cursorCapturedOnSelectorFormAction() {
        ReviewSession s = new ReviewSession();
        BrowserConfig c = cfg(true, false); c.closedLoopDiagnostics = false;
        ToolResult r = tool(s, c).execute(args("{action:'clear',selector:'#note',truthUrlContains:'/api/save',timeoutMs:200}"));
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(100L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals(1, s.actions);
    }

    /** upload（选择器路径）开着业务回执时也取游标：漏了会是 cursor_not_captured */
    @Test public void cursorCapturedOnUploadViaSelector() throws IOException {
        ReviewSession s = new ReviewSession();
        ToolResult r = uploadTool(s, cfg(true, false)).execute(args("{action:'upload',selector:'#file',path:'a.txt',truthUrlContains:'/api/save'}"));
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(100L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-101", str(bt, "requestId"));
        assertEquals(1, s.uploads);
        assertReady(s);
    }

    /** upload（引用路径） */
    @Test public void cursorCapturedOnUploadViaRef() throws IOException {
        ReviewSession s = new ReviewSession();
        ToolResult r = uploadTool(s, cfg(true, false)).execute(args("{action:'upload',ref:'@e7',path:'a.txt',truthUrlContains:'/api/save'}"));
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals(100L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals(1, s.uploads);
        assertEquals(0, s.axActions);
    }

    /** 重观察换绑之后重新发出的那一次：用的是它自己发出前一刻的游标（重观察探测时的轮询不算） */
    @Test public void reobservedActionUsesCursorTakenBeforeRedispatch() {
        ReviewSession s = new ReviewSession(); s.epochOverride = 7L; s.pollAtProbe = 1;
        JsonObject a = clickArgs(); a.addProperty("expectedObservationEpoch", 999); a.addProperty("reobserve", true);
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        assertTrue(r.output, r.ok);
        assertTrue(s.probes >= 1);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertTrue(r.output, o.get("reobserved").getAsBoolean());
        JsonObject bt = truth(r);
        assertEquals(101L, s.lastCursorArg);
        assertEquals(1, s.cursorReads);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-102", str(bt, "requestId"));
        assertEquals(1, s.actions);
    }

    /** 游标之后环形缓冲淘汰过事件：留下的不完整，一律 unknown，不读正文 */
    @Test public void eventBufferGapIsUnknownNeverConfirmed() {
        ReviewSession s = new ReviewSession(); s.gap = true;
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertTrue("缺口只影响回执，不影响已完成的动作: " + r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("event_buffer_overflow", str(bt, "degradeReason"));
        assertEquals(0, bt.get("httpStatus").getAsInt());
        assertEquals(0, s.responseBodyCalls);
        BusinessTruthReceipt o = asObject(s, clickArgs(), bt);
        assertFalse(o.confirmed);
        assertFalse(o.isSuccess());
        assertReady(s);
    }

    /** 真实实现：500 条上限的环形缓冲，第 501 条进来时最旧的一条被挤掉 */
    @Test public void truthEventGapFollowsRealRingBuffer() {
        CdpClient client = new CdpClient(100, 100);
        BrowserSession s = new BrowserSession(null, client) {
            @Override public BrowserSite currentSite() { return null; }
        };
        assertFalse("空连接上没有缺口", s.truthEventGap(100));
        for (int i = 1; i <= 501; i++)
            client.onMessage(null, "{\"method\":\"Network.responseReceived\",\"params\":{\"requestId\":\"r" + i + "\"}}");
        assertTrue("第 1 条已经被挤掉：从 0 起看有缺口", s.truthEventGap(0));
        assertFalse("第 2 条还在：从 1 起看没有缺口", s.truthEventGap(1));
        assertFalse(s.truthEventGap(501));
    }

    /** 额外一条 type=Preflight 的响应：不是业务候选，只有 1 个候选，正文只读 1 次 */
    @Test public void preflightResponseIsNotACandidate() {
        ReviewSession s = new ReviewSession(); s.alsoEmitPreflightOnAction = true;
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("req-102", str(bt, "requestId"));
        assertEquals(1, s.responseBodyCalls);
    }

    /** 保险：动作发出去了、游标却没取到（负数）：不拿 0 去读整个缓冲，按 unknown 报 */
    @Test public void negativeCursorIsUnknownWithoutReadingBuffer() {
        ReviewSession s = new ReviewSession(); s.invalidCursor = true;
        ToolResult r = tool(s, cfg(true, false)).execute(clickArgs());
        assertTrue(r.output, r.ok);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("cursor_not_captured", str(bt, "degradeReason"));
        assertEquals(0, bt.get("httpStatus").getAsInt());
        assertEquals(-1L, s.lastCursorArg);
        assertEquals(0, s.responseBodyCalls);
    }

    /** 业务回执关着时不为游标碰会话 */
    @Test public void truthOffNeverReadsCursor() {
        ReviewSession s = new ReviewSession();
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(false, false)).execute(a);
        assertTrue(r.output, r.ok);
        assertFalse(JsonParser.parseString(r.output).getAsJsonObject().has("businessTruth"));
        assertEquals(0, s.cursorReads);
        assertEquals(-1L, s.lastCursorArg);
        assertEquals(0, s.responseBodyCalls);
        assertEquals(1, s.actions);
    }
    // ===== END P1-2 =====

    // ===== P2-3 两遍式判定：候选数不是 1 时不读正文；serverState 按优先级 =====

    @Test public void ambiguousCandidatesNeverReadBody() {
        ReviewSession s = new ReviewSession(); s.extraResponseOnAction = true;
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("ambiguous_response", str(bt, "degradeReason"));
        assertEquals("", str(bt, "serverState"));
        assertEquals(0, s.responseBodyCalls);
    }

    @Test public void noCandidateNeverReadsBody() {
        ReviewSession s = new ReviewSession();
        JsonObject a = clickArgs(); a.addProperty("truthUrlContains", "/nonexistent-api"); a.addProperty("truthSuccessText", "B123");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("unknown", str(bt, "truthStatus"));
        assertEquals("no_matching_response", str(bt, "degradeReason"));
        assertEquals("", str(bt, "serverState"));
        assertEquals(0, s.responseBodyCalls);
    }

    @Test public void singleCandidateReadsBodyOnce() {
        ReviewSession s = new ReviewSession();
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "B123"); a.addProperty("truthFailText", "FAIL");
        ToolResult r = tool(s, cfg(true, false)).execute(a);
        JsonObject bt = truth(r);
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("ok", str(bt, "serverState"));
        assertEquals(1, s.responseBodyCalls);
    }

    @Test public void serverStateIsOkWhenConfirmed() {
        ReviewSession s = new ReviewSession(); s.nextStatus = 204;
        JsonObject bt = truth(tool(s, cfg(true, false)).execute(clickArgs()));
        assertEquals("businessConfirmed", str(bt, "truthStatus"));
        assertEquals("ok", str(bt, "serverState"));
    }

    @Test public void serverStateIsHttpErrorOn500() {
        ReviewSession s = new ReviewSession(); s.nextStatus = 500;
        JsonObject bt = truth(tool(s, cfg(true, false)).execute(clickArgs()));
        assertEquals("http_error", str(bt, "serverState"));
    }

    @Test public void serverStateIsBizRejectedWhenFailTextHits() {
        ReviewSession s = new ReviewSession(); s.nextBody = "{\"ok\":false,\"msg\":\"BIZ_FAIL\"}";
        JsonObject a = clickArgs(); a.addProperty("truthFailText", "BIZ_FAIL");
        JsonObject bt = truth(tool(s, cfg(true, false)).execute(a));
        assertEquals("biz_rejected", str(bt, "serverState"));
    }

    /** HTTP 200 但成功标记没命中：没有确认成功，不能写成 ok */
    @Test public void serverStateIsUnverifiedWhenSuccessMarkerMissing() {
        ReviewSession s = new ReviewSession();
        JsonObject a = clickArgs(); a.addProperty("truthSuccessText", "NOT_IN_BODY");
        JsonObject bt = truth(tool(s, cfg(true, false)).execute(a));
        assertEquals("businessUnconfirmed", str(bt, "truthStatus"));
        assertEquals("unverified", str(bt, "serverState"));
        assertEquals("no_success_marker", str(bt, "degradeReason"));
    }

    @Test public void serverStateIsHttpUnexpectedOn302() {
        ReviewSession s = new ReviewSession(); s.nextStatus = 302;
        JsonObject bt = truth(tool(s, cfg(true, false)).execute(clickArgs()));
        assertEquals("businessUnconfirmed", str(bt, "truthStatus"));
        assertEquals("http_unexpected", str(bt, "serverState"));
    }
    // ===== END P2-3 =====

    // ===== P2-5 closedLoopDiagnostics=false 时不重观察 =====

    /** 只开业务回执、关着闭环诊断、reobserve=true、绑定的是过期观察：不重观察，结果还是原来那条写前拒绝 */
    @Test public void noReobserveWhenClosedLoopDiagnosticsOff() {
        ReviewSession s = new ReviewSession(); s.version = "v2";
        BrowserConfig c = cfg(true, false); c.closedLoopDiagnostics = false;
        JsonObject a = clickArgs(); a.addProperty("reobserve", true);
        ToolResult r = tool(s, c).execute(a);
        assertFalse(r.output, r.ok);
        assertEquals(0, s.actions);
        JsonObject o = JsonParser.parseString(r.output).getAsJsonObject();
        assertEquals("not_executed", str(o, "status"));
        assertFalse(o.has("businessTruth"));
        assertEquals(0, s.responseBodyCalls);
        assertReady(s);
    }

    /** 同一组配置下发一个正常会执行的动作：照常出 businessTruth */
    @Test public void truthReceiptStillAttachedWithReobserveWhenClosedLoopDiagnosticsOff() {
        ReviewSession s = new ReviewSession();
        BrowserConfig c = cfg(true, false); c.closedLoopDiagnostics = false;
        JsonObject a = clickArgs(); a.addProperty("reobserve", true);
        ToolResult r = tool(s, c).execute(a);
        assertTrue(r.output, r.ok);
        assertEquals(1, s.actions);
        assertEquals("businessConfirmed", str(truth(r), "truthStatus"));
    }
    // ===== END P2-5 =====
}
