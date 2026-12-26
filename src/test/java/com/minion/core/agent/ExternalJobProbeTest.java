package com.minion.core.agent;

import com.minion.core.config.Config;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.Assert.*;

/** P0-3 功能 A：外部任务提供方只读核验探针。全部经 fromConfig + probe 打 127.0.0.1 上的回环服务，不碰外网。 */
public class ExternalJobProbeTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private Server server;
    @Before public void startServer() throws Exception { server=new Server(); }
    @After public void stopServer() { if(server!=null)server.close(); }

    private interface Responder { void respond(HttpExchange ex) throws IOException; }

    /** 回环服务：记请求数、方法、原始目标；每个用例自己决定怎么应答。 */
    private static final class Server implements AutoCloseable {
        final HttpServer http;
        final AtomicInteger hits=new AtomicInteger();
        final AtomicLong written=new AtomicLong();
        final List<String> methods=Collections.synchronizedList(new ArrayList<String>());
        final List<String> targets=Collections.synchronizedList(new ArrayList<String>());
        final AtomicReference<Responder> responder=new AtomicReference<Responder>();
        private final ExecutorService pool;
        Server() throws IOException {
            http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            pool=Executors.newCachedThreadPool(r->{Thread t=new Thread(r,"probe-fixture");t.setDaemon(true);return t;});
            http.setExecutor(pool);http.createContext("/",this::handle);http.start();
        }
        String template(String path){return "http://127.0.0.1:"+http.getAddress().getPort()+path;}
        private void handle(HttpExchange ex) throws IOException {
            hits.incrementAndGet();methods.add(ex.getRequestMethod());
            String path=ex.getRequestURI().getRawPath(),query=ex.getRequestURI().getRawQuery();
            targets.add(query==null?path:path+"?"+query);
            try{Responder r=responder.get();if(r!=null)r.respond(ex);}
            catch(IOException|RuntimeException clientWentAway){ }
            finally{ex.close();}
        }
        @Override public void close(){http.stop(0);pool.shutdownNow();}
    }

    private static Responder reply(final int status,final String body){
        return ex->{
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type","application/json");
            ex.sendResponseHeaders(status,bytes.length==0?-1:bytes.length);
            if(bytes.length>0)try(OutputStream out=ex.getResponseBody()){out.write(bytes);}
        };
    }

    /** 把地址最后一段当作状态值回显：探针拿 id 当路径，服务端答 {"status":<id>}。 */
    private static Responder echoStatus(){
        return ex->{
            String id=ex.getRequestURI().getRawPath();
            id=URLDecoder.decode(id.substring(id.lastIndexOf('/')+1),"UTF-8");
            reply(200,"{\"status\":\""+id+"\"}").respond(ex);
        };
    }

    private Config config(String... settings) throws IOException {
        Config c=Config.load(temp.newFolder().toPath());
        for(int i=0;i<settings.length;i+=2)c.set(settings[i],settings[i+1]);
        return c;
    }

    /** 开关打开、地址指向回环服务 /jobs/{externalInstanceId}，其余用出厂值，可再覆盖。 */
    private HttpExternalJobProbe probe(String... overrides) throws IOException {
        List<String> all=new ArrayList<String>(Arrays.asList("job.probe.enabled","true",
                "job.probe.urlTemplate",server.template("/jobs/{externalInstanceId}")));
        all.addAll(Arrays.asList(overrides));
        return HttpExternalJobProbe.fromConfig(config(all.toArray(new String[0])));
    }

    private static void unverifiable(ExternalJobProbe.Result r,String reason){
        assertEquals("unverifiable",r.state);assertEquals(reason,r.reason);assertEquals("",r.providerState);
        assertTrue("observedAt 应是本次观测时刻："+r.observedAt,Math.abs(r.observedAt-System.currentTimeMillis())<60000);
    }

    @Test public void disabledEmptyMissingPlaceholderOrNonWebTemplateYieldsNoProbe() throws Exception {
        assertNull("没有 Config",HttpExternalJobProbe.fromConfig(null));
        assertNull("出厂默认关闭",HttpExternalJobProbe.fromConfig(config()));
        assertNull("开关 false",HttpExternalJobProbe.fromConfig(config("job.probe.enabled","false",
                "job.probe.urlTemplate",server.template("/jobs/{externalInstanceId}"))));
        assertNull("模板为空",HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true","job.probe.urlTemplate","")));
        assertNull("模板只有空白",HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true","job.probe.urlTemplate","   ")));
        assertNull("模板不含占位符",HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true",
                "job.probe.urlTemplate",server.template("/jobs"))));
        for(String bad:new String[]{"file:///{externalInstanceId}","file:/C/Windows/win.ini?x={externalInstanceId}",
                "jar:http://127.0.0.1/lib.jar!/{externalInstanceId}","ftp://127.0.0.1/{externalInstanceId}",
                "{externalInstanceId}","//127.0.0.1/{externalInstanceId}","javascript:{externalInstanceId}"})
            assertNull("协议或地址不合法应返回 null："+bad,HttpExternalJobProbe.fromConfig(config(
                    "job.probe.enabled","true","job.probe.urlTemplate",bad)));
        // 空串按 Config 的既有语义视同没给、回落默认的 status，所以不在这里
        for(String badField:new String[]{"status\"","st atus","a.b","status;x","status}","   "})
            assertNull("状态字段名不安全应返回 null："+badField,HttpExternalJobProbe.fromConfig(config(
                    "job.probe.enabled","true","job.probe.urlTemplate",server.template("/jobs/{externalInstanceId}"),
                    "job.probe.statusField",badField)));
        assertNotNull("合法的回环 http 模板",HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true",
                "job.probe.urlTemplate",server.template("/jobs/{externalInstanceId}"))));
        assertNotNull("合法的 https 模板",HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true",
                "job.probe.urlTemplate","https://jobs.intra.example/api/{externalInstanceId}/state")));
        assertEquals("判定配置阶段不发请求",0,server.hits.get());
    }

    @Test public void configAccessorsDefaultToOffAndClampTheTimeout() throws Exception {
        Config defaults=config();
        assertFalse(defaults.jobProbeEnabled());assertEquals("",defaults.jobProbeUrlTemplate());
        assertEquals(5000,defaults.jobProbeTimeoutMs());assertEquals("status",defaults.jobProbeStatusField());
        assertEquals("success,succeeded,completed,done,finished",defaults.jobProbeDoneValues());
        assertEquals("running,pending,queued,processing",defaults.jobProbeRunningValues());
        assertEquals("not_started",defaults.jobProbeNotStartedValues());
        assertEquals(500,config("job.probe.timeoutMs","1").jobProbeTimeoutMs());
        assertEquals(10000,config("job.probe.timeoutMs","999999").jobProbeTimeoutMs());
        assertEquals(5000,config("job.probe.timeoutMs","abc").jobProbeTimeoutMs());
        assertEquals(750,config("job.probe.timeoutMs","750").jobProbeTimeoutMs());
    }

    @Test public void providerStatesMapToFourOutcomesOverRealHttp() throws Exception {
        server.responder.set(echoStatus());
        HttpExternalJobProbe probe=probe();
        long before=System.currentTimeMillis();
        // {提供方状态值, state, reason, 回给人的 providerState（原值，只去掉首尾空白）}
        String[][] table={
                {"success","confirmed_done","provider_done","success"},{"SUCCEEDED","confirmed_done","provider_done","SUCCEEDED"},
                {"completed","confirmed_done","provider_done","completed"},{"done","confirmed_done","provider_done","done"},
                {"finished","confirmed_done","provider_done","finished"},{"  SUCCESS  ","confirmed_done","provider_done","SUCCESS"},
                {"running","still_running","provider_running","running"},{"PENDING","still_running","provider_running","PENDING"},
                {"queued","still_running","provider_running","queued"},{"processing","still_running","provider_running","processing"},
                {"not_started","confirmed_not_started","provider_not_started","not_started"},
                {"failed","unverifiable","provider_state_unmapped","failed"},{"error","unverifiable","provider_state_unmapped","error"},
                {"cancelled","unverifiable","provider_state_unmapped","cancelled"},{"canceled","unverifiable","provider_state_unmapped","canceled"},
                {"partially_succeeded","unverifiable","provider_state_unmapped","partially_succeeded"},
                {"unknown-42","unverifiable","provider_state_unmapped","unknown-42"}};
        for(String[] row:table){
            ExternalJobProbe.Result r=probe.probe(row[0],"sql");
            assertEquals(row[0],row[1],r.state);assertEquals(row[0],row[2],r.reason);
            assertEquals("providerState 保留提供方原值",row[3],r.providerState);
            assertTrue("observedAt 应是本次观测时刻",before<=r.observedAt&&r.observedAt<=System.currentTimeMillis());
        }
        assertEquals("每次对账只发一个请求",table.length,server.hits.get());
        for(String method:server.methods)assertEquals("GET",method);
    }

    @Test public void failedIsNeverPromotedEvenWhenAnotherStateIsSaidElsewhere() throws Exception {
        server.responder.set(reply(200,"{\"status\":\"failed\",\"result\":\"success\",\"done\":true,\"completed\":true}"));
        ExternalJobProbe.Result r=probe().probe("external-42","sql");
        assertEquals("unverifiable",r.state);assertEquals("provider_state_unmapped",r.reason);assertEquals("failed",r.providerState);
        server.responder.set(reply(200,"{\"status\":\"success\",\"error\":\"boom\"}"));
        assertEquals("confirmed_done",probe().probe("external-42","sql").state);
    }

    @Test public void valueSetsAndStatusFieldComeFromConfig() throws Exception {
        server.responder.set(echoStatus());
        HttpExternalJobProbe defaults=probe();
        assertEquals("unverifiable",defaults.probe("accepted","sql").state);
        assertEquals("unverifiable",defaults.probe("ok","sql").state);
        // 空串在 Config 里视同没给（回落出厂集合），所以用别的值把出厂值挤掉
        HttpExternalJobProbe custom=probe("job.probe.notStartedValues","created, ACCEPTED","job.probe.doneValues","ok",
                "job.probe.runningValues","in_flight");
        ExternalJobProbe.Result accepted=custom.probe("accepted","sql");
        assertEquals("confirmed_not_started",accepted.state);assertEquals("provider_not_started",accepted.reason);
        assertEquals("confirmed_done",custom.probe("OK","sql").state);
        assertEquals("出厂的完成值不再命中","unverifiable",custom.probe("success","sql").state);
        assertEquals("出厂的运行值不再命中","unverifiable",custom.probe("running","sql").state);
        assertEquals("still_running",custom.probe("in_flight","sql").state);
        server.responder.set(reply(200,"{\"job-state\":\"running\",\"status\":\"failed\"}"));
        HttpExternalJobProbe namedField=probe("job.probe.statusField","job-state");
        assertEquals("still_running",namedField.probe("external-42","sql").state);
        assertEquals("默认字段名下同一体响应读的是 status",ExternalJobProbe.UNVERIFIABLE,defaults.probe("external-42","sql").state);
    }

    @Test public void serverErrorsNonJsonAndMissingFieldStayUnverifiable() throws Exception {
        HttpExternalJobProbe probe=probe();
        for(int code:new int[]{400,401,403,404,409,410,418,500,502,503}){
            server.responder.set(reply(code,"{\"status\":\"success\"}"));
            unverifiable(probe.probe("external-42","sql"),"http_"+code);
        }
        for(String body:new String[]{"","not json at all","<html><body>oops</body></html>","[]","\"success\"","null",
                "42","{\"status\":}","{\"result\":\"success\"}","{\"status\":null}","{\"status\":\"\"}","{\"status\":\"   \"}",
                "{\"status\":{\"code\":0}}","{\"status\":[\"success\"]}","{\"status\":true}","{\"status\":\"success\"}{\"status\":\"failed\"}","{\"status\":\"success\"} trailing"}){
            server.responder.set(reply(200,body));
            ExternalJobProbe.Result r=probe.probe("external-42","sql");
            assertEquals(body,r.state,"unverifiable");
            assertFalse("原因码不能为空："+body,r.reason.isEmpty());
        }
        server.responder.set(reply(200,"{\"result\":\"success\"}"));
        unverifiable(probe.probe("external-42","sql"),"provider_state_unmapped");
        assertEquals(10+17+1,server.hits.get());
    }

    @Test public void aProviderSlowerThanTheTimeoutIsUnverifiable() throws Exception {
        server.responder.set(ex->{
            try{Thread.sleep(5000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
            reply(200,"{\"status\":\"success\"}").respond(ex);
        });
        ExternalJobProbe.Result r=probe("job.probe.timeoutMs","500").probe("external-42","sql");
        unverifiable(r,"timeout");
        assertEquals("请求发出去了，只是没等到应答",1,server.hits.get());
    }

    @Test public void anUnreachableProviderIsUnverifiable() throws Exception {
        int port;
        try(Server gone=new Server()){port=gone.http.getAddress().getPort();}
        HttpExternalJobProbe probe=HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true",
                "job.probe.urlTemplate","http://127.0.0.1:"+port+"/jobs/{externalInstanceId}"));
        unverifiable(probe.probe("external-42","sql"),"probe_error");
    }

    @Test public void missingExternalIdNeverContactsTheProvider() throws Exception {
        server.responder.set(reply(200,"{\"status\":\"success\"}"));
        HttpExternalJobProbe probe=probe();
        for(String missing:new String[]{null,"","   "}){
            long before=System.currentTimeMillis();
            ExternalJobProbe.Result r=probe.probe(missing,"sql");
            unverifiable(r,"missing_external_id");
            assertTrue(before<=r.observedAt&&r.observedAt<=System.currentTimeMillis());
        }
        assertEquals("缺外部实例号时请求数必须是 0",0,server.hits.get());
    }

    @Test public void externalIdIsUrlEncodedIntoTheRequest() throws Exception {
        server.responder.set(ex->{
            String raw=ex.getRequestURI().getRawQuery();
            String value=URLDecoder.decode(raw.substring("id=".length()),"UTF-8");
            reply(200,"{\"status\":\"success\",\"echo\":\""+value+"\"}").respond(ex);
        });
        HttpExternalJobProbe probe=HttpExternalJobProbe.fromConfig(config("job.probe.enabled","true",
                "job.probe.urlTemplate",server.template("/state?id={externalInstanceId}")));
        String id="外部 42/a?b&c=d#e+f%20~";
        ExternalJobProbe.Result r=probe.probe(id,"sql");
        assertEquals("confirmed_done",r.state);
        String target=server.targets.get(0);
        assertTrue(target,target.startsWith("/state?id="));
        String raw=target.substring("/state?id=".length());
        assertTrue("服务端收到的必须是编码过的值："+raw,raw.matches("[A-Za-z0-9._%+*-]+"));
        assertFalse("id 里的保留字符不能原样出现在地址里",raw.contains("/")||raw.contains("?")||raw.contains("&")
                ||raw.contains("#")||raw.contains(" ")||raw.contains("~"));
        assertEquals("解码之后应还原成原来的外部实例号",id,URLDecoder.decode(raw,"UTF-8"));
        assertEquals("GET",server.methods.get(0));assertEquals(1,server.hits.get());
    }

    @Test public void redirectsAreNotFollowed() throws Exception {
        try(Server target=new Server()){
            target.responder.set(reply(200,"{\"status\":\"success\"}"));
            for(int code:new int[]{301,302,303,307,308}){
                server.responder.set(ex->{
                    ex.getResponseHeaders().set("Location",target.template("/landed"));
                    ex.sendResponseHeaders(code,-1);
                });
                unverifiable(probe().probe("external-42","sql"),"http_"+code);
            }
            assertEquals(5,server.hits.get());
            assertEquals("重定向目标一次都不能被请求",0,target.hits.get());
        }
    }

    @Test public void oversizedBodyIsCutOffAndNeverReadToEnd() throws Exception {
        HttpExternalJobProbe probe=probe();
        String head="{\"status\":\"success\",\"pad\":\"",tail="\"}";
        server.responder.set(reply(200,head+pad(65536-head.length()-tail.length())+tail));
        assertEquals("恰好 64KB 的合法响应照常解析","confirmed_done",probe.probe("external-42","sql").state);
        server.responder.set(reply(200,head+pad(65537-head.length()-tail.length())+tail));
        unverifiable(probe.probe("external-42","sql"),"response_too_large");

        final long total=16L*1024*1024;
        server.responder.set(ex->{
            ex.getResponseHeaders().set("Content-Type","application/json");
            ex.sendResponseHeaders(200,0);
            byte[] chunk=new byte[64*1024];Arrays.fill(chunk,(byte)'x');
            try(OutputStream out=ex.getResponseBody()){
                out.write(head.getBytes(StandardCharsets.UTF_8));
                for(long sent=0;sent<total;sent+=chunk.length){out.write(chunk);server.written.addAndGet(chunk.length);}
                out.write(tail.getBytes(StandardCharsets.UTF_8));
            }
        });
        ExternalJobProbe.Result r=probe.probe("external-42","sql");
        unverifiable(r,"response_too_large");
        assertTrue("客户端必须读完上限就断开，服务端写不完（已写入 "+server.written.get()+"）",server.written.get()<total);
    }

    @Test public void deeplyNestedJsonCannotEscapeAsAnError() throws Exception {
        char[] open=new char[65536];Arrays.fill(open,'[');
        server.responder.set(reply(200,new String(open)));
        ExternalJobProbe.Result r=probe().probe("external-42","sql");
        assertEquals("unverifiable",r.state);assertTrue(r.reason, !r.reason.isEmpty());assertEquals("",r.providerState);
    }

    @Test public void providerStateIsClippedAndUnknownStatesDegrade() throws Exception {
        char[] longName=new char[300];Arrays.fill(longName,'对');
        server.responder.set(reply(200,"{\"status\":\""+new String(longName)+"\"}"));
        ExternalJobProbe.Result r=probe().probe("external-42","sql");
        assertEquals("unverifiable",r.state);assertEquals(80,r.providerState.length());
        String grin=new String(Character.toChars(0x1F600));
        ExternalJobProbe.Result pairs=ExternalJobProbe.Result.of("confirmed_done",
                new String(new char[40]).replace("\0",grin)+"x","provider_done",8L);
        assertEquals(80,pairs.providerState.length());assertEquals(40,pairs.providerState.codePointCount(0,80));
        assertEquals("截断落在代理对中间时整个字符让出",79,
                ExternalJobProbe.Result.of("confirmed_done",pad(79)+grin+"x","provider_done",8L).providerState.length());
        ExternalJobProbe.Result odd=ExternalJobProbe.Result.of("probably_done",null,null,7L);
        assertEquals("认不得的 state 一律降为 unverifiable","unverifiable",odd.state);
        assertEquals("",odd.providerState);assertEquals("",odd.reason);assertEquals(7L,odd.observedAt);
    }

    private static String pad(int n){char[] c=new char[n];Arrays.fill(c,'x');return new String(c);}
}
