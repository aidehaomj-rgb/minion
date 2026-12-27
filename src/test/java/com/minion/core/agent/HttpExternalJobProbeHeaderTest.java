package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.cli.SdkControlHandlers;
import com.minion.core.cli.SdkRequestHandler;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.tools.ConfigViewTool;
import com.minion.core.tools.RuntimeJobsTool;
import com.minion.core.tools.ToolResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * P3-3：外部任务探针支持宿主配置的固定鉴权请求头，并把回给人的 providerState 清洗干净。全部经 fromConfig + probe 打 127.0.0.1 上的回环服务，
 * 不碰外网；密钥值是明显的假值，用到它的每个用例都断言它不出现在返回里。
 */
public class HttpExternalJobProbeHeaderTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static final String SECRET="test-secret-token-123";
    private static final String NAME="job.probe.headerName",VALUE="job.probe.headerValue";
    private Server server;
    @Before public void startServer() throws Exception { server=new Server(); }
    @After public void stopServer() { if(server!=null)server.close(); }

    private interface Responder { void respond(HttpExchange ex) throws IOException; }

    /** 回环服务：记请求数、方法、每个请求收到的请求头（名字不分大小写、同一个名字的全部值）；每个用例自己决定怎么应答。 */
    private static final class Server implements AutoCloseable {
        final HttpServer http;
        final AtomicInteger hits=new AtomicInteger();
        final List<Map<String,List<String>>> headers=Collections.synchronizedList(new ArrayList<Map<String,List<String>>>());
        final List<String> methods=Collections.synchronizedList(new ArrayList<String>());
        final AtomicReference<Responder> responder=new AtomicReference<Responder>();
        private final ExecutorService pool;
        Server() throws IOException {
            http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            pool=Executors.newCachedThreadPool(r->{Thread t=new Thread(r,"probe-header-fixture");t.setDaemon(true);return t;});
            http.setExecutor(pool);http.createContext("/",this::handle);http.start();
        }
        String template(String path){return "http://127.0.0.1:"+http.getAddress().getPort()+path;}
        private void handle(HttpExchange ex) throws IOException {
            hits.incrementAndGet();methods.add(ex.getRequestMethod());
            Map<String,List<String>> seen=new HashMap<String,List<String>>();
            for(Map.Entry<String,List<String>> e:ex.getRequestHeaders().entrySet())
                seen.put(e.getKey().toLowerCase(Locale.ROOT),new ArrayList<String>(e.getValue()));
            headers.add(seen);
            try{Responder r=responder.get();if(r!=null)r.respond(ex);}
            catch(IOException|RuntimeException clientWentAway){ }
            finally{ex.close();}
        }
        /** 第 request 个请求上名为 name 的请求头的全部值（名字不分大小写）；没带就是空表 */
        List<String> values(int request,String name){
            List<String> all=headers.get(request).get(name.toLowerCase(Locale.ROOT));
            return all==null?Collections.<String>emptyList():all;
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

    /** 开关打开、地址指向回环服务，其余由调用方成对覆盖 */
    private HttpExternalJobProbe probe(String... overrides) throws IOException {
        List<String> all=new ArrayList<String>(Arrays.asList("job.probe.enabled","true","job.probe.urlTemplate",server.template("/jobs/{externalInstanceId}")));
        all.addAll(Arrays.asList(overrides));
        Config c=Config.load(temp.newFolder().toPath());
        for(int i=0;i<all.size();i+=2)c.set(all.get(i),all.get(i+1));
        return HttpExternalJobProbe.fromConfig(c);
    }

    private static String repeat(char c,int n){char[] a=new char[n];Arrays.fill(a,c);return new String(a);}

    private static String grin(){return new String(Character.toChars(0x1F600));}

    /** 一份带外部实例号 external-42 的账本；经 RuntimeJobsTool 的 reconcile（生产入口）问一次提供方 */
    private ToolResult reconcile(HttpExternalJobProbe probe) throws Exception {
        Path root=temp.newFolder().toPath().toRealPath();
        Path result=root.resolve("result.csv");
        Files.write(result,"real saved result".getBytes(StandardCharsets.UTF_8));
        String jobId;
        try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(root.resolve("jobs.json"))){
            RuntimeJobRegistry.Handle h=jobs.register("task",2,3,"sql","external job",result.toString(),true);
            jobs.publish(h,RuntimeJobRegistry.Status.RUNNING,"external-42",null,null,"accepted not completed");jobId=h.jobId;
        }
        try(RuntimeJobRegistry jobs=new RuntimeJobRegistry(root.resolve("jobs.json"))){
            RuntimeJobsTool tool=new RuntimeJobsTool(new RuntimeJobRecovery(jobs,Collections.singletonList(root),root)).withExternalJobProbe(probe);
            JsonObject a=new JsonObject();a.addProperty("action","reconcile");a.addProperty("jobId",jobId);a.addProperty("expectedExternalId","external-42");
            ToolResult out=tool.execute(a);
            assertTrue(out.output,out.ok);
            return out;
        }
    }

    private static JsonObject providerCheck(ToolResult r){
        return new JsonParser().parseString(r.output).getAsJsonObject().getAsJsonObject("providerCheck");
    }

    /** 宿主配了 Authorization：服务端确实收到了、只收到一次、值原样；返回里只有四态和原因码，没有密钥值 */
    @Test public void anAuthorizationHeaderFromTheHostConfigIsSentExactlyOnce() throws Exception {
        server.responder.set(echoStatus());
        HttpExternalJobProbe probe=probe(NAME,"Authorization",VALUE,"Bearer "+SECRET);
        assertNotNull(probe);
        ExternalJobProbe.Result r=probe.probe("success","sql");
        assertEquals("confirmed_done",r.state);assertEquals("provider_done",r.reason);assertEquals("success",r.providerState);
        assertEquals(1,server.hits.get());
        assertEquals(Collections.singletonList("Bearer "+SECRET),server.values(0,"authorization"));
        assertEquals("探针自己的 Accept 还在",Collections.singletonList("application/json"),server.values(0,"accept"));
        String shown=r.state+"|"+r.providerState+"|"+r.reason+"|"+r.observedAt;
        assertFalse("返回字段里不能有密钥值: "+shown,shown.contains(SECRET));
    }

    /** 宿主配了 X-Api-Token：每次请求都带；提供方状态照常折成四态 */
    @Test public void anApiTokenHeaderIsSentOnEveryRequestAndStatesStillMapToTheFourOutcomes() throws Exception {
        server.responder.set(echoStatus());
        HttpExternalJobProbe probe=probe(NAME,"X-Api-Token",VALUE,SECRET);
        assertNotNull(probe);
        String[][] table={{"success","confirmed_done","provider_done"},{"running","still_running","provider_running"},
                {"not_started","confirmed_not_started","provider_not_started"},{"failed","unverifiable","provider_state_unmapped"}};
        for(String[] row:table){
            ExternalJobProbe.Result r=probe.probe(row[0],"sql");
            assertEquals(row[0],row[1],r.state);assertEquals(row[0],row[2],r.reason);assertEquals(row[0],r.providerState);
        }
        assertEquals(table.length,server.hits.get());
        for(int i=0;i<table.length;i++){
            assertEquals("GET",server.methods.get(i));
            assertEquals(Collections.singletonList(SECRET),server.values(i,"x-api-token"));
        }
    }

    /** 经 RuntimeJobsTool 的 reconcile 拿到的 JSON 里不含密钥值：提供方答 200 时不含，答 401 时也不含（原因码是固定的 http_401） */
    @Test public void reconcileOutputNeverCarriesTheHeaderValueNotEvenWhenTheProviderAnswers401() throws Exception {
        HttpExternalJobProbe probe=probe(NAME,"Authorization",VALUE,"Bearer "+SECRET);
        assertNotNull(probe);
        server.responder.set(reply(200,"{\"status\":\"success\"}"));
        ToolResult accepted=reconcile(probe);
        assertEquals("confirmed_done",providerCheck(accepted).get("state").getAsString());
        assertEquals("provider_done",providerCheck(accepted).get("reason").getAsString());
        assertEquals(Collections.singletonList("Bearer "+SECRET),server.values(0,"authorization"));
        server.responder.set(reply(401,"{\"message\":\"unauthorized, got "+SECRET+"\"}"));
        ToolResult denied=reconcile(probe);
        assertEquals("unverifiable",providerCheck(denied).get("state").getAsString());
        assertEquals("http_401",providerCheck(denied).get("reason").getAsString());
        assertEquals("providerState 不带提供方正文里的任何东西","",providerCheck(denied).get("providerState").getAsString());
        assertEquals(Collections.singletonList("Bearer "+SECRET),server.values(1,"authorization"));
        for(ToolResult r:new ToolResult[]{accepted,denied}){
            assertFalse("返回里不能有密钥值: "+r.output,r.output.contains(SECRET));
            assertFalse("也不能把 Bearer 前缀连同值带出去: "+r.output,r.output.contains("Bearer "));
            assertFalse("不能有异常文本: "+r.output,r.output.contains("Exception"));
        }
        assertEquals(2,server.hits.get());
    }

    /** 请求头配置不合规：fromConfig 返回 null、功能保持关闭，判定配置的阶段一个请求都不发 */
    @Test public void anInvalidHeaderConfigurationLeavesTheProbeOff() throws Exception {
        String good="Bearer "+SECRET;
        String[][] bad={
                // 禁止的名字（不分大小写）：由 JDK 自己管、或者会改变连接行为
                {"Host",good},{"host",good},{"HOST",good},{"Content-Length",good},{"connection",good},{"Transfer-Encoding",good},{"Upgrade",good},{"Proxy-Connection",good},
                // 名字不在 [A-Za-z0-9-]{1,64} 里
                {"",good},{"   ",good},{"X Api",good},{"X_Api",good},{"X@Key",good},{"X-Key:",good},{repeat('a',65),good},{"中文名",good},
                // 值不合规：空的、只有空白、超过 512、含 ISO 控制字符（回车 / 换行 / 空字符 / 别的）
                {"X-Api-Token",""},{"X-Api-Token","   "},{"X-Api-Token",repeat('v',513)},{"X-Api-Token","a\r\nb"},{"X-Api-Token","a\nb"},{"X-Api-Token","a\rb"},
                {"X-Api-Token","a\0b"},{"X-Api-Token","a\u0007b"},{"X-Api-Token","a\u001Fb"},{"X-Api-Token","a\u007Fb"},{"X-Api-Token","a\u0085b"},{"X-Api-Token","a\u009Fb"},
                // 只配了值、没配名字
                {null,SECRET},{"",SECRET}};
        for(String[] one:bad){
            List<String> overrides=new ArrayList<String>();
            if(one[0]!=null){overrides.add(NAME);overrides.add(one[0]);}
            if(one[1]!=null){overrides.add(VALUE);overrides.add(one[1]);}
            assertNull("名字「"+one[0]+"」、值长度 "+one[1].length()+"：应当不装配探针",probe(overrides.toArray(new String[0])));
        }
        assertNull("只配了名字、没配值",probe(NAME,"X-Api-Token"));
        assertEquals("判定配置的阶段不发请求",0,server.hits.get());
    }

    /** 合规的边界：名字 64 个字符、值 512 个字符都收；两样都没配时照旧是不带请求头的探针 */
    @Test public void validNamesAndValuesOfTheFullLengthAreAccepted() throws Exception {
        assertNotNull(probe(NAME,repeat('a',64),VALUE,repeat('v',512)));
        assertNotNull(probe(NAME,"X-Api-Token",VALUE,SECRET));
        assertNotNull(probe(NAME,"Authorization-2",VALUE,"Bearer "+SECRET));
        assertNotNull("值里有等号、斜杠、加号这些非字母数字字符也收",probe(NAME,"X-Api-Token",VALUE,"a=b/c+d=="));
        assertNotNull("两样都没配：照旧不带请求头",probe());
        assertNull("名字 65 个字符",probe(NAME,repeat('a',65),VALUE,SECRET));
        assertNull("值 513 个字符",probe(NAME,"X-Api-Token",VALUE,repeat('v',513)));
        assertEquals("判定配置的阶段不发请求",0,server.hits.get());
        server.responder.set(echoStatus());
        assertEquals("confirmed_done",probe().probe("success","sql").state);
        assertTrue("没配就不带任何自定义的头: "+server.headers.get(0).keySet(),
                Collections.disjoint(server.headers.get(0).keySet(),Arrays.asList("authorization","x-api-token")));
    }

    /** providerState 里不留 ISO 控制字符、双向文本、零宽字符；普通字符（中文、空格、表情）照留；首尾空白去掉 */
    @Test public void providerStateLosesControlBidirectionalAndZeroWidthCharacters() {
        int[] dropped={0x0007,0x0000,0x001F,0x007F,0x009F,0x200B,0x200C,0x200D,0x200E,0x200F,0x202A,0x202B,0x202C,0x202D,0x202E,
                0x2060,0x2061,0x2062,0x2063,0x2064,0x2066,0x2067,0x2068,0x2069,0xFEFF};
        StringBuilder dirty=new StringBuilder("\u202E");
        for(int cp:dropped)dirty.appendCodePoint(cp);
        dirty.append("success");
        for(int cp:dropped)dirty.appendCodePoint(cp);
        ExternalJobProbe.Result r=ExternalJobProbe.Result.of(ExternalJobProbe.CONFIRMED_DONE,dirty.toString(),"provider_done",8L);
        assertEquals("success",r.providerState);
        for(int cp:dropped)assertFalse("U+"+Integer.toHexString(cp).toUpperCase(Locale.ROOT)+" 不能留在 providerState 里",
                r.providerState.codePoints().anyMatch(x->x==cp));
        String keep="处理中 ok "+grin();
        assertEquals(keep,ExternalJobProbe.Result.of(ExternalJobProbe.STILL_RUNNING,"   "+keep+"\t ","provider_running",8L).providerState);
        assertEquals("",ExternalJobProbe.Result.of(ExternalJobProbe.UNVERIFIABLE,null,"x",8L).providerState);
        assertEquals("",ExternalJobProbe.Result.of(ExternalJobProbe.UNVERIFIABLE,"\u200B\u202E\u0007","x",8L).providerState);
        assertEquals("中间的零宽字符去掉后前后两段接上","SUCCESS",
                ExternalJobProbe.Result.of(ExternalJobProbe.CONFIRMED_DONE,"SUCCE\u200BSS","provider_done",8L).providerState);
    }

    /** 带增补字符的长串截到 80 个代码单元：不拆开代理对；清洗在截断之前 */
    @Test public void aLongProviderStateIsCutWithoutSplittingSupplementaryCharacters() {
        StringBuilder many=new StringBuilder("x");
        for(int i=0;i<45;i++)many.append(grin());
        ExternalJobProbe.Result r=ExternalJobProbe.Result.of(ExternalJobProbe.CONFIRMED_DONE,many.toString(),"provider_done",8L);
        assertEquals(80,ExternalJobProbe.Result.MAX_PROVIDER_STATE_CHARS);
        assertEquals("截断点落在代理对中间：整个字符让出",79,r.providerState.length());
        assertEquals(many.substring(0,79),r.providerState);
        assertEquals("x + 39 个表情",40,r.providerState.codePointCount(0,r.providerState.length()));
        assertFalse("结尾不能剩半个代理对",Character.isHighSurrogate(r.providerState.charAt(r.providerState.length()-1)));
        StringBuilder forty=new StringBuilder();
        for(int i=0;i<40;i++)forty.append(grin());
        assertEquals("40 个表情正好 80 个代码单元：不截",forty.toString(),
                ExternalJobProbe.Result.of(ExternalJobProbe.CONFIRMED_DONE,forty+"x","provider_done",8L).providerState);
        String a79=repeat('a',79);
        assertEquals("先清洗再截断：前 80 个单元里的控制字符去掉之后，后面的文字补上来（补进来 1 个，凑满 80）",a79+"t",
                ExternalJobProbe.Result.of(ExternalJobProbe.CONFIRMED_DONE,a79+"\u0007"+"tail","provider_done",8L).providerState);
        assertEquals("中英文混排按代码单元算",80,
                ExternalJobProbe.Result.of(ExternalJobProbe.CONFIRMED_DONE,repeat('对',100),"provider_done",8L).providerState.length());
    }

    /** 提供方回的状态原文里夹了双向字符和控制字符：回给人的 providerState 是干净的；判定用的还是原文，清洗不会让它变成「认得的状态」 */
    @Test public void aDirtyStatusFromTheProviderComesBackCleanWithoutChangingTheVerdict() throws Exception {
        HttpExternalJobProbe probe=probe(NAME,"X-Api-Token",VALUE,SECRET);
        assertNotNull(probe);
        server.responder.set(reply(200,"{\"status\":\"\u202Esucc\u200Bess\u0007\"}"));
        ExternalJobProbe.Result done=probe.probe("external-42","sql");
        assertEquals("unverifiable",done.state);assertEquals("provider_state_unmapped",done.reason);
        assertEquals("success",done.providerState);
        server.responder.set(reply(200,"{\"status\":\"  RUNNING\u202E  \"}"));
        ExternalJobProbe.Result running=probe.probe("external-42","sql");
        assertEquals("unverifiable",running.state);assertEquals("provider_state_unmapped",running.reason);
        assertEquals("RUNNING",running.providerState);
        assertEquals(Collections.singletonList(SECRET),server.values(1,"x-api-token"));
    }

    /** /config 与 Config 工具（模型调得到）只说请求头有没有设置，不带出它的值；名字不是秘密，照常显示 */
    @Test public void theConfigViewAndTheConfigToolOnlySayThatTheHeaderIsSet() throws Exception {
        Config set=config(NAME,"Authorization",VALUE,SECRET);
        FeatureFlags flags=new FeatureFlags(set);
        String view=flags.render("job.probe.");
        assertTrue("目录里有这个键:\n"+view,view.contains(VALUE));
        assertFalse("/config 里不能有请求头的值:\n"+view,view.contains(SECRET));
        assertTrue(view,view.contains("(已设置)"));
        assertTrue("名字不是秘密，照常显示",view.contains("Authorization"));
        ToolResult viaTool=new ConfigViewTool(flags).execute(new JsonObject());   // query 为空 = 全部
        assertTrue(viaTool.output,viaTool.ok);
        assertTrue(viaTool.output,viaTool.output.contains(VALUE));
        assertFalse("Config 工具的返回里不能有请求头的值",viaTool.output.contains(SECRET));
        String unset=new FeatureFlags(config()).render(VALUE);
        assertTrue(unset,unset.contains(VALUE)&&unset.contains("(空)"));
        assertFalse(unset,unset.contains("(已设置)"));
    }

    /** SDK 控制通道的 get_settings 会把全部配置键值发给 SDK 宿主：请求头的值在那里只以 *** 出现，名字不是秘密、照常明文 */
    @Test public void theSdkSettingsDumpMasksTheHeaderValueToo() throws Exception {
        Path jarDir = temp.newFolder().toPath();
        Config set = Config.load(jarDir);
        set.set(NAME, "Authorization");
        set.set(VALUE, SECRET);
        Map<String, SdkRequestHandler> handlers = SdkControlHandlers.build(set, jarDir, jarDir, null, ProjectTrustStore.load(jarDir),
                null, null, null, Session.create(temp.newFolder().getPath(), "deepseek-v4-flash"));
        JsonObject settings = handlers.get("get_settings").handle(new JsonObject()).getAsJsonObject("settings");
        String props = settings.toString();
        assertFalse("get_settings 不能把请求头的值明文带给 SDK 宿主: " + props, props.contains(SECRET));
        assertEquals("***", settings.get(VALUE).getAsString());
        assertEquals("名字不是秘密，照常明文", "Authorization", settings.get(NAME).getAsString());
        assertTrue("别的键照旧带值", settings.has("job.probe.enabled"));
    }

    /** Accept 由探针自己带（application/json），不许由配置覆盖：配成 Accept 时不分大小写，探针整个不装配，判定配置的阶段一个请求都不发 */
    @Test public void anAcceptHeaderNameFromTheHostConfigLeavesTheProbeOff() throws Exception {
        String good="Bearer "+SECRET;
        for(String name:new String[]{"Accept","accept","ACCEPT"})
            assertNull("名字「"+name+"」：探针自己带 Accept，不许由配置覆盖",probe(NAME,name,VALUE,good));
        assertEquals("判定配置的阶段不发请求",0,server.hits.get());
    }

    private Config config(String... settings) throws IOException {
        Config c=Config.load(temp.newFolder().toPath());
        for(int i=0;i<settings.length;i+=2)c.set(settings[i],settings[i+1]);
        return c;
    }
}
