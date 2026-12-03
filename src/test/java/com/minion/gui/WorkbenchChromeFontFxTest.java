package com.minion.gui;

import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Labeled;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 左侧栏与一体顶栏的文字大小（2026-12-02，用户要求“与中间的文字大小一致”）：这两处的文字都取正文 .log-body 的字号；
 *  中间正文、经典界面的两行顶栏与整行页签栏不受影响；顶栏放得下大字（控件不超出栏高，页签不裁字）。 */
public class WorkbenchChromeFontFxTest {
    @BeforeClass public static void toolkit() throws Exception { javax.swing.SwingUtilities.invokeAndWait(() -> new JFXPanel()); Platform.setImplicitExit(false); }

    private static <T> T fx(Callable<T> c) throws Exception { FutureTask<T> f = new FutureTask<T>(c); Platform.runLater(f); return f.get(30, TimeUnit.SECONDS); }

    private static Label label(String text, String styleClass) {
        Label label = new Label(text);
        label.getStyleClass().add(styleClass);
        return label;
    }

    private static double size(Node node) {
        if (node instanceof Labeled) return ((Labeled) node).getFont().getSize();
        return ((javafx.scene.control.TextInputControl) node).getFont().getSize();
    }

    @Test public void sidebarAndTopbarTextMatchesTheConversationBody() throws Exception {
        fx(() -> {
            TextArea body = new TextArea("正文");
            body.getStyleClass().add("log-body");

            // 左侧栏：按 ProjectSidebarView 的结构搭
            VBox sidebar = new VBox(8);
            sidebar.getStyleClass().add("project-sidebar");
            Button nav = new Button("新建对话");
            nav.getStyleClass().add("sidebar-nav");
            Label heading = label("项目与对话", "project-heading");
            HBox projectRow = new HBox();
            projectRow.getStyleClass().addAll("list-cell", "project-row");
            Label project = label("默认项目", "sidebar-row-label"), count = label("3", "sidebar-count");
            projectRow.getChildren().addAll(project, count);
            HBox conversationRow = new HBox();
            conversationRow.getStyleClass().addAll("list-cell", "conversation-row");
            Label conversation = label("季度报表核对", "sidebar-row-label"), time = label("5m", "cell-time"), more = label("第 2 页", "sidebar-more");
            conversationRow.getChildren().addAll(conversation, time, more);
            Label empty = label("没有匹配的项目或对话", "sidebar-empty"), hint = label("请先打开或新建项目", "project-hint");
            TextField search = new TextField("关键词");
            sidebar.getChildren().addAll(nav, heading, projectRow, conversationRow, empty, hint, search);

            // 一体顶栏：按 MainWindow 的结构搭
            Label crumb = label("默认项目", "topbar-crumb");
            Label worktree = label("worktree · child-abc", "topbar-worktree");   // 2026-12-03：切入 worktree 时的标识
            TabPane tabs = new TabPane();
            tabs.getStyleClass().add("conversation-tabs");
            tabs.getTabs().add(new Tab("整理 12 月科室工作要点"));
            Label searchHint = label("搜索或执行…", "palette-trigger-hint"), key = label("Ctrl+K", "palette-trigger-key");
            Button action = new Button("任务");
            action.getStyleClass().add("workspace-top-action");
            HBox bar = new HBox(8, crumb, worktree, tabs, searchHint, key, action);
            bar.getStyleClass().addAll("topbar", "unified-topbar");

            // 对照：经典界面（不在一体顶栏里的页签、按钮与标题）和中间正文不该变
            TabPane classicTabs = new TabPane();
            classicTabs.getStyleClass().add("conversation-tabs");
            classicTabs.getTabs().add(new Tab("整理 12 月科室工作要点"));
            Button classicAction = new Button("任务");
            classicAction.getStyleClass().add("workspace-top-action");
            Label classicTitle = label("minion", "topbar-title");

            VBox root = new VBox(10, body, sidebar, bar, classicTabs, classicAction, classicTitle);
            root.getStyleClass().addAll("minion-workbench", "theme-" + Theme.Variant.OBSIDIAN.id);
            Scene scene = new Scene(root, 1200, 800);
            scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
            root.resize(1200, 800);
            root.applyCss();
            root.layout();
            root.applyCss();
            root.layout();

            double expected = size(body);
            assertEquals("中间正文（用户消息气泡、输入框）的字号", 19, expected, 0.01);
            List<String> smaller = new ArrayList<String>();
            for (Node node : new Node[] {nav, heading, project, count, conversation, time, more, empty, hint, crumb, worktree, searchHint, key, action})
                if (size(node) != expected) smaller.add(((Labeled) node).getText() + "=" + size(node));
            if (size(search) != expected) smaller.add("搜索框=" + size(search));
            Node tabLabel = tabs.lookup(".tab-label");
            assertNotNull("页签标题应已渲染", tabLabel);
            if (size(tabLabel) != expected) smaller.add("页签=" + size(tabLabel));
            assertTrue("左侧栏与一体顶栏的文字应与正文同为 " + expected + "px，不同的有: " + smaller, smaller.isEmpty());

            assertEquals("经典界面顶栏标题不受影响", 18, size(classicTitle), 0.01);
            assertEquals("经典界面整行页签栏不受影响", 15, size(classicTabs.lookup(".tab-label")), 0.01);
            assertEquals("经典界面页签栏里的按钮不受影响", 14, size(classicAction), 0.01);

            // 顶栏放得下大字：控件不超出栏高，页签不裁字
            assertEquals(44, bar.getHeight(), 0.01);
            for (Node child : bar.getChildrenUnmodifiable())
                assertTrue("顶栏控件超出栏高: " + child + " " + child.getLayoutBounds().getHeight(), child.getLayoutBounds().getHeight() <= bar.getHeight());
            Node tab = tabs.lookup(".tab");
            assertNotNull(tab);
            assertTrue("页签高度放不下标题: " + tab.getBoundsInParent().getHeight() + " < " + tabLabel.getBoundsInParent().getHeight(),
                    tab.getBoundsInParent().getHeight() >= tabLabel.getBoundsInParent().getHeight());
            return null;
        });
    }
}
