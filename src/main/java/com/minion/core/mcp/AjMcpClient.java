package com.minion.core.mcp;

import com.ajaxjs.mcp.client.McpClient;
import com.ajaxjs.mcp.client.transport.McpTransport;
import com.ajaxjs.mcp.common.JsonUtils;
import com.ajaxjs.mcp.protocol.McpConstant;
import com.ajaxjs.mcp.protocol.client.ElicitRequestParams;
import com.ajaxjs.mcp.protocol.client.ElicitResult;
import com.ajaxjs.mcp.protocol.client.Root;
import com.ajaxjs.mcp.protocol.tools.CallToolRequest;
import com.ajaxjs.mcp.protocol.tools.GetToolListRequest;
import com.ajaxjs.mcp.protocol.utils.pagination.Cursor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.ImagePart;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 基于 aj-mcp-client 的 MCP 连接（方案 A）：
 * 握手/版本协商/JSON-RPC 帧/传输全部交给库；tools/list 与 tools/call 走同一 transport 的原始请求，
 * 取回 JsonNode 转 gson——inputSchema 零损耗，image/audio/resource 等非 text 内容不抛异常。
 *
 * <p>2026-12-07 W10：
 * <ul>
 *   <li>协议协商：先报 {@code 2025-06-18}，握手不了再退到 {@code 2025-03-26}、{@code 2024-11-05}。
 *       每次尝试要一条新传输，所以有了按版本取传输的工厂构造；只给一条传输的旧构造只试一次。</li>
 *   <li>Roots：握手前把根目录交给库（服务端问 roots/list 时按它答），根目录变了发 notifications/roots/list_changed。</li>
 *   <li>notifications/tools/list_changed：登记回调，管理器据此刷新工具清单。</li>
 *   <li>elicitation/create：按 2025-06-18 标准把 requestedSchema 交给处理入口（界面），没接就 decline。</li>
 *   <li>tools/call 的结构化结果：图片内容块单独给视觉模型，structuredContent 原样保留。</li>
 * </ul>
 */
public class AjMcpClient implements McpHandle {

    /** 原始请求 id 段：库内部 idGenerator 从 1 递增，这里错开避免撞号 */
    private static final long RAW_ID_BASE = 100_000L;
    private static final int MAX_PAGES = 20;
    /** 协商顺序：先报最新的，服务器不支持再往下退 */
    static final List<String> VERSIONS = Collections.unmodifiableList(Arrays.asList(
            "2025-06-18", "2025-03-26", "2024-11-05"));
    /** elicitation 是 2025-06-18 才有的能力：只有报到这个版本的那次尝试才向服务端声明它 */
    static final String ELICITATION_VERSION = "2025-06-18";

    private static final Gson GSON = new Gson();

    /** 按请求的协议版本给一条新传输（一次握手一条，失败的不能重用） */
    private final Function<String, McpTransport> transports;
    private volatile McpTransport transport;
    private McpClient client;
    private final AtomicLong rawId = new AtomicLong(RAW_ID_BASE);
    private volatile boolean connected;
    private volatile String negotiated = "";
    private volatile String serverName = "";
    private volatile List<String> roots = Collections.emptyList();
    private volatile Runnable onToolsListChanged;
    private volatile Runnable onDisconnect;
    private volatile String lostReason;
    private volatile Function<McpElicitation.Request, McpElicitation.Response> elicitationHandler;

    /** 只给一条传输：只试一次（报最新版本，服务端选它支持的；选不出来就失败） */
    public AjMcpClient(McpTransport transport) {
        this(once(transport));
    }

    private static Function<String, McpTransport> once(final McpTransport transport) {
        final AtomicBoolean used = new AtomicBoolean();
        return version -> {
            if (!used.compareAndSet(false, true))
                throw new IllegalStateException("这条传输已经用过，不能再握手一次");
            return transport;
        };
    }

    /** 每次握手给一条新传输：协商不成可以换版本重来 */
    public AjMcpClient(Function<String, McpTransport> transports) {
        this.transports = transports;
    }

    /** 服务器的名字（elicitation 弹窗标题、日志用） */
    public AjMcpClient named(String name) {
        this.serverName = name == null ? "" : name;
        return this;
    }

