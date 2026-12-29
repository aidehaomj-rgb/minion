package com.minion.core.tools.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 页签租约表本身的严格隔离不变量（纯内存，不连浏览器、不弹窗口）：同一页签同一时刻只有一个持有者、名额在任何并发交错下都不超、
 * 空白会话号永远拿不到租约、换页签 / 释放 / 清理之后两张索引（页签→持有者、持有者→页签）仍然互为反函数。
 */
public class TabLeaseRegistryStrictTest {

    private static String[] owners(int n) {
        String[] names = new String[n];
        for (int i = 0; i < n; i++) names[i] = "sess-" + i;
        return names;
    }

    /** 静止状态下两张索引必须互为反函数：一个页签一张租约、一个对话一张租约 */
    private static void assertConsistent(TabLeaseRegistry leases, String... knownOwners) {
        Set<String> targets = new HashSet<String>(), holders = new HashSet<String>();
        for (TabLeaseRegistry.Lease lease : leases.snapshot()) {
            assertTrue("一个页签只有一张租约：" + lease.targetId, targets.add(lease.targetId));
            assertTrue("一个对话只有一张租约：" + lease.ownerKey, holders.add(lease.ownerKey));
            assertEquals("持有者→页签 对得上", lease.targetId, leases.targetOf(lease.ownerKey));
            assertEquals("页签→持有者 对得上", lease.ownerKey, leases.ownerOf(lease.targetId));
        }
        for (String owner : knownOwners) {
            String target = leases.targetOf(owner);
            if (target == null) continue;
            assertTrue("持有者索引里多出来的对话：" + owner, holders.contains(owner));
            assertEquals(owner, leases.ownerOf(target));
        }
        assertEquals("两张索引一样长", holders.size(), leases.size());
    }

