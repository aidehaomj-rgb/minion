package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.ToolContext;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 右侧「浏览器」面板背后的东西（内网浏览器方案 BR13）在本机真实 Chrome 上的那一份：镜像另开一条独立连接真的收得到画面帧
 * （带页面尺寸 = 来自推流，不是兜底截图）、镜像的就是会话当前的页签、停了就没有帧；只查询的 browserEndpointIfRunning 在端口上没有
 * Chrome 时是 null（不启动）；插件按会话 id 登记的页签句柄就是镜像跟着走的那个；用户在面板上「接管」之后模型的动作被挡下、「继续」之后
 * 带着一条回执恢复、停在登录页时「继续」被拒。页面只来自本机回环上的夹具服务器；Chrome 是测试自己起的无头实例。
 */
public class BrowserMirrorRealTest {
    static BrowserFixtureServer fixtures;
    static RealChrome chrome;

    @BeforeClass public static void startChrome() throws Exception {
        fixtures = BrowserFixtureServer.start();
        chrome = RealChrome.start();          // 没装 Chrome 的机器上这里整类跳过
    }

    @AfterClass public static void stopChrome() {
        if (chrome != null) chrome.close();
        if (fixtures != null) fixtures.stop();
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private BrowserManager manager;
    private BrowserSession session;
    private Workspace workspace;

    @Before public void attach() throws Exception {
        manager = chrome.manager();
        session = manager.session();
        workspace = new Workspace(tmp.newFolder("ws").toString());
    }

    @After public void detach() { manager.shutdown(); }

    /** 审计指回测试自己的临时目录 */
    private void auditBackToTmp() {
        manager.bindAudit(new BrowserAudit(tmp.getRoot().toPath().resolve("audit.jsonl")));
        assertEquals("审计落在临时目录里", tmp.getRoot().toPath().resolve("audit.jsonl"), manager.boundAudit().file());
    }

    private static JsonObject json(String... pairs) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) o.addProperty(pairs[i], pairs[i + 1]);
        return o;
    }

    private static void eventually(String what, long timeoutMs, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    private static final class Recorder implements BrowserMirror.Listener {
        final AtomicInteger frames = new AtomicInteger();
        final List<String> targets = Collections.synchronizedList(new ArrayList<String>());
        final List<String> statuses = Collections.synchronizedList(new ArrayList<String>());
        volatile byte[] lastJpeg;
        volatile int viewportWidth = -1;
        @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) {
            frames.incrementAndGet();
            lastJpeg = jpeg;
            if (viewportWidth > 0) this.viewportWidth = viewportWidth;
        }
        @Override public void status(String text, boolean connected) { statuses.add(text); }
        @Override public void target(String targetId) { targets.add(targetId); }
    }

    private BrowserMirror mirrorOf(final String sessionId, Recorder recorder) {
        return new BrowserMirror(new BrowserMirror.Source() {
            @Override public String browserEndpoint() { return manager.browserEndpointIfRunning(); }
            @Override public String targetId() { return manager.mirrorTargetId(sessionId); }
            @Override public boolean screencastEnabled() { return manager.config().screencast; }
        }, recorder);
    }

    /** 镜像另开一条连接，真的收到带页面尺寸的推流帧（页面一直在重画）；镜像的是会话当前的页签；停了就不再有帧 */
    @Test public void theMirrorReallyReceivesFramesFromASeparateConnection() throws Exception {
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/plain.html")));
        if (!opened.ok) fail("open: " + opened.output);
        // 让页面一直重画（红绿来回换），推流才有源源不断的帧
        session.evaluate("setInterval(function(){var b=document.body;b.style.background=b.style.background==='rgb(255, 0, 0)'?'#0f0':'#f00';},100);'ok'");
        Recorder recorder = new Recorder();
        BrowserMirror mirror = mirrorOf(null, recorder);
        try {
            mirror.start();
            long end = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < end && !(recorder.frames.get() >= 3 && recorder.viewportWidth > 0)) Thread.sleep(25);
            assertTrue("画面帧：statuses=" + recorder.statuses + " frames=" + recorder.frames + " viewportWidth=" + recorder.viewportWidth,
                    recorder.frames.get() >= 3 && recorder.viewportWidth > 0);
            assertNotNull(recorder.lastJpeg);
            assertEquals("是 JPEG", 0xFF, recorder.lastJpeg[0] & 0xFF);
            assertEquals(0xD8, recorder.lastJpeg[1] & 0xFF);
            assertTrue("帧有分量（不是空图）", recorder.lastJpeg.length > 500);
            assertEquals("镜像的就是会话当前的页签", session.currentTabId(), recorder.targets.get(0));
        } finally { mirror.close(); }
        int atStop = recorder.frames.get();
        eventually("镜像线程退出", 5000, () -> !mirror.workerAlive());
        assertEquals("停了之后不再有帧", atStop, recorder.frames.get());
    }

    /** tools.json 里关掉实时画面：照常附着、报状态，但没有任何帧 */
    @Test public void withScreencastOffTheRealMirrorStaysQuiet() throws Exception {
        manager.config().screencast = false;
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/plain.html")));
        if (!opened.ok) fail("open: " + opened.output);
        final List<String> statuses = Collections.synchronizedList(new ArrayList<String>());
        BrowserMirror mirror = new BrowserMirror(new BrowserMirror.Source() {
            @Override public String browserEndpoint() { return manager.browserEndpointIfRunning(); }
            @Override public String targetId() { return manager.mirrorTargetId(null); }
            @Override public boolean screencastEnabled() { return manager.config().screencast; }
        }, new BrowserMirror.Listener() {
            @Override public void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight) { fail("关了实时画面不该有帧"); }
            @Override public void status(String text, boolean connected) { statuses.add(text); }
            @Override public void target(String targetId) { }
        });
        try {
            mirror.start();
            eventually("连上的状态", 15000, () -> !statuses.isEmpty() && statuses.get(statuses.size() - 1).contains("实时画面已关"));
        } finally { mirror.close(); }
    }

    /** 端口上没有 Chrome 时 browserEndpointIfRunning 是 null，而且不会去起进程；有 Chrome 时给出浏览器级端点，并记下它报的版本（面板状态行用） */
    @Test public void browserEndpointIfRunningOnlyReportsAndNeverLaunches() throws Exception {
        int freePort;
        try (ServerSocket free = new ServerSocket(0)) { freePort = free.getLocalPort(); }
        BrowserConfig off = new BrowserConfig();
        off.path = chrome.path; off.port = freePort; off.headless = true; off.timeoutMs = 3000;
        final AtomicInteger launches = new AtomicInteger();
        // 探测用的启动器换成替身：谁要是去走「启动」那条路（pageEndpoint），这里记一笔——不开真进程
        BrowserManager idle = new BrowserManager(off) {
            @Override protected ChromeLauncher probeLauncher() {
                return new ChromeLauncher(off.path, off.port, java.nio.file.Paths.get("."), true, 3000, false) {
                    @Override public String pageEndpoint() { launches.incrementAndGet(); return null; }
                };
            }
        };
        try {
            assertNull("端口上没有 Chrome：null，不启动", idle.browserEndpointIfRunning());
            assertEquals("没有去起进程", 0, launches.get());
            assertTrue("没有配置（既不是附着模式、路径又是空的）：null", new BrowserManager(new BrowserConfig()).browserEndpointIfRunning() == null);
        } finally { idle.shutdown(); }
        String running = manager.browserEndpointIfRunning();
        assertNotNull(running);
        assertTrue(running, running.startsWith("ws://127.0.0.1:" + chrome.port + "/devtools/browser/"));
        assertNotNull("查到端点时顺手记下 Chrome 报的版本", manager.mirrorVersion());
        ChromeLauncher probe = new ChromeLauncher(chrome.config().path, chrome.port, java.nio.file.Paths.get("."), true, 3000, true);
        assertNotNull(probe.browserEndpointIfRunning());
        assertNotNull("启动器自己也记下了版本", probe.reportedVersion());
        assertEquals(manager.mirrorVersion(), probe.reportedVersion());
    }

    /** 插件建工具时按会话 id 登记页签句柄；镜像跟着这个句柄走（这个会话切过页签之后，镜像看的是它自己绑的那个） */
    @Test public void theMirrorFollowsTheTabHandleAPluginBindsForTheSession() throws Exception {
        // 这一条收尾时用不带句柄的 switchTab 切回句柄那个页签——默认口径（2026-12-25 浏览器对标优化 P0-1）下那是「别的对话的专属页签」，
        // 会被租约保护拦下（不带句柄的调用跟着同一条线程上一次的页签走、镜像跟句柄，见 BrowserTabLeaseTest）。这里守的是回退分支：
        // switchTab 改共用的当前页签、页签不分归属（browser.switchTabTouchGlobalCurrent / tabLeaseAutoCreate / tabLeaseEnforced）。
        // 直接改管理器那份配置：会话每次取用都按它算
        manager.config().switchTabTouchGlobalCurrent = true;
        manager.config().tabLeaseAutoCreate = false;
        manager.config().tabLeaseEnforced = false;
        BrowserPlugin plugin = new BrowserPlugin(chrome.config(), manager, null);
        List<Tool> tools = plugin.createTools(new ToolContext(workspace, null, null, null, null, "sess-1"));
        auditBackToTmp();   // 建工具会把审计重新绑到程序目录下（<程序目录>/.minion/browser/audit.jsonl）：测试里指回临时目录，不往仓库里写
        BrowserTabHandle handle = manager.tabHandle("sess-1");
        assertNotNull("按会话 id 登记了句柄", handle);
        assertFalse("还没用过，没绑页签", handle.bound());
        assertNull("别的会话没有", manager.tabHandle("sess-2"));
        assertNull("会话 id 只有空白：当成没有", new ToolContext(workspace, null, null, null, null, "  ").sessionId);
        manager.bindTabHandle("  ", new BrowserTabHandle());
        assertNull("只有空白的会话 id 不登记句柄", manager.tabHandle("  "));
        plugin.createTools(new ToolContext(workspace, null, null, null));   // 不带会话 id：什么都不登记
        auditBackToTmp();
        assertSame("原来登记的还在", handle, manager.tabHandle("sess-1"));

        ToolResult opened = ((BrowserTool) tools.get(0)).execute(json("action", "open", "url", fixtures.url("/plain.html")));
        if (!opened.ok) fail("open: " + opened.output);
        assertTrue("用过之后句柄绑上了页签", handle.bound());
        // 浏览器会话的「当前页签」被别的会话切走了：镜像看的还是这个会话自己绑的那个
        String elsewhere = session.createTab(fixtures.url("/plain.html?elsewhere=1"));
        String home = handle.targetId();
        session.switchTab(elsewhere);
        try {
            assertFalse("浏览器会话的当前页签被切到了别的页签", handle.targetId().equals(session.currentTabId()));
            assertEquals("镜像跟的是这个会话绑的页签，不是会话当前的页签", handle.targetId(), manager.mirrorTargetId("sess-1"));
            handle.bind("");
            assertEquals("句柄没绑页签时退回会话当前的页签", session.currentTabId(), manager.mirrorTargetId("sess-1"));
        } finally { session.switchTab(home); }
        assertEquals("没配置的管理器：空串", "", new BrowserManager(new BrowserConfig()).mirrorTargetId("x"));
    }

    /** 面板的「接管」/「继续」按 minion 会话来：落在它绑定的页签上（那个页签自己的登录暂停原样带着，还停在登录页就拒绝继续），不是浏览器会话此刻的当前页签 */
    @Test public void panelCallsLandOnTheSessionsBoundTab() throws Exception {
        ToolResult first = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/plain.html")));
        if (!first.ok) fail("open: " + first.output);
        String readyTab = session.currentTabId();
        BrowserTabHandle bound = new BrowserTabHandle();
        manager.bindTabHandle("sess-9", bound);
        session.bindHandleAndLease(bound, session.createTab(fixtures.url("/plain.html")));   // 严格隔离：显式认领成这个会话自己的页签（不是浏览器会话此刻的当前页签）
        new BrowserTool(manager, bound).execute(json("action", "open", "url", fixtures.url("/sso.html")));
        JsonObject onLogin = JsonParser.parseString(new BrowserActionTool(manager, workspace, bound)
                .execute(json("action", "status")).output).getAsJsonObject();
        assertEquals("这个会话绑的页签停在登录页上：暂停", "waiting_user", onLogin.get("status").getAsString());
        assertEquals("浏览器会话的当前页签还是那个普通页", readyTab, session.currentTabId());
        assertEquals("ready", session.latchState().get("status").getAsString());

        JsonObject taken = manager.pauseForUserTakeover("sess-9");
        assertEquals("waiting_user", taken.get("status").getAsString());
        assertTrue(taken.get("reason").getAsString(), taken.get("reason").getAsString().contains("需要登录"));
        assertTrue(taken.get("userTakeover").getAsBoolean());
        try { manager.resumeFromUserTakeover("sess-9"); fail("绑的页签还停在登录页上：不能从面板上继续"); }
        catch (IOException still) { assertTrue(still.getMessage(), still.getMessage().contains("还在登录页上")); }
        // 没登记句柄的会话用浏览器会话当前的页签（普通页）：能继续
        JsonObject resumed = manager.resumeFromUserTakeover(null);
        assertTrue(resumed.get("userTakeoverDone").getAsBoolean());
        // 登记过、但还没绑页签的句柄：也用当前页签，而且不替它去绑（绑页签要先有连接，面板不做这个）
        BrowserTabHandle loose = new BrowserTabHandle();
        manager.bindTabHandle("sess-u", loose);
        assertEquals("ready", manager.latchState("sess-u").get("status").getAsString());
        assertFalse("没绑页签的句柄不被顺手绑上", loose.bound());
    }

    /**
     * 面板上「接管」：模型的动作被挡下（换页签、新开页签、用 resume 解除都不行——接管是整个浏览器的事，只能用户点「继续」），
     * 用户亲手点的按钮照做；「继续」：页面稳就恢复，记一条回执；再点一次没有可继续的
     */
    @Test public void takeoverPausesTheSessionAndContinueResumesItWithAReceipt() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(manager, workspace);
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/plain.html")));
        if (!opened.ok) fail("open: " + opened.output);
        String firstTab = session.currentTabId();
        BrowserTabHandle second = new BrowserTabHandle();
        second.bind(session.createTab(fixtures.url("/plain.html?second=1")));   // 接管之前开的第二个页签（不是当前页签）

        try { session.resumeFromUserTakeover(); fail("没有接管过就能继续"); }
        catch (IOException none) { assertTrue(none.getMessage(), none.getMessage().contains("没有「用户接管」")); }

        JsonObject paused = session.pauseForUserTakeover();
        assertEquals("waiting_user", paused.get("status").getAsString());
        assertTrue(paused.get("userTakeover").getAsBoolean());
        assertTrue(paused.get("reason").getAsString(), paused.get("reason").getAsString().contains("用户正在接管"));
        assertTrue("导出记录里带的 automation 状态里也有接管标记", session.automationState().has("userTakeover"));
        ToolResult refused = tool.execute(json("action", "click", "selector", "h1"));
        assertFalse("用户在接管，模型的动作不执行", refused.ok);
        assertTrue(refused.output, refused.output.contains("用户正在接管"));
        ToolResult otherTab = tool.execute(json("action", "new_tab", "value", fixtures.url("/plain.html")));
        assertFalse("接管期间模型不能新开页签", otherTab.ok);
        assertTrue(otherTab.output, otherTab.output.contains("用户正在接管"));
        ToolResult byHandle = new BrowserActionTool(manager, workspace, second).execute(json("action", "new_tab", "value", fixtures.url("/plain.html")));
        assertFalse("带着句柄的工具、按它自己那个页签的暂停状态把关的那条路也要停", byHandle.ok);
        assertTrue(byHandle.output, byHandle.output.contains("用户正在接管"));
        ToolResult switched = tool.execute(json("action", "switch_tab", "targetId", firstTab));
        assertFalse("接管期间模型不能切页签", switched.ok);
        assertTrue(switched.output, switched.output.contains("用户正在接管"));
        ToolResult byModel = tool.execute(json("action", "resume", "userConfirmed", "true", "resumeToken", "x", "selector", "h1"));
        assertFalse("模型不能用 resume 解除用户的接管", byModel.ok);
        assertTrue(byModel.output, byModel.output.contains("用户正在接管"));
        JsonObject still = JsonParser.parseString(tool.execute(json("action", "status")).output).getAsJsonObject();
        assertEquals("接管还挂着", "waiting_user", still.get("status").getAsString());
        assertTrue(still.get("userTakeover").getAsBoolean());
        try { session.back(); fail("模型那边的后退（不经 asUser）也要停"); }
        catch (IOException blocked) { assertTrue(blocked.getMessage(), blocked.getMessage().contains("用户正在接管")); }
        String kept;
        try { kept = session.asUser(() -> session.refresh()); }   // 用户亲手在面板上点的：接管期间照做
        catch (IOException refusedToo) { fail("用户亲手点的刷新不该被接管拦下：" + refusedToo.getMessage()); return; }
        assertTrue(kept, kept.contains("刷新"));

        JsonObject resumed = session.resumeFromUserTakeover();
        assertEquals("ready", resumed.get("status").getAsString());
        assertTrue(resumed.get("userTakeoverDone").getAsBoolean());
        assertFalse("接管标记清掉了", resumed.has("userTakeover"));
        JsonObject status = JsonParser.parseString(tool.execute(json("action", "status")).output).getAsJsonObject();
        boolean receipt = false;
        for (com.google.gson.JsonElement e : status.getAsJsonArray("interactionReceipts"))
            if ("user_takeover".equals(e.getAsJsonObject().get("kind").getAsString())) receipt = true;
        assertTrue("状态里留着「用户已接管完成」的回执: " + status, receipt);
        ToolResult after = tool.execute(json("action", "click", "selector", "h1"));
        assertTrue("继续之后模型的动作又能做了: " + after.output, after.ok || !after.output.contains("用户正在接管"));
    }

    /** 「前进」（面板按钮用的）：在后退之后能回去，回到的是后面那一页；已经在最后时说没有可前进的 */
    @Test public void forwardReturnsToTheNewerHistoryEntryAndSaysSoAtTheEnd() throws Exception {
        BrowserTool browser = new BrowserTool(manager);
        ToolResult first = browser.execute(json("action", "open", "url", fixtures.url("/plain.html?step=1")));
        if (!first.ok) fail("open: " + first.output);
        ToolResult second = browser.execute(json("action", "open", "url", fixtures.url("/plain.html?step=2")));
        if (!second.ok) fail("open: " + second.output);
        try { session.forward(); fail("已经在最后：没有可前进的"); }
        catch (IOException atEnd) { assertTrue(atEnd.getMessage(), atEnd.getMessage().contains("没有可前进的历史页面")); }
        catch (RuntimeException bug) { fail("不是一句说明，而是异常: " + bug); }
        String back = session.back();
        assertTrue(back, back.contains("已后退"));
        assertTrue("后退之后在前面那一页（evaluate 回的是 JSON 编码的字符串，带引号）", session.evaluate("location.search").contains("?step=1"));
        String forward = session.forward();
        assertTrue(forward, forward.contains("已前进"));
        assertTrue("前进回到后面那一页", session.evaluate("location.search").contains("?step=2"));
    }

    /** 停在登录页上点「继续」：拒绝并说清原因；接管标记保留（用户点过「接管」这件事不丢），会话仍是暂停 */
    @Test public void continueIsRefusedWhileStillOnTheLoginPage() throws Exception {
        BrowserActionTool tool = new BrowserActionTool(manager, workspace);
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/sso.html")));
        JsonObject state = JsonParser.parseString(tool.execute(json("action", "status")).output).getAsJsonObject();
        assertEquals("打开来就是登录页：暂停", "waiting_user", state.get("status").getAsString());

        JsonObject taken = session.pauseForUserTakeover();
        assertTrue(taken.get("userTakeover").getAsBoolean());
        assertTrue("原来的暂停原因（需要登录）不被接管盖掉", taken.get("reason").getAsString().contains("需要登录"));
        try { session.resumeFromUserTakeover(); fail("还在登录页上不该能继续"); }
        catch (IOException still) { assertTrue(still.getMessage(), still.getMessage().contains("还在登录页上")); }
        JsonObject after = JsonParser.parseString(tool.execute(json("action", "status")).output).getAsJsonObject();
        assertEquals("仍是暂停", "waiting_user", after.get("status").getAsString());
        assertTrue("接管标记还在", after.get("userTakeover").getAsBoolean());
    }

    /** 没有打开着的页面时点「接管」：报错说明，不会为了接管去连接 / 启动 Chrome；浏览器插件没配置时三个面板入口都是一句说明，不是异常 */
    @Test public void takeoverNeedsAnOpenPageAndAnUnconfiguredManagerOnlySaysSo() throws Exception {
        BrowserSession fresh = chrome.manager().session();
        try { fresh.pauseForUserTakeover(); fail("还没有打开任何页面：没有可以接管的"); }
        catch (IOException none) { assertTrue(none.getMessage(), none.getMessage().contains("还没有打开任何页面")); }
        BrowserManager bare = new BrowserManager(new BrowserConfig()) {
            @Override protected ChromeLauncher.Detection detectBrowser() { return ChromeLauncher.Detection.NONE; }
        };
        String[][] calls = {{"pauseForUserTakeover"}, {"resumeFromUserTakeover"}, {"latchState"}};
        for (String[] call : calls) {
            try {
                if (call[0].equals("pauseForUserTakeover")) bare.pauseForUserTakeover("x");
                else if (call[0].equals("resumeFromUserTakeover")) bare.resumeFromUserTakeover("x");
                else bare.latchState("x");
                fail(call[0] + "：没配置时要报错说明");
            } catch (IOException none) { assertTrue(none.getMessage(), none.getMessage().contains("浏览器插件没有配置")); }
            catch (RuntimeException bug) { fail(call[0] + "：应该是一句说明，不是异常: " + bug); }
        }
    }

    /** 地址不像登录页、但页面上还有可见的密码框时点「继续」：拒绝并说清原因；控件收起来之后就能继续 */
    @Test public void continueIsRefusedWhileLoginControlsAreStillVisible() throws Exception {
        ToolResult opened = new BrowserTool(manager).execute(json("action", "open", "url", fixtures.url("/plain.html")));
        if (!opened.ok) fail("open: " + opened.output);
        session.pauseForUserTakeover();
        // 用户在接管：往页面上放一个密码框的也得是用户亲手点的路径（模型那边的 evaluate 这时是被拦的）
        session.asUser(() -> session.evaluate("var i=document.createElement('input');i.type='password';i.id='pw';document.body.appendChild(i);'ok'"));
        try { session.resumeFromUserTakeover(); fail("页面上还有可见的密码框：不该能继续"); }
        catch (IOException still) { assertTrue(still.getMessage(), still.getMessage().contains("登录 / 验证码控件")); }
        session.asUser(() -> session.evaluate("document.getElementById('pw').remove();'ok'"));
        JsonObject resumed = session.resumeFromUserTakeover();
        assertTrue(resumed.get("userTakeoverDone").getAsBoolean());
    }
}
