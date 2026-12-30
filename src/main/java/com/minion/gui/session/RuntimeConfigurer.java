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
 * 运行时配置（W17 从 SessionManager 拆出）：Agent 运行时装配、默认值与上下文安全上限、
 * 模型选择 / 角色路由 / 切换与回退、成本价格登记、团队预设、定时与后台作业的调度。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class RuntimeConfigurer {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    RuntimeConfigurer(SessionManager manager) { this.manager = manager; }

    void configureAgentRuntime(AgentLoop loop,SessionManager.WorkspaceCtx ctx,Session parent) {
        loop.setPluginAgentDefinitions(manager.pluginAgents);
        // §13.1 分层链随活动空间装配（configureAgentRuntime 在会话创建/恢复时执行）
        manager.config.attachSettingsChain(ctx.settingsChain);
        // 读配置 → 写到会话：与无界面（HeadlessRunner）同一份 RuntimeFeatureSettings（2026-12-13 WP2），不再在这里逐项赋值。
        // 放在装分层链之后：子 Agent 轮次、空转轮数、情节记忆、召回精排这几项以前在装链之前读，项目层 / 用户层给的值不生效
        com.minion.core.agent.RuntimeFeatureSettings featureSettings =
                com.minion.core.agent.RuntimeFeatureSettings.from(manager.config);
        featureSettings.apply(loop);
        featureSettings.applyContext(loop.contextManager());
        // §10.9 持续信任：Hook 附加 workspace 持久信任库并尝试跨会话恢复（全部指纹匹配才免提示启用）
        com.minion.core.security.TrustGate gate = manager.workspaceRegistry.trustGateOf(ctx);
        loop.ccHookSystem().attachTrustStore(gate == null ? null : gate.store());
        if (gate != null) {
            try { loop.ccHookSystem().tryResumeFromTrust(); }
            catch (Exception e) { com.minion.core.diagnostics.DiagnosticLog.warn("trust",
                    "Hook 信任恢复失败（保持禁用）: " + e.getMessage()); }
        }
        loop.ccHookSystem().attachPluginHooks(manager.pluginHooks);   // §7.2/W6：已批准的插件 hook（信任复核在装载时做过）
        // §1.3 模型降级链（默认空=完全保持现状）；§1.2 retry.profile 已随 RuntimeFeatureSettings 写到会话
        loop.setModelFallback(manager.config.get("model.fallbackChain", ""),
                next -> switchFallbackModel(loop, ctx, parent, next));
        // 组合 A P0-2：额度/余额不足时是否允许按降级链自动换模型（默认 false：只给一句可读的话，绝不自动换模型）
        loop.setQuotaFallbackEnabled(manager.config.quotaFallbackEnabled());
        loop.setQuotaFallbackResolver(next -> {
            ModelConfig mc = manager.modelsForCollaborator().get(next);
            return mc == null ? null : mc.modelName;
        });
        // 2.4.46 组合 1：任务级模型路由（默认 false：额度不足时仍只由 model.quotaFallback.enabled 决定）
        loop.setTaskRouting(manager.config.taskRoutingEnabled(), manager.config.taskRoutingMaxSwitches(),
                manager.config.taskRoutingWhitelist(), manager.config.taskRoutingHighStakes());
        // §6.1 MINION.md 自动发现（默认关；projectMd 原行为不变）+ 附录 D.2 replica 布局
        // （setReplicaLayout 在 SystemPromptBuilder 构造处接线，见 AgentLoop 构造调用）
        if (manager.config.instructionsEnabled())
            loop.setInstructionLoader(new com.minion.core.context.InstructionLoader(
                    Paths.get(loop.workspace().workDir()), manager.jarDir, true));
        // §1.1 成本统计/缓存检测开关已随 RuntimeFeatureSettings 写到会话；这里登记单价表（cost.price.<model>.{input,output,cacheRead,cacheWrite}）
        registerCostPrices(loop, parent);
        loop.setToolProfileSupplier(()->{
            try {
                ModelConfig current=parent.runtimeModelConfig==null?modelForSession(parent):parent.runtimeModelConfig;
                String fingerprint=com.minion.core.agent.ModelProbe.fingerprint(current.copy());
                Path root=Paths.get(loop.workspace().workDir()).resolve(".minion/model-capabilities");
                if(!com.minion.core.tools.PathsGuard.inside(loop.workspace().workDir(),root))return null;
                return new com.minion.core.llm.ModelCapabilityStore(root).load(fingerprint);
            }catch(Exception unavailable){return null;}
        });
        // 视觉拒绝自愈：上游 400 拒图（如 1210）时把 VISION=UNSUPPORTED 写入能力存储，
        // 本会话立即剥图重试，重启/新会话由注入前检查直接跳过图片
        loop.setVisionRejectionSink(mark -> {
            if (mark == null || !mark) return;
            try {
                ModelConfig current=parent.runtimeModelConfig==null?modelForSession(parent):parent.runtimeModelConfig;
                String fingerprint=com.minion.core.agent.ModelProbe.fingerprint(current.copy());
                Path root=Paths.get(loop.workspace().workDir()).resolve(".minion/model-capabilities");
                if(!com.minion.core.tools.PathsGuard.inside(loop.workspace().workDir(),root))return;
                com.minion.core.llm.ModelCapabilityStore store=new com.minion.core.llm.ModelCapabilityStore(root);
                com.minion.core.llm.ModelCapabilityProfile profile=store.load(fingerprint);
                store.save(profile.withCapability(
                        com.minion.core.llm.ModelCapabilityProfile.Capability.VISION,
                        com.minion.core.llm.ModelCapabilityProfile.State.UNSUPPORTED));
            }catch(Exception unavailable){/* 能力存储写失败不影响当前会话的运行期抑制 */}
        });
        loop.setChildModelTierResolver(manager.runtimeConfigurer::modelDisplayForTier);
        loop.setIndependentReviewModelSupplier(manager.runtimeConfigurer::reviewModelDisplay);
        loop.setChildExploreDefaultTierSupplier(()->manager.config.get("agent.child.exploreDefaultTier","inherit"));
        loop.setRootedRuntimeFactory((name,id,executionRoot) -> {
            ModelConfig mc=name==null||name.trim().isEmpty()
                    ? (parent.runtimeModelConfig==null?modelForSession(parent):parent.runtimeModelConfig.copy())
                    : manager.modelsForCollaborator().get(name); // Explicit child model must resolve to a user-configured display name.
            if(mc==null) throw new IllegalArgumentException("指定模型不存在: "+name);
            Workspace isolated=new Workspace(executionRoot==null?ctx.workspace.workDir():executionRoot);
            List<String> roots=new ArrayList<String>(ctx.workspace.extraAllowedDirs());
            roots.add(manager.workspaceRegistry.tmpDirOf(parent.id).toString());
            roots.add(manager.workspaceRegistry.tmpDirOf(parent.id+"-agent-"+id).toString());
            roots.add(ctx.skillsDir);
            isolated.setExtraAllowedDirs(roots);
            // 主会话切在 worktree 里时，不带隔离目录的子 Agent 沿用同一个作用域：当前目录、cd 范围、写入范围都跟主会话一致
            if(executionRoot==null){
                if(loop.workspace().inWorktree())isolated.enterWorktree(loop.workspace().worktreeRoot());
                isolated.restore(loop.workspace().cwd().toString());
            }
            Session child=Session.create(isolated.workDir(),mc.modelName);
            child.id=parent.id+"-agent-"+id; child.modelDisplayName=mc.displayName;
            // 2.4.46：这个子 Agent 到了成功的终态时，放开它的页签租约、忘记它的确认门（失败、超时、取消都保留，供续跑；绝不碰主会话的）
            com.minion.core.agent.ChildBrowserLifecycleHooks.register(child.id, (fullChildId, ok) -> {
                if (!ok) return;
                com.minion.core.tools.plugin.BrowserManager bm = manager.plugins() == null ? null : manager.plugins().browserManager();
                if (bm != null) bm.releaseTabLease(fullChildId);
                ctx.forgetGate(fullChildId);
            });
            LlmClient client=manager.newLlm(mc);
            try {
                int safe=safeContextLimit(mc,child);
                TaskState.Child prior=parent.taskState.child(id);
                if(prior!=null&&mc.displayName.equals(prior.model)&&prior.maxContextTokens>=8192) safe=Math.min(safe,prior.maxContextTokens);
                ToolRegistry tools=manager.toolAssembler.newRegistry(ctx,child,isolated,
                        com.minion.core.team.TeamTools.RegistrationRole.NONE);
                tools.register(new com.minion.core.tools.TodoWriteTool(child.todos));
                tools.register(new com.minion.core.tools.TodoReadTool(child.todos));   // WP20：子 Agent 读自己的本地清单（执行时由 SubAgentLoop 换成本地那一份）
                AgentRuntime runtime=new AgentRuntime(client,mc.displayName,safe,mc.compressThreshold,mc.maxOutputTokens,mc.stableContextTokens,tools,isolated,true);
                runtime.onClose(() -> releaseChildRuntime(child.id));
                return runtime;
            } catch(RuntimeException e) { releaseChildRuntime(child.id); client.close(); throw e; }
        });
    }

    public void configureAgentDefaults(SessionHandle h,String model,String mode,String tools) {
        if(h==null||h.deleted) throw new IllegalArgumentException("会话不存在");
        if(!manager.ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        if(model!=null&&!model.trim().isEmpty()) throw new IllegalArgumentException("子Agent模型已锁定为主会话模型，不能单独配置");
        if(!"worker".equals(mode)&&!"explore".equals(mode)) throw new IllegalArgumentException("模式只支持worker/explore");
        h.session.subAgentModelName=null; h.session.subAgentMode=mode; h.session.subAgentTools=tools==null?"":tools.trim();
        if(!h.running) manager.sessionLoader.persist(h);
    }

    public void configureContext(SessionHandle h,String profile,int safeWindow) {
        if(h==null||h.deleted) throw new IllegalArgumentException("会话不存在");
        if(!manager.ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        int configured=manager.modelForSession(h).maxContextTokens;
        if(safeWindow!=0&&(safeWindow<8192||safeWindow>configured)) throw new IllegalArgumentException("安全窗口需为8192到模型配置上限之间；0表示自动");
        if(!"compact".equals(profile)&&!"balanced".equals(profile)) throw new IllegalArgumentException("profile支持balanced/compact");
        h.session.contextProfile=profile; h.session.preferredContextLimit=safeWindow;
        ContextManager cm=h.loop.contextManager();
        if(cm!=null) { cm.setRequestProfile(profile); configureSafeContext(cm,manager.modelForSession(h),h.session); }
        if(!h.running) manager.sessionLoader.persist(h);
    }

    /**
     * 旧版针对用户内网Qwen3.8空响应现象的经验保护，不代表模型官方窗口。
     * 对旧版非Flash型号的自动模式先按60k运行；Flash部署可按模型配置使用更大窗口。
     * 若服务端实际窗口更小，
     * AgentLoop 只从明确的 HTTP 上下文超限学习，并把结果保存在 session.observedContextLimit。
     */
    void configureSafeContext(ContextManager cm, ModelConfig mc, Session session) {
        cm.setOutputReserveTokens(mc.maxOutputTokens);
        cm.setStableContextTokens(mc.stableContextTokens);
        cm.setInitialSafeMax(safeContextLimit(mc, session));
        cm.enableCalibration(com.minion.core.context.TokenCalibrationStore.key(mc.provider, mc.url, mc.modelName),
                tokenCalibrationStore());
    }

    static int safeContextLimit(ModelConfig mc, Session session) {
        int safe = mc.maxContextTokens;
        // 以实际模型名判断；用户沿用旧“千问3.8”标识配置DeepSeek时也不能误套60K。
        String id = (mc.modelName != null && !mc.modelName.trim().isEmpty() ? mc.modelName
                : mc.displayName == null ? "" : mc.displayName).toLowerCase(java.util.Locale.ROOT);
        if ((session==null||session.preferredContextLimit==0)&&!id.contains("flash")
                &&(id.contains("qwen3.8") || id.contains("qwen-3.8")
                || id.contains("qwen_3.8") || id.contains("千问3.8"))) {
            safe = Math.min(safe, 60000);
        }
        if(session!=null&&session.preferredContextLimit>0) safe=Math.min(safe,session.preferredContextLimit);
        if (session != null && session.observedContextLimit > 0)
            safe = Math.min(safe, session.observedContextLimit);
        return safe;
    }

    com.minion.core.context.TokenCalibrationStore tokenCalibrationStore() {
        if (manager.tokenCalibrationStore == null) {
            manager.tokenCalibrationStore = new com.minion.core.context.TokenCalibrationStore(
                    manager.jarDir.resolve(".session").resolve("token-calibration.json"));
        }
        return manager.tokenCalibrationStore;
    }

    /**
     * §1.3 模型降级切换（仅本会话）：替换 loop/ContextManager 客户端并同步 handle 与 Session
     * 模型字段；不动 ModelManager.setCurrent（那只影响新会话默认，不得用于降级）。
     * 返回实际切换的模型名；找不到配置或构造失败返回 null（调用方取链中下一项）。
     */
    String switchFallbackModel(AgentLoop loop, SessionManager.WorkspaceCtx ctx, Session parent, String modelName) {
        try {
            ModelConfig mc = manager.modelsForCollaborator().get(modelName);
            if (mc == null) return null;
            LlmClient fresh = newSessionLlm(mc);
            loop.setLlm(fresh);
            ContextManager cm = loop.contextManager();
            if (cm != null) {
                cm.setLlm(fresh.forRole(com.minion.core.llm.RoleRoutedLlmClient.COMPACTION));
                cm.update(mc.maxContextTokens, mc.compressThreshold, mc.keepRecentMessages);
                // 输出余量、自动压缩点、安全窗口与校准都要跟着换成的模型走（update 只换窗口/比例/保留条数），
                // 否则主 Agent 沿用原模型的压缩线，而此后派发的子 Agent 用的是备用模型的，两边对不上
                configureSafeContext(cm, mc, parent);
            }
            parent.runtimeModelConfig = mc;
            parent.modelDisplayName = mc.displayName;
            parent.modelName = mc.modelName;
            for (SessionHandle h : ctx.sessions)
                if (h.session == parent) { h.llm = fresh; break; }
            return mc.modelName;
        } catch (Exception failed) {
            return null;
        }
    }

    /**
     * 让会话跟着插件快照走（W8）：AgentLoop 每轮开始前比对 {@link SessionManager#pluginSnapshot} 的版本号，变了就调这里，
     * 把这个会话的技能与子代理定义换成当前快照——启用 / 停用插件对已打开的会话下一轮生效，不用新建会话。
     * 在该会话的线程上、本轮开始前调用。
     */
    void followPluginSnapshot(final java.util.function.Supplier<String> workspaceName, final AgentLoop loop) {
        followPluginSnapshot(workspaceName, loop, manager.pluginSnapshot.get().version);
    }

    /**
     * 同上。{@code assembledFrom} 是装这个会话之前记下的快照版本号（2026-12-09 审计 P1 #16）：装会话期间
     * （新建 / 恢复都在界面线程上）正好有插件重载在别的线程上生效的话，按当前版本号记基准等于告诉会话“你已经是最新的”，
     * 这次重载就漏掉它了；按装配前的版本号记，第一轮开始前会补刷一次
     */
    void followPluginSnapshot(final java.util.function.Supplier<String> workspaceName, final AgentLoop loop,
            long assembledFrom) {
        loop.setPluginSnapshotSource(new AgentLoop.PluginSnapshotSource() {
            @Override public com.minion.core.agent.PluginRuntimeSnapshot current() { return manager.pluginSnapshot.get(); }

            @Override public void refresh() {
                String name = workspaceName.get();
                SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(name);
                if (ctx == null) return;
                // 不走空间级缓存（那是给界面线程用的）：这里在会话线程上直接按当前插件技能重装一遍。
                // 技能与子代理定义取自同一份快照（2026-12-09 审计 P1 #16）：以前分头读 manager.pluginSkills / pluginAgents，
                // 两次读之间正好换了一版的话，装进会话的两边就不是一个版本的
                com.minion.core.agent.PluginRuntimeSnapshot snapshot = manager.pluginSnapshot.get();
                SkillSet.Result sk = SkillSet.withExtra(
                        manager.skillSet.resolve(manager.workspaceRegistry.projectSkillsDirOf(name)), snapshot.skills);
                loop.setAllSkills(sk.skills);
                manager.toolAssembler.applySkillEnhancements(loop, ctx);
                loop.setPluginAgentDefinitions(snapshot.agents);
            }
        }, assembledFrom);
    }

    /** §1.1 单价表注册：cost.price.<model>.{input,output,cacheRead,cacheWrite}（元/百万 token）；
     *  cacheRead/Write 缺省按参考比例（0.1×/1.25× input）；默认模型作为未配置模型的回退价 */
    void registerCostPrices(AgentLoop loop, Session parent) {
        com.minion.core.llm.CostTracker tracker = loop.costTracker();
        String defaultModel = parent.runtimeModelConfig == null ? parent.modelName
                : parent.runtimeModelConfig.modelName;
        tracker.setDefaultModel(defaultModel);
        java.util.Set<String> keys = manager.config.keysWithPrefix("cost.price.");
        java.util.Set<String> models = new java.util.LinkedHashSet<String>();
        for (String k : keys) {
            // 键形如 cost.price.<模型名>.input；模型名本身可以带点（qwen3.5-plus、gpt-4.1），以前按 4 段切分就把它们丢了
            String rest = k.substring("cost.price.".length());
            int dot = rest.lastIndexOf('.');
            if (dot > 0) models.add(rest.substring(0, dot));
        }
        for (String model : models) {
            tracker.setPrice(model, new com.minion.core.llm.CostTracker.Price(
                    doubleOrNull(manager.config.get("cost.price." + model + ".input", null)),
                    doubleOrNull(manager.config.get("cost.price." + model + ".output", null)),
                    doubleOrNull(manager.config.get("cost.price." + model + ".cacheRead", null)),
                    doubleOrNull(manager.config.get("cost.price." + model + ".cacheWrite", null))));
        }
    }

    static Double doubleOrNull(String v) {
        if (v == null || v.trim().isEmpty()) return null;
        try { return Double.parseDouble(v.trim()); } catch (NumberFormatException e) { return null; }
    }

    ModelConfig modelForSession(Session session) {
        ModelConfig chosen = session.modelDisplayName == null
                ? null : manager.modelsForCollaborator().get(session.modelDisplayName);
        if (chosen != null) return chosen;
        // 旧版会话只保存服务端modelName；只有唯一匹配才迁移，避免同名不同接口误选。
        if (session.modelDisplayName == null || session.modelDisplayName.trim().isEmpty()) {
            ModelConfig unique = null;
            for (ModelConfig candidate : manager.modelsForCollaborator().list()) {
                if (session.modelName != null && session.modelName.equals(candidate.modelName)) {
                    if (unique != null) return manager.modelsForCollaborator().current();
                    unique = candidate;
                }
            }
            if (unique != null) return unique;
            return manager.modelsForCollaborator().current(); // 无法识别的旧会话保留旧版全局回退规则。
        }
        return manager.modelsForCollaborator().defaultModel();
    }

    /**
     * Parent-session client with optional, lazy side-query routes. Child/team factories keep
     * using newLlm directly so an auxiliary role can never recursively create another router.
     */
    LlmClient newSessionLlm(ModelConfig mc) {
        LlmClient primary = manager.newLlm(mc);
        Map<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory> routes =
                new LinkedHashMap<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory>();
        addModelRoleRoute(routes, com.minion.core.llm.RoleRoutedLlmClient.TITLE, mc);
        addModelRoleRoute(routes, com.minion.core.llm.RoleRoutedLlmClient.COMPACTION, mc);
        addModelRoleRoute(routes, com.minion.core.llm.RoleRoutedLlmClient.REVIEW, mc);
        return routes.isEmpty() ? primary : new com.minion.core.llm.RoleRoutedLlmClient(primary, routes);
    }

    void addModelRoleRoute(
            Map<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory> routes,
            String role, ModelConfig primary) {
        String configured = manager.config.get("model.role." + role, "");
        if (configured == null || configured.trim().isEmpty()) return;
        ModelConfig selected = manager.modelsForCollaborator().get(configured.trim());
        if (selected == null) for (ModelConfig candidate : manager.modelsForCollaborator().list())
            if (candidate.displayName != null && candidate.displayName.equalsIgnoreCase(configured.trim())) {
                selected = candidate; break;
            }
        if (selected == null) {
            DiagnosticLog.warn("model-role", "role=" + role + " 的模型不存在，回退会话主模型");
            return;
        }
        if (primary != null && selected.displayName.equalsIgnoreCase(primary.displayName)) return;
        final ModelConfig roleConfig = selected.copy();
        routes.put(role, new com.minion.core.llm.RoleRoutedLlmClient.RoleFactory() {
            @Override public LlmClient create() { return manager.newLlm(roleConfig); }
        });
    }

    String modelDisplayForTier(String tier) {
        String configured=manager.config.get("model.tier."+tier,"");
        if(configured==null||configured.trim().isEmpty())return null;
        ModelConfig exact=manager.modelsForCollaborator().get(configured.trim());
        if(exact==null)for(ModelConfig candidate:manager.modelsForCollaborator().list())
            if(candidate.displayName!=null&&candidate.displayName.equalsIgnoreCase(configured.trim())){exact=candidate;break;}
        if(exact!=null)return exact.displayName;
        ModelConfig unique=null;
        for(ModelConfig candidate:manager.modelsForCollaborator().list())if(candidate.modelName!=null&&candidate.modelName.equalsIgnoreCase(configured.trim())) {
            if(unique!=null)return null;
            unique=candidate;
        }
        return unique==null?null:unique.displayName;
    }

    /** Display name for independent code review; null means inherit the parent model. */
    String reviewModelDisplay() {
        String configured = manager.config.get("model.role.review", "");
        if (configured == null || configured.trim().isEmpty()) return null;
        ModelConfig selected = manager.modelsForCollaborator().get(configured.trim());
        if (selected == null) for (ModelConfig candidate : manager.modelsForCollaborator().list())
            if (candidate.displayName != null && candidate.displayName.equalsIgnoreCase(configured.trim()))
                return candidate.displayName;
        return selected == null ? null : selected.displayName;
    }

    /** 可用模型的显示名（/model 清单用） */
    List<String> modelNames() {
        List<String> names = new ArrayList<String>();
        for (ModelConfig mc : manager.modelsForCollaborator().list()) names.add(mc.displayName);
        return names;
    }

    /** 只切换指定会话；不修改全局默认模型。 */
    public boolean selectModelForSession(SessionHandle h, String name) {
        ModelConfig mc = manager.modelsForCollaborator().get(name);
        SessionManager.WorkspaceCtx ctx = h == null ? null : manager.ctxByName.get(h.workspaceName);
        if (mc == null || ctx == null || h.deleted || !ctx.sessions.contains(h)) return false;
        if (!manager.ensureLoaded(h)) return false;
        synchronized (h) {
            if (name.equals(h.session.modelDisplayName)) return true;
            if (h.running) {
                h.controller.onWarning("当前任务或子Agent仍在运行；为保证模型一致，请结束任务后再切换主模型");
                return false;
            }
            replaceSessionModel(h, mc);
            manager.sessionLoader.persist(h);
        }
        return true;
    }

    /** /model <名> 的反馈版：只切换当前会话，不动全局默认。先按显示名匹配（不分大小写，须唯一），再按服务端模型名
     *  匹配（同样须唯一）——同名不同接口不猜。任务运行中直接说明原因；其余被拒的情况由 {@link SessionManager#selectModelForSession} 兜底。 */
    public String modelSwitchFeedback(SessionHandle h, String name) {
        String query = name == null ? "" : name.trim();
        if (query.isEmpty()) return "用法：/model <模型名>。可用：" + String.join("、", modelNames());
        ModelConfig target = manager.modelsForCollaborator().get(query);
        if (target == null) {
            List<ModelConfig> byDisplayName = new ArrayList<ModelConfig>(), byModelName = new ArrayList<ModelConfig>();
            for (ModelConfig candidate : manager.modelsForCollaborator().list()) {
                if (candidate.displayName != null && candidate.displayName.equalsIgnoreCase(query)) byDisplayName.add(candidate);
                else if (candidate.modelName != null && candidate.modelName.equalsIgnoreCase(query)) byModelName.add(candidate);
            }
            if (byDisplayName.size() == 1) target = byDisplayName.get(0);
            else if (byDisplayName.size() > 1)
                return "有 " + byDisplayName.size() + " 个模型的显示名都是「" + query + "」（只差大小写），无法确定切到哪个";
            else if (byModelName.size() > 1) {
                List<String> twins = new ArrayList<String>();
                for (ModelConfig twin : byModelName) twins.add(twin.displayName);
                return "有 " + byModelName.size() + " 个模型的服务端名称都是「" + query + "」：" + String.join("、", twins)
                        + "；请改用显示名，如 /model " + twins.get(0);
            } else if (byModelName.size() == 1) target = byModelName.get(0);
        }
        if (target == null)
            return "没有叫「" + query + "」的模型。可用：" + String.join("、", modelNames()) + "（新增或修改请到设置里）";
        if (h == null || h.deleted) return "没有活动会话，模型未切换";
        if (target.displayName.equals(h.session.modelDisplayName)) return "当前已经是：" + target.displayName;
        if (h.running) return "未切换：当前任务或子 Agent 仍在运行，请结束任务后再切换主模型";
        return selectModelForSession(h, target.displayName)
                ? "已切换为：" + target.displayName + "（只影响本会话，全局默认不变）"
                : "未切换：当前会话不可用，或任务刚开始运行";
    }

    void replaceSessionModel(SessionHandle h, ModelConfig mc) {
        LlmClient fresh = newSessionLlm(mc);
        // 手动安全窗口属于旧模型；切换到另一个模型时不能把旧60K窗口带过去。
        // 修改同一模型设置时仍保留本会话的手动窗口。
        if (!java.util.Objects.equals(h.session.modelDisplayName, mc.displayName)
                || !java.util.Objects.equals(h.session.modelName, mc.modelName))
            h.session.preferredContextLimit = 0;
        LlmClient old = h.llm;
        h.llm = fresh;
        h.retireLlm(old);
        h.loop.setLlm(fresh);
        ContextManager cm = h.loop.contextManager();
        if (cm != null) {
            cm.setLlm(fresh.forRole(com.minion.core.llm.RoleRoutedLlmClient.COMPACTION));
            cm.update(mc.maxContextTokens, mc.compressThreshold, mc.keepRecentMessages);
            h.session.observedContextLimit = 0;
            configureSafeContext(cm, mc, h.session);
        }
        Tool contextTool = h.loop.registry().get("Context");
        if (contextTool instanceof ContextTool)
            ((ContextTool) contextTool).setMaxTokens(cm == null ? mc.maxContextTokens : cm.maxTokens());
        h.session.modelName = mc.modelName;
        h.session.modelDisplayName = mc.displayName;
        h.session.runtimeModelConfig = mc.copy();
        h.pendingModelRefresh = false;
    }

    /** 配置修改后按各会话自己的选择刷新客户端；修改新会话默认值不调用本方法。 */
    public void applyModelChanged() {
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded()) continue; // 未打开会话在首次加载时直接使用最新配置。
                synchronized (h) {
                    if (h.running) { h.pendingModelRefresh = true; continue; }
                    replaceSessionModel(h, manager.modelForSession(h));
                    manager.sessionLoader.persist(h);
                }
            }
        }
    }

    public void resetObservedContext(SessionHandle h) {
        if(h==null||h.deleted||h.running) throw new IllegalArgumentException("请等待会话空闲后重置；请先确认服务端窗口已调整");
        if(!manager.ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        h.session.observedContextLimit=0;
        configureSafeContext(h.loop.contextManager(),manager.modelForSession(h),h.session); manager.sessionLoader.persist(h);
    }

    /** Restore a single child without re-issuing the user's root task or draining queued work. */
    public String controlSubAgent(SessionHandle h,String id,String action) {
        if(h==null||h.deleted) return "会话不存在";
        if(!manager.ensureLoaded(h)) return "会话加载失败";
        if("stop".equals(action)) return h.loop.stopSubAgent(id)?"已请求停止子Agent，保留断点":"子Agent不在运行";
        if(!"resume".equals(action)&&!"retry".equals(action)) return "支持stop/resume/retry";
        if(h.running) return "恢复/重试前请先停止主任务并等待结束，避免重复执行";
        TaskState.Child child=h.session.taskState.child(id);
        if(child==null||!java.util.Objects.equals(child.taskId,h.session.taskState.id)) return "未找到当前任务的子Agent";
        if (!SessionManager.anyRunning(manager.ctxByName.get(h.workspaceName))) h.loop.restoreWorktreeScope();   // 与 send 相同：先回到本会话自己的 worktree 作用域
        final long generation=h.beginDispatch(); manager.sessionLoader.promoteSession(h); manager.notifyRunningChanged(h,true);
        h.pool.submit(() -> {
            try { h.controller.onSystem(h.loop.resumeSubAgent(id,"retry".equals(action))); }
            finally { if(h.finishDispatch(generation)) manager.notifyRunningChanged(h,false); }
        });
        return "已安排单个子Agent"+("retry".equals(action)?"重试（新一轮，旧记录归档）":"从记录恢复（先核对文件，仅补缺项）");
    }

    /** Release only this child's live registries; durable transcripts and job receipts stay on disk. */
    void releaseChildRuntime(String childSessionId) {
        com.minion.core.tools.dev.ProcessTool process = manager.processBySession.remove(childSessionId);
        if (process != null) process.shutdown();
        manager.ledgersBySession.remove(childSessionId);
        manager.workspaceRegistry.deleteRecursively(manager.workspaceRegistry.tmpDirOf(childSessionId));
    }

    public void armJobs(SessionHandle h){try{jobs(h);}catch(Exception e){reportJobError(h,e);}}

    public com.minion.core.agent.LocalJobs jobs(SessionHandle h)throws java.io.IOException {
        if(h==null||h.deleted)throw new java.io.IOException("会话不存在");
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(h.workspaceName);
        if(ctx==null||!ctx.sessions.contains(h))throw new java.io.IOException("工作空间或会话不存在");
        // The legacy ledger is keyed by physical project root + session ID.
        // Refuse ambiguous copies rather than sharing a rule or running it twice.
        Path root=Paths.get(ctx.workspace.workDir()).toAbsolutePath().normalize();
        for(SessionManager.WorkspaceCtx other:manager.ctxByName.values())if(other!=ctx){
            boolean duplicate=false;
            for(SessionHandle candidate:other.sessions)if(!candidate.deleted&&h.id.equals(candidate.id)){duplicate=true;break;}
            if(duplicate){
                Path path=Paths.get(other.workspace.workDir()).toAbsolutePath().normalize();
                if(root.equals(path)||(Files.isDirectory(root)&&Files.isDirectory(path)&&Files.isSameFile(root,path)))
                    throw new IOException("该目录下存在跨项目同 ID 对话，无法安全绑定自动化。请在本项目新建专用对话。");
            }
        }
        com.minion.core.agent.LocalJobs existing=manager.localJobs.get(h);if(existing!=null)return existing;
        com.minion.core.agent.LocalJobs fresh=manager.ledgerFor(h.id,ctx.workspace);
        com.minion.core.agent.LocalJobs prior=manager.localJobs.putIfAbsent(h,fresh);manager.localJobErrors.remove(h.id);return prior==null?fresh:prior;
    }

    /** 每 10 秒一次的兜底（WP14）：每个有账本的会话让它的调度器看一眼——Cron、文件监听、宿主是不是空下来了，顺带给进行中的运行记心跳。
     *  到点、立即运行、一次运行结束都走条件唤醒（{@code requestTick}），不靠这里 */
    void tickJobs(){
        for(SessionManager.WorkspaceCtx ctx:manager.ctxByName.values())for(SessionHandle h:new ArrayList<SessionHandle>(ctx.sessions)){
            if(h.deleted)continue;
            if(!manager.automationSchedulers.containsKey(h)&&!Files.isRegularFile(Paths.get(ctx.workspace.workDir(),".minion","reliability",h.id,"jobs.json")))continue;
            try{scheduler(h).poll();}catch(Exception e){reportJobError(h,e);}
        }
    }

    /** WP14：这个会话的自动化调度器。第一次用到时装配：账本 + 账本目录里的调度锁 + 到点唤醒，宿主适配是 {@link ScheduledTurnHost} */
    com.minion.core.agent.AutomationScheduler scheduler(SessionHandle h)throws java.io.IOException {
        synchronized(manager.automationSchedulers){                     // 两处同时装配会让账本挂上后一个的锁，只留一个
            com.minion.core.agent.AutomationScheduler existing=manager.automationSchedulers.get(h);if(existing!=null)return existing;
            com.minion.core.agent.LocalJobs ledger=jobs(h);
            Config config=manager.config;                                 // WP14：退避、宽限、历史上限都从配置来（数值，出厂值见 config.properties）
            ledger.tune(java.util.concurrent.TimeUnit.SECONDS.toMillis(config.automationMisfireGraceSeconds()),
                    java.util.concurrent.TimeUnit.SECONDS.toMillis(config.automationRetryBaseSeconds()),
                    java.util.concurrent.TimeUnit.SECONDS.toMillis(config.automationRetryMaxSeconds()),
                    (int)config.automationRetryMaxAttempts(),(int)config.automationHistoryPerJob());
            com.minion.core.agent.AutomationScheduler fresh=new com.minion.core.agent.AutomationScheduler(
                    ledger,System::currentTimeMillis,manager.jobWorker(),com.minion.core.agent.AutomationScheduler.timerAlarm());
            fresh.start(automationHost(h));
            manager.automationSchedulers.put(h,fresh);
            return fresh;
        }
    }

    /** WP14：这个会话的宿主适配（把运行交给会话队列、认出正在跑的那一轮）。装配调度器时用；测试里配假钟也是它 */
    com.minion.core.agent.AutomationScheduler.Dispatcher automationHost(SessionHandle h){return new ScheduledTurnHost(h);}

    /** WP14：这个会话上正在执行的那条自动化运行（runId）；「停止当前运行」靠它认出正在跑的就是不是这一条 */
    final java.util.Map<SessionHandle,String> runningAutomationRuns=new java.util.concurrent.ConcurrentHashMap<SessionHandle,String>();

    /** WP14：会话线程轮到这条自动化运行了，先向调度器回报「开始」。返回 false = 它已经不再是等着执行的那一条（排队时被用户取消了）：不许执行 */
    boolean scheduledTurnStarting(SessionHandle h,com.minion.core.agent.LocalJobs.Job job){
        com.minion.core.agent.AutomationScheduler scheduler=manager.automationSchedulers.get(h);
        if(scheduler==null||job==null||job.activeRunId==null)return true;      // 没有调度器的旧入口：照旧直接跑
        boolean allowed=false;
        try{allowed=scheduler.hostStarted(job.activeRunId);}catch(IOException e){reportJobError(h,e);}
        if(allowed)runningAutomationRuns.put(h,job.activeRunId);              // 没能记下「开始」就不跑：账本上不能有一条其实没在跑的 running
        return allowed;
    }

    void scheduledTurnOver(SessionHandle h){runningAutomationRuns.remove(h);}

    /** WP14：调度器的宿主适配——把认领到的运行交给这个会话自己的串行队列（和用户的消息同一个队列，不抢占用户正在跑的任务） */
    final class ScheduledTurnHost implements com.minion.core.agent.AutomationScheduler.Dispatcher {
        private final SessionHandle h;
        ScheduledTurnHost(SessionHandle h){this.h=h;}
        @Override public boolean hostIdle(){return !h.running&&!h.deleted;}
        @Override public String fingerprint(){return com.minion.core.agent.ModelProbe.fingerprint(manager.modelForSession(h));}
        @Override public com.minion.core.agent.AutomationScheduler.Rejection dispatch(com.minion.core.agent.LocalJobs.Job job,com.minion.core.agent.AutomationRun run){
            if(h.deleted)return com.minion.core.agent.AutomationScheduler.Rejection.permanently("绑定对话已删除");
            try{
                if(!manager.ensureLoaded(h))return com.minion.core.agent.AutomationScheduler.Rejection.transiently("会话一时加载不出来，没有可用的宿主");
                if(!manager.sessionDispatcher.sendScheduled(h,scheduledPrompt(job),job))
                    return com.minion.core.agent.AutomationScheduler.Rejection.transiently("会话的串行队列暂时接不了");
                return null;       // 已经排进会话队列；接受 / 开始 / 结束由会话线程逐个回报
            }catch(RuntimeException trouble){
                return com.minion.core.agent.AutomationScheduler.Rejection.transiently("排进会话队列之前出错："
                        +com.minion.core.agent.AutomationScheduler.brief(trouble));
            }
        }
        @Override public void stop(String runId){
            // 还排在队列里的不用撤：轮到它时发现已经被取消，自己就不跑。正在跑的就是这一轮：走会话原有的停止入口
            if(runId.equals(runningAutomationRuns.get(h)))manager.sessionDispatcher.stop(h);
        }
    }

    /** 计划任务的提示词。带扩展授权的任务（W14）在后面附上用户授予了什么、交付目录在哪——模型得知道，用户回看记录也看得见 */
    static String scheduledPrompt(com.minion.core.agent.LocalJobs.Job job) {
        if (job.grants == null || job.grants.isEmpty()) return job.prompt;
        StringBuilder note = new StringBuilder(job.prompt).append("\n\n[自动化授权] 用户已授权本任务使用：")
                .append(com.minion.core.agent.AutomationGrants.describe(job.grants));
        if (com.minion.core.agent.AutomationGrants.has(job.grants, com.minion.core.agent.AutomationGrants.DELIVER))
            note.append("；交付目录：").append(job.deliverDir).append("（文档类产物只能写进这个目录）");
        return note.append("。授权只对本回合有效。").toString();
    }

    /** 兼容入口：没有调度器的旧路径按这一轮成没成功结算 */
    void finishScheduled(SessionHandle h,com.minion.core.agent.LocalJobs.Job job,boolean success){
        if(job==null||h.deleted)return;
        com.minion.core.agent.LocalJobs ledger=manager.localJobs.get(h);
        if(ledger!=null)try{ledger.finish(job.id,success);}catch(IOException e){reportJobError(h,e);}
    }

    /**
     * WP14：一条自动化回合在会话线程上结束了，按这一轮的出口记录显式结算（不再等下一拍去猜「成没成功」）。
     * 用户停掉的记取消——不算成功、不自动重试，定义本身不暂停；没完成的记执行失败，定义暂停等人工核对。
     * 回执是幂等的：已经结算过（包括排队时就被取消）的不会再写。
     */
    void settleScheduled(SessionHandle h,com.minion.core.agent.LocalJobs.Job job,boolean turnSucceeded,boolean interrupted){
        if(job==null||h.deleted)return;
        com.minion.core.agent.AutomationScheduler scheduler=manager.automationSchedulers.get(h);
        if(scheduler==null||job.activeRunId==null){finishScheduled(h,job,turnSucceeded);return;}
        com.minion.core.agent.TerminalDecision decision=h.loop==null?null:h.loop.terminalDecision();
        String ref=decision==null||decision.terminalState==null?null:decision.terminalState+"/"+decision.reasonCode;
        // 内网浏览器方案 BR18：浏览器把它挡住了（起不来 / 停下来等人 / 危险点击没人点头）——原因写进运行记录，并在主窗口说一声
        String browserBlocker=h.loop==null?null:h.loop.scheduledTurnBlocker();
        try{
            boolean taken;
            if(interrupted)taken=scheduler.hostFinished(job.activeRunId,com.minion.core.agent.AutomationRun.CANCELLED,
                    com.minion.core.agent.AutomationRun.USER_CANCELLED,"用户停止了这一轮",null);
            else if(turnSucceeded)taken=scheduler.hostCompleted(job.activeRunId,ref);
            else taken=scheduler.hostFailed(job.activeRunId,browserBlocker!=null?"浏览器要人工处理——"+browserBlocker
                    :"这一轮没有完成"+(decision==null||decision.reasonCode==null?"":"（"+decision.reasonCode+"）"),ref);
            if(taken&&!turnSucceeded&&!interrupted&&browserBlocker!=null)
                manager.notifyError("计划任务「"+job.title+"」没有完成，已暂停等人工处理："+browserBlocker);
        }catch(IOException e){reportJobError(h,e);}
    }

    void reportJobError(SessionHandle h,Exception e){
        String message=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
        if(h!=null&&!message.equals(manager.localJobErrors.put(h.id,message)))manager.notifyError(jobErrorNotice(message));
    }
    /** 账本报上来的错在主窗口里怎么说。2026-12-17 审计修复第四批：核对出冲突（账本刚被别的进程改过，这次修改没存上）不是「暂停」——
     *  定义没停，按实际发生的事说；别的照旧 */
    static String jobErrorNotice(String message){
        return com.minion.core.agent.LocalJobs.CONFLICT.equals(message)?message:"本地计划任务已暂停，请检查配置: "+message;
    }

    public List<String> teamPresetNames() { return com.minion.core.team.TeamPresets.names(); }

    public List<String> teamRoles(String preset) { return com.minion.core.team.TeamPresets.roles(preset); }

    public String startTeamPreset(String team,String preset) {
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(manager.currentWorkspaceName);
        if(ctx==null)return "当前没有可用工作区";
        try {
            List<String> roles=com.minion.core.team.TeamPresets.roles(preset);
            new com.minion.core.team.TeamMailbox(com.minion.core.team.TeamTools.teamsRoot(
                    ctx.workspace.workDir()),team).create(roles);
            com.minion.core.team.TeammateRunner runner=teamRunnerFor(ctx);
            for(String role:com.minion.core.team.TeamPresets.workerRoles(preset))runner.start(team,role);
            return "团队 "+team+" 已启动（"+preset+"）："+String.join("、",roles);
        }catch(Exception e){return "团队启动失败: "+e.getMessage();}
    }

    public String stopTeam(String team) {
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(manager.currentWorkspaceName);
        if(ctx==null)return "当前没有可用工作区";
        teamRunnerFor(ctx).stopTeam(team);
        return "团队 "+team+" 已停止";
    }

    public Path teamsRoot() {
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(manager.currentWorkspaceName);
        return ctx==null?null:com.minion.core.team.TeamTools.teamsRoot(ctx.workspace.workDir());
    }

    public com.minion.core.team.TeammateRunner teamRunner() {
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(manager.currentWorkspaceName);
        return ctx==null?null:teamRunnerFor(ctx);
    }

    com.minion.core.team.TeammateRunner teamRunnerFor(SessionManager.WorkspaceCtx ctx) {
        return manager.teamRunners.computeIfAbsent(ctx.name,n -> {
            final String ideKey = SessionManager.ideBridgeKey(Paths.get(ctx.workspace.workDir()));
            return new com.minion.core.team.TeammateRunner(ctx.workspace.workDir(),manager.config,
                        () -> manager.modelsForCollaborator().defaultModel() == null ? null : manager.modelsForCollaborator().defaultModel().copy(),
                        mc -> manager.newLlm(mc),
                        () -> {
                            SessionHandle h=manager.currentSession();
                            return h==null||h.loop==null?com.minion.core.agent.AgentRunBudget.unlimited():h.loop.runBudget;
                        },
                        // W13：团队成员需要用户决定的操作（比如跑构建）带着「团队成员:…」来源冒泡到主界面
                        () -> new com.minion.core.bridge.IdeConfirmUi(manager.confirmUiForCollaborator(),
                                () -> com.minion.core.bridge.IdeConfirmUi.channel(manager.ideBridgesForCollaborator().get(ideKey))));
        });
    }

}