    @Override public void connect() throws McpException {
        if (connected) return;
        McpException last = null;
        for (String requested : VERSIONS) {
            McpTransport fresh;
            try {
                fresh = transports.apply(requested);
            } catch (RuntimeException noMore) {
                // 没有新传输可用了（只给了一条）：报上一次的失败原因
                throw last != null ? last : new McpException("MCP 握手失败: " + rootMessage(noMore), noMore);
            }
            try {
                handshake(fresh, requested);
                return;
            } catch (McpException failure) {
                last = failure;
            }
        }
        throw last;
    }

    /** 用一条新传输按指定版本握手；失败把传输关掉再把原因抛出去 */
    private void handshake(McpTransport fresh, String requested) throws McpException {
        transport = fresh;
        client = null;
        try {
            McpClient built = McpClient.builder()
                    .transport(fresh)
                    .clientName("minion")
                    .clientVersion("0.1.0")
                    .protocolVersion(requested)
                    .supportedProtocolVersions(VERSIONS)
                    .requestTimeout(Duration.ofMillis(CALL_TIMEOUT_MS))
                    .build();
            // 握手前把要向服务端声明的能力都登记好（库在 initialize 时按登记了什么写 capabilities）
            built.onServerRequest(McpConstant.Methods.PING, params -> JsonNodeFactory.instance.objectNode());
            List<Root> declared = roots();
            if (!declared.isEmpty()) built.setRoots(declared, true);
            if (ELICITATION_VERSION.equals(requested) && elicitationHandler != null)
                built.setElicitationHandler(this::elicit);
            // 回调一律挪到自己的线程上：传输的读线程不能被占着（回调里会再发 tools/list、关传输、等用户）
            built.onNotification(McpConstant.Methods.TOOLS_LIST_CHANGED_NOTIFICATION,
                    node -> offThread(onToolsListChanged));
            client = built;
            wire(fresh);
            built.initialize();
            negotiated = built.getNegotiatedProtocolVersion() == null ? requested : built.getNegotiatedProtocolVersion();
            connected = true;
        } catch (RuntimeException e) {
            close();
            String detail = fresh instanceof McpStdioTransport ? ((McpStdioTransport) fresh).stderrTail() : "";
            throw new McpException("MCP 握手失败（请求协议 " + requested + "）: " + McpHttpTransport.describe(e)
                    + (detail.isEmpty() ? "" : "；stderr: " + detail), e);
        }
    }

    /** 回调挪到自己的线程上跑：传输的读线程要接着收报文 */
    private static void offThread(Runnable callback) {
        if (callback == null) return;
        Thread thread = new Thread(callback, "minion-mcp-event");
        thread.setDaemon(true);
        thread.start();
    }

    /** 自有传输的三个额外入口：断连回调（带原因）、服务端请求预处理（elicitation 不占读线程） */
    private void wire(final McpTransport fresh) {
        if (!(fresh instanceof McpOwnTransport)) return;
        final McpOwnTransport own = (McpOwnTransport) fresh;
        own.onLost(reason -> {
            lostReason = reason;
            offThread(onDisconnect);
        });
        own.intercept(node -> elicitOnItsOwn(node, own));
    }

