package com.minion.core.replay;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * 仅监听 loopback 的模型与 fake SFM 端点夹具（OpenAI 兼容 SSE + SFM Agent Studio 协议）。
 * 线程安全；实现 {@link AutoCloseable}，{@link #close()} 释放端口与所有未结连接线程。
 */
public class ReplayModelServer implements AutoCloseable {
    private static final Gson GSON = new Gson();

    /** fake SFM 对隔离结束复核 / 短问答 / 模型探测的能力模式。 */
    public enum SfmCapability {
        /** 不支持隔离请求：非流式隔离调用返回 400 error（与 SFM 有状态远程会话语义一致）。 */
        ISOLATED_UNSUPPORTED,
        /** 支持隔离复核：非流式隔离调用返回 OpenAI 非流式 choices[0].message.content。 */
        ISOLATED_SUPPORTED
    }

    /** 一次到达模型端点的请求记录。 */
    public static final class RecordedRequest {
        private final long sequence;
        private final long arrivedAtMillis;
        private final long arrivedAtNanos;
        private final String method;
        private final String path;
        private final String rawTarget;
        private final String body;
        private final String model;
        private final List<String> toolNames;
        private final List<String> toolSchemaHashes;
        private final int toolCount;
        private final Map<String, String> headers;
        private final boolean sfm;

        RecordedRequest(LoopbackHttpSupport.Request req, boolean sfm) {
            this.sequence = req.sequence;
            this.arrivedAtMillis = req.arrivedAtMillis;
            this.arrivedAtNanos = req.arrivedAtNanos;
            this.method = req.method;
            this.path = req.path;
            this.rawTarget = req.rawTarget;
            this.body = req.bodyUtf8();
            this.sfm = sfm;
            Map<String, String> h = new LinkedHashMap<String, String>();
            for (Map.Entry<String, String> e : req.headers.entrySet()) {
                String v = e.getKey().equalsIgnoreCase("authorization") ? "<redacted>" : e.getValue();
                h.put(e.getKey(), v);
            }
            this.headers = Collections.unmodifiableMap(h);

            String m = null;
            List<String> names = new ArrayList<String>();
            List<String> hashes = new ArrayList<String>();
            int count = 0;
            try {
                JsonElement parsed = JsonParser.parseString(this.body);
                if (parsed.isJsonObject()) {
                    JsonObject o = parsed.getAsJsonObject();
                    if (o.has("model") && o.get("model").isJsonPrimitive()) m = o.get("model").getAsString();
                    JsonElement tools = o.get("tools");
                    if (tools != null && tools.isJsonArray()) {
                        JsonArray arr = tools.getAsJsonArray();
                        count = arr.size();
                        for (JsonElement t : arr) {
                            if (!t.isJsonObject()) continue;
                            JsonObject to = t.getAsJsonObject();
                            String name = "";
                            JsonElement schemaForHash = to;
                            if (to.has("function") && to.get("function").isJsonObject()) {
                                JsonObject fn = to.getAsJsonObject("function");
                                if (fn.has("name") && fn.get("name").isJsonPrimitive()) name = fn.get("name").getAsString();
                                if (fn.has("parameters")) schemaForHash = fn.get("parameters");
                            } else if (to.has("name") && to.get("name").isJsonPrimitive()) {
                                name = to.get("name").getAsString();
                            }
                            names.add(name);
                            hashes.add(sha256Hex(GSON.toJson(canonicalize(schemaForHash))));
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // 非 JSON 请求体：model=null、工具列表为空，原文仍完整保留在 body
            }
            this.model = m;
            this.toolNames = Collections.unmodifiableList(names);
            this.toolSchemaHashes = Collections.unmodifiableList(hashes);
            this.toolCount = count;
        }

        public long getSequence() { return sequence; }
        public long getArrivedAtMillis() { return arrivedAtMillis; }
        public long getArrivedAtNanos() { return arrivedAtNanos; }
        public String getMethod() { return method; }
        public String getPath() { return path; }
        public String getRawTarget() { return rawTarget; }
        public String getBody() { return body; }
        public String getModel() { return model; }
        public List<String> getToolNames() { return toolNames; }
        public List<String> getToolSchemaHashes() { return toolSchemaHashes; }
        public int getToolCount() { return toolCount; }
        public boolean hasTools() { return toolCount > 0; }
        public Map<String, String> getHeaders() { return headers; }
        public boolean isSfm() { return sfm; }
    }

    @FunctionalInterface
    public interface ModelRequestHandler {
        ModelResponse handle(RecordedRequest request) throws Exception;
    }

    /** 一次模型响应描述（可表达 SSE、非流式 JSON、状态码、慢响应、中途断流）。 */
    public static final class ModelResponse {
        private final int status;
        private final String contentType;
        private final Map<String, String> headers;
        private final byte[] body;
        private final long preResponseDelayMillis;
        private final boolean partialDisconnect;
        private final int declaredExtraBytes;
        private final boolean resetOnClose;

        private ModelResponse(int status, String contentType, Map<String, String> headers, byte[] body,
                              long preResponseDelayMillis, boolean partialDisconnect,
                              int declaredExtraBytes, boolean resetOnClose) {
            this.status = status;
            this.contentType = contentType;
            this.headers = headers == null ? Collections.<String, String>emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<String, String>(headers));
            this.body = body == null ? new byte[0] : body.clone();
            this.preResponseDelayMillis = Math.max(0L, preResponseDelayMillis);
            this.partialDisconnect = partialDisconnect;
            this.declaredExtraBytes = declaredExtraBytes;
            this.resetOnClose = resetOnClose;
        }

        public static ModelResponse sse(String rawSseBody) {
            return new ModelResponse(200, "text/event-stream;charset=UTF-8", null,
                    rawSseBody.getBytes(StandardCharsets.UTF_8), 0L, false, 0, false);
        }

        public static ModelResponse content(String text) {
            return sse(openAiContentSse(text));
        }

        public static ModelResponse toolCall(String toolName, String argumentsJson) {
            return toolCall("call_" + System.nanoTime(), toolName, argumentsJson);
        }

        public static ModelResponse toolCall(String toolCallId, String toolName, String argumentsJson) {
            return sse(openAiToolCallSse(toolCallId, toolName, argumentsJson));
        }

        public static ModelResponse sfmContent(String text) {
            return sse(sfmContentSse(text));
        }

        public static ModelResponse json(int status, String jsonBody) {
            return new ModelResponse(status, "application/json;charset=UTF-8", null,
                    jsonBody.getBytes(StandardCharsets.UTF_8), 0L, false, 0, false);
        }

        public static ModelResponse status(int statusCode, String bodyText) {
            return new ModelResponse(statusCode, "application/json;charset=UTF-8", null,
                    (bodyText == null ? "" : bodyText).getBytes(StandardCharsets.UTF_8), 0L, false, 0, false);
        }

        /**
         * 发送给定原始 SSE 片段后立刻断开：声明的 Content-Length 比实际多 256 字节，
         * 保证客户端读取时触发确定的 unexpected EOF / 提前断流。
         */
        public static ModelResponse midStreamDisconnect(String partialRawSse) {
            return new ModelResponse(200, "text/event-stream;charset=UTF-8", null,
                    (partialRawSse == null ? "" : partialRawSse).getBytes(StandardCharsets.UTF_8),
                    0L, true, 256, false);
        }

        public ModelResponse withDelayMillis(long delayMillis) {
            return new ModelResponse(status, contentType, headers, body, delayMillis,
                    partialDisconnect, declaredExtraBytes, resetOnClose);
        }

        public ModelResponse withResetOnClose(boolean reset) {
            return new ModelResponse(status, contentType, headers, body, preResponseDelayMillis,
                    partialDisconnect, declaredExtraBytes, reset);
        }

        public int getStatus() { return status; }
        public String getContentType() { return contentType; }
        public Map<String, String> getHeaders() { return headers; }
        public byte[] getBody() { return body.clone(); }
        public long getPreResponseDelayMillis() { return preResponseDelayMillis; }
        public boolean isPartialDisconnect() { return partialDisconnect; }
        public boolean isResetOnClose() { return resetOnClose; }
    }

    private final LoopbackHttpSupport http;
    private final List<RecordedRequest> recorded = Collections.synchronizedList(new ArrayList<RecordedRequest>());
    private final ConcurrentLinkedQueue<ModelResponse> openAiQueue = new ConcurrentLinkedQueue<ModelResponse>();
    private final ConcurrentLinkedQueue<ModelResponse> sfmQueue = new ConcurrentLinkedQueue<ModelResponse>();
    private final AtomicLong callIdCounter = new AtomicLong(0L);
    private volatile Predicate<String> sfmRouteMatcher;
    private volatile String sfmPathPrefix = "/sfm";
    private volatile SfmCapability sfmCapability = SfmCapability.ISOLATED_UNSUPPORTED;
    private volatile ModelRequestHandler chatHandler;
    private volatile ModelRequestHandler sfmHandler;
    private volatile String defaultIsolatedContent = "{\"verdict\":\"ok\",\"note\":\"fake-sfm-isolated-review\"}";
    private volatile String defaultChatContent = "OK";
    private volatile String defaultSfmContent = "SFM_OK";

    public ReplayModelServer() throws IOException {
        this.http = new LoopbackHttpSupport("replay-model", new LoopbackHttpSupport.ConnectionHandler() {
            @Override public void handle(LoopbackHttpSupport.Request req, Socket socket) throws Exception {
                dispatch(req, socket);
            }
        });
    }

    public String baseUrl() { return http.baseUrl(); }

    public String url(String path) {
        if (path == null || path.isEmpty()) return baseUrl();
        return baseUrl() + (path.startsWith("/") ? path : "/" + path);
    }

    public int port() { return http.port(); }
    public boolean isRunning() { return http.isRunning(); }

    @Override public void close() { http.close(); }

    public void setSfmPathPrefix(String sfmPathPrefix) {
        this.sfmPathPrefix = sfmPathPrefix == null ? "/sfm" : sfmPathPrefix;
        this.sfmRouteMatcher = null;
    }

    public String getSfmPathPrefix() { return sfmPathPrefix; }

    /** 自定义 SFM 路由 matcher（按 path 判断，不含 query）；传 null 恢复按 {@code sfmPathPrefix} 匹配。 */
    public void setSfmRouteMatcher(Predicate<String> matcher) { this.sfmRouteMatcher = matcher; }

    public void setSfmCapability(SfmCapability capability) {
        this.sfmCapability = capability == null ? SfmCapability.ISOLATED_UNSUPPORTED : capability;
    }

    public SfmCapability getSfmCapability() { return sfmCapability; }

    public void setChatHandler(ModelRequestHandler chatHandler) { this.chatHandler = chatHandler; }
    public void setSfmHandler(ModelRequestHandler sfmHandler) { this.sfmHandler = sfmHandler; }
    public void setDefaultIsolatedContent(String content) {
        this.defaultIsolatedContent = content == null ? "" : content;
    }
    public void setDefaultChatContent(String content) {
        this.defaultChatContent = content == null ? "" : content;
    }
    public void setDefaultSfmContent(String content) {
        this.defaultSfmContent = content == null ? "" : content;
    }

    public void enqueueResponse(ModelResponse response) {
        if (response != null) openAiQueue.offer(response);
    }

    public void enqueueSse(String rawSseBody) { enqueueResponse(ModelResponse.sse(rawSseBody)); }
    public void enqueueContent(String contentText) { enqueueResponse(ModelResponse.content(contentText)); }

    public void enqueueToolCall(String toolName, String argumentsJson) {
        String id = String.format(Locale.ROOT, "call_%05d", callIdCounter.incrementAndGet());
        enqueueResponse(ModelResponse.toolCall(id, toolName, argumentsJson));
    }

    public void enqueueToolCall(String toolCallId, String toolName, String argumentsJson) {
        enqueueResponse(ModelResponse.toolCall(toolCallId, toolName, argumentsJson));
    }

    public void enqueueStatus(int statusCode, String body) { enqueueResponse(ModelResponse.status(statusCode, body)); }
    public void enqueueJson(int statusCode, String jsonBody) { enqueueResponse(ModelResponse.json(statusCode, jsonBody)); }
    public void enqueueSlowContent(String contentText, long delayMillis) {
        enqueueResponse(ModelResponse.content(contentText).withDelayMillis(delayMillis));
    }
    public void enqueueMidStreamDisconnect(String partialRawSse) {
        enqueueResponse(ModelResponse.midStreamDisconnect(partialRawSse));
    }

    public void enqueueSfmResponse(ModelResponse response) { if (response != null) sfmQueue.offer(response); }
    public void enqueueSfmContent(String text) { enqueueSfmResponse(ModelResponse.sfmContent(text)); }
    /** SFM 流内业务错误事件（event: error + data 带 error 对象），DeepSeekClient 会据此抛 LlmException。 */
    public void enqueueSfmError(String message, String code) {
        JsonObject err = new JsonObject();
        err.addProperty("message", message == null ? "sfm error" : message);
        err.addProperty("code", code == null ? "400" : code);
        JsonObject body = new JsonObject();
        body.add("error", err);
        enqueueSfmResponse(ModelResponse.sse("event: error\ndata: " + GSON.toJson(body) + "\n\n"));
    }

    public List<RecordedRequest> getRequests() {
        synchronized (recorded) {
            return Collections.unmodifiableList(new ArrayList<RecordedRequest>(recorded));
        }
    }

    public List<RecordedRequest> getModelRequests() {
        List<RecordedRequest> out = new ArrayList<RecordedRequest>();
        synchronized (recorded) {
            for (RecordedRequest r : recorded) if (!r.sfm) out.add(r);
        }
        return Collections.unmodifiableList(out);
    }

    public List<RecordedRequest> getSfmRequests() {
        List<RecordedRequest> out = new ArrayList<RecordedRequest>();
        synchronized (recorded) {
            for (RecordedRequest r : recorded) if (r.sfm) out.add(r);
        }
        return Collections.unmodifiableList(out);
    }

    public long getRequestCount() { return recorded.size(); }
    public long getModelRequestCount() { return getModelRequests().size(); }
    public long getSfmRequestCount() { return getSfmRequests().size(); }

    public void clearRequests() { recorded.clear(); }

    private boolean isSfmPath(String path) {
        Predicate<String> m = sfmRouteMatcher;
        if (m != null) return m.test(path);
        String prefix = sfmPathPrefix;
        return path.startsWith(prefix);
    }

    private void dispatch(LoopbackHttpSupport.Request req, Socket socket) throws Exception {
        boolean sfm = isSfmPath(req.path);
        if (!sfm && !isOpenAiPath(req.path)) {
            send(ModelResponse.status(404, "{\"error\":{\"message\":\"no such route\"}}"), socket);
            return;
        }
        final RecordedRequest recordedReq = new RecordedRequest(req, sfm);
        recorded.add(recordedReq);

        if (sfm) {
            handleSfm(recordedReq, socket);
        } else {
            ModelResponse resp = openAiQueue.poll();
            if (resp == null && chatHandler != null) resp = chatHandler.handle(recordedReq);
            if (resp == null) resp = ModelResponse.content(defaultChatContent);
            send(resp, socket);
        }
    }

    private static boolean isOpenAiPath(String path) {
        return path.endsWith("/chat/completions") || path.endsWith("/completions")
                || path.equals("/chat/completions");
    }

    private void handleSfm(RecordedRequest req, Socket socket) throws Exception {
        ModelResponse scripted = sfmQueue.poll();
        if (scripted != null) {
            send(scripted, socket);
            return;
        }
        if (sfmHandler != null) {
            ModelResponse custom = sfmHandler.handle(req);
            if (custom != null) {
                send(custom, socket);
                return;
            }
        }
        // SFM 网关常见形态：
        // 1) 主会话流式：{stream:true, delta:true, sessionId, message:{text,metadata,attachments}}
        // 2) 隔离复核 / 短问答 / ModelProbe：OpenAI 非流式 {stream:false, messages:[...], ...} 或 path 含 review/quick/probe
        boolean stream = true;
        try {
            JsonElement el = JsonParser.parseString(req.getBody());
            if (el.isJsonObject()) {
                JsonObject o = el.getAsJsonObject();
                if (o.has("stream") && o.get("stream").isJsonPrimitive()) stream = o.get("stream").getAsBoolean();
                else if (o.has("messages")) stream = false;
            }
        } catch (RuntimeException ignored) {
            // 非 JSON 按默认流式处理
        }
        String lowerPath = req.getPath().toLowerCase(Locale.ROOT);
        boolean isolatedHint = lowerPath.contains("review") || lowerPath.contains("quickcomplete")
                || lowerPath.contains("probe") || lowerPath.contains("isolated");

        if (!stream || isolatedHint) {
            if (sfmCapability == SfmCapability.ISOLATED_UNSUPPORTED) {
                send(ModelResponse.status(400, "{\"error\":{\"message\":\"SFM remote agent does not support isolated review/quickComplete/ModelProbe\",\"code\":\"isolated_not_supported\"}}"), socket);
            } else {
                JsonObject message = new JsonObject();
                message.addProperty("role", "assistant");
                message.addProperty("content", defaultIsolatedContent);
                JsonObject choice = new JsonObject();
                choice.addProperty("index", 0);
                choice.addProperty("finish_reason", "stop");
                choice.add("message", message);
                JsonArray choices = new JsonArray();
                choices.add(choice);
                JsonObject json = new JsonObject();
                json.addProperty("id", "sfm-isolated-fake");
                json.addProperty("object", "chat.completion");
                json.add("choices", choices);
                send(ModelResponse.json(200, GSON.toJson(json)), socket);
            }
            return;
        }
        send(ModelResponse.sfmContent(defaultSfmContent), socket);
    }

    private void send(ModelResponse resp, Socket socket) throws IOException {
        if (resp.getPreResponseDelayMillis() > 0L) {
            // 慢响应等待期间若客户端已超时断开或 server 关闭，直接回收连接线程不再写响应
            if (!http.awaitDelayUnlessDisconnected(socket, resp.getPreResponseDelayMillis())) return;
        }
        if (resp.isPartialDisconnect()) {
            byte[] body = resp.getBody();
            LoopbackHttpSupport.sendPartialThenClose(socket, resp.getStatus(), resp.getContentType(),
                    body, body.length + 256);
            if (resp.isResetOnClose()) LoopbackHttpSupport.resetAndClose(socket);
            return;
        }
        if (resp.getStatus() == 204 || resp.getStatus() == 304) {
            LoopbackHttpSupport.sendResponse(socket, resp.getStatus(), null, null, new byte[0]);
            return;
        }
        LoopbackHttpSupport.sendResponse(socket, resp.getStatus(), resp.getContentType(), resp.getHeaders(), resp.getBody());
        if (resp.isResetOnClose()) LoopbackHttpSupport.resetAndClose(socket);
    }

    public static String openAiContentSse(String text) {
        JsonObject delta1 = new JsonObject();
        delta1.addProperty("role", "assistant");
        delta1.addProperty("content", text == null ? "" : text);
        JsonObject chunk1 = openAiChunk(delta1, null);
        JsonObject chunk2 = openAiChunk(new JsonObject(), "stop");
        return "data: " + GSON.toJson(chunk1) + "\n\ndata: " + GSON.toJson(chunk2) + "\n\ndata: [DONE]\n\n";
    }

    public static String openAiToolCallSse(String toolCallId, String toolName, String argumentsJson) {
        JsonObject fn = new JsonObject();
        fn.addProperty("name", toolName);
        fn.addProperty("arguments", argumentsJson == null ? "{}" : argumentsJson);
        JsonObject tc = new JsonObject();
        tc.addProperty("index", 0);
        tc.addProperty("id", toolCallId == null ? "call_1" : toolCallId);
        tc.addProperty("type", "function");
        tc.add("function", fn);
        JsonArray tcs = new JsonArray();
        tcs.add(tc);
        JsonObject delta1 = new JsonObject();
        delta1.addProperty("role", "assistant");
        delta1.add("tool_calls", tcs);
        JsonObject chunk1 = openAiChunk(delta1, null);
        JsonObject chunk2 = openAiChunk(new JsonObject(), "tool_calls");
        return "data: " + GSON.toJson(chunk1) + "\n\ndata: " + GSON.toJson(chunk2) + "\n\ndata: [DONE]\n\n";
    }

    public static String sfmContentSse(String text) {
        JsonObject value = new JsonObject();
        value.addProperty("value", text == null ? "" : text);
        JsonArray values = new JsonArray();
        values.add(value);
        JsonObject item = new JsonObject();
        item.add("text", values);
        JsonArray content = new JsonArray();
        content.add(item);
        JsonObject chunk = new JsonObject();
        chunk.add("content", content);
        return "data: " + GSON.toJson(chunk) + "\n\ndata: [DONE]\n\n";
    }

    private static JsonObject openAiChunk(JsonObject delta, String finishReason) {
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("delta", delta);
        if (finishReason == null) choice.add("finish_reason", null);
        else choice.addProperty("finish_reason", finishReason);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject chunk = new JsonObject();
        chunk.addProperty("id", "chatcmpl-fake");
        chunk.addProperty("object", "chat.completion.chunk");
        chunk.addProperty("created", 1766380000L);
        chunk.add("choices", choices);
        return chunk;
    }

    /**
     * 计算模型/工具/关键配置指纹（SHA-256 十六进制小写，64 位）。
     * 工具按名称排序后连同 schema 一起参与哈希（与工具列表顺序无关，与名称/schema 集合有关）。
     * {@code keyValueConfig} 中凭据类键（apiKey/token/password/secret/authorization/passwd 等）
     * 的值先替换为 {@code <redacted>} 再参与哈希，其它值经常见凭据正则脱敏。
     */
    public static String configFingerprint(String modelId, String baseUrl, List<String> enabledToolNames,
                                           List<String> toolSchemasJson, Map<String, String> keyValueConfig) {
        StringBuilder sb = new StringBuilder();
        appendField(sb, "model", modelId == null ? "" : modelId.trim());
        appendField(sb, "baseUrl", normalizeBaseUrl(baseUrl));

        List<String[]> tools = new ArrayList<String[]>();
        if (enabledToolNames != null) {
            for (int i = 0; i < enabledToolNames.size(); i++) {
                String name = enabledToolNames.get(i) == null ? "" : enabledToolNames.get(i);
                String schema = toolSchemasJson != null && i < toolSchemasJson.size()
                        && toolSchemasJson.get(i) != null ? toolSchemasJson.get(i) : "";
                tools.add(new String[]{name, canonicalizeSchemaString(schema)});
            }
        }
        Collections.sort(tools, new Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) {
                int c = a[0].compareTo(b[0]);
                return c != 0 ? c : a[1].compareTo(b[1]);
            }
        });
        for (String[] t : tools) {
            appendField(sb, "tool.name", t[0]);
            appendField(sb, "tool.schema", t[1]);
        }
        appendCanonicalConfig(sb, keyValueConfig);
        return sha256Hex(sb.toString());
    }

    public static String configFingerprint(String modelId, String baseUrl,
                                           Map<String, String> toolSchemasByName,
                                           Map<String, String> keyValueConfig) {
        List<String> names = new ArrayList<String>();
        List<String> schemas = new ArrayList<String>();
        if (toolSchemasByName != null) {
            for (Map.Entry<String, String> e : toolSchemasByName.entrySet()) {
                names.add(e.getKey());
                schemas.add(e.getValue());
            }
        }
        return configFingerprint(modelId, baseUrl, names, schemas, keyValueConfig);
    }

    /** 生成含脱敏配置快照与指纹的 JSON 报告（供基线报告与审计使用，绝不含明文凭据值）。 */
    public static String configReport(String modelId, String baseUrl,
                                      Map<String, String> toolSchemasByName,
                                      Map<String, String> keyValueConfig) {
        JsonObject root = new JsonObject();
        root.addProperty("modelId", modelId == null ? "" : modelId);
        root.addProperty("baseUrl", normalizeBaseUrl(baseUrl));
        root.addProperty("fingerprint", configFingerprint(modelId, baseUrl, toolSchemasByName, keyValueConfig));
        JsonObject tools = new JsonObject();
        if (toolSchemasByName != null) {
            for (String name : new TreeMap<String, String>(toolSchemasByName).keySet()) {
                tools.addProperty(name, sha256Hex(canonicalizeSchemaString(toolSchemasByName.get(name))));
            }
        }
        root.add("toolSchemaHashes", tools);
        JsonObject cfg = new JsonObject();
        Map<String, String> redacted = redactConfig(keyValueConfig);
        for (String k : new TreeMap<String, String>(redacted).keySet()) {
            cfg.addProperty(k, redacted.get(k));
        }
        root.add("config", cfg);
        return new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(root);
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256", e);
        }
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String s = baseUrl == null ? "" : baseUrl.trim();
        while (s.endsWith("/") && s.length() > 0) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static void appendCanonicalConfig(StringBuilder sb, Map<String, String> config) {
        for (Map.Entry<String, String> e : redactConfig(config).entrySet()) {
            appendField(sb, "cfg." + e.getKey(), e.getValue());
        }
    }

    private static Map<String, String> redactConfig(Map<String, String> config) {
        Map<String, String> sorted = new TreeMap<String, String>();
        if (config != null) {
            for (Map.Entry<String, String> e : config.entrySet()) {
                String k = e.getKey() == null ? "" : e.getKey();
                String v = e.getValue() == null ? "" : e.getValue();
                sorted.put(k, isSecretLikeKey(k) ? "<redacted>" : ActionEvent.redactSecrets(v));
            }
        }
        return sorted;
    }

    private static boolean isSecretLikeKey(String key) {
        String k = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        return k.contains("apikey") || k.contains("token") || k.contains("password") || k.contains("passwd")
                || k.contains("secret") || k.contains("authorization") || k.equals("pwd");
    }

    private static void appendField(StringBuilder sb, String key, String value) {
        sb.append(key.length()).append(':').append(key).append('=')
                .append(value.length()).append(':').append(value).append('\n');
    }

    private static String canonicalizeSchemaString(String schema) {
        if (schema == null || schema.trim().isEmpty()) return "";
        try {
            return GSON.toJson(canonicalize(JsonParser.parseString(schema)));
        } catch (RuntimeException e) {
            return schema;
        }
    }

    private static JsonElement canonicalize(JsonElement el) {
        if (el == null || el.isJsonNull() || el.isJsonPrimitive()) return el;
        if (el.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement e : el.getAsJsonArray()) out.add(canonicalize(e));
            return out;
        }
        JsonObject out = new JsonObject();
        Map<String, JsonElement> sorted = new TreeMap<String, JsonElement>();
        for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) sorted.put(e.getKey(), e.getValue());
        for (Map.Entry<String, JsonElement> e : sorted.entrySet()) out.add(e.getKey(), canonicalize(e.getValue()));
        return out;
    }
}
