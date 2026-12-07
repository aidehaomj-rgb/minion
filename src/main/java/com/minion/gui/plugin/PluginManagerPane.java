package com.minion.gui.plugin;

import com.minion.core.tools.plugin.ToolPluginManager;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

/**
 * 设置窗「插件与工具」页（2026-12-07 W9）：内置工具插件与扩展插件包同屏——上面是原来「工具」页的 6 行
 * （{@link ToolsPane}，原样保留），下面是「扩展插件包」区块（{@link PluginPackagesPane}）。整页可滚动。
 */
public final class PluginManagerPane {

    private PluginManagerPane() { }

    /** 设置窗调用入口 */
    public static Node build(ToolPluginManager plugins, PluginBridge bridge, Window owner) {
        return build(plugins, bridge, owner, PluginPackagesPane.REAL_DIALOGS).node;
    }

    /** dialogs：「扩展插件包」区块的弹窗入口（单测传记录器）；其余同上 */
    static Page build(ToolPluginManager plugins, PluginBridge bridge, Window owner,
                      PluginPackagesPane.Dialogs dialogs) {
        VBox page = new VBox(0);
        page.getChildren().addAll(section("内置工具插件"), ToolsPane.build(plugins, owner));
        PluginPackagesPane packages = bridge == null ? null : PluginPackagesPane.build(bridge, owner, dialogs);
        if (packages != null)
            page.getChildren().addAll(new Separator(), section("扩展插件包"), packages.node());
        ScrollPane scroll = new ScrollPane(page);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setPadding(Insets.EMPTY);
        return new Page(scroll, packages);
    }

    /** 一页的节点，和它里面「扩展插件包」那块（装配方没接桥时为 null；测试要拿它等后台动作做完） */
    static final class Page {
        final ScrollPane node;
        final PluginPackagesPane packages;

        Page(ScrollPane node, PluginPackagesPane packages) {
            this.node = node;
            this.packages = packages;
        }
    }

    private static Label section(String title) {
        Label label = new Label(title);
        label.getStyleClass().add("section-title");
        label.setPadding(new Insets(10, 12, 0, 12));
        return label;
    }
}
