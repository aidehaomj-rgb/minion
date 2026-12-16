package com.minion.core.tools.browser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 测试用的离线夹具服务器（内网浏览器方案 BR2，2026-12-15）：把 {@code src/test/resources/browser-fixtures/} 下的静态页
 * 从本机回环地址的随机端口发出去。不访问外网、页面里也不引用任何外网资源。
 *
 * <pre>
 * GET  /&lt;名字&gt;.html            夹具目录下的静态页（从测试类路径读，构建时复制过来的那一份）
 * POST /__report/&lt;名字&gt;        页面脚本把「发生了什么」回传给测试（正文最多 64 KiB），测试用 {@link #reports} 取
 * GET  /__redirect?to=&lt;地址&gt;  302 到另一个夹具地址（内网浏览器方案 BR8）；只认 127.0.0.1 / localhost 上的 http 地址
 * POST /__upload              文件上传的回执（内网浏览器方案 BR19）：回 {name,size,type,sha256}，并在 reports("upload-server") 里记一条
 * </pre>
 * 只发夹具目录下一层、名字是 {@code 名字.html|css|js|csv|txt|json|png} 的文件，别的一律 404——不会把类路径上的其它东西发出去。
 * 可以用第二个主机名再起一个（{@link #start(String)}，比如 {@code localhost}）：跨进程 iframe 需要两个不同的源。
 */
final class BrowserFixtureServer {
    static final String RESOURCES = "browser-fixtures";
    private static final int MAX_REPORT = 64 * 1024;
    private static final int MAX_FIXTURE = 4 * 1024 * 1024;

    private final HttpServer server;
    private final String host;
    private final Map<String, List<String>> reports = new ConcurrentHashMap<String, List<String>>();

    private BrowserFixtureServer(String host) throws IOException {
        this.host = host;
        // 一律绑回环地址；主机名只出现在给出去的地址里（Chrome 解析 localhost 会挨个试到 127.0.0.1）
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    static BrowserFixtureServer start() throws IOException { return start("127.0.0.1"); }

    /** 换一个主机名（比如 localhost）再起一个：地址里的主机名不同，就是另一个源 */
    static BrowserFixtureServer start(String host) throws IOException { return new BrowserFixtureServer(host); }

    int port() { return server.getAddress().getPort(); }

    String url(String path) { return "http://" + host + ":" + port() + path; }

    /** 页面回传的记录（按先后） */
    List<String> reports(String name) {
        List<String> own = reports.get(name);
        return own == null ? Collections.<String>emptyList() : new ArrayList<String>(own);
    }

    void clearReports() { reports.clear(); }

    void stop() { server.stop(0); }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod()) && path.startsWith("/__report/")) {
                String name = path.substring("/__report/".length());
                if (!name.matches("[A-Za-z0-9_-]{1,40}")) { notFound(exchange, "unknown report"); return; }
                String body = new String(readBounded(exchange.getRequestBody(), MAX_REPORT), StandardCharsets.UTF_8);
                List<String> list = reports.get(name);
                if (list == null) { reports.putIfAbsent(name, Collections.synchronizedList(new ArrayList<String>())); list = reports.get(name); }
                list.add(body);
                send(exchange, 200, "text/plain; charset=utf-8", "ok".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod()) && path.equals("/__upload")) {
                handleUpload(exchange);   // 文件上传的回执（内网浏览器方案 BR19）
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                // 先把请求体读完再回 405（BR17 回归里抓到的偶发）：请求体还没到就关连接，Windows 上会把连接重置，客户端还没读到 405 就报「连接被中止」
                readBounded(exchange.getRequestBody(), MAX_REPORT);
                send(exchange, 405, "text/plain; charset=utf-8", new byte[0]);
                return;
            }
            // 302 到另一个夹具地址（内网浏览器方案 BR8：重定向到清单之外的站点之后怎么把关）。只认本机回环上的 http 地址，别的地方不去
            if (path.equals("/__redirect")) {
                String to = queryValue(exchange, "to");
                if (!to.matches("^http://(127\\.0\\.0\\.1|localhost):\\d{1,5}/[A-Za-z0-9_./?=&%-]{0,200}$")) { notFound(exchange, "redirect target must be a loopback fixture url"); return; }
                exchange.getResponseHeaders().set("Location", to);
                send(exchange, 302, "text/plain; charset=utf-8", new byte[0]);
                return;
            }
            String name = path.equals("/") ? "index.html" : path.substring(1);
            // 只认夹具目录下一层的普通文件名：不带斜杠、不带点点，免得把类路径上的别的东西发出去
            if (!name.matches("[A-Za-z0-9_.-]{1,80}\\.(html|css|js|csv|txt|json|png)")) { notFound(exchange, "not a fixture"); return; }
            URL resource = BrowserFixtureServer.class.getClassLoader().getResource(RESOURCES + "/" + name);
            if (resource == null) { notFound(exchange, "no such fixture: " + name); return; }
            URLConnection open = resource.openConnection();
            open.setUseCaches(false);
            byte[] body;
            try (InputStream in = open.getInputStream()) { body = readBounded(in, MAX_FIXTURE); }
            send(exchange, 200, contentType(name), body);
        } catch (RuntimeException broken) {
            try { send(exchange, 500, "text/plain; charset=utf-8", "fixture server error".getBytes(StandardCharsets.UTF_8)); } catch (IOException ignored) { }
        } finally {
            exchange.close();
        }
    }

    /** 查询串里某个参数的值（按 UTF-8 解码；没有是空串） */
    private static String queryValue(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (!name.equals(eq < 0 ? pair : pair.substring(0, eq))) continue;
            try { return java.net.URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1), "UTF-8"); }
            catch (java.io.UnsupportedEncodingException impossible) { return ""; }
        }
        return "";
    }

    private static void notFound(HttpExchange exchange, String why) throws IOException {
        send(exchange, 404, "text/plain; charset=utf-8", why.getBytes(StandardCharsets.UTF_8));
    }

    private static String contentType(String name) {
        String type = "application/octet-stream";
        if (name.endsWith(".html")) type = "text/html; charset=utf-8";
        else if (name.endsWith(".css")) type = "text/css; charset=utf-8";
        else if (name.endsWith(".js")) type = "application/javascript; charset=utf-8";
        else if (name.endsWith(".csv")) type = "text/csv; charset=utf-8";
        else if (name.endsWith(".txt")) type = "text/plain; charset=utf-8";
        else if (name.endsWith(".json")) type = "application/json; charset=utf-8";
        else if (name.endsWith(".png")) type = "image/png";
        return type;
    }

    /** 上传正文的上限：夹具里的文件都很小；超了只按上限内的字节算（不让它把内存吃光） */
    private static final int MAX_UPLOAD = 2 * 1024 * 1024;

    /** multipart 里带 filename 的那一项 */
    private static final class Upload {
        final String name, type;
        final byte[] bytes;
        Upload(String name, String type, byte[] bytes) { this.name = name; this.type = type; this.bytes = bytes; }
    }

    /** POST /__upload：只认 multipart/form-data 里带 filename 的那一项；别的回 400 */
    private void handleUpload(HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        String boundary = type != null && type.toLowerCase(java.util.Locale.ROOT).startsWith("multipart/form-data") ? boundaryOf(type) : null;
        byte[] body = readBounded(exchange.getRequestBody(), MAX_UPLOAD);
        Upload upload = boundary == null ? null : multipartFile(body, boundary);
        if (upload == null) {
            send(exchange, 400, "application/json; charset=utf-8", "{\"problem\":\"not a multipart file\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String sha;
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(upload.bytes);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            sha = hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 不可用", impossible); }
        StringBuilder json = new StringBuilder("{\"name\":").append(quote(upload.name)).append(",\"size\":").append(upload.bytes.length)
                .append(",\"type\":").append(quote(upload.type)).append(",\"sha256\":").append(quote(sha)).append("}");
        List<String> list = reports.get("upload-server");
        if (list == null) { reports.putIfAbsent("upload-server", Collections.synchronizedList(new ArrayList<String>())); list = reports.get("upload-server"); }
        list.add("upload-server|" + upload.name + "|" + upload.bytes.length + "|" + sha);
        send(exchange, 200, "application/json; charset=utf-8", json.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Content-Type: multipart/form-data; boundary=… 里的 boundary（带引号也认）；没有 = null */
    static String boundaryOf(String contentType) {
        for (String piece : contentType.split(";")) {
            String p = piece.trim();
            if (p.toLowerCase(java.util.Locale.ROOT).startsWith("boundary=")) {
                String b = p.substring("boundary=".length()).trim();
                return b.length() >= 2 && b.startsWith("\"") && b.endsWith("\"") ? b.substring(1, b.length() - 1) : b;
            }
        }
        return null;
    }

    /** 从 multipart 正文里取带 filename 的那一项（头是 ASCII，内容原样）；取不到 = null */
    static Upload multipartFile(byte[] body, String boundary) {
        byte[] marker = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
        int at = indexOf(body, marker, 0);
        while (at >= 0) {
            if (at + marker.length + 2 <= body.length && body[at + marker.length] == '-' && body[at + marker.length + 1] == '-') return null;   // --boundary--：结束了
            int lineEnd = indexOf(body, CRLF, at);
            int headEnd = lineEnd < 0 ? -1 : indexOf(body, DOUBLE_CRLF, lineEnd);
            if (headEnd < 0) return null;
            String head = new String(body, lineEnd + CRLF.length, headEnd - lineEnd - CRLF.length, StandardCharsets.UTF_8);
            int contentStart = headEnd + DOUBLE_CRLF.length;
            int closing = closingAt(body, marker, contentStart);
            if (closing < 0) return null;
            String name = headerValue(head, "filename");
            if (name != null) {
                String type = headerValue(head, "Content-Type");
                return new Upload(name, type == null ? "" : type, java.util.Arrays.copyOfRange(body, contentStart, closing));
            }
            at = closing + CRLF.length;
        }
        return null;
    }

    /** 从 contentStart 起，第一次出现「CRLF + 分隔行」的位置（那一项内容到此为止）；没有 = -1 */
    private static int closingAt(byte[] body, byte[] marker, int contentStart) {
        byte[] closing = new byte[CRLF.length + marker.length];
        System.arraycopy(CRLF, 0, closing, 0, CRLF.length);
        System.arraycopy(marker, 0, closing, CRLF.length, marker.length);
        return indexOf(body, closing, contentStart);
    }

    /** 头里的某个参数（filename="…" / Content-Type: …）：没有 = null */
    private static String headerValue(String head, String wanted) {
        for (String line : head.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            if (line.substring(0, colon).trim().equalsIgnoreCase(wanted)) return line.substring(colon + 1).trim();
            if (!line.substring(0, colon).trim().equalsIgnoreCase("Content-Disposition")) continue;
            for (String piece : line.substring(colon + 1).split(";")) {
                String p = piece.trim();
                int eq = p.indexOf('=');
                if (eq < 0 || !p.substring(0, eq).trim().equalsIgnoreCase(wanted)) continue;
                String v = p.substring(eq + 1).trim();
                return v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"") ? v.substring(1, v.length() - 1) : v;
            }
        }
        return null;
    }

    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] DOUBLE_CRLF = "\r\n\r\n".getBytes(StandardCharsets.UTF_8);

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = Math.max(0, from); i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) if (data[i + j] != pattern[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** JSON 字符串（转义引号、反斜杠和控制字符） */
    private static String quote(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** 最多留下 limit 字节；多出来的读完丢掉（请求体不读完就关连接，客户端可能收不到响应），但最多再多读 1 MiB */
    private static byte[] readBounded(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n, total = 0, seen = 0;
        while ((n = in.read(buffer)) > 0) {
            seen += n;
            int keep = Math.min(n, Math.max(0, limit - total));
            if (keep > 0) { out.write(buffer, 0, keep); total += keep; }
            if (seen > limit + 1024 * 1024) break;
        }
        return out.toByteArray();
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
    }
}
