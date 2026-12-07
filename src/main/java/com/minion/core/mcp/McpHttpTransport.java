package com.minion.core.mcp;

import com.ajaxjs.mcp.client.transport.McpTransport;
import com.ajaxjs.mcp.common.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.minion.core.diagnostics.DiagnosticLog;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.util.Map;
import java.util.function.Consumer;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 自有的两个 HTTP 传输的公共部分（2026-12-07 W10）。库里那两个传输不支持 SSE 自定义请求头、不能换 OkHttpClient
 * （企业根证书进不来）、也没有「连接断了」的回调，所以这里基于 okhttp 重写：请求头每个请求都带，
 * OkHttp 客户端由装配方给（可以带企业信任库），断连时判在途请求失败并回调管理器。
 *
 * <p>线程：事件流的响应体放到自己的线程上读到底，不占 OkHttp 的调度线程——同一个主机的异步并发上限是 5，
 * 流多了会把别的请求饿死。请求一律异步，回调里只做分发。
 */
public abstract class McpHttpTransport extends McpTransport implements McpOwnTransport {

    /** 一个 POST 自己这一段的超时（等 202 / 等到响应头）；真正的结果由调用方按请求超时等 */
    static final long POST_TIMEOUT_MS = 30_000;

    private static final okhttp3.MediaType JSON = okhttp3.MediaType.parse("application/json; charset=utf-8");

    protected final OkHttpClient client;
    protected final Map<String, String> headers;
    protected final AtomicBoolean closed = new AtomicBoolean();
    /** 握手响应的 result（协议版本、服务端能力）：能力快照从这里读，不用再逐项探测 */
    private volatile JsonNode initializeResult;
    /** 在飞的调用：关闭时全部取消（流式响应靠它解除阻塞） */
    private final Set<Call> calls = ConcurrentHashMap.newKeySet();
    private volatile Consumer<String> onDisconnect;
    private volatile java.util.function.Predicate<JsonNode> interceptor;

    /** 只管发没发得出去：回给服务端的响应 / 通知拿到不理想的状态码只记一笔（服务端可能已经不等这个答案了），不算断连 */
    protected final ResponseHandler DELIVERED = new ResponseHandler() {
        @Override public boolean handle(Response response) {
            if (!response.isSuccessful())
                DiagnosticLog.warn("mcp", "MCP 服务端对回给它的报文回了 HTTP " + response.code());
            return false;
        }
    };

    protected McpHttpTransport(OkHttpClient client, Map<String, String> headers) {
        this.client = client;
        this.headers = headers == null ? java.util.Collections.<String, String>emptyMap() : headers;
    }

    /** 握手响应的 result；还没握手 = null */
    public JsonNode initializeResult() { return initializeResult; }

    /** 子类在拿到握手响应时调它 */
    protected void initialized(JsonNode result) { this.initializeResult = result; }

    @Override public void onLost(Consumer<String> listener) { this.onDisconnect = listener; }

    @Override public void intercept(java.util.function.Predicate<JsonNode> handler) { this.interceptor = handler; }

    @Override public void reply(JsonNode message) { sendJson(message); }

    /** 给 OkHttp 的客户端：事件流要一直读（读超时 0）；带了企业信任管理器就换上它的 SSL 上下文 */
    public static OkHttpClient okHttpClient(javax.net.ssl.X509TrustManager trust) throws java.security.GeneralSecurityException {
        okhttp3.OkHttpClient.Builder builder = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(POST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true);
        if (trust != null)
            builder.sslSocketFactory(McpSsl.context(trust).getSocketFactory(), trust);
        return builder.build();
    }

    /** 连接意外断开（流断了、请求发不出去）时回调，参数是原因；正常 close() 不算 */
    public void setOnDisconnect(Consumer<String> listener) {
        this.onDisconnect = listener;
    }

    /** 带上自定义请求头与 Accept 的请求骨架 */
    protected Request.Builder request(String url, String accept) {
        Request.Builder builder = new Request.Builder().url(url).header("Accept", accept);
        for (Map.Entry<String, String> header : headers.entrySet())
            if (header.getValue() != null) builder.header(header.getKey(), header.getValue());
        return builder;
    }

    protected static okhttp3.RequestBody json(String body) {
        return okhttp3.RequestBody.create(JSON, body);
    }

    /** 一个响应的处理：在后台线程上调。返回 true = 响应交给你了（事件流在读），由你负责关 */
    protected interface ResponseHandler {
        boolean handle(Response response) throws IOException;
    }

    /** 发一个有限的请求（POST 为主）。连不上 / 超时算断连：在途请求全部判失败 */
    protected void post(Request post, ResponseHandler handler) {
        send(client.newBuilder().callTimeout(POST_TIMEOUT_MS, TimeUnit.MILLISECONDS).build(), post, handler);
    }

    /** 开一条事件流（GET，响应体会一直读下去，所以不设整次调用的超时） */
    protected void stream(Request get, ResponseHandler handler) {
        send(client, get, handler);
    }

