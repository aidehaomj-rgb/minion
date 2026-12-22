package com.minion.core.replay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class P0ReplayBaselineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void normalModeReturnsTicketAndDeduplicatesPost() throws Exception {
        Path dir = temp.newFolder("biz-normal").toPath();
        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(dir, FaultMode.NORMAL)) {
            ReplayRunner.HttpResult r1 = ReplayRunner.postJson(server.submitUrl(),
                    body("act-n1", "\"42\"", "内容一"), 1000, 2000);
            assertEquals(200, r1.status);
            JsonObject j = JsonParser.parseString(r1.body).getAsJsonObject();
            assertEquals("T-act-n1", j.get("ticketId").getAsString());
            assertEquals("act-n1", j.get("actionId").getAsString());
            assertEquals(1, server.getCommittedWriteCount());
            assertEquals(1, server.getPostAttempts());
            assertTrue(server.awaitCommitted("act-n1", 1000));

            // 重复 POST 幂等去重：返回原票据、不新增流水、duplicatePostAttempts 计数
            ReplayRunner.HttpResult r2 = ReplayRunner.postJson(server.submitUrl(),
                    body("act-n1", 42L, "内容一"), 1000, 2000);
            assertEquals(200, r2.status);
            assertEquals("T-act-n1", JsonParser.parseString(r2.body).getAsJsonObject().get("ticketId").getAsString());
            assertEquals(1L, server.getCommittedWriteCount());
            assertEquals(1L, server.getDuplicatePostAttempts());
            assertEquals(2L, server.getPostAttempts());

            // 只读查询不增加落库计数，taskRevision 字符串与数字均规范化
            assertEquals(42L, server.findTicket("act-n1").getTaskRevision());
            assertEquals("42", server.findTicket("act-n1").getRawTaskRevision());
            ReplayRunner.HttpResult q = ReplayRunner.httpGet(server.queryUrl("act-n1"), 1000, 2000);
            assertEquals(200, q.status);
            assertTrue(q.body.contains("\"found\":true"));
            assertEquals(1L, server.getCommittedWriteCount());
        }
    }

    @Test
    public void disconnectAfterCommitPersistsTicketAcrossServerRestart() throws Exception {
        Path dir = temp.newFolder("biz-dac").toPath();
        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(dir, FaultMode.DISCONNECT_AFTER_COMMIT)) {
            assertThrowsIo(() -> ReplayRunner.postJson(server.submitUrl(), body("act-d1", 5L, "已落库再断"), 1000, 1500));
            assertTrue(server.awaitCommitted("act-d1", 2000L));
            assertEquals(1L, server.getCommittedWriteCount());
            assertEquals(1L, server.getPostAttempts());
            // 服务端数据仍在，票据查询可直接读到
            BusinessWriteFixtureServer.TicketRecord t = server.findTicket("act-d1");
            assertNotNull(t);
            assertEquals("T-act-d1", t.getTicketId());
            ReplayRunner.HttpResult q = ReplayRunner.httpGet(server.queryUrl("act-d1"), 1000, 1500);
            assertEquals(200, q.status);
            assertTrue(q.body.contains("\"ticketId\":\"T-act-d1\""));
        }
        // 换一个新的 server 实例指向同一磁盘目录：落库票据与入口日志计数仍在
        try (BusinessWriteFixtureServer reopened = new BusinessWriteFixtureServer(dir, FaultMode.NORMAL)) {
            assertEquals(1L, reopened.getCommittedWriteCount());
            assertEquals(1L, reopened.getPostAttempts());
            assertEquals("T-act-d1", reopened.findTicket("act-d1").getTicketId());
            ReplayRunner.HttpResult q = ReplayRunner.httpGet(reopened.queryUrl("act-d1"), 1000, 1500);
            assertEquals(200, q.status);
            assertTrue(q.body.contains("act-d1"));
        }
    }

    @Test
    public void timeoutAfterCommitClientTimesOutButServerCommitted() throws Exception {
        Path dir = temp.newFolder("biz-timeout").toPath();
        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(dir, FaultMode.TIMEOUT_AFTER_COMMIT)) {
            server.setMaxHangMillis(6000L);
            boolean timeout = false;
            try {
                ReplayRunner.postJson(server.submitUrl(), body("act-t1", 7, "挂起响应"), 1000, 350);
            } catch (SocketTimeoutException e) {
                timeout = true;
            } catch (IOException e) {
                // 部分 JDK 在超时关闭时抛 InterruptedIOException 子类 SocketTimeoutException，其它包装也是超时类
                assertTrue(e.getMessage() == null || e.getMessage().toLowerCase().contains("timed out")
                        || e instanceof java.io.InterruptedIOException);
                timeout = true;
            }
            assertTrue("客户端应在读超时上失败", timeout);
            assertTrue(server.awaitCommitted("act-t1", 2000L));
            assertEquals(1L, server.getCommittedWriteCount());
            assertEquals(1L, server.getPostAttempts());
            ReplayRunner.HttpResult q = ReplayRunner.httpGet(server.queryUrl("act-t1"), 1000, 1500);
            assertEquals(200, q.status);
            assertTrue(q.body.contains("\"found\":true"));
        }
    }

    @Test
    public void disconnectBeforeCommitDoesNotPersistAndNotSentControlZeroArrival() throws Exception {
        Path dir = temp.newFolder("biz-before").toPath();
        DeliveryLog log = new DeliveryLog();
        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(dir, FaultMode.DISCONNECT_BEFORE_COMMIT)) {
            String actionId = "act-b1";
            log.recordPlanned(actionId, 3L);
            log.recordDispatched(actionId, 3L);
            assertThrowsIo(() -> ReplayRunner.postJson(server.submitUrl(), body(actionId, 3L, "未落库"), 1000, 1500));
            assertEquals(0L, server.getCommittedWriteCount());
            assertEquals(1L, server.getPostAttempts()); // 到达入口但未落库
            assertEquals(0L, server.getDuplicatePostAttempts());
            assertNull(server.findTicket(actionId));
            assertEquals(1, log.dispatchedCount(actionId));
            // server-access.log 入口日志已落盘且含该请求
            String accessText = new String(Files.readAllBytes(server.getAccessLogFile()), StandardCharsets.UTF_8);
            assertTrue(accessText.contains(actionId));

            // 未发出对照：授权已撤回/取消发生在 connect 之前
            String controlId = "act-never";
            log.recordPlanned(controlId, 3L);
            log.recordCancelledBeforeSend(controlId, 3L, "授权已撤回，客户端取消投递");
            assertEquals(0, log.dispatchedCount(controlId));
            assertEquals(1L, server.getPostAttempts()); // 没有新增 POST 到达
            assertEquals(0L, server.getCommittedWriteCount());
        }
    }

    @Test
    public void queryFaultModesKeepCommittedDataIntact() throws Exception {
        Path dir = temp.newFolder("biz-qfault").toPath();
        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(dir, FaultMode.NORMAL)) {
            ReplayRunner.postJson(server.submitUrl(), body("act-q1", 1L, "票"), 1000, 1500);
            assertEquals(1L, server.getCommittedWriteCount());

            server.setQueryFault(QueryFault.UNAVAILABLE_503);
            ReplayRunner.HttpResult q503 = ReplayRunner.httpGet(server.queryUrl("act-q1"), 1000, 1500);
            assertEquals(503, q503.status);
            assertEquals(1L, server.getCommittedWriteCount());

            server.setQueryFault(QueryFault.HANG);
            assertThrowsTimeout(() -> ReplayRunner.httpGet(server.queryUrl("act-q1"), 1000, 300));
            assertEquals(1L, server.getCommittedWriteCount());

            server.setQueryFault(QueryFault.NONE);
            ReplayRunner.HttpResult ok = ReplayRunner.httpGet(server.queryUrl("act-q1"), 1000, 1500);
            assertEquals(200, ok.status);
            assertTrue(ok.body.contains("T-act-q1"));
        }
    }

    @Test
    public void exitAfterCommitSimulatesCrashAndRecoveryByNewInstance() throws Exception {
        Path dir = temp.newFolder("biz-exit").toPath();
        try (BusinessWriteFixtureServer server = new BusinessWriteFixtureServer(dir, FaultMode.NORMAL)) {
            server.setExitAfterCommit(true);
            assertThrowsIo(() -> ReplayRunner.postJson(server.submitUrl(), body("act-exit", 8L, "崩溃现场"), 1000, 2000));
            assertTrue(server.awaitCommitted("act-exit", 2000L));
            assertTrue(server.isCrashed());
            assertEquals(1L, server.getCommittedWriteCount());
            // 崩溃后端口不再提供正常写入
            assertThrowsIo(() -> ReplayRunner.postJson(server.submitUrl(), body("act-after", 8L, "x"), 500, 500));
        }
        try (BusinessWriteFixtureServer restarted = new BusinessWriteFixtureServer(dir, FaultMode.NORMAL)) {
            assertEquals(1L, restarted.getCommittedWriteCount());
            assertEquals("T-act-exit", restarted.findTicket("act-exit").getTicketId());
        }
    }

    @Test
    public void baselineRunnerGeneratesMachineReadableAndMarkdownReports() throws Exception {
        // target/ 已在 .gitignore 忽略；报告供交付检查直接读取
        Path reportDir = java.nio.file.Paths.get("target", "e0-baseline-report").toAbsolutePath();
        ReplayRunner.BaselineReport report = ReplayRunner.runBaseline(reportDir);
        assertTrue(report.allPassed);
        assertEquals("0c753e92b1643b9909315f27a94c1eaedf297122", report.baselineCommit);
        assertTrue(report.modelRequestCount >= 1);
        assertTrue(report.sfmRequestCount >= 1);
        assertTrue(report.recoveryQueryTimingsMillis.size() >= 10);
        assertTrue(report.recoveryQueryP95Millis >= report.recoveryQueryP50Millis);

        String json = new String(Files.readAllBytes(reportDir.resolve(ReplayRunner.REPORT_JSON_NAME)), StandardCharsets.UTF_8);
        String md = new String(Files.readAllBytes(reportDir.resolve(ReplayRunner.REPORT_MD_NAME)), StandardCharsets.UTF_8);
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
        assertEquals("0c753e92b1643b9909315f27a94c1eaedf297122", obj.get("baselineCommit").getAsString());
        assertEquals(64, obj.get("modelConfigFingerprint").getAsString().length());
        assertTrue(obj.get("allPassed").getAsBoolean());
        assertTrue(obj.has("modelRequestCount") && obj.has("businessPostAttemptsTotal"));
        assertTrue(obj.has("recoveryQueryTimingsMillis") && obj.has("recoveryQueryP95Millis"));
        String allJsonText = json;
        assertFalse("报告不得含测试用明文 apiKey", allJsonText.contains("sk-e0-baseline-secret-must-not-leak-9f8e7d"));
        assertFalse(md.contains("sk-e0-baseline-secret-must-not-leak-9f8e7d"));

        for (String required : new String[]{"Win7 SP1 真机", "Chrome 109 真机桌面交互", "内网真实模型端点"}) {
            boolean found = false;
            for (int i = 0; i < obj.getAsJsonArray("pendingOrUntested").size(); i++) {
                String s = obj.getAsJsonArray("pendingOrUntested").get(i).getAsString();
                if (s.contains(required) && s.contains("未实测")) found = true;
            }
            assertTrue("未实测清单缺: " + required, found);
        }
        String pendingText = obj.getAsJsonArray("abIntegrationPending").toString();
        assertTrue(pendingText.contains("待 A 包接入"));
        assertTrue(pendingText.contains("待 B 包接入"));
        assertTrue(pendingText.contains("待 C 包接入"));
        assertTrue(md.contains("0c753e92b1643b9909315f27a94c1eaedf297122"));
        assertTrue(md.contains("未实测"));
        assertTrue(md.contains("待 A 包接入"));

        // 核对 DISCONNECT_AFTER_COMMIT / TIMEOUT_AFTER_COMMIT 场景真实计数均为 1
        for (ReplayRunner.ScenarioResult s : report.scenarios) {
            if ("DISCONNECT_AFTER_COMMIT".equals(s.faultMode) || "TIMEOUT_AFTER_COMMIT".equals(s.faultMode)) {
                assertEquals(1L, s.committedWriteCount);
                assertTrue(s.passed && s.ticketFoundAfterRestart);
            } else if ("DISCONNECT_BEFORE_COMMIT".equals(s.faultMode)) {
                assertEquals(0L, s.committedWriteCount);
                assertTrue(s.passed);
            }
        }
    }

    private interface IoCall {
        void run() throws Exception;
    }

    private static void assertThrowsIo(IoCall call) throws Exception {
        try {
            call.run();
            fail("应抛出 IOException 类异常");
        } catch (IOException expected) {
            // expected
        }
    }

    private static void assertThrowsTimeout(IoCall call) throws Exception {
        try {
            call.run();
            fail("应抛出读超时异常");
        } catch (SocketTimeoutException expected) {
            // expected
        } catch (IOException e) {
            assertTrue(e instanceof java.io.InterruptedIOException);
        }
    }

    private static String body(String actionId, Object taskRevision, String payload) {
        return "{\"actionId\":\"" + actionId + "\",\"taskRevision\":" + taskRevision
                + ",\"payload\":\"" + payload + "\"}";
    }
}
