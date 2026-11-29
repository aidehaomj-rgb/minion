package com.minion.gui.search;

import com.minion.core.storage.GlobalSessionSearch;
import com.minion.gui.theme.Theme;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.CheckBox;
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
import javafx.util.Duration;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Lightweight Ctrl+Shift+F overlay for cross-project, read-only session search. */
public final class GlobalSearchOverlay {

    public interface Searcher {
        void search(String query, boolean allProjects,
                    BooleanSupplier cancelled,
                    Consumer<List<GlobalSessionSearch.Result>> done,
                    Consumer<String> failed);
    }

    private final StackPane overlay;
    private final TextField input = new TextField();
    private final CheckBox allProjects = new CheckBox("所有项目");
    private final ListView<GlobalSessionSearch.Result> results =
            new ListView<GlobalSessionSearch.Result>();
    private final Label status = new Label();
    private final Label empty = new Label();
    private final PauseTransition debounce = new PauseTransition(Duration.millis(180));
    private final Searcher searcher;
    private Consumer<GlobalSessionSearch.Result> onOpen;
    private Runnable onHidden;
    private boolean showing;
    private int epoch;
    private volatile AtomicBoolean cancellation = new AtomicBoolean(true);

    public GlobalSearchOverlay(Searcher searcher) {
        this.searcher = searcher;
        input.setPromptText("搜索历史会话、回复或成果…");
        input.getStyleClass().add("palette-input");
        allProjects.setSelected(true);
        allProjects.getStyleClass().add("global-search-scope");
        results.getStyleClass().add("palette-list");
        results.setFocusTraversable(false);
        results.setCellFactory(list -> new ResultCell());
        results.setOnMouseClicked(event -> {
            if (event.getClickCount() == 2) openSelected();
        });
        status.getStyleClass().add("palette-footer");
        empty.getStyleClass().add("palette-empty");
        empty.setVisible(false);
        empty.setManaged(false);
        HBox searchLine = new HBox(10, input, allProjects);
        HBox.setHgrow(input, Priority.ALWAYS);
        searchLine.setAlignment(Pos.CENTER_LEFT);
        Label footer = new Label("↑ ↓ 选择    ↵ 打开并定位    Esc 关闭");
        footer.getStyleClass().add("palette-footer");
        VBox card = new VBox(8, searchLine, results, empty, status, footer);
        card.getStyleClass().add("palette-card");
        card.setMaxWidth(760);
        card.setMaxHeight(Region.USE_PREF_SIZE);
        overlay = new StackPane(card);
        overlay.getStyleClass().addAll("minion-workbench", "palette-overlay",
                "global-search-overlay", "theme-" + Theme.activeId());
        StackPane.setAlignment(card, Pos.TOP_CENTER);
        StackPane.setMargin(card, new Insets(72, 18, 0, 18));
        overlay.setOnMouseClicked(event -> {
            if (event.getTarget() == overlay) hide();
        });
        input.textProperty().addListener((obs, old, next) -> schedule());
        allProjects.setOnAction(event -> schedule());
        debounce.setOnFinished(event -> runSearch());
        overlay.setVisible(false);
        overlay.setManaged(false);
    }

    public Node node() { return overlay; }
    public boolean isShowing() { return showing; }
    public void setOnOpen(Consumer<GlobalSessionSearch.Result> onOpen) { this.onOpen = onOpen; }
    public void setOnHidden(Runnable onHidden) { this.onHidden = onHidden; }

    public void show() {
        showing = true;
        overlay.setVisible(true);
        overlay.setManaged(true);
        input.requestFocus();
        schedule();
    }

    public void hide() {
        if (!showing) return;
        showing = false;
        epoch++;
        cancellation.set(true);
        debounce.stop();
        overlay.setVisible(false);
        overlay.setManaged(false);
        input.clear();
        results.getItems().clear();
        if (onHidden != null) onHidden.run();
    }

