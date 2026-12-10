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
    /**
     * 带结果的请求（Streamable 的 initialize、tools/call 这些：结果就在这个 POST 的响应里）等整个响应的上限：
     * 调用方最多等 {@link McpHandle#CALL_TIMEOUT_MS}，这里再留 30 秒余量。以前这类 POST 也套 30 秒
     * （2026-12-09 审计 P0-12）：超过 30 秒的工具调用被掐断，还连带判整条连接断开
     */
    static final long REQUEST_POST_TIMEOUT_MS = McpHandle.CALL_TIMEOUT_MS + POST_TIMEOUT_MS;
    /** 上面两个上限（测试里调小） */
    volatile long postTimeoutMs = POST_TIMEOUT_MS;
    volatile long requestPostTimeoutMs = REQUEST_POST_TIMEOUT_MS;

    private static final okhttp3.MediaType JSON = okhttp3.MediaType.parse("application/json; charset=utf-8");

    protected final OkHttpClient client;
    protected final Map<String, String> headers;
    protected final AtomicBoolean closed = new AtomicBoolean();
    /** 握手响应的 result（协议版本、服务端能力）：能力快照从这里读，不用再逐项探测 */
    private volatile JsonNode initializeResult;
    /** 在飞的调用：关闭时全部取消（流式响应靠它解除阻塞）。响应读完、或事件流结束才拿掉 */
    private final Set<Call> calls = ConcurrentHashMap.newKeySet();
    /** 已经建好、还在读的事件流：响应体 → 它的 Call。关闭时关掉（2026-12-09 审计 P0-11） */
    private final Map<Response, Call> streams = new ConcurrentHashMap<Response, Call>();
    /** 事件流的读线程：关闭时中断 */
    private final Set<Thread> readers = ConcurrentHashMap.newKeySet();
    /** 正在处理响应的那条线程手上那个 Call：处理器在回调里开事件流时据此登记 */
    private final ThreadLocal<Call> handling = new ThreadLocal<Call>();
    /** 测试用：查过「关了没」之后、登记进在途集合之前插一段（复现 close() 正好插在中间的竞态） */
    static volatile Runnable beforeRegistering;
    /** 在途请求（start 时传进来的那张表）：单个请求等过头时只判它失败 */
    private volatile Map<Long, CompletableFuture<JsonNode>> pending;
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

    /** 记住在途请求表（start 时调）：单个请求等过头时从这里取出来判失败 */
    protected void track(Map<Long, CompletableFuture<JsonNode>> pendingRequests) {
        setPendingRequests(pendingRequests);
        this.pending = pendingRequests;
    }

    /** 发一个有限的请求（通知、回给服务端的答复、老版 SSE 里等 202 的 POST）。连不上 / 超时算断连：在途请求全部判失败 */
    protected void post(Request post, ResponseHandler handler) {
        send(client.newBuilder().callTimeout(postTimeoutMs, TimeUnit.MILLISECONDS).build(), post, null, handler);
    }

    /**
     * 带结果的请求（结果就在这个 POST 的响应里）：上限是调用方的超时再加余量，不套 {@link #POST_TIMEOUT_MS}。
     * 只是这一个 POST 等过头时只判它失败（{@link #timedOut}），不拆整条连接
     */
    protected void postRequest(Request post, Long requestId, ResponseHandler handler) {
        send(client.newBuilder().callTimeout(requestPostTimeoutMs, TimeUnit.MILLISECONDS).build(), post, requestId, handler);
    }

    /** 开一条事件流（GET，响应体会一直读下去，所以不设整次调用的超时） */
    protected void stream(Request get, ResponseHandler handler) {
        send(client, get, null, handler);
    }

    /** @param requestId 这个请求的 id（通知、答复为 null）：等过头时只判它失败 */
    private void send(OkHttpClient withTimeout, Request request, final Long requestId, final ResponseHandler handler) {
        if (closed.get()) return;
        Runnable paused = beforeRegistering;
        if (paused != null) paused.run();
        Call call = withTimeout.newCall(request);
        calls.add(call);
        call.enqueue(new Callback() {
            @Override public void onResponse(Call done, Response response) {
                boolean kept = false;
                try {
                    // 关了之后才到的响应不交给处理器：以前这里不看 closed，关了还会把事件流开起来
                    if (closed.get()) return;
                    handling.set(done);
                    try { kept = handler.handle(response); }
                    finally { handling.remove(); }
                } catch (IOException broken) {
                    if (timedOut(done, requestId)) failRequest(requestId, requestTooSlow());
                    else disconnected("HTTP 请求没有得到正常响应: " + broken.getMessage());
                } catch (RuntimeException unexpected) {
                    DiagnosticLog.warn("mcp", "MCP HTTP 响应处理异常: " + unexpected);
                } finally {
                    if (!kept) {
                        calls.remove(done);
                        response.close();
                    }
                    // 处理器把响应留下（事件流在读）的，Call 继续留在在途集合里，读线程收尾时才拿掉：
                    // close() 靠取消它解除读线程的阻塞，响应由读线程自己关（这里或 close() 里去关都会卡在读锁上）。
                    // 以前一进回调就把 Call 拿掉，close() 找不到这条流，连接和读线程就一直留着
                    //（2026-12-09 审计 P0-11）
                }
            }

            @Override public void onFailure(Call done, IOException e) {
                calls.remove(done);
                if (closed.get()) return;
                if (timedOut(done, requestId)) failRequest(requestId, requestTooSlow());
                else disconnected("HTTP 请求失败: " + describe(e));
            }
        });
        // close() 正好插在「查过 closed」和「登记」之间时，这里登记的调用躲过了它的取消（GET 事件流没有整次调用的超时）：
        // 补一次。响应到了之后本来也会关，这一下是为了连接建立慢、响应头迟迟不来的那种不留到天亮（2026-12-10 复核）
        if (closed.get()) call.cancel();
    }

    private McpRequestTimeout requestTooSlow() {
        return new McpRequestTimeout("等响应超过 " + requestPostTimeoutMs + " 毫秒");
    }

    /** 这一个带结果的请求等过了头（整次调用的超时会先取消它自己）：只判它失败，连接本身没断 */
    private boolean timedOut(Call done, Long requestId) {
        return requestId != null && !closed.get() && done.isCanceled();
    }

    private void failRequest(Long requestId, Throwable reason) {
        Map<Long, CompletableFuture<JsonNode>> map = pending;
        CompletableFuture<JsonNode> waiting = map == null ? null : map.remove(requestId);
        if (waiting != null) waiting.completeExceptionally(reason);
    }

    /** 这个请求还在等结果（结果到了就从在途表里拿掉了） */
    private boolean stillWaiting(Long requestId) {
        Map<Long, CompletableFuture<JsonNode>> map = pending;
        return map != null && map.containsKey(requestId);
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
        readStream(response, name, sink, disconnectWhenEnded, null);
    }

    /**
     * 同上；requestId = 这条流是给哪个请求送结果的（Streamable 的 POST 返回事件流时）。
     * 流结束了结果还没到——服务端中途断开、或者这个 POST 等过了头——现在就判这个请求失败，不用等调用方自己的超时
     * （以前不带 requestId：断流之后请求一直挂着，白等到 120 秒才由调用方拆连接；2026-12-10 复核）
     */
    protected void readStream(final Response response, final String name, final McpSse.Sink sink,
                              final boolean disconnectWhenEnded, final Long requestId) {
        final Call owner = handling.get();   // 处理器是在 onResponse 里调进来的：登记这条流对应的 Call，close() 才找得到它
        if (owner != null) streams.put(response, owner);
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                readers.add(Thread.currentThread());
                boolean ended = false;
                String problem = null;
                try (Response owned = response) {
                    McpSse.read(owned.body().source(), sink);
                    ended = true;
                    if (disconnectWhenEnded) disconnected("SSE 事件流被服务端关闭");
                } catch (IOException broken) {
                    problem = broken.getMessage();
                    if (disconnectWhenEnded) disconnected("SSE 事件流断开: " + problem);
                } finally {
                    readers.remove(Thread.currentThread());
                    streams.remove(response);
                    if (owner != null) calls.remove(owner);
                    // 这条流是给某个请求送结果的，流没了结果还没到：这个请求当场判失败。
                    // 等过了头 = 只判它一个（连接没断）；服务端把流关了 / 流断了 = 这条 POST 没得到正常响应，按断连处理
                    if (requestId != null && !closed.get() && stillWaiting(requestId)) {
                        if (owner != null && timedOut(owner, requestId)) failRequest(requestId, requestTooSlow());
                        else disconnected(ended ? "POST 的事件流在结果到达之前就结束了"
                                : "POST 的事件流在结果到达之前就断开了" + (problem == null ? "" : ": " + problem));
                    }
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
        // 在途的调用全部取消：其中包含已经建好的事件流（它们的 Call 读线程收尾时才拿掉）。
        // 取消会关掉底层连接，读线程的阻塞读取随之解除，响应由读线程自己关。
        // 以前事件流的 Call 在响应到达时就被拿掉了，这里取消不到，停用 / 重连之后 TCP 连接和读线程一直留着
        //（2026-12-09 审计 P0-11）。
        // 这里不能自己去关事件流的响应：读线程还堵在套接字读上时，Response.close() 要先抢同一把读锁，
        // 关闭的线程就永久卡在那里（本机 HTTPS 用例的 tearDown 实测卡死）
        for (Call call : calls) call.cancel();
        for (Thread reader : readers) reader.interrupt();   // 再兜一层
        calls.clear();
        failPendingRequests(new IOException("MCP 传输已关闭"));
    }

    /** 还在跑的事件流数（测试看关闭有没有收干净） */
    int liveStreams() { return streams.size(); }

    /** 在途的调用数（含还没读到头的流） */
    int inFlightCalls() { return calls.size(); }
}
