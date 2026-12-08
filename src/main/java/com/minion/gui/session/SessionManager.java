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
 * 会话外壳：每会话一个 AgentLoop + 独占工作线程（真并行）；
 * 每工作空间一套上下文（Workspace/SessionStore/ConfirmGate 空间级共享，
 * ToolRegistry 每会话独立——AgentLoop 构造按名注册 TaskTool 绑定本会话 loop）；
 * 切换不打断后台运行，EventList 事件缓冲由 UI 重放。
 */
public class SessionManager {

    public interface Listener {
        void onSessionTitleChanged(SessionHandle h);
        void onSessionRunningChanged(SessionHandle h, boolean running);
        void onSessionActivated(SessionHandle h);
        /** 已激活会话再次被点击，清除“完成未查看”状态；无需重绑消息视图。 */
        default void onSessionViewed(SessionHandle h) { }
        void onWorkspaceChanged();
        void onError(String message);
        /** AskUserQuestion 挂起状态变化（asking=true 且 question 非空=开始挂起；asking=false=复位） */
        default void onSessionAskChanged(SessionHandle h, boolean asking, String question) { }
        /** 上下文压缩状态变化（true=压缩中；仅当前激活会话时 GUI 显示） */
        default void onExternalWaitChanged(SessionHandle h, String jobId) { }
        default void onCompressingChanged(SessionHandle h, boolean compressing) { }
        /** 429 长重试进度（attempt ≥ 1 进入/更新；0 退出；仅当前激活会话时 GUI 显示） */
        default void onRetryProgress(SessionHandle h, RetryProgress p) { }
        /** 回合活动变化（thinking/output/tool:<工具名>/idle/children:<n>；仅当前激活会话时显示） */
        default void onSessionActivity(SessionHandle h, String activity) { }
        /** 内核相位（verifying=完成度门禁核验，children=等待后台子Agent返回；null=结束） */
        default void onSessionPhase(SessionHandle h, String phase) { }
        /** 模型输出了一段正文（模型回调线程，可能很密；界面用它估算吐字速率） */
        default void onSessionOutputDelta(SessionHandle h, String delta) { }
        /** 上下文统计变化（used/max 估算 token；GUI 环形进度圈，仅当前激活会话显示） */
        default void onContextStatsChanged(SessionHandle h, int used, int max) { }
        /** 会话生成了报告等工作区文件。 */
        default void onArtifactCreated(SessionHandle h, String path) { }
        default void onSteeringReceiptChanged(SessionHandle h, com.minion.core.agent.SteeringReceipt receipt) { }
        /** 路线图 T16：意图守卫认为新任务有歧义或跨多文件/多阶段（仅 HINT/GATE 档位）；界面只给非阻塞建议 */
        default void onIntentGuardSuggested(SessionHandle h, com.minion.core.agent.IntentGuardNotice notice) { }
        /** 路线图 T17：已固定的文件或可折叠的工具输出变了（固定 / 取消固定 / 折叠之后） */
        default void onContextItemsChanged(SessionHandle h) { }
        /** 路线图 T22：IDE 桥接连上 / 断开（桥接线程上回调），以及 IDE 推送来的当前选区 */
        default void onIdeConnectionChanged(boolean connected, String ideName) { }
        default void onIdeSelectionChanged(com.minion.core.bridge.IdeBridge.Selection selection) { }
        /** 会话被删除（deleteSession / deleteWorkspace 均通知，含非当前空间）：UI 清理页签与缓存 */
        default void onSessionDeleted(SessionHandle h) { }
        default void onSessionQueueChanged(SessionHandle h) { }
        /** W14：用户点了「任务结束」的气泡通知——对话已经打开（focusFromNotification 里），界面把主窗口提到前面 */
        default void onNotificationClicked(SessionHandle h) { }
    }

    /** W14：用户点了气泡通知。打开对应的对话（在别的项目里也行，加载完再切过去），再通知界面把窗口提到前面。
     *  通知通道在 JavaFX 线程上调用它 */
    public void focusFromNotification(final SessionHandle h) {
        if (h == null || h.deleted) return;
        openSessionAcrossProjects(h, null);
        for (Listener l : listeners) l.onNotificationClicked(h);
    }

    /** 删除工作空间时等待会话退出的总超时（秒）：AgentLoop 中断后走退出落盘路径，正常远快于此 */
    private static final long DELETE_TERMINATE_TIMEOUT_SECONDS = 5;

