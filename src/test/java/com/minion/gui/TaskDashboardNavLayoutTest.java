package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.geometry.Bounds;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.stage.Stage;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 用户实测（2026-11-29）：点左侧「上下文与记忆」等导航时，按钮文字折叠成「…」。
 *  原因：上下文页里一整行很长的中文说明，最小宽度等于整句的宽度，把旁边本该 150 宽的导航列挤到最小。
 *  这里用真实的任务面板（真实的四个面板内容）在窗口宽度下排版，核对导航列、四个按钮文字、内容不超出面板。 */
public class TaskDashboardNavLayoutTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); Platform.setImplicitExit(false); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(40, TimeUnit.SECONDS); }

    private static SessionManager manager;
    private static TaskDashboard dashboard;
    private static AnchorPane frame;
    private static SessionHandle handle;

    private void open(double width) throws Exception {
        Path root = temp.getRoot().toPath();
        Config config = Config.load(root);
        manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, root, WorkspaceManager.load(root),
                ModelManager.load(root), Collections.emptyList(), null, null) {
            @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
            @Override public String currentWorkspaceDir() { return null; }
        };
        handle = manager.createSession("面板布局");
        manager.activateSession(handle);
        fx(() -> {
            Stage owner = new Stage();
            dashboard = new TaskDashboard(owner, manager, handle);
            frame = dashboard.shell().frame();
            // 面板自己已经把 frame 挂成了场景的根（1040×720），一个节点不能再当第二个场景的根：
            // 直接按指定宽度排这个根，效果与把窗口拉到这个宽度一样
            frame.resize(width, 720);
            frame.applyCss();
            frame.layout();
            return null;
        });
    }

    @AfterClass public static void close() {
        if (manager != null) manager.shutdown();
    }

    private static void showPanel(int index) throws Exception {
        fx(() -> { dashboard.shell().show(index); frame.applyCss(); frame.layout(); return null; });
    }

    @Test public void theNavigationKeepsItsFullLabelsWhateverThePanelsContain() throws Exception {
        open(1040);   // 任务面板的默认宽度
        for (int i = 0; i < TaskDashboard.PANEL_TABS.length; i++) {
            final int panel = i;
            showPanel(panel);
            fx(() -> {
                Region nav = (Region) frame.lookup(".dashboard-nav");
                assertTrue("面板「" + TaskDashboard.PANEL_TABS[panel][0] + "」：导航列不被内容挤窄，实际 " + nav.getWidth(),
                        nav.getWidth() >= nav.prefWidth(-1) - 0.5);
                for (Node node : ((Pane) nav).getChildren()) {
                    ToggleButton button = (ToggleButton) node;
                    assertTrue("按钮文字应完整显示: " + button.getText() + " 实际宽 " + button.getWidth() + "，需要 " + button.prefWidth(-1),
                            button.getWidth() >= button.prefWidth(-1) - 0.5);
                }
                return null;
            });
        }
    }

    @Test public void theContextPageWrapsItsLongTextInsteadOfRunningOffThePanel() throws Exception {
        open(1040);
        showPanel(2);   // 上下文与记忆
        fx(() -> {
            Region content = (Region) frame.lookup(".dashboard-content");
            Bounds shown = content.localToScene(content.getBoundsInLocal());
            for (Node node : content.lookupAll(".label")) {
                if (node.isVisible() && !((javafx.scene.control.Label) node).getText().isEmpty()) {
                    Bounds text = node.localToScene(node.getBoundsInLocal());
                    assertTrue("说明文字超出了面板右边缘: " + ((javafx.scene.control.Label) node).getText().substring(0, Math.min(14, ((javafx.scene.control.Label) node).getText().length())),
                            text.getMaxX() <= shown.getMaxX() + 0.5);
                }
            }
            return null;
        });
        showPanel(1);   // 多 Agent 协同
        showPanel(3);   // 门禁审计与自动化
    }
}
