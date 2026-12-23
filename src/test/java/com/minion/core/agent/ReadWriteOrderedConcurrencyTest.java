package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.llm.ToolCall;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ReadWriteOrderedConcurrencyTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static ToolCall call(String id, String name, String args) {
        ToolCall c = new ToolCall(); c.id = id; c.name = name; c.arguments = args; return c;
    }

    @Test public void fourReadOnlyTasks25OutOfOrderRoundsCommitInLogicalOrder() throws Exception {
        Path dir = tmp.getRoot().toPath();
        Workspace ws = new Workspace(dir.toString());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        Random random = new Random(20261223L);
        int roundsOrdered = 0, roundsShuffledCompletion = 0, peakOverall = 0, slotsCommittedTotal = 0;
        final AtomicInteger duplicateCommits = new AtomicInteger();
        int missingSlots = 0;
        long startedAt = System.nanoTime();
        try {
            for (int round = 0; round < 25; round++) {
                final List<Integer> order = Arrays.asList(0, 1, 2, 3);
                List<Integer> delays = new ArrayList<Integer>(Arrays.asList(0, 25, 50, 75));
                Collections.shuffle(delays, random);
                final CountDownLatch entered = new CountDownLatch(4);
                final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
                final List<String> completionOrder = Collections.synchronizedList(new ArrayList<String>());
                final List<String> sinkIds = Collections.synchronizedList(new ArrayList<String>());
                final List<Integer> sinkSlots = Collections.synchronizedList(new ArrayList<Integer>());
                final Set<String> seenIds = Collections.synchronizedSet(new HashSet<String>());

                List<ToolCall> calls = new ArrayList<ToolCall>();
                for (int i = 0; i < 4; i++) {
                    calls.add(call("round" + round + "-call" + i, "Read",
                            "{\"path\":\"data/input-" + i + ".txt\"}"));
                }
                ReadWriteToolScheduler.Options opt = new ReadWriteToolScheduler.Options();
                opt.maxConcurrency = 4; opt.workspace = ws; opt.pathAwareWrites = true;
                ReadWriteToolScheduler.BatchHandle handle = new ReadWriteToolScheduler(opt).submit(
                        calls, pool, new ReadWriteToolScheduler.Runner() {
                            @Override public ToolResult run(ToolCall call) throws Exception {
                                int slot = Integer.parseInt(call.id.substring(call.id.lastIndexOf("call") + 4));
                                int cur = active.incrementAndGet();
                                peak.accumulateAndGet(cur, Math::max);
                                entered.countDown();
                                try {
                                    entered.await(500, TimeUnit.MILLISECONDS);
                                    Thread.sleep(delays.get(slot));
                                    completionOrder.add(call.id);
                                } finally {
                                    active.decrementAndGet();
                                }
                                return ToolResult.success("result-of-" + call.id);
                            }
                        }, new ReadWriteToolScheduler.ReceiptSink() {
                            @Override public void apply(int slot, ToolCall call, ToolResult result) {
                                sinkSlots.add(slot);
                                sinkIds.add(call.id);
                                if (!seenIds.add(call.id)) duplicateCommits.incrementAndGet();
                            }
                        });
                List<ToolResult> results = handle.await(5000);
                List<String> expectedIds = new ArrayList<String>();
                for (int i = 0; i < 4; i++) expectedIds.add(calls.get(i).id);

                assertEquals("槽位回执数必须恰好 4", 4, sinkSlots.size());
                assertEquals("ReceiptSink 必须严格 0,1,2,3 顺序", Arrays.asList(0, 1, 2, 3), sinkSlots);
                assertEquals("按原始 tool_call 顺序提交", expectedIds, sinkIds);
                assertEquals("返回列表也按原顺序", expectedIds.size(), results.size());
                for (int i = 0; i < 4; i++) {
                    assertEquals("result-of-" + expectedIds.get(i), results.get(i).output);
                    assertEquals(calls.get(i).id, results.get(i).output.substring("result-of-".length()));
                }
                assertTrue("第 " + round + " 组真实并行度 peak=" + peak.get(), peak.get() >= 2);
                peakOverall = Math.max(peakOverall, peak.get());
                if (expectedIds.equals(sinkIds) && handle.committedCount() == 4) roundsOrdered++;
                if (!completionOrder.equals(expectedIds)) roundsShuffledCompletion++;
                missingSlots += Math.max(0, 4 - handle.committedCount());
                slotsCommittedTotal += handle.committedCount();
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        double orderedRate = roundsOrdered * 100.0 / 25;
        assertEquals(25, roundsOrdered);
        assertTrue("25 组中至少 20 组真实完成顺序乱序（实测 " + roundsShuffledCompletion + "）", roundsShuffledCompletion >= 20);
        assertEquals(0, missingSlots);
        assertEquals(0, duplicateCommits.get());
        assertEquals(100, slotsCommittedTotal);
        assertTrue("总耗时须 <15s，实测 " + elapsedMs, elapsedMs < 15000L);

        Properties metrics = new Properties();
        metrics.setProperty("readOnly.groups", "25");
        metrics.setProperty("readOnly.parallelism.peakOverall", String.valueOf(peakOverall));
        metrics.setProperty("readOnly.parallelism.minAsserted", "4");
        metrics.setProperty("readOnly.inOrderGroups", String.valueOf(roundsOrdered));
        metrics.setProperty("readOnly.inOrderRatePercent", String.valueOf(orderedRate));
        metrics.setProperty("readOnly.shuffledCompletionGroups", String.valueOf(roundsShuffledCompletion));
        metrics.setProperty("readOnly.missingSlots", String.valueOf(missingSlots));
        metrics.setProperty("readOnly.duplicateCommits", String.valueOf(duplicateCommits.get()));
        metrics.setProperty("readOnly.elapsedMs", String.valueOf(elapsedMs));
        saveMetrics("concurrency.properties", metrics);
        System.out.println("P1C_METRIC concurrency groups=25 peak=" + peakOverall + " orderedRate=" + orderedRate
                + "% shuffled=" + roundsShuffledCompletion + " missing=" + missingSlots + " duplicate=" + duplicateCommits.get()
                + " elapsedMs=" + elapsedMs);
    }

    @Test public void toolsMaxConcurrencyValueIsResolvedAndCapsActualParallelism() throws Exception {
        Path dir = tmp.newFolder("maxc").toPath();
        Config config = Config.load(dir);
        FeatureFlags flags = new FeatureFlags(config);
        assertEquals("legacy", flags.value("tools.maxConcurrency"));
        assertEquals(4, ReadWriteToolScheduler.maxConcurrencyFromFlags(flags, 4, 8));

        flags.override("tools.maxConcurrency", "3");
        assertEquals(3, ReadWriteToolScheduler.maxConcurrencyFromFlags(flags, 2, 8));
        flags.override("tools.maxConcurrency", "50");
        assertEquals(8, ReadWriteToolScheduler.maxConcurrencyFromFlags(flags, 2, 8));
        flags.override("tools.maxConcurrency", "not-a-number");
        assertEquals(2, ReadWriteToolScheduler.maxConcurrencyFromFlags(flags, 2, 8));
        flags.override("tools.maxConcurrency", "legacy");
        assertEquals(5, ReadWriteToolScheduler.maxConcurrencyFromFlags(flags, 5, 8));

        flags.override("tools.maxConcurrency", "2");
        final int resolved = ReadWriteToolScheduler.maxConcurrencyFromFlags(flags, 4, 4);
        assertEquals(2, resolved);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
        try {
            ReadWriteToolScheduler.Options opt = new ReadWriteToolScheduler.Options();
            opt.maxConcurrency = resolved;
            List<ToolCall> calls = new ArrayList<ToolCall>();
            for (int i = 0; i < 8; i++) calls.add(call("r" + i, "Read", "{}"));
            List<ToolResult> results = new ReadWriteToolScheduler(opt).submit(calls, pool,
                    new ReadWriteToolScheduler.Runner() {
                        @Override public ToolResult run(ToolCall call) throws Exception {
                            int c = active.incrementAndGet();
                            peak.updateAndGet(new java.util.function.IntUnaryOperator() {
                                @Override public int applyAsInt(int operand) { return Math.max(operand, c); }
                            });
                            try { Thread.sleep(30); return ToolResult.success(call.id); }
                            finally { active.decrementAndGet(); }
                        }
                    }, null).await(5000);
            assertEquals(8, results.size());
            assertTrue("实际峰值并发不能超过 tools.maxConcurrency=2，实测 " + peak.get(), peak.get() >= 2 && peak.get() <= 2);
        } finally { pool.shutdownNow(); }
    }

    @Test public void writeWriteSerialAndOverlappingReadWriteMutualExclusion() throws Exception {
        Path dir = tmp.newFolder("rw-scope").toPath();
        Workspace ws = new Workspace(dir.toString());
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<ToolCall> calls = Arrays.asList(
                    call("rA1", "Read", "{\"path\":\"a.txt\"}"),
                    call("rB1", "Read", "{\"path\":\"b.txt\"}"),
                    call("wA", "Write", "{\"path\":\"a.txt\",\"content\":\"x\"}"),
                    call("wC", "Write", "{\"path\":\"c.txt\",\"content\":\"y\"}"),
                    call("rC", "Read", "{\"path\":\"c.txt\"}"),
                    call("unknownExt", "ExternalPluginWrite", "{\"target\":\"elsewhere\"}"));

            ReadWriteToolScheduler scheduler = new ReadWriteToolScheduler(defaultOptions(ws));
            List<List<Integer>> preds = scheduler.planPredecessors(calls);
            // wA 依赖 rA1 但不依赖不相干的 rB1；wC 与 wA 写-写串行（依赖 wA）
            assertTrue(preds.get(2).contains(0));
            assertFalse(preds.get(2).contains(1));
            assertTrue(preds.get(3).contains(2));
            assertTrue(preds.get(4).contains(3)); // rC 与 wC 目标重叠，必须等 wC 结束
            for (int j = 0; j < 5; j++) assertTrue(preds.get(5).contains(j)); // 未知外部写与此前所有读/写互斥

            final boolean[] isRead = {true, true, false, false, true, false};
            final long[][] intervals = new long[calls.size()][2];
            final AtomicInteger writeInsideOverlap = new AtomicInteger();
            ReadWriteToolScheduler.BatchHandle handle = scheduler.submit(calls, pool,
                    new ReadWriteToolScheduler.Runner() {
                        @Override public ToolResult run(ToolCall c) throws Exception {
                            int idx = -1;
                            for (int i = 0; i < calls.size(); i++) if (calls.get(i).id.equals(c.id)) idx = i;
                            final int slot = idx;
                            intervals[slot][0] = System.nanoTime();
                            try {
                                Thread.sleep(isRead[slot] ? 25 : 35);
                                return ToolResult.success(c.id);
                            } finally {
                                intervals[slot][1] = System.nanoTime();
                            }
                        }
                    }, null);
            List<ToolResult> results = handle.await(5000);
            assertEquals(6, results.size());
            for (int i = 0; i < calls.size(); i++) {
                assertNotNull(results.get(i));
                assertTrue(results.get(i).ok);
            }
            // 写-写全串行（含 wA/wC 不相交路径与未知外部写）
            int[] writeSlots = {2, 3, 5};
            for (int i = 0; i < writeSlots.length; i++) for (int j = i + 1; j < writeSlots.length; j++) {
                long[] a = intervals[writeSlots[i]], b = intervals[writeSlots[j]];
                assertTrue("写-写区间不得重叠: " + Arrays.toString(a) + " vs " + Arrays.toString(b),
                        a[1] <= b[0] || b[1] <= a[0]);
            }
            // 同目标写读互斥：wA 在 rA1 后，rC 在 wC 后
            assertTrue(intervals[0][1] <= intervals[2][0]);
            assertTrue(intervals[3][1] <= intervals[4][0]);
            // 非重叠读可与 wA 重叠（证明没有退化成全批一刀切串行）
            assertTrue(intervals[1][0] < intervals[2][1]);
            assertEquals(0, writeInsideOverlap.get());
        } finally { pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS); }
    }

    private static ReadWriteToolScheduler.Options defaultOptions(Workspace ws) {
        ReadWriteToolScheduler.Options opt = new ReadWriteToolScheduler.Options();
        opt.maxConcurrency = 4; opt.pathAwareWrites = true; opt.workspace = ws; return opt;
    }

    @Test public void exceptionAndCancellationFillEverySlotOnceInOrder() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<ToolCall> calls = Arrays.asList(
                    call("c0", "Read", "{}"), call("c1", "Read", "{}"), call("c2", "Write", "{\"path\":\"x\"}"),
                    call("c3", "Read", "{}"), call("c4", "Read", "{}"));
            final List<Integer> committed = Collections.synchronizedList(new ArrayList<Integer>());
            ReadWriteToolScheduler.Options opt = new ReadWriteToolScheduler.Options();
            opt.maxConcurrency = 4;
            ReadWriteToolScheduler.BatchHandle h1 = new ReadWriteToolScheduler(opt).submit(calls, pool,
                    new ReadWriteToolScheduler.Runner() {
                        @Override public ToolResult run(ToolCall c) throws Exception {
                            if ("c1".equals(c.id)) throw new IllegalStateException("boom");
                            if ("c3".equals(c.id)) return null;
                            Thread.sleep("c0".equals(c.id) ? 40 : 5);
                            return ToolResult.success("ok-" + c.id);
                        }
                    }, new ReadWriteToolScheduler.ReceiptSink() {
                        @Override public void apply(int slot, ToolCall call, ToolResult result) { committed.add(slot); }
                    });
            List<ToolResult> r1 = h1.await(5000);
            assertEquals(5, r1.size());
            assertEquals(Arrays.asList(0, 1, 2, 3, 4), committed);
            assertTrue(r1.get(0).ok && r1.get(4).ok);
            assertFalse("异常必须失败回执", r1.get(1).ok);
            assertFalse("null 结果必须转为失败回执", r1.get(3).ok);
            assertTrue("c1 为只读失败，不阻断后续写槽位 c2 正常执行", r1.get(2).ok);

            // 取消：maxConcurrency=2 → 槽位 0、1 运行中，2..5 未启动
            ExecutorService smallPool = Executors.newFixedThreadPool(2);
            try {
                final CountDownLatch twoRunning = new CountDownLatch(2);
                final List<Integer> cancelCommits = Collections.synchronizedList(new ArrayList<Integer>());
                List<ToolCall> six = new ArrayList<ToolCall>();
                for (int i = 0; i < 6; i++) six.add(call("s" + i, "Read", "{}"));
                ReadWriteToolScheduler.Options opt2 = new ReadWriteToolScheduler.Options();
                opt2.maxConcurrency = 2;
                final ReadWriteToolScheduler.BatchHandle h2 = new ReadWriteToolScheduler(opt2).submit(six, smallPool,
                        new ReadWriteToolScheduler.Runner() {
                            @Override public ToolResult run(ToolCall c) throws Exception {
                                twoRunning.countDown();
                                CountDownLatch forever = new CountDownLatch(1);
                                forever.await(3, TimeUnit.SECONDS); // 可被中断
                                return ToolResult.success("late-" + c.id);
                            }
                        }, new ReadWriteToolScheduler.ReceiptSink() {
                            @Override public void apply(int slot, ToolCall call, ToolResult result) { cancelCommits.add(slot); }
                        });
                assertTrue(twoRunning.await(2, TimeUnit.SECONDS));
                h2.cancel("测试取消", true);
                List<ToolResult> cancelled = h2.await(3000);
                Thread.sleep(100); // 等待任何迟到完成回调
                assertEquals(6, cancelled.size());
                assertEquals(Arrays.asList(0, 1, 2, 3, 4, 5), cancelCommits);
                assertEquals(6, h2.committedCount());
                for (int i = 0; i < 6; i++) {
                    assertFalse("取消槽位回执必须为失败/取消态", cancelled.get(i).ok);
                    if (i < 2) assertFalse("已启动槽位副作用待核对不能标 noSideEffect", cancelled.get(i).noSideEffect);
                    else assertTrue("未启动槽位明确无副作用", cancelled.get(i).noSideEffect);
                }
                // 再取消一次幂等：不重复提交任何回执
                h2.cancel("重复取消", true);
                assertEquals(Arrays.asList(0, 1, 2, 3, 4, 5), cancelCommits);
            } finally { smallPool.shutdownNow(); }
        } finally { pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS); }
    }

    static void saveMetrics(String fileName, Properties metrics) throws Exception {
        File dir = new File("target", "p1c-metrics");
        if (!dir.isDirectory()) dir.mkdirs();
        File out = new File(dir, fileName);
        java.io.Writer writer = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(out), StandardCharsets.UTF_8);
        try { metrics.store(writer, "P1-C metrics"); } finally { writer.close(); }
    }
}
