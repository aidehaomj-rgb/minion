package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** 审查 P1-3：租约名额原子占用、会话释放租约、切页绑句柄与租约同步、attach 失败回收孤儿空白页。 */
public class BrowserLeaseLifecycleTest {

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    @Test public void bindWithinLimitAndReservationsAreAtomicUnderConcurrency() throws Exception {
        final TabLeaseRegistry reg = new TabLeaseRegistry();
        final int threads = 16, max = 4;
        final CountDownLatch ready = new CountDownLatch(threads), go = new CountDownLatch(1);
        final AtomicInteger okCount = new AtomicInteger();
        List<Thread> pool = new ArrayList<Thread>();
        for (int i = 0; i < threads; i++) {
            final int n = i;
            Thread t = new Thread(() -> {
                ready.countDown();
                try { go.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                if (reg.bindWithinLimit("owner-" + n, "tab-" + n, max)) okCount.incrementAndGet();
            });
            t.start(); pool.add(t);
        }
        assertTrue(ready.await(3, TimeUnit.SECONDS));
        go.countDown();
        for (Thread t : pool) t.join(3000);
        assertEquals("16 个并发抢 4 个名额：恰好 4 个成功，不超额", 4, okCount.get());
        assertEquals(4, reg.size());

        // 已有租约的持有者换页不占新名额；名额满时无租约的新持有者占不到
        assertTrue(reg.bindWithinLimit("owner-0", "tab-owner-0-moved", max));
        assertEquals(4, reg.size());
        assertNull(reg.ownerOf("tab-0"));
        assertEquals("owner-0", reg.ownerOf("tab-owner-0-moved"));
        assertFalse(reg.bindWithinLimit("latecomer", "tab-late", max));

        final TabLeaseRegistry reserved = new TabLeaseRegistry();
        assertTrue(reserved.tryReserveSlot("a", 2));
        assertTrue(reserved.tryReserveSlot("b", 2));
        assertFalse("第三个预订占不到 2 个名额", reserved.tryReserveSlot("c", 2));
        reserved.cancelReservation("a");
        assertTrue(reserved.tryReserveSlot("c", 2));
        assertTrue(reserved.bindWithinLimit("c", "t-c", 2));
        assertEquals(1, reserved.size());
    }

    @Test public void attachFailureClosesTheJustCreatedBlankTargetAndLeavesNoLease() throws Exception {
        final AtomicInteger closeTargets = new AtomicInteger();
        final List<String> closedIds = java.util.Collections.synchronizedList(new ArrayList<String>());
        FakeBrowserCdp fake = new FakeBrowserCdp("P1") {
            @Override public JsonObject command(String sessionId, String method, JsonObject params) throws IOException {
                if ("Target.attachToTarget".equals(method) && params != null && !"P1".equals(params.get("targetId").getAsString()))
                    throw new IOException("模拟：新专属空白页 attach 失败");
                if ("Target.closeTarget".equals(method)) {
                    closeTargets.incrementAndGet();
                    closedIds.add(params.get("targetId").getAsString());
                }
                return super.command(sessionId, method, params);
            }
        };
        BrowserSession session = fake.session();
        session.navigationWaitMs = 1000;
        BrowserManager manager = FakeBrowserCdp.manager(session);
        BrowserTabHandle handle = new BrowserTabHandle();
        manager.bindTabHandle("sess-A", handle);
        try {
            ToolResult out = new BrowserTool(manager, handle).execute(json("action", "open", "url", "http://oa.corp/a"));
            assertFalse("专属页建不成：不回退共用页签，open 不执行：" + out.output, out.ok);
            assertTrue(out.output, out.output.contains("页签隔离") && out.output.contains("没有落到任何页签上"));
            assertTrue("没有页面副作用", out.noSideEffect);
            assertEquals("共用默认页签没有被导航", "about:blank", fake.pages.get("P1").url);
            assertEquals("attach 失败刚建的空白页被 Target.closeTarget 回收一次", 1, closeTargets.get());
            assertTrue("回收的就是刚建的那个空白页 targetId", closedIds.get(0).startsWith("T"));
            assertEquals("失败后不留无主租约", 0, session.leases().size());
            assertNull(session.leases().targetOf("sess-A"));
        } finally { session.close(); }
    }

    @Test public void bindHandleAndLeaseKeepsHandleAndLeaseInSyncAndReleaseFreesSlotWithoutClosingTab() throws Exception {
        FakeBrowserCdp fake = new FakeBrowserCdp("P1", "P2", "P3");
        final BrowserSession session = fake.session();
        session.navigationWaitMs = 1000;
        final BrowserManager manager = new BrowserManager(new com.minion.core.tools.plugin.BrowserConfig()) {
            @Override public BrowserSession existingSession() { return session; }
        };
        BrowserTabHandle h = new BrowserTabHandle(); h.own("sess-A");
        BrowserTabHandle h2 = new BrowserTabHandle(); h2.own("sess-B");
        try {
            session.withHandle(h, () -> {
                // P1 是共用默认页（current），P2 / P3 作为非默认专属页使用
                session.bindHandleAndLease(h, "P2");
                assertEquals("P2", session.leases().targetOf("sess-A"));
                session.bindHandleAndLease(h, "P3");
                assertEquals("切页后租约与句柄同一拍指向新页", "P3", session.leases().targetOf("sess-A"));
                assertEquals("P3", h.targetId());
                assertNull("旧页租约已让出", session.leases().ownerOf("P2"));
                session.bindHandleAndLease(h, "P1");
                assertEquals("严格隔离：显式绑到共用默认页也是显式认领，登记成本对话的专属页签", "P1", session.leases().targetOf("sess-A"));
                assertEquals("P1", h.targetId());
                assertNull("被认领的页签不再当所有对话共用的默认页签", session.leases().ownerOf(session.sharedDefaultTabId()));
                session.bindHandleAndLease(h, "P3");
                assertEquals("P3", session.leases().targetOf("sess-A"));

                try {
                    session.bindHandleAndLease(h2, "P3");   // P3 已归 sess-A：别人绑不上，句柄也不留半成品
                    fail("别人租着的专属页不能被改绑");
                } catch (BrowserSession.NotDispatched expected) { assertEquals("", h2.targetId()); assertFalse(h2.bound()); }
                return null;
            });
            int sizeBefore = session.leases().size();
            manager.releaseTabLease("sess-A");
            assertTrue(sizeBefore >= 1);
            assertEquals("releaseTabLease 释放持有者租约", 0, session.leases().size());
            assertEquals("只放租约、不关 Chrome 页签", 0, fake.count("Target.closeTarget"));
        } finally { session.close(); }
    }

    @Test public void sessionManagerCloseAndDeletePathsWireLeaseRelease() throws Exception {
        String base = System.getProperty("basedir", ".");
        String sm = new String(Files.readAllBytes(Paths.get(base, "src/main/java/com/minion/gui/session/SessionManager.java")), StandardCharsets.UTF_8);
        String wr = new String(Files.readAllBytes(Paths.get(base, "src/main/java/com/minion/gui/session/WorkspaceRegistry.java")), StandardCharsets.UTF_8);
        assertTrue("SessionManager.deleteSession 调用租约释放", sm.contains("public void deleteSession(SessionHandle h) { releaseBrowserTabLease("));
        assertTrue("SessionManager.releaseBrowserTabLease 落到 BrowserManager.releaseTabLease", sm.contains("plugins.browserManager().releaseTabLease(sessionId)"));
        assertTrue("SessionManager.shutdown 清理每个会话租约", sm.contains("releaseBrowserTabLease(h.id);"));
        assertTrue("WorkspaceRegistry 删除工作区也释放其下会话租约", wr.contains("manager.releaseBrowserTabLease(h.id);"));
    }
}
