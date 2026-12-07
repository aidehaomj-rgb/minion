package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;

/** 网页调试:网络请求 / console 日志 / 页面信息 */
public class BrowserDebugTool implements Tool {

    private final BrowserManager browser;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;

    public BrowserDebugTool(BrowserManager browser) { this(browser, null); }

    public BrowserDebugTool(BrowserManager browser, BrowserTabHandle handle) { this.browser = browser; this.handle = handle; }

    @Override
    public String name() { return "BrowserDebug"; }

    @Override
    public String description() { return "调试信息:network 网络请求列表 / console 控制台日志 / page 当前页面状态"; }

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
        String action = args.get("action").getAsString();
        int limit = 50;
        if (args.has("limit")) {
            try {
                limit = args.get("limit").getAsInt();
            } catch (NumberFormatException e) {
                return ToolResult.error("参数 limit 格式错误: " + e.getMessage());
            }
        }
        final int count = limit;
        try {
            return session.withHandle(handle, new BrowserSession.TabCall<ToolResult>() {
                @Override public ToolResult run() throws IOException {
                    if ("network".equals(action)) return ToolResult.success(session.debugNetwork(count));
                    if ("console".equals(action)) return ToolResult.success(session.debugConsole(count));
                    if ("page".equals(action)) return ToolResult.success(session.pageInfo());
                    return ToolResult.error("未知 action: " + action + "(支持 network/console/page)");
                }
            });
        } catch (IOException e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
