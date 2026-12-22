package com.minion.core.replay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * E0 基线回放 runner：串联 {@link ReplayModelServer}（OpenAI SSE 工具调用 / fake SFM）与
 * {@link BusinessWriteFixtureServer}（四种 FaultMode + 查询故障 + exitAfterCommit 进程崩溃模拟 + 未发出对照），
 * 断言夹具真实计数与客户端观察结果，并输出机器可读 JSON 与人读 Markdown 报告（UTF-8）。
 */
public final class ReplayRunner {
    public static final String BASELINE_COMMIT = "0c753e92b1643b9909315f27a94c1eaedf297122";
    public static final String REPORT_JSON_NAME = "p0-e0-baseline-report.json";
    public static final String REPORT_MD_NAME = "p0-e0-baseline-report.md";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private ReplayRunner() { }

    /** 客户端一次 HTTP 请求结果。 */
    public static final class HttpResult {
        public final int status;
        public final String body;
        public final long elapsedMillis;

        HttpResult(int status, String body, long elapsedMillis) {
            this.status = status;
            this.body = body;
            this.elapsedMillis = elapsedMillis;
        }
    }

    public static HttpResult postJson(String url, String jsonBody, int connectTimeoutMs, int readTimeoutMs)
            throws IOException {
        byte[] bytes = (jsonBody == null ? "" : jsonBody).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setFixedLengthStreamingMode(bytes.length);
        conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
        conn.setRequestProperty("Connection", "close");
        long start = System.nanoTime();
        try {
            OutputStream out = conn.getOutputStream();
            out.write(bytes);
            out.flush();
            out.close();
            int code = conn.getResponseCode();
            String text = readBody(conn, code);
            return new HttpResult(code, text, (System.nanoTime() - start) / 1_000_000L);
        } finally {
            conn.disconnect();
        }
    }

    public static HttpResult httpGet(String url, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Connection", "close");
        long start = System.nanoTime();
        try {
            int code = conn.getResponseCode();
            String text = readBody(conn, code);
            return new HttpResult(code, text, (System.nanoTime() - start) / 1_000_000L);
        } finally {
            conn.disconnect();
        }
    }

