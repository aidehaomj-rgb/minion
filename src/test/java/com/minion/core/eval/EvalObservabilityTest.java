package com.minion.core.eval;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 请求级观测的汇总与新断言（Win7 内网适配开发文档 T3 / T6）。轨迹是合成的 stream-json 事件，
 * 只验证“事件怎么读、断言怎么判”；真实模型的结果要在内网机上 `eval --suite intranet-smoke --run --probe`。
 */
public class EvalObservabilityTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String request(String agent, String finish, boolean ok, int input, int output, long firstDelta) {
        return "{\"type\":\"request\",\"agent\":\"" + agent + "\",\"finish_reason\":\"" + finish + "\",\"ok\":" + ok
                + ",\"error\":\"\",\"input_tokens\":" + input + ",\"output_tokens\":" + output
                + ",\"usage_estimated\":false,\"duration_ms\":900,\"first_delta_ms\":" + firstDelta + ",\"ts\":1000}";
    }

    private static String batch(int calls, int widestWave, boolean allOk, int maxParallelReads) {
        return "{\"type\":\"tool_batch\",\"calls\":" + calls + ",\"widest_wave\":" + widestWave + ",\"all_ok\":" + allOk
                + ",\"max_parallel_reads\":" + maxParallelReads + ",\"ts\":1000}";
    }

    private static String retry(int attempt, int httpCode) {
        return "{\"type\":\"retry\",\"attempt\":" + attempt + ",\"http_code\":" + httpCode + ",\"ts\":1000}";
    }

    private static String child(String id, String kind, long ts) {
        return "{\"type\":\"child\",\"child_id\":\"" + id + "\",\"kind\":\"" + kind + "\",\"ts\":" + ts + "}";
    }

    private static final String RESULT = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,"
            + "\"duration_ms\":4200,\"num_turns\":4}";

    private int traces;

    private EvalTrace trace(String... events) throws Exception {
        Path file = tmp.newFile("trace-" + (++traces) + ".jsonl").toPath();
        StringBuilder text = new StringBuilder();
        for (String event : events) text.append(event).append('\n');
        Files.write(file, text.toString().getBytes(StandardCharsets.UTF_8));
        return EvalTrace.load(file);
    }

    private EvalCase evalCase(String yaml) throws Exception {
        Path file = tmp.newFile("case-" + (++traces) + ".yaml").toPath();
        Files.write(file, yaml.getBytes(StandardCharsets.UTF_8));
        return EvalCase.load(file);
    }

    private static EvalEngine.Check check(EvalEngine.Result result, String rule) {
        for (EvalEngine.Check check : result.checks) if (rule.equals(check.rule)) return check;
        throw new AssertionError("没有这条检查: " + rule + " / " + result.checks);
    }

    @Test public void requestsBatchesChildrenAndCompactionAreSummedUp() throws Exception {
        EvalTrace.Metrics m = trace(
                retry(1, 500), retry(3, 429),
                request("root", "tool_calls", true, 100, 5, 120),
                child("c1", "START", 1000), child("c2", "START", 1100),
                batch(2, 1, true, 2),
                request("child:c1", "stop", true, 80, 20, -1), request("child:c2", "length", true, 90, 30, -1),
                child("c1", "DONE", 3000), child("c2", "DONE", 3100),
                "{\"type\":\"compaction\",\"status\":\"start\",\"ts\":3200}",
                "{\"type\":\"compaction\",\"status\":\"end\",\"ts\":3400}",
                batch(2, 2, true, 2),
                request("root", "stop", true, 200, 40, 150), RESULT).metrics();
        assertEquals(4, m.requests);
        assertEquals(0, m.failedRequests);
        assertEquals(470, m.inputTokens);
        assertEquals(95, m.outputTokens);
        assertFalse(m.usageEstimated);
        assertEquals("主 Agent 首个请求的首字耗时", 120, m.firstDeltaMs);
        assertEquals(java.util.Arrays.asList("tool_calls", "stop", "length"), new ArrayList<String>(m.finishReasons.keySet()));
        assertEquals(Integer.valueOf(1), m.finishReasons.get("tool_calls"));
        assertEquals(2, m.verifiedBatches);
        assertEquals(2, m.widestWave);
        assertEquals(2, m.maxParallelReads);
        assertEquals("两个子 Agent 都登记在案", 2, m.children.size());
        assertEquals("两个子 Agent 的起止区间重叠，峰值 2", 2, m.peakChildren);
        assertEquals(1, m.compactions);
        assertEquals(565, m.totalTokens());
        assertEquals("重试次数与最近一次的原因", 2, m.retries);
        assertEquals("第3次 HTTP 429", m.lastRetry);
    }

    @Test public void sequentialChildrenNeverOverlapAndUnfinishedOnesStayRunning() throws Exception {
        assertEquals("先做完一个再做下一个：峰值 1", 1, trace(
                child("c1", "START", 1000), child("c1", "DONE", 2000), child("c2", "START", 2100), RESULT).metrics().peakChildren);
        assertEquals("只启动没结束的子 Agent 一直在跑", 2, trace(
                child("c1", "START", 1000), child("c2", "START", 1000), RESULT).metrics().peakChildren);
        assertEquals("乱序到达也按发出时间算", 1, trace(
                child("c1", "DONE", 2000), child("c1", "START", 1000), RESULT).metrics().peakChildren);
    }

    @Test public void observabilityAssertionsJudgeOnEvidenceOnly() throws Exception {
        String yaml = "id: observed\nprompt: x\nassertions:\n"
                + "  - {type: min_model_requests, limit: 3}\n"
                + "  - {type: request_finish, value: length}\n"
                + "  - {type: request_finish, value: tool_calls}\n"
                + "  - {type: no_failed_requests}\n"
                + "  - {type: tool_batch, limit: 2}\n"
                + "  - {type: parallel_reads}\n"
                + "  - {type: sub_agents, limit: 2}\n"
                + "  - {type: parallel_sub_agents, limit: 2}\n"
                + "  - {type: compaction}\n";
        EvalCase evalCase = evalCase(yaml);
        EvalEngine.Result seen = EvalEngine.evaluate(evalCase, trace(
                request("root", "tool_calls", true, 100, 5, -1), child("c1", "START", 1000), child("c2", "START", 1000),
                batch(2, 2, true, 2), request("child:c1", "length", true, 80, 20, -1),
                child("c1", "DONE", 3000), child("c2", "DONE", 3000),
                "{\"type\":\"compaction\",\"status\":\"start\",\"ts\":3100}",
                request("root", "stop", true, 100, 5, -1), RESULT));
        assertTrue(seen.passed());
        EvalEngine.Result none = EvalEngine.evaluate(evalCase, trace(RESULT));
        assertFalse("旧轨迹没有这些事件：按没有证据判失败", none.passed());
        for (EvalEngine.Check c : none.checks) assertFalse(c.rule, c.pass);
        assertTrue(check(none, "no_failed_requests").detail.contains("requests=0"));
        assertTrue(check(none, "request_finish").detail.contains("length"));
    }

    @Test public void failedRequestsAndEstimatedUsageAreCountedNotHidden() throws Exception {
        EvalTrace.Metrics m = trace(
                "{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"error\",\"ok\":false,\"error\":\"RATE_LIMIT[429]\","
                        + "\"input_tokens\":0,\"output_tokens\":0,\"usage_estimated\":true,\"duration_ms\":5000,\"first_delta_ms\":-1}",
                request("root", "stop", true, 50, 10, 300), RESULT).metrics();
        assertEquals(2, m.requests);
        assertEquals(1, m.failedRequests);
        assertTrue(m.usageEstimated);
        assertEquals("首字耗时只看成功的首个请求", 300, m.firstDeltaMs);
        EvalEngine.Result result = EvalEngine.evaluate(evalCase("id: f\nprompt: x\nassertions:\n  - {type: no_failed_requests}\n"),
                trace(request("root", "error", false, 0, 0, -1), RESULT));
        assertFalse(check(result, "no_failed_requests").pass);
        assertTrue(check(result, "no_failed_requests").detail.contains("failed=1"));
    }

    @Test public void fileAssertionsReadContentRegardlessOfBomAndLineEndings() throws Exception {
        Path bom = tmp.newFolder("bom").toPath();
        Files.write(bom.resolve("out.md"), ("\ufeff第一行\r\n第二行 public int add\r\n").getBytes(StandardCharsets.UTF_8));
        EvalEngine.Result ok = EvalEngine.evaluate(evalCase("id: f\nprompt: x\nassertions:\n"
                + "  - {type: file_contains, path: out.md, contains: \"第一行\\n第二行 public\"}\n"
                + "  - {type: file_not_contains, path: out.md, contains: remove}\n"
                + "  - {type: file_equals, path: out.md, value: \"第一行\\n第二行 public int add\"}\n"
                + "  - {type: file_min_chars, path: out.md, limit: 20}\n"), trace(RESULT), bom);
        assertTrue(ok.passed());
        Path missing = tmp.newFolder("missing").toPath();
        EvalEngine.Result none = EvalEngine.evaluate(evalCase("id: f\nprompt: x\nassertions:\n"
                + "  - {type: file_contains, path: nope.md, contains: x}\n"
                + "  - {type: file_equals, path: nope.md, value: '7'}\n"
                + "  - {type: file_min_chars, path: nope.md, limit: 1}\n"), trace(RESULT), missing);
        for (EvalEngine.Check c : none.checks) assertFalse(c.rule, c.pass);
        assertTrue(check(none, "file_min_chars").detail.contains("chars=0"));
    }

    @Test public void caseConfigBecomesPerCaseOverrides() throws Exception {
        EvalCase evalCase = evalCase("id: c\nprompt: x\nconfig:\n  model.maxOutputTokens: 300\n  model.thinking: \"false\"\n"
                + "assertions: []\n");
        assertEquals(300, Integer.parseInt(evalCase.config.get("model.maxOutputTokens")));
        assertEquals("false", evalCase.config.get("model.thinking"));
        Map<String, String> copy = new java.util.HashMap<String, String>(evalCase.config);
        copy.put("x", "y");
        assertEquals("改动拷贝不影响用例", 2, evalCase.config.size());
        List<String> overrides = com.minion.core.config.ConfigOverrides.of(evalCase.config);
        assertEquals("model.maxOutputTokens=300", overrides.get(0));
    }

    /** 带接口缓存字段（DeepSeek 口径）的一次主 Agent 请求 */
    private static String cached(int input, int hit, long duration) {
        return "{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"tool_calls\",\"ok\":true,\"input_tokens\":" + input
                + ",\"output_tokens\":10,\"cache_reported\":true,\"cache_hit_tokens\":" + hit + ",\"cache_miss_tokens\":"
                + (input - hit) + ",\"duration_ms\":" + duration + ",\"first_delta_ms\":100,\"ts\":1000}";
    }

    /**
     * 能力补齐 WP7：上下文策略对比要看的几样都从 request / microcompact / init 事件里来——缓存命中与未命中 token 只累计
     * 接口报了的请求，峰值输入 token 只看主 Agent 成功的请求，microcompact 记条数，策略名取自 init 事件
     */
    @Test public void cacheTokensPeakInputAndMicrocompactAreSummedWithoutGuessing() throws Exception {
        EvalTrace trace = trace(
                "{\"type\":\"system\",\"subtype\":\"init\",\"context_strategy\":{\"name\":\"B 有界历史\",\"budget_effective\":true}}",
                cached(10000, 6000, 900),
                "{\"type\":\"request\",\"agent\":\"child:c1\",\"finish_reason\":\"stop\",\"ok\":true,\"input_tokens\":70000,\"cache_reported\":true,"
                        + "\"cache_hit_tokens\":1,\"cache_miss_tokens\":1,\"duration_ms\":100}",
                "{\"type\":\"microcompact\",\"cleaned\":2}", "{\"type\":\"microcompact\",\"cleaned\":3}",
                request("root", "stop", true, 200, 40, 150),        // 接口这次没报缓存字段
                "{\"type\":\"request\",\"agent\":\"root\",\"finish_reason\":\"error\",\"ok\":false,\"input_tokens\":99000,\"duration_ms\":10}",
                RESULT);
        EvalTrace.Metrics m = trace.metrics();
        assertEquals("只累计报了缓存字段的请求", 6001, m.cacheHitTokens);
        assertEquals(4001, m.cacheMissTokens);
        assertEquals(2, m.cacheReportedRequests);
        assertEquals("峰值只看主 Agent 成功的请求：子 Agent 的 70000 和失败那次的 99000 都不算", 10000, m.peakInputTokens);
        assertEquals("模型请求耗时合计（四条请求：900 + 100 + 900 + 10）", 1910, m.modelMillis);
        assertEquals(5, m.microcompactCleaned);
        assertEquals("策略名取自 init 事件", "B 有界历史", trace.contextStrategy());
    }

    @Test public void tracesWithoutTheNewFieldsReportNothingRatherThanZerosThatLookLikeMeasurements() throws Exception {
        EvalTrace plain = trace(request("root", "stop", true, 100, 5, 120), RESULT);
        assertEquals(0, plain.metrics().cacheReportedRequests);
        assertEquals(0, plain.metrics().cacheHitTokens);
        assertEquals(0, plain.metrics().microcompactCleaned);
        assertEquals("", plain.contextStrategy());
        assertEquals("峰值输入 token 旧轨迹也读得出来（input_tokens 一直有）", 100, plain.metrics().peakInputTokens);
    }

    /** 能力补齐 WP8：子 Agent 的请求和 token 单独计——观察小任务有没有被拆得过细 */
    @Test public void subAgentTokensAreCountedSeparatelyFromTheRoot() throws Exception {
        EvalTrace.Metrics m = trace(
                request("root", "stop", true, 1000, 100, 120),
                request("worker-a", "stop", true, 600, 60, -1),
                request("worker-b", "stop", true, 300, 30, -1),
                request("", "stop", true, 100, 10, -1),
                RESULT).metrics();
        assertEquals(2, m.childRequests);
        assertEquals(900, m.childInputTokens);
        assertEquals(90, m.childOutputTokens);
        assertEquals("子 Agent 的 token 占全部 token 的 45%（990 / 2200）；没标 agent 的请求算根会话的", 45, m.childTokenPercent());
        assertEquals("峰值输入 token 仍只看根会话", 1000, m.peakInputTokens);
        assertEquals("一个 token 都没有：占比是 0，不是除零", 0, trace(RESULT).metrics().childTokenPercent());
    }
}