    private void send(OkHttpClient withTimeout, Request request, final ResponseHandler handler) {
        if (closed.get()) return;
        Call call = withTimeout.newCall(request);
        calls.add(call);
        call.enqueue(new Callback() {
            @Override public void onResponse(Call done, Response response) {
                calls.remove(done);
                boolean kept = false;
                try {
                    kept = handler.handle(response);
                } catch (IOException broken) {
                    disconnected("HTTP 请求没有得到正常响应: " + broken.getMessage());
                } catch (RuntimeException unexpected) {
                    DiagnosticLog.warn("mcp", "MCP HTTP 响应处理异常: " + unexpected);
                } finally {
                    if (!kept) response.close();
                }
            }

            @Override public void onFailure(Call done, IOException e) {
                calls.remove(done);
                if (closed.get()) return;
                disconnected("HTTP 请求失败: " + describe(e));
            }
        });
    }

    /**
     * 异常链上「不普通」的那几个类型名 + 最里面的一句话。SSLHandshakeException、ValidatorException 这些名字本身就是线索
     * （证书不被信任 / 主机名不对 / 握手被拒），只留最里面那句的话用户看到的是一句 PKIX，看不出是证书的事。
     */
    static String describe(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        StringBuilder out = new StringBuilder();
        for (Throwable c = failure; c != null && c != root; c = c.getCause())
            if (!isWrapper(c)) out.append(c.getClass().getSimpleName()).append(": ");
        if (root != failure && !isWrapper(root)) out.append(root.getClass().getSimpleName()).append(": ");
        out.append(root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage());
        return out.toString();
    }

    private static boolean isWrapper(Throwable t) {
        return t.getClass() == IOException.class || t instanceof java.util.concurrent.ExecutionException
                || t instanceof java.util.concurrent.CompletionException;
    }

    /** 把一条 JSON-RPC 报文分发出去（响应 / 通知 / 服务端请求）。不是 JSON 的忽略并记一笔 */
    protected void dispatch(String message) {
        try {
            JsonNode node = JsonUtils.OBJECT_MAPPER.readTree(message);
            if (node == null) return;
            if (node.isObject()) route(node);
            else if (node.isArray()) for (JsonNode item : node) if (item.isObject()) route(item);
        } catch (IOException notJson) {
            DiagnosticLog.warn("mcp", "MCP 服务器发来的不是 JSON，已忽略: " + message);
        }
    }

    /** 先给预处理器（要等用户的服务端请求），没处理的才交给库 */
    private void route(JsonNode node) {
        java.util.function.Predicate<JsonNode> before = interceptor;
        if (before != null)
            try {
                if (before.test(node)) return;
            } catch (RuntimeException broken) {
                DiagnosticLog.warn("mcp", "MCP 服务端请求预处理出错（交给库按默认处理）: " + broken);
            }
        handle(node);
    }

    /**
     * 事件流的响应体放到自己的线程上读到底。
     *
     * @param disconnectWhenEnded 这条流建立起来之后断掉，算不算连接断开（老版 SSE 传输算：它只有这一条路；
     *                           Streamable 的 GET 流服务端随时可以关，不算）
     */
    protected void readStream(final Response response, final String name, final McpSse.Sink sink,
                              final boolean disconnectWhenEnded) {
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try (Response owned = response) {
                    McpSse.read(owned.body().source(), sink);
                    if (disconnectWhenEnded) disconnected("SSE 事件流被服务端关闭");
                } catch (IOException broken) {
                    if (disconnectWhenEnded) disconnected("SSE 事件流断开: " + broken.getMessage());
                } finally {
                    streamEnded(disconnectWhenEnded);
                }
            }
        }, name);
        reader.setDaemon(true);
        reader.start();
    }

    /** 事件流读完了（服务端关了或断了）。establishedThenBroken = 这是一条建立之后断掉就算断连的流 */
    protected void streamEnded(boolean establishedThenBroken) { }

    protected void disconnected(String why) {
        if (closed.get()) return;
        failPendingRequests(new IOException(why));
        Consumer<String> callback = onDisconnect;
        if (callback != null)
            try {
                callback.accept(why);
            } catch (RuntimeException ignored) { /* 回调出错不影响收尾 */ }
    }

    protected static CompletableFuture<JsonNode> failed(String why) {
        CompletableFuture<JsonNode> future = new CompletableFuture<JsonNode>();
        future.completeExceptionally(new IOException(why));
        return future;
    }

    /** 响应不是 2xx 就抛 IOException（带上报文片段；握手失败时它就是连接失败的原因） */
    protected static void rejectUnlessSuccessful(Response response) throws IOException {
        if (response.isSuccessful()) return;
        String snippet = McpSse.snippet(response);
        throw new IOException("HTTP " + response.code() + (snippet.isEmpty() ? "" : ": " + snippet));
    }

    @Override public void checkHealth() {
        if (closed.get()) throw new IllegalStateException("MCP HTTP 传输已关闭");
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (Call call : calls) call.cancel();
        calls.clear();
        failPendingRequests(new IOException("MCP 传输已关闭"));
    }
}
