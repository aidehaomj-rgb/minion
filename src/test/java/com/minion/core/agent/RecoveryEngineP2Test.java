package com.minion.core.agent;

import com.minion.core.action.ActionEvent;
import com.minion.core.action.ActionStatus;
import com.minion.core.llm.Message;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.config.Config;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P2-2：票据跨修订误认、并发 recover 非原子双 POST、重复 recoverAll 制造新 reportGroup 重复注入。 */
public class RecoveryEngineP2Test {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class QueryServer implements AutoCloseable {
        final HttpServer server;
        volatile String responseBody = "{\"found\":true,\"ticketId\":\"T-1\",\"taskRevision\":5}";
        volatile int httpStatus = 200;
        final List<String> queryStrings = new ArrayList<String>();
        final AtomicInteger postCount = new AtomicInteger();

        QueryServer() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/ticket", this::handleTicket);
            server.createContext("/submit", this::handleSubmit);
            server.start();
        }
        private void handleTicket(HttpExchange ex) throws java.io.IOException {
            synchronized (queryStrings) { queryStrings.add(ex.getRequestURI().getQuery()); }
            byte[] b = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(httpStatus, b.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(b); }
        }
        private void handleSubmit(HttpExchange ex) throws java.io.IOException {
            postCount.incrementAndGet();
            byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(b); }
        }
        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        @Override public void close() { server.stop(0); }
    }

    private static RecoveryDecisionSupport.TicketQuerier httpQuerier(String base) {
        return new RecoveryDecisionSupport.HttpTicketQuerier(base + "/ticket", 1500);
    }

    private static RecoveryDecisionSupport.AuthorizationChecker allowRev(long rev) {
        return new RecoveryDecisionSupport.SessionAuthorizationChecker(null, () -> rev, null, () -> true);
    }

    private static void post(URI uri) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) uri.toURL().openConnection(java.net.Proxy.NO_PROXY);
        c.setRequestMethod("POST"); c.setDoOutput(true); c.setConnectTimeout(1000); c.setReadTimeout(1000);
        try (OutputStream out = c.getOutputStream()) { out.write("payload".getBytes(StandardCharsets.UTF_8)); }
        c.getResponseCode();
        c.disconnect();
    }

    @Test public void ticketFromOldRevisionOrMissingRevisionNeverMarksVerified() throws Exception {
        Path dir = tmp.newFolder("ledger-ticket").toPath();
        ActionLedger ledger = new ActionLedger(dir, "sess-t", true, null);
        ledger.recordIntentWithId("sess-t", "act-rev", 5L, "g", "form_submit", "f", false, false, "tc1", "turn1");

        try (QueryServer qs = new QueryServer()) {
            // 1. 票据属于旧修订 4，当前动作修订 5：必须转 UNKNOWN + manualCheck，不能 VERIFIED
            qs.responseBody = "{\"found\":true,\"ticketId\":\"T-old\",\"taskRevision\":4}";
            RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger, httpQuerier(qs.base()),
                    allowRev(5L), null, null, 1);
            RecoveryDecisionSupport.RecoveryOutcome o = engine.recover("sess-t", "act-rev");
            assertNotEquals("旧修订票据绝不能标 VERIFIED", ActionStatus.VERIFIED, o.status);
            assertFalse(o.isVerified());
            assertEquals(ActionStatus.UNKNOWN, o.status);
            assertEquals(ActionStatus.UNKNOWN, ledger.latest("sess-t", "act-rev").getStatus());
            assertTrue(o.manualCheck);
            assertEquals("TICKET_REVISION_MISMATCH", o.reasonCode);
            synchronized (qs.queryStrings) {
                assertFalse(qs.queryStrings.isEmpty());
                assertTrue("查询 URL 需携带 taskRevision 参数: " + qs.queryStrings.get(0),
                        qs.queryStrings.get(0).contains("taskRevision=5"));
            }

            // 2. 响应缺失 taskRevision 字段，当前动作有正修订 5（要求严格修订核对）：同样拒绝 VERIFIED
            ledger.recordIntentWithId("sess-t", "act-missing", 5L, "g", "form_submit", "f", false, false, "tc2", "turn1");
            qs.responseBody = "{\"found\":true,\"ticketId\":\"T-missing\"}";
            RecoveryDecisionSupport.RecoveryOutcome missing = engine.recover("sess-t", "act-missing");
            assertEquals(ActionStatus.UNKNOWN, missing.status);
            assertTrue(missing.manualCheck);
            assertEquals("TICKET_REVISION_MISMATCH", missing.reasonCode);

            // 3. 票据修订与动作修订一致：正常 VERIFIED
            ledger.recordIntentWithId("sess-t", "act-ok", 5L, "g", "form_submit", "f", false, false, "tc3", "turn1");
            qs.responseBody = "{\"found\":true,\"ticketId\":\"T-ok\",\"taskRevision\":5}";
            RecoveryDecisionSupport.RecoveryOutcome ok = engine.recover("sess-t", "act-ok");
            assertEquals(ok.reason, ActionStatus.VERIFIED, ok.status);
            assertFalse(ok.manualCheck);
        }
    }

    @Test public void concurrentRecoverSameNotSentActionExecutesRetryAndPostOnlyOnce() throws Exception {
        Path dir = tmp.newFolder("ledger-conc").toPath();
        final String sid = "sess-conc";
        final ActionLedger ledger = new ActionLedger(dir, sid, true, null);
        ledger.recordIntentWithId(sid, "act-conc", 9L, "g", "form_submit", "f", false, true, "tc-c", "turn-c");
        // 投递前取消 + 服务端 0 到达 -> 双路证明 NOT_SENT；查询 found:false 后走自动重试
        RecoveryDecisionSupport.DeliveryEvidence evidence = actionId ->
                new RecoveryDecisionSupport.DeliverySnapshot(0, true, 0, true);

        try (QueryServer qs = new QueryServer()) {
            qs.responseBody = "{\"found\":false}";
            final AtomicBoolean posted = new AtomicBoolean(false);
            final CountDownLatch bothAtEvidence = new CountDownLatch(2);
            final AtomicInteger retryCalls = new AtomicInteger();
            RecoveryDecisionSupport.DeliveryEvidence coordinatedEvidence = actionId -> {
                bothAtEvidence.countDown();
                try { bothAtEvidence.await(600, TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return evidence.inspect(actionId);
            };
            RecoveryDecisionSupport.RetryExecutor executor = intent -> {
                retryCalls.incrementAndGet();
                post(new URI(qs.base() + "/submit"));
                posted.set(true);
            };
            RecoveryDecisionSupport.TicketQuerier querier = (actionId, rev) -> {
                if (!posted.get())
                    return RecoveryDecisionSupport.TicketQuery.notFound(actionId, "{\"found\":false}", 404);
                return RecoveryDecisionSupport.TicketQuery.found("T-conc", rev, "{\"found\":true}", 200);
            };
            final RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger, querier,
                    allowRev(9L), coordinatedEvidence, executor, 1);

            java.util.Queue<Throwable> errors = new ConcurrentLinkedQueue<Throwable>();
            Runnable task = () -> {
                try { engine.recover(sid, "act-conc"); } catch (Throwable t) { errors.add(t); }
            };
            Thread t1 = new Thread(task, "recover-1");
            Thread t2 = new Thread(task, "recover-2");
            t1.start(); t2.start();
            t1.join(15000); t2.join(15000);
            assertFalse("线程未在期限内完成", t1.isAlive() || t2.isAlive());
            assertTrue(String.valueOf(errors), errors.isEmpty());
            assertEquals("两个并发 recover 只能触发 1 次 RetryExecutor", 1, retryCalls.get());
            assertEquals("业务服务端只能收到 1 次真实 POST", 1, qs.postCount.get());
        }
    }

    @Test public void repeatedRecoverAllDoesNotRegenerateUnreportedFactsForSameConclusion() throws Exception {
        Path dir = tmp.newFolder("ledger-repeat").toPath();
        final String sid = "sess-repeat";
        final ActionLedger ledger = new ActionLedger(dir, sid, true, null);
        ledger.recordIntentWithId(sid, "act-r", 3L, "g", "form_submit", "f", false, false, "tc-r", "turn-r");
        ledger.markDispatched("act-r", false);

        RecoveryDecisionSupport.TicketQuerier unavailable = (actionId, rev) ->
                RecoveryDecisionSupport.TicketQuery.unavailable("测试端点 503");
        RecoveryDecisionSupport engine = new RecoveryDecisionSupport(ledger, unavailable,
                allowRev(3L), null, null, 1);

        List<RecoveryDecisionSupport.RecoveryOutcome> first = engine.recoverAll(sid);
        assertEquals(1, first.size());
        assertEquals("QUERY_UNAVAILABLE", first.get(0).reasonCode);

        String facts1 = RecoverySupport.buildHostFacts(ledger, sid, 3L, "g", true).text;
        assertTrue(facts1.contains("act-r"));
        List<Message> req = new ArrayList<Message>();
        req.add(Message.user("继续"));
        RecoverySupport.injectHostFacts(ledger, sid, req, 3L, "g", true, true);
        assertEquals("第一次发出后已记水位", "", RecoverySupport.buildHostFacts(ledger, sid, 3L, "g", true).text);

        int eventsAfterFirst = ledger.eventsForSession(sid).size();
        for (int round = 0; round < 3; round++) {
            List<RecoveryDecisionSupport.RecoveryOutcome> again = engine.recoverAll(sid);
            assertEquals("QUERY_UNAVAILABLE", again.get(0).reasonCode);
            assertEquals("相同结论的重复 recoverAll 不应追加新的未汇报 reportGroup 事件",
                    eventsAfterFirst, ledger.eventsForSession(sid).size());
            String nextFacts = RecoverySupport.buildHostFacts(ledger, sid, 3L, "g", true).text;
            assertEquals("下一轮请求不得重复注入同一条无变化人工核对提示: " + nextFacts, "", nextFacts);
        }

        // 汇报前就重复跑两次同结论：账本里该动作也只保留一个未汇报组、事实块里只出现一次
        ledger.recordIntentWithId(sid, "act-r2", 3L, "g", "form_submit", "f", false, false, "tc-r2", "turn-r");
        ledger.markDispatched("act-r2", false);
        engine.recoverAll(sid);
        engine.recoverAll(sid);
        String combined = RecoverySupport.buildHostFacts(ledger, sid, 3L, "g", true).text;
        int firstIdx = combined.indexOf("actionId=act-r2 ");
        int lastIdx = combined.lastIndexOf("actionId=act-r2 ");
        assertTrue(firstIdx >= 0);
        assertEquals("同一动作在一个事实块里只列一次", firstIdx, lastIdx);
    }
}
