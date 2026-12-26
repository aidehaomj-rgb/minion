package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Locale;
/** Deterministic verifier over bounded CDP Network events. */
public final class BusinessTruthReceiptVerifier {
    private BusinessTruthReceiptVerifier() {}
    public static BusinessTruthReceipt verify(String action, JsonObject args, List<JsonObject> events) {
        String contains=text(args,"truthUrlContains"), success=text(args,"truthSuccessText"), fail=text(args,"truthFailText");
        boolean saw=false, failed=false; int code=0; String url="", id="", evidence="";
        if(events!=null) for(JsonObject e:events){
            String method=text(e,"method"); JsonObject p=e.has("params")&&e.get("params").isJsonObject()?e.getAsJsonObject("params"):e;
            if("Network.responseReceived".equals(method)||p.has("response")){ JsonObject r=p.has("response")&&p.get("response").isJsonObject()?p.getAsJsonObject("response"):p; url=text(r,"url"); code=integer(r,"status"); id=text(p,"requestId"); if(!contains.isEmpty()&&!url.contains(contains))continue; saw=true; if(code>=400)failed=true; }
            String body=text(p,"body"); if(!fail.isEmpty()&&body.contains(fail))failed=true; if(!success.isEmpty()&&body.contains(success)) evidence=success;
        }
        if(failed)return new BusinessTruthReceipt(BusinessTruthReceipt.Status.FAILED,action,url,evidence,id,code);
        if(!saw)return new BusinessTruthReceipt(BusinessTruthReceipt.Status.UI_ONLY,action,url,"no matching network response",id,code);
        if(!success.isEmpty()&&evidence.isEmpty())return new BusinessTruthReceipt(BusinessTruthReceipt.Status.AMBIGUOUS,action,url,"success text not observed",id,code);
        return new BusinessTruthReceipt(BusinessTruthReceipt.Status.VERIFIED,action,url,evidence,id,code);
    }
    private static String text(JsonObject o,String k){try{return o!=null&&o.has(k)&&o.get(k).isJsonPrimitive()?o.get(k).getAsString():"";}catch(RuntimeException e){return "";}}
    private static int integer(JsonObject o,String k){try{return o!=null&&o.has(k)?o.get(k).getAsInt():0;}catch(RuntimeException e){return 0;}}
}
