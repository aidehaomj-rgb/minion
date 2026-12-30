package com.minion.core.tools.browser;

import com.minion.core.config.Config;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 返工回归（2.4.47 审查 P2-1）：根会话关闭、删除时，把它名下还挂着的浏览器委托一起收走——只收这个根会话的，
 * 不碰长得像的别的会话；不去抢正在写的那个线程手上占着的写门；SessionManager 回收会话时真的调了它。
 */
public class BrowserDelegationFamilyCleanupTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @After public void cleanUp() {
        BrowserDelegationRegistry.clearForTest();
        assertEquals("写门里不该留下占位", 0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
    }

    private ConfirmGate gate() throws Exception {
        return new ConfirmGate(Config.load(tmp.newFolder().toPath()), new FakeConfirmUi(ConfirmUi.Decision.REJECT));
    }

    @Test public void removingAFamilyTakesOnlyThatOwnersDelegations() throws Exception {
        ConfirmGate gate = gate();
        BrowserDelegationRegistry.register(new BrowserDelegation("sP-agent-c1", "sP", null), gate);
        BrowserDelegationRegistry.register(new BrowserDelegation("sP-agent-c2", "sP", "T1"), gate);
        BrowserDelegationRegistry.register(new BrowserDelegation("sP2-agent-c1", "sP2", null), gate);
        BrowserDelegationRegistry.register(new BrowserDelegation("sP-agent2-agent-c", "sP-agent2", null), gate);   // 长得像的另一个父会话
        BrowserDelegationRegistry.register(new BrowserDelegation("s10-agent-x", "s10", null), gate);
        assertEquals(5, BrowserDelegationRegistry.sizeForTest());

        BrowserDelegationRegistry.removeFamilyForOwner("sP");

        assertNull(BrowserDelegationRegistry.find("sP-agent-c1"));
        assertNull(BrowserDelegationRegistry.find("sP-agent-c2"));
        assertNull(BrowserDelegationRegistry.derivedGateFor("sP-agent-c1"));
        assertFalse("这个根会话名下不再有委托", BrowserDelegationRegistry.hasActiveDelegationForOwner("sP"));
        assertEquals(3, BrowserDelegationRegistry.sizeForTest());

        assertSame("别的根会话的委托都还在", gate, BrowserDelegationRegistry.derivedGateFor("sP2-agent-c1"));
        assertNotNull(BrowserDelegationRegistry.find("sP-agent2-agent-c"));
        assertNotNull(BrowserDelegationRegistry.find("s10-agent-x"));
        assertTrue(BrowserDelegationRegistry.hasActiveDelegationForOwner("sP2"));
        assertTrue("只有前缀相同的另一个父会话（sP-agent2）不算 sP 的", BrowserDelegationRegistry.hasActiveDelegationForOwner("sP-agent2"));
        assertTrue(BrowserDelegationRegistry.hasActiveDelegationForOwner("s10"));
    }

    @Test public void blankAndUnknownOwnersChangeNothing() throws Exception {
        ConfirmGate gate = gate();
        BrowserDelegationRegistry.register(new BrowserDelegation("sP-agent-c1", "sP", null), gate);

        BrowserDelegationRegistry.removeFamilyForOwner(null);
        BrowserDelegationRegistry.removeFamilyForOwner("");
        BrowserDelegationRegistry.removeFamilyForOwner("   ");
        assertEquals(1, BrowserDelegationRegistry.sizeForTest());
        BrowserDelegationRegistry.removeFamilyForOwner("sQ");     // 没有这个家族
        BrowserDelegationRegistry.removeFamilyForOwner("s");      // 只是前缀相同
        BrowserDelegationRegistry.removeFamilyForOwner("sP-agent");   // 别拿子会话号当根会话号
        assertEquals(1, BrowserDelegationRegistry.sizeForTest());
        assertTrue(BrowserDelegationRegistry.hasActiveDelegationForOwner("sP"));

        BrowserDelegationRegistry.removeFamilyForOwner(" sP ");    // 首尾空白不算
        assertEquals(0, BrowserDelegationRegistry.sizeForTest());
        BrowserDelegationRegistry.removeFamilyForOwner("sP");      // 重复调用安全
        assertEquals(0, BrowserDelegationRegistry.sizeForTest());
    }

    @Test public void removingTheFamilyDoesNotForceReleaseAWriteStillInFlight() throws Exception {
        BrowserDelegationRegistry.register(new BrowserDelegation("sP-agent-c1", "sP", "T1"), gate());
        assertTrue(BrowserFamilyWriteGate.SHARED.tryEnter("sP", "sP-agent-c1", "T1"));

        BrowserDelegationRegistry.removeFamilyForOwner("sP");

        assertFalse("之后的调用不再进写门", BrowserDelegationRegistry.hasActiveDelegationForOwner("sP"));
        assertEquals("正在写的那一份还占着，由它自己的 finally 释放", 1, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
        assertFalse("占位期间别人仍然进不来", BrowserFamilyWriteGate.SHARED.tryEnter("sP", "sP", "T1"));

        BrowserFamilyWriteGate.SHARED.exit("sP", "sP-agent-c1", "T1");
        assertEquals(0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
        assertTrue("放掉之后这页又能写了", BrowserFamilyWriteGate.SHARED.tryEnter("sP", "sP", "T1"));
        BrowserFamilyWriteGate.SHARED.exit("sP", "sP", "T1");
        assertEquals(0, BrowserFamilyWriteGate.SHARED.trackedKeysForTest());
    }

    @Test public void theSessionManagerClearsTheFamilyWhenTheRootSessionIsReleased() throws Exception {
        File file = new File("src/main/java/com/minion/gui/session/SessionManager.java");
        org.junit.Assume.assumeTrue("不在仓库根目录运行时跳过", file.isFile());
        String source = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n");
        int release = source.indexOf("void releaseBrowserTabLease(String sessionId) {");
        assertTrue(release >= 0);
        String body = source.substring(release, source.indexOf("public void activateSession(", release));

        assertTrue("原来那几步都还在", body.contains("plugins.browserManager().releaseTabLease(sessionId);")
                && body.contains("plugins.browserManager().releaseTabLeaseFamily(sessionId);")
                && body.contains("ChildBrowserLifecycleHooks.unregisterFamily(sessionId);")
                && body.contains("ctx.forgetGateFamily(sessionId);"));
        String call = "try { com.minion.core.tools.browser.BrowserDelegationRegistry.removeFamilyForOwner(sessionId); } catch (RuntimeException ignored) {";
        assertTrue("回收会话时把这个根会话名下的委托一起收走（和其它清理一样隔开异常）", body.contains(call));
        assertTrue("排在会话号判空之后", body.indexOf(call) > body.indexOf("if (sessionId == null || sessionId.trim().isEmpty()) return;"));
    }
}
