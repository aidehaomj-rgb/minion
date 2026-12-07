package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpStatusReport;
import com.minion.core.mcp.McpStore;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.skills.Skill;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.mcp.McpProxyTool;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/**
 * 重名的 MCP 工具（2026-12-07 W10）：与内置工具或别的服务器重名的不再静默丢弃——改用
 * {@code mcp__<server>__<tool>} 注册；连这个名字也被占才跳过并计数。不连真实服务器：直接调注册逻辑。
 */
public class SessionManagerMcpToolNamesTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final ConfirmUi UI = new ConfirmUi() {
        @Override public Decision ask(String message) { return Decision.APPROVE; }
    };

    private SessionManager manager;
    private McpManager mcp;
    private ToolRegistry registry;

    @Before
    public void setUp() throws Exception {
        Path jar = tmp.newFolder("jar").toPath();
        mcp = new McpManager(McpStore.load(jar));
        manager = new SessionManager(UI, Config.load(jar), jar, WorkspaceManager.load(jar), ModelManager.load(jar),
                new ArrayList<Skill>(), null, mcp);
        registry = manager.createSession(null).loop.registry();
    }

    @After
    public void tearDown() {
        mcp.shutdown();
        manager.shutdown();
    }

    @Test
    public void duplicateToolsAreRegisteredUnderAPrefixedNameInsteadOfBeingDropped() throws Exception {
        McpServer db = server("db main", "zz_query", "mcp__db_main__zz_query");
        McpServer files = server("files", "zz_query", "zz_search");
        McpServer clash = server("db/main", "zz_query");

        register(db);
        assertEquals(0, db.renamedTools);
        assertEquals(0, db.skippedTools);

        register(files);   // zz_query 已被 db main 占了：以前直接跳过，现在改用 mcp__files__zz_query
        assertEquals("db main", ((McpProxyTool) registry.get("zz_query")).serverName());
        McpProxyTool prefixed = (McpProxyTool) registry.get("mcp__files__zz_query");
        assertNotNull("重名工具没有用前缀名注册", prefixed);
        assertEquals("files", prefixed.serverName());
        assertEquals("调用时仍用远端原名", "zz_query", prefixed.remoteName());
        assertNotNull(registry.get("zz_search"));
        assertEquals(1, files.renamedTools);
        assertEquals(0, files.skippedTools);

        register(clash);   // 前缀名 mcp__db_main__zz_query 也被占（db main 里恰好有个叫这个名字的工具）：才跳过
        assertEquals(1, clash.skippedTools);
        assertEquals(0, clash.renamedTools);
        assertSame("别的服务器的注册不能被覆盖", prefixed, registry.get("mcp__files__zz_query"));
        assertEquals("db main", ((McpProxyTool) registry.get("mcp__db_main__zz_query")).serverName());

        register(files);   // 重连 / 兜底路径的重复回调：幂等，计数不翻倍
        assertEquals(1, files.renamedTools);
        assertEquals(0, files.skippedTools);

        // /mcp 的清单里说得清哪些加了前缀、哪些被跳过
        String text = McpStatusReport.render(Arrays.asList(files, clash));
        assertTrue(text, text.contains("files  stdio (未填命令)  未连接  工具 2（1 个因重名改用 mcp__ 前缀）"));
        assertTrue(text, text.contains("db/main  stdio (未填命令)  未连接  工具 1（1 个因重名跳过）"));

        // 清单变了（zz_query 下线）：带前缀的旧注册也要摘掉
        files.tools = Collections.singletonList(info("zz_search"));
        register(files);
        assertNull(registry.get("mcp__files__zz_query"));
        assertEquals(0, files.renamedTools);
        assertNotNull(registry.get("zz_search"));
    }

    @Test
    public void prefixedNamesKeepOnlySafeCharacters() {
        assertEquals("mcp__my_server__Tool_Name", McpProxyTool.prefixedName("my server", "Tool.Name"));
        assertEquals("mcp__db-b__x_1", McpProxyTool.prefixedName("db-b", "x/1"));
        assertEquals("mcp__plugin_demo__run", McpProxyTool.prefixedName("plugin:demo", "run"));
    }

    // ==================== 辅助 ====================

    private static McpServer server(String name, String... tools) {
        McpServer s = new McpServer();
        s.name = name;
        s.transport = "stdio";
        s.enabled = true;
        java.util.List<McpToolInfo> list = new ArrayList<McpToolInfo>();
        for (String tool : tools) list.add(info(tool));
        s.tools = list;
        return s;
    }

    private static McpToolInfo info(String name) {
        return new McpToolInfo(name, name, new com.google.gson.JsonObject());
    }

    private void register(McpServer server) throws Exception {
        java.lang.reflect.Method register = SessionManager.class.getDeclaredMethod("registerMcpTools",
                ToolRegistry.class, McpServer.class);
        register.setAccessible(true);
        register.invoke(manager, registry, server);
    }
}