    private final ConfirmUi confirmUi;
    private final Config config;
    private final Path jarDir;
    private final WorkspaceManager workspaces;
    private final ModelManager models;
    private final SkillSet skillSet; // 内置列表 + 项目实扫合并；建会话时取一次不可变快照
    private final ToolPluginManager plugins; // 可为 null（测试）；可插拔工具的启用判定与配置来源
    private final McpManager mcp; // 可为 null（测试）；MCP 服务器管理：惰性连接 + 工具补注册
    private final CommandDispatcher dispatcher; // 斜杠命令本地分发（GUI 输入路径）
    private final SecretStore secretStore;
    /** §13.1 FeatureFlags：全部行为开关统一读取（/config 视图 + 会话内存覆盖） */
    private final com.minion.core.config.FeatureFlags featureFlags;
    /** §10.9 每工作空间信任闸门缓存（workspace realpath → ProjectTrustStore+ConfirmUi 弹窗） */
    private final java.util.Map<String, com.minion.core.security.TrustGate> trustGates =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.security.TrustGate>();
    /** §12.3 每工作空间本地 IDE 桥接实例（workspace realpath → IdeBridge） */
    private final java.util.Map<String, com.minion.core.bridge.IdeBridge> ideBridges =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.bridge.IdeBridge>();
    /** §10.7 会话 → 后台进程唯一真源（newRegistry 登记；/tasks 与任务面板经此取注册表） */
    private final java.util.Map<String, com.minion.core.tools.dev.ProcessTool> processBySession =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.tools.dev.ProcessTool>();
    private final java.util.Map<SessionHandle,com.minion.core.agent.LocalJobs> localJobs=new java.util.concurrent.ConcurrentHashMap<SessionHandle,com.minion.core.agent.LocalJobs>();
    private final java.util.Map<String,com.minion.core.agent.LocalJobs> ledgersBySession=new java.util.concurrent.ConcurrentHashMap<String,com.minion.core.agent.LocalJobs>();
    private final java.util.Map<String,String> localJobErrors=new java.util.concurrent.ConcurrentHashMap<String,String>();
    private final java.util.concurrent.ScheduledExecutorService jobClock=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"minion-local-jobs");t.setDaemon(true);return t;});
    /** 会话线程/MCP 连接线程/jobClock 线程都会触发 notify*；写少读多，用 COW 防遍历-注册竞态 */
    private final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<Listener>();

    /** 工作空间名 → 上下文。除 FX 线程外，MCP 连接线程（registerMcpToolsToAllSessions）、
     *  jobClock 线程（tickJobs）与导航加载线程也会读——用并发容器，遍历不再依赖「仅 FX 线程」假设 */
    private final Map<String, WorkspaceCtx> ctxByName = new java.util.concurrent.ConcurrentHashMap<String, WorkspaceCtx>();
    /** One local Team mailbox runner per workspace. */
    private final Map<String, com.minion.core.team.TeammateRunner> teamRunners =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.team.TeammateRunner>();
    /** 技能快照按空间缓存。仅 FX 线程访问：读于 createSession / currentSkills（及构造期
     *  restoreSessions），失效于 updateWorkspace / renameWorkspace / deleteWorkspace 的同步段
     *  （finishDeleteWorkspace 的后台 daemon 段不触碰）——与 ctxByName 同一线程模型 */
    private final Map<String, SkillSet.Result> skillCache = new java.util.concurrent.ConcurrentHashMap<String, SkillSet.Result>();
    private String currentWorkspaceName;
    private SessionHandle currentSession;

    /** 每工作空间上下文（空间级共享对象；工具注册与工作线程下沉到每会话）。
     *  name/store 可变：工作空间重命名时同步（store 目录已迁移，须重建指向新目录，防旧路径复活）。 */
    private static class WorkspaceCtx {
        String name;
        final Workspace workspace;
        SessionStore store;
        final ConfirmGate confirmGate;
        /** §13.1 settings.json 分层链（buildCtx 装配；活动空间时附加到共享 Config） */
        com.minion.core.config.SettingsChain settingsChain;
        final String skillsDir;
        /** FX 线程增删，MCP/jobClock/导航线程遍历——CopyOnWriteArrayList 防并发修改 */
        final List<SessionHandle> sessions = new java.util.concurrent.CopyOnWriteArrayList<SessionHandle>();
        final List<String> order = new ArrayList<String>();
        /** W14：每个对话自己的确认门（项目门的会话视图），按会话号取；会话模式、临时规则互不影响。
         *  对话权限的初值在 createSession / loadSession 里装进这扇门（那时才知道这个对话自己记住了什么） */
        private final java.util.concurrent.ConcurrentMap<String, ConfirmGate> sessionGates =
                new java.util.concurrent.ConcurrentHashMap<String, ConfirmGate>();
        /** 新对话的初始对话权限（workspace.json 里的项目级选择）；每个对话之后可以各改各的 */
        String defaultConversationPermission = "default";

        WorkspaceCtx(String name, Workspace workspace, SessionStore store,
                     ConfirmGate confirmGate, String skillsDir) {
            this.name = name;
            this.workspace = workspace;
            this.store = store;
            this.confirmGate = confirmGate;
            this.skillsDir = skillsDir;
        }

        ConfirmGate gateFor(String sessionId) {
            ConfirmGate gate = sessionGates.get(sessionId);
            if (gate != null) return gate;
            ConfirmGate fresh = confirmGate.forSession(sessionId);
            ConfirmGate raced = sessionGates.putIfAbsent(sessionId, fresh);
            return raced != null ? raced : fresh;
        }

        void forgetGate(String sessionId) { sessionGates.remove(sessionId); }
    }

    static boolean isConversationPermission(String value) {
        return value != null && java.util.Arrays.asList("default", "auto", "full")
                .contains(value.trim().toLowerCase(java.util.Locale.ROOT));
    }

    public SessionManager(ConfirmUi confirmUi, Config config, Path jarDir,
                          WorkspaceManager workspaces, ModelManager models,
                          List<Skill> allSkills, ToolPluginManager plugins,
                          McpManager mcp) {
        this.confirmUi = confirmUi;
        this.config = config;
        this.jarDir = jarDir;
        this.workspaces = workspaces;
        this.models = models;
        long startupStarted = System.nanoTime();
        this.skillSet = new SkillSet(allSkills == null ? new ArrayList<Skill>() : allSkills);
        this.plugins = plugins;
        this.mcp = mcp;
        DiagnosticLog.initialize(jarDir);
        DiagnosticLog.info("startup", "SessionManager 初始化，jarDir=" + jarDir);
        // §4.6 SecretStore v2（secret.store.v2 默认 true）：随机主密钥 + DPAPI/GCM；false 应急回退旧实现。
        // 与 Main 里 tools.json / mcp.json 凭据收口用的是同一个实例（2026-12-07 W4）
        this.secretStore = SecretStore.shared(jarDir, config.secretStoreV2());
        this.featureFlags = new com.minion.core.config.FeatureFlags(config);
        // 模型客户端在各处新建（主会话 / 子 Agent / 团队成员），出厂值在这里按配置统一设置；无界面模式在 HeadlessRunner 同样设置
        com.minion.core.llm.DeepSeekClient.setQwenParallelToolCallsDefault(config.qwenParallelToolCalls());
        this.dispatcher = new CommandDispatcher().featureFlags(() -> featureFlags)
                .stats(this::statsText)
                .doctor(this::doctorText)
                .plugin(this::pluginCommand)
                .ide(this::ideCommand)
                .taskRegistry(h -> backgroundRegistryOf(h.id))
                .styleCatalog(h -> outputStyleCatalog())
                .styleSetter((h, name) -> config.set("output.style", name))
                .themeSetter(id -> config.set("ui.theme", id))
                .mcpPrompt(this::dispatchMcpPrompt)
                // §7.2 插件命令（W6）：清单每次分发时取（重载后立即生效），展开后的正文走同一条 send 路径
                .pluginCommands(this::pluginCommandsSnapshot)
                .pluginPromptSender((h, text) -> send(h, text))
                .mcpStatus(this::mcpStatusText)
                .skillEval(this::skillEvalCommand)
                .queuePriority((h, text, priority) -> sendPrioritized(h, text, priority))
                // 输入舱按钮 2026-11-28 起改为命令驱动：/model、/auto、/full、/default 在这里落到真正的会话级开关
                .sessionControls(new CommandDispatcher.SessionControls() {
                    @Override public List<String> models() { return modelNames(); }
                    @Override public String currentModel(SessionHandle h) {
                        ModelConfig mc = modelForSession(h);
                        return mc == null ? "未设置" : mc.displayName;
                    }
                    @Override public String switchModel(SessionHandle h, String name) { return modelSwitchFeedback(h, name); }
                    @Override public String setPermission(String choice) { return setConversationPermission(choice); }
                    @Override public String newConversation(String projectQuery) { return newConversationIn(projectQuery); }
                })
                .rewind(new CommandDispatcher.RewindApi() {
                    public String list(com.minion.core.agent.Session s) { return rewindList(s); }
                    public String execute(com.minion.core.agent.Session s, String eventId, String mode) {
                        return rewindExecute(s, eventId, mode);
                    }
                });
        if (mcp != null) {
            // 企业根证书（mcp.ssl.trustStore）与 elicitation 的界面入口（2026-12-07 W10）：服务器向用户要输入时弹表单
            mcp.configure(config);
            mcp.setElicitationUi(request -> com.minion.gui.dialog.ElicitationDialog.await(request, 10 * 60_000));
            // 连接完成（后台线程）：补注册 MCP 工具进所有存活会话（下一轮 schemas() 可见）
            mcp.addListener(new McpManager.Listener() {
                @Override public void onStateChanged(McpServer server) {
                    registerMcpToolsToAllSessions(server);
                }
            });
        }
        loadWorkspaceContexts();
        this.currentWorkspaceName = workspaces.currentName();
        syncMcpRoots();
        DiagnosticLog.info("startup", "会话列表就绪，未打开历史不创建运行时；elapsedMs="
                + (System.nanoTime() - startupStarted) / 1000000);
        // No scheduled work is dispatched until JavaFX is running. Existing enabled jobs
        // restart from a fresh interval/file baseline; missed runs are never replayed.
        // tick 直接在 jobClock 线程执行：账本读取/目录扫描是磁盘 IO，不再经 runLater 占用 FX 线程；
        // 到期派发走 send（后台线程安全），界面刷新由各监听器自行 runLater。
        jobClock.scheduleWithFixedDelay(() -> { try { tickJobs(); } catch (RuntimeException t) { DiagnosticLog.error("jobs", String.valueOf(t)); } }, 10, 10, java.util.concurrent.TimeUnit.SECONDS);
        // §6.2 autoDream 空闲整理（memory.dream.enabled）：每小时检查三重门。W16：有活着的对话就拿它的审查角色模型读近期会话、
        // 提炼候选记忆（在单独的线程上跑，不占这条调度线程）；没有可用模型时只重建索引
        if (config.memoryDreamEnabled())
            jobClock.scheduleWithFixedDelay(() -> {
                try {
                    WorkspaceCtx ctx = ctxByName.get(currentWorkspaceName);
                    if (ctx != null) attemptDream(ctx, null, reviewClient(ctx));
                } catch (RuntimeException t) {
                    DiagnosticLog.warn("memory-dream", "整理调度异常: " + t);
                }
            }, 10, 3600, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** W16：挑一个还活着的对话的审查角色模型（配了轻量审查模型就走它，没配就是主模型） */
    private static com.minion.core.llm.LlmClient reviewClient(WorkspaceCtx ctx) {
        for (SessionHandle h : ctx.sessions)
            if (!h.deleted && h.llm != null)
                return h.llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.REVIEW);
        return null;
    }

    /** 空闲窗口：对话停下来这么久之后才试整理——用户接着追问时不要被侧路请求抢带宽 */
    private static final long DREAM_IDLE_MILLIS = 5 * 60_000L;
    /** 每个工作空间最近一次排上整理的时间（同一个空间 5 分钟内不重复排） */
    private final java.util.concurrent.ConcurrentMap<String, Long> dreamRequested =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();

    /** W16：对话空闲后过一会儿试一次记忆整理。三重门（时间 / 新会话数 / 进程锁）在 MemoryConsolidator 里，这里只管排期。
     *  @return true=这次排上了；false=开关关着、对话没了，或这个空间 5 分钟内已经排过 */
    boolean scheduleDream(SessionHandle h) {
        if (h == null || h.deleted || h.workspaceName == null || !config.memoryDreamEnabled()) return false;
        final long now = System.currentTimeMillis();
        Long previous = dreamRequested.get(h.workspaceName);
        if (previous != null && now - previous < DREAM_IDLE_MILLIS) return false;
        dreamRequested.put(h.workspaceName, now);
        jobClock.schedule(() -> {
            try { dreamNow(h); }
            catch (RuntimeException t) {
                DiagnosticLog.warn("memory-dream", "空闲整理调度异常: " + t);
            }
        }, DREAM_IDLE_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
        return true;
    }

    /** 到点后的动作（排的就是它；测试直接调，不用等 5 分钟）：对话还在就用它的审查角色模型整理 */
    void dreamNow(SessionHandle h) {
        if (h == null || h.deleted || h.workspaceName == null) return;
        WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
        if (ctx != null) attemptDream(ctx, h.id, reviewClient(ctx));
    }

    /** 真正发起整理（到点后调用）。有模型：后台线程读会话提炼候选；没有：只重建索引 */
    private void attemptDream(WorkspaceCtx ctx, String sessionId, com.minion.core.llm.LlmClient review) {
        if (!config.memoryDreamEnabled() || ctx == null) return;
        Path root = Paths.get(ctx.workspace.workDir());
        Path sessions = WorkspaceManager.sessionDirFor(jarDir, ctx.name);
        if (review == null)
            com.minion.core.context.MemoryConsolidator.runIfEnabled(true, root, sessionId, sessions, config.memoryDreamMinHours());
        else
            com.minion.core.context.MemoryConsolidator.dreamAsync(review, config.memoryAutoApproveVerified(),
                    root, sessionId, sessions, config.memoryDreamMinHours());
    }
    public com.minion.core.agent.LocalJobs jobs(SessionHandle h)throws java.io.IOException {
        if(h==null||h.deleted)throw new java.io.IOException("会话不存在");
        WorkspaceCtx ctx=ctxByName.get(h.workspaceName);
        if(ctx==null||!ctx.sessions.contains(h))throw new java.io.IOException("工作空间或会话不存在");
        // The legacy ledger is keyed by physical project root + session ID.
        // Refuse ambiguous copies rather than sharing a rule or running it twice.
        Path root=Paths.get(ctx.workspace.workDir()).toAbsolutePath().normalize();
        for(WorkspaceCtx other:ctxByName.values())if(other!=ctx){
            boolean duplicate=false;
            for(SessionHandle candidate:other.sessions)if(!candidate.deleted&&h.id.equals(candidate.id)){duplicate=true;break;}
            if(duplicate){
                Path path=Paths.get(other.workspace.workDir()).toAbsolutePath().normalize();
                if(root.equals(path)||(Files.isDirectory(root)&&Files.isDirectory(path)&&Files.isSameFile(root,path)))
                    throw new IOException("该目录下存在跨项目同 ID 对话，无法安全绑定自动化。请在本项目新建专用对话。");
            }
        }
        com.minion.core.agent.LocalJobs existing=localJobs.get(h);if(existing!=null)return existing;
        com.minion.core.agent.LocalJobs fresh=ledgerFor(h.id,ctx.workspace);
        com.minion.core.agent.LocalJobs prior=localJobs.putIfAbsent(h,fresh);localJobErrors.remove(h.id);return prior==null?fresh:prior;
    }

    /** 按会话 ID 共享的同一份计划任务账本。CronTool（Agent 建任务）和上面的调度器（按时触发）必须拿同一个实例：
     *  账本只在构造时读一次文件、之后全在内存里，以前各 new 一个，Agent 建的任务调度器看不见，重启前不会触发，
     *  调度器下一次保存还会用旧的内存列表把它覆盖掉（2026-12-02 审查） */
    private com.minion.core.agent.LocalJobs ledgerFor(String sessionId,Workspace ws)throws java.io.IOException{
        com.minion.core.agent.LocalJobs existing=ledgersBySession.get(sessionId);if(existing!=null)return existing;
        com.minion.core.agent.LocalJobs fresh=new com.minion.core.agent.LocalJobs(ws,
                Paths.get(ws.workDir()).resolve(".minion").resolve("reliability").resolve(sessionId));
        com.minion.core.agent.LocalJobs prior=ledgersBySession.putIfAbsent(sessionId,fresh);
        return prior==null?fresh:prior;
    }
    private void reportJobError(SessionHandle h,Exception e){
        String message=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
        if(h!=null&&!message.equals(localJobErrors.put(h.id,message)))notifyError("本地计划任务已暂停，请检查配置: "+message);
    }
    public void armJobs(SessionHandle h){try{jobs(h);}catch(Exception e){reportJobError(h,e);}}
    private void tickJobs(){
        for(WorkspaceCtx ctx:ctxByName.values())for(SessionHandle h:new ArrayList<SessionHandle>(ctx.sessions)){
            if(h.deleted)continue;
            if(!localJobs.containsKey(h)&&!Files.isRegularFile(Paths.get(ctx.workspace.workDir(),".minion","reliability",h.id,"jobs.json")))continue;
            try{com.minion.core.agent.LocalJobs.Job due=jobs(h).tick(System.currentTimeMillis(),h.running,false,com.minion.core.agent.ModelProbe.fingerprint(modelForSession(h)));
                if(due!=null)sendScheduled(h,due);
            }catch(Exception e){reportJobError(h,e);}
        }
    }

    public WorkspaceManager workspaces() { return workspaces; }
    public Path sidebarPreferencesPath(){return jarDir.resolve("sidebar-view.json");}
    private final java.util.concurrent.atomic.AtomicLong navigationSerial=new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean navigationClosed;
    // Separate from side-question/model work; a slow model must not block opening local history.
    private final java.util.concurrent.ExecutorService navigationLoader=new java.util.concurrent.ThreadPoolExecutor(
            2,2,30,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<Runnable>(16),r->{
                Thread t=new Thread(r,"minion-session-navigation");t.setDaemon(true);return t;
            },new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    /** Latest explicit navigation wins; slow old history loading must not steal the user's focus. */
    public void openSessionAcrossProjects(SessionHandle h,java.util.function.Consumer<String> feedback){
        if(navigationClosed)return;
        final long ticket=navigationSerial.incrementAndGet();
        if(!owns(h)){if(feedback!=null)feedback.accept("对话已移除或项目不存在");return;}
        Runnable commit=()->{
            if(ticket!=navigationSerial.get()||!owns(h))return;
            if(!h.isLoaded()){if(feedback!=null)feedback.accept("加载失败，原记录保留");return;}
            if(!h.workspaceName.equals(currentWorkspaceName))switchWorkspace(h.workspaceName);
            activateSession(h,true);if(feedback!=null)feedback.accept("");
        };
        if(h.isLoaded()){commit.run();return;}
        if(feedback!=null)feedback.accept("正在打开对话…");
        navigationLoader.execute(()->{
            if(navigationClosed||ticket!=navigationSerial.get()||!owns(h))return;
            prepareNavigation(h);
            if(navigationClosed){shutdownSessionTools(h);if(h.loop!=null)h.loop.shutdown();h.closeAll();return;}
            if(ticket==navigationSerial.get()&&owns(h))javafx.application.Platform.runLater(commit);
        });
    }
    protected boolean prepareNavigation(SessionHandle h){return ensureLoaded(h,false);}
    private boolean owns(SessionHandle h){
        WorkspaceCtx ctx=h==null?null:ctxByName.get(h.workspaceName);
        return h!=null&&!h.deleted&&ctx!=null&&ctx.sessions.contains(h);
    }
    public void setArchived(SessionHandle h,boolean archived){
        if(!owns(h)||h.running||!ensureLoaded(h))return;
        h.session.archived=archived;persist(h);notifyTitleChanged(h);
    }
    public ModelManager models() { return models; }
    /** MCP 管理器（设置窗 MCP 页/启用开关共用；Main 装配后非 null） */
    public McpManager mcpManager() { return mcp; }

    /** /mcp：各服务器的端点、连接状态、工具数与失败原因（2026-12-07 W4；以前这条命令调的是不存在的 "MCP" 工具）。
     *  插件托管的（plugin:<插件>:<服务>）服务器一并列出 */
    String mcpStatusText() {
        return mcp == null ? "MCP 未装配（本次运行没有接 MCP 管理器）"
                : com.minion.core.mcp.McpStatusReport.render(mcp.allServers());
    }

    /** 斜杠命令分发器（同包的测试直接发命令用；界面走 dispatchCommand） */
    CommandDispatcher dispatcher() { return dispatcher; }

    /**
     * /skill-eval（2026-12-07 W10）：后台跑技能的金样例评测（等价于 {@code minion eval skill <名> --run}），
     * 每个金样例起一个无界面子进程，跑的是这个会话当前的模型（地址、密钥、名称以 {@code --config} 交给子进程），
     * 结果回系统行。要几十秒到几分钟，所以另起线程——不占会话的工作线程（那会挡住这个会话自己的对话）。
     */
    String skillEvalCommand(final SessionHandle h, final String target) {
        if (h == null || h.loop == null) return "无活动会话";
        if (!com.minion.core.eval.SkillGoldenEval.validTarget(target))
            return "技能名只能是单段目录名（或 all）: " + target;
        final ModelConfig model = modelForSession(h);
        if (model == null || model.url == null || model.url.trim().isEmpty())
            return "当前会话的模型没有配置接口地址，不能评测：先在模型设置里把地址填好";
        final Path workDir = Paths.get(h.loop.workspace().workDir());
        // 金样例放在哪：工作区自己指定的技能目录优先，没指定就是工作目录下的 skills/
        final String configured = projectSkillsDirOf(h.workspaceName);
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
                // 评测的 PASS / FAIL 行打在标准输出上；界面没有控制台，截下来放进系统行
                java.io.ByteArrayOutputStream console = new java.io.ByteArrayOutputStream();
                java.io.PrintStream originalOut = System.out;
                java.io.PrintStream originalErr = System.err;
                int exit;
                try {
                    System.setOut(new java.io.PrintStream(console, true, "UTF-8"));
                    System.setErr(new java.io.PrintStream(console, true, "UTF-8"));
                    exit = com.minion.core.eval.SkillGoldenEval.run(args.toArray(new String[0]));
                } catch (Exception failed) {
                    exit = -1;
                    byte[] message = ("评测没有跑起来: " + failed).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    console.write(message, 0, message.length);
                } finally {
                    System.setOut(originalOut);
                    System.setErr(originalErr);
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

    /** 可插拔工具管理器（设置窗「插件与工具」页共用；Main 装配后非 null） */
    public ToolPluginManager plugins() { return plugins; }

    public void addListener(Listener l) { listeners.add(l); }

    private void notifyTitleChanged(SessionHandle h) {
        for (Listener l : listeners) l.onSessionTitleChanged(h);
    }
    /** running 回调：会话空闲时顺带回收换模型遗留的旧客户端（防 okhttp 资源滞留） */
    private void notifyRunningChanged(SessionHandle h, boolean running) {
        if (!running && h.running) return; // A newer dispatch already started; do not swap its live client.
        if(!running)h.externalJob=null;
        h.completionUnread = !running && "completed".equals(h.session.taskState.status);
        h.pauseUnread = !running && "paused".equals(h.session.taskState.status);
        if (!running) {
            synchronized (h) {
                if (h.running) return; // beginDispatch won the race after the check above.
                if (h.pendingModelRefresh && !h.deleted) {
                    try {
                        replaceSessionModel(h, modelForSession(h));
                        persist(h);
                    } catch (Exception e) { notifyError("任务结束后刷新模型失败: " + e.getMessage()); }
                }
                h.closeRetired();
            }
            // W16：对话停下来了——过一会儿试一次记忆整理（读近期会话提炼候选；三重门不过就什么都不做）
            try { scheduleDream(h); } catch (RuntimeException t) { DiagnosticLog.warn("memory-dream", "排空闲整理失败: " + t); }
            // §10.8 通知：任务结束（Notification hook 先行；失败不影响主任务）。点一下通知就回到这个对话（W14）
            notifier().notify(h.loop == null ? null : h.loop.ccHookSystem(), "Minion 任务结束",
                    (h.title == null ? h.id : h.title) + " — "
                            + ("completed".equals(h.session.taskState.status) ? "已完成"
                                    : "paused".equals(h.session.taskState.status)
                                            ? "已暂停（" + h.session.taskState.pauseCode + "）" : "已停止"),
                    () -> focusFromNotification(h));
        }
        for (Listener l : listeners) l.onSessionRunningChanged(h, running);
    }

    /** §10.5 输出样式目录（内置+user(jarDir)+project(workspace) 合并；按 output.style 解析） */
    private com.minion.core.ui.outputstyles.OutputStyleCatalog outputStyleCatalog() {
        WorkspaceCtx ctx = ctxByName.get(currentWorkspaceName);
        java.nio.file.Path workspace = ctx == null ? null
                : java.nio.file.Paths.get(ctx.workspace.workDir());
        return com.minion.core.ui.outputstyles.OutputStyleCatalog.load(jarDir, workspace);
    }

    /** §10.5 当前生效风格段（default/未配置=空；追加进系统提示稳定段） */
    private String outputStyleBody() {
        String name = config.get("output.style", "default");
        if (name == null || name.isEmpty() || "default".equalsIgnoreCase(name)) return null;
        return outputStyleCatalog().resolve(name).body;
    }

    /** §10.8 通知器（notify.channel：tray/sound/disabled；Notification hook 先行） */
    private volatile com.minion.core.notify.Notifier notifier;
    private com.minion.core.notify.Notifier notifier() {
        com.minion.core.notify.Notifier n = notifier;
        if (n == null) {
            synchronized (this) {
                if (notifier == null) notifier = new com.minion.core.notify.Notifier(config);
                n = notifier;
            }
        }
        return n;
    }
    private void notifyActivated(SessionHandle h) {
        for (Listener l : listeners) l.onSessionActivated(h);
    }
    private void notifyWorkspaceChanged() {
        autoStartIdeBridge();   // 路线图 T22：开启后打开工作区即监听
        for (Listener l : listeners) l.onWorkspaceChanged();
    }
    private void notifyError(String msg) {
        DiagnosticLog.error("session", msg);
        for (Listener l : listeners) l.onError(msg);
    }
    private void notifyAskChanged(SessionHandle h, boolean asking) {
        for (Listener l : listeners) l.onSessionAskChanged(h, asking, asking ? h.askQuestion : null);
    }
    private void notifyCompressingChanged(SessionHandle h, boolean compressing) {
        for (Listener l : listeners) l.onCompressingChanged(h, compressing);
    }
    private void notifyRetryProgress(SessionHandle h, RetryProgress p) {
        for (Listener l : listeners) l.onRetryProgress(h, p);
    }
    private void notifyActivity(SessionHandle h, String activity) {
        for (Listener l : listeners) l.onSessionActivity(h, activity);
    }
    private void notifyPhase(SessionHandle h, String phase) {
        for (Listener l : listeners) l.onSessionPhase(h, phase);
    }
    private void notifyOutputDelta(SessionHandle h, String delta) {
        for (Listener l : listeners) l.onSessionOutputDelta(h, delta);
    }
    private void notifyContextStats(SessionHandle h, int used, int max) {
        for (Listener l : listeners) l.onContextStatsChanged(h, used, max);
    }
    private void notifyArtifactCreated(SessionHandle h, String path) {
        String preferred=com.minion.gui.artifact.ArtifactSelection.preferred(h.session);
        h.lastArtifactPath = preferred==null?path:preferred;
        for (Listener l : listeners) l.onArtifactCreated(h, path);
    }
    private void notifySteeringReceiptChanged(SessionHandle h,com.minion.core.agent.SteeringReceipt receipt) {
        for(Listener l:listeners)l.onSteeringReceiptChanged(h,receipt.copy());
    }
    private void notifyIntentGuardSuggested(SessionHandle h,com.minion.core.agent.IntentGuardNotice notice) {
        for(Listener l:listeners)l.onIntentGuardSuggested(h,notice);   // 通知对象不可变，各监听器共用一份
    }
    private void notifySessionDeleted(SessionHandle h) {
        for (Listener l : listeners) l.onSessionDeleted(h);
    }

    /** 装配所有工作空间上下文（对照 Main 现有注册代码），并恢复历史会话 */
    private void loadWorkspaceContexts() {
        loadPlugins();   // §7.2 先装载插件技能（buildCtx 内 skillsOf 合并需插件快照就绪）
        for (WorkspaceConfig w : workspaces.list()) {
            WorkspaceCtx ctx = buildCtx(w);
            ctxByName.put(w.workSpaceName, ctx);
            restoreSessions(ctx);
        }
    }

    /** 启动只恢复列表头，不加载消息、事件、模型客户端或工具。 */
    private void restoreSessions(WorkspaceCtx ctx) {
        try {
            for (SessionStore.SessionMeta meta : ctx.store.list()) {
                Session s = new Session();
                s.id = meta.id; s.createdAt = meta.createdAt; s.title = meta.title;
                s.workDir = meta.workDir == null ? ctx.workspace.workDir() : meta.workDir;
                s.modelName = meta.modelName; s.modelDisplayName = meta.modelDisplayName;
                ModelConfig mc = modelForSession(s);
                s.modelDisplayName = mc.displayName;
                s.pinned = meta.pinned; s.archived = meta.archived;
                SessionHandle h = new SessionHandle(s.id, ctx.name, s, null,
                        new SessionController(), s.title, false, null);
                h.listPreview = meta.preview; h.listSummary = meta.lastSummary;
                h.listMessageTs = meta.lastMessageTs;
                ctx.sessions.add(h);
            }
        } catch (Exception e) { notifyError("恢复会话列表失败: " + e.getMessage()); }
    }

    /** 只在打开/操作该会话时加载；失败时不允许把列表占位数据覆盖到原快照。 */
    public boolean ensureLoaded(final SessionHandle h) {return ensureLoaded(h,true);}
    private boolean ensureLoaded(final SessionHandle h,boolean reportError) {
        if (h == null || h.deleted) return false;
        synchronized (h) {
            if (h.isLoaded()) return true;
            WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
            if (ctx == null) return false;
            long started = System.nanoTime();
            try {
                loadSession(ctx, h);
                if(h.deleted){shutdownSessionTools(h);if(h.loop!=null)h.loop.shutdown();h.closeAll();return false;}
                DiagnosticLog.info("session-load", "id=" + h.id + " ms=" + (System.nanoTime() - started) / 1000000);
                return true;
            } catch (Exception e) { if(reportError)notifyError("加载会话失败: " + e.getMessage()); return false; }
        }
    }

    private void loadSession(WorkspaceCtx ctx, final SessionHandle h) throws IOException {
        SkillSet.Result sk = skillsOf(ctx.name);
        String mdAbs = projectMdOf(ctx.name);
        String projSkills = projectSkillsDirOf(ctx.name);
        Session s = ctx.store.load(h.id);
        ModelConfig mc = modelForSession(s);
        boolean missingModel = s.modelDisplayName != null && models.get(s.modelDisplayName) == null;
        String previousModel = s.modelDisplayName;
        boolean restored150k = migrateLegacy150kSession(s, mc);
        s.modelDisplayName = mc.displayName;
        s.modelName = mc.modelName;
        s.runtimeModelConfig = mc.copy();
        s.subAgentModelName = null; // Migrate old per-child overrides to the parent-only rule.
        LlmClient llm = newSessionLlm(mc);
        ContextManager cm = new ContextManager(mc.maxContextTokens, mc.compressThreshold,
                mc.keepRecentMessages, llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.COMPACTION),
                TokenCounter.estimate(new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        tmpDirOf(h.id).toString(), config.emptyOutputPlaceholder(), projSkills)
                        .build(sk.skills)));
        configureSafeContext(cm, mc, s);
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
        applyConversationPermission(gate, isConversationPermission(s.conversationPermission)
                ? s.conversationPermission : ctx.defaultConversationPermission);
        AgentLoop loop = new AgentLoop(llm, newRegistry(ctx, s),
                new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        tmpDirOf(h.id).toString(), config.emptyOutputPlaceholder(), projSkills)
                        .setReplicaLayout(config.instructionsEnabled())   // D.2 四段（replica-offline）
                        .setOutputStyleBody(outputStyleBody())           // §10.5 输出样式风格段
                        .setClarifyPolicy(config.intentClarifyPolicy())  // 三批 D1 澄清策略（默认 conservative）
                        .setToolUsageSection(config.instructionsEnabled()),  // D.4 工具总则（replica）
                gate, controller, cm, ctx.workspace, s);
        loop.emptyOutputPlaceholder = config.emptyOutputPlaceholder(); // 工具空输出占位开关注入
        loop.configureQaLedger(config.intentLedgerDedupe()); // 三批 D4 问题台账（默认去重）
        loop.configureIntentGuard(config.intentGuardMode(), config.intentGuardTimeoutMs()); // 路线图 T16 意图守卫（默认 OFF）
        loop.configureTaskBudget(config.taskContinuationWindows(), 0 /* no cumulative token cap, including restored tasks */);
        loop.setAllSkills(sk.skills); // 会话级快照：本会话独享、不可变
        applySkillEnhancements(loop, ctx); // §7.1：paths 条件激活拆分 + 内联 shell 三道检查通道 + fork/扩展开关
        loop.setSessionStore(ctx.store); // 落盘接线：恢复后随每轮/退出兜底落盘
        loop.setMessageCheckpointTracking(config.checkpointMessageLevel());
        loop.setGlobalMemoryRoot(jarDir); // 只读显式核验的跨项目个人偏好，不检索其他工作区对话
        configureAgentRuntime(loop,ctx,s);
        followPluginSnapshot(() -> h.workspaceName, loop); // 插件启用 / 停用 / 重载：本会话下一轮起生效（W8）
        loop.restoreSession(s); // 原地装载 + 半轮残留清洗 + cwd 恢复
        if (anyRunning(ctx)) putBackWorkingDirectory(shared, cwdBeforeLoad, worktreeBeforeLoad);
        h.session = s; h.llm = llm; h.loop = loop;
        controller.setExternalWaitListener(job->{h.externalJob=job;for(Listener listener:listeners)listener.onExternalWaitChanged(h,job);});
        controller.setAskStateListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String question) {
                h.askQuestion = question;
                h.askPending = question != null;
                notifyAskChanged(h, question != null);
            }
        });
        // 恢复会话也接线压缩状态转发（压缩回调随 AgentLoop 驱动，与新建会话一致）
        controller.setCompressingStateListener(new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean compressing) {
                notifyCompressingChanged(h, compressing);
            }
        });
        // 瞬时错误重试进度转发（AgentLoop 长重试回调 → 指示器）
        controller.setRetryStateListener(new java.util.function.Consumer<RetryProgress>() {
            @Override public void accept(RetryProgress p) {
                notifyRetryProgress(h, p);
            }
        });
        // 上下文统计转发（AgentLoop 关键节点推送 → 环形进度圈）
        controller.setContextStatsListener(new java.util.function.Consumer<SessionController.ContextStat>() {
            @Override public void accept(SessionController.ContextStat s) {
                notifyContextStats(h, s.used, s.max);
            }
        });
        controller.setArtifactListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String path) { notifyArtifactCreated(h, path); }
        });
        controller.setSteeringReceiptListener(receipt->notifySteeringReceiptChanged(h,receipt));
        controller.setIntentGuardListener(notice->notifyIntentGuardSuggested(h,notice));
        // 界面遥测转发（回合活动/内核相位 → 输入框上方状态条；纯展示，不参与任何判定）
        controller.setActivityListener(activity->notifyActivity(h,activity));
        controller.setPhaseListener(phase->notifyPhase(h,phase));
        controller.setOutputDeltaListener(delta->notifyOutputDelta(h,delta));

        registerConnectedMcpTools(h); // 兜底：恢复会话也带 MCP 工具（连接已完成场景）
        registerSkillScriptTools(h); // 技能目录里已批准的脚本工具（W7）
        if (restored150k) persistSnapshot(h);
    }

    /** V39 could pin 1M models to ~60K after a single timeout/empty response.
     *  Migrate once on restart; an actual HTTP context overflow can still learn a smaller limit again. */
    private static boolean migrateLegacy150kSession(Session s, ModelConfig mc) {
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

    private WorkspaceCtx buildCtx(WorkspaceConfig w) {
        String skillsDir = Paths.get(config.skillsDir()).toAbsolutePath().normalize().toString();
        Workspace workspace = new Workspace(w.workDir);
        String projSkills = WorkspacePaths.projectSkillsDir(w);
        workspace.setExtraAllowedDirs(projSkills == null
                ? new ArrayList<String>() : java.util.Collections.singletonList(projSkills));
        // v2.4 §4.1 项目/本地层权限规则来源（settings.json；文件缺失=空来源）
        // §12.3 该工作区有已连接的 IDE 时，确认改在 IDE 里弹；未连接/通道故障回落 confirmUi
        final String ideKey = ideBridgeKey(Paths.get(w.workDir));
        ConfirmGate gate = new ConfirmGate(config, new com.minion.core.bridge.IdeConfirmUi(confirmUi,
                () -> com.minion.core.bridge.IdeConfirmUi.channel(ideBridges.get(ideKey))));
        gate.setWorkspaceRoot(Paths.get(w.workDir));
        applyConversationPermission(gate, w.conversationPermission);
        gate.setProjectSettings(
                java.nio.file.Paths.get(w.workDir, ".minion", "settings.json"),
                java.nio.file.Paths.get(w.workDir, ".minion", "settings.local.json"));
        WorkspaceCtx ctx = new WorkspaceCtx(w.workSpaceName, workspace,
                new SessionStore(WorkspaceManager.sessionDirFor(jarDir, w.workSpaceName),
                        config.transcriptJsonl() ? jarDir.resolve(".minion").resolve("transcripts").resolve(w.workSpaceName) : null),
                gate, skillsDir);
        // W14：项目级的选择是新对话的起点；之后每个对话各记各的（Session.conversationPermission）
        ctx.defaultConversationPermission = isConversationPermission(w.conversationPermission)
                ? w.conversationPermission.trim().toLowerCase(java.util.Locale.ROOT) : "default";
        // §13.1 settings.json 分层链（企业→用户→项目→本地→env）附加到共享 Config：
        // GUI 单活动会话模型——链按当前活动工作空间装配（多空间后台任务读通用键时以活动空间为准，
        // 已知且有界；权限规则不受此影响：RuleStore 经 ConfirmGate 逐空间装配）
        ctx.settingsChain = com.minion.core.config.SettingsChain.load(
                jarDir, java.nio.file.Paths.get(w.workDir), null);
        try { ctx.order.addAll(ctx.store.loadOrder()); }
        catch (IOException e) { notifyError("读取会话顺序失败: " + e.getMessage()); }
        return ctx;
    }

    /**
     * §7.1 Skills 增强装配（setAllSkills 之后）：
     * ① skills.enabled=false（应急）→ 只禁扩展，V68 快照行为保留；
     * ② paths 条件技能从快照拆出进 {@link com.minion.core.skills.SkillPathActivation}
     *    （触碰匹配文件才激活并注入提示）；
     * ③ 内联 shell 三道检查通道：§10.9 信任 → ConfirmGate 权限 → BashTool 内置分析器。
     */
    private void applySkillEnhancements(AgentLoop loop, WorkspaceCtx ctx) {
        loop.skillsExtended = config.skillsExtendedEnabled();
        java.util.List<com.minion.core.skills.Skill> snapshot = loop.allSkills();
        if (!loop.skillsExtended) { loop.skillPathActivation = null; loop.skillShellRunner = null; return; }
        java.util.List<com.minion.core.skills.Skill> regular =
                new java.util.ArrayList<com.minion.core.skills.Skill>();
        java.util.List<com.minion.core.skills.Skill> conditional =
                new java.util.ArrayList<com.minion.core.skills.Skill>();
        for (com.minion.core.skills.Skill s : snapshot)
            (s.isConditional() ? conditional : regular).add(s);
        loop.setAllSkills(regular);
        // 没有条件技能也要建激活器：嵌套 .minion/skills 的发现挂在它上面（以前 conditional 为空就置 null，
        // 子目录里的技能永远发现不了）。上界是工作区根，被 .gitignore 忽略的目录不进
        loop.skillPathActivation = skillActivation(conditional, ctx.workspace.workDir());
        final com.minion.core.security.TrustGate gate = trustGateOf(ctx);
        final com.minion.core.tools.Workspace ws = ctx.workspace;
        final BashTool skillBash = new BashTool(ws, null, config);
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
     */
    static com.minion.core.skills.SkillPathActivation skillActivation(
            java.util.List<com.minion.core.skills.Skill> conditional, String workDir) {
        final java.nio.file.Path root = java.nio.file.Paths.get(workDir);
        return new com.minion.core.skills.SkillPathActivation(conditional, root,
                dir -> com.minion.core.tools.search.GitignoreFilter.isIgnoredDirectory(root, dir));
    }

    /**
     * §10.9 工作空间信任闸门（按 workDir 缓存；workspace realpath 为信任库根）：
     * 未信任/指纹变化经 {@link ConfirmUi} 弹窗批准，批准落盘后续用；关闭（应急）时返回 null。
     */
    private com.minion.core.security.TrustGate trustGateOf(WorkspaceCtx ctx) {
        if (!config.trustStoreEnabled()) return null;
        String key = ctx.workspace.workDir();
        com.minion.core.security.TrustGate gate = trustGates.get(key);
        if (gate == null) {
            final com.minion.core.security.ProjectTrustStore store =
                    com.minion.core.security.ProjectTrustStore.load(java.nio.file.Paths.get(key));
            gate = new com.minion.core.security.TrustGate(store, true,
                    new com.minion.core.security.TrustGate.Prompt() {
                        @Override public boolean askApproval(
                                com.minion.core.security.TrustedExecutable spec,
                                String reason, String summary) {
                            return confirmUi.ask("可执行配置持续信任确认（§10.9）\n类型: " + spec.type
                                    + "  作用域: " + spec.scope + "\n命令: " + summary
                                    + "\n原因: " + reason
                                    + "\n\n批准后此指纹持久生效，内容再变化须重新批准。是否批准执行？")
                                    == ConfirmUi.Decision.APPROVE;
                        }
                    });
            trustGates.put(key, gate);
        }
        return gate;
    }

    /** 会话临时目录：jarDir/.session/tmp/<sessionId>（工具落盘与模型临时文件统一位置） */
    private Path tmpDirOf(String sessionId) {
        return jarDir.resolve(".session").resolve("tmp").resolve(sessionId);
    }

    /** 递归删除目录（文件占用失败静默跳过；JDK8 Files.walk 需 try-with-resources 关流） */
    private void deleteRecursively(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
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
    private ToolRegistry newRegistry(WorkspaceCtx ctx, Session session) {
        return newRegistry(ctx,session,ctx.workspace);
    }
    private ToolRegistry newRegistry(WorkspaceCtx ctx, Session session, Workspace workspace) {
        return newRegistry(ctx, session, workspace, com.minion.core.team.TeamTools.RegistrationRole.LEAD);
    }
    private ToolRegistry newRegistry(WorkspaceCtx ctx, Session session, Workspace workspace,
                                     com.minion.core.team.TeamTools.RegistrationRole teamRole) {
        ToolRegistry registry = new ToolRegistry();
        String skillsDir = ctx.skillsDir;
        String sessionId = session.id;
        ConfirmGate gate = ctx.gateFor(sessionId);   // W14：这个对话自己的门（项目门的会话视图）
        String tmpDir = tmpDirOf(sessionId).toString();
        CheckpointStore checkpoints = new CheckpointStore(Paths.get(workspace.workDir()),
                Paths.get(workspace.workDir()).resolve(".minion").resolve("checkpoints").resolve(sessionId));
        // §4.5 读状态：同一会话的 Read/Edit/Write 共用 session.readState；ccSemantics 只控制消费侧
        com.minion.core.security.ReadStateStore readState = session.readState;
        boolean ccSemantics = config.readCcSemantics();
        registry.register(new ReadTool(workspace, skillsDir, tmpDir, gate, readState, ccSemantics));
        registry.register(new com.minion.core.tools.ViewImageTool(workspace, skillsDir, tmpDir, gate));
        registry.register(new com.minion.core.tools.artwork.ArtworkTool(workspace,tmpDir));
        registry.register(new com.minion.core.tools.chart.ChartTool(workspace, tmpDir));   // 路线图 T21：真实数据的柱/折/饼图（Java2D，零依赖）
        registry.register(new WriteTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics));
        registry.register(new EditTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics));
        registry.register(new MultiEditTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics));
        registry.register(new ApplyPatchTool(workspace, skillsDir, tmpDir, checkpoints, gate, readState, ccSemantics));
        registry.register(new GlobTool(workspace, skillsDir, tmpDir, gate));
        registry.register(new GrepTool(workspace, skillsDir, tmpDir, gate));
        ProcessTool processTool = new ProcessTool(workspace);
        registry.register(processTool);
        processBySession.put(session.id, processTool);   // §10.7 /tasks 与任务面板取后台账本
        // §3.2：Bash run_in_background 委托同一后台账本（唯一真源）；TaskOutput/TaskStop/Sleep 补齐
        {
            BashTool bash = new BashTool(workspace, tmpDirOf(sessionId), config);
            // §3.3 shell 快照（bash.snapshot.enabled 默认 false）：会话创建时捕获一次，
            // 之后每次 Bash 新 shell source 恢复；存会话临时目录（随会话清理，生命周期等价
            // 于规格的 {jarDir}/.minion/shell-snapshot-{sessionId}.sh 且免手工删除）
            if (config.bashSnapshotEnabled()) {
                java.nio.file.Path snap = com.minion.core.tools.bash.ShellSnapshot.capture(
                        tmpDirOf(sessionId).resolve("shell-snapshot.sh"));
                if (snap != null) bash.setShellSnapshot(snap);
            }
            bash.setBackgroundRunner(processTool);
            registry.register(bash);
            registry.register(new com.minion.core.tools.TaskOutputTool(processTool));
            registry.register(new com.minion.core.tools.TaskStopTool(processTool));
            registry.register(new com.minion.core.tools.SleepTool(() -> session.taskState != null
                    && "interrupted_needs_review".equals(session.taskState.status)));
        }
        if (config.teamEnabled()) {   // §8.3 团队邮箱工具（默认 false；replica-offline 开启）
            String workDir = workspace.workDir();
            com.minion.core.team.TeamTools.register(registry, workDir, teamRunnerFor(ctx)::wake, teamRole);
        }
        // §Cron 定时任务登记面：同一 LocalJobs 账本（唯一真源；新任务默认不启用，用户工作台门控）
        try {
            registry.register(new com.minion.core.tools.CronTool(ledgerFor(sessionId,workspace)));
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
            registry.register(new com.minion.core.tools.ConfigViewTool(featureFlags));
            registry.register(new com.minion.core.tools.StructuredOutputTool());
            registry.register(new com.minion.core.tools.BriefTool(session));   // §D.9 读取当前会话的真实工具回执
            // §3.1 LSP（lsp.enabled 默认 false；server 表空时工具 isEnabled=false）+ §10.9 启动前信任复核
            if (config.lspEnabled() && !config.lspServers().isEmpty())
                registry.register(new com.minion.core.tools.dev.LspTool(
                        workspace.workDir(), config.lspServers(), trustGateOf(ctx)));
            // §5.4 ToolSearch 工具（toolsearch.enabled 默认 false）；§3.2 Monitor（tools.monitor.enabled 默认 false）
            if (config.toolSearchEnabled())
                registry.register(new com.minion.core.tools.ToolSearchTool(registry));
            if (config.toolsMonitorEnabled())
                registry.register(new com.minion.core.tools.MonitorTool(processTool, session));
        }
        PythonRuntime python = new PythonRuntime(config.pythonPath());
        registry.register(new FilesTool(workspace));
        {   // §13.2 提交归因（attribution.commit 默认 true）：commit 追加 Generated with Minion + 模型共同作者
            GitTool git = new GitTool(workspace);
            if (config.attributionCommit()) git.setAttribution(session.modelDisplayName == null
                    ? session.modelName : session.modelDisplayName);
            registry.register(git);
        }
        registry.register(new com.minion.core.tools.dev.CodeIndexTool(workspace));
        registry.register(new ProjectTool(workspace));
        registry.register(new BuildTool(workspace, python, processTool));
        registry.register(new com.minion.core.tools.dev.ArtifactVerificationTool(workspace,()->
                plugins!=null&&plugins.browserPlugin().enabled()&&plugins.browserPlugin().canEnable()
                        ?plugins.browserManager().session():null));
        registry.register(new PythonTool(workspace, python, config.agentChildPythonRunCode()));
        registry.register(new ExcelTool(workspace, python, checkpoints));
        registry.register(new SqliteTool(workspace, python));
        registry.register(new DatabaseTool(workspace, python, checkpoints, secretStore));
        registry.register(new DocumentTool(workspace, python, checkpoints,config,gate));
        registry.register(new TextProcessTool(workspace, checkpoints));
        registry.register(new com.minion.core.tools.data.FileBatchTool(workspace, checkpoints));
        registry.register(new com.minion.core.tools.data.OfflineDraftTool(workspace, checkpoints));
        registry.register(new KnowledgeTool(workspace, config));
        // 路线图 T19 / 三批 B2：内网站点离线检索（默认不注册；只抓 tools.webfetch.intranet.allowlist 列出的主机）
        if (config.knowledgeSiteEnabled())
            registry.register(new com.minion.core.tools.knowledge.SiteSearchTool(workspace, config,
                    new com.minion.core.tools.IntranetWebFetchPolicy(config.toolsWebfetchIntranetAllowlist())));
        registry.register(new MemoryTool(workspace, checkpoints, ctx.store, session.id, session, jarDir));
        // 三批 B3：会话历史主动召回（只读，session.recall.enabled 默认 true，仅当前项目）
        if (config.sessionRecallEnabled())
            registry.register(new com.minion.core.tools.context.SessionRecallTool(ctx.store, workspace.workDir()));
        ModelConfig contextModel = modelForSession(session);
        registry.register(new ContextTool(session, safeContextLimit(contextModel, session), config));
        registry.register(new PermissionTool(config));
        registry.register(new SecretsTool(secretStore));
        // 改了技能集就清掉空间级技能快照缓存：此前新建会话还会拿到改动前的缓存，要等插件重载或改空间配置才刷新
        registry.register(new SkillAdminTool(skillsDir, workspace, () -> skillCache.clear()));
        registry.register(new CheckpointTool(checkpoints));
        registry.register(new DiagnosticsTool(config, workspace, python, jarDir,
                plugins == null ? null : plugins.store().browserConfig()));
        registry.register(new LogsTool(workspace));
        registry.register(new UpdateTool(jarDir));
        registry.register(new OpenUrlTool());
        // §3.9 WebFetch：默认纯公网（SSRF 基线）；内网模式开白名单（域名后缀/IP/CIDR，逐跳重定向校验）
        WebFetchTool webFetch = config.toolsWebfetchIntranetEnabled()
                ? new WebFetchTool(false, new com.minion.core.tools.IntranetWebFetchPolicy(
                        config.toolsWebfetchIntranetAllowlist()))
                : new WebFetchTool();
        webFetch.setUserAgent(config.toolsWebfetchUserAgent());   // tools.webfetch.userAgent（默认 minion/0.1）
        registry.register(webFetch);
        // 可插拔工具：无条件注册并打插件标签，可见性交给 gate 在 schemas()/get() 时判定
        // （拉模式——改开关无需遍历会话，AgentLoop 下一轮 registry.schemas() 自动生效）
        if (plugins != null) {
            ToolContext tc = new ToolContext(workspace, skillsDir, tmpDir, gate, config);
            for (ToolPlugin p : plugins.plugins()) {
                for (Tool t : p.createTools(tc)) registry.register(p.id(), t);
            }
            registry.setGate(plugins);
        }
        if (mcp != null) {
            // allServers：用户配置的 + 插件托管（plugin:<插件>:<服务>）的都要注册；只遍历用户表的话，
            // 批准插件之后新建的会话拿不到托管服务器的工具（连接回调只补得到当时已开着的会话）
            for (McpServer s : mcp.allServers()) {
                if (!s.enabled) continue;
                mcp.ensureConnectedAsync(s.name); // 惰性预连接：首次建会话即后台拉起，连接完成后工具补注册
                registerMcpTools(registry, s);    // 已连接（恢复场景）：直接注册
            }
        }
        // §7.2 W7：已批准的插件脚本工具。技能目录里的脚本工具等会话建好后再装（要在系统行里提示怎么批准）
        registerScriptTools(registry, pluginScriptTools, workspace, Paths.get(tmpDir));
        return registry;
    }

    /**
     * 注册 MCP 服务器工具：与内置/其它服务器工具重名者不再静默丢弃——改用 mcp__&lt;server&gt;__&lt;tool&gt; 注册
     * （2026-12-07 W10），连这个名字也被占才跳过并计数（设置页展示 skippedTools）。
     * 幂等：本服务器工具已注册（重连/兜底路径重复回调）→ 跳过且不计跳过数，
     * 只把「真冲突」（内置或其它 MCP 服务器占名）计入 skipped——否则重复注册会把
     * 全部工具算成跳过，设置页「N 工具」显示 0 而工具实际可用。
     */
    private void registerMcpTools(ToolRegistry registry, McpServer server) {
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
                registry.register(new McpProxyTool(mcp, server.name, info, !config.mcpConfirmSkip()));
                continue;
            }
            if (exist instanceof McpProxyTool
                    && server.name.equals(((McpProxyTool) exist).serverName())
                    && info.name.equals(((McpProxyTool) exist).remoteName())) {
                registry.register(new McpProxyTool(mcp, server.name, info, !config.mcpConfirmSkip()));
                continue; // 更新 schema/description，不覆盖其他服务器或内置工具
            }
            // 与内置工具或其它 MCP 服务器同名：改用 mcp__<server>__<tool>；这个名字也被占（别的服务器同名工具）才跳过
            String prefixed = McpProxyTool.prefixedName(server.name, info.name);
            Tool taken = registry.get(prefixed);
            if (taken == null || (taken instanceof McpProxyTool
                    && server.name.equals(((McpProxyTool) taken).serverName()))) {
                registry.register(new McpProxyTool(mcp, server.name, info, !config.mcpConfirmSkip(), prefixed));
                renamed++;
                continue;
            }
            skipped++;
        }
        server.skippedTools = skipped;
        server.renamedTools = renamed;
        // §3.7 二期：MCP resources 只读工具（一次注册全局共享；服务器过滤在执行时做）
        if (registry.get("ListMcpResources") == null && mcp != null) {
            registry.register(new com.minion.core.tools.mcp.McpResourceTools.ListTool(mcp));
            registry.register(new com.minion.core.tools.mcp.McpResourceTools.ReadTool(mcp));
        }
    }

    /** 连接完成（工具表变化）：补注册进所有存活会话（连接线程回调，只读遍历会话列表） */
    private void registerMcpToolsToAllSessions(McpServer server) {
        for (WorkspaceCtx ctx : ctxByName.values()) {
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
    private void registerConnectedMcpTools(SessionHandle h) {
        if (mcp == null) return;
        for (McpServer s : mcp.allServers()) {
            if (s.state == McpServer.State.CONNECTED && !s.tools.isEmpty()) {
                registerMcpTools(h.loop.registry(), s);
            }
        }
    }

    /** 创建会话（恢复会话传 title；新建传 null → titlePending） */
    public SessionHandle createSession(String title) {
        navigationSerial.incrementAndGet();
        WorkspaceCtx ctx = ctxByName.get(currentWorkspaceName);
        if (ctx == null) return null; // 终审修复：deleteWorkspace 有运行中会话时 ctx 先移除、currentWorkspaceName 后台回退（≤5s 窗口），防 FX 线程 NPE
        ModelConfig mc = models.defaultModel();
        Session s = Session.create(ctx.workspace.workDir(), mc.modelName);
        s.modelDisplayName = mc.displayName;
        s.runtimeModelConfig = mc.copy();
        s.title = title;
        LlmClient llm = newSessionLlm(mc);
        SkillSet.Result sk = skillsOf(currentWorkspaceName);
        if (sk.warning != null) notifyError(sk.warning);
        String mdAbs = projectMdOf(currentWorkspaceName);
        String projSkills = projectSkillsDirOf(currentWorkspaceName);
        ContextManager cm = new ContextManager(mc.maxContextTokens, mc.compressThreshold,
                mc.keepRecentMessages, llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.COMPACTION),
                TokenCounter.estimate(new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        tmpDirOf(s.id).toString(), config.emptyOutputPlaceholder(), projSkills)
                        .build(sk.skills)));
        configureSafeContext(cm, mc, s);
        SessionController controller = new SessionController();
        // W14：新对话从项目默认的对话权限起步，之后各记各的
        s.conversationPermission = ctx.defaultConversationPermission;
        ConfirmGate gate = ctx.gateFor(s.id);
        applyConversationPermission(gate, s.conversationPermission);
        AgentLoop loop = new AgentLoop(llm, newRegistry(ctx, s),
                new SystemPromptBuilder(mdAbs, ctx.workspace.workDir(),
                        tmpDirOf(s.id).toString(), config.emptyOutputPlaceholder(), projSkills)
                        .setReplicaLayout(config.instructionsEnabled())
                        .setOutputStyleBody(outputStyleBody())           // §10.5 输出样式风格段
                        .setClarifyPolicy(config.intentClarifyPolicy())  // 三批 D1 澄清策略（默认 conservative）
                        .setToolUsageSection(config.instructionsEnabled()),  // D.4 工具总则（replica）
                gate, controller, cm, ctx.workspace, s);
        loop.emptyOutputPlaceholder = config.emptyOutputPlaceholder(); // 工具空输出占位开关注入
        loop.configureQaLedger(config.intentLedgerDedupe()); // 三批 D4 问题台账（默认去重）
        loop.configureIntentGuard(config.intentGuardMode(), config.intentGuardTimeoutMs()); // 路线图 T16 意图守卫（默认 OFF）
        loop.setAllSkills(sk.skills);   // 会话级快照：本会话独享、不可变
        applySkillEnhancements(loop, ctx); // §7.1：paths 条件激活拆分 + 内联 shell 三道检查通道 + fork/扩展开关
        loop.configureTaskBudget(config.taskContinuationWindows(), 0 /* no cumulative token cap, including restored tasks */);
        loop.setSessionStore(ctx.store); // 落盘接线：每轮/退出兜底落盘生效
        loop.setMessageCheckpointTracking(config.checkpointMessageLevel());
        loop.setGlobalMemoryRoot(jarDir);
        configureAgentRuntime(loop,ctx,s);
        followPluginSnapshot(() -> currentWorkspaceName, loop); // 插件启用 / 停用 / 重载：本会话下一轮起生效（W8）
        SessionHandle h = new SessionHandle(s.id, currentWorkspaceName, s, loop, controller,
                title, title == null, llm);
        controller.setExternalWaitListener(job->{h.externalJob=job;for(Listener listener:listeners)listener.onExternalWaitChanged(h,job);});
        controller.setAskStateListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String question) {
                h.askQuestion = question;
                h.askPending = question != null;
                notifyAskChanged(h, question != null);
            }
        });
        // 压缩状态接线：AgentLoop.onCompressingChanged → 控制器 → Listener（Task 4 MainWindow 显示指示器）
        controller.setCompressingStateListener(new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean compressing) {
                notifyCompressingChanged(h, compressing);
            }
        });
        // 瞬时错误重试进度转发（AgentLoop 长重试回调 → 指示器）
        controller.setRetryStateListener(new java.util.function.Consumer<RetryProgress>() {
            @Override public void accept(RetryProgress p) {
                notifyRetryProgress(h, p);
            }
        });
        // 上下文统计转发（AgentLoop 关键节点推送 → 环形进度圈）
        controller.setContextStatsListener(new java.util.function.Consumer<SessionController.ContextStat>() {
            @Override public void accept(SessionController.ContextStat s) {
                notifyContextStats(h, s.used, s.max);
            }
        });
        controller.setArtifactListener(new java.util.function.Consumer<String>() {
            @Override public void accept(String path) { notifyArtifactCreated(h, path); }
        });
        controller.setSteeringReceiptListener(receipt->notifySteeringReceiptChanged(h,receipt));
        controller.setIntentGuardListener(notice->notifyIntentGuardSuggested(h,notice));
        // 界面遥测转发（回合活动/内核相位 → 输入框上方状态条；纯展示，不参与任何判定）
        controller.setActivityListener(activity->notifyActivity(h,activity));
        controller.setPhaseListener(phase->notifyPhase(h,phase));
        controller.setOutputDeltaListener(delta->notifyOutputDelta(h,delta));
        ctx.sessions.add(h);
        synchronized(ctx.order){if (!ctx.order.isEmpty()) {
            ctx.order.add(0, h.id);
            saveSessionOrder(ctx);
        }}
        registerConnectedMcpTools(h); // 兜底：连接已完成场景（listener 遍历不到新建会话时）
        // 启动时插件就有没批准的 Hook / MCP：那时还没有会话，错误通知发不出去。在这里提示一次怎么批准
        if (approvalNoticePending && !pluginsAwaitingApproval.isEmpty()) {
            approvalNoticePending = false;
            h.controller.onSystem("插件 " + String.join("、", pluginsAwaitingApproval)
                    + " 声明了 Hook / MCP 等可执行能力，批准之前不会执行或连接。"
                    + "要启用：/plugin approve <插件名>（先列出它要执行什么再确认）；/plugin list 查看明细");
        }
        // 技能目录里带的脚本工具（W7）：没批准的不注册，在这里说明怎么批准
        String pendingSkillTools = registerSkillScriptTools(h);
        if (pendingSkillTools != null) h.controller.onSystem(pendingSkillTools);
        try {
            ctx.store.save(s); // 立即落盘（含空会话）
        } catch (Exception e) {
            notifyError("会话落盘失败: " + e.getMessage());
        }
        return h;
    }

    /**
     * 该空间当次配置解析出的技能快照（项目级覆盖同名内置）；扫描告警由调用方提示。
     * 空间级缓存：同一空间内创建/恢复多个会话、无会话时补全展示都只扫一次盘；
     * 配置变更（updateWorkspace/renameWorkspace/deleteWorkspace）时失效。
     */
    private SkillSet.Result skillsOf(String workspaceName) {
        SkillSet.Result hit = skillCache.get(workspaceName);
        if (hit != null) return hit;
        SkillSet.Result r = SkillSet.withExtra(
                skillSet.resolve(projectSkillsDirOf(workspaceName)), pluginSkills);
        skillCache.put(workspaceName, r);
        return r;
    }

    /** §7.2 插件运行时技能快照（loadPlugins 时刷新；null=无插件体系） */
    private volatile List<Skill> pluginSkills;
    private volatile List<com.minion.core.agent.AgentDefinitions.Definition> pluginAgents =
            Collections.emptyList();
    /** §7.2 插件命令快照（W6）：<插件>:<命令> 每次分发时读这里，所以重载对所有已打开的会话立即生效 */
    private volatile List<com.minion.core.plugins.PluginLoader.PluginCommand> pluginCommandsSnapshot =
            Collections.emptyList();
    /** §7.2 已批准的插件 hook（W6）：新会话装配时附上，重载时补给已打开的会话 */
    private volatile List<com.minion.core.hooks.HookSystem.PluginHook> pluginHooks =
            Collections.emptyList();
    /** §7.2 已批准的插件脚本工具（W7）：新会话装配时注册，重载时与各会话里的注册对齐（立即生效） */
    private volatile List<com.minion.core.plugins.ScriptToolDeclaration> pluginScriptTools = Collections.emptyList();
    /** §7.2 插件运行时（/plugin 处理与重载） */
    private volatile com.minion.core.plugins.PluginLoader pluginLoader;
    /** 最近一次装载的结果（/plugin list 读它，不重新扫盘） */
    private volatile com.minion.core.plugins.PluginLoader.Runtime pluginRuntime;
    /** 还有没批准的可执行能力的插件名（非空时，下一个新建的会话里提示一次怎么批准） */
    private volatile List<String> pluginsAwaitingApproval = Collections.emptyList();
    private volatile boolean approvalNoticePending;
    /** 当前插件快照（技能 + 子代理定义，带版本号，W8）：每次重载版本号加一，已打开的会话在下一轮开始前比对后刷新 */
    private final java.util.concurrent.atomic.AtomicReference<com.minion.core.agent.PluginRuntimeSnapshot> pluginSnapshot =
            new java.util.concurrent.atomic.AtomicReference<>(com.minion.core.agent.PluginRuntimeSnapshot.empty());

    /** 当前已启用插件的命令清单（补全弹层用） */
    public List<com.minion.core.plugins.PluginLoader.PluginCommand> pluginCommandsSnapshot() {
        return pluginCommandsSnapshot;
    }

    /**
     * §7.2 装载已启用插件（构造期与 /plugin reload 调用）：刷新技能 / 子代理 / 命令 / Hook 快照并失效技能缓存。
     * 技能与子代理定义换一份快照（版本号加一）：新会话按它装，已打开的会话在下一轮开始前自己跟上（W8）；
     * 命令每次分发时取、Hook 当场附到已打开的会话上、托管 MCP 与脚本工具当场登记、注销——这几类重载后对所有会话立即生效。
     * Hook / MCP 要先过 §10.9 信任复核（W6）：没批准的不执行、不连接，记在 Runtime.pendingTrust 里等 /plugin approve。
     * 返回这次的装载结果；装载本身失败返回 null。
     *
     * <p>分两步（2026-12-07 W9）：{@link #readPlugins()} 只扫盘、不碰会话，可以放后台线程；
     * {@link #applyPlugins} 才对各会话生效，要在界面线程上调用。
     */
    public com.minion.core.plugins.PluginLoader.Runtime loadPlugins() {
        return applyPlugins(readPlugins());
    }

    /** 一次装载的原始结果：{@link #readPlugins} 的产物，还没有对各会话生效 */
    private static final class PluginLoad {
        final com.minion.core.plugins.PluginLoader loader;
        final com.minion.core.plugins.PluginLoader.Runtime runtime;
        /** 装载本身失败时的原因（这时上面两个都是 null） */
        final String error;

        PluginLoad(com.minion.core.plugins.PluginLoader loader,
                   com.minion.core.plugins.PluginLoader.Runtime runtime, String error) {
            this.loader = loader;
            this.runtime = runtime;
            this.error = error;
        }
    }

    /** 扫盘装载已启用的插件：纯文件 I/O，不碰任何会话、不弹提示（设置页把它放在后台线程上跑，W9） */
    private PluginLoad readPlugins() {
        try {
            com.minion.core.plugins.PluginMarketplace marketplace =
                    new com.minion.core.plugins.PluginMarketplace(jarDir);
            com.minion.core.plugins.PluginInstaller installer =
                    new com.minion.core.plugins.PluginInstaller(jarDir, marketplace, config.pluginsRequireSignature());
            boolean review = config.trustStoreEnabled();
            // 与 MCP 闸门、IDE 桥接共用同一个信任库实例：各持一份内存副本时，后批准的会把别人批准的条目覆盖掉
            com.minion.core.plugins.PluginLoader loader = new com.minion.core.plugins.PluginLoader(
                    installer, review ? com.minion.core.security.ProjectTrustStore.shared(jarDir) : null, review);
            return new PluginLoad(loader, loader.loadEnabled(), null);
        } catch (Exception e) {
            return new PluginLoad(null, null, "插件装载失败: " + e.getMessage());
        }
    }

    /** 把一次装载的结果对各会话生效（刷新各份快照、失效技能缓存、补给 Hook / 托管 MCP / 脚本工具、提示没批准的项） */
    private com.minion.core.plugins.PluginLoader.Runtime applyPlugins(PluginLoad load) {
        if (load.error != null) {
            notifyError(load.error);
            return null;
        }
        com.minion.core.plugins.PluginLoader loader = load.loader;
        com.minion.core.plugins.PluginLoader.Runtime runtime = load.runtime;
        try {
            pluginSkills = runtime.skills.isEmpty()
                    ? null : new ArrayList<Skill>(runtime.skills);
            pluginAgents = new ArrayList<com.minion.core.agent.AgentDefinitions.Definition>(runtime.agents);
            pluginCommandsSnapshot = Collections.unmodifiableList(
                    new ArrayList<com.minion.core.plugins.PluginLoader.PluginCommand>(runtime.commands));
            pluginHooks = Collections.unmodifiableList(
                    new ArrayList<com.minion.core.hooks.HookSystem.PluginHook>(runtime.hooks));
            pluginScriptTools = Collections.unmodifiableList(
                    new ArrayList<com.minion.core.plugins.ScriptToolDeclaration>(runtime.tools));
            pluginLoader = loader;
            pluginRuntime = runtime;
            // 技能与子代理定义换了一版：已打开的会话下一轮开始前各自刷新（AgentLoop 比对版本号）
            pluginSnapshot.set(new com.minion.core.agent.PluginRuntimeSnapshot(pluginSnapshot.get().version + 1,
                    pluginSkills == null ? Collections.<Skill>emptyList() : pluginSkills, pluginAgents));
            java.util.Set<String> waiting = new java.util.LinkedHashSet<String>();
            for (com.minion.core.plugins.PluginLoader.Approval a : runtime.approvals)
                if (!a.approved && !com.minion.core.plugins.PluginLoader.Approval.KIND_PERMISSIONS.equals(a.kind))
                    waiting.add(a.plugin);
            if (!waiting.isEmpty() && !waiting.equals(new java.util.LinkedHashSet<String>(pluginsAwaitingApproval)))
                approvalNoticePending = true;   // 有新的待批准项：下一个新建的会话里提示一次
            pluginsAwaitingApproval = new ArrayList<String>(waiting);
            skillCache.clear();   // 快照失效：下一会话并入插件技能
            attachPluginHooksToAllSessions();
            syncManagedMcp(runtime.mcpServers);
            syncScriptTools();
            if (!runtime.trustNotices.isEmpty())
                notifyError("插件的可执行能力没有经过信任复核就启用了（trust.store.v2=false）: "
                        + runtime.trustNotices);
            if (!runtime.pendingTrust.isEmpty())
                notifyError("插件声明了 Hook / MCP，批准之前不会执行或连接: " + runtime.pendingTrust
                        + "；用 /plugin approve <插件名> 查看并批准");
            if (!runtime.unsupportedCapabilities.isEmpty())
                notifyError("插件包含当前不支持的声明（不会执行）: " + runtime.unsupportedCapabilities);
            if (!runtime.loadIssues.isEmpty())
                notifyError("插件装载时有条目被跳过: " + runtime.loadIssues);
            return runtime;
        } catch (Exception e) {
            notifyError("插件装载结果生效失败: " + e.getMessage());
            return null;
        }
    }

    // ==================== 设置页「插件与工具」的桥（2026-12-07 W9） ====================

    /**
     * 设置页「扩展插件包」区块用的桥：列插件、启停、装卸、回退、重载都从这里走，界面不直接碰安装器。
     * 每次调用给一份新的（设置窗每开一次拿一次；里面只有安装器记着「刚装的是谁」这一样状态）。
     */
    public com.minion.gui.plugin.PluginBridge pluginBridge() {
        return new SettingsPluginBridge();
    }

    private final class SettingsPluginBridge implements com.minion.gui.plugin.PluginBridge {
        private final com.minion.core.plugins.PluginMarketplace marketplace =
                new com.minion.core.plugins.PluginMarketplace(jarDir);
        private final com.minion.core.plugins.PluginInstaller installer =
                new com.minion.core.plugins.PluginInstaller(jarDir, marketplace, config.pluginsRequireSignature());
        /**
         * 启停 / 装卸 / 回退与 /plugin 命令走同一个门面。这里不接重载：界面在动作之后自己调 {@link #reload}，
         * 把「后台线程扫盘 + 界面线程生效」排好。命令那条路径的重载会另起线程弹聊天区的确认卡，不适合设置页
         * （设置页的审批弹窗归设置窗所有）。
         */
        private final com.minion.core.plugins.PluginControl control =
                new com.minion.core.plugins.PluginControl(installer, plugins);

        @Override public List<com.minion.gui.plugin.PluginBridge.Row> rows() {
            List<com.minion.core.plugins.PluginMarketplace.Source> markets = marketplace.known();
            List<com.minion.gui.plugin.PluginBridge.Row> out =
                    new ArrayList<com.minion.gui.plugin.PluginBridge.Row>();
            for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed()) {
                com.minion.gui.plugin.PluginBridge.Row row = new com.minion.gui.plugin.PluginBridge.Row();
                row.name = i.name;
                row.version = i.version;
                row.enabled = i.enabled;
                row.source = sourceOf(i, markets);
                com.minion.core.plugins.PluginInstaller.Health health = installer.health(i.name);
                row.healthy = health.healthy();
                row.health = health.healthy() ? "健康" : "异常：" + String.join("；", health.issues);
                row.canRollback = installer.hasEarlierVersion(i.name);
                row.contributions = declaredCapabilities(i.cacheDir);
                row.permissions = permissionSummaryOf(i.name, i.cacheDir);
                row.pending = pending(i.name);
                out.add(row);
            }
            return out;
        }

        @Override public List<com.minion.core.plugins.PluginMarketplace.Source> markets() {
            return marketplace.known();
        }

        @Override public List<com.minion.core.plugins.PluginManifest> marketPlugins(
                com.minion.core.plugins.PluginMarketplace.Source market) {
            return marketplace.listPlugins(market);
        }

        @Override public String addMarket(String name, String type, String location) {
            return marketplace.add(name, type, location);
        }

        @Override public String removeMarket(String name) { return marketplace.remove(name); }

        @Override public String updateMarket(String name) {
            String result = marketplace.update(name);
            // 原样带上的说明：已安装的插件不会自己跟到新版本（回退 / 卸载以已安装的那份为准）
            return result.startsWith("已更新") ? result + "（已安装的插件要用「安装」跟到新版本）" : result;
        }

        @Override public String enable(String plugin, boolean enabled) {
            return control.setEnabled(plugin, enabled);
        }

        @Override public String install(String nameOrArchive) { return control.install(nameOrArchive); }

        @Override public String lastInstalled() { return installer.lastInstalled(); }

        @Override public String uninstall(String plugin) { return control.uninstall(plugin); }

        @Override public String rollback(String plugin) { return control.rollback(plugin); }

        @Override public void reload(final Runnable done) {
            if (javafx.application.Platform.isFxApplicationThread()) {
                // 界面线程上调用的：挪到后台线程去扫盘，不在界面线程上读盘
                Thread worker = new Thread(new Runnable() {
                    @Override public void run() { reload(done); }
                }, "minion-plugin-reload");
                worker.setDaemon(true);
                worker.start();
                return;
            }
            final PluginLoad load = readPlugins();   // 扫盘在调用线程上
            javafx.application.Platform.runLater(new Runnable() {
                @Override public void run() {
                    applyPlugins(load);
                    if (done != null) done.run();
                }
            });
        }

        @Override public int pending(String plugin) {
            com.minion.core.plugins.PluginLoader.Runtime runtime = pluginRuntime;
            return runtime == null ? 0 : runtime.pendingApprovalsOf(plugin).size();
        }

        @Override public String approvalText(String plugin) {
            com.minion.core.plugins.PluginLoader.Runtime runtime = pluginRuntime;
            return approvalMessage(plugin, runtime == null
                    ? Collections.<com.minion.core.plugins.PluginLoader.Approval>emptyList()
                    : runtime.pendingApprovalsOf(plugin));
        }

        @Override public String approve(String plugin) {
            com.minion.core.plugins.PluginLoader.Runtime runtime = pluginRuntime;
            List<com.minion.core.plugins.PluginLoader.Approval> pending =
                    runtime == null ? Collections.<com.minion.core.plugins.PluginLoader.Approval>emptyList()
                            : runtime.pendingApprovalsOf(plugin);
            if (pending.isEmpty()) return "插件 " + plugin + " 没有待批准的权限声明或可执行能力";
            com.minion.core.security.ProjectTrustStore store = com.minion.core.security.ProjectTrustStore.shared(jarDir);
            for (com.minion.core.plugins.PluginLoader.Approval a : pending) store.approve(a.spec);
            return "已批准插件 " + plugin + " 的 " + pending.size() + " 项权限声明 / 可执行能力（指纹已落盘；命令、参数、"
                    + "环境变量、脚本内容任何一项再变化都要重新批准）";
        }

        @Override public String detail(String plugin) {
            com.minion.gui.plugin.PluginBridge.Row row = null;
            Path cacheDir = null;
            for (com.minion.gui.plugin.PluginBridge.Row r : rows()) if (r.name.equals(plugin)) row = r;
            for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed())
                if (i.name.equals(plugin)) cacheDir = i.cacheDir;
            if (row == null || cacheDir == null) return installer.health(plugin).text();
            StringBuilder sb = new StringBuilder();
            sb.append("插件: ").append(row.name).append(" ").append(row.version)
                    .append("（来源：").append(row.source).append("）\n");
            sb.append("状态: ").append(row.enabled ? "已启用" : "已停用")
                    .append("；健康检查：").append(row.health).append('\n');
            sb.append("贡献: ").append(row.contributions.isEmpty() ? "（没有技能 / 子代理 / 命令 / 工具 / Hook / MCP）"
                    : row.contributions).append('\n');
            sb.append("权限声明: ").append(row.permissions.isEmpty() ? "（没有声明 permissions）" : row.permissions)
                    .append('\n');
            com.minion.core.plugins.PluginLoader.Runtime runtime = pluginRuntime;
            List<com.minion.core.plugins.PluginLoader.Approval> approvals = runtime == null
                    ? Collections.<com.minion.core.plugins.PluginLoader.Approval>emptyList() : approvalsOf(runtime, plugin);
            if (approvals.isEmpty()) {
                sb.append("可执行能力: ").append(row.enabled
                        ? "没有声明脚本工具 / Hook / MCP" : "插件未启用；启用后在这里逐项列出要执行什么，批准之后才会执行")
                        .append('\n');
            } else {
                sb.append("可执行能力（逐项的批准状态）:\n");
                for (com.minion.core.plugins.PluginLoader.Approval a : approvals)
                    sb.append("  [").append(a.approved ? "已批准" : "未获批准").append("] ")
                            .append(a.label).append(" — ").append(a.detail).append('\n');
            }
            try {
                com.minion.core.plugins.PluginManifest manifest = com.minion.core.plugins.PluginManifest.load(cacheDir);
                sb.append("依赖: ");
                if (manifest.dependencies.isEmpty()) sb.append("（无）");
                for (Map.Entry<String, String> dependency : manifest.dependencies.entrySet())
                    sb.append(dependency.getKey()).append(' ').append(dependency.getValue())
                            .append("（").append(dependencyState(dependency.getKey())).append("）、");
                sb.append('\n');
                StringBuilder dependents = new StringBuilder();
                for (com.minion.core.plugins.PluginInstaller.Installed other : installer.installed()) {
                    if (other.name.equals(plugin)) continue;
                    try {
                        if (com.minion.core.plugins.PluginManifest.load(other.cacheDir).dependencies.containsKey(plugin))
                            dependents.append(other.name).append('（')
                                    .append(other.enabled ? "已启用" : "已停用").append("）、");
                    } catch (Exception unreadable) { /* 别人的清单读不了：不算它 */ }
                }
                sb.append("被依赖: ").append(dependents.length() == 0
                        ? "（没有已安装的插件依赖它）" : dependents.toString()).append('\n');
            } catch (Exception unreadable) {
                sb.append("依赖: 清单读不了（").append(unreadable.getMessage()).append("）\n");
            }
            sb.append("缓存目录: ").append(cacheDir);
            return sb.toString().replaceAll("、\n", "\n");
        }

        /** 一个依赖现在装没装、启没启用（版本合不合要求由健康检查一栏说明） */
        private String dependencyState(String name) {
            for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed())
                if (i.name.equals(name)) return i.version + (i.enabled ? "，已启用" : "，已停用");
            return "未安装";
        }

        /**
         * 来源一栏：离线包导入的写 ZIP；从登记的市场装的按市场类型写。安装记录里存的是市场目录的名字
         * （缓存子目录用它），不一定是登记时的名字——所以先按名字对，再按目录名的最后一段对
         */
        private String sourceOf(com.minion.core.plugins.PluginInstaller.Installed installed,
                List<com.minion.core.plugins.PluginMarketplace.Source> markets) {
            if (com.minion.core.plugins.PluginInstaller.ARCHIVE_MARKET.equals(installed.market)) return "ZIP";
            for (com.minion.core.plugins.PluginMarketplace.Source s : markets)
                if (s.name.equals(installed.market)) return typeLabel(s);
            for (com.minion.core.plugins.PluginMarketplace.Source s : markets)
                if (lastSegment(s.dir == null ? s.location : s.dir.toString()).equals(installed.market))
                    return typeLabel(s);
            return installed.market == null ? "本地" : installed.market;
        }

        private String typeLabel(com.minion.core.plugins.PluginMarketplace.Source source) {
            return "git".equals(source.type) ? "内网 Git" : "directory".equals(source.type) ? "本地目录" : source.type;
        }

        private String lastSegment(String path) {
            int cut = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            return cut < 0 ? path : path.substring(cut + 1);
        }

        /** 权限声明的摘要；没声明 = 空串。已启用的写批准状态；没启用的说明启用时要先批准 */
        private String permissionSummaryOf(String plugin, Path cacheDir) {
            com.minion.core.plugins.PluginLoader.Runtime runtime = pluginRuntime;
            com.minion.core.plugins.PluginLoader.Approval approved = runtime == null ? null : runtime.permissionsOf(plugin);
            if (approved != null) return approved.detail + "（" + (approved.approved ? "已批准" : "未获批准") + "）";
            try {
                com.minion.core.plugins.PluginPermissions permissions =
                        com.minion.core.plugins.PluginPermissions.parse(
                                com.minion.core.plugins.PluginManifest.load(cacheDir).permissions);
                return permissions == null ? "" : permissions.summary() + "（插件未启用；启用时要先批准）";
            } catch (Exception unreadable) {
                return "声明读不了: " + unreadable.getMessage();
            }
        }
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
    private static int countBySuffix(Path dir, String suffix, boolean skillToolDirs) {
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

    private static void badge(StringBuilder sb, String label, int count) {
        if (count <= 0) return;
        if (sb.length() > 0) sb.append('、');
        sb.append(label).append(' ').append(count);
    }

    /** 把已批准的插件 hook 附到所有已打开的会话上（清单变了就整体替换；正在执行的那一次跑完为止） */
    private void attachPluginHooksToAllSessions() {
        final List<com.minion.core.hooks.HookSystem.PluginHook> hooks = pluginHooks;
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                h.loop.ccHookSystem().attachPluginHooks(hooks);
            }
        }
    }

    /**
     * 让 McpManager 里的托管服务器与装载结果一致（W6）：复核通过的登记并连接；上次登记过、这次不在清单里的
     * （插件停用 / 卸载 / 批准被撤销 / 脚本变了）断开连接回收子进程，并把它的工具从所有会话摘掉。
     */
    private void syncManagedMcp(List<com.minion.core.plugins.PluginLoader.ManagedMcp> approved) {
        if (mcp == null) return;
        java.util.Set<String> keep = new java.util.HashSet<String>();
        for (com.minion.core.plugins.PluginLoader.ManagedMcp m : approved) {
            keep.add(m.server.name);
            String problem = mcp.registerManaged(m.server, m.spec, m.trustStore, m.permissionSpec);
            if (problem != null) {
                notifyError("插件的 MCP 服务没有登记: " + problem);
                continue;
            }
            mcp.ensureConnectedAsync(m.server.name);   // 幂等：已连接 / 连接中不动；连上后监听器把工具补进各会话
        }
        for (McpServer s : mcp.allServers()) {
            if (!s.name.startsWith(McpManager.MANAGED_PREFIX) || keep.contains(s.name)) continue;
            if (mcp.unregisterManaged(s.name)) removeMcpToolsFromAllSessions(s.name);
        }
    }

    /** 某个 MCP 服务器的工具从所有已打开的会话里摘掉（服务器已注销：留着的话模型看到的工具点下去只会报错） */
    private void removeMcpToolsFromAllSessions(String serverName) {
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                ToolRegistry registry = h.loop.registry();
                for (Tool tool : registry.all())
                    if (tool instanceof McpProxyTool && serverName.equals(((McpProxyTool) tool).serverName()))
                        registry.remove(tool.name());
            }
        }
    }

    // ==================== 声明式脚本工具（2026-12-07 W7） ====================

    /** 插件与技能脚本工具的信任库（jar 目录的用户级库）；null = 信任复核已关闭（trust.store.v2=false） */
    private com.minion.core.security.ProjectTrustStore scriptTrustStore() {
        return config.trustStoreEnabled() ? com.minion.core.security.ProjectTrustStore.shared(jarDir) : null;
    }

    private com.minion.core.plugins.ScriptToolRunner scriptRunner() {
        return new com.minion.core.plugins.ScriptToolRunner(new PythonRuntime(config.pythonPath()), BashTool::findGitBashPublic);
    }

    /** 给一份注册表装上脚本工具（调用方已确认它们获批）。同名位置上已是别的工具（内置 / MCP）时不覆盖，记日志 */
    private void registerScriptTools(ToolRegistry registry,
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
                    config.pluginsScriptToolsReadOnlySkipConfirm(), runner, workspace, tmpDir));
        }
    }

    /** 已批准的插件脚本工具与各会话里的注册保持一致：批准的补进所有已打开的会话，不再批准的（撤销 / 停用 / 脚本变了）摘掉 */
    private void syncScriptTools() {
        java.util.Set<String> keep = new java.util.HashSet<String>();
        for (com.minion.core.plugins.ScriptToolDeclaration d : pluginScriptTools) keep.add(d.toolName);
        for (WorkspaceCtx ctx : ctxByName.values())
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                ToolRegistry registry = h.loop.registry();
                for (Tool tool : registry.all())
                    if (tool instanceof com.minion.core.plugins.ScriptPluginTool
                            && com.minion.core.plugins.ScriptToolDeclaration.KIND_PLUGIN.equals(
                                    ((com.minion.core.plugins.ScriptPluginTool) tool).declaration().kind)
                            && !keep.contains(tool.name()))
                        registry.remove(tool.name());
                registerScriptTools(registry, pluginScriptTools, h.loop.workspace(), tmpDirOf(h.id));
            }
    }

    /** 一份技能表里带脚本工具声明的技能（项目 / 内置来源；插件技能的随插件批准） */
    private static List<Skill> skillsWithTools(List<Skill> skills) {
        List<Skill> out = new ArrayList<Skill>();
        java.util.Set<Path> seen = new java.util.HashSet<Path>();
        for (Skill skill : skills) {
            if (skill.file == null || Skill.SOURCE_PLUGIN.equals(skill.source)) continue;
            Path dir = Paths.get(skill.file).toAbsolutePath().normalize().getParent();
            if (dir != null && Files.isDirectory(dir.resolve("tools")) && seen.add(dir)) out.add(skill);
        }
        return out;
    }

    /** 技能目录 tools/ 下的脚本工具声明；坏声明只跳过自己，问题记进 issues */
    private static List<com.minion.core.plugins.ScriptToolDeclaration> skillTools(Skill skill, List<String> issues) {
        Path dir = Paths.get(skill.file).toAbsolutePath().normalize().getParent();
        return com.minion.core.plugins.ScriptToolDeclaration.loadTools(dir,
                com.minion.core.plugins.ScriptToolDeclaration.KIND_SKILL, skill.name, "user", issues);
    }

    /**
     * 给会话装上技能目录里的脚本工具：没批准的不注册，返回一句「怎么批准」的提示（没有待批准的返回 null）。
     * 批准一律落 jar 目录的用户级信任库——不落项目目录，仓库里带一份 trust.json 不能预先批准代码。
     * 技能是会话级快照，所以只在建会话时装；批准之后由 registerSkillToolsToAllSessions 补进已打开的会话。
     * 信任复核关掉时照常注册，但同样提示一句（与插件的 trustNotices 同口径），不悄悄启用。
     */
    private String registerSkillScriptTools(SessionHandle h) {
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
                if (trust == null || (spec != null && trust.isTrusted(spec))) {
                    if (runner == null) runner = scriptRunner();
                    h.loop.registry().register(new com.minion.core.plugins.ScriptPluginTool(d, trust,
                            config.pluginsScriptToolsReadOnlySkipConfirm(), runner, h.loop.workspace(), tmpDirOf(h.id)));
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
    private void registerSkillToolsToAllSessions(String skillName) {
        com.minion.core.security.ProjectTrustStore trust = scriptTrustStore();
        if (trust == null) return;
        for (WorkspaceCtx ctx : ctxByName.values())
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded() || h.loop == null) continue;
                List<com.minion.core.plugins.ScriptToolDeclaration> approved =
                        new ArrayList<com.minion.core.plugins.ScriptToolDeclaration>();
                for (Skill skill : skillsWithTools(h.loop.allSkills()))
                    if (skill.name.equalsIgnoreCase(skillName))
                        for (com.minion.core.plugins.ScriptToolDeclaration d : skillTools(skill, new ArrayList<String>()))
                            if (trust.isTrusted(d.spec())) approved.add(d);
                registerScriptTools(h.loop.registry(), approved, h.loop.workspace(), tmpDirOf(h.id));
            }
    }

    /** 某个技能的脚本工具从所有会话里摘掉（批准被撤销：留着的话模型点下去只会被拒绝） */
    private void removeSkillToolsFromAllSessions(String skillName) {
        for (WorkspaceCtx ctx : ctxByName.values())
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
    private String skillToolsListing() {
        List<Skill> skills = skillsWithTools(skillsOf(currentWorkspaceName).skills);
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
    private String skillToolsCommand(String skillName, boolean approve) {
        Skill skill = null;
        for (Skill s : skillsOf(currentWorkspaceName).skills) if (s.name.equalsIgnoreCase(skillName)) skill = s;
        if (skill == null) return "当前空间没有名为 " + skillName + " 的技能；/skills 查看技能";
        if (Skill.SOURCE_PLUGIN.equals(skill.source))
            return "技能 " + skillName + " 来自插件，它的脚本工具随插件一起批准：/plugin approve <插件名>";
        if (!Files.isDirectory(Paths.get(skill.file).toAbsolutePath().normalize().getParent().resolve("tools")))
            return "技能 " + skillName + " 没有声明脚本工具（技能目录下没有 tools 目录）";
        List<String> issues = new ArrayList<String>();
        List<com.minion.core.plugins.ScriptToolDeclaration> declarations = skillTools(skill, issues);
        String problems = issues.isEmpty() ? "" : "\n有声明不可用: " + String.join("；", issues);
        com.minion.core.security.ProjectTrustStore store = com.minion.core.security.ProjectTrustStore.shared(jarDir);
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
        if (!config.trustStoreEnabled())
            return "信任复核已关闭（trust.store.v2=false），脚本工具不需要批准" + problems;
        List<com.minion.core.plugins.PluginLoader.Approval> all = new ArrayList<com.minion.core.plugins.PluginLoader.Approval>();
        final List<com.minion.core.plugins.PluginLoader.Approval> pending =
                new ArrayList<com.minion.core.plugins.PluginLoader.Approval>();
        for (final com.minion.core.plugins.ScriptToolDeclaration d : declarations) {
            com.minion.core.security.TrustedExecutable spec = d.spec();
            boolean approved = spec != null && store.isTrusted(spec);
            com.minion.core.plugins.PluginLoader.Approval a = com.minion.core.plugins.PluginLoader.Approval.of(key,
                    com.minion.core.plugins.PluginLoader.Approval.KIND_TOOL, "脚本工具 " + d.toolName,
                    com.minion.core.plugins.PluginLoader.scriptToolDetail(d, spec == null ? 1 : spec.referencedScripts.size()),
                    spec, approved);
            (approved ? all : pending).add(a);
        }
        if (pending.isEmpty()) return "技能 " + skillName + " 的脚本工具都已批准：\n" + approvalLines(all)
                + "\n要撤销用 /plugin revoke " + key + problems;
        askApprovalInBackground(key, pending, store, "技能 " + skillName, new ApprovalAction() {
            @Override public String run() {
                registerSkillToolsToAllSessions(skillName);
                return "，已注册进各会话";
            }
        });
        return "技能 " + skillName + " 有 " + pending.size() + " 项脚本工具等待批准：\n" + approvalLines(pending) + "\n" + problems;
    }

    /** §10.7 后台账本只读访问（任务面板/停止；null=无该会话注册表） */
    public com.minion.core.agent.RuntimeJobRegistry backgroundRegistryOf(String sessionId) {
        SessionHandle h=sessionById(sessionId);
        return h==null||h.loop==null?null:h.loop.peekRuntimeJobs();
    }

    /** §10.7 停止后台任务（按账本 job.kind 分发；不触发 ProcessTool 惰性自建） */
    public String stopBackgroundTask(String sessionId, String jobId) {
        SessionHandle h=sessionById(sessionId);
        return h==null||h.loop==null?"无该会话的运行账本":h.loop.stopRuntimeJob(jobId);
    }

    private SessionHandle sessionById(String sessionId){
        if(sessionId==null)return null;
        for(WorkspaceCtx ctx:ctxByName.values())
            for(SessionHandle h:ctx.sessions)if(sessionId.equals(h.id))return h;
        return null;
    }

    /**
     * §3.7 二期 MCP prompts 命名空间命令：/{server}:{prompt} [参数] → 取提示展开为
     * prompt 发送（send 路径走完整管线）。返回 null=非 prompt 命令（含 server 前缀
     * 防命令冲突；找不到对应 server/prompt 时返回错误文本不静默）。
     */
    private String dispatchMcpPrompt(SessionHandle h, String rest) {
        if (mcp == null) return null;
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
        for (McpServer s : mcp.allServers()) if (s.name.equals(server)) knownServer = true;
        if (!knownServer)
            return "没有名为 " + server + " 的 MCP 服务器，也不是已启用插件提供的命令（" + key + "）："
                    + "/plugin list 查看已启用的插件，/mcp 查看 MCP 服务器";
        try {
            java.util.Map<String, Object> arguments = new java.util.LinkedHashMap<String, Object>();
            if (!args.isEmpty()) arguments.put("input", args);
            String expanded = mcp.getPrompt(server, prompt, arguments);
            send(h, expanded);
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
                new com.minion.core.plugins.PluginMarketplace(jarDir);
        com.minion.core.plugins.PluginInstaller installer =
                new com.minion.core.plugins.PluginInstaller(jarDir, marketplace, config.pluginsRequireSignature());
        // 统一门面（W8）：内置工具插件与包插件的启停 / 装卸 / 回退 / 健康检查都从这里走，状态一变就重载。
        // 刚启用的插件要是带着没批准的 Hook / MCP，另起线程弹确认（界面线程上等不了确认卡）
        com.minion.core.plugins.PluginControl control = new com.minion.core.plugins.PluginControl(installer, plugins)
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
                return skillToolsCommand(parts[2].substring(
                        com.minion.core.plugins.ScriptToolDeclaration.SKILL_KEY_PREFIX.length()), approve);
            return approve ? approvePlugin(parts[2], installer) : revokePlugin(parts[2], installer);
        }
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
            com.minion.core.plugins.PluginLoader.Runtime runtime = pluginRuntime;
            for (com.minion.core.plugins.PluginInstaller.Installed i : all) {
                out.append(String.format("%n  包 %s %s", installer.health(i.name).text(), i.cacheDir));
                if (runtime != null && i.enabled) out.append(contributionsOf(runtime, i.name, i.cacheDir));
            }
            out.append(String.format("%n本地市场："));
            out.append(skillToolsListing());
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
        return "用法: /plugin [list|health [名]|install <名|包.zip>|uninstall|enable|disable|rollback|approve|revoke|market ...]；"
                + "install 的参数是一个 .zip 文件时按离线包导入（离线市场没有登记也能装）；另见 /reload-plugins";
    }

    /** 重载结果的数字说明（/plugin reload 与各变更命令共用） */
    private static String reloadSummary(com.minion.core.plugins.PluginLoader.Runtime runtime) {
        StringBuilder sb = new StringBuilder("技能 " + runtime.skills.size() + "、子代理 " + runtime.agents.size()
                + "、命令 " + runtime.commands.size() + "、已批准的 Hook " + runtime.hooks.size()
                + "、已批准的 MCP 服务 " + runtime.mcpServers.size());
        if (!runtime.tools.isEmpty()) sb.append("、已批准的脚本工具 ").append(runtime.tools.size());
        if (!runtime.pendingTrust.isEmpty()) sb.append("；另有 ").append(runtime.pendingTrust.size())
                .append(" 项权限声明 / Hook / MCP / 脚本工具未获批准，不会执行（/plugin list 查看，/plugin approve <名> 批准）");
        sb.append("。命令、Hook、MCP、脚本工具对已打开的会话立即生效；技能与子代理定义从各会话的下一轮起生效");
        return sb.toString();
    }

    /** 装了 / 启停 / 回退之后重载，返回一句结果；刚启用的插件带着没批准的 Hook / MCP 时另起线程弹确认 */
    private String reloadAfterChange(String focusPlugin) {
        com.minion.core.plugins.PluginLoader.Runtime runtime = loadPlugins();
        if (runtime == null) return "；插件重载失败，详见错误提示";
        StringBuilder sb = new StringBuilder("；已重载：").append(reloadSummary(runtime));
        if (focusPlugin != null) sb.append(requestApprovalInBackground(focusPlugin, runtime));
        return sb.toString();
    }

    /** 刚启用的插件有没批准的可执行能力时，另起线程弹确认，返回一句说明；没有就返回空串 */
    private String requestApprovalInBackground(String plugin, com.minion.core.plugins.PluginLoader.Runtime runtime) {
        return askApprovalInBackground(plugin, runtime.pendingApprovalsOf(plugin),
                com.minion.core.security.ProjectTrustStore.shared(jarDir), "插件 " + plugin, new ApprovalAction() {
                    @Override public String run() {
                        com.minion.core.plugins.PluginLoader.Runtime reloaded = loadPlugins();
                        return reloaded == null ? "；重载失败，详见错误提示" : "，已生效";
                    }
                });
    }

    /** 批准之后要做的事；返回一句附加说明（可空） */
    private interface ApprovalAction { String run(); }

    /**
     * 另起线程弹确认（界面线程上等不了确认卡）：批准则把这几项的指纹写进信任库、再做后续动作；拒绝则原样保持阻止。
     * 结果回到当前会话的系统行。返回一句说明，没有待批准项返回空串。
     *
     * @param key 批准命令里怎么写它：插件名，或 skill:&lt;技能名&gt;
     */
    private String askApprovalInBackground(final String key,
            final List<com.minion.core.plugins.PluginLoader.Approval> pending,
            final com.minion.core.security.ProjectTrustStore store, final String subject, final ApprovalAction afterApprove) {
        if (pending.isEmpty()) return "";
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                String outcome = approveExecutables(key, subject, pending, store, afterApprove);
                SessionHandle view = currentSession;
                if (view != null && view.isLoaded()) view.controller.onSystem(outcome);
                else notifyError(outcome);
            }
        }, "minion-plugin-approve-" + key.replace(':', '-'));
        t.setDaemon(true);
        t.start();
        return "；它的 " + pending.size() + " 项可执行能力正在请求批准，批准之前不会执行";
    }

    /** 确认后把这几项的指纹落进信任库再做后续动作；拒绝则原样保持阻止 */
    private String approveExecutables(String key, String subject, List<com.minion.core.plugins.PluginLoader.Approval> approvals,
            com.minion.core.security.ProjectTrustStore store, ApprovalAction afterApprove) {
        if (confirmUi.ask(approvalMessage(key, approvals)) != ConfirmUi.Decision.APPROVE)
            return "没有批准：" + subject + " 的 " + approvals.size() + " 项可执行能力不会执行或连接。"
                    + "以后要启用用 /plugin approve " + key;
        for (com.minion.core.plugins.PluginLoader.Approval a : approvals) store.approve(a.spec);
        String note = afterApprove == null ? null : afterApprove.run();
        return "已批准" + subject + " 的 " + approvals.size() + " 项可执行能力（指纹已落盘；命令、参数、环境变量、"
                + "脚本内容任何一项再变化都要重新批准）" + (note == null ? "" : note);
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

    /** /plugin approve <名>：列出它等待批准的能力并另起线程弹确认（界面线程上等不了确认卡） */
    private String approvePlugin(String pluginName, com.minion.core.plugins.PluginInstaller installer) {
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

    /** /plugin revoke <名>：撤掉对它 Hook / MCP 的批准并重载（它们随即停止执行、断开连接） */
    private String revokePlugin(String pluginName, com.minion.core.plugins.PluginInstaller installer) {
        com.minion.core.security.ProjectTrustStore store = com.minion.core.security.ProjectTrustStore.shared(jarDir);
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

    private static List<com.minion.core.plugins.PluginLoader.Approval> approvalsOf(
            com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin) {
        List<com.minion.core.plugins.PluginLoader.Approval> out = new ArrayList<com.minion.core.plugins.PluginLoader.Approval>();
        for (com.minion.core.plugins.PluginLoader.Approval a : runtime.approvals) if (a.plugin.equals(plugin)) out.add(a);
        return out;
    }

    private static String approvalLines(List<com.minion.core.plugins.PluginLoader.Approval> approvals) {
        StringBuilder sb = new StringBuilder();
        for (com.minion.core.plugins.PluginLoader.Approval a : approvals)
            sb.append("  ").append(a.label).append(" — ").append(a.detail).append('\n');
        return sb.toString().replaceAll("\\n$", "");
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

    /** 项目级技能目录绝对路径（相对写法按该空间项目路径解析）；未配置 → null */
    private String projectSkillsDirOf(String workspaceName) {
        return WorkspacePaths.projectSkillsDir(workspaces.get(workspaceName));
    }

    /** 项目主说明文件绝对路径；取代原先按进程 cwd 解析的 projectMdPath（跨空间串台根因） */
    private String projectMdOf(String workspaceName) {
        return WorkspacePaths.projectMd(workspaces.get(workspaceName));
    }

    /** 当前应展示的技能清单：激活会话用其快照；无会话则按当前空间实算 */
    public List<Skill> currentSkills() {
        if (currentSession != null) return currentSession.loop.allSkills();
        return skillsOf(currentWorkspaceName).skills;
    }

    public com.minion.core.team.TeammateRunner teamRunner() {
        WorkspaceCtx ctx=ctxByName.get(currentWorkspaceName);
        return ctx==null?null:teamRunnerFor(ctx);
    }

    private com.minion.core.team.TeammateRunner teamRunnerFor(WorkspaceCtx ctx) {
        return teamRunners.computeIfAbsent(ctx.name,n -> {
            final String ideKey = ideBridgeKey(Paths.get(ctx.workspace.workDir()));
            return new com.minion.core.team.TeammateRunner(ctx.workspace.workDir(),config,
                        () -> models.defaultModel() == null ? null : models.defaultModel().copy(),
                        mc -> newLlm(mc),
                        () -> {
                            SessionHandle h=currentSession();
                            return h==null||h.loop==null?com.minion.core.agent.AgentRunBudget.unlimited():h.loop.runBudget;
                        },
                        // W13：团队成员需要用户决定的操作（比如跑构建）带着「团队成员:…」来源冒泡到主界面
                        () -> new com.minion.core.bridge.IdeConfirmUi(confirmUi,
                                () -> com.minion.core.bridge.IdeConfirmUi.channel(ideBridges.get(ideKey))));
        });
    }

    public Path teamsRoot() {
        WorkspaceCtx ctx=ctxByName.get(currentWorkspaceName);
        return ctx==null?null:com.minion.core.team.TeamTools.teamsRoot(ctx.workspace.workDir());
    }

    public List<String> teamPresetNames() { return com.minion.core.team.TeamPresets.names(); }
    public List<String> teamRoles(String preset) { return com.minion.core.team.TeamPresets.roles(preset); }

    public String startTeamPreset(String team,String preset) {
        WorkspaceCtx ctx=ctxByName.get(currentWorkspaceName);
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
        WorkspaceCtx ctx=ctxByName.get(currentWorkspaceName);
        if(ctx==null)return "当前没有可用工作区";
        teamRunnerFor(ctx).stopTeam(team);
        return "团队 "+team+" 已停止";
    }

    /** 新建 LlmClient（模型配置工厂；GUI 弹窗切模型也用它） */
    public LlmClient newLlm(ModelConfig mc) {
        return new DeepSeekClient(mc.url, mc.apiKey, mc.modelName,
                mc.thinking, mc.reasoningEffort, mc.provider, mc.maxOutputTokens, mc.sessionId);
    }

    /**
     * Parent-session client with optional, lazy side-query routes. Child/team factories keep
     * using newLlm directly so an auxiliary role can never recursively create another router.
     */
    private LlmClient newSessionLlm(ModelConfig mc) {
        LlmClient primary = newLlm(mc);
        Map<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory> routes =
                new LinkedHashMap<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory>();
        addModelRoleRoute(routes, com.minion.core.llm.RoleRoutedLlmClient.TITLE, mc);
        addModelRoleRoute(routes, com.minion.core.llm.RoleRoutedLlmClient.COMPACTION, mc);
        addModelRoleRoute(routes, com.minion.core.llm.RoleRoutedLlmClient.REVIEW, mc);
        return routes.isEmpty() ? primary : new com.minion.core.llm.RoleRoutedLlmClient(primary, routes);
    }

    private void addModelRoleRoute(
            Map<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory> routes,
            String role, ModelConfig primary) {
        String configured = config.get("model.role." + role, "");
        if (configured == null || configured.trim().isEmpty()) return;
        ModelConfig selected = models.get(configured.trim());
        if (selected == null) for (ModelConfig candidate : models.list())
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
            @Override public LlmClient create() { return newLlm(roleConfig); }
        });
    }

    /** Display name for independent code review; null means inherit the parent model. */
    private String reviewModelDisplay() {
        String configured = config.get("model.role.review", "");
        if (configured == null || configured.trim().isEmpty()) return null;
        ModelConfig selected = models.get(configured.trim());
        if (selected == null) for (ModelConfig candidate : models.list())
            if (candidate.displayName != null && candidate.displayName.equalsIgnoreCase(configured.trim()))
                return candidate.displayName;
        return selected == null ? null : selected.displayName;
    }

    /** §13.3 /stats：本地使用统计（会话数/消息数/token 累计，数据源当前空间已装载会话 +
     * UsageTracker），快照持久化 {jarDir}/.minion/stats.json（覆盖写，含生成时间）。
     */
    /** §9.3 Rewind 选择器公共入口（双击 Esc 打开）：列可回退点 */
    public String rewindListFor(Session s) { return rewindList(s); }

    /** §9.3 Rewind 选择器公共入口：按 eventId+mode 回退（rewind 前自动建恢复点） */
    public String rewindExecuteFor(Session s, String eventId, String mode) {
        return rewindExecute(s, eventId, mode);
    }

    /** /rewind 消息清单（§9.3）：最近 10 条带 eventId 的用户消息 */
    private String rewindList(Session s) {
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

    /** /rewind：统一预检、代码恢复、持久对话替换；任何代码冲突都不会截断对话。 */
    private String rewindExecute(Session s, String eventId, String mode) {
        if (!java.util.Arrays.asList("conversation", "summarize", "code", "both").contains(mode))
            return "mode 只支持 conversation/summarize/code/both";
        SessionHandle h = handleOf(s);
        if (h != null && h.running) return "会话正在运行，暂停后再回退；未做任何改动";
        try {
            WorkspaceCtx ctx = h == null ? null : ctxByName.get(h.workspaceName);
            com.minion.core.checkpoint.MessageRewindService svc =
                    new com.minion.core.checkpoint.MessageRewindService(Paths.get(s.workDir), s.id);
            com.minion.core.checkpoint.MessageRewindService.Result r =
                    svc.rewind(s, eventId, mode, ctx == null ? null : ctx.store);
            if (r.ok && h != null) {
                h.controller.replayHistory(s.messages);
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

    private SessionHandle handleOf(Session s) {
        for (WorkspaceCtx ctx : ctxByName.values())
            for (SessionHandle h : ctx.sessions)
                if (h.session == s) return h;
        return null;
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
            java.nio.file.Path rg = jarDir.resolve("ripgrep").resolve("rg.exe");
            return java.nio.file.Files.isRegularFile(rg) ? rg.toString() : "[提示] 未随包（Grep 回退 Java 实现）";
        });
        check(out, "密钥存储", () -> java.nio.file.Files
                .isRegularFile(jarDir.resolve(".minion").resolve("master.key"))
                ? "v2 master.key 存在" : "未初始化（首次 set 时生成）");
        check(out, "凭据引用", () -> {
            // 2026-12-07 W4：tools.json / mcp.json 里的 secret: 引用解不开时，对应密码在内存里是空的，连接会失败
            if (!config.credentialsProtect())
                return "已关闭（credentials.protect=false）：凭据明文保存在 tools.json / mcp.json";
            java.util.List<String> problems = new java.util.ArrayList<String>();
            if (plugins != null) {
                String warning = plugins.store().credentialWarning();
                if (warning != null) problems.add("tools.json：" + warning);
            }
            if (mcp != null) {
                String warning = mcp.credentialWarning();
                if (warning != null) problems.add("mcp.json：" + warning);
            }
            return problems.isEmpty() ? "无解不开的凭据" : "[警告] " + String.join("；", problems);
        });
        check(out, "未知配置键", () -> {
            java.util.Set<String> unknown = new java.util.LinkedHashSet<String>();
            for (String key : config.keysWithPrefix(""))
                if (config.defaultOf(key) == null && !knownDynamicKey(key)) unknown.add(key);
            return unknown.isEmpty() ? "无" : "[警告] " + unknown;
        });
        check(out, "磁盘剩余", () -> {
            try {
                long free = java.nio.file.Files.getFileStore(jarDir).getUsableSpace();
                return String.format("%.1f GB", free / 1e9) + (free < 1_000_000_000L ? "  [警告] 不足 1GB" : "");
            } catch (java.io.IOException e) {
                return "[失败] " + e.getMessage();
            }
        });
        check(out, "堆上限", () -> String.format("%.1f GB", Runtime.getRuntime().maxMemory() / 1e9));
        check(out, "崩溃日志", () -> com.minion.CrashDiagnostics.describe(jarDir));
        // §13.1（切片 26b）：settings 分层 / env 显式映射未知键 / rg 哈希 / API 端点连通
        check(out, "settings 分层", () -> {
            com.minion.core.config.SettingsChain chain = config.settingsChain();
            return chain == null ? "未装配（无活动工作空间；仅 config.properties）" : chain.describe();
        });
        check(out, "env 映射", () -> {
            java.util.List<String> unknown = com.minion.core.config.EnvMapping.unknownMinionEnv();
            return unknown.isEmpty() ? "无未知 MINION_* 变量"
                    : "[警告] 未登记映射: " + unknown;
        });
        check(out, "rg.exe 指纹", () -> {
            try {
                java.nio.file.Path rg = jarDir.resolve("ripgrep").resolve("rg.exe");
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
                String url = config.get("model.url", "");
                if (url.isEmpty()) {
                    ModelConfig mc = models == null ? null : models.defaultModel();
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

    /** PE 头 Machine 类型（rg.exe 架构判定：0x8664=x64，0x14c=x86） */
    private static String rgMachineType(java.nio.file.Path exe) throws java.io.IOException {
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

    private static void check(StringBuilder out, String name, java.util.function.Supplier<String> probe) {
        out.append(String.format("%n%-12s ", name));
        try {
            out.append(probe.get());
        } catch (Throwable failed) {
            out.append("[失败] ").append(failed.getClass().getSimpleName()).append(": ")
                    .append(failed.getMessage());
        }
    }

    /** 动态键白名单（非静态默认但合法：会话/环境写入的键） */
    private static boolean knownDynamicKey(String key) {
        return key.startsWith("model.") || key.startsWith("context.") || key.startsWith("input.")
                || key.startsWith("ui.") || key.startsWith("skills.") || key.startsWith("knowledge.")
                || key.startsWith("paths.") || key.startsWith("confirm.") || key.startsWith("python")
                || key.equals("emptyOutputPlaceholder") || key.startsWith("task.")
                || key.startsWith("browser") || key.startsWith("notify.") || key.startsWith("tools.");
    }

    private static String probeCommand(String... cmd) {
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

    public String statsText() {
        int sessionCount = 0, messageCount = 0;
        long inputTokens = 0, outputTokens = 0;
        List<SessionHandle> all = sessions(currentWorkspaceName, true);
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
            Path statsFile = jarDir.resolve(".minion").resolve("stats.json");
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

    /**
     * §1.3 模型降级切换（仅本会话）：替换 loop/ContextManager 客户端并同步 handle 与 Session
     * 模型字段；不动 ModelManager.setCurrent（那只影响新会话默认，不得用于降级）。
     * 返回实际切换的模型名；找不到配置或构造失败返回 null（调用方取链中下一项）。
     */
    private String switchFallbackModel(AgentLoop loop, WorkspaceCtx ctx, Session parent, String modelName) {
        try {
            ModelConfig mc = models.get(modelName);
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

    /** §1.1 单价表注册：cost.price.<model>.{input,output,cacheRead,cacheWrite}（元/百万 token）；
     *  cacheRead/Write 缺省按参考比例（0.1×/1.25× input）；默认模型作为未配置模型的回退价 */
    private void registerCostPrices(AgentLoop loop, Session parent) {
        com.minion.core.llm.CostTracker tracker = loop.costTracker();
        String defaultModel = parent.runtimeModelConfig == null ? parent.modelName
                : parent.runtimeModelConfig.modelName;
        tracker.setDefaultModel(defaultModel);
        java.util.Set<String> keys = config.keysWithPrefix("cost.price.");
        java.util.Set<String> models = new java.util.LinkedHashSet<String>();
        for (String k : keys) {
            // 键形如 cost.price.<模型名>.input；模型名本身可以带点（qwen3.5-plus、gpt-4.1），以前按 4 段切分就把它们丢了
            String rest = k.substring("cost.price.".length());
            int dot = rest.lastIndexOf('.');
            if (dot > 0) models.add(rest.substring(0, dot));
        }
        for (String model : models) {
            tracker.setPrice(model, new com.minion.core.llm.CostTracker.Price(
                    doubleOrNull(config.get("cost.price." + model + ".input", null)),
                    doubleOrNull(config.get("cost.price." + model + ".output", null)),
                    doubleOrNull(config.get("cost.price." + model + ".cacheRead", null)),
                    doubleOrNull(config.get("cost.price." + model + ".cacheWrite", null))));
        }
    }

    private static Double doubleOrNull(String v) {
        if (v == null || v.trim().isEmpty()) return null;
        try { return Double.parseDouble(v.trim()); } catch (NumberFormatException e) { return null; }
    }

    /**
     * 让会话跟着插件快照走（W8）：AgentLoop 每轮开始前比对 {@link #pluginSnapshot} 的版本号，变了就调这里，
     * 把这个会话的技能与子代理定义换成当前快照——启用 / 停用插件对已打开的会话下一轮生效，不用新建会话。
     * 在该会话的线程上、本轮开始前调用。
     */
    private void followPluginSnapshot(final java.util.function.Supplier<String> workspaceName, final AgentLoop loop) {
        loop.setPluginSnapshotSource(new AgentLoop.PluginSnapshotSource() {
            @Override public com.minion.core.agent.PluginRuntimeSnapshot current() { return pluginSnapshot.get(); }

            @Override public void refresh() {
                String name = workspaceName.get();
                WorkspaceCtx ctx = ctxByName.get(name);
                if (ctx == null) return;
                // 不走空间级缓存（那是给界面线程用的）：这里在会话线程上直接按当前插件技能重装一遍
                SkillSet.Result sk = SkillSet.withExtra(skillSet.resolve(projectSkillsDirOf(name)), pluginSkills);
                loop.setAllSkills(sk.skills);
                applySkillEnhancements(loop, ctx);
                loop.setPluginAgentDefinitions(pluginAgents);
            }
        });
    }

    private void configureAgentRuntime(AgentLoop loop,WorkspaceCtx ctx,Session parent) {
        loop.setPluginAgentDefinitions(pluginAgents);
        loop.setChildRoundLimit(config.childRoundLimit());
        loop.setChildMaxEmptyRounds(config.childMaxEmptyRounds());
        loop.setEpisodeMemoryEnabled(config.episodeMemoryEnabled());
        loop.setLlmRecallEnabled(config.memoryLlmRecallEnabled());   // W16：召回精排（默认关）
        // §13.1 分层链随活动空间装配（configureAgentRuntime 在会话创建/恢复时执行）
        config.attachSettingsChain(ctx.settingsChain);
        // §10.9 持续信任：Hook 附加 workspace 持久信任库并尝试跨会话恢复（全部指纹匹配才免提示启用）
        com.minion.core.security.TrustGate gate = trustGateOf(ctx);
        loop.ccHookSystem().attachTrustStore(gate == null ? null : gate.store());
        if (gate != null) {
            try { loop.ccHookSystem().tryResumeFromTrust(); }
            catch (Exception e) { com.minion.core.diagnostics.DiagnosticLog.warn("trust",
                    "Hook 信任恢复失败（保持禁用）: " + e.getMessage()); }
        }
        loop.ccHookSystem().attachPluginHooks(pluginHooks);   // §7.2/W6：已批准的插件 hook（信任复核在装载时做过）
        // §1.2 retry.profile（legacy 默认；cc 复刻参数）+ §1.3 模型降级链（默认空=完全保持现状）
        loop.retryPolicy = com.minion.core.agent.RetryPolicy.fromProfile(config);
        loop.setModelFallback(config.get("model.fallbackChain", ""),
                next -> switchFallbackModel(loop, ctx, parent, next));
        // §1.4 长度升档/续写上限 + §1.5 token 预算（默认值=V68 现状）
        loop.llmAutoContinue = config.llmAutoContinueEnabled();
        loop.llmEscalatedMaxTokens = config.llmEscalatedMaxTokens();
        loop.llmMaxContinueRecovery = config.llmMaxContinueRecovery();
        loop.budgetEnabled = config.budgetEnabled();
        loop.toolsParallelMetadataDriven = config.toolsParallelMetadataDriven();
        loop.coordinatorMode = config.agentCoordinatorMode();   // §8.2 协调器分工段（默认 false）
        loop.childConcurrency = config.childConcurrency();   // J 批协调队列并行度（agent.childConcurrency，出厂 2）
        loop.childWorktreeSelfTest = config.childWorktreeSelfTest();   // 代码子任务在自己的 worktree 里可编译 / 测试自测（默认开）
        // ===== 2026-12-03（2.4.20）=====
        // 侧路（压缩摘要 / 标题 / 召回）遇限流：与主请求同一套退避，在预算内等；预算用尽才放弃且不计入熔断
        com.minion.core.llm.SideQuery.configureRateLimitRetry(loop.retryPolicy, config.sidequeryRateLimitBudgetMs());
        ContextManager cmReset = loop.contextManager();
        if (cmReset != null) cmReset.setAutoCompressResetAfterTurns(config.autocompactResetAfterTurns());   // 熔断后连续 N 次成功自动复位
        loop.childMaxTokensPerRun = config.childMaxTokensPerRun();   // 单个子任务的 token 上限（0 = 不限制）
        loop.admissionEnabled = config.agentAdmissionEnabled();       // 按端点共用限流准入
        loop.childReadLockWaitMs = config.childReadLockWaitMs();     // 子 Agent 只读工具等读锁的上限
        loop.childPermissionBubble = config.childPermissionBubble(); // 子 Agent 的高危确认冒泡到主界面确认卡
        loop.childTranscriptSnapshotEvery = config.childTranscriptSnapshotEvery();   // 子 Agent 转录快照节奏
        loop.runBudget = com.minion.core.agent.AgentRunBudget.of(
                config.runBudgetMaxTokens(), config.runBudgetMaxWallMillis(), config.runBudgetMaxRequests(),
                config.runBudgetMaxChildren(), config.runBudgetMaxManualRetries());
        com.minion.core.agent.ChildTaskIsolation.setWorktreeTimeoutMs(config.worktreeTimeoutMs());   // worktree add 超时
        com.minion.core.checkpoint.CheckpointStore.retain(config.checkpointMaxEntries());             // 检查点条数上限
        loop.sessionMemoryCompactEnabled = config.compactSessionMemoryEnabled();   // §5.7
        loop.toolSummaryEnabled = config.toolSummaryEnabled();   // §5.8
        // §5.1/5.2/5.3 上下文体系（默认值=V68 现状；microcompact 默认关、公式制默认关、恢复默认开）
        loop.microcompactEnabled = config.microcompactEnabled();
        loop.microcompactIdleMinutes = config.microcompactIdleMinutes();
        loop.compactRestoreEnabled = config.compactRestoreEnabled();
        ContextManager cmFormula = loop.contextManager();
        if (cmFormula != null) {
            cmFormula.setAutocompactFormula(config.autocompactFormula());
            // §5.6 工具结果预算（默认 false；请求副本折叠旧超限结果，会话原文不动）
            cmFormula.setToolResultBudget(config.toolResultsBudgetEnabled(), config.toolResultsBudgetChars());
            // 2026-12-07 内网模型提速：发出去的历史不再被原地改写（context.preservePrefixCache，默认开）
            cmFormula.setPreservePrefixCache(config.preservePrefixCache());
        }
        // tools 数组稳定：关掉按任务关键词裁剪重型工具 schema（tools.schemaRouter.enabled，默认关）
        loop.setSchemaRouterEnabled(config.toolsSchemaRouterEnabled());
        // §6.1 MINION.md 自动发现（默认关；projectMd 原行为不变）+ 附录 D.2 replica 布局
        // （setReplicaLayout 在 SystemPromptBuilder 构造处接线，见 AgentLoop 构造调用）
        if (config.instructionsEnabled())
            loop.setInstructionLoader(new com.minion.core.context.InstructionLoader(
                    Paths.get(loop.workspace().workDir()), jarDir, true));
        // §1.1 成本统计/缓存检测开关 + 单价表注册（cost.price.<model>.{input,output,cacheRead,cacheWrite}）
        loop.costTrackingEnabled = config.costTrackingEnabled();
        loop.cacheBreakDetectEnabled = config.cacheBreakDetectEnabled();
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
        loop.setChildModelTierResolver(this::modelDisplayForTier);
        loop.setIndependentReviewModelSupplier(this::reviewModelDisplay);
        loop.setChildExploreDefaultTierSupplier(()->config.get("agent.child.exploreDefaultTier","inherit"));
        loop.setRootedRuntimeFactory((name,id,executionRoot) -> {
            ModelConfig mc=name==null||name.trim().isEmpty()
                    ? (parent.runtimeModelConfig==null?modelForSession(parent):parent.runtimeModelConfig.copy())
                    : models.get(name); // Explicit child model must resolve to a user-configured display name.
            if(mc==null) throw new IllegalArgumentException("指定模型不存在: "+name);
            Workspace isolated=new Workspace(executionRoot==null?ctx.workspace.workDir():executionRoot);
            List<String> roots=new ArrayList<String>(ctx.workspace.extraAllowedDirs());
            roots.add(tmpDirOf(parent.id).toString());
            roots.add(tmpDirOf(parent.id+"-agent-"+id).toString());
            roots.add(ctx.skillsDir);
            isolated.setExtraAllowedDirs(roots);
            // 主会话切在 worktree 里时，不带隔离目录的子 Agent 沿用同一个作用域：当前目录、cd 范围、写入范围都跟主会话一致
            if(executionRoot==null){
                if(loop.workspace().inWorktree())isolated.enterWorktree(loop.workspace().worktreeRoot());
                isolated.restore(loop.workspace().cwd().toString());
            }
            Session child=Session.create(isolated.workDir(),mc.modelName);
            child.id=parent.id+"-agent-"+id; child.modelDisplayName=mc.displayName;
            LlmClient client=newLlm(mc);
            try {
                int safe=safeContextLimit(mc,child);
                TaskState.Child prior=parent.taskState.child(id);
                if(prior!=null&&mc.displayName.equals(prior.model)&&prior.maxContextTokens>=8192) safe=Math.min(safe,prior.maxContextTokens);
                ToolRegistry tools=newRegistry(ctx,child,isolated,
                        com.minion.core.team.TeamTools.RegistrationRole.NONE);
                tools.register(new com.minion.core.tools.TodoWriteTool(child.todos));
                AgentRuntime runtime=new AgentRuntime(client,mc.displayName,safe,mc.compressThreshold,mc.maxOutputTokens,mc.stableContextTokens,tools,isolated,true);
                runtime.onClose(() -> releaseChildRuntime(child.id));
                return runtime;
            } catch(RuntimeException e) { releaseChildRuntime(child.id); client.close(); throw e; }
        });
    }

    /** Release only this child's live registries; durable transcripts and job receipts stay on disk. */
    private void releaseChildRuntime(String childSessionId) {
        com.minion.core.tools.dev.ProcessTool process = processBySession.remove(childSessionId);
        if (process != null) process.shutdown();
        ledgersBySession.remove(childSessionId);
        deleteRecursively(tmpDirOf(childSessionId));
    }

    private String modelDisplayForTier(String tier) {
        String configured=config.get("model.tier."+tier,"");
        if(configured==null||configured.trim().isEmpty())return null;
        ModelConfig exact=models.get(configured.trim());
        if(exact==null)for(ModelConfig candidate:models.list())
            if(candidate.displayName!=null&&candidate.displayName.equalsIgnoreCase(configured.trim())){exact=candidate;break;}
        if(exact!=null)return exact.displayName;
        ModelConfig unique=null;
        for(ModelConfig candidate:models.list())if(candidate.modelName!=null&&candidate.modelName.equalsIgnoreCase(configured.trim())) {
            if(unique!=null)return null;
            unique=candidate;
        }
        return unique==null?null:unique.displayName;
    }

    public void configureAgentDefaults(SessionHandle h,String model,String mode,String tools) {
        if(h==null||h.deleted) throw new IllegalArgumentException("会话不存在");
        if(!ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        if(model!=null&&!model.trim().isEmpty()) throw new IllegalArgumentException("子Agent模型已锁定为主会话模型，不能单独配置");
        if(!"worker".equals(mode)&&!"explore".equals(mode)) throw new IllegalArgumentException("模式只支持worker/explore");
        h.session.subAgentModelName=null; h.session.subAgentMode=mode; h.session.subAgentTools=tools==null?"":tools.trim();
        if(!h.running) persist(h);
    }

    public void configureContext(SessionHandle h,String profile,int safeWindow) {
        if(h==null||h.deleted) throw new IllegalArgumentException("会话不存在");
        if(!ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        int configured=modelForSession(h).maxContextTokens;
        if(safeWindow!=0&&(safeWindow<8192||safeWindow>configured)) throw new IllegalArgumentException("安全窗口需为8192到模型配置上限之间；0表示自动");
        if(!"compact".equals(profile)&&!"balanced".equals(profile)) throw new IllegalArgumentException("profile支持balanced/compact");
        h.session.contextProfile=profile; h.session.preferredContextLimit=safeWindow;
        ContextManager cm=h.loop.contextManager();
        if(cm!=null) { cm.setRequestProfile(profile); configureSafeContext(cm,modelForSession(h),h.session); }
        if(!h.running) persist(h);
    }
    public void resetObservedContext(SessionHandle h) {
        if(h==null||h.deleted||h.running) throw new IllegalArgumentException("请等待会话空闲后重置；请先确认服务端窗口已调整");
        if(!ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        h.session.observedContextLimit=0;
        configureSafeContext(h.loop.contextManager(),modelForSession(h),h.session); persist(h);
    }

    /** Restore a single child without re-issuing the user's root task or draining queued work. */
    public String controlSubAgent(SessionHandle h,String id,String action) {
        if(h==null||h.deleted) return "会话不存在";
        if(!ensureLoaded(h)) return "会话加载失败";
        if("stop".equals(action)) return h.loop.stopSubAgent(id)?"已请求停止子Agent，保留断点":"子Agent不在运行";
        if(!"resume".equals(action)&&!"retry".equals(action)) return "支持stop/resume/retry";
        if(h.running) return "恢复/重试前请先停止主任务并等待结束，避免重复执行";
        TaskState.Child child=h.session.taskState.child(id);
        if(child==null||!java.util.Objects.equals(child.taskId,h.session.taskState.id)) return "未找到当前任务的子Agent";
        if (!anyRunning(ctxByName.get(h.workspaceName))) h.loop.restoreWorktreeScope();   // 与 send 相同：先回到本会话自己的 worktree 作用域
        final long generation=h.beginDispatch(); promoteSession(h); notifyRunningChanged(h,true);
        h.pool.submit(() -> {
            try { h.controller.onSystem(h.loop.resumeSubAgent(id,"retry".equals(action))); }
            finally { if(h.finishDispatch(generation)) notifyRunningChanged(h,false); }
        });
        return "已安排单个子Agent"+("retry".equals(action)?"重试（新一轮，旧记录归档）":"从记录恢复（先核对文件，仅补缺项）");
    }

    public boolean cancelQueued(SessionHandle h,int index) {
        if(!ensureLoaded(h)) return false;
        if(h==null||!h.removeQueued(index)) return false;
        persistQueue(h); return true;
    }
    public void cancelQueuedTask(SessionHandle h,SessionHandle.QueuedMessage expected) {
        if(!ensureLoaded(h)) throw new IllegalArgumentException("会话加载失败");
        synchronized(h) {
            if(h.removeQueued(expected.id,expected.revision)){persistQueue(h);return;}
        }
        throw new IllegalArgumentException("队列已变化，任务可能已开始；未取消其他任务");
    }
    public void editQueuedTask(SessionHandle h,SessionHandle.QueuedMessage expected,String text) {
        if(h==null||h.deleted)throw new IllegalArgumentException("会话已删除");
        if(!ensureLoaded(h)) throw new IllegalArgumentException("会话加载失败");
        synchronized(h){
            if(!h.editQueued(expected.id,expected.revision,text))throw new IllegalArgumentException("队列条目已开始、被取消或被修改；未覆盖当前任务，请刷新后检查");
            WorkspaceCtx ctx=ctxByName.get(h.workspaceName);
            try {if(ctx==null)throw new java.io.IOException("工作空间不存在");ctx.store.saveQueue(h.session);}
            catch(Exception e){h.rollbackQueuedEdit(expected.id,expected.revision+1,expected.text);throw new IllegalStateException("队列保存失败，已撤回文字修改: "+e.getMessage(),e);}
            for(Listener l:listeners)l.onSessionQueueChanged(h);
        }
    }
    public boolean background(Runnable work) {
        try { branches.submit(work); return true; }
        catch (java.util.concurrent.RejectedExecutionException closed) { return false; }
    }
    public void saveSettings(SessionHandle h) { if(ensureLoaded(h)&&!h.running) persist(h); }

    public static final class SideQuestion {
        public String question,answer,model,record;
        public long time;
    }
    private final java.util.concurrent.ExecutorService branches=java.util.concurrent.Executors.newFixedThreadPool(2,r -> {
        Thread t=new Thread(r,"minion-side-question"); t.setDaemon(true); return t;
    });

    public void askSideQuestion(SessionHandle h,String question,String model,java.util.function.Consumer<SideQuestion> done) {
        if(h==null||h.deleted||question==null||question.trim().isEmpty()) throw new IllegalArgumentException("请输入旁支问题");
        if(!ensureLoaded(h)) throw new IllegalStateException("会话加载失败");
        if(question.length()>12000) throw new IllegalArgumentException("旁支问题限12000字符");
        String state=h.session.taskState.render(null);
        final String background=state.length()>6000?state.substring(0,6000):state;
        branches.submit(() -> {
            SideQuestion q=new SideQuestion(); q.question=question; q.model=model==null?modelForSession(h).displayName:model; q.time=System.currentTimeMillis();
            try {
                q.answer=h.loop.askSideQuestion(question,model,background);
                Path file=Paths.get(h.session.workDir,".minion","side-questions",h.id,q.time+"-"+java.util.UUID.randomUUID()+".json");
                Files.createDirectories(file.getParent()); q.record=file.toAbsolutePath().toString();
                Files.write(file,new Gson().toJson(q).getBytes(StandardCharsets.UTF_8));
            } catch(Exception e) { q.answer="旁支提问失败: "+e.getMessage(); }
            done.accept(q);
        });
    }

    public List<SideQuestion> sideQuestionHistory(SessionHandle h) {
        List<SideQuestion> result=new ArrayList<SideQuestion>();
        Path dir=Paths.get(h.session.workDir,".minion","side-questions",h.id);
        if(!Files.isDirectory(dir)) return result;
        try(Stream<Path> paths=Files.list(dir)) {
            paths.filter(p -> p.getFileName().toString().endsWith(".json")).sorted(Comparator.reverseOrder()).limit(50).forEach(p -> {
                try { if(Files.size(p)<2*1024*1024) result.add(new Gson().fromJson(new String(Files.readAllBytes(p),StandardCharsets.UTF_8),SideQuestion.class)); } catch(Exception ignored) { }
            });
        } catch(IOException ignored) { }
        return result;
    }

    public ModelConfig modelForSession(SessionHandle h) {
        return h == null ? models.defaultModel() : modelForSession(h.session);
    }

    private ModelConfig modelForSession(Session session) {
        ModelConfig chosen = session.modelDisplayName == null
                ? null : models.get(session.modelDisplayName);
        if (chosen != null) return chosen;
        // 旧版会话只保存服务端modelName；只有唯一匹配才迁移，避免同名不同接口误选。
        if (session.modelDisplayName == null || session.modelDisplayName.trim().isEmpty()) {
            ModelConfig unique = null;
            for (ModelConfig candidate : models.list()) {
                if (session.modelName != null && session.modelName.equals(candidate.modelName)) {
                    if (unique != null) return models.current();
                    unique = candidate;
                }
            }
            if (unique != null) return unique;
            return models.current(); // 无法识别的旧会话保留旧版全局回退规则。
        }
        return models.defaultModel();
    }

    /** 只切换指定会话；不修改全局默认模型。 */
    public boolean selectModelForSession(SessionHandle h, String name) {
        ModelConfig mc = models.get(name);
        WorkspaceCtx ctx = h == null ? null : ctxByName.get(h.workspaceName);
        if (mc == null || ctx == null || h.deleted || !ctx.sessions.contains(h)) return false;
        if (!ensureLoaded(h)) return false;
        synchronized (h) {
            if (name.equals(h.session.modelDisplayName)) return true;
            if (h.running) {
                h.controller.onWarning("当前任务或子Agent仍在运行；为保证模型一致，请结束任务后再切换主模型");
                return false;
            }
            replaceSessionModel(h, mc);
            persist(h);
        }
        return true;
    }

    /** 可用模型的显示名（/model 清单用） */
    private List<String> modelNames() {
        List<String> names = new ArrayList<String>();
        for (ModelConfig mc : models.list()) names.add(mc.displayName);
        return names;
    }

    /** /model <名> 的反馈版：只切换当前会话，不动全局默认。先按显示名匹配（不分大小写，须唯一），再按服务端模型名
     *  匹配（同样须唯一）——同名不同接口不猜。任务运行中直接说明原因；其余被拒的情况由 {@link #selectModelForSession} 兜底。 */
    public String modelSwitchFeedback(SessionHandle h, String name) {
        String query = name == null ? "" : name.trim();
        if (query.isEmpty()) return "用法：/model <模型名>。可用：" + String.join("、", modelNames());
        ModelConfig target = models.get(query);
        if (target == null) {
            List<ModelConfig> byDisplayName = new ArrayList<ModelConfig>(), byModelName = new ArrayList<ModelConfig>();
            for (ModelConfig candidate : models.list()) {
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

    private void replaceSessionModel(SessionHandle h, ModelConfig mc) {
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

    /**
     * 旧版针对用户内网Qwen3.8空响应现象的经验保护，不代表模型官方窗口。
     * 对旧版非Flash型号的自动模式先按60k运行；Flash部署可按模型配置使用更大窗口。
     * 若服务端实际窗口更小，
     * AgentLoop 只从明确的 HTTP 上下文超限学习，并把结果保存在 session.observedContextLimit。
     */
    private void configureSafeContext(ContextManager cm, ModelConfig mc, Session session) {
        cm.setOutputReserveTokens(mc.maxOutputTokens);
        cm.setStableContextTokens(mc.stableContextTokens);
        cm.setInitialSafeMax(safeContextLimit(mc, session));
        cm.enableCalibration(com.minion.core.context.TokenCalibrationStore.key(mc.provider, mc.url, mc.modelName),
                tokenCalibrationStore());
    }

    private com.minion.core.context.TokenCalibrationStore tokenCalibrationStore;

    private com.minion.core.context.TokenCalibrationStore tokenCalibrationStore() {
        if (tokenCalibrationStore == null) {
            tokenCalibrationStore = new com.minion.core.context.TokenCalibrationStore(
                    jarDir.resolve(".session").resolve("token-calibration.json"));
        }
        return tokenCalibrationStore;
    }

    private static int safeContextLimit(ModelConfig mc, Session session) {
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

    /** 配置修改后按各会话自己的选择刷新客户端；修改新会话默认值不调用本方法。 */
    public void applyModelChanged() {
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded()) continue; // 未打开会话在首次加载时直接使用最新配置。
                synchronized (h) {
                    if (h.running) { h.pendingModelRefresh = true; continue; }
                    replaceSessionModel(h, modelForSession(h));
                    persist(h);
                }
            }
        }
    }

    public List<SessionHandle> sessions() { return sessions(currentWorkspaceName,false); }

    /** Read-only cross-session search; callers should run it on a background executor. */
    public List<com.minion.core.storage.GlobalSessionSearch.Result> searchSessions(
            String query, boolean allProjects, int limit) throws IOException {
        return searchSessions(query, allProjects, limit, () -> false);
    }

    public List<com.minion.core.storage.GlobalSessionSearch.Result> searchSessions(
            String query, boolean allProjects, int limit,
            java.util.function.BooleanSupplier cancelled) throws IOException {
        java.util.List<com.minion.core.storage.GlobalSessionSearch.Project> projects =
                new ArrayList<com.minion.core.storage.GlobalSessionSearch.Project>();
        for (WorkspaceCtx ctx : ctxByName.values()) {
            if (!allProjects && !java.util.Objects.equals(ctx.name, currentWorkspaceName)) continue;
            projects.add(new com.minion.core.storage.GlobalSessionSearch.Project(
                    ctx.name, WorkspaceManager.sessionDirFor(jarDir, ctx.name)));
        }
        return new com.minion.core.storage.GlobalSessionSearch().search(
                projects, query, Math.max(1, Math.min(200, limit)), cancelled);
    }

    /** Metadata-only project projection: never switch workspace or hydrate a conversation. */
    public List<SessionHandle> sessions(String workspaceName,boolean includeArchived) {
        WorkspaceCtx ctx = ctxByName.get(workspaceName);
        if (ctx == null) return new ArrayList<SessionHandle>();
        List<SessionHandle> visible = new ArrayList<SessionHandle>();
        for (SessionHandle h : ctx.sessions) if (!h.deleted&&(includeArchived||!h.session.archived)) visible.add(h);
        final Map<String,Integer> ranks = new HashMap<String,Integer>();
        synchronized(ctx.order){for (int i=0;i<ctx.order.size();i++) ranks.put(ctx.order.get(i),i);}
        visible.sort(new Comparator<SessionHandle>() {
            @Override public int compare(SessionHandle a, SessionHandle b) {
                if (a.session.pinned != b.session.pinned) return a.session.pinned ? -1 : 1;
                if (!ranks.isEmpty()) {
                    int ai = ranks.containsKey(a.id) ? ranks.get(a.id) : -1;
                    int bi = ranks.containsKey(b.id) ? ranks.get(b.id) : -1;
                    if (ai >= 0 && bi >= 0) return Integer.compare(ai, bi);
                    if (ai >= 0) return -1;
                    if (bi >= 0) return 1;
                }
                return b.id.compareTo(a.id);
            }
        });
        return visible;
    }

    /** 同项目中把会话拖到目标的上方或下方；排序即时落盘，重启后保持。 */
    public boolean reorderSession(SessionHandle source, SessionHandle target, boolean before) {
        WorkspaceCtx ctx = source==null?null:ctxByName.get(source.workspaceName);
        if (ctx == null || source == null || target == null || source == target
                || source.deleted || target.deleted || source.session.archived || target.session.archived
                || !source.workspaceName.equals(target.workspaceName)
                || !ctx.sessions.contains(source) || !ctx.sessions.contains(target)
                || source.session.pinned != target.session.pinned) return false;
        synchronized(ctx.order){
        List<SessionHandle> visible = sessions(source.workspaceName,false);
        visible.remove(source);
        int index = visible.indexOf(target);
        if (index < 0) return false;
        visible.add(before ? index : index + 1, source);
        List<String> nextOrder=new ArrayList<String>();
        for (SessionHandle h : visible) nextOrder.add(h.id);
        for (SessionHandle h : ctx.sessions) if (h.session.archived) nextOrder.add(h.id);
        try{ctx.store.saveOrder(nextOrder);}
        catch(IOException e){notifyError("保存会话顺序失败: "+e.getMessage());return false;}
        ctx.order.clear();ctx.order.addAll(nextOrder);
        return true;
        }
    }

    private void saveSessionOrder(WorkspaceCtx ctx) {
        synchronized(ctx.order){
        try { ctx.store.saveOrder(new ArrayList<String>(ctx.order)); }
        catch (IOException e) { notifyError("保存会话顺序失败: " + e.getMessage()); }
        }
    }

    /** 运行时将会话移到所属项目的组首；手动置顶始终优先于普通会话。 */
    private void promoteSession(SessionHandle h) {
        WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
        if (ctx == null || h.deleted || !ctx.sessions.contains(h)) return;
        synchronized(ctx.order){ctx.order.remove(h.id);ctx.order.add(0,h.id);saveSessionOrder(ctx);}
        // The first send assigns the local title on the session worker. Do not emit
        // a title-changed event before that assignment; observers would see a
        // pending title and could mistake reordering for successful title creation.
        if (!h.titlePending) notifyTitleChanged(h);
    }

    public void setPinned(SessionHandle h, boolean pinned) {
        if (h == null || h.deleted || h.session.pinned == pinned) return;
        if (!ensureLoaded(h)) return;
        h.session.pinned = pinned;
        persist(h);
        promoteSession(h);
    }

    /** 按 id 查找会话（跨所有工作空间）：页签点击路径——页签与工作空间无关 */
    public SessionHandle findSession(String id) {
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (h.id.equals(id)) return h;
            }
        }
        return null;
    }
    public SessionHandle findSession(String workspaceName,String id){
        WorkspaceCtx ctx=ctxByName.get(workspaceName);if(ctx==null)return null;
        for(SessionHandle h:ctx.sessions)if(!h.deleted&&h.id.equals(id))return h;
        return null;
    }

    public SessionHandle currentSession() { return currentSession; }

    public void renameSession(SessionHandle h, String newTitle) {
        if (!ensureLoaded(h)) return;
        h.title = newTitle;
        h.session.title = newTitle;
        persist(h);
        notifyTitleChanged(h);
    }

    public void deleteSession(SessionHandle h) {
        h.deleted = true; // 先置位：send 中据此中止，防已删除会话的文件/事件复活
        notifySessionDeleted(h);
        WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
        if (ctx == null) return;
        if (h.running) stop(h);
        shutdownSessionTools(h);
        if (h.isLoaded()) h.loop.shutdown();
        h.pool.shutdownNow();
        h.closeAll(); // 会话删除即释放其 LLM 客户端（当前 + 待回收，okhttp 资源）
        ctx.sessions.remove(h);
        ctx.forgetGate(h.id);   // W14：这个对话的确认门随对话一起走
        synchronized(ctx.order){if (ctx.order.remove(h.id)) saveSessionOrder(ctx);}
        try {
            ctx.store.delete(h.id);
        } catch (Exception e) {
            notifyError("删除会话文件失败: " + e.getMessage());
        }
        // 会话临时目录一并清理；运行中删除时落盘文件可能被占用（Windows 句柄），
        // 删除失败静默容错（deleteRecursively 内部吞错），由启动清理（Main 3 天过期清理）兜底
        deleteRecursively(tmpDirOf(h.id));
        deleteRecursively(ctx.workspace.cwd().resolve(".minion/artifact-history").resolve(h.id));
        h.controller.eventList().setActive(false, null); // 移除被删会话的 active 残留
        if (currentSession == h) currentSession = null;
    }

    public void activateSession(SessionHandle h) {
        activateSession(h, false);
    }

    /**
     * 激活会话。显式导航（侧栏/页签点击）允许强制通知 UI 重新绑定，
     * 修复 currentSession 已指向会话但聊天区因时序或视图清理而为空的情况。
     */
    public void activateSession(SessionHandle h, boolean forceNotify) {
        navigationSerial.incrementAndGet();
        if (h.deleted) return; // 已删句柄不可再激活（防已删会话残留激活态/后续 send 落空）
        if (!currentWorkspaceName.equals(h.workspaceName)) return; // 非当前工作空间的句柄不激活
        if (!ensureLoaded(h)) return;
        boolean wasUnread = h.completionUnread || h.pauseUnread;
        h.completionUnread = false; // 用户点击查看后清除绿色完成提示；重复激活同样生效
        h.pauseUnread = false;
        if (currentSession == h) {
            if (wasUnread) for (Listener l : listeners) l.onSessionViewed(h);
            if (forceNotify) notifyActivated(h);
            return; // 普通重复激活不重绑视图，避免重放闪烁
        }
        if (currentSession != null) currentSession.controller.eventList().setActive(false, null);
        currentSession = h;
        // 同一项目的会话共用一个工作区：没有会话在跑时，当前查看的会话决定“当前目录”是不是它切入的 worktree，
        // 别的会话切入的 worktree 不会带到这里；有会话在跑时它还在用共用的工作区，不动
        if (!anyRunning(ctxByName.get(currentWorkspaceName))) h.loop.restoreWorktreeScope();
        h.controller.eventList().setActive(true, null);
        notifyActivated(h);
    }

    /** 这个工作空间里有没有会话正在跑（主循环在执行一轮） */
    private static boolean anyRunning(WorkspaceCtx ctx) {
        if (ctx == null) return false;
        for (SessionHandle s : ctx.sessions) if (s.running) return true;
        return false;
    }

    /** 把共用的工作区放回装载前的样子：当前目录与切入的 worktree（都没有就什么都不做） */
    private static void putBackWorkingDirectory(com.minion.core.tools.Workspace shared, Path cwd, Path worktree) {
        shared.exitWorktree();
        if (worktree != null && shared.enterWorktree(worktree) == null) return;   // worktree 已经不在了：留在项目根
        shared.restore(cwd == null ? null : cwd.toString());
    }

    /** 取消激活态（关闭激活中会话的页签时调用）：
     *  UI 已卸载该会话视图但 currentSession 仍指向它——activateSession 的幂等守卫
     *  （currentSession == h 直接 return）会挡住用户从左侧再次打开，故须置空。 */
    public void deactivateSession(SessionHandle h) {
        navigationSerial.incrementAndGet();
        if (currentSession == h) {
            currentSession.controller.eventList().setActive(false, null);
            currentSession = null;
        }
    }

    /** 工作空间切换（UI 层负责换绑视图；配置落盘失败时不切换上下文）。 */
    public boolean switchWorkspace(String name) {
        navigationSerial.incrementAndGet();
        if (ctxByName.get(name) == null) return false;
        if (!workspaces.setCurrent(name)) {
            notifyError("工作空间切换失败：workspace.json 无法写入，当前项目未修改");
            return false;
        }
        if (currentSession != null) currentSession.controller.eventList().setActive(false, null);
        currentWorkspaceName = name;
        currentSession = null;
        syncMcpRoots();
        notifyWorkspaceChanged();
        return true;
    }

    private void syncMcpRoots() {
        if(mcp==null)return;
        WorkspaceCtx ctx=ctxByName.get(currentWorkspaceName);
        if(ctx==null)return;
        try {
            mcp.setRoots(java.util.Collections.singletonList(
                    Paths.get(ctx.workspace.workDir()).toUri().toString()));
        } catch (Exception ignored) {
            // Roots are advisory; a bad path must not prevent workspace switching.
        }
    }

    /** 新建工作空间：配置落盘 + 建上下文（不自动切换，用户点击列表项切换）。false=名称非法或重名 */
    public boolean addWorkspace(String name, String workDir, String projectMd, String projectSkillsDir) {
        if (!workspaces.add(name, workDir, projectMd, projectSkillsDir)) return false;
        ctxByName.put(name, buildCtx(workspaces.get(name)));
        return true;
    }

    /**
     * /new [项目名]：在指定项目新建对话并打开（留空 = 当前项目）。项目名精确 → 前缀 → 包含，有歧义时让用户写全名。
     * 路径与侧栏一致：需要时先切换工作空间，再 createSession + activateSession（会话只能在所属工作空间激活）。
     * 返回反馈文案。
     */
    public String newConversationIn(String projectQuery) {
        List<String> names = workspaceNames();
        String target = currentWorkspaceName;
        String query = projectQuery == null ? "" : projectQuery.trim();
        if (!query.isEmpty()) {
            // 用户在界面上看到的是显示名（「默认项目」），所以显示名精确匹配也算；其次是内部名的精确 / 前缀 / 包含
            String exact = ProjectPicker.exact(names, query);
            List<String> hits = exact != null ? Collections.<String>singletonList(exact) : ProjectPicker.candidates(names, query);
            if (hits.isEmpty())
                return "没有叫「" + query + "」的项目。可用：" + String.join("、", ProjectPicker.displayNames(names)) + "（新项目请在侧栏「新建项目」）";
            if (hits.size() > 1)
                return "有 " + hits.size() + " 个项目都匹配「" + query + "」：" + String.join("、", ProjectPicker.displayNames(hits)) + "；请写全名";
            target = hits.get(0);
        }
        if (target == null) return "请先打开或新建项目";
        WorkspaceConfig project = workspaces.get(target);
        if (project == null || !WorkspacePaths.isExistingDir(project.workDir, null))
            return "项目「" + ProjectPicker.displayName(target) + "」的目录不可用，未新建对话；请在项目设置中核对路径。";
        if (!target.equals(currentWorkspaceName)) {
            switchWorkspace(target);
            // 项目正在删除时上下文已拆、配置还没落盘：switchWorkspace 静默不动，不能让对话建到别的项目里
            if (!target.equals(currentWorkspaceName)) return "项目「" + ProjectPicker.displayName(target) + "」正在删除，未新建对话；请稍后再试";
        }
        SessionHandle h = createSession(null);
        if (h == null) return "没有建成对话：项目「" + ProjectPicker.displayName(target) + "」正在删除，请稍后再试";
        activateSession(h);
        StringBuilder feedback = new StringBuilder("已在「").append(ProjectPicker.displayName(target)).append("」新建对话");
        if (query.isEmpty() && names.size() > 1) {
            List<String> others = new ArrayList<String>(names);
            others.remove(target);
            feedback.append("（其他项目：").append(String.join("、", ProjectPicker.displayNames(others))).append("；用 /new <项目名> 指定）");
        }
        return feedback.toString();
    }

    /** 全部项目的内部名（侧栏顺序） */
    public List<String> workspaceNames() {
        List<String> names = new ArrayList<String>();
        for (WorkspaceConfig w : workspaces.list()) names.add(w.workSpaceName);
        return names;
    }

    /** 没有打开的对话时在输入框里发 /new：由这里直接新建，不能再先造一个“载体”对话（否则会多出一个空对话）。
     *  命令回显和结果写进新打开的那个对话。返回 false = 不是 /new，调用方按普通流程处理。 */
    public boolean newConversationWithoutSession(String text) {
        if (text == null || !CommandDispatcher.isNewConversation(text)) return false;
        String feedback = newConversationIn(CommandDispatcher.arguments(text));
        SessionHandle view = currentSession;
        if (view != null && view.controller != null) {
            view.controller.onUserMessage(text);
            view.controller.onSystem(feedback);
        }
        return true;
    }

    /**
     * 重命名：配置迁移 + 会话目录迁移（WorkspaceManager.rename 内部完成）+ ctx 换键 + 当前名同步
     * + 全部会话 workspaceName 同步（否则 activateSession 守卫「非当前空间不激活」拒绝页签切换、
     * send/persist 按旧名查 ctx 落空）+ store 重建指向新目录。false=新名非法/重名
     */
    public boolean renameWorkspace(String oldName, String newName) {
        if (!workspaces.rename(oldName, newName)) return false;
        skillCache.remove(oldName); // 快照键跟随空间名迁移，防旧键残留（重新添加同名空间时误命中）
        WorkspaceCtx ctx = ctxByName.remove(oldName);
        ctx.name = newName;
        ctxByName.put(newName, ctx);
        ctx.store = new SessionStore(WorkspaceManager.sessionDirFor(jarDir, newName),
                config.transcriptJsonl() ? jarDir.resolve(".minion").resolve("transcripts").resolve(newName) : null); // 目录已迁移，store 跟随
        for (SessionHandle h : ctx.sessions) h.workspaceName = newName;
        if (currentWorkspaceName.equals(oldName)) currentWorkspaceName = newName;
        notifyWorkspaceChanged();
        return true;
    }

    /**
     * 修改工作空间：配置落盘 + workDir 热更新（所有会话共享同一 workspace 实例，
     * setWorkDir 后下一轮工具调用即按新根守卫，无需重启）；projectMd 对新会话生效（运行中会话
     * 的 system prompt 在创建时构建，不热换）。技能放行目录同样按新配置刷新，
     * 但已存活会话的技能快照与提示词不刷新（新会话才用新配置）。
     * false = 空间不存在或项目路径为空（core 已拒绝，此处不产生任何副作用）。
     */
    public boolean updateWorkspace(String name, String workDir, String projectMd, String projectSkillsDir) {
        if (!workspaces.update(name, workDir, projectMd, projectSkillsDir)) return false;
        skillCache.remove(name); // 技能目录配置可能已变：空间快照缓存失效，下次解析重扫
        WorkspaceCtx ctx = ctxByName.get(name);
        if (ctx == null) return true;
        ctx.workspace.setWorkDir(workDir);
        String abs = projectSkillsDirOf(name);   // 按更新后的配置重新解析
        ctx.workspace.setExtraAllowedDirs(abs == null
                ? new ArrayList<String>() : java.util.Collections.singletonList(abs));
        return true;
    }

    /**
     * 工作空间拖拽排序：转发 WorkspaceManager（不发通知——notifyWorkspaceChanged 会触发
     * MainWindow 的 clearChatPane 清空右侧聊天区，拖拽排序不应清内容；UI 侧 drop 后自行 refresh）。
     */
    public boolean moveWorkspace(String name, int newIndex) {
        return workspaces.move(name, newIndex);
    }

    /**
     * 删除工作空间：先终止该空间所有会话（置 deleted + 中断 + 关闭，等退出完成）
     * → 再删配置/目录（remove 内部递归删 session/<name>/）→ 当前名同步。
     * 顺序不可颠倒：AgentLoop 所有退出路径无条件 persistSession（createDirectories 复活目录），
     * 必须先等会话退出完再删目录。运行中会话的等待最长 DELETE_TERMINATE_TIMEOUT_SECONDS 秒；
     * 可能被 FX 线程调用（右键菜单 onAction），有运行中会话时整个终止+删除流程放后台
     * daemon 线程执行，FX 线程只发起。false=空间不存在或删最后一个被拒绝
     */
    public boolean deleteWorkspace(final String name) {
        WorkspaceCtx ctx = ctxByName.get(name);
        if (ctx == null) return false;
        if (workspaces.list().size() <= 1) return false; // 删最后一个被拒（与 remove 同判据），会话上下文不动
        boolean hasRunning = false;
        for (SessionHandle h : ctx.sessions) {
            h.deleted = true; // 先置位：send 中据此中止，防已删除会话的文件/事件复活
            notifySessionDeleted(h);
            if (h.running) { h.loop.interrupt(); hasRunning = true; } // 终止运行中循环（stop 语义）
            shutdownSessionTools(h);
            if (h.isLoaded()) h.loop.shutdown();
            h.pool.shutdownNow();
            h.closeAll(); // 工作空间删除即释放其全部会话的 LLM 客户端（当前 + 待回收）
            h.controller.eventList().setActive(false, null); // 移除被删会话的 active 残留
            deleteRecursively(tmpDirOf(h.id)); // 工作空间删除：会话临时目录一并清理
        }
        ctxByName.remove(name);
        skillCache.remove(name); // 空间已删：快照一并清，防同名重建后误用旧扫描结果
        if (hasRunning) {
            // 运行中会话的 awaitTermination 可能阻塞（最长超时）：后台 daemon 线程执行，不阻塞 FX 线程
            Thread t = new Thread(new Runnable() {
                @Override public void run() { finishDeleteWorkspace(ctx, name); }
            }, "minion-ws-delete");
            t.setDaemon(true);
            t.start();
        } else {
            finishDeleteWorkspace(ctx, name); // 无运行中会话：awaitTermination 即时返回，可同步完成
        }
        return true;
    }

    /** 等待该空间所有会话退出（超时按继续，AgentLoop 有 stop 语义正常不会存活）→ 删配置/目录 → 当前名同步 */
    private void finishDeleteWorkspace(WorkspaceCtx ctx, String name) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DELETE_TERMINATE_TIMEOUT_SECONDS);
        for (SessionHandle h : ctx.sessions) {
            long remain = deadline - System.nanoTime();
            if (remain <= 0) break;
            try {
                h.pool.awaitTermination(remain, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!workspaces.remove(name)) {
            notifyError("工作空间删除失败：workspace.json 无法写入，会话目录未删除；请检查安装目录权限");
            return;
        }
        if (currentWorkspaceName.equals(name)) {
            currentWorkspaceName = workspaces.currentName(); // remove 已回落 currentName
            currentSession = null;
            notifyWorkspaceChanged();
        }
    }

    /** 发送：新会话（titlePending）先本地置标题，再跑正式任务 */
    public void send(final SessionHandle h, final String text) { send(h, text, null); }

    /** 发送（带图）：图片随消息以 OpenAI 视觉 content 数组传给模型 */
    public void send(final SessionHandle h, final String text, final List<ImagePart> images) {
        send(h, text, images, false);
    }

    private void send(final SessionHandle h, final String text, final List<ImagePart> images, final boolean queuedTask) {
        send(h,text,images,queuedTask,null);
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

    private void sendScheduled(final SessionHandle h,final com.minion.core.agent.LocalJobs.Job job){
        try {
            if(!ensureLoaded(h)){finishScheduled(h,job,false);return;}
            send(h,scheduledPrompt(job),null,true,job);
        } catch(RuntimeException e){finishScheduled(h,job,false);reportJobError(h,e);}
    }

    private void finishScheduled(SessionHandle h,com.minion.core.agent.LocalJobs.Job job,boolean success){
        if(job==null||h.deleted)return;
        com.minion.core.agent.LocalJobs ledger=localJobs.get(h);
        if(ledger!=null)try{ledger.finish(job.id,success);}catch(IOException e){reportJobError(h,e);}
    }

    private void send(final SessionHandle h, final String text, final List<ImagePart> images, final boolean queuedTask,
                      final com.minion.core.agent.LocalJobs.Job scheduledJob) {
        if (h == null) return;
        final WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
        if (ctx == null) return;
        if (!ensureLoaded(h)) return;
        // 开始一轮之前先让共用的工作区回到本会话自己的 worktree 作用域（没有会话在跑时）：
        // 用户切看过别的会话之后，“当前目录”可能已经不是本会话切入的 worktree 了
        if (!anyRunning(ctx)) h.loop.restoreWorktreeScope();
        final long dispatchGeneration = h.beginDispatch();
        final long submittedAtNanos=System.nanoTime();
        promoteSession(h);
        h.pool.submit(new Runnable() {
            @Override public void run() {
                final long dispatchQueueMillis=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-submittedAtNanos);
                boolean dispatchTimingRecorded=false;
                try {
                    if (h.deleted) return; // 队列积压期间被删除
                    if (!ensureLoaded(h)) { h.finishDispatch(dispatchGeneration); return; }
                    if (h.titlePending) {
                        h.title = TitleGenerator.localTitle(text); // 本地截取，不再走 LLM 摘要
                        if (h.deleted) return; // 摘要期间被删除：不再落盘/通知
                        h.titlePending = false;
                        h.session.title = h.title;
                        persist(h);
                        notifyTitleChanged(h);
                        // §6.3 LLM 标题升级：SideQuery 异步（≤8 字；失败静默保留本地标题，不阻塞首轮）
                        final String titleSource = text;
                        h.pool.submit(() -> {
                            try {
                                String upgraded = TitleGenerator.llmTitle(
                                        h.llm.forRole(com.minion.core.llm.RoleRoutedLlmClient.TITLE), titleSource);
                                if (upgraded == null || h.deleted || h.titlePending) return;
                                h.title = upgraded;
                                h.session.title = upgraded;
                                persist(h);
                                notifyTitleChanged(h);
                            } catch (Exception ignored) { /* 标题升级失败保留本地截取 */ }
                        });
                    }
                    h.running = true;
                    notifyRunningChanged(h, true);
                    try {
                        String currentText = text;
                        List<ImagePart> currentImages = images;
                        boolean forceNew = queuedTask;
                        boolean scheduledTurn = scheduledJob != null;
                        boolean automaticContinuation = false;
                        while (!h.deleted) {
                            if(automaticContinuation) {
                                automaticContinuation=false;
                                if(!h.loop.runContinuationTurn()) break;
                            }
                            // W13：带上计划任务 id / 名称，这一回合登记进运行任务账本（右侧「运行」面板看得到、停得下）
                            else if(scheduledTurn)h.loop.runScheduledTurn(currentText,forceNew,new java.util.HashSet<String>(scheduledJob.allowedTools),
                                    new String[]{scheduledJob.id,scheduledJob.title},scheduledJob);   // W14：任务自带的扩展授权只在本回合有效
                            else h.loop.runUserTurn(currentText, currentImages, forceNew);
                            if(!dispatchTimingRecorded){h.loop.recordQueueWait(dispatchQueueMillis);dispatchTimingRecorded=true;}
                            synchronized(h) {
                                synchronized(h.session.pendingSupplements) {
                                    if(h.loop.lastTurnSucceeded() && !h.session.pendingSupplements.isEmpty()) {
                                        currentText="继续当前任务，先处理刚收到的补充要求";
                                        currentImages=null; forceNew=false;
                                        continue;
                                    }
                                }
                            }
                            if(scheduledTurn)finishScheduled(h,scheduledJob,h.loop.lastTurnSucceeded());
                            if (!h.loop.lastTurnSucceeded()) {
                                // Resume only an ordinary task stopped by the tool-round boundary.
                                // A queued user instruction, interruption, scheduled read-only job,
                                // or tool-free turn must never trigger unattended extra work.
                                boolean noSupplements;
                                synchronized(h.session.pendingSupplements) {noSupplements=h.session.pendingSupplements.isEmpty();}
                                if(!scheduledTurn && !h.deleted && !h.loop.wasInterrupted()
                                        && h.loop.lastTurnToolRounds()>0 && noSupplements
                                        && h.queuedSnapshot().isEmpty()
                                        && "paused".equals(h.session.taskState.status)
                                        && "round_limit".equals(h.session.taskState.pauseCode)
                                        && h.session.taskState.canAutomaticallyContinue()) {
                                    h.controller.onSystem("工具轮次边界已保存，正在自动续接未完成任务（有界且不重放用户指令）");
                                    automaticContinuation=true;
                                    continue;
                                }
                                if (!h.queuedSnapshot().isEmpty()) h.controller.onSystem("当前任务暂停/失败，后续队列保留，不会自动执行");
                                else if("round_limit".equals(h.session.taskState.pauseCode)
                                        && !h.session.taskState.canAutomaticallyContinue())
                                    h.controller.onSystem("自动续接预算已用尽，任务仍未完成；断点已保存，请人工检查后继续");
                                break;
                            }
                            SessionHandle.QueuedMessage queued;
                            synchronized(h) {
                                queued = h.pollQueued();
                                if(queued==null) h.running=false; // Atomic handoff with stage/promote.
                            }
                            if (queued == null) break;
                            persistQueue(h);
                            h.controller.onSystem("开始执行队列中的下一项任务");
                            currentText = queued.text;
                            currentImages = queued.images;
                            forceNew = true;
                            scheduledTurn = false;
                        }
                    } finally {
                        finishScheduled(h,scheduledJob,false); // no-op when the scheduled turn recorded its result
                        if (h.deleted) {
                            // 运行中被删除：runUserTurn 退出路径已把文件写回（deleted 对 AgentLoop 不可见），
                            // 此处补删，防重启后 restore 复活
                            try { ctx.store.delete(h.id); }
                            catch (Exception e) { notifyError("删除会话文件失败: " + e.getMessage()); }
                        }
                        if (h.finishDispatch(dispatchGeneration)) {
                            if (h.askPending) { // 中断路径 onAskUserDone 不回调，此处兜底复位
                                h.askPending = false;
                                h.askQuestion = null;
                                notifyAskChanged(h, false);
                            }
                            notifyRunningChanged(h, false);
                        }
                    }
                } catch (Exception e) {
                    finishScheduled(h,scheduledJob,false);
                    if (h.finishDispatch(dispatchGeneration)) {
                        if (h.askPending) { // 中断路径 onAskUserDone 不回调，此处兜底复位
                            h.askPending = false;
                            h.askQuestion = null;
                            notifyAskChanged(h, false);
                        }
                        notifyRunningChanged(h, false);
                    }
                    notifyError("任务执行异常: " + e.getMessage());
                }
            }
        });
    }

    public void stop(SessionHandle h) {
        if (h != null && h.running) {
            com.minion.core.diagnostics.DiagnosticLog.info("session-stop", "source=stop_action session=" + h.id);
            h.loop.interrupt(); // 只取消当前客户端；换模型后 in-flight 请求在旧（已退役）客户端上
            h.closeRetired();   // 一并取消旧客户端的流式请求，防「终止」失效等旧流自然结束（数分钟）
        }
    }

    /** 路线图 T16：停掉当前回合，把原请求以计划模式重新发一次（只读探索、产出计划供审批）。按钮文字已明说会停止，
     *  这是用户的显式决定。会话线程是单线程的：重发排在被中断的回合之后；执行模式只对这一条新任务生效。 */
    public void restartInPlanMode(SessionHandle h, com.minion.core.agent.IntentGuardNotice notice) {
        if (h == null || h.deleted || notice == null || !h.running) return;   // 回合已结束：没有可停止的东西，不重跑
        if (!ensureLoaded(h)) return;
        stop(h);
        h.loop.requestExecutionMode(com.minion.core.agent.ExecutionMode.PLAN);
        h.controller.onSystem("已停止当前执行，改为以计划模式重新开始这条请求（只读探索，产出计划供你审批）");
        send(h, notice.input, notice.images.isEmpty() ? null : new ArrayList<>(notice.images), true);
    }

    public void persistQueue(SessionHandle h) {
        if (!ensureLoaded(h)) return;
        WorkspaceCtx ctx=ctxByName.get(h.workspaceName);
        if(ctx!=null && !h.deleted) {
            try { ctx.store.saveQueue(h.session); }
            catch(Exception e) { notifyError("任务队列保存失败: " + e.getMessage()); }
        }
        for(Listener l:listeners) l.onSessionQueueChanged(h);
    }

    /** Default is queue; only an explicit promotion steers the running task. */
    public void stageGuidance(SessionHandle h, String text, List<ImagePart> images) {
        if(h==null || h.deleted) return;
        if(!ensureLoaded(h)) return;
        synchronized(h) {
            h.enqueue(text,images,true);
            persistQueue(h);
            if(!h.running) {
                SessionHandle.QueuedMessage next=h.pollQueued();
                persistQueue(h);
                if(next!=null) send(h,next.text,next.images,true);
            }
        }
    }

    public void promoteGuidance(SessionHandle h) {
        if(h==null || h.deleted) return;
        if(!ensureLoaded(h)) return;
        synchronized(h) {
            SessionHandle.QueuedMessage task=h.takeGuide();
            if(task==null) return;
            if(h.running) h.loop.offerSteering(task.text,task.images);
            else send(h,task.text,task.images,true);
            persistQueue(h);
        }
    }

    public void discardGuidance(SessionHandle h) {
        if(ensureLoaded(h)) { h.takeGuide(); persistQueue(h); }
    }

    /** 运行中补充：入 AgentLoop 挂起队列 + 发聊天标识事件（UI 事件仅在点击时发一次，注入不重发） */
    public void sendSupplement(final SessionHandle h, final String text) { sendSupplement(h, text, null); }

    /**
     * §2.3 三档优先发送：now=运行中则中断在途工具（loop.interrupt：已完成结果保留、
     * 未执行 tool_use 由既有中断路径补 interrupted 结果）并以队首任务续跑；
     * next=插队首（当前工具结束后优先）；later=队尾（既有语义）。空闲会话立即派发。
     */
    public String sendPrioritized(final SessionHandle h, final String text, final String priority) {
        if (h == null || text == null || text.trim().isEmpty()) return "消息为空";
        if (!ensureLoaded(h)) return "会话不可用";
        if ("now".equals(priority) && h.running && h.loop != null) {
            h.loop.interrupt();
            h.controller.onWarning("已请求中断当前任务（now 优先级），队列任务将接续执行");
        }
        int position = h.enqueue(text, null, false, priority);
        h.loop.persistQueue();
        if (!h.running) dispatchQueuedIfIdle(h);
        return "已按 " + priority + " 优先级入队，位置 " + position;
    }

    /** 空闲且有队列时立即派发队首（now/next 直达；失败保留在队列） */
    private void dispatchQueuedIfIdle(SessionHandle h) {
        try {
            SessionHandle.QueuedMessage next = h.pollQueued();
            if (next != null) {
                h.loop.persistQueue();
                send(h, next.text, next.images, true);
            }
        } catch (Exception ignored) { }
    }

    /** 运行中补充（带图）：图片占位并入聊天标识事件（聊天区不渲染图片本体） */
    public void sendSupplement(final SessionHandle h, final String text, final List<ImagePart> images) {
        if (h == null || ((text == null || text.trim().isEmpty())&&(images==null||images.isEmpty()))) return;
        if (!ensureLoaded(h)) return;
        h.loop.offerSteering(text, images);
    }

    /** 回答 AskUserQuestion：完成挂起的等待（未挂起时忽略）；回答作为工具结果回传继续本轮 */
    public void sendAnswer(final SessionHandle h, final String text) {
        sendAnswer(h, text, null);
    }

    /** 返回是否接收；失败时输入框保留草稿，不转成新任务或运行中补充。 */
    public boolean sendAnswer(final SessionHandle h, final String text, final List<ImagePart> images) {
        boolean accepted=h!=null&&!h.deleted&&h.running&&h.loop!=null&&h.loop.answerAskUser(text,images);
        if(accepted)promoteSession(h);return accepted;
    }

    public boolean sendAnswer(final SessionHandle h, final String text, final List<ImagePart> images, final String expectedQuestionId) {
        boolean accepted=h!=null&&!h.deleted&&h.running&&h.loop!=null&&h.loop.answerAskUser(text,images,expectedQuestionId);
        if(accepted)promoteSession(h);return accepted;
    }

    /** 当前工作空间 workDir（文件补全遍历根；无当前空间返回 null） */
    public String currentWorkspaceDir() {
        WorkspaceCtx ctx = ctxByName.get(currentWorkspaceName);
        return ctx == null ? null : ctx.workspace.workDir();
    }

    /** §10.10 转录：全量消息含完整工具输入输出（与消息/事件层同源——session.messages） */
    private String transcriptOf(SessionHandle h) {
        StringBuilder sb = new StringBuilder("转录（全量消息；q/Esc 关闭窗口退出）");
        synchronized (h.session.messages) {
            for (com.minion.core.llm.Message m : h.session.messages) {
                sb.append("\n[").append(m.role).append(']');
                if (m.content != null && !m.content.isEmpty()) sb.append(' ').append(m.content);
                if (m.toolCalls != null && !m.toolCalls.isEmpty())
                    for (com.minion.core.llm.ToolCall c : m.toolCalls)
                        sb.append("\n  → ").append(c.name).append('(').append(c.arguments).append(')');
            }
        }
        return sb.length() > 60000 ? sb.substring(0, 60000) + "\n…（已截断，完整见会话 JSONL）" : sb.toString();
    }

    /** §10.1 Alt+T：会话思考开关（model.thinking 翻转；下一轮请求生效） */
    public void toggleThinking() {
        boolean next = !Boolean.parseBoolean(config.get("model.thinking", "true"));
        config.set("model.thinking", String.valueOf(next));
        notifyConfigChange("model.thinking", String.valueOf(next));
        SessionHandle h = currentSession;
        if (h != null && h.controller != null)
            h.controller.onSystem("思考模式已" + (next ? "开启" : "关闭") + "（下一轮请求生效）");
    }

    /** §10.1 Shift+Tab：权限模式循环 read-only → workspace-write → full（会话内即时生效） */
    public String cyclePermissionMode() {
        String current = config.permissionMode();
        String next = "read-only".equals(current) ? "workspace-write"
                : "workspace-write".equals(current) ? "full" : "read-only";
        config.set("permission.mode", next);
        notifyConfigChange("permission.mode", next);
        return current + " → " + next;
    }

    /** 对话级权限选择。W14 起作用域是**当前这个对话**：它和它的子Agent 共用一扇自己的确认门，
     *  选了之后别的对话照旧按各自的级别弹确认；deny 规则仍拒绝。这个对话的选择随会话落盘，重启后还是它。
     *  workspace.json 里的项目级选择仍然保存，留作之后在本项目新建对话的起点。
     *  choice: default=逐次确认 / auto=自动审批 / full=完全授权。返回反馈文案。 */
    public String setConversationPermission(String choice) {
        SessionHandle h = currentSession;
        WorkspaceCtx ctx = h == null ? null : ctxByName.get(h.workspaceName);
        if (ctx == null) return "无活动会话，权限选择未生效";
        String normalized = choice == null ? "" : choice.trim().toLowerCase(java.util.Locale.ROOT);
        if (!isConversationPermission(normalized))
            return "对话权限：未知选项，未修改";
        if (!workspaces.setConversationPermission(ctx.name, normalized))
            return "对话权限保存失败，未修改；请检查安装目录 workspace.json 是否可写";
        // W14：只改当前这个对话的门；别的对话各自保持自己的级别
        ConfirmGate gate = ctx.gateFor(h.id);
        applyConversationPermission(gate, normalized);
        if (h.session != null) {
            h.session.conversationPermission = normalized;
            persistSnapshot(h);
        }
        if ("auto".equals(normalized))
            return "对话权限：自动审批——本对话（含它的子Agent）不再弹确认；本项目之后新建的对话也默认用它。已记住并在重启后保留（deny 规则仍拒绝）";
        if ("full".equals(normalized))
            return "对话权限：完全授权——本对话（含它的子Agent）高危操作直接放行；本项目之后新建的对话也默认用它。已记住并在重启后保留（deny 规则仍拒绝）";
        return "对话权限：默认——本对话恢复逐次确认；本项目之后新建的对话也默认逐次确认。已记住";
    }

    private static void applyConversationPermission(ConfirmGate gate, String choice) {
        String normalized = choice == null ? "default" : choice.trim().toLowerCase(java.util.Locale.ROOT);
        gate.clearSessionPermissionMode();
        if ("auto".equals(normalized)) {
            gate.setSessionAutoApprove(true);
        } else if ("full".equals(normalized)) {
            gate.setSessionPermissionMode("full");
            gate.setSessionAutoApprove(true);
        } else {
            gate.setSessionAutoApprove(false);
        }
    }

    /** H2 当前对话权限选择（由当前对话那扇门的会话态反推，供 GUI 选择器同步显示） */
    public String conversationPermission() {
        SessionHandle h = currentSession;
        WorkspaceCtx ctx = h == null ? null : ctxByName.get(h.workspaceName);
        if (ctx == null) return "default";
        ConfirmGate gate = ctx.gateFor(h.id);
        if (!gate.sessionAutoApprove()) return "default";
        return gate.effectiveMode() == com.minion.core.security.permission.PermissionContext.Mode.BYPASS
                ? "full" : "auto";
    }

    /** §4.7 二期通知：ConfigChange（运行时配置变更；活动会话 hook fire-and-forget） */
    private void notifyConfigChange(String key, String value) {
        SessionHandle h = currentSession;
        if (h == null || h.loop == null) return;
        try {
            if (h.loop.ccHookSystem().enabled()
                    && h.loop.ccHookSystem().matches(com.minion.core.hooks.HookSystem.CONFIG_CHANGE, "")) {
                com.google.gson.JsonObject p = new com.google.gson.JsonObject();
                p.addProperty("key", key);
                p.addProperty("value", value);
                h.loop.ccHookSystem().run(com.minion.core.hooks.HookSystem.CONFIG_CHANGE, "", p);
            }
        } catch (Exception ignored) { }
    }

    /** §10.1 Vim 模式（/vim 开关，默认关） */
    private volatile boolean vimEnabled;
    private volatile com.minion.core.ui.vim.VimMachine vim;
    public boolean vimEnabled() { return vimEnabled; }
    public com.minion.core.ui.vim.VimMachine vim() { return vim; }

    /** §10.1 快捷键注册表（默认表 + {jarDir}/.minion/keybindings.json 覆盖） */
    private volatile com.minion.core.ui.keybindings.KeyBindingRegistry keyBindings;
    public com.minion.core.ui.keybindings.KeyBindingRegistry keyBindings() {
        com.minion.core.ui.keybindings.KeyBindingRegistry k = keyBindings;
        if (k == null) {
            synchronized (this) {
                if (keyBindings == null)
                    keyBindings = new com.minion.core.ui.keybindings.KeyBindingRegistry()
                            .loadOverrides(jarDir.resolve(".minion").resolve("keybindings.json"));
                k = keyBindings;
            }
        }
        return k;
    }

    /** 路线图 T17：把文件固定到上下文 / 取消固定（成果列表的右键菜单用）。落盘在会话线程，结果回系统行。 */
    public void pinFile(final SessionHandle h, final String path, final boolean pin) {
        if (!ensureLoaded(h) || h.loop == null) return;
        h.pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    boolean changed = pin ? h.loop.pinFile(path) : h.loop.unpinFile(path);
                    h.controller.onSystem(changed ? (pin ? "已固定到上下文：" : "已取消固定：") + path + "（下一次压缩后"
                            + (pin ? "会优先重读" : "不再重读") + "）" : (pin ? "这个文件已经固定过了：" : "这个文件没有固定过：") + path);
                } catch (IllegalArgumentException invalid) {
                    h.controller.onSystem((pin ? "固定失败：" : "取消固定失败：") + invalid.getMessage());
                }
                notifyContextPrunablesChanged(h);
            }
        });
    }

    /** 路线图 T17：折叠一条历史工具输出（只在回合结束后）。成功后重放历史，时间轴那一行随即显示存根。 */
    public void pruneToolOutput(final SessionHandle h, final String callId) {
        if (!ensureLoaded(h) || h.loop == null) return;
        if (h.running) { h.controller.onSystem("任务运行中不能折叠工具输出，等本轮结束再操作"); return; }
        h.pool.execute(new Runnable() {
            @Override public void run() {
                com.minion.core.tools.ToolResult result = h.loop.pruneToolOutput(callId);
                h.controller.onSystem(result.output);
                if (result.ok) {
                    h.controller.replayHistory(h.session.messages);
                    notifyContextPrunablesChanged(h);
                }
            }
        });
    }

    /** 最大的几条工具输出与已固定的文件（上下文浮层、时间轴右键菜单据此显示可折叠项）。 */
    public java.util.List<Object[]> largestToolOutputs(SessionHandle h, int limit) {
        return h == null || h.loop == null ? java.util.Collections.<Object[]>emptyList() : h.loop.largestToolOutputs(limit);
    }

    private void notifyContextPrunablesChanged(SessionHandle h) {
        for (Listener l : listeners) l.onContextItemsChanged(h);
    }

    /** 斜杠命令本地分发：命中 → 聊天区回显命令 + 系统行结果（不入 LLM 历史）；未命中 → 按普通消息发送 */
    public void dispatchCommand(SessionHandle h, String text) {
        if (!ensureLoaded(h)) return;
        // §10.1 前缀模式：! = Bash 直执（不经过模型；输出经 taskControl 入上下文）；
        // & = 后台执行（立即返回任务 id，输出见 /tasks 任务面板）
        String trimmedPrefix = text == null ? "" : text.trim();
        if (trimmedPrefix.length() > 1 && trimmedPrefix.startsWith("!")) {
            h.controller.onUserMessage(text);
            // 放后台线程：确认卡要靠界面线程弹出，在界面线程上同步等确认会永久卡死（!git push、含 $() 的命令）；
            // 命令本身也可能跑很久（Bash 默认超时 120 秒），同步执行期间整个界面没有响应
            final SessionHandle target = h;
            final String command = trimmedPrefix.substring(1);
            if (!background(() -> target.controller.onSystem(bashDirect(target, command))))
                h.controller.onSystem("已拒绝：Minion 正在关闭");
            return;
        }
        if (trimmedPrefix.length() > 1 && trimmedPrefix.startsWith("&")) {
            h.controller.onUserMessage(text);
            h.controller.onSystem(backgroundDirect(h, trimmedPrefix.substring(1)));
            return;
        }
        String sessionResult = dispatchSessionCommand(h, text);
        if (sessionResult != null) {
            h.controller.onUserMessage(text);
            h.controller.onSystem(sessionResult);
            return;
        }
        String result = dispatcher.dispatch(h, text);
        if (result == null) { send(h, text); return; }
        // /new 会切到新打开的对话：回显与结果写到用户此刻看着的那个对话里（旧对话的事件列表已停用，写进去也看不到）
        SessionHandle view = currentSession != null && currentSession != h ? currentSession : h;
        view.controller.onUserMessage(text); // 仅展示回显，不注入 LLM 历史
        view.controller.onSystem(result);
    }

    /** §10.1 ! 前缀：Bash 直执（过 ConfirmGate 权限门；结果入上下文，不入模型往返） */
    private String bashDirect(SessionHandle h, String command) {
        try {
            WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
            if (ctx == null) return "无工作空间上下文";
            com.minion.core.tools.BashTool bash =
                    new com.minion.core.tools.BashTool(ctx.workspace, null, config);
            com.google.gson.JsonObject args = new com.google.gson.JsonObject();
            args.addProperty("command", command);
            if (!ctx.gateFor(h.id).check(bash, args)) return "已拒绝（权限确认未通过）";
            com.minion.core.tools.ToolResult r = bash.execute(args);
            String output = (r.output == null ? "" : r.output);
            String summary = "[! 直接执行] " + command + "\n" + (output.isEmpty() ? "（无输出）" : output);
            h.session.messages.add(com.minion.core.llm.Message.taskControl(summary));
            persist(h);
            return output.isEmpty() ? "（无输出，exit " + (r.ok ? 0 : "非零") + "）" : output;
        } catch (Exception e) {
            return "执行失败: " + e.getMessage();
        }
    }

    /** §10.1 & 前缀：后台执行（ProcessTool 唯一真源；实时输出与停止见 /tasks） */
    private String backgroundDirect(SessionHandle h, String command) {
        try {
            com.minion.core.tools.dev.ProcessTool process = processBySession.get(h.id);
            if (process == null) return "会话后台任务机制未初始化";
            com.google.gson.JsonObject args = new com.google.gson.JsonObject();
            args.addProperty("action", "start");
            args.addProperty("command", command);
            com.minion.core.tools.ToolResult r = process.execute(args);
            return r.ok ? "已转后台: " + (r.output == null ? command : r.output)
                    : "后台启动失败: " + r.output;
        } catch (Exception e) {
            return "后台启动失败: " + e.getMessage();
        }
    }

    /** 会话目录需要访问 manager/store，因此在通用 CommandDispatcher 之前本地处理。 */
    private String dispatchSessionCommand(SessionHandle h, String input) {
        if (input == null) return null;
        String trimmed = input.trim();
        if("/vim".equalsIgnoreCase(trimmed)) {   // §10.1 Vim 模式开关（默认关；不干扰普通输入）
            vimEnabled = !vimEnabled;
            vim = vimEnabled ? com.minion.core.ui.vim.VimMachine.create() : null;
            return "Vim 模式已" + (vimEnabled ? "开启（NORMAL；i 插入、Esc 返回；键位见 core/ui/vim）" : "关闭");
        }
        if("/keybindings".equalsIgnoreCase(trimmed) || "/键位".equalsIgnoreCase(trimmed))
            return keyBindings().describe();   // §10.1 快捷键注册表（keybindings.json 可覆盖）
        if("/verbose".equalsIgnoreCase(trimmed) || "/转录".equalsIgnoreCase(trimmed))
            return transcriptOf(h);           // §10.10 转录模式：全量消息含完整工具输入输出
        if("/budget".equalsIgnoreCase(trimmed)) return h.loop.contextBudget();
        if("/agents".equalsIgnoreCase(trimmed)) return h.session.taskState.render(null);
        if(trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("/agent ")) {
            String[] control=trimmed.split("\\s+",3);
            return control.length<3?"用法: /agent stop|resume|retry <完整子AgentID>":controlSubAgent(h,control[2],control[1]);
        }
        if (!(trimmed.equalsIgnoreCase("/sessions") || trimmed.toLowerCase().startsWith("/sessions ")
                || trimmed.equalsIgnoreCase("/session") || trimmed.toLowerCase().startsWith("/session "))) return null;
        String[] parts = trimmed.split("\\s+", 3);
        if ("/sessions".equalsIgnoreCase(parts[0])) {
            String query = parts.length > 1 ? trimmed.substring(trimmed.indexOf(' ') + 1).trim() : "";
            boolean archivedOnly = "archived".equalsIgnoreCase(query), all = "all".equalsIgnoreCase(query);
            WorkspaceCtx ctx = ctxByName.get(h.workspaceName); if (ctx == null) return "工作空间不存在";
            StringBuilder out = new StringBuilder("会话目录："); int count=0;
            for (SessionHandle item : ctx.sessions) {
                String hay=(item.title==null?"":item.title)+" "+item.preview()+" "+item.id;
                if(archivedOnly&&!item.session.archived)continue;
                if(!all&&!archivedOnly&&!query.isEmpty()&&!hay.toLowerCase().contains(query.toLowerCase()))continue;
                if(!all&&!archivedOnly&&query.isEmpty()&&item.session.archived)continue;
                out.append('\n').append(item.session.pinned?"[置顶] ":"").append(item.session.archived?"[归档] ":"")
                        .append(item.id).append("  ").append(item.title==null?"(新会话)":item.title).append(" — ").append(item.preview());count++;
            }
            return count==0?"未找到会话":out.append("\n共 ").append(count).append(" 个").toString();
        }
        if(parts.length<2)return "用法: /session pin|unpin|archive|unarchive|fork|export [路径]|import <路径>";
        String action=parts[1].toLowerCase();
        if("pin".equals(action)||"unpin".equals(action)){setPinned(h,"pin".equals(action));return h.session.pinned?"会话已置顶":"已取消置顶";}
        if("archive".equals(action)||"unarchive".equals(action)){h.session.archived="archive".equals(action);persist(h);notifyTitleChanged(h);return h.session.archived?"会话已归档（/sessions archived 查看）":"会话已恢复";}
        if("fork".equals(action))return forkSession(h);
        if("export".equals(action))return exportSession(h,parts.length>2?parts[2]:"");
        if("import".equals(action))return importSession(parts.length>2?parts[2]:"");
        return "未知会话操作: "+action;
    }

    private String forkSession(SessionHandle source) {
        SessionHandle fork=createSession((source.title==null?"会话":source.title)+"（副本）");if(fork==null)return "创建副本失败";
        Message[] copied=new Gson().fromJson(new Gson().toJson(source.session.messages),Message[].class);
        fork.session.messages.clear();if(copied!=null)fork.session.messages.addAll(java.util.Arrays.asList(copied));
        fork.titlePending=false;fork.session.title=fork.title;fork.controller.replayHistory(fork.session.messages);persistSnapshot(fork);notifyTitleChanged(fork);
        return "已创建会话副本: "+fork.id;
    }

    private String exportSession(SessionHandle h,String raw) {
        try { Path target=raw.trim().isEmpty()?Paths.get(h.session.workDir).resolve(".minion/session-exports").resolve(h.id+".md"):Paths.get(h.session.workDir).resolve(raw).normalize().toAbsolutePath();if(!PathsGuard.inside(h.session.workDir,target))return "导出路径必须位于工作区";if(target.getParent()!=null)Files.createDirectories(target.getParent());StringBuilder md=new StringBuilder("# ").append(h.title==null?h.id:h.title).append("\n\n");for(Message m:h.session.messages){md.append("## ").append(m.role).append("\n\n");if(m.content!=null)md.append(m.content).append("\n\n");if(m.reasoningContent!=null&&!m.reasoningContent.isEmpty())md.append("<details><summary>思考</summary>\n\n").append(m.reasoningContent).append("\n\n</details>\n\n");}Files.write(target,md.toString().getBytes(StandardCharsets.UTF_8));return "会话已导出: "+target;}catch(Exception e){return "导出失败: "+e.getMessage();}
    }

    private String importSession(String raw) {
        try {if(raw.trim().isEmpty())return "用法: /session import <工作区内 Markdown 路径>";WorkspaceCtx ctx=ctxByName.get(currentWorkspaceName);Path root=Paths.get(ctx.workspace.workDir()).toAbsolutePath().normalize(),source=root.resolve(raw).normalize().toAbsolutePath();if(!PathsGuard.inside(ctx.workspace.workDir(),source)||!Files.isRegularFile(source))return "导入文件不存在或越出工作区";if(Files.size(source)>2*1024*1024)return "导入文件超过 2MB，请先精简或分段";String body=new String(Files.readAllBytes(source),StandardCharsets.UTF_8);SessionHandle imported=createSession("导入-"+source.getFileName());imported.titlePending=false;imported.session.messages.add(Message.user("以下是导入的历史记录，请作为上下文参考：\n\n"+body));imported.controller.replayHistory(imported.session.messages);persistSnapshot(imported);notifyTitleChanged(imported);return "已导入为新会话: "+imported.id;}catch(Exception e){return "导入失败: "+e.getMessage();}
    }

    private void persist(SessionHandle h) {
        persist(h, false);
    }

    /** Direct transcript replacements (fork/import) must also record missing message events. */
    private void persistSnapshot(SessionHandle h) {
        persist(h, true);
    }

    private void persist(SessionHandle h, boolean snapshot) {
        if (!h.isLoaded() || h.deleted) return; // 列表占位对象绝不写回覆盖正文。
        WorkspaceCtx ctx = ctxByName.get(h.workspaceName);
        if (ctx == null) return;
        try {
            if (snapshot) ctx.store.save(h.session);
            else ctx.store.saveState(h.session);
        } catch (Exception e) {
            notifyError("会话落盘失败: " + e.getMessage());
        }
    }

    /** 是否有会话正在后台运行（窗口关闭确认用，跨工作空间） */
    public boolean hasRunning() {
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (h.running) return true;
            }
        }
        return false;
    }

    /** 关闭：终止所有运行中会话（窗口关闭时调用）。
     *  interrupt 后必须等工具池清理完（awaitToolsTerminated）：Bash 工具中断时
     *  killTree 清杀子进程需要时间，工具池是 daemon 线程，JVM 退出不等它——
     *  不等就退出会让 killTree 没跑完，bash 子进程变孤儿继续占 CPU（关窗残留实测根因）。
     *  工具任务中断后最多 killTree(5s)+join(5s) 结束，等 8s 足够；杀不掉的极端情况限时返回。 */
    /** §12.3 本地 IDE 桥接命令（/ide [status|start|stop|selection|diagnostics|open <file> [line]]） */
    public String ideCommand(SessionHandle h, String[] parts) {
        WorkspaceCtx curCtx = ctxByName.get(currentWorkspaceName);
        String workDir = (h != null && h.session != null && h.session.workDir != null && !h.session.workDir.isEmpty())
                ? h.session.workDir
                : (curCtx != null ? curCtx.workspace.workDir() : jarDir.toString());
        Path wsPath = Paths.get(workDir);
        String wsKey = ideBridgeKey(wsPath);
        String sub = parts.length >= 2 ? parts[1].toLowerCase(java.util.Locale.ROOT) : "status";

        if ("stop".equals(sub) || "disconnect".equals(sub) || "关闭".equals(sub)) {
            com.minion.core.bridge.IdeBridge existing = ideBridges.remove(wsKey);
            if (existing == null) return "当前工作区未启动本地 IDE 桥接。";
            existing.close();
            return "已关闭当前工作区的本地 IDE 桥接（锁文件已清理）。";
        }
        if ("start".equals(sub) || "connect".equals(sub) || "启动".equals(sub)) {
            try {
                com.minion.core.bridge.IdeBridge bridge = ensureIdeBridge(wsPath, wsKey);
                return bridge.statusText();
            } catch (Exception e) {
                return "启动本地 IDE 桥接失败: " + e.getMessage();
            }
        }
        if ("status".equals(sub) || "状态".equals(sub)) {
            com.minion.core.bridge.IdeBridge existing = ideBridges.get(wsKey);
            if (existing == null && config.ideBridgeEnabled()) {
                try { existing = ensureIdeBridge(wsPath, wsKey); }
                catch (Exception e) { return "启动本地 IDE 桥接失败: " + e.getMessage(); }
            }
            if (existing == null) {
                return "本地 IDE 桥接未启动（ide.bridge.enabled=" + config.ideBridgeEnabled() + "）。\n"
                        + "  - 输入 /ide start 立即启动回环监听（127.0.0.1）\n"
                        + "  - 或在配置中设置 ide.bridge.enabled=true 后自动监听\n"
                        + "  - 离线 VS Code 1.70+ 插件源码位于 tools/vscode-minion-bridge/";
            }
            return existing.statusText();
        }
        com.minion.core.bridge.IdeBridge bridge = ideBridges.get(wsKey);
        if (bridge == null || !bridge.isConnected()) {
            return "IDE 尚未连接，请先执行 /ide start 并在 VS Code 中连接 Minion IDE Bridge。";
        }
        try {
            if ("selection".equals(sub) || "选区".equals(sub)) {
                com.minion.core.bridge.IdeBridge.Selection sel = bridge.getSelection();
                if (sel.isEmpty()) return "IDE 当前无选区。";
                return "IDE 选区：" + sel.file + " (" + sel.startLine + ":" + sel.startColumn
                        + " - " + sel.endLine + ":" + sel.endColumn + ")\n" + sel.text;
            }
            if ("diagnostics".equals(sub) || "诊断".equals(sub)) {
                Path target = parts.length >= 3 ? Paths.get(parts[2]) : null;
                List<com.minion.core.bridge.IdeBridge.DiagnosticItem> items = bridge.getDiagnostics(target);
                if (items.isEmpty()) return "IDE 当前无诊断信息。";
                StringBuilder sb = new StringBuilder("IDE 诊断（共 " + items.size() + " 条）：");
                int limit = Math.min(items.size(), 30);
                for (int i = 0; i < limit; i++) {
                    com.minion.core.bridge.IdeBridge.DiagnosticItem d = items.get(i);
                    sb.append("\n  [").append(d.severity).append("] ").append(d.file)
                            .append(':').append(d.line).append(':').append(d.column)
                            .append(" — ").append(d.message);
                }
                if (items.size() > limit) sb.append("\n  … 其余 ").append(items.size() - limit).append(" 条已省略");
                return sb.toString();
            }
            if ("open".equals(sub) || "打开".equals(sub)) {
                if (parts.length < 3) return "用法：/ide open <工作区内文件路径> [行号]";
                int line = 1;
                if (parts.length >= 4) {
                    try { line = Math.max(1, Integer.parseInt(parts[3])); } catch (NumberFormatException ignored) { }
                }
                bridge.openFile(Paths.get(parts[2]), line, 1);
                return "已在 IDE 打开文件：" + parts[2] + "（第 " + line + " 行）";
            }
            return "用法：/ide [status | start | stop | selection | diagnostics [file] | open <file> [line]]";
        } catch (Exception e) {
            return "IDE 桥接操作失败: " + e.getMessage();
        }
    }

    /** 桥接表键：工作区目录 realpath（取不到时退回归一化绝对路径） */
    private static String ideBridgeKey(Path wsPath) {
        try { return wsPath.toRealPath().toString(); }
        catch (Exception e) { return wsPath.toAbsolutePath().normalize().toString(); }
    }

    private com.minion.core.bridge.IdeBridge ensureIdeBridge(Path wsPath, String wsKey) throws IOException {
        com.minion.core.bridge.IdeBridge existing = ideBridges.get(wsKey);
        if (existing != null && existing.isRunning()) return existing;
        // 与 MCP 闸门、插件批准共用同一个信任库实例（同一份 trust.json 各持一份内存副本时会互相覆盖批准）
        com.minion.core.security.ProjectTrustStore trustStore = config.trustStoreEnabled()
                ? com.minion.core.security.ProjectTrustStore.shared(jarDir) : null;
        com.minion.core.bridge.IdeBridge.PluginTrustApprover approver = trustStore == null ? null
                : (spec, check) -> confirmUi.ask("本地 IDE 插件信任确认（§10.9 / §12.3）\n插件: " + spec.preview()
                        + "\n原因: " + check.reason
                        + "\n指纹: " + check.actual
                        + "\n\n批准后此指纹持久生效，插件升级或改动后须重新批准。是否允许连接？")
                        == ConfirmUi.Decision.APPROVE;
        com.minion.core.bridge.IdeBridge created = new com.minion.core.bridge.IdeBridge(
                wsPath, com.minion.core.bridge.IdeBridge.defaultLockDir(), trustStore, approver).start();
        created.addListener(ideEvents);   // 路线图 T22：连接状态与选区推送给界面监听者
        com.minion.core.bridge.IdeBridge raced = ideBridges.putIfAbsent(wsKey, created);
        if (raced != null && raced.isRunning()) {
            created.close();
            return raced;
        }
        ideBridges.put(wsKey, created);
        return created;
    }

    /** 当前工作区的 IDE 桥接是否已连上 VS Code（路线图 T22，顶栏状态灯用）。 */
    public boolean ideConnected() {
        com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        return bridge != null && bridge.isConnected();
    }

    public boolean ideBridgeEnabled() { return config.ideBridgeEnabled(); }

    /** 取 IDE 当前选区（最多等 5 秒，放会话线程；拿不到时回调 null）。 */
    public void ideSelection(final SessionHandle h, final java.util.function.Consumer<com.minion.core.bridge.IdeBridge.Selection> done) {
        final com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        if (h == null || bridge == null || !bridge.isConnected()) { done.accept(null); return; }
        h.pool.execute(new Runnable() {
            @Override public void run() {
                try { done.accept(bridge.getSelection()); }
                catch (Exception unavailable) { done.accept(null); }
            }
        });
    }

    /** 在 VS Code 里打开工作区内的文件并定位到某一行（路线图 T22：点对话里的“路径:行号”）。 */
    public void ideOpenFile(final SessionHandle h, final Path file, final int line) {
        final com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        if (h == null || bridge == null || !bridge.isConnected() || file == null) return;
        h.pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    bridge.openFile(file, Math.max(1, line), 1);
                    h.controller.onSystem("已在 VS Code 打开 " + file.getFileName() + " 第 " + Math.max(1, line) + " 行");
                } catch (Exception failed) {
                    h.controller.onSystem("VS Code 打开失败（" + failed.getMessage() + "），可点“打开文件”用系统默认程序打开");
                }
            }
        });
    }

    public String ideClientName() {
        com.minion.core.bridge.IdeBridge bridge = currentIdeBridge();
        return bridge != null && bridge.isConnected() && bridge.connectedClient() != null ? bridge.connectedClient().ideName : "";
    }

    private com.minion.core.bridge.IdeBridge currentIdeBridge() {
        Path dir = currentWorkspacePath();
        return dir == null ? null : ideBridges.get(ideBridgeKey(dir));
    }

    /** ide.bridge.enabled=true 时打开工作区即自动监听（以前要手动 /ide start，状态灯永远是灰的）；默认关，零行为变化。 */
    public void autoStartIdeBridge() {
        if (!config.ideBridgeEnabled()) return;
        try {
            Path dir = currentWorkspacePath();
            if (dir != null) ensureIdeBridge(dir, ideBridgeKey(dir));
        } catch (Exception unavailable) {
            DiagnosticLog.warn("ide", "IDE 桥接自动启动失败（可 /ide start 重试）: " + unavailable.getMessage());
        }
    }

    private Path currentWorkspacePath() {
        WorkspaceCtx ctx = ctxByName.get(currentWorkspaceName);
        return ctx == null ? null : Paths.get(ctx.workspace.workDir());
    }

    /** 把桥接线程上的事件转给界面监听者（它们自己切回 FX 线程）。 */
    private final com.minion.core.bridge.IdeBridge.Listener ideEvents = new com.minion.core.bridge.IdeBridge.Listener() {
        @Override public void connectionChanged(boolean connected, com.minion.core.bridge.IdeBridge.ClientInfo client) {
            for (Listener l : listeners) l.onIdeConnectionChanged(connected, client == null ? "" : client.ideName);
        }
        @Override public void selectionChanged(com.minion.core.bridge.IdeBridge.Selection selection) {
            for (Listener l : listeners) l.onIdeSelectionChanged(selection);
        }
    };

    public void shutdown() {
        // 关闭后保留这个已关闭的实例，不要置空：下面才会中断各会话，会话线程收尾时的
        // notifyRunningChanged(false) 会经 notifier() 惰性重建——那样托盘图标会被再建一次，
        // 而那一次不会再被清理（关窗后图标残留的根因之一）。已关闭实例的 notify() 是空操作。
        notifier().close();
        navigationClosed=true;
        navigationSerial.incrementAndGet();
        navigationLoader.shutdownNow();
        jobClock.shutdownNow();
        branches.shutdownNow();
        for (com.minion.core.team.TeammateRunner runner : teamRunners.values()) {
            try { runner.stopAll(); } catch (RuntimeException ignored) { }
        }
        teamRunners.clear();
        for (com.minion.core.bridge.IdeBridge bridge : ideBridges.values()) {
            try { bridge.close(); } catch (Exception ignored) { }
        }
        ideBridges.clear();
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (!h.isLoaded()) { h.pool.shutdownNow(); continue; }
                if (h.running) h.loop.interrupt();
                shutdownSessionTools(h);
                h.loop.shutdown();
                h.loop.awaitToolsTerminated(8000); // 等 bash 等子进程清理完成，防孤儿残留
                h.pool.shutdownNow();
                h.closeAll(); // 关 okhttp 连接池/线程（当前 + 待回收），防 JVM 残留
            }
        }
    }

    /** 回收由开发工作台启动的后台服务，防止关窗/删会话后残留 cmd、Python 或 Node 进程。 */
    private static void shutdownSessionTools(SessionHandle h) {
        if (!h.isLoaded()) return;
        com.minion.core.tools.Tool tool = h.loop.registry().get("Process");
        if (tool instanceof ProcessTool) ((ProcessTool) tool).shutdown();
    }
}
