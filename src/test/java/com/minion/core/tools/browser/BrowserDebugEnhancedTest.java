package com.minion.core.tools.browser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.util.Base64;
import static org.junit.Assert.*;

public class BrowserDebugEnhancedTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    static class Cdp extends CdpClient {
        String body="";boolean base64;int bodyCalls;
        Cdp(){super(50,50);}
        @Override public boolean isConnected(){return true;}
        @Override public JsonObject command(String sessionId,String method,JsonObject params){
            if("Network.getResponseBody".equals(method)){bodyCalls++;JsonObject r=new JsonObject();r.addProperty("body",body);r.addProperty("base64Encoded",base64);return r;}
            return new JsonObject();
        }
    }
    private BrowserSession session(Cdp cdp){return new BrowserSession(new ChromeLauncher("",1,tmp.getRoot().toPath(),false,50),cdp);}
    private static void event(Cdp cdp,String method,String params){cdp.onMessage(null,"{\"method\":\""+method+"\",\"params\":"+params+"}");}
    @Test public void networkFiltersAssociateResponsesAndFailuresInLinearTimeShape() {
        Cdp cdp=new Cdp();BrowserSession session=session(cdp);
        event(cdp,"Network.requestWillBeSent","{\"requestId\":\"old\",\"timestamp\":1,\"request\":{\"method\":\"GET\",\"url\":\"http://local/old\"}}");
        event(cdp,"Network.requestWillBeSent","{\"requestId\":\"good\",\"timestamp\":2,\"request\":{\"method\":\"POST\",\"url\":\"http://local/api\"}}");
        event(cdp,"Network.responseReceived","{\"requestId\":\"good\",\"timestamp\":2.1,\"response\":{\"status\":503}}");
        event(cdp,"Network.requestWillBeSent","{\"requestId\":\"bad\",\"request\":{\"method\":\"GET\",\"url\":\"http://local/fail\"}}");
        event(cdp,"Network.loadingFailed","{\"requestId\":\"bad\",\"errorText\":\"net::ERR_FAILED\"}");
        String out=session.debugNetwork(10,"local",500,false);
        assertTrue(out.contains("good")&&out.contains("503"));assertFalse(out.contains("old")||out.contains("bad"));
        String failed=session.debugNetwork(10,"",0,true);assertTrue(failed.contains("bad")&&failed.contains("FAILED"));assertTrue(failed.contains("good"));
        assertFalse(session.debugNetwork(1,"none",0,false).contains("requestId"));
    }
    @Test public void responseBodyIsBoundedRedactedAndOmitsBase64() throws Exception {
        Cdp cdp=new Cdp();cdp.body="Authorization: Bearer very-secret";BrowserSession session=session(cdp);
        String out=session.responseBody("r1",256);assertFalse(out.contains("very-secret"));assertTrue(out.contains("redacted"));
        cdp.base64=true;cdp.body=Base64.getEncoder().encodeToString(new byte[]{1,2});
        out=session.responseBody("r1",4000);assertTrue(out.contains("bodyOmitted"));assertFalse(out.contains("AQI"));
    }
    @Test public void responseBodyChecksTheRecordedRequestOriginBeforeReading() throws Exception {
        Cdp cdp=new Cdp();BrowserSession session=session(cdp);session.setPolicy(BrowserPolicy.parse("http://allowed.corp","http://denied.corp",""));
        event(cdp,"Network.requestWillBeSent","{\"requestId\":\"bad\",\"request\":{\"method\":\"GET\",\"url\":\"http://denied.corp/secret\"}}");
        try {session.responseBody("bad",4000);fail("denied request origin must fail closed");}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("站点"));}
        assertEquals(0,cdp.bodyCalls);
        try {session.responseBody("unknown",4000);fail("unknown request origin must fail closed under policy");}catch(java.io.IOException expected){assertTrue(expected.getMessage().contains("requestId"));}
        assertEquals(0,cdp.bodyCalls);
        cdp.body="safe";event(cdp,"Network.requestWillBeSent","{\"requestId\":\"good\",\"request\":{\"method\":\"GET\",\"url\":\"http://allowed.corp/data\"}}");
        assertTrue(session.responseBody("good",4000).contains("safe"));assertEquals(1,cdp.bodyCalls);
    }
    @Test public void consoleContainsExceptionsAndRemoteDescriptionFallbacks() {
        Cdp cdp=new Cdp();BrowserSession session=session(cdp);
        event(cdp,"Runtime.consoleAPICalled","{\"type\":\"warning\",\"args\":[{\"description\":\"object-desc\"}]}");
        event(cdp,"Runtime.exceptionThrown","{\"exceptionDetails\":{\"text\":\"uncaught\",\"exception\":{\"unserializableValue\":\"NaN\"}}}");
        String out=session.debugConsole(10);assertTrue(out.contains("[EXCEPTION]")&&out.contains("NaN"));assertTrue(out.contains("object-desc"));
    }
    @Test public void debugToolRejectsNonScalarsBeforeBrowserUse() throws Exception {
        BrowserManager manager=new BrowserManager(new com.minion.core.tools.plugin.BrowserConfig()) {
            @Override protected ChromeLauncher.Detection detectBrowser(){throw new AssertionError("must not detect Chrome");}
        };
        BrowserDebugTool tool=new BrowserDebugTool(manager);
        JsonObject args=new JsonObject();args.addProperty("action","response_body");JsonArray id=new JsonArray();id.add("r1");args.add("requestId",id);
        assertFalse(tool.execute(args).ok);assertFalse(tool.isReadOnly(args));
        args.addProperty("requestId","r1");assertTrue(tool.isReadOnly(args));
        assertTrue(tool.description().length()<=250);
    }
}
