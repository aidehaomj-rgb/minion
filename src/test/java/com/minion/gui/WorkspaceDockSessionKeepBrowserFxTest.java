package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.gui.artifact.LocalFileLinks;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.TabPane;
import javafx.stage.Stage;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 2.4.46 切对话时正停在「浏览器」页就保持在那儿：各页换到新对话，选中的仍是浏览器页，镜像不停；
 * 用户手动收起的标记不被碰；原来的 clear() 还是回到预览页。JFXPanel 里搭真实的工作区，不开窗口、不连 Chrome。
 */
public class WorkspaceDockSessionKeepBrowserFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel());
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    /** 假浏览器会话：只报页签清单 */
    private static final class FakeSession extends BrowserSession {
        FakeSession() {
            super(new ChromeLauncher(Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString(),
                    1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
        }
        @Override public List<String[]> tabSummaries() { return Collections.singletonList(new String[]{"T-1", "首页", "http://a/"}); }
        @Override public synchronized String currentTabId() { return "T-1"; }
    }

    /** 交出假会话；不提供端点，镜像线程不会去连任何东西 */
    private static final class RecordingBrowserManager extends BrowserManager {
        final FakeSession fake = new FakeSession();
        final BrowserTabHandle handle = new BrowserTabHandle();
        RecordingBrowserManager() {
            super(new BrowserConfig());
            bindTabHandle("s1", handle);
        }
        @Override public BrowserSession session() { return fake; }
        @Override public BrowserSession existingSession() { return fake; }
        @Override public String browserEndpointIfRunning() { return null; }
        @Override public BrowserTabHandle tabHandle(String sessionId) { return handle; }
        @Override public JsonObject latchState(String sessionId) { JsonObject o = new JsonObject(); o.addProperty("status", "ready"); return o; }
        @Override public String mirrorVersion() { return null; }
        @Override public boolean revealPlacedWindow() { return false; }
    }

    private SessionManager manager;
    private WorkspaceDock dock;
    private Stage stage;
    private RecordingBrowserManager browserManager;

    private void setUpRealDock(boolean fullDock) throws Exception {
        Path root = tmp.getRoot().toPath();
        browserManager = new RecordingBrowserManager();
        ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(root)) {
            @Override public BrowserManager browserManager() { return browserManager; }
        };
        Config config = Config.load(root);
        manager = new SessionManager(req -> ConfirmUi.Decision.REJECT, config, root, WorkspaceManager.load(root),
                ModelManager.load(root), Collections.emptyList(), plugins, null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
            @Override public String currentWorkspaceDir() { return null; }
        };
        fx(() -> {
            ArtifactPreviewPane preview = new ArtifactPreviewPane(() -> { },
                    new LocalFileLinks(() -> root, () -> null, p -> { }, err -> { }));
            stage = new Stage();   // 只实例化，从不 show
            dock = new WorkspaceDock(stage, manager, preview, fullDock);
            new Scene(dock, 1000, 700);
            dock.applyCss();
            dock.layout();
            return null;
        });
    }

    @After public void tearDown() throws Exception {
        if (dock != null) fx(() -> { dock.close(); return null; });
        if (manager != null) manager.shutdown();
        if (browserManager != null) browserManager.shutdown();
        assertFalse("全程不弹出 Stage", stage != null && stage.isShowing());
    }

    private SessionHandle handle(String id) throws Exception {
        Session s = Session.create(tmp.newFolder().getAbsolutePath(), "no-model");
        s.id = id;
        return new SessionHandle(id, "ws", s, null, new SessionController(), "t", false, null);
    }

    private int selected() throws Exception { return fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()); }

    @Test public void switchingConversationsWhileWatchingTheBrowserKeepsTheDockThere() throws Exception {
        setUpRealDock(true);
        final SessionHandle first = handle("20261230-120000-000-0001");
        final SessionHandle second = handle("20261230-120000-000-0002");
        fx(() -> { dock.setSession(first); dock.showBrowser(); return null; });
        assertEquals(5, selected());
        assertTrue("停在浏览器页：如实报告", fx(() -> dock.isBrowserTabSelectedForSwitch()));
        assertEquals(5, fx(() -> dock.selectedTabIndexForSessionSwitch()).intValue());
        assertNotNull(dock.browserPane());
        assertTrue(fx(() -> dock.browserPane().shown()));

        fx(() -> { dock.keepBrowserOnSessionSwitch(second); return null; });
        assertEquals("切对话后仍停在浏览器页", 5, selected());
        assertTrue(fx(() -> dock.browserPane().shown()));
        assertFalse("不改用户手动收起的标记", second.suppressBrowserAutoShow);
        assertFalse(first.suppressBrowserAutoShow);
        fx(() -> { dock.setSession(second); return null; });
        assertEquals("重复激活同一句柄不丢", 5, selected());

        fx(() -> { dock.clear(); return null; });
        assertEquals("原来的 clear() 仍回到预览页", 0, selected());
        assertFalse(fx(() -> dock.isBrowserTabSelectedForSwitch()));
    }

    @Test public void theKeepMethodDoesNotMarkTheNewConversationAsManuallyCollapsed() throws Exception {
        setUpRealDock(true);
        final AtomicInteger revealed = new AtomicInteger();
        final SessionHandle first = handle("20261230-120000-000-0001");
        final SessionHandle second = handle("20261230-120000-000-0002");
        fx(() -> { dock.setSession(first); dock.setBrowserAutoShowSuppressSupplier(() -> second.suppressBrowserAutoShow); return null; });
        fx(() -> { dock.setAutoShowContainerReveal(() -> revealed.incrementAndGet()); return null; });
        fx(() -> { dock.showBrowserAutoSelected(); return null; });
        assertEquals(5, selected());
        fx(() -> { dock.keepBrowserOnSessionSwitch(second); return null; });
        assertEquals("走程序性的那一套：不触发自动展开的回调", 0, revealed.get());
        assertFalse(second.suppressBrowserAutoShow);
    }

    @Test public void awayFromTheBrowserPageTheHelpersReportSo() throws Exception {
        setUpRealDock(true);
        fx(() -> { dock.setSession(handle("20261230-120000-000-0003")); return null; });
        assertEquals(0, selected());
        assertFalse("停在预览页：不算正在看浏览器", fx(() -> dock.isBrowserTabSelectedForSwitch()));
        fx(() -> { dock.showRuntime(); return null; });
        assertEquals(3, selected());
        assertFalse(fx(() -> dock.isBrowserTabSelectedForSwitch()));
    }

    @Test public void theClassicInterfaceHasNoBrowserPageSoKeepingItChangesNothing() throws Exception {
        setUpRealDock(false);
        final SessionHandle only = handle("20261230-120000-000-0004");
        fx(() -> { dock.setSession(only); return null; });
        int before = fx(() -> dock.selectedTabIndexForSessionSwitch()).intValue();
        assertFalse("经典界面恒不在浏览器页", fx(() -> dock.isBrowserTabSelectedForSwitch()));
        fx(() -> { dock.keepBrowserOnSessionSwitch(only); return null; });
        assertEquals("经典界面没有浏览器页可停：保持前后选中的还是原来那一页", before, fx(() -> dock.selectedTabIndexForSessionSwitch()).intValue());
        assertFalse(fx(() -> dock.isBrowserTabSelectedForSwitch()));
    }
}
