package com.minion.core.tools.browser;
import com.google.gson.JsonObject;

/** 一次写动作的业务回执：按这次动作发出之后服务端的响应判出来的结果，挂在工具结果的 businessTruth 下（{@code toJson()} 的键名是给模型和调用方看的，不要改） */
public final class BusinessTruthReceipt {
    public enum Status { businessConfirmed, businessUnconfirmed, unknown, uiOnly }
    public final boolean confirmed;
    public final Status truthStatus;
    public final String actionId, targetId, action, requestId, businessId, serverState, degradeReason;
    public final long capturedAt;
    public final int httpStatus;
    public BusinessTruthReceipt(boolean c, Status s, String aid, String tid, String a, String rid, String bid, int hs, String state, String reason, long at) {
        confirmed = c;
        truthStatus = s == null ? Status.unknown : s;
        actionId = aid;
        targetId = tid;
        action = a == null ? "" : a;
        requestId = rid == null ? "" : rid;
        businessId = bid == null ? "" : bid;
        httpStatus = hs;
        serverState = state == null ? "" : state;
        degradeReason = reason == null ? "" : reason;
        capturedAt = at;
    }
    public boolean isSuccess() { return confirmed && truthStatus == Status.businessConfirmed; }
    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("truthStatus", truthStatus.name());
        o.addProperty("actionId", actionId);
        o.addProperty("targetId", targetId);
        o.addProperty("action", action);
        o.addProperty("requestId", requestId);
        o.addProperty("businessId", businessId);
        o.addProperty("httpStatus", httpStatus);
        o.addProperty("serverState", serverState);
        o.addProperty("degradeReason", degradeReason);
        o.addProperty("capturedAt", capturedAt);
        return o;
    }
}
