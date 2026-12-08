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
    /** W17 拆分：实现搬到了 PluginCenter，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final PluginCenter pluginCenter = new PluginCenter(this);

    /** W17 拆分：实现搬到了 RuntimeConfigurer，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final RuntimeConfigurer runtimeConfigurer = new RuntimeConfigurer(this);

    /** W17 拆分：实现搬到了 SessionLoader，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final SessionLoader sessionLoader = new SessionLoader(this);

    /** W17 拆分：实现搬到了 WorkspaceRegistry，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final WorkspaceRegistry workspaceRegistry = new WorkspaceRegistry(this);

    /** W17 拆分：实现搬到了 ToolAssembler，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final ToolAssembler toolAssembler = new ToolAssembler(this);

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

    public void focusFromNotification(final SessionHandle h) { workspaceRegistry.focusFromNotification(h); }

    /** 删除工作空间时等待会话退出的总超时（秒）：AgentLoop 中断后走退出落盘路径，正常远快于此 */
    static final long DELETE_TERMINATE_TIMEOUT_SECONDS = 5;

    private final ConfirmUi confirmUi;
    final Config config;
    final Path jarDir;
    private final WorkspaceManager workspaces;
    private final ModelManager models;
    final SkillSet skillSet; // 内置列表 + 项目实扫合并；建会话时取一次不可变快照
    final ToolPluginManager plugins; // 可为 null（测试）；可插拔工具的启用判定与配置来源
    final McpManager mcp; // 可为 null（测试）；MCP 服务器管理：惰性连接 + 工具补注册
    private final CommandDispatcher dispatcher; // 斜杠命令本地分发（GUI 输入路径）
    final SecretStore secretStore;
    /** §13.1 FeatureFlags：全部行为开关统一读取（/config 视图 + 会话内存覆盖） */
    final com.minion.core.config.FeatureFlags featureFlags;
    /** §10.9 每工作空间信任闸门缓存（workspace realpath → ProjectTrustStore+ConfirmUi 弹窗） */
    private final java.util.Map<String, com.minion.core.security.TrustGate> trustGates =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.security.TrustGate>();
    /** §12.3 每工作空间本地 IDE 桥接实例（workspace realpath → IdeBridge） */
    private final java.util.Map<String, com.minion.core.bridge.IdeBridge> ideBridges =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.bridge.IdeBridge>();
    /** §10.7 会话 → 后台进程唯一真源（newRegistry 登记；/tasks 与任务面板经此取注册表） */
    final java.util.Map<String, com.minion.core.tools.dev.ProcessTool> processBySession =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.tools.dev.ProcessTool>();
    final java.util.Map<SessionHandle,com.minion.core.agent.LocalJobs> localJobs=new java.util.concurrent.ConcurrentHashMap<SessionHandle,com.minion.core.agent.LocalJobs>();
    final java.util.Map<String,com.minion.core.agent.LocalJobs> ledgersBySession=new java.util.concurrent.ConcurrentHashMap<String,com.minion.core.agent.LocalJobs>();
    final java.util.Map<String,String> localJobErrors=new java.util.concurrent.ConcurrentHashMap<String,String>();
    private final java.util.concurrent.ScheduledExecutorService jobClock=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"minion-local-jobs");t.setDaemon(true);return t;});
    /** 会话线程/MCP 连接线程/jobClock 线程都会触发 notify*；写少读多，用 COW 防遍历-注册竞态 */
    private final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<Listener>();

    /** 工作空间名 → 上下文。除 FX 线程外，MCP 连接线程（registerMcpToolsToAllSessions）、
     *  jobClock 线程（tickJobs）与导航加载线程也会读——用并发容器，遍历不再依赖「仅 FX 线程」假设 */
    final Map<String, WorkspaceCtx> ctxByName = new java.util.concurrent.ConcurrentHashMap<String, WorkspaceCtx>();
    /** One local Team mailbox runner per workspace. */
    final Map<String, com.minion.core.team.TeammateRunner> teamRunners =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.team.TeammateRunner>();
    /** 技能快照按空间缓存。仅 FX 线程访问：读于 createSession / currentSkills（及构造期
     *  restoreSessions），失效于 updateWorkspace / renameWorkspace / deleteWorkspace 的同步段
     *  （finishDeleteWorkspace 的后台 daemon 段不触碰）——与 ctxByName 同一线程模型 */
    final Map<String, SkillSet.Result> skillCache = new java.util.concurrent.ConcurrentHashMap<String, SkillSet.Result>();
    String currentWorkspaceName;
    SessionHandle currentSession;

    /** 每工作空间上下文（空间级共享对象；工具注册与工作线程下沉到每会话）。
     *  name/store 可变：工作空间重命名时同步（store 目录已迁移，须重建指向新目录，防旧路径复活）。 */
    static class WorkspaceCtx {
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

    static boolean isConversationPermission(String value) { return WorkspaceRegistry.isConversationPermission(value); }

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
    public com.minion.core.agent.LocalJobs jobs(SessionHandle h)throws java.io.IOException { return runtimeConfigurer.jobs(h); }

    /** 按会话 ID 共享的同一份计划任务账本。CronTool（Agent 建任务）和上面的调度器（按时触发）必须拿同一个实例：
     *  账本只在构造时读一次文件、之后全在内存里，以前各 new 一个，Agent 建的任务调度器看不见，重启前不会触发，
     *  调度器下一次保存还会用旧的内存列表把它覆盖掉（2026-12-02 审查） */
    com.minion.core.agent.LocalJobs ledgerFor(String sessionId,Workspace ws)throws java.io.IOException{
        com.minion.core.agent.LocalJobs existing=ledgersBySession.get(sessionId);if(existing!=null)return existing;
        com.minion.core.agent.LocalJobs fresh=new com.minion.core.agent.LocalJobs(ws,
                Paths.get(ws.workDir()).resolve(".minion").resolve("reliability").resolve(sessionId));
        com.minion.core.agent.LocalJobs prior=ledgersBySession.putIfAbsent(sessionId,fresh);
        return prior==null?fresh:prior;
    }
    void reportJobError(SessionHandle h,Exception e) { runtimeConfigurer.reportJobError(h, e); }
    public void armJobs(SessionHandle h) { runtimeConfigurer.armJobs(h); }
    void tickJobs() { runtimeConfigurer.tickJobs(); }

    public WorkspaceManager workspaces() { return workspaces; }
    public Path sidebarPreferencesPath(){return jarDir.resolve("sidebar-view.json");}
    final java.util.concurrent.atomic.AtomicLong navigationSerial=new java.util.concurrent.atomic.AtomicLong();
    volatile boolean navigationClosed;
    // Separate from side-question/model work; a slow model must not block opening local history.
    final java.util.concurrent.ExecutorService navigationLoader=new java.util.concurrent.ThreadPoolExecutor(
            2,2,30,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<Runnable>(16),r->{
                Thread t=new Thread(r,"minion-session-navigation");t.setDaemon(true);return t;
            },new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    public void openSessionAcrossProjects(SessionHandle h,java.util.function.Consumer<String> feedback) { workspaceRegistry.openSessionAcrossProjects(h, feedback); }
    protected boolean prepareNavigation(SessionHandle h){return ensureLoaded(h,false);}
    boolean owns(SessionHandle h) { return workspaceRegistry.owns(h); }
    public void setArchived(SessionHandle h,boolean archived) { workspaceRegistry.setArchived(h, archived); }
    public ModelManager models() { return models; }
    /** MCP 管理器（设置窗 MCP 页/启用开关共用；Main 装配后非 null） */
    public McpManager mcpManager() { return mcp; }

    String mcpStatusText() { return pluginCenter.mcpStatusText(); }

    /** 斜杠命令分发器（同包的测试直接发命令用；界面走 dispatchCommand） */
    CommandDispatcher dispatcher() { return dispatcher; }

    String skillEvalCommand(final SessionHandle h, final String target) { return pluginCenter.skillEvalCommand(h, target); }

    /** 可插拔工具管理器（设置窗「插件与工具」页共用；Main 装配后非 null） */
    public ToolPluginManager plugins() { return plugins; }

    public void addListener(Listener l) { listeners.add(l); }

    void notifyTitleChanged(SessionHandle h) {
        for (Listener l : listeners) l.onSessionTitleChanged(h);
    }
    /** running 回调：会话空闲时顺带回收换模型遗留的旧客户端（防 okhttp 资源滞留） */
    void notifyRunningChanged(SessionHandle h, boolean running) {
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
    String outputStyleBody() {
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
    void notifyWorkspaceChanged() {
        autoStartIdeBridge();   // 路线图 T22：开启后打开工作区即监听
        for (Listener l : listeners) l.onWorkspaceChanged();
    }
    void notifyError(String msg) {
        DiagnosticLog.error("session", msg);
        for (Listener l : listeners) l.onError(msg);
    }
    void notifyAskChanged(SessionHandle h, boolean asking) {
        for (Listener l : listeners) l.onSessionAskChanged(h, asking, asking ? h.askQuestion : null);
    }
    void notifyCompressingChanged(SessionHandle h, boolean compressing) {
        for (Listener l : listeners) l.onCompressingChanged(h, compressing);
    }
    void notifyRetryProgress(SessionHandle h, RetryProgress p) {
        for (Listener l : listeners) l.onRetryProgress(h, p);
    }
    void notifyActivity(SessionHandle h, String activity) {
        for (Listener l : listeners) l.onSessionActivity(h, activity);
    }
    void notifyPhase(SessionHandle h, String phase) {
        for (Listener l : listeners) l.onSessionPhase(h, phase);
    }
    void notifyOutputDelta(SessionHandle h, String delta) {
        for (Listener l : listeners) l.onSessionOutputDelta(h, delta);
    }
    void notifyContextStats(SessionHandle h, int used, int max) {
        for (Listener l : listeners) l.onContextStatsChanged(h, used, max);
    }
    void notifyArtifactCreated(SessionHandle h, String path) {
        String preferred=com.minion.gui.artifact.ArtifactSelection.preferred(h.session);
        h.lastArtifactPath = preferred==null?path:preferred;
        for (Listener l : listeners) l.onArtifactCreated(h, path);
    }
    void notifySteeringReceiptChanged(SessionHandle h,com.minion.core.agent.SteeringReceipt receipt) {
        for(Listener l:listeners)l.onSteeringReceiptChanged(h,receipt.copy());
    }
    void notifyIntentGuardSuggested(SessionHandle h,com.minion.core.agent.IntentGuardNotice notice) {
        for(Listener l:listeners)l.onIntentGuardSuggested(h,notice);   // 通知对象不可变，各监听器共用一份
    }
    void notifySessionDeleted(SessionHandle h) {
        for (Listener l : listeners) l.onSessionDeleted(h);
    }

    void loadWorkspaceContexts() { workspaceRegistry.loadWorkspaceContexts(); }

    void restoreSessions(WorkspaceCtx ctx) { workspaceRegistry.restoreSessions(ctx); }

    public boolean ensureLoaded(final SessionHandle h) { return sessionLoader.ensureLoaded(h); }
    boolean ensureLoaded(final SessionHandle h,boolean reportError) { return sessionLoader.ensureLoaded(h, reportError); }

    void loadSession(WorkspaceCtx ctx, final SessionHandle h) throws IOException { sessionLoader.loadSession(ctx, h); }

    static boolean migrateLegacy150kSession(Session s, ModelConfig mc) { return SessionLoader.migrateLegacy150kSession(s, mc); }

    WorkspaceCtx buildCtx(WorkspaceConfig w) { return workspaceRegistry.buildCtx(w); }

    void applySkillEnhancements(AgentLoop loop, WorkspaceCtx ctx) { toolAssembler.applySkillEnhancements(loop, ctx); }

    static com.minion.core.skills.SkillPathActivation skillActivation(
            java.util.List<com.minion.core.skills.Skill> conditional, String workDir) { return ToolAssembler.skillActivation(conditional, workDir); }

    com.minion.core.security.TrustGate trustGateOf(WorkspaceCtx ctx) { return workspaceRegistry.trustGateOf(ctx); }

    Path tmpDirOf(String sessionId) { return workspaceRegistry.tmpDirOf(sessionId); }

    void deleteRecursively(Path dir) { workspaceRegistry.deleteRecursively(dir); }

    ToolRegistry newRegistry(WorkspaceCtx ctx, Session session) { return toolAssembler.newRegistry(ctx, session); }
    ToolRegistry newRegistry(WorkspaceCtx ctx, Session session, Workspace workspace) { return toolAssembler.newRegistry(ctx, session, workspace); }
    ToolRegistry newRegistry(WorkspaceCtx ctx, Session session, Workspace workspace,
                                     com.minion.core.team.TeamTools.RegistrationRole teamRole) { return toolAssembler.newRegistry(ctx, session, workspace, teamRole); }

    void registerMcpTools(ToolRegistry registry, McpServer server) { toolAssembler.registerMcpTools(registry, server); }

    void registerMcpToolsToAllSessions(McpServer server) { toolAssembler.registerMcpToolsToAllSessions(server); }

    void registerConnectedMcpTools(SessionHandle h) { toolAssembler.registerConnectedMcpTools(h); }

    public SessionHandle createSession(String title) { return sessionLoader.createSession(title); }

    SkillSet.Result skillsOf(String workspaceName) { return toolAssembler.skillsOf(workspaceName); }

    /** §7.2 插件运行时技能快照（loadPlugins 时刷新；null=无插件体系） */
    volatile List<Skill> pluginSkills;
    volatile List<com.minion.core.agent.AgentDefinitions.Definition> pluginAgents =
            Collections.emptyList();
    /** §7.2 插件命令快照（W6）：<插件>:<命令> 每次分发时读这里，所以重载对所有已打开的会话立即生效 */
    private volatile List<com.minion.core.plugins.PluginLoader.PluginCommand> pluginCommandsSnapshot =
            Collections.emptyList();
    /** §7.2 已批准的插件 hook（W6）：新会话装配时附上，重载时补给已打开的会话 */
    volatile List<com.minion.core.hooks.HookSystem.PluginHook> pluginHooks =
            Collections.emptyList();
    /** §7.2 已批准的插件脚本工具（W7）：新会话装配时注册，重载时与各会话里的注册对齐（立即生效） */
    volatile List<com.minion.core.plugins.ScriptToolDeclaration> pluginScriptTools = Collections.emptyList();
    /** §7.2 插件运行时（/plugin 处理与重载） */
    volatile com.minion.core.plugins.PluginLoader pluginLoader;
    /** 最近一次装载的结果（/plugin list 读它，不重新扫盘） */
    volatile com.minion.core.plugins.PluginLoader.Runtime pluginRuntime;
    /** 还有没批准的可执行能力的插件名（非空时，下一个新建的会话里提示一次怎么批准） */
    volatile List<String> pluginsAwaitingApproval = Collections.emptyList();
    volatile boolean approvalNoticePending;
    /** 当前插件快照（技能 + 子代理定义，带版本号，W8）：每次重载版本号加一，已打开的会话在下一轮开始前比对后刷新 */
    final java.util.concurrent.atomic.AtomicReference<com.minion.core.agent.PluginRuntimeSnapshot> pluginSnapshot =
            new java.util.concurrent.atomic.AtomicReference<>(com.minion.core.agent.PluginRuntimeSnapshot.empty());

    public List<com.minion.core.plugins.PluginLoader.PluginCommand> pluginCommandsSnapshot() { return pluginCenter.pluginCommandsSnapshot(); }

    public com.minion.core.plugins.PluginLoader.Runtime loadPlugins() { return pluginCenter.loadPlugins(); }

    /** 一次装载的原始结果：{@link #readPlugins} 的产物，还没有对各会话生效 */
    static final class PluginLoad {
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

    PluginLoad readPlugins() { return pluginCenter.readPlugins(); }

    com.minion.core.plugins.PluginLoader.Runtime applyPlugins(PluginLoad load) { return pluginCenter.applyPlugins(load); }

    // ==================== 设置页「插件与工具」的桥（2026-12-07 W9） ====================

    public com.minion.gui.plugin.PluginBridge pluginBridge() { return pluginCenter.pluginBridge(); }

    final class SettingsPluginBridge implements com.minion.gui.plugin.PluginBridge {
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

    static String declaredCapabilities(Path dir) { return ToolAssembler.declaredCapabilities(dir); }

    static int countBySuffix(Path dir, String suffix, boolean skillToolDirs) { return ToolAssembler.countBySuffix(dir, suffix, skillToolDirs); }

    static void badge(StringBuilder sb, String label, int count) { ToolAssembler.badge(sb, label, count); }

    void attachPluginHooksToAllSessions() { pluginCenter.attachPluginHooksToAllSessions(); }

    void syncManagedMcp(List<com.minion.core.plugins.PluginLoader.ManagedMcp> approved) { toolAssembler.syncManagedMcp(approved); }

    void removeMcpToolsFromAllSessions(String serverName) { toolAssembler.removeMcpToolsFromAllSessions(serverName); }

    // ==================== 声明式脚本工具（2026-12-07 W7） ====================

    com.minion.core.security.ProjectTrustStore scriptTrustStore() { return toolAssembler.scriptTrustStore(); }

    com.minion.core.plugins.ScriptToolRunner scriptRunner() { return toolAssembler.scriptRunner(); }

    void registerScriptTools(ToolRegistry registry,
                                     List<com.minion.core.plugins.ScriptToolDeclaration> declarations,
                                     Workspace workspace, Path tmpDir) { toolAssembler.registerScriptTools(registry, declarations, workspace, tmpDir); }

    void syncScriptTools() { toolAssembler.syncScriptTools(); }

    static List<Skill> skillsWithTools(List<Skill> skills) { return ToolAssembler.skillsWithTools(skills); }

    static List<com.minion.core.plugins.ScriptToolDeclaration> skillTools(Skill skill, List<String> issues) { return ToolAssembler.skillTools(skill, issues); }

    String registerSkillScriptTools(SessionHandle h) { return toolAssembler.registerSkillScriptTools(h); }

    void registerSkillToolsToAllSessions(String skillName) { toolAssembler.registerSkillToolsToAllSessions(skillName); }

    void removeSkillToolsFromAllSessions(String skillName) { toolAssembler.removeSkillToolsFromAllSessions(skillName); }

    String skillToolsListing() { return toolAssembler.skillToolsListing(); }

    String skillToolsCommand(String skillName, boolean approve) { return toolAssembler.skillToolsCommand(skillName, approve); }

    public com.minion.core.agent.RuntimeJobRegistry backgroundRegistryOf(String sessionId) { return toolAssembler.backgroundRegistryOf(sessionId); }

    public String stopBackgroundTask(String sessionId, String jobId) { return toolAssembler.stopBackgroundTask(sessionId, jobId); }

    SessionHandle sessionById(String sessionId) { return sessionLoader.sessionById(sessionId); }

    String dispatchMcpPrompt(SessionHandle h, String rest) { return pluginCenter.dispatchMcpPrompt(h, rest); }

    public String pluginCommand(String[] parts) { return pluginCenter.pluginCommand(parts); }

    static String reloadSummary(com.minion.core.plugins.PluginLoader.Runtime runtime) { return PluginCenter.reloadSummary(runtime); }

    String reloadAfterChange(String focusPlugin) { return pluginCenter.reloadAfterChange(focusPlugin); }

    String requestApprovalInBackground(String plugin, com.minion.core.plugins.PluginLoader.Runtime runtime) { return pluginCenter.requestApprovalInBackground(plugin, runtime); }

    /** 批准之后要做的事；返回一句附加说明（可空） */
    interface ApprovalAction { String run(); }

    String askApprovalInBackground(final String key,
            final List<com.minion.core.plugins.PluginLoader.Approval> pending,
            final com.minion.core.security.ProjectTrustStore store, final String subject, final ApprovalAction afterApprove) { return pluginCenter.askApprovalInBackground(key, pending, store, subject, afterApprove); }

    String approveExecutables(String key, String subject, List<com.minion.core.plugins.PluginLoader.Approval> approvals,
            com.minion.core.security.ProjectTrustStore store, ApprovalAction afterApprove) { return pluginCenter.approveExecutables(key, subject, approvals, store, afterApprove); }

    static String approvalMessage(String plugin, List<com.minion.core.plugins.PluginLoader.Approval> approvals) { return PluginCenter.approvalMessage(plugin, approvals); }

    String approvePlugin(String pluginName, com.minion.core.plugins.PluginInstaller installer) { return pluginCenter.approvePlugin(pluginName, installer); }

    String revokePlugin(String pluginName, com.minion.core.plugins.PluginInstaller installer) { return pluginCenter.revokePlugin(pluginName, installer); }

    static List<com.minion.core.plugins.PluginLoader.Approval> approvalsOf(
            com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin) { return PluginCenter.approvalsOf(runtime, plugin); }

    static String approvalLines(List<com.minion.core.plugins.PluginLoader.Approval> approvals) { return PluginCenter.approvalLines(approvals); }

    static String contributionsOf(com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin,
            Path cacheDir) { return PluginCenter.contributionsOf(runtime, plugin, cacheDir); }

    String projectSkillsDirOf(String workspaceName) { return workspaceRegistry.projectSkillsDirOf(workspaceName); }

    String projectMdOf(String workspaceName) { return workspaceRegistry.projectMdOf(workspaceName); }

    public List<Skill> currentSkills() { return toolAssembler.currentSkills(); }

    public com.minion.core.team.TeammateRunner teamRunner() { return runtimeConfigurer.teamRunner(); }

    com.minion.core.team.TeammateRunner teamRunnerFor(WorkspaceCtx ctx) { return runtimeConfigurer.teamRunnerFor(ctx); }

    public Path teamsRoot() { return runtimeConfigurer.teamsRoot(); }

    public List<String> teamPresetNames() { return runtimeConfigurer.teamPresetNames(); }
    public List<String> teamRoles(String preset) { return runtimeConfigurer.teamRoles(preset); }

    public String startTeamPreset(String team,String preset) { return runtimeConfigurer.startTeamPreset(team, preset); }

    public String stopTeam(String team) { return runtimeConfigurer.stopTeam(team); }

    /** 新建 LlmClient（模型配置工厂；GUI 弹窗切模型也用它） */
    public LlmClient newLlm(ModelConfig mc) {
        return new DeepSeekClient(mc.url, mc.apiKey, mc.modelName,
                mc.thinking, mc.reasoningEffort, mc.provider, mc.maxOutputTokens, mc.sessionId);
    }

    LlmClient newSessionLlm(ModelConfig mc) { return runtimeConfigurer.newSessionLlm(mc); }

    void addModelRoleRoute(
            Map<String, com.minion.core.llm.RoleRoutedLlmClient.RoleFactory> routes,
            String role, ModelConfig primary) { runtimeConfigurer.addModelRoleRoute(routes, role, primary); }

    String reviewModelDisplay() { return runtimeConfigurer.reviewModelDisplay(); }

    public String rewindListFor(Session s) { return sessionLoader.rewindListFor(s); }

    public String rewindExecuteFor(Session s, String eventId, String mode) { return sessionLoader.rewindExecuteFor(s, eventId, mode); }

    String rewindList(Session s) { return sessionLoader.rewindList(s); }

    String rewindExecute(Session s, String eventId, String mode) { return sessionLoader.rewindExecute(s, eventId, mode); }

    SessionHandle handleOf(Session s) { return sessionLoader.handleOf(s); }

    public String doctorText() { return pluginCenter.doctorText(); }

    static String rgMachineType(java.nio.file.Path exe) throws java.io.IOException { return PluginCenter.rgMachineType(exe); }

    static void check(StringBuilder out, String name, java.util.function.Supplier<String> probe) { PluginCenter.check(out, name, probe); }

    static boolean knownDynamicKey(String key) { return PluginCenter.knownDynamicKey(key); }

    static String probeCommand(String... cmd) { return PluginCenter.probeCommand(cmd); }

    public String statsText() { return pluginCenter.statsText(); }

    String switchFallbackModel(AgentLoop loop, WorkspaceCtx ctx, Session parent, String modelName) { return runtimeConfigurer.switchFallbackModel(loop, ctx, parent, modelName); }

    void registerCostPrices(AgentLoop loop, Session parent) { runtimeConfigurer.registerCostPrices(loop, parent); }

    static Double doubleOrNull(String v) { return RuntimeConfigurer.doubleOrNull(v); }

    void followPluginSnapshot(final java.util.function.Supplier<String> workspaceName, final AgentLoop loop) { runtimeConfigurer.followPluginSnapshot(workspaceName, loop); }

    void configureAgentRuntime(AgentLoop loop,WorkspaceCtx ctx,Session parent) { runtimeConfigurer.configureAgentRuntime(loop, ctx, parent); }

    void releaseChildRuntime(String childSessionId) { runtimeConfigurer.releaseChildRuntime(childSessionId); }

    String modelDisplayForTier(String tier) { return runtimeConfigurer.modelDisplayForTier(tier); }

    public void configureAgentDefaults(SessionHandle h,String model,String mode,String tools) { runtimeConfigurer.configureAgentDefaults(h, model, mode, tools); }

    public void configureContext(SessionHandle h,String profile,int safeWindow) { runtimeConfigurer.configureContext(h, profile, safeWindow); }
    public void resetObservedContext(SessionHandle h) { runtimeConfigurer.resetObservedContext(h); }

    public String controlSubAgent(SessionHandle h,String id,String action) { return runtimeConfigurer.controlSubAgent(h, id, action); }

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

    ModelConfig modelForSession(Session session) { return runtimeConfigurer.modelForSession(session); }

    public boolean selectModelForSession(SessionHandle h, String name) { return runtimeConfigurer.selectModelForSession(h, name); }

    List<String> modelNames() { return runtimeConfigurer.modelNames(); }

    public String modelSwitchFeedback(SessionHandle h, String name) { return runtimeConfigurer.modelSwitchFeedback(h, name); }

    void replaceSessionModel(SessionHandle h, ModelConfig mc) { runtimeConfigurer.replaceSessionModel(h, mc); }

    void configureSafeContext(ContextManager cm, ModelConfig mc, Session session) { runtimeConfigurer.configureSafeContext(cm, mc, session); }

    com.minion.core.context.TokenCalibrationStore tokenCalibrationStore;

    com.minion.core.context.TokenCalibrationStore tokenCalibrationStore() { return runtimeConfigurer.tokenCalibrationStore(); }

    static int safeContextLimit(ModelConfig mc, Session session) { return RuntimeConfigurer.safeContextLimit(mc, session); }

    public void applyModelChanged() { runtimeConfigurer.applyModelChanged(); }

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

    void saveSessionOrder(WorkspaceCtx ctx) { sessionLoader.saveSessionOrder(ctx); }

    void promoteSession(SessionHandle h) { sessionLoader.promoteSession(h); }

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
    static boolean anyRunning(WorkspaceCtx ctx) {
        if (ctx == null) return false;
        for (SessionHandle s : ctx.sessions) if (s.running) return true;
        return false;
    }

    /** 把共用的工作区放回装载前的样子：当前目录与切入的 worktree（都没有就什么都不做） */
    static void putBackWorkingDirectory(com.minion.core.tools.Workspace shared, Path cwd, Path worktree) {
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

    public boolean switchWorkspace(String name) { return workspaceRegistry.switchWorkspace(name); }

    void syncMcpRoots() { workspaceRegistry.syncMcpRoots(); }

    public boolean addWorkspace(String name, String workDir, String projectMd, String projectSkillsDir) { return workspaceRegistry.addWorkspace(name, workDir, projectMd, projectSkillsDir); }

    public String newConversationIn(String projectQuery) { return workspaceRegistry.newConversationIn(projectQuery); }

    public List<String> workspaceNames() { return workspaceRegistry.workspaceNames(); }

    public boolean newConversationWithoutSession(String text) { return workspaceRegistry.newConversationWithoutSession(text); }

    public boolean renameWorkspace(String oldName, String newName) { return workspaceRegistry.renameWorkspace(oldName, newName); }

    public boolean updateWorkspace(String name, String workDir, String projectMd, String projectSkillsDir) { return workspaceRegistry.updateWorkspace(name, workDir, projectMd, projectSkillsDir); }

    public boolean moveWorkspace(String name, int newIndex) { return workspaceRegistry.moveWorkspace(name, newIndex); }

    public boolean deleteWorkspace(final String name) { return workspaceRegistry.deleteWorkspace(name); }

    void finishDeleteWorkspace(WorkspaceCtx ctx, String name) { workspaceRegistry.finishDeleteWorkspace(ctx, name); }

    /** 发送：新会话（titlePending）先本地置标题，再跑正式任务 */
    public void send(final SessionHandle h, final String text) { send(h, text, null); }

    /** 发送（带图）：图片随消息以 OpenAI 视觉 content 数组传给模型 */
    public void send(final SessionHandle h, final String text, final List<ImagePart> images) {
        send(h, text, images, false);
    }

    private void send(final SessionHandle h, final String text, final List<ImagePart> images, final boolean queuedTask) {
        send(h,text,images,queuedTask,null);
    }

    static String scheduledPrompt(com.minion.core.agent.LocalJobs.Job job) { return RuntimeConfigurer.scheduledPrompt(job); }

    void sendScheduled(final SessionHandle h,final com.minion.core.agent.LocalJobs.Job job) { runtimeConfigurer.sendScheduled(h, job); }

    void finishScheduled(SessionHandle h,com.minion.core.agent.LocalJobs.Job job,boolean success) { runtimeConfigurer.finishScheduled(h, job, success); }

    void send(final SessionHandle h, final String text, final List<ImagePart> images, final boolean queuedTask,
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

    public void persistQueue(SessionHandle h) { sessionLoader.persistQueue(h); }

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

    public String currentWorkspaceDir() { return workspaceRegistry.currentWorkspaceDir(); }

    String transcriptOf(SessionHandle h) { return workspaceRegistry.transcriptOf(h); }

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

    public String setConversationPermission(String choice) { return workspaceRegistry.setConversationPermission(choice); }

    static void applyConversationPermission(ConfirmGate gate, String choice) { WorkspaceRegistry.applyConversationPermission(gate, choice); }

    public String conversationPermission() { return workspaceRegistry.conversationPermission(); }

    void notifyConfigChange(String key, String value) { workspaceRegistry.notifyConfigChange(key, value); }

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

    String forkSession(SessionHandle source) { return sessionLoader.forkSession(source); }

    String exportSession(SessionHandle h,String raw) { return sessionLoader.exportSession(h, raw); }

    String importSession(String raw) { return sessionLoader.importSession(raw); }

    void persist(SessionHandle h) { sessionLoader.persist(h); }

    void persistSnapshot(SessionHandle h) { sessionLoader.persistSnapshot(h); }

    void persist(SessionHandle h, boolean snapshot) { sessionLoader.persist(h, snapshot); }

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
    static String ideBridgeKey(Path wsPath) {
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

    Path currentWorkspacePath() { return workspaceRegistry.currentWorkspacePath(); }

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
    static void shutdownSessionTools(SessionHandle h) {
        if (!h.isLoaded()) return;
        com.minion.core.tools.Tool tool = h.loop.registry().get("Process");
        if (tool instanceof ProcessTool) ((ProcessTool) tool).shutdown();
    }

    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法 / 字段的声明被测试钉住（按源码核对，或测试子类里有同名变量），不能放宽可见性；协作者经这些包内可见的入口进入，行为与原来相同 */
    /** W17 拆分：workspaces 字段保持 private（测试子类里有同名变量），协作者经此读取 */
    WorkspaceManager workspacesForCollaborator() { return workspaces; }
    /** W17 拆分：confirmUi 字段保持 private（测试子类里有同名变量），协作者经此读取 */
    ConfirmUi confirmUiForCollaborator() { return confirmUi; }
    /** W17 拆分：ideBridges 字段保持 private（测试子类里有同名变量），协作者经此读取 */
    java.util.Map<String, com.minion.core.bridge.IdeBridge> ideBridgesForCollaborator() { return ideBridges; }
    /** W17 拆分：trustGates 字段保持 private（测试子类里有同名变量），协作者经此读取 */
    java.util.Map<String, com.minion.core.security.TrustGate> trustGatesForCollaborator() { return trustGates; }
    /** W17 拆分：listeners 字段保持 private（测试子类里有同名变量），协作者经此读取 */
    List<Listener> listenersForCollaborator() { return listeners; }

    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法 / 字段的声明被测试钉住（按源码核对，或测试子类里有同名变量），不能放宽可见性；协作者经这些包内可见的入口进入，行为与原来相同 */
    /** W17 拆分：models 字段保持 private（测试子类里有同名变量），协作者经此读取 */
    ModelManager modelsForCollaborator() { return models; }

    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法 / 字段的声明被测试钉住（按源码核对，或测试子类里有同名变量），不能放宽可见性；协作者经这些包内可见的入口进入，行为与原来相同 */

    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法 / 字段的声明被测试钉住（按源码核对，或测试子类里有同名变量），不能放宽可见性；协作者经这些包内可见的入口进入，行为与原来相同 */
    /** W17 拆分：pluginCommandsSnapshot 字段保持 private（测试子类里有同名变量），协作者经此读取 / 写入 */
    List<com.minion.core.plugins.PluginLoader.PluginCommand> pluginCommandsSnapshotForCollaborator() { return pluginCommandsSnapshot; }
    void pluginCommandsSnapshotForCollaborator(List<com.minion.core.plugins.PluginLoader.PluginCommand> value) { pluginCommandsSnapshot = value; }
}
