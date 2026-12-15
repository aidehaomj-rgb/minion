package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.SchemaGenerator;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.nio.file.Path;

/** 页面截图保存到工作区(模型可随后用 Read 查看) */
public class BrowserScreenshotTool implements Tool {

    private final BrowserManager browser;
    private final Workspace workspace;
    private final String skillsDir;
    private final String tmpDir;
    private final ConfirmGate confirm;
    /** 本会话绑定的页签；没有它（测试里的固定用法）就用会话的默认页签 */
    private final BrowserTabHandle handle;

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir) {
        this(browser, workspace, skillsDir, null, null);
    }

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir,
                                 ConfirmGate confirm) {
        this(browser, workspace, skillsDir, null, confirm);
    }

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir,
                                 String tmpDir, ConfirmGate confirm) {
        this(browser, workspace, skillsDir, tmpDir, confirm, null);
    }

    public BrowserScreenshotTool(BrowserManager browser, Workspace workspace, String skillsDir,
                                 String tmpDir, ConfirmGate confirm, BrowserTabHandle handle) {
        this.browser = browser;
        this.workspace = workspace;
        this.skillsDir = skillsDir;
        this.tmpDir = tmpDir;
        this.confirm = confirm;
        this.handle = handle;
    }

    @Override
    public String name() { return "BrowserScreenshot"; }

    @Override
    public String description() { return "对浏览器当前页面截图保存到工作区(相对路径以当前目录为基准)"; }

    @Override
    public JsonObject schema() {
        return SchemaGenerator.objectSchema("页面截图",
                new String[]{"path", "fullPage"},
                new String[]{"path"});
    }

    @Override
    public ToolResult execute(JsonObject args) {
        if (!args.has("path")) return ToolResult.error("缺少 path 参数");
        boolean fullPage = !args.has("fullPage") || args.get("fullPage").getAsBoolean();
        Path p = PathsGuard.resolve(workspace.cwd().toString(), args.get("path").getAsString());
        ToolResult guard = PathsGuard.errorIfOutside(workspace, skillsDir, tmpDir, p);
        if (guard != null) {
            // 同 Read 工具：越界不静默拒绝，弹确认框让用户选（Y 放行本次 / N 拒绝 / W 会话放行）
            if (confirm == null || !confirm.checkWriteOutside(this, args, p.toString())) return guard;
        }
        BrowserSession session = browser.session();
        if (session == null) return ToolResult.error(BrowserManager.NOT_READY);
        ToolResult out;
        try {
            // 运行面板上看得到这一步（内网浏览器方案 BR14）：进来记一步、出去不管成败都结束它
            out = BrowserTabHandle.around(handle, "screenshot", () -> session.withHandle(handle, new BrowserSession.TabCall<ToolResult>() {
                @Override public ToolResult run() throws IOException {
                    return ToolResult.success(session.screenshot(p.toString(), fullPage));
                }
            }));
        } catch (IOException e) {
            out = ToolResult.error(e.getMessage());
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { out = ToolResult.error(e.toString()); }   // 上面那一段只抛 IOException，到不了这里
        BrowserAudit.note(browser, confirm, session.currentPageUrl(), name(), args, out.ok);   // 审计（内网浏览器方案 BR8）
        return out;
    }
}
