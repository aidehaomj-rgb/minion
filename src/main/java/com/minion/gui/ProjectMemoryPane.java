package com.minion.gui;

import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.diagnostics.SecretRedactor;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;
import com.minion.gui.theme.Theme;
import javafx.application.Platform;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/** 项目与全局个人记忆的统一管理面板；所有写操作都在后台线程执行。 */
public final class ProjectMemoryPane extends VBox {
    private final Window owner;
    private final SessionHandle handle;
    private final SessionManager manager;
    private final ProjectMemoryStore store;
    private final ProjectMemoryStore globalStore;
    private final ListView<ProjectMemoryStore.Entry> list = new ListView<ProjectMemoryStore.Entry>();
    private final TextArea detail = new TextArea();
    private final Label state = new Label();
    private final Label pending = new Label();
    private final TextField keyword = new TextField();
    private final ComboBox<String> statusFilter = new ComboBox<String>();
    private final Button autoToggle = new Button("自动候选：未知（读取中）");
    private List<ProjectMemoryStore.Entry> allEntries = new ArrayList<ProjectMemoryStore.Entry>();
    private boolean busy, modalOpen;
    private volatile boolean globalView;
    private Boolean lastAuto;
    private static final String SCOPE_NOTE = "仅按当前已知 scope 解释（任务/修订；path 未提供）。路径限定项显示 not_applicable 仅表示本次缺少匹配路径，不代表永久失效；列表状态也不是完整范围核验。";

    static String label(ProjectMemoryStore.Entry e) {
        return (e.pinned ? "[置顶] " : "")
                + (e.candidate && !e.verified ? "[候选" + (e.candidateTrigger == null || e.candidateTrigger.isEmpty() ? "" : "·" + e.candidateTrigger) + "] " : "")
                + e.id + " [" + e.state + "] " + e.text;
    }

    private void showState(String message) {
        state.setText((globalView ? "全局个人记忆" : "自动候选最后确认状态：" + (lastAuto == null ? "未知" : lastAuto ? "开启" : "关闭")) + "；" + message);
    }

    static javafx.beans.value.ChangeListener<javafx.scene.Scene> focusRefresher(Runnable refresh) {
        final javafx.beans.value.ChangeListener<Boolean> onFocus = (f, wasFocused, focused) -> { if (focused) refresh.run(); };
        final javafx.stage.Window[] wired = new javafx.stage.Window[1];
        final javafx.beans.value.ChangeListener<javafx.stage.Window> onWindow =
                (w, oldWindow, window) -> { rewire(wired, onFocus, window); };
        return (o, wasScene, scene) -> {
            if (wasScene != null) wasScene.windowProperty().removeListener(onWindow);
            if (scene == null) { rewire(wired, onFocus, null); return; }
            scene.windowProperty().addListener(onWindow);
            if (scene.getWindow() != null) rewire(wired, onFocus, scene.getWindow());
        };
    }

    private static void rewire(javafx.stage.Window[] wired,
                               javafx.beans.value.ChangeListener<Boolean> onFocus, javafx.stage.Window window) {
        if (wired[0] != null) wired[0].focusedProperty().removeListener(onFocus);
        wired[0] = window;
        if (window != null) window.focusedProperty().addListener(onFocus);
    }

