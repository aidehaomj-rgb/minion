package com.minion.gui.plugin;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 设置页「插件与工具」的「扩展插件包」区块（2026-12-07 W9）：已安装的包插件每个一行 = 启用开关 + 名字与版本 +
 * 来源 + 贡献能力 + 健康检查 + 这一行自己的操作（配置 / 查看权限与详情 / 回退上一版本 / 卸载）；上面一条操作栏
 * （安装离线包 / 管理市场源 / 重载全部）。以前外部包插件在界面上没有任何入口，只能在聊天区敲 /plugin。
 * 「配置…」（能力补齐 WP16）只出现在声明了用户配置的插件上：敏感项在那里填（密码框），聊天命令不收敏感项。
 *
 * <p>线程：扫盘、解压、健康检查、克隆一律经 {@link PluginBridge} 在后台线程上做，结果回到界面线程再刷新
 * （健康检查要算整包的 SHA-256，在界面线程上做会卡）。一次只跑一个动作：跑的时候按钮与开关全部置灰。
 * 弹窗入口走 {@link Dialogs}，单测换成记录器。
 */
final class PluginPackagesPane {

    /** 弹窗入口：正式版开真窗口；单测换成记录器，不开真窗口也能断言 */
    interface Dialogs {
        /** 选一个 .zip 离线包；取消 = null */
        String chooseArchive(Window owner);

        /** 审批弹窗（归设置窗所有）：逐项列出它要执行什么，问批不批 */
        boolean approve(Window owner, String plugin, String text);

        /** 只读详情 */
        void detail(Window owner, String plugin, String text);

        /** 卸载这类收不回来的动作之前的确认 */
        boolean confirm(Window owner, String title, String message);

        /** 离线市场源管理（登记 / 更新 / 移除 / 从市场安装）；返回关窗时有没有改动要重载 */
        boolean markets(Window owner, PluginBridge bridge);

        /** WP16：用户配置的表单。关掉之后在界面线程上把「有没有保存改动」交给 onDone */
        void config(Window owner, String plugin, PluginBridge bridge, java.util.function.Consumer<Boolean> onDone);
    }

    static final Dialogs REAL_DIALOGS = new Dialogs() {
        @Override public String chooseArchive(Window owner) { return PluginDialogs.chooseArchive(owner); }
        @Override public boolean approve(Window owner, String plugin, String text) {
            return PluginDialogs.approve(owner, plugin, text);
        }
        @Override public void detail(Window owner, String plugin, String text) {
            PluginDialogs.detail(owner, plugin, text);
        }
        @Override public boolean confirm(Window owner, String title, String message) {
            return PluginDialogs.confirm(owner, title, message);
        }
        @Override public boolean markets(Window owner, PluginBridge bridge) {
            return PluginMarketDialog.show(owner, bridge);
        }
        @Override public void config(Window owner, String plugin, PluginBridge bridge,
                java.util.function.Consumer<Boolean> onDone) {
            PluginDialogs.config(owner, plugin, bridge, onDone);
        }
    };

    static final String RELOAD_NOTE = "命令、Hook、MCP、脚本工具对已打开的会话立即生效；技能与子代理定义从各会话的下一轮起生效";

    private final PluginBridge bridge;
    private final Window owner;
    private final Dialogs dialogs;
    private final VBox root = new VBox(10);
    private final VBox rowsBox = new VBox(4);
    private final Label status = new Label("");
    private final List<Button> buttons = new ArrayList<Button>();
    /** 操作栏上的按钮：不随列表重画，动作跑完照样恢复 */
    private final List<Button> toolbarButtons = new ArrayList<Button>();
    /** 不该亮的按钮（没有更早的版本可回退）：恢复按钮时也不亮 */
    private final List<Button> locked = new ArrayList<Button>();
    private final List<CheckBox> switches = new ArrayList<CheckBox>();
    /** 有动作在跑（后台线程 → 重载 → 重新取列表，全部算上） */
    private boolean busy;
    /** 在飞的后台步骤数（做动作、重载、取列表各算一步）：归零表示一轮动作全部回来。测试在别的线程上轮询它 */
    private final AtomicInteger pending = new AtomicInteger();
    /** 列表刷新之后要弹审批的插件（刚启用 / 刚装上，可能带着没批准的可执行能力） */
    private String approvalWanted;
    /** 详情正在取、或详情窗正开着（详情窗是模态的，关掉才返回） */
    private boolean detailShowing;
    /** WP16：配置表单正在取数据、或正开着（模态的，关掉才回调） */
    private boolean configShowing;

