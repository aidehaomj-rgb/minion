package com.minion.gui.session;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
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
import com.minion.core.tools.ToolResult;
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
    /** W17 拆分：实现搬到了 SessionQueries，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final SessionQueries sessionQueries = new SessionQueries(this);

    /** W17 拆分：实现搬到了 SessionDispatcher，这里只剩转调；状态仍在本类，协作者经 manager 读写 */
    final SessionDispatcher sessionDispatcher = new SessionDispatcher(this);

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
        /** WP20 §9.4：这个会话的任务清单或对账状态变了（模型线程 / 会话线程上回调，可能很密）。只带已经落盘的事实；
         *  界面据此在 FX 线程合并刷新，不等下一次 1 秒轮询；后台会话只更新缓存，不重绘。 */
        default void onTaskBoardChanged(SessionHandle h, com.minion.core.agent.TaskBoardEvent event) { }
        default void onSessionQueueChanged(SessionHandle h) { }
        /** W14：用户点了「任务结束」的气泡通知——对话已经打开（focusFromNotification 里），界面把主窗口提到前面 */
        default void onNotificationClicked(SessionHandle h) { }
    }

    public void focusFromNotification(final SessionHandle h) { workspaceRegistry.focusFromNotification(h); }

    /** 界面装配：/rewind 无参时由主窗口打开回退选择器（对话框）；任务运行中等检查在命令里做 */
    public void setRewindOpener(java.util.function.Consumer<SessionHandle> opener) { this.rewindOpener = opener; }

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
    final CommandDispatcher dispatcher; // 斜杠命令本地分发（GUI 输入路径）
    /** /rewind 无参时打开界面选择器（MainWindow 装配）；测试 / 无界面时为空，命令退回文本清单 */
    private volatile java.util.function.Consumer<SessionHandle> rewindOpener;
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
    /** WP14：每个会话的自动化调度器（账本 + 账本目录里的调度锁 + 唤醒），和 {@link #localJobs} 一样按会话句柄缓存 */
    final java.util.Map<SessionHandle,com.minion.core.agent.AutomationScheduler> automationSchedulers=new java.util.concurrent.ConcurrentHashMap<SessionHandle,com.minion.core.agent.AutomationScheduler>();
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
    /** 技能快照按空间缓存。会话装配线程（FX）、会话加载线程读；插件重载（命令线程）、改空间配置、技能增删时作废 */
    final Map<String, SkillSet.Result> skillCache = new java.util.concurrent.ConcurrentHashMap<String, SkillSet.Result>();
    /** 技能快照缓存的代数：每作废一次加一。扫描之前记下、扫完再对一遍——对不上说明扫描期间作废过，那份结果是旧的 */
    final java.util.concurrent.atomic.AtomicLong skillCacheGeneration = new java.util.concurrent.atomic.AtomicLong();

    /** 技能快照缓存整个作废（插件重载、技能增删）。作废之前开始的那次扫描不许把结果放回去（2026-12-10 复核） */
    void invalidateSkillCache() {
        skillCacheGeneration.incrementAndGet();
        skillCache.clear();
    }

    /** 某个空间的技能快照作废（改空间配置、改名、删除）；同上 */
    void invalidateSkillCache(String workspaceName) {
        skillCacheGeneration.incrementAndGet();
        skillCache.remove(workspaceName);
    }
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

        /** 2.4.46：主会话没了时，它自己和它派出的子 Agent 的确认门一起忘掉（子会话号以「主会话号-agent-」开头） */
        void forgetGateFamily(String rootSessionId) {
            if (rootSessionId == null || rootSessionId.trim().isEmpty()) return;
            String root = rootSessionId.trim(), prefix = root + "-agent-";
            for (String key : sessionGates.keySet())
                if (key.equals(root) || (key.startsWith(prefix) && key.length() > prefix.length())) sessionGates.remove(key);
        }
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
                .lspDoctor(() -> com.minion.core.tools.dev.LspServerCatalog.doctorReport(config))
                .workQueue(this::workQueueCommand)
                .plugin(this::pluginCommand)
                .ide(this::ideCommand)
                .computer(this::computerCommand)
                .taskRegistry(h -> backgroundRegistryOf(h.id))
                .styleCatalog(h -> outputStyleCatalog())
                .styleSetter((h, name) -> config.set("output.style", name))
                .themeSetter(id -> config.set("ui.theme", id))
                .mcpPrompt(this::dispatchMcpPrompt)
                // §7.2 插件命令（W6）：清单每次分发时取（重载后立即生效），展开后的正文走同一条 send 路径
                .pluginCommands(this::pluginCommandsSnapshot)
                .pluginPromptSender((h, text) -> send(h, text))
                .mcpStatus(this::mcpStatusText)
                // /sites（内网浏览器方案 BR15）：每次分发时取浏览器插件那一份档案目录；没装配插件 = 没接线
                .siteStore(() -> plugins == null ? null : plugins.browserManager().sites())
                // /sites 站点健康摘要（2.4.44 M8）：只读当前 browser 开关配置，不回显凭据
                .browserConfig(() -> plugins == null ? null : plugins.browserManager().config())
                // /preset office（2.4.44 M6）：显式 apply 才写 config.properties / tools.json，先备份到 .minion 下
                .presetJarDir(() -> jarDir)
                // /flow（内网浏览器方案 BR16）：同上，取浏览器插件那一份流程目录
                .flowStore(() -> plugins == null ? null : plugins.browserManager().flows())
                .skillEval(this::skillEvalCommand)
                // /btw（组合 A P0-1）：旁路只读问答；开关关掉时逐字回到接线前的占位提示
                .sideConversation(this::sideConversationCommand)
                // /effort（组合 A P0-2）：本会话的推理力度覆盖；没接线时逐字回到接线前的提示
                .effort(this::effortCommand)
                // /handoff（2.4.46 组合 1）：本会话的模型切换账本，只读
                .handoff((h, argument) -> h == null || h.loop == null ? "无活动会话" : h.loop.handoffText())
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
                })
                .rewindOpener(h -> {
                    java.util.function.Consumer<SessionHandle> opener = rewindOpener;
                    if (opener != null) opener.accept(h);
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

    /** 真正发起整理（到点后调用）。有模型：后台线程读会话提炼候选；没有：只重建索引。
     *  有对话正在跑的时候不发起带模型的那一种：侧路请求会抢它正用的带宽。排下去的 5 分钟里、或者两次整点之间，
     *  用户完全可能接着问（2026-12-10 审计 P1 #33）；等下次空闲窗口 / 下个整点再试 */
    private void attemptDream(WorkspaceCtx ctx, String sessionId, com.minion.core.llm.LlmClient review) {
        if (!config.memoryDreamEnabled() || ctx == null) return;
        if (!shouldDreamWithModel(ctx, review)) return;
        Path root = Paths.get(ctx.workspace.workDir());
        Path sessions = WorkspaceManager.sessionDirFor(jarDir, ctx.name);
        if (review == null)
            com.minion.core.context.MemoryConsolidator.runIfEnabled(true, root, sessionId, sessions, config.memoryDreamMinHours());
        else
            com.minion.core.context.MemoryConsolidator.dreamAsync(review, config.memoryAutoApproveVerified(),
                    root, sessionId, sessions, config.memoryDreamMinHours());
    }

    /** 这次要不要往下走：带模型的整理要求这个空间里没有对话在跑；只重建索引的那一种不受影响 */
    static boolean shouldDreamWithModel(WorkspaceCtx ctx, com.minion.core.llm.LlmClient review) {
        if (review == null) return true;
        if (anyRunning(ctx)) {
            DiagnosticLog.info("memory-dream", "跳过整理：这个空间里有对话正在运行");
            return false;
        }
        return true;
    }
    public com.minion.core.agent.LocalJobs jobs(SessionHandle h)throws java.io.IOException { return runtimeConfigurer.jobs(h); }
    /** WP14：这个会话的自动化调度器（装配见 {@code RuntimeConfigurer#scheduler}）。没装配过的运行面拿到的是异常，不假成功 */
    public com.minion.core.agent.AutomationScheduler automationScheduler(SessionHandle h)throws java.io.IOException { return runtimeConfigurer.scheduler(h); }
    /** WP14：这个会话已经装配好的自动化调度器；还没装配（没有可调度的任务、或者是一次性的运行面）时为 null。
     *  调用方据此明确回 scheduler_unavailable，不假成功——要调度就显式调上面那个 {@link #automationScheduler} */
    com.minion.core.agent.AutomationScheduler assembledAutomationScheduler(String sessionId){
        for(SessionHandle h:automationSchedulers.keySet())if(h.id.equals(sessionId))return automationSchedulers.get(h);
        return null;
    }
    /** WP14：自动化调度器的每一拍跑在这个单线程定时器上（和每 10 秒的兜底轮询是同一个线程，不会并发改账本） */
    java.util.concurrent.Executor jobWorker(){return jobClock;}

    /** 按会话 ID 共享的同一份计划任务账本。CronTool（Agent 建任务）和上面的调度器（按时触发）必须拿同一个实例：
     *  账本只在构造时读一次文件、之后全在内存里，以前各 new 一个，Agent 建的任务调度器看不见，重启前不会触发，
     *  调度器下一次保存还会用旧的内存列表把它覆盖掉（2026-12-02 审查） */
    com.minion.core.agent.LocalJobs ledgerFor(String sessionId,Workspace ws)throws java.io.IOException{
        com.minion.core.agent.LocalJobs existing=ledgersBySession.get(sessionId);if(existing!=null)return existing;
        // 扩展授权带封条，密钥在安装目录下（工作区之外）：jobs.json 本身在项目里，模型改得动（2026-12-10 审计 P1 #28）
        com.minion.core.agent.LocalJobs fresh=new com.minion.core.agent.LocalJobs(ws,
                Paths.get(ws.workDir()).resolve(".minion").resolve("reliability").resolve(sessionId),
                com.minion.core.agent.GrantSeal.forHome(jarDir));
        com.minion.core.agent.LocalJobs prior=ledgersBySession.putIfAbsent(sessionId,fresh);
        return prior==null?fresh:prior;
    }
    /** 这个对话的确认门（项目门的会话视图）。对话还没装载过（没有 AgentLoop）也拿得到：自动化窗口给没打开过的历史对话
     *  授予扩展授权时要用它——以前那种情况直接没有门可问，授权永远确认不了（2026-12-10 审计 P1 #28） */
    public com.minion.core.tools.confirm.ConfirmGate gateFor(SessionHandle h) {
        WorkspaceCtx ctx = h == null ? null : ctxByName.get(h.workspaceName);
        return ctx == null || !ctx.sessions.contains(h) ? null : ctx.gateFor(h.id);
    }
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
    public void setArchived(SessionHandle h,boolean archived) { workspaceRegistry.setArchived(h, archived); }
    public ModelManager models() { return models; }
    /** MCP 管理器（设置窗 MCP 页/启用开关共用；Main 装配后非 null） */
    public McpManager mcpManager() { return mcp; }

    String mcpStatusText() { return pluginCenter.mcpStatusText(); }

    /** 斜杠命令分发器（同包的测试直接发命令用；界面走 dispatchCommand） */
    CommandDispatcher dispatcher() { return dispatcher; }

    String skillEvalCommand(final SessionHandle h, final String target) { return pluginCenter.skillEvalCommand(h, target); }

    /**
     * /btw 旁路只读问答（组合 A P0-1）：在<b>旁路线程</b>上发一次不带任何工具的纯文本请求，
     * 立即回一句「已发出」，答案稍后经会话的命令回复行回显（不进 LLM 历史、不写会话主对话轮次）。
     *
     * <p>开关 {@code agent.sideConversation.enabled} 关掉时逐字回到接线前的占位提示；没有问题时给用法。
     * 主线正在跑也安全：旁路不碰会话的串行队列、不取消在途的流与工具、不触发空闲续接。
     */
    String sideConversationCommand(final SessionHandle h, final String question) {
        if (question == null || question.trim().isEmpty())
            return com.minion.core.agent.SideConversationService.USAGE;
        if (!config.sideConversationEnabled())
            return com.minion.core.agent.SideConversationService.NOT_AVAILABLE;
        if (h == null || h.deleted) return "无活动会话";
        if (h.loop == null && !ensureLoaded(h)) return "会话加载失败";
        com.minion.core.agent.SideConversationService service = h.sideConversation;
        if (service == null) {
            synchronized (h) {
                service = h.sideConversation;
                if (service == null) {
                    service = new com.minion.core.agent.SideConversationService(
                            new SessionSideChannel(this, h, () -> config.sideConversationReadToolsEnabled()
                                    ? com.minion.core.agent.SideConversationReadTools.filter(h.loop.registry().all())
                                    : java.util.Collections.<com.minion.core.tools.Tool>emptyList()),
                            () -> sideConversationBackground(h),
                            text -> h.controller.onSystem(text),
                            com.minion.core.agent.SideConversationService.DEFAULT_TIMEOUT_MS,
                            () -> config.sideConversationEnabled());
                    h.sideConversation = service;
                }
            }
        }
        return service.command(question);
    }

    /**
     * /effort（组合 A P0-2）：本会话的推理力度覆盖。只写会话级字段（{@code Session.reasoningEffortOverride}），
     * 不写 model.json / config.properties、不打断在途的流；下一轮请求（或换客户端时）才生效。
     *
     * <p>不带参数 = 当前生效档位（含 inherit 状态与当前模型）；未知参数 = 用法，原覆盖不动。
     */
    String effortCommand(final SessionHandle h, final String argument) {
        if (h == null || h.deleted || h.session == null) return "无活动会话";
        ModelConfig mc = modelForSession(h);
        String modelName = mc != null && mc.modelName != null ? mc.modelName : h.session.modelName;
        String configured = mc == null ? null : mc.reasoningEffort;
        boolean sent = mc != null
                && com.minion.core.llm.DeepSeekClient.sendsReasoningEffort(mc.provider, mc.modelName, mc.thinking);
        String arg = argument == null ? "" : argument.trim();
        if (arg.isEmpty())
            return com.minion.core.llm.ReasoningEffortTiers.status(modelName, configured,
                    h.session.reasoningEffortOverride, sent);
        String tier = com.minion.core.llm.ReasoningEffortTiers.normalize(arg);
        if (tier == null) return com.minion.core.llm.ReasoningEffortTiers.unknownArgument(arg);
        h.session.reasoningEffortOverride =
                com.minion.core.llm.ReasoningEffortTiers.INHERIT.equals(tier) ? null : tier;
        return com.minion.core.llm.ReasoningEffortTiers.applied(tier, configured, sent);
    }

    /** 旁路问答的背景：只给主线的目标与必要背景（任务状态快照），不带整段消息历史 */
    private String sideConversationBackground(SessionHandle h) {
        try {
            String state = h.session == null ? "" : h.session.taskState.render(null);
            return state == null ? "" : state;
        } catch (RuntimeException unavailable) {
            return "";
        }
    }

    com.google.gson.JsonObject hostFacts(AgentLoop loop) {
        com.google.gson.JsonObject out = new com.google.gson.JsonObject();
        if (plugins != null && plugins.browserPlugin().enabled()) out.add("browser", plugins.browserManager().hostFacts());
        Tool control = loop == null ? null : loop.registry().get("ComputerControl");
        if (control instanceof com.minion.core.tools.computeruse.ComputerControl)
            out.add("computer", ((com.minion.core.tools.computeruse.ComputerControl) control).hostFacts());
        return out;
    }

    /** 可插拔工具管理器（设置窗「插件与工具」页共用；Main 装配后非 null） */
    public ToolPluginManager plugins() { return plugins; }

    /** 右侧「浏览器」面板的画面帧率上限（browser.screencast.fps；内网浏览器方案 BR13）：右侧工作区在别的包里，经这里读 */
    public int browserScreencastFps() { return config == null ? 2 : config.browserScreencastFps(); }
    /** 2.4.44 M7：子任务成果待回看提示开关（ui.childResultReviewHint.enabled，默认 true，每次采集现读） */
    public boolean childResultReviewHintEnabled() { return config != null && config.childResultReviewHintEnabled(); }
    public boolean browserMirrorAdaptiveFps() { return config == null || config.browserMirrorAdaptiveFps(); }
    public int browserMirrorAdaptiveTargetFps() { return config == null ? 15 : config.browserMirrorAdaptiveTargetFps(); }
    public int browserMirrorAdaptiveHoldMs() { return config == null ? 3000 : config.browserMirrorAdaptiveHoldMs(); }

    /**
     * 这个会话此刻正在跑的浏览器动作（内网浏览器方案 BR14；主 Agent 直接调的或它派出的 browser 子 Agent 调的）；没有、
     * 浏览器插件没配、这个会话没建过工具，都是 null。只读内存里的一个字段，界面线程上调不卡。
     */
    public com.minion.core.tools.browser.BrowserTabHandle.Step browserInFlight(SessionHandle h) {
        com.minion.core.tools.plugin.BrowserManager browser = plugins == null ? null : plugins.browserManager();
        return h == null || browser == null ? null : browser.inFlightBrowserAction(h.id);
    }

    public void addListener(Listener l) { listeners.add(l); }
    /** 监听按组件生命周期解绑（WP20 §9.4.5：任务条 / 任务面板关掉时摘掉，旧会话的事件不再送到已销毁的界面） */
    public void removeListener(Listener l) { listeners.remove(l); }

    /** WP20 §9.4：清单事件转发给界面监听（事件对象不可变，各监听器共用一份） */
    void notifyTaskBoardChanged(SessionHandle h, com.minion.core.agent.TaskBoardEvent event) {
        for (Listener l : listeners) l.onTaskBoardChanged(h, event);
    }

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
                    (h.title == null ? h.id : h.title) + " — " + finishedAs(h),
                    () -> focusFromNotification(h));
        }
        for (Listener l : listeners) l.onSessionRunningChanged(h, running);
    }

    /** §10.8 通知里这一轮怎么结束的（WP21）：从统一出口记录投影——「已暂停 · 等待用户：请上传…」。
     *  以前暂停一律是「已暂停（退出码）」，等用户、额度用尽、模型故障分不出来。旧会话没有记录时按原样现推。 */
    static String finishedAs(SessionHandle h) {
        com.minion.core.agent.TaskState state = h.session.taskState;
        if ("completed".equals(state.status)) return "已完成";
        if (!"paused".equals(state.status)) return "已停止";
        com.minion.core.agent.TerminalDecision terminal = state.terminalDecision();   // 旧会话没有记录：按 pauseCode / pauseReason 现推
        if (terminal == null) return "已暂停（" + state.pauseCode + "）";
        return terminal.paused() ? "已暂停 · " + terminal.noticeLine() : terminal.noticeLine();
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
    void notifyActivated(SessionHandle h) {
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

    public boolean ensureLoaded(final SessionHandle h) { return sessionLoader.ensureLoaded(h); }
    boolean ensureLoaded(final SessionHandle h,boolean reportError) { return sessionLoader.ensureLoaded(h, reportError); }

    static boolean migrateLegacy150kSession(Session s, ModelConfig mc) { return SessionLoader.migrateLegacy150kSession(s, mc); }

    static com.minion.core.skills.SkillPathActivation skillActivation(
            java.util.List<com.minion.core.skills.Skill> conditional, String workDir) { return ToolAssembler.skillActivation(conditional, workDir); }

    void registerMcpTools(ToolRegistry registry, McpServer server) { toolAssembler.registerMcpTools(registry, server); }

    void registerMcpToolsToAllSessions(McpServer server) { toolAssembler.registerMcpToolsToAllSessions(server); }

    public SessionHandle createSession(String title) { return sessionLoader.createSession(title); }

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
                new com.minion.core.plugins.PluginInstaller(jarDir, marketplace, config.pluginsRequireSignature(),
                        config.secretStoreV2());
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
                row.userConfig = userConfig(i.name) != null;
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
            // 只认列清单时的那一份指纹（审计 P1 #12）：这份 pluginRuntime 可能是早先装载的，期间插件在磁盘上变了就不批准
            int approved = 0, refused = 0;
            for (com.minion.core.plugins.PluginLoader.Approval a : pending)
                if (store.approveIfUnchanged(a.spec, a.listedFingerprint)) approved++;
                else refused++;
            if (approved == 0)
                return "没有批准插件 " + plugin + "：列出来之后内容变了（或已无法核对），请重新打开插件页核对后再批准";
            return "已批准插件 " + plugin + " 的 " + approved + " 项权限声明 / 可执行能力（指纹已落盘；命令、参数、"
                    + "环境变量、脚本内容任何一项再变化都要重新批准）" + (refused == 0 ? "" : "；另有 " + refused
                    + " 项因为列出来之后内容变了没有批准，请重新核对");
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
            // WP16：用户配置的概况——几项、必填哪几项、现在齐不齐；敏感项不显示有没有设置以外的任何东西
            com.minion.gui.plugin.PluginConfigForm.Model config = configForm(plugin);
            if (config == null) sb.append("用户配置: （没有声明 userConfig）\n");
            else {
                StringBuilder required = new StringBuilder();
                for (com.minion.core.plugins.PluginUserConfig.Field f : config.schema.fields.values())
                    if (f.required) required.append(f.key).append('、');
                sb.append("用户配置: ").append(config.schema.fields.size()).append(" 项");
                if (required.length() > 0) sb.append("，必填 ").append(required.substring(0, required.length() - 1));
                sb.append("；").append(config.problem == null ? "现在配置可用" : config.problem).append('\n');
            }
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

        // ==================== 用户配置（能力补齐 WP16） ====================

        @Override public com.minion.core.plugins.PluginUserConfig userConfig(String plugin) {
            com.minion.core.plugins.PluginInstaller.Installed installed = installedOf(plugin);
            if (installed == null) return null;
            try {
                return com.minion.core.plugins.PluginManifest.load(installed.cacheDir).userConfigSchema();
            } catch (Exception unreadable) {
                return null;   // 声明读不出来：健康检查那一栏会说明，这里当作没有
            }
        }

        @Override public com.minion.gui.plugin.PluginConfigForm.Model configForm(String plugin) {
            com.minion.core.plugins.PluginUserConfig schema = userConfig(plugin);
            if (schema == null || installer.configStore() == null) return null;
            return com.minion.gui.plugin.PluginConfigForm.describe(plugin, schema, installer.configStore());
        }

        @Override public String saveConfig(String plugin, com.minion.gui.plugin.PluginConfigForm.Change change) {
            com.minion.gui.plugin.PluginConfigForm.Model model = configForm(plugin);
            if (model == null) return "失败：插件 " + plugin + " 没有声明用户配置，或它的声明读不出来";
            return com.minion.gui.plugin.PluginConfigForm.apply(installer.configStore(), model, change);
        }

        private com.minion.core.plugins.PluginInstaller.Installed installedOf(String plugin) {
            for (com.minion.core.plugins.PluginInstaller.Installed i : installer.installed())
                if (i.name.equals(plugin)) return i;
            return null;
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

    // ==================== 声明式脚本工具（2026-12-07 W7） ====================

    static List<Skill> skillsWithTools(List<Skill> skills) { return ToolAssembler.skillsWithTools(skills); }

    static List<com.minion.core.plugins.ScriptToolDeclaration> skillTools(Skill skill, List<String> issues) { return ToolAssembler.skillTools(skill, issues); }

    public com.minion.core.agent.RuntimeJobRegistry backgroundRegistryOf(String sessionId) { return toolAssembler.backgroundRegistryOf(sessionId); }

    public String stopBackgroundTask(String sessionId, String jobId) { return toolAssembler.stopBackgroundTask(sessionId, jobId); }

    String dispatchMcpPrompt(SessionHandle h, String rest) { return pluginCenter.dispatchMcpPrompt(h, rest); }

    public String pluginCommand(String[] parts) { return pluginCenter.pluginCommand(parts); }

    static String reloadSummary(com.minion.core.plugins.PluginLoader.Runtime runtime) { return PluginCenter.reloadSummary(runtime); }

    /** 批准之后要做的事；返回一句附加说明（可空） */
    interface ApprovalAction { String run(); }

    static String approvalMessage(String plugin, List<com.minion.core.plugins.PluginLoader.Approval> approvals) { return PluginCenter.approvalMessage(plugin, approvals); }

    static List<com.minion.core.plugins.PluginLoader.Approval> approvalsOf(
            com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin) { return PluginCenter.approvalsOf(runtime, plugin); }

    static String approvalLines(List<com.minion.core.plugins.PluginLoader.Approval> approvals) { return PluginCenter.approvalLines(approvals); }

    static String contributionsOf(com.minion.core.plugins.PluginLoader.Runtime runtime, String plugin,
            Path cacheDir) { return PluginCenter.contributionsOf(runtime, plugin, cacheDir); }

    public List<Skill> currentSkills() { return toolAssembler.currentSkills(); }

    public com.minion.core.team.TeammateRunner teamRunner() { return runtimeConfigurer.teamRunner(); }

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

    public String rewindListFor(Session s) { return sessionLoader.rewindListFor(s); }

    public String rewindExecuteFor(Session s, String eventId, String mode) { return sessionLoader.rewindExecuteFor(s, eventId, mode); }

    /** 回退选择器用：调用方已经拿着这个会话的派发权（beginDispatch），不再按“会话正在运行”拒绝 */
    public String rewindExecuteDispatched(Session s, String eventId, String mode) {
        return sessionLoader.rewindExecute(s, eventId, mode, true);
    }

    String rewindList(Session s) { return sessionLoader.rewindList(s); }

    String rewindExecute(Session s, String eventId, String mode) { return sessionLoader.rewindExecute(s, eventId, mode); }

    public String doctorText() { return pluginCenter.doctorText(); }

    static String rgMachineType(java.nio.file.Path exe) throws java.io.IOException { return PluginCenter.rgMachineType(exe); }

    static void check(StringBuilder out, String name, java.util.function.Supplier<String> probe) { PluginCenter.check(out, name, probe); }

    static boolean knownDynamicKey(String key) { return PluginCenter.knownDynamicKey(key); }

    static String probeCommand(String... cmd) { return PluginCenter.probeCommand(cmd); }

    public String statsText() { return pluginCenter.statsText(); }

    static Double doubleOrNull(String v) { return RuntimeConfigurer.doubleOrNull(v); }

    public void configureAgentDefaults(SessionHandle h,String model,String mode,String tools) { runtimeConfigurer.configureAgentDefaults(h, model, mode, tools); }

    public void configureContext(SessionHandle h,String profile,int safeWindow) { runtimeConfigurer.configureContext(h, profile, safeWindow); }
    public void resetObservedContext(SessionHandle h) { runtimeConfigurer.resetObservedContext(h); }

    public String controlSubAgent(SessionHandle h,String id,String action) { return runtimeConfigurer.controlSubAgent(h, id, action); }

    public boolean cancelQueued(SessionHandle h,int index) { return sessionDispatcher.cancelQueued(h, index); }
    public void cancelQueuedTask(SessionHandle h,SessionHandle.QueuedMessage expected) { sessionDispatcher.cancelQueuedTask(h, expected); }
    public void editQueuedTask(SessionHandle h,SessionHandle.QueuedMessage expected,String text) { sessionDispatcher.editQueuedTask(h, expected, text); }
    public boolean background(Runnable work) { return sessionDispatcher.background(work); }
    public java.nio.file.Path globalMemoryRoot() { return jarDir; }
    public void consolidateMemoryNow(SessionHandle h) throws java.io.IOException {
        if(h==null||h.deleted)throw new IllegalStateException("会话已删除");
        WorkspaceCtx ctx=ctxByName.get(h.workspaceName);
        if(ctx==null)throw new IllegalStateException("当前工作空间未装载");
        java.nio.file.Path root=Paths.get(ctx.workspace.workDir());
        com.minion.core.llm.LlmClient review=reviewClient(ctx);
        new com.minion.core.context.MemoryConsolidator(root,h.id,config.memoryDreamMinHours(),review,
                config.memoryAutoApproveVerified()).consolidateNow(WorkspaceManager.sessionDirFor(jarDir,ctx.name));
    }
    public void saveSettings(SessionHandle h) { sessionDispatcher.saveSettings(h); }

    public static final class SideQuestion {
        public String question,answer,model,record;
        public long time;
    }
    final java.util.concurrent.ExecutorService branches=java.util.concurrent.Executors.newFixedThreadPool(2,r -> {
        Thread t=new Thread(r,"minion-side-question"); t.setDaemon(true); return t;
    });

    public void askSideQuestion(SessionHandle h,String question,String model,java.util.function.Consumer<SideQuestion> done) { sessionDispatcher.askSideQuestion(h, question, model, done); }

    public List<SideQuestion> sideQuestionHistory(SessionHandle h) { return sessionDispatcher.sideQuestionHistory(h); }

    public ModelConfig modelForSession(SessionHandle h) {
        return h == null ? models.defaultModel() : modelForSession(h.session);
    }

    ModelConfig modelForSession(Session session) { return runtimeConfigurer.modelForSession(session); }

    public boolean selectModelForSession(SessionHandle h, String name) { return runtimeConfigurer.selectModelForSession(h, name); }

    List<String> modelNames() { return runtimeConfigurer.modelNames(); }

    public String modelSwitchFeedback(SessionHandle h, String name) { return runtimeConfigurer.modelSwitchFeedback(h, name); }

    void replaceSessionModel(SessionHandle h, ModelConfig mc) { runtimeConfigurer.replaceSessionModel(h, mc); }

    com.minion.core.context.TokenCalibrationStore tokenCalibrationStore;

    static int safeContextLimit(ModelConfig mc, Session session) { return RuntimeConfigurer.safeContextLimit(mc, session); }

    public void applyModelChanged() { runtimeConfigurer.applyModelChanged(); }

    public List<SessionHandle> sessions() { return sessionQueries.sessions(); }

    // ==================== /work 多对话任务总览（2.4.46 组合 2 第三批） ====================

    /**
     * {@code /work} 的入口：只读列出各对话的状态。除了用户明确输入的 {@code open <序号>}（走现成的后台导航打开那个对话）之外，
     * 这里不做任何写动作：不接管浏览器、不释放租约、不暂停对话。列状态时不启动浏览器、不加载没打开过的对话
     * （未加载的对话只读句柄上的标题和列表摘要，不调 ensureLoaded）。
     */
    String workQueueCommand(String argument) {
        if (!config.workQueueEnabled()) return WorkQueueView.DISABLED;
        try {
            String trimmed = argument == null ? "" : argument.trim();
            String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
            if (parts.length == 0 || (parts.length == 1 && "list".equalsIgnoreCase(parts[0]))) return workQueueList();
            if (parts.length == 2 && ("show".equalsIgnoreCase(parts[0]) || "open".equalsIgnoreCase(parts[0]))) {
                List<WorkQueueView.Row> rows = workQueueRows();
                int index = WorkQueueView.parseIndex(parts[1]);
                if (index < 1) return WorkQueueView.USAGE;
                if (index > rows.size()) return WorkQueueView.outOfRange(rows.size());
                WorkQueueView.Row row = rows.get(index - 1);
                SessionHandle h = workQueueHandle(row.sessionId);
                if ("show".equalsIgnoreCase(parts[0]))
                    return WorkQueueView.renderDetail(row, h == null ? new ArrayList<String>() : workQueueDetail(row, h), rows.size());
                if (h == null || h.deleted) return "这个对话已经不在了，请输入 /work 刷新列表";
                openSessionAcrossProjects(h, null);
                return "正在打开对话「" + WorkQueueView.clip(row.title, WorkQueueView.MAX_TITLE) + "」（未改变任何页签租约）";
            }
            return WorkQueueView.USAGE;
        } catch (RuntimeException failed) {
            return "多对话任务总览读取失败：" + WorkQueueView.clip(failed.getMessage(), WorkQueueView.MAX_SUMMARY);
        }
    }

    private String workQueueList() {
        List<WorkQueueView.Row> rows = workQueueRows();
        int leases = 0, unmapped = 0;
        for (WorkQueueView.Row row : rows) leases += row.leaseCount;
        for (com.minion.core.tools.browser.TabLeaseRegistry.Lease lease : workQueueLeases()) if (workQueueHandle(lease.ownerKey) == null) unmapped++;
        return WorkQueueView.renderList(rows, rows.size(), leases + unmapped, unmapped, browserSessionExists(), currentSession == null ? null : currentSession.id);
    }

    /** 浏览器会话已经建出来了才取它；没建过就是 null，这里绝不调会启动浏览器的那个 session() */
    private com.minion.core.tools.browser.BrowserSession existingBrowserSession() {
        com.minion.core.tools.plugin.BrowserManager browsers = plugins == null ? null : plugins.browserManager();
        return browsers == null ? null : browsers.existingSession();
    }

    private boolean browserSessionExists() { return existingBrowserSession() != null; }

    /** 现有页签租约的只读快照；浏览器没建过就是空表 */
    private List<com.minion.core.tools.browser.TabLeaseRegistry.Lease> workQueueLeases() {
        com.minion.core.tools.browser.BrowserSession browser = existingBrowserSession();
        return browser == null ? Collections.<com.minion.core.tools.browser.TabLeaseRegistry.Lease>emptyList() : browser.leases().snapshot();
    }

    /** 按 id 找句柄（已删除的不算）；找不到返回 null */
    private SessionHandle workQueueHandle(String sessionId) {
        if (sessionId == null) return null;
        for (SessionHandle h : new ArrayList<SessionHandle>(allSessions()))
            if (sessionId.equals(h.id) && !h.deleted) return h;
        return null;
    }

    /**
     * 读一遍各对话的状态并排好序。只读内存里的字段：句柄上的 volatile 字段、「等待人工」信号的内存快照、租约表的快照。
     * 租约的持有方就是对话号（{@code BrowserTabHandle.own(sessionId)}），对不上任何对话的持有方不猜归属，留给列表底部汇总。
     */
    private List<WorkQueueView.Row> workQueueRows() {
        List<SessionHandle> handles = new ArrayList<SessionHandle>(allSessions());
        Map<String, List<WorkQueueView.Need>> needs = new HashMap<String, List<WorkQueueView.Need>>();
        for (com.minion.gui.NeedsYouModel.Signal signal : com.minion.gui.NeedsYouCollector.collect(this)) {
            if (signal == null || signal.sessionId == null || signal.kind == null) continue;
            List<WorkQueueView.Need> list = needs.get(signal.sessionId);
            if (list == null) { list = new ArrayList<WorkQueueView.Need>(); needs.put(signal.sessionId, list); }
            list.add(new WorkQueueView.Need(signal.kind.label, signal.count,
                    WorkQueueView.clip(WorkQueueView.safeHosts(signal.detail), WorkQueueView.MAX_SUMMARY), signal.kind.urgent));
        }
        Map<String, Integer> leaseCounts = new HashMap<String, Integer>();
        Map<String, List<String>> leaseTargets = new HashMap<String, List<String>>();
        for (com.minion.core.tools.browser.TabLeaseRegistry.Lease lease : workQueueLeases()) {
            if (lease == null || lease.ownerKey == null) continue;
            Integer count = leaseCounts.get(lease.ownerKey);
            leaseCounts.put(lease.ownerKey, count == null ? 1 : count + 1);
            List<String> targets = leaseTargets.get(lease.ownerKey);
            if (targets == null) { targets = new ArrayList<String>(); leaseTargets.put(lease.ownerKey, targets); }
            targets.add(WorkQueueView.shortTarget(lease.targetId));
        }
        List<WorkQueueView.Row> rows = new ArrayList<WorkQueueView.Row>();
        for (SessionHandle h : handles) {
            if (h == null || h.deleted || h.id == null) continue;
            String title = h.title == null || h.title.trim().isEmpty() ? h.preview() : h.title;
            Integer leased = leaseCounts.get(h.id);
            rows.add(new WorkQueueView.Row(h.id, h.workspaceName,
                    WorkQueueView.clip(WorkQueueView.safeHosts(title), WorkQueueView.MAX_TITLE),
                    h.running, h.isLoaded(),
                    h.session == null || h.session.taskState == null || h.session.taskState.status == null ? "" : h.session.taskState.status,
                    needs.get(h.id), leased == null ? 0 : leased, leaseTargets.get(h.id),
                    WorkQueueView.artifactName(h.lastArtifactPath), h.completionUnread));
        }
        return WorkQueueView.sort(rows);
    }

    /** 详情里按这个对话现读的几行：摘要、等待明细、租约、成果、最近一条消息。未加载的对话不读消息 */
    private List<String> workQueueDetail(WorkQueueView.Row row, SessionHandle h) {
        List<String> out = new ArrayList<String>();
        out.add("摘要：" + WorkQueueView.clip(WorkQueueView.safeHosts(h.preview()), WorkQueueView.MAX_SUMMARY));
        for (WorkQueueView.Need need : row.needs) {
            String line = "等待人工：" + need.label + (need.count > 1 ? "×" + need.count : "");
            out.add(need.detail.isEmpty() ? line : line + " — " + need.detail);
        }
        out.add(row.leaseCount == 0 ? "租约页签：无" : "租约页签：" + String.join("、", row.leaseTargets));
        out.add("成果：" + (row.artifactHint == null ? "暂无" : WorkQueueView.clip(row.artifactHint, WorkQueueView.MAX_SUMMARY)));
        if (h.isLoaded() && h.session != null) {
            List<Message> messages = h.session.messagesSnapshot();
            for (int i = messages.size() - 1; i >= 0; i--) {
                Message m = messages.get(i);
                boolean user = m.role == Message.Role.USER;
                if (!user && m.role != Message.Role.ASSISTANT) continue;
                // 只看真正的人和模型说过的话：任务控制、历史回顾、压缩摘要、技能正文这些合成消息不算
                if (m.origin != null && m.origin != Message.Origin.REAL_USER) continue;
                String text = WorkQueueView.clip(WorkQueueView.safeHosts(m.content), WorkQueueView.MAX_MESSAGE);
                if (text.isEmpty()) continue;
                out.add("最近消息（" + (user ? "用户" : "助手") + "）：" + text);
                break;
            }
        }
        return out;
    }

    /** 所有工作空间里的会话句柄快照（跨项目 Needs You 聚合用；只读，可在后台线程调用） */
    public List<SessionHandle> allSessions() {
        List<SessionHandle> out = new ArrayList<SessionHandle>();
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (h != null && !h.deleted) out.add(h);
            }
        }
        return out;
    }

    public List<com.minion.core.storage.GlobalSessionSearch.Result> searchSessions(
            String query, boolean allProjects, int limit) throws IOException { return sessionQueries.searchSessions(query, allProjects, limit); }

    public List<com.minion.core.storage.GlobalSessionSearch.Result> searchSessions(
            String query, boolean allProjects, int limit,
            java.util.function.BooleanSupplier cancelled) throws IOException { return sessionQueries.searchSessions(query, allProjects, limit, cancelled); }

    public List<SessionHandle> sessions(String workspaceName,boolean includeArchived) { return sessionQueries.sessions(workspaceName, includeArchived); }

    public boolean reorderSession(SessionHandle source, SessionHandle target, boolean before) { return sessionQueries.reorderSession(source, target, before); }

    public void setPinned(SessionHandle h, boolean pinned) { sessionQueries.setPinned(h, pinned); }

    public SessionHandle findSession(String id) { return sessionQueries.findSession(id); }
    public SessionHandle findSession(String workspaceName,String id) { return sessionQueries.findSession(workspaceName, id); }

    public SessionHandle currentSession() { return sessionQueries.currentSession(); }

    public void renameSession(SessionHandle h, String newTitle) { sessionQueries.renameSession(h, newTitle); }

    public void deleteSession(SessionHandle h) { releaseBrowserTabLease(h == null ? null : h.id); sessionQueries.deleteSession(h); }

    /** 会话关闭 / 删除 / 工作区删除时释放它的浏览器专属页租约（页签本身不关，名额立刻让出来） */
    void releaseBrowserTabLease(String sessionId) {
        try {
            if (plugins != null && plugins.browserManager() != null) {
                plugins.browserManager().releaseTabLease(sessionId);
                // 2.4.46：连同它派出的子 Agent 的一起放开（家族清理本身含主会话）；页签本身不关
                plugins.browserManager().releaseTabLeaseFamily(sessionId);
            }
        } catch (RuntimeException ignored) { /* 租约释放不挡会话回收 */ }
        if (sessionId == null || sessionId.trim().isEmpty()) return;
        try { com.minion.core.agent.ChildBrowserLifecycleHooks.unregisterFamily(sessionId); } catch (RuntimeException ignored) { /* 同上 */ }
        // 2.4.46 委托批：这个根会话名下还挂着的浏览器委托（卡住没走到收尾的子 Agent 留下的）一起收走
        try { com.minion.core.tools.browser.BrowserDelegationRegistry.removeFamilyForOwner(sessionId); } catch (RuntimeException ignored) { /* 同上 */ }
        for (WorkspaceCtx ctx : ctxByName.values()) { try { ctx.forgetGateFamily(sessionId); } catch (RuntimeException ignored) { /* 同上 */ } }
    }

    public void activateSession(SessionHandle h) { sessionQueries.activateSession(h); }

    public void activateSession(SessionHandle h, boolean forceNotify) { sessionQueries.activateSession(h, forceNotify); }

    static boolean anyRunning(WorkspaceCtx ctx) { return SessionQueries.anyRunning(ctx); }

    static void putBackWorkingDirectory(com.minion.core.tools.Workspace shared, Path cwd, Path worktree) { SessionQueries.putBackWorkingDirectory(shared, cwd, worktree); }

    public void deactivateSession(SessionHandle h) { sessionQueries.deactivateSession(h); }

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

    public void send(final SessionHandle h, final String text) { sessionDispatcher.send(h, text); }

    public void send(final SessionHandle h, final String text, final List<ImagePart> images) { sessionDispatcher.send(h, text, images); }
    /** 输入框手动发送：运行中且 steer.immediateDelivery 开时立即 steer，否则走 send 排队/派发 */
    public void sendUserInput(SessionHandle h, String text, List<ImagePart> images) { sessionDispatcher.sendUserInput(h, text, images); }

    static String scheduledPrompt(com.minion.core.agent.LocalJobs.Job job) { return RuntimeConfigurer.scheduledPrompt(job); }

    public void stop(SessionHandle h) { sessionDispatcher.stop(h); }

    /** 物理 Esc：停掉所有项目的活动执行代际；旧通知和旧授权不能借续接复活。 */
    public void emergencyStopAll() {
        for (WorkspaceCtx ctx : ctxByName.values()) for (SessionHandle h : ctx.sessions)
            if (h.isLoaded() && h.loop != null) { h.loop.interrupt(); h.closeRetired(); }
    }

    public void restartInPlanMode(SessionHandle h, com.minion.core.agent.IntentGuardNotice notice) { sessionDispatcher.restartInPlanMode(h, notice); }

    public void persistQueue(SessionHandle h) { sessionLoader.persistQueue(h); }

    public void stageGuidance(SessionHandle h, String text, List<ImagePart> images) { sessionDispatcher.stageGuidance(h, text, images); }

    public void promoteGuidance(SessionHandle h) { sessionDispatcher.promoteGuidance(h); }

    public void discardGuidance(SessionHandle h) { sessionDispatcher.discardGuidance(h); }

    public void sendSupplement(final SessionHandle h, final String text) { sessionDispatcher.sendSupplement(h, text); }

    public String sendPrioritized(final SessionHandle h, final String text, final String priority) { return sessionDispatcher.sendPrioritized(h, text, priority); }

    public void sendSupplement(final SessionHandle h, final String text, final List<ImagePart> images) { sessionDispatcher.sendSupplement(h, text, images); }

    public void sendAnswer(final SessionHandle h, final String text) { sessionDispatcher.sendAnswer(h, text); }

    public boolean sendAnswer(final SessionHandle h, final String text, final List<ImagePart> images) { return sessionDispatcher.sendAnswer(h, text, images); }

    public boolean sendAnswer(final SessionHandle h, final String text, final List<ImagePart> images, final String expectedQuestionId) { return sessionDispatcher.sendAnswer(h, text, images, expectedQuestionId); }

    public String currentWorkspaceDir() { return workspaceRegistry.currentWorkspaceDir(); }

    public void toggleThinking() { sessionDispatcher.toggleThinking(); }

    public String cyclePermissionMode() { return sessionDispatcher.cyclePermissionMode(); }

    public String setConversationPermission(String choice) { return workspaceRegistry.setConversationPermission(choice); }

    static void applyConversationPermission(ConfirmGate gate, String choice) { WorkspaceRegistry.applyConversationPermission(gate, choice); }

    public String conversationPermission() { return workspaceRegistry.conversationPermission(); }

    /** §10.1 Vim 模式（/vim 开关，默认关） */
    volatile boolean vimEnabled;
    volatile com.minion.core.ui.vim.VimMachine vim;
    public boolean vimEnabled() { return sessionDispatcher.vimEnabled(); }
    public com.minion.core.ui.vim.VimMachine vim() { return sessionDispatcher.vim(); }

    /** §10.1 快捷键注册表（默认表 + {jarDir}/.minion/keybindings.json 覆盖） */
    volatile com.minion.core.ui.keybindings.KeyBindingRegistry keyBindings;
    public com.minion.core.ui.keybindings.KeyBindingRegistry keyBindings() { return sessionDispatcher.keyBindings(); }

    public void pinFile(final SessionHandle h, final String path, final boolean pin) { sessionDispatcher.pinFile(h, path, pin); }

    public void pruneToolOutput(final SessionHandle h, final String callId) { sessionDispatcher.pruneToolOutput(h, callId); }

    public java.util.List<Object[]> largestToolOutputs(SessionHandle h, int limit) { return sessionDispatcher.largestToolOutputs(h, limit); }

    public void dispatchCommand(SessionHandle h, String text) { sessionDispatcher.dispatchCommand(h, text); }

    void persist(SessionHandle h) { sessionLoader.persist(h); }

    /** 是否有会话正在后台运行（窗口关闭确认用，跨工作空间） */
    public boolean hasRunning() {
        for (WorkspaceCtx ctx : ctxByName.values()) {
            for (SessionHandle h : ctx.sessions) {
                if (h.running) return true;
            }
        }
        return false;
    }

    public String ideCommand(SessionHandle h, String[] parts) { return sessionDispatcher.ideCommand(h, parts); }

    public String computerCommand(SessionHandle h, String[] parts) {
        if (h == null || h.loop == null) return "无活动会话";
        Tool found = h.loop.registry().get("ComputerControl");
        if (!(found instanceof com.minion.core.tools.computeruse.ComputerControl)) return null;
        com.minion.core.tools.computeruse.ComputerControl control = (com.minion.core.tools.computeruse.ComputerControl) found;
        String action = parts.length < 2 ? "status" : parts[1].toLowerCase(java.util.Locale.ROOT);
        JsonObject args = new JsonObject();
        if ("status".equals(action)) args.addProperty("action", "status");
        else if ("takeover".equals(action)) args.addProperty("action", "manual_takeover");
        else if ("revoke".equals(action)) args.addProperty("action", "revoke");
        else if ("stop".equals(action)) {
            args.addProperty("action", "manual_takeover");
            ToolResult paused = control.execute(args); stop(h);
            return "已停止当前执行代际并暂停桌面写动作。\n" + paused.output;
        } else if ("resume".equals(action)) {
            if (parts.length < 4) return "用法：/computer resume <resumeToken> <inputTargetId> [applied|not_applied]；仍需确认卡";
            args.addProperty("action", "resume"); args.addProperty("userConfirmed", true);
            args.addProperty("resumeToken", parts[2]); args.addProperty("inputTargetId", parts[3]);
            if (parts.length >= 5) args.addProperty("resolution", parts[4]);
        } else return "用法：/computer [status | takeover | stop | resume <token> <inputTargetId> [resolution] | revoke]";
        ToolResult result = control.execute(args);
        return result.output;
    }

    static String ideBridgeKey(Path wsPath) { return SessionDispatcher.ideBridgeKey(wsPath); }

    public boolean ideConnected() { return sessionDispatcher.ideConnected(); }

    public boolean ideBridgeEnabled() { return sessionDispatcher.ideBridgeEnabled(); }

    public void ideSelection(final SessionHandle h, final java.util.function.Consumer<com.minion.core.bridge.IdeBridge.Selection> done) { sessionDispatcher.ideSelection(h, done); }

    public void ideOpenFile(final SessionHandle h, final Path file, final int line) { sessionDispatcher.ideOpenFile(h, file, line); }

    public String ideClientName() { return sessionDispatcher.ideClientName(); }

    public void autoStartIdeBridge() { sessionDispatcher.autoStartIdeBridge(); }

    /** 把桥接线程上的事件转给界面监听者（它们自己切回 FX 线程）。 */
    final com.minion.core.bridge.IdeBridge.Listener ideEvents = new com.minion.core.bridge.IdeBridge.Listener() {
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
        // WP14：先关自动化调度器——释放还没交给执行的认领（下次启动不会被当成崩溃残留）、放开账本目录里的调度锁
        for(com.minion.core.agent.AutomationScheduler scheduler:automationSchedulers.values())try{scheduler.close();}catch(Exception ignored){ }
        automationSchedulers.clear();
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
                releaseBrowserTabLease(h.id);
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

    /** 会话要删了：时间轴记录器先停用（2026-12-10 审计 P1 #37）。循环停下以后还会有晚到的回调（收尾的统计行、
     *  请求失败的通知），不停用的话刚删掉的 .jsonl 会被写回来一份没人认领的。没装载的会话没有记录器，什么都不做 */
    static void retireTrace(SessionHandle h) { if (h.isLoaded()) h.loop.retireTrace(); }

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

    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法 / 字段的声明被测试钉住（按源码核对，或测试子类里有同名变量），不能放宽可见性；协作者经这些包内可见的入口进入，行为与原来相同 */

    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法 / 字段的声明被测试钉住（按源码核对，或测试子类里有同名变量），不能放宽可见性；协作者经这些包内可见的入口进入，行为与原来相同 */
}
