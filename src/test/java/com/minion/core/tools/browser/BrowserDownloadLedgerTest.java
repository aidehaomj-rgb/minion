package com.minion.core.tools.browser;

import com.google.gson.*;
import com.minion.core.tools.BackgroundWorkLedger;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

/**
 * W13 统一作业账本的浏览器下载部分：本地 MockWebServer 回放 CDP 事件，不访问公网，也不连真实 Chrome。
 * 下载状态照旧只认浏览器事件 + 稳定文件；账本只是把看到的东西登记下来，不替核验下结论。
 */
public class BrowserDownloadLedgerTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private MockWebServer cdp; private CdpClient client; private BrowserSession session; private WebSocket serverSocket;
    /** 浏览器收到的命令：方法名[:guid] */
    private final List<String> commands=Collections.synchronizedList(new ArrayList<String>());

    /** 记账桩：按顺序记下每一次登记和更新 */
    private static final class Ledger implements BackgroundWorkLedger {
        final List<String> log=new ArrayList<String>();int next;
        @Override public synchronized Object started(String kind,String description,String externalId,String resultPath,String status,String detail){
            Object ticket="T"+(++next);log.add("started "+kind+" 「"+description+"」 "+externalId+" "+status+" result="+resultPath+" | "+detail);return ticket;}
        @Override public synchronized void update(Object ticket,String status,String resultPath,String detail){
            log.add("update "+ticket+" "+status+" result="+resultPath+" | "+detail);}
        List<String> snapshot(){synchronized(this){return new ArrayList<String>(log);}}
    }

    @Before public void setup()throws Exception{
        cdp=new MockWebServer();cdp.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){
            @Override public void onOpen(WebSocket ws,Response r){serverSocket=ws;}
            @Override public void onClosing(WebSocket ws,int code,String reason){ws.close(code,reason);}
            @Override public void onMessage(WebSocket ws,String raw){
                JsonObject m=JsonParser.parseString(raw).getAsJsonObject();String method=m.has("method")?m.get("method").getAsString():"";
                if(method.equals("Browser.cancelDownload"))
                    commands.add(method+":"+m.getAsJsonObject("params").get("guid").getAsString());
                JsonObject response=new JsonObject();response.add("id",m.get("id"));response.add("result",new JsonObject());ws.send(response.toString());
            }
        }));cdp.start();client=new CdpClient(2000,1000);
        ChromeLauncher launcher=new ChromeLauncher("",1,tmp.getRoot().toPath(),false,100){
            @Override public String browserEndpoint(){return null;}   // 回放直连页面端点的老路径
            @Override public String pageEndpoint(){return cdp.url("/devtools/page/g").toString().replace("http:","ws:");}
        };
        session=new BrowserSession(launcher,client);session.diagnosticCursor();
    }
    @After public void teardown()throws Exception{client.disconnect();cdp.shutdown();}
    private JsonObject args(String s){return JsonParser.parseString(s.replace("'","\"")).getAsJsonObject();}
    private void event(String method,String params){JsonObject o=new JsonObject();o.addProperty("method",method);o.add("params",args(params));serverSocket.send(o.toString());}
    /** 发一条浏览器事件，并等一条命令往返，保证事件已经进了客户端的事件缓冲 */
    private void emit(String method,String params)throws Exception{event(method,params);client.command("Runtime.enable",new JsonObject());Thread.sleep(30);}
    private void begin(String guid,String name)throws Exception{emit("Browser.downloadWillBegin","{guid:'"+guid+"',suggestedFilename:'"+name+"',url:'http://127.0.0.1/file'}");}
    private void progress(String guid,String state,int received,int total)throws Exception{emit("Browser.downloadProgress","{guid:'"+guid+"',state:'"+state+"',receivedBytes:"+received+",totalBytes:"+total+"}");}

    @Test public void downloadsSeenWhileListingAreRegisteredWithWhatTheBrowserReports()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());Ledger ledger=new Ledger();
        begin("g1","a.bin");progress("g1","inProgress",500,1000);begin("g2","b.bin");progress("g2","canceled",0,100);
        JsonObject out=session.downloadStatus("",dir,1000,x->true,ledger);
        assertEquals("列出下载的返回照旧",2,out.getAsJsonArray("downloads").size());assertEquals("选择明确guid及其文件路径后核验；没有事件不等于完成",out.get("reason").getAsString());
        List<String> log=ledger.snapshot();
        assertEquals(log.toString(),3,log.size());
        assertEquals("started browser:download 「浏览器下载：a.bin」 g1 waiting_external result=null | 浏览器报告状态：inProgress；已接收 500 字节 / 共 1000 字节",log.get(0));
        assertEquals("started browser:download 「浏览器下载：b.bin」 g2 waiting_external result=null | 浏览器报告状态：canceled；已接收 0 字节 / 共 100 字节",log.get(1));
        assertTrue(log.get(2),log.get(2).equals("update T2 cancelled result=null | 浏览器报告下载没有完成（state=canceled）"));
        // 浏览器接着报 g1 完成：没经 download_status 核验的下载不能记“完成”，停在“核验中”
        progress("g1","completed",1000,1000);session.downloadStatus("",dir,1000,x->true,ledger);
        log=ledger.snapshot();assertEquals(log.toString(),4,log.size());
        assertEquals("update T1 verifying result=null | 浏览器报告下载完成；尚未经 download_status 核验文件是否完好",log.get(3));
        // 再列一次：状态没变就不重复写
        session.downloadStatus("",dir,1000,x->true,ledger);assertEquals(4,ledger.snapshot().size());
    }

    @Test public void aVerifiedDownloadCompletesItsLedgerEntryWithTheFile()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());Ledger ledger=new Ledger();
        Path file=dir.resolve("a.bin");Files.write(file,new byte[]{1,2,3});begin("g","a.bin");progress("g","completed",3,3);
        JsonObject out=session.downloadStatus("g",file,3000,x->true,ledger);
        assertEquals("核验结论不受账本影响", "passed",out.get("status").getAsString());
        List<String> log=ledger.snapshot();
        assertEquals(log.toString(),3,log.size());
        assertEquals("started browser:download 「浏览器下载：a.bin」 g waiting_external result=null | 浏览器报告状态：completed；已接收 3 字节 / 共 3 字节",log.get(0));
        assertTrue(log.get(1),log.get(1).startsWith("update T1 verifying result=null | 浏览器报告下载完成；尚未经 download_status 核验"));
        assertEquals("update T1 completed result="+file+" | CDP 报告 completed 且文件稳定（大小 / 修改时间 / SHA-256 见回执）；不含内容校验",log.get(2));
        // 已收尾的记录不再被后面的轮询改写
        session.downloadStatus("g",file,3000,x->true,ledger);assertEquals(3,ledger.snapshot().size());
    }

    @Test public void aDownloadThatFailsVerificationIsRecordedAsFailedNotCompleted()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());Ledger ledger=new Ledger();
        Path file=dir.resolve("a.bin");Files.write(file,new byte[]{1,2,3});begin("g","a.bin");progress("g","completed",5,5);
        try{session.downloadStatus("g",file,1000,x->true,ledger);fail("字节数不符的下载不能通过核验");}
        catch(IOException expected){assertTrue(expected.getMessage(),expected.getMessage().contains("字节"));}
        List<String> log=ledger.snapshot();
        assertEquals(log.toString(),3,log.size());
        assertTrue(log.get(2),log.get(2).startsWith("update T1 failed result=null | 下载没有通过核验："));
        assertFalse("浏览器说完成了也不能把核验没过的下载记成完成",log.get(2).contains("completed"));
    }

    @Test public void aCanceledDownloadIsRecordedAsCancelled()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());Ledger ledger=new Ledger();
        Path file=dir.resolve("a.bin");begin("g","a.bin");progress("g","canceled",0,100);
        assertEquals("failed",session.downloadStatus("g",file,1000,x->true,ledger).get("status").getAsString());
        List<String> log=ledger.snapshot();
        assertEquals(log.toString(),2,log.size());
        assertEquals("update T1 cancelled result=null | 浏览器报告下载已取消",log.get(1));
    }

    @Test public void anUnfinishedDownloadIsLeftRunningWhenEventsAreIncomplete()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());Ledger ledger=new Ledger();
        Path file=dir.resolve("a.bin");begin("g","a.bin");progress("g","inProgress",1,100);
        assertEquals("unknown",session.downloadStatus("g",file,1000,x->true,ledger).get("status").getAsString());
        assertEquals("事件不全时只登记、不收尾",1,ledger.snapshot().size());
        assertTrue(ledger.snapshot().get(0),ledger.snapshot().get(0).contains(" g waiting_external "));
        // 只有开始事件、浏览器还没报过状态：不登记
        begin("g9","later.bin");session.downloadStatus("",dir,1000,x->true,ledger);assertEquals(1,ledger.snapshot().size());
    }

    @Test public void aBrokenLedgerNeverChangesTheDownloadOutcome()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());
        BackgroundWorkLedger broken=new BackgroundWorkLedger(){
            @Override public Object started(String kind,String description,String externalId,String resultPath,String status,String detail){return null;}
            @Override public void update(Object ticket,String status,String resultPath,String detail){throw new IllegalStateException("账本写坏了");}
        };
        Path file=dir.resolve("a.bin");Files.write(file,new byte[]{1,2,3});begin("g","a.bin");progress("g","completed",3,3);
        assertEquals("passed",session.downloadStatus("g",file,3000,x->true,broken).get("status").getAsString());
        begin("g2","b.bin");progress("g2","canceled",0,100);
        assertEquals(2,session.downloadStatus("",dir,1000,x->true,broken).getAsJsonArray("downloads").size());
    }

    @Test public void reconfiguringTheDownloadDirectoryMarksUnfinishedDownloadsUnknown()throws Exception{
        Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());Ledger ledger=new Ledger();
        begin("g","a.bin");progress("g","inProgress",1,100);session.downloadStatus("",dir,1000,x->true,ledger);
        Path other=tmp.newFolder("downloads-2").toPath();session.configureDownloads(other.toString());
        List<String> log=ledger.snapshot();assertEquals(log.toString(),2,log.size());
        assertEquals("update T1 unknown result=null | 下载目录已重新配置，之后的下载事件不再覆盖它；是否完成未核验",log.get(1));
        // 新目录从零开始：旧事件不再登记
        session.downloadStatus("",other,1000,x->true,ledger);assertEquals(2,ledger.snapshot().size());
    }

    @Test public void cancelRequestIsSentToTheBrowserWithoutTakingTheSessionLock()throws Exception{
        assertFalse("没有 guid 不发",session.requestDownloadCancel(""));
        assertFalse("浏览器没连上不发",new BrowserSession(new ChromeLauncher("",1,tmp.getRoot().toPath(),false,100),new CdpClient(500,500)).requestDownloadCancel("g"));
        final CountDownLatch holding=new CountDownLatch(1),release=new CountDownLatch(1);
        Thread hog=new Thread(()->{synchronized(session){holding.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException ignored){}}},"session-lock-hog");
        hog.start();assertTrue(holding.await(3,TimeUnit.SECONDS));
        long started=System.nanoTime();boolean sent;
        try{sent=session.requestDownloadCancel("g-7");}finally{release.countDown();hog.join(TimeUnit.SECONDS.toMillis(5));}
        assertTrue("请求应已送达",sent);
        assertTrue("别的线程占着会话锁时也不能卡住（面板线程调它）",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started)<2000);
        client.command("Runtime.enable",new JsonObject());
        assertTrue(commands.toString(),commands.contains("Browser.cancelDownload:g-7"));
    }
}