    /** 设置窗调用入口（建好并开始在后台线程上取首次列表） */
    static PluginPackagesPane build(PluginBridge bridge, Window owner) {
        return build(bridge, owner, REAL_DIALOGS);
    }

    /** dialogs：弹窗入口（单测传记录器）；其余同上 */
    static PluginPackagesPane build(PluginBridge bridge, Window owner, Dialogs dialogs) {
        final PluginPackagesPane pane = new PluginPackagesPane(bridge, owner, dialogs);
        pane.layout();
        pane.reloadRows();
        return pane;
    }

    /** 这一块的根节点 */
    VBox node() {
        return root;
    }

    /** 在飞的后台步骤数（0 = 空闲） */
    int inFlight() {
        return pending.get();
    }

    /** 最近一句结果（测试读它断言动作的回报） */
    String statusText() {
        return status.getText();
    }

    private PluginPackagesPane(PluginBridge bridge, Window owner, Dialogs dialogs) {
        this.bridge = bridge;
        this.owner = owner;
        this.dialogs = dialogs;
    }

    private void layout() {
        root.setPadding(PluginUi.padding());
        HBox toolbar = new HBox(8);
        Button install = toolbarButton("安装离线包(.zip)…");
        install.setOnAction(e -> {
            String archive = dialogs.chooseArchive(owner);
            if (archive != null) change("正在导入离线包…", () -> bridge.install(archive), null, true);
        });
        Button market = toolbarButton("管理市场源 / 从市场安装…");
        market.setOnAction(e -> {
            if (dialogs.markets(owner, bridge)) reload("市场源或已安装的插件有改动，已重载：" + RELOAD_NOTE);
        });
        Button reloadAll = toolbarButton("重载全部");
        reloadAll.setOnAction(e -> reload("已按当前落盘状态重载：" + RELOAD_NOTE));
        toolbar.getChildren().addAll(install, market, reloadAll);

        status.setWrapText(true);
        status.setMinHeight(20);   // 空文本时仍占一行高：显结果前后布局不位移
        status.getStyleClass().add("msg-thinking");

        Label hint = new Label("包插件装在 <程序目录>/.minion/plugins。启用一个带脚本工具 / Hook / MCP 的插件，"
                + "会先弹出它要执行什么，批准之后才会执行。");
        hint.setWrapText(true);
        hint.getStyleClass().add("settings-field-hint");

        root.getChildren().addAll(toolbar, status, hint, rowsBox);
    }

    // ==================== 动作 ====================

