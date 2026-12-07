package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.computeruse.ComputerUseConfig;
import com.minion.core.tools.computeruse.KeyboardTool;
import com.minion.core.tools.computeruse.MouseTool;
import com.minion.core.tools.computeruse.ScreenTool;
import com.minion.core.tools.computeruse.WindowTool;

import java.util.Arrays;
import java.util.List;

/** 计算机使用插件：Screen（截图/窗口清单）+ Mouse + Keyboard（中文走剪贴板）+ Window（激活/关闭）。
 *  面向无调试端口的原生桌面软件（政务微信/关信等）；Chromium 系（Chrome/奇安信浏览器）优先用内置
 *  浏览器 CDP 工具。截图自动附入模型视觉上下文；点击/键盘输入/关窗走高危确认。 */
public final class ComputerUsePlugin implements ToolPlugin {
    private final ComputerUseConfig config;
    private final Runnable saver;

    public ComputerUsePlugin(ComputerUseConfig config, Runnable saver) {
        this.config = config;
        this.saver = saver;
    }

    @Override public String id() { return "computerUse"; }

    @Override public String displayName() { return "计算机使用（屏幕/鼠标/键盘/窗口）"; }

    @Override public String statusText() {
        return config.maxScreenshotEdgeSafe() + "px 截图；点击/输入需确认";
    }

    @Override public boolean canEnable() { return true; }   // 无前置配置，随时可启用

    @Override public boolean enabled() { return config.enabled; }

    @Override public void setEnabled(boolean on) {
        config.enabled = on;
        saver.run();
    }

    @Override public void onConfigChanged() { /* 配置仅影响执行参数，无需重建实例 */ }

    @Override public List<Tool> createTools(com.minion.core.tools.plugin.ToolContext ctx) {
        // C5：全部 computeruse 工具经审计包装（分类元数据原样委托，门禁行为不变）
        // 三批 C1（路线图 T20）：Screen 的 ocr 动作沿用设置里的 ocr.path / ocr.language；临时 PNG 放会话临时目录、用完即删
        boolean configured = ctx.config != null;
        com.minion.core.tools.computeruse.ComputerUseSession session =
                new com.minion.core.tools.computeruse.ComputerUseSession();
        ScreenTool screen = new ScreenTool(config,
                configured ? ctx.config.ocrPath() : null, configured ? ctx.config.ocrLanguage() : null,
                ctx.tmpDir == null ? null : java.nio.file.Paths.get(ctx.tmpDir), session);
        return Arrays.<Tool>asList(
                new com.minion.core.tools.computeruse.ComputerUseAuditor(screen, config, session),
                new com.minion.core.tools.computeruse.ComputerUseAuditor(new MouseTool(config, session), config, session),
                new com.minion.core.tools.computeruse.ComputerUseAuditor(
                        new KeyboardTool(new com.minion.core.tools.computeruse.AwtClipboard(), config.clipboardRestoreDelayMsSafe()), config, session),
                new com.minion.core.tools.computeruse.ComputerUseAuditor(new com.minion.core.tools.computeruse.ClipboardTool(), config, session),
                // W12：Window 的 ui_tree 与共享的 ComputerUseSession 绑在一起——它产出的 observationId 供 click_control 等核对前台窗口
                new com.minion.core.tools.computeruse.ComputerUseAuditor(
                        new WindowTool(session, new com.minion.core.tools.computeruse.UiaBridge()), config, session));
    }
}
