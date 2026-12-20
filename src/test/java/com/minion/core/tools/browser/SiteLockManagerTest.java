package com.minion.core.tools.browser;

import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 站点并发锁（内网浏览器方案 BR10）：同一个站点上写动作排队、不同站点互不影响、等不到上限明确报错、出事也放锁。
 * 时序全靠线程和闩锁：要证明「没进去」的时候，先等到对方确实排上了队（有上限地轮询队列长度），再看它进没进去。
 */
public class SiteLockManagerTest {
    private static final String OA = "http://oa.corp";
    private static final String SSO = "https://sso.corp";
    private static final long LIMIT = 10000;

    /** 另一个会话（别的线程）拿着 origin 的锁，直到 release；held 数到 0 表示已经拿上了 */
    private static Thread hold(final SiteLockManager locks, final String origin, final CountDownLatch held, final CountDownLatch release) {
        Thread other = new Thread(() -> {
            try {
                locks.run(origin, LIMIT, () -> {
                    held.countDown();
                    try { release.await(); } catch (InterruptedException e) { throw new IOException(e); }
                    return "done";
                });
            } catch (IOException e) { throw new AssertionError("拿锁的那一个出错了", e); }
        }, "test-site-lock-holder");
        other.setDaemon(true);
        other.start();
        return other;
    }

    private static void await(String what, CountDownLatch latch) throws InterruptedException {
        assertTrue("等不到：" + what, latch.await(LIMIT, TimeUnit.MILLISECONDS));
    }

