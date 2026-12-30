package com.minion.core.tools.plugin;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.TabLeaseRegistry;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 2.4.46 租约优先观看：镜像看哪一页先问页签租约表；「运行」页按会话家族过滤回执。全部是内存里的租约表，不连 Chrome */
public class BrowserLeaseMirrorTargetTest {
    private static final class StubSession extends BrowserSession {
        StubSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public BrowserSite currentSite() { return null; }
    }

    /** 交出现有会话；一调 session() 就断言失败，用来证明这些只读入口不会偷偷启动 Chrome */
    private static final class LeaseManager extends BrowserManager {
        final StubSession stub;
        int sessionCalls;
        LeaseManager(StubSession stub) { super(new BrowserConfig()); this.stub = stub; }
        @Override public synchronized BrowserSession existingSession() { return stub; }
        @Override public synchronized BrowserSession session() { sessionCalls++; throw new AssertionError("观看路径不许启动 Chrome"); }
    }

    /** 连现有会话都没有 */
    private static final class NoSessionManager extends BrowserManager {
        int sessionCalls;
        NoSessionManager() { super(new BrowserConfig()); }
        @Override public synchronized BrowserSession existingSession() { return null; }
        @Override public synchronized BrowserSession session() { sessionCalls++; throw new AssertionError("观看路径不许启动 Chrome"); }
    }

    /** 让下一次 touch 的时间确实更晚（系统时钟的精度不够细时也能分开） */
    private static void tick() throws Exception { Thread.sleep(30L); }

    private static BrowserTabHandle handleOn(String targetId) {
        BrowserTabHandle handle = new BrowserTabHandle();
        handle.bind(targetId);
        return handle;
    }

