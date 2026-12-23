package com.minion.gui.session;

import com.google.gson.Gson;
import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.AgentRuntime;
import com.minion.core.agent.AgentUi;
import com.minion.core.agent.TaskState;
import com.minion.core.agent.RetryProgress;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.agent.TitleGenerator;
import com.minion.core.agent.TraceRecorder;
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
 * 会话的建立 / 加载 / 落盘 / 回溯 / 导入导出（W17 从 SessionManager 拆出）：旧格式迁移、队列与快照持久化、
 * 回溯的列举与执行、分叉、导入导出、会话顺序保存与提升。
 *
 * <p>纯拆分：方法体原样搬过来，状态仍在 SessionManager 里，经 manager 读写；SessionManager 上留一行转调。
 */
final class SessionLoader {

    /** 回指原对象：这里的方法读写它的状态（纯拆分第一步，状态归属不动） */
    private final SessionManager manager;

    SessionLoader(SessionManager manager) { this.manager = manager; }

    /** W18：trace.enabled（默认开）时把结构化时间轴挂在界面回调旁边（<工作区>/.minion/traces/<会话>.jsonl）；关着或打不开就只剩界面回调 */
    private AgentUi traced(AgentUi controller, Workspace workspace, Session session) {
        return TraceRecorder.attach(controller, workspace, session, manager.config);
    }

