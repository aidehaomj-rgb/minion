package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.agent.Session;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.browser.BrowserActionTool;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserSite;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

/** 2.4.46 真实页面活动自动挂载：当前对话第一次做真实页面动作并成功时，通知界面「这个会话在用哪个页签」。
 *  全程不连 Chrome；通知只读句柄登记表，不改句柄、不碰租约、不重复发「打开了页面」。 */
public class BrowserAutoActivityMountTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[] REAL_PAGE_ACTIONS = {
            "ax_snapshot", "ax_find", "ax_subtree", "page_text", "table", "table_export", "extract_content", "read_all",
            "click", "type", "select", "select_option", "check", "uncheck", "clear", "press_key", "scroll", "paginate", "upload",
            "xy_click", "xy_drag", "xy_scroll"};
    private static final String[] NOT_A_MOUNTING_ACTIVITY = {
            "open", "new_tab", "switch_tab", "close_tab", "help", "status", "tabs", "wait", "wait_text", "wait_url",
            "site_save", "site_list", "site_get", "site_remove", "flow_save", "flow_list", "flow_run", "download_setup",
            "download_status", "network_idle", "resume", "", "page_text ", null};

    private static boolean autoShowActivity(String action) throws Exception {
        Method m = BrowserActionTool.class.getDeclaredMethod("isWorkspaceAutoShowActivity", String.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(null, action);
    }

    /** 假会话：只回答动作落在哪个页签和 page_text 的正文，别的一概不碰 */
    private static final class StubSession extends BrowserSession {
        String tab = "T-actual";
        boolean fail;
        StubSession() { super(new ChromeLauncher("", 1, Paths.get("."), false, 100), new CdpClient(100, 100)); }
        @Override public String currentTabId() { return tab; }
        @Override public String currentPageUrl() { return "http://127.0.0.1/page"; }
        @Override public BrowserSite currentSite() { return null; }
        @Override public boolean isFlatten() { return false; }
        @Override public <T> T withHandle(BrowserTabHandle handle, String targetId, TabCall<T> call) throws IOException { return call.run(); }
        @Override public JsonObject visiblePageText(int maxChars) throws IOException {
            if (fail) throw new IOException("模拟的读取失败");
            JsonObject o = new JsonObject();
            o.addProperty("text", "hello");
            return o;
        }
    }

    /** 假管理器：交出假会话、记下活动通知；不连 Chrome */
    private static final class FakeManager extends BrowserManager {
        final StubSession stub;
        final List<String[]> notices = new ArrayList<String[]>();
        int pageOpenedCalls;
        FakeManager(StubSession stub) { this(stub, null); }
        FakeManager(StubSession stub, BrowserManager.ActivityListener listener) {
            super(new BrowserConfig());
            this.stub = stub;
            setActivityListener(listener != null ? listener : (sid, tid, act) -> notices.add(new String[]{sid, tid, act}));
            setListener(sid -> pageOpenedCalls++);
        }
        @Override public BrowserSession session() { return stub; }
    }

    /** 一调 session() 就断言失败：用来证明通知这条路不会偷偷启动 Chrome */
    private static final class NoChromeManager extends BrowserManager {
        NoChromeManager(List<String[]> sink) {
            super(new BrowserConfig());
            setActivityListener((sid, tid, act) -> sink.add(new String[]{sid, tid, act}));
        }
        @Override public BrowserSession session() { throw new AssertionError("通知路径不许调 session() 去启动 Chrome"); }
    }

    private static JsonObject args(String action) {
        JsonObject o = new JsonObject();
        o.addProperty("action", action);
        return o;
    }

    private static BrowserTabHandle handleOn(String targetId) {
        BrowserTabHandle handle = new BrowserTabHandle();
        handle.bind(targetId);
        return handle;
    }

    private BrowserActionTool tool(FakeManager manager, BrowserTabHandle handle) throws Exception {
        return new BrowserActionTool(manager, new Workspace(tmp.newFolder().toString()), handle);
    }

    @Test public void onlyRealPageActionsCountAsWorkspaceAutoShowActivities() throws Exception {
        for (String action : REAL_PAGE_ACTIONS) assertTrue(action, autoShowActivity(action));
        for (String action : NOT_A_MOUNTING_ACTIVITY) assertFalse(String.valueOf(action), autoShowActivity(action));
    }

    @Test public void aSuccessfulPageActionNotifiesWithTheTabTheActionLandedOnAndNeverRepeatsPageOpened() throws Exception {
        FakeManager manager = new FakeManager(new StubSession());
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("s1", handle);
        ToolResult out = tool(manager, handle).execute(args("page_text"));
        assertTrue(out.output, out.ok);
        assertEquals(1, manager.notices.size());
        assertArrayEquals(new String[]{"s1", "T-actual", "page_text"}, manager.notices.get(0));
        assertEquals("open、new_tab 已经各通知过一次，这里不再发「打开了页面」", 0, manager.pageOpenedCalls);
        assertEquals("句柄没被动过", "T-handle", handle.targetId());
    }

    @Test public void theTargetPrefersTheActualTabThenTheBoundHandleThenTheTabNamedInTheCall() throws Exception {
        FakeManager manager = new FakeManager(new StubSession());
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("s1", handle);
        tool(manager, handle).execute(args("page_text"));
        assertArrayEquals("动作真正落在的页签优先", new String[]{"s1", "T-actual", "page_text"}, manager.notices.get(0));

        manager.stub.tab = "";
        JsonObject named = args("page_text");
        named.addProperty("targetId", "T-named");
        tool(manager, handle).execute(named);
        assertArrayEquals("不知道落在哪时用绑定句柄的页签，而不是调用里随手指的页签", new String[]{"s1", "T-handle", "page_text"}, manager.notices.get(1));
    }

    @Test public void aFailedActionDoesNotNotify() throws Exception {
        FakeManager manager = new FakeManager(new StubSession());
        manager.stub.fail = true;
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("s1", handle);
        ToolResult out = tool(manager, handle).execute(args("page_text"));
        assertFalse(out.output, out.ok);
        assertTrue("没成功的动作不算当前对话在用浏览器", manager.notices.isEmpty());
    }

    @Test public void actionsOutsideTheListDoNotNotifyEvenWhenTheySucceed() throws Exception {
        FakeManager manager = new FakeManager(new StubSession());
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("s1", handle);
        assertTrue(tool(manager, handle).execute(args("help")).ok);
        assertFalse("不认识的动作会失败，也不通知", tool(manager, handle).execute(args("no-such-action")).ok);
        assertTrue(manager.notices.isEmpty());
    }

    @Test public void theNoticeCarriesTheChildSessionTheHandleIsRegisteredTo() throws Exception {
        FakeManager manager = new FakeManager(new StubSession());
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("20261230-120000-000-0001-agent-c1", handle);
        tool(manager, handle).execute(args("page_text"));
        assertEquals(1, manager.notices.size());
        assertEquals("20261230-120000-000-0001-agent-c1", manager.notices.get(0)[0]);
    }

    @Test public void noNoticeWithoutARegisteredHandleOrATarget() throws Exception {
        List<String[]> sink = new ArrayList<String[]>();
        NoChromeManager manager = new NoChromeManager(sink);
        BrowserTabHandle registered = handleOn("T-registered");
        manager.bindTabHandle("s1", registered);
        BrowserTabHandle blankOwner = handleOn("T-blank-owner");
        manager.bindTabHandle("   ", blankOwner);
        BrowserTabHandle unregistered = handleOn("T-unregistered");

        manager.browserActivity(null, "T-x", "click");
        manager.browserActivity(unregistered, "T-x", "click");
        manager.browserActivity(registered, null, "click");
        manager.browserActivity(registered, "   ", "click");
        manager.browserActivity(blankOwner, "T-x", "click");
        assertTrue("句柄没登记、登记的会话号是空白、页签是空白：都不通知", sink.isEmpty());

        manager.browserActivity(registered, "  T-x ", "click");
        assertEquals(1, sink.size());
        assertArrayEquals(new String[]{"s1", "T-x", "click"}, sink.get(0));
    }

    @Test public void aListenerThatThrowsDoesNotBreakTheToolResult() throws Exception {
        FakeManager manager = new FakeManager(new StubSession(), (sid, tid, act) -> { throw new IllegalStateException("界面正忙"); });
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("s1", handle);
        ToolResult out = tool(manager, handle).execute(args("page_text"));
        assertTrue("界面那边的异常不能连累工具的返回", out.ok);
    }

    @Test public void withoutAnActivityListenerNothingHappens() throws Exception {
        FakeManager manager = new FakeManager(new StubSession());
        manager.setActivityListener(null);
        BrowserTabHandle handle = handleOn("T-handle");
        manager.bindTabHandle("s1", handle);
        assertTrue(tool(manager, handle).execute(args("page_text")).ok);
        assertTrue(manager.notices.isEmpty());
        assertEquals(0, manager.pageOpenedCalls);
    }

    @Test public void notifyingNeverStartsChrome() {
        List<String[]> sink = new ArrayList<String[]>();
        NoChromeManager manager = new NoChromeManager(sink);
        BrowserTabHandle handle = handleOn("T-1");
        manager.bindTabHandle("s1", handle);
        manager.browserActivity(handle, "T-1", "ax_snapshot");
        assertEquals("session() 一调就断言失败，走到这里说明通知只读登记表", 1, sink.size());
    }

    @Test public void theCurrentConversationAndItsChildrenAreAdmittedOthersAreNot() throws Exception {
        SessionHandle h = handle("20261230-120000-000-0001");
        SessionHandle other = handle("20261230-120000-000-0002");
        assertTrue(MainWindow.canAutoShowBrowserFor(h, h.id));
        assertTrue(MainWindow.canAutoShowBrowserFor(h, h.id + "-agent-child-1"));
        assertFalse("别的对话的动作不抢视图", MainWindow.canAutoShowBrowserFor(h, other.id));
        assertFalse(MainWindow.canAutoShowBrowserFor(h, other.id + "-agent-child-1"));
        assertFalse(MainWindow.canAutoShowBrowserFor(h, h.id + "-agent-"));
        assertFalse(MainWindow.canAutoShowBrowserFor(h, null));
        assertFalse(MainWindow.canAutoShowBrowserFor(null, h.id));
        h.deleted = true;
        assertFalse(MainWindow.canAutoShowBrowserFor(h, h.id));
    }

    private SessionHandle handle(String id) throws Exception {
        Session s = Session.create(tmp.newFolder().getAbsolutePath(), "test-model");
        s.id = id;
        return new SessionHandle(id, "ws", s, null, new SessionController(), "t", false, null);
    }

    @Test public void theWhitelistIsExactlyTheDocumentedList() throws Exception {
        Method m = BrowserActionTool.class.getDeclaredMethod("isWorkspaceAutoShowActivity", String.class);
        assertEquals("包内可见的静态方法", 0, m.getModifiers() & java.lang.reflect.Modifier.PRIVATE);
        List<String> counted = new ArrayList<String>();
        for (String action : Arrays.asList("ax_snapshot", "ax_find", "ax_subtree", "page_text", "table", "table_export",
                "extract_content", "read_all", "click", "type", "select", "select_option", "check", "uncheck", "clear",
                "press_key", "scroll", "paginate", "upload", "xy_click", "xy_drag", "xy_scroll")) if (autoShowActivity(action)) counted.add(action);
        assertEquals(22, counted.size());
    }
}