    public ProjectMemoryPane(Window owner, SessionManager manager, SessionHandle handle) {
        super(8);
        this.owner = owner;
        this.manager = manager;
        this.handle = handle;
        store = new ProjectMemoryStore(Paths.get(handle.loop.workspace().workDir()));
        globalStore = ProjectMemoryStore.global(manager.globalMemoryRoot());
        detail.setEditable(false);
        detail.setWrapText(true);
        list.setCellFactory(v -> new ListCell<ProjectMemoryStore.Entry>() {
            @Override protected void updateItem(ProjectMemoryStore.Entry e, boolean empty) {
                super.updateItem(e, empty);
                setText(empty || e == null ? null : label(e));
            }
        });
        list.getSelectionModel().selectedItemProperty().addListener((o, a, e) -> { if (e != null) explain(e.id); });
        sceneProperty().addListener(focusRefresher(this::reload));

        ToggleGroup scopes = new ToggleGroup();
        ToggleButton project = new ToggleButton("本项目记忆"), global = new ToggleButton("全局个人记忆");
        project.setToggleGroup(scopes);
        global.setToggleGroup(scopes);
        project.setSelected(true);
        scopes.selectedToggleProperty().addListener((o, old, selected) -> {
            if(selected==null){if(globalView)global.setSelected(true);else project.setSelected(true);return;}
            globalView = selected == global;
            reload();
        });

        Button reload = new Button("刷新"), approve = new Button("人工确认并启用召回"), edit = new Button("编辑（降为待核验）");
        Button remove = new Button("删除到回收区"), toggle = new Button("切换启用/关闭"), pin = new Button("置顶/取消置顶");
        Button rebuild = new Button("立即重建索引"), consolidate = new Button("立即整理"), copy = new Button("复制到全局");
        Button cleanup = new Button("清理失效条目"), export = new Button("脱敏导出 Markdown");
        reload.setOnAction(e -> reload());
        approve.setOnAction(e -> { ProjectMemoryStore.Entry selected = selected(); if (selected != null) work(() -> current().setVerified(selected.id, true)); });
        edit.setOnAction(e -> editSelected());
        remove.setOnAction(e -> removeSelected());
        toggle.setOnAction(e -> { ProjectMemoryStore.Entry selected = selected(); if (selected != null) work(() -> current().setDisabled(selected.id, !selected.disabled)); });
        pin.setOnAction(e -> { ProjectMemoryStore.Entry selected = selected(); if (selected != null) work(() -> current().setPinned(selected.id, !selected.pinned)); });
        rebuild.setOnAction(e -> work(() -> { current().rebuildIndex(); return null; }));
        consolidate.setOnAction(e -> work(() -> {
            if (globalView) globalStore.rebuildIndex();
            else manager.consolidateMemoryNow(handle);
            return null;
        }));
        copy.setOnAction(e -> copySelected());
        cleanup.setOnAction(e -> cleanupInvalid());
        export.setOnAction(e -> exportMarkdown());
        autoToggle.setOnAction(e -> work(() -> { store.setAutoExtractEnabled(!store.autoExtractEnabled()); return null; }));

        statusFilter.getItems().addAll("全部状态", "待核验", "已核验", "已关闭", "失效");
        statusFilter.getSelectionModel().selectFirst();
        statusFilter.setOnAction(e -> applyFilters());
        keyword.setPromptText("关键词过滤（正文 / 来源 / topic）");
        keyword.setPrefWidth(260);
        keyword.textProperty().addListener((o, old, text) -> applyFilters());
        pending.getStyleClass().add("settings-field-hint");
        pending.setWrapText(true);
        state.setWrapText(true);
        Label scopeNotice = new Label("项目与全局个人记忆分域管理；编辑、启用不会自动核验。复制到全局后仍需人工确认。\n" + SCOPE_NOTE);
        scopeNotice.setWrapText(true);
        FlowPane mainControls = new FlowPane(8, 8, project, global, reload, approve, edit, remove, toggle, pin, autoToggle);
        FlowPane maintenance = new FlowPane(8, 8, rebuild, consolidate, copy, cleanup, export);
        HBox filters = new HBox(8, new Label("状态"), statusFilter, new Label("关键词"), keyword);
        getChildren().addAll(scopeNotice, mainControls, maintenance, filters, pending, state, list, detail);
        VBox.setVgrow(detail, Priority.ALWAYS);
        reload();
    }

    private ProjectMemoryStore current() { return globalView ? globalStore : store; }

    private ProjectMemoryStore.Entry selected() { return busy || handle.deleted ? null : list.getSelectionModel().getSelectedItem(); }

    private ProjectMemoryStore.Scope scope() {
        ProjectMemoryStore.Scope s = new ProjectMemoryStore.Scope();
        synchronized (handle.session.taskState) {
            s.taskId = handle.session.taskState.id;
            s.revision = handle.session.taskState.revision();
        }
        return s;
    }

