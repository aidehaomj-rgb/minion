package com.minion.core.tools.browser;

import com.minion.core.config.Config;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 2.4.46 委托批的模型（纯内存）：委托值对象的构造校验、委托注册表、句柄上的 actor、工具上下文的委托字段。
 */
public class BrowserDelegationModelTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @After public void cleanUp() { BrowserDelegationRegistry.clearForTest(); }

    private ConfirmGate gate() throws Exception {
        return new ConfirmGate(Config.load(tmp.newFolder().toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
    }

    // ==================== BrowserDelegation ====================

    @Test public void aDelegationPinsTheLeaseOwnerToTheParentAndTheActorToTheChild() {
        BrowserDelegation d = new BrowserDelegation("sP-agent-c1", "sP", " T9 ");
        assertEquals("sP-agent-c1", d.childSessionId);
        assertEquals("sP", d.parentSessionId);
        assertEquals("页签租约登记在父会话名下", "sP", d.leaseOwnerKey);
        assertEquals("实际下命令的是子会话", "sP-agent-c1", d.actorKey);
        assertEquals("T9", d.initialTargetId);
        assertTrue(d.toString(), d.toString().contains("sP-agent-c1") && d.toString().contains("sP"));
        assertTrue("诊断文字里只有会话号", d.toString().startsWith("BrowserDelegation[") && d.toString().endsWith("]"));
    }

    @Test public void aDelegationMayStartWithoutAKnownTab() {
        assertNull(new BrowserDelegation("sP-agent-c1", "sP", null).initialTargetId);
        assertNull(new BrowserDelegation("sP-agent-c1", "sP", "  ").initialTargetId);
    }

    @Test public void onlyAChildOfThatVeryParentIsAccepted() {
        String[][] rejected = {
                {null, "sP"}, {"  ", "sP"}, {"sP-agent-c1", null}, {"sP-agent-c1", " "},
                {"sP-worker-c1", "sP"}, {"sP-agentc1", "sP"}, {"sQ-agent-c1", "sP"},
                {"sP-agent-", "sP"}, {"sP", "sP"}, {"s10-agent-c1", "s1"}, {"xsP-agent-c1", "sP"},
        };
        for (String[] pair : rejected) {
            try {
                new BrowserDelegation(pair[0], pair[1], null);
                fail("不该接受「" + pair[0] + "」挂在「" + pair[1] + "」名下");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("-agent-"));
            }
        }
        assertEquals("sP", new BrowserDelegation(" sP-agent-c1 ", " sP ", null).leaseOwnerKey);
        assertEquals("同一个父会话下的另一个子也算", "sP", new BrowserDelegation("sP-agent-c2", "sP", null).leaseOwnerKey);
        assertEquals("拼法本身允许会话号里带 -agent-", "r1-agent-c1", new BrowserDelegation("r1-agent-c1-agent-x", "r1-agent-c1", null).leaseOwnerKey);
    }

    // ==================== BrowserDelegationRegistry ====================

    @Test public void theRegistryFindsRemovesAndCountsDelegations() throws Exception {
        assertEquals(0, BrowserDelegationRegistry.sizeForTest());
        ConfirmGate gate = gate();
        BrowserDelegation c1 = new BrowserDelegation("sP-agent-c1", "sP", "T1");
        BrowserDelegationRegistry.register(c1, gate);
        assertEquals(1, BrowserDelegationRegistry.sizeForTest());

        BrowserDelegationRegistry.Entry found = BrowserDelegationRegistry.find("sP-agent-c1");
        assertNotNull("按子会话号查得到（首尾空白不算）", BrowserDelegationRegistry.find(" sP-agent-c1 "));
        assertSame(c1, found.delegation);
        assertSame("派生确认门跟着委托一起取", gate, found.derivedGate);
        assertSame(gate, BrowserDelegationRegistry.derivedGateFor("sP-agent-c1"));
        assertNull("别的子会话没有委托", BrowserDelegationRegistry.find("sP-agent-c2"));
        assertNull("会话号空白：没有", BrowserDelegationRegistry.find("  "));
        assertNull(BrowserDelegationRegistry.find(null));
        assertNull(BrowserDelegationRegistry.derivedGateFor("sP-agent-c2"));
        assertTrue(BrowserDelegationRegistry.hasActiveDelegationForSession("sP-agent-c1"));
        assertFalse("父会话自己不是委托子", BrowserDelegationRegistry.hasActiveDelegationForSession("sP"));
        assertFalse(BrowserDelegationRegistry.hasActiveDelegationForSession(null));

        BrowserDelegationRegistry.remove("sP-agent-c1");
        assertEquals(0, BrowserDelegationRegistry.sizeForTest());
        assertNull(BrowserDelegationRegistry.find("sP-agent-c1"));
        BrowserDelegationRegistry.remove("sP-agent-c1");   // 重复移除不报错
        BrowserDelegationRegistry.remove(null);
        BrowserDelegationRegistry.remove("  ");
        BrowserDelegationRegistry.register(null, gate);    // 没有委托：什么都不登记
        assertEquals(0, BrowserDelegationRegistry.sizeForTest());

        BrowserDelegationRegistry.register(c1, null);      // 派生门可以没有
        assertNull(BrowserDelegationRegistry.derivedGateFor("sP-agent-c1"));
        BrowserDelegationRegistry.register(c1, gate);      // 再登记一次：换成新的派生门
        assertSame(gate, BrowserDelegationRegistry.derivedGateFor("sP-agent-c1"));
        assertEquals("同一个子会话只有一条", 1, BrowserDelegationRegistry.sizeForTest());
        BrowserDelegationRegistry.clearForTest();
        assertEquals(0, BrowserDelegationRegistry.sizeForTest());
    }

    @Test public void theOwnerLookupMatchesExactly() throws Exception {
        ConfirmGate gate = gate();
        BrowserDelegationRegistry.register(new BrowserDelegation("s1-agent-c1", "s1", null), gate);
        BrowserDelegationRegistry.register(new BrowserDelegation("s1-agent2-agent-c", "s1-agent2", null), gate);
        assertTrue(BrowserDelegationRegistry.hasActiveDelegationForOwner("s1"));
        assertTrue("长得像的另一个父会话各算各的", BrowserDelegationRegistry.hasActiveDelegationForOwner("s1-agent2"));
        assertFalse("s10 不是 s1", BrowserDelegationRegistry.hasActiveDelegationForOwner("s10"));
        assertFalse("只有前缀相同不算", BrowserDelegationRegistry.hasActiveDelegationForOwner("s1-agent"));
        assertFalse("子会话自己名下没有委托", BrowserDelegationRegistry.hasActiveDelegationForOwner("s1-agent-c1"));
        assertFalse(BrowserDelegationRegistry.hasActiveDelegationForOwner(""));
        assertFalse(BrowserDelegationRegistry.hasActiveDelegationForOwner("  "));
        assertFalse(BrowserDelegationRegistry.hasActiveDelegationForOwner(null));

        BrowserDelegationRegistry.register(new BrowserDelegation("s10-agent-x", "s10", null), gate);
        assertTrue(BrowserDelegationRegistry.hasActiveDelegationForOwner(" s10 "));
        BrowserDelegationRegistry.remove("s10-agent-x");
        assertFalse("子任务结束：这个父会话名下不再有委托", BrowserDelegationRegistry.hasActiveDelegationForOwner("s10"));
        assertTrue("别的父会话的不受影响", BrowserDelegationRegistry.hasActiveDelegationForOwner("s1"));

        BrowserDelegationRegistry.remove("s10-agent-x");
        assertFalse("子任务结束：这个父会话名下不再有委托", BrowserDelegationRegistry.hasActiveDelegationForOwner("s10"));
        assertTrue("别的父会话的不受影响", BrowserDelegationRegistry.hasActiveDelegationForOwner("s1"));
    }

    // ==================== 句柄上的 actor ====================

    @Test public void aHandleActsAsItsOwnerUntilSomebodyElseIsRegistered() {
        BrowserTabHandle handle = new BrowserTabHandle();
        assertEquals("", handle.actorKey());
        handle.own("sP");
        assertEquals("没设过：actor 就是归属会话", "sP", handle.actorKey());
        handle.actor("sP-agent-c1");
        assertEquals("sP-agent-c1", handle.actorKey());
        assertEquals("设 actor 不改归属", "sP", handle.ownerKey());
        assertEquals("sP-agent-c1", handle.actorKey());

        handle.bind("T1");
        handle.reset();
        assertFalse("reset 只解绑页签", handle.bound());
        assertEquals("归属留着", "sP", handle.ownerKey());
        assertEquals("actor 也留着", "sP-agent-c1", handle.actorKey());

        handle.actor(null);
        assertEquals("清掉 actor：回到归属会话", "sP", handle.actorKey());
        handle.actor("  ");
        assertEquals("sP", handle.actorKey());
        handle.actor(" sP-agent-c2 ");
        assertEquals("首尾空白不算", "sP-agent-c2", handle.actorKey());

        BrowserTabHandle plain = new BrowserTabHandle();
        plain.own("sOther");
        assertEquals("普通会话的句柄：actor 就是它自己", "sOther", plain.actorKey());
    }

    // ==================== ToolContext ====================

    @Test public void toolContextsCarryNoDelegationUnlessSomebodySetsOne() throws Exception {
        Workspace workspace = new Workspace(tmp.newFolder().toString());
        assertNull(new ToolContext(workspace, null, null, null).getBrowserDelegation());
        assertNull(new ToolContext(workspace, null, null, null).getDelegatedBrowserGate());
        assertNull(new ToolContext(workspace, null, null, null, null).getBrowserDelegation());
        assertNull(new ToolContext(workspace, null, null, null, null, "sP-agent-c1").getBrowserDelegation());
        assertNull(new ToolContext(workspace, null, null, null, null, "sP-agent-c1").getDelegatedBrowserGate());

        ToolContext tc = new ToolContext(workspace, null, null, null, null, "sP-agent-c1");
        BrowserDelegation d = new BrowserDelegation("sP-agent-c1", "sP", "T1");
        ConfirmGate gate = gate();
        tc.setBrowserDelegation(d);
        tc.setDelegatedBrowserGate(gate);
        assertSame(d, tc.getBrowserDelegation());
        assertSame(gate, tc.getDelegatedBrowserGate());
        assertEquals("会话号照旧是子会话自己的", "sP-agent-c1", tc.sessionId);

        tc.setBrowserDelegation(null);
        tc.setDelegatedBrowserGate(null);
        assertNull(tc.getBrowserDelegation());
        assertNull(tc.getDelegatedBrowserGate());
    }
}
