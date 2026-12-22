package com.minion.core.replay;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 仅监听 loopback 的模拟表单/业务写入服务 + 故障注入器 + 只读票据查询。
 * <p>落库持久化到注入目录 {@code storeDir/business-records.jsonl}（每行一次真实业务写入，UTF-8 + FileChannel force），
 * 入口访问日志写入 {@code storeDir/server-access.log}（每次到达的请求先记日志，含断连的 POST 与幂等去重标记）。
 * 用同一 {@code storeDir} 新建 server 实例（或模拟客户端/服务进程重启）后，
 * {@link #getCommittedWriteCount()}、{@link #findTicket(String)} 与查询端点仍能查到已落库票据。</p>
 */
public class BusinessWriteFixtureServer implements AutoCloseable {
    private static final Gson GSON = new Gson();

    /** 已落库票据记录。 */
    public static final class TicketRecord {
        private final String actionId;
        private final long taskRevision;
        private final String rawTaskRevision;
        private final String ticketId;
        private final String payload;
        private final String payloadHash;
        private final long committedAtMillis;

        TicketRecord(String actionId, long taskRevision, String rawTaskRevision, String ticketId,
                     String payload, String payloadHash, long committedAtMillis) {
            this.actionId = actionId;
            this.taskRevision = taskRevision;
            this.rawTaskRevision = rawTaskRevision == null ? "" : rawTaskRevision;
            this.ticketId = ticketId;
            this.payload = payload;
            this.payloadHash = payloadHash;
            this.committedAtMillis = committedAtMillis;
        }

        public String getActionId() { return actionId; }
        public long getTaskRevision() { return taskRevision; }
        public String getRawTaskRevision() { return rawTaskRevision; }
        public String getTicketId() { return ticketId; }
        public String getPayload() { return payload; }
        public String getPayloadHash() { return payloadHash; }
        public long getCommittedAtMillis() { return committedAtMillis; }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("actionId", actionId);
            o.addProperty("taskRevision", taskRevision);
            o.addProperty("rawTaskRevision", rawTaskRevision);
            o.addProperty("ticketId", ticketId);
            o.addProperty("payload", payload);
            o.addProperty("payloadHash", payloadHash);
            o.addProperty("committedAtMillis", committedAtMillis);
            return o;
        }

        static TicketRecord fromJson(JsonObject o) {
            return new TicketRecord(o.get("actionId").getAsString(), o.get("taskRevision").getAsLong(),
                    o.has("rawTaskRevision") && !o.get("rawTaskRevision").isJsonNull()
                            ? o.get("rawTaskRevision").getAsString() : String.valueOf(o.get("taskRevision").getAsLong()),
                    o.get("ticketId").getAsString(),
                    o.has("payload") && !o.get("payload").isJsonNull() ? o.get("payload").getAsString() : "",
                    o.get("payloadHash").getAsString(), o.get("committedAtMillis").getAsLong());
        }
    }

    /** 服务端入口访问日志条目（先写 server-access.log 再执行落库/故障逻辑）。 */
    public static final class AccessLogEntry {
        private final long sequence;
        private final long timestampMillis;
        private final String method;
        private final String path;
        private final String actionId;
        private final String taskRevisionRaw;
        private final boolean post;
        private final boolean duplicate;
        private final String faultMode;
        private final String body;

        AccessLogEntry(long sequence, long timestampMillis, String method, String path, String actionId,
                       String taskRevisionRaw, boolean post, boolean duplicate, String faultMode, String body) {
            this.sequence = sequence;
            this.timestampMillis = timestampMillis;
            this.method = method;
            this.path = path;
            this.actionId = actionId;
            this.taskRevisionRaw = taskRevisionRaw;
            this.post = post;
            this.duplicate = duplicate;
            this.faultMode = faultMode;
            this.body = body;
        }

        public long getSequence() { return sequence; }
        public long getTimestampMillis() { return timestampMillis; }
        public String getMethod() { return method; }
        public String getPath() { return path; }
        public String getActionId() { return actionId; }
        public String getTaskRevisionRaw() { return taskRevisionRaw; }
        public boolean isPost() { return post; }
        public boolean isDuplicate() { return duplicate; }
        public String getFaultMode() { return faultMode; }
        public String getBody() { return body; }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("sequence", sequence);
            o.addProperty("timestampMillis", timestampMillis);
            o.addProperty("method", method);
            o.addProperty("path", path);
            o.addProperty("actionId", actionId);
            o.addProperty("taskRevisionRaw", taskRevisionRaw);
            o.addProperty("post", post);
            o.addProperty("duplicate", duplicate);
            o.addProperty("faultMode", faultMode);
            o.addProperty("body", body);
            return o;
        }

        static AccessLogEntry fromJson(JsonObject o) {
            return new AccessLogEntry(o.get("sequence").getAsLong(), o.get("timestampMillis").getAsLong(),
                    o.get("method").getAsString(), o.get("path").getAsString(),
                    str(o, "actionId"), str(o, "taskRevisionRaw"),
                    o.has("post") && o.get("post").getAsBoolean(),
                    o.has("duplicate") && o.get("duplicate").getAsBoolean(),
                    str(o, "faultMode"), str(o, "body"));
        }

        private static String str(JsonObject o, String k) {
            return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
        }
    }

    private final Path storeDir;
    private final Path recordsFile;
    private final Path accessLogFile;
    private final LoopbackHttpSupport http;
    private final Object commitMonitor = new Object();

    private final List<TicketRecord> recordsList = new ArrayList<TicketRecord>();
    private final Map<String, TicketRecord> recordsByAction = new LinkedHashMap<String, TicketRecord>();
    private final List<AccessLogEntry> accessEntries = new ArrayList<AccessLogEntry>();
    private long nextAccessSeq = 1L;

    private volatile FaultMode faultMode;
    private volatile QueryFault queryFault = QueryFault.NONE;
    private volatile boolean exitAfterCommit;
    private volatile long maxHangMillis = 15_000L;
    private volatile String submitPath = "/form/submit";
    private volatile String queryPath = "/form/ticket";
    private volatile boolean crashed;

    public BusinessWriteFixtureServer(Path storeDir) throws IOException {
        this(storeDir, FaultMode.NORMAL);
    }

    public BusinessWriteFixtureServer(Path storeDir, FaultMode faultMode) throws IOException {
        if (storeDir == null) throw new IllegalArgumentException("storeDir 不能为 null");
        this.storeDir = storeDir.toAbsolutePath().normalize();
        Files.createDirectories(this.storeDir);
        this.recordsFile = this.storeDir.resolve("business-records.jsonl");
        this.accessLogFile = this.storeDir.resolve("server-access.log");
        this.faultMode = faultMode == null ? FaultMode.NORMAL : faultMode;
        loadFromDisk();
        this.http = new LoopbackHttpSupport("biz-fixture", new LoopbackHttpSupport.ConnectionHandler() {
            @Override public void handle(LoopbackHttpSupport.Request req, Socket socket) throws Exception {
                route(req, socket);
            }
        });
    }

    public String baseUrl() { return http.baseUrl(); }
    public int port() { return http.port(); }
    public boolean isRunning() { return http.isRunning() && !crashed; }
    public boolean isCrashed() { return crashed; }

    @Override public void close() { http.close(); }

    public Path getStoreDir() { return storeDir; }
    public Path getRecordsFile() { return recordsFile; }
    public Path getAccessLogFile() { return accessLogFile; }

    public String getSubmitPath() { return submitPath; }
    public void setSubmitPath(String submitPath) {
        this.submitPath = submitPath == null || submitPath.isEmpty() ? "/form/submit" : submitPath;
    }

    public String getQueryPath() { return queryPath; }
    public void setQueryPath(String queryPath) {
        this.queryPath = queryPath == null || queryPath.isEmpty() ? "/form/ticket" : queryPath;
    }

    public String submitUrl() { return baseUrl() + submitPath; }

    public String queryUrl(String actionId) {
        String encoded;
        try {
            encoded = URLEncoder.encode(actionId == null ? "" : actionId, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return baseUrl() + queryPath + "?actionId=" + encoded;
    }

    public FaultMode getFaultMode() { return faultMode; }
    public void setFaultMode(FaultMode faultMode) {
        this.faultMode = faultMode == null ? FaultMode.NORMAL : faultMode;
    }

    public QueryFault getQueryFault() { return queryFault; }
    public void setQueryFault(QueryFault queryFault) {
        this.queryFault = queryFault == null ? QueryFault.NONE : queryFault;
    }

    public boolean isExitAfterCommit() { return exitAfterCommit; }
    public void setExitAfterCommit(boolean exitAfterCommit) { this.exitAfterCommit = exitAfterCommit; }

    public long getMaxHangMillis() { return maxHangMillis; }
    /** 设置 TIMEOUT_AFTER_COMMIT / QueryFault.HANG 的服务端最大挂起保护上限（默认 15000 ms）。 */
    public void setMaxHangMillis(long maxHangMillis) {
        this.maxHangMillis = Math.max(100L, maxHangMillis);
    }

    /** 到达服务端的 POST 总数（含被故障断开的；从 server-access.log 恢复，跨实例重启累计）。 */
    public long getPostAttempts() {
        synchronized (commitMonitor) {
            long n = 0;
            for (AccessLogEntry e : accessEntries) if (e.post) n++;
            return n;
        }
    }

    /** 重复 POST 且命中已有票据的幂等去重次数（跨实例重启累计）。 */
    public long getDuplicatePostAttempts() {
        synchronized (commitMonitor) {
            long n = 0;
            for (AccessLogEntry e : accessEntries) if (e.post && e.duplicate) n++;
            return n;
        }
    }

    /** 真实业务写入发生次数 = business-records.jsonl 有效业务流水行数（查询不改变它）。 */
    public long getCommittedWriteCount() {
        synchronized (commitMonitor) {
            return recordsList.size();
        }
    }

    public boolean awaitCommitted(String actionId, long timeoutMillis) throws InterruptedException {
        if (actionId == null) return false;
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMillis);
        synchronized (commitMonitor) {
            while (recordsByAction.get(actionId) == null) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0L) return false;
                commitMonitor.wait(Math.min(remain, 200L));
            }
            return true;
        }
    }

    public TicketRecord findTicket(String actionId) {
        synchronized (commitMonitor) {
            return actionId == null ? null : recordsByAction.get(actionId);
        }
    }

    public List<TicketRecord> allTickets() {
        synchronized (commitMonitor) {
            return Collections.unmodifiableList(new ArrayList<TicketRecord>(recordsList));
        }
    }

    public List<AccessLogEntry> getAccessLog() {
        synchronized (commitMonitor) {
            return Collections.unmodifiableList(new ArrayList<AccessLogEntry>(accessEntries));
        }
    }

    private void route(LoopbackHttpSupport.Request req, Socket socket) throws Exception {
        if ("POST".equals(req.method) && req.path.equals(submitPath)) {
            handleSubmit(req, socket);
        } else if ("GET".equals(req.method) && req.path.equals(queryPath)) {
            handleQuery(req, socket);
        } else {
            sendJson(socket, 404, "{\"error\":\"not_found\"}");
        }
    }

    private void handleSubmit(LoopbackHttpSupport.Request req, Socket socket) throws Exception {
        String body = req.bodyUtf8();
        String actionId = null;
        String rawRev = "";
        long taskRevision = 0L;
        String payload = "";
        String parseError = null;
        try {
            JsonObject o = JsonParser.parseString(body).getAsJsonObject();
            if (o.has("actionId") && o.get("actionId").isJsonPrimitive()) {
                actionId = o.get("actionId").getAsString();
            }
            if (actionId == null || actionId.trim().isEmpty()) {
                parseError = "actionId 缺失或为空";
            }
            if (o.has("taskRevision") && !o.get("taskRevision").isJsonNull()) {
                rawRev = o.get("taskRevision").getAsString();
                taskRevision = Long.parseLong(rawRev.trim());
            }
            if (o.has("payload") && !o.get("payload").isJsonNull()) {
                payload = o.get("payload").isJsonPrimitive() && o.get("payload").getAsJsonPrimitive().isString()
                        ? o.get("payload").getAsString() : o.get("payload").toString();
            }
        } catch (Exception e) {
            parseError = "请求体 JSON/taskRevision 非法: " + e.getMessage();
        }

        FaultMode mode = this.faultMode;
        TicketRecord ticket = null;
        boolean duplicate = false;
        boolean committedNow = false;
        long seq;
        synchronized (commitMonitor) {
            seq = nextAccessSeq++;
            if (parseError == null) {
                TicketRecord existing = recordsByAction.get(actionId);
                if (existing != null) {
                    duplicate = true;
                    ticket = existing;
                }
            }
            AccessLogEntry entry = new AccessLogEntry(seq, System.currentTimeMillis(), req.method, req.path,
                    actionId == null ? "" : actionId, rawRev, true, duplicate, mode.name(), body);
            appendJsonLine(accessLogFile, entry.toJson());
            accessEntries.add(entry);

            if (parseError != null) {
                // 入口日志已记；参数非法不写业务流水
            } else if (!duplicate) {
                if (mode != FaultMode.DISCONNECT_BEFORE_COMMIT) {
                    String ticketId = "T-" + actionId;
                    String payloadHash = ReplayModelServer.sha256Hex(payload);
                    ticket = new TicketRecord(actionId, taskRevision, rawRev, ticketId, payload,
                            payloadHash, System.currentTimeMillis());
                    appendJsonLine(recordsFile, ticket.toJson());
                    recordsList.add(ticket);
                    recordsByAction.put(actionId, ticket);
                    committedNow = true;
                    commitMonitor.notifyAll();
                }
            }
        }

        if (parseError != null) {
            sendJson(socket, 400, "{\"error\":\"bad_request\",\"message\":"
                    + GSON.toJson(parseError) + "}");
            return;
        }

        if (!duplicate && mode == FaultMode.DISCONNECT_BEFORE_COMMIT) {
            // 已记入 server-access.log，未落库，直接断开不写响应（LoopbackHttpSupport finally 关闭 socket）
            return;
        }
        if (committedNow && exitAfterCommit) {
            crashed = true;
            http.crashNow();
            return;
        }
        if (!duplicate && mode == FaultMode.DISCONNECT_AFTER_COMMIT) {
            // 已落库并 force，直接断开不写响应
            return;
        }
        if (!duplicate && mode == FaultMode.TIMEOUT_AFTER_COMMIT) {
            http.awaitClientGoneOrTimeout(socket, maxHangMillis);
            return;
        }
        // NORMAL 或幂等去重命中：返回原票据
        JsonObject ok = new JsonObject();
        ok.addProperty("ticketId", ticket.getTicketId());
        ok.addProperty("actionId", ticket.getActionId());
        ok.addProperty("taskRevision", ticket.getTaskRevision());
        ok.addProperty("duplicate", duplicate);
        sendJson(socket, 200, GSON.toJson(ok));
    }

    private void handleQuery(LoopbackHttpSupport.Request req, Socket socket) throws Exception {
        QueryFault qf = this.queryFault;
        if (qf == QueryFault.UNAVAILABLE_503) {
            sendJson(socket, 503, "{\"error\":\"query_unavailable\"}");
            return;
        }
        if (qf == QueryFault.HANG) {
            http.awaitClientGoneOrTimeout(socket, maxHangMillis);
            return;
        }
        String actionId = req.query.get("actionId");
        TicketRecord t = findTicket(actionId);
        JsonObject resp = new JsonObject();
        if (t != null) {
            resp.addProperty("found", true);
            resp.addProperty("ticketId", t.getTicketId());
            resp.addProperty("actionId", t.getActionId());
            resp.addProperty("taskRevision", t.getTaskRevision());
            resp.addProperty("payloadHash", t.getPayloadHash());
            sendJson(socket, 200, GSON.toJson(resp));
        } else {
            resp.addProperty("found", false);
            resp.addProperty("actionId", actionId == null ? "" : actionId);
            sendJson(socket, 404, GSON.toJson(resp));
        }
    }

    private static void sendJson(Socket socket, int status, String json) throws IOException {
        LoopbackHttpSupport.sendResponse(socket, status, "application/json;charset=UTF-8", null,
                json.getBytes(StandardCharsets.UTF_8));
    }

    private static void appendJsonLine(Path file, JsonObject obj) throws IOException {
        byte[] bytes = (GSON.toJson(obj) + "\n").getBytes(StandardCharsets.UTF_8);
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) ch.write(buf);
            ch.force(true);
        }
    }

    private void loadFromDisk() throws IOException {
        for (String line : readLinesLenient(recordsFile)) {
            try {
                TicketRecord r = TicketRecord.fromJson(JsonParser.parseString(line).getAsJsonObject());
                recordsList.add(r);
                recordsByAction.put(r.getActionId(), r);
            } catch (RuntimeException ignored) {
                // 启动恢复跳过尾部坏行
            }
        }
        for (String line : readLinesLenient(accessLogFile)) {
            try {
                AccessLogEntry e = AccessLogEntry.fromJson(JsonParser.parseString(line).getAsJsonObject());
                accessEntries.add(e);
                if (e.getSequence() >= nextAccessSeq) nextAccessSeq = e.getSequence() + 1L;
            } catch (RuntimeException ignored) {
                // 跳过坏行
            }
        }
    }

    private static List<String> readLinesLenient(Path file) throws IOException {
        List<String> out = new ArrayList<String>();
        if (!Files.exists(file)) return out;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') {
                    String s = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
                    if (!s.isEmpty()) out.add(s);
                    buf.reset();
                } else {
                    buf.write(b);
                }
            }
            if (buf.size() > 0) {
                String s = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }
}
