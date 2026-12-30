package com.minion.core.llm;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 2.4.46 组合 1：模型切换账本（有界、线程安全、只做记录） */
public class HandoffLedgerTest {
    private static HandoffLedger.Entry add(HandoffLedger ledger, String from, String to) {
        return ledger.record(from, to, HandoffLedger.REASON_QUOTA, 429, "task-1", "running", 3, 1);
    }

    @Test public void entriesAreAppendedInOrderWithTheirFacts() {
        HandoffLedger ledger = new HandoffLedger();
        assertTrue("新账本是空的", ledger.snapshot().entries().isEmpty());
        assertEquals(0, ledger.snapshot().total());

        HandoffLedger.Entry first = add(ledger, "main-model", "backup-model");
        HandoffLedger.Entry routing = ledger.record("backup-model", "third-model", HandoffLedger.REASON_ROUTING,
                0, "task-1", "completed", 0, 0);

        HandoffLedger.Snapshot snapshot = ledger.snapshot();
        assertEquals(2, snapshot.total());
        assertEquals(2, snapshot.entries().size());
        assertEquals(1, first.index);
        assertEquals(2, snapshot.entries().get(1).index);
        assertSame(first, snapshot.entries().get(0));
        assertEquals("main-model", first.fromModel);
        assertEquals("backup-model", first.toModel);
        assertEquals("quota", first.reason);
        assertEquals(429, first.httpCode);
        assertEquals("task-1", first.rootTaskId);
        assertEquals("running", first.taskStatus);
        assertEquals(3, first.childTasks);
        assertEquals(1, first.childDone);
        assertTrue(first.time > 0);
        assertEquals("routing", routing.reason);
        assertEquals("completed", routing.taskStatus);
        assertEquals(0, routing.childTasks);
    }

    @Test public void snapshotsAreImmutableCopiesThatDoNotChangeLater() {
        HandoffLedger ledger = new HandoffLedger();
        add(ledger, "a", "b");
        HandoffLedger.Snapshot before = ledger.snapshot();
        add(ledger, "b", "c");
        add(ledger, "c", "d");
        assertEquals("旧快照不受之后的追加影响", 1, before.entries().size());
        assertEquals(1, before.total());
        assertEquals(3, ledger.snapshot().total());
        try {
            before.entries().clear();
            fail("快照的条目列表不可修改");
        } catch (UnsupportedOperationException expected) { }
        assertEquals("改不动快照也改不动账本", 3, ledger.snapshot().entries().size());
        List<HandoffLedger.Entry> copy = new ArrayList<HandoffLedger.Entry>(ledger.snapshot().entries());
        assertEquals("b", copy.get(1).fromModel);
    }

    @Test public void onlyTheHundredNewestEntriesAreKeptButTheTotalKeepsCounting() {
        HandoffLedger ledger = new HandoffLedger();
        for (int i = 0; i < 100; i++) add(ledger, "m" + i, "m" + (i + 1));
        assertEquals(100, ledger.snapshot().entries().size());

        for (int i = 100; i < 250; i++) add(ledger, "m" + i, "m" + (i + 1));

        HandoffLedger.Snapshot snapshot = ledger.snapshot();
        assertEquals("条目数封顶 100", HandoffLedger.CAPACITY, snapshot.entries().size());
        assertEquals("总次数不清零", 250, snapshot.total());
        assertEquals("淘汰的是最旧的", 151, snapshot.entries().get(0).index);
        assertEquals("m150", snapshot.entries().get(0).fromModel);
        assertEquals("最新的一条还在", 250, snapshot.entries().get(99).index);
        assertEquals("m249", snapshot.entries().get(99).fromModel);
        assertEquals("m250", snapshot.entries().get(99).toModel);
    }

    @Test public void theSummaryIsChineseAndShowsFromToAndReason() {
        HandoffLedger empty = new HandoffLedger();
        assertTrue(empty.renderSummary().contains("无"));
        assertFalse(empty.renderSummary().contains("null"));

        HandoffLedger ledger = new HandoffLedger();
        add(ledger, "main-model", "backup-model");
        ledger.record("backup-model", "third-model", HandoffLedger.REASON_ROUTING, 0, null, null, 0, 0);
        ledger.record("third-model", "fourth-model", "custom", 503, "task-2", "completed", 2, 2);
        String summary = ledger.renderSummary();

        assertTrue(summary, summary.contains("共 3 次"));
        assertTrue(summary, summary.contains("main-model → backup-model"));
        assertTrue(summary, summary.contains("backup-model → third-model"));
        assertTrue("额度不足的切换写明原因", summary.contains("原因=额度不足"));
        assertTrue("路由的切换写明原因", summary.contains("原因=任务路由"));
        assertTrue("不认识的原因照实写出", summary.contains("原因=custom"));
        assertTrue(summary, summary.contains("HTTP=429"));
        assertTrue(summary, summary.contains("任务状态=running"));
        assertTrue(summary, summary.contains("子任务完成=1/3"));
        assertTrue(summary, summary.contains("子任务完成=2/2"));
        assertTrue("没有任务时如实标注", summary.contains("任务状态=无任务"));
        assertTrue("没有子任务时如实标注", summary.contains("子任务完成=0/0（当时没有子任务）"));
        assertTrue(summary, summary.contains("#1 ") && summary.contains("#3 "));
        assertFalse("没有任务不写成 null", summary.contains("null"));
    }

    @Test public void concurrentAppendsAreSafe() throws Exception {
        final HandoffLedger ledger = new HandoffLedger();
        final int threads = 8, perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<Future<?>>();
        try {
            for (int t = 0; t < threads; t++) {
                final String name = "t" + t;
                futures.add(pool.submit(new Runnable() {
                    @Override public void run() {
                        try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                        for (int i = 0; i < perThread; i++) add(ledger, name, name + "-" + i);
                    }
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        HandoffLedger.Snapshot snapshot = ledger.snapshot();
        assertEquals("一次都不丢", threads * perThread, snapshot.total());
        assertEquals(HandoffLedger.CAPACITY, snapshot.entries().size());
        assertEquals("淘汰的是最旧的 1500 条", 1501, snapshot.entries().get(0).index);
        int previous = snapshot.entries().get(0).index - 1;
        for (HandoffLedger.Entry entry : snapshot.entries()) {
            assertEquals("序号连续、不重复", previous + 1, entry.index);
            previous = entry.index;
        }
        assertEquals(threads * perThread, previous);
    }
}
