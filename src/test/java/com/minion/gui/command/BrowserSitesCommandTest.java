package com.minion.gui.command;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/**
 * {@code /sites} 这条命令本身（内网浏览器方案 BR15）：在 /help 和命令面板里，不带参数也认得，没接档案目录时说清楚而不是报「未知命令」。
 * 只用 BR15 之前就有的入口——在旧代码上编译得过、跑起来是红的（旧代码不认识 /sites）。接上档案目录之后的输出在 {@link BrowserSiteCommandTest}。
 */
public class BrowserSitesCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionHandle h;
    private CommandDispatcher dispatcher;

    @Before public void setUp() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        SessionController controller = new SessionController();
        Session s = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), controller, null,
                new Workspace(tmp.getRoot().getPath()), s);
        h = new SessionHandle("sid123456789", "ws", s, loop, controller, "标题", false, llm);
        dispatcher = new CommandDispatcher();
    }

    @After public void tearDown() { h.loop.shutdown(); }

    @Test public void sitesIsACommandEvenWhenNoProfileDirectoryIsWired() {
        for (String input : new String[]{"/sites", "/站点", "/sites list", "/sites show oa", "/sites remove oa", "/sites edit oa"}) {
            String r = dispatcher.dispatch(h, input);
            assertNotNull(input, r);
            assertFalse(input + " → " + r, r.startsWith("未知命令"));
            assertTrue(input + " → " + r, r.contains("站点档案没有接线"));
        }
    }

    @Test public void anUnknownSubcommandGivesTheUsage() {
        String r = dispatcher.dispatch(h, "/sites bogus");
        assertTrue(r, r.startsWith("用法: /sites"));
        assertTrue(r, r.contains("list") && r.contains("show") && r.contains("remove") && r.contains("edit"));
        assertTrue(dispatcher.dispatch(h, "/sites   ").contains("站点档案没有接线"));
    }

    @Test public void sitesIsInTheHelpAndTheCommandPalette() {
        assertTrue(dispatcher.dispatch(h, "/help").contains("/sites"));
        boolean listed = false;
        for (String[] entry : CommandDispatcher.helpCatalog()) if ("/sites".equals(entry[0])) listed = true;
        assertTrue("命令面板里有 /sites", listed);
        assertTrue("运行中输入时按命令立即处理", CommandDispatcher.isDocumented("/sites list"));
        // 中文别名和别的命令一样不在清单里（原有的行为）：运行中输入会排给下一个任务，而不是立即执行
        assertFalse(CommandDispatcher.isDocumented("/站点 list"));
    }

    /**
     * 接线（读源码核对，和 BR13 的做法一样；真跑一遍要整个界面）：SessionManager 把浏览器插件那一份档案目录交给 /sites，
     * BrowserManager 把目录交给它建出来的每个会话、换了目录已建出来的会话也跟着换
     */
    @Test public void theProfileStoreIsWiredFromThePluginManagerThroughTheSessionManager() throws Exception {
        String sessions = source("src/main/java/com/minion/gui/session/SessionManager.java");
        assertTrue(sessions, sessions.contains(".siteStore(() -> plugins == null ? null : plugins.browserManager().sites())"));
        String manager = source("src/main/java/com/minion/core/tools/plugin/BrowserManager.java");
        assertTrue(manager, manager.contains("private BrowserSiteStore sites = BrowserSiteStore.shared();"));
        assertTrue(manager, manager.contains("session.setSites(sites);"));
        assertTrue(manager, manager.contains("if (session != null) session.setSites(store);"));
    }

    private static String source(String path) throws IOException {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }
}
