package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;

/**
 * 页面内执行 JS 并返回结果。输入/点击/取数据都用它,例如:
 *   document.querySelector('#user').value = 'admin'(受控组件用 __minion_set_value 辅助)
 *   [...document.querySelectorAll('table tr')].map(r => r.innerText).join('\n')
 */
public class BrowserEvalTool implements Tool {

    private final BrowserManager browser;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;
    /** 本会话的确认门：审计里记会话 id 用（内网浏览器方案 BR8）；没有也可以 */
    private final ConfirmGate confirmGate;

    public BrowserEvalTool(BrowserManager browser) { this(browser, null); }

    public BrowserEvalTool(BrowserManager browser, BrowserTabHandle handle) { this(browser, handle, null); }

    public BrowserEvalTool(BrowserManager browser, BrowserTabHandle handle, ConfirmGate confirmGate) {
        this.browser = browser; this.handle = handle; this.confirmGate = confirmGate;
    }

    @Override
    public String name() { return "BrowserEval"; }

    @Override
    public String description() { return "在浏览器当前页面执行 JS 并返回结果(输入、点击、提取数据都用它；受站点策略限制：当前页面不在 browser.allowedOrigins / deniedOrigins 放行范围里时不执行；脚本正文只进审计的长度，不记内容)"; }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("在页面执行 JS",
                new String[]{"expression", "awaitPage"},
                new String[]{"expression"});
    }

    /** 任意脚本可能点击、提交或发送数据，不能绕开统一权限门。 */
    @Override public boolean isHighRisk(JsonObject args) { return true; }

    @Override public String riskDetail(JsonObject args) {
        String expression = BrowserReliability.text(args, "expression");
        return "在页面执行任意 JavaScript（" + expression.length() + " 字符；可能点击、提交或发送数据）";
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (!args.has("expression")) return ToolResult.error("缺少 expression 参数");
        BrowserSession session = browser.session();
        if (session == null) return ToolResult.error(BrowserManager.NOT_READY);
        final boolean await = ToolArguments.bool(args, "awaitPage", true);
        final String expression = BrowserReliability.text(args, "expression");
        ToolResult out;
        try {
            // 运行面板上看得到这一步（内网浏览器方案 BR14）：进来记一步、出去不管成败都结束它
            out = BrowserTabHandle.around(handle, "eval", () -> session.withHandle(handle, () -> {
                if (await) session.waitForPage(10000); // 未连接时直接返回,由 evaluate 兜底
                return ToolResult.success(session.evaluate(expression));
            }));
        } catch (IOException e) {
            // 严格隔离挡回去的：没有执行，也没有页面副作用
            out = e instanceof BrowserSession.LeaseRefusal ? ToolResult.errorWithoutSideEffects(e.getMessage()) : ToolResult.error(e.getMessage());
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { out = ToolResult.error(e.toString()); }   // 上面那一段只抛 IOException，到不了这里
        BrowserAudit.note(browser, confirmGate, session.currentPageUrl(), name(), args, out.ok);   // 审计（内网浏览器方案 BR8）
        return out;
    }
}
