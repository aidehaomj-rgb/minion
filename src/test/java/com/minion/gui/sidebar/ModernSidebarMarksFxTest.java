package com.minion.gui.sidebar;

import com.minion.core.agent.Session;
import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmWaitRegistry;
import com.minion.gui.mark.StatusMarkView;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.UiStyle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 侧栏入口（项目树会话子行、旧会话列表、当前工作空间标签）modern 与 classic 节点分流测试。 */
public class ModernSidebarMarksFxTest {

    @BeforeClass public static void startFx() {
        new JFXPanel();
        Platform.setImplicitExit(false);
    }

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private String savedStyle, savedCompletedRead;
    private SessionManager manager;
    private final List<SessionHandle> handles = new ArrayList<SessionHandle>();

    @Before public void setUp() throws Exception {
        savedStyle = System.getProperty(UiStyle.PROPERTY);
        savedCompletedRead = System.getProperty("minion.ui.sessionMark.completedRead");
        Path jar = tmp.newFolder("jar").toPath();
        Files.write(jar.resolve("workspace.json"), "{\"workspaces\":[]}".getBytes(StandardCharsets.UTF_8));
        Config config = Config.load(jar);
        manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, jar,
                WorkspaceManager.load(jar), ModelManager.load(jar), Collections.emptyList(), null, null) {
            @Override public String currentWorkspaceDir() { return jar.toString(); }
        };
        System.setProperty(UiStyle.PROPERTY, "modern");
        System.clearProperty("minion.ui.sessionMark.completedRead");
        UiStyle.reload();
    }

    @After public void tearDown() {
        for (SessionHandle h : handles) h.pool.shutdownNow();
        if (manager != null) manager.shutdown();
        if (savedStyle == null) System.clearProperty(UiStyle.PROPERTY); else System.setProperty(UiStyle.PROPERTY, savedStyle);
        if (savedCompletedRead == null) System.clearProperty("minion.ui.sessionMark.completedRead");
        else System.setProperty("minion.ui.sessionMark.completedRead", savedCompletedRead);
        UiStyle.reload();
    }

    private static <T> T fx(Callable<T> task) throws Exception {
        FutureTask<T> future = new FutureTask<T>(task);
        Platform.runLater(future);
        return future.get(30, TimeUnit.SECONDS);
    }

    private SessionHandle newHandle(String id) {
        Session s = Session.create(".", "no-model");
        SessionHandle h = new SessionHandle(id, "default", s, null, new SessionController(), "示例会话", false, null);
        handles.add(h);
        return h;
    }

    private static void callUpdate(ListCell<?> cell, Object item) throws Exception {
        for (Method m : cell.getClass().getDeclaredMethods()) {
            if ("updateItem".equals(m.getName()) && m.getParameterTypes().length == 2
                    && m.getParameterTypes()[1] == boolean.class && !m.isBridge()) {
                m.setAccessible(true);
                m.invoke(cell, item, false);
                return;
            }
        }
        throw new IllegalStateException("找不到非桥接 updateItem 方法");
    }

    private static StatusMarkView findMark(Node root) {
        if (root instanceof StatusMarkView) return (StatusMarkView) root;
        if (root instanceof Parent) {
            for (Node child : ((Parent) root).getChildrenUnmodifiable()) {
                StatusMarkView found = findMark(child);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static int countCircle(Node root) {
        int n = root instanceof Circle ? 1 : 0;
        if (root instanceof Parent) for (Node child : ((Parent) root).getChildrenUnmodifiable()) n += countCircle(child);
        return n;
    }

    @Test public void projectSidebarAndLegacySessionListSwitchMarkNodesByModeAndFollowApproval() throws Exception {
        SessionHandle h = newHandle("sess-mark-001");
        h.running = true;
        h.session.taskState.status = "running";
        h.session.pinned = true;

        ProjectSidebarView projectView = fx(() -> new ProjectSidebarView(manager, new VBox(), x -> { }, x -> { },
                x -> { }, () -> { }, () -> { }, () -> { }, () -> { }, () -> { }));
        SessionListView legacyList = fx(() -> new SessionListView(manager, x -> { }));
        ProjectTreeModel.Row row = new ProjectTreeModel.Row(ProjectTreeModel.Kind.SESSION, "default", null, h, 1, 1, true);
        Field treeField = ProjectSidebarView.class.getDeclaredField("tree");
        treeField.setAccessible(true);
        @SuppressWarnings("unchecked") ListView<ProjectTreeModel.Row> tree = (ListView<ProjectTreeModel.Row>) treeField.get(projectView);

        fx(() -> {
            @SuppressWarnings("unchecked") ListCell<ProjectTreeModel.Row> pCell = (ListCell<ProjectTreeModel.Row>) tree.getCellFactory().call(tree);
            callUpdate(pCell, row);
            StatusMarkView mark = findMark(pCell.getGraphic());
            assertNotNull("modern 项目树会话行挂 StatusMarkView", mark);
            assertEquals("RUNNING", mark.getKind());
            assertTrue(mark.isManaged() && !mark.isFocusTraversable());
            assertTrue(pCell.getTooltip() != null && pCell.getTooltip().getText().contains("智能体正在执行"));
            assertTrue(pCell.getAccessibleText() != null && pCell.getAccessibleText().contains("运行中"));
            Label nameLabel = findNameLabel(pCell.getGraphic());
            assertTrue("modern 置顶用独立图标而非 ★ 拼进标题", nameLabel != null && !nameLabel.getText().startsWith("★"));
            boolean pinIconFound = false;
            for (Node child : ((javafx.scene.layout.HBox) pCell.getGraphic()).getChildren()) {
                if (child.getStyleClass().contains("sidebar-pin-icon")) pinIconFound = true;
            }
            assertTrue("modern 置顶显示独立 pin 图标节点", pinIconFound);

            @SuppressWarnings("unchecked") ListCell<SessionHandle> lCell = (ListCell<SessionHandle>) legacyList.getCellFactory().call(legacyList);
            callUpdate(lCell, h);
            assertNotNull("modern 旧列表行挂 StatusMarkView", findMark(lCell.getGraphic()));
            assertEquals("RUNNING", findMark(lCell.getGraphic()).getKind());
            return null;
        });

        ConfirmWaitRegistry.begin(h.id);
        try {
            fx(() -> {
                @SuppressWarnings("unchecked") ListCell<ProjectTreeModel.Row> pCell = (ListCell<ProjectTreeModel.Row>) tree.getCellFactory().call(tree);
                callUpdate(pCell, row);
                assertEquals("审批挂起覆盖 running", "WAIT_CONFIRM", findMark(pCell.getGraphic()).getKind());
                return null;
            });
        } finally {
            ConfirmWaitRegistry.end(h.id);
        }

        // classic 分支：两列表均恢复 StatusDot Circle、项目树标题保留 ★ 前缀
        System.setProperty(UiStyle.PROPERTY, "classic");
        UiStyle.reload();
        fx(() -> {
            @SuppressWarnings("unchecked") ListCell<ProjectTreeModel.Row> pCell = (ListCell<ProjectTreeModel.Row>) tree.getCellFactory().call(tree);
            callUpdate(pCell, row);
            assertNull(findMark(pCell.getGraphic()));
            assertTrue(countCircle(pCell.getGraphic()) > 0);
            Label nameLabel = findNameLabel(pCell.getGraphic());
            assertTrue(nameLabel != null && nameLabel.getText().startsWith("★ "));

            @SuppressWarnings("unchecked") ListCell<SessionHandle> lCell = (ListCell<SessionHandle>) legacyList.getCellFactory().call(legacyList);
            callUpdate(lCell, h);
            assertNull(findMark(lCell.getGraphic()));
            assertTrue(countCircle(lCell.getGraphic()) > 0);
            return null;
        });
    }

    private static Label findNameLabel(Node root) {
        if (root instanceof Label && ((Label) root).getStyleClass().contains("sidebar-row-label")) return (Label) root;
        if (root instanceof Parent) {
            for (Node child : ((Parent) root).getChildrenUnmodifiable()) {
                Label l = findNameLabel(child);
                if (l != null) return l;
            }
        }
        return null;
    }

    @Test public void workspaceCurrentTagUsesLabelTagInModernAndBlueDotInClassic() throws Exception {
        WorkspaceListView wsList = fx(() -> new WorkspaceListView(manager));
        String current = manager.workspaces().currentName();
        fx(() -> {
            @SuppressWarnings("unchecked") ListCell<String> cell = (ListCell<String>) wsList.getCellFactory().call(wsList);
            callUpdate(cell, current);
            HBox row = (HBox) cell.getGraphic();
            Label nameLabel = (Label) row.getChildren().get(0);
            Node graphic = nameLabel.getGraphic();
            assertTrue("modern 当前工作空间右侧是「当前」小标签", graphic instanceof Label);
            assertEquals("当前", ((Label) graphic).getText());
            assertTrue(graphic.getStyleClass().contains("v2-workspace-current-tag"));
            return null;
        });

        System.setProperty(UiStyle.PROPERTY, "classic");
        UiStyle.reload();
        fx(() -> {
            @SuppressWarnings("unchecked") ListCell<String> cell = (ListCell<String>) wsList.getCellFactory().call(wsList);
            callUpdate(cell, current);
            HBox row = (HBox) cell.getGraphic();
            Label nameLabel = (Label) row.getChildren().get(0);
            Node graphic = nameLabel.getGraphic();
            assertTrue("classic 仍是原 8px 蓝点 SVG", graphic instanceof SVGPath);
            assertTrue(graphic.getStyleClass().contains("icon-dot"));
            return null;
        });
    }
}
