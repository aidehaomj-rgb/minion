package com.minion.gui.plugin;

import com.minion.core.plugins.PluginUserConfig;
import com.minion.gui.theme.Theme;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputControl;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 插件用户配置的设置窗口（能力补齐 WP16）：{@code 设置 → 插件与工具 → 扩展插件包 → 配置…}。
 * 一个配置项一行，行上只放元数据（名字、说明、类型、必填、默认值、限制）和「现在有没有设置」。
 *
 * <p>敏感项用密码框，已保存的值不回到窗口上（留空 = 不动，勾「清除」= 清除）；这是敏感值唯一的填写入口——
 * 聊天里的 {@code /plugin config set} 不收敏感项，免得密钥进了对话记录。
 * 保存前的核对在界面线程上做（{@link PluginConfigForm#plan} / {@link PluginConfigForm#validate}，不读盘），
 * 落盘在后台线程上做（{@link PluginBridge#saveConfig}）。核对不过留在窗口里改，不关。
 *
 * <p>回车落在「取消」上（与本包里别的弹窗一致）；窗口须由「保存」且落盘成功才关。
 */
final class PluginConfigDialog {

    private PluginConfigDialog() { }

    /** 一行：一个配置项和它的控件 */
    static final class Line {
        final PluginUserConfig.Field field;
        /** 字符串 / 整数 / 数字 / 敏感项的输入框（敏感项是 {@link PasswordField}）；枚举与布尔 = null */
        final TextInputControl text;
        /** 枚举的下拉；第一项是空的（= 没有值） */
        final ComboBox<String> choice;
        /** 布尔 */
        final CheckBox check;
        /** 敏感项的「清除已保存的值」；别的 = null */
        final CheckBox clear;

        Line(PluginUserConfig.Field field, TextInputControl text, ComboBox<String> choice, CheckBox check, CheckBox clear) {
            this.field = field;
            this.text = text;
            this.choice = choice;
            this.check = check;
            this.clear = clear;
        }
    }

    /** 整张表单 */
    static final class Sheet {
        final List<Line> lines = new ArrayList<Line>();
        final javafx.scene.Node node;

        Sheet(javafx.scene.Node node) { this.node = node; }

        /** 每个配置项在表单上的文字（布尔是 true / false；没填 = 空串） */
        Map<String, String> inputs() {
            Map<String, String> out = new LinkedHashMap<String, String>();
            for (Line line : lines) {
                if (line.text != null) out.put(line.field.key, line.text.getText());
                else if (line.choice != null) out.put(line.field.key, line.choice.getValue() == null ? "" : line.choice.getValue());
                else out.put(line.field.key, line.check.isSelected() ? "true" : "false");
            }
            return out;
        }

        /** 勾了「清除」的敏感项 */
        Set<String> cleared() {
            Set<String> out = new LinkedHashSet<String>();
            for (Line line : lines) if (line.clear != null && line.clear.isSelected()) out.add(line.field.key);
            return out;
        }
    }

    /** 把数据摆成表单（不显示）：测试和真窗口共用 */
    static Sheet sheet(PluginConfigForm.Model model) {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12, 0, 12, 0));
        Sheet sheet = new Sheet(box);
        for (PluginUserConfig.Field f : model.schema.fields.values()) {
            String now = model.status.get(f.key);
            TextInputControl text = null;
            ComboBox<String> choice = null;
            CheckBox check = null, clear = null;
            if (f.sensitive) {
                text = new PasswordField();
                text.setPromptText(now != null && now.startsWith("已设置") ? "已设置——留空保持不变" : "未设置");
                clear = new CheckBox("清除已保存的值");
                clear.setDisable(now == null || !now.startsWith("已设置"));
            } else if (!f.options.isEmpty()) {
                choice = new ComboBox<String>();
                choice.getItems().add("");
                choice.getItems().addAll(f.options);
                choice.setValue(model.current.get(f.key) == null ? "" : model.current.get(f.key));
            } else if (PluginUserConfig.BOOLEAN.equals(f.type)) {
                check = new CheckBox("是");
                check.setSelected("true".equals(model.current.get(f.key)));
            } else {
                text = new TextField(model.current.get(f.key) == null ? "" : model.current.get(f.key));
            }
            Label title = new Label(f.title + (f.required ? " *" : ""));
            title.setMinWidth(180);
            HBox head = new HBox(8, title);
            if (choice != null) {
                choice.setPrefWidth(320);
                head.getChildren().add(choice);
            } else if (check != null) head.getChildren().add(check);
            else {
                text.setPrefWidth(360);
                HBox.setHgrow(text, Priority.NEVER);
                head.getChildren().add(text);
            }
            if (clear != null) head.getChildren().add(clear);
            // 行下的一句话：配置项名、类型与限制、说明、现在的状态。敏感项到这里为止——没有任何值
            StringBuilder hint = new StringBuilder(f.title).append("（").append(f.key).append("）：").append(f.summary());
            if (!f.description.isEmpty()) hint.append("。").append(f.description);
            hint.append("。现在：").append(now == null ? "未知" : now);
            Label note = new Label(hint.toString());
            note.setWrapText(true);
            note.getStyleClass().add("settings-field-hint");
            box.getChildren().addAll(head, note);
            sheet.lines.add(new Line(f, text, choice, check, clear));
        }
        return sheet;
    }

    /** 开窗口；返回有没有保存改动（取消、没有改动就关、保存失败 = false） */
    static boolean show(Window owner, PluginConfigForm.Model model, PluginBridge bridge) {
        Dialog<ButtonType> d = new Dialog<ButtonType>();
        if (owner != null) d.initOwner(owner);
        d.setTitle("插件配置 - " + model.plugin);
        Theme.style(d);
        final Sheet sheet = sheet(model);
        final Label message = new Label(model.problem == null ? "" : "现在的状态: " + model.problem);
        message.setWrapText(true);
        message.getStyleClass().add(model.problem == null ? "settings-field-hint" : "msg-error");
        VBox content = new VBox(8, sheet.node, message);
        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        d.getDialogPane().setContent(scroll);
        d.getDialogPane().setPrefWidth(720);
        d.getDialogPane().setPrefHeight(540);
        ButtonType save = new ButtonType("保存", ButtonBar.ButtonData.APPLY);
        ButtonType cancel = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        d.getDialogPane().getButtonTypes().addAll(save, cancel);
        final Button cancelButton = (Button) d.getDialogPane().lookupButton(cancel);
        cancelButton.setDefaultButton(true);
        final Button saveButton = (Button) d.getDialogPane().lookupButton(save);
        final boolean[] saved = {false};
        saveButton.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();   // 不让对话框自己关：落盘成功才关
            PluginConfigForm.Change change = PluginConfigForm.plan(model, sheet.inputs(), sheet.cleared());
            String problem = change.isEmpty() ? null : PluginConfigForm.validate(model, change);
            if (problem != null) {
                message.setText(problem);
                message.getStyleClass().remove("settings-field-hint");
                message.getStyleClass().add("msg-error");
                return;
            }
            if (change.isEmpty()) {
                d.close();
                return;
            }
            // 保存期间两个按钮都灰着：这时关掉窗口的话，后台存完了却没人接着重载
            saveButton.setDisable(true);
            cancelButton.setDisable(true);
            message.setText("正在保存…");
            message.getStyleClass().removeAll("msg-error");
            message.getStyleClass().add("settings-field-hint");
            PluginTasks.message(() -> bridge.saveConfig(model.plugin, change), text -> {
                if (text.startsWith("失败")) {
                    message.setText(text);
                    message.getStyleClass().removeAll("settings-field-hint");
                    message.getStyleClass().add("msg-error");
                    saveButton.setDisable(false);
                    cancelButton.setDisable(false);
                    return;
                }
                saved[0] = true;
                d.close();
            });
        });
        d.showAndWait();
        return saved[0];
    }
}
