package com.minion.core.llm;

import com.google.gson.JsonParser;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.*;

/** 请求遥测要把接口返回的前缀缓存字段带进 Usage。2026-12-01 审查：以前 observedUsage 不读缓存字段、
 *  resolve() 又新建 Usage，cacheReported 恒为 false——缓存打破检测永远走 unknown，用量与费用全按未命中计。 */
public class RequestTelemetryCacheTest {
    private static RequestTelemetry.Attempt attempt(String usageJson) {
        RequestTelemetry.Attempt attempt = new RequestTelemetry.Attempt("stream", Collections.<Message>emptyList(), null);
        attempt.observedUsage(JsonParser.parseString(usageJson).getAsJsonObject());
        return attempt;
    }

    @Test public void deepseekCacheFieldsReachTheResolvedUsage() {
        Usage usage = attempt("{\"prompt_tokens\":1000,\"completion_tokens\":50,"
                + "\"prompt_cache_hit_tokens\":900,\"prompt_cache_miss_tokens\":100}").resolve(Collections.<Message>emptyList(), "x");
        assertTrue(usage.cacheReported);
        assertEquals(900, usage.cacheHitTokens);
        assertEquals(100, usage.cacheMissTokens);
        assertFalse(usage.estimated);
    }

    @Test public void openAiStyleCachedTokensImplyTheMiss() {
        Usage usage = attempt("{\"prompt_tokens\":1000,\"completion_tokens\":50,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":250}}").resolve(Collections.<Message>emptyList(), "x");
        assertTrue(usage.cacheReported);
        assertEquals(250, usage.cacheHitTokens);
        assertEquals("未命中 = 输入 − 命中", 750, usage.cacheMissTokens);
    }

    @Test public void absentCacheFieldsStayUnknownRatherThanZeroHits() {
        Usage usage = attempt("{\"prompt_tokens\":1000,\"completion_tokens\":50}").resolve(Collections.<Message>emptyList(), "x");
        assertFalse("接口没给缓存字段就是 unknown，不能当成 0 命中触发打破判定", usage.cacheReported);
        assertEquals(0, usage.cacheHitTokens);
    }

    @Test public void malformedCacheFieldsDoNotBreakTheAccounting() {
        Usage usage = attempt("{\"prompt_tokens\":1000,\"completion_tokens\":50,\"prompt_cache_hit_tokens\":\"lots\"}")
                .resolve(Collections.<Message>emptyList(), "x");
        assertFalse(usage.cacheReported);
        assertEquals(1000, usage.inputTokens);
    }
}
