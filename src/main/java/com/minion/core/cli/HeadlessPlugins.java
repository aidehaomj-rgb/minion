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
 * 插件命令在无界面模式下没有分发入口：装载结果里带着它们（/plugin list 之类可以列出来），但没人分发，用不了。技能的 paths 条件激活与界面同一份（SkillActivation）；
 * 技能里的内联 shell 要审批界面，无界面不装执行器、不执行。
 *
 * <p>用户配置（能力补齐 WP16）：和界面读同一份（{@link com.minion.core.plugins.PluginConfigStore}）。配置不齐的插件整包不装载，
 * 原因记在 {@link PluginLoader.Runtime#unconfiguredPlugins}——HeadlessRunner 据此明确报错。
 */
final class HeadlessPlugins {
    private final Config config;
    private final Path jarDir;
    private final List<Path> extraDirs;
    /**
     * 复核用的信任库；复核关闭 = null。每次生效（初次装配、reload_plugins）之前都重新读一遍
     * （2026-12-09 审计 P1 #17）：这个进程启动之后，界面上可能批准了新的可执行能力、也可能撤销了旧的。
     * 以前只在构造时读一次，reload_plugins 看到的还是进程启动那一刻的批准状态。这里只读不写，所以不取 shared 实例
     */
    private volatile ProjectTrustStore trust;
    private final boolean review;
    private final PluginInstaller installer;
    private final ScriptToolRunner runner;
    /** 内置工具插件（与界面同一个 tools.json；attach 时建一次，子代理的注册表共用它的启用状态） */
    private ToolPluginManager builtins;
    /** 盯着的 MCP 管理器与它的监听（SDK 双向模式）：连接完成 / 工具表变了，把插件托管服务器的工具补进会话的注册表 */
    private McpManager watched;
    private McpManager.Listener watcher;

    private HeadlessPlugins(Config config, Path jarDir, List<String> pluginDirs) {
        this.config = config;
        this.jarDir = jarDir;
        this.extraDirs = new ArrayList<Path>();
        if (pluginDirs != null) for (String dir : pluginDirs)
            if (dir != null && !dir.trim().isEmpty()) extraDirs.add(Paths.get(dir.trim()));
        this.review = config.trustStoreEnabled();
        this.trust = review ? ProjectTrustStore.load(jarDir) : null;
        // WP16：用户配置的存储和界面是同一份（<程序目录>/.minion/plugins/config + 密钥库）；密钥库模式按配置来
        this.installer = new PluginInstaller(jarDir, new PluginMarketplace(jarDir), config.pluginsRequireSignature(),
                config.secretStoreV2());
        this.runner = new ScriptToolRunner(new PythonRuntime(config.pythonPath()),
                com.minion.core.tools.BashTool::findGitBashPublic, config.pluginsScriptToolsFullHostEnv());
    }

    /** WP15：无界面这边脚本工具的子进程是不是继承宿主的全部环境（和界面读的是同一个配置键 plugins.scriptTools.fullHostEnv） */
    boolean scriptToolsInheritFullHostEnv() { return runner.inheritsFullHostEnv(); }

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
     * （受 --allowedTools 约束；不在这次装载结果里的一律摘掉），已批准的托管 MCP 登记、其余注销，
     * 托管服务器的工具进会话的注册表（连上以后补；受 --allowedTools 约束）。
     * reload_plugins 与初次装配都走这里。
     */
    PluginLoader.Runtime apply(AgentLoop loop, Workspace workspace, Path tmpDir, List<String> allowedTools, McpManager mcp) {
        // 先重读信任库再装载：界面上批准 / 撤销过的，这次重载要按现在的批准状态算
        if (review) trust = ProjectTrustStore.load(jarDir);
        PluginLoader.Runtime runtime = load();
        // 条件技能（paths）与嵌套 .minion/skills 的发现：与界面同一份 SkillActivation（2026-12-13 WP2）。
        // 以前这里把全部技能（含带 paths 的条件技能）无条件放进清单，也不建激活器，子目录里的技能发现不了。
        // 每次 apply 都给完整快照（重载时重新合并）：没激活的条件技能不在 loop.allSkills() 里，拿它当输入会弄丢
        java.util.List<com.minion.core.skills.Skill> skills = mergedSkills(workspace, runtime);
        loop.skillsExtended = config.skillsExtendedEnabled();
        if (loop.skillsExtended)
            com.minion.core.skills.SkillActivation.install(loop, skills, workspace.workDir(),
                    com.minion.core.skills.SkillActivation.workspaceIgnoreScope(workspace));
        else {
            loop.setAllSkills(skills);
            com.minion.core.skills.SkillActivation.disable(loop);
        }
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
                mcp.registerManaged(managed.server, managed.spec, managed.trustStore, managed.permissionSpec, managed.overlay);
                mcp.ensureConnectedAsync(managed.server.name);
            }
            for (com.minion.core.mcp.McpServer s : mcp.allServers())
                if (s.name.startsWith(McpManager.MANAGED_PREFIX) && !keep.contains(s.name)
                        && mcp.unregisterManaged(s.name)) removeMcpTools(registry, s.name);
            // 以前到“连接”就为止了：工具没进注册表，模型根本看不到插件带出来的 MCP 工具
            // （2026-12-09 审计 P1 #17）。与界面同一口径：已经连上的当场补，之后连上的经监听补
            watchMcp(mcp, loop, allowedTools, !config.mcpConfirmSkip());
            for (com.minion.core.mcp.McpServer s : mcp.allServers())
                if (keep.contains(s.name) && s.state == com.minion.core.mcp.McpServer.State.CONNECTED)
                    syncMcpTools(registry, s, mcp, allowedTools, !config.mcpConfirmSkip(), config);
        }
        return runtime;
    }

    /** 只盯一个管理器：换了就把旧监听摘掉，免得重载一次多挂一个 */
    private void watchMcp(final McpManager mcp, final AgentLoop loop, final List<String> allowedTools,
            final boolean confirm) {
        if (watched == mcp) return;
        if (watched != null && watcher != null) watched.removeListener(watcher);
        watched = mcp;
        watcher = new McpManager.Listener() {
            @Override public void onStateChanged(com.minion.core.mcp.McpServer server) {
                if (!server.name.startsWith(McpManager.MANAGED_PREFIX)) return;   // 只管插件托管的服务器
                if (mcp.isManaged(server.name)) syncMcpTools(loop.registry(), server, mcp, allowedTools, confirm,
                        loop.confirmGate().config());
                else removeMcpTools(loop.registry(), server.name);   // 已注销：留着的话模型看到的工具点下去只会报错
            }
        };
        mcp.addListener(watcher);
    }

    /**
     * 一个托管服务器的工具与注册表对齐（与界面 ToolAssembler.registerMcpTools 同一套规则）：
     * 服务器已经不再公布的摘掉；名字被内置工具或别的服务器占着的改用 mcp__&lt;server&gt;__&lt;tool&gt;，
     * 连这个名字也被占才跳过。不在 --allowedTools 里的不注册
     */
    private static void syncMcpTools(ToolRegistry registry, com.minion.core.mcp.McpServer server, McpManager mcp,
            List<String> allowedTools, boolean confirm, final com.minion.core.config.Config config) {
        boolean connected = server.state == com.minion.core.mcp.McpServer.State.CONNECTED;
        Set<String> advertised = new HashSet<String>();
        if (connected)
            for (com.minion.core.mcp.McpToolInfo info : server.tools)
                advertised.add(info.name.toLowerCase(java.util.Locale.ROOT));
        for (Tool tool : registry.all())
            if (tool instanceof com.minion.core.tools.mcp.McpProxyTool
                    && server.name.equals(((com.minion.core.tools.mcp.McpProxyTool) tool).serverName())
                    && !advertised.contains(((com.minion.core.tools.mcp.McpProxyTool) tool).remoteName()
                            .toLowerCase(java.util.Locale.ROOT)))
                registry.remove(tool.name());
        if (!connected) return;
        for (com.minion.core.mcp.McpToolInfo info : server.tools) {
            Tool exist = registry.get(info.name);
            boolean ours = exist instanceof com.minion.core.tools.mcp.McpProxyTool
                    && server.name.equals(((com.minion.core.tools.mcp.McpProxyTool) exist).serverName());
            String name = exist == null || ours ? info.name
                    : com.minion.core.tools.mcp.McpProxyTool.prefixedName(server.name, info.name);
            if (!allowed(info.name, allowedTools) && !allowed(name, allowedTools)) continue;
            Tool taken = registry.get(name);
            if (taken == null || (taken instanceof com.minion.core.tools.mcp.McpProxyTool
                    && server.name.equals(((com.minion.core.tools.mcp.McpProxyTool) taken).serverName())))
                registry.register(new com.minion.core.tools.mcp.McpProxyTool(mcp, server.name, info, confirm, name,
                        config == null ? null : config.mcpReadonlyTrustFilePath(), server,
                        () -> config == null ? "" : config.mcpTrustedConcurrencyServers()));
        }
    }

    /** 某个 MCP 服务器的工具从注册表里摘掉 */
    private static void removeMcpTools(ToolRegistry registry, String serverName) {
        for (Tool tool : registry.all())
            if (tool instanceof com.minion.core.tools.mcp.McpProxyTool
                    && serverName.equals(((com.minion.core.tools.mcp.McpProxyTool) tool).serverName()))
                registry.remove(tool.name());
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
        if (!runtime.unconfiguredPlugins.isEmpty()) {
            // WP16：用户配置不齐的插件整包没装载——单独说一遍，宿主不用从一堆跳过项里找
            if (sb.length() > 0) sb.append("；");
            sb.append("这些已启用的插件因为用户配置不齐没有装载: ").append(String.join("；", runtime.unconfiguredPlugins));
        }
        if (!runtime.pendingTrust.isEmpty()) {
            if (sb.length() > 0) sb.append("；");
            sb.append("headless 没有审批界面，这些可执行能力未获批准、不会执行: ").append(String.join("；", runtime.pendingTrust));
        }
        return sb.toString();
    }
}
