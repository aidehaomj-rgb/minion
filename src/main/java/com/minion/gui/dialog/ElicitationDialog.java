package com.minion.gui.dialog;

import com.minion.core.mcp.McpElicitation;
import com.minion.gui.theme.Theme;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputControl;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

/**
 * MCP elicitation JavaFX 表单对话框（server 发起的用户输入请求；v2.4 §3.7 P1 立的骨架，
 * 2026-12-07 W10 接通并按标准的 requestedSchema 渲染五种字段：文本 / 密码 / 数字 / 整数 / 布尔 / 枚举）。
 * 限制字段数（≤8 由 McpElicitation.parseRequestedSchema 保证）、单字段标签≤60、输入≤500
 * 由 McpElicitation.validate 保证；password 类型掩码渲染（明文不回显但值照常传回
 * server，不落日志）；取消 / 关窗回 decline。模态阻塞（showAndWait），要在界面线程上调。
 */
public final class ElicitationDialog {

    private ElicitationDialog() { }

    /** 建窗口的入口：正式版就是 new Stage()；单测换成不显示的替身（不往桌面上弹真窗口） */
    static java.util.function.Supplier<Stage> WINDOW = Stage::new;

    /**
     * 显示表单并等待用户提交；返回 accept（含 content）或 decline。
     * fields 已由 McpElicitation.parseRequestedSchema 验证（≤8、标签≤60）。
     */
    public static McpElicitation.Response show(Stage owner, String serverName,
            String message, McpElicitation.Field[] fields) {
        return show(owner, serverName, message, fields, null);
    }

    /** 同上；windowOpen：窗口显示出来的时候告诉调用方（后台入口超时时要把它关掉，见 {@link #await}） */
    static McpElicitation.Response show(Stage owner, String serverName,
            String message, McpElicitation.Field[] fields, java.util.function.Consumer<Stage> windowOpen) {
        Stage stage = WINDOW.get();
        if (owner != null) stage.initOwner(owner);
        stage.setTitle("MCP 输入请求 — " + serverName);
        stage.initModality(javafx.stage.Modality.APPLICATION_MODAL);

        VBox root = new VBox(10);
        root.setPadding(new Insets(14));
        root.getStyleClass().add("minion-workbench");

        Label msg = new Label(message == null || message.isEmpty()
                ? "服务器需要你提供以下信息：" : message);
        msg.setWrapText(true);

        GridPane form = new GridPane();
        form.setHgap(10);
        form.setVgap(8);
        final javafx.scene.control.Control[] inputs = new javafx.scene.control.Control[fields.length];
        for (int i = 0; i < fields.length; i++) {
            McpElicitation.Field f = fields[i];
            Label label = new Label(f.label + (f.required ? " *" : ""));
            if (f.placeholder != null && !f.placeholder.isEmpty()) {
                label.setTooltip(new javafx.scene.control.Tooltip(f.placeholder));
            }
            javafx.scene.control.Control input;
            if (f.isSecret()) {
                PasswordField password = new PasswordField();
                password.setPromptText(f.placeholder == null ? "" : f.placeholder);
                input = password;
            } else if (McpElicitation.TYPE_BOOLEAN.equals(f.type)) {
                input = new javafx.scene.control.CheckBox();
            } else if (McpElicitation.TYPE_ENUM.equals(f.type)) {
                javafx.scene.control.ComboBox<String> combo = new javafx.scene.control.ComboBox<String>();
                combo.getItems().addAll(f.options);
                input = combo;
            } else {
                TextField text = new TextField();
                text.setPromptText(f.placeholder == null ? "" : f.placeholder);
                if (McpElicitation.TYPE_INTEGER.equals(f.type) || McpElicitation.TYPE_NUMBER.equals(f.type))
                    text.setPrefColumnCount(10);
                input = text;
            }
            input.setPrefWidth(260);
            inputs[i] = input;
            form.add(label, 0, i);
            form.add(input, 1, i);
        }

        final McpElicitation.Response[] result = new McpElicitation.Response[1];
        Button submit = new Button("提交");
        submit.getStyleClass().add("btn-approve");
        submit.setDefaultButton(true);
        submit.setOnAction(e -> {
            com.google.gson.JsonObject content = new com.google.gson.JsonObject();
            for (int i = 0; i < fields.length; i++) {
                McpElicitation.Field f = fields[i];
                javafx.scene.control.Control control = inputs[i];
                if (control instanceof javafx.scene.control.CheckBox) {
                    content.addProperty(f.name, ((javafx.scene.control.CheckBox) control).isSelected());
                } else if (control instanceof javafx.scene.control.ComboBox) {
                    Object picked = ((javafx.scene.control.ComboBox<?>) control).getValue();
                    if (picked != null) content.addProperty(f.name, String.valueOf(picked));
                } else {
                    String typed = ((TextInputControl) control).getText();
                    if (typed.trim().isEmpty()) continue;   // 没填：必填与否交给 validate 判
                    boolean numeric = McpElicitation.TYPE_INTEGER.equals(f.type) || McpElicitation.TYPE_NUMBER.equals(f.type);
                    if (numeric)
                        try {
                            content.addProperty(f.name, new java.math.BigDecimal(typed.trim()));   // 数字字段按数字收
                        } catch (NumberFormatException notANumber) {
                            content.addProperty(f.name, typed);   // 校验会拒掉，界面提示
                        }
                    else
                        content.addProperty(f.name, typed);
                }
            }
            // 校验（必填 / 长度 / 类型 / 枚举候选）
            com.google.gson.JsonObject validated = McpElicitation.validate(fields, content);
            if (validated == null) {
                msg.setText("有项目不合要求：必填项不能为空，数字要填数字，枚举要从列表里选，单值不超过 500 字符。请修正后重试。");
                return;
            }
            result[0] = McpElicitation.Response.accept(validated);
            stage.close();
        });
        Button cancel = new Button("取消");
        cancel.getStyleClass().add("btn-ghost");
        cancel.setCancelButton(true);
        cancel.setOnAction(e -> {
            result[0] = McpElicitation.Response.decline();
            stage.close();
        });
        // 关窗（✕）也回 decline
        stage.setOnCloseRequest(e -> {
            if (result[0] == null) result[0] = McpElicitation.Response.decline();
        });

        HBox buttons = new HBox(8, cancel, submit);
        buttons.setAlignment(Pos.CENTER_RIGHT);
        root.getChildren().addAll(msg, form, buttons);

        Theme.apply(root, Theme.activeId());
        Scene scene = new Scene(root, 480, 200 + fields.length * 36);
        scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
        stage.setScene(scene);
        if (fields.length > 0) inputs[0].requestFocus();
        if (windowOpen != null) windowOpen.accept(stage);
        stage.showAndWait();
        return result[0] == null ? McpElicitation.Response.decline() : result[0];
    }