    /**
     * 服务端要用户输入（自有传输走这里）：读线程上只认一下是不是 elicitation/create，就把活交给自己的线程，
     * 用户填表单的这会儿同一连接的其它报文照常收。
     */
    private boolean elicitOnItsOwn(JsonNode node, final McpOwnTransport own) {
        if (!McpConstant.Methods.ELICITATION_CREATE.equals(node.path("method").asText("")) || !node.has("id"))
            return false;
        Thread worker = new Thread(() -> {
            try {
                JsonObject result = elicitResult(text(node.path("params").path("message")),
                        node.path("params").get("requestedSchema"));
                ObjectNode reply = JsonNodeFactory.instance.objectNode();
                reply.put("jsonrpc", "2.0");
                reply.set("id", node.get("id"));
                reply.set("result", JsonUtils.OBJECT_MAPPER.readTree(result.toString()));
                own.reply(reply);
            } catch (Exception failed) {
                DiagnosticLog.warn("mcp", "MCP elicitation 没能回给服务端: " + failed);
            }
        }, "minion-mcp-elicit");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    /** 库的传输走这里（库在自己的读线程上调它，会占住读线程；生产里的三种传输都是自有的，不走这条路） */
    private ElicitResult elicit(ElicitRequestParams params) {
        JsonObject result = elicitResult(params.getMessage(), params.getRequestedSchema());
        ElicitResult out = new ElicitResult();
        out.setAction(result.has("action") ? result.get("action").getAsString() : "cancel");
        if (result.has("content") && result.get("content").isJsonObject())
            out.setContent(GSON.<Map<String, Object>>fromJson(result.get("content"), MAP_TYPE));
        return out;
    }

    private static final java.lang.reflect.Type MAP_TYPE = new com.google.gson.reflect.TypeToken<Map<String, Object>>() { }
            .getType();

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    /**
     * 把标准的 params（message + requestedSchema）交给处理入口，得到回给服务端的 result。
     * 没接处理入口、看不懂的 schema、处理出错、超时，都按标准回 decline / cancel，不让服务端干等。
     *
     * @param requestedSchema 库给的是 Map，自有传输给的是 Jackson 节点
     */
    private JsonObject elicitResult(String message, Object requestedSchema) {
        Function<McpElicitation.Request, McpElicitation.Response> handler = elicitationHandler;
        if (handler == null) return McpElicitation.Response.decline().toResult();
        McpElicitation.Field[] fields;
        try {
            JsonObject schema = new JsonObject();
            if (requestedSchema != null) {
                JsonElement parsed = requestedSchema instanceof JsonNode
                        ? new com.google.gson.JsonParser().parse(((JsonNode) requestedSchema).toString())
                        : GSON.toJsonTree(requestedSchema);
                if (parsed.isJsonObject()) schema = (JsonObject) parsed;
            }
            JsonObject wrapper = new JsonObject();
            wrapper.add("requestedSchema", schema);
            fields = McpElicitation.parseRequestedSchema(wrapper);
        } catch (RuntimeException malformed) {
            fields = null;
        }
        if (fields == null) return McpElicitation.Response.cancel().toResult();   // 看不懂的 schema：标准要求拒绝
        McpElicitation.Response response;
        try {
            response = handler.apply(new McpElicitation.Request(serverName, message, fields));
        } catch (RuntimeException failed) {
            response = McpElicitation.Response.cancel();
        }
        if (response == null) response = McpElicitation.Response.cancel();
        if (response.accepted()) {
            // 界面给的答案按 schema 再核一遍（必填 / 类型 / 长度）：不合格的不发给服务端，按回绝处理
            JsonObject checked = McpElicitation.validate(fields, response.content);
            response = checked == null ? McpElicitation.Response.decline() : McpElicitation.Response.accept(checked);
        }
        return response.toResult();
    }

    @Override public List<McpToolInfo> listTools() throws McpException {
        List<McpToolInfo> out = new ArrayList<McpToolInfo>();
        String cursor = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            GetToolListRequest req = new GetToolListRequest();
            req.setId(rawId.getAndIncrement());
            if (cursor != null) req.setParams(new Cursor(cursor));
            JsonObject result = resultOf(req, CALL_TIMEOUT_MS);
            for (JsonElement e : arrayOf(result, "tools")) {
                JsonObject t = e.isJsonObject() ? e.getAsJsonObject() : null;
                if (t == null || t.get("name") == null || t.get("name").isJsonNull()) continue;  // 畸形条目（缺 name/非对象）：跳过，不 NPE
                JsonObject annotations=t.has("annotations")&&t.get("annotations").isJsonObject()
                        ?t.getAsJsonObject("annotations"):new JsonObject();
                McpToolInfo info = new McpToolInfo(
                        t.get("name").getAsString(),
                        t.has("description") && !t.get("description").isJsonNull() ? t.get("description").getAsString() : "",
                        t.has("inputSchema") && t.get("inputSchema").isJsonObject()
                                ? t.getAsJsonObject("inputSchema") : new JsonObject(),
                        bool(annotations,"readOnlyHint",false),bool(annotations,"destructiveHint",true),
                        bool(annotations,"idempotentHint",false));
                if (t.has("version") && t.get("version").isJsonPrimitive()) info.version = t.get("version").getAsString();
                else if (t.has("toolVersion") && t.get("toolVersion").isJsonPrimitive()) info.version = t.get("toolVersion").getAsString();
                out.add(info);
            }
            cursor = result.has("nextCursor") && !result.get("nextCursor").isJsonNull()
                    ? result.get("nextCursor").getAsString() : null;
            if (cursor == null || cursor.isEmpty()) return out;
        }
        throw new McpConnectionException("MCP tools/list 超过 " + MAX_PAGES + " 页，中止");
    }

