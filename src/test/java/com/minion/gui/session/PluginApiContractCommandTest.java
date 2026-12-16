package com.minion.gui.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
 * 能力补齐 WP17，界面入口级：经真实的 SessionManager 走一遍插件 API 契约——{@code /plugin install} 装不兼容的包时明确拒绝、
 * 原因最前面是错误码、什么都没装上；装着的插件变得不兼容（宿主降级过、包被换过）时 {@code /plugin health}、重载、
 * {@code /plugin enable} 说的是同一句带错误码的原因，插件整包不装载。只用 WP17 之前的接口：契约那几项在旧代码上必须是断言失败。
 */
public class PluginApiContractCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String HOST = com.minion.core.BuildInfo.VERSION;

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

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private SessionManager manager;
    private Path jar;

    @After public void tearDown() {
        if (manager != null) manager.shutdown();
    }

    /** 市场里四个插件（合规的 demo、要更新的宿主的 newhost、按别的 API 代写的 oldapi、带 lspServers 的 lspone）；什么都还没装 */
    private void prepare() throws Exception {
        jar = tmp.getRoot().toPath().resolve("jar");
        Path work = tmp.getRoot().toPath().resolve("work");
        write(work.resolve("notes.txt"), "x\n");
        Path market = tmp.getRoot().toPath().resolve("market");
        write(market.resolve("demo/.minion-plugin/plugin.json"), "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"合规的\"}");
        write(market.resolve("demo/skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        write(market.resolve("newhost/.minion-plugin/plugin.json"),
                "{\"name\":\"newhost\",\"version\":\"1.0.0\",\"description\":\"d\",\"minionVersion\":\"999.0.0\"}");
        write(market.resolve("oldapi/.minion-plugin/plugin.json"),
                "{\"name\":\"oldapi\",\"version\":\"1.0.0\",\"description\":\"d\",\"apiVersion\":\"2\"}");
        write(market.resolve("lspone/.minion-plugin/plugin.json"),
                "{\"name\":\"lspone\",\"version\":\"1.0.0\",\"description\":\"d\",\"lspServers\":{\"java\":\"jdtls\"}}");
        PluginMarketplace source = new PluginMarketplace(jar);
        source.add("local", "directory", market.toString());
        WorkspaceManager workspaces = WorkspaceManager.load(jar);
        assertTrue(workspaces.add("contract-ws", work.toString(), null, null));
        assertTrue(workspaces.setCurrent("contract-ws"));
        manager = new Manager(new ConfirmUi() {
            @Override public Decision ask(String message) { return Decision.APPROVE; }
        }, Config.load(jar), jar, workspaces, new McpManager(McpStore.load(jar)));
    }

    private static boolean hasSkill(SessionHandle h, String name) {
        for (Skill s : h.loop.allSkills()) if (s.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    @Test public void installingAnIncompatiblePluginIsRefusedWithTheCodeAndNothingIsInstalled() throws Exception {
        prepare();
        String newerHost = manager.pluginCommand(new String[]{"/plugin", "install", "newhost"});
        assertTrue(newerHost, newerHost.contains("[plugin.host-version] 插件 newhost 要 minion 999.0.0，这里是 " + HOST));
        assertTrue(newerHost, newerHost.contains("已保留原版本"));
        assertFalse(newerHost, newerHost.contains("已安装 newhost"));
        String otherApi = manager.pluginCommand(new String[]{"/plugin", "install", "oldapi"});
        assertTrue(otherApi, otherApi.contains("[plugin.api-version] 插件 oldapi 按 minion 插件 API 2 写的"));
        assertTrue(otherApi, otherApi.contains("已保留原版本"));
        String unsupported = manager.pluginCommand(new String[]{"/plugin", "install", "lspone"});
        assertTrue(unsupported, unsupported.contains("[plugin.unsupported] 插件 lspone 声明了 lspServers（java）"));
        assertTrue(unsupported, unsupported.contains("已保留原版本"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "list"}).contains("包插件：（无）"));
    }

    @Test public void anInstalledPluginThatBecameIncompatibleIsWithheldWholeAndTheEntriesSayWhy() throws Exception {
        prepare();
        String installed = manager.pluginCommand(new String[]{"/plugin", "install", "demo"});
        assertTrue(installed, installed.contains("已安装 demo@1.0.0"));
        SessionHandle first = manager.createSession("先装载一次");
        manager.activateSession(first);
        assertTrue(hasSkill(first, "greet"));
        // 装上之后包被换过：缓存里的 manifest 现在要更新的 minion
        Path manifest = new PluginInstaller(jar, new PluginMarketplace(jar)).installed().get(0).cacheDir
                .resolve(".minion-plugin/plugin.json");
        JsonObject edited = JsonParser.parseString(read(manifest)).getAsJsonObject();
        edited.addProperty("minionVersion", "999.0.0");
        write(manifest, edited.toString());

        String health = manager.pluginCommand(new String[]{"/plugin", "health", "demo"});
        assertTrue(health, health.contains("[plugin.host-version] 插件 demo 要 minion 999.0.0，这里是 " + HOST) && health.contains("异常"));
        manager.pluginCommand(new String[]{"/plugin", "reload"});
        SessionHandle second = manager.createSession("不兼容之后");
        manager.activateSession(second);
        assertFalse("整包不装载：技能也不给", hasSkill(second, "greet"));
        String enabled = manager.pluginCommand(new String[]{"/plugin", "enable", "demo"});
        assertTrue(enabled, enabled.startsWith("已启用 demo；demo@1.0.0 [启用] 异常：[plugin.host-version] 插件 demo 要 minion 999.0.0"));
    }
}
