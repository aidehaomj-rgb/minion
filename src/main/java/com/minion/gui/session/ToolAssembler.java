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
 * 工具装配（W17 从 SessionManager 拆出）：每个会话的工具注册表、MCP 工具的注册与同步、脚本工具、
 * 技能工具（项目 / 用户技能的脚本与命令）、技能增强与激活提示、能力声明与清单。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class ToolAssembler {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    ToolAssembler(SessionManager manager) {
        this.manager = manager;
        skillScanner = workspaceName -> SkillSet.withExtra(
                manager.skillSet.resolve(manager.workspaceRegistry.projectSkillsDirOf(workspaceName)), manager.pluginSkills);
    }

    /**
     * 每会话独立 ToolRegistry：AgentLoop 构造时按名注册 TaskTool(this)，若同空间共享
     * 单个 registry，task 工具会永远绑定最后构造的 loop（会话 A 的 task 调用事件流入会话 B）。
     * 工具对象本身无状态（构造参数 workspace/skillsDir 为空间级共享对象；gate 是这个对话自己的确认门——
     * W14 起每个对话一扇会话视图，不再全项目共用一扇），
     * 每次 new ToolRegistry 复制注册同样的工具即可；TaskTool 由 AgentLoop 自动注册、绑定本会话。
     * 文件工具（Read/Write/Edit/Glob/Grep/BrowserScreenshot/Bash）携带会话级临时目录
     * （tmpDirOf(sessionId)），工具对象随会话创建、随会话删除。
     */
    ToolRegistry newRegistry(SessionManager.WorkspaceCtx ctx, Session session) {
        return newRegistry(ctx,session,ctx.workspace);
    }

    ToolRegistry newRegistry(SessionManager.WorkspaceCtx ctx, Session session, Workspace workspace) {
        return newRegistry(ctx, session, workspace, com.minion.core.team.TeamTools.RegistrationRole.LEAD);
    }

    ToolRegistry newRegistry(SessionManager.WorkspaceCtx ctx, Session session, Workspace workspace,
                                     com.minion.core.team.TeamTools.RegistrationRole teamRole) {
        ToolRegistry registry = new ToolRegistry();
        String skillsDir = ctx.skillsDir;
        String sessionId = session.id;
        ConfirmGate gate = ctx.gateFor(sessionId);   // W14：这个对话自己的门（项目门的会话视图）
        String tmpDir = manager.workspaceRegistry.tmpDirOf(sessionId).toString();
        CheckpointStore checkpoints = new CheckpointStore(Paths.get(workspace.workDir()),
                Paths.get(workspace.workDir()).resolve(".minion").resolve("checkpoints").resolve(sessionId));
        // §4.5 读状态：同一会话的 Read/Edit/Write 共用 session.readState；ccSemantics 只控制消费侧
        com.minion.core.security.ReadStateStore readState = session.readState;
        boolean ccSemantics = manager.config.readCcSemantics();
        registry.register(new ReadTool(workspace, skillsDir, tmpDir, gate, readState, ccSemantics));
        registry.register(new com.minion.core.tools.ViewImageTool(workspace, skillsDir, tmpDir, gate));
        registry.register(new com.minion.core.tools.artwork.ArtworkTool(workspace,tmpDir));
        registry.register(new com.minion.core.tools.chart.ChartTool(workspace, tmpDir));   // 路线图 T21：真实数据的柱/折/饼图（Java2D，零依赖）
        registry.register(new WriteTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics));
        EditTool editTool = new EditTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics);
        editTool.setConfig(manager.config);
        registry.register(editTool);
        registry.register(new MultiEditTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics));
        ApplyPatchTool applyPatchTool = new ApplyPatchTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics);
        applyPatchTool.setConfig(manager.config);
        registry.register(applyPatchTool);
        registry.register(new GlobTool(workspace, skillsDir, tmpDir, gate));
        registry.register(new GrepTool(workspace, skillsDir, tmpDir, gate));
        ProcessTool processTool = new ProcessTool(workspace);
        processTool.setCancelReceiptEnabled(manager.plugins != null && manager.plugins.store().browserConfig().cancelReceiptEnabled);
        processTool.setSessionContextConfig(new com.minion.core.config.SessionContextConfig(manager.config));
        processTool.setSessionScope(session.id);
        registry.register(processTool);
        manager.processBySession.put(session.id, processTool);   // §10.7 /tasks 与任务面板取后台账本
        // §3.2：Bash run_in_background 委托同一后台账本（唯一真源）；TaskOutput/TaskStop/Sleep 补齐
        {
            BashTool bash = new BashTool(workspace, manager.workspaceRegistry.tmpDirOf(sessionId), manager.config);
            // §3.3 shell 快照（bash.snapshot.enabled 默认 false）：会话创建时捕获一次，
            // 之后每次 Bash 新 shell source 恢复；存会话临时目录（随会话清理，生命周期等价
            // 于规格的 {jarDir}/.minion/shell-snapshot-{sessionId}.sh 且免手工删除）
            if (manager.config.bashSnapshotEnabled()) {
                java.nio.file.Path snap = com.minion.core.tools.bash.ShellSnapshot.capture(
                        manager.workspaceRegistry.tmpDirOf(sessionId).resolve("shell-snapshot.sh"));
                if (snap != null) bash.setShellSnapshot(snap);
            }
            bash.setBackgroundRunner(processTool);
            registry.register(bash);
            registry.register(new com.minion.core.tools.TaskOutputTool(processTool));
            registry.register(new com.minion.core.tools.TaskStopTool(processTool));
            registry.register(new com.minion.core.tools.SleepTool(() -> session.taskState != null
                    && "interrupted_needs_review".equals(session.taskState.status)));
        }
        if (manager.config.teamEnabled()) {   // §8.3 团队邮箱工具（默认 false；replica-offline 开启）
            String workDir = workspace.workDir();
            com.minion.core.team.TeamTools.register(registry, workDir, manager.runtimeConfigurer.teamRunnerFor(ctx)::wake, teamRole);
        }
        // §Cron 定时任务登记面：同一 LocalJobs 账本（唯一真源；新任务默认不启用，用户工作台门控）
        try {
            // WP14：cancel 只走已经装配好的调度器——一次性的运行面没有调度器，不在这里替它装配，让它明确回 scheduler_unavailable
            registry.register(new com.minion.core.tools.CronTool(manager.ledgerFor(sessionId,workspace),(jobId,reason)->{
                com.minion.core.agent.AutomationScheduler scheduler=manager.assembledAutomationScheduler(sessionId);
                if(scheduler==null)throw new IllegalStateException(com.minion.core.tools.CronTool.SCHEDULER_UNAVAILABLE
                        +": 这个对话还没有装配自动化调度器（没有登记过任务，或者是一次性的运行面）");
                return scheduler.cancel(jobId,reason);
            }));
        } catch (Exception jobsLedgerUnavailable) {
            com.minion.core.diagnostics.DiagnosticLog.warn("jobs",
                    "Cron 工具未注册（账本不可用）: " + jobsLedgerUnavailable.getMessage());
        }
        // §3.4 TaskV2（唯一事实源=TaskWorkflow/TaskState）+ NotebookEdit；计划模式工具对随
        // AgentLoop 构造注册（需要 loop 引用）
        {
            com.minion.core.tools.TaskV2Tools taskV2 = new com.minion.core.tools.TaskV2Tools(session);
            registry.register(com.minion.core.tools.TaskV2Tools.action("TaskCreate", taskV2, "create"));
            registry.register(com.minion.core.tools.TaskV2Tools.action("TaskGet", taskV2, "get"));
            registry.register(com.minion.core.tools.TaskV2Tools.action("TaskUpdate", taskV2, "update"));
            registry.register(com.minion.core.tools.TaskV2Tools.action("TaskList", taskV2, "list"));
            registry.register(new com.minion.core.tools.NotebookEditTool(workspace, readState, ccSemantics));
            // §3.5 worktree 入口（无 .git 时工具 disabled）；Config 只读视图；StructuredOutput
            {
                com.minion.core.tools.WorktreeTools worktree =
                        new com.minion.core.tools.WorktreeTools(workspace, sessionId, gate,
                                entered -> session.worktree = entered);   // 会话只记自己切入的 worktree
                registry.register(worktree.new EnterWorktreeTool());
                registry.register(worktree.new ExitWorktreeTool());
            }
            registry.register(new com.minion.core.tools.ConfigViewTool(manager.featureFlags));
            registry.register(new com.minion.core.tools.StructuredOutputTool());
            registry.register(new com.minion.core.tools.BriefTool(session));   // §D.9 读取当前会话的真实工具回执
            // §3.1 LSP（lsp.enabled 默认 false；server 表空时工具 isEnabled=false）+ §10.9 启动前信任复核
            if (manager.config.lspEnabled() && !manager.config.lspServers().isEmpty())
                registry.register(new com.minion.core.tools.dev.LspTool(
                        workspace.workDir(), manager.config.lspServers(), manager.workspaceRegistry.trustGateOf(ctx)));
            // §5.4 ToolSearch 工具（toolsearch.enabled 默认 true）；§3.2 Monitor（tools.monitor.enabled 默认 false）
            if (manager.config.toolSearchEnabled())
                registry.register(new com.minion.core.tools.ToolSearchTool(registry));
            if (manager.config.toolsMonitorEnabled())
                registry.register(new com.minion.core.tools.MonitorTool(processTool, session));
        }
        PythonRuntime python = new PythonRuntime(manager.config.pythonPath());
        registry.register(new FilesTool(workspace));
        {   // §13.2 提交归因（attribution.commit 默认 true）：commit 追加 Generated with Minion + 模型共同作者
            GitTool git = new GitTool(workspace);
            if (manager.config.attributionCommit()) git.setAttribution(session.modelDisplayName == null
                    ? session.modelName : session.modelDisplayName);
            registry.register(git);
        }
        registry.register(new com.minion.core.tools.dev.CodeIndexTool(workspace));
        registry.register(new ProjectTool(workspace));
        registry.register(new BuildTool(workspace, python, processTool));
        registry.register(new com.minion.core.tools.dev.ArtifactVerificationTool(workspace,()->
                manager.plugins!=null&&manager.plugins.browserPlugin().enabled()&&manager.plugins.browserPlugin().canEnable()
                        ?manager.plugins.browserManager().session():null));
        registry.register(new PythonTool(workspace, python, manager.config.agentChildPythonRunCode()));
        registry.register(new ExcelTool(workspace, python, checkpoints));
        registry.register(new SqliteTool(workspace, python));
        registry.register(new DatabaseTool(workspace, python, checkpoints, manager.secretStore));
        registry.register(new DocumentTool(workspace, python, checkpoints,manager.config,gate));
        registry.register(new TextProcessTool(workspace, checkpoints));
        registry.register(new com.minion.core.tools.data.FileBatchTool(workspace, checkpoints));
        registry.register(new com.minion.core.tools.data.OfflineDraftTool(workspace, checkpoints));
        registry.register(new KnowledgeTool(workspace, manager.config));
        // 路线图 T19 / 三批 B2：内网站点离线检索（默认不注册；只抓 tools.webfetch.intranet.allowlist 列出的主机）
        if (manager.config.knowledgeSiteEnabled())
            registry.register(new com.minion.core.tools.knowledge.SiteSearchTool(workspace, manager.config,
                    new com.minion.core.tools.IntranetWebFetchPolicy(manager.config.toolsWebfetchIntranetAllowlist())));
        MemoryTool memoryTool=new MemoryTool(workspace, checkpoints, ctx.store, session.id, session, manager.jarDir);
        memoryTool.setConfig(manager.config);
        registry.register(memoryTool);
        // 三批 B3：会话历史主动召回（只读，session.recall.enabled 默认 true，仅当前项目）
        if (manager.config.sessionRecallEnabled())
            registry.register(new com.minion.core.tools.context.SessionRecallTool(ctx.store, workspace.workDir()));
        ModelConfig contextModel = manager.modelForSession(session);
        registry.register(new ContextTool(session, SessionManager.safeContextLimit(contextModel, session), manager.config));
        registry.register(new PermissionTool(manager.config));
        registry.register(new SecretsTool(manager.secretStore));
        // 改了技能集就清掉空间级技能快照缓存：此前新建会话还会拿到改动前的缓存，要等插件重载或改空间配置才刷新
        registry.register(new SkillAdminTool(skillsDir, workspace, manager::invalidateSkillCache));
        registry.register(new CheckpointTool(checkpoints));
        registry.register(new DiagnosticsTool(manager.config, workspace, python, manager.jarDir,
                manager.plugins == null ? null : manager.plugins.store().browserConfig()));
        // P2-3：开关开着才按配置调整进程级诊断 ring buffer 的容量（关着时什么都不做）
        if (manager.config != null && manager.config.diagnosticRingEnabled())
            com.minion.core.diagnostics.DiagnosticRingBuffer.configure(manager.config.diagnosticRingCapacity());
        registry.register(new LogsTool(workspace, manager.config));
        registry.register(new UpdateTool(manager.jarDir));
        registry.register(new OpenUrlTool());
        // §3.9 WebFetch：默认纯公网（SSRF 基线）；内网模式开白名单（域名后缀/IP/CIDR，逐跳重定向校验）
        WebFetchTool webFetch = manager.config.toolsWebfetchIntranetEnabled()
                ? new WebFetchTool(false, new com.minion.core.tools.IntranetWebFetchPolicy(
                        manager.config.toolsWebfetchIntranetAllowlist()))
                : new WebFetchTool();
        webFetch.setUserAgent(manager.config.toolsWebfetchUserAgent());   // tools.webfetch.userAgent（默认 minion/0.1）
        registry.register(webFetch);
        // 可插拔工具：无条件注册并打插件标签，可见性交给 gate 在 schemas()/get() 时判定
        // （拉模式——改开关无需遍历会话，AgentLoop 下一轮 registry.schemas() 自动生效）
        if (manager.plugins != null) {
            // 带上会话 id：浏览器插件按它登记这个会话绑的页签，右侧「浏览器」面板据此画面（内网浏览器方案 BR13）
            ToolContext tc = new ToolContext(workspace, skillsDir, tmpDir, gate, manager.config, sessionId);
            // 2.4.46 委托批：这份工具属于一个继承父页面租约的内置 browser 子 Agent 时，把委托和派生确认门交给工具上下文。
            // 委托条目在子任务执行期间一直在（ChildOrchestrationFacade 开跑前登记、收尾时移除），按会话号查得到，不靠线程传递；
            // 只有浏览器插件读这两项，其它插件不受影响
            com.minion.core.tools.browser.BrowserDelegationRegistry.Entry bde =
                    com.minion.core.tools.browser.BrowserDelegationRegistry.find(sessionId);
            if (bde != null && bde.delegation != null) {
                tc.setBrowserDelegation(bde.delegation);
                tc.setDelegatedBrowserGate(bde.derivedGate);
            }
            for (ToolPlugin p : manager.plugins.plugins()) {
                for (Tool t : p.createTools(tc)) registry.register(p.id(), t);
            }
            registry.setGate(manager.plugins);
        }
        if (manager.mcp != null) {
            // allServers：用户配置的 + 插件托管（plugin:<插件>:<服务>）的都要注册；只遍历用户表的话，
            // 批准插件之后新建的会话拿不到托管服务器的工具（连接回调只补得到当时已开着的会话）
            for (McpServer s : manager.mcp.allServers()) {
                if (!s.enabled) continue;
                manager.mcp.ensureConnectedAsync(s.name); // 惰性预连接：首次建会话即后台拉起，连接完成后工具补注册
                registerMcpTools(registry, s);    // 已连接（恢复场景）：直接注册
            }
        }
        // §7.2 W7：已批准的插件脚本工具。技能目录里的脚本工具等会话建好后再装（要在系统行里提示怎么批准）
        registerScriptTools(registry, manager.pluginScriptTools, workspace, Paths.get(tmpDir));
        return registry;
    }

    /**
     * 注册 MCP 服务器工具：与内置/其它服务器工具重名者不再静默丢弃——改用 mcp__&lt;server&gt;__&lt;tool&gt; 注册
     * （2026-12-07 W10），连这个名字也被占才跳过并计数（设置页展示 skippedTools）。
     * 幂等：本服务器工具已注册（重连/兜底路径重复回调）→ 跳过且不计跳过数，
     * 只把「真冲突」（内置或其它 MCP 服务器占名）计入 skipped——否则重复注册会把
     * 全部工具算成跳过，设置页「N 工具」显示 0 而工具实际可用。
     */
    private McpProxyTool mcpProxyTool(McpServer server, McpToolInfo info, boolean confirmRequired, String registeredName) {
        return new McpProxyTool(manager.mcp, server.name, info, confirmRequired, registeredName,
                manager.config.mcpReadonlyTrustFilePath(), server, () -> manager.config.mcpTrustedConcurrencyServers());
    }

    void registerMcpTools(ToolRegistry registry, McpServer server) {
        java.util.Set<String> advertised=new java.util.HashSet<String>();
        for(McpToolInfo info:server.tools)advertised.add(info.name.toLowerCase(java.util.Locale.ROOT));
        for(Tool tool:registry.all()){
            if(tool instanceof McpProxyTool&&server.name.equals(((McpProxyTool)tool).serverName())
                    &&!advertised.contains(((McpProxyTool)tool).remoteName().toLowerCase(java.util.Locale.ROOT)))
                registry.remove(tool.name());
        }
        int skipped = 0, renamed = 0;
        for (McpToolInfo info : server.tools) {
            Tool exist = registry.get(info.name);
            if (exist == null) {
                registry.register(mcpProxyTool(server, info, !manager.config.mcpConfirmSkip(), null));
                continue;
            }
            if (exist instanceof McpProxyTool
                    && server.name.equals(((McpProxyTool) exist).serverName())
                    && info.name.equals(((McpProxyTool) exist).remoteName())) {
                registry.register(mcpProxyTool(server, info, !manager.config.mcpConfirmSkip(), null));
                continue; // 更新 schema/description，不覆盖其他服务器或内置工具
            }
            // 与内置工具或其它 MCP 服务器同名：改用 mcp__<server>__<tool>；这个名字也被占（别的服务器同名工具）才跳过
            String prefixed = McpProxyTool.prefixedName(server.name, info.name);
            Tool taken = registry.get(prefixed);
            if (taken == null || (taken instanceof McpProxyTool
                    && server.name.equals(((McpProxyTool) taken).serverName()))) {
                registry.register(mcpProxyTool(server, info, !manager.config.mcpConfirmSkip(), prefixed));
                renamed++;
                continue;
            }
            skipped++;
        }
        server.skippedTools = skipped;
        server.renamedTools = renamed;
        // §3.7 二期：MCP resources 只读工具（一次注册全局共享；服务器过滤在执行时做）
        if (registry.get("ListMcpResources") == null && manager.mcp != null) {
            registry.register(new com.minion.core.tools.mcp.McpResourceTools.ListTool(manager.mcp));
            registry.register(new com.minion.core.tools.mcp.McpResourceTools.ReadTool(manager.mcp));
        }
    }

    /** 连接完成（工具表变化）：补注册进所有存活会话（连接线程回调，只读遍历会话列表） */
    void registerMcpToolsToAllSessions(McpServer server) {
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded()) continue;
                registerMcpTools(h.loop.registry(), server);
            }
        }
    }

    /**
     * 新会话兜底：注册连接已完成的 MCP 工具。
     * 覆盖「newRegistry 时未连接、连接完成于 sessions.add 之前」的竞态窗口——
     * 彼时 listener 遍历不到本会话，而 newRegistry 又早于工具填充。
     */
    void registerConnectedMcpTools(SessionHandle h) {
        if (manager.mcp == null) return;
        for (McpServer s : manager.mcp.allServers()) {
            if (s.state == McpServer.State.CONNECTED && !s.tools.isEmpty()) {
                registerMcpTools(h.loop.registry(), s);
            }
        }
    }

    /** 某个 MCP 服务器的工具从所有已打开的会话里摘掉（服务器已注销：留着的话模型看到的工具点下去只会报错） */
    void removeMcpToolsFromAllSessions(String serverName) {
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                ToolRegistry registry = h.loop.registry();
                for (Tool tool : registry.all())
                    if (tool instanceof McpProxyTool && serverName.equals(((McpProxyTool) tool).serverName()))
                        registry.remove(tool.name());
            }
        }
    }

    /**
     * 让 McpManager 里的托管服务器与装载结果一致（W6）：复核通过的登记并连接；上次登记过、这次不在清单里的
     * （插件停用 / 卸载 / 批准被撤销 / 脚本变了）断开连接回收子进程，并把它的工具从所有会话摘掉。
     */
    void syncManagedMcp(List<com.minion.core.plugins.PluginLoader.ManagedMcp> approved) {
        if (manager.mcp == null) return;
        java.util.Set<String> keep = new java.util.HashSet<String>();
        for (com.minion.core.plugins.PluginLoader.ManagedMcp m : approved) {
            keep.add(m.server.name);
            // WP16：读用户配置的服务器带上连接时要叠上去的值；值变了（密钥轮换过）登记时按配置变了处理，重新连接
            String problem = manager.mcp.registerManaged(m.server, m.spec, m.trustStore, m.permissionSpec, m.overlay);
            if (problem != null) {
                manager.notifyError("插件的 MCP 服务没有登记: " + problem);
                continue;
            }
            manager.mcp.ensureConnectedAsync(m.server.name);   // 幂等：已连接 / 连接中不动；连上后监听器把工具补进各会话
        }
        for (McpServer s : manager.mcp.allServers()) {
            if (!s.name.startsWith(McpManager.MANAGED_PREFIX) || keep.contains(s.name)) continue;
            if (manager.mcp.unregisterManaged(s.name)) removeMcpToolsFromAllSessions(s.name);
        }
    }

    /** 给一份注册表装上脚本工具（调用方已确认它们获批）。同名位置上已是别的工具（内置 / MCP）时不覆盖，记日志 */
    void registerScriptTools(ToolRegistry registry,
                                     List<com.minion.core.plugins.ScriptToolDeclaration> declarations,
                                     Workspace workspace, Path tmpDir) {
        if (declarations.isEmpty()) return;
        com.minion.core.security.ProjectTrustStore trust = scriptTrustStore();
        com.minion.core.plugins.ScriptToolRunner runner = null;
        for (com.minion.core.plugins.ScriptToolDeclaration d : declarations) {
            Tool existing = registry.get(d.toolName);
            if (existing != null && !(existing instanceof com.minion.core.plugins.ScriptPluginTool)) {
                DiagnosticLog.warn("plugins", "脚本工具 " + d.toolName + " 与已有工具重名，没有注册");
                continue;
            }
            if (runner == null) runner = scriptRunner();
            registry.register(new com.minion.core.plugins.ScriptPluginTool(d, trust,
                    manager.config.pluginsScriptToolsReadOnlySkipConfirm(), runner, workspace, tmpDir));
        }
    }

    /** 已批准的插件脚本工具与各会话里的注册保持一致：批准的补进所有已打开的会话，不再批准的（撤销 / 停用 / 脚本变了）摘掉 */
    void syncScriptTools() {
        java.util.Set<String> keep = new java.util.HashSet<String>();
        for (com.minion.core.plugins.ScriptToolDeclaration d : manager.pluginScriptTools) keep.add(d.toolName);
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values())
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                ToolRegistry registry = h.loop.registry();
                for (Tool tool : registry.all())
                    if (tool instanceof com.minion.core.plugins.ScriptPluginTool
                            && com.minion.core.plugins.ScriptToolDeclaration.KIND_PLUGIN.equals(
                                    ((com.minion.core.plugins.ScriptPluginTool) tool).declaration().kind)
                            && !keep.contains(tool.name()))
                        registry.remove(tool.name());
                registerScriptTools(registry, manager.pluginScriptTools, h.loop.workspace(), manager.workspaceRegistry.tmpDirOf(h.id));
            }
    }

    /** 一份技能表里带脚本工具声明的技能（项目 / 内置来源；插件技能的随插件批准） */
    static List<Skill> skillsWithTools(List<Skill> skills) {
        List<Skill> out = new ArrayList<Skill>();
        java.util.Set<Path> seen = new java.util.HashSet<Path>();
        for (Skill skill : skills) {
            // 内置技能只有名字（file = builtin:<名>），不是路径；Windows 上 Paths.get 会抛 InvalidPathException
            if (!skill.hasSourceFile() || Skill.SOURCE_PLUGIN.equals(skill.source)) continue;
            Path dir = skill.sourceDir();
            if (dir != null && Files.isDirectory(dir.resolve("tools")) && seen.add(dir)) out.add(skill);
        }
        return out;
    }

    /** 技能目录 tools/ 下的脚本工具声明；坏声明只跳过自己，问题记进 issues。
     *  与插件同口径（2026-12-09 审计 P1 #14）：一个技能最多 16 个脚本工具，重名只留第一个 */
    static List<com.minion.core.plugins.ScriptToolDeclaration> skillTools(Skill skill, List<String> issues) {
        Path dir = skill.sourceDir();
        if (dir == null) return new ArrayList<com.minion.core.plugins.ScriptToolDeclaration>();
        List<com.minion.core.plugins.ScriptToolDeclaration> all = com.minion.core.plugins.ScriptToolDeclaration.loadTools(dir,
                com.minion.core.plugins.ScriptToolDeclaration.KIND_SKILL, skill.name, "user", issues);
        List<com.minion.core.plugins.ScriptToolDeclaration> out = new ArrayList<com.minion.core.plugins.ScriptToolDeclaration>();
        java.util.Set<String> toolNames = new java.util.HashSet<String>();
        for (int i = 0; i < all.size(); i++) {
            com.minion.core.plugins.ScriptToolDeclaration d = all.get(i);
            if (i >= com.minion.core.plugins.ScriptToolDeclaration.MAX_PER_PACKAGE) {
                issues.add("技能 " + skill.name + " 的脚本工具 " + d.toolName + " 已跳过：一个技能最多声明 "
                        + com.minion.core.plugins.ScriptToolDeclaration.MAX_PER_PACKAGE + " 个脚本工具");
                continue;
            }
            if (!toolNames.add(d.toolName)) {
                issues.add("技能 " + skill.name + " 的脚本工具 " + d.toolName + " 重复声明，只保留第一个");
                continue;
            }
            // WP15：声明的必填环境变量在宿主里没有值——和插件同口径：跳过并说明缺哪些（只报名字，不报值）
            List<String> missing = d.missingEnv();
            if (!missing.isEmpty()) {
                issues.add("技能 " + skill.name + " 的脚本工具 " + d.toolName + " 已跳过：声明的必填环境变量 "
                        + String.join("、", missing) + " 在宿主环境里没有值");
                continue;
            }
            out.add(d);
        }
        return out;
    }

    /**
     * 给会话装上技能目录里的脚本工具：没批准的不注册，返回一句「怎么批准」的提示（没有待批准的返回 null）。
     * 批准一律落 jar 目录的用户级信任库——不落项目目录，仓库里带一份 trust.json 不能预先批准代码。
     * 技能是会话级快照，所以只在建会话时装；批准之后由 registerSkillToolsToAllSessions 补进已打开的会话。
     * 信任复核关掉时照常注册，但同样提示一句（与插件的 trustNotices 同口径），不悄悄启用。
     */
    String registerSkillScriptTools(SessionHandle h) {
        List<Skill> skills = skillsWithTools(h.loop.allSkills());
        if (skills.isEmpty()) return null;
        com.minion.core.security.ProjectTrustStore trust = scriptTrustStore();
        com.minion.core.plugins.ScriptToolRunner runner = null;
        List<String> pending = new ArrayList<String>();
        List<String> unchecked = new ArrayList<String>();
        for (Skill skill : skills) {
            List<String> issues = new ArrayList<String>();
            for (com.minion.core.plugins.ScriptToolDeclaration d : skillTools(skill, issues)) {
                com.minion.core.security.TrustedExecutable spec = d.spec();
                // 与已有工具重名时不注册（2026-12-09 审计 P1 #14）：以前直接 register，会把同名的非脚本工具盖掉
                Tool existing = h.loop.registry().get(d.toolName);
                if (existing != null && !(existing instanceof com.minion.core.plugins.ScriptPluginTool)) {
                    DiagnosticLog.warn("plugins", "技能的脚本工具 " + d.toolName + " 与已有工具重名，没有注册");
                    continue;
                }
                if (trust == null || (spec != null && trust.isTrusted(spec))) {
                    if (runner == null) runner = scriptRunner();
                    h.loop.registry().register(new com.minion.core.plugins.ScriptPluginTool(d, trust,
                            manager.config.pluginsScriptToolsReadOnlySkipConfirm(), runner, h.loop.workspace(), manager.workspaceRegistry.tmpDirOf(h.id)));
                    if (trust == null) unchecked.add(d.toolName);
                } else pending.add(d.toolName + "（/plugin approve " + d.ownerKey() + "）");
            }
            for (String issue : issues) DiagnosticLog.warn("plugins", issue);
        }
        if (!pending.isEmpty())
            return "技能的脚本工具未获批准，没有注册（脚本以当前用户的全部权限运行，批准之前不执行）: "
                    + String.join("、", pending) + "；/plugin list 查看明细";
        if (!unchecked.isEmpty())
            return "技能的脚本工具没有经过信任复核就注册了（trust.store.v2=false；每次调用仍然要确认）: "
                    + String.join("、", unchecked);
        return null;
    }

    /** 某个技能的脚本工具批准之后：补进所有看得到这个技能的已打开会话 */
    void registerSkillToolsToAllSessions(String skillName) {
        com.minion.core.security.ProjectTrustStore trust = scriptTrustStore();
        if (trust == null) return;
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values())
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                List<com.minion.core.plugins.ScriptToolDeclaration> approved =
                        new ArrayList<com.minion.core.plugins.ScriptToolDeclaration>();
                for (Skill skill : skillsWithTools(h.loop.allSkills()))
                    if (skill.name.equalsIgnoreCase(skillName))
                        for (com.minion.core.plugins.ScriptToolDeclaration d : skillTools(skill, new ArrayList<String>())) {
                            // 批准之后脚本目录变得核对不了（多出字节码缓存 / 符号链接）时 spec() 是 null：不注册。
                            // 以前直接拿去 isTrusted，空指针把后面所有会话的补注册一起带崩（2026-12-09 审计 P1 #14）
                            com.minion.core.security.TrustedExecutable spec = d.spec();
                            if (spec != null && trust.isTrusted(spec)) approved.add(d);
                        }
                registerScriptTools(h.loop.registry(), approved, h.loop.workspace(), manager.workspaceRegistry.tmpDirOf(h.id));
            }
    }

    /** 某个技能的脚本工具从所有会话里摘掉（批准被撤销：留着的话模型点下去只会被拒绝） */
    void removeSkillToolsFromAllSessions(String skillName) {
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values())
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                ToolRegistry registry = h.loop.registry();
                for (Tool tool : registry.all()) {
                    if (!(tool instanceof com.minion.core.plugins.ScriptPluginTool)) continue;
                    com.minion.core.plugins.ScriptToolDeclaration d =
                            ((com.minion.core.plugins.ScriptPluginTool) tool).declaration();
                    if (com.minion.core.plugins.ScriptToolDeclaration.KIND_SKILL.equals(d.kind)
                            && d.owner.equalsIgnoreCase(skillName)) registry.remove(tool.name());
                }
            }
    }

    /** /plugin list 里当前空间技能目录带的脚本工具（已批准的与等着批准的都列） */
    String skillToolsListing() {
        List<Skill> skills = skillsWithTools(skillsOf(manager.currentWorkspaceName).skills);
        if (skills.isEmpty()) return "";
        com.minion.core.security.ProjectTrustStore trust = scriptTrustStore();
        StringBuilder out = new StringBuilder("\n技能目录里声明的脚本工具：");
        for (Skill skill : skills) {
            List<String> issues = new ArrayList<String>();
            for (com.minion.core.plugins.ScriptToolDeclaration d : skillTools(skill, issues)) {
                com.minion.core.security.TrustedExecutable spec = d.spec();
                boolean approved = trust != null && spec != null && trust.isTrusted(spec);
                out.append(String.format("%n  技能 %s 的 %s — %s（%s）%s", skill.name, d.toolName, d.summary(),
                        d.readOnly ? "声明只读" : "读写", approved ? "" : "  [未获批准，不注册 → /plugin approve " + d.ownerKey() + "]"));
            }
            for (String issue : issues) out.append("\n  ").append(issue);
        }
        return out.toString();
    }

    /** /plugin approve|revoke skill:&lt;技能名&gt;：技能目录 tools/ 下的脚本工具（当前空间的技能表里找） */
    String skillToolsCommand(String skillName, boolean approve) {
        Skill skill = null;
        for (Skill s : skillsOf(manager.currentWorkspaceName).skills) if (s.name.equalsIgnoreCase(skillName)) skill = s;
        if (skill == null) return "当前空间没有名为 " + skillName + " 的技能；/skills 查看技能";
        if (Skill.SOURCE_PLUGIN.equals(skill.source))
            return "技能 " + skillName + " 来自插件，它的脚本工具随插件一起批准：/plugin approve <插件名>";
        Path skillSourceDir = skill.sourceDir();
        if (skillSourceDir == null || !Files.isDirectory(skillSourceDir.resolve("tools")))
            return "技能 " + skillName + " 没有声明脚本工具（技能目录下没有 tools 目录）";
        List<String> issues = new ArrayList<String>();
        List<com.minion.core.plugins.ScriptToolDeclaration> declarations = skillTools(skill, issues);
        String problems = issues.isEmpty() ? "" : "\n有声明不可用: " + String.join("；", issues);
        com.minion.core.security.ProjectTrustStore store = com.minion.core.security.ProjectTrustStore.shared(manager.jarDir);
        String key = com.minion.core.plugins.ScriptToolDeclaration.SKILL_KEY_PREFIX + skill.name;
        if (!approve) {
            String prefix = key + ":tool:";
            int revoked = 0;
            java.util.Map<String, com.minion.core.security.ProjectTrustStore.TrustRecord> entries =
                    store.entries().get(com.minion.core.security.TrustedExecutable.TYPE_PLUGIN);
            if (entries != null)
                for (String id : new ArrayList<String>(entries.keySet()))
                    if (id.startsWith(prefix) && store.remove(com.minion.core.security.TrustedExecutable.TYPE_PLUGIN, id)) revoked++;
            if (revoked > 0) removeSkillToolsFromAllSessions(skill.name);
            return revoked == 0 ? "技能 " + skillName + " 没有已批准的脚本工具"
                    : "已撤销技能 " + skillName + " 的 " + revoked + " 项脚本工具批准，它们随即从各会话摘掉";
        }
        if (!manager.config.trustStoreEnabled())
            return "信任复核已关闭（trust.store.v2=false），脚本工具不需要批准" + problems;
        List<com.minion.core.plugins.PluginLoader.Approval> all =
                new ArrayList<com.minion.core.plugins.PluginLoader.Approval>();
        final List<com.minion.core.plugins.PluginLoader.Approval> pending =
                new ArrayList<com.minion.core.plugins.PluginLoader.Approval>();
        List<String> unverifiable = new ArrayList<String>();
        for (final com.minion.core.plugins.ScriptToolDeclaration d : declarations) {
            com.minion.core.security.TrustedExecutable spec = d.spec();
            if (spec == null) {
                // 核对不了的不进批准清单：它的指纹落不了盘，以前会被列进待批准项，批准时拿 null 去落盘直接空指针
                //（2026-12-09 审计 P1 #14）。处理掉原因之后再次 /plugin approve 即可
                unverifiable.add("脚本工具 " + d.toolName + " 无法核对（" + d.unverifiableReason() + "），批准不了");
                continue;
            }
            boolean approved = store.isTrusted(spec);
            com.minion.core.plugins.PluginLoader.Approval a = com.minion.core.plugins.PluginLoader.Approval.of(key,
                    com.minion.core.plugins.PluginLoader.Approval.KIND_TOOL, "脚本工具 " + d.toolName,
                    com.minion.core.plugins.PluginLoader.scriptToolDetail(d, spec.referencedScripts.size()),
                    spec, approved);
            (approved ? all : pending).add(a);
        }
        if (!unverifiable.isEmpty())
            problems += (problems.isEmpty() ? "\n" : "；") + "无法核对: " + String.join("；", unverifiable);
        if (pending.isEmpty()) return "技能 " + skillName + " 的脚本工具都已批准：\n" + SessionManager.approvalLines(all)
                + "\n要撤销用 /plugin revoke " + key + problems;
        manager.pluginCenter.askApprovalInBackground(key, pending, store, "技能 " + skillName, new SessionManager.ApprovalAction() {
            @Override public String run() {
                registerSkillToolsToAllSessions(skillName);
                return "，已注册进各会话";
            }
        });
        return "技能 " + skillName + " 有 " + pending.size() + " 项脚本工具等待批准：\n" + SessionManager.approvalLines(pending) + "\n" + problems;
    }

    /** §10.7 后台账本只读访问（任务面板/停止；null=无该会话注册表） */
    public com.minion.core.agent.RuntimeJobRegistry backgroundRegistryOf(String sessionId) {
        SessionHandle h=manager.sessionLoader.sessionById(sessionId);
        return h==null||h.loop==null?null:h.loop.peekRuntimeJobs();
    }

    /** §10.7 停止后台任务（按账本 job.kind 分发；不触发 ProcessTool 惰性自建） */
    public String stopBackgroundTask(String sessionId, String jobId) {
        SessionHandle h=manager.sessionLoader.sessionById(sessionId);
        return h==null||h.loop==null?"无该会话的运行账本":h.loop.stopRuntimeJob(jobId);
    }

    /** 插件与技能脚本工具的信任库（jar 目录的用户级库）；null = 信任复核已关闭（trust.store.v2=false） */
    com.minion.core.security.ProjectTrustStore scriptTrustStore() {
        return manager.config.trustStoreEnabled() ? com.minion.core.security.ProjectTrustStore.shared(manager.jarDir) : null;
    }

    com.minion.core.plugins.ScriptToolRunner scriptRunner() {
        // WP15：脚本子进程默认只带系统基础项和声明里写明的环境变量；plugins.scriptTools.fullHostEnv=true 退回继承宿主的全部环境
        return new com.minion.core.plugins.ScriptToolRunner(new PythonRuntime(manager.config.pythonPath()), BashTool::findGitBashPublic,
                manager.config.pluginsScriptToolsFullHostEnv());
    }

    /**
     * 该空间当次配置解析出的技能快照（项目级覆盖同名内置）；扫描告警由调用方提示。
     * 空间级缓存：同一空间内创建/恢复多个会话、无会话时补全展示都只扫一次盘；
     * 配置变更（updateWorkspace/renameWorkspace/deleteWorkspace）与插件重载时失效。
     *
     * <p>缓存是「查 → 扫盘 → 放回去」，扫盘在会话加载线程上，作废在别的线程上。扫描期间作废过的话，扫完不能把结果放回去：
     * 那是作废之前的结果，放回去之后新建的会话一直用旧技能，要等下一次作废才刷新（2026-12-10 复核）。
     * 先放、再对代数：代数变了就把自己放进去的那一份拿掉（别人已经放好新的也不动它）
     */
    SkillSet.Result skillsOf(String workspaceName) {
        SkillSet.Result hit = manager.skillCache.get(workspaceName);
        if (hit != null) return hit;
        long generation = manager.skillCacheGeneration.get();
        SkillSet.Result r = skillScanner.apply(workspaceName);
        manager.skillCache.put(workspaceName, r);
        if (manager.skillCacheGeneration.get() != generation) manager.skillCache.remove(workspaceName, r);
        return r;
    }

    /** 扫一个空间的技能快照（正式版就是构造器里那一行；单测换成可控时机的，复现「扫描到一半被作废」） */
    java.util.function.Function<String, SkillSet.Result> skillScanner;

    /**
     * §7.1 Skills 增强装配（setAllSkills 之后）：
     * ① skills.enabled=false（应急）→ 只禁扩展，V68 快照行为保留；
     * ② paths 条件技能从快照拆出进 {@link com.minion.core.skills.SkillPathActivation}
     *    （触碰匹配文件才激活并注入提示）；
     * ③ 内联 shell 三道检查通道：§10.9 信任 → ConfirmGate 权限 → BashTool 内置分析器。
     */
    void applySkillEnhancements(AgentLoop loop, SessionManager.WorkspaceCtx ctx) {
        loop.skillsExtended = manager.config.skillsExtendedEnabled();
        if (!loop.skillsExtended) { loop.skillPathActivation = null; loop.skillShellRunner = null; return; }
        // 条件技能拆分 + 路径激活器在 core（SkillActivation），无界面用的是同一份（2026-12-13 WP2）。
        // 上界是工作区根，被 .gitignore 忽略的目录不进；没有条件技能也要建激活器（嵌套 .minion/skills 的发现挂在它上面）
        com.minion.core.skills.SkillActivation.install(loop, loop.allSkills(), ctx.workspace.workDir(),
                com.minion.core.skills.SkillActivation.workspaceIgnoreScope(ctx.workspace));
        final com.minion.core.security.TrustGate gate = manager.workspaceRegistry.trustGateOf(ctx);
        final com.minion.core.tools.Workspace ws = ctx.workspace;
        final BashTool skillBash = new BashTool(ws, null, manager.config);
        loop.skillShellRunner = new com.minion.core.skills.SkillExpansion.ShellRunner() {
            @Override public String run(String command) throws Exception {
                // ① §10.9 信任（skillshell 类型；引用脚本内容入指纹）
                if (gate != null) {
                    com.minion.core.security.TrustedExecutable spec =
                            com.minion.core.security.TrustedExecutable.of(
                                    com.minion.core.security.TrustedExecutable.TYPE_SKILL_SHELL,
                                    com.minion.core.security.TrustedExecutable.shortId(command),
                                    "project", command,
                                    java.util.Collections.<String>emptyList(),
                                    java.util.Collections.<String, String>emptyMap(),
                                    ws.workDir(),
                                    com.minion.core.security.TrustedExecutable.referencedScripts(
                                            command, java.nio.file.Paths.get(ws.workDir())));
                    if (!gate.ensureTrusted(spec))
                        throw new IllegalStateException("内联 shell 未通过 §10.9 持续信任复核，已拒绝执行");
                }
                // ②+③ 权限门（PermissionEngine/ConfirmGate）→ 分析器（BashTool 内置）→ 执行
                com.google.gson.JsonObject bashArgs = new com.google.gson.JsonObject();
                bashArgs.addProperty("command", command);
                if (!loop.confirmGate().check(skillBash, bashArgs))   // W14：按这个对话自己的权限级别
                    throw new IllegalStateException("内联 shell 未通过权限确认，已拒绝执行");
                com.minion.core.tools.ToolResult r = skillBash.execute(bashArgs);
                if (!r.ok) throw new IllegalStateException("内联 shell 执行失败: "
                        + (r.output == null ? "" : r.output));
                return r.output == null ? "" : r.output;
            }
        };
    }

    /**
     * 条件技能拆分出的路径激活器。嵌套 .minion/skills 的向上发现以工作区根为上界（越不出工作区），
     * 被 .gitignore 忽略的目录（含 .git、node_modules 这类固定名单）里的技能不生效。
     * 实现在 core 的 SkillActivation（界面与无界面共用，2026-12-13 WP2）；这里留转调。
     */
    static com.minion.core.skills.SkillPathActivation skillActivation(
            java.util.List<com.minion.core.skills.Skill> conditional, String workDir) {
        return skillActivation(conditional, workDir, null);
    }

    /** 判断“目录是否被 .gitignore 忽略”时的基准目录（切入 worktree 后是 worktree 根，否则是工作空间根）；见 SkillActivation */
    static java.util.function.Supplier<Path> ignoreScope(final com.minion.core.tools.Workspace ws) {
        return com.minion.core.skills.SkillActivation.workspaceIgnoreScope(ws);
    }

    /**
     * ignoreScope：.gitignore 校验的基准目录（null = 固定用 workDir）。
     * 2026-12-09 审计 P1 #8：worktree 建在主目录的 .minion/git-worktrees 下，项目又常把 .minion/ 写进 .gitignore；
     * 以前一律按主目录判，切入 worktree 后里面的嵌套技能永远发现不了。现在 worktree 里的目录按 worktree 自己的
     * .gitignore 判（主目录的规则管不到另一份检出），worktree 之外的目录仍按主目录判。
     */
    static com.minion.core.skills.SkillPathActivation skillActivation(
            java.util.List<com.minion.core.skills.Skill> conditional, String workDir,
            java.util.function.Supplier<Path> ignoreScope) {
        return com.minion.core.skills.SkillActivation.activation(conditional, workDir, ignoreScope);
    }

    /** 当前应展示的技能清单：激活会话用其快照；无会话则按当前空间实算 */
    public List<Skill> currentSkills() {
        if (manager.currentSession != null) return manager.currentSession.loop.allSkills();
        return skillsOf(manager.currentWorkspaceName).skills;
    }

    /**
     * 一个插件包目录里声明了哪些能力（只看目录与清单，与启没启用、批没批准无关；设置页的「贡献」一栏，W9）。
     * 读不了的条目（清单坏了、目录读不了）不数，健康检查一栏另有说明。
     */
    static String declaredCapabilities(Path dir) {
        int skills = 0, agents = 0, commands = 0, tools = 0, hooks = 0, mcp = 0;
        try {
            Path skillsDir = dir.resolve("skills");
            if (Files.isDirectory(skillsDir)) {
                skills = com.minion.core.skills.SkillManager.scanTree(skillsDir, 4, 64).skills.size();
                tools += countBySuffix(dir.resolve("skills"), ".json", true);
            }
            agents = countBySuffix(dir.resolve("agents"), ".md", false);
            commands = countBySuffix(dir.resolve("commands"), ".md", false);
            tools += countBySuffix(dir.resolve("tools"), ".json", false);
            com.minion.core.plugins.PluginManifest manifest = com.minion.core.plugins.PluginManifest.load(dir);
            hooks = manifest.hookCommands.size();
            mcp = manifest.mcpServers.size();
        } catch (Exception ignored) { /* 目录或清单坏了：数到哪算哪，健康检查一栏另有说明 */ }
        StringBuilder sb = new StringBuilder();
        badge(sb, "技能", skills);
        badge(sb, "子代理", agents);
        badge(sb, "命令", commands);
        badge(sb, "脚本工具", tools);
        badge(sb, "Hook", hooks);
        badge(sb, "MCP", mcp);
        return sb.toString();
    }

    /** 目录下（skillsWithTools = 连各技能子目录的 tools/ 一起）某种后缀的文件数；目录不存在 = 0 */
    static int countBySuffix(Path dir, String suffix, boolean skillToolDirs) {
        int count = 0;
        if (!Files.isDirectory(dir)) return 0;
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                if (Files.isRegularFile(child) && child.getFileName().toString().endsWith(suffix)) count++;
                else if (skillToolDirs && Files.isDirectory(child))
                    count += countBySuffix(child.resolve("tools"), suffix, false);
            }
        } catch (java.io.IOException unreadable) {
            return count;
        }
        return count;
    }

    static void badge(StringBuilder sb, String label, int count) {
        if (count <= 0) return;
        if (sb.length() > 0) sb.append('、');
        sb.append(label).append(' ').append(count);
    }

}
