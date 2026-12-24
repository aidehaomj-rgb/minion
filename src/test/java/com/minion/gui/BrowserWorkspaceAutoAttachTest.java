package com.minion.gui;

import com.minion.core.agent.Session;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** 浏览器自动挂到当前工作区：会话家族准入判定与显示用 targetId 解析（纯内存，不开 JavaFX 窗口、不连 Chrome）。 */
public class BrowserWorkspaceAutoAttachTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private SessionHandle handle(String id) {
        Session s = Session.create(tmp.getRoot().getAbsolutePath(), "test-model");
        s.id = id;
        return new SessionHandle(id, "ws", s, null, new SessionController(), "t", false, null);
    }

    @Test public void childSessionOfCurrentMainSessionIsAdmittedAndOthersRejected() {
        SessionHandle h = handle("20261224-120000-000-0001");
        SessionHandle other = handle("20261224-120000-000-0002");
        try {
            assertTrue("主会话本身允许", MainWindow.canAutoShowBrowserFor(h, h.id));
            assertTrue("当前主会话派生的 browser 子 Agent 会话允许", MainWindow.canAutoShowBrowserFor(h, h.id + "-agent-child-1"));
            assertFalse("其它主会话 id 拒绝", MainWindow.canAutoShowBrowserFor(h, other.id));
            assertFalse("其它主会话的子 Agent 会话也拒绝", MainWindow.canAutoShowBrowserFor(h, other.id + "-agent-child-1"));
            assertFalse("空子会话后缀不算", MainWindow.canAutoShowBrowserFor(h, h.id + "-agent-"));
            assertFalse("null sessionId 拒绝", MainWindow.canAutoShowBrowserFor(h, null));
            assertFalse("null handle 拒绝", MainWindow.canAutoShowBrowserFor(null, h.id));

            h.deleted = true;
            assertFalse("h.deleted 时主会话也拒绝", MainWindow.canAutoShowBrowserFor(h, h.id));
            assertFalse("h.deleted 时子 Agent 也拒绝", MainWindow.canAutoShowBrowserFor(h, h.id + "-agent-child-1"));
            h.deleted = false;
            assertTrue(MainWindow.canAutoShowBrowserFor(h, h.id + "-agent-child-1"));
        } finally {
            h.pool.shutdownNow();
            other.pool.shutdownNow();
        }
    }

    @Test public void familyActiveTargetPrefersActingThenInflightThenBoundChildWithoutTouchingHandles() throws Exception {
        BrowserManager m = new BrowserManager(new BrowserConfig());
        String mainId = "20261224-120000-000-0001";
        String childSession = mainId + "-agent-c1";
        BrowserTabHandle childHandle = new BrowserTabHandle();
        childHandle.bind("T-YQ");
        m.bindTabHandle(childSession, childHandle);

        BrowserTabHandle foreignHandle = new BrowserTabHandle();
        foreignHandle.bind("T-FOREIGN");
        m.bindTabHandle("20261224-120000-000-0009-agent-c9", foreignHandle);

        assertEquals("这次触发的子会话句柄 targetId 优先", "T-YQ", m.familyActiveTargetId(childSession, mainId));
        assertEquals("光标桥自动展开不带 sessionId 时也能找到家族已绑定子句柄的页签", "T-YQ", m.familyActiveTargetId(null, mainId));
        assertEquals("不改子句柄原绑定", "T-YQ", childHandle.targetId());

        BrowserTabHandle inflightHandle = new BrowserTabHandle();
        inflightHandle.bind("T-DRIVING");
        m.bindTabHandle(mainId + "-agent-c2", inflightHandle);
        String[] seenInside = new String[1];
        BrowserTabHandle.around(inflightHandle, "click", () -> {
            seenInside[0] = m.familyActiveTargetId(null, mainId);
            return null;
        });
        assertEquals("家族里有正在跑浏览器动作的句柄优先用它正在操作的页签", "T-DRIVING", seenInside[0]);
        assertEquals("绝不把无关主会话家族的页签混进来", "T-YQ", m.familyActiveTargetId(null, mainId));

        BrowserManager empty = new BrowserManager(new BrowserConfig());
        assertNull(empty.familyActiveTargetId(null, mainId));
        assertNull(empty.familyActiveTargetId(childSession, null));
    }
}
