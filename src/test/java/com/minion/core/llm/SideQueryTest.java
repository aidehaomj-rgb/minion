package com.minion.core.llm;

import org.junit.Test;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** §1.6 SideQuery 验收：≤2 次重试、限流/过载立即放弃、异常不外抛 */
public class SideQueryTest {

    /** 可编程假客户端：按脚本依次抛错或返回文本 */
    private static class Scripted implements LlmClient {
        final List<Object> script = new ArrayList<Object>();   // LlmException=抛错，String=返回
        int calls;

        public String completeChat(List<Message> messages, String systemPrompt) throws LlmException {
            calls++;
            Object step = script.isEmpty() ? "ok" : script.remove(0);
            if (step instanceof LlmException) throw (LlmException) step;
            return (String) step;
        }
        public void streamChat(List<Message> messages, List<JsonObject> tools, StreamHandler handler)
                throws LlmException {
            throw new UnsupportedOperationException();
        }
    }

    private static LlmException rateLimit() {
        return new LlmException(LlmException.Type.RATE_LIMIT, "请求过于频繁(429)", true, 429, "", 0);
    }

    private static LlmException overload529() {
        return new LlmException(LlmException.Type.OTHER, "server overloaded_error", true, 529, "", 0);
    }

    private static LlmException transient500() {
        return new LlmException(LlmException.Type.OTHER, "API 错误(500)", true, 500, "", 0);
    }

    @Test public void successFirstTryNoRetry() {
        Scripted llm = new Scripted();
        llm.script.add("摘要文本");
        assertEquals("摘要文本", SideQuery.complete(llm, new ArrayList<Message>(), "sys", "title"));
        assertEquals(1, llm.calls);
    }

    /** 瞬时 500：重试一次成功（共 2 次调用） */
    @Test public void transientErrorRetriedOnceThenSucceeds() {
        Scripted llm = new Scripted();
        llm.script.add(transient500());
        llm.script.add("恢复文本");
        assertEquals("恢复文本", SideQuery.complete(llm, new ArrayList<Message>(), "sys", "compact"));
        assertEquals(2, llm.calls);
    }

    /** 限流/过载：按主请求同口径退避重试，预算内成功就成功（2026-12-03；以前一次 429 即弃并计入熔断） */
    @Test public void rateLimitWaitsWithinBudgetThenSucceeds() {
        List<Long> slept = new ArrayList<Long>();
        SideQuery.sleeperForTest(millis -> { slept.add(millis); return true; });
        SideQuery.configureRateLimitRetry(new com.minion.core.agent.RetryPolicy(100, 0, 1000, 60000), 5000);
        try {
            Scripted rate = new Scripted();
            rate.script.add(rateLimit());
            rate.script.add("恢复文本");
            SideQuery.Outcome outcome = SideQuery.completeTracked(rate, new ArrayList<Message>(), "sys", "compact");
            assertEquals("恢复文本", outcome.text);
            assertFalse(outcome.rateLimited);
            assertEquals(2, rate.calls);
            assertEquals(1, slept.size());
            assertTrue("退避 ≥ 策略延迟 100ms", slept.get(0) >= 100);

            // 服务端 Retry-After 比策略延迟大：取大值
            Scripted overload = new Scripted();
            overload.script.add(new LlmException(LlmException.Type.OTHER, "overloaded_error", true, 529, "", 4000));
            overload.script.add("恢复文本");
            slept.clear();
            assertEquals("恢复文本", SideQuery.complete(overload, new ArrayList<Message>(), "sys", "compact"));
            assertTrue("Retry-After 4000 应取大值", slept.get(0) >= 4000);
        } finally { SideQuery.sleeperForTest(null); SideQuery.configureRateLimitRetry(null, SideQuery.DEFAULT_RATE_LIMIT_BUDGET_MS); }
    }

    /** 一直限流：预算用尽才放弃，结果标记 rateLimited（调用方据此不计入自动压缩熔断） */
    @Test public void rateLimitGivesUpAfterBudgetAndIsFlagged() {
        List<Long> slept = new ArrayList<Long>();
        SideQuery.sleeperForTest(millis -> { slept.add(millis); return true; });
        SideQuery.configureRateLimitRetry(new com.minion.core.agent.RetryPolicy(1000, 0, 1000, 60000), 2500);
        try {
            Scripted rate = new Scripted();
            for (int i = 0; i < 10; i++) rate.script.add(rateLimit());
            SideQuery.Outcome outcome = SideQuery.completeTracked(rate, new ArrayList<Message>(), "sys", "compact");
            assertNull(outcome.text);
            assertTrue("限流放弃要告诉调用方原因", outcome.rateLimited);
            assertFalse(outcome.cancelled);
            // 预算 2500：等 1000、1000 两次后第三次等待会超预算 → 共 3 次请求
            assertEquals(3, rate.calls);
            assertEquals(2, slept.size());
        } finally { SideQuery.sleeperForTest(null); SideQuery.configureRateLimitRetry(null, SideQuery.DEFAULT_RATE_LIMIT_BUDGET_MS); }
    }

