package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;

/** 浏览器导航:open/back/refresh/status(首次调用启动 Chrome) */
public class BrowserTool implements Tool {

    private final BrowserManager browser;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;
    private final ConfirmGate confirmGate;
    /**
     * 这次动作真正落在哪个页签、动作做完时那个页签的真实地址：在调用里面取（BrowserSession 把页签还原之前），审计用。
     * 按线程记：同一个工具在同一个对话里也可能被并行调
     */
    private final ThreadLocal<String[]> actionTarget = new ThreadLocal<String[]>();

    public BrowserTool(BrowserManager browser) { this(browser, null); }

    public BrowserTool(BrowserManager browser, BrowserTabHandle handle) { this(browser, handle, null); }

    /** 带上本会话的确认门：审计里记会话 id 用（内网浏览器方案 BR8） */
    public BrowserTool(BrowserManager browser, BrowserTabHandle handle, ConfirmGate confirmGate) {
        this.browser = browser; this.handle = handle; this.confirmGate = confirmGate;
    }

    @Override
    public String name() { return "Browser"; }

    @Override
    public String description() { return "浏览器导航:open(url) 打开页面 / back 后退 / refresh 刷新 / status 当前页面状态(首次调用自动启动 Chrome；始终作用在本会话绑定的页签上；页面停在 JS 弹窗上时导航不执行，返回 status=waiting_user 和弹窗内容，先用 BrowserAction dialog_accept / dialog_dismiss 处理；配了 browser.allowedOrigins / deniedOrigins 时去不了的地址直接拒绝，status 里说明原因)"; }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("浏览器导航",
                new String[]{"action", "url"}, new String[]{"action"});
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (!args.has("action")) return ToolResult.error("缺少 action 参数");
        BrowserSession session = browser.session();
        if (session == null) return ToolResult.error(BrowserManager.NOT_READY);
        String action = BrowserReliability.text(args, "action");
        ToolResult out;
        actionTarget.remove();
        try {
            try {
                // 运行面板上看得到这一步（内网浏览器方案 BR14）：进来记一步、出去结束它
                out = BrowserTabHandle.around(handle, BrowserTabHandle.safeLabel(action), () -> run(session, action, args));
            } catch (RuntimeException e) { throw e; }
            catch (Exception e) { out = ToolResult.error(e.toString()); }   // run 不抛受检异常，到不了这里
            // 审计（内网浏览器方案 BR8）：一次调用一行摘要。browser.auditActualTargetUrl=true（默认）记动作页的真实地址——
            // 在调用里面取的，不是调用结束后共用的 current 页；false 回 2.4.40 的旧口径（open 记要去的地址，其余记当前页面的）
            BrowserAudit.note(browser, confirmGate, auditedUrl(session, action, args), name(), args, out.ok);
            return out;
        } finally {
            actionTarget.remove();   // 无论审计、异常逃逸怎么走完都清掉，池化线程不会把上次 URL 留给下一次
        }
    }

    /** 这个工具的句柄当前绑定的页签（没绑是空串）：执行守卫算页签条带用 */
    public String boundTargetId() { return handle == null || !handle.bound() ? "" : handle.targetId(); }

    private static String stringArg(JsonObject args, String key) {
        return args.has(key) && args.get(key).isJsonPrimitive() ? args.get(key).getAsString() : "";
    }

    /** 审计里记哪个地址 */
    private String auditedUrl(BrowserSession session, String action, JsonObject args) {
        boolean open = "open".equals(action);
        String requested = stringArg(args, "url");
        if (browser == null || !browser.auditActualTargetUrl()) return open ? requested : session.currentPageUrl();
        String[] target = actionTarget.get();
        actionTarget.remove();
        if (target != null && !target[1].isEmpty()) return target[1];   // 动作页的真实地址：调用里面、页签还原之前取的
        return open ? requested : session.currentPageUrl();            // 没走到页签上（被站点策略挡下之类）：要去的地址 / 现在的地址
    }

    private ToolResult run(final BrowserSession session, final String action, final JsonObject args) {
        final boolean navigation = "open".equals(action) || "back".equals(action) || "refresh".equals(action);
        // 站点策略（内网浏览器方案 BR8）：去不了的地址在连接浏览器之前就拒绝
        if ("open".equals(action) && args.has("url") && args.get("url").isJsonPrimitive()) {
            try { session.checkSitePolicy(BrowserReliability.text(args, "url")); }
            catch (IOException denied) { return ToolResult.error(denied.getMessage()); }
        }
        // status 只读：句柄还没绑页签时不专门去建专属页签。导航：换到刚建的专属页签之后照常往下走（浏览器对标优化 P0-1）
        boolean markedReadOnly = "status".equals(action) && !BrowserCallContext.readOnly();
        Boolean wasReadOnly = markedReadOnly ? BrowserCallContext.readOnly(Boolean.TRUE) : null;
        Boolean wasNavigation = BrowserCallContext.navigation(navigation ? Boolean.TRUE : null);
        try {
            return session.withHandle(handle, new BrowserSession.TabCall<ToolResult>() {
                @Override public ToolResult run() throws IOException {
                    try { return onTab(session, action, args, navigation); }
                    finally { actionTarget.set(new String[]{session.currentTabId(), session.currentPageUrl()}); }
                }
            });
        } catch (IOException e) {
            if (e instanceof BrowserSession.BrowserActionAborted)   // 导航已经发出去了，等页面加载时被运行中引导打断
                return aborted((BrowserSession.BrowserActionAborted) e);
            // 导航途中弹出来的弹窗（离开确认）：同样是 waiting_user + 弹窗内容，不是一句命令超时
            JsonObject dialog = e instanceof CdpClient.DialogInterrupted ? ((CdpClient.DialogInterrupted) e).dialog
                    : e instanceof BrowserSession.DialogPending ? ((BrowserSession.DialogPending) e).dialog : null;
            // 严格隔离挡回去的（页签是别的对话的 / 名额满了）：没有执行，也没有页面副作用
            if (dialog == null && e instanceof BrowserSession.LeaseRefusal) return ToolResult.errorWithoutSideEffects(e.getMessage());
            return dialog == null ? ToolResult.error(e.getMessage()) : ToolResult.error(BrowserSession.waitingForDialog(dialog, action, true).toString());
        } finally {
            if (markedReadOnly) BrowserCallContext.readOnly(wasReadOnly);
            BrowserCallContext.navigation(wasNavigation);
        }
    }

    /** 已经在本会话绑定的页签上 */
    private ToolResult onTab(final BrowserSession session, final String action, final JsonObject args, boolean navigation) throws IOException {
        // 页面停在弹窗上（上一次动作被它打断、不确定闩锁还留着）：导航不发出去，先说弹窗（内网浏览器方案 BR3）
        JsonObject dialog = navigation ? session.pendingDialog() : null;
        if (dialog != null) return ToolResult.error(BrowserSession.waitingForDialog(dialog, action, true).toString());
        if ("open".equals(action)) {
            String url = BrowserReliability.text(args, "url");
            if (url.isEmpty()) return ToolResult.error("open 需要 url 参数");
            session.cursorNavStart("打开页面");
            // 回执两行（browser.openVerifyContent）：第一行人话，第二行结构化的落地信息（真实地址 / 标题 / readyState / 是不是空白）
            String openOut = session.open(url);
            session.agentActions().advanceEpoch("页面跳转");
            session.cursorNavDone("已打开页面");
            ToolResult opened = ToolResult.success(openOut);
            // 模型打开了页面：告诉界面（工作区切到「浏览器」页，2026-12-18 用户要求：minion 一打开浏览器就在工作区里看到页面）
            if (browser != null) browser.pageOpened(handle);
            return opened;
        }
        if ("back".equals(action)) {
            session.cursorNavStart("后退");
            String backOut = session.back();
            session.agentActions().advanceEpoch("页面跳转");
            session.cursorNavDone("已后退");
            return ToolResult.success(backOut);
        }
        if ("refresh".equals(action)) {
            session.cursorNavStart("刷新");
            String refreshOut = session.refresh();
            session.agentActions().advanceEpoch("页面跳转");
            session.cursorNavDone("已刷新");
            return ToolResult.success(refreshOut);
        }
        if ("status".equals(action)) return ToolResult.success(session.pageInfo());
        return ToolResult.error("未知 action: " + action + "(支持 open/back/refresh/status)");
    }

    /** 导航发出去了，等页面加载的时候被运行中引导打断：如实说发出去了，不报成「没打开」 */
    private ToolResult aborted(BrowserSession.BrowserActionAborted aborted) {
        JsonObject out = new JsonObject();
        out.addProperty("status", "interrupted_loading");
        out.addProperty("dispatched", aborted.dispatched);
        String targetId = aborted.targetId;
        out.addProperty("targetId", targetId);
        String url = browser == null ? "" : browser.knownTabUrl(targetId);
        if (!url.isEmpty()) out.addProperty("url", url);
        out.addProperty("message", aborted.getMessage());
        out.addProperty("hint", "页面跳转已经发出去了（等页面加载被停下）：先用 Browser status 看现在的地址和状态，不要当成没打开再刷新一遍");
        return ToolResult.error(out.toString());
    }

    // ==================== 运行中引导的协作中止（浏览器对标优化 P1-3，2026-12-25） ====================

    /** tools.json 的 browser.steerGracefulAbort：引导打断时浏览器调用先协作中止再硬中断。没配浏览器 = 没开 */
    public boolean steerGracefulAbort() { return browser != null && browser.config().steerGracefulAbort; }

    /** 软退出窗口（毫秒，0 = 立即硬中断） */
    public int steerAbortGraceMs() { return browser == null ? 0 : browser.config().steerAbortGraceClamped(); }

    /**
     * 请求中止这个对话在飞的浏览器调用（同一个页签句柄的那几个工具）。不拿会话锁、不启动浏览器；
     * 没有建好的浏览器会话、或者没有在飞的调用：返回的票据里 count() 是 0。别的对话的调用不动
     */
    public BrowserSession.AbortTicket requestInFlightAbort() {
        BrowserSession session = browser == null ? null : browser.existingSession();
        return session == null ? null : session.requestAbortForHandle(handle, "运行中引导");
    }
}