    private static boolean bool(JsonObject value,String key,boolean fallback){
        if(value==null||!value.has(key)||value.get(key).isJsonNull())return fallback;
        try{
            com.google.gson.JsonElement flag=value.get(key);
            return flag.isJsonPrimitive()&&flag.getAsJsonPrimitive().isBoolean()
                    ?flag.getAsBoolean():fallback;
        }catch(RuntimeException malformed){return fallback;}
    }

    static final int MAX_TEXT_CHARS=512_000;
    static String limitText(CharSequence text) {
        if(text==null||text.length()<=MAX_TEXT_CHARS)return text==null?null:text.toString();
        String marker="\n[MCP 文本结果已截断]";
        int end=MAX_TEXT_CHARS-marker.length();
        if(end>0&&Character.isHighSurrogate(text.charAt(end-1)))end--;
        return text.subSequence(0,end).toString()+marker;
    }

    static String resultText(CharSequence text,boolean isError,String name) throws McpException {
        String limited=limitText(text);
        if(isError)throw new McpException(limited==null||limited.length()==0?"MCP 工具调用失败: "+name:limited);
        return limited;
    }

    @Override
    public String callTool(String name, JsonObject args) throws McpException {
        CallToolRequest req = new CallToolRequest(name, args == null ? "{}" : args.toString());
        req.setId(rawId.getAndIncrement());
        JsonObject result = resultOf(req, CALL_TIMEOUT_MS);
        StringBuilder sb = new StringBuilder();
        for (JsonElement e : arrayOf(result, "content")) {
            JsonObject c = e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
            if (sb.length() > 0) sb.append('\n');
            String type = c.has("type") && !c.get("type").isJsonNull() ? c.get("type").getAsString() : null;
            if ("text".equals(type) && c.has("text") && !c.get("text").isJsonNull()) {
                sb.append(c.get("text").getAsString());
            } else {
                sb.append(c.toString());   // image/audio/resource 或缺 type 的畸形项：原样 JSON 文本
            }
        }
        boolean isError = result.has("isError") && !result.get("isError").isJsonNull() && result.get("isError").getAsBoolean();
        return resultText(sb,isError,name);
    }

    @Override
    public McpToolResult callToolResult(String name, JsonObject args) throws McpException {
        CallToolRequest req = new CallToolRequest(name, args == null ? "{}" : args.toString());
        req.setId(rawId.getAndIncrement());
        JsonObject result = resultOf(req, CALL_TIMEOUT_MS);
        StringBuilder sb = new StringBuilder();
        List<ImagePart> images = new ArrayList<ImagePart>();
        int dropped = 0;
        for (JsonElement e : arrayOf(result, "content")) {
            JsonObject c = e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
            String type = c.has("type") && !c.get("type").isJsonNull() ? c.get("type").getAsString() : null;
            boolean hasImage = c.has("data") && c.get("data").isJsonPrimitive() && c.has("mimeType")
                    && c.get("mimeType").isJsonPrimitive();
            if ("image".equals(type) && hasImage) {
                String data = c.get("data").getAsString();
                String mime = c.get("mimeType").getAsString();
                // base64 长度换回字节数：超张数或单张超限的不带回来，数一下告诉模型
                if (images.size() >= ImagePart.MAX_IMAGES || data.length() * 3L / 4 > ImagePart.MAX_FILE_BYTES) {
                    dropped++;
                    continue;
                }
                ImagePart part = new ImagePart();
                part.mime = mime;
                part.base64 = data;
                part.name = name + "-" + (images.size() + 1) + "." + extensionOf(mime);
                images.add(part);
                continue;
            }
            if (sb.length() > 0) sb.append('\n');
            if ("text".equals(type) && c.has("text") && !c.get("text").isJsonNull()) sb.append(c.get("text").getAsString());
            else sb.append(c.toString());
        }
        JsonObject structured = result.has("structuredContent") && result.get("structuredContent").isJsonObject()
                ? result.getAsJsonObject("structuredContent") : null;
        if (sb.length() == 0 && structured != null) sb.append(structured.toString());   // 只有结构化结果：原样给模型
        if (dropped > 0) sb.append(sb.length() == 0 ? "" : "\n").append("[另有 ").append(dropped)
                .append(" 张图片超出透传上限（最多 ").append(ImagePart.MAX_IMAGES).append(" 张、单张 ")
                .append(ImagePart.MAX_FILE_BYTES / (1024 * 1024)).append(" MiB），没有带回来]");
        boolean isError = result.has("isError") && !result.get("isError").isJsonNull() && result.get("isError").getAsBoolean();
        return McpToolResult.of(resultText(sb,isError,name), images, dropped, structured);
    }

