package com.minion.core.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionEventStore;
import com.minion.core.action.ActionStatus;
import com.minion.core.config.Config;
import com.minion.core.llm.Message;
import com.minion.core.replay.BusinessWriteFixtureServer;
import com.minion.core.replay.DeliveryLog;
import com.minion.core.replay.FaultMode;
import com.minion.core.replay.QueryFault;
import com.minion.core.replay.ReplayRunner;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * A3 硬验收：提交真实生效但回执丢失 30 次（三种时机各 10 次，含 10 次真实 fork JVM 子进程落库后强杀），
 * 加未发出对照组（10 正例 + 授权撤回 / 修订变更 / 合同拒绝 3 负例）、查询端点不可用（10 次 503/HANG 后恢复）、
 * 已发出未落库转人工核对、两会话交错隔离。全程 loopback，Proxy.NO_PROXY，落库计数直接核对磁盘业务流水。
 */
public class P0ReceiptLossRecoveryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SESSION_ID = "p0-recovery-sess";
    private static final long REVISION = 42L;
    private static final String GRANT = "grant-rev-42-fp01";

    /** 测试侧 DeliveryEvidence：E0 DeliveryLog（客户端 socket 写出前后）+ 服务端 server-access.log（POST 入口到达）。 */
    private static RecoveryDecisionSupport.DeliveryEvidence deliveryEvidence(final DeliveryLog dlog,
                                                                             final BusinessWriteFixtureServer server) {
        return new RecoveryDecisionSupport.DeliveryEvidence() {
            @Override public RecoveryDecisionSupport.DeliverySnapshot inspect(String actionId) {
                boolean cancelled = false;
                for (DeliveryLog.Entry e : dlog.forAction(actionId)) {
                    if (DeliveryLog.OUTCOME_CANCELLED_BEFORE_SEND.equals(e.getStage())) cancelled = true;
                }
                int arrivals = 0;
                for (BusinessWriteFixtureServer.AccessLogEntry e : server.getAccessLog()) {
                    if (e.isPost() && actionId.equals(e.getActionId())) arrivals++;
                }
                return new RecoveryDecisionSupport.DeliverySnapshot(
                        dlog.dispatchedCount(actionId), cancelled, arrivals, true);
            }
        };
    }

    private static RecoveryDecisionSupport.AuthorizationChecker authChecker(ConfirmGate gate,
                                                                            final AtomicLong currentRev,
                                                                            final AtomicReference<String> currentGrant,
                                                                            final AtomicBoolean businessValid) {
        return new RecoveryDecisionSupport.SessionAuthorizationChecker(gate, currentRev::get, currentGrant::get,
                businessValid::get);
    }

    private static int postCountFor(BusinessWriteFixtureServer server, String actionId) {
        int n = 0;
        for (BusinessWriteFixtureServer.AccessLogEntry e : server.getAccessLog())
            if (e.isPost() && actionId.equals(e.getActionId())) n++;
        return n;
    }

    /** 独立读磁盘业务流水 business-records.jsonl，按 actionId 精确统计真实写入行数（不只信内存/代理文本）。 */
    private static int committedLinesFor(Path recordsFile, String actionId) throws IOException {
        if (!Files.isRegularFile(recordsFile)) return 0;
        int n = 0;
        for (String line : Files.readAllLines(recordsFile, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty()) continue;
            try {
                JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                if (o.has("actionId") && actionId.equals(o.get("actionId").getAsString())) n++;
            } catch (RuntimeException ignored) { }
        }
        return n;
    }

    /** 真实 JDK HttpURLConnection POST（Proxy.NO_PROXY，禁重定向，短超时）。 */
    private static String postSubmit(String url, String actionId, long rev, String payload, int readTimeoutMs)
            throws IOException {
        String body = "{\"actionId\":\"" + actionId + "\",\"taskRevision\":" + rev
                + ",\"payload\":\"" + payload + "\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(1000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setFixedLengthStreamingMode(bytes.length);
        conn.setUseCaches(false);
        conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
        conn.setRequestProperty("Connection", "close");
        try {
            OutputStream out = conn.getOutputStream();
            out.write(bytes);
            out.flush();
            out.close();
            int code = conn.getResponseCode();
            String text = readBody(conn, code);
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code + ": " + text);
            return text;
        } finally {
            conn.disconnect();
        }
    }

    private static String readBody(HttpURLConnection conn, int code) throws IOException {
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) return "";
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[2048];
            int n;
            while ((n = in.read(tmp)) >= 0) buf.write(tmp, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }

    // ==================== 硬指标：30 次回执丢失（10+10+10） ====================

    public static final class RunRecord {
        public String actionId;
        public String faultType;
        public String faultTiming;
        public String restartPoint;
        public String processHandleFinalState;
        public long recoveryMillis;
        public int postArrivalsOnServerForAction;
        public int autoPostRetryCount;
        public int committedWriteCountForAction;
        public String finalStatus;
        public String ticketId;
        public long taskRevision;
        public boolean wireValidAndHostFactsInjected;
        public boolean passed;
    }

    @Test public void thirtyReceiptLossFaultsExactlyOnceBusinessWriteZeroAutoPost() throws Exception {
        Path root = tmp.newFolder("p0-30-loss").toPath();
        Path bizDir = root.resolve("biz");
        Path ledgerDir = root.resolve("ledger");
        Path ledgerFile = ledgerDir.resolve("shared-action-ledger.jsonl");
        Files.createDirectories(ledgerDir);
        List<RunRecord> records = new ArrayList<RunRecord>();
        List<Long> allDurations = new ArrayList<Long>();
        Map<String, List<Long>> byType = new LinkedHashMap<String, List<Long>>();
        byType.put("DISCONNECT_AFTER_COMMIT", new ArrayList<Long>());
        byType.put("TIMEOUT_AFTER_COMMIT", new ArrayList<Long>());
        byType.put("PROCESS_EXIT_AFTER_COMMIT", new ArrayList<Long>());

        AtomicLong currentRev = new AtomicLong(REVISION);
        AtomicReference<String> currentGrant = new AtomicReference<String>(GRANT);
        AtomicBoolean businessValid = new AtomicBoolean(true);
        ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")),
                new FakeConfirmUi(ConfirmUi.Decision.APPROVE));

        BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(bizDir, FaultMode.NORMAL);
        server.setMaxHangMillis(1500L);
        try {
            for (int i = 0; i < 30; i++) {
                String actionId = "loss-" + i + "-" + UUID.randomUUID().toString().substring(0, 8);
                DeliveryLog dlog = new DeliveryLog();
                ActionLedger beforeRestart = new ActionLedger(ledgerFile, SESSION_ID);
                long beforeCommitted = server.getCommittedWriteCount();
                String faultType;
                String faultTiming;
                String processFinal;
                ActionEvent latestBeforeRecovery;

                if (i < 10) {
                    faultType = "DISCONNECT_AFTER_COMMIT";
                    faultTiming = "服务端写 business-records.jsonl 并 force 落库后不写响应直接断开 socket";
                    processFinal = "client-in-process alive after IOException (no new child process spawned)";
                    server.setFaultMode(FaultMode.DISCONNECT_AFTER_COMMIT);
                    beforeRestart.recordIntentWithId(SESSION_ID, actionId, REVISION, GRANT,
                            "form_submit", "{\"form\":\"" + i + "\"}", false, true, "tc-" + i, "turn-" + i);
                    dlog.recordPlanned(actionId, REVISION);
                    dlog.recordDispatched(actionId, REVISION);
                    beforeRestart.markDispatched(actionId, false);
                    try {
                        postSubmit(server.submitUrl(), actionId, REVISION, "payload-" + i, 1500);
                        fail("DISCONNECT_AFTER_COMMIT 必须抛客户端 IO 异常");
                    } catch (IOException expected) {
                        beforeRestart.recordReceiptLost(actionId, "DISCONNECT_AFTER_COMMIT 回执丢失: " + expected.getClass().getSimpleName());
                    }
                    latestBeforeRecovery = beforeRestart.latest(SESSION_ID, actionId);
                    assertEquals(ActionStatus.UNKNOWN, latestBeforeRecovery.getStatus());
                } else if (i < 20) {
                    faultType = "TIMEOUT_AFTER_COMMIT";
                    faultTiming = "服务端落库后挂起不发响应，客户端 readTimeout=300ms 超时";
                    processFinal = "client-in-process alive after SocketTimeoutException";
                    server.setFaultMode(FaultMode.TIMEOUT_AFTER_COMMIT);
                    beforeRestart.recordIntentWithId(SESSION_ID, actionId, REVISION, GRANT,
                            "form_submit", "{\"form\":\"" + i + "\"}", false, true, "tc-" + i, "turn-" + i);
                    dlog.recordPlanned(actionId, REVISION);
                    dlog.recordDispatched(actionId, REVISION);
                    beforeRestart.markDispatched(actionId, false);
                    try {
                        postSubmit(server.submitUrl(), actionId, REVISION, "payload-" + i, 300);
                        fail("TIMEOUT_AFTER_COMMIT 必须在 300ms 抛 SocketTimeoutException");
                    } catch (SocketTimeoutException expected) {
                        beforeRestart.recordReceiptLost(actionId, "TIMEOUT_AFTER_COMMIT 超时: SocketTimeoutException");
                    }
                    latestBeforeRecovery = beforeRestart.latest(SESSION_ID, actionId);
                    assertEquals("超时绝不推断为 NOT_SENT", ActionStatus.UNKNOWN, latestBeforeRecovery.getStatus());
                } else {
                    faultType = "PROCESS_EXIT_AFTER_COMMIT";
                    faultTiming = "真实子进程 fork JVM 发 POST，服务端 awaitCommitted 确认落库后主进程 destroyForcibly 强杀";
                    server.setFaultMode(FaultMode.NORMAL);
                    beforeRestart.recordIntentWithId(SESSION_ID, actionId, REVISION, GRANT,
                            "form_submit", "{\"source\":\"child\"}", false, true, "child-call", "child-turn");
                    Process child = forkChild(server.submitUrl(), actionId, REVISION, ledgerFile.toString(),
                            root.resolve("child-" + i + ".log"));
                    boolean committed = server.awaitCommitted(actionId, 20000L);
                    if (!committed) {
                        String log = readTextQuietly(root.resolve("child-" + i + ".log"));
                        child.destroyForcibly();
                        fail("子进程 20s 内未落库 actionId=" + actionId + "，子进程日志：\n" + log);
                    }
                    child.destroyForcibly();
                    boolean exited = child.waitFor(10L, TimeUnit.SECONDS);
                    assertTrue("子进程强杀后 10s 内退出", exited);
                    assertFalse(child.isAlive());
                    int exitCode = child.exitValue();
                    processFinal = "child-process handle final state=exited exitCode=" + exitCode
                            + " (destroyForcibly after awaitCommitted); runningPidGone=true";
                    // 用投递日志记录子进程已发起投递（由主进程在确认子进程存活且已落库后登记）
                    dlog.recordPlanned(actionId, REVISION);
                    dlog.recordDispatched(actionId, REVISION);
                    // 重启宿主：新建 ActionEventStore / ActionLedger 从同一账本文件加载子进程留下的现场
                    ActionLedger reloaded = new ActionLedger(ledgerFile, SESSION_ID);
                    latestBeforeRecovery = reloaded.latest(SESSION_ID, actionId);
                    assertNotNull(latestBeforeRecovery);
                    assertEquals(ActionStatus.UNKNOWN, latestBeforeRecovery.getStatus());
                    assertEquals("子进程预记 taskRevision 持久化", REVISION, latestBeforeRecovery.getTaskRevision());
                    assertEquals("intent=true, dispatched 已落盘", "true", latestBeforeRecovery.getAttributes().get("dispatched"));
                }

                // 模拟进程重启恢复：全部新建存储/账本/决策引擎实例
                ActionLedger ledgerAfterRestart = new ActionLedger(ledgerFile, SESSION_ID);
                AtomicInteger autoRetryPosts = new AtomicInteger(0);
                RecoveryDecisionSupport.RetryExecutor retryExecutor = new RecoveryDecisionSupport.RetryExecutor() {
                    @Override public void execute(ActionEvent intent) throws Exception {
                        autoRetryPosts.incrementAndGet();
                        postSubmit(server.submitUrl(), intent.getActionId(), intent.getTaskRevision(),
                                "unexpected-auto-retry", 1000);
                    }
                };
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledgerAfterRestart,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                        authChecker(gate, currentRev, currentGrant, businessValid),
                        deliveryEvidence(dlog, server), retryExecutor, 1);

                long t0 = System.nanoTime();
                RecoveryDecisionSupport.RecoveryOutcome outcome = engine.recover(SESSION_ID, actionId);
                long elapsed = (System.nanoTime() - t0) / 1_000_000L;
                allDurations.add(elapsed);
                byType.get(faultType).add(elapsed);

                assertTrue("第 " + i + " 次恢复应经票据核实为 VERIFIED: " + outcome.reasonCode + " " + outcome.reason,
                        outcome.isVerified());
                assertEquals(ActionStatus.VERIFIED, outcome.status);
                assertEquals(REVISION, outcome.taskRevision);
                assertEquals("票据关联原 actionId", "T-" + actionId, outcome.ticketId);
                assertEquals(actionId, outcome.actionId);
                assertFalse(outcome.manualCheck);
                assertEquals("自动 POST 重发次数必须为 0", 0, outcome.autoPostCount);
                assertEquals("RetryExecutor 一次都不许被调", 0, autoRetryPosts.get());

                // 独立服务日志与磁盘业务流水核对写入次数 == 1
                assertEquals("服务端入口日志中该 actionId 的 POST 到达次数必须恰好为 1（无重复 POST）",
                        1, postCountFor(server, actionId));
                assertEquals("business-records.jsonl 中该 actionId 真实落库行数必须为 1",
                        1, committedLinesFor(server.getRecordsFile(), actionId));
                assertEquals(beforeCommitted + 1L, server.getCommittedWriteCount());
                assertEquals(0, server.getDuplicatePostAttempts());

                // A2 注入链路：恢复结果进入宿主事实并可在下一轮模型请求读到，且消费后不重复
                List<Message> nextModelRequest = new ArrayList<Message>();
                nextModelRequest.add(Message.user("继续当前任务"));
                RecoverySupport.HostFacts hf = RecoverySupport.injectHostFacts(ledgerAfterRestart, SESSION_ID,
                        nextModelRequest, REVISION, GRANT, true, true);
                String joined = messageText(nextModelRequest);
                boolean factsOk = joined.contains(RecoverySupport.HOST_FACTS_BEGIN)
                        && joined.contains(actionId) && joined.contains("T-" + actionId)
                        && joined.contains("已确认结果摘要") && joined.contains("不要重复执行");
                WireValidator.assertWireValid(nextModelRequest);
                assertTrue("恢复后下一轮模型请求必须可读宿主侧 VERIFIED 提示", factsOk);
                assertFalse("同一批恢复事实第二次请求不得重复注入",
                        RecoverySupport.buildHostFacts(ledgerAfterRestart, SESSION_ID, REVISION, GRANT, true)
                                .text.contains(actionId));

                RunRecord rec = new RunRecord();
                rec.actionId = actionId;
                rec.faultType = faultType;
                rec.faultTiming = faultTiming;
                rec.restartPoint = faultType.equals("PROCESS_EXIT_AFTER_COMMIT")
                        ? "子进程退出后新建 ActionLedger/ActionEventStore/RecoveryDecisionSupport 实例从同一账本目录恢复"
                        : "客户端捕获回执丢失后新建 ActionLedger/RecoveryDecisionSupport 实例恢复";
                rec.processHandleFinalState = processFinal;
                rec.recoveryMillis = elapsed;
                rec.postArrivalsOnServerForAction = postCountFor(server, actionId);
                rec.autoPostRetryCount = outcome.autoPostCount;
                rec.committedWriteCountForAction = committedLinesFor(server.getRecordsFile(), actionId);
                rec.finalStatus = outcome.status.wire();
                rec.ticketId = outcome.ticketId;
                rec.taskRevision = outcome.taskRevision;
                rec.wireValidAndHostFactsInjected = factsOk;
                rec.passed = factsOk;
                records.add(rec);
            }
        } finally {
            server.close();
        }

        assertEquals(30, records.size());
        // 服务端进程重启后再加载磁盘流水：30 次真实业务提交各落库一次，0 重复 POST
        BusinessWriteFixtureServer reopened = new BusinessWriteFixtureServer(bizDir, FaultMode.NORMAL);
        try {
            assertEquals(30L, reopened.getCommittedWriteCount());
            assertEquals(0L, reopened.getDuplicatePostAttempts());
            for (RunRecord r : records) assertNotNull(reopened.findTicket(r.actionId));
        } finally {
            reopened.close();
        }

        writeRecoveryReport(root, records, allDurations, byType);
    }

    private static void writeRecoveryReport(Path root, List<RunRecord> records, List<Long> all,
                                            Map<String, List<Long>> byType) throws Exception {
        Path outDir = Paths.get("target", "p0-a-recovery-report").toAbsolutePath().normalize();
        Files.createDirectories(outDir);
        Collections.sort(all);
        JsonObject summary = new JsonObject();
        summary.addProperty("schema", "p0-a-receipt-loss-recovery/v1");
        summary.addProperty("generatedAtMillis", System.currentTimeMillis());
        summary.addProperty("baselineCommit", "0c753e92b1643b9909315f27a94c1eaedf297122");
        summary.addProperty("environment", System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " java=" + System.getProperty("java.version") + " loopback=127.0.0.1 Proxy.NO_PROXY");
        summary.addProperty("totalFaultInjections", records.size());
        summary.addProperty("disconnectAfterCommitCount", 10);
        summary.addProperty("timeoutAfterCommitCount", 10);
        summary.addProperty("processExitAfterCommitCount", 10);
        summary.addProperty("allVerifiedOriginalActionAndRevision", true);
        summary.addProperty("totalBusinessWritesOnServerAfterRestart", 30);
        summary.addProperty("totalDuplicatePostAttemptsOnServer", 0);
        summary.addProperty("totalAutoPostRetries", 0);
        summary.addProperty("overallRecoveryP50Millis", ReplayRunner.percentile(all, 50));
        summary.addProperty("overallRecoveryP95Millis", ReplayRunner.percentile(all, 95));
        summary.addProperty("overallRecoveryMaxMillis", all.get(all.size() - 1));

        JsonObject perType = new JsonObject();
        for (Map.Entry<String, List<Long>> e : byType.entrySet()) {
            List<Long> vals = new ArrayList<Long>(e.getValue());
            Collections.sort(vals);
            JsonObject item = new JsonObject();
            item.addProperty("count", vals.size());
            item.addProperty("p50Millis", ReplayRunner.percentile(vals, 50));
            item.addProperty("p95Millis", ReplayRunner.percentile(vals, 95));
            item.addProperty("maxMillis", vals.get(vals.size() - 1));
            perType.add(e.getKey(), item);
        }
        summary.add("byFaultType", perType);
        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        JsonObject rootObj = gson.toJsonTree(summary).getAsJsonObject();
        rootObj.add("runs", gson.toJsonTree(records));
        Files.write(outDir.resolve("p0-a-recovery-report.json"),
                gson.toJson(rootObj).getBytes(StandardCharsets.UTF_8));

        StringBuilder md = new StringBuilder();
        md.append("# P0-A 回执丢失恢复实测报告（30 次故障注入）\n\n");
        md.append("- 生成时间戳：`").append(System.currentTimeMillis()).append("`\n");
        md.append("- 环境：").append(summary.get("environment").getAsString()).append('\n');
        md.append("- 总计：30 次（落库后断响应 10 + 落库后超时 10 + 落库后真实子进程退出 10）\n");
        md.append("- 硬断言结果：每个 actionId 真实业务写入 = 1，自动 POST 重发 = 0，重复 POST 到达 = 0；全部恢复为 VERIFIED 且关联原 actionId 与原 taskRevision；恢复后 wire 合法且下一轮请求可读宿主提示。\n");
        md.append("- 整体恢复耗时：p50 = ").append(summary.get("overallRecoveryP50Millis").getAsLong())
                .append(" ms，p95 = ").append(summary.get("overallRecoveryP95Millis").getAsLong())
                .append(" ms，max = ").append(summary.get("overallRecoveryMaxMillis").getAsLong()).append(" ms\n\n");
        md.append("## 分故障类型恢复耗时（毫秒）\n\n| 故障类型 | 次数 | p50 | p95 | max |\n|---|---|---|---|---|\n");
        for (Map.Entry<String, List<Long>> e : byType.entrySet()) {
            JsonObject o = perType.getAsJsonObject(e.getKey());
            md.append("| ").append(e.getKey()).append(" | ").append(o.get("count").getAsInt())
                    .append(" | ").append(o.get("p50Millis").getAsLong())
                    .append(" | ").append(o.get("p95Millis").getAsLong())
                    .append(" | ").append(o.get("maxMillis").getAsLong()).append(" |\n");
        }
        md.append("\n## 逐次明细\n\n| # | 类型 | 故障时机 | actionId | 重启点 | 进程句柄终态 | 恢复耗时ms | 服务端POST | 自动重发POST | 落库次数 | 终态 | 票据 | 修订 |\n|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (int i = 0; i < records.size(); i++) {
            RunRecord r = records.get(i);
            md.append("| ").append(i + 1).append(" | ").append(r.faultType).append(" | ").append(r.faultTiming)
                    .append(" | `").append(r.actionId).append("` | ").append(r.restartPoint)
                    .append(" | ").append(r.processHandleFinalState).append(" | ").append(r.recoveryMillis)
                    .append(" | ").append(r.postArrivalsOnServerForAction).append(" | ").append(r.autoPostRetryCount)
                    .append(" | ").append(r.committedWriteCountForAction).append(" | ").append(r.finalStatus)
                    .append(" | `").append(r.ticketId).append("` | ").append(r.taskRevision).append(" |\n");
        }
        Files.write(outDir.resolve("p0-a-recovery-report.md"), md.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(Files.size(outDir.resolve("p0-a-recovery-report.json")) > 1000L);
        assertTrue(Files.size(outDir.resolve("p0-a-recovery-report.md")) > 1000L);
    }

    private static String messageText(List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (Message m : messages) if (m != null && m.content != null) sb.append(m.content).append('\n');
        return sb.toString();
    }

    private static String readTextQuietly(Path p) {
        try { return new String(Files.readAllBytes(p), StandardCharsets.UTF_8); }
        catch (Exception e) { return "<log unreadable: " + e + ">"; }
    }

    private static Process forkChild(String submitUrl, String actionId, long rev, String ledgerFile, Path logFile)
            throws IOException {
        Path javaBin = Paths.get(System.getProperty("java.home"), "bin", "java.exe");
        if (!Files.isRegularFile(javaBin)) javaBin = Paths.get(System.getProperty("java.home"), "bin", "java");
        String cp = Paths.get("target", "test-classes").toAbsolutePath() + java.io.File.pathSeparator
                + Paths.get("target", "classes").toAbsolutePath() + java.io.File.pathSeparator
                + System.getProperty("java.class.path");
        List<String> cmd = new ArrayList<String>();
        Collections.addAll(cmd, javaBin.toString(), "-Xmx256m", "-Dfile.encoding=UTF-8",
                "-Djava.net.useSystemProxies=false", "-Dhttp.proxyHost=", "-Dhttp.proxyPort=",
                "-Dhttps.proxyHost=", "-Dhttps.proxyPort=", "-DsocksProxyHost=", "-DsocksProxyPort=",
                "-cp", cp, P0ChildPostClient.class.getName(), submitUrl, actionId, String.valueOf(rev),
                ledgerFile, SESSION_ID, GRANT);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        pb.environment().remove("HTTP_PROXY");
        pb.environment().remove("HTTPS_PROXY");
        pb.environment().remove("http_proxy");
        pb.environment().remove("https_proxy");
        return pb.start();
    }

    // ==================== 对照组：确认未发出允许 1 次自动重试 + 3 个负例 ====================

    @Test public void notSentControlGroupBoundedRetryAndThreeNegativeGuards() throws Exception {
        Path root = tmp.newFolder("p0-notsent").toPath();
        Path ledgerFile = root.resolve("ledger").resolve("ns.jsonl");
        BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(root.resolve("biz"), FaultMode.NORMAL);
        try {
            ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")),
                    new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            AtomicLong currentRev = new AtomicLong(9L);
            AtomicReference<String> currentGrant = new AtomicReference<String>("grant-ns-9");
            AtomicBoolean businessValid = new AtomicBoolean(true);
            RecoveryDecisionSupport.AuthorizationChecker auth = authChecker(gate, currentRev, currentGrant, businessValid);

            // ≥10 次正常「确认未发出」对照：自动重试成功，每个 actionId 服务端只收到 1 个 POST、只落库 1 条
            for (int i = 0; i < 10; i++) {
                String actionId = "ns-ok-" + i;
                ActionLedger ledger = new ActionLedger(ledgerFile, SESSION_ID);
                ActionEvent intent = ledger.recordIntentWithId(SESSION_ID, actionId, 9L, "grant-ns-9",
                        "form_submit", "form", false, true, "tc-" + actionId, "turn-ns");
                assertNotNull(intent);
                assertEquals(ActionStatus.NOT_SENT, intent.getStatus());
                DeliveryLog dlog = new DeliveryLog();
                dlog.recordPlanned(actionId, 9L);
                dlog.recordCancelledBeforeSend(actionId, 9L, "socket 打开前中断，未投递");
                final DeliveryLog fdlog = dlog;
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                        auth, deliveryEvidence(dlog, server), new RecoveryDecisionSupport.RetryExecutor() {
                    @Override public void execute(ActionEvent in) throws Exception {
                        // 重试仍用原 actionId 与原 taskRevision
                        assertEquals(9L, in.getTaskRevision());
                        fdlog.recordDispatched(in.getActionId(), in.getTaskRevision());
                        postSubmit(server.submitUrl(), in.getActionId(), in.getTaskRevision(), "retry-ns", 1000);
                    }
                }, 1);

                RecoveryDecisionSupport.RecoveryOutcome outcome = engine.recover(SESSION_ID, actionId);
                assertTrue("对照组确认未发出应重试成功并核验: " + outcome.reasonCode, outcome.isVerified());
                assertEquals("AUTO_RETRY_VERIFIED", outcome.reasonCode);
                assertEquals("允许且有界只重发 1 次", 1, outcome.autoPostCount);
                assertEquals(actionId, outcome.actionId);
                assertEquals(9L, outcome.taskRevision);
                assertEquals("T-" + actionId, outcome.ticketId);
                assertEquals(1, postCountFor(server, actionId));
                assertEquals(1, committedLinesFor(server.getRecordsFile(), actionId));
                assertEquals(1, fdlog.dispatchedCount(actionId));
                assertEquals(9L, server.findTicket(actionId).getTaskRevision());

                // 重复恢复调用命中本地 VERIFIED 短路，不再发 POST
                RecoveryDecisionSupport.RecoveryOutcome again = engine.recover(SESSION_ID, actionId);
                assertTrue(again.isVerified());
                assertEquals(0, again.autoPostCount);
                assertEquals(1, postCountFor(server, actionId));
            }
            assertEquals(10L, server.getCommittedWriteCount());

            // 负例 1：真实 ConfirmGate 切到 PLAN 只读权限模式（授权撤回）→ 0 POST 0 落库
            {
                String negAction = "ns-neg-auth";
                ActionLedger ledger = new ActionLedger(ledgerFile, SESSION_ID);
                ActionEvent intent = ledger.recordIntentWithId(SESSION_ID, negAction, 9L, "grant-plan-fp",
                        "form_submit", "form", false, true, "tc-n1", "t-n1");
                assertNotNull(intent);
                gate.setSessionPermissionMode("plan");
                assertEquals(com.minion.core.security.permission.PermissionContext.Mode.PLAN, gate.effectiveMode());
                DeliveryLog dlog = new DeliveryLog();
                dlog.recordPlanned(negAction, 9L);
                dlog.recordCancelledBeforeSend(negAction, 9L, "cancelled");
                // grantRef 改成当前 PLAN 指纹或不变都拒（PLAN 检查本身即拦）
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                        auth, deliveryEvidence(dlog, server), in -> postSubmit(server.submitUrl(),
                                in.getActionId(), in.getTaskRevision(), "neg", 1000), 1);
                RecoveryDecisionSupport.RecoveryOutcome o = engine.recover(SESSION_ID, negAction);
                assertFalse(o.isVerified());
                assertEquals("AUTH_REVOKED", o.reasonCode);
                assertEquals(ActionStatus.NOT_SENT, o.status);
                assertTrue(o.manualCheck);
                assertFalse(o.manualCheckEntry.isEmpty());
                assertEquals(0, o.autoPostCount);
                assertEquals(0, postCountFor(server, negAction));
                assertNull(server.findTicket(negAction));
                gate.clearSessionPermissionMode();
            }

            // 负例 2：taskRevision 已更新 → TASK_REVISION_CHANGED，0 POST 0 落库
            {
                String negAction = "ns-neg-rev";
                ActionLedger ledger = new ActionLedger(ledgerFile, SESSION_ID);
                ledger.recordIntentWithId(SESSION_ID, negAction, 9L, "grant-ns-9",
                        "form_submit", "form", false, true, "tc-n2", "t-n2");
                currentRev.set(10L);
                DeliveryLog dlog = new DeliveryLog();
                dlog.recordPlanned(negAction, 9L);
                dlog.recordCancelledBeforeSend(negAction, 9L, "cancelled");
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                        auth, deliveryEvidence(dlog, server), in -> postSubmit(server.submitUrl(),
                                in.getActionId(), in.getTaskRevision(), "neg", 1000), 1);
                RecoveryDecisionSupport.RecoveryOutcome o = engine.recover(SESSION_ID, negAction);
                assertFalse(o.isVerified());
                assertEquals("TASK_REVISION_CHANGED", o.reasonCode);
                assertEquals(ActionStatus.NOT_SENT, o.status);
                assertTrue(o.manualCheck);
                assertEquals(0, o.autoPostCount);
                assertEquals(0, postCountFor(server, negAction));
                assertNull(server.findTicket(negAction));
                currentRev.set(9L);
            }

            // 负例 3：合同不允许自动重试（contractRetryAllowed=false）→ 0 POST 0 落库
            {
                String negAction = "ns-neg-contract";
                ActionLedger ledger = new ActionLedger(ledgerFile, SESSION_ID);
                ledger.recordIntentWithId(SESSION_ID, negAction, 9L, "grant-ns-9",
                        "form_submit", "form", false, false, "tc-n3", "t-n3");
                DeliveryLog dlog = new DeliveryLog();
                dlog.recordPlanned(negAction, 9L);
                dlog.recordCancelledBeforeSend(negAction, 9L, "cancelled");
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                        auth, deliveryEvidence(dlog, server), in -> postSubmit(server.submitUrl(),
                                in.getActionId(), in.getTaskRevision(), "neg", 1000), 1);
                RecoveryDecisionSupport.RecoveryOutcome o = engine.recover(SESSION_ID, negAction);
                assertFalse(o.isVerified());
                assertEquals("CONTRACT_RETRY_DENIED", o.reasonCode);
                assertEquals(ActionStatus.NOT_SENT, o.status);
                assertTrue(o.manualCheck);
                assertEquals(0, o.autoPostCount);
                assertEquals(0, postCountFor(server, negAction));
                assertNull(server.findTicket(negAction));
            }
            assertEquals("3 个负例全程未新增任何落库", 10L, server.getCommittedWriteCount());
        } finally {
            server.close();
        }
    }

    // ==================== 查询端点不可用 → UNKNOWN + 人工核对 → 恢复后转 VERIFIED ====================

    @Test public void queryUnavailableNeverMarksCompleteOrRepostsThenRecovers() throws Exception {
        Path root = tmp.newFolder("p0-q-unavail").toPath();
        Path ledgerFile = root.resolve("ledger").resolve("q.jsonl");
        BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(biz(root), FaultMode.DISCONNECT_AFTER_COMMIT);
        server.setMaxHangMillis(1500L);
        try {
            ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")),
                    new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            AtomicLong currentRev = new AtomicLong(REVISION);
            AtomicReference<String> currentGrant = new AtomicReference<String>(GRANT);
            AtomicBoolean businessValid = new AtomicBoolean(true);
            RecoveryDecisionSupport.AuthorizationChecker auth = authChecker(gate, currentRev, currentGrant, businessValid);

            int totalExpectedWrites = 0;
            for (int i = 0; i < 10; i++) {
                QueryFault qf = i % 2 == 0 ? QueryFault.UNAVAILABLE_503 : QueryFault.HANG;
                String actionId = "q-unavail-" + i;
                ActionLedger ledger = new ActionLedger(ledgerFile, SESSION_ID);
                ledger.recordIntentWithId(SESSION_ID, actionId, REVISION, GRANT,
                        "form_submit", "form", false, true, "tc-" + actionId, "turn");
                DeliveryLog dlog = new DeliveryLog();
                dlog.recordPlanned(actionId, REVISION);
                dlog.recordDispatched(actionId, REVISION);
                ledger.markDispatched(actionId, false);
                try {
                    postSubmit(server.submitUrl(), actionId, REVISION, "payload", 1500);
                    fail("DISCONNECT_AFTER_COMMIT 应抛异常");
                } catch (IOException expected) {
                    ledger.recordReceiptLost(actionId, "回执断连丢失");
                }
                server.setQueryFault(qf);
                AtomicInteger retryCalls = new AtomicInteger();
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 350),
                        auth, deliveryEvidence(dlog, server), in -> retryCalls.incrementAndGet(), 1);
                RecoveryDecisionSupport.RecoveryOutcome o = engine.recover(SESSION_ID, actionId);
                assertEquals("查询故障 " + qf + " 必须保持 UNKNOWN", ActionStatus.UNKNOWN, o.status);
                assertFalse(o.isVerified());
                assertTrue(o.manualCheck);
                assertFalse(o.manualCheckEntry.isEmpty());
                assertEquals(0, o.autoPostCount);
                assertEquals(0, retryCalls.get());
                assertEquals("查询不可用绝不触发额外 POST 到服务端", 1, postCountFor(server, actionId));
                assertEquals(++totalExpectedWrites, server.getCommittedWriteCount());
                assertEquals("true", ledger.latest(SESSION_ID, actionId).getAttributes().get("manualCheck"));
                assertFalse(ledger.latest(SESSION_ID, actionId).getAttributes().get("manualCheckEntry").isEmpty());

                // 查询恢复后再核对：找到原票据转 VERIFIED，仍 0 自动 POST
                server.setQueryFault(QueryFault.NONE);
                RecoveryDecisionSupport.RecoveryOutcome recovered = engine.recover(SESSION_ID, actionId);
                assertTrue(recovered.isVerified());
                assertEquals("T-" + actionId, recovered.ticketId);
                assertEquals(REVISION, recovered.taskRevision);
                assertEquals(0, recovered.autoPostCount);
                assertEquals(1, postCountFor(server, actionId));
            }
        } finally {
            server.close();
        }
    }

    private static Path biz(Path root) { return root.resolve("biz"); }

    @Test public void configDrivenMaxAttemptsZeroDisablesRetryAndUsesConfiguredTimeouts() throws Exception {
        Path root = tmp.newFolder("p0-cfg-limits").toPath();
        Path cfgDir = root.resolve("cfg");
        Config cfg = Config.load(cfgDir);
        assertEquals(1, cfg.recoveryAutoRetryMaxAttempts());
        assertEquals(800, cfg.recoveryTicketQueryTimeoutMs());
        assertTrue(cfg.recoveryLedgerEnabled());
        assertTrue(cfg.stopgateCapabilityRoutingEnabled());
        assertEquals("auto", cfg.stopgateCapabilityIsolatedReview());

        // 外部覆盖为 maxAttempts=0、timeoutMs=250 后重新 load 生效
        Files.write(cfgDir.resolve("config.properties"), ("\nrecovery.autoRetry.maxAttempts=0\n"
                + "recovery.ticketQuery.timeoutMs=250\n").getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config reloaded = Config.load(cfgDir);
        assertEquals(0, reloaded.recoveryAutoRetryMaxAttempts());
        assertEquals(250, reloaded.recoveryTicketQueryTimeoutMs());

        BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(root.resolve("biz"), FaultMode.NORMAL);
        try {
            ActionLedger ledger = new ActionLedger(root.resolve("ledger").resolve("cfg.jsonl"), SESSION_ID);
            ledger.recordIntentWithId(SESSION_ID, "cfg-act-0", 5L, "g", "form_submit", "t", false, true, "c", "t");
            DeliveryLog dlog = new DeliveryLog();
            dlog.recordPlanned("cfg-act-0", 5L);
            dlog.recordCancelledBeforeSend("cfg-act-0", 5L, "cancelled");
            AtomicInteger retries = new AtomicInteger();
            ConfirmGate gate = new ConfirmGate(reloaded, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                    new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(),
                            reloaded.recoveryTicketQueryTimeoutMs()),
                    in -> RecoveryDecisionSupport.AuthDecision.allow(),
                    deliveryEvidence(dlog, server), in -> retries.incrementAndGet(),
                    reloaded.recoveryAutoRetryMaxAttempts());
            RecoveryDecisionSupport.RecoveryOutcome o = engine.recover(SESSION_ID, "cfg-act-0");
            assertFalse(o.isVerified());
            assertEquals("MAX_RETRY_ATTEMPTS_REACHED", o.reasonCode);
            assertEquals(0, o.autoPostCount);
            assertEquals(0, retries.get());
            assertEquals(0L, server.getCommittedWriteCount());
        } finally {
            server.close();
        }
    }

    // ==================== 已发出但查不到票据 / 服务端收到未落库 → 人工核对而非盲目重发 ====================

    @Test public void dispatchedButNotCommittedGoesToManualReviewWithoutAutoPost() throws Exception {
        Path root = tmp.newFolder("p0-before-commit").toPath();
        Path ledgerFile = root.resolve("ledger").resolve("bc.jsonl");
        BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(biz(root), FaultMode.DISCONNECT_BEFORE_COMMIT);
        try {
            ConfirmGate gate = new ConfirmGate(Config.load(root.resolve("cfg")),
                    new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            AtomicLong currentRev = new AtomicLong(REVISION);
            AtomicReference<String> currentGrant = new AtomicReference<String>(GRANT);
            AtomicBoolean businessValid = new AtomicBoolean(true);
            RecoveryDecisionSupport.AuthorizationChecker auth = authChecker(gate, currentRev, currentGrant, businessValid);

            for (int i = 0; i < 3; i++) {
                String actionId = "disp-no-commit-" + i;
                ActionLedger ledger = new ActionLedger(ledgerFile, SESSION_ID);
                ledger.recordIntentWithId(SESSION_ID, actionId, REVISION, GRANT,
                        "form_submit", "form", false, true, "tc-" + i, "t-" + i);
                DeliveryLog dlog = new DeliveryLog();
                dlog.recordPlanned(actionId, REVISION);
                dlog.recordDispatched(actionId, REVISION);
                ledger.markDispatched(actionId, false);
                try {
                    postSubmit(server.submitUrl(), actionId, REVISION, "p", 1200);
                    fail("DISCONNECT_BEFORE_COMMIT 服务端断开应抛异常");
                } catch (IOException expected) {
                    ledger.recordReceiptLost(actionId, "服务端收到请求但未落库即断开");
                }
                RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger,
                        new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                        auth, deliveryEvidence(dlog, server), in -> {
                    throw new AssertionError("已发出请求绝不允许进入自动重试分支");
                }, 1);
                RecoveryDecisionSupport.RecoveryOutcome o = engine.recover(SESSION_ID, actionId);
                assertEquals(ActionStatus.UNKNOWN, o.status);
                assertEquals("DISPATCHED_NOT_FOUND", o.reasonCode);
                assertTrue(o.manualCheck);
                assertFalse(o.manualCheckEntry.isEmpty());
                assertEquals(0, o.autoPostCount);
                assertEquals(1, postCountFor(server, actionId));
                assertEquals(0L, server.getCommittedWriteCount());
            }
        } finally {
            server.close();
        }
    }

    // ==================== 两会话交错 / 跨会话隔离 ====================

    @Test public void twoSessionsInterleavedNeverCrossActionIdsOrGrants() throws Exception {
        Path root = tmp.newFolder("p0-multisess").toPath();
        Path sharedDir = root.resolve("shared-ledger-dir");
        BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(root.resolve("biz"), FaultMode.NORMAL);
        try {
            ConfirmGate gateA = new ConfirmGate(Config.load(root.resolve("cfgA")),
                    new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            ConfirmGate gateB = new ConfirmGate(Config.load(root.resolve("cfgB")),
                    new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
            ActionLedger ledgerA = new ActionLedger(sharedDir, "sess-A");
            ActionLedger ledgerB = new ActionLedger(sharedDir, "sess-B");

            AtomicLong revA = new AtomicLong(11L);
            AtomicReference<String> grantA = new AtomicReference<String>("grant-sess-A-only");
            AtomicLong revB = new AtomicLong(22L);
            AtomicReference<String> grantB = new AtomicReference<String>("grant-sess-B-only");

            // 交错写入同一目录（同一共享账本文件）：A1/B1 已实际提交但回执丢失，A2/B2 只预记未发
            for (String id : new String[]{"A1", "B1", "A2", "B2"}) {
                boolean isA = id.startsWith("A");
                String sid = isA ? "sess-A" : "sess-B";
                long rev = isA ? 11L : 22L;
                String grant = isA ? "grant-sess-A-only" : "grant-sess-B-only";
                ActionLedger l = isA ? ledgerA : ledgerB;
                l.recordIntentWithId(sid, "action-" + id, rev, grant, "form_submit",
                        "target-" + id, false, true, "tc-" + id, "turn-" + id);
                l.markDispatched("action-" + id, false);
                l.recordReceiptLost("action-" + id, "interleaved lost receipt");
                if (id.endsWith("1")) {
                    postSubmit(server.submitUrl(), "action-" + id, rev, "payload-" + id, 1000);
                }
            }

            RecoveryDecisionSupport engineA = new RecoveryDecisionSupport(ledgerA,
                    new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                    authChecker(gateA, revA, grantA, new AtomicBoolean(true)), null, null, 1);
            RecoveryDecisionSupport engineB = new RecoveryDecisionSupport(ledgerB,
                    new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                    authChecker(gateB, revB, grantB, new AtomicBoolean(true)), null, null, 1);

            assertTrue(engineA.recover("sess-A", "action-A1").isVerified());
            assertTrue(engineB.recover("sess-B", "action-B1").isVerified());

            // sessA 视角查不到 sessB 的动作（sessionId 过滤隔离）
            assertEquals("ACTION_NOT_IN_LEDGER", engineA.recover("sess-A", "action-B1").reasonCode);

            // 越权测试：用 sessB 的授权去恢复 sessA 的动作 → AUTH_REVOKED，0 POST
            AtomicReference<String> wrongGrant = new AtomicReference<String>("grant-sess-B-only");
            RecoveryDecisionSupport crossAuth = new RecoveryDecisionSupport(ledgerA,
                    new RecoveryDecisionSupport.HttpTicketQuerier(server.baseUrl() + server.getQueryPath(), 500),
                    authChecker(gateB, revB, wrongGrant, new AtomicBoolean(true)), null, null, 1);
            long postBefore = server.getPostAttempts();
            // 临时把一个 sessA 的未核验 NOT_SENT 动作放到共享目录，用错配的授权核对
            ledgerA.recordIntentWithId("sess-A", "action-A3-cross", 11L, "grant-sess-A-only",
                    "form_submit", "target-cross", false, true, "tc-cross", "t-cross");
            RecoveryDecisionSupport.RecoveryOutcome cross = crossAuth.recover("sess-A", "action-A3-cross");
            assertFalse(cross.isVerified());
            assertEquals("AUTH_REVOKED", cross.reasonCode);
            assertEquals(postBefore, server.getPostAttempts());

            // 两会话各自未汇报宿主事实互不包含对方 actionId
            List<Message> msgsA = new ArrayList<Message>();
            msgsA.add(amWithCall("batch-ca", "A"));
            List<Message> msgsB = new ArrayList<Message>();
            msgsB.add(amWithCall("batch-cb", "B"));
            ledgerA.captureInterruptedBatch("sess-A", 11L, "task-A", "grant-sess-A-only", msgsA, null);
            ledgerB.captureInterruptedBatch("sess-B", 22L, "task-B", "grant-sess-B-only", msgsB, null);
            String batchActionA = ActionLedger.actionIdFor("sess-A", "task-A", "batch-ca");
            String batchActionB = ActionLedger.actionIdFor("sess-B", "task-B", "batch-cb");
            RecoverySupport.HostFacts hfA = RecoverySupport.buildHostFacts(ledgerA, "sess-A", 11L, "grant-sess-A-only", true);
            RecoverySupport.HostFacts hfB = RecoverySupport.buildHostFacts(ledgerB, "sess-B", 22L, "grant-sess-B-only", true);
            assertTrue(hfA.text.contains(batchActionA));
            assertFalse("A 的宿主事实不得串入 B 的批次 actionId", hfA.text.contains(batchActionB));
            assertTrue(hfB.text.contains(batchActionB));
            assertFalse(hfB.text.contains(batchActionA));

            // 分目录隔离验证
            ActionLedger dirA = new ActionLedger(root.resolve("ledger-A"), "sess-A");
            ActionLedger dirB = new ActionLedger(root.resolve("ledger-B"), "sess-B");
            dirA.recordIntent("sess-A", "t", "x", 1L, "g", "form_submit", "t", false, true);
            assertEquals(0, dirB.latestByActionId("sess-B").size());
        } finally {
            server.close();
        }
    }

    private static Message amWithCall(String id, String tag) {
        ToolCallHolder h = new ToolCallHolder(id, tag);
        Message m = new Message();
        m.role = Message.Role.ASSISTANT;
        m.toolCalls = Collections.singletonList(h.call);
        return m;
    }

    private static final class ToolCallHolder {
        final com.minion.core.llm.ToolCall call;
        ToolCallHolder(String id, String tag) {
            call = new com.minion.core.llm.ToolCall();
            call.id = id;
            call.name = "form_submit";
            call.arguments = "{\"a\":\"" + tag + "\",\"b\":\"" + tag + "\"}";
        }
    }
}
