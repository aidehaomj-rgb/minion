package com.minion.gui;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import com.minion.gui.theme.Theme;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 任务面板四面板（路线图 T13）：10 个原页签在 4 个面板里各出现一次；外壳的导航、切换与内层页签在无边框窗口里立得住 */
public class TaskDashboardLayoutTest {
    @BeforeClass public static void startFx() { new JFXPanel(); Platform.setImplicitExit(false); }

    private static void fx(Runnable action) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(action, null);
        Platform.runLater(task);
        task.get(30, TimeUnit.SECONDS);
    }

    @Test public void theTenOriginalTabsAreRedistributedIntoFourPanelsOnceEach() {
        String[][] panels = TaskDashboard.PANEL_TABS;
        assertEquals(4, panels.length);
        assertEquals("任务与验收", panels[0][0]);
        assertEquals("多 Agent 协同", panels[1][0]);
        assertEquals("上下文与记忆", panels[2][0]);
        assertEquals("门禁审计与自动化", panels[3][0]);
        List<String> tabs = new ArrayList<String>();
        for (String[] panel : panels) tabs.addAll(Arrays.asList(panel).subList(1, panel.length));
        String[] original = {"主任务与断点", "子 Agent", "团队协作", "任务/后台看板", "记忆解释", "多Agent只读复核",
                "Hooks", "上下文预算", "待执行队列", "旁支提问", "可靠执行工作台"};
        assertEquals("一项不少", original.length, tabs.size());
        assertEquals("不重复", tabs.size(), new HashSet<String>(tabs).size());
        for (String title : original) assertTrue("缺少原页签: " + title, tabs.contains(title));
    }

    @Test public void theShellShowsFourNavigationEntriesAndSwitchesPagesOnDemand() throws Exception {
        final DashboardShell[] shell = new DashboardShell[1];
        final Stage[] stage = new Stage[1];
        final int[] closed = new int[1];
        fx(() -> {
            stage[0] = new Stage();
            stage[0].initStyle(StageStyle.UNDECORATED);
            DashboardShell.Panel[] panels = new DashboardShell.Panel[TaskDashboard.PANEL_TABS.length];
            for (int i = 0; i < panels.length; i++) {
                Tab[] tabs = new Tab[TaskDashboard.PANEL_TABS[i].length - 1];
                for (int j = 0; j < tabs.length; j++) tabs[j] = new Tab(TaskDashboard.PANEL_TABS[i][j + 1], new Label("内容 " + i + "/" + j));
                Pane status = i == 3 ? null : new VBox(new Label("状态 " + i));
                panels[i] = new DashboardShell.Panel(TaskDashboard.PANEL_TABS[i][0], status, tabs);
            }
            shell[0] = new DashboardShell(stage[0], "任务面板 — 测试", new Label("页脚"), () -> closed[0]++, panels);
            assertTrue(shell[0].frame() instanceof AnchorPane);
            assertEquals("默认停在第一个面板", 0, shell[0].selected());
            assertTrue(shell[0].navButton(0).isSelected());
            shell[0].navButton(2).fire();
            assertEquals(2, shell[0].selected());
            assertTrue(shell[0].navButton(2).isSelected());
            assertFalse(shell[0].navButton(0).isSelected());
            for (int i = 0; i < panels.length; i++)
                assertEquals(TaskDashboard.PANEL_TABS[i].length - 1, shell[0].tabsOf(i).getTabs().size());
        });
        fx(() -> {
            Scene scene = new Scene(shell[0].frame(), 1000, 680);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            stage[0].setScene(scene);
            shell[0].frame().applyCss();
            shell[0].frame().layout();
            Region nav = (Region) shell[0].frame().lookup(".dashboard-nav");
            assertTrue(nav.getLayoutBounds().getWidth() > 100);
            TabPane tabs = shell[0].tabsOf(2);
            assertTrue("内层页签的内容区在工作台样式下有高度", tabs.lookup(".tab-content-area").getLayoutBounds().getHeight() > 100);
            assertTrue("导航上四项都在", ((Pane) nav).getChildrenUnmodifiable().size() == 4);
        });
        fx(() -> { ((ToggleButton) shell[0].navButton(3)).getOnAction().handle(new javafx.event.ActionEvent()); });
        fx(() -> assertEquals(3, shell[0].selected()));
        fx(stage[0]::close);
    }
}