    /** Returns true when the key belongs to the overlay. */
    public boolean handle(KeyEvent event) {
        if (!showing) return false;
        if (event.getCode() == KeyCode.ESCAPE) {
            hide();
            return true;
        }
        if (event.getCode() == KeyCode.TAB) {
            input.requestFocus();
            return true;
        }
        if (event.getCode() == KeyCode.DOWN || event.getCode() == KeyCode.UP) {
            int size = results.getItems().size();
            if (size == 0) return true;
            int step = event.getCode() == KeyCode.DOWN ? 1 : -1;
            int selected = results.getSelectionModel().getSelectedIndex();
            int next = (Math.max(0, selected) + step + size) % size;
            results.getSelectionModel().select(next);
            results.scrollTo(next);
            return true;
        }
        if (event.getCode() == KeyCode.ENTER) {
            openSelected();
            return true;
        }
        return false;
    }

    private void schedule() {
        if (!showing) return;
        epoch++;
        cancellation.set(true);
        debounce.playFromStart();
    }

    private void runSearch() {
        final String query = input.getText() == null ? "" : input.getText().trim();
        if (query.length() < 2) {
            results.setItems(FXCollections.<GlobalSessionSearch.Result>observableArrayList());
            status.setText("输入至少 2 个字符");
            setEmpty("输入关键词后搜索用户消息、助手回复和成果");
            showResults(false);
            return;
        }
        final int current = ++epoch;
        cancellation.set(true);
        final AtomicBoolean requestCancellation = new AtomicBoolean(false);
        cancellation = requestCancellation;
        status.setText("正在搜索…");
        empty.setVisible(false);
        empty.setManaged(false);
        searcher.search(query, allProjects.isSelected(), requestCancellation::get,
                found -> Platform.runLater(() -> {
                    if (!showing || current != epoch || requestCancellation.get()) return;
                    List<GlobalSessionSearch.Result> safe = found == null
                            ? Collections.<GlobalSessionSearch.Result>emptyList() : found;
                    results.setItems(FXCollections.observableArrayList(safe));
                    if (!safe.isEmpty()) results.getSelectionModel().select(0);
                    status.setText(safe.isEmpty() ? "没有匹配记录" : "找到 " + safe.size() + " 条");
                    setEmpty(safe.isEmpty() ? "没有匹配记录" : "");
                    results.setPrefHeight(Math.max(1, Math.min(8, safe.size())) * 64);
                    showResults(!safe.isEmpty());
                }),
                error -> Platform.runLater(() -> {
                    if (!showing || current != epoch || requestCancellation.get()) return;
                    results.getItems().clear();
                    status.setText("搜索失败：" + error);
                    setEmpty("搜索未完成；旧结果已清空");
                    showResults(false);
                }));
    }

    private void setEmpty(String text) {
        empty.setText(text == null ? "" : text);
        boolean visible = text != null && !text.isEmpty();
        empty.setVisible(visible);
        empty.setManaged(visible);
    }

    private void showResults(boolean visible) {
        results.setVisible(visible);
        results.setManaged(visible);
    }

    private void openSelected() {
        GlobalSessionSearch.Result selected = results.getSelectionModel().getSelectedItem();
        if (selected == null) return;
        hide();
        if (onOpen != null) onOpen.accept(selected);
    }

    private static final class ResultCell extends ListCell<GlobalSessionSearch.Result> {
        @Override protected void updateItem(GlobalSessionSearch.Result item, boolean emptyCell) {
            super.updateItem(item, emptyCell);
            setGraphic(null);
            setText(null);
            if (item == null) return;
            Label title = new Label(item.title == null ? item.sessionId : item.title);
            title.getStyleClass().add("palette-label");
            title.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(title, Priority.ALWAYS);
            Label meta = new Label((item.role == null ? "" : item.role) + " · "
                    + (item.workspaceName == null ? "" : item.workspaceName));
            meta.getStyleClass().add("palette-hint");
            HBox head = new HBox(10, title, meta);
            Label snippet = new Label(item.snippet == null ? "" : item.snippet);
            snippet.getStyleClass().add("palette-footer");
            snippet.setWrapText(false);
            snippet.setMaxWidth(Double.MAX_VALUE);
            VBox row = new VBox(3, head, snippet);
            row.getStyleClass().add("palette-row");
            row.setMinHeight(58);
            row.setPrefHeight(58);
            setGraphic(row);
            setTooltip(new Tooltip((item.snippet == null ? "" : item.snippet)
                    + "\n" + (item.workDir == null ? "" : item.workDir)));
        }
    }
}
