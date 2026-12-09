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
import java.util.concurrent.TimeUnit;

/**
 * 老版 HTTP+SSE 传输（自有实现，2026-12-07 W10）：先 GET 一条事件流，服务端用 {@code endpoint} 事件告诉消息端点，
 * 之后请求 POST 到那个端点（回 202），响应与通知都从事件流回来。库里的实现发请求不带自定义头，
 * 内网网关要的 Authorization / 网关头加不上，这里每个请求都带。事件流断了就算连接断开。
 */
public final class McpLegacySseTransport extends McpHttpTransport {

    private static final String ACCEPT = "application/json";

    private final String sseUrl;
    /** 服务端给出的消息端点（endpoint 事件） */
    private final CompletableFuture<String> endpoint = new CompletableFuture<String>();

    public McpLegacySseTransport(OkHttpClient client, String sseUrl, Map<String, String> headers) {
        super(client, headers);
        this.sseUrl = sseUrl;
    }

    @Override public synchronized void start(Map<Long, CompletableFuture<JsonNode>> pending) {
        if (closed.get()) throw new IllegalStateException("MCP SSE 传输已关闭");
        setPendingRequests(pending);
        stream(request(sseUrl, "text/event-stream").get().build(), new ResponseHandler() {
            @Override public boolean handle(Response response) throws IOException {
                try {
                    rejectUnlessSuccessful(response);
                } catch (IOException handshake) {
                    endpoint.completeExceptionally(handshake);
                    throw handshake;
                }
                if (!McpSse.isEventStream(response)) {
                    IOException notSse = new IOException("SSE 握手失败：响应不是 text/event-stream");
                    endpoint.completeExceptionally(notSse);
                    throw notSse;
                }
                readStream(response, "minion-mcp-sse", new McpSse.Sink() {
                    @Override public void event(String type, String data) { onEvent(type, data); }
                }, true);
                return true;
            }
        });
    }

    private void onEvent(String type, String data) {
        if ("endpoint".equals(type)) {
            try {
                java.net.URI base = java.net.URI.create(sseUrl);
                java.net.URI target = base.resolve(data.trim());
                // 消息端点必须与 SSE 地址同源（2026-12-09 审计 P1 #19）：之后的请求都带着自定义头
                // （Authorization / 网关头）POST 到它——服务端把它指到别的主机上去，这些头就被原样送到别人手里了
                if (!sameOrigin(base, target)) {
                    endpoint.completeExceptionally(new IOException("服务端给出的消息端点与 SSE 地址不同源，已拒绝: " + target));
                    return;
                }
                endpoint.complete(target.toString());
            } catch (RuntimeException badUrl) {
                endpoint.completeExceptionally(new IOException("服务端给出的消息端点不是合法地址: " + data));
            }
        } else if (type.isEmpty() || "message".equals(type)) {
            dispatch(data);
        }
    }

    /** 协议、主机、端口都一样才算同源（端口没写的按协议的默认端口算，主机不分大小写） */
    static boolean sameOrigin(java.net.URI a, java.net.URI b) {
        if (a.getScheme() == null || b.getScheme() == null || !a.getScheme().equalsIgnoreCase(b.getScheme())) return false;
        if (a.getHost() == null || b.getHost() == null || !a.getHost().equalsIgnoreCase(b.getHost())) return false;
        return effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(java.net.URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    @Override protected void streamEnded(boolean establishedThenBroken) {
        // 流关了还没拿到端点 = 握手没完成；拿到了的话断连已经由 readStream 报过了
        endpoint.completeExceptionally(new IOException("SSE 事件流在给出消息端点之前就关了"));
    }

    /**
     * 事件流没建立起来就断了（连接被拒、域名解析失败、TLS 握手失败……）：把“等服务端给端点”的那一头也放开。
     * 以前这条路径只报断连，等端点的请求不知道，干等 30 秒（POST 超时）才失败，原因也只剩一句“没有给出消息端点”
     * （2026-12-09 审计 P1 #19）
     */
    @Override protected void disconnected(String why) {
        endpoint.completeExceptionally(new IOException("SSE 事件流没有建立或已断开: " + why));
        super.disconnected(why);
    }

    @Override public CompletableFuture<JsonNode> initialize(InitializeRequest request) {
        return send(request).thenCompose(node -> {
            initialized(node.path("result").isObject() ? node.path("result") : node);
            if (!closed.get())
                post(request(endpoint.join(), ACCEPT).header("Content-Type", "application/json")
                        .post(json(JsonUtils.toJson(new InitializationNotification()))).build(), DELIVERED);
            return CompletableFuture.completedFuture(node);
        });
    }

    @Override public CompletableFuture<JsonNode> sendRequestWithResponse(McpRequest request) {
        requireInitialized();
        return send(request);
    }

    @Override public void sendRequestWithoutResponse(McpRequest request) {
        requireInitialized();
        send(request);
    }

    @Override protected void sendJson(JsonNode node) {
        if (closed.get() || !endpoint.isDone()) return;
        String body = JsonUtils.toJson(node);
        post(request(endpoint.join(), ACCEPT).header("Content-Type", "application/json").post(json(body)).build(),
                DELIVERED);
    }

    /** 等服务端给出消息端点后 POST；连不上 / 没等到端点 = 这个请求直接失败 */
    private CompletableFuture<JsonNode> send(com.ajaxjs.mcp.protocol.BaseJsonRpcMessage request) {
        if (closed.get()) return failed("MCP SSE 传输已关闭");
        String target;
        try {
            target = endpoint.get(POST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception notReady) {
            Throwable cause = notReady.getCause() == null ? notReady : notReady.getCause();
            return failed("SSE 事件流没有给出消息端点: " + (cause.getMessage() == null ? cause.toString() : cause.getMessage()));
        }
        String body = JsonUtils.toJson(request);
        CompletableFuture<JsonNode> future = new CompletableFuture<JsonNode>();
        Long id = idOf(body);
        if (id != null) saveRequest(id, future);
        post(request(target, ACCEPT).header("Content-Type", "application/json").post(json(body)).build(), ACCEPTED);
        return future;
    }

    /** POST 的响应只要不是 2xx 就算失败（响应正文不从这里来） */
    private final ResponseHandler ACCEPTED = new ResponseHandler() {
        @Override public boolean handle(Response response) throws IOException {
            rejectUnlessSuccessful(response);
            return false;
        }
    };

    private static Long idOf(String body) {
        try {
            JsonNode node = JsonUtils.OBJECT_MAPPER.readTree(body);
            return node.has("id") && node.get("id").isNumber() ? node.get("id").asLong() : null;
        } catch (IOException unreadable) {
            return null;
        }
    }
}
