package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStore;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.ConfirmUi.Decision;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * {@code /mcp} 与 {@code /plugins} 经会话管理器真接线（2026-12-07 W4，无界面）。
 * 以前 {@code /mcp} 去调全库不存在的 "MCP" 工具（回“MCP 功能尚未注册”），{@code /plugins} 回“本版本无 CLI 插件命令”。
 */
public class SessionManagerMcpCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi FAKE_UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.REJECT; }
    };

    private static final class Manager extends SessionManager {
        Manager(Config config, Path jar, WorkspaceManager ws, ModelManager models,
                ToolPluginManager plugins, McpManager mcp) {
            super(FAKE_UI, config, jar, ws, models, new ArrayList<Skill>(), plugins, mcp);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private static String lastSystem(SessionHandle h) {
        String found = "";
        for (EventList.Ev e : h.controller.eventList().snapshot())
            if (e.kind == EventList.Kind.SYSTEM) found = e.text;
        return found;
    }

    @Test public void slashCommandsReturnTheRealMcpAndPluginLists() throws Exception {
        Path jar = tmp.newFolder("mcp-cmd").toPath();
        McpStore store = McpStore.load(jar);
        McpServer fs = new McpServer();
        fs.name = "fs";
        fs.transport = "stdio";
        fs.command = "C:\\mcp\\node.exe";
        fs.args = new ArrayList<String>(Collections.singletonList("--token=secret-arg"));
        fs.enabled = true;
        fs.state = McpServer.State.CONNECTED;
        fs.tools = new ArrayList<McpToolInfo>(Collections.singletonList(new McpToolInfo("read", null, null)));
        store.list().add(fs);
        store.save();
        McpManager mcp = new McpManager(store);
        ToolPluginManager plugins = new ToolPluginManager(ToolStore.load(jar));
        Manager m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar), plugins, mcp);
        try {
            SessionHandle h = m.createSession("mcp 命令");
            m.activateSession(h);

            m.dispatchCommand(h, "/mcp");
            String system = lastSystem(h);
            assertTrue(system, system.startsWith("MCP 服务器（1 个）："));
            assertTrue(system, system.contains("fs  stdio node.exe  已连接  工具 1"));
            assertFalse("启动参数里的令牌不进清单", system.contains("secret-arg"));
            assertFalse(system, system.contains("尚未注册"));

            m.dispatchCommand(h, "/plugins");
            assertTrue(lastSystem(h), lastSystem(h).startsWith("插件："));
        } finally { m.shutdown(); plugins.shutdown(); }
    }

    @Test public void slashMcpWithoutAManagerSaysSo() throws Exception {
        Path jar = tmp.newFolder("mcp-none").toPath();
        Manager m = new Manager(Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar), null, null);
        try {
            SessionHandle h = m.createSession("没有 MCP");
            m.activateSession(h);
            m.dispatchCommand(h, "/mcp");
            assertEquals("MCP 未装配（本次运行没有接 MCP 管理器）", lastSystem(h));
        } finally { m.shutdown(); }
    }
}