    private void explain(String id) {
        final ProjectMemoryStore.Scope scope = scope();
        final ProjectMemoryStore target = current();
        manager.background(() -> {
            String value;
            try { value = target.explain(id, scope); }
            catch (Exception e) { value = e.getMessage(); }
            final String out = value;
            Platform.runLater(() -> {
                ProjectMemoryStore.Entry e = list.getSelectionModel().getSelectedItem();
                if (!handle.deleted && e != null && id.equals(e.id)) detail.setText(SCOPE_NOTE + "\n\n" + out);
            });
        });
    }

    private void editSelected() {
        ProjectMemoryStore.Entry selected = selected();
        if (selected == null) return;
        modalOpen=true;
        try{
            Dialog<ButtonType> dialog = new Dialog<ButtonType>();
            dialog.initOwner(owner);
            Theme.style(dialog);
            dialog.setTitle(globalView ? "编辑全局个人记忆（不会核验）" : "编辑项目记忆（不会核验）");
            TextArea text = new TextArea(selected.text);
            TextField source = new TextField(selected.source);
            dialog.getDialogPane().setContent(new VBox(8, new Label("内容 / 来源；修改前版本保留审计"), text, source));
            dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
            if (dialog.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) {
                String body = text.getText(), origin = source.getText();
                work(() -> current().edit(selected.id, body, origin));
            }
        }finally{modalOpen=false;}
    }

