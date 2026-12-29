package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 会话监视器收窄（浏览器对标优化 P0-2，2026-12-25）：browser.sessionMonitorNarrowing=true 且是扁平模式时，
 * 每次调用只锁自己页签的那一条带——不同页签上的调用并行，各自带着自己页签的会话号发命令，不去改连接上共用的默认会话；
 * 同一个页签仍然互斥（有界等待）。开关关着回到整段串行；直连模式一律串行。
 * 内存里的假浏览器，不连网络、不弹窗口。
 */
public class BrowserSessionNarrowingTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private ExecutorService pool;

    @Before public void setUp() throws Exception {
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        manager = FakeBrowserCdp.manager(session);
        pool = Executors.newFixedThreadPool(3);
    }

    @After public void tearDown() { pool.shutdownNow(); session.close(); BrowserLockPolicy.attached(null, false); }

    private BrowserTabHandle conversation(String sessionId) {
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle(sessionId, handle);
        return handle;
    }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static JsonObject open(String url) { return json("action", "open", "url", url); }

    private ToolResult open(BrowserTabHandle handle, String url) { return new BrowserTool(manager, handle).execute(open(url)); }

    private static void until(BooleanSupplier condition, String what) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(10);
        assertTrue(what, condition.getAsBoolean());
    }

    private void bothConversationsOpened(BrowserTabHandle a, BrowserTabHandle b) throws Exception {
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        session.navigationWaitMs = 3000;
    }

    @Test public void callsOnDifferentTabsRunInParallelAndEachStaysOnItsOwnSession() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        bothConversationsOpened(a, b);
        final FakeBrowserCdp.Page slow = fake.pages.get(a.targetId()), quick = fake.pages.get(b.targetId());
        slow.evaluateDelayMs = 400;   // A 的页面慢：每次求值 400 毫秒
        Future<ToolResult> slowCall = pool.submit(() -> open(a, "http://oa.corp/a2"));
        until(() -> slow.evaluates.get() >= 1, "A 的调用已经进到它的慢页面里");
        long started = System.nanoTime();
        ToolResult quickCall = new BrowserTool(manager, b).execute(json("action", "status"));   // 当前线程：B 的页签
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(quickCall.output, quickCall.ok);
        assertTrue("B 没有排在 A 后面（用了 " + waited + " 毫秒）", waited < 300);
        assertFalse("A 还在它自己的慢页面里等着", slowCall.isDone());
        assertTrue(slowCall.get(30, TimeUnit.SECONDS).ok);
        assertEquals("B 的探测发在 B 页签自己的会话上", 1, fake.evaluatesOn("S-" + b.targetId(), "document.title"));
        assertEquals("没有串到 A 的页签上", 0, fake.evaluatesOn("S-" + a.targetId(), "document.title"));
        assertEquals("没有串到共用的默认页签上", 0, fake.evaluatesOn("S-P1", "document.title"));
        assertEquals("A 的导航发在 A 页签自己的会话上", 2, fake.commandsOn("S-" + a.targetId(), "Page.navigate"));
        assertEquals(1, fake.commandsOn("S-" + b.targetId(), "Page.navigate"));
        assertEquals("连接上共用的默认会话没有被谁的调用改走", "S-P1", fake.defaultSession());
        assertEquals("P1", session.sharedDefaultTabId());
    }

    @Test public void theSameTabIsStillExclusiveAndASecondThreadGetsTabBusyAfterABoundedWait() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        session.navigationWaitMs = 3000;
        final FakeBrowserCdp.Page slow = fake.pages.get(a.targetId());
        slow.evaluateDelayMs = 3000;
        int base = fake.commandsOn("S-" + a.targetId(), "Runtime.evaluate");
        Future<ToolResult> holding = pool.submit(() -> open(a, "http://oa.corp/a2"));
        try {
            until(() -> fake.commandsOn("S-" + a.targetId(), "Runtime.evaluate") > base, "A 的调用已经在这个页签上等着了");
            long started = System.nanoTime();
            try { session.onTab(a.targetId(), () -> "got in"); fail("同一个页签上还有动作在跑，不该放进去"); }
            catch (IOException busy) {
                assertTrue(busy.getMessage(), busy instanceof BrowserSession.NotDispatched);
                assertTrue(busy.getMessage(), busy.getMessage().contains("TAB_BUSY"));
            }
            long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue("有界等待（约 2 秒）：" + waited, waited >= 1500 && waited < 4000);
            assertFalse(holding.isDone());
        } finally { slow.evaluateDelayMs = 0; }
        assertTrue(holding.get(20, TimeUnit.SECONDS).ok);
        assertEquals("前一个做完了就能进去", "got in", session.onTab(a.targetId(), () -> "got in"));
    }

    @Test public void withTheSwitchOffTheOldSerialPathIsBack() throws Exception {
        manager.config().sessionMonitorNarrowing = false;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        bothConversationsOpened(a, b);
        final FakeBrowserCdp.Page slow = fake.pages.get(a.targetId());
        slow.evaluateDelayMs = 600;
        int navigated = fake.commandsOn("S-" + a.targetId(), "Page.navigate");   // 前面两次 open 已经各发过一次：要从这以后才算「这一次调用进来了」
        Future<ToolResult> slowCall = pool.submit(() -> open(a, "http://oa.corp/a2"));
        until(() -> fake.commandsOn("S-" + a.targetId(), "Page.navigate") > navigated, "A 的调用已经把导航发到它的慢页面上（这一次调用真的进来了）");
        Future<ToolResult> queued = pool.submit(() -> new BrowserTool(manager, b).execute(json("action", "status")));
        Thread.sleep(350);
        assertFalse("关着收窄：还是整段串行，B 的调用排在 A 后面", queued.isDone());
        assertTrue(queued.get(30, TimeUnit.SECONDS).ok);
        assertTrue(slowCall.get(30, TimeUnit.SECONDS).ok);
    }

    @Test public void directModeStaysSerialAndTellsTheGuardToUseTheGlobalLock() throws Exception {
        FakeBrowserCdp direct = new FakeBrowserCdp("P1");
        BrowserSession single = new BrowserSession(direct.directLauncher(), direct);
        try {
            BrowserManager dm = FakeBrowserCdp.manager(single);
            single.navigationWaitMs = 500;
            ToolResult opened = new BrowserTool(dm).execute(open("http://oa.corp/d"));
            assertTrue(opened.output, opened.ok);
            assertFalse("连的是单个页面的调试端点", single.isFlatten());
            assertFalse("守卫按全局串行（不按页签分条带）", BrowserLockPolicy.striped());
            assertTrue(dm.config().tabStripeLock());   // 配置本身还是 tabStripe：是直连模式强制退回去的
            assertEquals("http://oa.corp/d", direct.pages.get("P1").url);
        } finally { single.close(); BrowserLockPolicy.attached(null, false); }
    }

    @Test public void aFlatConnectionPublishesTheStripedPolicyForTheGuard() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(BrowserLockPolicy.striped());
        manager.config().lockMode = "globalLegacy";
        assertFalse("配置写成回退值：守卫跟着回全局锁（同一份配置对象，现读）", BrowserLockPolicy.striped());
        manager.config().lockMode = "tabStripe";
        assertTrue(BrowserLockPolicy.striped());
    }
}
