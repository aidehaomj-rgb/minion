package com.minion.gui.plugin;

import com.minion.core.plugins.PluginManifest;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.gui.theme.Theme;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.Separator;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 离线市场源管理（2026-12-07 W9）：登记 / 更新 / 移除内网市场源（directory = 本地目录，git = 内网 git 服务器地址，
 * 登记时克隆到本地缓存），并在某个市场源里挑插件安装。在线源（github 等）不接受——与 /plugin market 同口径。
 *
 * <p>克隆、git pull、安装都在后台线程上做；登记 / 移除了市场源或装了插件，关窗时告诉外面的页重载。
 * 内容单独成 {@link View}，单测直接建它、不开窗口。
 */
final class PluginMarketDialog {

    static final String TITLE = "离线市场源";
    static final String DIRECTORY = "directory";
    static final String GIT = "git";

    private PluginMarketDialog() { }

    /** @return 关窗时有没有改动要外面的页重载（登记 / 移除了市场源，或装了插件） */
    static boolean show(Window owner, PluginBridge bridge) {
        Dialog<ButtonType> d = dialog(owner, bridge, () -> browseDirectory(owner));
        d.showAndWait();
        return viewOf(d).changed;
    }

    /**
     * 把内容装进一个对话框（还没有显示）。browseDir：选目录的入口（正式版开 DirectoryChooser，单测直接给路径）。
     * 动作在做的时候关不掉（2026-12-09 审计 P1 #18）：关窗那一刻外面的页只问一次“要不要重载”，
     * 登记市场源（git 源要克隆）、移除、安装做到一半就把窗关了，做完的改动外面的页就看不到、不会重载。等做完再关
     */
    static Dialog<ButtonType> dialog(Window owner, PluginBridge bridge, Supplier<String> browseDir) {
        Dialog<ButtonType> d = new Dialog<ButtonType>();
        if (owner != null) d.initOwner(owner);
        d.setTitle(TITLE);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.CLOSE);
        Theme.style(d);
        View view = new View(bridge, browseDir);
        d.getDialogPane().setContent(view.root);
        d.getDialogPane().setUserData(view);   // dialog(…) 的调用方（show、单测）从这里拿内容
        d.getDialogPane().setPrefWidth(760);
        d.getDialogPane().setPrefHeight(620);
        javafx.scene.Node closeButton = d.getDialogPane().lookupButton(ButtonType.CLOSE);
        if (closeButton != null) closeButton.disableProperty().bind(view.busy);
        d.setOnCloseRequest(e -> {
            if (!view.allowClose()) e.consume();
        });
        return d;
    }

    /** dialog(…) 建出来的对话框里的内容 */
    static View viewOf(Dialog<ButtonType> d) {
        return (View) d.getDialogPane().getUserData();
    }

    private static String browseDirectory(Window owner) {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("选择市场目录（里面每个子目录是一个插件）");
        File dir = chooser.showDialog(owner);
        return dir == null ? null : dir.getAbsolutePath();
    }

    /** 弹窗的内容（不建窗口）。browseDir：选目录的入口（正式版开 DirectoryChooser，单测直接给路径） */
    static final class View {
        final VBox root = new VBox(10);
        final ListView<String> sources = new ListView<String>();
        final ListView<String> plugins = new ListView<String>();
        final TextField nameField = new TextField();
        /** 选中项 0 = directory，1 = git */
        final ComboBox<String> typeBox = new ComboBox<String>();
        final TextField locationField = new TextField();
        final Label note = new Label("");
        final Label detail = new Label("");
        final Button add;
        final Button browse;
        final Button update;
        final Button remove;
        final Button install;

        private final PluginBridge bridge;
        private final Supplier<String> browseDir;
        private final List<Button> buttons = new ArrayList<Button>();
        /** 当前列表里的市场源与插件（与两个 ListView 的项一一对应） */
        private List<PluginMarketplace.Source> known = new ArrayList<PluginMarketplace.Source>();
        private List<PluginManifest> shown = new ArrayList<PluginManifest>();
        /** 有动作在做（对话框的“关闭”按钮跟着它置灰） */
        final javafx.beans.property.BooleanProperty busy = new javafx.beans.property.SimpleBooleanProperty(false);
        /** 在飞的后台任务数：归零 = 这一轮动作做完了。测试在别的线程上轮询它 */
        private final AtomicInteger pending = new AtomicInteger();
        /** 关窗时要不要让外面的页重载 */
        boolean changed;

        /** 在飞的后台任务数（0 = 空闲） */
        int inFlight() {
            return pending.get();
        }

        View(PluginBridge bridge, Supplier<String> browseDir) {
            this.bridge = bridge;
            this.browseDir = browseDir;
            root.setPadding(PluginUi.padding());

            Label hint = new Label("只接受内网源。directory = 本地目录（里面每个子目录是一个插件）；git = 内网 git 服务器地址"
                    + "（登记时克隆到本地缓存，「更新」做 git pull --ff-only，可能要等一会儿）。公共托管站点不接受。");
            hint.setWrapText(true);
            hint.getStyleClass().add("settings-field-hint");

            typeBox.getItems().addAll("directory（本地目录）", "git（内网 git 服务器地址）");
            typeBox.getSelectionModel().select(0);
            browse = button("浏览…");
            HBox location = new HBox(8, locationField, browse);
            HBox.setHgrow(locationField, Priority.ALWAYS);
            add = button("登记");
            HBox addLine = new HBox(8, add);
            addLine.setPadding(new Insets(0, 0, 0, PluginUi.LABEL_WIDTH + 8));

            sources.setPrefHeight(110);
            plugins.setPrefHeight(150);
            update = button("更新（git pull）");
            remove = button("移除");
            install = button("安装选中的插件");
            note.setWrapText(true);
            note.setMinHeight(20);
            note.getStyleClass().add("msg-thinking");
            detail.setWrapText(true);
            detail.getStyleClass().add("settings-field-hint");

            root.getChildren().addAll(
                    hint,
                    new Label("登记市场源"),
                    PluginUi.row("名称:", nameField),
                    PluginUi.row("类型:", typeBox),
                    PluginUi.row("位置:", location),
                    addLine,
                    new Separator(),
                    new Label("已登记的市场源"),
                    sources,
                    new HBox(8, update, remove),
                    new Separator(),
                    new Label("市场里的插件（先在上面选一个市场源）"),
                    plugins,
                    detail,
                    new HBox(8, install),
                    note);

            browse.setOnAction(e -> {
                String dir = browseDir.get();
                if (dir != null) locationField.setText(dir);
            });
            add.setOnAction(e -> add());
            update.setOnAction(e -> {
                PluginMarketplace.Source source = selectedSource();
                act("正在更新（git pull --ff-only）…", source == null ? "先在列表里选一个市场源" : null,
                        () -> bridge.updateMarket(source.name), null);
            });
            remove.setOnAction(e -> {
                PluginMarketplace.Source source = selectedSource();
                act("正在移除…", source == null ? "先在列表里选一个市场源" : null,
                        () -> bridge.removeMarket(source.name), "已移除市场");
            });
            install.setOnAction(e -> {
                PluginManifest manifest = selectedPlugin();
                act("正在安装（连同它依赖的插件）…", manifest == null ? "先在列表里选一个市场源和插件" : null,
                        () -> bridge.install(manifest.name), "已安装");
            });
            sources.getSelectionModel().selectedItemProperty().addListener((obs, old, item) -> {
                if (item != null) loadPlugins();
            });
            plugins.getSelectionModel().selectedItemProperty().addListener((obs, old, item) -> showDetail());
            refreshSources();
        }

        private Button button(String text) {
            Button b = new Button(text);
            b.getStyleClass().add("btn-ghost");
            buttons.add(b);
            return b;
        }

        private void add() {
            final String name = nameField.getText().trim();
            final String location = locationField.getText().trim();
            final String type = typeBox.getSelectionModel().getSelectedIndex() == 1 ? GIT : DIRECTORY;
            act("正在登记（git 源要克隆，可能要等一会儿）…",
                    name.isEmpty() || location.isEmpty() ? "名称和位置都要填" : null,
                    () -> bridge.addMarket(name, type, location), "已登记市场");
        }

        private PluginMarketplace.Source selectedSource() {
            int index = sources.getSelectionModel().getSelectedIndex();
            return index < 0 || index >= known.size() ? null : known.get(index);
        }

        private PluginManifest selectedPlugin() {
            int index = plugins.getSelectionModel().getSelectedIndex();
            return index < 0 || index >= shown.size() ? null : shown.get(index);
        }

        /**
         * 一个动作：后台线程上做，结果回界面线程。
         *
         * @param missing 不能做的原因（null = 可以做）：只提示，不接这个动作
         * @param mark    结果以它开头才算改了东西（关窗时让外面的页重载）；null = 这个动作不涉及重载
         */
        private void act(final String busyText, final String missing, final Callable<String> work, final String mark) {
            if (busy.get()) return;
            if (missing != null) {
                note(missing);
                return;
            }
            busy.set(true);
            setEnabled(false);
            note(busyText);
            launchMessage(work, text -> {
                busy.set(false);
                setEnabled(true);
                note(text);
                if (mark == null) return;
                if (text.startsWith(mark)) changed = true;
                if (!"已安装".equals(mark)) refreshSources();   // 装插件不改市场源清单
            });
        }

        /** 关窗请求：还有动作在做就拦下并提示一句（返回 false）；可以关返回 true */
        boolean allowClose() {
            if (!busy.get()) return true;
            note("还有操作在进行，做完再关");
            return false;
        }

        private void refreshSources() {
            final String keep = selectedSource() == null ? null : selectedSource().name;
            launch(() -> bridge.markets(), list -> {
                known = list == null ? new ArrayList<PluginMarketplace.Source>() : list;
                List<String> items = new ArrayList<String>();
                int restore = -1;
                for (int i = 0; i < known.size(); i++) {
                    PluginMarketplace.Source s = known.get(i);
                    if (keep != null && keep.equals(s.name)) restore = i;
                    items.add(s.name + "（" + ("git".equals(s.type) ? "内网 Git" : "本地目录") + "）" + s.location);
                }
                sources.getItems().setAll(items);
                if (restore >= 0) sources.getSelectionModel().select(restore);
            });
        }

        private void loadPlugins() {
            final PluginMarketplace.Source source = selectedSource();
            if (source == null) return;
            shown = new ArrayList<PluginManifest>();
            plugins.getItems().setAll("（正在读取…）");
            launch(() -> bridge.marketPlugins(source), list -> {
                if (selectedSource() != source) return;   // 读的这会儿用户换了市场源：丢弃
                shown = list == null ? new ArrayList<PluginManifest>() : list;
                List<String> items = new ArrayList<String>();
                for (PluginManifest m : shown)
                    items.add(m.name + "@" + m.version + "  " + (m.description == null ? "" : m.description));
                plugins.getItems().setAll(items);
                detail.setText("");
            });
        }

        private void showDetail() {
            PluginManifest m = selectedPlugin();
            if (m == null) {
                detail.setText("");
                return;
            }
            StringBuilder sb = new StringBuilder(m.name).append(" ").append(m.version);
            if (m.description != null && !m.description.isEmpty()) sb.append(" — ").append(m.description);
            sb.append("\n依赖: ").append(m.dependencies.isEmpty() ? "（无）" : m.dependencies.toString());
            detail.setText(sb.toString());
        }

        private void note(String message) {
            note.setText(message);
        }

        private void setEnabled(boolean on) {
            for (Button b : buttons) b.setDisable(!on);
        }

        private <T> void launch(final Callable<T> work, final Consumer<T> onFx) {
            pending.incrementAndGet();
            PluginTasks.run(work, result -> {
                onFx.accept(result);
                done();
            });
        }

        private void launchMessage(final Callable<String> work, final Consumer<String> onFx) {
            pending.incrementAndGet();
            PluginTasks.message(work, text -> {
                onFx.accept(text);
                done();
            });
        }

        private void done() {
            pending.decrementAndGet();
        }
    }
}
