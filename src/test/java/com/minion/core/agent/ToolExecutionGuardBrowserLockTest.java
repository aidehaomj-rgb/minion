package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserCallContext;
import com.minion.core.tools.browser.BrowserLockPolicy;
import com.minion.core.tools.plugin.BrowserConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 浏览器调用在执行守卫里怎么上锁（浏览器对标优化 P0-2，2026-12-25）。
 * browser.lockMode=tabStripe 且连的是浏览器级端点（扁平模式）：读动作不占锁，写动作按页签分 16 条带——
 * 不同页签并行、同一个页签有界等待（等不到回结构化的 TAB_BUSY，不说「去停掉别的对话」）；
 * globalLegacy、或者直连模式，回到 2.4.40 那一把全局锁和原来那句话。不弹窗、不连浏览器。
 */
public class ToolExecutionGuardBrowserLockTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String TAB_BUSY = "TAB_BUSY", LEGACY_BUSY = "浏览器正在被另一会话使用";

    /** 占着锁的工具：进来记一声，然后等测试放行 */
    private static final class Held implements Tool {
        final String name;
        final boolean readOnly;
        /** true = 占着锁直到测试放行；false = 进来记一声就返回 */
        final boolean hold;
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger runs = new AtomicInteger();
        final AtomicBoolean sawReadOnlyMark = new AtomicBoolean();
        Held(String name, boolean readOnly) { this(name, readOnly, false); }
        Held(String name, boolean readOnly, boolean hold) { this.name = name; this.readOnly = readOnly; this.hold = hold; }
        @Override public String name() { return name; }
        @Override public String description() { return "浏览器锁夹具"; }
        @Override public JsonObject schema() { return new JsonObject(); }
        @Override public boolean isReadOnly(JsonObject args) { return readOnly; }
        @Override public ToolResult execute(JsonObject args) throws Exception {
            runs.incrementAndGet();
            sawReadOnlyMark.set(BrowserCallContext.readOnly());
            entered.countDown();
            if (hold) release.await(10, TimeUnit.SECONDS);
            return ToolResult.success("done");
        }
    }

    private Workspace ws;
    private BrowserConfig config;
    private ExecutorService pool;

    @Before public void setUp() throws Exception {
        ws = new Workspace(tmp.newFolder("ws").toString());
        config = new BrowserConfig();
        BrowserLockPolicy.attached(config, true);   // 默认口径：扁平模式 + tabStripe
        pool = Executors.newFixedThreadPool(4);
    }

    @After public void tearDown() {
        pool.shutdownNow();
        BrowserLockPolicy.attached(null, false);   // 还回「没连上」的全局口径，不留给后面的测试类
    }

    private ToolExecutionGuard conversation() { return new ToolExecutionGuard(ws, false); }

    /** 条带键：问守卫自己的方法。没带 targetId、也没接句柄时是 "session:<守卫标识>"，标识哈希每次运行都可能不同 */
    private static String stripeKey(ToolExecutionGuard guard) {
        try {
            java.lang.reflect.Method key = ToolExecutionGuard.class.getDeclaredMethod("browserStripeKey", JsonObject.class);
            key.setAccessible(true);
            return (String) key.invoke(guard, call("click", null));
        } catch (ReflectiveOperationException problem) { throw new AssertionError(problem); }
    }

    /** 条带号：和守卫里 BROWSER_STRIPES[(键.hashCode()&0x7fffffff)%条带数] 同一算式 */
    private static int stripeOf(ToolExecutionGuard guard) {
        try {
            java.lang.reflect.Field count = ToolExecutionGuard.class.getDeclaredField("BROWSER_LOCK_STRIPES");
            count.setAccessible(true);
            return (stripeKey(guard).hashCode() & 0x7fffffff) % count.getInt(null);
        } catch (ReflectiveOperationException problem) { throw new AssertionError(problem); }
    }

    /** 新建一个条带号与本对话不同的对话。挑不到说明新对话全都和本对话落在同一条带上——键没有跟着对话走 */
    private ToolExecutionGuard anotherConversationOffTheStripeOf(ToolExecutionGuard mine) {
        int mineStripe = stripeOf(mine);
        for (int attempt = 0; attempt < 64; attempt++) {
            ToolExecutionGuard candidate = conversation();
            if (stripeKey(candidate).equals(stripeKey(mine))) continue;
            if (stripeOf(candidate) != mineStripe) return candidate;
        }
        fail("挑不到条带号不同于本对话（条带 " + mineStripe + "，键 " + stripeKey(mine) + "）的对话：不带 targetId 的键没有跟着对话走");
        return null;
    }

    /** 已经返回的调用给出结果，没返回的说明还在等 */
    private static String settled(Future<ToolResult> call) {
        if (!call.isDone()) return "3 秒内没有返回";
        try { ToolResult result = call.get(); return (result.ok ? "ok，" : "未通过，") + result.output; }
        catch (Exception problem) { return problem.toString(); }
    }

    private static JsonObject call(String action, String targetId) {
        JsonObject args = new JsonObject();
        args.addProperty("action", action);
        if (targetId != null) args.addProperty("targetId", targetId);
        return args;
    }

    /** 占住一阵（毫秒）后自己放行的写调用 */
    private Future<ToolResult> hold(String targetId, long millis) {
        Held held = new Held("BrowserAction", false, true);
        return pool.submit(() -> {
            Thread worker = new Thread(() -> {
                try { Thread.sleep(millis); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                held.release.countDown();
            });
            worker.setDaemon(true); worker.start();
            try { return conversation().execute(held, call("click", targetId)); }
            finally { held.release.countDown(); }
        });
    }

    @Test public void writesOnDifferentTabsRunInParallel() throws Exception {
        long started = System.nanoTime();
        Future<ToolResult> one = hold("T1", 500), two = hold("T2", 500);
        assertTrue(one.get(5, TimeUnit.SECONDS).ok);
        assertTrue(two.get(5, TimeUnit.SECONDS).ok);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue("两个页签上的写调用并行：总耗时 " + elapsed + " 毫秒不该接近串行的 1000", elapsed < 900);
    }

    @Test public void theSameTabIsExclusiveAndTheSecondCallGetsTabBusyWithoutBeingExecuted() throws Exception {
        Held holder = new Held("BrowserAction", false, true);
        Future<ToolResult> holding = pool.submit(() -> conversation().execute(holder, call("click", "T1")));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        Held rival = new Held("BrowserAction", false);
        long started = System.nanoTime();
        ToolResult busy = conversation().execute(rival, call("type", "T1"));
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertFalse(busy.ok);
        assertTrue("等不到就是没执行", busy.noSideEffect);
        assertTrue(busy.output, busy.output.contains(TAB_BUSY));
        assertTrue(busy.output, busy.output.contains("该标签页正忙"));
        assertTrue("不说「去停掉占用浏览器的会话」：" + busy.output, !busy.output.contains("停止占用") && !busy.output.contains("另一会话使用"));
        assertTrue(busy.output, new com.google.gson.JsonParser().parse(busy.output).getAsJsonObject().get("retryAfterMs").getAsInt() > 0);
        assertTrue("等了有界的一会儿（约 2 秒），不是立刻放弃也不是无限等：" + waited, waited >= 1500 && waited < 4000);
        assertEquals("被挡下的那一次没有执行", 0, rival.runs.get());
        holder.release.countDown();
        assertTrue(holding.get(3, TimeUnit.SECONDS).ok);
    }

    @Test public void readOnlyCallsTakeNoLockSoTheyAreNotBlockedByAWriteOnTheSameTab() throws Exception {
        Held holder = new Held("BrowserAction", false, true);
        Future<ToolResult> holding = pool.submit(() -> conversation().execute(holder, call("click", "T1")));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        Held reader = new Held("BrowserAction", true);
        long started = System.nanoTime();
        ToolResult read = pool.submit(() -> conversation().execute(reader, call("status", "T1"))).get(3, TimeUnit.SECONDS);
        assertTrue(read.ok);
        assertTrue("写调用还占着，读调用已经做完", holder.entered.getCount() == 0 && !holding.isDone());
        assertTrue("只读的标记告诉了会话", reader.sawReadOnlyMark.get());
        assertFalse("跑完还原，不留给后面的调用", BrowserCallContext.readOnly());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1500);
        holder.release.countDown();
        holding.get(3, TimeUnit.SECONDS);
    }

    @Test public void scrollPaginateAndManualTakeoverCountAsWrites() throws Exception {
        Held holder = new Held("BrowserAction", false, true);
        Future<ToolResult> holding = pool.submit(() -> conversation().execute(holder, call("click", "T1")));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        try {
            for (String action : new String[]{"scroll", "paginate", "manual_takeover"}) {
                ToolResult busy = conversation().execute(new Held("BrowserAction", true), call(action, "T1"));
                assertFalse(action, busy.ok);
                assertTrue(action + " 按写调用上条带：" + busy.output, busy.output.contains(TAB_BUSY));
            }
        } finally { holder.release.countDown(); holding.get(3, TimeUnit.SECONDS); }
    }

    @Test public void withoutATargetIdTheStripeFollowsTheConversation() throws Exception {
        Held mine = new Held("BrowserAction", false, true);
        ToolExecutionGuard mineGuard = conversation();
        Future<ToolResult> holding = pool.submit(() -> mineGuard.execute(mine, call("click", null)));
        assertTrue("本对话的写调用进入工具", mine.entered.await(3, TimeUnit.SECONDS));
        Held other = new Held("BrowserAction", false);
        // 另一个对话（各用各的页签）：不带 targetId 也并行。条带固定 16 条、按键取模选带，两个对话有机会撞在同一条带上
        //（设计允许：撞上了就是有界等待 + TAB_BUSY）；这里验的是键跟着对话走，所以另一个对话挑在别的条带上
        ToolExecutionGuard otherGuard = anotherConversationOffTheStripeOf(mineGuard);
        Future<ToolResult> otherCall = pool.submit(() -> otherGuard.execute(other, call("click", null)));
        assertTrue("另一个对话（条带 " + stripeOf(otherGuard) + "，本对话条带 " + stripeOf(mineGuard)
                + "）不带 targetId 的写调用该并行进入工具，实际：" + settled(otherCall), other.entered.await(3, TimeUnit.SECONDS));
        // 同一个对话里挤在同一个页签上的：有界等待
        ToolResult busy = mineGuard.execute(new Held("BrowserAction", false), call("click", null));
        assertFalse(busy.ok);
        assertTrue(busy.output, busy.output.contains(TAB_BUSY));
        mine.release.countDown();
        assertTrue(holding.get(3, TimeUnit.SECONDS).ok);
        assertTrue(otherCall.get(3, TimeUnit.SECONDS).ok);
    }

    /** P2-3：没带显式 targetId 时按句柄实际绑定的 targetId 解析条带（跨守卫实例同一页互斥、TAB_BUSY 带真实 targetId），显式 targetId 优先 */
    @Test public void handleBoundTargetIsUsedForStripeAndTabBusyReceiptWhenArgsOmitTargetId() throws Exception {
        ToolExecutionGuard g1 = conversation(), g2 = conversation();
        g1.browserHandleTarget(() -> "T-HANDLE");
        g2.browserHandleTarget(() -> "T-HANDLE");
        Held holder = new Held("BrowserAction", false, true);
        Future<ToolResult> holding = pool.submit(() -> g1.execute(holder, call("click", null)));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        Held rival = new Held("BrowserAction", false);
        ToolResult busy = g2.execute(rival, call("type", null));
        assertFalse(busy.ok);
        assertTrue(busy.output, busy.output.contains(TAB_BUSY));
        assertEquals("T-HANDLE", new com.google.gson.JsonParser().parse(busy.output).getAsJsonObject().get("targetId").getAsString());
        assertEquals(0, rival.runs.get());
        // 显式 targetId 优先于句柄绑定：另一个页签上的写不被这条带挡住
        g2.browserHandleTarget(() -> "T-HANDLE");
        Future<ToolResult> otherTab = pool.submit(() -> g2.execute(new Held("BrowserAction", false), call("click", "T-OTHER")));
        assertTrue(otherTab.get(2, TimeUnit.SECONDS).ok);
        holder.release.countDown();
        assertTrue(holding.get(3, TimeUnit.SECONDS).ok);
    }

    @Test public void globalLegacyKeepsOneLockForTheWholeBrowser() throws Exception {
        config.lockMode = "globalLegacy";
        // 旧口径下连「读」都抢全局锁：别的页签上的写调用也要等
        Held holder = new Held("BrowserAction", true, true);
        Future<ToolResult> holding = pool.submit(() -> conversation().execute(holder, call("status", "T1")));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        ToolResult busy = conversation().execute(new Held("BrowserAction", false), call("click", "T2"));
        assertFalse(busy.ok);
        assertTrue("还是 2.4.40 那句话：" + busy.output, busy.output.contains(LEGACY_BUSY));
        assertFalse(busy.output, busy.output.contains(TAB_BUSY));
        holder.release.countDown();
        assertTrue(holding.get(3, TimeUnit.SECONDS).ok);
    }

    @Test public void directModeForcesTheGlobalLockEvenIfTabStripeIsConfigured() throws Exception {
        BrowserLockPolicy.attached(config, false);   // 直连（单页面的调试端点）：切页签要断开重连，绝不能并发
        Held holder = new Held("BrowserAction", true, true);
        Future<ToolResult> holding = pool.submit(() -> conversation().execute(holder, call("status", "T1")));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        ToolResult busy = conversation().execute(new Held("BrowserAction", false), call("click", "T2"));
        assertFalse(busy.ok);
        assertTrue(busy.output, busy.output.contains(LEGACY_BUSY));
        holder.release.countDown();
        assertTrue(holding.get(3, TimeUnit.SECONDS).ok);
    }

    @Test public void fileToolsAreNeverHeldByTheBrowserStripes() throws Exception {
        Held holder = new Held("BrowserAction", false, true);
        Future<ToolResult> holding = pool.submit(() -> conversation().execute(holder, call("click", "T1")));
        assertTrue(holder.entered.await(3, TimeUnit.SECONDS));
        Held file = new Held("Python", false);
        assertEquals("done", conversation().execute(file, new JsonObject()).output);
        holder.release.countDown();
        holding.get(3, TimeUnit.SECONDS);
    }
}
