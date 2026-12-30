package com.minion.core.tools.plugin;

import com.minion.core.tools.Tool;
import com.minion.core.tools.browser.BrowserDebugTool;
import com.minion.core.tools.browser.BrowserEvalTool;
import com.minion.core.tools.browser.BrowserScreenshotTool;
import com.minion.core.tools.browser.BrowserTabHandle;
import com.minion.core.tools.browser.BrowserTool;
import com.minion.core.tools.browser.ChromeLauncher;

import java.util.ArrayList;
import java.util.List;

/**
 * 浏览器插件：默认 Browser / BrowserScreenshot / BrowserDebug / BrowserAction + BrowserBatch；evalEnabled 时才加 BrowserEval。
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

    /** 刚才点「启用」自动探测没探到 Chrome（内网浏览器方案 BR11）：状态文案里说一声，直到路径被填上 / 又探到 */
    private volatile boolean detectionFailed;

    @Override
    public String statusText() {
        String path = config.path == null ? "" : config.path.trim();
        // 工具页只露端口号即可（文件名/有头无头这些细节进「配置」弹窗看）；连上之后带上 Chrome 自己报的版本
        if (path.isEmpty() && !config.attach) return detectionFailed ? NOT_FOUND : "默认启用；首次使用自动探测 Chrome";
        detectionFailed = false;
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

    /** 路径空着、点「启用」又没探到 Chrome 时，工具页那一行显示的话 */
    static final String NOT_FOUND = "没探测到 Chrome，请点「配置」选择浏览器";

    /**
     * 路径空着、也不是附着模式时，点「启用」先自动探测本机的 Chrome（内网浏览器方案 BR11）：探到就把路径填进配置（还没保存、还没启用，
     * 由界面接着启用——启用会落盘）。{@code detector} 是探测函数（界面放后台线程调；测试换成固定的结果），null 用真的 {@link ChromeLauncher#detect()}。
     * 返回探测结果。已经有路径、或者是附着模式：什么都不做，返回「什么都没探到」的那个（{@link ChromeLauncher.Detection#NONE}）。
     */
    public ChromeLauncher.Detection fillPathByDetection(java.util.function.Supplier<ChromeLauncher.Detection> detector) {
        if (canEnable()) return ChromeLauncher.Detection.NONE;
        ChromeLauncher.Detection found;
        try {
            found = detector == null ? ChromeLauncher.detect() : detector.get();
        } catch (RuntimeException detectionBlewUp) {
            found = null;   // 探测自己出了错（注册表读不了之类）：按没探到处理
        }
        if (found == null || !found.found()) {
            detectionFailed = true;
            return ChromeLauncher.Detection.NONE;
        }
        config.path = found.path;
        detectionFailed = false;
        return found;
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
        // 按会话 id 记下这份句柄（内网浏览器方案 BR13）：右侧「浏览器」面板据此知道「当前会话绑的是哪个页签」；
        // 每次建工具注册表都换一个新的句柄，所以后建的覆盖先建的（会话重装工具之后面板跟新的走）
        if (manager != null) manager.bindTabHandle(ctx == null ? null : ctx.sessionId, handle);
        // 2.4.46 委托批：内置 browser 子 Agent 继承父页面租约。句柄仍按子会话号登记在上面（面板、回执按「父会话号-agent-子任务号」认出它属于这个家族），
        // 所以这几行必须放在 bindTabHandle 之后：归属改成父会话，实际下命令的记成子会话；父会话此刻有租约页就先绑上
        // （只读内存里的租约表，查不到再用建立委托时记下的那一页，都查不到就保持未绑定、走后面正常的认领；不启动 Chrome）
        com.minion.core.tools.browser.BrowserDelegation del = ctx == null ? null : ctx.getBrowserDelegation();
        if (del != null) {
            handle.own(del.leaseOwnerKey);
            handle.actor(del.actorKey);
            if (!handle.bound()) {
                String pt = manager == null ? null : manager.leasedMirrorTargetId(del.leaseOwnerKey);
                if (pt == null || pt.trim().isEmpty()) pt = del.initialTargetId;   // 实时租约页优先，没有再用建立委托时记下的那一页
                if (pt != null && !pt.trim().isEmpty()) handle.bind(pt.trim());    // 都没有：保持未绑定，走后面正常的认领
            }
        }
        // 确认门：委托子的这几个浏览器工具用它自己的派生门（带回父会话的允许与拒绝，不带放行态）；没有委托就是原来那个门
        final com.minion.core.tools.confirm.ConfirmGate browserGate =
                (ctx != null && ctx.getDelegatedBrowserGate() != null) ? ctx.getDelegatedBrowserGate() : gate;
        // 审计（内网浏览器方案 BR8）：<程序目录>/.minion/browser/audit.jsonl。记不记由 browser.auditEnabled 在每次记的时候现看，这里只挂上
        if (manager != null)
            manager.bindAudit(new com.minion.core.tools.browser.BrowserAudit(
                    com.minion.core.config.Config.jarDir().resolve(".minion").resolve("browser").resolve("audit.jsonl")));
        List<Tool> list = new ArrayList<Tool>();
        BrowserTool browser = new BrowserTool(manager, handle, browserGate);
        BrowserScreenshotTool screenshot = new BrowserScreenshotTool(manager,
                ctx == null ? null : ctx.workspace,
                ctx == null ? null : ctx.skillsDir,
                ctx == null ? null : ctx.tmpDir,
                browserGate,
                handle);
        BrowserDebugTool debug = new BrowserDebugTool(manager, handle, browserGate);
        list.add(browser);
        if (config.evalEnabled) list.add(new BrowserEvalTool(manager, handle, browserGate));
        list.add(screenshot);
        list.add(debug);
        // 确认门按会话给（危险点击要用户点头；内网浏览器方案 BR8）：不能挂在各会话共用的 BrowserSession / BrowserManager 上
        com.minion.core.tools.browser.BrowserActionTool action =
                new com.minion.core.tools.browser.BrowserActionTool(manager, ctx == null ? null : ctx.workspace, handle, browserGate);
        // 可复用流程（内网浏览器方案 BR16）：流程里的每一步调的就是本会话这几个工具（同一个页签句柄、同一个确认门），不另造一份
        action.bindFlowTools(browser, screenshot, debug);
        list.add(action);
        // 批量作业（内网浏览器方案 BR17）：入口工具；上限取 browser.batchMaxRows / batchRowTimeoutMs / batchRetries。
        // 流程里的步骤用的就是本会话上面那一个 BrowserAction（同一个页签句柄、同一个确认门）
        com.minion.core.tools.browser.BrowserBatchTool.Limits limits = new com.minion.core.tools.browser.BrowserBatchTool.Limits();
        limits.maxRows = config.batchMaxRows;
        limits.rowTimeoutMs = config.batchRowTimeoutMs;
        limits.retries = config.batchRetries;
        list.add(new com.minion.core.tools.browser.BrowserBatchTool(manager, action, ctx == null ? null : ctx.workspace, browserGate, limits));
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
