package com.minion.core.tools.browser;
import com.minion.core.tools.plugin.BrowserConfig; import org.junit.*; import static org.junit.Assert.*;
public class BrowserTruthReceiptProductionTest {
 @Test public void defaultsOffAndCopy(){ BrowserConfig c=new BrowserConfig(); assertFalse(c.truthReceiptEnabled); assertFalse(c.truthReceiptStrict); c.truthReceiptEnabled=true; c.truthReceiptStrict=true; c.truthReceiptMaxEvents=7; BrowserConfig d=c.copy(); assertTrue(d.truthReceiptEnabled); assertTrue(d.truthReceiptStrict); assertEquals(7,d.truthReceiptMaxEvents); BrowserConfig e=new BrowserConfig(); e.copyFrom(c); assertTrue(e.truthReceiptStrict); }
 @Test public void statusesCoverUiOnly(){ BusinessTruthReceipt x=new BusinessTruthReceipt(false,BusinessTruthReceipt.Status.uiOnly,"","","fill","","",0,"","",""); assertFalse(x.isSuccess()); assertEquals("uiOnly",x.toJson().get("truthStatus").getAsString()); }
}


