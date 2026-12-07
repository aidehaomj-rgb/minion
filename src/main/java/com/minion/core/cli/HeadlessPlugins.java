package com.minion.core.cli;

import com.minion.core.agent.AgentLoop;
import com.minion.core.config.Config;
import com.minion.core.mcp.McpManager;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginLoader;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.ScriptPluginTool;
import com.minion.core.plugins.ScriptToolDeclaration;
import com.minion.core.plugins.ScriptToolRunner;
import com.minion.core.security.ProjectTrustStore;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.plugin.ToolStore;
import com.minion.core.tools.python.PythonRuntime;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Headless 的插件装配（2026-12-07 内网效能升级 W8）：无界面执行（-p / SDK 双向）与界面看到同一份插件——
 * <ul>
 *   <li>内置工具插件：按 tools.json 的启用状态注册（与界面同一个 ToolPluginManager）；</li>
 *   <li>默认已启用的包插件：读安装记录，与界面一样装载；</li>
 *   <li>{@code --plugin-dir <目录>}（可重复）：不经安装器直接装载的插件目录——目录本身是一个插件包，
 *       或者它的每个子目录是；包结构 / integrity / 签名的口径与安装的一样。</li>
 * </ul>
 * 没有审批界面：Hook / MCP / 脚本工具只续用界面上批准过的指纹，没批准的不执行、不连接（记在 pendingTrust 里）。
 * 插件命令在无界面模式下没有分发入口，不装载。
 */
final class HeadlessPlugins {
    private final Config config;
    private final Path jarDir;
    private final List<Path> extraDirs;
    /** 复核用的信任库；复核关闭 = null */
    private final ProjectTrustStore trust;
    private final boolean review;
    private final PluginInstaller installer;
    private final ScriptToolRunner runner;
    /** 内置工具插件（与界面同一个 tools.json；attach 时建一次，子代理的注册表共用它的启用状态） */
    private ToolPluginManager builtins;

    private HeadlessPlugins(Config config, Path jarDir, List<String> pluginDirs) {
        this.config = config;
        this.jarDir = jarDir;
        this.extraDirs = new ArrayList<Path>();
        if (pluginDirs != null) for (String dir : pluginDirs)
            if (dir != null && !dir.trim().isEmpty()) extraDirs.add(Paths.get(dir.trim()));
        this.review = config.trustStoreEnabled();
        this.trust = review ? ProjectTrustStore.load(jarDir) : null;
        this.installer = new PluginInstaller(jarDir, new PluginMarketplace(jarDir), config.pluginsRequireSignature());
        this.runner = new ScriptToolRunner(new PythonRuntime(config.pythonPath()),
                com.minion.core.tools.BashTool::findGitBashPublic);
    }

    /**
     * 装配：内置工具插件当场注册进注册表（受 --allowedTools 约束，可见性由启用状态判定），
     * 返回的实例负责包插件的装载与应用。
     */
    static HeadlessPlugins attach(Config config, Path jarDir, List<String> pluginDirs, ToolRegistry registry,
            Workspace workspace, ConfirmGate gate, List<String> allowedTools) {
        HeadlessPlugins out = new HeadlessPlugins(config, jarDir, pluginDirs);
        out.builtins = new ToolPluginManager(ToolStore.load(jarDir,
                com.minion.core.security.SecretStore.shared(jarDir, config.secretStoreV2()), config.credentialsProtect()));
        out.builtinsInto(registry, workspace, gate, allowedTools);
        return out;
    }

    /** 把内置工具插件注册进一份注册表（子代理的注册表也用它：同一个 ToolPluginManager，启用状态同步） */
    void builtinsInto(ToolRegistry registry, Workspace workspace, ConfirmGate gate, List<String> allowedTools) {
        ToolContext context = new ToolContext(workspace, null, System.getProperty("java.io.tmpdir"), gate, config);
        for (ToolPlugin plugin : builtins.plugins())
            for (Tool tool : plugin.createTools(context))
                if (allowed(tool.name(), allowedTools)) registry.register(plugin.id(), tool);
        registry.setGate(builtins);
    }

    private static boolean allowed(String tool, List<String> allowedTools) {
        if (allowedTools == null || allowedTools.isEmpty()) return true;
        for (String candidate : allowedTools) if (candidate.trim().equals(tool)) return true;
        return false;
    }