    private static String extensionOf(String mime) {
        int slash = mime == null ? -1 : mime.indexOf('/');
        String sub = slash < 0 ? "png" : mime.substring(slash + 1).replace("jpeg", "jpg").replaceAll("[^a-z0-9]", "");
        return sub.isEmpty() ? "png" : sub;
    }

    @Override public void ping() throws McpException {
        ping(CALL_TIMEOUT_MS);
    }

    @Override public void ping(long timeoutMs) throws McpException {
        if (!connected) throw new McpConnectionException("MCP client not connected");
        resultOf(rawRequest("ping"), timeoutMs);
    }

    // ==================== §3.7 二期：resources / prompts（原始 JSON-RPC，不依赖库协议类） ====================

    @Override
    public List<String> listResources() throws McpException {
        List<String> out = new ArrayList<String>();
        JsonObject result = resultOf(rawRequest("resources/list"), CALL_TIMEOUT_MS);
        for (JsonElement e : arrayOf(result, "resources"))
            out.add(e.isJsonObject() ? e.getAsJsonObject().toString() : e.toString());
        return out;
    }

    @Override
    public String readResource(String uri) throws McpException {
        JsonObject params = new JsonObject();
        params.addProperty("uri", uri);
        JsonObject result = resultOf(rawRequest("resources/read", params), CALL_TIMEOUT_MS);
        StringBuilder sb = new StringBuilder();
        for (JsonElement e : arrayOf(result, "contents")) {
            JsonObject c = e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
            if (sb.length() > 0) sb.append('\n');
            if (c.has("text") && !c.get("text").isJsonNull()) sb.append(c.get("text").getAsString());
            else sb.append(c.toString());
        }
        return sb.toString();
    }

    @Override
    public List<String> listPrompts() throws McpException {
        List<String> out = new ArrayList<String>();
        JsonObject result = resultOf(rawRequest("prompts/list"), CALL_TIMEOUT_MS);
        for (JsonElement e : arrayOf(result, "prompts"))
            out.add(e.isJsonObject() ? e.getAsJsonObject().toString() : e.toString());
        return out;
    }

    @Override
    public String getPrompt(String name, java.util.Map<String, Object> arguments) throws McpException {
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        if (arguments != null && !arguments.isEmpty()) {
            JsonObject args = new JsonObject();
            for (java.util.Map.Entry<String, Object> e : arguments.entrySet())
                args.addProperty(e.getKey(), String.valueOf(e.getValue()));
            params.add("arguments", args);
        }
        JsonObject result = resultOf(rawRequest("prompts/get", params), CALL_TIMEOUT_MS);
        StringBuilder sb = new StringBuilder();
        for (JsonElement e : arrayOf(result, "messages")) {
            JsonObject m = e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
            if (sb.length() > 0) sb.append('\n');
            String role = m.has("role") && !m.get("role").isJsonNull() ? m.get("role").getAsString() : "";
            JsonObject content = m.has("content") && m.get("content").isJsonObject()
                    ? m.getAsJsonObject("content") : new JsonObject();
            String text = content.has("text") && !content.get("text").isJsonNull()
                    ? content.get("text").getAsString() : content.toString();
            sb.append(role.isEmpty() ? "" : "[" + role + "] ").append(text);
        }
        return sb.toString();
    }

