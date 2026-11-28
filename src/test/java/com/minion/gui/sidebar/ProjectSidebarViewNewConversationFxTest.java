package com.minion.gui.sidebar;

import com.minion.core.config.Config;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.config.ModelManager;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.layout.Region;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;

/** 侧栏顶部「新建对话」：只有一个项目直接新建；两个及以上弹出项目清单（当前项目排第一带 ✓），选中后落到对应项目。 */
public class ProjectSidebarViewNewConversationFxTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    SessionManager manager;
    ProjectSidebarView view;
    final List<String> created = new ArrayList<String>();
    final List<ContextMenu> shown = new ArrayList<ContextMenu>();
    boolean newProjectRequested;

    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); }

    private void open() throws Exception {
        Path root = temp.getRoot().toPath();
        // 不写 workspace.json：WorkspaceManager.load 会建出默认项目（workDir = 进程当前目录）
        Config config = Config.load(root);
        manager = new SessionManager(request -> ConfirmUi.Decision.REJECT, config, root, WorkspaceManager.load(root),
                ModelManager.load(root), Collections.emptyList(), null, null) {
            @Override public String currentWorkspaceDir() { return null; }
        };
        view = fx(() -> new ProjectSidebarView(manager, new Region(), h -> { }, name -> { }, created::add,
                () -> newProjectRequested = true, () -> { }, () -> { }, () -> { }, () -> { }));
        fx(() -> { view.menuPopup = (menu, anchor) -> shown.add(menu); return null; });   // 不弹真窗口，只收集清单
    }

    @After public void close() throws Exception {
        if (manager != null) manager.shutdown();
    }

    <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(15, TimeUnit.SECONDS); }

    /** 先在 FX 线程取到按钮，再另起一个 FX 任务去点（不能在 FX 任务里再等另一个 FX 任务） */
    private Button newConversationButton() throws Exception {
        return fx(() -> (Button) view.lookup("#sidebar-new-conversation"));
    }

    @Test public void withASingleProjectTheButtonCreatesDirectly() throws Exception {
        open();
        assertEquals("default", manager.workspaces().currentName());
        Button button = newConversationButton();
        fx(() -> { button.fire(); return null; });
        assertEquals("只有一个项目：不弹清单，直接建在它里面", Collections.singletonList("default"), created);
        assertTrue(shown.isEmpty());
    }

    @Test public void withSeveralProjectsTheButtonOffersAChooserWithTheCurrentOneFirst() throws Exception {
        open();
        Path root = temp.getRoot().toPath();
        assertTrue(manager.addWorkspace("科室材料", Files.createDirectories(root.resolve("p1")).toString(), null, null));
        assertTrue(manager.addWorkspace("财务报表", Files.createDirectories(root.resolve("p2")).toString(), null, null));
        fx(() -> { view.refresh(); return null; });
        Button button = newConversationButton();
        fx(() -> { button.fire(); return null; });
        assertEquals("多项目时点按钮不直接新建，而是弹清单", Collections.emptyList(), created);
        assertEquals(1, shown.size());
        List<MenuItem> items = new ArrayList<MenuItem>(shown.get(0).getItems());
        List<String> texts = new ArrayList<String>();
        for (MenuItem item : items) texts.add(item instanceof SeparatorMenuItem ? "-" : item.getText());
        assertEquals(Arrays.asList("✓  默认项目", "科室材料", "财务报表", "-", "新建项目…"), texts);

        fx(() -> { items.get(2).fire(); return null; });
        assertEquals(Collections.singletonList("财务报表"), created);

        fx(() -> { items.get(1).fire(); return null; });
        assertEquals(Arrays.asList("财务报表", "科室材料"), created);

        fx(() -> { items.get(4).fire(); return null; });
        assertTrue("「新建项目…」走侧栏已有的新建项目入口", newProjectRequested);
        assertEquals("新建项目不算新建对话", 2, created.size());
    }

    @Test public void otherEntryPointsShareTheSameChooser() throws Exception {
        open();
        assertTrue(manager.addWorkspace("科室材料", Files.createDirectories(temp.getRoot().toPath().resolve("p1")).toString(), null, null));
        fx(() -> { view.refresh(); return null; });
        Button welcomeLike = new Button("＋ 新建对话");
        fx(() -> { view.newConversationMenu(welcomeLike); return null; });
        assertEquals(1, shown.size());
        fx(() -> { shown.get(0).getItems().get(1).fire(); return null; });
        assertEquals(Collections.singletonList("科室材料"), created);
    }

    /** JavaFX 的 ContextMenu 弹出后焦点停在菜单根节点上（真实弹窗实测），直接按回车什么也不会发生。
     *  焦点在根节点时回车 / 空格选中第一项（当前项目）；焦点到了某一项上以后照旧由该项处理。 */
    @Test public void enterOnTheMenuRootSelectsTheFirstProject() throws Exception {
        fx(() -> {
            ContextMenu menu = new ContextMenu();
            List<String> chosen = new ArrayList<String>();
            MenuItem first = new MenuItem("✓  默认项目"), second = new MenuItem("科室材料");
            first.setOnAction(e -> chosen.add("first"));
            second.setOnAction(e -> chosen.add("second"));
            menu.getItems().addAll(first, second);
            javafx.scene.layout.StackPane root = new javafx.scene.layout.StackPane();
            javafx.scene.layout.StackPane item = new javafx.scene.layout.StackPane();
            root.getChildren().add(item);
            ProjectSidebarView.selectFirstItemOnEnterAtRoot(menu, root);

            root.fireEvent(enter(javafx.scene.input.KeyCode.ENTER));
            assertEquals("焦点在根节点上按回车：选中第一项", Collections.singletonList("first"), chosen);
            root.fireEvent(enter(javafx.scene.input.KeyCode.SPACE));
            assertEquals(Arrays.asList("first", "first"), chosen);
            item.fireEvent(enter(javafx.scene.input.KeyCode.ENTER));
            assertEquals("焦点已经在某一项上：不替用户做决定，交给那一项自己处理", Arrays.asList("first", "first"), chosen);
            root.fireEvent(enter(javafx.scene.input.KeyCode.DOWN));
            root.fireEvent(enter(javafx.scene.input.KeyCode.ESCAPE));
            assertEquals("方向键、Esc 不触发选择", Arrays.asList("first", "first"), chosen);
            return null;
        });
    }

    private static javafx.scene.input.KeyEvent enter(javafx.scene.input.KeyCode code) {
        return new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false);
    }
}