    private void removeSelected() {
        ProjectMemoryStore.Entry selected = selected();
        if (selected == null) return;
        modalOpen=true;
        try{
            Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "删除记忆 " + selected.id + "？移至回收区；不会恢复被替代旧决定。", ButtonType.OK, ButtonType.CANCEL);
            alert.initOwner(owner);
            Theme.style(alert);
            if (alert.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) work(() -> current().forget(selected.id));
        }finally{modalOpen=false;}
    }

    private void copySelected() {
        final ProjectMemoryStore.Entry selected = selected();
        if (selected == null) return;
        if (globalView) { showState("全局条目无需再次复制"); return; }
        if (!selected.verified) { showState("只有已核验项目记忆可复制到全局"); return; }
        if (!("user".equals(selected.type) || "feedback".equals(selected.type))) {
            showState("仅个人偏好/用户纠正可复制到全局，项目事实保留在本项目");
            return;
        }
        work(() -> globalStore.remember(selected.type, selected.text, "复制自已核验项目记忆 ID=" + selected.id));
    }

    private void cleanupInvalid() {
        final List<ProjectMemoryStore.Entry> invalid = new ArrayList<ProjectMemoryStore.Entry>();
        for (ProjectMemoryStore.Entry entry : allEntries)
            if ("changed".equals(entry.state) || "needs_reverify".equals(entry.state) || "superseded".equals(entry.state)) invalid.add(entry);
        if (invalid.isEmpty()) { showState("没有失效条目"); return; }
        modalOpen=true;
        try{
            Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "将 " + invalid.size() + " 条失效记忆移至回收区？", ButtonType.OK, ButtonType.CANCEL);
            alert.initOwner(owner);
            Theme.style(alert);
            if (alert.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
            work(() -> {
                for (ProjectMemoryStore.Entry entry : invalid) current().forget(entry.id);
                return null;
            });
        }finally{modalOpen=false;}
    }

    private void exportMarkdown() {
        if(busy||modalOpen)return;
        modalOpen=true;
        try{
            FileChooser chooser = new FileChooser();
            chooser.setTitle("脱敏导出记忆");
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Markdown", "*.md"));
            chooser.setInitialFileName(globalView ? "GLOBAL_MEMORY_EXPORT.md" : "MEMORY_EXPORT.md");
            java.io.File chosen = chooser.showSaveDialog(owner);
            final Path file = chosen == null ? null : chosen.toPath();
            if (file == null) return;
            work(() -> {
                StringBuilder out = new StringBuilder(globalView ? "# 全局个人记忆（脱敏导出）\n" : "# 项目记忆（脱敏导出）\n");
                for (ProjectMemoryStore.Entry entry : current().list()) {
                    out.append("\n## ").append(entry.id).append("\n\n- 类型: ").append(entry.type)
                            .append("\n- 状态: ").append(entry.state).append("\n- 置顶: ").append(entry.pinned)
                            .append("\n- 重要性: ").append(entry.importance == null ? "默认" : entry.importance)
                            .append("\n- 主题: ").append(exportSafe(entry.topic))
                            .append("\n- 来源: ").append(exportSafe(entry.source))
                            .append("\n\n").append(exportSafe(entry.text)).append('\n');
                }
                com.minion.core.tools.AtomicFiles.writeText(file,out.toString(),StandardCharsets.UTF_8);
                return null;
            });
        }finally{modalOpen=false;}
    }

    private void work(java.util.concurrent.Callable<?> action) {
        if (busy || handle.deleted) return;
        busy = true;
        setDisable(true);
        showState("正在处理，完成前请勿重复操作");
        if(!manager.background(() -> {
            String error = null;
            try {
                if (handle.deleted) throw new IllegalStateException("会话已删除");
                action.call();
            } catch (Exception e) { error = e.getMessage(); }
            final String message = error;
            Platform.runLater(() -> {
                busy = false;
                setDisable(false);
                if (message != null) showState("未完成: " + message);
                else reload();
            });
        })){busy=false;setDisable(false);showState("后台队列已关闭，操作未提交");}
    }

    private void applyFilters() {
        if (statusFilter.getItems().isEmpty()) return;
        String selected = statusFilter.getSelectionModel().getSelectedItem();
        String query = keyword.getText() == null ? "" : keyword.getText().trim().toLowerCase(java.util.Locale.ROOT);
        List<ProjectMemoryStore.Entry> filtered = new ArrayList<ProjectMemoryStore.Entry>();
        for (ProjectMemoryStore.Entry entry : allEntries) {
            if (!matchesStatus(entry, selected)) continue;
            String haystack = (entry.text + " " + entry.source + " " + (entry.topic == null ? "" : entry.topic)).toLowerCase(java.util.Locale.ROOT);
            if (!query.isEmpty() && !haystack.contains(query)) continue;
            filtered.add(entry);
        }
        list.getItems().setAll(filtered);
        detail.clear();
    }

    private static boolean matchesStatus(ProjectMemoryStore.Entry entry, String filter) {
        if ("待核验".equals(filter)) return "pending".equals(entry.state);
        if ("已核验".equals(filter)) return entry.verified;
        if ("已关闭".equals(filter)) return entry.disabled;
        if ("失效".equals(filter)) return "changed".equals(entry.state) || "needs_reverify".equals(entry.state) || "superseded".equals(entry.state);
        return true;
    }

    private void reload() {
        if (busy || modalOpen || handle.deleted) return;
        busy = true;
        setDisable(true);
        showState("正在读取，以上为最后确认状态");
        final boolean readGlobal = globalView;
        final ProjectMemoryStore target=current();
        if(!manager.background(() -> {
            try {
                final List<ProjectMemoryStore.Entry> entries = target.list();
                final int projectPending = pendingCount(store.list());
                final int globalPending = pendingCount(globalStore.list());
                final boolean auto = !readGlobal && store.autoExtractEnabled();
                Platform.runLater(() -> {
                    busy = false;
                    setDisable(false);
                    if (handle.deleted) return;
                    lastAuto = readGlobal ? null : auto;
                    autoToggle.setDisable(readGlobal);
                    autoToggle.setText(readGlobal ? "自动候选：仅项目设置" : "自动候选：" + (auto ? "开启（点击关闭）" : "关闭（点击开启）"));
                    pending.setText("待核验：项目 " + projectPending + " 条；全局 " + globalPending + " 条。请先核对来源与证据，再启用召回。");
                    allEntries = entries;
                    applyFilters();
                    showState("项目: " + handle.loop.workspace().workDir() + "；memory.autoApproveVerified 出厂默认 false，模型候选仍须人工确认");
                });
            } catch (Exception e) {
                Platform.runLater(() -> {
                    busy = false;
                    setDisable(false);
                    showState("读取失败: " + e.getMessage());
                });
            }
        })){busy=false;setDisable(false);showState("后台队列已关闭，未开始读取");}
    }

    static String exportSafe(String value){
        return com.minion.core.context.MemorySafetyGuard.redact(SecretRedactor.redact(value==null?"":value));
    }

    static int pendingCount(List<ProjectMemoryStore.Entry> entries) {
        int count = 0;
        for (ProjectMemoryStore.Entry entry : entries) if ("pending".equals(entry.state)) count++;
        return count;
    }
}