    /** 装载一次：已启用的已安装插件 + --plugin-dir 指定的目录 */
    PluginLoader.Runtime load() {
        PluginLoader loader = new PluginLoader(installer, review ? trust : null, review);
        PluginLoader.Runtime runtime = loader.loadEnabled();
        for (Path dir : extraDirs) {
            if (Files.isRegularFile(dir.resolve(".minion-plugin").resolve("plugin.json"))) {
                loader.loadDir(dir, runtime);
                continue;
            }
            List<Path> children = new ArrayList<Path>();
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                    for (Path child : stream)
                        if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                                && !child.getFileName().toString().startsWith(".")
                                && Files.isRegularFile(child.resolve(".minion-plugin").resolve("plugin.json")))
                            children.add(child);
                } catch (java.io.IOException unreadable) {
                    runtime.loadIssues.add("--plugin-dir 目录读取失败: " + dir + "（" + unreadable.getMessage() + "）");
                }
            for (Path child : children) loader.loadDir(child, runtime);
            if (!Files.isRegularFile(dir.resolve(".minion-plugin").resolve("plugin.json")) && children.isEmpty()
                    && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
                runtime.loadIssues.add("--plugin-dir 目录不存在: " + dir);
        }
        return runtime;
    }

    /**
     * 把装载结果用到会话上并返回它：技能与子代理定义进会话，已批准的插件 Hook 附上，已批准的脚本工具注册
     * （受 --allowedTools 约束；不在这次装载结果里的一律摘掉），已批准的托管 MCP 登记、其余注销。
     * reload_plugins 与初次装配都走这里。
     */
    PluginLoader.Runtime apply(AgentLoop loop, Workspace workspace, Path tmpDir, List<String> allowedTools, McpManager mcp) {
        PluginLoader.Runtime runtime = load();
        loop.setAllSkills(mergedSkills(workspace, runtime));
        loop.setPluginAgentDefinitions(runtime.agents);
        loop.ccHookSystem().attachPluginHooks(runtime.hooks);
        ToolRegistry registry = loop.registry();
        Set<ScriptToolDeclaration> live = new HashSet<ScriptToolDeclaration>(runtime.tools);
        for (Tool tool : registry.all())
            if (tool instanceof ScriptPluginTool && !live.contains(((ScriptPluginTool) tool).declaration()))
                registry.remove(tool.name());
        Set<String> present = new HashSet<String>();
        for (Tool tool : registry.all()) present.add(tool.name());
        for (ScriptToolDeclaration d : runtime.tools)
            if (!present.contains(d.toolName) && allowed(d.toolName, allowedTools))
                registry.register(new ScriptPluginTool(d, review ? trust : null,
                        config.pluginsScriptToolsReadOnlySkipConfirm(), runner, workspace, tmpDir));
        if (mcp != null) {
            Set<String> keep = new HashSet<String>();
            for (PluginLoader.ManagedMcp managed : runtime.mcpServers) {
                keep.add(managed.server.name);
                mcp.registerManaged(managed.server, managed.spec, managed.trustStore, managed.permissionSpec);
                mcp.ensureConnectedAsync(managed.server.name);
            }
            for (com.minion.core.mcp.McpServer s : mcp.allServers())
                if (s.name.startsWith(McpManager.MANAGED_PREFIX) && !keep.contains(s.name)) mcp.unregisterManaged(s.name);
        }
        return runtime;
    }

    /**
     * 会话能看到的全集（2026-12-07 W10 以前这里只有插件技能：工作区 {@code skills/} 下的项目技能无界面模式看不到，
     * Skill 工具等于摆设，{@code eval skill} 也无从评起）：工作区里的项目技能（与界面同一套扫描）在前，
     * 插件技能并上、同名不覆盖。内置技能不带——它们是照着界面的工具面写的。
     */
    private List<com.minion.core.skills.Skill> mergedSkills(Workspace workspace, PluginLoader.Runtime runtime) {
        com.minion.core.skills.SkillSet project = new com.minion.core.skills.SkillSet(
                new ArrayList<com.minion.core.skills.Skill>());
        return com.minion.core.skills.SkillSet.withExtra(project.resolve(workspace.workDir()), runtime.skills).skills;
    }

    /** 装载结果里给 reload_plugins 回报的一句话（装载问题与待批准项；没有 = 空串） */
    static String describe(PluginLoader.Runtime runtime) {
        StringBuilder sb = new StringBuilder();
        if (!runtime.loadIssues.isEmpty()) sb.append("装载时跳过: ").append(String.join("；", runtime.loadIssues));
        if (!runtime.pendingTrust.isEmpty()) {
            if (sb.length() > 0) sb.append("；");
            sb.append("headless 没有审批界面，这些可执行能力未获批准、不会执行: ").append(String.join("；", runtime.pendingTrust));
        }
        return sb.toString();
    }
}
