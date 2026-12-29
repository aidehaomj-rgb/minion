package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * 浏览器调用的协作中止（浏览器对标优化 P1-3，2026-12-25）：用户在运行中发来引导时，不等正在跑的浏览器调用自己超时——
 * 置一个中止标记（不拿任何会话锁），正在等的循环下一轮就退出来：还没发出动作的明确说没发出；已经发出去了的保持「结果不确定」，
 * 不重放；正在等页面加载的先停掉页面加载（Page.stopLoading，发不出去也不影响）。中止只落在指定的对话 / 页签上。
 * 内存里的假浏览器，不连网络、不弹窗口。
 */
public class BrowserSteerAbortTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeBrowserCdp fake;
    private FakeBrowserCdp.Page page;
    private BrowserSession session;
    private BrowserManager manager;
    private ExecutorService pool;

    @Before public void setUp() {
        fake = new FakeBrowserCdp("P1");
        page = fake.pages.get("P1");
        session = fake.session();
        session.navigationWaitMs = 8000;
        manager = FakeBrowserCdp.manager(session);
        pool = Executors.newFixedThreadPool(3);
    }

    @After public void tearDown() { pool.shutdownNow(); session.close(); }

    private static JsonObject json(Object... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(String.valueOf(pairs[i]), String.valueOf(pairs[i + 1]));
        return o;
    }

    private static JsonObject open(String url) { return json("action", "open", "url", url); }

    private static String text(JsonObject o, String key) { return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : ""; }

    private static void until(BooleanSupplier condition, String what) throws Exception {
        long end = System.currentTimeMillis() + 6000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(10);
        assertTrue(what, condition.getAsBoolean());
    }

    private BrowserTabHandle conversation(String sessionId) {
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle(sessionId, handle);
        return handle;
    }

    private ToolResult open(BrowserTabHandle handle, String url) { return new BrowserTool(manager, handle).execute(open(url)); }

    private FakeBrowserCdp.Page pageOf(BrowserTabHandle handle) { return fake.pages.get(handle.targetId()); }

    private String sessionOf(BrowserTabHandle handle) { return "S-" + handle.targetId(); }

    @Test public void aSlowWaitEndsQuicklyOnceAbortIsRequestedAndSaysNothingWasSent() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(session);
        Future<ToolResult> waiting = pool.submit(() -> tool.execute(json("action", "wait_text", "value", "查询完成", "timeoutMs", "20000")));
        until(() -> fake.commandsOn("S-P1", "Runtime.evaluate") >= 3, "等待已经在一轮一轮地探页面了");
        long started = System.nanoTime();
        long epoch = session.requestAbortTab("P1", "测试：运行中引导");
        ToolResult cut = waiting.get(3, TimeUnit.SECONDS);
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals("中止代次从 0 走到 1", 1, epoch);
        assertTrue("没有等它自己超时（用了 " + took + " 毫秒）", took < 2000);
        assertFalse(cut.output, cut.ok);
        assertTrue(cut.output, cut.output.contains("已中止") && cut.output.contains("还没有发出"));
        assertEquals("等待类动作没往页面上发任何输入", 0, fake.count("Input.dispatchMouseEvent") + fake.count("Input.insertText"));
        assertEquals("没发出动作的：不挂闩锁", "ready", session.latchState().get("status").getAsString());
        assertTrue("中止只对当时在飞的那一次：之后的调用照常", new BrowserTool(manager).execute(json("action", "status")).ok);
        assertEquals("等待类动作不是在加载页面：不发 Page.stopLoading", 0, Collections.frequency(fake.notified, "S-P1|Page.stopLoading"));
    }

    @Test public void anActionThatWasAlreadySentStaysUncertainWhenAbortedWhileWaitingForItsReceipt() throws Exception {
        page.put("#submit", new FakeBrowserCdp.Element("save"));   // 没有 #done：回执永远不出现
        BrowserActionTool tool = new BrowserActionTool(session);
        String version = text(session.pageSnapshot("#submit", ""), "pageVersion");
        JsonObject click = json("action", "click", "selector", "#submit", "expectedVersion", version, "receiptSelector", "#done", "timeoutMs", "20000");
        Future<ToolResult> clicking = pool.submit(() -> tool.execute(click));
        until(() -> page.clicks.get() == 1 && fake.commandsOn("S-P1", "Runtime.evaluate") >= 8, "已经点出去了，正在等回执");
        session.requestAbortTab("P1", "测试：运行中引导");
        ToolResult cut = clicking.get(3, TimeUnit.SECONDS);
        assertEquals("已经发出去的那一下不会被撤回，也不会再点一次", 1, page.clicks.get());
        assertFalse(cut.output, cut.ok);
        assertTrue(cut.output, cut.output.contains("已中止") && cut.output.contains("结果还没有核对"));
        JsonObject latch = session.latchState();
        assertEquals("动作发出去了、结果没核对：闩锁留着，不重放", "waiting_user", latch.get("status").getAsString());
        assertFalse(latch.get("uncertainAction").getAsString().isEmpty());
        JsonObject resolved = session.resumeFromPanel("not_applied");   // 用户在面板上核对过才解开
        assertTrue(resolved.toString(), resolved.get("ok").getAsBoolean());
        assertEquals("IDLE", resolved.get("state").getAsString());
    }

    @Test public void abortingALoadingNavigationStopsThePageLoadAndSaysTheNavigationWasSent() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        FakeBrowserCdp.Page slow = pageOf(a);
        slow.readyState = "loading";
        slow.evaluateDelayMs = 100;
        int before = fake.commandsOn(sessionOf(a), "Runtime.evaluate");
        Future<ToolResult> opening = pool.submit(() -> open(a, "http://oa.corp/slow"));
        until(() -> fake.commandsOn(sessionOf(a), "Runtime.evaluate") >= before + 2, "已经在这个页签上等页面加载了");
        session.requestAbortTab(a.targetId(), "测试：运行中引导");
        ToolResult cut = opening.get(3, TimeUnit.SECONDS);
        assertFalse(cut.output, cut.ok);
        JsonObject out = JsonParser.parseString(cut.output).getAsJsonObject();
        assertEquals("interrupted_loading", text(out, "status"));
        assertTrue("导航是发出去了的，不报成没打开", out.get("dispatched").getAsBoolean());
        assertEquals(a.targetId(), text(out, "targetId"));
        assertEquals("http://oa.corp/slow", text(out, "url"));
        assertTrue(text(out, "hint").contains("不要当成没打开再刷新"));
        assertEquals("先协作停掉页面加载（只发不等）", 1, Collections.frequency(fake.notified, sessionOf(a) + "|Page.stopLoading"));
        assertEquals("别的页签上没有停任何加载", 0, Collections.frequency(fake.notified, "S-P1|Page.stopLoading"));
    }

    @Test public void theAbortOnlyReachesTheConversationItWasAskedFor() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        for (BrowserTabHandle each : new BrowserTabHandle[]{a, b}) {
            pageOf(each).readyState = "loading";
            pageOf(each).evaluateDelayMs = 50;
        }
        int baseA = fake.commandsOn(sessionOf(a), "Runtime.evaluate"), baseB = fake.commandsOn(sessionOf(b), "Runtime.evaluate");
        Future<ToolResult> openingA = pool.submit(() -> open(a, "http://oa.corp/a2"));
        Future<ToolResult> openingB = pool.submit(() -> open(b, "http://oa.corp/b2"));
        until(() -> fake.commandsOn(sessionOf(a), "Runtime.evaluate") >= baseA + 2 && fake.commandsOn(sessionOf(b), "Runtime.evaluate") >= baseB + 2,
                "两个对话都在各自的页签上等页面加载");
        BrowserSession.AbortTicket ticket = session.requestAbortForHandle(a, "测试：运行中引导");
        assertEquals("只看着 A 的那一次调用", 1, ticket.count());
        ToolResult cut = openingA.get(3, TimeUnit.SECONDS);
        assertTrue(cut.output, cut.output.contains("interrupted_loading"));
        assertTrue(ticket.settled());
        Thread.sleep(400);
        assertFalse("B 的调用没有被中止，还在它自己的页签上等", openingB.isDone());
        assertFalse(fake.notified(sessionOf(b), "Page.stopLoading"));
        pageOf(b).readyState = "complete";
        ToolResult untouched = openingB.get(6, TimeUnit.SECONDS);
        assertTrue(untouched.output, untouched.ok);
        assertFalse(untouched.output, untouched.output.contains("已中止") || untouched.output.contains("interrupted"));
        assertTrue(fake.notified(sessionOf(a), "Page.stopLoading"));
    }

    @Test public void askingToAbortEverythingInFlightStopsEveryBrowserCall() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        for (BrowserTabHandle each : new BrowserTabHandle[]{a, b}) {
            pageOf(each).readyState = "loading";
            pageOf(each).evaluateDelayMs = 50;
        }
        int baseA = fake.commandsOn(sessionOf(a), "Runtime.evaluate"), baseB = fake.commandsOn(sessionOf(b), "Runtime.evaluate");
        Future<ToolResult> openingA = pool.submit(() -> open(a, "http://oa.corp/a2"));
        Future<ToolResult> openingB = pool.submit(() -> open(b, "http://oa.corp/b2"));
        until(() -> fake.commandsOn(sessionOf(a), "Runtime.evaluate") >= baseA + 2 && fake.commandsOn(sessionOf(b), "Runtime.evaluate") >= baseB + 2,
                "两个对话都在等页面加载");
        BrowserSession.AbortTicket ticket = session.requestAbortInFlightBrowserCalls("测试：运行中引导");
        assertEquals(2, ticket.count());
        assertTrue(openingA.get(3, TimeUnit.SECONDS).output.contains("interrupted_loading"));
        assertTrue(openingB.get(3, TimeUnit.SECONDS).output.contains("interrupted_loading"));
        assertTrue(ticket.settled());
    }

    /** P1-2：CallScope 已退出（票据 settled=true）但工具 Future 仍在跑收尾时，到 graceMs 必须按 Future.isDone() 判定做硬中断 */
    @Test public void futureStillRunningAfterTabScopeExitedIsHardCancelledAtGraceDeadline() throws Exception {
        manager.config().steerAbortGraceMs = 300;
        BrowserTabHandle h = new BrowserTabHandle();
        manager.bindTabHandle("sess-A", h);
        final java.util.concurrent.CountDownLatch enteredScope = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseScope = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch hardInterrupted = new java.util.concurrent.CountDownLatch(1);
        BrowserTool slowTailTool = new BrowserTool(manager, h) {
            @Override public ToolResult execute(JsonObject args) {
                try {
                    session.withHandle(h, () -> {
                        enteredScope.countDown();
                        try { releaseScope.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return null;
                    });
                } catch (Exception e) { return ToolResult.error(e.getMessage()); }
                // 出了页锁临界区（AbortTicket 的 CallScope 已 finished），接着卡在慢回读/收尾里
                try { Thread.sleep(5000); }
                catch (InterruptedException cancelled) { hardInterrupted.countDown(); return ToolResult.error("已硬中断"); }
                return ToolResult.success("自然结束（不应走到这里）");
            }
        };
        Future<ToolResult> future = pool.submit(() -> slowToolExecute(slowTailTool));
        assertTrue(enteredScope.await(3, TimeUnit.SECONDS));
        BrowserSteerAbort.cancelBrowserFutures(Collections.singletonList(future), Collections.<com.minion.core.tools.Tool>singletonList(slowTailTool));
        releaseScope.countDown();
        assertTrue("到软退出窗口后仍用 f.cancel(true) 打断未完成的 Future，不等它 5 秒自然结束", hardInterrupted.await(2, TimeUnit.SECONDS));
        assertTrue("Future 已被 cancel", future.isCancelled() || future.isDone());
    }

    private static ToolResult slowToolExecute(BrowserTool tool) { return tool.execute(new JsonObject()); }

    /**
     * P1-2：按句柄 A 请求中止，绝不把别的句柄的活跃 CallScope 标中止。
     * 严格隔离下两个对话各有各的专属页签（不会再落到同一张共用页签上），所以分两段验：
     * 另一个对话的调用在飞时只中止 A；同一张专属页签上同一对话的两个句柄，按 A 请求中止不误伤同页的另一个句柄。
     */
    @Test public void handleAbortDoesNotMarkAnotherHandlesScopeAborted() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        String tabA = a.targetId(), tabB = b.targetId();
        assertNotEquals("严格隔离：两个对话各用各的专属页签", tabA, tabB);
        assertEquals("sess-A", session.leases().ownerOf(tabA));
        assertEquals("sess-B", session.leases().ownerOf(tabB));
        // 另一个对话 B 的调用在飞（外层），A 的调用进来了（内层）：按句柄 A 请求中止，只中止 A
        session.withHandle(b, () -> {
            session.withHandle(a, () -> {
                BrowserSession.AbortTicket ticket = session.requestAbortForHandle(a, "只中止句柄 A");
                assertEquals("只看着 A 的那一次调用", 1, ticket.count());
                try { session.checkWait(false); fail("句柄 A 自己的 scope 应该已被标记中止"); }
                catch (BrowserSession.BrowserActionAborted expected) { /* A 自己被中止 */ }
                return null;
            });
            try { session.checkWait(false); }
            catch (java.io.IOException wrong) { throw new IllegalStateException("另一个对话的 scope 被误伤中止", wrong); }
            return null;
        });
        // 同一张专属页签上、同一对话的两个句柄：按句柄 A 请求中止，同页的另一个句柄的 scope 不被误伤
        BrowserTabHandle a2 = new BrowserTabHandle();
        manager.bindTabHandle("sess-A", a2);
        session.bindHandleAndLease(a2, tabA);
        session.withHandle(a, () -> {
            session.withHandle(a2, () -> {
                BrowserSession.AbortTicket ticket = session.requestAbortForHandle(a, "只中止句柄 A");
                assertEquals("只看着句柄 A 的那一次调用（同一个对话的另一个句柄不算）", 1, ticket.count());
                try { session.checkWait(false); }
                catch (java.io.IOException wrong) { throw new IllegalStateException("同一页上另一个句柄的 scope 被误伤中止", wrong); }
                return null;
            });
            try { session.checkWait(false); fail("外层句柄 A 自己的 scope 应该已被标记中止"); }
            catch (BrowserSession.BrowserActionAborted expected) { /* A 自己被中止 */ }
            return null;
        });
        assertEquals("中止没有动任何租约", "sess-A", session.leases().ownerOf(tabA));
        assertEquals("中止没有动任何租约", "sess-B", session.leases().ownerOf(tabB));
    }

    @Test public void whenTheBrowserCannotStopLoadingTheAbortStillEndsTheWait() throws Exception {
        FakeBrowserCdp oldKernel = new FakeBrowserCdp("P1") {
            @Override public boolean notify(String sessionId, String method, JsonObject params) { throw new IllegalStateException("老内核不认这条命令"); }
        };
        BrowserSession old = oldKernel.session();
        try {
            old.navigationWaitMs = 8000;
            FakeBrowserCdp.Page slow = oldKernel.pages.get("P1");
            slow.readyState = "loading";
            slow.evaluateDelayMs = 50;
            Future<ToolResult> opening = pool.submit(() -> new BrowserTool(FakeBrowserCdp.manager(old)).execute(open("http://oa.corp/slow")));
            until(() -> oldKernel.commandsOn("S-P1", "Runtime.evaluate") >= 2, "在等页面加载");
            old.requestAbortTab("P1", "测试：运行中引导");
            ToolResult cut = opening.get(3, TimeUnit.SECONDS);
            assertTrue(cut.output, cut.output.contains("interrupted_loading"));
        } finally { old.close(); }
    }
}
