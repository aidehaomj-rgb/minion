package com.minion.core.plugins;

import com.minion.core.security.ProjectTrustStore;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 已启用且健康的插件装载 skills/commands/agents 资料级能力。
 * hooks/MCP/LSP/statusLine 尚无执行接线，无论信任状态均明确展示为不支持且不会执行。
 */
public final class PluginLoader {

    public static final class Runtime {
        public final List<Skill> skills = new ArrayList<Skill>();
        public final List<PluginCommand> commands = new ArrayList<PluginCommand>();
        public final List<com.minion.core.agent.AgentDefinitions.Definition> agents =
                new ArrayList<com.minion.core.agent.AgentDefinitions.Definition>();
        public final List<String> unsupportedCapabilities = new ArrayList<String>();
        public final List<String> loadIssues = new ArrayList<String>();
        /** 兼容旧调用方；插件声明不再提供误导性的“信任后即可执行”入口。 */
        public final List<String> pendingTrust = new ArrayList<String>();
    }

    public static final class PluginCommand {
        public final String plugin;
        public final String name;
        public final String promptBody;

        PluginCommand(String plugin, String name, String promptBody) {
            this.plugin = plugin;
            this.name = name;
            this.promptBody = promptBody;
        }
    }

    private final PluginInstaller installer;

    public PluginLoader(PluginInstaller installer, ProjectTrustStore trustStore) {
        this.installer = installer;
    }

    public Runtime loadEnabled() {
        Runtime out = new Runtime();
        for (PluginInstaller.Installed installed : installer.installed()) {
            if (!installed.enabled) continue;
            PluginInstaller.Health health = installer.health(installed.name);
            if (!health.healthy()) {
                out.loadIssues.add(health.text());
                continue;
            }
            Path dir = installed.cacheDir;
            loadSkills(installed, dir, out);
            loadCommands(installed, dir, out);
            loadAgents(dir, out);
            collectUnsupportedCapabilities(installed, dir, out);
        }
        return out;
    }

    private void loadSkills(PluginInstaller.Installed installed, Path dir, Runtime out) {
        Path skills = dir.resolve("skills");
        if (!Files.isDirectory(skills)) return;
        SkillManager.ScanResult scan = SkillManager.scanTree(skills, 4, 64);
        for (Skill s : scan.skills)
            out.skills.add(new Skill(s.name, s.description, s.instructions, s.file,
                    Skill.SOURCE_PLUGIN, s.whenToUse, s.allowedTools, s.argumentHint,
                    s.arguments, s.model, s.version, s.disableModelInvocation, s.userInvocable,
                    s.context, s.agent, s.paths));
    }

    private void loadCommands(PluginInstaller.Installed installed, Path dir, Runtime out) {
        Path commands = dir.resolve("commands");
        if (!Files.isDirectory(commands)) return;
        try (DirectoryStream<Path> files = DirectoryStreamUtil.markdown(commands)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                name = name.substring(0, name.length() - 3);
                String body = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                out.commands.add(new PluginCommand(installed.name, name, body));
            }
        } catch (Exception e) {
            out.loadIssues.add(installed.name + " commands 读取失败: " + e.getMessage());
        }
    }

    private void loadAgents(Path dir, Runtime out) {
        Path agents = dir.resolve("agents");
        if (!Files.isDirectory(agents)) return;
        try (DirectoryStream<Path> files = DirectoryStreamUtil.markdown(agents)) {
            for (Path file : files) {
                com.minion.core.agent.AgentDefinitions.Definition definition =
                        com.minion.core.agent.AgentDefinitions.parse(file);
                if (definition != null) out.agents.add(definition);
            }
        } catch (Exception e) {
            out.loadIssues.add("agents 读取失败: " + e.getMessage());
        }
    }

    private void collectUnsupportedCapabilities(PluginInstaller.Installed installed, Path dir, Runtime out) {
        try {
            PluginManifest m = PluginManifest.load(dir);
            for (String command : m.hookCommands)
                out.unsupportedCapabilities.add(installed.name + " hook → 当前不支持，不会执行: " + command);
            for (java.util.Map.Entry<String, com.google.gson.JsonObject> e : m.mcpServers.entrySet())
                out.unsupportedCapabilities.add(installed.name + " mcp:" + e.getKey() + " → 当前不支持，不会连接或执行");
            for (java.util.Map.Entry<String, String> e : m.lspServers.entrySet())
                out.unsupportedCapabilities.add(installed.name + " lsp:" + e.getKey() + " → 当前不支持，不会启动");
            if (m.statusLine != null && !m.statusLine.isEmpty())
                out.unsupportedCapabilities.add(installed.name + " statusLine → 当前不支持，不会执行: " + m.statusLine);
        } catch (Exception e) {
            out.loadIssues.add(installed.name + " manifest 读取失败: " + e.getMessage());
        }
    }

    public PluginInstaller installer() { return installer; }

    /** 保留 JDK 8 编译器对泛型 DirectoryStream 的清晰推断。 */
    private static final class DirectoryStreamUtil {
        static DirectoryStream<Path> markdown(Path dir) throws java.io.IOException {
            return Files.newDirectoryStream(dir, "*.md");
        }
    }
}
