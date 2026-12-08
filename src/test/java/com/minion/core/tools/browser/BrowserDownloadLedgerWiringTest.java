package com.minion.core.tools.browser;

import com.google.gson.*;
import com.minion.core.agent.*;
import com.minion.core.config.Config;
import com.minion.core.llm.*;
import com.minion.core.tools.*;
import com.minion.core.tools.confirm.*;
import okhttp3.*;
import okhttp3.mockwebserver.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

/**
 * W13：BrowserAction 的 download_status 把看到的下载登记进会话的运行任务账本，
 * 从账本那一行停止时经工具发 Browser.cancelDownload。本地 MockWebServer 回放 CDP，不连真实 Chrome。
 */
public class BrowserDownloadLedgerWiringTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private MockWebServer cdp; private CdpClient client; private BrowserSession session; private WebSocket serverSocket;
    private final List<String> commands=Collections.synchronizedList(new ArrayList<String>());
    private AgentLoop loop;

    @Before public void setup()throws Exception{
        cdp=new MockWebServer();cdp.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener(){
            @Override public void onOpen(WebSocket ws,Response r){serverSocket=ws;}
            @Override public void onClosing(WebSocket ws,int code,String reason){ws.close(code,reason);}
            @Override public void onMessage(WebSocket ws,String raw){
                JsonObject m=JsonParser.parseString(raw).getAsJsonObject();String method=m.has("method")?m.get("method").getAsString():"";
                if(method.equals("Browser.cancelDownload"))commands.add(method+":"+m.getAsJsonObject("params").get("guid").getAsString());
                JsonObject response=new JsonObject();response.add("id",m.get("id"));response.add("result",new JsonObject());ws.send(response.toString());
            }
        }));cdp.start();client=new CdpClient(2000,1000);
        ChromeLauncher launcher=new ChromeLauncher("",1,tmp.getRoot().toPath(),false,100){
            @Override public String browserEndpoint(){return null;}
            @Override public String pageEndpoint(){return cdp.url("/devtools/page/g").toString().replace("http:","ws:");}
        };
        session=new BrowserSession(launcher,client);session.diagnosticCursor();
    }
    @After public void teardown()throws Exception{if(loop!=null){loop.interrupt();loop.shutdown();}client.disconnect();cdp.shutdown();}
    private void emit(String method,String params)throws Exception{
        JsonObject o=new JsonObject();o.addProperty("method",method);o.add("params",JsonParser.parseString(params.replace("'","\"")).getAsJsonObject());
        serverSocket.send(o.toString());client.command("Runtime.enable",new JsonObject());Thread.sleep(30);}
    private void begin(String guid,String name)throws Exception{emit("Browser.downloadWillBegin","{guid:'"+guid+"',suggestedFilename:'"+name+"',url:'http://127.0.0.1/file'}");}
    private void progress(String guid,String state,int received,int total)throws Exception{emit("Browser.downloadProgress","{guid:'"+guid+"',state:'"+state+"',receivedBytes:"+received+",totalBytes:"+total+"}");}
    private static ToolCall call(String name,JsonObject args){ToolCall call=new ToolCall();call.id=UUID.randomUUID().toString();call.name=name;call.arguments=args.toString();return call;}

    @Test public void downloadsSeenByTheToolLandInTheSessionLedgerAndCanBeStoppedFromThere()throws Exception{
        Path root=tmp.newFolder("project").toPath();Workspace ws=new Workspace(root.toString());
        Path downloads=Files.createDirectories(root.resolve("downloads"));session.configureDownloads(downloads.toString());
        begin("g1","a.bin");progress("g1","inProgress",500,1000);
        FakeLlmClient main=new FakeLlmClient();
        JsonObject args=new JsonObject();args.addProperty("action","download_status");args.addProperty("guid","");args.addProperty("path",downloads.toString());
        main.addTurnWithTools(Collections.singletonList(call("BrowserAction",args)),"下载情况已核对。");
        main.addTurn("下载情况已核对。");
        ToolRegistry registry=new ToolRegistry();registry.register(new BrowserActionTool(session,ws));
        loop=new AgentLoop(main,registry,new SystemPromptBuilder(null),
                new ConfirmGate(Config.load(tmp.newFolder("cfg").toPath()),new FakeConfirmUi(ConfirmUi.Decision.APPROVE)),
                new RecordingUi(),null,ws,Session.create(root.toString(),"fake"));
        loop.roundLimit=6;
        loop.runUserTurn("检查下载情况");

        assertNotNull("用过浏览器工具后账本应已打开",loop.peekRuntimeJobs());
        RuntimeJobRegistry.JobRecord job=null;
        for(RuntimeJobRegistry.JobRecord candidate:loop.peekRuntimeJobs().list())
            if(BrowserSession.DOWNLOAD_JOB_KIND.equals(candidate.kind))job=candidate;
        assertNotNull("工具看到的下载应登记在会话账本里",job);
        assertEquals("g1",job.externalInstanceId);assertEquals("浏览器下载：a.bin",job.description);
        assertEquals(RuntimeJobRegistry.Status.WAITING_EXTERNAL,job.status);
        assertTrue(job.detail,job.detail.contains("已接收 500 字节 / 共 1000 字节"));

        String reply=loop.stopRuntimeJob(job.jobId);
        assertTrue(reply,reply.contains("已请求浏览器取消下载")&&reply.contains("不视为已停止"));
        client.command("Runtime.enable",new JsonObject());
        assertTrue(commands.toString(),commands.contains("Browser.cancelDownload:g1"));
        RuntimeJobRegistry.JobRecord after=loop.peekRuntimeJobs().get(job.jobId);
        assertEquals(RuntimeJobRegistry.Status.CANCELLED,after.status);assertTrue(after.cancelRequested);
    }

    @Test public void aToolWithoutABoundLedgerVerifiesDownloadsExactlyAsBefore()throws Exception{
        Path root=tmp.newFolder("project").toPath();Workspace ws=new Workspace(root.toString());
        Path downloads=Files.createDirectories(root.resolve("downloads"));session.configureDownloads(downloads.toString());
        Path file=downloads.resolve("a.bin");Files.write(file,new byte[]{1,2,3});
        begin("g","a.bin");progress("g","completed",3,3);
        BrowserActionTool unbound=new BrowserActionTool(session,ws);
        // 核验某个 guid 时 path 是要核验的那个文件（列下载时才是下载目录）
        JsonObject args=new JsonObject();args.addProperty("action","download_status");args.addProperty("guid","g");args.addProperty("path",file.toString());
        ToolResult result=unbound.execute(args);
        assertTrue(result.output,result.ok);assertEquals("passed",JsonParser.parseString(result.output).getAsJsonObject().get("status").getAsString());
        assertTrue(commands.isEmpty());
    }
}
