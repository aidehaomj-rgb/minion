package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 组合 A P1-3：只读工具并行调度的<b>生产入口</b>验证——走 {@link AgentLoop#runUserTurn} 的真实轮次循环
 * → 真实工具派发链（{@code dispatchToolBatch} → 调度器 → 逐个收割回填），不手调调度器内部结构。
 *
 * <p>验证三件事：开关打开时多个只读调用确实并行推进；写调用保持互斥且先后顺序与基线一致；
 * 最终工具回执（写进历史的 tool 消息与界面回执回调）的顺序恒等于模型给出的调用顺序。
 * 开关关掉（出厂默认）时同一批调用走旧调度，写互斥与回执顺序的基线不变。</p>
 */
public class OrderedConcurrencyProductionEntryTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 一批调用的执行轨迹：起止事件、读写各自的并发峰值、只读分组闩锁（同组两路都进来才放行）。 */
    private static final class Trace {
        final List<String> events = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger activeReads = new AtomicInteger(), peakReads = new AtomicInteger();
        final AtomicInteger activeWrites = new AtomicInteger(), peakWrites = new AtomicInteger();
        final ConcurrentHashMap<String, CountDownLatch> readGroups = new ConcurrentHashMap<String, CountDownLatch>();
        void group(String name, int size) { readGroups.put(name, new CountDownLatch(size)); }
        int at(String event) { return events.indexOf(event); }
    }

    private static Tool readTool(final Trace trace) {
        return new Tool() {
            @Override public String name() { return "P1cProdRead"; }
            @Override public String description() { return "P1-3 生产入口验证用只读工具"; }
            @Override public JsonObject schema() {
                return SchemaGenerator.objectSchema("P1-3 生产入口验证用只读工具", new String[]{"key"}, new String[0]);
            }
            @Override public boolean isReadOnly(JsonObject args) { return true; }
            @Override public boolean isConcurrencySafe(JsonObject args) { return true; }
            @Override public ToolResult execute(JsonObject args) throws Exception {
                String key = args.get("key").getAsString();
                int cur = trace.activeReads.incrementAndGet();
                trace.peakReads.accumulateAndGet(cur, Math::max);
                trace.events.add("start:" + key);
                CountDownLatch group = trace.readGroups.get(key.substring(0, 1));
                try {
                    // 同组两路只读都进来才放行；串行执行时等满 2 秒后继续（不挂死），由并发峰值断言区分
                    if (group != null) { group.countDown(); group.await(2, TimeUnit.SECONDS); }
                } finally {
                    trace.activeReads.decrementAndGet();
                    trace.events.add("end:" + key);
                }
                return ToolResult.success("read-" + key);
            }
        };
    }

    private static Tool writeTool(final Trace trace) {
        return new Tool() {
            @Override public String name() { return "P1cProdWrite"; }
            @Override public String description() { return "P1-3 生产入口验证用写工具"; }
            @Override public JsonObject schema() {
                return SchemaGenerator.objectSchema("P1-3 生产入口验证用写工具", new String[]{"key"}, new String[0]);
            }
            @Override public boolean isReadOnly(JsonObject args) { return false; }
            @Override public boolean isConcurrencySafe(JsonObject args) { return false; }
            @Override public ToolResult execute(JsonObject args) throws Exception {
                String key = args.get("key").getAsString();
                int cur = trace.activeWrites.incrementAndGet();
                trace.peakWrites.accumulateAndGet(cur, Math::max);
                trace.events.add("start:" + key);
                try {
                    Thread.sleep(30);   // 只为给「两路写重叠」留出可观测的窗口；断言看的是并发峰值与事件先后，不是耗时
                } finally {
                    trace.activeWrites.decrementAndGet();
                    trace.events.add("end:" + key);
                }
                return ToolResult.success("write-" + key);
            }
        };
    }

    private static List<ToolCall> batch() {
        String[][] spec = {
                {"c0", "P1cProdRead", "a0"}, {"c1", "P1cProdRead", "a1"}, {"c2", "P1cProdWrite", "wa"},
                {"c3", "P1cProdRead", "b0"}, {"c4", "P1cProdRead", "b1"}, {"c5", "P1cProdWrite", "wb"}};
        List<ToolCall> calls = new ArrayList<ToolCall>();
        for (String[] s : spec) {
            ToolCall tc = new ToolCall();
            tc.id = s[0]; tc.name = s[1]; tc.arguments = "{\"key\":\"" + s[2] + "\"}";
            calls.add(tc);
        }
        return calls;
    }

    private static final List<String> EXPECTED_IDS = Arrays.asList("c0", "c1", "c2", "c3", "c4", "c5");
    private static final List<String> EXPECTED_OUTPUTS =
            Arrays.asList("read-a0", "read-a1", "write-wa", "read-b0", "read-b1", "write-wb");

    /** 写互斥与阶段顺序：两次写不重叠；写等它前面的读结束；后面的读等写结束（开关开与关都必须成立）。 */
    private static void assertWriteExclusionAndStageOrder(Trace trace) {
        assertEquals("写调用任何时刻都只允许一路在跑", 1, trace.peakWrites.get());
        assertTrue(trace.events.toString(), trace.at("start:wa") > trace.at("end:a0"));
        assertTrue(trace.events.toString(), trace.at("start:wa") > trace.at("end:a1"));
        assertTrue(trace.events.toString(), trace.at("start:wb") > trace.at("end:wa"));
        assertTrue(trace.events.toString(), trace.at("start:b0") > trace.at("end:wa"));
        assertTrue(trace.events.toString(), trace.at("start:b1") > trace.at("end:wa"));
        assertTrue(trace.events.toString(), trace.at("start:wb") > trace.at("end:b0"));
        assertTrue(trace.events.toString(), trace.at("start:wb") > trace.at("end:b1"));
    }

    private AgentLoop loopWith(Config config, FakeLlmClient llm, Trace trace, List<String> uiReceipts) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(readTool(trace));
        registry.register(writeTool(trace));
        ConfirmGate confirm = new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE));
        Workspace ws = new Workspace(tmp.getRoot().getPath());
        AgentLoop loop = new AgentLoop(llm, registry,
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                confirm, new AgentUi() {
                    @Override public void onWarning(String message) { }
                    @Override public void onToolResult(String id, String name, ToolResult result) { uiReceipts.add(id); }
                }, null, ws, Session.create(tmp.getRoot().getPath(), "test-model"));
        loop.roundLimit = 6;
        return loop;
    }

    private static void assertReceiptsInCallOrder(AgentLoop loop, List<String> uiReceipts) {
        List<String> ids = new ArrayList<String>(), outputs = new ArrayList<String>();
        for (Message m : loop.session().messages) {
            if (m.toolCallId != null) { ids.add(m.toolCallId); outputs.add(m.content); }
        }
        assertEquals("6 个 tool_call 必须恰好对应 6 条 tool 结果，且顺序等于调用顺序", EXPECTED_IDS, ids);
        assertEquals("回执内容按原槽位回填", EXPECTED_OUTPUTS, outputs);
        assertEquals("界面回执回调顺序等于调用顺序", EXPECTED_IDS, uiReceipts);
    }

    @Test public void switchOnRunsReadOnlyCallsInParallelKeepsWritesExclusiveAndCommitsInCallOrder() throws Exception {
        Config config = Config.load(tmp.newFolder("cfg-on").toPath());
        config.set("tools.orderedConcurrency.enabled", "true");
        config.set("tools.maxConcurrency", "4");

        Trace trace = new Trace();
        trace.group("a", 2);
        trace.group("b", 2);
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(batch(), null);
        llm.addTurn("六路调用已核对完毕");
        for (int i = 0; i < 3; i++) llm.stopStatuses.add("completed");
        List<String> uiReceipts = new ArrayList<String>();
        AgentLoop loop = loopWith(config, llm, trace, uiReceipts);
        try {
            assertTrue("config 开启后 AgentLoop 字段应开启", loop.orderedConcurrencyEnabled);
            loop.runUserTurn("并行读两组、写两次");

            assertEquals("一轮工具 + 一轮答复", 2, llm.requests.size());
            assertEquals("两组只读各自真实并行（每组两路同时在跑）", 2, trace.peakReads.get());
            assertWriteExclusionAndStageOrder(trace);
            assertReceiptsInCallOrder(loop, uiReceipts);
        } finally {
            loop.shutdown();
        }
    }

    @Test public void switchOffBaselineKeepsWritesExclusiveAndCommitsInCallOrder() throws Exception {
        Config config = Config.load(tmp.newFolder("cfg-off").toPath());
        assertFalse("出厂默认 tools.orderedConcurrency.enabled=false", config.toolsOrderedConcurrencyEnabled());

        Trace trace = new Trace();                       // 不设分组闩锁：基线不要求只读并行
        FakeLlmClient llm = new FakeLlmClient();
        llm.addTurnWithTools(batch(), null);
        llm.addTurn("六路调用已核对完毕");
        for (int i = 0; i < 3; i++) llm.stopStatuses.add("completed");
        List<String> uiReceipts = new ArrayList<String>();
        AgentLoop loop = loopWith(config, llm, trace, uiReceipts);
        try {
            assertFalse("默认不打开：走原有调度", loop.orderedConcurrencyEnabled);
            loop.runUserTurn("同一批调用走基线");

            assertEquals(2, llm.requests.size());
            assertWriteExclusionAndStageOrder(trace);
            assertReceiptsInCallOrder(loop, uiReceipts);
        } finally {
            loop.shutdown();
        }
    }
}
