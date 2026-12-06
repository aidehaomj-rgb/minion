package com.minion.core.tools.system;

import org.junit.Test;
import java.util.Arrays;
import static org.junit.Assert.*;

public class LogClusterTest {
    @Test public void clustersVariableIdsAndTimestampsWhileKeepingSamples() {
        assertEquals(LogCluster.signature("2026-12-06T10:00:00 request abcdef12 failed after 12 ms"),
                LogCluster.signature("2026-12-07T11:01:02 request 12345678 failed after 99 ms"));
        String result = LogCluster.summarize(Arrays.asList(
                "2026-12-06T10:00:00 request abcdef12 failed after 12 ms",
                "2026-12-07T11:01:02 request 12345678 failed after 99 ms",
                "2026-12-06T10:00:01 started"));
        assertTrue(result, result.contains("模板 2 个"));
        assertTrue(result, result.contains("次数=2"));
        assertTrue(result, result.contains("样本:"));
    }
}