    /**
     * 给后台线程用的入口（2026-12-07 W10）：回到界面线程弹表单并等用户。
     * 超时 / 被中断 / 界面线程没起来（单测、无界面）= cancel，不阻塞——MCP 的传输读线程调它。
     * 超时的时候把窗口关掉（2026-12-09 审计 P1 #19）：以前只是这边不等了，模态窗还留在界面上挡着输入，
     * 而服务器那头早已按 cancel 收场。被中断的时候同样关（2026-12-10 复核）
     *
     * @param timeoutMs 最长等多久；服务器在等这个答案，不能一直挂着
     */
    public static McpElicitation.Response await(McpElicitation.Request request, long timeoutMs) {
        if (request == null) return McpElicitation.Response.cancel();
        final java.util.concurrent.CompletableFuture<McpElicitation.Response> answer =
                new java.util.concurrent.CompletableFuture<McpElicitation.Response>();
        final Stage[] window = new Stage[1];
        final java.util.concurrent.atomic.AtomicBoolean givenUp = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            javafx.application.Platform.runLater(() -> {
                try {
                    if (givenUp.get()) return;   // 排到界面线程的时候等待方已经超时走了：不弹
                    answer.complete(show(null, request.server, request.message, request.fields,
                            opened -> window[0] = opened));
                } catch (RuntimeException broken) {
                    answer.complete(McpElicitation.Response.cancel());
                }
            });
        } catch (IllegalStateException noToolkit) {
            return McpElicitation.Response.cancel();   // 没有界面：明确拒绝，不阻塞
        }
        try {
            return answer.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException | InterruptedException
                | java.util.concurrent.ExecutionException noAnswer) {
            if (noAnswer instanceof InterruptedException) Thread.currentThread().interrupt();
            // 等待方不等了——超时、被中断（断连 / 关停）、界面线程没把表单建出来——窗口都不能留在界面上。
            // 以前只有超时才关：被中断的那条路模态窗一直挡着输入，服务器那头却早已按 cancel 收场（2026-12-10 复核）
            closeWhenItOpens(givenUp, window);
            return McpElicitation.Response.cancel();
        }
    }

    /** 等不到答复了：窗口已经弹出来的就关掉；还没弹出来的（排在界面线程上）就不弹了 */
    private static void closeWhenItOpens(java.util.concurrent.atomic.AtomicBoolean givenUp, Stage[] window) {
        givenUp.set(true);
        try {
            javafx.application.Platform.runLater(() -> {
                if (window[0] != null) window[0].close();
            });
        } catch (IllegalStateException toolkitGone) { /* 界面已经关了：没有窗口可关 */ }
    }
}
