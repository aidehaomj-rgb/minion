package com.minion.core.tools.browser;
import com.google.gson.*; import org.junit.*; import java.util.*; import static org.junit.Assert.*;
public class BusinessTruthVerifierTest {
 @Test public void verifies200AndSuccess(){ JsonObject e=new JsonObject(); e.addProperty("method","Network.responseReceived"); JsonObject p=new JsonObject(); JsonObject r=new JsonObject(); r.addProperty("url","https://oa/api/save"); r.addProperty("status",200); p.add("response",r); e.add("params",p); JsonObject a=new JsonObject(); a.addProperty("truthUrlContains","/api/save"); a.addProperty("truthSuccessText","ok"); BusinessTruthReceipt x=BusinessTruthReceiptVerifier.verify("click",a,Arrays.asList(e)); assertEquals(BusinessTruthReceipt.Status.businessUnconfirmed,x.truthStatus); }
 @Test public void unknownAndFailure(){ JsonObject a=new JsonObject(); assertEquals(BusinessTruthReceipt.Status.unknown,BusinessTruthReceiptVerifier.verify("type",a,Collections.<JsonObject>emptyList()).truthStatus); JsonObject e=new JsonObject(); e.addProperty("method","Network.responseReceived"); JsonObject p=new JsonObject(); JsonObject r=new JsonObject(); r.addProperty("url","/save"); r.addProperty("status",500); p.add("response",r); e.add("params",p); assertEquals(BusinessTruthReceipt.Status.businessUnconfirmed,BusinessTruthReceiptVerifier.verify("upload",a,Arrays.asList(e)).truthStatus); }
}