    @Test public void concurrentClaimsOnOneTargetLeaveExactlyOneOwner() throws Exception {
        for (int round = 0; round < 200; round++) {
            final TabLeaseRegistry leases = new TabLeaseRegistry();
            final String[] names = owners(8);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicInteger winners = new AtomicInteger();
            List<Thread> threads = new ArrayList<Thread>();
            for (final String owner : names) {
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                        if (leases.bindWithinLimit(owner, "T-shared", names.length)) winners.incrementAndGet();
                    }
                });
                threads.add(t);
                t.start();
            }
            start.countDown();
            for (Thread t : threads) t.join(20000);
            assertEquals("一轮里只能有一个对话认领到同一个页签", 1, winners.get());
            String holder = leases.ownerOf("T-shared");
            assertNotNull("页签一定有人租着", holder);
            assertEquals("T-shared", leases.targetOf(holder));
            assertEquals(1, leases.size());
            assertConsistent(leases, names);
        }
    }

    @Test public void theCapIsNeverExceededWhileReservingBindingAndCancelling() throws Exception {
        final int max = 3;
        final String[] names = owners(12);
        final TabLeaseRegistry leases = new TabLeaseRegistry();
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicBoolean breached = new AtomicBoolean();
        final List<String> problems = Collections.synchronizedList(new ArrayList<String>());
        Thread watcher = new Thread(new Runnable() {
            @Override public void run() {
                while (!stop.get()) {
                    int size = leases.size();
                    if (size > max) { breached.set(true); problems.add("size=" + size); }
                }
            }
        });
        watcher.setDaemon(true);
        watcher.start();
        final CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < names.length; i++) {
            final String owner = names[i];
            final int idx = i;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    for (int r = 0; r < 400; r++) {
                        String target = "T-" + idx + "-" + r;
                        switch ((r + idx) % 6) {
                            case 0:
                                if (leases.tryReserveSlot(owner, max) && (r & 8) == 0) leases.cancelReservation(owner);
                                break;
                            case 1: leases.bindWithinLimit(owner, target, max); break;
                            case 2: leases.release(owner); break;
                            case 3: leases.releaseTarget(target); break;
                            case 4: if (leases.tryReserveSlot(owner, max)) leases.bindWithinLimit(owner, target, max); break;
                            default: leases.hasSlotFor(owner, max); break;
                        }
                    }
                }
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) t.join(30000);
        stop.set(true);
        watcher.join(10000);
        assertFalse("名额在任何时刻都不超：" + problems, breached.get());
        assertTrue(leases.size() <= max);
        assertConsistent(leases, names);
    }

    @Test public void aBlankOwnerKeyNeverTakesALeaseOrASlot() {
        String[] blanks = {null, "", "   ", "\t"};
        for (String blank : blanks) {
            TabLeaseRegistry leases = new TabLeaseRegistry();
            assertFalse(leases.bind(blank, "T1"));
            assertFalse(leases.bindWithinLimit(blank, "T1", 5));
            assertFalse(leases.tryReserveSlot(blank, 5));
            assertFalse(leases.hasSlotFor(blank, 5));
            assertFalse(leases.release(blank));
            assertFalse(leases.releaseTarget(blank));
            assertNull(leases.ownerOf(blank));
            assertNull(leases.targetOf(blank));
            assertFalse("没被租的页签对谁都不是别人的", leases.leasedByOther(blank, "T1"));
            assertEquals(0, leases.size());
            assertTrue(leases.bind("sess-A", "T1"));
            assertTrue("没有会话号的调用看谁都是别人", leases.leasedByOther(blank, "T1"));
            assertFalse(leases.leasedByOther("sess-A", "T1"));
            assertFalse(leases.leasedByOther(blank, "T2"));
            assertEquals(1, leases.size());
        }
    }

    @Test public void aBlankTargetNeverTakesALease() {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        String[] blanks = {null, "", "   "};
        for (String blank : blanks) {
            assertFalse(leases.bind("sess-A", blank));
            assertFalse(leases.bindWithinLimit("sess-A", blank, 5));
            assertNull(leases.ownerOf(blank));
            assertFalse(leases.releaseTarget(blank));
            assertFalse(leases.leasedByOther("sess-B", blank));
        }
        assertNull(leases.targetOf("sess-A"));
        assertEquals(0, leases.size());
    }

    @Test public void hasSlotForCountsOtherOwnersLeasesAndReservationsButNotTheCallersOwn() {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        assertTrue(leases.hasSlotFor("sess-A", 2));
        assertTrue(leases.bindWithinLimit("sess-A", "T1", 2));
        assertTrue("已有租约的对话换页签不受上限影响", leases.hasSlotFor("sess-A", 1));
        assertTrue(leases.hasSlotFor("sess-B", 2));
        assertFalse(leases.hasSlotFor("sess-B", 1));
        assertTrue(leases.bindWithinLimit("sess-B", "T2", 2));
        assertFalse("别的对话的租约占着名额", leases.hasSlotFor("sess-C", 2));
        assertFalse(leases.bindWithinLimit("sess-C", "T3", 2));
        assertNull("名额满了：页签没有主", leases.ownerOf("T3"));
        assertConsistent(leases, "sess-A", "sess-B", "sess-C");

        TabLeaseRegistry reserved = new TabLeaseRegistry();
        assertTrue(reserved.tryReserveSlot("sess-A", 1));
        assertTrue("自己预订过的名额", reserved.hasSlotFor("sess-A", 1));
        assertFalse("别人预订的名额也算占了", reserved.hasSlotFor("sess-B", 1));
        assertFalse(reserved.bindWithinLimit("sess-B", "T1", 1));
        assertNull(reserved.ownerOf("T1"));
        assertTrue("预订之后登记：名额还是自己的", reserved.bindWithinLimit("sess-A", "T1", 1));
        assertEquals(1, reserved.size());
        assertFalse("登记之后预订就作废了", reserved.hasSlotFor("sess-B", 1));
        assertConsistent(reserved, "sess-A", "sess-B");

        TabLeaseRegistry cancelled = new TabLeaseRegistry();
        assertTrue(cancelled.tryReserveSlot("sess-A", 1));
        cancelled.cancelReservation("sess-A");
        assertTrue("退订之后名额放出来", cancelled.hasSlotFor("sess-B", 1));
        cancelled.cancelReservation("sess-Z");   // 没预订过的：什么也不做
        assertTrue(cancelled.hasSlotFor("sess-B", 1));
    }

    @Test public void movingAnOwnerFreesTheOldTabAndNobodyInheritsIt() {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        assertTrue(leases.bind("sess-A", "T1"));
        assertTrue(leases.bind("sess-A", "T2"));
        assertNull("换页签就是换租约：旧页签让出来", leases.ownerOf("T1"));
        assertEquals("T2", leases.targetOf("sess-A"));
        assertEquals(1, leases.size());
        assertFalse("让出来的页签对别的对话不是「别人的」", leases.leasedByOther("sess-B", "T1"));
        assertTrue("让出来的页签谁都可以显式认领", leases.bind("sess-B", "T1"));
        assertEquals("sess-B", leases.ownerOf("T1"));
        assertEquals(2, leases.size());
        TabLeaseRegistry.Lease held = null;
        for (TabLeaseRegistry.Lease lease : leases.snapshot()) if ("T2".equals(lease.targetId)) held = lease;
        assertNotNull(held);
        assertTrue("自己绑自己：幂等", leases.bind("sess-A", "T2"));
        for (TabLeaseRegistry.Lease lease : leases.snapshot())
            if ("T2".equals(lease.targetId)) assertSame("幂等：还是原来那张租约", held, lease);
        assertConsistent(leases, "sess-A", "sess-B");
    }

    @Test public void bindingATabOwnedBySomeoneElseChangesNothing() {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        assertTrue(leases.bind("sess-A", "T1"));
        assertFalse(leases.bind("sess-B", "T1"));
        assertFalse(leases.bindWithinLimit("sess-B", "T1", 10));
        assertNull("抢不到页签的对话没有租约", leases.targetOf("sess-B"));
        assertEquals("sess-A", leases.ownerOf("T1"));
        assertEquals("T1", leases.targetOf("sess-A"));
        assertTrue(leases.leasedByOther("sess-B", "T1"));
        assertEquals(1, leases.size());
        assertConsistent(leases, "sess-A", "sess-B");
    }

    @Test public void releaseAndReleaseTargetKeepBothIndexesInStep() {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        assertTrue(leases.bind("sess-A", "T1"));
        assertTrue(leases.bind("sess-B", "T2"));
        assertTrue(leases.release("sess-A"));
        assertFalse("没有租约可放", leases.release("sess-A"));
        assertNull(leases.ownerOf("T1"));
        assertNull(leases.targetOf("sess-A"));
        assertEquals(1, leases.size());
        assertTrue(leases.releaseTarget("T2"));
        assertFalse(leases.releaseTarget("T2"));
        assertNull(leases.ownerOf("T2"));
        assertNull(leases.targetOf("sess-B"));
        assertEquals(0, leases.size());
        assertConsistent(leases, "sess-A", "sess-B");
        leases.clear();
        assertEquals(0, leases.size());
    }

    @Test public void retainDropsLeasesOfDeadTargetsOnly() {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        assertTrue(leases.bind("sess-A", "T1"));
        assertTrue(leases.bind("sess-B", "T2"));
        assertTrue(leases.bind("sess-C", "T3"));
        leases.retain(new java.util.function.Predicate<String>() {
            @Override public boolean test(String targetId) { return !"T2".equals(targetId); }
        });
        assertNull("页签没了，租约作废", leases.ownerOf("T2"));
        assertNull(leases.targetOf("sess-B"));
        assertEquals("sess-A", leases.ownerOf("T1"));
        assertEquals("sess-C", leases.ownerOf("T3"));
        assertEquals(2, leases.size());
        assertConsistent(leases, "sess-A", "sess-B", "sess-C");
    }

    @Test public void concurrentBindMoveReleaseAndRetainLeaveAConsistentTable() throws Exception {
        final TabLeaseRegistry leases = new TabLeaseRegistry();
        final String[] names = owners(8);
        final String[] targets = {"T0", "T1", "T2", "T3", "T4", "T5"};
        final CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < names.length; i++) {
            final String owner = names[i];
            final int idx = i;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    for (int r = 0; r < 500; r++) {
                        String target = targets[(r * 7 + idx) % targets.length];
                        switch ((r + idx) % 7) {
                            case 0: leases.bindWithinLimit(owner, target, 4); break;
                            case 1: leases.bind(owner, target); break;
                            case 2: leases.release(owner); break;
                            case 3: leases.releaseTarget(target); break;
                            case 4: leases.retain(new java.util.function.Predicate<String>() {
                                @Override public boolean test(String id) { return !"T5".equals(id); }
                            }); break;
                            case 5: leases.touch(owner); leases.leasedByOther(owner, target); break;
                            default: leases.hasSlotFor(owner, 4); leases.ownerOf(target); break;
                        }
                    }
                }
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) t.join(30000);
        for (Thread t : threads) assertFalse("线程还活着", t.isAlive());
        assertConsistent(leases, names);
    }

    @Test public void touchOnlyRefreshesTheOwnersOwnLease() throws Exception {
        TabLeaseRegistry leases = new TabLeaseRegistry();
        assertTrue(leases.bind("sess-A", "T1"));
        long before = leases.snapshot().get(0).lastUsedAt();
        Thread.sleep(25);
        leases.touch("sess-A");
        long after = leases.snapshot().get(0).lastUsedAt();
        assertTrue("用过就刷新：" + before + " → " + after, after > before);
        leases.touch("sess-B");   // 没有租约的：什么都不做
        leases.touch("");
        assertEquals("sess-A", leases.ownerOf("T1"));
        assertEquals(1, leases.size());
    }
}
