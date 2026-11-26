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
import com.minion.core.ui.keybindings.KeyBindingRegistry;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/** Ctrl+K 命令面板的入口登记与命令清单来源（路线图 T10） */
public class CommandPaletteEntryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private SessionHandle handle;

    @After public void tearDown() {
        if (handle != null) {
            handle.pool.shutdownNow();
            handle.loop.shutdown();
        }
    }

    @Test public void ctrlKOpensTheCommandPaletteAndCanBeOverridden() {
        KeyBindingRegistry bindings = new KeyBindingRegistry();
        assertEquals("ctrl+k", bindings.shortcutOf("command_palette"));
        assertEquals("command_palette", bindings.match(true, false, false, "k"));
        assertTrue("出现在 /keybindings 清单里，用户才知道能改", bindings.describe().contains("command_palette"));
        Path missing = Paths.get("target/does-not-exist-keybindings.json");
        assertEquals("command_palette", bindings.loadOverrides(missing).match(true, false, false, "k"));
    }

    @Test public void thePaletteListsEveryHelpCommandWithoutItsArguments() {
        List<String[]> catalog = CommandDispatcher.helpCatalog();
        assertTrue(catalog.size() >= 20);
        Set<String> names = new HashSet<String>();
        for (String[] entry : catalog) {
            assertTrue(entry[0], entry[0].startsWith("/"));
            assertFalse("只取命令本身，不带参数用法", entry[0].contains(" "));
            assertTrue(entry[0] + " 没有说明", entry[1] != null && !entry[1].trim().isEmpty());
            assertTrue("重复的命令: " + entry[0], names.add(entry[0]));
        }
        assertTrue(names.containsAll(Arrays.asList(
                "/help", "/plan", "/goal", "/review", "/normal", "/compact", "/context", "/task", "/tokens")));
        assertTrue("路线图点名的 /doctor 不在 /help 清单里，面板额外收录",
                names.containsAll(Arrays.asList("/doctor", "/status", "/stats", "/cost", "/diff", "/rewind")));
    }

    /** 会话层先于分发器处理的命令（SessionManager.dispatchSessionCommand），分发器单独遇到时不算数 */
    private static final Set<String> SESSION_LAYER = new HashSet<String>(Arrays.asList("/sessions"));

    /** 面板里的命令都是不带参数执行的：每个清单命令都要被认识，不能落成“未知命令” */
    @Test public void everyCatalogCommandIsKnownToTheDispatcherWithoutArguments() {
        Config config = Config.load(tmp.getRoot().toPath());
        FakeLlmClient llm = new FakeLlmClient();
        SessionController controller = new SessionController();
        Session session = Session.create(tmp.getRoot().getPath(), "test-model");
        AgentLoop loop = new AgentLoop(llm, new ToolRegistry(),
                new SystemPromptBuilder(tmp.getRoot().getPath() + "/project.md"),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.REJECT)),
                controller, null, new Workspace(tmp.getRoot().getPath()), session);
        handle = new SessionHandle("sid123456789", "ws", session, loop, controller, "标题", false, llm);
        CommandDispatcher dispatcher = new CommandDispatcher();
        for (String[] entry : CommandDispatcher.helpCatalog()) {
            if (SESSION_LAYER.contains(entry[0])) continue;
            String result;
            try {
                result = dispatcher.dispatch(handle, entry[0]);
            } catch (RuntimeException broken) {
                throw new AssertionError(entry[0] + " 不带参数执行时报错", broken);
            }
            assertNotNull(entry[0], result);
            assertFalse(entry[0] + " → " + result, result.startsWith("未知命令"));
        }
    }
}
