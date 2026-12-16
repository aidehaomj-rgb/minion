package com.minion.core.tools.browser;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 离线夹具服务器（内网浏览器方案 BR2）自己的用例：不要 Chrome，只用 JDK 的 HttpURLConnection 打本机回环。
 * 盯着的是三件事——夹具按类型发出去、不是夹具的一律不给、页面回传的记录取得到。
 */
public class BrowserFixtureServerTest {
    private BrowserFixtureServer server;
    private BrowserFixtureServer other;

    @After public void stop() {
        if (server != null) server.stop();
        if (other != null) other.stop();
    }

    @Test
    public void servesFixturesFromTheLoopbackAddressWithTheirContentTypes() throws Exception {
        server = BrowserFixtureServer.start();
        String url = server.url("/plain.html");
        assertTrue(url, url.startsWith("http://127.0.0.1:"));
        String[] got = get(url);
        assertEquals("200", got[0]);
        assertEquals("text/html; charset=utf-8", got[1]);
        assertTrue(got[2], got[2].contains("plain button"));
        // 四个夹具页都在，而且都不引用外网
        for (String name : new String[]{"dialog.html", "form-controls.html", "popup.html"}) {
            String[] page = get(server.url("/" + name));
            assertEquals(name + " → " + page[0], "200", page[0]);
            assertFalse(name + " 里引用了外网地址", page[2].matches("(?s).*https?://(?!127\\.0\\.0\\.1|localhost).*"));
        }
    }

    /** 只发夹具目录下一层、名字合规的文件：带路径的、带点点的、别的扩展名、不存在的，都是 404 */
    @Test
    public void anythingThatIsNotAFixtureNameIsRefused() throws Exception {
        server = BrowserFixtureServer.start();
        for (String path : new String[]{"/browser-fixtures/plain.html", "/plain.html/", "/%2e%2e/pom.xml", "/../pom.xml", "/..%5C..%5Cpom.xml",
                "/nope.html", "/plain.htmlx", "/plain.css", "/", "/__report/plain", "/plain.html/extra"}) {
            String[] got = get(server.url(path));
            assertEquals(path + " → " + got[0] + " " + got[2], "404", got[0]);
        }
        assertTrue("不存在的夹具要说清楚", get(server.url("/nope.html"))[2].contains("no such fixture"));
    }

    @Test
    public void pagesAnswerToGetOnly() throws Exception {
        server = BrowserFixtureServer.start();
        assertEquals("405", post(server.url("/plain.html"), "x".getBytes(StandardCharsets.UTF_8))[0]);
        assertEquals("405", post(server.url("/nope.html"), "x".getBytes(StandardCharsets.UTF_8))[0]);
    }

    @Test
    public void pagesReportBackThroughTheReportEndpoint() throws Exception {
        server = BrowserFixtureServer.start();
        assertEquals("200", post(server.url("/__report/smoke"), "one".getBytes(StandardCharsets.UTF_8))[0]);
        assertEquals("200", post(server.url("/__report/smoke"), "二".getBytes(StandardCharsets.UTF_8))[0]);
        assertEquals("回传按先后收", Arrays.asList("one", "二"), server.reports("smoke"));
        assertTrue("没收到过的名字是空表", server.reports("nobody").isEmpty());
        assertEquals("404", post(server.url("/__report/bad%20name"), "x".getBytes(StandardCharsets.UTF_8))[0]);
        assertEquals("404", post(server.url("/__report/"), "x".getBytes(StandardCharsets.UTF_8))[0]);
        assertEquals("回传只能 POST", "404", get(server.url("/__report/smoke"))[0]);
        server.clearReports();
        assertTrue(server.reports("smoke").isEmpty());
    }

    @Test
    public void reportBodiesAreCapped() throws Exception {
        server = BrowserFixtureServer.start();
        byte[] big = new byte[100 * 1024];
        Arrays.fill(big, (byte) 'x');
        assertEquals("200", post(server.url("/__report/big"), big)[0]);
        List<String> got = server.reports("big");
        assertEquals(1, got.size());
        assertEquals(64 * 1024, got.get(0).length());
    }

