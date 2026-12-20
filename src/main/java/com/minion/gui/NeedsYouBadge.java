package com.minion.gui;

import javafx.application.Platform;
import javafx.geometry.Side;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Tooltip;

/**
 * 顶栏「等你处理（Needs You）」数字角标（M4-B）：0 项隐藏；有等待时显示数量，
 * 确认 / 提问用红色（needs-you-red），浏览器 / 桌面接管用琥珀色（needs-you-amber）。
 * 点击单项直接跳转；多项弹出按会话 / 类型列出的菜单，选中后回调 opener。Tooltip 只用
 * {@link NeedsYouModel} 清洗后的标题与类型，绝不显示确认正文 / 暂停原因 / resumeToken。
 */
public final class NeedsYouBadge extends Button {
    private final java.util.function.Consumer<NeedsYouModel.Item> opener;
    private final Tooltip tip = new Tooltip();
    private NeedsYouModel.Snapshot snapshot = NeedsYouModel.Snapshot.empty();

    public NeedsYouBadge(java.util.function.Consumer<NeedsYouModel.Item> opener) {
        this.opener = opener;
        getStyleClass().addAll("workspace-top-action", "needs-you-badge");
        setFocusTraversable(false);
        setTooltip(tip);
        setVisible(false);
        setManaged(false);
        setOnAction(e -> activate());
    }

    /** 在 FX 线程应用新快照（非 FX 线程自动转投）；0 项隐藏并清空文案 */
    public void apply(final NeedsYouModel.Snapshot next) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> apply(next));
            return;
        }
        snapshot = next == null ? NeedsYouModel.Snapshot.empty() : next;
        boolean show = !snapshot.isEmpty();
        setVisible(show);
        setManaged(show);
        getStyleClass().removeAll("needs-you-red", "needs-you-amber");
        if (!show) {
            setText("");
            tip.setText("等你处理");
            setAccessibleText("没有等待处理的会话");
            return;
        }
        setText(String.valueOf(snapshot.total));
        getStyleClass().add(snapshot.urgent ? "needs-you-red" : "needs-you-amber");
        tip.setText(tooltipText(snapshot));
        setAccessibleText("等你处理 " + snapshot.total + " 项，涉及 " + snapshot.sessionCount + " 个会话");
    }

    public NeedsYouModel.Snapshot snapshot() { return snapshot; }

    /** 点击入口：单项直接打开；多项弹菜单（无场景时退化为打开第一项，供无窗口测试） */
    public void activate() {
        if (snapshot == null || snapshot.items.isEmpty()) return;
        if (snapshot.items.size() == 1) {
            if (opener != null) opener.accept(snapshot.items.get(0));
            return;
        }
        final ContextMenu menu = new ContextMenu();
        for (final NeedsYouModel.Item item : snapshot.items) {
            MenuItem entry = new MenuItem(item.line());
            entry.setOnAction(e -> { if (opener != null) opener.accept(item); });
            menu.getItems().add(entry);
        }
        if (getScene() != null && getScene().getWindow() != null) menu.show(this, Side.BOTTOM, 0, 0);
        else if (opener != null) opener.accept(snapshot.items.get(0));
    }

    static String tooltipText(NeedsYouModel.Snapshot snapshot) {
        if (snapshot == null || snapshot.isEmpty()) return "等你处理";
        StringBuilder out = new StringBuilder("等你处理：")
                .append(snapshot.sessionCount).append(" 个会话 / ").append(snapshot.total).append(" 项");
        int shown = 0;
        for (NeedsYouModel.Item item : snapshot.items) {
            if (shown++ >= 10) {
                out.append("\n… 还有 ").append(snapshot.items.size() - 10).append(" 项");
                break;
            }
            out.append('\n').append(item.line());
        }
        return out.toString();
    }
}
