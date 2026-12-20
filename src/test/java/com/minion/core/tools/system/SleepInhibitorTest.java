package com.minion.core.tools.system;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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
}
