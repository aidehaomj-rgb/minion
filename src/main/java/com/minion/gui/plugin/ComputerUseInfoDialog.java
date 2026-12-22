package com.minion.gui.plugin;

import com.minion.core.tools.computeruse.ComputerUseConfig;
import com.minion.gui.theme.Theme;
import javafx.scene.Node;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

/**
 * 计算机使用插件的配置说明（只读，2026-12-07 W4）。这一行没有可编辑的表单：参数都在 tools.json 的
 * computerUse 段里，工具启动时读一次，改完要重启才生效。以前点这一行的「配置」弹出的是浏览器配置框。
 */
final class ComputerUseInfoDialog {

    static final String TITLE = "计算机使用 配置说明";

    private ComputerUseInfoDialog() { }

    static void show(Window owner, ComputerUseConfig config) {
        Dialog<ButtonType> d = new Dialog<ButtonType>();
        if (owner != null) d.initOwner(owner);
        d.setTitle(TITLE);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK);
        Theme.style(d);
        d.getDialogPane().setContent(content(config));
        d.getDialogPane().setPrefWidth(580);
        d.showAndWait();
    }

    /** 只读内容（不建窗口）：当前生效的参数、怎么改、安全边界 */
    static Node content(ComputerUseConfig config) {
        final ComputerUseConfig c = config == null ? new ComputerUseConfig() : config;
        Label note = new Label("这里只读。要调整参数，编辑 tools.json 里 computerUse 段的同名键，保存后重启生效。");
        note.getStyleClass().add("msg-thinking");
        note.setWrapText(true);
        int actionCap = c.maxActionsPerSessionSafe();
        Label safety = new Label("截图默认只读（activate=true 例外）；普通点击和输入默认逐项确认，也可授予同窗口或同应用限时限次的连续操作。"
                + "物理 Esc 停止全部活动执行并撤销窗口授权；回车、关窗、剪贴板和目标变化不会随窗口授权自动放行。多显示器和显示缩放（DPI）下的坐标一致性"
                + "还没有在 Win7 实机上验证过：缩放不是 100% 时，先确认截图和点击位置对得上再用。");
        safety.setWrapText(true);
        VBox rows = new VBox(10);
        rows.setPadding(PluginUi.padding());
        Label defaultsNote = new Label(defaultsSummaryText(c));
        defaultsNote.setWrapText(true);
        rows.getChildren().addAll(note, defaultsNote,
                row("截图长边上限:", c.maxScreenshotEdgeSafe() + " px（合法范围 400–4000，越界按 1280）"),
                row("点击间隔:", c.clickDelayMsSafe() + " ms（鼠标移到位到按下，给界面留反应时间）"),
                row("剪贴板恢复延迟:", c.clipboardRestoreDelayMsSafe() + " ms（粘贴完把原剪贴板内容写回去）"),
                row("单会话动作上限:", actionCap == 0 ? "不限" : actionCap + " 次（屏幕/鼠标/键盘/窗口工具共用）"),
                row("多显示器:", c.multiMonitorEnabled ? "开启（截图与鼠标按整个虚拟屏幕范围）" : "关闭（只用主屏）"),
                row("操控边框提示:", c.borderOverlayEnabled
                        ? "开启（前台琥珀橙 / 后台青蓝细边 + 顶部居中标签，按 Esc 急停；Headless / 非 Windows 自动降级）"
                        : "关闭（不显示桌面操控边框）"),
                row("应用名单:", "approvedApps=" + (c.approvedApps == null ? 0 : c.approvedApps.size())
                        + " 项，deniedApps=" + (c.deniedApps == null ? 0 : c.deniedApps.size()) + " 项；空名单不限制"),
                safety);
        return rows;
    }

    /** 出厂默认与当前生效值说明（纯静态文案，不建 JavaFX 控件，可在无 toolkit 的单测中调用） */
    static String defaultsSummaryText(ComputerUseConfig config) {
        ComputerUseConfig d = new ComputerUseConfig();
        ComputerUseConfig c = config == null ? d : config;
        return "当前出厂默认：桌面关闭（enabled=" + d.enabled + "）、边框提示子开关开（borderOverlayEnabled=" + d.borderOverlayEnabled
                + "，仅桌面启用且环境匹配时生效）、多屏关（multiMonitorEnabled=" + d.multiMonitorEnabled + "）、动作后读回 "
                + d.postActionReadback + "、闭环诊断 " + d.closedLoopDiagnostics + "；浏览器默认启用。当前生效：桌面"
                + (c.enabled ? "启用" : "关闭") + "、边框提示子开关" + (c.borderOverlayEnabled ? "开" : "关") + "、多屏"
                + (c.multiMonitorEnabled ? "开" : "关") + "、动作后读回" + (c.postActionReadback ? "开" : "关") + "、闭环诊断"
                + (c.closedLoopDiagnostics ? "开" : "关") + "。显式保存的设置优先。";
    }

    private static Region row(String label, String value) {
        Label valueLabel = new Label(value);
        valueLabel.setWrapText(true);
        return PluginUi.row(label, valueLabel);
    }
}
