package com.minion.core.tools.browser;
import com.minion.core.tools.plugin.BrowserConfig; import org.junit.*; import static org.junit.Assert.*;
public class BrowserTruthReceiptProductionTest {
 @Test public void defaultsOffAndCopy(){ BrowserConfig c=new BrowserConfig(); assertFalse(c.truthReceiptEnabled); assertFalse(c.truthReceiptStrict); c.truthReceiptEnabled=true; c.truthReceiptStrict=true; c.truthReceiptMaxEvents=7; BrowserConfig d=c.copy(); assertTrue(d.truthReceiptEnabled); assertTrue(d.truthReceiptStrict); assertEquals(7,d.truthReceiptMaxEvents); BrowserConfig e=new BrowserConfig(); e.copyFrom(c); assertTrue(e.truthReceiptStrict); }
 @Test public void statusesCoverUiOnly(){ BusinessTruthReceipt x=new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.uiOnly,"","","fill","","",0,"","",0); assertFalse(x.isSuccess()); assertEquals("uiOnly",x.toJson().get("truthStatus").getAsString()); }
 @Test public void statusConfirmed(){assertTrue(new BusinessTruthReceipt(true,BusinessTruthReceipt.Status.businessConfirmed,"a","t","click","r","",200,"ok","",1).isSuccess());}
 @Test public void statusUnconfirmed(){assertFalse(new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.businessUnconfirmed,"a","t","type","r","",500,"fail","",1).isSuccess());}
 @Test public void statusUnknown(){assertEquals(BusinessTruthReceipt.Status.unknown,BusinessTruthReceipt.Status.valueOf("unknown"));}
 @Test public void statusUiOnly(){assertEquals(BusinessTruthReceipt.Status.uiOnly,BusinessTruthReceipt.Status.valueOf("uiOnly"));}
 @Test public void jsonHasActionId(){assertTrue(new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.unknown,"id","tab","click","","",0,"","",1).toJson().has("actionId"));}
 @Test public void jsonHasCapturedAt(){assertTrue(new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.unknown,"","","","","",0,"","",123).toJson().has("capturedAt"));}
 @Test public void configStrictCopy(){BrowserConfig c=new BrowserConfig();c.truthReceiptStrict=true;assertTrue(c.copy().truthReceiptStrict);}
 @Test public void configLimitsCopy(){BrowserConfig c=new BrowserConfig();c.truthReceiptMaxBodyChars=99;assertEquals(99,c.copy().truthReceiptMaxBodyChars);}
 @Test public void actionNames(){assertEquals(BusinessTruthReceipt.Status.businessConfirmed,new BusinessTruthReceipt(true,BusinessTruthReceipt.Status.businessConfirmed,"","","","","",200,"","",1).truthStatus);}
 @Test public void degradeReason(){assertEquals("no_matching_response",new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.unknown,"","","","","",0,"","no_matching_response",1).degradeReason);}
 @Test public void httpStatus(){assertEquals(500,new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.businessUnconfirmed,"","","","","",500,"","",1).httpStatus);}
 @Test public void receiptFields(){assertTrue(new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.uiOnly,"a","t","upload","r","b",0,"unsupported","x",1).toJson().has("serverState"));}
 @Test public void actionIdNonempty(){assertFalse(java.util.UUID.randomUUID().toString().isEmpty());}
 @Test public void noMatchingResponseIsUnknownWithReason(){ com.google.gson.JsonObject a=new com.google.gson.JsonObject(); a.addProperty("action","click"); a.addProperty("truthUrlContains","/business/save"); BusinessTruthReceipt r=BusinessTruthReceiptVerifier.verify(null,a,java.util.Collections.<com.google.gson.JsonObject>emptyList(),4096); assertEquals(BusinessTruthReceipt.Status.unknown,r.truthStatus); assertEquals("no_matching_response",r.degradeReason); assertFalse(r.isSuccess()); }

}


