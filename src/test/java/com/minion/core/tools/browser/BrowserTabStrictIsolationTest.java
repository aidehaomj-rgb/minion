package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 不同对话的浏览器页签严格隔离（2026-12-30）：从工具入口（Browser / BrowserAction / BrowserEval / BrowserScreenshot / BrowserDebug）
 * 走一遍——别的对话的专属页签任何动作都做不了、也发不出任何命令；并发交错下两个对话的动作不串页；对话结束后它的页签不被继承、只能显式认领；
 * 租约在等页签锁的时候被放掉，下一次调用在动作下发前被挡住；开关关掉完整回退。内存里的假浏览器，不连网络、不弹窗口。
 */
public class BrowserTabStrictIsolationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private FakeBrowserCdp fake;
    private BrowserSession session;
    private BrowserManager manager;
    private Workspace workspace;
    private Path root;

    @Before public void setUp() throws Exception {
        root = tmp.newFolder("ws").toPath();
        workspace = new Workspace(root.toString());
        fake = new FakeBrowserCdp("P1");
        session = fake.session();
        manager = FakeBrowserCdp.manager(session);
    }

    @After public void tearDown() { session.close(); }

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

    private ToolResult open(BrowserTabHandle handle, String url) {
        return new BrowserTool(manager, handle).execute(json("action", "open", "url", url));
    }

    private ToolResult status(BrowserTabHandle handle) { return new BrowserTool(manager, handle).execute(json("action", "status")); }

    private BrowserActionTool action(BrowserTabHandle handle) { return new BrowserActionTool(manager, workspace, handle, null); }

    /** 那个页签的 CDP 会话上收到过几条命令 */
    private int commandsOn(String targetId) {
        int n = 0;
        String prefix = "S-" + targetId + "|";
        for (String c : fake.commands) if (c.startsWith(prefix)) n++;
        return n;
    }

    /** 那个页签的 CDP 会话上收到过几条求值 */
    private int evaluatesOn(String targetId) {
        int n = 0;
        String prefix = "S-" + targetId + ">";
        for (String e : fake.expressions) if (e.startsWith(prefix)) n++;
        return n;
    }

    private static void assertRefusedWithoutSideEffects(String what, ToolResult r) {
        assertFalse(what + " 不该做成：" + r.output, r.ok);
        assertTrue(what + " 挡回去的是「没执行」：" + r.output, r.noSideEffect);
        assertTrue(what + " 说的是页签隔离：" + r.output, r.output.contains("页签隔离"));
        assertTrue(what + " 说了未执行：" + r.output, r.output.contains("未执行"));
    }

    private static void assertStaleRefused(String tool, ToolResult r, BrowserTabHandle handle) {
        assertRefusedWithoutSideEffects(tool + "：句柄指着别人的页签", r);
        assertTrue(r.output, r.output.contains("句柄已解绑"));
        assertFalse(tool + "：句柄已解绑", handle.bound());
    }

    @Test public void anotherConversationsTabCannotBeTouchedThroughAnyToolEntryPoint() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        final String asTab = a.targetId(), bsTab = b.targetId();
        assertNotEquals(asTab, bsTab);
        FakeBrowserCdp.Page pageA = fake.pages.get(asTab);
        pageA.put("#submit", new FakeBrowserCdp.Element("提交"));
        int commandsBefore = commandsOn(asTab), evaluatesBefore = evaluatesOn(asTab);
        String urlBefore = pageA.url;
        long revBefore = pageA.rev.get();
        int clicksBefore = pageA.clicks.get(), pagesBefore = fake.pages.size();
        String bUrlBefore = fake.pages.get(bsTab).url;
        long bRevBefore = fake.pages.get(bsTab).rev.get();

        // 显式带着别人的 targetId 的动作：点击、输入、切换、关闭——全部挡回去
        BrowserActionTool bAction = action(b);
        ToolResult[] refused = {
                bAction.execute(json("action", "click", "selector", "#submit", "targetId", asTab, "expectedVersion", "v1", "receiptSelector", "#done")),
                bAction.execute(json("action", "type", "selector", "#submit", "value", "不该输进去", "targetId", asTab)),
                bAction.execute(json("action", "switch_tab", "targetId", asTab)),
                bAction.execute(json("action", "close_tab", "targetId", asTab)),
        };
        for (ToolResult r : refused) {
            assertRefusedWithoutSideEffects("显式指定别人的页签", r);
            assertTrue(r.output, r.output.contains("另一个对话的专属页签"));
        }
        assertEquals("B 的绑定没被动", bsTab, b.targetId());

        // 绕过租约表把句柄指到别人的页签上（面板旧下拉、别处直接改绑）：五个工具入口都挡回去，句柄解绑
        // （每一次都重新把句柄指过去：第一次被挡回去之后句柄就解绑了，后面的调用照理该落回自己的页签）
        b.bind(asTab);
        assertStaleRefused("Browser status", status(b), b);
        b.bind(asTab);
        assertStaleRefused("BrowserEval", new BrowserEvalTool(manager, b).execute(json("expression", "1+1")), b);
        b.bind(asTab);
        assertStaleRefused("BrowserScreenshot", new BrowserScreenshotTool(manager, workspace, null, null, null, b).execute(json("path", "shot.png")), b);
        b.bind(asTab);
        assertStaleRefused("BrowserDebug", new BrowserDebugTool(manager, b).execute(json("action", "page")), b);
        b.bind(asTab);
        assertStaleRefused("BrowserAction", action(b).execute(json("action", "status")), b);

        assertEquals("没有往 A 的页签上发任何命令", commandsBefore, commandsOn(asTab));
        assertEquals("没有往 A 的页签上发任何求值", evaluatesBefore, evaluatesOn(asTab));
        assertEquals("A 的页面地址没变", urlBefore, pageA.url);
        assertEquals("A 的页面没被改动", revBefore, pageA.rev.get());
        assertEquals("A 的页面上没有多点一下", clicksBefore, pageA.clicks.get());
        assertEquals("B 自己的页面也没被动", bUrlBefore, fake.pages.get(bsTab).url);
        assertEquals(bRevBefore, fake.pages.get(bsTab).rev.get());
        assertEquals("没有多开页签", pagesBefore, fake.pages.size());
        assertEquals("A 的租约没动", "sess-A", session.leases().ownerOf(asTab));
        assertEquals("B 的租约没动", "sess-B", session.leases().ownerOf(bsTab));
        assertEquals("A 的绑定没动", asTab, a.targetId());

        // B 重新发起：回到自己的专属页签
        ToolResult again = status(b);
        assertTrue(again.output, again.ok);
        assertEquals("回到自己的专属页签", bsTab, b.targetId());
        assertEquals("sess-B", session.leases().ownerOf(bsTab));
        assertEquals(2, session.leases().size());
    }

    @Test public void concurrentActionsFromTwoConversationsNeverCrossTabs() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://a.corp/work").ok);
        assertTrue(open(b, "http://b.corp/work").ok);
        final String asTab = a.targetId(), bsTab = b.targetId();
        assertNotEquals(asTab, bsTab);
        fake.pages.get(asTab).put("#a", new FakeBrowserCdp.Element("A"));
        fake.pages.get(bsTab).put("#b", new FakeBrowserCdp.Element("B"));
        final int rounds = 25, stealEvery = 5;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger aOk = new AtomicInteger(), bOk = new AtomicInteger(), stealsRefused = new AtomicInteger();
        final AtomicReference<String> problem = new AtomicReference<String>();
        Thread ta = new Thread(new Runnable() {
            @Override public void run() {
                try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                for (int i = 0; i < rounds; i++) {
                    ToolResult r = action(a).execute(json("action", "type", "selector", "#a", "value", "A" + i, "targetId", asTab));
                    if (r.ok) aOk.incrementAndGet(); else problem.compareAndSet(null, "A: " + r.output);
                }
            }
        });
        Thread tb = new Thread(new Runnable() {
            @Override public void run() {
                try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                for (int i = 0; i < rounds; i++) {
                    ToolResult r = action(b).execute(json("action", "type", "selector", "#b", "value", "B" + i, "targetId", bsTab));
                    if (r.ok) bOk.incrementAndGet(); else problem.compareAndSet(null, "B: " + r.output);
                    if (i % stealEvery == 0) {
                        ToolResult stolen = action(b).execute(json("action", "type", "selector", "#a", "value", "CROSS", "targetId", asTab));
                        if (!stolen.ok && stolen.noSideEffect && stolen.output.contains("另一个对话的专属页签")) stealsRefused.incrementAndGet();
                        else problem.compareAndSet(null, "偷页签: " + stolen.output);
                    }
                }
            }
        });
        ta.start();
        tb.start();
        start.countDown();
        ta.join(60000);
        tb.join(60000);
        assertFalse("线程还活着", ta.isAlive() || tb.isAlive());
        assertNull(String.valueOf(problem.get()), problem.get());
        assertEquals("A 自己的动作都落在自己的页签上", rounds, aOk.get());
        assertEquals("B 自己的动作都落在自己的页签上", rounds, bOk.get());
        assertEquals("每一次偷页签都被挡回去", (rounds + stealEvery - 1) / stealEvery, stealsRefused.get());
        assertEquals("B 的页签上没有 A 的选择器", 0, fake.evaluatesOn(bsTab, "\"#a\""));
        assertEquals("A 的页签上没有 B 的选择器", 0, fake.evaluatesOn(asTab, "\"#b\""));
        assertEquals("没有任何一条偷页签的输入落到 A 的页签上", 0, fake.evaluatesOn(asTab, "CROSS"));
        assertTrue("A 的页面被自己的动作改过", fake.pages.get(asTab).rev.get() >= rounds);
        assertTrue("B 的页面被自己的动作改过", fake.pages.get(bsTab).rev.get() >= rounds);
        assertEquals("sess-A", session.leases().ownerOf(asTab));
        assertEquals("sess-B", session.leases().ownerOf(bsTab));
        assertEquals(2, session.leases().size());
    }

    @Test public void twoConversationsRacingToClaimTheSameFreeTabLeaveExactlyOneOwner() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        final String asTab = a.targetId(), bsTab = b.targetId();
        fake.addPage("P9", "http://oa.corp/free");   // 谁也没租的页签：两个对话同时显式认领它
        assertNull(session.leases().ownerOf("P9"));
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger winners = new AtomicInteger(), refused = new AtomicInteger();
        final AtomicReference<String> winner = new AtomicReference<String>();
        Runnable[] racers = {
                new Runnable() { @Override public void run() { race(start, a, "sess-A", winners, refused, winner); } },
                new Runnable() { @Override public void run() { race(start, b, "sess-B", winners, refused, winner); } },
        };
        Thread ta = new Thread(racers[0]), tb = new Thread(racers[1]);
        ta.start();
        tb.start();
        start.countDown();
        ta.join(30000);
        tb.join(30000);
        assertEquals("只有一个对话认领到", 1, winners.get());
        assertEquals("另一个被挡回去", 1, refused.get());
        assertEquals("页签归赢的那个对话", winner.get(), session.leases().ownerOf("P9"));
        if ("sess-A".equals(winner.get())) {
            assertEquals("P9", a.targetId());
            assertEquals("输的对话绑定没被动", bsTab, b.targetId());
            assertEquals("sess-B", session.leases().ownerOf(bsTab));
        } else {
            assertEquals("P9", b.targetId());
            assertEquals("输的对话绑定没被动", asTab, a.targetId());
            assertEquals("sess-A", session.leases().ownerOf(asTab));
        }
        assertEquals(2, session.leases().size());
    }

    private void race(CountDownLatch start, BrowserTabHandle handle, String owner, AtomicInteger winners,
                      AtomicInteger refused, AtomicReference<String> winner) {
        try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        ToolResult r = action(handle).execute(json("action", "switch_tab", "targetId", "P9"));
        if (r.ok) { winners.incrementAndGet(); winner.set(owner); }
        else if (r.noSideEffect && r.output.contains("另一个对话的专属页签")) refused.incrementAndGet();
        else fail("认领同一个页签的结果不对：" + r.output);
    }

    @Test public void afterTheConversationEndsItsTabIsNotInheritedButCanBeClaimedExplicitly() throws Exception {
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        manager.releaseTabLease("sess-A");   // 对话关掉 / 删除：租约放开，页签本身不关
        assertNull("租约放开了", session.leases().ownerOf(asTab));
        assertFalse("句柄解绑", a.bound());
        assertEquals("页签本身没关", "http://oa.corp/a", fake.pages.get(asTab).url);
        assertEquals(0, session.leases().size());

        assertTrue(open(b, "http://oa.corp/b").ok);
        assertNotEquals("不继承别人放开的页签", asTab, b.targetId());
        assertNotEquals("也不落共用的默认页签", "P1", b.targetId());
        assertNull(session.leases().ownerOf(asTab));

        assertTrue(open(a, "http://oa.corp/a2").ok);
        assertNotEquals("原来的对话重新用：另建自己的页签", asTab, a.targetId());
        assertNotEquals(b.targetId(), a.targetId());
        String bsTab = b.targetId(), a2Tab = a.targetId();

        ToolResult claim = action(b).execute(json("action", "switch_tab", "targetId", asTab));
        assertTrue(claim.output, claim.ok);
        assertEquals("显式认领之后登记成本对话的专属页签", "sess-B", session.leases().ownerOf(asTab));
        assertNull("换页签就是换租约：原来那张让出来", session.leases().ownerOf(bsTab));
        assertEquals(asTab, b.targetId());

        ToolResult refused = action(a).execute(json("action", "click", "selector", "#x", "targetId", asTab, "expectedVersion", "v1", "receiptSelector", "#done"));
        assertRefusedWithoutSideEffects("认领之后原来的对话再动它", refused);
        assertTrue(refused.output, refused.output.contains("另一个对话的专属页签"));
        assertEquals("A 自己的绑定没被动", a2Tab, a.targetId());
        assertEquals(2, session.leases().size());
    }

    @Test public void aLeaseRevokedWhileTheTabLockIsHeldStopsTheWaitingCallBeforeAnythingIsSent() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        final String asTab = a.targetId();
        int commandsBefore = commandsOn(asTab), evaluatesBefore = evaluatesOn(asTab);
        final CountDownLatch holding = new CountDownLatch(1), proceed = new CountDownLatch(1);
        final AtomicBoolean ran = new AtomicBoolean();
        final AtomicReference<IOException> holderFailure = new AtomicReference<IOException>();
        Thread holder = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    session.onTab(asTab, "sess-A", new BrowserSession.TabCall<String>() {
                        @Override public String run() {
                            holding.countDown();
                            try { proceed.await(30, TimeUnit.SECONDS); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                            return "held";
                        }
                    });
                } catch (IOException e) { holderFailure.set(e); }
            }
        });
        holder.start();
        assertTrue("第一个调用已经拿到页签锁", holding.await(30, TimeUnit.SECONDS));
        manager.releaseTabLease("sess-A");   // 别的线程（对话结束 / 面板）把租约放掉了

        final AtomicReference<IOException> refused = new AtomicReference<IOException>();
        Thread waiter = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    session.onTab(asTab, "sess-A", new BrowserSession.TabCall<String>() {
                        @Override public String run() { ran.set(true); return "ran"; }
                    });
                } catch (IOException e) { refused.set(e); }
            }
        });
        waiter.start();
        proceed.countDown();
        holder.join(30000);
        waiter.join(30000);
        assertNull("拿锁的那次调用照常做完", holderFailure.get());
        assertFalse("等锁的那次调用：调用体没有执行", ran.get());
        IOException failure = refused.get();
        assertNotNull("等锁的那次调用被挡回去了", failure);
        assertTrue(String.valueOf(failure), failure instanceof BrowserSession.LeaseRefusal);
        assertTrue(failure.getMessage(), failure.getMessage().contains("页签隔离") && failure.getMessage().contains("在动作下发前") && failure.getMessage().contains("未执行"));
        assertEquals("没有多发一条命令", commandsBefore, commandsOn(asTab));
        assertEquals("没有多发一条求值", evaluatesBefore, evaluatesOn(asTab));
        assertNull(session.leases().ownerOf(asTab));
    }

    @Test public void aFailedSwitchRollsBackTheClaimAndLeavesNoHalfState() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        fake.addPage("P9", "http://blocked.corp/x");
        session.setPolicy(BrowserPolicy.parse(null, "http://blocked.corp", null));
        try {
            session.asToolOwner("sess-A", new java.util.concurrent.Callable<String>() {
                @Override public String call() throws IOException { return session.switchTab("P9", asTab); }
            });
            fail("站点策略不让去的页签不该切过去");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("未执行"));
        }
        assertNull("没切过去：认领撤回", session.leases().ownerOf("P9"));
        assertEquals("原来的租约还在", asTab, session.leases().targetOf("sess-A"));
        assertEquals("句柄没动", asTab, a.targetId());
        assertEquals(1, session.leases().size());
        ToolResult status = status(a);
        assertTrue(status.output, status.ok);
        assertEquals(asTab, a.targetId());
    }

    @Test public void autoCreateOffStillRefusesForeignTabsAndOnlyExplicitActionsCreateOne() throws Exception {
        manager.config().tabLeaseAutoCreate = false;
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        ToolResult first = open(a, "http://oa.corp/a");
        assertRefusedWithoutSideEffects("不自动新建时第一次调用", first);
        assertTrue(first.output, first.output.contains("tabLeaseAutoCreate=false"));
        assertFalse(a.bound());
        assertEquals("共用的默认页签没被导航", "about:blank", fake.pages.get("P1").url);
        assertEquals(1, fake.pages.size());
        ToolResult read = status(a);
        assertRefusedWithoutSideEffects("不自动新建时的只读调用", read);
        assertEquals(1, fake.pages.size());

        ToolResult created = action(b).execute(json("action", "new_tab", "value", "http://oa.corp/b"));
        assertTrue(created.output, created.ok);
        String bsTab = b.targetId();
        assertEquals("sess-B", session.leases().ownerOf(bsTab));

        ToolResult foreign = action(a).execute(json("action", "switch_tab", "targetId", bsTab));
        assertRefusedWithoutSideEffects("不自动新建不等于可以动别人的页签", foreign);
        assertTrue(foreign.output, foreign.output.contains("另一个对话的专属页签"));
        assertFalse(a.bound());

        ToolResult claim = action(a).execute(json("action", "switch_tab", "targetId", "P1"));
        assertTrue(claim.output, claim.ok);
        assertEquals("显式认领一个没被租的页签", "sess-A", session.leases().ownerOf("P1"));
        assertEquals("P1", a.targetId());
        assertNotEquals("被认领的页签不再当所有对话共用的默认页签", "P1", session.sharedDefaultTabId());
        assertNull(session.leases().ownerOf(session.sharedDefaultTabId()));
        assertTrue(status(a).ok);
        assertEquals("sess-B", session.leases().ownerOf(bsTab));
        assertEquals(2, session.leases().size());
    }

    @Test public void withEnforcementOffTheToolsGoBackToTheSharedTabAndTakeNoLeases() throws Exception {
        manager.config().tabLeaseEnforced = false;
        manager.config().tabLeaseAutoCreate = false;   // 两个都关：完整回到 2.4.40
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        assertEquals("都绑当时的默认页签", "P1", a.targetId());
        assertEquals("P1", b.targetId());
        assertEquals("后一个对话把同一个页签导航走了", "http://oa.corp/b", fake.pages.get("P1").url);
        assertEquals(0, session.leases().size());
        assertTrue(status(a).ok);
        assertTrue(action(b).execute(json("action", "switch_tab", "targetId", "P1")).ok);
        assertTrue(action(b).execute(json("action", "close_tab", "targetId", "P1")).ok);
        assertEquals(0, session.leases().size());
    }

    @Test public void withEnforcementOffButAutoCreateOnItIsThe2444BehaviourWithoutForeignRefusal() throws Exception {
        manager.config().tabLeaseEnforced = false;   // 紧急回退：只关强制，保留自动新建
        BrowserTabHandle a = conversation("sess-A"), b = conversation("sess-B");
        assertTrue(open(a, "http://oa.corp/a").ok);
        assertTrue(open(b, "http://oa.corp/b").ok);
        assertNotEquals("2.4.44：要改页面的调用各开各的专属页签", a.targetId(), b.targetId());
        String asTab = a.targetId();
        assertEquals("sess-A", session.leases().ownerOf(asTab));
        ToolResult switched = action(b).execute(json("action", "switch_tab", "targetId", asTab));
        assertTrue("回退之后不再挡外页：" + switched.output, switched.ok);
        assertEquals(asTab, b.targetId());
        assertEquals("租约表没有被这次切换改坏", "sess-A", session.leases().ownerOf(asTab));
    }

    @Test public void callsWithoutASessionIdStayInTheirOwnScopeAndNeverTouchALeasedTab() throws Exception {
        BrowserTabHandle a = conversation("sess-A");
        assertTrue(open(a, "http://oa.corp/a").ok);
        String asTab = a.targetId();
        assertEquals("共用的默认页签还是原来那个", "P1", session.sharedDefaultTabId());
        int commandsBefore = commandsOn(asTab), evaluatesBefore = evaluatesOn(asTab);

        ToolResult direct = session.withHandle(null, new BrowserSession.TabCall<ToolResult>() {
            @Override public ToolResult run() throws IOException { return ToolResult.success(session.pageInfo()); }
        });
        assertTrue(direct.output, direct.ok);
        assertFalse("没带会话号的调用不落在对话的专属页签上：" + direct.output, direct.output.contains("oa.corp/a"));
        assertEquals(commandsBefore, commandsOn(asTab));
        assertEquals(evaluatesBefore, evaluatesOn(asTab));

        BrowserTabHandle loose = new BrowserTabHandle();   // 没登记会话号的句柄：独立的直接作用域
        try {
            session.withHandle(loose, asTab, new BrowserSession.TabCall<String>() {
                @Override public String run() { return "touched"; }
            });
            fail("没带会话号的调用不该动租约页签");
        } catch (IOException refused) {
            assertTrue(String.valueOf(refused), refused instanceof BrowserSession.LeaseRefusal);
            assertTrue(refused.getMessage(), refused.getMessage().contains("另一个对话的专属页签"));
        }
        assertFalse("没登记成", loose.bound());
        assertEquals(commandsBefore, commandsOn(asTab));
        assertEquals(evaluatesBefore, evaluatesOn(asTab));
        assertEquals("sess-A", session.leases().ownerOf(asTab));
        assertEquals(1, session.leases().size());
    }
}