    /** 预算设为 0：限流立即放弃（2.4.19 之前的行为） */
    @Test public void rateLimitGivesUpImmediatelyWhenBudgetIsZero() {
        SideQuery.configureRateLimitRetry(null, 0);
        try {
            Scripted rate = new Scripted();
            rate.script.add(rateLimit());
            SideQuery.Outcome outcome = SideQuery.completeTracked(rate, new ArrayList<Message>(), "sys", "compact");
            assertNull(outcome.text);
            assertTrue(outcome.rateLimited);
            assertEquals(1, rate.calls);

            Scripted overload = new Scripted();
            overload.script.add(overload529());
            assertTrue(SideQuery.completeTracked(overload, new ArrayList<Message>(), "sys", "compact").rateLimited);
            assertEquals(1, overload.calls);
        } finally { SideQuery.configureRateLimitRetry(null, SideQuery.DEFAULT_RATE_LIMIT_BUDGET_MS); }
    }

    /** 限流等待期间被用户中断：不再重试，按“已取消”返回 */
    @Test public void rateLimitWaitInterruptedByUserIsCancelled() {
        SideQuery.sleeperForTest(millis -> false);   // 睡眠被打断
        SideQuery.configureRateLimitRetry(null, 5000);
        try {
            Scripted rate = new Scripted();
            rate.script.add(rateLimit());
            rate.script.add("不该被请求到");
            SideQuery.Outcome outcome = SideQuery.completeTracked(rate, new ArrayList<Message>(), "sys", "compact");
            assertNull(outcome.text);
            assertTrue(outcome.cancelled);
            assertEquals(1, rate.calls);
        } finally { SideQuery.sleeperForTest(null); SideQuery.configureRateLimitRetry(null, SideQuery.DEFAULT_RATE_LIMIT_BUDGET_MS); }
    }

    /** 一直失败：恰好 MAX_RETRIES 次后放弃返回 null（不抛） */
    @Test public void persistentFailureStopsAtMaxRetries() {
        Scripted llm = new Scripted();
        llm.script.add(transient500());
        llm.script.add(transient500());
        llm.script.add(transient500());
        assertNull(SideQuery.complete(llm, new ArrayList<Message>(), "sys", "title"));
        assertEquals(SideQuery.MAX_RETRIES, llm.calls);
    }

    /** 运行时异常：立即放弃不外抛（主循环不受影响） */
    @Test public void runtimeExceptionSwallowed() {
        Scripted llm = new Scripted() {
            @Override public String completeChat(List<Message> m, String s) {
                calls++;
                throw new IllegalStateException("boom");
            }
        };
        assertNull(SideQuery.complete(llm, new ArrayList<Message>(), "sys", "x"));
        assertEquals(1, llm.calls);
    }

    /** 401 认证错误：配置类错误不重试 */
    @Test public void authErrorNotRetried() {
        Scripted llm = new Scripted();
        llm.script.add(new LlmException(LlmException.Type.AUTH, "认证失败(401)", false, 401, "", 0));
        assertNull(SideQuery.complete(llm, new ArrayList<Message>(), "sys", "x"));
        assertEquals(1, llm.calls);
    }

    /** 用户中断（停止按钮 / 子 agent 被取消）：底层归为 CANCELLED。以前被当成普通网络错误再重试一次，新请求照发——
     *  内网实测按了停止压缩还跑十几分钟（2026-12-02）。与 Claude Code 一致：用户中止立即结束，不重试。 */
    @Test public void userCancellationIsNotRetriedAndIsReportedAsCancelled() {
        Scripted llm = new Scripted();
        llm.script.add(cancelled());
        SideQuery.Outcome outcome = SideQuery.completeTracked(llm, new ArrayList<Message>(), "sys", "compact");
        assertNull(outcome.text);
        assertTrue("要把“已取消”告诉调用方，整项侧路操作才能立即放弃", outcome.cancelled);
        assertEquals("被取消的请求不得重试", 1, llm.calls);

        Scripted plain = new Scripted();
        plain.script.add(cancelled());
        assertNull(SideQuery.complete(plain, new ArrayList<Message>(), "sys", "title"));   // 老接口：仍只返回 null
        assertEquals(1, plain.calls);
    }

    /** 普通失败不带“已取消”：调用方照各自的降级路径走（瞬时错误仍重试一次） */
    @Test public void ordinaryFailureOutcomeIsNotMarkedCancelled() {
        Scripted llm = new Scripted();
        llm.script.add(transient500());
        llm.script.add(transient500());
        SideQuery.Outcome outcome = SideQuery.completeTracked(llm, new ArrayList<Message>(), "sys", "compact");
        assertNull(outcome.text);
        assertFalse(outcome.cancelled);
        assertEquals(SideQuery.MAX_RETRIES, llm.calls);

        Scripted ok = new Scripted();
        ok.script.add(transient500());
        ok.script.add("恢复文本");
        SideQuery.Outcome recovered = SideQuery.completeTracked(ok, new ArrayList<Message>(), "sys", "compact");
        assertEquals("恢复文本", recovered.text);
        assertFalse(recovered.cancelled);
    }

    private static LlmException cancelled() {
        return new LlmRecovery.Failure(LlmRecovery.Category.CANCELLED, LlmException.Type.NETWORK, "请求已取消", false, 0, null);
    }
}
