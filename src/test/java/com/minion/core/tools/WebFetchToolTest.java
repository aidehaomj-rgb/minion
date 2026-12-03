package com.minion.core.tools;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.Buffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class WebFetchToolTest {

    private MockWebServer server;
    private WebFetchTool tool;

    @Before
    public void setup() throws Exception {
        server = new MockWebServer();
        server.start();
        // MockWebServer 绑定 127.0.0.1：SSRF 防护默认拦截回环地址，测试用放行构造
        tool = new WebFetchTool(true);
    }

    @After
    public void teardown() throws Exception { server.shutdown(); }

    private JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    /** mockwebserver 3.14 无 setBody(byte[])，用 okio Buffer 包原始字节（保证线上字节不被改写） */
    private static MockResponse bodyWithBytes(byte[] bytes) {
        return new MockResponse().setBody(new Buffer().write(bytes));
    }

    @Test
    public void fetch_stripsHtml() throws Exception {
        server.enqueue(new MockResponse().setBody(
                "<html><head><title>测试页</title></head><body><h1>标题</h1><p>正文内容</p></body></html>"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/page").toString() + "\"}"));
        assertTrue(r.ok);
        assertTrue(r.output.contains("测试页"));
        assertTrue(r.output.contains("正文内容"));
        assertFalse(r.output.contains("<h1>"));
    }

    @Test
    public void fetch_404_returnsError() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(404));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/nope").toString() + "\"}"));
        assertFalse(r.ok);
    }

    /** 2026-12-03：User-Agent 可配（tools.webfetch.userAgent，默认 minion/0.1）——个别站点对非浏览器 UA 返回 403 */
    @Test
    public void userAgent_isConfigurableAndDefaultsToMinion() throws Exception {
        assertEquals("minion/0.1", tool.userAgent());
        server.enqueue(new MockResponse().setBody("<html><body><p>一</p></body></html>"));
        tool.execute(args("{\"url\":\"" + server.url("/a").toString() + "\"}"));
        assertEquals("minion/0.1", server.takeRequest().getHeader("User-Agent"));

        tool.setUserAgent("Mozilla/5.0 (Windows NT 6.1) minion");
        server.enqueue(new MockResponse().setBody("<html><body><p>二</p></body></html>"));
        tool.execute(args("{\"url\":\"" + server.url("/b").toString() + "\"}"));
        assertEquals("Mozilla/5.0 (Windows NT 6.1) minion", server.takeRequest().getHeader("User-Agent"));

        tool.setUserAgent("   ");   // 空白不生效
        assertEquals("Mozilla/5.0 (Windows NT 6.1) minion", tool.userAgent());
    }

    @Test
    public void fetch_badUrl_returnsError() throws Exception {
        ToolResult r = tool.execute(args("{\"url\":\"not-a-url\"}"));
        assertFalse(r.ok);
    }

    @Test
    public void fetch_truncatesLongContent() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 2000; i++) sb.append("content text ");
        server.enqueue(new MockResponse().setBody(sb.toString()));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/big").toString() + "\"}"));
        assertTrue(r.ok);
        assertTrue(r.output.contains("内容过长已截断"));
        assertTrue(r.output.length() <= 20000 + 20);
    }

    @Test
    public void fetch_stripsScriptStyle() throws Exception {
        server.enqueue(new MockResponse().setBody(
                "<html><head><style>body{color:red}</style><script>var x=1;</script></head>" +
                "<body><p>可见文本</p></body></html>"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/page2").toString() + "\"}"));
        assertTrue(r.ok);
        assertFalse(r.output.contains("color:red"));
        assertFalse(r.output.contains("var x"));
        assertTrue(r.output.contains("可见文本"));
    }

    @Test
    public void fetch_missingUrl_returnsError() throws Exception {
        ToolResult r = tool.execute(args("{}"));
        assertFalse(r.ok);
        assertTrue(r.output.contains("缺少 url 参数"));
    }

    /** S1：SSRF 防护默认拦截 loopback/link-local/私有网段（含 metadata IP）与 localhost */
    @Test
    public void ssrf_blocksPrivateHosts() throws Exception {
        WebFetchTool strict = new WebFetchTool(); // 默认拦截
        assertFalse(strict.execute(args("{\"url\":\"http://127.0.0.1/x\"}")).ok);
        assertFalse(strict.execute(args("{\"url\":\"http://localhost/x\"}")).ok);
        assertFalse(strict.execute(args("{\"url\":\"http://169.254.169.254/latest/meta-data/\"}")).ok);
        assertFalse(strict.execute(args("{\"url\":\"http://10.0.0.1/x\"}")).ok);
        assertFalse(strict.execute(args("{\"url\":\"http://172.16.1.1/x\"}")).ok);
        assertFalse(strict.execute(args("{\"url\":\"http://192.168.1.1/x\"}")).ok);
        assertTrue(strict.execute(args("{\"url\":\"http://127.0.0.1/x\"}")).output.contains("SSRF"));
        // 放行构造不拦截回环地址：连接 127.0.0.1 空端口失败是网络层错误而非 SSRF 拦截
        ToolResult allowed = new WebFetchTool(true).execute(args("{\"url\":\"http://127.0.0.1:1/x\"}"));
        assertFalse(allowed.ok);
        assertFalse(allowed.output.contains("SSRF"));
    }

    /** S1：公网 URL 不受 SSRF 拦截影响（正常路径返回抓取失败而非 SSRF 错误） */
    @Test
    public void ssrf_allowsPublicHosts() throws Exception {
        WebFetchTool strict = new WebFetchTool();
        ToolResult r = strict.execute(args("{\"url\":\"http://example.invalid/x\"}"));
        assertFalse(r.ok);
        assertFalse(r.output.contains("SSRF")); // 域名解析失败是网络层错误，不是被防护拦截
    }

    /** Task5：GBK 页面按 Content-Type 头 charset 解码 */
    @Test
    public void gbkPageDecodedByHeader() throws Exception {
        String html = "<html><body>中文标题</body></html>";
        server.enqueue(bodyWithBytes(html.getBytes(Charset.forName("GBK")))
                .addHeader("Content-Type", "text/html; charset=GBK"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/").toString() + "\"}"));
        assertTrue(r.output, r.output.contains("中文标题"));
    }

    /** Task5：无头 charset 时按 HTML meta charset 声明解码 */
    @Test
    public void gbkPageDecodedByMeta() throws Exception {
        String html = "<html><head><meta charset=\"gb2312\"></head><body>查询结果</body></html>";
        server.enqueue(bodyWithBytes(html.getBytes(Charset.forName("GBK")))
                .addHeader("Content-Type", "text/html"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/").toString() + "\"}"));
        assertTrue(r.output, r.output.contains("查询结果"));
    }

    /** Task5：无 charset 声明的 UTF-8 页面回退解码不受影响 */
    @Test
    public void utf8PageWithoutDeclStillWorks() throws Exception {
        server.enqueue(bodyWithBytes("<html><body>正常内容</body></html>".getBytes(StandardCharsets.UTF_8))
                .addHeader("Content-Type", "text/html"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/").toString() + "\"}"));
        assertTrue(r.output, r.output.contains("正常内容"));
    }

    /** 2026-11-29 用户实测：200KB 以上、头部脚本占大半的页面。旧实现 Content-Length>200KB 直接拒绝，或只读前 40KB
     *  得到半截脚本；现在整页读完，正文和链接都在 */
    @Test
    public void bigPageWithHeadScripts_isReadable() throws Exception {
        StringBuilder sb = new StringBuilder("<html><head><title>资讯列表</title>");
        for (int i = 0; i < 8000; i++) sb.append("<script>var a").append(i).append("=1;</script>");
        sb.append("</head><body><h3><a href=\"/news/7\">黄埔山姆提前封顶</a></h3><p>摘要：提前两个月封顶。</p></body></html>");
        server.enqueue(new MockResponse().setBody(sb.toString()).addHeader("Content-Type", "text/html; charset=utf-8"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/list").toString() + "\"}"));
        assertTrue(r.output, r.ok);
        assertFalse(r.output.contains("内容过长已截断"));
        assertTrue(r.output, r.output.contains("[黄埔山姆提前封顶](" + server.url("/news/7") + ")\n摘要：提前两个月封顶。"));
        assertFalse(r.output, r.output.contains("var a"));
    }

    /** 相对链接按跟随重定向之后的最终地址补全 */
    @Test
    public void relativeLinksUseTheAddressAfterRedirects() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", "/final/page.html"));
        server.enqueue(new MockResponse().setBody("<html><body><a href=\"other.html\">其它</a></body></html>")
                .addHeader("Content-Type", "text/html"));
        ToolResult r = tool.execute(args("{\"url\":\"" + server.url("/start").toString() + "\"}"));
        assertTrue(r.output, r.ok);
        assertTrue(r.output, r.output.contains("[其它](" + server.url("/final/other.html") + ")"));
    }
}
