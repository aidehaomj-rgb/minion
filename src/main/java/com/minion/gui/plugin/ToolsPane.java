package com.minion.gui.plugin;

import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.plugin.BrowserPlugin;
import com.minion.core.tools.plugin.DbPlugin;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.ssh.SshPlugin;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;

/**
 * 设置窗「插件与工具」页的「内置工具插件」区块（2026-12-07 W9 之前它是独立的「工具」页；扩展插件包在下半屏，
 * 见 {@link PluginPackagesPane}）：每个可插拔工具一行 = 启用开关 + 显示名 + 状态文案 + 该工具专属配置入口。
 * 行数固定（浏览器 + 三个数据库 + ssh + 计算机使用）、每行控件不同，故用 VBox 直接拼装而非 ListView。
 * 启用开关与数据源下拉改动即落 tools.json —— 生效由 ToolRegistry 的 gate 在下一轮 schemas() 判定
 * （拉模式），本页不需要通知任何会话。
 * 缺关键配置（数据库无数据源）时「启用」置灰（canEnable），先配置后启用。
 * 浏览器行路径空着也能点「启用」，点了先在后台自动探测本机的 Chrome；新一轮起插件出厂即启用，首次工具调用也会在后台自动探测。
 * 探不到那一行保持没启用并提示去「配置」选择（{@link #enableBrowserAfterDetection}）。
 *
 * <p>2026-12-07 W4：每行的配置入口按插件 id 显式区分（{@link #configEntry}）。以前除数据库和 ssh 外的行
 * 全走 else 打开浏览器配置框，点「计算机使用」的「配置」弹出来的是浏览器设置；不认识的插件也是。
 */
public class ToolsPane {

    /** 一行的配置区放什么 */
    enum ConfigEntry { DATA_SOURCE_MANAGE, SSH_MANAGE, BROWSER_CONFIG, COMPUTER_USE_INFO, NONE }

    /** 弹窗入口：正式版开真窗口；单测换成记录器，不弹窗也能断言点的是哪一个 */
    interface Dialogs {
        void browserConfig(Window owner, ToolPluginManager plugins);
        void computerUseInfo(Window owner, com.minion.core.tools.computeruse.ComputerUseConfig config);
    }

    static final Dialogs REAL_DIALOGS = new Dialogs() {
        @Override public void browserConfig(Window owner, ToolPluginManager plugins) {
            BrowserConfigDialog.show(owner, plugins);
        }
        @Override public void computerUseInfo(Window owner, com.minion.core.tools.computeruse.ComputerUseConfig config) {
            ComputerUseInfoDialog.show(owner, config);
        }
    };

    /** 探测本机的 Chrome（内网浏览器方案 BR11：浏览器行路径空着时点「启用」先探测）；单测换成固定的结果，不依赖本机装没装 Chrome */
    interface ChromeDetector {
        ChromeLauncher.Detection detect();
    }

    private final ToolPluginManager plugins;
    private final Window owner;
    private final Dialogs dialogs;
    private final ChromeDetector detector;
    private final VBox root = new VBox(10);
    private final List<Row> rows = new ArrayList<Row>();
    /** refresh 期间抑制 ComboBox/CheckBox 的 onAction 回环 */
    private boolean updating;

    /** 一行的可变控件（刷新时更新状态文案、开关与下拉框） */
    private static class Row {
        final ToolPlugin plugin;
        final Label status = new Label();
        final CheckBox enabled = new CheckBox("启用");
        final String cannotEnableTip;         // 置灰原因（悬停显示）
        ConfigEntry entry;                    // 这一行的配置区是什么（浏览器行点「启用」要先探测）
        DbPlugin db;                          // 数据库插件行才有
        SshPlugin ssh;                        // ssh 插件行才有
        ComboBox<String> sources;             // 数据库/ssh 行才有（当前选中下拉）

        Row(ToolPlugin plugin, String cannotEnableTip) {
            this.plugin = plugin;
            this.cannotEnableTip = cannotEnableTip;
        }
    }

    /** 设置窗调用入口；plugins 为 null（未装配的异常路径）返回提示页 */
    public static Node build(ToolPluginManager plugins, Window owner) {
        return build(plugins, owner, REAL_DIALOGS, ChromeLauncher::detect);
    }

    /** dialogs：弹窗入口（单测传记录器）；其余同上 */
    static Node build(ToolPluginManager plugins, Window owner, Dialogs dialogs) {
        return build(plugins, owner, dialogs, ChromeLauncher::detect);
    }

