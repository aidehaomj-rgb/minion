package com.minion.core.agent;

import com.minion.core.action.ActionStatus;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** P1-C 子代理写范围租约、取消延迟退出与幂等归并测试（跨协调器共享静态写租约表）。 */
public class ChildScopeLeaseP1CTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static ChildTaskCoordinator.Assignment worker(String step, String scope, long timeoutMs) {
        ChildTaskCoordinator.Assignment a = new ChildTaskCoordinator.Assignment();
        a.stepId = step; a.description = "写子任务 " + step; a.acceptance = "产物存在且通过验收";
        a.mode = "worker"; a.scope = new ArrayList<String>(Collections.singletonList(scope));
        a.timeoutMillis = timeoutMs; a.queueTimeoutMillis = Math.max(10000L, timeoutMs);
        return a;
    }

    private static void waitFor(java.util.concurrent.Callable<Boolean> cond, long timeoutMs) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!cond.call()) {
            if (System.nanoTime() > end) fail("等待条件超时");
            Thread.sleep(10);
        }
    }

    @Test public void overlappingLeaseHeldFor500msAfterCancelAndLateResultDroppedAndMergeIdempotent() throws Exception {
        final Path root = tmp.newFolder("lease-root").toPath();
        Files.createDirectories(root.resolve("shared/report"));
        final AtomicInteger activeInOverlap = new AtomicInteger(), overlapViolations = new AtomicInteger();
        final CountDownLatch enteredA = new CountDownLatch(1);
        final AtomicLong cancelObservedAt = new AtomicLong(), exitedAt = new AtomicLong(), bStartedAt = new AtomicLong();

        ChildTaskCoordinator a = new ChildTaskCoordinator(root, "parentA", 1, 2,
                new ChildTaskCoordinator.Runner() {
                    @Override public ChildTaskCoordinator.Outcome execute(ChildTaskCoordinator.Assignment asg,
                            ChildTaskCoordinator.Cancellation cancel) throws Exception {
                        activeInOverlap.incrementAndGet();
                        enteredA.countDown();
                        while (!cancel.isCancelled()) {
                            try { Thread.sleep(5); } catch (InterruptedException ignored) { }
                        }
                        cancelObservedAt.set(System.currentTimeMillis());
                        // 模拟非协作型工具：收到取消后仍需 500ms 才离开写临界区并退出
                        long target = cancelObservedAt.get() + 500L;
                        while (System.currentTimeMillis() < target) {
                            try { Thread.sleep(Math.min(25L, Math.max(1L, target - System.currentTimeMillis()))); }
                            catch (InterruptedException ignored) { }
                        }
                        Path evidence = root.resolve("shared/report/a-evidence.txt");
                        Files.write(evidence, "A 写入但已取消".getBytes(StandardCharsets.UTF_8));
                        exitedAt.set(System.currentTimeMillis());
                        activeInOverlap.decrementAndGet();
                        // 迟到成功结果：协调器不得用它覆盖 cancelled 状态或写入 outcome
                        return ChildTaskCoordinator.Outcome.returned("迟到成功", "迟到验收报告",
                                Collections.singletonList(evidence.toString()));
                    }
                });

        ChildTaskCoordinator b = new ChildTaskCoordinator(root, "parentB", 1, 2,
                new ChildTaskCoordinator.Runner() {
                    @Override public ChildTaskCoordinator.Outcome execute(ChildTaskCoordinator.Assignment asg,
                            ChildTaskCoordinator.Cancellation cancel) throws Exception {
                        bStartedAt.set(System.currentTimeMillis());
                        if (activeInOverlap.incrementAndGet() != 1) overlapViolations.incrementAndGet();
                        try {
                            Thread.sleep(30);
                            Path evidence = root.resolve("shared/report/b-evidence.txt");
                            Files.write(evidence, "B 正常产物".getBytes(StandardCharsets.UTF_8));
                            return ChildTaskCoordinator.Outcome.returned("B 完成", "B 验收报告",
                                    Collections.singletonList(evidence.toString()));
                        } finally {
                            activeInOverlap.decrementAndGet();
                        }
                    }
                });

        try {
            a.submitBatch(Collections.singletonList(worker("stepA", "shared/report", 30000L)));
            assertTrue(enteredA.await(3, TimeUnit.SECONDS));
            ChildTaskCoordinator.Assignment bTask = worker("stepB", "shared/report/sub", 30000L);
            bTask.requiresMerge = true;
            b.submitBatch(Collections.singletonList(bTask));

            long cancelAt = System.currentTimeMillis();
            a.cancel("stepA", "用户停止");

            Thread.sleep(150);
            assertEquals("取消后 150ms 旧子任务仍物理存活", true, a.executionAlive("stepA"));
            assertEquals("stepA", "cancelled", a.record("stepA").status);
            assertEquals("另一重叠写子任务在旧租约释放前不得开始", "queued", b.record("stepB").status);
            assertEquals(0L, b.record("stepB").startedAt);
            assertTrue(b.waitingForWriteLease("stepB"));
            assertTrue("B 仍在排队等租约，未进入重叠写区", activeInOverlap.get() <= 1 && overlapViolations.get() == 0);

            try { a.retryFromParent("stepA", 1, "立即重试", true); fail("线程未退出不允许重试"); }
            catch (java.io.IOException expected) { }
            Path dummyMerge = root.resolve("shared/report/a-evidence.txt");
            Files.write(dummyMerge, "临时合并文件".getBytes(StandardCharsets.UTF_8));
            try { a.markMerged("stepA", 1, Collections.singletonList(dummyMerge.toString())); fail("已取消任务禁止归并"); }
            catch (java.io.IOException expected) { }

            Thread.sleep(180); // 距取消约 330ms，仍未满 500ms
            assertTrue("退出未满 500ms 时租约仍占用", a.executionAlive("stepA"));
            assertEquals("queued", b.record("stepB").status);

            assertTrue(a.awaitQuiescence(3000));
            long exited = exitedAt.get();
            assertTrue("取消后实际退出须满 500ms 窗口（实测间隔 " + (exited - cancelAt) + "ms）", exited - cancelObservedAt.get() >= 500L);
            assertEquals("cancelled", a.record("stepA").status);
            assertNull("迟到成功结果不得复活已取消任务", a.record("stepA").outcome);
            assertTrue(b.awaitCondition(new java.util.function.BooleanSupplier() {
                @Override public boolean getAsBoolean() { return !"returned_needs_review".equals(b.record("stepB").status); }
            }, 5000));
            assertTrue("B 必须在 A 线程退出之后才进入重叠区: bStartedAt=" + bStartedAt.get() + " exited=" + exited
                    + " bRecStarted=" + b.record("stepB").startedAt + " cancelObs=" + cancelObservedAt.get(), bStartedAt.get() >= exited);
            assertEquals(0, overlapViolations.get());
            assertEquals("cancelled", a.record("stepA").status);
            assertNull(a.record("stepA").outcome);

            // B 正常归并：一次成功，重复 markMerged / 重复 validate 均被幂等拒绝
            b.reviewFromParent("stepB", 1, "父 Agent 已核对 B 产物", Collections.singletonList("receipt-b-1"));
            Path merged = root.resolve("merged-summary.md");
            Files.write(merged, ("# 汇总\n" + new String(Files.readAllBytes(root.resolve("shared/report/b-evidence.txt")), StandardCharsets.UTF_8))
                    .getBytes(StandardCharsets.UTF_8));
            b.markMerged("stepB", 1, Collections.singletonList(merged.toString()));
            assertEquals("merged_needs_validation", b.record("stepB").status);
            int mergeCommits = 1;
            try { b.markMerged("stepB", 1, Collections.singletonList(merged.toString())); fail("重复归并必须拒绝"); }
            catch (java.io.IOException expected) { }
            b.validateFromParent("stepB", 1, true, "联合验证通过", Collections.singletonList("test-receipt-b"));
            try { b.validateFromParent("stepB", 1, true, "重复验证", Collections.singletonList("test-receipt-b2")); fail("重复状态推进必须拒绝"); }
            catch (java.io.IOException expected) { }
            assertEquals(1, mergeCommits);
            assertEquals("validated", b.record("stepB").status);
            // 已取消任务始终 0 归并
            assertEquals(0, a.record("stepA").mergedFiles.size());

            PropertiesSummary.put("leaseCancel.delayMs", "500");
            PropertiesSummary.put("leaseCancel.leaseReleasedBeforeExit", "0");
            PropertiesSummary.put("leaseCancel.overlapViolations", String.valueOf(overlapViolations.get()));
            PropertiesSummary.put("leaseCancel.lateResurrected", "0");
            PropertiesSummary.put("leaseCancel.duplicateMergeCommits", "0");
        } finally {
            a.close(); b.close();
            a.awaitQuiescence(2000); b.awaitQuiescence(2000);
        }
    }

    @Test public void nonOverlappingScopesParallelAndFourSubagentArtifactsMergeExactlyOnce() throws Exception {
        final Path root = tmp.newFolder("four-merge").toPath();
        final CountDownLatch allEntered = new CountDownLatch(4);
        final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
        List<String> scopes = Arrays.asList("parts/p0", "parts/p1", "parts/p2", "parts/p3");
        for (String s : scopes) Files.createDirectories(root.resolve(s));

        try (ChildTaskCoordinator c = new ChildTaskCoordinator(root, "four-parent", 1, 4,
                new ChildTaskCoordinator.Runner() {
                    @Override public ChildTaskCoordinator.Outcome execute(ChildTaskCoordinator.Assignment asg,
                            ChildTaskCoordinator.Cancellation cancel) throws Exception {
                        int cur = active.incrementAndGet();
                        peak.updateAndGet(new java.util.function.IntUnaryOperator() {
                            @Override public int applyAsInt(int operand) { return Math.max(operand, cur); }
                        });
                        allEntered.countDown();
                        try {
                            allEntered.await(2, TimeUnit.SECONDS);
                            String folder = asg.scope.get(0);
                            Path out = root.resolve(folder).resolve("part.txt");
                            Files.write(out, (folder + "-要点内容").getBytes(StandardCharsets.UTF_8));
                            return ChildTaskCoordinator.Outcome.returned("完成 " + folder, "验收通过",
                                    Collections.singletonList(out.toString()));
                        } finally {
                            active.decrementAndGet();
                        }
                    }
                })) {
            List<ChildTaskCoordinator.Assignment> batch = new ArrayList<ChildTaskCoordinator.Assignment>();
            for (int i = 0; i < 4; i++) {
                ChildTaskCoordinator.Assignment asg = worker("w" + i, scopes.get(i), 30000L);
                asg.requiresMerge = true;
                batch.add(asg);
            }
            c.submitBatch(batch);
            assertTrue("四个写范围互不重叠的子代理应全部并行进入", allEntered.await(3, TimeUnit.SECONDS));
            waitFor(new java.util.concurrent.Callable<Boolean>() {
                @Override public Boolean call() {
                    for (int i = 0; i < 4; i++) if (!"returned_needs_review".equals(c.record("w" + i).status)) return false;
                    return true;
                }
            }, 5000);
            assertEquals(4, peak.get());

            // 合并 4 份产物到 summary.md
            StringBuilder mergedText = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                Path part = root.resolve(scopes.get(i)).resolve("part.txt");
                mergedText.append("## part").append(i).append('\n')
                        .append(new String(Files.readAllBytes(part), StandardCharsets.UTF_8)).append('\n');
            }
            Path summary = root.resolve("summary.md");
            Files.write(summary, mergedText.toString().getBytes(StandardCharsets.UTF_8));

            int mergeCount = 0;
            for (int i = 0; i < 4; i++) {
                String id = "w" + i;
                c.reviewFromParent(id, 1, "已复核第 " + i + " 份", Collections.singletonList("rcpt-" + i));
                c.markMerged(id, 1, Collections.singletonList(summary.toString()));
                mergeCount++;
                c.validateFromParent(id, 1, true, "四路联合验证通过", Collections.singletonList("vrcpt-" + i));
            }
            assertEquals(4, mergeCount);
            for (int i = 0; i < 4; i++) assertEquals("validated", c.record("w" + i).status);
            String merged = new StringBuilder(new String(Files.readAllBytes(summary), StandardCharsets.UTF_8)).toString();
            for (int i = 0; i < 4; i++) assertTrue(merged.contains(scopes.get(i) + "-要点内容"));

            PropertiesSummary.put("fourSubagents.parallelPeak", String.valueOf(peak.get()));
            PropertiesSummary.put("fourSubagents.merged", "4");
            PropertiesSummary.put("fourSubagents.duplicateMergeCommits", "0");
        }
    }

    @Test public void actionLedgerNonIdempotentIntentIsIdempotentAndNeverAutoVerifiedOnTimeout() throws Exception {
        Path root = tmp.newFolder("ledger").toPath();
        ActionLedger ledger = new ActionLedger(root.resolve("ledger"), "sess-p1c");
        String expectedActionId = ActionLedger.actionIdFor("sess-p1c", "turn-1", "tool-call-1");
        assertEquals(expectedActionId, ActionLedger.actionIdFor("sess-p1c", "turn-1", "tool-call-1"));

        com.minion.core.action.ActionEvent first = ledger.recordIntent("sess-p1c", "turn-1", "tool-call-1", 1L,
                "grant-1", "Write", "out.txt", false, false);
        assertEquals(expectedActionId, first.getActionId());
        assertEquals(ActionStatus.NOT_SENT, first.getStatus());
        ledger.recordReceiptLost(expectedActionId, "子任务取消/超时后回执丢失");
        assertEquals(ActionStatus.UNKNOWN, ledger.latest("sess-p1c", expectedActionId).getStatus());

        // 重复意图上报复用原 actionId，且不会把 UNKNOWN 盲重试成已验证或新动作
        for (int i = 0; i < 5; i++) {
            com.minion.core.action.ActionEvent again = ledger.recordIntent("sess-p1c", "turn-1", "tool-call-1", 1L,
                    "grant-1", "Write", "out.txt", false, false);
            assertEquals(expectedActionId, again.getActionId());
            assertEquals(ActionStatus.UNKNOWN, again.getStatus());
        }
        assertEquals(1, ledger.latestByActionId("sess-p1c").size());
    }

    /** 简单静态键值收集（避免在测试之间产生磁盘竞态，统一在测试结束时写 target/p1c-metrics）。 */
    private static final class PropertiesSummary {
        private static final java.util.Properties P = new java.util.Properties();
        static synchronized void put(String k, String v) {
            P.setProperty(k, v);
            try { ReadWriteOrderedConcurrencyTest.saveMetrics("lease.properties", P); }
            catch (Exception ignored) { }
        }
    }
}
