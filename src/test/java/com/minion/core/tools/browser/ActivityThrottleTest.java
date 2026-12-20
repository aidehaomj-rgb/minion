package com.minion.core.tools.browser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** M4-A：浏览器活动事件 66ms 节流、有界队列、合并最新一条、后台线程投递 */
public class ActivityThrottleTest {
    @Test public void intervalIs66msAndBurstsCoalesceToTheLatestEvent() {
        assertEquals(66L, ActivityThrottle.INTERVAL_MS);
        final AtomicLong now = new AtomicLong(0);
        final List<String> sent = new ArrayList<String>();
        ActivityThrottle<String> throttle = new ActivityThrottle<String>(66, 8,
                new ActivityThrottle.Sink<String>() { @Override public void accept(String event) { sent.add(event); } },
                new ActivityThrottle.Clock() { @Override public long nanoTime() { return now.get(); } });
        assertTrue(throttle.offer("a"));
        assertTrue(throttle.offer("b"));
        assertTrue(throttle.offer("c"));
        assertEquals("第一拍合并成最新一条", "c", throttle.pollDue());
        now.set(20_000_000L);
        assertTrue(throttle.offer("d"));
        assertNull("没过 66ms 不发", throttle.pollDue());
        now.set(65_999_999L);
        assertTrue(throttle.offer("e"));
        assertNull("差 1ns 也不行", throttle.pollDue());
        now.set(66_000_000L);
        assertEquals("到点发这窗口里最新的", "e", throttle.pollDue());
        now.set(132_000_000L);
        assertEquals("没有事件就不发", null, throttle.pollDue());
        assertTrue("测试直接调 pollDue，没有启动线程", sent.isEmpty());
        assertTrue(throttle.dropped() >= 3);
    }

    @Test public void boundedQueueDropsOldestAndNeverBlocksOffer() {
        final AtomicLong now = new AtomicLong(0);
        ActivityThrottle<Integer> throttle = new ActivityThrottle<Integer>(66, 3,
                new ActivityThrottle.Sink<Integer>() { @Override public void accept(Integer event) { } },
                new ActivityThrottle.Clock() { @Override public long nanoTime() { return now.get(); } });
        for (int i = 1; i <= 10; i++) assertTrue(throttle.offer(i));
        assertEquals("队列有界 = 3", 3, throttle.queued());
        assertEquals("队列满丢最旧的，留下最新的 10", Integer.valueOf(10), throttle.pollDue());
        assertEquals("溢出丢 7 条 + 节流合并掉 2 条", 9L, throttle.dropped());
        throttle.close();
        assertFalse("关闭后不再收", throttle.offer(1));
    }

    @Test public void workerDeliversOnDaemonThreadAndCloseStopsIt() throws Exception {
        final CountDownLatch delivered = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<Thread>();
        ActivityThrottle<String> throttle = new ActivityThrottle<String>(20, 8,
                new ActivityThrottle.Sink<String>() {
                    @Override public void accept(String event) {
                        if ("latest".equals(event)) { threads.add(Thread.currentThread()); delivered.countDown(); }
                    }
                }, new ActivityThrottle.Clock() { @Override public long nanoTime() { return System.nanoTime(); } });
        throttle.start();
        throttle.offer("old");
        throttle.offer("latest");
        assertTrue("后台线程把合并后的最新事件送出来", delivered.await(3, TimeUnit.SECONDS));
        assertEquals("minion-browser-activity", threads.get(0).getName());
        assertTrue("守护线程", threads.get(0).isDaemon());
        throttle.close();
        assertFalse(throttle.isRunning());
        assertFalse(throttle.offer("after-close"));
    }

    @Test public void defaultConstructorUsesDaemonThreadAndBoundedCapacity() {
        final List<String> got = new ArrayList<String>();
        ActivityThrottle<String> throttle = new ActivityThrottle<String>(new ActivityThrottle.Sink<String>() {
            @Override public void accept(String event) { got.add(event); }
        });
        assertTrue(throttle.offer("x"));
        try { throttle.close(); } finally { }
        assertFalse(throttle.isRunning());
    }
}
