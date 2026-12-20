package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** M4-B：浏览器等待人工状态的无锁只读快照（不启动 Chrome、不读原因正文）。 */
public class BrowserNeedsYouTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class SilentCdp extends CdpClient {
        SilentCdp() { super(100, 100); }
        @Override public boolean isConnected() { return false; }
        @Override public JsonObject command(String method, JsonObject params) { return new JsonObject(); }
    }

    @Test public void pausedTabExposesGenericNeedsYouLabelWithoutLaunchingBrowser() throws Exception {
        BrowserSession session = new BrowserSession(new ChromeLauncher("", 1, tmp.getRoot().toPath(), false, 100),
                new SilentCdp());
        assertNull(session.needsYouLabel(""));

        session.reliability().pause("需要登录：密码是 secret-999");
        assertEquals("浏览器等待人工处理", session.needsYouLabel(""));
        assertFalse(session.needsYouLabel("").contains("secret-999"));
        assertFalse(session.needsYouLabel("").contains("登录"));

        // 绑定到某会话的页签句柄（未绑定时仍看当前页签 / noTab）：通过 BrowserManager 只读查询，绝不自动探测 / 启动 Chrome
        BrowserManager manager = BrowserManager.ofSession(session);
        assertEquals("浏览器等待人工处理", manager.existingNeedsYou("sess-1"));
        // 没有建过浏览器会话的管理器：只读返回 null，不触发 detectBrowser
        BrowserManager empty = new BrowserManager(new BrowserConfig()) {
            @Override protected ChromeLauncher.Detection detectBrowser() {
                throw new AssertionError("existingNeedsYou 不得触发 Chrome 探测");
            }
        };
        assertNull(empty.existingNeedsYou("sess-1"));
    }
}
