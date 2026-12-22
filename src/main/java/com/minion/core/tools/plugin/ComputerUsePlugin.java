package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.computeruse.DesktopOverlay;
import com.minion.core.tools.computeruse.ComputerUseConfig;
import com.minion.core.tools.computeruse.KeyboardTool;
import com.minion.core.tools.computeruse.MouseTool;
import com.minion.core.tools.computeruse.ScreenTool;
import com.minion.core.tools.computeruse.WindowTool;

import java.util.Arrays;
import java.util.List;

/** 计算机使用插件：Screen（截图/窗口清单）+ Mouse + Keyboard（Unicode 优先）+ Window（激活/关闭）。
 *  面向无调试端口的原生桌面软件（政务微信/关信等）；Chromium 系（Chrome/奇安信浏览器）优先用内置
 *  浏览器 CDP 工具。截图自动附入模型视觉上下文；键盘绑定前台目标，非 ASCII 优先走 Win32 Unicode；ComputerControl 提供接管、恢复和同窗口限量授权。 */
public final class ComputerUsePlugin implements ToolPlugin {
    private final ComputerUseConfig config;
    private final Runnable saver;
    private final java.util.function.Supplier<DesktopOverlay> overlayFactory;
    private volatile DesktopOverlay sharedOverlay;
    /** 门控动态代理：关闭时 show 直接 no-op；开启时懒创建底层 Win32BorderOverlay，运行时开关即时生效 */
    private final DesktopOverlay overlayFacade = new DesktopOverlay() {
        @Override public void show(long hwnd, java.awt.Rectangle bounds, boolean background) {
            if (!overlayAllowed()) return;
            try { underlyingOverlay().show(hwnd, bounds, background); }
            catch (Throwable ignored) { }
        }
        @Override public void hide() { hideSharedOverlay(); }
        @Override public boolean visible() {
            DesktopOverlay current = sharedOverlay;
            return overlayAllowed() && current != null && current.visible();
        }
        @Override public boolean background() {
            DesktopOverlay current = sharedOverlay;
            return overlayAllowed() && current != null && current.background();
        }
        @Override public boolean captureExcluded() {
            DesktopOverlay current = sharedOverlay;
            if (!overlayAllowed() || current == null) return true;
            return current.captureExcluded();
        }
        @Override public java.io.Closeable suspendForCapture() {
            if (!overlayAllowed()) return NOOP_CLOSE;
            DesktopOverlay current = sharedOverlay;
            return current == null ? NOOP_CLOSE : current.suspendForCapture();
        }
    };

    public ComputerUsePlugin(ComputerUseConfig config, Runnable saver) {
        this(config, saver, DesktopOverlay::create);
    }

    public ComputerUsePlugin(ComputerUseConfig config, Runnable saver, java.util.function.Supplier<DesktopOverlay> overlayFactory) {
        this.config = config;
        this.saver = saver;
        this.overlayFactory = overlayFactory == null ? DesktopOverlay::create : overlayFactory;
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
        if (!on) hideSharedOverlay();
        saver.run();
    }

    @Override public void onConfigChanged() {
        if (!overlayAllowed()) hideSharedOverlay();
    }

    private boolean overlayAllowed() {
        ComputerUseConfig current = config;
        return current != null && current.enabled && current.borderOverlayEnabled;
    }

    private DesktopOverlay underlyingOverlay() {
        DesktopOverlay current = sharedOverlay;
        if (current != null) return current;
        synchronized (this) {
            current = sharedOverlay;
            if (current == null) {
                DesktopOverlay created = DesktopOverlay.NOOP;
                try {
                    created = overlayFactory.get();
                    if (created == null) created = DesktopOverlay.NOOP;
                } catch (Throwable unavailable) {
                    created = DesktopOverlay.NOOP;
                }
                sharedOverlay = created;
                current = created;
            }
            return current;
        }
    }

    /** 共享单实例边框代理（所有会话共用同一份，避免多会话叠框）；受 config.enabled && borderOverlayEnabled 门控。 */
    public DesktopOverlay overlay() {
        return overlayFacade;
    }

    /** 插件停用 / 应用关闭时幂等隐藏并释放边框。 */
    public void shutdown() { hideSharedOverlay(); }

    private void hideSharedOverlay() {
        DesktopOverlay current = sharedOverlay;
        if (current == null || current == DesktopOverlay.NOOP) return;
        try { current.hide(); } catch (Throwable ignored) { }
    }

    @Override public List<Tool> createTools(com.minion.core.tools.plugin.ToolContext ctx) {
        // C5：全部 computeruse 工具经审计包装（分类元数据原样委托，门禁行为不变）
        // 三批 C1（路线图 T20）：Screen 的 ocr 动作沿用设置里的 ocr.path / ocr.language；临时 PNG 放会话临时目录、用完即删
        boolean configured = ctx.config != null;
        com.minion.core.tools.computeruse.ComputerUseSession session =
                new com.minion.core.tools.computeruse.ComputerUseSession();
        session.setOverlay(overlay());
        ScreenTool screen = new ScreenTool(config,
                configured ? ctx.config.ocrPath() : null, configured ? ctx.config.ocrLanguage() : null,
                ctx.tmpDir == null ? null : java.nio.file.Paths.get(ctx.tmpDir), session);
        java.util.Map<String, Tool> steps = new java.util.LinkedHashMap<String, Tool>();
        Tool auditedScreen = new com.minion.core.tools.computeruse.ComputerUseAuditor(screen, config, session);
        Tool mouse = new com.minion.core.tools.computeruse.ComputerUseAuditor(new MouseTool(config, session), config, session);
        Tool keyboard = new com.minion.core.tools.computeruse.ComputerUseAuditor(
                new KeyboardTool(new com.minion.core.tools.computeruse.AwtClipboard(), config.clipboardRestoreDelayMsSafe(), session), config, session);
        WindowTool rawWindow = new WindowTool(session, new com.minion.core.tools.computeruse.UiaBridge());
        rawWindow.setClosedLoopConfig(config);
        rawWindow.setIntegrityBlockUnknown(true);
        Tool window = new com.minion.core.tools.computeruse.ComputerUseAuditor(rawWindow, config, session);
        steps.put("Screen", auditedScreen); steps.put("Mouse", mouse); steps.put("Keyboard", keyboard); steps.put("Window", window);
        com.minion.core.tools.computeruse.ComputerBatch batch = new com.minion.core.tools.computeruse.ComputerBatch(steps, session);
        batch.setClosedLoopConfig(config);
        return Arrays.<Tool>asList(auditedScreen, mouse, keyboard,
                new com.minion.core.tools.computeruse.ComputerUseAuditor(new com.minion.core.tools.computeruse.ClipboardTool(), config, session),
                window, new com.minion.core.tools.computeruse.ComputerControl(session, ctx.confirmGate),
                batch,
                new com.minion.core.tools.computeruse.ComputerUseAuditor(
                        new com.minion.core.tools.computeruse.LaunchAppTool(config, session), config, session));
    }
}
