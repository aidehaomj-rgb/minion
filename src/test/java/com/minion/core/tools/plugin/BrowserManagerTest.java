package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.*;

/** BrowserManager：path 空返回 null、懒建复用、ofSession 固定注入、reconfigure 换配置、状态里的 Chrome 版本 */
public class BrowserManagerTest {

    @Test
    public void sessionNullWhenPathBlank() {
        BrowserConfig c = new BrowserConfig();          // path 默认 ""
        BrowserManager m = new BrowserManager(c);
        assertNull(m.session());
        c.path = "   ";
        assertNull("纯空白 path 同样视为未配置", m.session());
    }

    @Test
    public void sessionLazilyCreatedAndCached() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\nonexistent\\chrome.exe";         // 只建对象，不拉进程
        BrowserManager m = new BrowserManager(c);
        BrowserSession s1 = m.session();
        assertNotNull(s1);
        assertSame("同一配置下应复用同一 session（不重复建 launcher）", s1, m.session());
    }

    @Test
    public void reconfigureDropsOldSession() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        BrowserManager m = new BrowserManager(c);
        BrowserSession s1 = m.session();
        BrowserConfig next = c.copy();
        next.path = "C:\\b\\chrome.exe";
        next.port = 9444;
        m.reconfigure(next);
        assertEquals(9444, m.config().port);
        assertEquals("C:\\b\\chrome.exe", m.config().path);
        BrowserSession s2 = m.session();
        assertNotNull(s2);
        assertNotSame("重建后应是新的 session 对象", s1, s2);
    }

    @Test
    public void reconfigureToBlankPathDisables() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        BrowserManager m = new BrowserManager(c);
        assertNotNull(m.session());
        BrowserConfig next = c.copy();
        next.path = "";
        m.reconfigure(next);
        assertNull(m.session());
    }

    /** 附着模式：连接用户已经启动的 Chrome，不需要浏览器路径；attach 跟着配置的复制/覆盖走 */
    @Test
    public void attachModeWorksWithoutPathAndFollowsConfigCopy() {
        BrowserConfig c = new BrowserConfig();
        c.attach = true;
        BrowserManager m = new BrowserManager(c);
        assertNotNull("附着模式下 path 为空也有会话", m.session());
        assertTrue(c.copy().attach);
        BrowserConfig next = new BrowserConfig();
        next.attach = false;
        c.copyFrom(next);
        assertFalse(c.attach);
        assertNull(m.session());
    }

    /** 插件开关：附着模式下没填路径也能启用，状态里说明是附着 */
    @Test
    public void pluginCanBeEnabledInAttachModeWithoutAPath() {
        BrowserConfig c = new BrowserConfig();
        BrowserPlugin plugin = new BrowserPlugin(c, new BrowserManager(c), null);
        assertFalse(plugin.canEnable());
        assertEquals("未配置", plugin.statusText());
        c.attach = true;
        assertTrue(plugin.canEnable());
        assertEquals("端口 9222（附着已有 Chrome）", plugin.statusText());
        BrowserConfig toolsForTwoSessions = c.copy();
        List<Tool> first = plugin.createTools(new ToolContext(new Workspace("."), null, null, null));
        List<Tool> second = plugin.createTools(new ToolContext(new Workspace("."), null, null, null));
        assertEquals(5, first.size());
        assertNotSame("两个会话的浏览器工具各是各的实例，页签绑定互不影响", first.get(0), second.get(0));
    }

    @Test
    public void ofSessionAlwaysReturnsInjectedInstance() {
        BrowserSession injected = new BrowserSession(
                new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100));
        BrowserManager m = BrowserManager.ofSession(injected);
        assertSame(injected, m.session());
        m.reconfigure(new BrowserConfig());     // 固定注入模式：无操作
        assertSame(injected, m.session());
        m.shutdown();                           // 不应抛异常
        assertSame(injected, m.session());
    }

    /** 连上之后状态文案带上 Chrome 自己报的版本（/json/version 的 Browser 字段）。MockWebServer 在这里扮演附着模式下的 Chrome：
     *  它报了版本，但它给的调试地址不是 WebSocket（第一次浏览器调用连不上、如实报错）——版本在连之前就已经记下了 */
    @Test
    public void theStatusCarriesTheVersionChromeReportsAfterTheFirstCall() throws Exception {
        final MockWebServer chrome = new MockWebServer();
        chrome.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse().setBody("{\"Browser\":\"Chrome/109.0.5414.120\","
                        + "\"webSocketDebuggerUrl\":\"ws://127.0.0.1:" + chrome.getPort() + "/devtools/browser/abc\"}");
            }
        });
        chrome.start();
        try {
            BrowserConfig c = new BrowserConfig();
            c.attach = true;
            c.port = chrome.getPort();
            BrowserManager m = new BrowserManager(c);
            BrowserPlugin plugin = new BrowserPlugin(c, m, null);
            assertEquals("端口 " + c.port + "（附着已有 Chrome）", plugin.statusText());
            assertNull("没连过 Chrome 时不乱报版本", m.reportedVersion());
            try {
                m.session().diagnosticCursor();
                fail("调试地址上没有 Chrome，这一次调用应当失败");
            } catch (IOException expected) { }
            assertEquals("109.0.5414.120", m.reportedVersion());
            assertEquals("端口 " + c.port + "（Chrome 109.0.5414.120）（附着已有 Chrome）", plugin.statusText());
        } finally {
            chrome.shutdown();
        }
    }

    /** tools.json 里的弹窗策略跟到会话上（BR3）；不认识的值按 ask */
    @Test
    public void theDialogPolicyFromTheConfigReachesTheSession() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\chrome.exe";
        c.dialogPolicy = "dismiss";
        BrowserManager m = new BrowserManager(c);
        assertEquals("dismiss", m.session().dialogPolicy());
        assertEquals("dismiss", c.copy().dialogPolicy);
        c.dialogPolicy = "whatever";
        m.reconfigure(c);
        assertEquals("ask", m.session().dialogPolicy());
        BrowserConfig other = new BrowserConfig();
        other.dialogPolicy = "accept";
        BrowserConfig target = new BrowserConfig();
        target.copyFrom(other);
        assertEquals("accept", target.dialogPolicy);
    }

    @Test
    public void notReadyMessagePointsToSettingsPage() {
        assertEquals("浏览器未就绪：请在 设置 → 插件与工具 → 浏览器操作 → 配置 中填写浏览器路径",
                BrowserManager.NOT_READY);
    }
}
