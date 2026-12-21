package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import okhttp3.Request;
import okhttp3.WebSocket;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.lang.reflect.Field;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

public class BrowserSessionResilienceTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final class Socket implements WebSocket {
        public Request request(){return new Request.Builder().url("http://localhost").build();}
        public long queueSize(){return 0;}public boolean send(String text){return true;}public boolean send(okio.ByteString bytes){return true;}
        public boolean close(int code,String reason){return true;}public void cancel(){}
    }
    private static void event(CdpClient client,String json){client.onMessage(null,json);}
    @Test public void crashWakesOnlyThatSessionsPendingCommands() throws Exception {
        CdpClient client=new CdpClient(100,1000);
        Field socket=CdpClient.class.getDeclaredField("socket");socket.setAccessible(true);socket.set(client,new Socket());
        Field connected=CdpClient.class.getDeclaredField("connected");connected.setAccessible(true);connected.setBoolean(client,true);
        FutureTask<JsonObject> waiting=new FutureTask<>(()->client.command("s1","Runtime.evaluate",new JsonObject()));
        new Thread(waiting,"cdp-crash-wait").start();
        Field pending=CdpClient.class.getDeclaredField("pending");pending.setAccessible(true);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(((java.util.Map<?,?>)pending.get(client)).size()!=1&&System.nanoTime()<deadline)Thread.yield();
        assertEquals(1,((java.util.Map<?,?>)pending.get(client)).size());
        event(client,"{\"method\":\"Network.requestWillBeSent\",\"sessionId\":\"s1\",\"params\":{\"requestId\":\"r1\",\"request\":{\"url\":\"http://local\"}}}");
        assertEquals(1,client.inflightCount("s1"));
        event(client,"{\"method\":\"Inspector.targetCrashed\",\"sessionId\":\"s1\",\"params\":{}}");
        try {waiting.get(2,TimeUnit.SECONDS);fail("crash must wake pending command");}catch(java.util.concurrent.ExecutionException expected){assertTrue(expected.getCause().getMessage().contains("崩溃"));}
        assertEquals(0,client.inflightCount("s1"));
    }
    @Test public void inflightLimitEvictsOldestWithoutIteratorOrSequenceFailure() throws Exception {
        CdpClient client=new CdpClient(50,50);
        for(int i=0;i<=4096;i++)event(client,"{\"method\":\"Network.requestWillBeSent\",\"params\":{\"requestId\":\"r"+i+"\",\"type\":\"XHR\",\"request\":{}}}");
        assertEquals(4096,client.inflightCount(null));assertEquals(4097,client.networkActivitySequence());
        event(client,"{\"method\":\"Network.loadingFinished\",\"params\":{\"requestId\":\"r0\"}}");
        assertEquals(4096,client.inflightCount(null));assertEquals(4098,client.networkActivitySequence());
        Field map=CdpClient.class.getDeclaredField("inflightRequests");map.setAccessible(true);
        java.util.Set<?> active=(java.util.Set<?>)((java.util.Map<?,?>)map.get(client)).get("null");
        assertNotNull(active);assertFalse(active.contains("r0"));assertTrue(active.contains("r4096"));
    }
    @Test public void networkTrackingExcludesPersistentStreamsAndClearsOnNavigation() {
        CdpClient client=new CdpClient(50,50);client.setNavigationListener((session,frame,url)->{});
        event(client,"{\"method\":\"Network.requestWillBeSent\",\"params\":{\"requestId\":\"ws\",\"type\":\"WebSocket\",\"request\":{}}}");
        event(client,"{\"method\":\"Network.requestWillBeSent\",\"params\":{\"requestId\":\"r\",\"type\":\"XHR\",\"request\":{}}}");
        assertEquals(1,client.inflightCount(null));
        event(client,"{\"method\":\"Network.loadingFinished\",\"params\":{\"requestId\":\"r\"}}");assertEquals(0,client.inflightCount(null));
        event(client,"{\"method\":\"Network.requestWillBeSent\",\"params\":{\"requestId\":\"r2\",\"type\":\"XHR\",\"request\":{}}}");
        event(client,"{\"method\":\"Page.frameNavigated\",\"params\":{\"frame\":{\"id\":\"f\",\"url\":\"http://local/next\"}}}");
        assertEquals(0,client.inflightCount(null));assertTrue(client.networkActivitySequence()>=2);
    }
    @Test public void navigationClearsOnlyItsOwnSessionEvenWithoutListener() {
        CdpClient client=new CdpClient(50,50);
        event(client,"{\"method\":\"Network.requestWillBeSent\",\"params\":{\"requestId\":\"root\",\"type\":\"XHR\",\"request\":{}}}");
        event(client,"{\"method\":\"Network.requestWillBeSent\",\"sessionId\":\"s1\",\"params\":{\"requestId\":\"child\",\"type\":\"XHR\",\"request\":{}}}");
        event(client,"{\"method\":\"Page.frameNavigated\",\"sessionId\":\"s1\",\"params\":{\"frame\":{\"id\":\"f1\",\"url\":\"http://local/child\"}}}");
        assertEquals("清理子会话不得误清默认会话",1,client.inflightCount(null));assertEquals(0,client.inflightCount("s1"));
        event(client,"{\"method\":\"Page.frameNavigated\",\"params\":{\"frame\":{\"id\":\"root\",\"url\":\"http://local/next\"}}}");
        assertEquals("无导航监听者也要清理默认会话",0,client.inflightCount(null));
    }
    @Test public void sessionMarksCrashAndRefreshResetsIt() throws Exception {
        final class Connected extends CdpClient {
            Connected(){super(50,50);}@Override public boolean isConnected(){return true;}
            @Override public JsonObject command(String sessionId,String method,JsonObject params){
                if("Runtime.evaluate".equals(method)){JsonObject value=new JsonObject();value.addProperty("value","complete");JsonObject result=new JsonObject();result.add("result",value);return result;}
                return new JsonObject();
            }
        }
        Connected client=new Connected();BrowserSession session=new BrowserSession(new ChromeLauncher("",1,tmp.getRoot().toPath(),false,50),client);session.refresh();
        Field current=BrowserSession.class.getDeclaredField("current");current.setAccessible(true);Object tab=current.get(session);assertNotNull(tab);
        Field crashed=tab.getClass().getDeclaredField("crashed");crashed.setAccessible(true);
        event(client,"{\"method\":\"Inspector.targetCrashed\",\"params\":{}}");assertTrue(crashed.getBoolean(tab));
        session.refresh();assertFalse(crashed.getBoolean(tab));
    }
}
