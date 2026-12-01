package com.minion.gui.command;

import com.minion.gui.command.PaletteModel.Item;
import com.minion.gui.theme.Theme;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.util.Collections;
import java.util.List;

/**
 * 命令面板（路线图 T10，Ctrl+K）：主窗口内的浮层——输入框 + 结果列表，模糊检索并立即执行。
 * 上下键选择、回车执行、Esc 关闭，点遮罩关闭。条目与执行动作全部由宿主在打开时提供，
 * 本类只负责显示与按键。面板打开期间的按键由宿主在场景过滤器里转给 {@link #handle}，
 * 与焦点落在哪个控件无关。
 */
public final class CommandPalette {

    /** 结果行高（与样式表 palette-row 的行高一致） */
    static final double ROW_HEIGHT = 34;
    /** 列表最多显示这么多行，更多滚动 */
    static final int VISIBLE_ROWS = 8;

    private final StackPane overlay;
    private final TextField input = new TextField();
    private final ListView<Item> results = new ListView<Item>();
    private final Label empty = new Label("没有匹配的条目");
    private List<Item> items = Collections.emptyList();
    private List<Item> shown = Collections.emptyList();
    private boolean showing;
    private Runnable onHidden;

    public CommandPalette() {
        input.setPromptText("搜索会话、模型、主题、命令或近期产物…");
        input.getStyleClass().add("palette-input");
        results.getStyleClass().add("palette-list");
        results.setFocusTraversable(false);
        results.setCellFactory(list -> new Row());
        results.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) runSelected();
        });
        empty.getStyleClass().add("palette-empty");
        empty.setVisible(false);
        empty.setManaged(false);
        Label footer = new Label("↑ ↓ 选择    ↵ 执行    Esc 关闭");
        footer.getStyleClass().add("palette-footer");
        VBox card = new VBox(8, input, results, empty, footer);
        card.getStyleClass().add("palette-card");
        card.setMaxWidth(640);
        card.setMaxHeight(Region.USE_PREF_SIZE);   // 只包住内容，不被浮层拉满整窗
        overlay = new StackPane(card);
        overlay.getStyleClass().addAll("minion-workbench", "palette-overlay", "theme-" + Theme.activeId());
        StackPane.setAlignment(card, Pos.TOP_CENTER);
        StackPane.setMargin(card, new Insets(84, 16, 0, 16));
        overlay.setOnMouseClicked(e -> {
            if (e.getTarget() == overlay) hide();
        });
        input.textProperty().addListener((obs, old, text) -> refresh(text));
        overlay.setVisible(false);
        overlay.setManaged(false);
    }

    /** 挂到主窗口根容器（铺满整窗；关闭时不参与布局、不响应鼠标） */
    public Node node() { return overlay; }

    public boolean isShowing() { return showing; }

    /** 关闭后的回调（宿主用来把焦点还给输入框） */
    public void setOnHidden(Runnable onHidden) { this.onHidden = onHidden; }

    public void show(List<Item> items) {
        this.items = items;
        refresh("");
        showing = true;
        overlay.setVisible(true);
        overlay.setManaged(true);
        input.requestFocus();
    }

    public void appendItems(List<Item> extra) {
        if(extra==null||extra.isEmpty())return;
        List<Item> merged=new java.util.ArrayList<Item>(items);
        merged.addAll(extra);items=merged;
        refresh(input.getText()==null?"":input.getText());
    }

    public void hide() {
        if (!showing) return;
        showing = false;
        overlay.setVisible(false);
        overlay.setManaged(false);
        input.clear();
        if (onHidden != null) onHidden.run();
    }

    /** 面板打开期间的按键：上下键、回车、Esc 归面板，Tab 不把焦点放走；返回 true 表示已处理（宿主负责 consume） */
    public boolean handle(KeyEvent e) {
        if (!showing) return false;
        if (e.getCode() == KeyCode.ESCAPE) {
            hide();
            return true;
        }
        if (e.getCode() == KeyCode.TAB) {
            input.requestFocus();   // 焦点留在搜索框，不然会落到遮罩后面的控件上
            return true;
        }
        if (e.getCode() == KeyCode.DOWN) {
            move(1);
            return true;
        }
        if (e.getCode() == KeyCode.UP) {
            move(-1);
            return true;
        }
        if (e.getCode() == KeyCode.ENTER) {
            runSelected();
            return true;
        }
        return false;
    }

    private void refresh(String query) {
        shown = PaletteModel.search(items, query);
        results.setItems(FXCollections.observableArrayList(shown));
        boolean none = shown.isEmpty();
        results.setVisible(!none);
        results.setManaged(!none);
        empty.setVisible(none);
        empty.setManaged(none);
        results.setPrefHeight(Math.max(1, Math.min(VISIBLE_ROWS, shown.size())) * ROW_HEIGHT);
        if (!none) results.getSelectionModel().select(0);
    }

    private void move(int step) {
        int size = shown.size();
        if (size == 0) return;
        int next = (results.getSelectionModel().getSelectedIndex() + step + size) % size;
        results.getSelectionModel().select(next);
        results.scrollTo(next);
    }

    private void runSelected() {
        int index = results.getSelectionModel().getSelectedIndex();
        if (index < 0 || index >= shown.size()) return;
        Item item = shown.get(index);
        hide();
        item.action.run();
    }

    /** 一行：分组标签 | 主文字 | 右侧说明 */
    private static final class Row extends ListCell<Item> {
        @Override protected void updateItem(Item item, boolean emptyCell) {
            super.updateItem(item, emptyCell);
            setGraphic(null);
            if (item == null) return;
            Label group = new Label(item.group);
            group.getStyleClass().add("palette-group");
            Label label = new Label(item.label);
            label.getStyleClass().add("palette-label");
            label.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(label, Priority.ALWAYS);
            Label hint = new Label(item.hint == null ? "" : item.hint);
            hint.getStyleClass().add("palette-hint");
            HBox row = new HBox(10, group, label, hint);
            row.getStyleClass().add("palette-row");
            row.setMinHeight(ROW_HEIGHT);
            row.setMaxHeight(ROW_HEIGHT);
            row.setPrefHeight(ROW_HEIGHT);
            setGraphic(row);
            setTooltip(new Tooltip(item.label + (item.hint == null || item.hint.isEmpty() ? "" : "  ·  " + item.hint)));
        }
    }
}
