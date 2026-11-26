package com.minion.gui;

import com.minion.core.diff.LineDiff;
import com.minion.gui.artifact.UnifiedDiffView;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * 文本对照弹窗（路线图 T08）：「旧 → 新」两段内容的统一差异，内容在后台线程读取，二进制或过大的文件只给提示。
 * 右侧画布的历史版本比较、子 Agent 产物合并预览、本轮变更与单文件回滚共用这一处。
 */
public final class DiffDialog {

    /** 单侧最多读取这么多字节；超过就不做文本对照 */
    public static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;

    private DiffDialog() { }

    public static void showFiles(Window owner, String title, String oldLabel, String newLabel,
                                 Path oldFile, Path newFile, String note, Node action) {
        show(owner, title, oldLabel, newLabel, () -> read(oldFile), () -> read(newFile), note, action);
    }

    /** source 与 target 由调用方说明取数方式（读文件、读检查点镜像等），在后台线程调用；返回 null 表示读不到。
     *  返回弹窗，调用方可以在需要时关掉它（例如随后要在主窗口弹确认卡）。 */
    public static Window show(Window owner, String title, String oldLabel, String newLabel,
                              final Callable<byte[]> source, final Callable<byte[]> target, String note, Node action) {
        final Stage stage = new Stage();
        if (owner != null) stage.initOwner(owner);
        stage.setTitle(title);
        final Label status = new Label("正在读取…");
        status.getStyleClass().add("diff-dialog-status");
        final VBox body = new VBox(10);
        body.getStyleClass().add("diff-dialog-body");
        final Label heading = new Label(title);
        heading.getStyleClass().add("diff-dialog-title");
        final Label names = new Label(oldLabel + "  →  " + newLabel);
        names.getStyleClass().add("diff-dialog-names");
        names.setWrapText(true);
        final Label noteLabel = new Label(note == null ? "" : note);
        noteLabel.getStyleClass().add("diff-dialog-note");
        noteLabel.setWrapText(true);
        noteLabel.setVisible(note != null && !note.isEmpty());
        noteLabel.setManaged(noteLabel.isVisible());
        Button close = new Button("关闭");
        close.getStyleClass().add("btn-ghost");
        close.setOnAction(e -> stage.close());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox bar = new HBox(8, action == null ? new Node[] {spacer, close} : new Node[] {action, spacer, close});
        bar.setAlignment(Pos.CENTER_LEFT);
        VBox.setVgrow(body, Priority.ALWAYS);
        VBox root = new VBox(12, heading, names, noteLabel, status, body, bar);
        root.setPadding(new Insets(14));
        root.getStyleClass().addAll("minion-workbench", "diff-dialog", "theme-" + Theme.activeId());
        Scene scene = new Scene(root, 880, 620);
        scene.getStylesheets().addAll(Theme.STYLESHEET, Theme.WORKBENCH);
        stage.setScene(scene);
        stage.show();
        Thread loader = new Thread(new Runnable() {
            @Override public void run() {
                final byte[] before, after;
                try {
                    before = source.call();
                    after = target.call();
                } catch (Exception unreadable) {
                    Platform.runLater(() -> { if (stage.isShowing()) status.setText("读取失败：" + unreadable.getMessage()); });
                    return;
                }
                Platform.runLater(() -> {
                    if (!stage.isShowing()) return;
                    if (before == null || after == null) {
                        status.setText("读不到要对照的内容（文件可能已被移动或删除）。");
                        return;
                    }
                    if (!LineDiff.textual(before, MAX_TEXT_BYTES) || !LineDiff.textual(after, MAX_TEXT_BYTES)) {
                        status.setText("不是文本文件，或超过 2 MB，不做文本对照。");
                        return;
                    }
                    status.setVisible(false);
                    status.setManaged(false);
                    body.getChildren().add(new UnifiedDiffView(
                            new String(before, StandardCharsets.UTF_8), new String(after, StandardCharsets.UTF_8)));
                });
            }
        }, "minion-diff-load");
        loader.setDaemon(true);
        loader.start();
        return stage;
    }

    private static byte[] read(Path file) throws IOException {
        return file != null && Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
    }
}
