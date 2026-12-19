package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserAudit;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.BrowserWindow;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/** BrowserManager：path 空返回 null、懒建复用、ofSession 固定注入、reconfigure 换配置、状态里的 Chrome 版本、站点策略与审计 */
public class BrowserManagerTest {

    private static BrowserManager managerWithoutDetection(BrowserConfig c) {
        return new BrowserManager(c) {
            @Override protected ChromeLauncher.Detection detectBrowser() { return ChromeLauncher.Detection.NONE; }
        };
    }

    /** 站点策略 / 危险动作 / 审计开关（内网浏览器方案 BR8）：配置复制跟着走；建会话时按 tools.json 装上策略；改回空的就没有限制 */
    @Test
    public void policyFollowsConfigCopyAndIsInstalledOnTheSession() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        c.allowedOrigins = "http://oa.corp"; c.deniedOrigins = "http://bad.corp"; c.dangerousPatterns = "删除, css=button.danger"; c.auditEnabled = false;
        BrowserConfig copy = c.copy();
        assertEquals("http://oa.corp", copy.allowedOrigins);
        assertEquals("http://bad.corp", copy.deniedOrigins);
        assertEquals("删除, css=button.danger", copy.dangerousPatterns);
        assertFalse(copy.auditEnabled);
        BrowserConfig target = new BrowserConfig();
        target.copyFrom(c);
        assertEquals("http://oa.corp", target.allowedOrigins);
        assertEquals("http://bad.corp", target.deniedOrigins);
        assertEquals("删除, css=button.danger", target.dangerousPatterns);
        assertFalse(target.auditEnabled);
        BrowserManager m = new BrowserManager(c);
        BrowserSession s = m.session();
        assertEquals(Arrays.asList("http://oa.corp"), s.policy().allowedOrigins());
        assertEquals(Arrays.asList("http://bad.corp"), s.policy().deniedOrigins());
        assertEquals(Arrays.asList("删除"), s.policy().dangerousTexts());
        assertEquals(Arrays.asList("button.danger"), s.policy().dangerousSelectors());
        assertTrue(s.policy().restricted());
        BrowserConfig cleared = new BrowserConfig();
        cleared.path = "C:\\a\\chrome.exe";
        m.reconfigure(cleared);
        assertFalse("改回空的：新会话没有任何限制", m.session().policy().restricted());
        assertEquals("", m.session().policy().problem());
    }

    /** 站点并发锁（内网浏览器方案 BR10）：配置复制跟着走；建出来的每个会话都挂在共用的那一份锁上、等多久按 tools.json；默认 0 = 不加锁 */
    @Test
    public void siteLockFollowsTheConfigAndEverySessionUsesTheSharedOne() {
        assertEquals("默认不加锁", 0, new BrowserConfig().siteLockTimeoutMs);
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        c.siteLockTimeoutMs = 5000;
        assertEquals("复制跟着走", 5000, c.copy().siteLockTimeoutMs);
        BrowserConfig target = new BrowserConfig();
        target.copyFrom(c);
        assertEquals(5000, target.siteLockTimeoutMs);
        BrowserManager m = new BrowserManager(c), other = new BrowserManager(c);
        assertEquals(5000, m.session().siteLockTimeoutMs());
        assertSame(com.minion.core.tools.browser.SiteLockManager.shared(), m.session().siteLocks());
        assertSame("两个会话（两个管理器）用的是同一份锁", m.session().siteLocks(), other.session().siteLocks());
        BrowserConfig off = new BrowserConfig();
        off.path = "C:\\a\\chrome.exe";
        m.reconfigure(off);
        assertEquals("改回 0：不加锁", 0, m.session().siteLockTimeoutMs());
        // 会话上直接改（测试 / 以后的批量作业用）：负数按 0；不指定锁就用共用的那一份
        m.session().setSiteLock(null, -5);
        assertEquals("负数按 0", 0, m.session().siteLockTimeoutMs());
        assertSame("不指定锁就用共用的那一份", com.minion.core.tools.browser.SiteLockManager.shared(), m.session().siteLocks());
        m.session().setSiteLock(com.minion.core.tools.browser.SiteLockManager.create(), 250);
        assertEquals(250, m.session().siteLockTimeoutMs());
        assertNotSame(com.minion.core.tools.browser.SiteLockManager.shared(), m.session().siteLocks());
        other.shutdown();
    }

    /** 下载目录（内网浏览器方案 BR11）：配置复制跟着走；建会话时按 tools.json 装上；空 / 空白 = 默认的 browser-downloads */
    @Test
    public void downloadDirFollowsTheConfigAndBlankMeansTheDefault() {
        assertEquals("", new BrowserConfig().downloadDir);
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        c.downloadDir = "downloads/oa";
        assertEquals("downloads/oa", c.copy().downloadDir);
        BrowserConfig target = new BrowserConfig();
        target.copyFrom(c);
        assertEquals("downloads/oa", target.downloadDir);
        BrowserManager m = new BrowserManager(c);
        assertEquals("downloads/oa", m.session().defaultDownloadDir());
        assertEquals("browser-downloads", BrowserSession.DEFAULT_DOWNLOAD_DIR);
        c.downloadDir = "  ";
        m.reconfigure(c);
        assertEquals("browser-downloads", m.session().defaultDownloadDir());
    }

    /** 审计默认开；没挂审计文件的管理器什么都不记；开关每次都现看，看记录不受开关影响 */
    @Test
    public void auditIsOnByDefaultAndTheSwitchIsReadEveryTime() throws Exception {
        assertTrue(new BrowserConfig().auditEnabled);
        BrowserConfig c = new BrowserConfig();
        BrowserManager m = new BrowserManager(c);
        assertNull("不是插件建出来的（没挂审计）就不记", m.audit());
        assertNull(m.boundAudit());
        Path dir = Files.createTempDirectory("minion-audit-test");
        try {
            BrowserAudit audit = new BrowserAudit(dir.resolve("audit.jsonl"));
            m.bindAudit(audit);
            assertSame(audit, m.audit());
            assertFalse("挂上不等于建文件", Files.exists(dir.resolve("audit.jsonl")));
            c.auditEnabled = false;
            assertNull("关掉就不记", m.audit());
            assertSame("看之前的记录不受开关影响", audit, m.boundAudit());
            c.auditEnabled = true;
            assertSame(audit, m.audit());
        } finally { try (Stream<Path> walk = Files.walk(dir)) { walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } }); } }
    }

    @Test
    public void sessionNullWhenPathBlankAndDetectionFindsNone() {
        BrowserConfig c = new BrowserConfig();
        BrowserManager m = managerWithoutDetection(c);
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
    public void reconfigureToBlankPathUsesDetectionAndFailsClosedWhenNoneIsFound() {
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\a\\chrome.exe";
        BrowserManager m = managerWithoutDetection(c);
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
        BrowserManager m = managerWithoutDetection(c);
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
        assertEquals("默认启用；首次使用自动探测 Chrome", plugin.statusText());
        c.attach = true;
        assertTrue(plugin.canEnable());
        assertEquals("端口 9222（附着已有 Chrome）", plugin.statusText());
        BrowserConfig toolsForTwoSessions = c.copy();
        List<Tool> first = plugin.createTools(new ToolContext(new Workspace("."), null, null, null));
        List<Tool> second = plugin.createTools(new ToolContext(new Workspace("."), null, null, null));
        assertEquals("默认 4 个浏览器工具 + 批量入口；任意 JS 默认不注入", 5, first.size());
        assertNotSame("两个会话的浏览器工具各是各的实例，页签绑定互不影响", first.get(0), second.get(0));
    }

    @Test
    public void blankPathIsResolvedByTheFirstBackgroundToolCall() {
        BrowserConfig c = new BrowserConfig();
        final int[] probes = {0};
        BrowserManager m = new BrowserManager(c) {
            @Override protected ChromeLauncher.Detection detectBrowser() {
                probes[0]++;
                return ChromeLauncher.Detection.known("C:\\detected\\chrome.exe", "109.0.5414.120");
            }
        };
        BrowserSession session = m.session();
        assertNotNull(session);
        assertEquals("C:\\detected\\chrome.exe", c.path);
        assertSame(session, m.session());
        assertEquals("只在首次建会话时探测", 1, probes[0]);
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

    // ==================== minion 一打开浏览器，工作区右侧就直接显示页面（2026-12-18） ====================

    /** 一直活着的进程替身（输出流是空的：读输出的线程立刻读到结尾） */
    private static final class LiveProcess extends Process {
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { throw new IllegalThreadStateException("还在跑"); }
        @Override public boolean isAlive() { return true; }
        @Override public void destroy() { }
    }

    /** 启动器换成替身：记下「minion 自己启动 Chrome 之后」登记了哪些事（不起任何进程） */
    private static BrowserManager managerWithRecordingLaunchers(BrowserConfig c, final List<Consumer<Process>> hooks) {
        return new BrowserManager(c) {
            @Override protected ChromeLauncher.Detection detectBrowser() { return ChromeLauncher.Detection.NONE; }
            @Override protected ChromeLauncher newLauncher(String path) {
                return new ChromeLauncher(path, 9222, Paths.get("."), false, 1000) {
                    @Override public ChromeLauncher afterLaunch(Consumer<Process> hook) { hooks.add(hook); return this; }
                };
            }
        };
    }

    /** minion 自己启动的、有界面的 Chrome：启动之后的事交给「窗口」（把它的窗口放到 minion 主窗口后面）；
     *  附着模式（不是 minion 起的）、无头模式（没有窗口）、没配置（没有会话）都不交 */
    @Test
    public void chromeThatMinionLaunchesItselfIsHandedToTheWindowKeeper() {
        final List<Consumer<Process>> hooks = new ArrayList<Consumer<Process>>();
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\chrome.exe";
        managerWithRecordingLaunchers(c, hooks).session();
        assertEquals("minion 自己启动的有界面 Chrome：登记了一件事", 1, hooks.size());
        BrowserConfig attach = c.copy();
        attach.attach = true;
        managerWithRecordingLaunchers(attach, hooks).session();
        assertEquals("附着模式：不是 minion 起的", 1, hooks.size());
        BrowserConfig headless = c.copy();
        headless.headless = true;
        managerWithRecordingLaunchers(headless, hooks).session();
        assertEquals("无头模式没有窗口", 1, hooks.size());
        managerWithRecordingLaunchers(new BrowserConfig(), hooks).session();
        assertEquals("没配置就没有会话", 1, hooks.size());
    }

    /** 登记的那件事 = Chrome 的窗口一出来就放到 minion 主窗口后面；面板说「被盖住就不出画面」时再放回前面，只放得了一次 */
    @Test
    public void theWindowIsPutBehindTheMainWindowAndCanBeBroughtBackOnlyOnce() throws Exception {
        final List<Consumer<Process>> hooks = new ArrayList<Consumer<Process>>();
        BrowserConfig c = new BrowserConfig();
        c.path = "C:\\chrome.exe";
        BrowserManager m = managerWithRecordingLaunchers(c, hooks);
        m.setMainWindow(() -> 77L);
        final List<Long> windows = Collections.synchronizedList(new ArrayList<Long>());
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        m.useWindow(new BrowserWindow(new BrowserWindow.Native() {
            @Override public boolean available() { return true; }
            @Override public long pidOf(Process chrome) { return 4321L; }
            @Override public java.util.Set<Long> childChromePids() { return Collections.<Long>emptySet(); }
            @Override public List<Long> visibleWindows(long pid) { synchronized (windows) { return new ArrayList<Long>(windows); } }
            @Override public boolean placeBehind(long hwnd, long front) { calls.add("behind " + hwnd + " " + front); return true; }
            @Override public boolean bringToTop(long hwnd) { calls.add("front " + hwnd); return true; }
            @Override public long foreground() { return 0; }
            @Override public boolean activate(long hwnd) { return true; }
        }, 5000, 60, 10));
        m.session();
        windows.add(500L);
        hooks.get(0).accept(new LiveProcess());
        long end = System.currentTimeMillis() + 5000;
        while (!m.placedBehind() && System.currentTimeMillis() < end) Thread.sleep(10);
        assertTrue("窗口放到了 minion 主窗口后面：" + calls, calls.contains("behind 500 77"));
        assertTrue("面板要它放回前面：放了", m.revealPlacedWindow());
        assertTrue(calls.toString(), calls.contains("front 500"));
        assertFalse("只放得了一次", m.revealPlacedWindow());
        m.shutdown();
        assertFalse("Chrome 关了：忘掉这个窗口", m.placedBehind());
    }

    /** 模型打开了页面 → 转给界面，带的是这个句柄登记给的那个会话；没登记过的句柄带 null；没人在听就什么都不做 */
    @Test
    public void openingAPageIsPassedToTheListenerWithTheSessionsId() {
        BrowserManager m = new BrowserManager(new BrowserConfig());
        final List<String> seen = new ArrayList<String>();
        m.setListener(seen::add);
        BrowserTabHandle mine = new BrowserTabHandle();
        m.bindTabHandle("s-7", mine);
        m.pageOpened(mine);
        assertEquals(Collections.singletonList("s-7"), seen);
        m.pageOpened(new BrowserTabHandle());
        assertEquals("没登记过的句柄：null", Arrays.asList("s-7", (String) null), seen);
        m.setListener(null);
        m.pageOpened(mine);
        assertEquals("没人在听：什么都不做", 2, seen.size());
    }
}
