package com.minion.core.tools.knowledge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.agent.StopGate;
import com.minion.core.agent.ToolExecutionGuard;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.tools.IntranetWebFetchPolicy;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 路线图 T19 / 三批 B2：SiteSearch——白名单限速抓取、GBK/GB18030 解码、robots、深度与页数上限、中断、离线检索、默认关。 */
public class SiteSearchToolTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static HttpServer server;
    private static int port;
    private static final AtomicInteger HITS = new AtomicInteger();

    @BeforeClass public static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", (HttpHandler) SiteSearchToolTest::route);
        server.start();
    }
    @AfterClass public static void stop() { server.stop(0); }

    private static String base() { return "http://127.0.0.1:" + port; }

    private static void route(HttpExchange exchange) throws java.io.IOException {
        HITS.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        if ("/slow".equals(path)) try { Thread.sleep(3000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        if ("/redirect".equals(path)) send(exchange, 302, "text/html", null, "/policy/a");
        else if ("/redirect-out".equals(path)) send(exchange, 302, "text/html", null, "http://10.9.9.9/secret");
        else if ("/bin".equals(path)) send(exchange, 200, "application/octet-stream", new byte[] {1, 2, 3}, null);
        else if ("/robots.txt".equals(path)) send(exchange, 200, "text/plain", "User-agent: *\nDisallow: /blocked   # 机密栏目\n\nUser-agent: BadBot\nDisallow: /\n".getBytes("UTF-8"), null);
        else if ("/blocked".equals(path)) send(exchange, 200, "text/html; charset=utf-8", "<html><title>机密</title><body>被禁止收录的内容</body></html>".getBytes("UTF-8"), null);
        else if ("/policy/a".equals(path)) send(exchange, 200, "text/html",
                ("<html><head><meta charset=\"gbk\"><title>请假制度</title></head><body><script>var x = 1;</script><p>请假制度：年度假十五天。</p>"
                        + "<a href=\"/policy/b\">报销</a><a href=\"/policy/a#顶部\">顶部</a><a href=\"http://10.9.9.9/x\">别的站</a></body></html>").getBytes("GBK"), null);
        else if ("/policy/b".equals(path)) send(exchange, 200, "text/html",
                "<html><body><h1>报销制度</h1><p>差旅费&nbsp;实报实销&#65292;凭票报销。</p></body></html>".getBytes(Charset.forName("GB18030")), null);
        else if (path.matches("/d[1-5]")) {
            int i = Integer.parseInt(path.substring(2));
            send(exchange, 200, "text/html; charset=utf-8",
                    ("<html><body>第" + "一二三四五".charAt(i - 1) + "层内容" + (i < 5 ? "<a href=\"/d" + (i + 1) + "\">下一层</a>" : "") + "</body></html>").getBytes("UTF-8"), null);
        } else send(exchange, 200, "text/html; charset=utf-8",
                ("<html><head><title>制度库首页</title></head><body>科室规章制度汇编。<a href=\"/policy/a\">请假</a><a href=\"policy/b\">报销</a>"
                        + "<a href=\"/blocked\">机密</a><a href=\"/redirect\">跳转</a><a href=\"/bin\">附件</a></body></html>").getBytes("UTF-8"), null);
    }

    private static void send(HttpExchange exchange, int code, String type, byte[] body, String location) throws java.io.IOException {
        exchange.getResponseHeaders().add("Content-Type", type);
        if (location != null) exchange.getResponseHeaders().add("Location", location);
        if (code >= 300 && code < 400) { exchange.sendResponseHeaders(code, -1); exchange.close(); return; }
        exchange.sendResponseHeaders(code, body.length);
        try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
    }

    private static JsonObject args(String action, String... pairs) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private SiteSearchTool tool(long hostIntervalMs) throws Exception {
        return new SiteSearchTool(new Workspace(tmp.getRoot().toString()), Config.load(tmp.getRoot().toPath()),
                new IntranetWebFetchPolicy("127.0.0.1"), hostIntervalMs);
    }

    @Test public void crawlsAllowlistedPagesDecodesGbkAndGb18030AndBuildsASearchableIndex() throws Exception {
        SiteSearchTool tool = tool(0);
        ToolResult refresh = tool.execute(args("refresh", "urls", base() + "/"));
        assertTrue(refresh.output, refresh.ok);
        assertTrue(refresh.output, refresh.output.contains("抓取 4 页") && refresh.output.contains("新增 3、") && refresh.output.contains("重复 1")
                && refresh.output.contains("索引共 3 页"));   // 首页、请假、报销；/redirect 指向已抓过的页面
        assertTrue(refresh.output, refresh.output.contains("跳过 2"));                                          // robots 禁止的 /blocked、非网页的 /bin

        ToolResult leave = tool.execute(args("search", "query", "请假制度"));
        assertTrue(leave.output, leave.output.contains("请假制度") && leave.output.contains(base() + "/policy/a"));
        assertTrue("GBK 页面按 meta 声明解码，脚本内容不进正文", leave.output.contains("年度假十五天") && !leave.output.contains("var x"));
        ToolResult expense = tool.execute(args("search", "query", "报销"));
        assertTrue("没有声明编码的 GB18030 页面按内容探测解码", expense.output.contains("实报实销，凭票报销"));
        assertTrue(expense.output, expense.output.contains(base() + "/policy/b"));
        assertTrue("非白名单主机的链接不抓", tool.execute(args("status")).output.contains("3 个页面有记录"));
        assertTrue("robots 禁止的页面不入索引", tool.execute(args("search", "query", "被禁止收录")).output.contains("没有匹配"));
        assertTrue("重复刷新只报未变", tool.execute(args("refresh", "urls", base() + "/")).output.contains("未变 3"));
    }

    @Test public void aRedirectOutsideTheAllowlistDropsTheWholePage() throws Exception {
        ToolResult r = tool(0).execute(args("refresh", "urls", base() + "/redirect-out"));
        assertTrue(r.output, r.ok && r.output.contains("抓取 0 页") && r.output.contains("跳过 1"));
    }

    @Test public void depthAndPageBudgetsBoundTheCrawl() throws Exception {
        SiteSearchTool tool = tool(0);
        tool.execute(args("refresh", "urls", base() + "/d1"));
        assertTrue("第四层（深度 3）还在范围内", tool.execute(args("search", "query", "第四层内容")).output.contains(base() + "/d4"));
        assertFalse("第五层超出深度上限", tool.execute(args("search", "query", "第五层内容")).output.contains(base() + "/d5"));
        Path fresh = tmp.newFolder("limited").toPath();                      // 另一个工作区：索引互不影响
        SiteSearchTool limited = new SiteSearchTool(new Workspace(fresh.toString()), Config.load(fresh), new IntranetWebFetchPolicy("127.0.0.1"), 0);
        ToolResult two = limited.execute(args("refresh", "urls", base() + "/d1", "maxPages", "2"));
        assertTrue(two.output, two.output.contains("抓取 2 页") && two.output.contains("索引共 2 页")
                && !limited.execute(args("search", "query", "第三层内容")).output.contains(base() + "/d3"));
    }

    @Test public void requestsToOneHostAreRateLimited() throws Exception {
        int before = HITS.get();
        long start = System.nanoTime();
        tool(300).execute(args("refresh", "urls", base() + "/policy/a", "maxPages", "1"));
        long elapsed = (System.nanoTime() - start) / 1000000;
        assertEquals("robots.txt + 页面本身 = 2 次请求", 2, HITS.get() - before);
        assertTrue("两次请求之间至少间隔 300ms，实际 " + elapsed + "ms", elapsed >= 280);
    }

    @Test public void interruptingTheCrawlStopsItAndKeepsWhatWasFetched() throws Exception {
        SiteSearchTool tool = tool(0);
        tool.execute(args("refresh", "urls", base() + "/policy/b", "maxPages", "1"));   // 先抓一页，证明中断不会毁掉它
        final ToolResult[] outcome = new ToolResult[1];
        Thread crawl = new Thread(() -> { try { outcome[0] = tool.execute(args("refresh", "urls", base() + "/slow," + base() + "/policy/a")); } catch (Exception e) { outcome[0] = ToolResult.error(e.toString()); } });
        crawl.start();
        Thread.sleep(600);
        crawl.interrupt();
        crawl.join(15000);
        assertFalse("中断后应尽快结束", crawl.isAlive());
        assertTrue(outcome[0].output, outcome[0].ok && outcome[0].output.contains("中途停止"));
        assertTrue("中断前抓到的页面仍在索引里", tool.execute(args("search", "query", "报销")).output.contains(base() + "/policy/b"));
    }

    @Test public void theSiteBeingDownNeitherBreaksSearchNorDestroysTheIndex() throws Exception {
        SiteSearchTool tool = tool(0);
        tool.execute(args("refresh", "urls", base() + "/policy/b", "maxPages", "1"));
        Path other = tmp.newFolder("other").toPath();
        SiteSearchTool elsewhere = new SiteSearchTool(new Workspace(other.toString()), Config.load(other), new IntranetWebFetchPolicy("127.0.0.1"), 0);
        ToolResult failed = elsewhere.execute(args("refresh", "urls", "http://127.0.0.1:1/policy/b"));   // 没人监听的端口
        assertTrue(failed.output, failed.ok && failed.output.contains("失败 1") && failed.output.contains("索引共 0 页"));
        assertTrue("旧索引不受影响", tool.execute(args("search", "query", "报销")).output.contains(base() + "/policy/b"));
    }

    @Test public void metadataIsConservativeAndTheToolIsOffByDefault() throws Exception {
        SiteSearchTool tool = tool(0);
        assertTrue(tool.isHighRisk(args("refresh")));
        assertFalse(tool.isHighRisk(args("search")));
        assertTrue(ToolExecutionGuard.readOnly("SiteSearch", args("search")) && ToolExecutionGuard.readOnly("SiteSearch", args("status")));
        assertFalse(ToolExecutionGuard.readOnly("SiteSearch", args("refresh")));
        assertFalse("抓网页不是对用户文件的变更", StopGate.mutationEvidence("SiteSearch", args("refresh")));
        Config config = Config.load(tmp.newFolder("cfg").toPath());
        assertFalse(config.knowledgeSiteEnabled());
        assertTrue(config.knowledgeSiteUrls().isEmpty());
        assertTrue(FeatureFlags.known("knowledge.site.enabled") && FeatureFlags.known("knowledge.site.urls"));
        assertTrue("没配白名单就不抓", new SiteSearchTool(new Workspace(tmp.getRoot().toString()), config, new IntranetWebFetchPolicy(""), 0)
                .execute(args("refresh", "urls", base() + "/")).output.contains("白名单"));
        assertTrue(tool.execute(args("search", "query", " ")).output.contains("需要 query"));
        assertTrue(tool.execute(JsonParser.parseString("{\"action\":\"graph\"}").getAsJsonObject()).output.contains("refresh / search / status"));
    }

    @Test public void urlsAreNormalizedAndRobotsRulesAreParsed() {
        assertEquals("http://example.com/a", SiteSearchTool.normalize(null, "HTTP://Example.COM:80/a#x"));
        assertEquals("相对链接按当前页解析", base() + "/", SiteSearchTool.normalize(base() + "/x/y", "../"));
        assertEquals("http://example.com/p?q=1", SiteSearchTool.normalize("http://example.com/", "/p?q=1#frag"));
        assertNull(SiteSearchTool.normalize(null, "ftp://example.com/x"));
        assertNull(SiteSearchTool.normalize(null, "not a url"));
        List<String> rules = SiteSearchTool.robotsRules("User-agent: *\nDisallow: /blocked # 机密\nDisallow:\nAllow: /open\n\nUser-agent: BadBot\nDisallow: /\n");
        assertEquals(java.util.Collections.singletonList("/blocked"), rules);
        assertTrue(SiteSearchTool.disallowed(rules, "/blocked/item"));
        assertFalse("别的组的 Disallow 不算到自己头上", SiteSearchTool.disallowed(rules, "/"));
        assertFalse(SiteSearchTool.disallowed(rules, "/open"));
    }

    @Test public void htmlIsTurnedIntoTextLinksAndTitle() {
        String html = "<html><head><title>标题 &amp; 副标题</title><style>p{}</style></head><body><!-- 注释 -->"
                + "<h1>一、总则</h1><p>甲&nbsp;&lt;b&gt;&#20013;</p><script>steal()</script><a class=\"x\" href='/a?x=1'>A</a><A HREF=\"b.html\">B</A></body></html>";
        assertEquals("标题 & 副标题", HtmlText.title(html));
        assertEquals("一、总则\n甲 <b>中\nA B", HtmlText.text(html));
        assertEquals(java.util.Arrays.asList("/a?x=1", "b.html"), HtmlText.links(html));
        assertEquals("GBK", HtmlText.declaredCharset(null, "<html><head><meta content=\"text/html; charset=GBK\" http-equiv=\"Content-Type\"></head>".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        assertEquals("utf-8", HtmlText.declaredCharset("text/html; charset=\"utf-8\"", new byte[0]));
    }

    @Test public void snapshotsLiveUnderTheSessionDirectory() throws Exception {
        SiteSearchTool tool = tool(0);
        tool.execute(args("refresh", "urls", base() + "/policy/b", "maxPages", "1"));
        Path session = tmp.getRoot().toPath().resolve(".session");
        List<String> names = new ArrayList<String>();
        for (Path p : Files.list(session).toArray(Path[]::new)) names.add(p.getFileName().toString());
        assertTrue(names.toString(), names.contains("site-meta.json") && names.contains("site-index.json") && names.contains("site-cache"));
        assertEquals(1, Files.list(session.resolve("site-cache")).count());
    }
}
