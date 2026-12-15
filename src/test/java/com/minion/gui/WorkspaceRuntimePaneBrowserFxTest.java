package com.minion.gui;

import com.minion.core.agent.TaskState;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextArea;
import javafx.stage.Stage;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 内网浏览器方案 BR14 / P2-4：运行页（右侧工作区的「运行」）上，browser 子 Agent 是一行、点开看得到它正在做哪一步和最近做过的步骤；
 * 「停止所选」停的就是这一行（走会话管理器原来的停止入口）。真的会话管理器（模型是桩，不发任何请求），
 * JFXPanel 里搭界面——不开窗口、不连 Chrome；浏览器管理器没配路径，句柄上只有测试自己记的步骤。
 */
public class WorkspaceRuntimePaneBrowserFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); Platform.setImplicitExit(false); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(30, TimeUnit.SECONDS); }

    private static void eventually(String what, Callable<Boolean> condition) throws Exception {
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            if (condition.call()) return;
            Thread.sleep(20);
        }
        fail("等不到：" + what);
    }

    private SessionManager manager;
    private SessionHandle handle;
    private BrowserManager browser;
    private BrowserTabHandle tab;
    private WorkspaceRuntimePane pane;


    private void open() throws Exception {
        Path root = temp.getRoot().toPath();
        Config config = Config.load(root);
        manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, root, WorkspaceManager.load(root),
                ModelManager.load(root), Collections.emptyList(), null, null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
            @Override public String currentWorkspaceDir() { return null; }
        };
        handle = manager.createSession("浏览器子任务");
        if (handle != null && handle.loop == null) manager.ensureLoaded(handle);
        browser = new BrowserManager(new BrowserConfig());   // 没配路径：不会去连任何 Chrome
        tab = new BrowserTabHandle();
        browser.bindTabHandle(handle.id, tab);
        final SessionManager m = manager;
        pane = fx(() -> {
            WorkspaceRuntimePane p = new WorkspaceRuntimePane(new Stage(), m, () -> browser);
            // 不开窗口：放进一个不显示的场景里，让各控件把皮肤建出来（不然 lookup 找不到列表和详情）
            javafx.scene.Scene scene = new javafx.scene.Scene(p, 700, 500);
            p.applyCss();
            p.layout();
            return p;
        });
    }

    @After public void close() throws Exception {
        if (pane != null) fx(() -> { pane.close(); return null; });
        if (browser != null) browser.shutdown();
        if (manager != null) manager.shutdown();
    }

    private TaskState.Child browserChild(String type) {
        // 子 Agent 是挂在当前任务下的（TaskState 只列当前任务的子 Agent）：和派发时一样先起一个任务
        handle.session.taskState.begin("浏览器子任务", false);
        TaskState.Child child = handle.session.taskState.startChild("打开 OA 查本周待办");
        child.subagentType = type;   // 派发时是 ChildOrchestrationFacade 写的
        handle.session.taskState.configureChild(child.id, "worker",
                "Browser,BrowserAction,BrowserEval,BrowserScreenshot,BrowserDebug,Read", "model", null);
        return child;
    }

    private static ToolResult ok() { return ToolResult.success("done"); }

    /** 列表里的行（每次刷新都是一份新的清单，所以要看当下这一份） */
    private WorkspaceRuntimePane.Row row(final int index) throws Exception {
        return fx(() -> {
            ListView<?> list = (ListView<?>) pane.lookup(".list-view");
            return list == null || list.getItems().size() <= index ? null : (WorkspaceRuntimePane.Row) list.getItems().get(index);
        });
    }

    /** 等运行页把这一行列出来；等不到时把看得到的状态一起报出来 */
    private void listed() throws Exception {
        try { eventually("运行页列出了这一行", () -> row(0) != null); }
        catch (AssertionError notListed) {
            fail(notListed.getMessage() + "；状态行=" + statusLine() + "；loop=" + (handle.loop == null ? "null" : "有")
                    + "；session=" + (handle.session == null ? "null" : "有") + "；子 Agent=" + handle.session.taskState.childSnapshot().size());
        }
    }

    private void select(final int index) throws Exception {
        fx(() -> { ((ListView<?>) pane.lookup(".list-view")).getSelectionModel().select(index); return null; });
    }

    private String detail() throws Exception { return fx(() -> ((TextArea) pane.lookup(".text-area")).getText()); }
    private String statusLine() throws Exception { return fx(() -> ((Label) pane.lookup(".artifact-meta")).getText()); }

    private static void click(Parent parent, String text) {
        for (javafx.scene.Node node : parent.getChildrenUnmodifiable()) {
            if (node instanceof Button && text.equals(((Button) node).getText())) { ((Button) node).fire(); return; }
            if (node instanceof Parent) click((Parent) node, text);
        }
    }

    /** browser 子 Agent 一行：行尾写着正在做什么；点开：浏览器那一行 + 最近做过的步骤（新的在后） */
    @Test public void aBrowserChildRowShowsTheStepInFlightAndTheStepsDone() throws Exception {
        open();
        TaskState.Child child = browserChild("browser");
        BrowserTabHandle.around(tab, "open", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ok(); }
        });
        final CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                BrowserTabHandle.around(tab, "click", new Callable<ToolResult>() {
                    @Override public ToolResult call() throws Exception { started.countDown(); release.await(10, TimeUnit.SECONDS); return ok(); }
                });
            } catch (Exception problem) { throw new IllegalStateException(problem); }
        }, "br14-fake-step");
        worker.setDaemon(true);
        worker.start();
        try {
            assertTrue("那一步真的在跑", started.await(10, TimeUnit.SECONDS));
            assertEquals("click", browser.inFlightBrowserAction(handle.id).label());
            fx(() -> { pane.setSession(handle); return null; });
            listed();
            WorkspaceRuntimePane.Row shown = row(0);
            assertTrue(shown.label, shown.label.endsWith("  [浏览器子Agent running]  打开 OA 查本周待办  · 正在 click"));
            assertEquals("行上记的是子 Agent 的 id", child.id, shown.id);
            select(0);
            String text = detail();
            assertTrue(text, text.contains("\n浏览器: 正在 click（"));
            assertTrue(text, text.contains("\n最近步骤:\n  open ✓ "));
            assertTrue(text, text.contains("\n结果:\n\n记录: "));
        } finally { release.countDown(); }
        worker.join(10000);
        assertFalse("那一步结束了", worker.isAlive());
        assertNull(browser.inFlightBrowserAction(handle.id));
    }

    /** 停下之后（没有正在跑的一步）：详情里写空闲，最近一步是哪一步；子 Agent 结束了也一样看得到步骤 */
    @Test public void afterTheStepsTheRowSaysTheBrowserIsIdle() throws Exception {
        open();
        browserChild("browser");
        BrowserTabHandle.around(tab, "ax_snapshot", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ok(); }
        });
        BrowserTabHandle.around(tab, "wait_text", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ToolResult.error("等不到"); }
        });
        fx(() -> { pane.setSession(handle); return null; });
        listed();
        assertTrue(row(0).label, row(0).label.endsWith("  打开 OA 查本周待办"));
        select(0);
        String text = detail();
        assertTrue(text, text.contains("\n浏览器: 空闲（最近一步：wait_text ✗ "));
        assertTrue(text, text.contains("\n最近步骤:\n  ax_snapshot ✓ ") && text.contains("\n  wait_text ✗ "));
    }

    /** 「停止所选」停的就是这一行：走会话管理器原来的子 Agent 停止入口（这个子 Agent 没有真的在跑，所以回的是「不在运行」） */
    @Test public void theStopButtonStopsThatChildThroughTheSessionManager() throws Exception {
        open();
        TaskState.Child child = browserChild("browser");
        BrowserTabHandle.around(tab, "open", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ok(); }
        });
        fx(() -> { pane.setSession(handle); return null; });
        listed();
        fx(() -> {
            ((ListView<?>) pane.lookup(".list-view")).getSelectionModel().select(0);
            Button stop = null;
            for (javafx.scene.Node node : pane.lookupAll(".button")) if (node instanceof Button && "停止所选".equals(((Button) node).getText())) stop = (Button) node;
            assertNotNull(stop);
            assertFalse("选中了一行，停止能点", stop.isDisabled());
            stop.fire();
            return null;
        });
        eventually("停止的结果回到状态行", () -> "子Agent不在运行".equals(statusLine()));
        assertEquals("子 Agent 还在清单里（记录保留）", child.id, row(0).id);
        assertEquals("子Agent不在运行", detail());
    }

    /** 不是 browser 的子 Agent：行和详情和以前一样，没有浏览器那一段 */
    @Test public void aPlainChildRowHasNoBrowserSection() throws Exception {
        open();
        browserChild(null);
        BrowserTabHandle.around(tab, "open", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ok(); }
        });
        fx(() -> { pane.setSession(handle); return null; });
        listed();
        assertTrue(row(0).label, row(0).label.endsWith("  [子Agent running]  打开 OA 查本周待办"));
        select(0);
        assertTrue(detail(), detail().startsWith("类型: 子 Agent\n"));
        assertFalse(detail(), detail().contains("浏览器") || detail().contains("最近步骤"));
    }

    /** 平时的那个构造（不带浏览器管理器）：运行页自己从会话管理器的插件管理器里找到这个会话的浏览器（插件管理器是真的，浏览器插件没配路径） */
    @Test public void thePlainConstructorFindsTheSessionsBrowserThroughThePluginManager() throws Exception {
        Path jar = temp.newFolder("jar").toPath();
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.update("default", temp.newFolder("project").toString(), null, null));   // 项目放临时目录，不落在仓库里
        SessionManager m = new SessionManager(request -> ConfirmUi.Decision.REJECT, Config.load(jar), jar, workspaces, ModelManager.load(jar),
                new ArrayList<Skill>(), new ToolPluginManager(ToolStore.load(jar)), null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
        };
        manager = m;
        handle = m.createSession("浏览器子任务");
        m.activateSession(handle);
        browser = m.plugins().browserManager();
        tab = new BrowserTabHandle();
        browser.bindTabHandle(handle.id, tab);
        browserChild("browser");
        BrowserTabHandle.around(tab, "open", new Callable<ToolResult>() {
            @Override public ToolResult call() { return ok(); }
        });
        pane = fx(() -> {
            WorkspaceRuntimePane p = new WorkspaceRuntimePane(new Stage(), m);
            javafx.scene.Scene scene = new javafx.scene.Scene(p, 700, 500);
            p.applyCss();
            p.layout();
            return p;
        });
        fx(() -> { pane.setSession(handle); return null; });
        listed();
        assertTrue(row(0).label, row(0).label.endsWith("  [浏览器子Agent running]  打开 OA 查本周待办"));
        select(0);
        assertTrue(detail(), detail().contains("\n最近步骤:\n  open ✓ "));
    }
}
