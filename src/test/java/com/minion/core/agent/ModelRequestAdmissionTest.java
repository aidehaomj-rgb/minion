package com.minion.core.agent;

import com.minion.core.llm.LlmException;
import com.minion.core.llm.LlmRecovery;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 2026-12-03：并行子 Agent 共用的按端点限流准入——某一路撞 429/529 后，其余路排队等端点开放，不再各自撞端点 */
public class ModelRequestAdmissionTest {

    @Test public void sameEndpointSharesOneAdmissionDifferentEndpointsDoNot() {
        ModelRequestAdmission a = ModelRequestAdmission.forEndpoint("http://glm:8000/v1");
        ModelRequestAdmission b = ModelRequestAdmission.forEndpoint("http://glm:8000/v1/");
        ModelRequestAdmission c = ModelRequestAdmission.forEndpoint("http://other:8000/v1");
        assertSame(a, b);   // 大小写 / 空白归一
        assertNotSame(a, c);
        assertNotNull(ModelRequestAdmission.forEndpoint(null));
    }

    @Test public void rateLimitClosesTheEndpointAndOthersWaitForItToReopen() throws Exception {
        ModelRequestAdmission gate = ModelRequestAdmission.forEndpoint("http://admission-test-1/v1");
        gate.noteRateLimited(0, 150, "429");
        long closedFor = gate.closedForMillis();
        assertTrue("应关闭约 150ms", closedFor > 50 && closedFor <= 150);
        assertNotNull(gate.statusText()); assertTrue(gate.statusText().contains("429"));

        long started = System.currentTimeMillis();
        assertTrue("等待后应放行", gate.awaitPermit(5000));
        long waited = System.currentTimeMillis() - started;
        assertTrue("应等到端点开放，实际等了 " + waited + "ms", waited >= 50);
        assertTrue(gate.closedForMillis() <= 0);
        assertNull(gate.statusText());
    }

    @Test public void closureOnlyMovesForwardAndIsCapped() {
        ModelRequestAdmission gate = ModelRequestAdmission.forEndpoint("http://admission-test-2/v1");
        gate.noteRateLimited(0, 1000, "429");
        long first = gate.closedForMillis();
        gate.noteRateLimited(0, 10, "429");   // 更短的关闭不回拨
        assertTrue(gate.closedForMillis() > first - 50);
        gate.noteRateLimited(10 * 60 * 1000L, 0, "Retry-After 10 分钟");   // 封顶
        assertTrue("封顶 " + ModelRequestAdmission.MAX_CLOSE_MS, gate.closedForMillis() <= ModelRequestAdmission.MAX_CLOSE_MS);
    }

    @Test public void waitingIsCancellableAndReportsCancelled() throws Exception {
        final ModelRequestAdmission gate = ModelRequestAdmission.forEndpoint("http://admission-test-3/v1");
        gate.noteRateLimited(0, 5000, "529");
        FutureTask<LlmException> task = new FutureTask<LlmException>((Callable<LlmException>) () -> {
            try { gate.awaitPermit(10000); return null; }
            catch (LlmException e) { return e; }
        });
        Thread waiter = new Thread(task, "admission-waiter");
        waiter.start();
        Thread.sleep(100);
        waiter.interrupt();
        LlmException e = task.get(5, TimeUnit.SECONDS);
        assertNotNull("被中断应抛 CANCELLED", e);
        assertEquals(LlmRecovery.Category.CANCELLED, LlmRecovery.classify(e));
    }

    /** 等到 maxWaitMs 仍关闭：返回 false 不抛（调用方照发，由各自的重试处理） */
    @Test public void awaitGivesUpAfterMaxWaitWithoutFailing() throws Exception {
        ModelRequestAdmission gate = ModelRequestAdmission.forEndpoint("http://admission-test-4/v1");
        gate.noteRateLimited(0, 3000, "429");
        assertFalse(gate.awaitPermit(50));
    }

    @Test public void rateLimitDetectionCovers429And529AndOverloadBody() {
        assertTrue(ModelRequestAdmission.isRateLimit(new LlmException(LlmException.Type.RATE_LIMIT, "429", true, 429, "", 0)));
        assertTrue(ModelRequestAdmission.isRateLimit(new LlmException(LlmException.Type.OTHER, "overloaded_error", true, 529, "", 0)));
        assertTrue(ModelRequestAdmission.isRateLimit(new LlmException(LlmException.Type.OTHER, "x", true, 503, "", 0) {
            @Override public String getMessage() { return "server overloaded_error"; }
        }));
        assertFalse(ModelRequestAdmission.isRateLimit(new LlmException(LlmException.Type.OTHER, "500", true, 500, "", 0)));
        assertFalse(ModelRequestAdmission.isRateLimit(null));
    }
}
