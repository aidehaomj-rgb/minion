package com.minion.core.mcp;

import com.ajaxjs.mcp.common.JsonUtils;
import com.ajaxjs.mcp.protocol.McpRequest;
import com.ajaxjs.mcp.protocol.initialize.InitializeRequest;
import com.ajaxjs.mcp.protocol.initialize.InitializationNotification;
import com.fasterxml.jackson.databind.JsonNode;
import okhttp3.OkHttpClient;
import okhttp3.Response;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Streamable HTTP 传输（自有实现，2026-12-07 W10）：一次 POST 一个请求；响应要么是 JSON，要么是一段 SSE。
 * 握手响应里的 Mcp-Session-Id 之后每个请求都带；MCP-Protocol-Version 先写请求的版本、协商完写协商到的版本。
 * 握手之后另开一条 GET 事件流（服务器不支持就算了，返回 405 很常见）：服务端主动的通知与服务端请求
 * （tools/list_changed、elicitation/create）从这里来，也会夹在 POST 的 SSE 响应里。
 */
public final class McpStreamableHttpTransport extends McpHttpTransport {

    static final String SESSION_HEADER = "Mcp-Session-Id";
    static final String VERSION_HEADER = "MCP-Protocol-Version";
    private static final String ACCEPT = "application/json, text/event-stream";

    private final String endpointUrl;
    private volatile String sessionId;
    private final java.util.concurrent.atomic.AtomicBoolean streamOpened =
            new java.util.concurrent.atomic.AtomicBoolean();

    public McpStreamableHttpTransport(OkHttpClient client, String endpointUrl, Map<String, String> headers) {
        super(client, headers);
        this.endpointUrl = endpointUrl;
    }

    /** 协商到的会话标识（测试 / 诊断看） */
    public String sessionId() { return sessionId; }

    @Override public synchronized void start(Map<Long, CompletableFuture<JsonNode>> pending) {
        if (closed.get()) throw new IllegalStateException("MCP HTTP 传输已关闭");
        track(pending);
    }

    @Override public CompletableFuture<JsonNode> initialize(InitializeRequest request) {
        String body = JsonUtils.toJson(request);
        String requested = requestedVersion(body);
        okhttp3.Request.Builder post = request(endpointUrl, ACCEPT)
                .header("Content-Type", "application/json")
                .post(json(body));
        if (!requested.isEmpty()) post.header(VERSION_HEADER, requested);
        return send(post.build(), body).thenCompose(node -> {
            initialized(node.path("result").isObject() ? node.path("result") : node);
            notifyInitialized();
            return CompletableFuture.completedFuture(node);
        });
    }

    @Override public CompletableFuture<JsonNode> sendRequestWithResponse(McpRequest request) {
        requireInitialized();
        // 事件流等第一个正式请求时再开：那时协议版本已经协商完，请求头才写得全
        if (streamOpened.compareAndSet(false, true)) openEventStream();
        String body = JsonUtils.toJson(request);
        return send(withSession(request(endpointUrl, ACCEPT).header("Content-Type", "application/json")
                .post(json(body))).build(), body);
    }

    @Override public void sendRequestWithoutResponse(McpRequest request) {
        if (closed.get()) return;
        requireInitialized();
        post(withSession(request(endpointUrl, ACCEPT).header("Content-Type", "application/json")
                .post(json(JsonUtils.toJson(request)))).build(), DELIVERED);
    }

    /** 回给服务端的响应 / 通知（基类分发服务端请求后调它） */
    @Override protected void sendJson(JsonNode node) {
        if (closed.get()) return;
        String body = JsonUtils.toJson(node);
        post(withSession(request(endpointUrl, ACCEPT).header("Content-Type", "application/json")
                .post(json(body))).build(), DELIVERED);
    }

    private CompletableFuture<JsonNode> send(okhttp3.Request post, String body) {
        if (closed.get()) return failed("MCP HTTP 传输已关闭");
        CompletableFuture<JsonNode> future = new CompletableFuture<JsonNode>();
        Long id = idOf(body);
        if (id != null) saveRequest(id, future);
        // 结果就在这个 POST 的响应里：不套 30 秒，按调用方的超时加余量等；只是它等过头时只判它失败
        postRequest(post, id, new PostResponse(id));
        return future;
    }

    /** 一个 POST 的响应：不成功抛出去（在途请求随之判失败）；事件流放到后台线程读到底 */
    private final class PostResponse implements ResponseHandler {
        private final Long requestId;   // 这条事件流是给哪个请求送结果的：流断了要当场判它失败，不能挂着白等
        PostResponse(Long requestId) { this.requestId = requestId; }
        @Override public boolean handle(Response response) throws IOException {
            rejectUnlessSuccessful(response);
            String session = response.header(SESSION_HEADER);
            if (session != null && !session.trim().isEmpty()) sessionId = session;
            if (!McpSse.isEventStream(response)) {
                String text = response.body() == null ? "" : response.body().string();
                if (!text.trim().isEmpty()) dispatch(text);
                return false;
            }
            readStream(response, "minion-mcp-stream", new McpSse.Sink() {
                @Override public void event(String type, String data) { dispatch(data); }
            }, false, requestId);
            return true;
        }
    }

    private void openEventStream() {
        if (closed.get()) return;
        stream(withSession(request(endpointUrl, "text/event-stream")).get().build(), new ResponseHandler() {
            @Override public boolean handle(Response response) {
                // 405 / 404 = 服务器不提供这条流：通知与服务端请求会夹在 POST 的响应流里，不影响使用
                if (!response.isSuccessful() || !McpSse.isEventStream(response)) return false;
                readStream(response, "minion-mcp-stream", new McpSse.Sink() {
                    @Override public void event(String type, String data) { dispatch(data); }
                }, false);
                return true;
            }
        });
    }

    private void notifyInitialized() {
        if (closed.get()) return;
        String body = JsonUtils.toJson(new InitializationNotification());
        post(withSession(request(endpointUrl, ACCEPT).header("Content-Type", "application/json")
                .post(json(body))).build(), DELIVERED);
    }

    private okhttp3.Request.Builder withSession(okhttp3.Request.Builder builder) {
        String session = sessionId;
        if (session != null) builder.header(SESSION_HEADER, session);
        String version = getNegotiatedProtocolVersion();
        if (version != null && !version.isEmpty()) builder.header(VERSION_HEADER, version);
        return builder;
    }

    private static Long idOf(String body) {
        try {
            JsonNode node = JsonUtils.OBJECT_MAPPER.readTree(body);
            return node.has("id") && node.get("id").isNumber() ? node.get("id").asLong() : null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** 握手请求里客户端报的协议版本（从序列化后的报文里取；取不到就不带这个头） */
    static String requestedVersion(String body) {
        try {
            JsonNode node = JsonUtils.OBJECT_MAPPER.readTree(body);
            JsonNode version = node.path("params").path("protocolVersion");
            return version.isTextual() ? version.asText() : "";
        } catch (IOException unreadable) {
            return "";
        }
    }
}
