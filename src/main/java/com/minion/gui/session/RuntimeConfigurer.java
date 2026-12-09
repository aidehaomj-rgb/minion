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
        loop.setChildRoundLimit(manager.config.childRoundLimit());
        loop.setChildMaxEmptyRounds(manager.config.childMaxEmptyRounds());
        loop.setEpisodeMemoryEnabled(manager.config.episodeMemoryEnabled());
        loop.setLlmRecallEnabled(manager.config.memoryLlmRecallEnabled());   // W16：召回精排（默认关）
        // §13.1 分层链随活动空间装配（configureAgentRuntime 在会话创建/恢复时执行）
        manager.config.attachSettingsChain(ctx.settingsChain);
        // §10.9 持续信任：Hook 附加 workspace 持久信任库并尝试跨会话恢复（全部指纹匹配才免提示启用）
        com.minion.core.security.TrustGate gate = manager.workspaceRegistry.trustGateOf(ctx);
        loop.ccHookSystem().attachTrustStore(gate == null ? null : gate.store());
        if (gate != null) {
            try { loop.ccHookSystem().tryResumeFromTrust(); }
            catch (Exception e) { com.minion.core.diagnostics.DiagnosticLog.warn("trust",
                    "Hook 信任恢复失败（保持禁用）: " + e.getMessage()); }
        }
        loop.ccHookSystem().attachPluginHooks(manager.pluginHooks);   // §7.2/W6：已批准的插件 hook（信任复核在装载时做过）
        // §1.2 retry.profile（legacy 默认；cc 复刻参数）+ §1.3 模型降级链（默认空=完全保持现状）
        loop.retryPolicy = com.minion.core.agent.RetryPolicy.fromProfile(manager.config);
        loop.setModelFallback(manager.config.get("model.fallbackChain", ""),
                next -> switchFallbackModel(loop, ctx, parent, next));
        // §1.4 长度升档/续写上限 + §1.5 token 预算（默认值=V68 现状）
        loop.llmAutoContinue = manager.config.llmAutoContinueEnabled();
        loop.llmEscalatedMaxTokens = manager.config.llmEscalatedMaxTokens();
        loop.llmMaxContinueRecovery = manager.config.llmMaxContinueRecovery();
        loop.budgetEnabled = manager.config.budgetEnabled();
        loop.toolsParallelMetadataDriven = manager.config.toolsParallelMetadataDriven();
        loop.coordinatorMode = manager.config.agentCoordinatorMode();   // §8.2 协调器分工段（默认 false）
        loop.childConcurrency = manager.config.childConcurrency();   // J 批协调队列并行度（agent.childConcurrency，出厂 2）
        loop.childWorktreeSelfTest = manager.config.childWorktreeSelfTest();   // 代码子任务在自己的 worktree 里可编译 / 测试自测（默认开）
        // ===== 2026-12-03（2.4.20）=====
        // 侧路（压缩摘要 / 标题 / 召回）遇限流：与主请求同一套退避，在预算内等；预算用尽才放弃且不计入熔断
        com.minion.core.llm.SideQuery.configureRateLimitRetry(loop.retryPolicy, manager.config.sidequeryRateLimitBudgetMs());
        ContextManager cmReset = loop.contextManager();
        if (cmReset != null) cmReset.setAutoCompressResetAfterTurns(manager.config.autocompactResetAfterTurns());   // 熔断后连续 N 次成功自动复位
        loop.childMaxTokensPerRun = manager.config.childMaxTokensPerRun();   // 单个子任务的 token 上限（0 = 不限制）
        loop.admissionEnabled = manager.config.agentAdmissionEnabled();       // 按端点共用限流准入
        loop.childReadLockWaitMs = manager.config.childReadLockWaitMs();     // 子 Agent 只读工具等读锁的上限
        loop.childPermissionBubble = manager.config.childPermissionBubble(); // 子 Agent 的高危确认冒泡到主界面确认卡
        loop.childTranscriptSnapshotEvery = manager.config.childTranscriptSnapshotEvery();   // 子 Agent 转录快照节奏
        loop.runBudget = com.minion.core.agent.AgentRunBudget.of(
                manager.config.runBudgetMaxTokens(), manager.config.runBudgetMaxWallMillis(), manager.config.runBudgetMaxRequests(),
                manager.config.runBudgetMaxChildren(), manager.config.runBudgetMaxManualRetries());
        com.minion.core.agent.ChildTaskIsolation.setWorktreeTimeoutMs(manager.config.worktreeTimeoutMs());   // worktree add 超时
        com.minion.core.checkpoint.CheckpointStore.retain(manager.config.checkpointMaxEntries());             // 检查点条数上限
        loop.sessionMemoryCompactEnabled = manager.config.compactSessionMemoryEnabled();   // §5.7
        loop.toolSummaryEnabled = manager.config.toolSummaryEnabled();   // §5.8
        // §5.1/5.2/5.3 上下文体系（默认值=V68 现状；microcompact 默认关、公式制默认关、恢复默认开）
        loop.microcompactEnabled = manager.config.microcompactEnabled();
        loop.microcompactIdleMinutes = manager.config.microcompactIdleMinutes();
        loop.compactRestoreEnabled = manager.config.compactRestoreEnabled();
        ContextManager cmFormula = loop.contextManager();
        if (cmFormula != null) {
            cmFormula.setAutocompactFormula(manager.config.autocompactFormula());
            // §5.6 工具结果预算（默认 false；请求副本折叠旧超限结果，会话原文不动）
            cmFormula.setToolResultBudget(manager.config.toolResultsBudgetEnabled(), manager.config.toolResultsBudgetChars());
            // 2026-12-07 内网模型提速：发出去的历史不再被原地改写（context.preservePrefixCache，默认开）
            cmFormula.setPreservePrefixCache(manager.config.preservePrefixCache());
        }
        // tools 数组稳定：关掉按任务关键词裁剪重型工具 schema（tools.schemaRouter.enabled，默认关）
        loop.setSchemaRouterEnabled(manager.config.toolsSchemaRouterEnabled());
        // §6.1 MINION.md 自动发现（默认关；projectMd 原行为不变）+ 附录 D.2 replica 布局
        // （setReplicaLayout 在 SystemPromptBuilder 构造处接线，见 AgentLoop 构造调用）
        if (manager.config.instructionsEnabled())
            loop.setInstructionLoader(new com.minion.core.context.InstructionLoader(
                    Paths.get(loop.workspace().workDir()), manager.jarDir, true));
        // §1.1 成本统计/缓存检测开关 + 单价表注册（cost.price.<model>.{input,output,cacheRead,cacheWrite}）
        loop.costTrackingEnabled = manager.config.costTrackingEnabled();
        loop.cacheBreakDetectEnabled = manager.config.cacheBreakDetectEnabled();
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
            LlmClient client=manager.newLlm(mc);
            try {
                int safe=safeContextLimit(mc,child);
                TaskState.Child prior=parent.taskState.child(id);
                if(prior!=null&&mc.displayName.equals(prior.model)&&prior.maxContextTokens>=8192) safe=Math.min(safe,prior.maxContextTokens);
                ToolRegistry tools=manager.toolAssembler.newRegistry(ctx,child,isolated,
                        com.minion.core.team.TeamTools.RegistrationRole.NONE);
                tools.register(new com.minion.core.tools.TodoWriteTool(child.todos));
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

    void tickJobs(){
        for(SessionManager.WorkspaceCtx ctx:manager.ctxByName.values())for(SessionHandle h:new ArrayList<SessionHandle>(ctx.sessions)){
            if(h.deleted)continue;
            if(!manager.localJobs.containsKey(h)&&!Files.isRegularFile(Paths.get(ctx.workspace.workDir(),".minion","reliability",h.id,"jobs.json")))continue;
            try{com.minion.core.agent.LocalJobs.Job due=jobs(h).tick(System.currentTimeMillis(),h.running,false,com.minion.core.agent.ModelProbe.fingerprint(manager.modelForSession(h)));
                if(due!=null)sendScheduled(h,due);
            }catch(Exception e){reportJobError(h,e);}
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

    void finishScheduled(SessionHandle h,com.minion.core.agent.LocalJobs.Job job,boolean success){
        if(job==null||h.deleted)return;
        com.minion.core.agent.LocalJobs ledger=manager.localJobs.get(h);
        if(ledger!=null)try{ledger.finish(job.id,success);}catch(IOException e){reportJobError(h,e);}
    }

    void sendScheduled(final SessionHandle h,final com.minion.core.agent.LocalJobs.Job job){
        try {
            if(!manager.ensureLoaded(h)){finishScheduled(h,job,false);return;}
            manager.sessionDispatcher.send(h,scheduledPrompt(job),null,true,job);
        } catch(RuntimeException e){finishScheduled(h,job,false);reportJobError(h,e);}
    }

    void reportJobError(SessionHandle h,Exception e){
        String message=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
        if(h!=null&&!message.equals(manager.localJobErrors.put(h.id,message)))manager.notifyError("本地计划任务已暂停，请检查配置: "+message);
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
