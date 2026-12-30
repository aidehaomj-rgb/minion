package com.minion.core.agent;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.TabLeaseRegistry;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 2.4.46 子 Agent 成功终态清理与根家族清理：成功的终态才放开子 Agent 的页签租约，失败留着供续跑；按家族释放时不碰长得像的别的会话 */
public class ChildBrowserLifecycleCleanupTest {
    @Before public void cleanBefore() { ChildBrowserLifecycleHooks.clearForTest(); }
    @After public void cleanAfter() { ChildBrowserLifecycleHooks.clearForTest(); }

    @Test public void aFailedTerminalKeepsTheHookAndASuccessfulOneFiresOnceThenRemovesItself() {
        final List<String> fired = new ArrayList<String>();
        ChildBrowserLifecycleHooks.register("r1-agent-c1", (id, ok) -> fired.add(id + ":" + ok));
        ChildBrowserLifecycleHooks.fire("r1-agent-c1", false);
        assertEquals(Arrays.asList("r1-agent-c1:false"), fired);
        assertEquals("失败的终态：钩子留着给续跑", 1, ChildBrowserLifecycleHooks.sizeForTest());
        ChildBrowserLifecycleHooks.fire("r1-agent-c1", false);
        ChildBrowserLifecycleHooks.fire("r1-agent-c1", true);
        ChildBrowserLifecycleHooks.fire("r1-agent-c1", true);
        assertEquals(Arrays.asList("r1-agent-c1:false", "r1-agent-c1:false", "r1-agent-c1:true"), fired);
        assertEquals("成功的终态触发以后自删", 0, ChildBrowserLifecycleHooks.sizeForTest());
    }

