package com.minion.core.tools.browser;

import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * Chrome 页签摘要的只读快照（浏览器对标 P0-5）：清单在它自己的守护线程上加载，读的人只拿 volatile 快照——加载卡在会话的锁上、
 * 卡在 I/O 上都不等；加载时来的催促合并成紧跟的一次；面板看不见就停；失败时留着上一份好清单、连续失败才说拿不到。不要 Chrome。
 */
public class TabSummaryCacheTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 可以卡住、可以失败、可以换答案的加载器 */
    private static final class Gate implements TabSummaryCache.Loader {
        final AtomicInteger calls = new AtomicInteger();
        volatile List<String[]> answer = rows(new String[][]{{"T-1", "首页", "http://a/"}});
        /** 不为 null：每次加载都先等它 */
        volatile CountDownLatch gate;
        volatile IOException failure;
        volatile RuntimeException crash;
        @Override public List<String[]> load() throws IOException {
            calls.incrementAndGet();
            CountDownLatch wait = gate;
            if (wait != null) {
                try { wait.await(20, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            if (failure != null) throw failure;
            if (crash != null) throw crash;
            return answer;
        }
    }

    private static List<String[]> rows(String[][] data) {
        List<String[]> out = new ArrayList<String[]>();
        for (String[] row : data) out.add(row.clone());
        return out;
    }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("等不到：" + what);
    }

    /** 催一次刷新，等加载真的发生过、缓存线程把结果处理完 */
    private static void refreshAndSettle(TabSummaryCache cache, Gate loader) throws Exception {
        int before = loader.calls.get();
        cache.refresh();
        eventually("刷新发生", () -> loader.calls.get() > before);
        Thread.sleep(150);
    }

    private static void eventually(Callable<Boolean> condition) throws Exception { eventually("条件成立", condition); }

    private static List<Thread> cacheThreads() {
        List<Thread> out = new ArrayList<Thread>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) if ("minion-browser-tabs".equals(thread.getName())) out.add(thread);
        return out;
    }

    /** 加载卡住（模型拿着会话的锁、或者端口不应答）的时候，读的人拿到的还是上一份快照，而且立刻返回 */
    @Test public void readersGetTheLastSnapshotAtOnceWhileALoadIsStuck() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        assertEquals("从没加载过：空清单", 0, cache.rows().size());
        assertFalse("从没加载过：不能当依据", cache.snapshot().known(System.currentTimeMillis(), 60000L));
        loader.gate = new CountDownLatch(1);
        cache.start();
        long started = System.nanoTime();
        assertEquals("第一次加载卡着：读到的还是空清单", 0, cache.rows().size());
        assertTrue("首次空快照也要立刻返回", (System.nanoTime() - started) / 1_000_000L < 50L);
        loader.gate.countDown();
        eventually("第一份清单", () -> cache.rows().size() == 1);
        assertTrue("刷新成功过的清单在保鲜期内算数", cache.snapshot().known(System.currentTimeMillis(), 60000L));

        loader.answer = rows(new String[][]{{"T-1", "首页", "http://a/"}, {"T-2", "第二页", "http://b/"}});
        loader.gate = new CountDownLatch(1);
        int before = loader.calls.get();
        cache.refresh();
        eventually("加载器又被调到", () -> loader.calls.get() > before);
        long at = System.nanoTime();
        List<String[]> rows = cache.rows();
        TabSummaryCache.Snapshot snapshot = cache.snapshot();
        long elapsedMs = (System.nanoTime() - at) / 1_000_000L;
        assertTrue("读取不该等正在加载的那一把：" + elapsedMs + "ms", elapsedMs < 50L);
        assertEquals("读到的是上一份清单", 1, rows.size());
        assertEquals("T-1", rows.get(0)[0]);
        assertEquals(1, snapshot.rows().size());

        loader.gate.countDown();
        eventually("新清单换上来", () -> cache.rows().size() == 2);
        cache.stop();
        eventually("停了之后线程退出", () -> !cache.workerAlive());
    }

    @Test public void requestsThatArriveDuringALoadCollapseIntoASingleFollowUp() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        loader.gate = new CountDownLatch(1);
        cache.start();
        eventually("第一次加载开始", () -> loader.calls.get() == 1);
        for (int i = 0; i < 50; i++) cache.refresh();
        Thread.sleep(150);
        assertEquals("加载卡着的时候不并发再起", 1, loader.calls.get());
        loader.gate.countDown();
        eventually("卡着的那次完成之后只补一次", () -> loader.calls.get() == 2);
        Thread.sleep(400);
        assertEquals("50 次催促合并成紧跟的 1 次", 2, loader.calls.get());
        cache.stop();
        eventually("线程退出", () -> !cache.workerAlive());
    }

    @Test public void stoppingEndsTheRefreshingKeepsTheLastSnapshotAndIgnoresFurtherRequests() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        cache.start();
        eventually("第一份清单", () -> cache.rows().size() == 1);
        Thread thread = cacheThreads().get(0);
        assertTrue("守护线程", thread.isDaemon());
        cache.stop();
        eventually("线程退出", () -> !cache.workerAlive());
        int calls = loader.calls.get();
        cache.refresh();
        Thread.sleep(200);
        assertEquals("停了之后催也不加载", calls, loader.calls.get());
        assertEquals("快照留着", 1, cache.rows().size());
        cache.start();   // 面板又看得见了：接着刷
        eventually("重新开始之后又刷新", () -> loader.calls.get() > calls);
        assertTrue("始终只有一条缓存线程", cacheThreads().size() <= 1);
        cache.stop();
        eventually("线程退出", () -> !cache.workerAlive());
    }

    @Test public void aLoadStuckAcrossStopAndStartDoesNotStarveTheNewRefresh() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        CountDownLatch stuck = new CountDownLatch(1);
        loader.gate = stuck;
        cache.start();
        eventually("第一次加载卡住", () -> loader.calls.get() == 1);
        cache.stop();
        loader.gate = null;                 // 新的那一代不该等这道门
        cache.start();
        eventually("不等卡着的旧加载，新线程已经刷出清单", () -> cache.rows().size() == 1);
        cache.stop();
        stuck.countDown();                  // 旧加载这时候才回来：它的结果不要，线程直接退
        eventually("两条线程都退出", () -> cacheThreads().isEmpty());
        assertEquals("旧加载迟到的结果没有覆盖清单", 1, cache.rows().size());
    }

    /** 失败时留着上一份好清单（偶发失败不至于把下拉框清空）；一串失败才说拿不到；原因只报第一条 */
    @Test public void failuresKeepTheLastGoodListThenMarkItUnavailableAndReportTheReasonOnce() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        cache.start();
        eventually("第一份清单", () -> cache.rows().size() == 1);
        final List<String> problems = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger changed = new AtomicInteger();
        cache.setListener((source, different, problem) -> {
            if (problem != null) problems.add(problem);
            if (different) changed.incrementAndGet();
        });
        loader.failure = new IOException("Chrome 调试端口不可用");
        refreshAndSettle(cache, loader);
        assertEquals("偶发一次失败：清单还留着、照旧可用", 1, cache.rows().size());
        assertTrue(cache.snapshot().available());
        refreshAndSettle(cache, loader);
        refreshAndSettle(cache, loader);
        assertFalse("连续失败三次：说拿不到", cache.snapshot().available());
        assertEquals("一串失败只报第一条原因", 1, problems.size());
        assertEquals("Chrome 调试端口不可用", problems.get(0));
        assertFalse("拿不到的清单不能当依据", cache.snapshot().known(System.currentTimeMillis(), 60000L));
        loader.failure = null;
        refreshAndSettle(cache, loader);
        assertTrue("恢复", cache.snapshot().available() && cache.snapshot().known(System.currentTimeMillis(), 60000L));
        assertEquals("恢复之后没有多报", 1, problems.size());
        int settled = changed.get();
        refreshAndSettle(cache, loader);
        assertEquals("清单没变不报「变了」", settled, changed.get());
        cache.stop();
    }

    @Test public void aLoaderThatCrashesIsHandledLikeAFailure() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        cache.start();
        eventually("第一份清单", () -> cache.rows().size() == 1);
        final List<String> problems = Collections.synchronizedList(new ArrayList<String>());
        cache.setListener((source, different, problem) -> { if (problem != null) problems.add(problem); });
        loader.crash = new IllegalStateException("清单不是 JSON");
        refreshAndSettle(cache, loader);
        eventually(() -> !problems.isEmpty());
        assertEquals("清单不是 JSON", problems.get(0));
        assertEquals("上一份清单还在", 1, cache.rows().size());
        cache.stop();
    }

    @Test public void resetDropsTheSnapshotSoNothingIsJudgedAgainstAStaleList() throws Exception {
        Gate loader = new Gate();
        TabSummaryCache cache = new TabSummaryCache(loader);
        cache.start();
        eventually("第一份清单", () -> cache.rows().size() == 1);
        cache.reset();
        assertEquals("换会话：清单从没加载过的状态重新来", 0, cache.rows().size());
        assertEquals(0L, cache.snapshot().loadedAtMs());
        assertEquals(0L, cache.snapshot().loadSeq());
        eventually("紧接着重新加载", () -> cache.rows().size() == 1);
        cache.stop();
    }

    /** 快照带本次加载开始时的原子 loadSeq（严格大于目标切换时记下的 currentLoadEpoch 才算切换后开始加载的，且不靠墙钟毫秒粒度） */
    @Test public void snapshotLoadSeqAdvancesStrictlyForEachNewLoad() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger version = new java.util.concurrent.atomic.AtomicInteger(1);
        TabSummaryCache cache = new TabSummaryCache(() -> Arrays.asList(new String[][]{{"T-" + version.get(), "t", "u"}}));
        cache.start();
        eventually("第一次加载", () -> cache.snapshot().available() && cache.rows().size() == 1);
        long firstSeq = cache.snapshot().loadSeq();
        assertTrue(firstSeq > 0);
        long epochAtSwitch = cache.currentLoadEpoch();
        assertEquals("第一次加载的快照序号不大于切换时记的 epoch（不会被误当新清单）", true, firstSeq <= epochAtSwitch);
        version.set(2);
        cache.refresh();
        eventually("第二次加载", () -> cache.snapshot().loadSeq() > epochAtSwitch && "T-2".equals(cache.rows().get(0)[0]));
        assertTrue(cache.snapshot().loadSeq() > firstSeq);
        cache.stop();
    }

    @Test public void snapshotsAreImmuneToLaterEditsOfTheLoadersArrays() throws Exception {
        String[][] shared = {{"T-1", "首页", "http://a/"}};
        TabSummaryCache cache = new TabSummaryCache(() -> Arrays.asList(shared));
        cache.start();
        eventually("第一份清单", () -> cache.rows().size() == 1);
        shared[0][1] = "被别人改了";
        assertEquals("快照里是拷贝", "首页", cache.rows().get(0)[1]);
        try { cache.rows().clear(); fail("快照不可改"); }
        catch (UnsupportedOperationException unmodifiable) { /* 就是它 */ }
        cache.stop();
    }

    @Test public void onlyPagesAreKeptAndMissingFieldsBecomeEmpty() {
        List<String[]> pages = TabSummaryCache.parsePages("[{\"type\":\"page\",\"id\":\"p1\",\"title\":\"首页\",\"url\":\"http://a/\"},"
                + "{\"type\":\"iframe\",\"id\":\"f1\"},{\"type\":\"page\",\"id\":\"p2\"},{\"type\":\"service_worker\",\"id\":\"w1\"},\"不是对象\"]");
        assertEquals(2, pages.size());
        assertArrayEquals(new String[]{"p1", "首页", "http://a/"}, pages.get(0));
        assertArrayEquals(new String[]{"p2", "", ""}, pages.get(1));
        assertTrue(TabSummaryCache.parsePages("[]").isEmpty());
    }

    /** 面板用的加载器：配置里没有 Chrome 路径时读会话自己的清单（测试里的固定注入会话）；没会话、端口上没有 Chrome 都是空清单，不启动 */
    @Test public void thePanelLoaderFallsBackToTheSessionAndNeverLaunchesChrome() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        String noChrome = Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString();
        BrowserSession fake = new BrowserSession(new ChromeLauncher(noChrome, 1, tmp.getRoot().toPath(), false, 1000), new CdpClient(1000, 1000)) {
            @Override public List<String[]> tabSummaries() {
                reads.incrementAndGet();
                return Arrays.asList(new String[][]{{"T-1", "首页", "http://a/"}});
            }
        };
        BrowserManager fixed = BrowserManager.ofSession(fake);
        List<String[]> listed = TabSummaryCache.panelLoader(() -> fixed).load();
        assertEquals(1, listed.size());
        assertEquals("走的是会话的页签清单", 1, reads.get());
        assertTrue("没有会话：空清单", TabSummaryCache.panelLoader(() -> BrowserManager.ofSession(null)).load().isEmpty());
        assertTrue("没有管理器：空清单", TabSummaryCache.panelLoader(() -> null).load().isEmpty());

        int freePort;
        try (ServerSocket free = new ServerSocket(0)) { freePort = free.getLocalPort(); }
        BrowserConfig config = new BrowserConfig();
        config.path = noChrome; config.port = freePort; config.headless = true; config.timeoutMs = 1000;
        BrowserManager configured = new BrowserManager(config);
        try {
            // P2-2：端口没监听属于 /json IO 失败，必须抛出失败让缓存走「保留旧快照 + 3 次宽限」，不再吞成成功的空清单
            try {
                TabSummaryCache.panelLoader(() -> configured).load();
                fail("端口没有 Chrome 监听时 pagesJson 的 IOException 应当向上抛，不当成成功的空清单");
            } catch (IOException expected) { /* 预期 */ }
        } finally { configured.shutdown(); }
        assertNull("读清单不会把浏览器会话建出来", configured.existingSession());
    }

    /** P2-2：reset 递增代次——切会话前发出、还没回来的在飞加载结果绝不能回填进新会话的快照 */
    @Test public void inFlightLoadFromBeforeResetCannotRepublishOldSessionRows() throws Exception {
        final java.util.concurrent.CountDownLatch firstEntered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        TabSummaryCache cache = new TabSummaryCache(() -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                firstEntered.countDown();
                try { releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return Arrays.asList(new String[][]{{"T-OLD", "旧会话页", "http://old/"}});
            }
            return Arrays.asList(new String[][]{{"T-NEW", "新会话页", "http://new/"}});
        });
        cache.start();
        assertTrue(firstEntered.await(3, java.util.concurrent.TimeUnit.SECONDS));
        cache.reset();
        eventually("新会话的清单已经由新代次加载", () -> cache.rows().size() == 1 && "T-NEW".equals(cache.rows().get(0)[0]));
        releaseFirst.countDown();
        Thread.sleep(200);
        assertEquals("旧代次迟到的清单被丢弃", "T-NEW", cache.rows().get(0)[0]);
        assertEquals("http://new/", cache.rows().get(0)[2]);
        cache.stop();
    }
}