    /** 创建会话（恢复会话传 title；新建传 null → titlePending） */
    public SessionHandle createSession(String title) {
        manager.navigationSerial.incrementAndGet();
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(manager.currentWorkspaceName);
        if (ctx == null) return null; // 终审修复：deleteWorkspace 有运行中会话时 ctx 先移除、currentWorkspaceName 后台回退（≤5s 窗口），防 FX 线程 NPE
        ModelConfig mc = manager.modelsForCollaborator().defaultModel();
        // 装配之前记下插件快照版本：装配期间别的线程上有插件生效的话，这个会话第一轮开始前补刷（审计 P1 #16）
        final long pluginVersionAtStart = manager.pluginSnapshot.get().version;
        Session s = Session.create(ctx.workspace.workDir(), mc.modelName);
        s.modelDisplayName = mc.displayName;
        s.runtimeModelConfig = mc.copy();
        s.title = title;
        LlmClient llm = manager.runtimeConfigurer.newSessionLlm(mc);
        SkillSet.Result sk = manager.toolAssembler.skillsOf(ctx.name);
        if (sk.warning != null) manager.notifyError(sk.warning);
        String mdAbs = manager.workspaceRegistry.projectMdOf(ctx.name);
        String projSkills = manager.workspaceRegistry.projectSkillsDirOf(ctx.name);
        ContextManager cm = new ContextManager(mc.maxContextTokens, mc.compressThreshold,
                mc.keepRecentMessages, llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.COMPACTION),
                TokenCounter.estimate(new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        manager.workspaceRegistry.tmpDirOf(s.id).toString(), manager.config.emptyOutputPlaceholder(), projSkills)
                        .build(sk.skills)));
        manager.runtimeConfigurer.configureSafeContext(cm, mc, s);
        SessionController controller = new SessionController();
        // W14：新对话从项目默认的对话权限起步，之后各记各的
        s.conversationPermission = ctx.defaultConversationPermission;
        ConfirmGate gate = ctx.gateFor(s.id);
        SessionManager.applyConversationPermission(gate, s.conversationPermission);
        AgentLoop loop = new AgentLoop(llm, manager.toolAssembler.newRegistry(ctx, s),
                new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        manager.workspaceRegistry.tmpDirOf(s.id).toString(), manager.config.emptyOutputPlaceholder(), projSkills)
                        .setReplicaLayout(manager.config.instructionsEnabled())
                        .setOutputStyleBody(manager.outputStyleBody())           // §10.5 输出样式风格段
                        .setClarifyPolicy(manager.config.intentClarifyPolicy())  // 三批 D1 澄清策略（默认 conservative）
                        .setToolUsageSection(manager.config.instructionsEnabled()),  // D.4 工具总则（replica）
                gate, traced(controller, ctx.workspace, s), cm, ctx.workspace, s);
        loop.emptyOutputPlaceholder = manager.config.emptyOutputPlaceholder(); // 工具空输出占位开关注入
        loop.configureQaLedger(manager.config.intentLedgerDedupe()); // 三批 D4 问题台账（默认去重）
        loop.configureIntentGuard(manager.config.intentGuardMode(), manager.config.intentGuardTimeoutMs()); // 路线图 T16 意图守卫（默认 OFF）
        loop.setAllSkills(sk.skills);   // 会话级快照：本会话独享、不可变
        manager.toolAssembler.applySkillEnhancements(loop, ctx); // §7.1：paths 条件激活拆分 + 内联 shell 三道检查通道 + fork/扩展开关
        loop.configureTaskBudget(manager.config.taskContinuationWindows(), 0 /* no cumulative token cap, including restored tasks */);
        loop.setSessionStore(ctx.store); // 落盘接线：每轮/退出兜底落盘生效
        loop.setMessageCheckpointTracking(manager.config.checkpointMessageLevel());
        loop.setGlobalMemoryRoot(manager.jarDir);
        manager.runtimeConfigurer.configureAgentRuntime(loop,ctx,s);
        // 跟的是这个会话自己所在的空间（与 loadSession 一致）。以前写成 () -> manager.currentWorkspaceName：那是“此刻的当前空间”，
        // 用户切到别的空间后再重载插件，这个会话的下一轮会被换成那个空间的项目技能（2026-12-09 审计 P1 #16）
        manager.runtimeConfigurer.followPluginSnapshot(() -> ctx.name, loop, pluginVersionAtStart); // 插件启用 / 停用 / 重载：本会话下一轮起生效（W8）
        SessionHandle h = new SessionHandle(s.id, ctx.name, s, loop, controller,
                title, title == null, llm);
        h.holdSessionLock(ctx.store.acquireSessionLock(h.id));
        bindParentResume(h);
        controller.setExternalWaitListener(job->{h.externalJob=job;for(SessionManager.Listener listener:manager.listenersForCollaborator())listener.onExternalWaitChanged(h,job);});
        controller.setAskStateListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String question) {
                h.askQuestion = question;
                h.askPending = question != null;
                manager.notifyAskChanged(h, question != null);
            }
        });
        // 压缩状态接线：AgentLoop.onCompressingChanged → 控制器 → Listener（Task 4 MainWindow 显示指示器）
        controller.setCompressingStateListener(new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean compressing) {
                manager.notifyCompressingChanged(h, compressing);
            }
        });
        // 瞬时错误重试进度转发（AgentLoop 长重试回调 → 指示器）
        controller.setRetryStateListener(new java.util.function.Consumer<RetryProgress>() {
            @Override public void accept(RetryProgress p) {
                manager.notifyRetryProgress(h, p);
            }
        });
        // 上下文统计转发（AgentLoop 关键节点推送 → 环形进度圈）
        controller.setContextStatsListener(new java.util.function.Consumer<SessionController.ContextStat>() {
            @Override public void accept(SessionController.ContextStat s) {
                manager.notifyContextStats(h, s.used, s.max);
            }
        });
        controller.setArtifactListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String path) { manager.notifyArtifactCreated(h, path); }
        });
        controller.setSteeringReceiptListener(receipt->manager.notifySteeringReceiptChanged(h,receipt));
        controller.setIntentGuardListener(notice->manager.notifyIntentGuardSuggested(h,notice));
        // WP20 §9.4：任务清单事件 → 界面监听（任务条 / 任务面板据此立即刷新，不等 1 秒轮询）
        controller.setTaskBoardListener(event->manager.notifyTaskBoardChanged(h,event));
        // 界面遥测转发（回合活动/内核相位 → 输入框上方状态条；纯展示，不参与任何判定）
        controller.setActivityListener(activity->manager.notifyActivity(h,activity));
        controller.setPhaseListener(phase->manager.notifyPhase(h,phase));
        controller.setOutputDeltaListener(delta->manager.notifyOutputDelta(h,delta));
        ctx.sessions.add(h);
        synchronized(ctx.order){if (!ctx.order.isEmpty()) {
            ctx.order.add(0, h.id);
            saveSessionOrder(ctx);
        }}
        manager.toolAssembler.registerConnectedMcpTools(h); // 兜底：连接已完成场景（listener 遍历不到新建会话时）
        // 启动时插件就有没批准的 Hook / MCP：那时还没有会话，错误通知发不出去。在这里提示一次怎么批准
        if (manager.approvalNoticePending && !manager.pluginsAwaitingApproval.isEmpty()) {
            manager.approvalNoticePending = false;
            h.controller.onSystem("插件 " + String.join("、", manager.pluginsAwaitingApproval)
                    + " 声明了 Hook / MCP 等可执行能力，批准之前不会执行或连接。"
                    + "要启用：/plugin approve <插件名>（先列出它要执行什么再确认）；/plugin list 查看明细");
        }
        // 技能目录里带的脚本工具（W7）：没批准的不注册，在这里说明怎么批准
        String pendingSkillTools = manager.toolAssembler.registerSkillScriptTools(h);
        if (pendingSkillTools != null) h.controller.onSystem(pendingSkillTools);
        try {
            ctx.store.save(s); // 立即落盘（含空会话）
        } catch (Exception e) {
            manager.notifyError("会话落盘失败: " + e.getMessage());
        }
        return h;
    }

    /** WP13：子 Agent 返回时主 Agent 空闲 → 经 SessionDispatcher 在本会话的串行队列上续接没做完的任务
     *  （agent.resumeOnChildReturn，默认关；新建和装载会话都绑，核对与串行提交都在 SessionDispatcher 那边） */
    void bindParentResume(final SessionHandle h) {
        h.loop.setParentResumeRequester(new AgentLoop.ParentResumeRequester() {
            @Override public boolean requestParentResume(String sessionId, long generation) {
                return manager.sessionDispatcher.requestParentResume(h, sessionId, generation);
            }
            // P2-5：immediate 模式下主 Agent 空闲时的通知排空，同样排在本会话的串行队列上
            @Override public boolean requestNoticeDrain(String sessionId) {
                return manager.sessionDispatcher.requestNoticeDrain(h, sessionId);
            }
        });
        h.loop.setHostFactsProvider(childId -> manager.hostFacts(h.loop));
    }

    void loadSession(SessionManager.WorkspaceCtx ctx, final SessionHandle h) throws IOException {
        // 与 createSession 一样：装配之前记下插件快照版本，装配期间有插件生效的话第一轮开始前补刷
        final long pluginVersionAtStart = manager.pluginSnapshot.get().version;
        SkillSet.Result sk = manager.toolAssembler.skillsOf(ctx.name);
        String mdAbs = manager.workspaceRegistry.projectMdOf(ctx.name);
        String projSkills = manager.workspaceRegistry.projectSkillsDirOf(ctx.name);
        h.holdSessionLock(ctx.store.acquireSessionLock(h.id)); // 先拿锁再读盘：清理方探测到有人在用就不会删
        Session s = ctx.store.load(h.id);
        ModelConfig mc = manager.modelForSession(s);
        boolean missingModel = s.modelDisplayName != null && manager.modelsForCollaborator().get(s.modelDisplayName) == null;
        String previousModel = s.modelDisplayName;
        boolean restored150k = migrateLegacy150kSession(s, mc);
        s.modelDisplayName = mc.displayName;
        s.modelName = mc.modelName;
        s.runtimeModelConfig = mc.copy();
        s.subAgentModelName = null; // Migrate old per-child overrides to the parent-only rule.
        LlmClient llm = manager.runtimeConfigurer.newSessionLlm(mc);
        ContextManager cm = new ContextManager(mc.maxContextTokens, mc.compressThreshold,
                mc.keepRecentMessages, llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.COMPACTION),
                TokenCounter.estimate(new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        manager.workspaceRegistry.tmpDirOf(h.id).toString(), manager.config.emptyOutputPlaceholder(), projSkills)
                        .build(sk.skills)));
        manager.runtimeConfigurer.configureSafeContext(cm, mc, s);
        SessionController controller = h.controller;
        s.recoverSteeringReceipts(); // Reconcile journal orphans before rendering, not after a duplicate input row exists.
        controller.replayHistory(s.messages,s.steeringSnapshot()); // 历史及本地送达状态一起恢复
        controller.replayArtifacts(s.artifactsSnapshot());
        h.lastArtifactPath=com.minion.gui.artifact.ArtifactSelection.preferred(s);
        if (missingModel) controller.onWarning("原会话模型「" + previousModel
                + "」已不存在，已回退到「" + mc.displayName + "」，可在输入框重新选择。");
        if (restored150k) controller.onWarning("已清除旧版会话学习到的低安全窗口，并将误填的 150K 手动安全上限改为自动；本会话按模型设置的自动压缩点重新判断（留空 = 默认 150K）。若服务端明确报上下文超限，仍会自动收紧。");
        // 同一项目的会话共用一个工作区：装载会把“当前目录”切成本会话的。有别的会话正在跑时，装完要把共用的工作区
        // 放回原样——不能从正在跑的会话脚下把目录（或它切入的 worktree）抽走
        final com.minion.core.tools.Workspace shared = ctx.workspace;
        final Path cwdBeforeLoad = shared.cwd(), worktreeBeforeLoad = shared.worktreeRoot();
        // W14：这个对话自己的确认门。先装上它记住的对话权限（旧快照没记就取项目默认值），再建工具和循环
        ConfirmGate gate = ctx.gateFor(s.id);
        SessionManager.applyConversationPermission(gate, SessionManager.isConversationPermission(s.conversationPermission)
                ? s.conversationPermission : ctx.defaultConversationPermission);
        AgentLoop loop = new AgentLoop(llm, manager.toolAssembler.newRegistry(ctx, s),
                new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        manager.workspaceRegistry.tmpDirOf(h.id).toString(), manager.config.emptyOutputPlaceholder(), projSkills)
                        .setReplicaLayout(manager.config.instructionsEnabled())   // D.2 四段（replica-offline）
                        .setOutputStyleBody(manager.outputStyleBody())           // §10.5 输出样式风格段
                        .setClarifyPolicy(manager.config.intentClarifyPolicy())  // 三批 D1 澄清策略（默认 conservative）
                        .setToolUsageSection(manager.config.instructionsEnabled()),  // D.4 工具总则（replica）
                gate, traced(controller, ctx.workspace, s), cm, ctx.workspace, s);
        loop.emptyOutputPlaceholder = manager.config.emptyOutputPlaceholder(); // 工具空输出占位开关注入
        loop.configureQaLedger(manager.config.intentLedgerDedupe()); // 三批 D4 问题台账（默认去重）
        loop.configureIntentGuard(manager.config.intentGuardMode(), manager.config.intentGuardTimeoutMs()); // 路线图 T16 意图守卫（默认 OFF）
        loop.configureTaskBudget(manager.config.taskContinuationWindows(), 0 /* no cumulative token cap, including restored tasks */);
        loop.setAllSkills(sk.skills); // 会话级快照：本会话独享、不可变
        manager.toolAssembler.applySkillEnhancements(loop, ctx); // §7.1：paths 条件激活拆分 + 内联 shell 三道检查通道 + fork/扩展开关
        loop.setSessionStore(ctx.store); // 落盘接线：恢复后随每轮/退出兜底落盘
        loop.setMessageCheckpointTracking(manager.config.checkpointMessageLevel());
        loop.setGlobalMemoryRoot(manager.jarDir); // 只读显式核验的跨项目个人偏好，不检索其他工作区对话
        manager.runtimeConfigurer.configureAgentRuntime(loop,ctx,s);
        manager.runtimeConfigurer.followPluginSnapshot(() -> h.workspaceName, loop, pluginVersionAtStart); // 插件启用 / 停用 / 重载：本会话下一轮起生效（W8）
        loop.restoreSession(s); // 原地装载 + 半轮残留清洗 + cwd 恢复
        if (SessionManager.anyRunning(ctx)) SessionManager.putBackWorkingDirectory(shared, cwdBeforeLoad, worktreeBeforeLoad);
        h.session = s; h.llm = llm; h.loop = loop;
        bindParentResume(h);
        controller.setExternalWaitListener(job->{h.externalJob=job;for(SessionManager.Listener listener:manager.listenersForCollaborator())listener.onExternalWaitChanged(h,job);});
        controller.setAskStateListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String question) {
                h.askQuestion = question;
                h.askPending = question != null;
                manager.notifyAskChanged(h, question != null);
            }
        });
        // 恢复会话也接线压缩状态转发（压缩回调随 AgentLoop 驱动，与新建会话一致）
        controller.setCompressingStateListener(new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean compressing) {
                manager.notifyCompressingChanged(h, compressing);
            }
        });
        // 瞬时错误重试进度转发（AgentLoop 长重试回调 → 指示器）
        controller.setRetryStateListener(new java.util.function.Consumer<RetryProgress>() {
            @Override public void accept(RetryProgress p) {
                manager.notifyRetryProgress(h, p);
            }
        });
        // 上下文统计转发（AgentLoop 关键节点推送 → 环形进度圈）
        controller.setContextStatsListener(new java.util.function.Consumer<SessionController.ContextStat>() {
            @Override public void accept(SessionController.ContextStat s) {
                manager.notifyContextStats(h, s.used, s.max);
            }
        });
        controller.setArtifactListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String path) { manager.notifyArtifactCreated(h, path); }
        });
        controller.setSteeringReceiptListener(receipt->manager.notifySteeringReceiptChanged(h,receipt));
        controller.setIntentGuardListener(notice->manager.notifyIntentGuardSuggested(h,notice));
        // WP20 §9.4：任务清单事件 → 界面监听（任务条 / 任务面板据此立即刷新，不等 1 秒轮询）
        controller.setTaskBoardListener(event->manager.notifyTaskBoardChanged(h,event));
        // 界面遥测转发（回合活动/内核相位 → 输入框上方状态条；纯展示，不参与任何判定）
        controller.setActivityListener(activity->manager.notifyActivity(h,activity));
        controller.setPhaseListener(phase->manager.notifyPhase(h,phase));
        controller.setOutputDeltaListener(delta->manager.notifyOutputDelta(h,delta));

        manager.toolAssembler.registerConnectedMcpTools(h); // 兜底：恢复会话也带 MCP 工具（连接已完成场景）
        manager.toolAssembler.registerSkillScriptTools(h); // 技能目录里已批准的脚本工具（W7）
        if (restored150k) persistSnapshot(h);
    }

    /** 只在打开/操作该会话时加载；失败时不允许把列表占位数据覆盖到原快照。 */
    public boolean ensureLoaded(final SessionHandle h) {return ensureLoaded(h,true);}

    boolean ensureLoaded(final SessionHandle h,boolean reportError) {
        if (h == null || h.deleted) return false;
        synchronized (h) {
            if (h.isLoaded()) return true;
            SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
            if (ctx == null) return false;
            long started = System.nanoTime();
            try {
                loadSession(ctx, h);
                if(h.deleted){SessionManager.shutdownSessionTools(h);SessionManager.retireTrace(h);if(h.loop!=null)h.loop.shutdown();h.closeAll();return false;}
                DiagnosticLog.info("session-load", "id=" + h.id + " ms=" + (System.nanoTime() - started) / 1000000);
                return true;
            } catch (Exception e) { if(reportError)manager.notifyError("加载会话失败: " + e.getMessage()); return false; }
        }
    }

    /** V39 could pin 1M models to ~60K after a single timeout/empty response.
     *  Migrate once on restart; an actual HTTP context overflow can still learn a smaller limit again. */
    static boolean migrateLegacy150kSession(Session s, ModelConfig mc) {
        if (s.context150kMigrationVersion >= 1) return false;
        s.context150kMigrationVersion = 1;
        String id = (mc.modelName == null ? "" : mc.modelName).toLowerCase(java.util.Locale.ROOT)
                .replace('_', '-').replace(' ', '-');
        if (mc.maxContextTokens < 200000 || (mc.stableContextTokens != 0 && mc.stableContextTokens != 150000)
                || !(id.contains("deepseek") || id.contains("qwen3.8-flash")))
            return false;
        boolean changed = s.observedContextLimit > 0 || s.preferredContextLimit == 150000;
        // 150K entered in the old "safe window" box meant only 120K at the default 80% ratio.
        if (s.preferredContextLimit == 150000) s.preferredContextLimit = 0;
        if (s.observedContextLimit > 0) s.observedContextLimit = 0;
        return changed;
    }

    void persist(SessionHandle h) {
        persist(h, false);
    }

    void persist(SessionHandle h, boolean snapshot) {
        if (!h.isLoaded() || h.deleted) return; // 列表占位对象绝不写回覆盖正文。
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
        if (ctx == null) return;
        try {
            if (snapshot) ctx.store.save(h.session);
            else ctx.store.saveState(h.session);
        } catch (Exception e) {
            manager.notifyError("会话落盘失败: " + e.getMessage());
        }
    }

    public void persistQueue(SessionHandle h) {
        if (!ensureLoaded(h)) return;
        SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(h.workspaceName);
        if(ctx!=null && !h.deleted) {
            try { ctx.store.saveQueue(h.session); }
            catch(Exception e) { manager.notifyError("任务队列保存失败: " + e.getMessage()); }
        }
        for(SessionManager.Listener l:manager.listenersForCollaborator()) l.onSessionQueueChanged(h);
    }

    /** Direct transcript replacements (fork/import) must also record missing message events. */
    void persistSnapshot(SessionHandle h) {
        persist(h, true);
    }

    /** /rewind：统一预检、代码恢复、持久对话替换；任何代码冲突都不会截断对话。 */
    String rewindExecute(Session s, String eventId, String mode) { return rewindExecute(s, eventId, mode, false); }

    /** @param dispatched 调用方已经拿着这个会话的派发权（回退选择器）：此时 running 是它自己置上的，不据此拒绝 */
    String rewindExecute(Session s, String eventId, String mode, boolean dispatched) {
        if (!java.util.Arrays.asList("conversation", "summarize", "code", "both").contains(mode))
            return "mode 只支持 conversation/summarize/code/both";
        SessionHandle h = handleOf(s);
        if (!dispatched && h != null && h.running) return "会话正在运行，暂停后再回退；未做任何改动";
        try {
            SessionManager.WorkspaceCtx ctx = h == null ? null : manager.ctxByName.get(h.workspaceName);
            com.minion.core.checkpoint.MessageRewindService svc =
                    new com.minion.core.checkpoint.MessageRewindService(Paths.get(s.workDir), s.id);
            com.minion.core.checkpoint.MessageRewindService.Result r =
                    svc.rewind(s, eventId, mode, ctx == null ? null : ctx.store);
            if (r.ok && h != null) {
                h.controller.replayHistory(s.messages);
                if (h.loop != null) h.loop.historyRewound();   // 本地历史被整体改写：固定召回与旧的 token 观测值作废
                persist(h);
            }
            StringBuilder sb = new StringBuilder("回退" + (r.ok ? "完成" : "未完成") + "（mode=" + mode + "）\n");
            if (r.ok && ("code".equals(mode) || "both".equals(mode)))
                sb.append("  文件：恢复 ").append(r.filesRestored).append("，删除 ").append(r.filesDeleted)
                        .append("，无需变化 ").append(r.filesUnchanged).append('\n');
            for (com.minion.core.checkpoint.MessageRewindService.Conflict conflict : r.conflicts)
                sb.append("  冲突 ").append(conflict.path).append("：").append(conflict.reason)
                        .append("（检查点 ").append(conflict.checkpointId).append("）\n");
            for (String n : r.notes) sb.append("  ").append(n).append('\n');
            return sb.toString();
        } catch (Exception e) {
            StringBuilder err = new StringBuilder("回退失败，代码与对话可能未改动；若提示含备份ID请据此人工核对: ").append(e.getMessage());
            for (Throwable sup : e.getSuppressed()) err.append("\n  补充: ").append(sup.getMessage());
            return err.toString();
        }
    }

    /** §9.3 Rewind 选择器公共入口：按 eventId+mode 回退（rewind 前自动建恢复点） */
    public String rewindExecuteFor(Session s, String eventId, String mode) {
        return rewindExecute(s, eventId, mode);
    }

    /** /rewind 消息清单（§9.3）：最近 10 条带 eventId 的用户消息 */
    String rewindList(Session s) {
        StringBuilder sb = new StringBuilder("可回退的用户消息（/rewind <eventId> <code|conversation|both|summarize>）:\n");
        int shown = 0;
        for (int i = s.messages.size() - 1; i >= 0 && shown < 10; i--) {
            Message m = s.messages.get(i);
            if (m.eventId == null || !m.isUserInstruction()) continue;
            String preview = m.content == null ? "" : m.content.replace('\n', ' ');
            if (preview.length() > 40) preview = preview.substring(0, 40) + "…";
            sb.append("  ").append(m.eventId).append("  ").append(preview).append('\n');
            shown++;
        }
        if (shown == 0) sb.append("  （无带 eventId 的用户消息）");
        sb.append("\nmode：code=仅代码回到该消息执行前；conversation=仅对话保留到该消息；both=两者同时回退；")
                .append("summarize=截断对话（当前不生成模型摘要）\n")
                .append("代码范围限带检查点的文件工具/子Agent合并；Shell和外部写入不保证可恢复。");
        return sb.toString();
    }

    /** §13.3 /stats：本地使用统计（会话数/消息数/token 累计，数据源当前空间已装载会话 +
     * UsageTracker），快照持久化 {jarDir}/.minion/stats.json（覆盖写，含生成时间）。
     */
    /** §9.3 Rewind 选择器公共入口（双击 Esc 打开）：列可回退点 */
    public String rewindListFor(Session s) { return rewindList(s); }

    SessionHandle handleOf(Session s) {
        for (SessionManager.WorkspaceCtx ctx : manager.ctxByName.values())
            for (SessionHandle h : ctx.sessions)
                if (h.session == s) return h;
        return null;
    }

    String forkSession(SessionHandle source) {
        SessionHandle fork=createSession((source.title==null?"会话":source.title)+"（副本）");if(fork==null)return "创建副本失败";
        Message[] copied=new Gson().fromJson(new Gson().toJson(source.session.messages),Message[].class);
        fork.session.messages.clear();if(copied!=null)fork.session.messages.addAll(java.util.Arrays.asList(copied));
        fork.titlePending=false;fork.session.title=fork.title;fork.controller.replayHistory(fork.session.messages);persistSnapshot(fork);manager.notifyTitleChanged(fork);
        return "已创建会话副本: "+fork.id;
    }

    String exportSession(SessionHandle h,String raw) {
        try { Path target=raw.trim().isEmpty()?Paths.get(h.session.workDir).resolve(".minion/session-exports").resolve(h.id+".md"):Paths.get(h.session.workDir).resolve(raw).normalize().toAbsolutePath();if(!PathsGuard.inside(h.session.workDir,target))return "导出路径必须位于工作区";if(target.getParent()!=null)Files.createDirectories(target.getParent());StringBuilder md=new StringBuilder("# ").append(h.title==null?h.id:h.title).append("\n\n");for(Message m:h.session.messages){md.append("## ").append(m.role).append("\n\n");if(m.content!=null)md.append(m.content).append("\n\n");if(m.reasoningContent!=null&&!m.reasoningContent.isEmpty())md.append("<details><summary>思考</summary>\n\n").append(m.reasoningContent).append("\n\n</details>\n\n");}Files.write(target,md.toString().getBytes(StandardCharsets.UTF_8));return "会话已导出: "+target;}catch(Exception e){return "导出失败: "+e.getMessage();}
    }

    String importSession(String raw) {
        try {if(raw.trim().isEmpty())return "用法: /session import <工作区内 Markdown 路径>";SessionManager.WorkspaceCtx ctx=manager.ctxByName.get(manager.currentWorkspaceName);Path root=Paths.get(ctx.workspace.workDir()).toAbsolutePath().normalize(),source=root.resolve(raw).normalize().toAbsolutePath();if(!PathsGuard.inside(ctx.workspace.workDir(),source)||!Files.isRegularFile(source))return "导入文件不存在或越出工作区";if(Files.size(source)>2*1024*1024)return "导入文件超过 2MB，请先精简或分段";String body=new String(Files.readAllBytes(source),StandardCharsets.UTF_8);SessionHandle imported=createSession("导入-"+source.getFileName());imported.titlePending=false;imported.session.messages.add(Message.user("以下是导入的历史记录，请作为上下文参考：\n\n"+body));imported.controller.replayHistory(imported.session.messages);persistSnapshot(imported);manager.notifyTitleChanged(imported);return "已导入为新会话: "+imported.id;}catch(Exception e){return "导入失败: "+e.getMessage();}
    }

    void saveSessionOrder(SessionManager.WorkspaceCtx ctx) {
        synchronized(ctx.order){
        try { ctx.store.saveOrder(new ArrayList<String>(ctx.order)); }
        catch (IOException e) { manager.notifyError("保存会话顺序失败: " + e.getMessage()); }
        }
    }

    /** 运行时将会话移到所属项目的组首；手动置顶始终优先于普通会话。 */
    void promoteSession(SessionHandle h) {
        SessionManager.WorkspaceCtx ctx = manager.ctxByName.get(h.workspaceName);
        if (ctx == null || h.deleted || !ctx.sessions.contains(h)) return;
        synchronized(ctx.order){ctx.order.remove(h.id);ctx.order.add(0,h.id);saveSessionOrder(ctx);}
        // The first send assigns the local title on the session worker. Do not emit
        // a title-changed event before that assignment; observers would see a
        // pending title and could mistake reordering for successful title creation.
        if (!h.titlePending) manager.notifyTitleChanged(h);
    }

    SessionHandle sessionById(String sessionId){
        if(sessionId==null)return null;
        for(SessionManager.WorkspaceCtx ctx:manager.ctxByName.values())
            for(SessionHandle h:ctx.sessions)if(sessionId.equals(h.id))return h;
        return null;
    }

}