    @Test public void unregisterFamilyClearsOnlyThatConversationAndItsOwnChildren() {
        ChildBrowserLifecycleHooks.register("r1", (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("r1-agent-c1", (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("r1-agent-c2", (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("r10-agent-x", (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("r1-agent2-x", (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("r2-agent-y", (id, ok) -> { });
        assertEquals(6, ChildBrowserLifecycleHooks.sizeForTest());
        ChildBrowserLifecycleHooks.unregisterFamily("r1");
        assertEquals("只清 r1 和 r1-agent-*", 3, ChildBrowserLifecycleHooks.sizeForTest());
        ChildBrowserLifecycleHooks.unregisterFamily("  ");
        assertEquals("空白的主会话号什么都不清", 3, ChildBrowserLifecycleHooks.sizeForTest());
    }

    @Test public void blankKeysAndNullHooksAreIgnored() {
        ChildBrowserLifecycleHooks.register(null, (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("   ", (id, ok) -> { });
        ChildBrowserLifecycleHooks.register("r1-agent-c1", null);
        ChildBrowserLifecycleHooks.fire(null, true);
        ChildBrowserLifecycleHooks.fire(" ", true);
        assertEquals(0, ChildBrowserLifecycleHooks.sizeForTest());
        assertEquals("r1-agent-c7", ChildBrowserLifecycleHooks.keyFor(" r1 ", " c7 "));
        assertNull(ChildBrowserLifecycleHooks.keyFor(null, "c7"));
        assertNull(ChildBrowserLifecycleHooks.keyFor("r1", " "));
    }

    @Test public void aHookThatThrowsDoesNotBreakTheTerminalPath() {
        ChildBrowserLifecycleHooks.register("r1-agent-c1", (id, ok) -> { throw new IllegalStateException("浏览器插件正忙"); });
        ChildBrowserLifecycleHooks.fire("r1-agent-c1", true);
        assertEquals("出错的成功终态照样自删，不留残留", 0, ChildBrowserLifecycleHooks.sizeForTest());
    }

    @Test public void registeringAgainReplacesTheEarlierHook() {
        final List<String> fired = new ArrayList<String>();
        ChildBrowserLifecycleHooks.register("r1-agent-c1", (id, ok) -> fired.add("old"));
        ChildBrowserLifecycleHooks.register("r1-agent-c1", (id, ok) -> fired.add("new"));
        ChildBrowserLifecycleHooks.fire("r1-agent-c1", true);
        assertEquals(Arrays.asList("new"), fired);
        assertEquals(0, ChildBrowserLifecycleHooks.sizeForTest());
    }

    /** 假会话：只有内存里的租约表，不连 Chrome */
    private static final class StubSession extends BrowserSession {
        StubSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public BrowserSite currentSite() { return null; }
    }

    /** 交出现有会话；一调 session() 就断言失败，用来证明释放租约这条路不会偷偷启动 Chrome */
    private static final class LeaseManager extends BrowserManager {
        final StubSession stub;
        int sessionCalls;
        LeaseManager(StubSession stub) { super(new BrowserConfig()); this.stub = stub; }
        @Override public synchronized BrowserSession existingSession() { return stub; }
        @Override public synchronized BrowserSession session() { sessionCalls++; throw new AssertionError("释放租约不许启动 Chrome"); }
    }

    private static void bindHandle(LeaseManager m, String sessionId, String targetId) {
        BrowserTabHandle handle = new BrowserTabHandle();
        handle.bind(targetId);
        m.bindTabHandle(sessionId, handle);
    }

    @Test public void releasingAFamilyLetsGoOnlyTheRootAndItsOwnChildren() {
        StubSession s = new StubSession();
        LeaseManager m = new LeaseManager(s);
        bindHandle(m, "r1", "T-root");
        bindHandle(m, "r1-agent-c1", "T-c1");
        bindHandle(m, "r10-agent-x", "T-x");
        bindHandle(m, "r1-agent2-x", "T-y");
        bindHandle(m, "r2-agent-z", "T-z");
        s.leases().bind("r1", "T-root");
        s.leases().bind("r1-agent-c1", "T-c1");
        s.leases().bind("r10-agent-x", "T-x");
        s.leases().bind("r1-agent2-x", "T-y");
        s.leases().bind("r2-agent-z", "T-z");

        m.releaseTabLeaseFamily("r1");

        assertNull("主会话自己的租约放开", s.leases().targetOf("r1"));
        assertNull("它派出的子 Agent 的租约放开", s.leases().targetOf("r1-agent-c1"));
        assertEquals("T-x", s.leases().targetOf("r10-agent-x"));
        assertEquals("T-y", s.leases().targetOf("r1-agent2-x"));
        assertEquals("T-z", s.leases().targetOf("r2-agent-z"));
        assertNull(m.tabHandle("r1"));
        assertNull(m.tabHandle("r1-agent-c1"));
        assertNotNull(m.tabHandle("r10-agent-x"));
        assertNotNull(m.tabHandle("r1-agent2-x"));
        assertNotNull(m.tabHandle("r2-agent-z"));
        assertEquals("不启动 Chrome", 0, m.sessionCalls);
    }

    @Test public void releasingOneChildLeavesTheParentAndTheSiblingsAlone() {
        StubSession s = new StubSession();
        LeaseManager m = new LeaseManager(s);
        s.leases().bind("r1", "T-root");
        s.leases().bind("r1-agent-c1", "T-c1");
        s.leases().bind("r1-agent-c2", "T-c2");
        m.releaseTabLease("r1-agent-c1");
        assertNull(s.leases().targetOf("r1-agent-c1"));
        assertEquals("父会话的租约还在", "T-root", s.leases().targetOf("r1"));
        assertEquals("兄弟子 Agent 的租约还在", "T-c2", s.leases().targetOf("r1-agent-c2"));
        assertEquals(0, m.sessionCalls);
    }

    @Test public void theLeaseSnapshotAndOwnerLookupsAreReadOnly() {
        StubSession s = new StubSession();
        LeaseManager m = new LeaseManager(s);
        m.releaseTabLeaseFamily("   ");
        assertEquals(0, s.browserLeaseSnapshot().size());
        s.leases().bind("r1", "T-root");
        s.leases().bind("r1-agent-c1", "T-c1");
        assertEquals("T-root", s.leasedTargetForOwner("r1"));
        assertEquals("T-c1", s.leasedTargetForOwner(" r1-agent-c1 "));
        assertNull(s.leasedTargetForOwner("nobody"));
        assertNull(s.leasedTargetForOwner(" "));
        assertEquals("r1-agent-c1", s.leaseOwnerOfTarget("T-c1"));
        assertNull(s.leaseOwnerOfTarget("T-none"));
        assertNull(s.leaseOwnerOfTarget(null));
        assertEquals(2, s.browserLeaseSnapshot().size());
        List<TabLeaseRegistry.Lease> copy = s.browserLeaseSnapshot();
        copy.clear();
        assertEquals("快照是副本", 2, s.browserLeaseSnapshot().size());
        assertEquals(0, m.sessionCalls);
    }

    /** 生产接线按源码核对（这几处都要整套 AgentLoop 或 SessionManager 才能真跑） */
    @Test public void productionWiringIsPresentInTheSources() throws Exception {
        File root = new File("src/main/java");
        Assume.assumeTrue("不在仓库根目录运行时跳过", root.isDirectory());
        String configurer = read(new File(root, "com/minion/gui/session/RuntimeConfigurer.java"));
        assertTrue(configurer.contains("ChildBrowserLifecycleHooks.register(child.id,"));
        assertTrue(configurer.contains("if (bm != null) bm.releaseTabLease(fullChildId);"));
        assertTrue(configurer.contains("ctx.forgetGate(fullChildId);"));
        assertTrue("releaseChildRuntime 原来的收尾一行不动", configurer.contains("runtime.onClose(() -> releaseChildRuntime(child.id));"));

        String facade = read(new File(root, "com/minion/core/agent/ChildOrchestrationFacade.java"));
        int fire = facade.indexOf("fireChildTerminal(child, sub, duplicate);");
        int finish = facade.indexOf("taskState.finishChild(child.id,result,sub!=null&&sub.succeeded(),child.transcript);");
        assertTrue("终态通知挂在 executeChild 的 finally 里", fire > 0 && fire > finish);
        assertTrue(facade.contains("boolean okTerm = sub != null && sub.succeeded() && !duplicate;"));
        assertTrue(facade.contains("\"cancelled\".equals(st.status)"));

        String sessions = read(new File(root, "com/minion/gui/session/SessionManager.java"));
        assertTrue(sessions.contains("plugins.browserManager().releaseTabLeaseFamily(sessionId);"));
        assertTrue(sessions.contains("ChildBrowserLifecycleHooks.unregisterFamily(sessionId);"));
        assertTrue(sessions.contains("ctx.forgetGateFamily(sessionId);"));

        String loop = read(new File(root, "com/minion/core/agent/AgentLoop.java"));
        assertFalse("AgentLoop 一行都不该提到这个钩子", loop.contains("ChildBrowserLifecycleHooks"));
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
