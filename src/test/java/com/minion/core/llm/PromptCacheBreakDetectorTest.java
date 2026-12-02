package com.minion.core.llm;

import org.junit.Test;

import static org.junit.Assert.*;

/** 缓存打破检测。2026-12-01 审查：预约标记只对紧接着的下一次带缓存字段的响应生效——
 *  以前 breakExpected 只在真的检测到打破时才复位，预约后没发生打破的话，下一次真正的打破会被当成“预期”吞掉。 */
public class PromptCacheBreakDetectorTest {
    private static Usage usage(int hit) {
        Usage u = new Usage(); u.inputTokens = 10000; u.cacheHitTokens = hit; u.cacheReported = true; return u;
    }

    @Test public void anExpectationOnlyCoversTheNextResponse() {
        PromptCacheBreakDetector detector = new PromptCacheBreakDetector();
        detector.beforeRequest("m", "prefix");
        detector.afterResponse(usage(9000), 1000);
        detector.expectBreak();                       // 预约：比如刚做了 microcompact
        assertNull("这一次命中没掉，不产生事件", detector.afterResponse(usage(8900), 2000));
        PromptCacheBreakDetector.Break real = detector.afterResponse(usage(1000), 3000);   // 真正的打破
        assertNotNull("预约已经用掉，这次必须记下来", real);
        assertEquals(1, detector.breaks().size());
    }

    @Test public void anExpectedBreakIsNotRecorded() {
        PromptCacheBreakDetector detector = new PromptCacheBreakDetector();
        detector.beforeRequest("m", "prefix");
        detector.afterResponse(usage(9000), 1000);
        detector.expectBreak();
        assertNull(detector.afterResponse(usage(1000), 2000));
        assertTrue(detector.breaks().isEmpty());
    }

    @Test public void unknownCacheFieldsResetTheBaselineWithoutRecording() {
        PromptCacheBreakDetector detector = new PromptCacheBreakDetector();
        detector.beforeRequest("m", "prefix");
        detector.afterResponse(usage(9000), 1000);
        Usage unknown = new Usage(); unknown.inputTokens = 10000; unknown.cacheReported = false;
        assertNull(detector.afterResponse(unknown, 2000));
        assertNull("基线已重置，下一次不与旧的 9000 比较", detector.afterResponse(usage(1000), 3000));
    }

    @Test public void aDropBelowTheThresholdIsRecordedWithItsSize() {
        PromptCacheBreakDetector detector = new PromptCacheBreakDetector();
        detector.beforeRequest("m", "prefix");
        detector.afterResponse(usage(9000), 1000);
        PromptCacheBreakDetector.Break brk = detector.afterResponse(usage(1000), 1500);
        assertNotNull(brk);
        assertEquals(9000, brk.prevHit);
        assertEquals(1000, brk.hit);
    }
}
