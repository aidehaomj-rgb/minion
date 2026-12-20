package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.util.List;

/** 网页调试:网络请求 / console 日志 / 页面信息 */
public class BrowserDebugTool implements Tool {

    private final BrowserManager browser;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;
    /** 本会话的确认门：审计里记会话 id 用（内网浏览器方案 BR8）；没有也可以 */
    private final ConfirmGate confirmGate;

    public BrowserDebugTool(BrowserManager browser) { this(browser, null); }

    public BrowserDebugTool(BrowserManager browser, BrowserTabHandle handle) { this(browser, handle, null); }

    public BrowserDebugTool(BrowserManager browser, BrowserTabHandle handle, ConfirmGate confirmGate) {
        this.browser = browser; this.handle = handle; this.confirmGate = confirmGate;
    }

    @Override
    public String name() { return "BrowserDebug"; }

    @Override
    public String description() { return "调试信息:network 网络请求列表 / console 控制台日志 / page 当前页面状态 / audit 最近 100 条浏览器动作审计（limit 条数；每行一条 JSON，输入的文字只有长度）"; }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("浏览器调试信息",
                new String[]{"action", "limit"}, new String[]{"action"});
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (!args.has("action")) return ToolResult.error("缺少 action 参数");
        BrowserSession session = browser.session();
        if (session == null) return ToolResult.error(BrowserManager.NOT_READY);
        String action = BrowserReliability.text(args, "action");
        int limit = 50;
        if (args.has("limit")) {
            try {
                limit = args.get("limit").getAsInt();
            } catch (NumberFormatException e) {
                return ToolResult.error("参数 limit 格式错误: " + e.getMessage());
            }
        }
        final int count = limit;
        // 看审计（内网浏览器方案 BR8）：只读文件，不碰页面；看审计这件事自己不记，不然每看一次多一行
        if ("audit".equals(action)) return audit(count);
        ToolResult out;
        try {
            // 运行面板上看得到这一步（内网浏览器方案 BR14）：进来记一步、出去不管成败都结束它
            out = BrowserTabHandle.around(handle, "debug_" + BrowserTabHandle.safeLabel(action), () -> session.withHandle(handle, new BrowserSession.TabCall<ToolResult>() {
                @Override public ToolResult run() throws IOException {
                    if ("network".equals(action)) return ToolResult.success(session.debugNetwork(count));
                    if ("console".equals(action)) return ToolResult.success(session.debugConsole(count));
                    if ("page".equals(action)) return ToolResult.success(session.pageInfo());
                    return ToolResult.error("未知 action: " + action + "(支持 network/console/page/audit)");
                }
            }));
        } catch (IOException e) {
            out = ToolResult.error(e.getMessage());
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { out = ToolResult.error(e.toString()); }   // 上面那一段只抛 IOException，到不了这里
        BrowserAudit.note(browser, confirmGate, session.currentPageUrl(), name(), args, out.ok);
        return out;
    }

    /** 最近 limit 条审计（最多 100） */
    private ToolResult audit(int limit) {
        BrowserAudit audit = browser.boundAudit();
        if (audit == null) return ToolResult.error("没有审计可看：这个会话的浏览器工具不是由插件建出来的，这次运行没有挂审计");
        try {
            List<String> lines = audit.tail(limit);
            if (lines.isEmpty()) return ToolResult.success("审计里还没有记录（" + audit.file() + "）");
            StringBuilder out = new StringBuilder("最近 " + lines.size() + " 条（" + audit.file() + "，每行一条 JSON）\n");
            for (String line : lines) out.append(line).append('\n');
            return ToolResult.success(out.toString());
        } catch (IOException e) {
            return ToolResult.error("读审计失败: " + e.getMessage());
        }
    }
}
