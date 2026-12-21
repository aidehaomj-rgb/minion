package com.minion.core.tools.system;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** M4-B：长任务防休眠（Win7 ES_CONTINUOUS|ES_SYSTEM_REQUIRED）；全部用注入 NativePeer，零真实原生调用。 */
public class SleepInhibitorTest {
    private static final class Peer implements SleepInhibitor.NativePeer {
        final List<Long> calls = new ArrayList<Long>();
        Boolean result = Boolean.TRUE;
        boolean explode;
        @Override public boolean setThreadExecutionState(long flags) {
            calls.add(flags);
            if (explode) throw new IllegalStateException("simulated native failure");
            return result;
        }
    }

    @Test public void flagsMatchWin7CompatibleContinuousSystemRequired() {
        assertEquals(0x80000000L, SleepInhibitor.ES_CONTINUOUS);
        assertEquals(0x00000001L, SleepInhibitor.ES_SYSTEM_REQUIRED);
        assertEquals(0x80000001L, SleepInhibitor.ACQUIRE_FLAGS);
        assertEquals(0x80000000L, SleepInhibitor.RELEASE_FLAGS);
    }

    @Test public void nestedAcquireReleaseOnlyCallsNativeAtZeroBoundaries() {
        Peer peer = new Peer();
        SleepInhibitor inhibitor = new SleepInhibitor(peer);
        inhibitor.acquire();
        inhibitor.acquire();
        inhibitor.acquire();
        assertEquals(3, inhibitor.activeCount());
        assertEquals(Arrays.asList(0x80000001L), peer.calls);
        inhibitor.release();
        inhibitor.release();
        assertEquals(1, inhibitor.activeCount());
        assertEquals(Arrays.asList(0x80000001L), peer.calls);
        inhibitor.release();
        assertEquals(0, inhibitor.activeCount());
        assertEquals(Arrays.asList(0x80000001L, 0x80000000L), peer.calls);
        inhibitor.release();   // 幂等：多余 release 不碰原生
        assertEquals(2, peer.calls.size());
    }

    @Test public void leaseReleaseIsIdempotentAndAlwaysReleasesOnException() {
        Peer peer = new Peer();
        SleepInhibitor inhibitor = new SleepInhibitor(peer);
        SleepInhibitor.Lease lease = inhibitor.lease();
        assertEquals(1, inhibitor.activeCount());
        lease.close();
        lease.close();
        assertEquals(0, inhibitor.activeCount());
        assertEquals(Arrays.asList(0x80000001L, 0x80000000L), peer.calls);

        final SleepInhibitor second = new SleepInhibitor(peer);
        try {
            SleepInhibitor.Lease inner = second.lease();
            try { throw new IllegalStateException("boom"); }
            finally { inner.close(); }
        } catch (IllegalStateException expected) { }
        assertEquals("异常路径也必须归零恢复", 0, second.activeCount());
        assertEquals(4, peer.calls.size());
    }

    @Test public void releaseWithoutAcquireIsNoOp() {
        Peer peer = new Peer();
        SleepInhibitor inhibitor = new SleepInhibitor(peer);
        inhibitor.release();
        inhibitor.releaseAll();
        assertTrue(peer.calls.isEmpty());
        assertEquals(0, inhibitor.activeCount());
        assertTrue(inhibitor.toString().length() > 0);
    }

    @Test public void nativeFailureOrExceptionDegradesToPermanentNoOp() {
        Peer failing = new Peer();
        failing.result = Boolean.FALSE;
        SleepInhibitor inhibitor = new SleepInhibitor(failing);
        inhibitor.acquire();
        assertEquals(0, inhibitor.activeCount());
        assertTrue("第一次失败后就自动降级", inhibitor.unavailable());
        assertEquals(1, failing.calls.size());
        inhibitor.acquire();
        inhibitor.release();
        inhibitor.releaseAll();
        assertEquals("降级后不再尝试原生调用", 1, failing.calls.size());

        Peer throwing = new Peer();
        throwing.explode = true;
        SleepInhibitor safe = new SleepInhibitor(throwing);
        safe.acquire();   // 不向业务抛异常
        assertEquals(0, safe.activeCount());
        assertTrue(safe.unavailable());
        assertEquals(1, throwing.calls.size());
    }

