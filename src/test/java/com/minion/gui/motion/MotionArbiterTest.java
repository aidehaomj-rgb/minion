package com.minion.gui.motion;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** 动效仲裁器纯逻辑测试（不依赖 JavaFX toolkit）。 */
public class MotionArbiterTest {

    @Test public void initialStateAllowsBeamAndCapsule() {
        MotionArbiter arbiter = new MotionArbiter();
        assertEquals(MotionArbiter.MotionOwner.BEAM, arbiter.currentWinner());
        assertTrue(arbiter.isBeamAllowed());
        assertTrue(arbiter.isCapsuleDecorativeMotionAllowed());
        assertFalse(arbiter.isApprovalBlocking());
        assertFalse(arbiter.isBrowserActionActive());
    }

    @Test public void listenerGetsImmediateSnapshotThenChanges() {
        MotionArbiter arbiter = new MotionArbiter();
        final List<String> events = new ArrayList<String>();
        MotionArbiter.ArbiterListener listener = new MotionArbiter.ArbiterListener() {
            @Override public void onArbiterChanged(MotionArbiter.MotionOwner winner, boolean beamAllowed,
                                                   boolean capsuleDecorativeMotionAllowed) {
                events.add(winner + ":" + beamAllowed + ":" + capsuleDecorativeMotionAllowed);
            }
        };
        arbiter.addListener(listener);
        assertEquals(1, events.size());
        assertEquals("BEAM:true:true", events.get(0));

        arbiter.setApprovalBlocking(true);
        assertEquals(2, events.size());
        assertEquals("APPROVAL:false:false", events.get(1));
        arbiter.setApprovalBlocking(true); // 值未变化不重复通知
        assertEquals(2, events.size());
    }

    @Test public void priorityApprovalOverBrowserOverBeam() {
        MotionArbiter arbiter = new MotionArbiter();
        arbiter.setBrowserActionActive(true);
        assertEquals(MotionArbiter.MotionOwner.BROWSER, arbiter.currentWinner());
        assertFalse(arbiter.isBeamAllowed());
        assertTrue("浏览器动作期间胶囊允许展开显示任务信息", arbiter.isCapsuleDecorativeMotionAllowed());

        arbiter.setApprovalBlocking(true);
        assertEquals(MotionArbiter.MotionOwner.APPROVAL, arbiter.currentWinner());
        assertFalse(arbiter.isBeamAllowed());
        assertFalse(arbiter.isCapsuleDecorativeMotionAllowed());

        arbiter.setApprovalBlocking(false);
        assertEquals("审批解除后底层浏览器动作仍在，回到 BROWSER", MotionArbiter.MotionOwner.BROWSER, arbiter.currentWinner());
        assertFalse(arbiter.isBeamAllowed());
        assertTrue(arbiter.isCapsuleDecorativeMotionAllowed());

        arbiter.setBrowserActionActive(false);
        assertEquals(MotionArbiter.MotionOwner.BEAM, arbiter.currentWinner());
        assertTrue(arbiter.isBeamAllowed());
        assertTrue(arbiter.isCapsuleDecorativeMotionAllowed());
    }

    @Test public void approvalAndQuestionAreTrackedSeparately() {
        MotionArbiter arbiter = new MotionArbiter();
        arbiter.setQuestionBlocking(true);
        assertEquals(MotionArbiter.MotionOwner.APPROVAL, arbiter.currentWinner());
        assertFalse(arbiter.isCapsuleDecorativeMotionAllowed());
        arbiter.setApprovalBlocking(true);
        arbiter.setQuestionBlocking(false);
        assertEquals("提问解除但审批仍在，继续阻断", MotionArbiter.MotionOwner.APPROVAL, arbiter.currentWinner());
        assertFalse(arbiter.isBeamAllowed());
        arbiter.setApprovalBlocking(false);
        assertEquals(MotionArbiter.MotionOwner.BEAM, arbiter.currentWinner());
        assertTrue(arbiter.isBeamAllowed());
    }

    @Test public void allTwoAndThreeWayCombinationsFollowPriority() {
        boolean[] flags = { false, true };
        for (boolean approval : flags) {
            for (boolean browser : flags) {
                for (boolean question : flags) {
                    MotionArbiter arbiter = new MotionArbiter();
                    arbiter.setBrowserActionActive(browser);
                    arbiter.setApprovalBlocking(approval);
                    arbiter.setQuestionBlocking(question);
                    if (approval || question) {
                        assertEquals(MotionArbiter.MotionOwner.APPROVAL, arbiter.currentWinner());
                        assertFalse(arbiter.isBeamAllowed());
                        assertFalse(arbiter.isCapsuleDecorativeMotionAllowed());
                    } else if (browser) {
                        assertEquals(MotionArbiter.MotionOwner.BROWSER, arbiter.currentWinner());
                        assertFalse(arbiter.isBeamAllowed());
                        assertTrue(arbiter.isCapsuleDecorativeMotionAllowed());
                    } else {
                        assertEquals(MotionArbiter.MotionOwner.BEAM, arbiter.currentWinner());
                        assertTrue(arbiter.isBeamAllowed());
                    }
                }
            }
        }
    }

