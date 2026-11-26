package com.minion.gui.chat;

import com.minion.core.checkpoint.TurnChanges.FileChange;
import javafx.event.EventHandler;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * 回复下方的「本轮变更」折叠条（路线图 T08）：一行摘要，展开是文件列表；点一行打开对照。
 * 只展示 {@link FileChange}，取数与还原都在宿主。
 */
final class TurnChangesBar extends VBox {

    private final Button header = new Button();
    private final VBox list = new VBox(1);
    private List<FileChange> changes = Collections.emptyList();
    private boolean expanded;
    private Consumer<FileChange> opener;

    TurnChangesBar() {
        getStyleClass().add("flow-changes");
        setSpacing(4);
        header.getStyleClass().add("flow-changes-header");
        header.setFocusTraversable(false);
        header.setMaxWidth(Double.MAX_VALUE);
        header.setOnAction(e -> {
            expanded = !expanded;
            update();
        });
        list.getStyleClass().add("flow-changes-list");
        getChildren().addAll(header, list);
        setVisible(false);
        setManaged(false);
    }

    void setOpener(Consumer<FileChange> opener) {
        this.opener = opener;
        for (int i = 0; i < list.getChildren().size() && i < changes.size(); i++)
            ((HBox) list.getChildren().get(i)).setOnMouseClicked(rowClick(changes.get(i)));
    }

    /** 设为本轮的文件变更；null 或空 = 没有变更，整条不显示 */
    void setChanges(List<FileChange> changes) {
        List<FileChange> next = changes == null ? Collections.<FileChange>emptyList() : changes;
        if (next == this.changes) return;
        this.changes = next;
        list.getChildren().clear();
        for (FileChange change : next) {
            Label name = new Label(change.path);
            name.getStyleClass().add("flow-change-name");
            HBox row = new HBox(8, name);
            row.getStyleClass().add("flow-change-row");
            if (change.binary) {
                Label kind = new Label("二进制");
                kind.getStyleClass().add("flow-change-kind");
                row.getChildren().add(kind);
            } else {
                Label plus = new Label("+" + change.added);
                plus.getStyleClass().add("flow-change-plus");
                Label minus = new Label("−" + change.removed);
                minus.getStyleClass().add("flow-change-minus");
                row.getChildren().addAll(plus, minus);
            }
            if (!change.existed) {
                Label created = new Label("新建");
                created.getStyleClass().add("flow-change-kind");
                row.getChildren().add(created);
            }
            if (!change.isCurrent()) {
                Label later = new Label("之后又被写过");
                later.getStyleClass().add("flow-change-kind");
                row.getChildren().add(later);
            }
            row.setOnMouseClicked(rowClick(change));
            list.getChildren().add(row);
        }
        update();
    }

    private EventHandler<MouseEvent> rowClick(FileChange change) {
        return e -> { if (opener != null) opener.accept(change); };
    }

    boolean isExpanded() { return expanded; }

    int rowCount() { return list.getChildren().size(); }

    private void update() {
        boolean show = !changes.isEmpty();
        setVisible(show);
        setManaged(show);
        if (!show) return;
        header.setText((expanded ? "▾ " : "▸ ") + summary(changes));
        header.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        header.setGraphicTextGap(0);
        list.setVisible(expanded);
        list.setManaged(expanded);
    }

    /** 摘要文案（纯函数）：本轮变更 N 个文件（+新增 / −删除）；全是二进制时只报文件数 */
    static String summary(List<FileChange> changes) {
        int added = 0, removed = 0, counted = 0;
        for (FileChange change : changes) {
            if (change.binary) continue;
            counted++;
            added += change.added;
            removed += change.removed;
        }
        String text = "本轮变更 " + changes.size() + " 个文件";
        return counted == 0 ? text : text + "（+" + added + " / −" + removed + "）";
    }
}