    /** detector：探测本机的 Chrome 的函数（单测传固定的结果） */
    static Node build(ToolPluginManager plugins, Window owner, Dialogs dialogs, ChromeDetector detector) {
        if (plugins == null) {
            VBox empty = new VBox(10);
            empty.setPadding(new Insets(10));
            Label tip = new Label("工具管理器未装配");
            tip.getStyleClass().add("msg-thinking");
            empty.getChildren().add(tip);
            return empty;
        }
        final ToolsPane pane = new ToolsPane(plugins, owner, dialogs, detector);
        pane.layout();
        // 变更监听：刷新面板的唯一途径（含后台线程落盘如测试连接、数据源管理弹窗改动）。
        // 设置窗关闭后 root 脱离场景 → 自注销，防每次打开设置窗累积一个面板引用；
        // 监听仅用于 GUI 刷新，不参与工具生效链路
        final Runnable[] self = new Runnable[1];
        self[0] = new Runnable() {
            @Override public void run() {
                Platform.runLater(new Runnable() {
                    @Override public void run() {
                        if (pane.root.getScene() == null) {
                            plugins.removeListener(self[0]);
                            return;
                        }
                        pane.refresh();
                    }
                });
            }
        };
        plugins.addListener(self[0]);
        return pane.root;
    }

    private ToolsPane(ToolPluginManager plugins, Window owner, Dialogs dialogs, ChromeDetector detector) {
        this.plugins = plugins;
        this.owner = owner;
        this.dialogs = dialogs;
        this.detector = detector;
    }

    /** 一行的配置入口（纯决策）：按插件 id 显式区分。不认识的插件不给配置入口，更不能拿浏览器的配置框顶上 */
    static ConfigEntry configEntry(ToolPlugin plugin, DbPlugin db) {
        if (db != null) return ConfigEntry.DATA_SOURCE_MANAGE;
        String id = plugin == null ? null : plugin.id();
        if ("ssh".equals(id)) return ConfigEntry.SSH_MANAGE;
        if ("browser".equals(id)) return ConfigEntry.BROWSER_CONFIG;
        if ("computerUse".equals(id)) return ConfigEntry.COMPUTER_USE_INFO;
        return ConfigEntry.NONE;
    }

    /** 「启用」置灰的原因（悬停提示）；null = 这一行没有前置配置 */
    private static String cannotEnableTip(ConfigEntry entry) {
        switch (entry) {
            case DATA_SOURCE_MANAGE: return "需先在「数据源管理」新建数据源才能启用";
            case SSH_MANAGE: return "需先在「连接管理」新建连接才能启用";
            case BROWSER_CONFIG: return "路径空着：点「启用」会自动探测本机的 Chrome；探测不到就点「配置」选择浏览器";
            default: return null;
        }
    }

    private void layout() {
        root.setPadding(PluginUi.padding());
        for (ToolPlugin p : plugins.plugins()) {
            DbPlugin db = plugins.dbPlugin(p.id());
            final ConfigEntry entry = configEntry(p, db);
            final Row row = new Row(p, cannotEnableTip(entry));
            row.entry = entry;

            Label name = new Label(p.displayName());
            name.setMinWidth(100);
            name.setPrefWidth(100);
            row.status.getStyleClass().add("msg-thinking");

            row.enabled.setSelected(p.enabled());
            row.enabled.setOnAction(e -> {
                if (updating) return;
                boolean on = row.enabled.isSelected();
                if (on && entry == ConfigEntry.BROWSER_CONFIG && !row.plugin.canEnable()) {
                    // 路径空着：先自动探测本机的 Chrome（内网浏览器方案 BR11）。探测要问注册表，放后台线程；探到才真正启用
                    enableBrowserAfterDetection(row);
                    return;
                }
                // 只改状态：落盘触发的 listener 会刷新本行（去掉重复的同步 refresh）
                plugins.setEnabled(row.plugin.id(), row.enabled.isSelected());
            });

            HBox configArea = new HBox(8);
            if (entry == ConfigEntry.DATA_SOURCE_MANAGE) {
                row.db = db;
                row.sources = new ComboBox<String>();
                row.sources.setPrefWidth(180);
                row.sources.setPromptText("（无数据源）");
                row.sources.setOnAction(e -> {
                    if (updating) return;
                    String v = row.sources.getValue();
                    if (v != null) row.db.setCurrent(v);   // 落盘 → 全局会话下一轮生效（listener 负责刷行）
                });
                Button manage = ghost("数据源管理");
                manage.setOnAction(e -> DataSourceDialog.show(owner, plugins, row.db));
                configArea.getChildren().addAll(row.sources, manage);
            } else if (entry == ConfigEntry.SSH_MANAGE) {
                row.ssh = (SshPlugin) p;
                row.sources = new ComboBox<String>();
                row.sources.setPrefWidth(180);
                row.sources.setPromptText("（无连接）");
                row.sources.setOnAction(e -> {
                    if (updating) return;
                    String v = row.sources.getValue();
                    if (v != null) row.ssh.setCurrent(v);   // 落盘 → 全局会话下一轮生效（listener 负责刷行）
                });
                Button manage = ghost("连接管理");
                manage.setOnAction(e -> SshConnectionsDialog.show(owner, plugins, row.ssh));
                configArea.getChildren().addAll(row.sources, manage);
            } else if (entry == ConfigEntry.BROWSER_CONFIG) {
                Button cfg = ghost("配置");
                cfg.setOnAction(e -> dialogs.browserConfig(owner, plugins));
                configArea.getChildren().add(cfg);
            } else if (entry == ConfigEntry.COMPUTER_USE_INFO) {
                // 这一行没有可填的表单：只读说明（当前参数、在 tools.json 里怎么改、安全提示）
                Button info = ghost("说明");
                info.setOnAction(e -> dialogs.computerUseInfo(owner, plugins.store().computerUseConfig()));
                configArea.getChildren().add(info);
            }
            // 不认识的插件（NONE）：没有配置入口

            // 启用开关第一列（最左）；数据库/ssh 行状态列恒空——当前选中/（无连接）均由下拉框表达
            HBox line = new HBox(8, row.enabled, name, row.status, configArea);
            HBox.setHgrow(row.status, Priority.ALWAYS);
            line.setPadding(new Insets(4, 0, 4, 0));
            rows.add(row);
            root.getChildren().add(line);
        }
        refresh();
    }

