package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;

/** 浏览器导航:open/back/refresh/status(首次调用启动 Chrome) */
public class BrowserTool implements Tool {

    private final BrowserManager browser;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;

    public BrowserTool(BrowserManager browser) { this(browser, null); }

    public BrowserTool(BrowserManager browser, BrowserTabHandle handle) { this.browser = browser; this.handle = handle; }

    @Override
    public String name() { return "Browser"; }

    @Override
    public String description() { return "浏览器导航:open(url) 打开页面 / back 后退 / refresh 刷新 / status 当前页面状态(首次调用自动启动 Chrome；始终作用在本会话绑定的页签上)"; }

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
        String action = args.get("action").getAsString();
        try {
            return session.withHandle(handle, new BrowserSession.TabCall<ToolResult>() {
                @Override public ToolResult run() throws IOException {
                    if ("open".equals(action)) {
                        if (!args.has("url")) return ToolResult.error("open 需要 url 参数");
                        return ToolResult.success(session.open(args.get("url").getAsString()));
                    }
                    if ("back".equals(action)) return ToolResult.success(session.back());
                    if ("refresh".equals(action)) return ToolResult.success(session.refresh());
                    if ("status".equals(action)) return ToolResult.success(session.pageInfo());
                    return ToolResult.error("未知 action: " + action + "(支持 open/back/refresh/status)");
                }
            });
        } catch (IOException e) {
            return ToolResult.error(e.getMessage());
        }
    }
}
