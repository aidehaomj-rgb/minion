package com.minion.gui.session;

import com.google.gson.Gson;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentRuntime;
import com.minion.core.agent.TaskState;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.agent.TitleGenerator;
import com.minion.core.checkpoint.CheckpointStore;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.config.ModelManager;
import com.minion.core.config.WorkspaceConfig;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.config.WorkspacePaths;
import com.minion.core.context.ContextManager;
import com.minion.core.context.TokenCounter;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.Message;
import com.minion.core.mcp.McpManager;
import com.minion.core.mcp.McpServer;
import com.minion.core.mcp.McpToolInfo;
import com.minion.core.security.SecretStore;
import com.minion.core.tools.mcp.McpProxyTool;
import com.minion.core.skills.Skill;
import com.minion.core.skills.SkillSet;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ApplyPatchTool;
import com.minion.core.tools.EditTool;
import com.minion.core.tools.GlobTool;
import com.minion.core.tools.GrepTool;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.MultiEditTool;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.WebFetchTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.WriteTool;
import com.minion.core.tools.plugin.ToolContext;
import com.minion.core.tools.plugin.ToolPlugin;
import com.minion.core.tools.plugin.ToolPluginManager;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.checkpoint.CheckpointTool;
import com.minion.core.tools.data.ExcelTool;
import com.minion.core.tools.data.DatabaseTool;
import com.minion.core.tools.data.DocumentTool;
import com.minion.core.tools.data.TextProcessTool;
import com.minion.core.tools.data.SqliteTool;
import com.minion.core.tools.dev.BuildTool;
import com.minion.core.tools.dev.FilesTool;
import com.minion.core.tools.dev.GitTool;
import com.minion.core.tools.dev.ProcessTool;
import com.minion.core.tools.dev.ProjectTool;
import com.minion.core.tools.knowledge.KnowledgeTool;
import com.minion.core.tools.context.ContextTool;
import com.minion.core.tools.context.MemoryTool;
import com.minion.core.tools.python.PythonRuntime;
import com.minion.core.tools.python.PythonTool;
import com.minion.core.tools.system.DiagnosticsTool;
import com.minion.core.tools.system.LogsTool;
import com.minion.core.tools.system.OpenUrlTool;
import com.minion.core.tools.system.UpdateTool;
import com.minion.core.tools.security.PermissionTool;
import com.minion.core.tools.security.SecretsTool;
import com.minion.core.tools.skills.SkillAdminTool;
import com.minion.gui.command.CommandDispatcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 插件中心（W17 从 SessionManager 拆出）：插件读取 / 应用 / 重载、插件 hook 附着、MCP 提示派发、
 * 插件与可执行文件的审批、插件贡献、技能评测命令、诊断与统计文本。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class PluginCenter {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    PluginCenter(SessionManager manager) { this.manager = manager; }

    /**
     * §7.2 装载已启用插件（构造期与 /plugin reload 调用）：刷新技能 / 子代理 / 命令 / Hook 快照并失效技能缓存。
     * 技能与子代理定义换一份快照（版本号加一）：新会话按它装，已打开的会话在下一轮开始前自己跟上（W8）；
     * 命令每次分发时取、Hook 当场附到已打开的会话上、托管 MCP 与脚本工具当场登记、注销——这几类重载后对所有会话立即生效。
     * Hook / MCP 要先过 §10.9 信任复核（W6）：没批准的不执行、不连接，记在 Runtime.pendingTrust 里等 /plugin approve。
     * 返回这次的装载结果；装载本身失败返回 null。
     *
     * <p>分两步（2026-12-07 W9）：{@link SessionManager#readPlugins()} 只扫盘、不碰会话，可以放后台线程；
     * {@link SessionManager#applyPlugins} 才对各会话生效，要在界面线程上调用。
     */
    public com.minion.core.plugins.PluginLoader.Runtime loadPlugins() {
        return applyPlugins(readPlugins());
    }

    /** 扫盘装载已启用的插件：纯文件 I/O，不碰任何会话、不弹提示（设置页把它放在后台线程上跑，W9） */
    SessionManager.PluginLoad readPlugins() {
        try {
            com.minion.core.plugins.PluginMarketplace marketplace =
                    new com.minion.core.plugins.PluginMarketplace(manager.jarDir);
            com.minion.core.plugins.PluginInstaller installer =
                    new com.minion.core.plugins.PluginInstaller(manager.jarDir, marketplace, manager.config.pluginsRequireSignature(),
                            manager.config.secretStoreV2());
            boolean review = manager.config.trustStoreEnabled();
            // 与 MCP 闸门、IDE 桥接共用同一个信任库实例：各持一份内存副本时，后批准的会把别人批准的条目覆盖掉
            com.minion.core.plugins.PluginLoader loader = new com.minion.core.plugins.PluginLoader(
                    installer, review ? com.minion.core.security.ProjectTrustStore.shared(manager.jarDir) : null, review);
            return new SessionManager.PluginLoad(loader, loader.loadEnabled(), null);
        } catch (Exception e) {
            return new SessionManager.PluginLoad(null, null, "插件装载失败: " + e.getMessage());
        }
    }

    /**
     * 把一次装载的结果对各会话生效（刷新各份快照、失效技能缓存、补给 Hook / 托管 MCP / 脚本工具、提示没批准的项）。
     * 命令线程、后台批准线程、界面线程都会调它（2026-12-09 审计 P1 #16）：整段串行，两次生效不交叉；
     * 快照版本号用 AtomicReference.updateAndGet 加一，两个线程同时生效也不会都写成同一个版本号——
     * 版本号没变的那次生效，会话是察觉不到的
     */
    synchronized com.minion.core.plugins.PluginLoader.Runtime applyPlugins(SessionManager.PluginLoad load) {
        if (load.error != null) {
            manager.notifyError(load.error);
            return null;
        }
        com.minion.core.plugins.PluginLoader loader = load.loader;
        com.minion.core.plugins.PluginLoader.Runtime runtime = load.runtime;
        try {
            final List<Skill> skills = runtime.skills.isEmpty() ? null : new ArrayList<Skill>(runtime.skills);
            final List<com.minion.core.agent.AgentDefinitions.Definition> agents =
                    new ArrayList<com.minion.core.agent.AgentDefinitions.Definition>(runtime.agents);
            manager.pluginSkills = skills;
            manager.pluginAgents = agents;
            manager.pluginCommandsSnapshotForCollaborator(Collections.unmodifiableList(
                    new ArrayList<com.minion.core.plugins.PluginLoader.PluginCommand>(runtime.commands)));
            manager.pluginHooks = Collections.unmodifiableList(
                    new ArrayList<com.minion.core.hooks.HookSystem.PluginHook>(runtime.hooks));
            manager.pluginScriptTools = Collections.unmodifiableList(
                    new ArrayList<com.minion.core.plugins.ScriptToolDeclaration>(runtime.tools));
            manager.pluginLoader = loader;
            manager.pluginRuntime = runtime;
            manager.invalidateSkillCache();   // 快照失效：下一会话并入新的插件技能（先清缓存再换版本号：换了版本号才建的会话不会再补刷）
            // 技能与子代理定义换了一版：已打开的会话下一轮开始前各自刷新（AgentLoop 比对版本号）
            manager.pluginSnapshot.updateAndGet(previous -> new com.minion.core.agent.PluginRuntimeSnapshot(
                    previous.version + 1, skills == null ? Collections.<Skill>emptyList() : skills, agents));
            java.util.Set<String> waiting = new java.util.LinkedHashSet<String>();
            for (com.minion.core.plugins.PluginLoader.Approval a : runtime.approvals)
                if (!a.approved && !com.minion.core.plugins.PluginLoader.Approval.KIND_PERMISSIONS.equals(a.kind))
                    waiting.add(a.plugin);
            if (!waiting.isEmpty() && !waiting.equals(new java.util.LinkedHashSet<String>(manager.pluginsAwaitingApproval)))
                manager.approvalNoticePending = true;   // 有新的待批准项：下一个新建的会话里提示一次
            manager.pluginsAwaitingApproval = new ArrayList<String>(waiting);
            attachPluginHooksToAllSessions();
            manager.toolAssembler.syncManagedMcp(runtime.mcpServers);
            manager.toolAssembler.syncScriptTools();
            if (!runtime.trustNotices.isEmpty())
                manager.notifyError("插件的可执行能力没有经过信任复核就启用了（trust.store.v2=false）: "
                        + runtime.trustNotices);
            if (!runtime.pendingTrust.isEmpty())
                manager.notifyError("插件声明了 Hook / MCP，批准之前不会执行或连接: " + runtime.pendingTrust
                        + "；用 /plugin approve <插件名> 查看并批准");
            if (!runtime.unsupportedCapabilities.isEmpty())
                manager.notifyError("插件包含当前不支持的声明（不会执行）: " + runtime.unsupportedCapabilities);
            // WP16：用户配置不齐的插件是整包没装载，不是「有条目被跳过」——那几句单独说一遍，下面不再重复
            List<String> others = new ArrayList<String>();
            for (String issue : runtime.loadIssues)
                if (!runtime.unconfiguredPlugins.contains(issue)) others.add(issue);
            if (!others.isEmpty())
                manager.notifyError("插件装载时有条目被跳过: " + others);
            if (!runtime.unconfiguredPlugins.isEmpty())
                manager.notifyError("插件因为用户配置不齐整包没有装载（补齐或停用它之前，它的技能、命令、Hook、MCP、脚本工具都不生效）: "
                        + runtime.unconfiguredPlugins + "；/plugin config <插件名> 查看缺什么，在设置页「插件与工具」里填写");
            return runtime;
        } catch (Exception e) {
            manager.notifyError("插件装载结果生效失败: " + e.getMessage());
            return null;
        }
    }

    /** 把已批准的插件 hook 附到所有已打开的会话上（清单变了就整体替换；正在执行的那一次跑完为止） */
    void attachPluginHooksToAllSessions() {
        final List<com.minion.core.hooks.HookSystem.PluginHook> hooks = manager.pluginHooks;
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                h.loop.ccHookSystem().attachPluginHooks(hooks);
            }
        }
    }

    /**
     * §3.7 二期 MCP prompts 命名空间命令：/{server}:{prompt} [参数] → 取提示展开为
     * prompt 发送（send 路径走完整管线）。返回 null=非 prompt 命令（含 server 前缀
     * 防命令冲突；找不到对应 server/prompt 时返回错误文本不静默）。
     */
    String dispatchMcpPrompt(SessionHandle h, String rest) {
        if (manager.mcp == null) return null;
        int colon = rest.indexOf(' ');
        String key = colon < 0 ? rest : rest.substring(0, colon);
        String args = colon < 0 ? "" : rest.substring(colon + 1).trim();
        int split = key.indexOf(':');
        if (split <= 0) return null;   // 无 server 前缀，不是 prompt 命令
        String server = key.substring(0, split);
        String prompt = key.substring(split + 1);
        if (server.isEmpty() || prompt.isEmpty()) return null;
        // 服务器名对不上任何已登记的 MCP 服务器：现在 /<名>:<命令> 也可能是插件命令（插件停用了、或写错了），
        // 照旧往下会报成“未连接”，把人引去查连接——这里直接说清楚是什么情况
        boolean knownServer = false;
        for (McpServer s : manager.mcp.allServers()) if (s.name.equals(server)) knownServer = true;
        if (!knownServer)
            return "没有名为 " + server + " 的 MCP 服务器，也不是已启用插件提供的命令（" + key + "）："
                    + "/plugin list 查看已启用的插件，/mcp 查看 MCP 服务器";
        try {
            java.util.Map<String, Object> arguments = new java.util.LinkedHashMap<String, Object>();
            if (!args.isEmpty()) arguments.put("input", args);
            String expanded = manager.mcp.getPrompt(server, prompt, arguments);
            manager.sessionDispatcher.send(h, expanded);
            return "已发送 MCP 提示 " + server + ":" + prompt + "（展开 " + expanded.length() + " 字符）";
        } catch (Exception e) {
            return "MCP 提示获取失败(" + server + ":" + prompt + "): " + e.getMessage()
                    + "——确认服务器已连接且支持 prompts";
        }
    }

    /**
     * §7.2 /plugin 命令处理（列表/安装/卸载/启停/回退/批准与撤销/市场管理）。
     * 装了、启停、回退、批准之后经 PluginControl 当场重载：命令、Hook、托管 MCP、脚本工具对所有已打开的会话
     * 立即生效；技能与子代理定义从各会话的下一轮起生效（W8）。
     */
    public String pluginCommand(String[] parts) {
        com.minion.core.plugins.PluginMarketplace marketplace =
                new com.minion.core.plugins.PluginMarketplace(manager.jarDir);
        com.minion.core.plugins.PluginInstaller installer =
                new com.minion.core.plugins.PluginInstaller(manager.jarDir, marketplace, manager.config.pluginsRequireSignature(),
                        manager.config.secretStoreV2());
        // 统一门面（W8）：内置工具插件与包插件的启停 / 装卸 / 回退 / 健康检查都从这里走，状态一变就重载。
        // 刚启用的插件要是带着没批准的 Hook / MCP，另起线程弹确认（界面线程上等不了确认卡）
        com.minion.core.plugins.PluginControl control = new com.minion.core.plugins.PluginControl(installer, manager.plugins)
                .onReload(focus -> reloadAfterChange(focus));
        String action = parts.length > 1 ? parts[1] : "list";
        if ("reload".equals(action)) {
            com.minion.core.plugins.PluginLoader.Runtime runtime = loadPlugins();
            return runtime == null ? "插件重载失败，详见错误提示" : "插件已重载：" + reloadSummary(runtime);
        }
        if ("approve".equals(action) || "revoke".equals(action)) {
            boolean approve = "approve".equals(action);
            if (parts.length < 3)
                return "用法: /plugin " + action + " <插件名|skill:技能名>"
                        + (approve ? "（查看它声明的 Hook / MCP / 脚本工具要执行什么，确认后批准）" : "（撤销对它可执行能力的批准）");
            if (parts[2].startsWith(com.minion.core.plugins.ScriptToolDeclaration.SKILL_KEY_PREFIX))
                return manager.toolAssembler.skillToolsCommand(parts[2].substring(
                        com.minion.core.plugins.ScriptToolDeclaration.SKILL_KEY_PREFIX.length()), approve);
            return approve ? approvePlugin(parts[2], installer) : revokePlugin(parts[2], installer);
        }
        if ("config".equals(action)) return pluginConfigCommand(parts, installer);
        if ("data".equals(action)) return pluginDataCommand(parts, installer);
        if ("health".equals(action)) {
            if (parts.length > 2) return control.health(parts[2]);
            StringBuilder report = new StringBuilder("插件健康检查：");
            java.util.List<String> reports = control.listAll();
            for (String health : reports) report.append(String.format("%n  %s", health));
            if (reports.isEmpty()) report.append("（无已安装插件）");
            return report.toString();
        }
        if ("list".equals(action)) {
            StringBuilder out = new StringBuilder("插件：");
            for (String health : control.builtinHealth()) out.append(String.format("%n  %s", health));
            java.util.List<com.minion.core.plugins.PluginInstaller.Installed> all = installer.installed();
            if (all.isEmpty()) out.append(String.format("%n  包插件：（无）"));
            com.minion.core.plugins.PluginLoader.Runtime runtime = manager.pluginRuntime;
            for (com.minion.core.plugins.PluginInstaller.Installed i : all) {
                out.append(String.format("%n  包 %s %s", installer.health(i.name).text(), i.cacheDir));
                if (runtime != null && i.enabled) out.append(contributionsOf(runtime, i.name, i.cacheDir));
            }
            out.append(String.format("%n本地市场："));
            out.append(manager.toolAssembler.skillToolsListing());
            java.util.List<com.minion.core.plugins.PluginMarketplace.Source> markets = marketplace.known();
            if (markets.isEmpty()) out.append("（无；/plugin market add <名> directory <路径> 或 add <名> git <内网git地址>）");
            for (com.minion.core.plugins.PluginMarketplace.Source s : markets) {
                out.append(String.format("%n  %s（%s）%s", s.name, s.type, s.location));
                for (com.minion.core.plugins.PluginManifest m : marketplace.listPlugins(s))
                    out.append(String.format("%n    - %s@%s %s", m.name, m.version, m.description));
            }
            if (runtime != null) {
                for (String capability : runtime.unsupportedCapabilities)
                    out.append(String.format("%n  不支持：%s", capability));
                if (!runtime.pendingTrust.isEmpty()) {
                    out.append(String.format("%n待批准的可执行能力（批准之前不执行、不连接）："));
                    for (String pending : runtime.pendingTrust) out.append(String.format("%n  %s", pending));
                }
            }
            return out.toString();
        }
        if ("install".equals(action) && parts.length > 2) return control.install(parts[2]);
        if ("uninstall".equals(action) && parts.length > 2) return control.uninstall(parts[2]);
        if (("enable".equals(action) || "disable".equals(action)) && parts.length > 2)
            return control.setEnabled(parts[2], "enable".equals(action));
        if ("rollback".equals(action) && parts.length > 2) return control.rollback(parts[2]);
        if ("market".equals(action)) {
            if ("add".equals(parts.length > 2 ? parts[2] : "") && parts.length > 5)
                return marketplace.add(parts[3], parts[4], parts[5]);
            if ("remove".equals(parts.length > 2 ? parts[2] : "") && parts.length > 3)
                return marketplace.remove(parts[3]);
            if ("update".equals(parts.length > 2 ? parts[2] : "") && parts.length > 3)
                return marketplace.update(parts[3]) + "（已安装的插件要跟到新版本用 /plugin install <名>）";
            return "用法: /plugin market add <名> <directory|git> <路径或内网URL>｜/plugin market update <名>｜/plugin market remove <名>";
        }
        return "用法: /plugin [list|health [名]|install <名|包.zip>|uninstall|enable|disable|rollback|approve|revoke|config|data|market ...]；"
                + "install 的参数是一个 .zip 文件时按离线包导入（离线市场没有登记也能装）；"
                + "config 管插件的用户配置（/plugin config <名> 查看它声明了哪些项、现在缺什么）；"
                + "data 管插件的数据目录（/plugin data 看有哪些、show <名>、purge <名> 清掉）；另见 /reload-plugins";
    }

    /**
     * /plugin config（能力补齐 WP16）：看一个插件声明了哪些用户配置、现在缺什么；非敏感项可以在这里存 / 清除；
     * purge 抹掉它的全部配置与密钥。敏感项的值不收——密钥不该进对话记录，只能在设置页「插件与工具」的「配置…」里填。
     * 存 / 清除之后当场重载，补齐了的插件这时装载上
     */
    String pluginConfigCommand(String[] parts, com.minion.core.plugins.PluginInstaller installer) {
        String action = parts.length > 2 ? parts[2] : "";
        boolean set = "set".equals(action), unset = "unset".equals(action);
        String usage = "用法: /plugin config <插件名>（它声明了哪些配置项、现在缺什么）"
                + "｜/plugin config set <插件名> <配置项> <值>（只收非敏感项）"
                + "｜/plugin config unset <插件名> <配置项>｜/plugin config purge <插件名>（抹掉它的全部配置与密钥）"
                + "；敏感项在设置页「插件与工具」里这个插件的「配置…」填，不要写进对话";
        if (action.isEmpty() || "set".equals(action) && parts.length < 6 || unset && parts.length < 5
                || "purge".equals(action) && parts.length < 4)
            return usage;
        String plugin = set || unset || "purge".equals(action) ? parts[3] : parts[2];
        com.minion.core.plugins.PluginInstaller.Installed installed = null;
        for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed())
            if (i.name.equals(plugin)) installed = i;
        if (installed == null) return "未安装: " + plugin + "（/plugin list 查看已安装的插件）";
        com.minion.core.plugins.PluginUserConfig schema;
        try {
            schema = com.minion.core.plugins.PluginManifest.load(installed.cacheDir).userConfigSchema();
        } catch (Exception unreadable) {
            return "插件 " + plugin + " 的 manifest 读不出来: " + unreadable.getMessage();
        }
        if (schema == null || schema.fields.isEmpty()) return "插件 " + plugin + " 没有声明用户配置（userConfig）";
        com.minion.core.plugins.PluginConfigStore store = installer.configStore();
        if (store == null) return "这里没有接入插件配置存储，管不了 " + plugin + " 的用户配置";
        try {
            if (set) {
                com.minion.core.plugins.PluginUserConfig.Field field = schema.fields.get(parts[4]);
                if (field == null) return "插件 " + plugin + " 没有声明配置项 " + parts[4] + "（/plugin config " + plugin + " 查看）";
                if (field.sensitive)
                    return "「" + field.key + "」是敏感配置项，不能写在对话里（密钥会留在对话记录里）。"
                            + "到设置页「插件与工具」里这个插件的「配置…」填写——值只进本机的密钥库";
                StringBuilder value = new StringBuilder(parts[5]);
                for (int i = 6; i < parts.length; i++) value.append(' ').append(parts[i]);
                store.set(plugin, schema, field.key, value.toString());
                return "已保存 " + plugin + " 的 " + field.key + reloadAfterChange(null);
            }
            if (unset) {
                boolean removed = store.unset(plugin, schema, parts[4]);
                return removed ? "已清除 " + plugin + " 的 " + parts[4] + reloadAfterChange(null)
                        : plugin + " 的 " + parts[4] + " 本来就没有存过值";
            }
            if ("purge".equals(action)) return store.purge(plugin, schema) + reloadAfterChange(null);
            return configListing(plugin, schema, store);
        } catch (Exception failed) {
            return failed.getMessage() == null ? failed.toString() : failed.getMessage();
        }
    }

    /**
     * /plugin data（能力补齐 WP16 第 5 条）：有哪些插件的数据目录、用了多少、能不能用；show 看一个的；purge 删掉一个的
     * （卸载了的插件留下的也能删）。删完当场重载——还启用着的插件这时拿到一个全新的目录
     */
    String pluginDataCommand(String[] parts, com.minion.core.plugins.PluginInstaller installer) {
        com.minion.core.plugins.PluginDataStore store = installer.dataStore();
        if (store == null) return "这里没有接入插件数据目录，管不了";
        String sub = parts.length > 2 ? parts[2] : "";
        String usage = "用法: /plugin data（有哪些数据目录）｜/plugin data show <插件名>｜/plugin data purge <插件名>（删掉它的数据目录）";
        java.util.Set<String> installed = new java.util.HashSet<String>();
        for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed()) installed.add(i.name);
        try {
            if (sub.isEmpty()) return store.listing(installed);
            if ("show".equals(sub) && parts.length == 4) return store.detail(parts[3], installed.contains(parts[3]));
            if ("purge".equals(sub) && parts.length == 4) {
                String plugin = parts[3];
                return (store.purge(plugin) ? store.purgedMessage(plugin) : com.minion.core.plugins.PluginDataStore.nothingToPurge(plugin)) + reloadAfterChange(null);
            }
            return usage;
        } catch (Exception failed) {
            return failed.getMessage() == null ? failed.toString() : failed.getMessage();
        }
    }

    /** /plugin config &lt;插件名&gt; 的清单：每个配置项的元数据与现在的状态。敏感项只说有没有设置，任何值都不显示 */
    static String configListing(String plugin, com.minion.core.plugins.PluginUserConfig schema,
            com.minion.core.plugins.PluginConfigStore store) throws IOException {
        StringBuilder out = new StringBuilder("插件 ").append(plugin).append(" 的用户配置（敏感项只显示有没有设置）：");
        Map<String, String> status = store.status(plugin, schema);
        for (com.minion.core.plugins.PluginUserConfig.Field f : schema.fields.values())
            out.append(String.format("%n  %s  %s：%s；%s", f.key, f.title, f.summary(),
                    f.description.isEmpty() ? "" : f.description + "；")).append("现在 ").append(status.get(f.key));
        String problem = store.problem(plugin, schema);
        out.append(String.format("%n现在的状态：%s", problem == null ? "配置可用，这个插件按这份配置装载" : problem));
        out.append(String.format("%n填写：设置页「插件与工具」里这个插件的「配置…」；非敏感项也可以用 /plugin config set "))
                .append(plugin).append(" <配置项> <值>");
        return out.toString();
    }

    /** 重载结果的数字说明（/plugin reload 与各变更命令共用） */
    static String reloadSummary(com.minion.core.plugins.PluginLoader.Runtime runtime) {
        StringBuilder sb = new StringBuilder("技能 " + runtime.skills.size() + "、子代理 " + runtime.agents.size()
                + "、命令 " + runtime.commands.size() + "、已批准的 Hook " + runtime.hooks.size()
                + "、已批准的 MCP 服务 " + runtime.mcpServers.size());
        if (!runtime.tools.isEmpty()) sb.append("、已批准的脚本工具 ").append(runtime.tools.size());
        if (!runtime.unconfiguredPlugins.isEmpty()) sb.append("；另有 ").append(runtime.unconfiguredPlugins.size())
                .append(" 个插件因为用户配置不齐整包没有装载（/plugin config <插件名> 查看缺什么）");
        if (!runtime.pendingTrust.isEmpty()) sb.append("；另有 ").append(runtime.pendingTrust.size())
                .append(" 项权限声明 / Hook / MCP / 脚本工具未获批准，不会执行（/plugin list 查看，/plugin approve <名> 批准）");
        sb.append("。命令、Hook、MCP、脚本工具对已打开的会话立即生效；技能与子代理定义从各会话的下一轮起生效");
        return sb.toString();
    }

    /** 装了 / 启停 / 回退之后重载，返回一句结果；刚启用的插件带着没批准的 Hook / MCP 时另起线程弹确认 */
    String reloadAfterChange(String focusPlugin) {
        com.minion.core.plugins.PluginLoader.Runtime runtime = loadPlugins();
        if (runtime == null) return "；插件重载失败，详见错误提示";
        StringBuilder sb = new StringBuilder("；已重载：").append(reloadSummary(runtime));
        if (focusPlugin != null) sb.append(requestApprovalInBackground(focusPlugin, runtime));
        return sb.toString();
    }

    static String approvalLines(List<com.minion.core.plugins.PluginLoader.Approval> approvals) {
        StringBuilder sb = new StringBuilder();
        for (com.minion.core.plugins.PluginLoader.Approval a : approvals)
            sb.append("  ").append(a.label).append(" — ").append(a.detail).append('\n');
        return sb.toString().replaceAll("\\n$", "");
    }

    /** 审批弹窗的正文：每项要执行什么，逐条列出（环境变量只列名字）。技能的脚本工具（skill:&lt;名&gt;）标题写「技能」 */
    static String approvalMessage(String plugin, List<com.minion.core.plugins.PluginLoader.Approval> approvals) {
        boolean skill = plugin.startsWith(com.minion.core.plugins.ScriptToolDeclaration.SKILL_KEY_PREFIX);
        StringBuilder sb = new StringBuilder(skill ? "技能可执行能力批准（§7.2 / §10.9）\n技能: "
                : "插件可执行能力批准（§7.2 / §10.9）\n插件: ").append(skill ? plugin.substring(
                        com.minion.core.plugins.ScriptToolDeclaration.SKILL_KEY_PREFIX.length()) : plugin)
                .append("\n下面这些能力获批后会执行本地命令、启动子进程或连接外部服务，请逐条核对：");
        for (int i = 0; i < approvals.size(); i++) {
            com.minion.core.plugins.PluginLoader.Approval a = approvals.get(i);
            sb.append("\n  ").append(i + 1).append(". ").append(a.label);
            sb.append("\n     ").append(a.detail);
        }
        sb.append("\n批准后指纹持久生效：命令、参数、环境变量、脚本内容任何一项变化都要重新批准。是否批准这 ")
                .append(approvals.size()).append(" 项？");
        return sb.toString();
    }

    static List<com.minion.core.plugins.PluginLoader.Approval> approvalsOf(
            com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin) {
        List<com.minion.core.plugins.PluginLoader.Approval> out = new ArrayList<com.minion.core.plugins.PluginLoader.Approval>();
        for (com.minion.core.plugins.PluginLoader.Approval a : runtime.approvals) if (a.plugin.equals(plugin)) out.add(a);
        return out;
    }

    /** 确认后把这几项的指纹落进信任库再做后续动作；拒绝则原样保持阻止。
     *  落盘的只认列清单时的那一份指纹（2026-12-09 审计 P1 #12）：以前 store.approve 按批准那一刻的磁盘内容重算，
     *  弹确认期间脚本被改过的话，用户没看过的那份新内容会被批准 */
    String approveExecutables(String key, String subject, List<com.minion.core.plugins.PluginLoader.Approval> approvals,
            com.minion.core.security.ProjectTrustStore store, SessionManager.ApprovalAction afterApprove) {
        if (manager.confirmUiForCollaborator().ask(approvalMessage(key, approvals)) != ConfirmUi.Decision.APPROVE)
            return "没有批准：" + subject + " 的 " + approvals.size() + " 项可执行能力不会执行或连接。"
                    + "以后要启用用 /plugin approve " + key;
        List<String> refused = new ArrayList<String>();
        int approved = 0;
        for (com.minion.core.plugins.PluginLoader.Approval a : approvals) {
            if (store.approveIfUnchanged(a.spec, a.listedFingerprint)) approved++;
            else refused.add(a.label);
        }
        String note = afterApprove == null ? null : afterApprove.run();
        String text = "已批准" + subject + " 的 " + approved + " 项可执行能力（指纹已落盘；命令、参数、环境变量、"
                + "脚本内容任何一项再变化都要重新批准）" + (note == null ? "" : note);
        if (!refused.isEmpty())
            text += "\n没有批准（列出来之后内容变了，或已无法核对；处理之后重新 /plugin approve " + key + " 核对）: "
                    + String.join("、", refused);
        return text;
    }

    /** /plugin approve <名>：列出它等待批准的能力并另起线程弹确认（界面线程上等不了确认卡） */
    String approvePlugin(String pluginName, com.minion.core.plugins.PluginInstaller installer) {
        boolean enabled = false;
        for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed())
            if (i.name.equals(pluginName)) enabled = i.enabled;
        if (!enabled) return "插件 " + pluginName + " 没有启用（" + installer.health(pluginName).text()
                + "）；先 /plugin enable " + pluginName;
        com.minion.core.plugins.PluginLoader.Runtime runtime = loadPlugins();
        if (runtime == null) return "插件装载失败，详见错误提示";
        List<com.minion.core.plugins.PluginLoader.Approval> all = approvalsOf(runtime, pluginName);
        if (all.isEmpty()) return "插件 " + pluginName + " 没有声明可执行能力（Hook / MCP / 脚本工具），不需要批准";
        List<com.minion.core.plugins.PluginLoader.Approval> pending = runtime.pendingApprovalsOf(pluginName);
        if (pending.isEmpty()) return "插件 " + pluginName + " 的可执行能力都已批准：\n" + approvalLines(all)
                + "\n要撤销用 /plugin revoke " + pluginName;
        String asking = requestApprovalInBackground(pluginName, runtime);
        return "插件 " + pluginName + " 有 " + pending.size() + " 项可执行能力等待批准：\n" + approvalLines(pending) + "\n"
                + (asking.isEmpty() ? "" : asking.substring(1));
    }

    /**
     * 另起线程弹确认（界面线程上等不了确认卡）：批准则把这几项的指纹写进信任库、再做后续动作；拒绝则原样保持阻止。
     * 结果回到当前会话的系统行。返回一句说明，没有待批准项返回空串。
     *
     * @param key 批准命令里怎么写它：插件名，或 skill:&lt;技能名&gt;
     */
    String askApprovalInBackground(final String key,
            final List<com.minion.core.plugins.PluginLoader.Approval> pending,
            final com.minion.core.security.ProjectTrustStore store, final String subject, final SessionManager.ApprovalAction afterApprove) {
        if (pending.isEmpty()) return "";
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                String outcome = approveExecutables(key, subject, pending, store, afterApprove);
                SessionHandle view = manager.currentSession;
                if (view != null && view.isLoaded()) view.controller.onSystem(outcome);
                else manager.notifyError(outcome);
            }
        }, "minion-plugin-approve-" + key.replace(':', '-'));
        t.setDaemon(true);
        t.start();
        return "；它的 " + pending.size() + " 项可执行能力正在请求批准，批准之前不会执行";
    }

    /** 刚启用的插件有没批准的可执行能力时，另起线程弹确认，返回一句说明；没有就返回空串 */
    String requestApprovalInBackground(String plugin, com.minion.core.plugins.PluginLoader.Runtime runtime) {
        return askApprovalInBackground(plugin, runtime.pendingApprovalsOf(plugin),
                com.minion.core.security.ProjectTrustStore.shared(manager.jarDir), "插件 " + plugin, new SessionManager.ApprovalAction() {
                    @Override public String run() {
                        com.minion.core.plugins.PluginLoader.Runtime reloaded = loadPlugins();
                        return reloaded == null ? "；重载失败，详见错误提示" : "，已生效";
                    }
                });
    }

    /** /plugin revoke <名>：撤掉对它 Hook / MCP 的批准并重载（它们随即停止执行、断开连接） */
    String revokePlugin(String pluginName, com.minion.core.plugins.PluginInstaller installer) {
        com.minion.core.security.ProjectTrustStore store = com.minion.core.security.ProjectTrustStore.shared(manager.jarDir);
        String prefix = McpManager.MANAGED_PREFIX + pluginName + ":";
        int revoked = 0;
        java.util.Map<String, com.minion.core.security.ProjectTrustStore.TrustRecord> entries =
                store.entries().get(com.minion.core.security.TrustedExecutable.TYPE_PLUGIN);
        if (entries != null)
            for (String id : new ArrayList<String>(entries.keySet()))
                if (id.startsWith(prefix)
                        && store.remove(com.minion.core.security.TrustedExecutable.TYPE_PLUGIN, id)) revoked++;
        if (revoked == 0) return "插件 " + pluginName + " 没有已批准的可执行能力（" + installer.health(pluginName).text() + "）";
        com.minion.core.plugins.PluginLoader.Runtime runtime = loadPlugins();
        return "已撤销插件 " + pluginName + " 的 " + revoked + " 项批准" + (runtime == null ? "" : "：" + reloadSummary(runtime));
    }

    /** /plugin list 里一个已启用插件贡献了什么（技能 / 子代理 / 命令 / Hook / MCP、权限声明，以及还没批准的） */
    static String contributionsOf(com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin,
            Path cacheDir) {
        int skills = 0;
        String root = cacheDir == null ? null : cacheDir.toAbsolutePath().normalize().toString();
        for (Skill s : runtime.skills)
            if (Skill.SOURCE_PLUGIN.equals(s.source) && root != null && s.file != null
                    && Paths.get(s.file).toAbsolutePath().normalize().toString().startsWith(root)) skills++;
        int agents = 0, hooks = 0, mcp = 0, tools = 0, pending = 0;
        StringBuilder commands = new StringBuilder();
        for (com.minion.core.agent.AgentDefinitions.Definition d : runtime.agents)
            if (com.minion.core.agent.AgentDefinitions.pluginSource(plugin).equals(d.source)) agents++;
        for (com.minion.core.plugins.PluginLoader.PluginCommand c : runtime.commands)
            if (c.plugin.equals(plugin)) commands.append(commands.length() == 0 ? "" : "、").append('/').append(c.qualified());
        for (com.minion.core.plugins.PluginLoader.Approval a : runtime.approvals) {
            if (!a.plugin.equals(plugin)) continue;
            if (com.minion.core.plugins.PluginLoader.Approval.KIND_HOOK.equals(a.kind)) hooks++;
            else if (com.minion.core.plugins.PluginLoader.Approval.KIND_TOOL.equals(a.kind)) tools++;
            else if (!com.minion.core.plugins.PluginLoader.Approval.KIND_PERMISSIONS.equals(a.kind)) mcp++;
            // 权限声明自己算一行（下面单写）；这里只数没批准的可执行能力
            if (!a.approved && !com.minion.core.plugins.PluginLoader.Approval.KIND_PERMISSIONS.equals(a.kind)) pending++;
        }
        StringBuilder sb = new StringBuilder("\n    技能 " + skills + "、子代理 " + agents + "、命令 "
                + (commands.length() == 0 ? "0" : commands.toString()) + "、Hook " + hooks + "、MCP " + mcp);
        if (tools > 0) sb.append("、脚本工具 ").append(tools);
        if (pending > 0) sb.append("；其中 ").append(pending).append(" 项未获批准，不会执行 → /plugin approve ").append(plugin);
        com.minion.core.plugins.PluginLoader.Approval permission = runtime.permissionsOf(plugin);
        if (permission != null)
            sb.append("\n    权限声明（").append(permission.approved ? "已批准" : "未获批准").append("）：")
                    .append(permission.detail);
        return sb.toString();
    }

    /**
     * /skill-eval（2026-12-07 W10）：后台跑技能的金样例评测（等价于 {@code minion eval skill <名> --run}），
     * 每个金样例起一个无界面子进程，跑的是这个会话当前的模型（地址、密钥、名称以 {@code --config} 交给评测，
     * 评测再经环境变量 MINION_CONFIG 交给子进程，密钥不上命令行），
     * 结果回系统行。要几十秒到几分钟，所以另起线程——不占会话的工作线程（那会挡住这个会话自己的对话）。
     */
    String skillEvalCommand(final SessionHandle h, final String target) {
        if (h == null || h.loop == null) return "无活动会话";
        if (!com.minion.core.eval.SkillGoldenEval.validTarget(target))
            return "技能名只能是单段目录名（或 all）: " + target;
        final ModelConfig model = manager.modelForSession(h);
        if (model == null || model.url == null || model.url.trim().isEmpty())
            return "当前会话的模型没有配置接口地址，不能评测：先在模型设置里把地址填好";
        final Path workDir = Paths.get(h.loop.workspace().workDir());
        // 金样例放在哪：工作区自己指定的技能目录优先，没指定就是工作目录下的 skills/
        final String configured = manager.workspaceRegistry.projectSkillsDirOf(h.workspaceName);
        final String skillsRoot = configured != null ? configured : workDir.resolve("skills").toString();
        final Path out = workDir.resolve("eval-report").resolve("skill-" + target).toAbsolutePath().normalize();
        final List<String> args = new ArrayList<String>();
        Collections.addAll(args, "skill", target, "--run", "--out", out.toString(), "--skills-root", skillsRoot);
        for (String override : com.minion.core.eval.SkillGoldenEval.modelOverrides(model)) {
            args.add("--config");
            args.add(override);
        }
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                // 评测的 PASS / FAIL 行打在标准输出上；界面没有控制台，截下来放进系统行。给评测一个自己的流——
                // 不去换全局的 System.out / System.err（2026-12-09 审计 P1 #20：换了的话，评测跑的这几分钟里
                // 整个界面进程别的线程的输出都被截走，两次评测并发还会把全局流还原成对方的缓冲区）
                java.io.ByteArrayOutputStream console = new java.io.ByteArrayOutputStream();
                int exit;
                try {
                    java.io.PrintStream sink = new java.io.PrintStream(console, true, "UTF-8");
                    exit = com.minion.core.eval.SkillGoldenEval.run(args.toArray(new String[0]), sink, sink);
                } catch (Exception failed) {
                    exit = -1;
                    byte[] message = ("评测没有跑起来: " + failed).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    console.write(message, 0, message.length);
                }
                StringBuilder text = new StringBuilder("技能评测 ").append(target)
                        .append(exit == 0 ? "：全部通过。" : exit == -1 ? "：没有跑起来。" : "：有没通过的用例。")
                        .append(" 报告：").append(out.resolve("summary.md")).append('\n');
                for (String line : new String(console.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).split("\n"))
                    if (line.startsWith("PASS") || line.startsWith("FAIL") || line.startsWith("通过")
                            || line.startsWith("技能 ") || line.contains("failed:"))
                        text.append(line.trim()).append('\n');
                h.controller.onSystem(text.toString());
            }
        }, "minion-skill-eval");
        worker.setDaemon(true);
        worker.start();
        return "正在评测技能 " + target + "（每个金样例起一个无界面子进程跑真实模型，完成后结果显示在这里）…";
    }

    /** /mcp：各服务器的端点、连接状态、工具数与失败原因（2026-12-07 W4；以前这条命令调的是不存在的 "MCP" 工具）。
     *  插件托管的（plugin:<插件>:<服务>）服务器一并列出 */
    String mcpStatusText() {
        return manager.mcp == null ? "MCP 未装配（本次运行没有接 MCP 管理器）"
                : com.minion.core.mcp.McpStatusReport.render(manager.mcp.allServers());
    }

    /** §13.1 /doctor：环境与配置诊断（每项独立 try/catch 可注入失败；只读检查） */
    public String doctorText() {
        StringBuilder out = new StringBuilder("Minion /doctor 诊断");
        check(out, "操作系统", () -> System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        check(out, "JDK", () -> System.getProperty("java.version") + "（"
                + System.getProperty("sun.arch.data.model") + " 位）"
                + ("64".equals(System.getProperty("sun.arch.data.model")) ? "" : "  [警告] 目标环境需 x64"));
        check(out, "JavaFX", () -> {
            javafx.application.Platform.runLater(() -> { });
            return "可用";
        });
        check(out, "JNA/DPAPI", () -> {
            try {
                new com.minion.core.security.Crypt32Dpapi()
                        .protect("doctor-probe".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return "Crypt32 可用（DPAPI 正常）";
            } catch (Exception e) {
                return "[失败] " + e.getMessage();
            }
        });
        check(out, "Git", () -> probeCommand("git", "--version"));
        check(out, "Git Bash", () -> {
            String bash = com.minion.core.tools.BashTool.findGitBashPublic();
            return bash == null ? "[警告] 未找到 Git Bash（Bash 工具将走 cmd）" : bash;
        });
        check(out, "rg.exe", () -> {
            java.nio.file.Path rg = manager.jarDir.resolve("ripgrep").resolve("rg.exe");
            return java.nio.file.Files.isRegularFile(rg) ? rg.toString() : "[提示] 未随包（Grep 回退 Java 实现）";
        });
        check(out, "密钥存储", () -> java.nio.file.Files
                .isRegularFile(manager.jarDir.resolve(".minion").resolve("master.key"))
                ? "v2 master.key 存在" : "未初始化（首次 set 时生成）");
        check(out, "凭据引用", () -> {
            // 2026-12-07 W4：tools.json / mcp.json 里的 secret: 引用解不开时，对应密码在内存里是空的，连接会失败
            if (!manager.config.credentialsProtect())
                return "已关闭（credentials.protect=false）：凭据明文保存在 tools.json / mcp.json / model.json";
            java.util.List<String> problems = new java.util.ArrayList<String>();
            if (manager.plugins != null) {
                String warning = manager.plugins.store().credentialWarning();
                if (warning != null) problems.add("tools.json：" + warning);
            }
            if (manager.mcp != null) {
                String warning = manager.mcp.credentialWarning();
                if (warning != null) problems.add("mcp.json：" + warning);
            }
            // 2026-12-13 WP3：model.json 的 apiKey 也在密钥库里；解不开的模型发请求必然 401
            if (manager.models() != null) {
                String warning = manager.models().credentialWarning();
                if (warning != null) problems.add("model.json：" + warning);
            }
            return problems.isEmpty() ? "无解不开的凭据" : "[警告] " + String.join("；", problems);
        });
        check(out, "明文备份", () -> {
            // 2026-12-17 审计：model.json 迁移前的备份里是旧的明文密钥，迁移之后没人管它就一直留在磁盘上。只提醒，不自动删
            String warning = manager.models() == null ? null : manager.models().plaintextBackupWarning();
            return warning == null ? "无" : "[提示] " + warning;
        });
        check(out, "企业锁定键", () -> {
            // 2026-12-13 WP4：企业策略 management.lockedKeys 锁定的键只认企业策略给的值。
            // 这一行列出锁了哪些（值照 /config 的口径脱敏）、哪些来源被忽略、策略里的毛病
            com.minion.core.config.LockedKeys locked = manager.config.lockedKeys();
            if (locked.isEmpty() && !locked.hasProblems()) return "无（企业策略没有声明 management.lockedKeys）";
            StringBuilder text = new StringBuilder(locked.hasProblems() ? "[警告] " : "").append(String.join("；", locked.notes()));
            java.util.List<String> ignored = new java.util.ArrayList<String>();
            com.minion.core.config.FeatureFlags flags = new com.minion.core.config.FeatureFlags(manager.config);
            for (String key : locked.keys()) {
                String sources = flags.ignoredFor(key);
                if (sources != null) ignored.add(key + "←" + sources);
            }
            if (!ignored.isEmpty()) text.append("；被忽略的来源：").append(String.join("，", ignored));
            return text.toString();
        });
        check(out, "MCP 启动参数里的密钥", () -> {
            // 2026-12-13 WP3：写在启动参数里的密钥是随命令行交给子进程的，本机任何用户在进程列表里都看得到（env 不会）
            if (manager.mcp == null) return "未装配 MCP";
            int count = 0;
            for (com.minion.core.mcp.McpServer server : manager.mcp.servers())
                if (server.enabled && com.minion.core.mcp.McpStore.hasSecretArgument(server.args)) count++;
            return count == 0 ? "没有密钥写在启动参数里"
                    : "[提示] " + count + " 台已启用的服务器把密钥写在启动参数里：密钥会出现在子进程命令行中（本机进程列表可见）。"
                    + "服务端支持的话改用 env";
        });
        check(out, "未知配置键", () -> {
            java.util.Set<String> unknown = new java.util.LinkedHashSet<String>();
            for (String key : manager.config.keysWithPrefix(""))
                if (manager.config.defaultOf(key) == null && !knownDynamicKey(key)) unknown.add(key);
            return unknown.isEmpty() ? "无" : "[警告] " + unknown;
        });
        // 能力补齐 WP7：上下文策略按配置实际生效的样子（不是配置里写着的样子）。前缀稳定开着时工具结果预算不生效，
        // 两个都开着要报假开启；结论与命令行 doctor、/config 出自同一处（ContextStrategy），这里只报不改
        check(out, "上下文策略", () -> com.minion.core.config.ContextStrategy.of(manager.config).doctorLine());
        check(out, "未接线配置项", () -> com.minion.core.config.UnwiredFlagCatalog.doctorSummary(manager.config));
        check(out, "九项配置生效状态", () -> com.minion.core.config.FeatureWiringStatusCatalog.doctorLine(manager.config));
        check(out, "磁盘剩余", () -> {
            try {
                long free = java.nio.file.Files.getFileStore(manager.jarDir).getUsableSpace();
                return String.format("%.1f GB", free / 1e9) + (free < 1_000_000_000L ? "  [警告] 不足 1GB" : "");
            } catch (java.io.IOException e) {
                return "[失败] " + e.getMessage();
            }
        });
        check(out, "堆上限", () -> String.format("%.1f GB", Runtime.getRuntime().maxMemory() / 1e9));
        check(out, "崩溃日志", () -> com.minion.CrashDiagnostics.describe(manager.jarDir));
        // §13.1（切片 26b）：settings 分层 / env 显式映射未知键 / rg 哈希 / API 端点连通
        check(out, "settings 分层", () -> {
            com.minion.core.config.SettingsChain chain = manager.config.settingsChain();
            return chain == null ? "未装配（无活动工作空间；仅 config.properties）" : chain.describe();
        });
        check(out, "env 映射", () -> {
            java.util.List<String> unknown = com.minion.core.config.EnvMapping.unknownMinionEnv();
            return unknown.isEmpty() ? "无未知 MINION_* 变量"
                    : "[警告] 未登记映射: " + unknown;
        });
        check(out, "rg.exe 指纹", () -> {
            try {
                java.nio.file.Path rg = manager.jarDir.resolve("ripgrep").resolve("rg.exe");
                if (!java.nio.file.Files.isRegularFile(rg)) return "未随包（Grep 回退 Java 实现）";
                String arch = rgMachineType(rg);
                String hash = com.minion.core.security.TrustedExecutable.sha256Hex(
                        java.nio.file.Files.readAllBytes(rg));
                return arch + "  SHA-256 " + hash.substring(0, 16) + "…";
            } catch (java.io.IOException e) {
                return "[失败] " + e.getMessage();
            }
        });
        check(out, "API 端点", () -> {
            try {
                // 命令行模式看 config.properties 的 model.url；界面模式的模型在 model.json 里，没配时取新会话默认模型的地址。
                // 地址与真正的请求走同一套补全规则，诊断结果才和实际发出去的请求一致
                String url = manager.config.get("model.url", "");
                if (url.isEmpty()) {
                    ModelConfig mc = manager.modelsForCollaborator() == null ? null : manager.modelsForCollaborator().defaultModel();
                    url = mc == null || mc.url == null ? "" : mc.url;
                }
                if (url.trim().isEmpty()) return "未配置接口地址（设置 → 模型 里的 URL）";
                url = com.minion.core.llm.DeepSeekClient.endpoint(url, "");
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                        new java.net.URL(url).openConnection();
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                try {
                    int code = conn.getResponseCode();
                    return url + "  → HTTP " + code;
                } finally {
                    conn.disconnect();
                }
            } catch (java.io.IOException | RuntimeException e) {
                return "[失败] " + e.getMessage();
            }
        });
        return out.toString();
    }

    public String statsText() {
        int sessionCount = 0, messageCount = 0;
        long inputTokens = 0, outputTokens = 0;
        List<SessionHandle> all = manager.sessions(manager.currentWorkspaceName, true);
        StringBuilder per = new StringBuilder();
        for (SessionHandle h : all) {
            Session s = h.session;
            if (s == null) continue;   // 未打开的历史会话无内存运行时
            sessionCount++;
            messageCount += s.messages == null ? 0 : s.messages.size();
            inputTokens += s.usage.sessionInput();
            outputTokens += s.usage.sessionOutput();
            if (per.length() < 2000)
                per.append("\n  ").append(s.title == null ? s.id : s.title)
                        .append("：").append(s.messages == null ? 0 : s.messages.size())
                        .append(" 条消息，").append(s.usage.sessionInput()).append(" in/")
                        .append(s.usage.sessionOutput()).append(" out");
        }
        StringBuilder out = new StringBuilder("本地使用统计（当前工作空间，")
                .append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm")
                        .format(new java.util.Date())).append("）\n")
                .append("会话数: ").append(sessionCount)
                .append("（已装载；未打开的历史会话不计数）\n")
                .append("消息数: ").append(messageCount).append("\n")
                .append("token 累计: 输入 ").append(inputTokens).append(" / 输出 ").append(outputTokens)
                .append("（含估算口径；详情见 /tokens）")
                .append(per.length() == 0 ? "" : "\n各会话:" + per);
        try {
            Path statsFile = manager.jarDir.resolve(".minion").resolve("stats.json");
            Files.createDirectories(statsFile.getParent());
            com.google.gson.JsonObject snap = new com.google.gson.JsonObject();
            snap.addProperty("generatedAt", System.currentTimeMillis());
            snap.addProperty("sessions", sessionCount);
            snap.addProperty("messages", messageCount);
            snap.addProperty("inputTokens", inputTokens);
            snap.addProperty("outputTokens", outputTokens);
            Files.write(statsFile, snap.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception persistFailure) {
            com.minion.core.diagnostics.DiagnosticLog.warn("stats", "stats.json 写入失败: " + persistFailure.getMessage());
        }
        return out.toString();
    }

    /** PE 头 Machine 类型（rg.exe 架构判定：0x8664=x64，0x14c=x86） */
    static String rgMachineType(java.nio.file.Path exe) throws java.io.IOException {
        byte[] head = new byte[64];
        java.io.InputStream in = java.nio.file.Files.newInputStream(exe);
        try { if (in.read(head) != 64) return "未知架构"; } finally { in.close(); }
        int peOffset = ((head[0x3c] & 255) | ((head[0x3d] & 255) << 8)) & 0xffff;
        byte[] sig = new byte[6];
        in = java.nio.file.Files.newInputStream(exe);
        try {
            long skipped = 0;
            while (skipped < peOffset) {   // InputStream.skip 可能少跳，循环补足
                long n = in.skip(peOffset - skipped);
                if (n <= 0) break;
                skipped += n;
            }
            if (skipped < peOffset || in.read(sig) != 6) return "未知架构";
        } finally { in.close(); }
        int machine = (sig[4] & 255) | ((sig[5] & 255) << 8);
        if (machine == 0x8664) return "x64";
        if (machine == 0x14c) return "x86 [警告] 目标环境需 x64";
        return String.format("machine=0x%04x", machine);
    }

    static void check(StringBuilder out, String name, java.util.function.Supplier<String> probe) {
        out.append(String.format("%n%-12s ", name));
        try {
            out.append(probe.get());
        } catch (Throwable failed) {
            out.append("[失败] ").append(failed.getClass().getSimpleName()).append(": ")
                    .append(failed.getMessage());
        }
    }

    /** 动态键白名单（非静态默认但合法：会话/环境写入的键） */
    static boolean knownDynamicKey(String key) {
        return key.startsWith("model.") || key.startsWith("context.") || key.startsWith("input.")
                || key.startsWith("ui.") || key.startsWith("skills.") || key.startsWith("knowledge.")
                || key.startsWith("paths.") || key.startsWith("confirm.") || key.startsWith("python")
                || key.equals("emptyOutputPlaceholder") || key.startsWith("task.")
                || key.startsWith("browser") || key.startsWith("notify.") || key.startsWith("tools.");
    }

    static String probeCommand(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            try (java.io.InputStream in = p.getInputStream()) {
                while ((n = in.read(buf)) != -1) all.write(buf, 0, n);
            }
            p.waitFor();
            String text = all.toString("UTF-8").trim();
            return p.exitValue() == 0 ? text.split("\n")[0] : "[失败] exit=" + p.exitValue();
        } catch (Exception failed) {
            return "[失败] " + failed.getMessage();
        }
    }

    /**
     * 设置页「扩展插件包」区块用的桥：列插件、启停、装卸、回退、重载都从这里走，界面不直接碰安装器。
     * 每次调用给一份新的（设置窗每开一次拿一次；里面只有安装器记着「刚装的是谁」这一样状态）。
     */
    public com.minion.gui.plugin.PluginBridge pluginBridge() {
        return manager.new SettingsPluginBridge();
    }

    /** 当前已启用插件的命令清单（补全弹层用） */
    public List<com.minion.core.plugins.PluginLoader.PluginCommand> pluginCommandsSnapshot() {
        return manager.pluginCommandsSnapshotForCollaborator();
    }

}
