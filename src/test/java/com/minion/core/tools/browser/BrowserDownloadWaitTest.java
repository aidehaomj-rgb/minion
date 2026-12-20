package com.minion.core.tools.browser;

import com.google.gson.*;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.dev.ArtifactVerifier;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.io.IOException;
import static org.junit.Assert.*;

/**
 * {@code download_wait} 不靠 Chrome 的那部分（内网浏览器方案 BR7）：本地 MockWebServer 回放 CDP 下载事件，不访问公网，也不连真实 Chrome。
 * 等到完成就走原来 download_status 的核验（文件稳定、大小对得上、SHA-256）；取消是 failed；等到超时没有终态是 unknown——不猜成没成。
 */
public class BrowserDownloadWaitTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private MockWebServer cdp; private CdpClient client; private BrowserSession session; private WebSocket serverSocket;

    @Before public void setup()throws Exception{
        cdp=new MockWebServer();cdp.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){
            @Override public void onOpen(WebSocket ws,Response r){serverSocket=ws;}
            @Override public void onClosing(WebSocket ws,int code,String reason){ws.close(code,reason);}
            @Override public void onMessage(WebSocket ws,String raw){
                JsonObject m=JsonParser.parseString(raw).getAsJsonObject();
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
    /** 发一条浏览器事件，并等一条命令往返，保证事件已经进了客户端的事件缓冲 */
    private void emit(String method,String params)throws Exception{
        JsonObject o=new JsonObject();o.addProperty("method",method);o.add("params",args(params));serverSocket.send(o.toString());
        client.command("Runtime.enable",new JsonObject());Thread.sleep(30);
    }
    private void begin(String guid,String name)throws Exception{emit("Browser.downloadWillBegin","{guid:'"+guid+"',suggestedFilename:'"+name+"',url:'http://127.0.0.1/"+name+"'}");}
    private void progress(String guid,String state,int received,int total)throws Exception{emit("Browser.downloadProgress","{guid:'"+guid+"',state:'"+state+"',receivedBytes:"+received+",totalBytes:"+total+"}");}
    private Path configured()throws Exception{Path dir=tmp.newFolder("downloads").toPath();session.configureDownloads(dir.toString());return dir;}

    @Test public void waitingNeedsAConfiguredDirectoryAndTheSameDirectory()throws Exception{
        try{session.downloadWait("g",tmp.newFolder("a").toPath(),300,x->true,null);fail("没配置目录不该等");}catch(IOException e){assertTrue(e.getMessage(),e.getMessage().contains("请先配置受控下载目录"));}
        // 工具那一层：没配置目录就明确说，不是一句空指针
        BrowserActionTool tool=new BrowserActionTool(session,new com.minion.core.tools.Workspace(tmp.newFolder("ws").toString()));
        ToolResult refused=tool.execute(args("{action:'download_wait',path:'downloads'}"));
        assertFalse(refused.output,refused.ok);
        assertTrue(refused.output,refused.output.contains("请先配置受控下载目录"));
        configured();
        try{session.downloadWait("g",tmp.newFolder("other").toPath(),300,x->true,null);fail("目录对不上不该等");}catch(IOException e){assertTrue(e.getMessage(),e.getMessage().contains("不一样"));}
    }

    @Test public void nothingStartedByTheDeadlineIsUnknownNotSuccess()throws Exception{
        Path dir=configured();
        JsonObject out=session.downloadWait("",dir,300,x->true,null);
        assertEquals("unknown",out.get("status").getAsString());
        String reason=out.get("reason").getAsString();
        assertTrue(reason,reason.contains("超时")&&reason.contains("还没有看到下载开始"));
        assertFalse("没有下载就别编一个出来",out.has("download"));
    }

    @Test public void aDownloadStillInProgressAtTheDeadlineIsUnknownWithWhatTheBrowserSaid()throws Exception{
        Path dir=configured();
        begin("g1","a.bin");progress("g1","inProgress",500,1000);
        JsonObject out=session.downloadWait("",dir,300,x->true,null);
        assertEquals("unknown",out.get("status").getAsString());
        assertEquals("g1",out.get("guid").getAsString());
        assertTrue(out.get("reason").getAsString(),out.get("reason").getAsString().contains("inProgress"));
        assertEquals(500,out.getAsJsonObject("progress").get("receivedBytes").getAsInt());
    }

    @Test public void onceTheBrowserReportsCompletedTheFileIsVerifiedWithSizeAndHash()throws Exception{
        Path dir=configured();
        begin("g1","a.bin");progress("g1","inProgress",5,10);
        byte[] bytes={1,2,3,4,5,6,7,8,9,10};
        Path file=dir.resolve("a.bin");Files.write(file,bytes);   // 浏览器把文件写完了
        progress("g1","completed",10,10);
        JsonObject out=session.downloadWait("",dir,5000,x->true,null);
        assertEquals("passed",out.get("status").getAsString());
        assertEquals("g1",out.get("guid").getAsString());
        assertEquals(bytes.length,out.getAsJsonObject("file").get("size").getAsInt());
        assertEquals(ArtifactVerifier.sha256(file),out.getAsJsonObject("file").get("sha256").getAsString());
        assertTrue("真的等了文件稳定下来（至少 400 ms）: " + out, out.get("waitedMs").getAsLong() >= 400);
    }

    @Test public void theGivenGuidWinsOverANewerDownloadAndNothingIsBorrowed()throws Exception{
        Path dir=configured();
        begin("old","old.bin");progress("old","completed",3,3);Files.write(dir.resolve("old.bin"),new byte[]{1,2,3});
        begin("new","new.bin");progress("new","inProgress",1,3);
        JsonObject out=session.downloadWait("old",dir,5000,x->true,null);
        assertEquals("passed",out.get("status").getAsString());
        assertEquals("old",out.get("guid").getAsString());
        // 不给 guid：等的是最近开始的那个（new），它还在进行中 → 超时回 unknown
        JsonObject latest=session.downloadWait("",dir,300,x->true,null);
        assertEquals("unknown",latest.get("status").getAsString());
        assertEquals("new",latest.get("guid").getAsString());
        // 给一个没出现过的 guid：不拿别的下载冒充
        JsonObject missing=session.downloadWait("nope",dir,300,x->true,null);
        assertEquals("unknown",missing.get("status").getAsString());
        assertFalse(missing.has("download"));
    }

    @Test public void aCanceledDownloadIsFailedNotUnknown()throws Exception{
        Path dir=configured();
        begin("g","a.bin");progress("g","inProgress",5,10);progress("g","canceled",5,10);
        JsonObject out=session.downloadWait("",dir,5000,x->true,null);
        assertEquals("failed",out.get("status").getAsString());
        assertEquals("g",out.get("guid").getAsString());
    }

    @Test public void theToolAdvertisesTheWaitTheDefaultDirectoryAndTheCsvFormat(){
        BrowserActionTool tool=new BrowserActionTool(session);
        String help=BrowserActionTool.helpText("export");
        for(String word:new String[]{"download_wait","browser-downloads","browser.downloadDir","format=csv","按主键去重"})
            assertTrue("帮助文案里没有 "+word,help.contains(word));
        assertTrue("常驻说明精简并指向帮助",tool.description().length()<=350 && tool.description().contains("BrowserAction(action=\"help\""));
        assertEquals("string",tool.schema().getAsJsonObject("properties").getAsJsonObject("format").get("type").getAsString());
        assertEquals("browser-downloads",BrowserActionTool.DEFAULT_DOWNLOAD_DIR);
    }
}