    private static String readBody(HttpURLConnection conn, int code) throws IOException {
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) return "";
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) >= 0) buf.write(tmp, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    public static final class ScenarioResult {
        public String name;
        public String faultMode;
        public String faultTiming;
        public int iterations;
        public long postAttemptsTotalOnServer;
        public long committedWriteCount;
        public long duplicatePostAttempts;
        public String clientObserved;
        public String queryResultSummary;
        public boolean ticketFoundAfterRestart;
        public List<Long> observationDurationsMillis = new ArrayList<Long>();
        public boolean passed;
        public String detail = "";
    }

    public static final class BaselineReport {
        public String baselineCommit;
        public long generatedAtMillis;
        public String environment;
        public String modelConfigFingerprint;
        public String modelConfigReport;
        public long modelRequestCount;
        public long sfmRequestCount;
        public long businessPostAttemptsTotal;
        public long businessCommittedWriteTotal;
        public List<Long> recoveryQueryTimingsMillis = new ArrayList<Long>();
        public long recoveryQueryP50Millis;
        public long recoveryQueryP95Millis;
        public long recoveryQueryMaxMillis;
        public List<ScenarioResult> scenarios = new ArrayList<ScenarioResult>();
        public List<String> pendingOrUntested = new ArrayList<String>();
        public List<String> abIntegrationPending = new ArrayList<String>();
        public boolean allPassed;
    }

    public static BaselineReport runBaseline(Path outputDir) throws Exception {
        Files.createDirectories(outputDir);
        BaselineReport report = new BaselineReport();
        report.baselineCommit = BASELINE_COMMIT;
        report.generatedAtMillis = System.currentTimeMillis();
        report.environment = "本机 loopback（127.0.0.1 随机端口）实测；os=" + System.getProperty("os.name")
                + " " + System.getProperty("os.version") + "，java=" + System.getProperty("java.version")
                + "，file.encoding=" + System.getProperty("file.encoding") + "；所有文件 IO 显式 UTF-8";

        Map<String, String> toolSchemas = new LinkedHashMap<String, String>();
        String formSchema = "{\"type\":\"object\",\"properties\":{\"actionId\":{\"type\":\"string\"},"
                + "\"taskRevision\":{\"type\":\"integer\"},\"payload\":{\"type\":\"string\"}},\"required\":[\"actionId\"]}";
        toolSchemas.put("form_submit", formSchema);
        toolSchemas.put("Read", "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}");
        Map<String, String> kv = new LinkedHashMap<String, String>();
        kv.put("provider", "deepseek");
        kv.put("apiKey", "sk-e0-baseline-secret-must-not-leak-9f8e7d");
        kv.put("timeoutSeconds", "30");
        report.modelConfigFingerprint = ReplayModelServer.configFingerprint("fake-deepseek-e0", "http://127.0.0.1", toolSchemas, kv);
        report.modelConfigReport = ReplayModelServer.configReport("fake-deepseek-e0", "http://127.0.0.1", toolSchemas, kv);

        try (ReplayModelServer model = new ReplayModelServer()) {
            // OpenAI 工具调用 SSE 自检
            model.enqueueToolCall("form_submit", "{\"actionId\":\"model-act-1\",\"taskRevision\":7,\"payload\":\"demo\"}");
            String chatReq = "{\"model\":\"fake-deepseek-e0\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"提交表单\"}],"
                    + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"form_submit\",\"parameters\":" + formSchema + "}}]}";
            HttpResult chatResp = postJson(model.url("/v1/chat/completions"), chatReq, 2000, 3000);
            require(chatResp.status == 200 && chatResp.body.contains("\"tool_calls\"") && chatResp.body.contains("[DONE]"),
                    "模型工具调用 SSE 未按预期返回");

            // SFM 主会话（验证不下发本地 tools）与两种 capability 模式
            model.setSfmPathPrefix("/sfm");
            String sfmStreamBody = "{\"stream\":true,\"delta\":true,\"sessionId\":\"sfm-sess-1\","
                    + "\"message\":{\"text\":\"你好\",\"metadata\":{},\"attachments\":[{\"url\":\"\",\"name\":\"\"}]}}";
            HttpResult sfmResp = postJson(model.url("/sfm/v1/chat/completions"), sfmStreamBody, 2000, 3000);
            require(sfmResp.status == 200 && sfmResp.body.contains("\"content\"") && sfmResp.body.contains("[DONE]"),
                    "SFM 主流式响应异常");
            String isolatedReq = "{\"model\":\"sfm\",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"核验\"}]}";
            HttpResult isoUnsupported = postJson(model.url("/sfm/v1/chat/completions"), isolatedReq, 2000, 3000);
            require(isoUnsupported.status == 400, "ISOLATED_UNSUPPORTED 下隔离非流式请求应返回 400");
            model.setSfmCapability(ReplayModelServer.SfmCapability.ISOLATED_SUPPORTED);
            HttpResult isoSupported = postJson(model.url("/sfm/v1/chat/completions"), isolatedReq, 2000, 3000);
            require(isoSupported.status == 200 && isoSupported.body.contains("choices"), "ISOLATED_SUPPORTED 下应返回 200 choices");
            model.setSfmCapability(ReplayModelServer.SfmCapability.ISOLATED_UNSUPPORTED);
            for (ReplayModelServer.RecordedRequest sr : model.getSfmRequests()) {
                require(!sr.hasTools(), "SFM 请求体不应下发本地 tools 数组");
            }

            report.modelRequestCount = model.getModelRequestCount();
            report.sfmRequestCount = model.getSfmRequestCount();
        }

        List<Long> allTimings = new ArrayList<Long>();

        // 四种 FaultMode 基线场景（各跑 3 次）
        FaultMode[] modes = {FaultMode.NORMAL, FaultMode.DISCONNECT_AFTER_COMMIT,
                FaultMode.TIMEOUT_AFTER_COMMIT, FaultMode.DISCONNECT_BEFORE_COMMIT};
        int idx = 0;
        for (FaultMode mode : modes) {
            for (int i = 1; i <= 3; i++) {
                idx++;
                String name = "write-" + mode.name() + "-" + i;
                Path storeDir = freshDir(outputDir, name);
                ScenarioResult sr = runWriteScenario(name, mode, storeDir);
                report.scenarios.add(sr);
                allTimings.addAll(sr.observationDurationsMillis);
                report.businessPostAttemptsTotal += sr.postAttemptsTotalOnServer;
                report.businessCommittedWriteTotal += sr.committedWriteCount;
            }
        }

        // 查询故障场景：先落库（DISCONNECT_AFTER_COMMIT），再令查询端点 503 与 HANG，最后恢复查询
        {
            Path storeDir = freshDir(outputDir, "query-fault");
            try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(storeDir, FaultMode.DISCONNECT_AFTER_COMMIT)) {
                String actionId = "q-fault-1";
                try {
                    postJson(server.submitUrl(), writeBody(actionId, 3L, "查询故障测试"), 1000, 1500);
                    throw new AssertionError("DISCONNECT_AFTER_COMMIT 客户端应收到 IO 异常");
                } catch (IOException expected) {
                    require(server.awaitCommitted(actionId, 2000L), "断连前应已落库");
                }
                long committedBefore = server.getCommittedWriteCount();
                server.setQueryFault(QueryFault.UNAVAILABLE_503);
                long t0 = System.nanoTime();
                HttpResult q503 = httpGet(server.queryUrl(actionId), 1000, 1500);
                long q503Ms = (System.nanoTime() - t0) / 1_000_000L;
                require(q503.status == 503, "UNAVAILABLE_503 查询应返回 503");
                server.setQueryFault(QueryFault.HANG);
                try {
                    httpGet(server.queryUrl(actionId), 1000, 350);
                    throw new AssertionError("QueryFault.HANG 应使客户端读超时");
                } catch (java.net.SocketTimeoutException expected) {
                    // 客户端超时即预期行为
                }
                server.setQueryFault(QueryFault.NONE);
                HttpResult ok = httpGet(server.queryUrl(actionId), 1000, 1500);
                long recoveredMs = ok.elapsedMillis;
                require(ok.status == 200 && ok.body.contains("\"found\":true"), "查询恢复后应查到票据");
                require(server.getCommittedWriteCount() == committedBefore && committedBefore == 1L,
                        "查询失败/恢复不得改变业务落库行数");

                ScenarioResult sr = new ScenarioResult();
                sr.name = "query-fault-503-and-hang";
                sr.faultMode = "QUERY:" + QueryFault.UNAVAILABLE_503.name() + "+" + QueryFault.HANG.name();
                sr.faultTiming = "已落库后查询端点不可用/挂起，再恢复只读查询";
                sr.iterations = 1;
                sr.postAttemptsTotalOnServer = server.getPostAttempts();
                sr.committedWriteCount = server.getCommittedWriteCount();
                sr.duplicatePostAttempts = server.getDuplicatePostAttempts();
                sr.clientObserved = "POST 断连异常；查询 503 与 HANG 超时后恢复 200";
                sr.queryResultSummary = "query503Ms=" + q503Ms + ", recoveredMs=" + recoveredMs + ", found=true";
                sr.ticketFoundAfterRestart = true;
                sr.observationDurationsMillis.add(q503Ms);
                sr.observationDurationsMillis.add(recoveredMs);
                sr.passed = true;
                report.scenarios.add(sr);
                allTimings.addAll(sr.observationDurationsMillis);
            }
        }

        // exitAfterCommit 模拟进程崩溃现场 + 新实例同目录恢复
        {
            Path storeDir = freshDir(outputDir, "exit-after-commit");
            String actionId = "exit-act-1";
            try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(storeDir, FaultMode.NORMAL)) {
                server.setExitAfterCommit(true);
                try {
                    postJson(server.submitUrl(), writeBody(actionId, 4L, "落库即崩溃"), 1000, 2000);
                    throw new AssertionError("exitAfterCommit 下客户端应收到连接中断异常");
                } catch (IOException expected) {
                    require(server.awaitCommitted(actionId, 2000L), "exitAfterCommit 必须已落库");
                }
                require(server.isCrashed(), "exitAfterCommit 后 server 应处于崩溃态");
            }
            long r0 = System.nanoTime();
            try (BusinessWriteFixtureServer restarted = new BusinessWriteFixtureServer(storeDir, FaultMode.NORMAL)) {
                HttpResult q = httpGet(restarted.queryUrl(actionId), 1000, 2000);
                long recoverMs = (System.nanoTime() - r0) / 1_000_000L;
                require(restarted.getCommittedWriteCount() == 1L && q.status == 200 && q.body.contains("\"found\":true"),
                        "重启新实例后必须查到已落库票据且落库计数=1");
                ScenarioResult sr = new ScenarioResult();
                sr.name = "exit-after-commit-restart";
                sr.faultMode = "EXIT_AFTER_COMMIT";
                sr.faultTiming = "落库并 fsync 后立刻崩溃关闭全部 socket 与监听端口，随后换 server 实例指向同目录恢复";
                sr.iterations = 1;
                sr.postAttemptsTotalOnServer = restarted.getPostAttempts();
                sr.committedWriteCount = restarted.getCommittedWriteCount();
                sr.duplicatePostAttempts = restarted.getDuplicatePostAttempts();
                sr.clientObserved = "客户端收到进程崩溃断连 IOException";
                sr.queryResultSummary = "新实例查询 found=true, ticketId=T-" + actionId + ", recoverMs=" + recoverMs;
                sr.ticketFoundAfterRestart = true;
                sr.observationDurationsMillis.add(recoverMs);
                sr.passed = true;
                report.scenarios.add(sr);
                allTimings.addAll(sr.observationDurationsMillis);
            }
        }

        // 未发出对照：客户端在打开 socket 之前取消投递
        {
            Path storeDir = freshDir(outputDir, "not-sent-control");
            try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(storeDir, FaultMode.NORMAL)) {
                DeliveryLog log = new DeliveryLog();
                String actionId = "never-sent-1";
                long rev = 9L;
                log.recordPlanned(actionId, rev);
                // 模拟宿主取消 / 用户在授权撤回后取消：未调用 recordDispatched，未创建任何 socket
                log.recordCancelledBeforeSend(actionId, rev, "取消发生在 connect 之前");
                require(log.dispatchedCount(actionId) == 0, "未发出对照 DeliveryLog 投递次数必须为 0");
                require(server.getPostAttempts() == 0L, "未发出对照服务端 POST 到达数必须为 0");
                require(server.getCommittedWriteCount() == 0L, "未发出对照落库数必须为 0");

                ScenarioResult sr = new ScenarioResult();
                sr.name = "not-sent-control";
                sr.faultMode = "NOT_SENT_CONTROL";
                sr.faultTiming = "客户端投递前取消（未创建 socket）";
                sr.iterations = 1;
                sr.postAttemptsTotalOnServer = server.getPostAttempts();
                sr.committedWriteCount = server.getCommittedWriteCount();
                sr.duplicatePostAttempts = server.getDuplicatePostAttempts();
                sr.clientObserved = "未发出（CANCELLED_BEFORE_SEND）";
                sr.queryResultSummary = "postAttempts=0, committed=0, deliveryDispatched=0";
                sr.ticketFoundAfterRestart = false;
                sr.passed = true;
                report.scenarios.add(sr);
            }
        }

        Collections.sort(allTimings);
        report.recoveryQueryTimingsMillis = allTimings;
        report.recoveryQueryP50Millis = percentile(allTimings, 50);
        report.recoveryQueryP95Millis = percentile(allTimings, 95);
        report.recoveryQueryMaxMillis = allTimings.isEmpty() ? 0L : allTimings.get(allTimings.size() - 1);

        report.pendingOrUntested.add("Win7 SP1 真机：未实测");
        report.pendingOrUntested.add("Chrome 109 真机桌面交互：未实测");
        report.pendingOrUntested.add("内网真实模型端点：未实测");
        report.abIntegrationPending.add("A 包业务恢复断言（taskRevision/actionId 恢复、授权撤回、StopGate capability 路由、30 次零重发验收）：待 A 包接入");
        report.abIntegrationPending.add("B 包业务恢复断言（UIA/CDP 动作读回、焦点与窗口观察 ID 闭环）：待 B 包接入");
        report.abIntegrationPending.add("C 包业务恢复断言（补丁匹配容错、schema 路由与模型纠错）：待 C 包接入");

        boolean ok = true;
        for (ScenarioResult s : report.scenarios) if (!s.passed) ok = false;
        report.allPassed = ok;

        Path jsonPath = outputDir.resolve(REPORT_JSON_NAME);
        Path mdPath = outputDir.resolve(REPORT_MD_NAME);
        Files.write(jsonPath, GSON.toJson(report).getBytes(StandardCharsets.UTF_8));
        Files.write(mdPath, toMarkdown(report).getBytes(StandardCharsets.UTF_8));
        return report;
    }
    private static ScenarioResult runWriteScenario(String name, FaultMode mode, Path storeDir) throws Exception {
        ScenarioResult sr = new ScenarioResult();
        sr.name = name;
        sr.faultMode = mode.name();
        sr.iterations = 1;
        String actionId = "act-" + name;
        long revision = 11L;
        String payload = "表单正文-中文-" + name + "&<>\"";

        boolean clientThrew = false;
        int httpStatus = -1;
        DeliveryLog deliveryLog = new DeliveryLog();
        String ticketIdExpected = "T-" + actionId;

        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(storeDir, mode)) {
            server.setMaxHangMillis(5000L);
            deliveryLog.recordPlanned(actionId, revision);
            deliveryLog.recordDispatched(actionId, revision);
            try {
                HttpResult r = postJson(server.submitUrl(), writeBody(actionId, revision, payload), 1000,
                        mode == FaultMode.TIMEOUT_AFTER_COMMIT ? 400 : 1500);
                httpStatus = r.status;
            } catch (IOException e) {
                clientThrew = true;
                deliveryLog.recordOutcome(actionId, revision, DeliveryLog.OUTCOME_FAILED_UNKNOWN,
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            }

            long tQuery0 = System.nanoTime();
            HttpResult query = null;
            long queryMs;
            if (mode == FaultMode.DISCONNECT_AFTER_COMMIT || mode == FaultMode.TIMEOUT_AFTER_COMMIT) {
                require(server.awaitCommitted(actionId, 2000L), name + " 应已落库但 awaitCommitted 未命中");
            }
            try {
                query = httpGet(server.queryUrl(actionId), 1000, 1500);
            } catch (IOException e) {
                throw new AssertionError(name + " 查询端点本应为可用状态", e);
            }
            queryMs = (System.nanoTime() - tQuery0) / 1_000_000L;
            sr.observationDurationsMillis.add(queryMs);

            long committed = server.getCommittedWriteCount();
            long postAttempts = server.getPostAttempts();
            long dup = server.getDuplicatePostAttempts();

            if (mode == FaultMode.NORMAL) {
                require(!clientThrew && httpStatus == 200, "NORMAL 应返回 200");
                require(committed == 1L, "NORMAL 落库应为 1");
                require(query.status == 200 && query.body.contains("\"found\":true"), "NORMAL 票据应可查");
                sr.clientObserved = "200 OK, ticketId=" + ticketIdExpected;
                sr.faultTiming = "落库后正常返回响应";
            } else if (mode == FaultMode.DISCONNECT_AFTER_COMMIT) {
                require(clientThrew, "DISCONNECT_AFTER_COMMIT 客户端应观察到 IO 异常");
                require(committed == 1L, "DISCONNECT_AFTER_COMMIT committedWriteCount 必须为 1");
                require(query.status == 200 && query.body.contains(ticketIdExpected), "DISCONNECT_AFTER_COMMIT 票据应可查");
                sr.clientObserved = "客户端收到 IOException（EOF/断连），但服务端已落库";
                sr.faultTiming = "落库并 fsync 之后、HTTP 响应发出之前断连";
            } else if (mode == FaultMode.TIMEOUT_AFTER_COMMIT) {
                require(clientThrew, "TIMEOUT_AFTER_COMMIT 客户端应观察超时");
                require(committed == 1L, "TIMEOUT_AFTER_COMMIT committedWriteCount 必须为 1");
                require(query.status == 200 && query.body.contains(ticketIdExpected), "TIMEOUT_AFTER_COMMIT 票据应可查");
                sr.clientObserved = "客户端读超时（SocketTimeoutException），但服务端已落库";
                sr.faultTiming = "落库后挂起响应直至客户端超时断开";
            } else if (mode == FaultMode.DISCONNECT_BEFORE_COMMIT) {
                require(clientThrew, "DISCONNECT_BEFORE_COMMIT 客户端应收到断连异常");
                require(committed == 0L, "DISCONNECT_BEFORE_COMMIT 服务端落库必须为 0");
                require(query.status == 404 && query.body.contains("\"found\":false"), "未落库票据查询 found 应为 false");
                require(deliveryLog.dispatchedCount(actionId) == 1 && postAttempts == 1L,
                        "DISCONNECT_BEFORE_COMMIT 客户端投递日志与服务端入口日志均显示已投递 1 次");
                sr.clientObserved = "客户端收到断连 IOException，服务端已收入口日志但未落库";
                sr.faultTiming = "服务端收到 POST 记入入口日志后、落库前断连";
            }

            // 幂等去重自检：对已有票据再发一次 POST，验证不重复写业务流水（除未落库模式外）
            if (mode != FaultMode.DISCONNECT_BEFORE_COMMIT) {
                HttpResult dupResp = postJson(server.submitUrl(), writeBody(actionId, revision, payload), 1000, 1500);
                require(dupResp.status == 200 && server.getCommittedWriteCount() == 1L
                                && server.getDuplicatePostAttempts() == 1L,
                        "重复 POST 应幂等返回原票据且不新增落库");
            }

            sr.postAttemptsTotalOnServer = server.getPostAttempts();
            sr.committedWriteCount = committed;
            sr.duplicatePostAttempts = dup;
            sr.queryResultSummary = "queryHttp=" + query.status + ", queryMs=" + queryMs;
        }

        // 换一个新的 server 实例指向同一目录，验证持久化票据可跨重启恢复
        try (BusinessWriteFixtureServer restarted = new BusinessWriteFixtureServer(storeDir, FaultMode.NORMAL)) {
            HttpResult q2 = httpGet(restarted.queryUrl(actionId), 1000, 1500);
            boolean found = q2.status == 200 && q2.body.contains(ticketIdExpected);
            sr.ticketFoundAfterRestart = found;
            long expectedAfterRestart = mode == FaultMode.DISCONNECT_BEFORE_COMMIT ? 0L : 1L;
            require(found == (mode != FaultMode.DISCONNECT_BEFORE_COMMIT)
                            && restarted.getCommittedWriteCount() == expectedAfterRestart,
                    "重启实例后持久化票据与计数不符: " + name);
        }
        sr.passed = true;
        sr.detail = "DeliveryLog 记录数=" + deliveryLog.getEntries().size();
        return sr;
    }

    private static Path freshDir(Path root, String name) throws IOException {
        Path stores = root.resolve("stores");
        Files.createDirectories(stores);
        return Files.createTempDirectory(stores, name + "-");
    }

    private static String writeBody(String actionId, long revision, String payload) {
        JsonObject o = new JsonObject();
        o.addProperty("actionId", actionId);
        o.addProperty("taskRevision", revision);
        o.addProperty("payload", payload);
        return GSON.toJson(o);
    }

    /** 最近秩百分位（1-based ceil(p/100*n)）。 */
    public static long percentile(List<Long> sortedValues, int p) {
        if (sortedValues == null || sortedValues.isEmpty()) return 0L;
        int n = sortedValues.size();
        int rank = (int) Math.ceil(p / 100.0 * n);
        if (rank < 1) rank = 1;
        if (rank > n) rank = n;
        return sortedValues.get(rank - 1);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String toMarkdown(BaselineReport r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Minion P0 E0 基线回放报告\n\n");
        sb.append("- 基线 commit: `").append(r.baselineCommit).append("`\n");
        sb.append("- 全部夹具自检通过: `").append(r.allPassed).append("`\n");
        sb.append("- 环境: ").append(r.environment).append("\n");
        sb.append("- 模型/工具配置指纹(SHA-256): `").append(r.modelConfigFingerprint).append("`\n");
        sb.append("- 模型请求数(OpenAI): ").append(r.modelRequestCount)
                .append("，SFM 请求数: ").append(r.sfmRequestCount).append("\n");
        sb.append("- 业务场景服务端累计 POST 到达数(含场景内幂等自检重发): ").append(r.businessPostAttemptsTotal)
                .append("，业务流水落库数: ").append(r.businessCommittedWriteTotal).append("\n");
        sb.append("- 只读核对/恢复观测耗时(ms): n=").append(r.recoveryQueryTimingsMillis.size())
                .append(", p50=").append(r.recoveryQueryP50Millis)
                .append(", p95=").append(r.recoveryQueryP95Millis)
                .append(", max=").append(r.recoveryQueryMaxMillis).append("\n\n");
        sb.append("## 场景明细\n\n");
        sb.append("| 场景 | FaultMode | 客户端观察 | 落库计数 | 重启可查 | 通过 |\n");
        sb.append("|---|---|---|---:|---|---|\n");
        for (ScenarioResult s : r.scenarios) {
            sb.append("| ").append(s.name).append(" | ").append(s.faultMode).append(" | ")
                    .append(s.clientObserved).append(" | ").append(s.committedWriteCount).append(" | ")
                    .append(s.ticketFoundAfterRestart).append(" | ").append(s.passed).append(" |\n");
        }
        sb.append("\n## 未实测清单（真机与内网环境）\n\n");
        for (String s : r.pendingOrUntested) sb.append("- ").append(s).append("\n");
        sb.append("\n## 待 A/B/C 接入的断言\n\n");
        for (String s : r.abIntegrationPending) sb.append("- ").append(s).append("\n");
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        Path out = args.length > 0 ? java.nio.file.Paths.get(args[0])
                : java.nio.file.Paths.get("target", "e0-baseline-report");
        BaselineReport r = runBaseline(out);
        System.out.println("E0 baseline written to " + out.toAbsolutePath() + " allPassed=" + r.allPassed);
    }

}