    /** 按插件当前状态刷新各行（状态文案 / 开关可用性 / 下拉框内容与选中值） */
    private void refresh() {
        updating = true;
        try {
            for (Row row : rows) {
                row.status.setText(row.plugin.statusText());
                // 缺关键配置（无数据源/无浏览器路径）→ 置灰不可勾选，悬停说明原因。
                // 浏览器行例外（内网浏览器方案 BR11）：路径空着也能点，点了先自动探测本机的 Chrome
                boolean canEnable = row.plugin.canEnable();
                row.enabled.setDisable(!canEnable && row.entry != ConfigEntry.BROWSER_CONFIG);
                row.enabled.setTooltip(canEnable || row.cannotEnableTip == null ? null
                        : new javafx.scene.control.Tooltip(row.cannotEnableTip));
                if (row.plugin.enabled() && !canEnable && row.entry != ConfigEntry.BROWSER_CONFIG) {
                    // 已启用却把配置清空（数据源删光/路径清空）→ 自动停用；落盘通知再来一轮即稳定
                    row.plugin.setEnabled(false);
                }
                row.enabled.setSelected(row.plugin.enabled());
                if (row.db != null || row.ssh != null) {
                    final List<String> names = row.db != null
                            ? row.db.dataSourceNames() : row.ssh.connectionNames();
                    final String current = row.db != null
                            ? row.db.config().current : row.ssh.config().current;
                    row.sources.getItems().setAll(names);
                    row.sources.setDisable(names.isEmpty());
                    row.sources.setValue(names.contains(current) ? current : null);
                }
            }
        } finally {
            updating = false;
        }
    }

    /**
     * 浏览器行路径空着时点了「启用」（内网浏览器方案 BR11）：后台线程探测本机的 Chrome；探到就填上路径并启用（启用会落盘，监听器刷新这一行）；
     * 探不到这一行保持没启用，状态文案里说去「配置」选择。探测期间先把勾去掉，免得看着像已经启用。
     */
    private void enableBrowserAfterDetection(final Row row) {
        row.enabled.setSelected(false);
        if (!(row.plugin instanceof BrowserPlugin)) return;
        final BrowserPlugin browser = (BrowserPlugin) row.plugin;
        row.status.setText("正在探测本机的 Chrome…");
        Thread worker = new Thread(() -> {
            // 探测自己出了错（注册表读不了之类）在 fillPathByDetection 里按没探到处理，界面不会卡在「正在探测」
            final boolean ok = browser.fillPathByDetection(detector::detect).found();
            Platform.runLater(() -> {
                if (ok) {
                    plugins.setEnabled(browser.id(), true);
                }
                // 落盘的监听器也会排一次刷新（面板不在场景里的时候它会自己注销），这里自己刷这一次，开关和状态文案马上就对
                refresh();
            });
        }, "minion-browser-enable-detect");
        worker.setDaemon(true);
        worker.start();
    }

    private static Button ghost(String text) {
        Button b = new Button(text);
        b.getStyleClass().add("btn-ghost");
        return b;
    }
}