    /** 第二个主机名（localhost）= 另一个源；跨进程 iframe 的夹具要用 */
    @Test
    public void aSecondHostNameIsAnotherOrigin() throws Exception {
        server = BrowserFixtureServer.start();
        other = BrowserFixtureServer.start("localhost");
        assertTrue(other.url("/plain.html").startsWith("http://localhost:"));
        assertNotEquals(server.port(), other.port());
        String[] got = get(other.url("/plain.html"));
        assertEquals("200", got[0]);
        assertTrue(got[2].contains("plain button"));
    }

    private static final String BOUNDARY = "MinionFixtureBoundary";

    /** multipart 正文：先一个普通字段，再一个文件（内容里带换行），最后收尾 */
    private static byte[] multipart(byte[] content) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        all.write(("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\n说明\r\n"
                + "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"清单.txt\"\r\nContent-Type: text/plain\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        all.write(content);
        all.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return all.toByteArray();
    }

    /** 内网浏览器方案 BR19：上传回执——认的是 multipart 里带 filename 的那一项：名字、字节数、指纹，并记一条 upload-server */
    @Test
    public void anUploadedFileIsAnsweredWithItsNameSizeAndHash() throws Exception {
        server = BrowserFixtureServer.start();
        byte[] content = "第一行\r\n第二行\r\n".getBytes(StandardCharsets.UTF_8);
        String[] got = post(server.url("/__upload"), multipart(content), "multipart/form-data; boundary=" + BOUNDARY);
        assertEquals(got[2], "200", got[0]);
        assertTrue(String.valueOf(got[1]), got[1].startsWith("application/json"));
        com.google.gson.JsonObject reply = new com.google.gson.JsonParser().parseString(got[2]).getAsJsonObject();
        assertEquals("清单.txt", reply.get("name").getAsString());
        assertEquals("内容里的换行一个字节都不少", content.length, reply.get("size").getAsInt());
        assertEquals("text/plain", reply.get("type").getAsString());
        StringBuilder hex = new StringBuilder();
        for (byte b : java.security.MessageDigest.getInstance("SHA-256").digest(content)) hex.append(String.format("%02x", b & 0xff));
        assertEquals("指纹是收到的那些字节的", hex.toString(), reply.get("sha256").getAsString());
        assertEquals(java.util.Arrays.asList("upload-server|清单.txt|" + content.length + "|" + hex.toString()), server.reports("upload-server"));
    }

    /** 不是 multipart、或者 multipart 里没有文件：400，什么都不记 */
    @Test
    public void uploadNeedsAMultipartFilePart() throws Exception {
        server = BrowserFixtureServer.start();
        assertEquals("400", post(server.url("/__upload"), "x".getBytes(StandardCharsets.UTF_8), "text/plain")[0]);
        byte[] noFile = ("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\n说明\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);
        assertEquals("400", post(server.url("/__upload"), noFile, "multipart/form-data; boundary=" + BOUNDARY)[0]);
        assertTrue(server.reports("upload-server").isEmpty());
    }

    /** [状态码, Content-Type, 正文] */
    private static String[] get(String url) throws IOException { return send(url, null); }

    private static String[] post(String url, byte[] body) throws IOException { return send(url, body); }

    private static String[] post(String url, byte[] body, String contentType) throws IOException { return send(url, body, contentType); }

    private static String[] send(String url, byte[] body) throws IOException { return send(url, body, null); }

    private static String[] send(String url, byte[] body, String contentType) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        try {
            if (body != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                if (contentType != null) c.setRequestProperty("Content-Type", contentType);
                c.setFixedLengthStreamingMode(body.length);
                try (java.io.OutputStream out = c.getOutputStream()) { out.write(body); }
            }
            int status = c.getResponseCode();
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = "";
            if (in != null) try (InputStream reading = in) {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = reading.read(chunk)) > 0) buffer.write(chunk, 0, n);
                text = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }
            return new String[]{String.valueOf(status), c.getHeaderField("Content-Type"), text};
        } finally {
            c.disconnect();
        }
    }
}
