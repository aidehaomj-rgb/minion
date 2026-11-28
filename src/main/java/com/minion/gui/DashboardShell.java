package com.minion.gui;

import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

/**
 * 任务面板的外壳（路线图 T13）：与主窗一致的无边框窗口（自绘标题栏，可拖动、双击最大化、可缩放）
 * + 左侧四项导航 + 右侧内容区。每个面板 = 状态区（宿主提供的节点，可为 null）+ 内层页签。
 * 只管布局与切换，不认识会话；页面内容全部由 {@link TaskDashboard} 提供并沿用原来的按钮与流程。
 */
final class DashboardShell {

    /** 一个面板：导航上的名称、状态区、内层页签 */
    static final class Panel {
        final String name;
        final Pane status;
        final Tab[] tabs;
        Panel(String name, Pane status, Tab... tabs) {
            this.name = name;
            this.status = status;
            this.tabs = tabs;
        }
    }

    private final AnchorPane frame = new AnchorPane();
    private final StackPane content = new StackPane();
    private final VBox[] pages;
    private final ToggleButton[] navButtons;
    private int selected;

    DashboardShell(Stage stage, String title, Node footer, Runnable onClose, Panel... panels) {
        VBox nav = new VBox(4);
        nav.getStyleClass().add("dashboard-nav");
        // 导航列宽度固定：页面里的宽内容（长说明、表格）超出可用宽度时，HBox 会把所有子项按比例压向
        // 各自的最小宽度，导航列跟着被挤窄，按钮文字就折叠成「…」。最小宽度 = 首选宽度后它不再参与收缩
        nav.setMinWidth(Region.USE_PREF_SIZE);
        ToggleGroup group = new ToggleGroup();
        navButtons = new ToggleButton[panels.length];
        pages = new VBox[panels.length];
        content.getStyleClass().add("dashboard-content");
        for (int i = 0; i < panels.length; i++) {
            final int index = i;
            Panel panel = panels[i];
            ToggleButton button = new ToggleButton(panel.name);
            button.setToggleGroup(group);
            button.getStyleClass().add("dashboard-nav-item");
            button.setOnAction(e -> show(index));
            nav.getChildren().add(button);
            navButtons[i] = button;

            TabPane tabs = new TabPane(panel.tabs);
            tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
            tabs.getStyleClass().add("dashboard-tabs");
            VBox.setVgrow(tabs, Priority.ALWAYS);
            VBox page = new VBox(10);
            page.getStyleClass().add("dashboard-page");
            if (panel.status != null) page.getChildren().add(panel.status);
            page.getChildren().add(tabs);
            pages[i] = page;
        }
        show(0);

        Label heading = new Label(title);
        heading.getStyleClass().add("dashboard-title");
        TitleBar bar = TitleBar.unified(stage, onClose, null, heading);

        HBox body = new HBox(12, nav, content);
        HBox.setHgrow(content, Priority.ALWAYS);
        VBox.setVgrow(body, Priority.ALWAYS);
        VBox root = new VBox(bar, body, footer);
        root.getStyleClass().addAll("runtime-workbench", "minion-workbench");
        root.setPadding(new Insets(0, 12, 12, 12));
        AnchorPane.setTopAnchor(root, 0.0);
        AnchorPane.setBottomAnchor(root, 0.0);
        AnchorPane.setLeftAnchor(root, 0.0);
        AnchorPane.setRightAnchor(root, 0.0);
        frame.getChildren().add(root);
        ResizeHelper.attach(stage, frame);
    }

    /** 放进 Scene 的根（缩放区域也挂在它上面） */
    AnchorPane frame() { return frame; }

    /** 当前显示的面板下标 */
    int selected() { return selected; }

    void show(int index) {
        if (index < 0 || index >= pages.length) return;
        selected = index;
        content.getChildren().setAll(pages[index]);
        navButtons[index].setSelected(true);
    }

    ToggleButton navButton(int index) { return navButtons[index]; }

    TabPane tabsOf(int index) { return (TabPane) pages[index].getChildren().get(pages[index].getChildren().size() - 1); }
}
