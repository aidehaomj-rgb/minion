package com.minion.core.tools.browser;
import com.google.gson.JsonObject;
/** Immutable business truth receipt. */
public final class BusinessTruthReceipt {
 public enum Status { businessConfirmed, businessUnconfirmed, unknown, uiOnly }
 public final boolean businessTruth; public final Status truthStatus; public final String actionId,targetId,action,requestId,businessId,serverState,degradeReason,capturedAt; public final int httpStatus;
 public BusinessTruthReceipt(boolean bt,Status st,String aid,String tid,String act,String rid,String bid,int hs,String ss,String dr,String at){businessTruth=bt;truthStatus=st==null?Status.unknown:st;actionId=aid==null?"":aid;targetId=tid==null?"":tid;action=act==null?"":act;requestId=rid==null?"":rid;businessId=bid==null?"":bid;httpStatus=hs;serverState=ss==null?"":ss;degradeReason=dr==null?"":dr;capturedAt=at==null?"":at;}
 public boolean isSuccess(){return businessTruth&&truthStatus==Status.businessConfirmed;}
 public JsonObject toJson(){JsonObject o=new JsonObject();o.addProperty("businessTruth",businessTruth);o.addProperty("truthStatus",truthStatus.name());o.addProperty("actionId",actionId);o.addProperty("targetId",targetId);o.addProperty("action",action);o.addProperty("requestId",requestId);o.addProperty("businessId",businessId);o.addProperty("httpStatus",httpStatus);o.addProperty("serverState",serverState);o.addProperty("degradeReason",degradeReason);o.addProperty("capturedAt",capturedAt);return o;}
}
