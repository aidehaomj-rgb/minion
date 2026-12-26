package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
/** Immutable business truth receipt for a browser write. */
public final class BusinessTruthReceipt {
    public enum Status { VERIFIED, FAILED, UNKNOWN, AMBIGUOUS, UI_ONLY }
    public final Status status;
    public final String action, url, evidence, requestId;
    public final int httpStatus;
    public BusinessTruthReceipt(Status status, String action, String url, String evidence, String requestId, int httpStatus) {
        this.status=status==null?Status.UNKNOWN:status; this.action=action==null?"":action; this.url=url==null?"":url;
        this.evidence=evidence==null?"":evidence; this.requestId=requestId==null?"":requestId; this.httpStatus=httpStatus;
    }
    public boolean isSuccess(){ return status==Status.VERIFIED; }
    public JsonObject toJson(){ JsonObject o=new JsonObject(); o.addProperty("status",status.name().toLowerCase()); o.addProperty("action",action); o.addProperty("url",url); o.addProperty("evidence",evidence); if(!requestId.isEmpty())o.addProperty("requestId",requestId); if(httpStatus>0)o.addProperty("httpStatus",httpStatus); return o; }
}