    @Test public void releaseAllResetsNestedHoldersAndCallsReleaseOnce() {
        Peer peer = new Peer();
        SleepInhibitor inhibitor = new SleepInhibitor(peer);
        inhibitor.acquire();
        inhibitor.acquire();
        inhibitor.releaseAll();
        assertEquals(0, inhibitor.activeCount());
        assertEquals(Arrays.asList(0x80000001L, 0x80000000L), peer.calls);
        inhibitor.releaseAll();
        inhibitor.release();
        assertEquals(2, peer.calls.size());
    }

    @Test public void sharedInstanceIsDisabledForNativeCallsInUnitTests() {
        // surefire 设置 minion.sleepInhibitor.disabled=true：共享实例可计数但不调用真实 SetThreadExecutionState
        SleepInhibitor shared = SleepInhibitor.shared();
        int before = shared.activeCount();
        shared.acquire();
        assertEquals(before + 1, shared.activeCount());
        shared.release();
        assertEquals(before, shared.activeCount());
        assertFalse(shared.unavailable());
    }

    @Test public void concurrentTasksAndReleaseAllUseOneDedicatedDaemonThreadWithoutEarlyLoss() throws Exception {
        final List<Long> calls = Collections.synchronizedList(new ArrayList<Long>());
        final Set<Long> threads = Collections.synchronizedSet(new HashSet<Long>());
        final Set<String> names = Collections.synchronizedSet(new HashSet<String>());
        final AtomicBoolean allDaemon = new AtomicBoolean(true);
        SleepInhibitor.NativePeer peer = new SleepInhibitor.NativePeer() {
            @Override public boolean setThreadExecutionState(long flags) {
                calls.add(flags);
                Thread t = Thread.currentThread();
                threads.add(t.getId());
                names.add(t.getName());
                if (!t.isDaemon()) allDaemon.set(false);
                return true;
            }
        };
        final SleepInhibitor inhibitor = new SleepInhibitor(peer);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        final CountDownLatch aAcquired = new CountDownLatch(1);
        final CountDownLatch bAcquired = new CountDownLatch(1);
        final CountDownLatch aReleased = new CountDownLatch(1);
        try {
            Future<Void> a = pool.submit(new Callable<Void>() {
                @Override public Void call() throws Exception {
                    inhibitor.acquire();
                    aAcquired.countDown();
                    assertTrue(bAcquired.await(5, TimeUnit.SECONDS));
                    inhibitor.release();
                    aReleased.countDown();
                    return null;
                }
            });
            Future<Void> b = pool.submit(new Callable<Void>() {
                @Override public Void call() throws Exception {
                    assertTrue(aAcquired.await(5, TimeUnit.SECONDS));
                    inhibitor.acquire();
                    bAcquired.countDown();
                    assertTrue(aReleased.await(5, TimeUnit.SECONDS));
                    // A 释放后 B 仍在执行：原生防休眠必须仍然有效，不能提前失防
                    assertEquals(1, inhibitor.activeCount());
                    inhibitor.release();
                    return null;
                }
            });
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
            assertEquals(0, inhibitor.activeCount());
            assertEquals(Arrays.asList(0x80000001L, 0x80000000L), calls);
            assertEquals("所有原生调用落在同一条专用线程", 1, threads.size());
            assertEquals(Collections.singleton(SleepInhibitor.THREAD_NAME), names);
            assertTrue("专用线程必须是守护线程", allDaemon.get());

            // releaseAll 从其它线程调用也必须落到同一条原生线程并成功归零
            calls.clear();
            threads.clear();
            final SleepInhibitor second = new SleepInhibitor(peer);
            second.acquire();
            second.acquire();
            pool.submit(new Callable<Void>() {
                @Override public Void call() {
                    second.releaseAll();
                    return null;
                }
            }).get(10, TimeUnit.SECONDS);
            assertEquals(0, second.activeCount());
            assertEquals(Arrays.asList(0x80000001L, 0x80000000L), calls);
            assertEquals(1, threads.size());
            second.release();
            second.releaseAll();
            assertEquals("releaseAll 后重复 release 不再调原生", 2, calls.size());
        } finally {
            pool.shutdownNow();
            inhibitor.releaseAll();
        }
    }
}
