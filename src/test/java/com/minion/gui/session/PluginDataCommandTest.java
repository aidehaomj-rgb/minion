package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16 第 5 条，界面入口级：装一个声明了 {@code pluginData} 的插件，经真实的 SessionManager 走一遍——
 * 装载时发放数据目录；{@code /plugin data} 列清单、show、purge（删完当场重载，还启用着的插件拿到全新的目录）；
 * 数据目录不可用时整包不装载，{@code /plugin health} 说清是哪一条。
 */
public class PluginDataCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class Manager extends SessionManager {
        Manager(ConfirmUi confirmUi, Config config, Path jar, WorkspaceManager ws, McpManager mcp) {
            super(confirmUi, config, jar, ws, ModelManager.load(jar), new ArrayList<Skill>(), null, mcp);
        }
        @Override public LlmClient newLlm(ModelConfig mc) { return new FakeLlmClient(); }
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private SessionManager manager;
    private Path jar;

    @After public void tearDown() {
        if (manager != null) manager.shutdown();
    }

    private void install() throws Exception {
        jar = tmp.getRoot().toPath().resolve("jar");
        Path work = tmp.getRoot().toPath().resolve("work");
        write(work.resolve("notes.txt"), "x\n");
        Path market = tmp.getRoot().toPath().resolve("market");
        write(market.resolve("demo/.minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"带持久数据\",\"pluginData\":true}");
        write(market.resolve("demo/skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        // 一个没声明的插件，作对照
        write(market.resolve("plain/.minion-plugin/plugin.json"),
                "{\"name\":\"plain\",\"version\":\"1.0.0\",\"description\":\"不带持久数据\"}");
        PluginMarketplace source = new PluginMarketplace(jar);
        source.add("local", "directory", market.toString());
        assertTrue(new PluginInstaller(jar, source).install("demo").startsWith("已安装 demo@1.0.0"));
        assertTrue(new PluginInstaller(jar, source).install("plain").startsWith("已安装 plain@1.0.0"));

        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("demo-ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("demo-ws"));
        manager = new Manager(new ConfirmUi() {
            @Override public Decision ask(String message) { return Decision.APPROVE; }
        }, Config.load(jar), jar, workspaces, new McpManager(McpStore.load(jar)));
    }

    private static boolean hasSkill(SessionHandle h, String name) {
        for (Skill s : h.loop.allSkills()) if (s.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    private Path dataDir() { return jar.resolve(".minion/plugins/data/demo"); }
    private Path marker() { return dataDir().resolve(".minion-plugin-data.json"); }

    @Test public void theDataCommandListsShowsAndPurgesThroughTheRealEntry() throws Exception {
        install();
        assertTrue("SessionManager 一启动就装载插件：数据目录这时已经发放", Files.isRegularFile(marker()));
        String usage = manager.pluginCommand(new String[]{"/plugin", "no-such-action"});
        assertTrue("总用法里提到 data: " + usage, usage.contains("data 管插件的数据目录"));
        assertTrue(usage, usage.contains("|config|data|market"));

        SessionHandle handle = manager.createSession("装载");
        manager.activateSession(handle);
        assertTrue(hasSkill(handle, "greet"));
        String listing = manager.pluginCommand(new String[]{"/plugin", "data"});
        assertTrue(listing, listing.contains(jar.resolve(".minion/plugins/data").toAbsolutePath().normalize().toString()));
        assertTrue(listing, listing.matches("(?s).*\\bdemo\\s+已安装\\s+\\S.*可用.*"));
        assertFalse("没声明的插件不在清单里", listing.contains("plain"));
        String shown = manager.pluginCommand(new String[]{"/plugin", "data", "show", "demo"});
        assertTrue(shown, shown.contains(dataDir().toAbsolutePath().normalize().toString()));
        assertTrue(shown, shown.contains("用过的插件版本 1.0.0"));
        assertTrue(shown, shown.contains("MINION_PLUGIN_DATA"));

        Files.write(dataDir().resolve("state.bin"), new byte[10]);
        String purged = manager.pluginCommand(new String[]{"/plugin", "data", "purge", "demo"});
        assertTrue(purged, purged.startsWith("已清除插件 demo 的数据目录"));
        assertTrue("删完当场重载", purged.contains("已重载"));
        assertFalse("插件自己写的文件清掉了", Files.exists(dataDir().resolve("state.bin")));
        assertTrue("还启用着：重载时重新发放", Files.isRegularFile(marker()));
        SessionHandle after = manager.createSession("清除之后");
        assertTrue("插件照常装载", hasSkill(after, "greet"));

        assertTrue(manager.pluginCommand(new String[]{"/plugin", "data", "purge", "plain"})
                .startsWith("插件 plain 本来就没有数据目录"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "data", "frobnicate"}).startsWith("用法: /plugin data"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "data", "show", "plain"}).contains("插件 plain 没有数据目录"));
    }

    @Test public void anUnusableDataDirectoryKeepsTheWholePluginOutAndHealthSaysWhy() throws Exception {
        install();
        SessionHandle first = manager.createSession("先装载一次");
        manager.activateSession(first);
        assertTrue(hasSkill(first, "greet"));
        // 数据目录里的标记属于别的插件（目录被拷贝或改名了）：不发放，整包不装载
        String foreign = "{\"plugin\":\"someone-else\",\"format\":1,\"versions\":[\"9.9.9\"]}";
        write(marker(), foreign);
        String health = manager.pluginCommand(new String[]{"/plugin", "health", "demo"});
        assertTrue(health, health.contains("标记属于插件「someone-else」，不是 demo"));
        assertTrue(health, health.contains("异常"));
        manager.pluginCommand(new String[]{"/plugin", "reload"});
        SessionHandle second = manager.createSession("数据目录不可用");
        manager.activateSession(second);
        assertFalse("整包不装载：技能也不给", hasSkill(second, "greet"));
        assertEquals("别人的标记原样留着", foreign,
                new String(Files.readAllBytes(marker()), StandardCharsets.UTF_8));
        String listed = manager.pluginCommand(new String[]{"/plugin", "data"});
        assertTrue(listed, listed.contains("不可用：数据目录里的标记属于插件「someone-else」"));

        // 清掉之后恢复
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "data", "purge", "demo"}).startsWith("已清除插件 demo 的数据目录"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "health", "demo"}).endsWith("健康"));
        assertTrue(hasSkill(manager.createSession("清掉之后"), "greet"));
    }
}
