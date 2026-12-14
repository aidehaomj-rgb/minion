package com.minion.gui.session;

import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpStore;
import com.minion.core.plugins.PluginConfigStore;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginManifest;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.PluginUserConfig;
import com.minion.core.skills.Skill;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.gui.plugin.PluginConfigForm;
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
 * 能力补齐 WP16，界面入口级：装一个声明了 userConfig 的插件，经真实的 SessionManager 走一遍——
 * 缺必填项时整包不装载；{@code /plugin config} 只列元数据、拒收写在对话里的敏感项；非敏感项可以在对话里存；
 * 设置页的保存走桥的 saveConfig；补齐之后重载才装载上；清除 / 抹掉。
 */
public class PluginUserConfigCommandTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SECRET = "s3cr3t-value-XYZ";
    private static final String SCHEMA = "{\"apiKey\":{\"type\":\"string\",\"title\":\"访问令牌\",\"required\":true,\"sensitive\":true},"
            + "\"baseUrl\":{\"type\":\"string\",\"title\":\"服务地址\",\"default\":\"http://default/\",\"pattern\":\"^https?://\"}}";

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
        Path plugin = market.resolve("demo");
        write(plugin.resolve(".minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"带用户配置\",\"userConfig\":" + SCHEMA + "}");
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\ndescription: 打招呼\n---\n打个招呼\n");
        // 一个不带用户配置的插件，作对照
        write(market.resolve("plain/.minion-plugin/plugin.json"),
                "{\"name\":\"plain\",\"version\":\"1.0.0\",\"description\":\"不带用户配置\"}");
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

    @Test public void theConfigCommandListsMetadataRefusesSecretsInChatAndLoadsThePluginOnceComplete() throws Exception {
        install();
        SessionHandle early = manager.createSession("缺配置时");
        manager.activateSession(early);
        assertFalse("缺必填项：技能不装载（不部分加载）", hasSkill(early, "greet"));
        String health = manager.pluginCommand(new String[]{"/plugin", "health", "demo"});
        assertTrue(health, health.contains("缺少必填配置: apiKey"));

        // 清单：只有元数据和状态
        String listing = manager.pluginCommand(new String[]{"/plugin", "config", "demo"});
        assertTrue(listing, listing.startsWith("插件 demo 的用户配置（敏感项只显示有没有设置）："));
        assertTrue(listing, listing.contains("apiKey  访问令牌：字符串，必填，敏感（值只存密钥库，不显示）；现在 未设置"));
        assertTrue(listing, listing.contains("baseUrl  服务地址：字符串，可选，须符合 ^https?://，默认值 http://default/；现在 默认值: http://default/"));
        assertTrue(listing, listing.contains("现在的状态：插件 demo 缺少必填配置: apiKey"));
        assertTrue(manager.pluginBridge().detail("demo").contains("用户配置: 2 项，必填 apiKey；"));
        assertTrue("用法里提到 config", manager.pluginCommand(new String[]{"/plugin"}).contains("config"));

        // 敏感项：不收写在对话里的值
        String refused = manager.pluginCommand(new String[]{"/plugin", "config", "set", "demo", "apiKey", SECRET});
        assertTrue(refused, refused.contains("「apiKey」是敏感配置项，不能写在对话里"));
        assertFalse(refused.contains("已保存"));
        assertTrue(PluginConfigStore.create(jar, true).stored("demo").secrets.isEmpty());

        // 非敏感项：可以在对话里存；存了当场重载
        String set = manager.pluginCommand(new String[]{"/plugin", "config", "set", "demo", "baseUrl", "http://intranet.example/"});
        assertTrue(set, set.startsWith("已保存 demo 的 baseUrl；已重载："));
        assertTrue(set, set.contains("1 个插件因为用户配置不齐整包没有装载"));
        assertFalse("还是缺密钥：技能仍然不装载", hasSkill(manager.createSession("只填了地址"), "greet"));
        String invalid = manager.pluginCommand(new String[]{"/plugin", "config", "set", "demo", "baseUrl", "ftp://x/"});
        assertTrue(invalid, invalid.contains("须符合 ^https?://"));
        String unknown = manager.pluginCommand(new String[]{"/plugin", "config", "set", "demo", "nope", "x"});
        assertTrue(unknown, unknown.contains("没有声明配置项 nope"));

        // 设置页那条路（桥的 saveConfig）：敏感项从这里进密钥库
        PluginConfigForm.Change change = new PluginConfigForm.Change();
        change.values.put("apiKey", SECRET);
        assertEquals("已保存 demo 的 1 项配置、清除 0 项", manager.pluginBridge().saveConfig("demo", change));
        assertFalse("保存结果不回显值", change.toString().contains(SECRET));
        String listedAgain = manager.pluginCommand(new String[]{"/plugin", "config", "demo"});
        assertTrue(listedAgain, listedAgain.contains("现在 已设置"));
        assertFalse("任何输出里都没有密钥", listedAgain.contains(SECRET));
        assertFalse(new String(Files.readAllBytes(PluginConfigStore.create(jar, true).file("demo")), StandardCharsets.UTF_8).contains(SECRET));
        manager.pluginCommand(new String[]{"/plugin", "reload"});
        SessionHandle late = manager.createSession("补齐之后");
        assertTrue("补齐之后重载：技能装载上", hasSkill(late, "greet"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "health", "demo"}).endsWith("健康"));

        // 清除非敏感项、抹掉全部：又变回不装载
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "config", "unset", "demo", "baseUrl"}).startsWith("已清除 demo 的 baseUrl"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "config", "purge", "demo"}).startsWith("已清除插件 demo 的配置"));
        assertFalse(Files.exists(PluginConfigStore.create(jar, true).file("demo")));
        assertFalse(hasSkill(manager.createSession("抹掉之后"), "greet"));
        String ghost = manager.pluginCommand(new String[]{"/plugin", "config", "ghost"});
        assertTrue(ghost, ghost.startsWith("未安装: ghost"));
        assertTrue(manager.pluginCommand(new String[]{"/plugin", "config"}).startsWith("用法: /plugin config <插件名>"));
    }

    @Test public void theSettingsPageModelCarriesMetadataButNoSensitiveValue() throws Exception {
        install();
        manager.activateSession(manager.createSession("x"));
        PluginConfigForm.Model model = manager.pluginBridge().configForm("demo");
        assertNotNull(model);
        assertNull("敏感项的当前值不进表单数据", model.current.get("apiKey"));
        assertEquals("http://default/", model.current.get("baseUrl"));
        assertEquals("未设置", model.status.get("apiKey"));
        assertTrue(model.problem, model.problem.startsWith("插件 demo 缺少必填配置: apiKey"));

        // 存了密钥之后：状态变成已设置，模型里仍然没有密钥的值
        PluginConfigForm.Change change = new PluginConfigForm.Change();
        change.values.put("apiKey", SECRET);
        manager.pluginBridge().saveConfig("demo", change);
        PluginConfigForm.Model after = manager.pluginBridge().configForm("demo");
        assertEquals("已设置", after.status.get("apiKey"));
        assertFalse(after.current.containsKey("apiKey"));
        assertNull(after.problem);
        assertEquals("失败：插件 ghost 没有声明用户配置，或它的声明读不出来", manager.pluginBridge().saveConfig("ghost", change));
    }

    @Test public void aPluginWithoutUserConfigHasNothingToConfigure() throws Exception {
        install();
        manager.activateSession(manager.createSession("x"));
        assertEquals("插件 plain 没有声明用户配置（userConfig）", manager.pluginCommand(new String[]{"/plugin", "config", "plain"}));
        assertNull("设置页不给它表单", manager.pluginBridge().configForm("plain"));
        com.minion.gui.plugin.PluginBridge.Row plain = null, demo = null;
        for (com.minion.gui.plugin.PluginBridge.Row row : manager.pluginBridge().rows()) {
            if (row.name.equals("plain")) plain = row;
            if (row.name.equals("demo")) demo = row;
        }
        assertFalse("没声明 userConfig 的插件：行上没有「配置…」", plain.userConfig);
        assertTrue(plain.healthy);
        assertTrue("声明了的才有", demo.userConfig);
        assertFalse("健康检查一栏说明缺什么", demo.healthy);
        assertTrue(demo.health.contains("缺少必填配置: apiKey"));
        assertTrue("没有配置文件、没有密钥", PluginConfigStore.create(jar, true).stored("plain").values.isEmpty());
    }
}
