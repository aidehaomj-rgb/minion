package com.minion.gui;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import com.minion.gui.session.SessionManager;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.control.Label;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 顶栏项目名与侧栏显示一致（2026-12-02，用户：“统一改成默认项目”）：默认工作空间在顶栏也显示「默认项目」，
 *  普通项目名原样显示；切换项目后面包屑跟着变。 */
public class MainWindowCrumbFxTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); Platform.setImplicitExit(false); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(30, TimeUnit.SECONDS); }

    private static final ConfirmUi APPROVE = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    @Test public void crumbTextUsesTheSidebarDisplayName() {
        assertEquals("默认项目", MainWindow.crumbText("default"));
        assertEquals("科室报表", MainWindow.crumbText("科室报表"));
        assertEquals("", MainWindow.crumbText(null));
    }

    @Test public void refreshCrumbFollowsTheCurrentWorkspace() throws Exception {
        Path jar = tmp.newFolder("crumb").toPath();
        SessionManager manager = new SessionManager(APPROVE, Config.load(jar), jar,
                WorkspaceManager.load(jar), ModelManager.load(jar), new ArrayList<Skill>(), null, null);
        try {
            assertEquals("default", manager.workspaces().currentName());
            MainWindow window = new MainWindow(null, manager);
            Label crumb = new Label("切换前的名字");
            crumb.getStyleClass().add("topbar-crumb");
            Field field = MainWindow.class.getDeclaredField("workspaceCrumb");
            field.setAccessible(true);
            field.set(window, crumb);

            assertEquals("默认项目", fx(() -> { window.refreshCrumb(); return crumb.getText(); }));

            // 新建并切到普通项目：面包屑显示项目名本身
            Path projectDir = tmp.newFolder("project").toPath();
            assertTrue(manager.workspaces().add("科室报表", projectDir.toString(), null, null));
            manager.workspaces().setCurrent("科室报表");
            assertEquals("科室报表", fx(() -> { window.refreshCrumb(); return crumb.getText(); }));
        } finally { manager.shutdown(); }
    }
}