    @Test public void theMostRecentlyUsedLeaseOfTheFamilyWinsOverListOrder() throws Exception {
        TabLeaseRegistry reg = new TabLeaseRegistry();
        assertTrue(reg.bind("s1", "T-main"));
        tick();
        assertTrue(reg.bind("s1-agent-b", "T-child"));
        tick();
        reg.touch("s1");
        assertEquals("最近用的是主会话自己的页", "T-main", BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "s1"));
        tick();
        reg.touch("s1-agent-b");
        assertEquals("子 Agent 刚用过：看它的页", "T-child", BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "s1"));
        tick();
        reg.touch("s1");
        assertEquals("T-main", BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), " s1 "));
    }

    @Test public void lookalikeKeysAreNeverMistakenForTheFamily() throws Exception {
        TabLeaseRegistry reg = new TabLeaseRegistry();
        assertTrue(reg.bind("s10-agent-x", "T-x"));
        tick();
        assertTrue(reg.bind("s1-agent2-x", "T-y"));
        tick();
        assertTrue(reg.bind("s2", "T-other"));
        tick();
        assertTrue(reg.bind("s1-agent-", "T-empty-suffix"));
        assertNull("s10-agent-、s1-agent2-、光有前缀的都不算 s1 的家族", BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "s1"));
        assertNull(BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "s1-agent2"));
        assertTrue(reg.bind("s1-agent-c1", "T-c1"));
        assertEquals("T-c1", BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "s1"));
        assertEquals("T-y", BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "s1-agent2-x"));
    }

    @Test public void blankInputGivesNull() throws Exception {
        TabLeaseRegistry reg = new TabLeaseRegistry();
        reg.bind("s1", "T-main");
        assertNull(BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), null));
        assertNull(BrowserManager.pickFamilyRecentLeaseTarget(reg.snapshot(), "   "));
        assertNull(BrowserManager.pickFamilyRecentLeaseTarget(null, "s1"));
        assertNull(BrowserManager.pickFamilyRecentLeaseTarget(new ArrayList<TabLeaseRegistry.Lease>(), "s1"));
    }

    @Test public void managerMethodsReadTheLeaseTableWithoutStartingChrome() throws Exception {
        StubSession s = new StubSession();
        LeaseManager m = new LeaseManager(s);
        assertNull(m.leasedMirrorTargetId("s1"));
        assertNull(m.familyRecentLeasedTargetId("s1"));
        assertNull(m.leaseOwnerOfTarget("T-c"));
        s.leases().bind("s1-agent-c1", "T-c1");
        tick();
        s.leases().bind("s1", "T-main");
        assertEquals("T-main", m.leasedMirrorTargetId("s1"));
        assertEquals("T-c1", m.leasedMirrorTargetId(" s1-agent-c1 "));
        assertEquals("T-main", m.familyRecentLeasedTargetId("s1"));
        assertEquals("s1-agent-c1", m.leaseOwnerOfTarget("T-c1"));
        assertNull(m.leaseOwnerOfTarget("T-none"));
        assertNull(m.leasedMirrorTargetId(null));
        assertNull(m.familyRecentLeasedTargetId(" "));
        assertEquals(0, m.sessionCalls);
    }

    @Test public void familyTargetIdsCollectLeasesAndBoundHandlesOfTheFamilyOnly() throws Exception {
        StubSession s = new StubSession();
        LeaseManager m = new LeaseManager(s);
        m.bindTabHandle("s1", handleOn("T-handle-main"));
        m.bindTabHandle("s1-agent-c1", handleOn("T-handle-c1"));
        m.bindTabHandle("s10-agent-x", handleOn("T-handle-x"));
        m.bindTabHandle("s1-agent2-y", handleOn("T-handle-y"));
        m.bindTabHandle("s2", handleOn("T-handle-other"));
        s.leases().bind("s1-agent-c2", "T-lease-c2");
        s.leases().bind("s10-agent-x", "T-lease-x");

        java.util.Set<String> family = m.familyTargetIds("s1");
        assertTrue(family.contains("T-handle-main"));
        assertTrue(family.contains("T-handle-c1"));
        assertTrue(family.contains("T-lease-c2"));
        assertEquals("只收本会话和它派出的子 Agent 的页签", 3, family.size());
        try { family.add("T-z"); fail("返回的集合不可改"); } catch (UnsupportedOperationException expected) { }
        assertTrue("空白的主会话号给空集合", m.familyTargetIds("  ").isEmpty());
        assertTrue(m.familyTargetIds(null).isEmpty());
        assertEquals(0, m.sessionCalls);
    }

    @Test public void readingWhileAnotherThreadWritesIsSafe() throws Exception {
        TabLeaseRegistry reg = new TabLeaseRegistry();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < 600; i++) {
                    reg.bind("s1-agent-w", "T-w" + (i % 3));
                    reg.touch("s1");
                    reg.release("s1-agent-w");
                }
            } catch (Throwable t) { failure.set(t); }
        });
        writer.start();
        try {
            for (int i = 0; i < 600; i++) {
                List<TabLeaseRegistry.Lease> snapshot = reg.snapshot();
                BrowserManager.pickFamilyRecentLeaseTarget(snapshot, "s1");
                reg.targetOf("s1");
                reg.ownerOf("T-w1");
            }
        } finally { writer.join(10000L); }
        assertNull(String.valueOf(failure.get()), failure.get());
    }

    @Test public void withoutAnExistingSessionEverythingIsNullOrEmpty() {
        NoSessionManager m = new NoSessionManager();
        assertNull(m.leasedMirrorTargetId("s1"));
        assertNull(m.familyRecentLeasedTargetId("s1"));
        assertNull(m.leaseOwnerOfTarget("T-x"));
        assertTrue(m.familyTargetIds("s1").isEmpty());
        assertEquals(0, m.sessionCalls);
    }

    /** 生产里是谁在读：面板挑显示哪一页、主窗口自动展开挑页签、运行页过滤回执（按源码核对） */
    @Test public void theNewReadersAreUsedByThePanelTheWindowAndTheRuntimePane() throws Exception {
        File root = new File("src/main/java/com/minion/gui");
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", root.isDirectory());
        String dock = new String(Files.readAllBytes(new File(root, "BrowserDockPane.java").toPath()), StandardCharsets.UTF_8);
        assertTrue(dock.contains("String ownLease = m.leasedMirrorTargetId(sid);"));
        assertTrue(dock.contains("String familyLease = m.familyRecentLeasedTargetId(sid);"));
        assertTrue(dock.contains("String owner = m == null ? null : m.leaseOwnerOfTarget(targetId);"));
        assertTrue(dock.contains("m.setHiddenShotRecoverSuppliers("));
        assertTrue(dock.contains("fresh.setViewerSuspendedSupplier(() -> stageIconifiedViewerSuspended && viewerSuspendedSwitchOn());"));
        String window = new String(Files.readAllBytes(new File(root, "MainWindow.java").toPath()), StandardCharsets.UTF_8);
        assertTrue(window.contains("String leaseTarget = browsers.leasedMirrorTargetId(key);"));
        assertTrue(window.contains("leaseTarget = browsers.familyRecentLeasedTargetId(key);"));
        String runtime = new String(Files.readAllBytes(new File(root, "WorkspaceRuntimePane.java").toPath()), StandardCharsets.UTF_8);
        assertTrue(runtime.contains("java.util.Set<String> family=scopeOn?browserManager.familyTargetIds(current.id)"));
    }
}