    /** 构造原始 JSON-RPC 请求（无参数） */
    private com.ajaxjs.mcp.protocol.McpRequest rawRequest(String method) {
        return rawRequest(method, null);
    }

    /** 构造原始 JSON-RPC 请求（库基类有 setMethod；params 经子类字段承载由 toString 拼装） */
    private com.ajaxjs.mcp.protocol.McpRequest rawRequest(String method, JsonObject params) {
        RawJsonRequest req = new RawJsonRequest(params == null ? null : params.toString());
        req.setMethod(method);
        req.setId(rawId.getAndIncrement());
        return req;
    }

    /** 自定义 JSON-RPC 请求：getParams 带 @JsonRawValue 由 Jackson 原样嵌入（transport 用 JsonUtils.toJson 序列化） */
    static final class RawJsonRequest extends com.ajaxjs.mcp.protocol.McpRequest {
        private final String paramsJson;

        RawJsonRequest(String paramsJson) { this.paramsJson = paramsJson; }

        @com.fasterxml.jackson.annotation.JsonRawValue
        public String getParams() { return paramsJson; }
    }

    /** 发原始请求并取 result 节点（gson 视角，字段零损耗） */
    private JsonObject resultOf(com.ajaxjs.mcp.protocol.McpRequest req, long timeoutMs) throws McpException {
        McpTransport current = transport;
        if (current == null) throw new McpConnectionException("MCP client not connected");
        JsonNode resp;
        try {
            resp = current.sendRequestWithResponse(req).get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new McpConnectionException("MCP 调用超时: " + req.getMethod());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpConnectionException("MCP 调用被中断: " + req.getMethod());
        } catch (Exception e) {
            // 只是这一个请求等过了头（传输按请求的上限掐的）：普通的调用失败，不算连接层出错，
            // 管理器不会因此拆掉整条连接去重连（2026-12-09 审计 P0-12）
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof McpRequestTimeout)
                throw new McpException("MCP 调用超时: " + req.getMethod() + "（" + cause.getMessage() + "）");
            throw new McpConnectionException("MCP 调用失败: " + rootMessage(e), e);
        }
        if (resp == null) return new JsonObject();
        JsonObject msg = McpJson.toJsonObject(resp);
        if (msg.has("error")) {
            JsonObject err = msg.getAsJsonObject("error");
            throw new McpException("MCP 错误: "
                    + (err.has("message") ? err.get("message").getAsString() : err.toString()));
        }
        return msg.has("result") && msg.get("result").isJsonObject() ? msg.getAsJsonObject("result") : new JsonObject();
    }

    /** 从 result 取数组字段（gson 视角；缺失/非数组 → 空列表） */
    private static List<JsonElement> arrayOf(JsonObject result, String key) {
        if (result.has(key) && result.get(key).isJsonArray()) {
            List<JsonElement> out = new ArrayList<JsonElement>();
            for (JsonElement e : result.getAsJsonArray(key)) out.add(e);
            return out;
        }
        return Collections.emptyList();
    }

    @Override public void close() {
        connected = false;
        McpClient closing = client;
        client = null;
        if (closing != null)
            try {
                closing.close();
            } catch (RuntimeException ignored) { }
        McpTransport used = transport;
        if (used != null)
            try {
                used.close();   // 库关过一次也没关系：传输的 close 都是幂等的；握手没建客户端就失败时靠它回收子进程
            } catch (Exception ignored) { }
    }

    // ==================== §3.7 P1：能力协商 ====================

    private volatile McpProgressAndCancel.Capabilities caps;
    private volatile boolean capsProbed;

    /**
     * 能力快照。自有的传输记着握手响应，直接读 serverCapabilities；库的传输拿不到握手响应
     * （被库消费了），只能惰性探测：分别试 tools / prompts / resources 清单，成功即标记能力。
     */
    @Override
    public McpProgressAndCancel.Capabilities capabilities() {
        if (!connected) return McpProgressAndCancel.Capabilities.none();
        if (!capsProbed) {
            capsProbed = true;
            JsonNode initialize = null;
            if (transport instanceof McpHttpTransport) initialize = ((McpHttpTransport) transport).initializeResult();
            else if (transport instanceof McpStdioTransport) initialize = ((McpStdioTransport) transport).initializeResult();
            caps = initialize == null ? probeCapabilities()
                    : McpProgressAndCancel.Capabilities.parse(McpJson.toJsonObject(initialize));
        }
        return caps == null ? McpProgressAndCancel.Capabilities.none() : caps;
    }

    /** 惰性探测（库的传输）：分别尝试 tools/prompts/resources 清单，成功即标记能力 */
    private McpProgressAndCancel.Capabilities probeCapabilities() {
        boolean tools = false, prompts = false, resources = false;
        try {
            listTools();
            tools = true;
        } catch (Exception ignored) { }
        try {
            listPrompts();
            prompts = true;
        } catch (Exception ignored) { }
        try {
            listResources();
            resources = true;
        } catch (Exception ignored) { }
        return new McpProgressAndCancel.Capabilities(tools, prompts, resources, false, false);
    }

    @Override
    public void sendCancelled(String requestId, String reason) {
        if (!connected) return;
        try {
            com.ajaxjs.mcp.protocol.McpRequest req = rawRequest(
                    "notifications/cancelled",
                    McpProgressAndCancel.cancelledNotification(requestId, reason)
                            .getAsJsonObject("params"));
            transport.sendRequestWithoutResponse(req);
        } catch (Exception ignored) {   // 断开/不支持时静默（取消尽力而为）
        }
    }

    // ==================== 2026-12-07 W10 ====================

    @Override public String protocolVersion() { return negotiated; }

    /** 当前传输（同包的测试看关闭有没有把事件流收干净） */
    McpTransport transport() { return transport; }

    @Override
    public void setRoots(List<String> uris) {
        List<String> kept = new ArrayList<String>();
        if (uris != null) for (String uri : uris) if (uri != null && !uri.trim().isEmpty()) kept.add(uri.trim());
        boolean changed = !kept.equals(roots);
        roots = Collections.unmodifiableList(kept);
        McpClient current = client;
        if (!changed || current == null || !connected) return;
        // 连着的时候改根目录：换掉 roots/list 的答案，再通知服务端
        current.setRoots(roots(), true);
        try {
            current.notifyRootsChanged();
        } catch (RuntimeException notConnected) {
            // 下一次握手会带上新的根目录
        }
    }

    /** 根目录 → 库的 Root（名字取路径最后一段，没有就用整个 uri） */
    private List<Root> roots() {
        List<Root> out = new ArrayList<Root>();
        for (String uri : roots) {
            String name = uri;
            try {
                java.net.URI parsed = java.net.URI.create(uri);
                String path = parsed.getPath();
                if (path != null && !path.trim().isEmpty()) {
                    while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
                    name = path.substring(path.lastIndexOf('/') + 1);
                }
            } catch (RuntimeException notAnUri) { /* 非 uri 形态的根：名字就用它 */ }
            out.add(new Root(uri, name));
        }
        return out;
    }

    @Override public void setOnToolsListChanged(Runnable listener) {
        onToolsListChanged = listener;
    }

    @Override public void setOnDisconnect(Runnable listener) {
        onDisconnect = listener;   // 自有传输的断连回调在握手前就接好了（wire），这里只换监听器
    }

    /** 最近一次连接断开的原因（传输报上来的：子进程退出码 + stderr 末尾 / 事件流断开）；没断过 = null */
    public String disconnectReason() { return lostReason; }

    @Override
    public void setElicitationHandler(Function<McpElicitation.Request, McpElicitation.Response> handler) {
        elicitationHandler = handler;
        // 连上之后才接的：协商到的版本支持就补登记（握手时没向服务端声明这项能力，服务端一般不会来问）
        McpClient current = client;
        if (handler != null && current != null && connected && ELICITATION_VERSION.equals(negotiated))
            current.setElicitationHandler(this::elicit);
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
    }
}
