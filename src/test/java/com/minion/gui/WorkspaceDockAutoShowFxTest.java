package com.minion.gui;

import com.google.gson.JsonObject;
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
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.TabPane;
import javafx.stage.Stage;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** P2-1 回归：真实 WorkspaceDock 回调回路 + 生产 Platform.runLater 异步 poster，多批事件自动显示只触发一次。 */
public class WorkspaceDockAutoShowFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(JFXPanel::new);
        Platform.setImplicitExit(false);
    }

    private static <T> T fx(Callable<T> c) throws Exception {
        FutureTask<T> f = new FutureTask<T>(c);
        Platform.runLater(f);
        return f.get(30, TimeUnit.SECONDS);
    }

    private static void eventually(String what, Callable<Boolean> cond) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            if (cond.call()) return;
            Thread.sleep(25);
        }
        fail("等不到：" + what);
    }

    private static final class FakeSession extends BrowserSession {
        final AtomicInteger tabSummariesReads = new AtomicInteger();
        FakeSession() {
            super(new ChromeLauncher(Paths.get(System.getProperty("java.io.tmpdir"), "minion-no-such-chrome.exe").toString(),
                    1, Paths.get("."), false, 1000), new CdpClient(1000, 1000));
        }
        @Override public List<String[]> tabSummaries() { tabSummariesReads.incrementAndGet(); return Collections.singletonList(new String[]{"T-1", "首页", "http://a/"}); }
        @Override public synchronized String currentTabId() { return "T-1"; }
    }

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

    private void setUpRealDock() throws Exception {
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
            stage = new Stage();   // 只实例化从不 show
            dock = new WorkspaceDock(stage, manager, preview, true);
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
    }

    private static void emitRealHubAction(BrowserSession session, int batch, double x, double y) throws Exception {
        Thread t = new Thread(() -> {
            com.minion.core.tools.browser.cursor.BrowserAgentActionHub.Action a =
                    session.agentActions().begin("点击", "clicking");
            a.aim(x, y, "PLAN_POINT");
            a.press(x, y);
            a.release(x, y);
            a.result(true, false, "ok");
            a.end();
        }, "test-hub-emitter-" + batch);
        t.start();
        t.join(5000);
    }

    private static Button findButton(Parent root, String text) {
        for (Node n : root.getChildrenUnmodifiable()) {
            if (n instanceof Button && text.equals(((Button) n).getText())) return (Button) n;
            if (n instanceof Parent) {
                Button hit = findButton((Parent) n, text);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    @Test public void realWorkspaceDockAutoShowFiresOnceAcrossMultipleAsyncBatchesAndManualEntryUnchanged() throws Exception {
        setUpRealDock();
        BrowserDockPane browser = dock.browserPane();
        assertNotNull(browser);
        assertEquals(0, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
        assertFalse(browser.shown());
        eventually("桥接已订阅当前会话 hub（binder 自动或 panelShown 触发）", () -> fx(() -> browser.cursorBridge().isSubscribed()));

        // 第 1 批真实 hub 动作事件：自动切到「浏览器」页一次
        emitRealHubAction(browserManager.fake, 1, 120, 130);
        eventually("首个浏览器事件自动显示到第 5 个「浏览器」页签", () -> fx(() ->
                browser.cursorBridge().autoShowCount() == 1
                        && ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex() == 5
                        && browser.shown()));

        // 排空所有异步 Platform.runLater（含若旧实现误投的 onManualOpen(autoShown=false)）
        Thread.sleep(200);
        fx(() -> null);
        browser.pausePolling();   // 关掉 3 秒状态轮询，排除无关后台刷新，只看自动显示副作用
        int tabSummaryReadsAfterFirstShow = browserManager.fake.tabSummariesReads.get();

        // 再连续发 3 批独立事件（每批之间留出 FX 异步排空窗口）：旧实现会被异步 onManualOpen 改回 autoShown=false 导致批批重切
        for (int batch = 2; batch <= 4; batch++) {
            emitRealHubAction(browserManager.fake, batch, 120 + batch * 20, 130 + batch * 20);
            Thread.sleep(100);
            fx(() -> null);
        }
        Thread.sleep(200);
        fx(() -> null);

        assertEquals("多批后续事件后 autoShowCount 仍为 1", 1, browser.cursorBridge().autoShowCount());
        assertEquals("浏览器页内不重读页签清单（没有重复 setSession/reloadTabs 挤占后台队列）",
                tabSummaryReadsAfterFirstShow, browserManager.fake.tabSummariesReads.get());
        assertEquals(5, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
        assertFalse("自动显示从不弹出 / 显示窗口", stage.isShowing());

        // 用户手动切到「预览」页 → 不拽回
        fx(() -> { ((TabPane) dock.getCenter()).getSelectionModel().select(0); return null; });
        emitRealHubAction(browserManager.fake, 5, 300, 300);
        Thread.sleep(200);
        fx(() -> null);
        assertEquals(0, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
        assertEquals(1, browser.cursorBridge().autoShowCount());

        // 用户手动点运行页的「打开浏览器」按钮（runtime.setOpenBrowser(this::showBrowser) → showBrowser(true)）：原有手动行为不变
        Button openBtn = fx(() -> findButton(dock, "打开浏览器"));
        assertNotNull("运行页有「打开浏览器」按钮", openBtn);
        fx(() -> { openBtn.fire(); return null; });
        assertEquals("手动点按钮立刻切到浏览器页", 5, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
        assertTrue(browser.shown());
        Thread.sleep(150);
        fx(() -> null);
        // 手动打开经 onManualOpen 重新允许一次自动显示：之后一批动作最多再补一次幂等 showBrowser，随后不再反复
        emitRealHubAction(browserManager.fake, 6, 400, 400);
        Thread.sleep(200);
        fx(() -> null);
        int afterManualNextBatch = browser.cursorBridge().autoShowCount();
        assertTrue("手动打开后重臂一次 ≤2", afterManualNextBatch <= 2 && afterManualNextBatch >= 1);
        emitRealHubAction(browserManager.fake, 7, 420, 420);
        Thread.sleep(200);
        fx(() -> null);
        assertEquals("重臂的那一次之后不再反复切页", afterManualNextBatch, browser.cursorBridge().autoShowCount());
        assertFalse(stage.isShowing());
    }

    /** 回归内网 2.4.35：工作区默认收起（不在 workspaceSplit 且启动 suspend 过）时，
     *  非 open/new_tab 的浏览器动作事件也要走完整展开入口把 dock 放回分栏并选中「浏览器」页；
     *  用户手动收起（suppressBrowserAutoShow=true）同轮不拽回；新轮 running 清 false 后同一 session 能再自动展开一次。 */
    @Test public void autoShowExpandsCollapsedSplitAndRespectsSuppressAndNewTurnReset() throws Exception {
        setUpRealDock();
        com.minion.core.agent.Session coreSession = com.minion.core.agent.Session.create(tmp.getRoot().getAbsolutePath(), "no-model");
        final com.minion.gui.session.SessionHandle handle = new com.minion.gui.session.SessionHandle(
                coreSession.id, "ws", coreSession, null, new com.minion.gui.session.SessionController(), "t", false, null);
        final java.util.concurrent.atomic.AtomicReference<WorkspaceDock> wdRef = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<javafx.scene.control.SplitPane> splitRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Button> reportRef = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            fx(() -> {
                ArtifactPreviewPane preview2 = new ArtifactPreviewPane(() -> { },
                        new LocalFileLinks(() -> tmp.getRoot().toPath(), () -> null, p -> { }, err -> { }));
                Stage st2 = new Stage();   // 只实例化从不 show
                WorkspaceDock wd = new WorkspaceDock(st2, manager, preview2, true);
                wd.setSession(handle);
                javafx.scene.control.SplitPane split = new javafx.scene.control.SplitPane();
                split.getItems().add(new javafx.scene.control.Label("对话区"));
                split.getItems().add(wd);
                new Scene(split, 1000, 700);
                split.applyCss();
                split.layout();
                // 与 MainWindow 启动 / closeArtifactPreview 完全一致：从分栏移除并 suspend
                split.getItems().remove(wd);
                wd.suspend();
                Button report = new Button("工作区");
                report.getStyleClass().add("workspace-top-action");
                // 与 MainWindow.revealBrowserWorkspace 相同的两步委托：容器层完整展开 + 选中浏览器页（不触发 manual 去抖重置）
                wd.setAutoShowContainerReveal(() -> {
                    MainWindow.expandBrowserWorkspaceDock(split, wd, report, 0.62);
                    wd.showBrowserAutoSelected();
                });
                wd.setBrowserAutoShowSuppressSupplier(() -> handle.suppressBrowserAutoShow);
                wdRef.set(wd);
                splitRef.set(split);
                reportRef.set(report);
                return null;
            });
            final BrowserDockPane browser = wdRef.get().browserPane();
            assertFalse("初始面板不在分栏（收起态）", fx(() -> splitRef.get().getItems().contains(wdRef.get())));
            assertFalse(fx(() -> browser.shown()));
            eventually("桥接订阅当前会话 hub", () -> fx(() -> browser.cursorBridge().isSubscribed()));
            assertEquals(0, (int) fx(() -> browser.cursorBridge().autoShowCount()));

            // 首个非 open/new_tab 动作（点击批次）：完整展开入口把 dock 放回 SplitPane
            emitRealHubAction(browserManager.fake, 1, 140, 150);
            eventually("首轮浏览器动作把 dock 放回分栏、选中浏览器页并开始镜像", () -> fx(() ->
                    splitRef.get().getItems().contains(wdRef.get())
                            && browser.cursorBridge().autoShowCount() == 1
                            && ((TabPane) wdRef.get().getCenter()).getSelectionModel().getSelectedIndex() == 5
                            && browser.shown()));
            assertTrue(fx(() -> reportRef.get().getStyleClass().contains("workspace-top-active")));
            double divider = fx(() -> splitRef.get().getDividerPositions()[0]);
            assertTrue("分隔条已恢复到合理位置，实际 " + divider, divider > 0.2 && divider < 0.9);

            // 用户手动收起：suppressBrowserAutoShow=true，同轮动作不拽回
            fx(() -> {
                handle.suppressBrowserAutoShow = true;
                splitRef.get().getItems().remove(wdRef.get());
                wdRef.get().suspend();
                return null;
            });
            emitRealHubAction(browserManager.fake, 2, 200, 210);
            Thread.sleep(200);
            fx(() -> null);
            assertFalse(fx(() -> splitRef.get().getItems().contains(wdRef.get())));
            assertEquals(1, (int) fx(() -> browser.cursorBridge().autoShowCount()));

            // 新一轮 running：MainWindow 清 false + resetBrowserAutoShowForNewTurn → 同一 BrowserSession/同一 sessionId 再弹一次
            fx(() -> {
                handle.suppressBrowserAutoShow = false;
                wdRef.get().resetBrowserAutoShowForNewTurn();
                return null;
            });
            fx(() -> null);
            emitRealHubAction(browserManager.fake, 3, 220, 230);
            eventually("新轮清 suppress 并去抖重置后同一 session 再次自动完整展开", () -> fx(() ->
                    splitRef.get().getItems().contains(wdRef.get())
                            && browser.cursorBridge().autoShowCount() == 2
                            && ((TabPane) wdRef.get().getCenter()).getSelectionModel().getSelectedIndex() == 5
                            && browser.shown()));
            emitRealHubAction(browserManager.fake, 4, 240, 250);
            Thread.sleep(200);
            fx(() -> null);
            assertEquals("同轮后续动作不反复触发", 2, (int) fx(() -> browser.cursorBridge().autoShowCount()));
            assertFalse("全程不弹出 Stage", stage.isShowing());
        } finally {
            fx(() -> { if (wdRef.get() != null) wdRef.get().close(); return null; });
            handle.pool.shutdownNow();
        }
    }

    /** P2-1：用户手动从「浏览器」页切到其它 Tab 置 suppressBrowserAutoShow，程序性自动展开/showBrowser/clear 与启动 suspend 不置。 */
    @Test public void manualSwitchAwaySuppressesSameTurnAutoShowButProgrammaticSwitchesAndSuspendDoNot() throws Exception {
        setUpRealDock();
        com.minion.core.agent.Session coreSession = com.minion.core.agent.Session.create(tmp.getRoot().getAbsolutePath(), "no-model");
        final com.minion.gui.session.SessionHandle handle = new com.minion.gui.session.SessionHandle(
                coreSession.id, "ws", coreSession, null, new com.minion.gui.session.SessionController(), "t", false, null);
        try {
            fx(() -> {
                dock.setSession(handle);
                dock.setBrowserAutoShowSuppressSupplier(() -> handle.suppressBrowserAutoShow);
                dock.setAutoShowContainerReveal(dock::showBrowserAutoSelected);
                // 与 MainWindow 启动一致：默认收起走 suspend()，不经过 Tab 选择切换
                dock.suspend();
                return null;
            });
            assertFalse("启动 suspend 绝不能置 suppressBrowserAutoShow", handle.suppressBrowserAutoShow);
            assertEquals(0, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));

            // ① 程序调用自动展开 / showBrowserAutoSelected 从预览页切到浏览器页，不置 suppress
            fx(() -> { dock.showBrowserAutoSelected(); return null; });
            assertEquals(5, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
            assertFalse("程序性 showBrowserAutoSelected 不置 suppress", handle.suppressBrowserAutoShow);
            fx(() -> { dock.showPreview(); dock.showBrowser(); return null; });
            assertEquals(5, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
            assertFalse("手动打开浏览器页本身也不置 suppress", handle.suppressBrowserAutoShow);
            fx(() -> { dock.clear(); return null; });
            assertFalse("程序性 clear 切回预览页不置 suppress", handle.suppressBrowserAutoShow);
            fx(() -> { dock.setSession(handle); dock.showBrowserAutoSelected(); return null; });

            // ② 模拟用户手动切到「预览」页：置 suppress=true，同轮即便 autoShown 被重置为 false 也不拽回
            fx(() -> { ((TabPane) dock.getCenter()).getSelectionModel().select(0); return null; });
            assertTrue("用户手动切离浏览器页置 suppressBrowserAutoShow=true", handle.suppressBrowserAutoShow);
            assertEquals(0, (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
            fx(() -> { dock.browserPane().cursorBridge().onManualOpen(); return null; });
            Thread.sleep(100);
            fx(() -> null);
            int showsBefore = (int) fx(() -> dock.browserPane().cursorBridge().autoShowCount());
            emitRealHubAction(browserManager.fake, 10, 260, 270);
            Thread.sleep(250);
            fx(() -> null);
            assertEquals("同轮后续浏览器动作不把用户拽回浏览器页", 0,
                    (int) fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex()));
            assertEquals(showsBefore, (int) fx(() -> dock.browserPane().cursorBridge().autoShowCount()));

            // ③ 新轮 running 重置 suppress=false + onNewTurnStarted 后能正常自动弹出
            fx(() -> { handle.suppressBrowserAutoShow = false; dock.resetBrowserAutoShowForNewTurn(); return null; });
            emitRealHubAction(browserManager.fake, 11, 280, 290);
            eventually("新轮清 suppress 后同一会话再次自动展开到浏览器页", () -> fx(() ->
                    ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex() == 5
                            && dock.browserPane().shown()));
            assertFalse("新轮自动弹出仍不置 suppress", handle.suppressBrowserAutoShow);
            assertFalse("全程不弹出 Stage", stage.isShowing());
        } finally {
            handle.pool.shutdownNow();
        }
    }

    /** 自动展开携带 preferredTargetId 时画面只连该目标；已选中第 5 页但面板被隐藏/镜像停过后再次自动展开会幂等补 panelShown/startMirror */
    @Test public void autoSelectedWithPreferredTargetRestartsMirrorEvenIfAlreadyOnBrowserTab() throws Exception {
        setUpRealDock();
        com.minion.core.agent.Session coreSession = com.minion.core.agent.Session.create(tmp.getRoot().getAbsolutePath(), "no-model");
        final com.minion.gui.session.SessionHandle handle = new com.minion.gui.session.SessionHandle(
                coreSession.id, "ws", coreSession, null, new com.minion.gui.session.SessionController(), "t", false, null);
        try {
            fx(() -> { dock.setSession(handle); return null; });
            fx(() -> { dock.showBrowserAutoSelected("T-1"); return null; });
            final BrowserDockPane browser = dock.browserPane();
            assertEquals("T-1", browser.displayTargetId());
            assertTrue(browser.shown());
            assertTrue("已经展开在浏览器页", fx(() -> ((TabPane) dock.getCenter()).getSelectionModel().getSelectedIndex() == 5));
            eventually("镜像已启动", browser::mirroring);

            // 模拟之前 panelHidden 把镜像停了，但 TabPane 选中项仍是第 5 页（select(5) 不会再触发页签变化监听）
            fx(() -> { browser.panelHidden(); return null; });
            assertFalse(browser.shown());
            eventually("隐藏后镜像已停", () -> !browser.mirroring());
            fx(() -> { dock.showBrowserAutoSelected("T-1"); return null; });
            assertTrue("幂等补 panelShown 后重新进入 shown", browser.shown());
            assertEquals("T-1", browser.displayTargetId());
            eventually("镜像重新跑起来", browser::mirroring);
            assertFalse(stage.isShowing());
        } finally {
            handle.pool.shutdownNow();
        }
    }
}
