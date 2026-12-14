package com.minion.gui.plugin;

import com.minion.gui.theme.Theme;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.TextArea;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;

/**
 * 「扩展插件包」区块的真弹窗（2026-12-07 W9）：选离线包、审批、确认、只读详情。
 * 审批与卸载确认里，回车落在保守的那一项上（「暂不批准」/「取消」是默认按钮），不会一个回车就批掉。
 */
final class PluginDialogs {

    private PluginDialogs() { }

    /** 选一个 .zip 离线包；取消 = null */
    static String chooseArchive(Window owner) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("选择插件离线包（.zip）");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("插件离线包 (*.zip)", "*.zip"));
        File file = chooser.showOpenDialog(owner);
        return file == null ? null : file.getAbsolutePath();
    }

    /** 审批弹窗：正文逐项列出它要执行什么 */
    static boolean approve(Window owner, String plugin, String text) {
        return ask(owner, "插件可执行能力审批 - " + plugin, text, "批准", "暂不批准");
    }

    /** 卸载这类动作之前的确认 */
    static boolean confirm(Window owner, String title, String message) {
        return ask(owner, title, message, "卸载", "取消");
    }

    /** 只读详情 */
    static void detail(Window owner, String plugin, String text) {
        Dialog<ButtonType> d = base(owner, "插件详情 - " + plugin, text);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK);
        d.showAndWait();
    }

    /**
     * WP16：用户配置的表单。数据在后台线程上取（读盘不上界面线程），回到界面线程再开窗口；
     * 这个插件没有声明用户配置、或声明读不出来时不开窗口，回报「没有改动」
     */
    static void config(Window owner, String plugin, PluginBridge bridge, java.util.function.Consumer<Boolean> onDone) {
        PluginTasks.run(() -> bridge.configForm(plugin), model -> {
            if (model == null) {
                Dialog<ButtonType> d = base(owner, "插件配置 - " + plugin,
                        "插件 " + plugin + " 没有声明用户配置，或它的声明读不出来（看这一行的健康检查）。");
                d.getDialogPane().getButtonTypes().addAll(ButtonType.OK);
                d.showAndWait();
                onDone.accept(false);
                return;
            }
            onDone.accept(PluginConfigDialog.show(owner, model, bridge));
        });
    }

    /** 两选一：yes 不是默认按钮（ButtonData.APPLY），回车落在 no 上 */
    private static boolean ask(Window owner, String title, String text, String yes, String no) {
        Dialog<ButtonType> d = base(owner, title, text);
        ButtonType yesType = new ButtonType(yes, ButtonBar.ButtonData.APPLY);
        ButtonType noType = new ButtonType(no, ButtonBar.ButtonData.CANCEL_CLOSE);
        d.getDialogPane().getButtonTypes().addAll(yesType, noType);
        ((Button) d.getDialogPane().lookupButton(noType)).setDefaultButton(true);
        return yesType.equals(d.showAndWait().orElse(null));
    }

    private static Dialog<ButtonType> base(Window owner, String title, String text) {
        Dialog<ButtonType> d = new Dialog<ButtonType>();
        if (owner != null) d.initOwner(owner);
        d.setTitle(title);
        Theme.style(d);
        TextArea area = new TextArea(text);
        area.setEditable(false);
        area.setWrapText(true);
        area.setPrefRowCount(20);
        d.getDialogPane().setContent(area);
        d.getDialogPane().setPrefWidth(680);
        d.getDialogPane().setPrefHeight(520);
        return d;
    }
}