    /** 有上限地等到 check 通过（每 5 ms 看一次状态，不是按时间蒙；到上限还没成立就让最后一次断言失败） */
    private static void until(String what, Runnable check) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT);
        while (System.nanoTime() < end) {
            try { check.run(); return; }
            catch (AssertionError notYet) { Thread.sleep(5); }
        }
        check.run();
    }

    @Test public void onTheSameSiteTheSecondWriterWaitsUntilTheFirstIsDone() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread first = hold(locks, OA, held, release);
        await("第一个会话拿上锁", held);
        final CountDownLatch queued = new CountDownLatch(1), entered = new CountDownLatch(1);
        final AtomicBoolean ranBeforeRelease = new AtomicBoolean(true);
        Thread second = new Thread(() -> {
            try {
                queued.countDown();   // 马上要去拿同一个站点的锁了
                locks.run(OA, LIMIT, () -> {
                    // 进来的时候第一个会话放锁了没有（release 还剩 1 = 没放，却被放进来 = 没排队）
                    ranBeforeRelease.set(release.getCount() == 1);
                    entered.countDown();
                    return "second";
                });
            } catch (IOException e) { throw new AssertionError("第二个会话应该等到锁，不该报错", e); }
        }, "test-site-lock-second");
        second.setDaemon(true);
        second.start();
        await("第二个会话开始拿锁", queued);
        // 第二个会话确实在排队，而且还没进去
        until("第二个会话排上队", () -> assertEquals(1, locks.queued(OA)));
        assertEquals("排着队的时候不能进去", 1, entered.getCount());
        assertTrue(locks.held(OA));
        // 第一个会话做完：第二个才进去，而且进去时锁已经放过
        release.countDown();
        await("第二个会话进去", entered);
        assertFalse("第二个会话是在第一个放锁之后才进去的", ranBeforeRelease.get());
        first.join(LIMIT);
        second.join(LIMIT);
        until("两个都做完：锁空了", () -> assertFalse(locks.held(OA)));
        assertEquals(0, locks.queued(OA));
    }

    @Test public void differentSitesDoNotWaitForEachOther() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread first = hold(locks, OA, held, release);
        await("第一个会话拿上 OA 的锁", held);
        // 另一个会话在 SSO 上写：不用等
        assertEquals("sso", locks.run(SSO, LIMIT, () -> "sso"));
        assertTrue("OA 上还拿着", locks.held(OA));
        release.countDown();
        first.join(LIMIT);
        until("OA 的锁空了", () -> assertFalse(locks.held(OA)));
    }

    @Test public void waitingTooLongIsAnErrorThatSaysWhichSiteAndHowLong() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread first = hold(locks, OA, held, release);
        await("第一个会话拿上锁", held);
        final AtomicBoolean ran = new AtomicBoolean(false);
        try {
            locks.run(OA, 200, () -> { ran.set(true); return "should not run"; });
            fail("等不到锁应该报错");
        } catch (IOException busy) {
            assertTrue(busy.getMessage(), busy.getMessage().contains(OA) && busy.getMessage().contains("200 ms") && busy.getMessage().contains("另一个会话"));
            assertTrue(busy.getMessage(), busy.getMessage().contains("未执行") && busy.getMessage().contains("status"));
        }
        assertFalse("没拿到锁，动作不能做", ran.get());
        assertTrue("报错不等于把别人的锁弄丢了", locks.held(OA));
        until("超时的那个不在队列里", () -> assertEquals(0, locks.queued(OA)));
        release.countDown();
        first.join(LIMIT);
        // 别人做完之后这里就能做了
        assertEquals("again", locks.run(OA, 1, () -> "again"));
    }

    @Test public void theLockIsReleasedWhenTheActionThrows() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        try {
            locks.run(OA, LIMIT, () -> { throw new IOException("动作自己失败了"); });
            fail("动作的异常要原样往外带");
        } catch (IOException expected) { assertEquals("动作自己失败了", expected.getMessage()); }
        assertFalse("出了异常锁也要放", locks.held(OA));
        assertEquals("next", locks.run(OA, 1, () -> "next"));
        try {
            locks.run(OA, LIMIT, () -> { throw new IllegalStateException("运行时异常也一样"); });
            fail("运行时异常也要往外带");
        } catch (IllegalStateException expected) { assertEquals("运行时异常也一样", expected.getMessage()); }
        assertFalse(locks.held(OA));
    }

    @Test public void theSameThreadCanTakeTheSameSiteTwice() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        // 翻页里面还要点击：同一个线程里嵌着拿同一个站点的锁，不能把自己锁死
        assertEquals("outer clicks", locks.run(OA, LIMIT, () -> "outer " + locks.run(OA, LIMIT, () -> "clicks")));
        assertFalse(locks.held(OA));
    }

    @Test public void beingInterruptedWhileWaitingSaysSoAndKeepsTheInterruptFlag() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread first = hold(locks, OA, held, release);
        await("第一个会话拿上锁", held);
        final CountDownLatch queued = new CountDownLatch(1), done = new CountDownLatch(1);
        final AtomicReference<String> seen = new AtomicReference<String>();
        final AtomicBoolean flagKept = new AtomicBoolean(false);
        Thread second = new Thread(() -> {
            try {
                queued.countDown();
                locks.run(OA, LIMIT, () -> "should not run");
                seen.set("没有报错");
            } catch (IOException interrupted) {
                flagKept.set(Thread.currentThread().isInterrupted());
                seen.set(interrupted.getMessage());
            } finally { done.countDown(); }
        }, "test-site-lock-interrupted");
        second.setDaemon(true);
        second.start();
        await("第二个会话开始拿锁", queued);
        until("第二个会话排上队", () -> assertEquals(1, locks.queued(OA)));
        second.interrupt();
        await("被中断的那个结束等待", done);
        assertTrue(String.valueOf(seen.get()), seen.get() != null && seen.get().contains("被中断") && seen.get().contains("未执行"));
        assertTrue("中断标记要留着，让外层知道", flagKept.get());
        release.countDown();
        first.join(LIMIT);
        until("锁空了", () -> assertFalse(locks.held(OA)));
    }

    @Test public void nothingIsLockedWhenItIsOffOrTheSiteIsUnknown() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread first = hold(locks, OA, held, release);
        await("另一个会话拿上 OA 的锁", held);
        // 没开（0）：同一个站点也不等
        assertEquals("off", locks.run(OA, 0, () -> "off"));
        assertEquals("负数也是没开", "off", locks.run(OA, -5, () -> "off"));
        // 不知道在哪个站点上（空白页、file:、chrome://、取不出主机名）：不等
        assertEquals("", locks.run("", LIMIT, () -> ""));
        assertEquals("null", locks.run(null, LIMIT, () -> "null"));
        assertEquals("blank", locks.run(SiteLockManager.site("about:blank"), LIMIT, () -> "blank"));
        assertFalse(locks.held(""));
        release.countDown();
        first.join(LIMIT);
    }

    @Test public void theSiteIsSchemeHostAndPortIgnoringCaseDefaultPortsAndTheRestOfTheAddress() {
        assertEquals("http://oa.corp", SiteLockManager.site("http://oa.corp/app/list?page=2#top"));
        assertEquals("http://oa.corp", SiteLockManager.site("HTTP://OA.Corp:80/"));
        assertEquals("https://oa.corp", SiteLockManager.site("https://oa.corp:443/login"));
        assertEquals("https://oa.corp:8443", SiteLockManager.site("https://oa.corp:8443/"));
        assertEquals("http://oa.corp", SiteLockManager.site("http://user:secret@oa.corp/app"));
        assertEquals("http://[::1]:8443", SiteLockManager.site("http://[::1]:8443/app"));
        // 地址里有没转义的中文、空格（内网页面常见）：主机照样认得出——站点策略那边是严格解析，这里不同
        assertEquals("http://oa.corp", SiteLockManager.site("http://oa.corp/我的待办?name=张 三"));
        assertEquals("http://oa.corp", SiteLockManager.site(" http://oa.corp/a b "));
        assertEquals("", SiteLockManager.site(null));
        assertEquals("", SiteLockManager.site(""));
        assertEquals("", SiteLockManager.site("about:blank"));
        assertEquals("", SiteLockManager.site("file:///C:/x.html"));
        assertEquals("", SiteLockManager.site("chrome://settings"));
        assertEquals("", SiteLockManager.site("http://"));
        assertEquals("", SiteLockManager.site("ftp://oa.corp/x"));
        assertEquals("", SiteLockManager.site("oa.corp/app"));
        // 端口写错（不是数字）按没写端口
        assertEquals("http://oa.corp", SiteLockManager.site("http://oa.corp:abc/"));
    }

    @Test public void theSameSiteSpelledDifferentlyIsOneLock() throws Exception {
        SiteLockManager locks = SiteLockManager.create();
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread first = hold(locks, SiteLockManager.site("HTTP://OA.Corp:80/app"), held, release);
        await("第一个会话拿上锁", held);
        // 大小写、默认端口、路径都不影响：还是同一个站点
        assertEquals("http://oa.corp", SiteLockManager.site("HTTP://OA.Corp:80/app"));
        assertTrue(locks.held(SiteLockManager.site("http://oa.corp:80/我的待办")));
        assertFalse(locks.held("https://oa.corp"));
        release.countDown();
        first.join(LIMIT);
    }

    @Test public void onlyActionsThatChangeThePageTakeTheLock() {
        for (String write : new String[]{"click", "type", "select", "upload", "paginate", "select_option", "check", "uncheck", "clear", "press_key"})
            assertTrue(write, SiteLockManager.isWrite(write));
        for (String read : new String[]{"status", "ax_snapshot", "screenshot", "table", "links", "extract_content", "read_all", "wait", "wait_text", "wait_url", "wait_selector",
                "open", "refresh", "back", "ensure_login", "resume", "manual_takeover", "dialog_accept", "hover", "scroll_into_view", "page_info", "", null})
            assertFalse(String.valueOf(read), SiteLockManager.isWrite(read));
        assertTrue("动作名不分大小写", SiteLockManager.isWrite("CLICK"));
    }

    /** 工具说明里讲清了排队、超时、怎么办（模型只看得到说明）；等不到锁的那句话也一样 */
    @Test public void theToolDescriptionAndTheBusyMessageTellTheModelWhatToDo() {
        String description = new BrowserActionTool((BrowserSession) null).description();
        assertTrue(description, description.contains("siteLockTimeoutMs") && description.contains("写动作") && description.contains("排队"));
        assertTrue(description, description.contains("没有执行") && description.contains("不要换别的办法绕") && description.contains("读动作"));
        String busy = SiteLockManager.busyMessage("http://oa.corp", 30000);
        assertTrue(busy, busy.contains("http://oa.corp") && busy.contains("30000 ms") && busy.contains("另一个会话正在操作"));
        assertTrue(busy, busy.contains("未执行") && busy.contains("status") && busy.contains("不要换别的办法绕"));
    }
}
