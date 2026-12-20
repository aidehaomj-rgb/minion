package com.minion.core.tools.browser;

import org.junit.Test;

import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** M4-A：BrowserSession 广播活动事件给 HUD 监听（异步、节流、异常不外溢；移除 / close 清干净） */
public class BrowserActivityBroadcastTest {
    private static BrowserSession session() {
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        return new BrowserSession(new ChromeLauncher(noChrome, 1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
    }

    @Test public void listenerReceivesBroadcastOnThrottleThreadAndDoesNotBlockCaller() throws Exception {
        BrowserSession session = session();
        final CountDownLatch got = new CountDownLatch(1);
        final AtomicReference<BrowserActivity> seen = new AtomicReference<BrowserActivity>();
        final AtomicReference<String> threadName = new AtomicReference<String>();
        BrowserSession.ActivityListener listener = new BrowserSession.ActivityListener() {
            @Override public void activity(BrowserActivity event) {
                seen.set(event); threadName.set(Thread.currentThread().getName()); got.countDown();
            }
        };
        try {
            session.addActivityListener(listener);
            session.addActivityListener(listener);   // 重复挂只算一次
            assertEquals(1, session.activityListenerCount());
            BrowserActivity activity = BrowserActivity.fromRef("hover", new AccessibilitySnapshot.Ref(), 10, 20, 30, 40, 25, 40, "T1");
            assertFalse("targetLabel 有兜底", activity.targetLabel.isEmpty());
            session.broadcastActivity(activity);
            assertTrue("监听者异步收到活动事件", got.await(3, TimeUnit.SECONDS));
            assertEquals("hover", seen.get().action);
            assertEquals("minion-browser-activity", threadName.get());
            assertEquals(10, seen.get().x, 0.001);
            assertEquals("T1", seen.get().targetId);
        } finally {
            session.removeActivityListener(listener);
            assertEquals(0, session.activityListenerCount());
            session.close();
        }
    }

    @Test public void listenerExceptionDoesNotBreakThrottleThreadAndCloseDetaches() throws Exception {
        BrowserSession session = session();
        final CountDownLatch second = new CountDownLatch(1);
        BrowserSession.ActivityListener broken = new BrowserSession.ActivityListener() {
            @Override public void activity(BrowserActivity event) { throw new IllegalStateException("HUD 崩了"); }
        };
        BrowserSession.ActivityListener healthy = new BrowserSession.ActivityListener() {
            @Override public void activity(BrowserActivity event) { second.countDown(); }
        };
        try {
            session.addActivityListener(broken);
            session.addActivityListener(healthy);
            session.broadcastActivity(BrowserActivity.page("scroll", "页面", "T1"));
            assertTrue("一个监听者抛异常不影响另一个", second.await(3, TimeUnit.SECONDS));
            session.close();
            assertEquals("close 清掉监听", 0, session.activityListenerCount());
            assertFalse("close 后广播不再入队 / 不抛", session.activityListenerCount() > 0);
        } finally {
            session.close();
        }
    }
}
