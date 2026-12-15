package com.minion.core.tools.plugin;

import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;

/**
 * 插件创建工具时需要的会话级依赖（由 SessionManager.newRegistry 每会话构造一次）。
 * 不含 ToolPluginManager 引用：现有插件都不需要它（DbTool 读 DbConfig、浏览器工具读 BrowserManager），
 * 少一个循环引用点。
 */
public class ToolContext {

    public final Workspace workspace;
    public final String skillsDir;
    /** 会话临时目录 jarDir/.session/tmp/&lt;sessionId&gt;，可为 null（测试） */
    public final String tmpDir;
    public final ConfirmGate confirmGate;
    /** 应用配置（ocr.path / ocr.language 等），可为 null（测试）：插件工具读取自己需要的键 */
    public final com.minion.core.config.Config config;
    /** 这份工具属于哪个 minion 会话（内网浏览器方案 BR13）：浏览器插件按它登记「这个会话绑的是哪个页签」，右侧面板据此画面；可为 null（测试、无界面） */
    public final String sessionId;

    public ToolContext(Workspace workspace, String skillsDir, String tmpDir, ConfirmGate confirmGate) {
        this(workspace, skillsDir, tmpDir, confirmGate, null);
    }

    public ToolContext(Workspace workspace, String skillsDir, String tmpDir, ConfirmGate confirmGate, com.minion.core.config.Config config) {
        this(workspace, skillsDir, tmpDir, confirmGate, config, null);
    }

    public ToolContext(Workspace workspace, String skillsDir, String tmpDir, ConfirmGate confirmGate, com.minion.core.config.Config config,
                       String sessionId) {
        this.workspace = workspace;
        this.skillsDir = skillsDir;
        this.tmpDir = tmpDir;
        this.confirmGate = confirmGate;
        this.config = config;
        this.sessionId = sessionId == null || sessionId.trim().isEmpty() ? null : sessionId;
    }
}