    /**
     * 一个会改状态的动作：后台线程上做 → 重载并对会话生效 → 回界面线程重新取列表、显示结果。
     *
     * @param focus           刚启用的插件：还有没批准的可执行能力就弹审批（没有 = null）
     * @param focusInstalled  focus 取「刚装上的那个」（.zip 导入时界面还不知道它叫什么）
     */
    private void change(final String busyText, final Callable<String> work, final String focus,
                        final boolean focusInstalled) {
        if (!begin(busyText)) return;
        pending.incrementAndGet();
        // 整段（做动作 → 问刚装上的是谁 → 重载）都在同一个后台线程上；重载的回调才回到界面线程
        PluginTasks.run(() -> {
            String result;
            try {
                result = work.call();
            } catch (Exception e) {
                result = "失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
            final String outcome = result == null ? "" : result;
            try {
                // 只有这次真装上了才去问“刚装上的是谁”。导入失败（包校验不过、超过大小上限…）时 lastInstalled()
                // 还是上一次装成功的那个，以前照样拿它去弹审批——导入一个坏包，弹出来的却是先前装好的那个插件的审批框
                // （2026-12-09 审计 P1 #18）
                final String target = focusInstalled
                        ? (outcome.startsWith("已安装") ? bridge.lastInstalled() : null) : focus;
                bridge.reload(() -> {
                    show(outcome);
                    approvalWanted = target;   // 等列表刷新完再弹审批（那时按钮都已恢复，批准之后的重载接得上）
                    reloadRows();
                    done();
                });
            } catch (RuntimeException e) {   // 重载这一步没接起来：也要把这一轮收尾，不能让界面一直灰着
                final String failure = "失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                Platform.runLater(() -> {
                    show(failure);
                    reloadRows();
                    done();
                });
            }
            return true;
        }, ignored -> { });
    }

    private void reload(final String message) {
        if (!begin("正在重载…")) return;
        pending.incrementAndGet();
        try {
            bridge.reload(() -> {
                show(message);
                reloadRows();
                done();
            });
        } catch (RuntimeException e) {
            show("失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            reloadRows();
            done();
        }
    }

    /**
     * 刚启用 / 刚装上的插件还有没批准的权限声明或可执行能力：弹审批（归设置窗所有的模态框）。
     * 批准之后再重载一次让它生效；重载后要是还有没批准的（批准没写进去），不接着弹，行上的提示会说明。
     */
    private void offerApproval(final String plugin) {
        if (bridge.pending(plugin) == 0) return;
        if (!dialogs.approve(owner, plugin, bridge.approvalText(plugin))) {
            show("没有批准 " + plugin + " 的可执行能力：批准之前不会执行或连接（行上的提示里可以再批）");
            return;
        }
        change("正在批准 " + plugin + "…", () -> bridge.approve(plugin), null, false);
    }

    // ==================== 刷新 ====================

    /** 列表在后台线程上取（健康检查要算整包摘要），回到界面线程重画 */
    private void reloadRows() {
        pending.incrementAndGet();
        PluginTasks.run(() -> bridge.rows(), rows -> {
            render(rows == null ? new ArrayList<PluginBridge.Row>() : rows);
            done();
        });
    }

    /**
     * 一个后台步骤回来了。一轮动作的后台部分全部回来时才解除置灰、再弹该弹的审批。
     * 置灰只在这里解除（2026-12-09 审计 P1 #18）：以前列表一画完就无条件解除，首屏列表比正在做的动作先回来时，
     * 动作还在跑按钮就全亮了，能接着点出第二个动作
     */
    private void done() {
        if (pending.decrementAndGet() > 0) return;
        final String target = approvalWanted;
        approvalWanted = null;
        // 紧接着的审批可能再起一轮：先把它记成在飞，步骤数才不会在两轮之间归零（归零 = 这一轮全部回来）
        if (target != null) pending.incrementAndGet();
        busy = false;
        setEnabled(true);
        if (target == null) return;
        try {
            offerApproval(target);
        } finally {
            pending.decrementAndGet();   // 起了新一轮的话，那一轮自己的步骤还记着，这里减不到零
        }
    }

    private void render(List<PluginBridge.Row> rows) {
        buttons.clear();
        locked.clear();
        switches.clear();
        rowsBox.getChildren().clear();
        if (rows.isEmpty()) {
            Label none = new Label("还没有安装扩展插件包。用上面的「安装离线包」导入 .zip，"
                    + "或登记一个内网市场源后从市场安装。");
            none.setWrapText(true);
            none.getStyleClass().add("settings-field-hint");
            rowsBox.getChildren().add(none);
        }
        for (PluginBridge.Row r : rows) rowsBox.getChildren().add(row(r));
        setEnabled(!busy);   // 新画出来的行跟着当前状态走：有动作在做就还是灰的
    }

    private VBox row(final PluginBridge.Row r) {
        final CheckBox enabled = new CheckBox("启用");
        enabled.setSelected(r.enabled);
        switches.add(enabled);
        enabled.setOnAction(e -> {
            if (busy) return;
            boolean on = enabled.isSelected();
            change((on ? "正在启用 " : "正在停用 ") + r.name + "…", () -> bridge.enable(r.name, on),
                    on ? r.name : null, false);
        });

        Label title = new Label(r.name + (r.version == null || r.version.isEmpty() ? "" : " " + r.version));
        Label source = new Label("来源：" + r.source);
        source.getStyleClass().add("settings-field-hint");
        HBox head = new HBox(8, enabled, title, source);
        if (r.healthy) {
            Label healthy = new Label("健康");
            healthy.getStyleClass().add("settings-field-hint");
            head.getChildren().add(healthy);
        }
        head.setPadding(new Insets(4, 0, 4, 0));
        List<javafx.scene.Node> parts = new ArrayList<javafx.scene.Node>();
        parts.add(head);
        if (!r.healthy) {
            Label health = new Label("健康检查：" + r.health);
            health.setWrapText(true);
            health.getStyleClass().add("msg-error");
            parts.add(health);
        }
        Label contributions = new Label("贡献：" + (r.contributions == null || r.contributions.isEmpty() ? "—"
                : r.contributions) + "    权限声明：" + (r.permissions == null || r.permissions.isEmpty()
                ? "（没有声明）" : r.permissions));
        contributions.setWrapText(true);
        contributions.getStyleClass().add("settings-field-hint");
        parts.add(contributions);

        HBox tail = new HBox(8);
        if (r.pending > 0) {
            Button approve = button(r.pending + " 项未获批准，批准之前不会执行…");
            approve.getStyleClass().add("msg-warning");
            approve.setOnAction(e -> {
                if (!busy) offerApproval(r.name);
            });
            tail.getChildren().add(approve);
        }
        // WP16：声明了用户配置的插件才有「配置…」。保存了改动就重载（配置不齐的插件这才会装载上）
        if (r.userConfig) {
            Button config = button("配置…");
            config.setOnAction(e -> {
                if (busy || configShowing) return;
                configShowing = true;
                dialogs.config(owner, r.name, bridge, changed -> {
                    configShowing = false;
                    if (changed) reload("已保存 " + r.name + " 的用户配置，已按新配置重载：" + RELOAD_NOTE);
                });
            });
            tail.getChildren().add(config);
        }
        Button detail = button("查看权限与详情");
        detail.setOnAction(e -> {
            // 防重入（2026-12-09 审计 P1 #18）：详情还在取、或详情窗开着的时候再点不接——以前连点几下就排出几个详情窗
            if (busy || detailShowing) return;
            detailShowing = true;
            PluginTasks.message(() -> bridge.detail(r.name), text -> {
                try { dialogs.detail(owner, r.name, text); }
                finally { detailShowing = false; }
            });
        });
        Button rollback = button("回退上一版本");
        if (!r.canRollback) {
            locked.add(rollback);   // 没有更早的版本：动作跑完恢复按钮时它也不亮
            rollback.setTooltip(new Tooltip("缓存里没有比当前版本更早的版本"));
        }
        rollback.setOnAction(e -> {
            if (!busy) change("正在回退 " + r.name + "…", () -> bridge.rollback(r.name), null, false);
        });
        Button uninstall = button("卸载");
        uninstall.setOnAction(e -> {
            if (busy) return;
            if (dialogs.confirm(owner, "卸载插件",
                    "卸载 " + r.name + " " + r.version + "？\n它的技能、命令、Hook、MCP、脚本工具随即从所有会话消失；"
                            + "缓存目录、用户配置（含已保存的密钥）和数据目录都保留，重装可以恢复。别的已安装插件要是依赖它，会因依赖缺失不再装载。"
                            + "\n要把这个插件的配置和密钥一并清掉，卸载后执行 /plugin config purge " + r.name
                            + "；数据目录用 /plugin data purge " + r.name + "。"))
                change("正在卸载 " + r.name + "…", () -> bridge.uninstall(r.name), null, false);
        });
        tail.getChildren().addAll(detail, rollback, uninstall);
        parts.add(tail);

        VBox line = new VBox(4);
        line.getChildren().addAll(parts);
        line.setUserData(r.name);
        return line;
    }

    /** 开始一个动作；已经有动作在跑就不接新的（返回 false） */
    private boolean begin(String busyText) {
        if (busy) return false;
        busy = true;
        setEnabled(false);
        show(busyText);
        return true;
    }

    private void setEnabled(boolean on) {
        for (Button button : toolbarButtons) button.setDisable(!on);
        for (Button button : buttons) button.setDisable(!on || locked.contains(button));
        for (CheckBox box : switches) box.setDisable(!on);
    }

    private Button toolbarButton(String text) {
        Button b = button(text);
        toolbarButtons.add(b);
        return b;
    }

    private Button button(String text) {
        Button b = new Button(text);
        b.getStyleClass().add("btn-ghost");
        buttons.add(b);
        return b;
    }

    /**
     * 结果一句话。颜色是粗略判断：带「失败」、或以「未 / 无 / 目录不存在 / 在线源 / 非法 / 用法」开头的按失败显示，
     * 其余按普通说明显示（只影响颜色）。
     */
    private void show(String message) {
        boolean failed = message.contains("失败");
        for (String prefix : new String[]{"未", "无", "目录不存在", "在线源", "非法", "用法"})
            if (message.startsWith(prefix)) failed = true;
        status.setText(message);
        status.getStyleClass().removeAll("msg-error", "msg-thinking");
        status.getStyleClass().add(failed ? "msg-error" : "msg-thinking");
    }
}
