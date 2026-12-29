package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 页签 → 窗口对照表（规格 35 的 A2）：登记、归属、用户窗口、重复登记、关掉之后清理。
 * 它只是租约之外的补充，本身没有任何「能不能操作」的判断——真实 Chrome 上的入口见 {@link BrowserMultiWindowRealTest}。
 */
public class BrowserWindowRegistryTest {
    @Test public void anAgentWindowIsRegisteredWithItsWindowOwnerAndCreator() {
        BrowserWindowRegistry registry = new BrowserWindowRegistry();
        WindowBinding first = registry.register("W1", "T1", "sess-A", "", true, false);
        assertNotNull(first);
        assertEquals("W1", first.windowId);
        assertEquals("T1", first.targetId);
        assertEquals("sess-A", first.ownerKey);
        assertEquals("", first.openerTargetId);
        assertTrue(first.agentCreated);
        assertFalse("模型建的窗口不是用户的", first.userOwned);
        assertEquals("W1", registry.windowIdOf("T1"));
        assertEquals(1, registry.size());
    }

    @Test public void aUserWindowIsMarkedUserOwnedAndNeverCountsAsAgentCreated() {
        BrowserWindowRegistry registry = new BrowserWindowRegistry();
        WindowBinding user = registry.register("", "U1", "", "", false, true);
        assertTrue(user.userOwned);
        assertFalse(user.agentCreated);
        assertEquals("窗口号还不知道时是空串，不编一个", "", user.windowId);
        assertEquals("", registry.windowIdOf("U1"));
        WindowBinding popup = registry.register("W9", "P1", "", "U1", false, false);
        assertEquals("window.open 的页签记着是谁打开的", "U1", popup.openerTargetId);
        assertFalse(popup.agentCreated);
    }

    @Test public void registeringTheSameTargetTwiceKeepsOneEntryAndFillsInWhatWasMissing() {
        BrowserWindowRegistry registry = new BrowserWindowRegistry();
        // 监听线程往往先看到这个页签（还不知道窗口号、也不知道是谁建的），建它的那一路随后才补上
        registry.register("", "T2", "", "", false, true);
        WindowBinding merged = registry.register("W2", "T2", "sess-B", "", true, false);
        assertEquals(1, registry.size());
        assertEquals("W2", merged.windowId);
        assertEquals("sess-B", merged.ownerKey);
        assertTrue(merged.agentCreated);
        assertFalse("知道是模型建的之后，不再算用户的窗口", merged.userOwned);

        WindowBinding lateWindow = registry.attachWindow("T3", "W3");
        assertEquals("W3", lateWindow.windowId);
        assertEquals("W3", registry.windowIdOf("T3"));
        assertEquals("空窗口号不覆盖已经知道的", "W2", registry.attachWindow("T2", "").windowId);
        assertEquals("W2", registry.windowIdOf("T2"));
    }

    @Test public void aClosedTabIsForgottenAndItsWindowIdIsNoLongerReported() {
        BrowserWindowRegistry registry = new BrowserWindowRegistry();
        registry.register("W1", "T1", "sess-A", "", true, false);
        registry.register("W1", "T1b", "sess-A", "", true, false);
        registry.register("W2", "T2", "sess-B", "", true, false);
        assertNotNull(registry.closed("T1"));
        assertNull("本来就没有的页签关掉时不算错", registry.closed("never-seen"));
        assertEquals(2, registry.size());
        assertEquals("", registry.windowIdOf("T1"));
        List<WindowBinding> left = registry.snapshot();
        assertEquals(2, left.size());
        registry.clear();
        assertEquals(0, registry.size());
    }

    @Test public void aTabAnOwnerStartsUsingIsNoLongerTheUsersWindow() {
        BrowserWindowRegistry registry = new BrowserWindowRegistry();
        registry.register("", "U1", "", "", false, true);
        WindowBinding claimed = registry.claim("U1", "sess-A");
        assertFalse("会话开始用这个页签之后，它不再算用户自己的窗口", claimed.userOwned);
        assertEquals("sess-A", claimed.ownerKey);
        assertEquals(1, registry.size());
        assertNull(registry.claim("", "sess-A"));
    }

    @Test public void blankTargetsAreIgnored() {
        BrowserWindowRegistry registry = new BrowserWindowRegistry();
        assertNull(registry.register("W1", "", "sess-A", "", true, false));
        assertNull(registry.register("W1", null, "sess-A", "", true, false));
        assertEquals(0, registry.size());
    }
}
