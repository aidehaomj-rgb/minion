package com.minion.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.SSLContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 测试用的 HTTP 版“剧本”MCP 服务器（JDK 自带的 HttpServer，可以开 HTTPS）：
 * <ul>
 *   <li>{@code /mcp}：Streamable HTTP——POST 回 JSON 或一段 SSE；GET（Accept: text/event-stream）是一条一直开着的推送流</li>
 *   <li>{@code /sse} + {@code /messages}：老版 HTTP+SSE——endpoint 事件给出 POST 地址，响应经事件流推回</li>
 * </ul>
 * 记下每个请求的头与正文；{@link #version} 是握手时回的协议版本，{@link #rejectVersions} 里的版本直接回 HTTP 400
 * （真实服务器拒绝不认识的版本就是这么做的）；工具 push 在推送流上发 tools/list_changed，工具 ask 在推送流上发
 * elicitation/create 并等客户端 POST 回答复。
 */
class ScriptedHttpMcpServer {

    static final int ELICIT_ID = 9100;
    static final String SESSION = "sess-7";

    static final class Recorded {
        final String method;
        final String path;
        final Map<String, List<String>> headers;
        final String body;

        Recorded(String method, String path, Map<String, List<String>> headers, String body) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }

        String header(String name) {
            for (Map.Entry<String, List<String>> e : headers.entrySet())
                if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) return e.getValue().get(0);
            return null;
        }
    }

    final List<Recorded> requests = new CopyOnWriteArrayList<Recorded>();
    volatile String version = "2025-06-18";
    volatile Set<String> rejectVersions = Collections.emptySet();
    /**
     * tools/call 的响应形态：json（整段 JSON）、sse（一段 SSE，夹在 POST 的响应里）、
     * sse-no-result（一段 SSE，只有一行心跳，流就结束了：结果没来）、
     * sse-hang（先发一行心跳就把流挂住 5 秒：结果永远不来，等客户端自己的超时来掐）
     */
    volatile String callReply = "json";
    /** GET 推送流收下连接之后一直不回头（网关把连接挂住了）：用例收尾时放掉 */
    volatile boolean hangStream;
    private final CompletableFuture<Void> hangGate = new CompletableFuture<Void>();
    /** endpoint 事件给出的消息端点（老版 SSE）：缺省是同源的相对地址；用例可以换成别处的地址 */
    volatile String endpoint = "/messages?sessionId=s1";
    private volatile boolean pushed;
    private HttpServer server;
    private volatile OutputStream stream;
    private final CompletableFuture<OutputStream> streamReady = new CompletableFuture<OutputStream>();
    private volatile CompletableFuture<String> elicitationReply;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "scripted-http");
        t.setDaemon(true);
        return t;
    });

    String url(String path) {
        return (server instanceof HttpsServer ? "https://" : "http://") + "127.0.0.1:"
                + server.getAddress().getPort() + path;
    }

    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mount();
    }

    void startTls(SSLContext context) throws IOException {
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ((HttpsServer) server).setHttpsConfigurator(new HttpsConfigurator(context));
        mount();
    }

    private void mount() {
        server.createContext("/mcp", this::streamable);
        server.createContext("/sse", ex -> {
            record(ex, "");
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            OutputStream os = ex.getResponseBody();
            opened(os);
            os.write(("event: endpoint\r\ndata: " + endpoint + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            os.flush();   // 流一直开着，不关
        });
        server.createContext("/messages", ex -> {
            Recorded r = record(ex, null);
            ex.sendResponseHeaders(202, -1);
            ex.close();
            try {
                String reply = answer(r);   // 老版：响应经事件流推回
                if (reply != null) push(reply);
            } catch (Exception failed) {
                System.err.println("scripted-http /messages: " + failed);
            }
        });
        server.setExecutor(pool);
        server.start();
    }

    private void streamable(HttpExchange ex) throws IOException {
        Recorded r = record(ex, null);
        try {
            if ("GET".equals(r.method)) {
                openStream(ex);
                return;
            }
            if (r.header("Mcp-Session-Id") != null && !SESSION.equals(r.header("Mcp-Session-Id"))) {
                send(ex, 404, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":" + idOf(r.body)
                        + ",\"error\":{\"code\":-32000,\"message\":\"session not found\"}}", false);
                return;
            }
            String reply;
            try {
                reply = answer(r);
            } catch (Rejected refused) {
                send(ex, 400, "application/json", refused.getMessage(), false);
                return;
            } catch (Exception waiting) {
                send(ex, 200, "application/json", error(idOf(r.body), waiting.getMessage()), false);
                return;
            }
            if (reply == null) {
                ex.sendResponseHeaders(202, -1);
                return;
            }
            // 会话标识只在握手响应里给（标准做法：之后的请求自己带上）
            boolean initialize = r.body.contains("\"initialize\"");
            boolean call = r.body.contains("\"tools/call\"");
            if (call && "sse".equals(callReply))
                send(ex, 200, "text/event-stream", "event: message\r\ndata: " + reply + "\r\n\r\n", false);
            else if (call && "sse-no-result".equals(callReply))
                send(ex, 200, "text/event-stream", ": working\n\n", false);
            else if (call && "sse-hang".equals(callReply)) {
                holdStreamOpen(ex);
                return;
            } else
                send(ex, 200, "application/json", reply, initialize);
        } finally {
            if (!"GET".equals(r.method)) ex.close();
        }
    }

    private void openStream(HttpExchange ex) throws IOException {
        if (hangStream) {
            try { hangGate.get(30, TimeUnit.SECONDS); }   // 连接收下了，一个字都不回
            catch (Exception leaving) { /* 用例收尾 / 超时 */ }
            return;
        }
        boolean eventStream = rAcceptsStream(ex);
        if (!eventStream) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        opened(os);
        os.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
        os.flush();   // 流一直开着，不关
    }

    /** 回一段事件流，只发一行心跳就挂住：结果不来 */
    private static void holdStreamOpen(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        os.write(": working\n\n".getBytes(StandardCharsets.UTF_8));
        os.flush();
        try { Thread.sleep(5_000); } catch (InterruptedException leaving) { Thread.currentThread().interrupt(); }
    }

    private static boolean rAcceptsStream(HttpExchange ex) {
        String accept = ex.getRequestHeaders().getFirst("Accept");
        return accept != null && accept.contains("text/event-stream");
    }

    private static void send(HttpExchange ex, int status, String contentType, String body, boolean withSession)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        if (withSession) ex.getResponseHeaders().set("Mcp-Session-Id", SESSION);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    /** POST 的正文 → 要回的 JSON-RPC 报文（通知回 null）；副作用：记下客户端的答复、推送通知、等服务端请求的答复 */
    private String answer(Recorded r) throws Exception {
        String body = r.body;
        String id = idOf(body);
        if (!body.contains("\"method\"")) {
            accept(body);
            return null;
        }
        if (body.contains("\"initialize\"")) {
            String requested = "";
            try {
                requested = new JsonParser().parse(body).getAsJsonObject().getAsJsonObject("params")
                        .get("protocolVersion").getAsString();
            } catch (RuntimeException none) { /* 没带版本 */ }
            if (rejectVersions.contains(requested))
                throw new Rejected("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32602,\"message\":\"Unsupported protocol version: "
                        + requested + "\"}}");
            return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"" + version + "\","
                    + "\"capabilities\":{\"tools\":{},\"elicitation\":{}},\"serverInfo\":{\"name\":\"http-scripted\",\"version\":\"1.0\"}}}";
        }
        if (body.contains("\"notifications/initialized\"")) return null;
        if (body.contains("\"tools/list\"")) {
            String tools = tool("echo") + "," + tool("push") + "," + tool("ask") + "," + tool("sleep");
            if (pushed) tools += "," + tool("late_tool");
            return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[" + tools + "]}}";
        }
        if (body.contains("\"tools/call\"")) {
            String name = toolName(body);
            if ("push".equals(name)) {
                pushToolsChanged();
                return text(id, "refreshed");
            }
            if ("ask".equals(name)) {
                CompletableFuture<String> reply = new CompletableFuture<String>();
                elicitationReply = reply;
                push("{\"jsonrpc\":\"2.0\",\"id\":" + ELICIT_ID + ",\"method\":\"elicitation/create\",\"params\":"
                        + "{\"message\":\"请填写\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{"
                        + "\"name\":{\"type\":\"string\",\"title\":\"名称\"},\"count\":{\"type\":\"integer\",\"title\":\"数量\"},"
                        + "\"token\":{\"type\":\"string\",\"format\":\"password\",\"title\":\"令牌\"}},\"required\":[\"name\"]}}}");
                JsonObject response = new JsonParser().parse(reply.get(30, TimeUnit.SECONDS)).getAsJsonObject();
                if (response.has("error"))
                    return text(id, "error=" + response.getAsJsonObject("error").get("message").getAsString());
                JsonObject result = response.getAsJsonObject("result");
                return text(id, "action=" + result.get("action").getAsString()
                        + (result.has("content") ? ";content=" + result.get("content").toString() : ""));
            }
            if ("sleep".equals(name)) {
                Thread.sleep(1500);
                return text(id, "woke");
            }
            return text(id, "echo");
        }
        return null;
    }

    /** 客户端回给我们的答复（对 elicitation/create 的响应）：转给在等的那次 tools/call */
    private void accept(String body) {
        if (!body.contains("\"id\":" + ELICIT_ID)) return;
        CompletableFuture<String> waiting = elicitationReply;
        if (waiting != null) waiting.complete(body);
    }

    private void opened(OutputStream os) {
        stream = os;
        streamReady.complete(os);
    }

    /** 往推送流上写一个 message 事件 */
    void push(String json) throws IOException {
        OutputStream os = stream;
        if (os == null) throw new IOException("推送流还没建立");
        synchronized (this) {
            os.write(("event: message\r\ndata: " + json + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
    }

    /** 服务端主动：清单多了一个 late_tool，并在推送流上发 tools/list_changed */
    void pushToolsChanged() throws IOException {
        pushed = true;
        push("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
    }

    /** 等推送流建立（客户端在第一个正式请求时才开它） */
    void awaitStream(long timeoutMs) throws Exception {
        streamReady.get(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** 推送流被客户端开了几次（GET + Accept: text/event-stream） */
    long streamCount() {
        return requests.stream().filter(r -> "GET".equals(r.method) && r.header("Accept") != null
                && r.header("Accept").contains("text/event-stream")).count();
    }

    /** 服务端把推送流关了（网关超时、服务重启） */
    void breakStream() throws IOException {
        OutputStream os = stream;
        if (os != null) os.close();
    }

    List<Recorded> posts(String contains) {
        List<Recorded> out = new ArrayList<Recorded>();
        for (Recorded r : requests)
            if ("POST".equals(r.method) && (contains == null || r.body.contains(contains))) out.add(r);
        return out;
    }

    Recorded last(Predicate<Recorded> match) {
        Recorded found = null;
        for (Recorded r : requests) if (match.test(r)) found = r;
        return found;
    }

    void stop() {
        hangGate.complete(null);
        try {
            breakStream();
        } catch (IOException ignored) { }
        if (server != null) server.stop(0);
        pool.shutdownNow();
    }

    private Recorded record(HttpExchange ex, String body) throws IOException {
        if (body == null) body = readBody(ex);
        Recorded r = new Recorded(ex.getRequestMethod(), ex.getRequestURI().toString(),
                new HashMap<String, List<String>>(ex.getRequestHeaders()), body);
        requests.add(r);
        return r;
    }

    private static String readBody(HttpExchange ex) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = ex.getRequestBody()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String idOf(String body) {
        int i = body.indexOf("\"id\":");
        if (i < 0) return "0";
        int j = i + 5;
        while (j < body.length() && Character.isDigit(body.charAt(j))) j++;
        return body.substring(i + 5, j);
    }

    private static String toolName(String body) {
        try {
            return new JsonParser().parse(body).getAsJsonObject().getAsJsonObject("params").get("name").getAsString();
        } catch (RuntimeException none) {
            return "";
        }
    }

    private static String tool(String name) {
        return "{\"name\":\"" + name + "\",\"description\":\"" + name + "\",\"inputSchema\":{\"type\":\"object\"}}";
    }

    private static String text(String id, String value) {
        JsonObject part = new JsonObject();
        part.addProperty("type", "text");
        part.addProperty("text", value);
        JsonArray content = new JsonArray();
        content.add(part);
        JsonObject result = new JsonObject();
        result.add("content", content);
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.addProperty("id", Integer.parseInt(id));
        response.add("result", result);
        return response.toString();
    }

    private static String error(String id, String message) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32603,\"message\":\"" + message + "\"}}";
    }

    /** 握手被拒：回 HTTP 400 */
    private static final class Rejected extends Exception {
        Rejected(String body) { super(body); }
    }
}
