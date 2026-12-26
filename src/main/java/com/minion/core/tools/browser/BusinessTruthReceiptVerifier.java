package com.minion.core.tools.browser;
import com.google.gson.*;
import java.util.*;

/** 业务回执的判定（BrowserActionTool 的收尾阶段调用）：只看这次动作发出之后、本页签上的 Network.responseReceived 事件 */
public final class BusinessTruthReceiptVerifier {
    private BusinessTruthReceiptVerifier() {
    }

    public static BusinessTruthReceipt verify(BrowserSession s, JsonObject a, List<JsonObject> ev, int maxBody) {
        return verify(s, a, ev, maxBody, 0);
    }

    /** {@code ev} 是游标之后的事件；cursor 大于 0 时再按事件序号筛一遍，只留序号大于 cursor 的 */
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
        int n = 0;
        BusinessTruthReceipt hit = null;
        for (JsonObject e : ev) {
            if (!"Network.responseReceived".equals(text(e, "method"))) continue;
            JsonObject p = obj(e, "params"), r = obj(p, "response");
            String type = text(p, "type"), url = text(r, "url"), id = text(p, "requestId");
            if (Arrays.asList("Image", "Stylesheet", "Font", "Media", "Script").contains(type) || !contains.isEmpty() && !url.contains(contains))
                continue;
            n++;
            int code = integer(r, "status");
            String body = "", reason = "";
            try {
                if (s != null && (want.length() > 0 || fail.length() > 0)) {
                    JsonObject b = JsonParser.parseString(s.responseBody(id, Math.min(Math.max(1, maxBody), 16000))).getAsJsonObject();
                    if (bool(b, "base64Encoded") || bool(b, "bodyOmitted")) reason = "body_omitted_or_truncated";
                    else {
                        body = text(b, "body");
                        if (bool(b, "truncated")) reason = "body_omitted_or_truncated";
                    }
                }
            } catch (Exception ex) {
                return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.uiOnly, aid, tid, act, id, "", code, "unsupported", ex.getMessage(), System.currentTimeMillis());
            }
            boolean failHit = !fail.isEmpty() && body.contains(fail);
            boolean bad = code >= 400 || failHit;
            boolean good = code >= 200 && code < 300 && (want.isEmpty() || body.contains(want));
            BusinessTruthReceipt.Status st = bad ? BusinessTruthReceipt.Status.businessUnconfirmed : good ? BusinessTruthReceipt.Status.businessConfirmed : BusinessTruthReceipt.Status.businessUnconfirmed;
            if (!bad && !good && !reason.isEmpty()) reason = "body_omitted_or_truncated";
            else if (!bad && !good && want.length() > 0) reason = "no_success_marker";
            String state = code >= 400 ? "http_error" : failHit ? "biz_rejected" : "ok";
            hit = new BusinessTruthReceipt(good, st, aid, tid, act, id, "", code, state, reason, System.currentTimeMillis());
        }
        if (n > 1)
            return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.unknown, aid, tid, act, "", "", 0, "", "ambiguous_response", System.currentTimeMillis());
        if (hit != null) return hit;
        return new BusinessTruthReceipt(false, BusinessTruthReceipt.Status.unknown, aid, tid, act, "", "", 0, "", "no_matching_response", System.currentTimeMillis());
    }

    public static BusinessTruthReceipt verify(String action, JsonObject a, List<JsonObject> ev) {
        if (a == null) a = new JsonObject();
        a.addProperty("action", action);
        return verify(null, a, ev, 4096);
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