    @Test public void removedListenerNotCalledAndSelfRemovalSafe() {
        final MotionArbiter arbiter = new MotionArbiter();
        final AtomicInteger kept = new AtomicInteger();
        final AtomicInteger removed = new AtomicInteger();
        MotionArbiter.ArbiterListener a = new MotionArbiter.ArbiterListener() {
            @Override public void onArbiterChanged(MotionArbiter.MotionOwner w, boolean b, boolean c) {
                kept.incrementAndGet();
            }
        };
        MotionArbiter.ArbiterListener b = new MotionArbiter.ArbiterListener() {
            @Override public void onArbiterChanged(MotionArbiter.MotionOwner w, boolean beam, boolean c) {
                removed.incrementAndGet();
            }
        };
        arbiter.addListener(a);
        arbiter.addListener(b);
        assertEquals(1, kept.get());
        assertEquals(1, removed.get());
        arbiter.removeListener(b);
        arbiter.setBrowserActionActive(true);
        assertEquals(2, kept.get());
        assertEquals(1, removed.get());

        final AtomicInteger selfCalls = new AtomicInteger();
        final MotionArbiter.ArbiterListener selfRemover = new MotionArbiter.ArbiterListener() {
            @Override public void onArbiterChanged(MotionArbiter.MotionOwner w, boolean beam, boolean c) {
                selfCalls.incrementAndGet();
                arbiter.removeListener(this);
            }
        };
        int keptBefore = kept.get();
        arbiter.addListener(selfRemover);
        for (int i = 0; i < 20; i++) {
            arbiter.setBrowserActionActive(i % 2 == 0);
        }
        assertEquals("自移除监听器只在注册时回调一次", 1, selfCalls.get());
        assertEquals("回调中自移除不影响其他监听器遍历（首项同值不变，后 19 次均翻转）", keptBefore + 19, kept.get());
        arbiter.removeListener(a);
    }

    @Test public void concurrentCallersDoNotThrow() throws Exception {
        final MotionArbiter arbiter = new MotionArbiter();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<Thread>();
        for (int t = 0; t < 8; t++) {
            final int id = t;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        start.await();
                        final AtomicInteger calls = new AtomicInteger();
                        MotionArbiter.ArbiterListener l = new MotionArbiter.ArbiterListener() {
                            @Override public void onArbiterChanged(MotionArbiter.MotionOwner w, boolean b, boolean c) {
                                calls.incrementAndGet();
                            }
                        };
                        for (int i = 0; i < 200; i++) {
                            arbiter.addListener(l);
                            if (id % 2 == 0) arbiter.setApprovalBlocking(i % 3 == 0);
                            else arbiter.setBrowserActionActive(i % 2 == 1);
                            arbiter.currentWinner();
                            arbiter.isBeamAllowed();
                            arbiter.removeListener(l);
                        }
                        if (calls.get() < 1) throw new IllegalStateException("listener never called");
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                }
            }, "arbiter-test-" + t);
            th.start();
            threads.add(th);
        }
        start.countDown();
        for (Thread th : threads) th.join(15000);
        assertNull("并发调用不得抛异常", failure.get());
        arbiter.setApprovalBlocking(false);
        arbiter.setQuestionBlocking(false);
        arbiter.setBrowserActionActive(false);
        assertEquals(MotionArbiter.MotionOwner.BEAM, arbiter.currentWinner());
    }

    @Test public void ownerKeyBlockersIsolateWindowsAndClearIndependently() {
        MotionArbiter arbiter = new MotionArbiter();
        arbiter.setApprovalBlocking("win-1", true);
        arbiter.setApprovalBlocking("win-2", true);
        assertTrue(arbiter.isApprovalBlocking());
        assertFalse(arbiter.isBeamAllowed());

        arbiter.setApprovalBlocking("win-1", false);
        assertTrue("win-2 仍持有审批阻断，win-1 释放不影响 win-2", arbiter.isApprovalBlocking());
        assertEquals(MotionArbiter.MotionOwner.APPROVAL, arbiter.currentWinner());

        arbiter.setBrowserActionActive("win-1", true);
        arbiter.clearBlockers("win-2");
        assertFalse(arbiter.isApprovalBlocking());
        assertTrue("win-1 的浏览器阻断不能被 win-2 清理掉", arbiter.isBrowserActionActive());
        assertEquals(MotionArbiter.MotionOwner.BROWSER, arbiter.currentWinner());

        arbiter.clearBlockers("win-1");
        assertFalse(arbiter.isBrowserActionActive());
        assertTrue(arbiter.isBeamAllowed());
        assertTrue(arbiter.isCapsuleDecorativeMotionAllowed());
        assertEquals(MotionArbiter.MotionOwner.BEAM, arbiter.currentWinner());
    }

    @Test public void singletonIsSharedAndConstructorsIndependent() {
        assertSame(MotionArbiter.getInstance(), MotionArbiter.getInstance());
        MotionArbiter a = new MotionArbiter();
        MotionArbiter b = new MotionArbiter();
        a.setApprovalBlocking(true);
        assertFalse(b.isApprovalBlocking());
    }
}
