package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.browser.BrowserDebugTool;
import com.minion.core.tools.browser.BrowserEvalTool;
import com.minion.core.tools.browser.BrowserScreenshotTool;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.BrowserTool;

import java.util.ArrayList;
import java.util.List;

/**
 * 浏览器插件：4 个 CDP 工具（Browser / BrowserEval / BrowserScreenshot / BrowserDebug）。
 * 配置对象与 ToolStore 里的是同一实例，GUI 改完调 onConfigChanged() 即重建 Chrome。
 */
public class BrowserPlugin implements ToolPlugin {

    private final BrowserConfig config;
    private final BrowserManager manager;
    /** 落盘回调（ToolPluginManager 注入 store::save）；测试可传 null */
    private final Runnable saver;

    public BrowserPlugin(BrowserConfig config, BrowserManager manager, Runnable saver) {
        this.config = config == null ? new BrowserConfig() : config;
        this.manager = manager;
        this.saver = saver;
    }

    @Override public String id() { return "browser"; }

    @Override public String displayName() { return "浏览器操作"; }

    @Override
    public String statusText() {
        String path = config.path == null ? "" : config.path.trim();
        // 工具页只露端口号即可（文件名/有头无头这些细节进「配置」弹窗看）；连上之后带上 Chrome 自己报的版本
        if (path.isEmpty() && !config.attach) return "未配置";
        String reported = manager == null ? null : manager.reportedVersion();
        return "端口 " + config.port + (reported == null ? "" : "（Chrome " + reported + "）")
                + (config.attach ? "（附着已有 Chrome）" : "");
    }

    @Override public boolean enabled() { return config.enabled; }

    /** 未配置浏览器路径、也不是附着模式时不允许启用（勾选框置灰；避免模型拿到工具却打不开 Chrome） */
    @Override
    public boolean canEnable() {
        String path = config.path == null ? "" : config.path.trim();
        return !path.isEmpty() || config.attach;
    }

    @Override
    public void setEnabled(boolean on) {
        config.enabled = on;
        save();
    }

    @Override
    public List<Tool> createTools(ToolContext ctx) {
        // 一个 minion 会话的 5 个浏览器工具共用一个页签绑定：多个 Agent 并行时各用各的页签
        BrowserTabHandle handle = new BrowserTabHandle();
        com.minion.core.tools.confirm.ConfirmGate gate = ctx == null ? null : ctx.confirmGate;
        // 审计（内网浏览器方案 BR8）：<程序目录>/.minion/browser/audit.jsonl。记不记由 browser.auditEnabled 在每次记的时候现看，这里只挂上
        if (manager != null)
            manager.bindAudit(new com.minion.core.tools.browser.BrowserAudit(
                    com.minion.core.config.Config.jarDir().resolve(".minion").resolve("browser").resolve("audit.jsonl")));
        List<Tool> list = new ArrayList<Tool>();
        list.add(new BrowserTool(manager, handle, gate));
        list.add(new BrowserEvalTool(manager, handle, gate));
        list.add(new BrowserScreenshotTool(manager,
                ctx == null ? null : ctx.workspace,
                ctx == null ? null : ctx.skillsDir,
                ctx == null ? null : ctx.tmpDir,
                ctx == null ? null : ctx.confirmGate,
                handle));
        list.add(new BrowserDebugTool(manager, handle, gate));
        // 确认门按会话给（危险点击要用户点头；内网浏览器方案 BR8）：不能挂在各会话共用的 BrowserSession / BrowserManager 上
        list.add(new com.minion.core.tools.browser.BrowserActionTool(manager,ctx==null?null:ctx.workspace,handle,gate));
        return list;
    }

    /** 配置变更：关掉旧 Chrome 并按新配置重建（已打开的页面会丢失） */
    @Override
    public void onConfigChanged() {
        if (manager != null) manager.reconfigure(config);
    }

    public BrowserConfig config() { return config; }

    public BrowserManager manager() { return manager; }

    private void save() {
        if (saver != null) saver.run();
    }
}
