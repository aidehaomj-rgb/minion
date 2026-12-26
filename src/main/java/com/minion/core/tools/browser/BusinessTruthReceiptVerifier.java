package com.minion.core.tools.browser;
import com.google.gson.*;
import java.util.*;

/** 业务回执的判定（BrowserActionTool 的收尾阶段调用）：只看这次动作发出之后、本页签上的 Network.responseReceived 事件 */
public final class BusinessTruthReceiptVerifier {
    /** 不算业务响应的类型：静态资源，和 CORS 预检 */
    private static final List<String> SKIP_TYPES = Arrays.asList("Image", "Stylesheet", "Font", "Media", "Script", "Preflight");

    private BusinessTruthReceiptVerifier() {
    }

    /** {@code ev} 是游标之后的事件；cursor 大于 0 时再按事件序号筛一遍，只留序号大于 cursor 的；cursor 为负 = 没取到游标 */
    public static BusinessTruthReceipt verify(BrowserSession s, JsonObject a, List<JsonObject> ev, int maxBody, long cursor) {
        if (cursor > 0 && ev != null) {
            List<JsonObject> filtered = new ArrayList<JsonObject>();
            for (JsonObject x : ev)
                if (seq(x) > cursor) filtered.add(x);
            ev = filtered;
        }
        String act = text(a, "action"), aid = text(a, "actionId");
        if (aid.isEmpty()) aid = UUID.randomUUID().toString();
        String tid = text(a, "targetId");
        if (tid.isEmpty() && s != null) tid = s.currentTabId();
        String want = text(a, "truthSuccessText"), fail = text(a, "truthFailText"), contains = text(a, "truthUrlContains");
        // 没取到游标：不拿 0 去读整个缓冲
        if (cursor < 0)
            return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.unknown, aid, tid, act, "", "", 0, "", "cursor_not_captured", System.currentTimeMillis());
        // 游标之后环形缓冲淘汰过事件（整条调试连接共用、上限 500 条）：留下的事件不完整，不拿它判
        if (s != null && s.truthEventGap(cursor))
            return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.unknown, aid, tid, act, "", "", 0, "", "event_buffer_overflow", System.currentTimeMillis());
        int n = 0;
        BusinessTruthReceipt hit = null;
        for (JsonObject e : ev) {
            if (!"Network.responseReceived".equals(text(e, "method"))) continue;
            JsonObject p = obj(e, "params"), r = obj(p, "response");
            String type = text(p, "type"), url = text(r, "url"), id = text(p, "requestId");
            if (SKIP_TYPES.contains(type) || !contains.isEmpty() && !url.contains(contains))
                continue;
            n++;
            int code = integer(r, "status");
            // 模型要求核对正文时才读；bodyComplete = 正文确实完整读到（没被省略、也没被截断）
            boolean needBody = !want.isEmpty() || !fail.isEmpty();
            String body = "";
            boolean bodyComplete = false;
            try {
                if (s != null && needBody) {
                    JsonObject b = JsonParser.parseString(s.responseBody(id, Math.min(Math.max(1, maxBody), 16000))).getAsJsonObject();
                    if (!bool(b, "base64Encoded") && !bool(b, "bodyOmitted")) {
                        body = text(b, "body");
                        bodyComplete = !bool(b, "truncated");
                    }
                }
            } catch (Exception ex) {
                return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.uiOnly, aid, tid, act, id, "", code, "unsupported", ex.getMessage(), System.currentTimeMillis());
            }
            // 可读的那一段里命中了失败字样 = 确凿的否定（正文被截断时也认）
            boolean failHit = !fail.isEmpty() && body.contains(fail);
            boolean bad = code >= 400 || failHit;
            boolean ok2xx = code >= 200 && code < 300;
            // 要求核对正文而正文没完整读到的，不许判成功：没读到的后段里可能就有失败字样
            boolean good = ok2xx && (!needBody || bodyComplete && !failHit && (want.isEmpty() || body.contains(want)));
            // 不是确凿的否定、又因为正文没读全而确认不了：unknown
            BusinessTruthReceipt.Status st = bad ? BusinessTruthReceipt.Status.businessUnconfirmed : good ? BusinessTruthReceipt.Status.businessConfirmed
                    : needBody && !bodyComplete ? BusinessTruthReceipt.Status.unknown : BusinessTruthReceipt.Status.businessUnconfirmed;
            String reason = needBody && !bodyComplete ? "body_omitted_or_truncated" : !bad && !good && !want.isEmpty() ? "no_success_marker" : "";
            String state = code >= 400 ? "http_error" : failHit ? "biz_rejected" : good ? "ok" : ok2xx ? "unverified" : "http_unexpected";
            hit = new BusinessTruthReceipt(good, st, aid, tid, act, id, "", code, state, reason, System.currentTimeMillis());
        }
        if (n > 1)
            return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.unknown, aid, tid, act, "", "", 0, "", "ambiguous_response", System.currentTimeMillis());
        if (hit != null) return hit;
        return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.unknown, aid, tid, act, "", "", 0, "", "no_matching_response", System.currentTimeMillis());
    }

    private static long seq(JsonObject o) {
        try {
            return o.has("__minionSequence") ? o.get("__minionSequence").getAsLong() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static JsonObject obj(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonObject() ? o.getAsJsonObject(k) : new JsonObject();
    }

    private static String text(JsonObject o, String k) {
        try {
            return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static int integer(JsonObject o, String k) {
        try {
            return o.get(k).getAsInt();
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean bool(JsonObject o, String k) {
        try {
            return o.has(k) && o.get(k).getAsBoolean();
        } catch (Exception e) {
            return false;
        }
    }
}
