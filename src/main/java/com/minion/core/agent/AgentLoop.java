package com.minion.core.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.context.ContextManager;
import com.minion.core.context.LayeredCompactor;
import com.minion.core.context.AutoMemoryExtractor;
import com.minion.core.context.ProjectMemoryStore;
import com.minion.core.context.TokenCounter;
import com.minion.core.llm.ImagePart;
import com.minion.core.llm.LlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import com.minion.core.llm.Usage;
import com.minion.core.llm.UsageTracker;
import com.minion.core.skills.Skill;
import com.minion.core.storage.SessionStore;
import com.minion.core.storage.HistoryArchive;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 主 agent 循环：请求 → 工具执行 → 回传，拟结束回复经统一门禁确认。 */
public class AgentLoop {
    /** W17 拆分：实现搬到了 ContextInspector，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final ContextInspector contextInspector = new ContextInspector(this);

    /** W17 拆分：实现搬到了 RuntimeLedger，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final RuntimeLedger runtimeLedger = new RuntimeLedger(this);

    /** W17 拆分：实现搬到了 SessionLifecycle，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final SessionLifecycle sessionLifecycle = new SessionLifecycle(this);
    /** P0-A：宿主动作账本与中断恢复事实协作者（实现均在 RecoverySupport / ActionLedger） */
    final RecoverySupport.Delegate p0Recovery = new RecoverySupport.Delegate(this);
    public ActionLedger actionLedger() { return p0Recovery.ledger(); }

    /** W17 拆分：实现搬到了 ToolExecutor，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final ToolExecutor toolExecutor = new ToolExecutor(this);

    /** W17 拆分：实现搬到了 TurnDriver，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final TurnDriver turnDriver = new TurnDriver(this);

    /** W17 拆分：实现搬到了 TurnRecoveryHandler，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final TurnRecoveryHandler turnRecoveryHandler = new TurnRecoveryHandler(this);

    /** W17 拆分：实现搬到了 ChildOrchestrationFacade，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final ChildOrchestrationFacade childOrchestrationFacade = new ChildOrchestrationFacade(this);

    /** W17 拆分：实现搬到了 PromptAssembler，这里只剩转调；状态仍在本类，协作者经 agentLoop 读写 */
    final PromptAssembler promptAssembler = new PromptAssembler(this);

    static final String REQUEST_CONTEXT_MARKER="<minion_context>";
    /** 启发式分类已抽到 ReplyHeuristics；此处保留同签名委托，包内旧调用点与测试不改。
     *  public：GUI 展示（ChatView）需要同一常量做剥离，避免两处字面量漂移 */
    public static final String TASK_COMPLETE_MARKER = ReplyHeuristics.TASK_COMPLETE_MARKER;

    static final int SLEEP_INHIBIT_MIN_ROUNDS=3;
    static final long SLEEP_INHIBIT_AFTER_MS=60_000L;
    volatile java.util.function.Supplier<com.minion.core.tools.system.SleepInhibitor.Lease> sleepLeaseSupplier=
            ()->com.minion.core.tools.system.SleepInhibitor.shared().lease();
    void sleepLeaseSupplier(java.util.function.Supplier<com.minion.core.tools.system.SleepInhibitor.Lease> supplier){sleepLeaseSupplier=supplier;}
    com.minion.core.tools.system.SleepInhibitor.Lease sleepLease(com.minion.core.tools.system.SleepInhibitor.Lease held,
            boolean scheduled,int rounds,long startedAt) {
        java.util.function.Supplier<com.minion.core.tools.system.SleepInhibitor.Lease> supplier=sleepLeaseSupplier;
        if(held==null&&!scheduled&&supplier!=null&&(rounds>=SLEEP_INHIBIT_MIN_ROUNDS
                ||System.currentTimeMillis()-startedAt>=SLEEP_INHIBIT_AFTER_MS))return supplier.get();
        return held;
    }
    public static final int DEFAULT_ROUND_LIMIT = 1000;
    volatile int childRoundLimit=100;
    public void setChildRoundLimit(int limit){childRoundLimit=Math.max(1,Math.min(1000,limit));}
    /** 子 Agent 连续空转（只有思考 / 工具调用被截断）多少轮后以 output_limit 结束；agent.child.maxEmptyRounds，夹 1..6 */
    volatile int childMaxEmptyRounds=2;
    public void setChildMaxEmptyRounds(int rounds){childMaxEmptyRounds=Math.max(1,Math.min(6,rounds));}
    /** 单个子任务一次运行的累计 token 上限（agent.child.maxTokensPerRun，默认 3000000；0 = 不限制）；热修设计 §3.6 */
    public volatile long childMaxTokensPerRun=0;
    /** 按端点共用限流准入（agent.admission.enabled，默认开）：并行子 Agent 与主 Agent 某一路撞 429/529 后其余路排队等 */
    public volatile boolean admissionEnabled=true;
    /** 子 Agent 只读工具等主目录读锁的上限（agent.child.readLockWaitMs，默认 2000；≤0 = 一直等） */
    public volatile long childReadLockWaitMs=2000;
    /** 子 Agent 的高危确认冒泡到主界面确认卡、等用户决定（agent.child.permissionBubble，默认开；界面不支持时自动退回“问 = 拒”） */
    public volatile boolean childPermissionBubble=true;
    /** 子 Agent 转录快照节奏（agent.child.transcript.snapshotEvery，默认 20） */
    public volatile int childTranscriptSnapshotEvery=20;
    volatile boolean episodeMemoryEnabled=true;
    public void setEpisodeMemoryEnabled(boolean enabled){episodeMemoryEnabled=enabled;}
    /** W16：memory.llmRecall.enabled（默认关）——词法召回之后让审查角色的模型按相关度再排一遍 */
    volatile boolean llmRecallEnabled=false;
    public void setLlmRecallEnabled(boolean enabled){llmRecallEnabled=enabled;}
    public boolean llmRecallEnabled(){return llmRecallEnabled;}
    /** WP6：记忆精排器，按会话一个（任务级缓存 + 会话失败退避）；候选池、硬超时和降级都在里面 */
    final com.minion.core.context.MemoryRecallReranker memoryReranker=new com.minion.core.context.MemoryRecallReranker();
    volatile long llmRecallTimeoutMs=com.minion.core.context.MemoryRecallReranker.DEFAULT_TIMEOUT_MS;
    volatile int llmRecallMaxTokens=com.minion.core.context.MemoryRecallReranker.DEFAULT_MAX_TOKENS;
    /** 精排那一次侧路请求的整次墙钟超时（毫秒）与输出上限（token）：memory.llmRecall.timeoutMs / maxTokens */
    public void configureLlmRecall(long timeoutMs,int maxTokens){llmRecallTimeoutMs=timeoutMs;llmRecallMaxTokens=maxTokens;memoryReranker.configure(timeoutMs,maxTokens);}
    public long llmRecallTimeoutMs(){return llmRecallTimeoutMs;}
    public int llmRecallMaxTokens(){return llmRecallMaxTokens;}
    /** 两次有明确执行计划但无动作后升级协议，不能靠反复“继续”耗尽上下文。 */
    private static final int ACTION_RECOVERY_AFTER = 2;
    /** 核验器格式故障不能批准完成，但也不应在首次故障时丢下仍可执行的任务。 */
    private static final int REVIEW_FORMAT_RECOVERIES = 2;

    volatile LlmClient llm;
    final ToolRegistry registry;
    /** 工具注册表（供 MCP 连接完成后的补注册：SessionManager 经会话句柄访问） */
    public ToolRegistry registry() { return registry; }
    final SystemPromptBuilder promptBuilder;
    final ConfirmGate confirmGate;
    final AgentUi ui;
    ContextManager contextManager; // null = 不启用压缩；final 移除
    final Workspace workspace;
    /**
     * 最终回复里的相对路径按哪个工作区解析（登记回复里引用的文件时用）；没设就是 workspace。
     * 团队成员的 coder 设成它的 worktree：循环的项目级状态（钩子、执行记录、记忆、作业账本）仍在主目录，
     * 但它引用的是自己 worktree 里的文件（2026-12-10 审计 P1 #25）。
     */
    volatile Workspace fileScope;
    public void setFileScope(Workspace scope){fileScope=scope;}
    /** 工具收发的文件（相对路径）按哪个工作区算：coder 成员是它的 worktree，其余就是 workspace。
     *  回复里引用的文件、改完的语法诊断、工具产出的证据都按它解析（2026-12-10 复核：以前后两处按主目录算） */
    Workspace fileWorkspace(){return fileScope==null?workspace:fileScope;}
    final Session session;
    final ToolExecutionGuard executionGuard;
    final SessionHooks sessionHooks;
    volatile boolean scheduledTurn;
    /** 这一回合代表带浏览器授权的计划任务（内网浏览器方案 BR18）：浏览器工具的调用按无人值守对待（{@code BrowserUnattended}）。由 TurnDriver 在回合前后设置 */
    volatile boolean scheduledBrowser;
    /** 无人值守回合里浏览器「没有人就做不到」的原因（起不来 / 停下来等人 / 危险点击没人点头）：这一轮按失败记。null = 没有被挡 */
    volatile String scheduledBrowserBlocker;
    public SessionHooks hooks(){return sessionHooks;}
    JsonObject hookMetadata() { return toolExecutor.hookMetadata(); }
    final ReliabilityService reliability;
    final StopAdjudicator stopAdjudicator;
    final java.util.concurrent.atomic.AtomicLong executionGeneration=new java.util.concurrent.atomic.AtomicLong();
    /** Linearizes receipt adoption with generation invalidation, never held during disk I/O. */
    final Object artifactFence=new Object();
    final Object steeringFence=new Object(), sessionSaveLock=new Object();
    long steeringEpoch;
    void advanceExecutionGeneration() { turnDriver.advanceExecutionGeneration(); }
    /** P2-4：完成门禁本轮真实守卫上下文，供 SFM 能力路由（routeRootReview）读取，避免重算或硬编码。 */
    volatile List<StopGate.Receipt> p0TurnReceipts;
    volatile Boolean p0IsStopFinish, p0PrematureMidRunNarration, p0ChildDeliveryConfirmed;
    final ThreadLocal<ToolOwner> toolOwners=new ThreadLocal<ToolOwner>();
    static final class ToolOwner {
        final String sessionId,taskId;final long revision,generation;
        /** F2：会话身份引用。AgentLoop.session 为 final（/new、restore 均新建 loop），
         *  此判定是防御性护栏——会话对象一旦可替换，迟到登记不得污染新会话登记表。 */
        final Session session;
        final java.util.concurrent.ConcurrentMap<ToolCall,java.nio.file.Path> toolCwds=
                new java.util.concurrent.ConcurrentHashMap<ToolCall,java.nio.file.Path>();
        ToolOwner(AgentLoop loop){sessionId=loop.session.id;taskId=loop.session.taskState.id;
            revision=loop.session.taskState.revision();generation=loop.executionGeneration.get();session=loop.session;}
        boolean matches(AgentLoop loop){return generation==loop.executionGeneration.get()
                &&java.util.Objects.equals(sessionId,loop.session.id)&&java.util.Objects.equals(taskId,loop.session.taskState.id)
                &&revision==loop.session.taskState.revision();}
        boolean current(AgentLoop loop){return !loop.interrupted&&matches(loop);}
        boolean sessionChanged(AgentLoop loop){return session!=loop.session;}
    }
    public ReliabilityService reliability(){return reliability;}
    volatile java.util.function.BiFunction<String,String,AgentRuntime> runtimeFactory;
    public interface RootedRuntimeFactory { AgentRuntime create(String model,String id,String executionRoot); }
    volatile RootedRuntimeFactory rootedRuntimeFactory;
    /** Maps logical model tiers to user-configured display names. */
    volatile java.util.function.Function<String,String> childModelTierResolver;
    volatile String childExploreDefaultTier="inherit";
    volatile java.util.function.Supplier<String> childExploreDefaultTierSupplier;
    volatile java.util.function.Supplier<String> independentReviewModelSupplier;
    volatile List<AgentDefinitions.Definition> pluginAgentDefinitions =
            java.util.Collections.emptyList();
    public void setPluginAgentDefinitions(List<AgentDefinitions.Definition> definitions) { childOrchestrationFacade.setPluginAgentDefinitions(definitions); }
    /** 本会话当前装着的插件子代理定义（只读视图） */
    public List<AgentDefinitions.Definition> pluginAgentDefinitions() { return pluginAgentDefinitions; }

    /**
     * 插件快照提供方（装配方装配，2026-12-07 内网效能升级 W8）。AgentLoop 每轮开始前比对版本号：变了就调
     * {@link #refresh()} 换掉本会话的插件技能与子代理定义——启用 / 停用插件对已打开的会话下一轮生效。
     */
    public interface PluginSnapshotSource {
        PluginRuntimeSnapshot current();

        /** 把本会话的插件技能与子代理定义换成当前快照（在 AgentLoop 线程上、本轮开始前调用） */
        void refresh();
    }

    volatile PluginSnapshotSource pluginSnapshotSource;
    /** 本会话的技能与子代理定义对应的快照版本 */
    volatile long pluginSnapshotVersion = Long.MIN_VALUE;

    public void setPluginSnapshotSource(PluginSnapshotSource source) { childOrchestrationFacade.setPluginSnapshotSource(source); }

    /**
     * 同上，但本会话是按 {@code assembledFrom} 那一版装出来的：装会话（新建 / 恢复）期间正好有插件重载生效的话，
     * 版本号对不上，第一轮开始前就刷新一次——不这样的话这次重载对这个会话不生效，要等下一次重载
     */
    public void setPluginSnapshotSource(PluginSnapshotSource source, long assembledFrom) {
        childOrchestrationFacade.setPluginSnapshotSource(source, assembledFrom);
    }

    public List<AgentDefinitions.Definition> agentDefinitions() { return childOrchestrationFacade.agentDefinitions(); }
    volatile ChildTaskHost childHost;
    final Map<String,String> childContinuationNotes=new java.util.concurrent.ConcurrentHashMap<String,String>();
    private volatile java.util.function.Function<String,JsonObject> hostFactsProvider;
    public void setHostFactsProvider(java.util.function.Function<String,JsonObject> provider) { hostFactsProvider = provider; }
    String withHostFacts(String childId, String result) {
        java.util.function.Function<String,JsonObject> provider = hostFactsProvider;
        try {
            JsonObject facts = provider == null ? new JsonObject() : provider.apply(childId);
            if (provider == null) {
                Tool browser = registry.get("BrowserAction"), computer = registry.get("ComputerControl");
                if (browser instanceof com.minion.core.tools.browser.BrowserActionTool)
                    facts.add("browser", ((com.minion.core.tools.browser.BrowserActionTool) browser).hostFacts());
                if (computer instanceof com.minion.core.tools.computeruse.ComputerControl)
                    facts.add("computer", ((com.minion.core.tools.computeruse.ComputerControl) computer).hostFacts());
            }
            return HostFacts.append(result, facts);
        } catch (RuntimeException unavailable) { return (result == null ? "" : result) + "\n【宿主事实】采集失败，不能据此推定子任务结果"; }
    }
    final List<ChildTaskHost> retiredChildHosts=new java.util.concurrent.CopyOnWriteArrayList<ChildTaskHost>();
    public void setRootedRuntimeFactory(RootedRuntimeFactory factory){rootedRuntimeFactory=factory;}
    public void setChildModelTierResolver(java.util.function.Function<String,String> resolver){childModelTierResolver=resolver;}
    public void setIndependentReviewModelSupplier(java.util.function.Supplier<String> supplier){independentReviewModelSupplier=supplier;}
    public void setChildExploreDefaultTier(String tier){childExploreDefaultTier=tier;}
    public void setChildExploreDefaultTierSupplier(java.util.function.Supplier<String> supplier) { childOrchestrationFacade.setChildExploreDefaultTierSupplier(supplier); }
    final java.util.concurrent.ConcurrentMap<String,SubAgentLoop> activeChildren = new java.util.concurrent.ConcurrentHashMap<String,SubAgentLoop>();
    volatile String budgetText="尚未发出请求";
    int lastRequestSchemaTokens;
    public String contextBudget() { return budgetText; }
    public Workspace workspace() { return workspace; }
    public boolean evidencePathAllowed(java.nio.file.Path p) { return contextInspector.evidencePathAllowed(p); }
    java.nio.file.Path latestTouchedDirectory() { return promptAssembler.latestTouchedDirectory(); }
    public void setAgentRuntimeFactory(java.util.function.BiFunction<String,String,AgentRuntime> factory) { runtimeFactory=factory; }

    static final class ResolvedTier {
        final String effectiveTier;
        final String model;
        ResolvedTier(String effectiveTier,String model){this.effectiveTier=effectiveTier;this.model=model;}
    }

    /** 可选：会话自动落盘（Task 18）。null = 不保存 */
    SessionStore store;
    /** Set by the desktop host; null in isolated tests/CLI means no cross-project memory. */
    java.nio.file.Path globalMemoryRoot;
    /** An ephemeral, source-labelled retrieval is rebuilt after a new turn or compaction. */
    boolean historyRetrievalPending;
    boolean memoryRecallPending;
    boolean recallSameTaskOnly = true;
    boolean recallHistoryEnabled = true;
    String recallUserText;
    Message fixedRecall;
    String fixedRecallTaskId,fixedRecallText;
    String fixedMemoryText="";
    void clearFixedRecall(){fixedRecall=null;fixedRecallTaskId=null;fixedRecallText=null;fixedMemoryText="";}
    /**
     * 本地历史被整体改写（回退选择器 / /rewind）：固定召回与“同请求 usage 校准”都作废，
     * 与恢复会话、采纳压缩同一个口径。以前回退不清——对话重新长到观测时的条数以后，
     * 还会拿回退前那份更大历史的 token 观测值去判压缩（2026-12-09 审计 P0-8）
     */
    public void historyRewound() {
        clearFixedRecall();
        if (contextManager != null) contextManager.clearObservedRequestTokens();
    }
    boolean compactionHandoffPending;
    /** User-requested mode for the next turn; null keeps the current task mode. */
    private volatile ExecutionMode pendingExecutionMode;
    /** 路线图 T16：意图守卫的接线（默认 OFF，零行为变化）；发起、采纳、HINT 文本与 GATE 都在 IntentGate 里 */
    final IntentGate intentGate = new IntentGate();

    volatile boolean interrupted = false;
    volatile boolean lastTurnSucceeded;
    public boolean lastTurnSucceeded() { return lastTurnSucceeded; }
    private volatile int lastTurnToolRounds;
    public int lastTurnToolRounds() { return lastTurnToolRounds; }
    public boolean wasInterrupted() { return interrupted; }
    List<Skill> allSkills = new ArrayList<Skill>();
    /** §7.1 skills.enabled=false（应急）：禁 fork/内联 shell/paths 扩展，V68 技能行为保留 */
    public volatile boolean skillsExtended = true;
    /** §7.1 paths 条件激活组件（SessionManager 装配；null=无扩展）。Read/Edit/Write 触碰匹配文件激活 */
    public volatile com.minion.core.skills.SkillPathActivation skillPathActivation;
    /** §7.1 内联 shell 执行器（Shell 分析器→PermissionEngine→§10.9 信任；null=禁注入） */
    public volatile com.minion.core.skills.SkillExpansion.ShellRunner skillShellRunner;
    /** 待注入的技能加载队列（FX 线程 /skill 与工具线程 Skill 工具入队；主循环检查点 drain 后注入历史）。
     *  队列级去重：同名已在队列 → 跳过（同轮防重复插入）；历史级幂等由 Skill 工具报告、模型判断 */
    final List<SkillLoad> pendingSkillLoads = new ArrayList<SkillLoad>();
    java.util.function.Function<JsonObject, String> subAgentRunner; // Task 15 注入
    /** 仅 reviewChanges 在同一线程内开启；普通模型工具不能自行取得这个受信权限。 */
    final ThreadLocal<Boolean> trustedReviewModelSelection = new ThreadLocal<Boolean>();
    /** 本线程最近一次同步派发里子 Agent 有没有真的开始执行（executeChild 里 sub.run() 之前置位）。
     *  TaskTool 据此区分“跑过之后失败”（结果不确定）和“派发前就被拒”（参数不合法 / 排队已满 / 已取消：没有任何副作用）。
     *  用线程变量：同一条 assistant 消息里的多个工具调用可能并行执行，共用一个字段会互相覆盖 */
    final ThreadLocal<Boolean> childRunStarted=new ThreadLocal<Boolean>();
    public boolean childRunStarted() { return Boolean.TRUE.equals(childRunStarted.get()); }

    public int roundLimit = DEFAULT_ROUND_LIMIT;
    public void requestExecutionMode(ExecutionMode mode){pendingExecutionMode=mode==null?ExecutionMode.NORMAL:mode;}
    public ExecutionMode currentExecutionMode(){return ExecutionMode.parse(session.taskState.executionMode);}
    /** 已给下一条任务武装的执行模式（/plan 等）；null=没有武装，下一条任务用默认模式 */
    public ExecutionMode armedExecutionMode(){return pendingExecutionMode;}
    int taskWindowLimit;
    volatile ToolSchedulingPolicy toolSchedulingPolicy=ToolSchedulingPolicy.conservative();
    volatile String toolPolicyFingerprint;
    boolean batchProtocolRejected;
    private long policyObservedAt;
    private volatile String pendingEditDiagnostics;
    /** 编辑成功后要不要向已在运行的 LSP server 要新版本诊断：LSP 总开关和编辑诊断开关都打开才做。出厂 lsp.enabled=false，
     *  这里恒为 false，编辑后的行为与接线前逐字一致 */
    private boolean lspEditDiagnosticsEnabled(){
        com.minion.core.config.Config config=confirmGate==null?null:confirmGate.config();
        return config!=null&&config.lspEnabled()&&config.lspEditDiagnosticsEnabled();
    }
    java.util.function.Supplier<com.minion.core.llm.ModelCapabilityProfile> toolProfileSupplier;
    public void setToolProfileSupplier(java.util.function.Supplier<com.minion.core.llm.ModelCapabilityProfile> supplier) { toolExecutor.setToolProfileSupplier(supplier); }
    com.minion.core.llm.ModelCapabilityProfile currentToolProfile() { return toolExecutor.currentToolProfile(); }
    /** 视觉能力拒绝回调：上游明确拒绝图片输入时回调，由 SessionManager 写入模型能力存储，
     *  重启/换会话后注入前检查立即生效 */
    private volatile java.util.function.Consumer<Boolean> visionRejectionSink;
    public void setVisionRejectionSink(java.util.function.Consumer<Boolean> sink) { this.visionRejectionSink = sink; }
    static boolean isImageRejection(LlmException e) { return StreamRecoveryPolicy.isImageRejection(e); }
    private boolean historyHasImages() { return streamRecovery.historyHasImages(); }
    private boolean recoverFromImageRejection() { return streamRecovery.recoverFromImageRejection(); }
    long taskTokenLimit;
    transient ContinuationBudget boundProgressBudget;
    volatile RuntimeJobRegistry runtimeJobs;
    volatile String runtimeJobProblem;
    com.minion.core.tools.dev.ProcessTool boundProcessTool;
    final java.util.Set<com.minion.core.tools.db.DbTool> boundDatabaseTools=java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<com.minion.core.tools.db.DbTool,Boolean>());
    volatile RuntimeJobCancellation runtimeJobWait=new RuntimeJobCancellation();
    final java.util.Set<String> observedJobs=new java.util.HashSet<String>();
    synchronized RuntimeJobRegistry runtimeJobs() throws java.io.IOException { return runtimeLedger.runtimeJobs(); }
    /** Read-only snapshot access for GUI; never creates/binds a ProcessTool or a new ledger. */
    public RuntimeJobRegistry peekRuntimeJobs(){return runtimeJobs;}

    // ==================== W13：统一作业账本 ====================
    // 子任务、自动化回合、浏览器下载都登记进本会话的运行任务账本：右侧「运行」面板统一查看、一键停止。
    // 账本只是“看得到、停得下”的登记处：登记失败（账本没开 / 写失败 / 满了）只提示，从不拦工作本身。

    /** 账本里的作业种类；停止时按它分发（browser: 前缀下面再分下载等） */
    public static final String CHILD_JOB_KIND="child",AUTOMATION_JOB_KIND="automation",BROWSER_JOB_KIND_PREFIX="browser:";

    private final com.minion.core.tools.BackgroundWorkLedger backgroundLedger=new com.minion.core.tools.BackgroundWorkLedger(){
        @Override public Object started(String kind,String description,String externalId,String resultPath,String status,String detail){
            return trackBackgroundWork(kind,description,externalId,resultPath,status,detail);
        }
        @Override public void update(Object ticket,String status,String resultPath,String detail){
            finishBackgroundWork(ticket,status,resultPath,detail);
        }
    };
    /** 本会话的后台账本入口：给需要登记后台工作的工具用（浏览器下载） */
    public com.minion.core.tools.BackgroundWorkLedger backgroundWorkLedger(){return backgroundLedger;}
    /** 浏览器下载的取消入口：由 BrowserActionTool 在首次使用时接上（发 Browser.cancelDownload） */
    volatile java.util.function.Predicate<String> browserDownloadCanceller;
    com.minion.core.tools.browser.BrowserActionTool boundBrowserTool;

    Object trackBackgroundWork(String kind,String description,String externalId,String resultPath,String status,String detail) { return runtimeLedger.trackBackgroundWork(kind, description, externalId, resultPath, status, detail); }
    void finishBackgroundWork(Object ticket,String status,String resultPath,String detail) { runtimeLedger.finishBackgroundWork(ticket, status, resultPath, detail); }
    static RuntimeJobRegistry.Status ledgerStatus(String status) { return RuntimeLedger.ledgerStatus(status); }
    static String firstLine(String text) { return RuntimeLedger.firstLine(text); }

    public String stopRuntimeJob(String jobId) { return runtimeLedger.stopRuntimeJob(jobId); }

    boolean costLedgerEnabled() {
        return confirmGate != null && confirmGate.config() != null && confirmGate.config().costLedgerEnabled();
    }

    boolean deliverableManifestEnabled() {
        return confirmGate != null && confirmGate.config() != null && confirmGate.config().deliverableManifestEnabled();
    }

    boolean browserCancelReceiptEnabled() {
        return boundBrowserTool != null && boundBrowserTool.cancelReceiptEnabled();
    }

    /** P1-4 只读构造当前浏览器下载取消回执：不重复发送取消命令，sent 为本次取消出口真实下发结果。 */
    public com.google.gson.JsonObject browserCancelReceiptJson(String guid, boolean sent) {
        String progressState = "";
        try {
            com.minion.core.tools.browser.BrowserSession s = boundBrowserTool != null ? boundBrowserTool.browserSessionOrNull() : null;
            if (s != null) progressState = s.browserDownloadProgressState(guid);
        } catch (RuntimeException ignored) { }
        boolean terminalCanceled = "canceled".equalsIgnoreCase(progressState);
        return com.minion.core.tools.CancellationReceiptMapper.forBrowserDownload(sent, terminalCanceled,
                "浏览器当前进度状态=" + (progressState.isEmpty() ? "unknown" : progressState) + "；浏览器下载取消不等于服务端业务停止");
    }
    String awaitForegroundJobs() throws InterruptedException { return runtimeLedger.awaitForegroundJobs(); }
    public void configureTaskBudget(int windows, long tokens) { contextInspector.configureTaskBudget(windows, tokens); }
    void bindProgressBudget() { contextInspector.bindProgressBudget(); }
    void refreshTaskBudgetUsage() { contextInspector.refreshTaskBudgetUsage(); }
    final ToolSchemaRouter schemaRouter=new ToolSchemaRouter();
    final java.util.Set<String> externalOpenedThisTurn=
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());
    final com.minion.core.llm.PhaseTimings phaseTimings=new com.minion.core.llm.PhaseTimings();
    long compressionStartedNanos;
    public JsonObject phaseTimings(){JsonObject out=phaseTimings.snapshot();out.add("schemaRouting",schemaRouter.stats());out.addProperty("scope","current_process_current_task; tool=parallel_batch_wall; final_verification=review_call_wall");return out;}
    public void recordQueueWait(long millis){phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.QUEUE,Math.max(0,millis));session.taskState.observedPhaseTimings=phaseTimings();}
    /** 瞬时错误长重试策略（429/500/502；默认固定 5s/次，总时长 20 分钟；测试可覆写小参数） */
    public RetryPolicy retryPolicy = RetryPolicy.transientErrors();
    /** §1.3 模型降级链（默认空=不降级，行为与 legacy 完全一致）；switcher 返回实际切换到的模型名或 null */
    volatile String[] fallbackChain = new String[0];
    volatile java.util.function.UnaryOperator<String> fallbackSwitch;
    /** §1.2 连续过载计数（529/overloaded_error）：≥3 触发降级或报"服务反复过载" */
    int consecutiveOverloads;
    /** 组合 A P0-2：额度/余额不足（failureClass=quota）时是否允许按降级链自动换模型。
     *  由 {@code model.quotaFallback.enabled} 在装配会话时写入，默认 false：不足时只给一句可读的话，绝不自动换模型。 */
    private volatile boolean quotaFallbackEnabled;
    /** 组合 A P0-2：把降级链上的一项（界面里是模型的显示名）解析成模型名，<b>只解析、不切换</b>；
     *  找不到配置返回 null。额度切换前先用它排除「已经判过额度不足的模型」，不去碰客户端。 */
    private volatile java.util.function.Function<String, String> quotaFallbackResolver;
    /** 2.4.46 组合 1：任务级模型路由（model.taskRouting.enabled，默认 false）。false 时额度不足的换模型只由
     *  {@link #quotaFallbackEnabled} 决定；true 时候选模型先过 {@link com.minion.core.llm.ModelRoutingPolicy}。装配会话时写入 */
    private volatile boolean taskRoutingEnabled;
    /** 每个根任务里最多自动切换几次（model.taskRouting.maxSwitches，1..20） */
    private volatile int taskRoutingMaxSwitches = com.minion.core.llm.ModelRoutingPolicy.DEFAULT_MAX_SWITCHES;
    /** 允许自动切换到的模型白名单（model.taskRouting.whitelist：逗号分隔、精确匹配、忽略大小写）；空 = 路由打开时也不切 */
    private volatile String taskRoutingWhitelist = "";
    /** 高风险任务（model.taskRouting.highStakes）：路由打开时不自动切换 */
    private volatile boolean taskRoutingHighStakes;
    /** 本根任务里已经自动切换的次数；换了一个新的根任务就从头计（与已试记录同一处清零） */
    private int taskRoutingSwitches;
    /** 本会话的模型切换账本：无论路由是否打开，发生过的自动切换都记一笔 */
    private final com.minion.core.llm.HandoffLedger handoffLedger = new com.minion.core.llm.HandoffLedger();

    // ==================== §1.4 长度升档 + §1.5 token 预算（默认值=V68 现状） ====================
    /** §1.4 总开关（llm.autoContinue.enabled 默认 true） */
    public boolean llmAutoContinue = true;
    /** §1.4 升档目标（llm.escalatedMaxTokens 默认 64000；受模型上限约束） */
    public int llmEscalatedMaxTokens = 64000;
    /** §1.4 默认输出档位（规格参考值 8000，对齐 V68 实际默认 8192）：≤ 此档才升档 */
    public int llmDefaultMaxTokensCap = 8192;
    /** §1.4 续写次数上限（llm.maxContinueRecovery 默认 12=V68；cc 语义可配 3） */
    public int llmMaxContinueRecovery = 12;
    /** §1.5 预算开关（budget.enabled 默认 true；无预算输入零影响） */
    public boolean budgetEnabled = true;
    /** 宿主控制的根任务预算；默认不限，由主循环共享给全部 DAG 子 Agent。 */
    public volatile AgentRunBudget runBudget = AgentRunBudget.unlimited();
    /** true=交互式根会话；每轮用户任务开始时重置共享预算。Teammate 等后台根应关闭。 */
    public volatile boolean resetRunBudgetOnRootTurn = true;
    /** §2.2 元数据驱动并行（tools.parallel.metadataDriven 默认 false=按名判定的 V68 现状） */
    public boolean toolsParallelMetadataDriven = false;
    /** P1-C（tools.orderedConcurrency.enabled 默认 false）：开启后走只读并行/写互斥+按序回执+取消补槽调度 */
    public volatile boolean orderedConcurrencyEnabled = false;
    /** P1-C（agent.childNotice.mode 默认 batch_boundary）：immediate 时每批只排空 1 条并在空闲时立即注入 */
    volatile String childNoticeMode = "batch_boundary";
    String childNoticeMode() {
        if (confirmGate != null && confirmGate.config() != null) return confirmGate.config().agentChildNoticeMode();
        return childNoticeMode == null ? "batch_boundary" : childNoticeMode;
    }
    /** steer.immediateDelivery（默认 true）：运行中发来的引导不等当前的模型输出 / 工具调用做完——在最近的安全检查点打断它，
     *  立即让模型读到。false = 沿用旧时机（当前这一步执行完，下一个排空点才读）。有配置时每次现读（/config、--config 改了立刻生效） */
    volatile boolean steerImmediateDelivery = true;
    public boolean steerDeliveredImmediately() {
        if (confirmGate != null && confirmGate.config() != null) return confirmGate.config().steerImmediateDelivery();
        return steerImmediateDelivery;
    }
    /** 引导打断信号：每收到一条要立即送达的运行中引导就 +1。会话线程在每一轮排空补充之后记下当时的值（{@link #steerRoundBaseline}），
     *  这一轮里值变了，就说明模型还没读到新来的引导。它与 interrupted（用户停止，结束本轮）是两回事：引导打断只让当前这一步让路，
     *  不置 interrupted、不停子任务、不进桌面急停，任务照常继续 */
    final java.util.concurrent.atomic.AtomicLong steerSignal = new java.util.concurrent.atomic.AtomicLong();
    /** 这一轮开头排空补充之后的信号值；只由会话线程读写 */
    long steerRoundBaseline;
    /** 排空之后这一轮里有没有新的引导要立即送达 */
    boolean steerArrivedSinceRoundStart() { return steerSignal.get() != steerRoundBaseline; }
    /** 主模型的那一次流式请求正在飞：只有它引导可以直接取消（压缩摘要、结束核验这些旁路请求不在此列） */
    volatile boolean streamInFlight;
    /** 当前在飞主模型流的执行线程（cutForSteer 只取消这一条流，不用 llm.cancel() 误伤共享同一客户端的子任务流） */
    volatile Thread rootStreamThread;
    /** §8.2 协调器模式（agent.coordinatorMode 默认 false）：system prompt 增补分工段 */
    public boolean coordinatorMode;
    /** J 批：协调队列并行度（agent.childConcurrency 默认 4，夹 1..16）；运行期 child_capacity 可覆盖 */
    public int childConcurrency = 4;
    /** 代码子任务（requiresMerge）在自己的 git worktree 里可以用 Bash / Build 编译、跑测试自测
     *  （agent.child.worktreeSelfTest 默认 true）；口径见 {@link WorktreeCommandPolicy} */
    public volatile boolean childWorktreeSelfTest = true;
    /** §5.7 会话记忆辅助压缩（compact.sessionMemory.enabled 默认 false=legacy） */
    public boolean sessionMemoryCompactEnabled;
    /** §5.8 工具批摘要（toolSummary.enabled 默认 false=legacy；经 SideQuery 异步） */
    public boolean toolSummaryEnabled;
    /** §5.3 压缩后文件重读（compact.restore.enabled 默认 true；无读状态时零影响） */
    public boolean compactRestoreEnabled = true;
    /** 组合 A P0-3：自动压缩「刚压完又被撑满」保护（compaction.refillGuard.enabled 默认 true；只经 RuntimeFeatureSettings 写） */
    public boolean compactionRefillGuardEnabled = true;
    /** §5.1 microcompact（microcompact.enabled 默认 false=legacy；replica-offline 开启） */
    public boolean microcompactEnabled = false;
    public int microcompactIdleMinutes = 60;
    long lastAssistantAt;   // 最近一次 assistant 入历史时间（microcompact 闲置判据）
    // ==================== §1.1 成本统计与缓存打破检测（默认开，纯观测无副作用） ====================
    public boolean costTrackingEnabled = true;
    public boolean cacheBreakDetectEnabled = true;
    final com.minion.core.llm.CostTracker costTracker = new com.minion.core.llm.CostTracker();
    final com.minion.core.llm.PromptCacheBreakDetector cacheBreakDetector =
            new com.minion.core.llm.PromptCacheBreakDetector();

    public com.minion.core.llm.CostTracker costTracker() { return costTracker; }
    public com.minion.core.llm.PromptCacheBreakDetector cacheBreakDetector() { return cacheBreakDetector; }

    public String contextView() { return contextInspector.contextView(); }

    // ---------------------------------------------------------------- 路线图 T17：上下文固定与裁剪

    static final int MAX_PINNED_FILES = 8, MIN_PRUNE_CHARS = 2000;
    static final String PRUNED_PREFIX = "[已折叠：";

    /** 固定到上下文的文件（相对工作区、'/' 分隔）。压缩后排在最近文件之前重读，所以从下一次压缩起生效。 */
    public List<String> pinnedFiles() { return session.pinnedFilesSnapshot(); }

    public boolean isPinned(String raw) { return contextInspector.isPinned(raw); }

    public boolean pinFile(String raw) { return contextInspector.pinFile(raw); }

    public boolean unpinFile(String raw) { return contextInspector.unpinFile(raw); }

    public List<Object[]> largestToolOutputs(int limit) { return contextInspector.largestToolOutputs(limit); }

    public ToolResult pruneToolOutput(String callId) { return contextInspector.pruneToolOutput(callId); }

    public String costReport() { return contextInspector.costReport(); }
    /** §6.1 MINION.md 装载器（instructions.enabled 默认 false=不发现；非 null 且启用时请求侧注入） */
    volatile com.minion.core.context.InstructionLoader instructionLoader;

    public void setInstructionLoader(com.minion.core.context.InstructionLoader loader) { promptAssembler.setInstructionLoader(loader); }

    /**
     * §12.2 SDK 宿主权限回调（can_use_tool）：仅 Headless 双向协议模式接线；默认 null 不改变 GUI/legacy。
     * 返回 allow + updatedInput 时，AgentLoop 必须重过 PreToolUse + ConfirmGate 完整管线，绝不绕过权限。
     */
    public interface CanUseToolCallback {
        final class Decision {
            public final boolean allow;
            public final String reason;
            public final JsonObject updatedInput;
            public final com.google.gson.JsonArray permissionUpdates;
            public Decision(boolean allow, String reason, JsonObject updatedInput,
                            com.google.gson.JsonArray permissionUpdates) {
                this.allow = allow;
                this.reason = reason;
                this.updatedInput = updatedInput;
                this.permissionUpdates = permissionUpdates;
            }
            public static Decision allow(JsonObject updatedInput, com.google.gson.JsonArray permissionUpdates) {
                return new Decision(true, null, updatedInput, permissionUpdates);
            }
            public static Decision deny(String reason) {
                return new Decision(false, reason, null, null);
            }
        }
        /** 是否对低危已放行工具也强制回调宿主（§4.7/§12.2 requireCanUseTool） */
        boolean requireForAllTools();
        Decision check(String toolUseId, Tool tool, JsonObject input) throws InterruptedException;
    }

    volatile CanUseToolCallback canUseToolCallback;

    public void setCanUseToolCallback(CanUseToolCallback callback) { toolExecutor.setCanUseToolCallback(callback); }

    /** §4.7 CC 语义 Hook 系统（PreToolUse 等工具事件已由 guard 接线；其余事件点见 runCcHook） */
    final com.minion.core.hooks.HookSystem ccHookSystem;

    /** 武装/解除本会话工具只读门禁（计划/审查模式内部使用；宿主与测试可直呼） */
    public void armReadOnlyGuard(boolean on) { executionGuard.setReadOnlyTurn(on); }
    /** SessionStart 只在会话首次用户输入触发一次 */
    boolean ccSessionStarted;

    public com.minion.core.hooks.HookSystem ccHookSystem() { return ccHookSystem; }

    String runCcHook(String event, com.google.gson.JsonObject payload) { return toolExecutor.runCcHook(event, payload); }

    void notifyHook(String event, com.google.gson.JsonObject payload) { toolExecutor.notifyHook(event, payload); }

    boolean lengthEscalationUsed;
    /** T14-A1：流恢复策略的宿主适配（包内匿名类，私有成员不出类） */
    private final RecoveryHost recoveryHost = new RecoveryHost() {
        @Override public Session session() { return AgentLoop.this.session(); }
        @Override public ContextManager contextManager() { return AgentLoop.this.contextManager(); }
        @Override public LlmClient llmClient() { return AgentLoop.this.llmClient(); }
        @Override public AgentUi ui() { return AgentLoop.this.ui(); }
        @Override public void appendLive(Message message) { AgentLoop.this.appendLive(message); }
        @Override public java.util.function.Consumer<Boolean> visionRejectionSink() { return visionRejectionSink; }
        @Override public int llmDefaultMaxTokensCap() { return llmDefaultMaxTokensCap; }
        @Override public int llmEscalatedMaxTokens() { return llmEscalatedMaxTokens; }
        @Override public void markLengthEscalationUsed() { lengthEscalationUsed = true; }
        @Override public void notifyCompressing(boolean active) { AgentLoop.this.notifyCompressing(active); }
        @Override public List<Message> compressSnapshot(List<Message> history, boolean recovery) { return AgentLoop.this.compressSnapshot(history, recovery); }
        @Override public List<Message> compressForOverflow(List<Message> history) { return compaction.compressForOverflow(history); }
        @Override public boolean adoptCompaction(List<Message> before, List<Message> compacted) { return AgentLoop.this.adoptCompaction(before, compacted); }
        @Override public void pushContextStats() { AgentLoop.this.pushContextStats(); }
        @Override public void discardCompactionTicket() { compaction.discardTicket(); }
    };
    /** T14-A1：流恢复策略；AgentLoop 内同名方法为一行委托 */
    final StreamRecoveryPolicy streamRecovery = new StreamRecoveryPolicy(recoveryHost);
    /** T14-A2：压缩服务的宿主适配（包内匿名类，私有成员不出类） */
    private final CompactionHost compactionHost = new CompactionHost() {
        @Override public Session session() { return AgentLoop.this.session(); }
        @Override public ContextManager contextManager() { return AgentLoop.this.contextManager(); }
        @Override public LlmClient llmClient() { return AgentLoop.this.llmClient(); }
        @Override public AgentUi ui() { return AgentLoop.this.ui(); }
        @Override public Workspace workspace() { return workspace; }
        @Override public SessionStore store() { return store; }
        @Override public Object newFenceToken() { return new ToolOwner(AgentLoop.this); }
        @Override public boolean fenceTokenMatches(Object token) { return token instanceof ToolOwner && ((ToolOwner) token).matches(AgentLoop.this); }
        @Override public Object artifactFence() { return artifactFence; }
        @Override public boolean compactRestoreEnabled() { return compactRestoreEnabled; }
        @Override public boolean sessionMemoryCompactEnabled() { return sessionMemoryCompactEnabled; }
        @Override public boolean refillGuardEnabled() { return compactionRefillGuardEnabled; }
        @Override public int lastIneffectiveAutoCompressTokens() { return lastIneffectiveAutoCompressTokens; }
        @Override public void setLastIneffectiveAutoCompressTokens(int tokens) { lastIneffectiveAutoCompressTokens = tokens; }
        @Override public boolean historyRetrievalPending() { return historyRetrievalPending; }
        @Override public void setHistoryRetrievalPending(boolean pending) { historyRetrievalPending = pending; }
        @Override public boolean memoryRecallPending() { return memoryRecallPending; }
        @Override public void setMemoryRecallPending(boolean pending) { memoryRecallPending = pending; }
        @Override public String recallUserText() { return recallUserText; }
        @Override public boolean explicitHistoryRecall(String text) { return AgentLoop.this.explicitHistoryRecall(text); }
        @Override public void setCompactionHandoffPending(boolean pending) { compactionHandoffPending = pending; }
        @Override public String runCcHook(String event, JsonObject payload) { return AgentLoop.this.runCcHook(event, payload); }
        @Override public SessionHooks sessionHooks() { return sessionHooks; }
        @Override public JsonObject hookMetadata() { return AgentLoop.this.hookMetadata(); }
        @Override public void persistSession() { AgentLoop.this.persistSession(); }
        @Override public void appendLive(Message message) { AgentLoop.this.appendLive(message); }
        @Override public boolean scheduledTurn() { return scheduledTurn; }
        @Override public boolean interrupted() { return interrupted; }
        @Override public boolean hasPendingSupplements() { return AgentLoop.this.hasPendingSupplements(); }
        @Override public void configureTaskContext() { AgentLoop.this.configureTaskContext(); }
        @Override public void notifyCompressing(boolean active) { AgentLoop.this.notifyCompressing(active); }
        @Override public void pushContextStats() { AgentLoop.this.pushContextStats(); }
        @Override public void onCompactionAdopted() {
            if(contextManager!=null)contextManager.clearObservedRequestTokens();
            clearFixedRecall();
            // 压缩改写了大段历史，稳定前缀之外的部分不再命中是必然的：预约一次，别记成“服务端原因”的缓存打破
            cacheBreakDetector.expectBreak();
        }
    };
    /** T14-A2：压缩服务；AgentLoop 内 compactNow、压缩快照与采纳压缩为一行委托 */
    final CompactionService compaction = new CompactionService(compactionHost);
    Long turnTokenBudget;
    long turnUsedTokens, lastRoundTokens = -1, prevRoundTokens = -1;
    int budgetContinuations;

    public void setModelFallback(String chainCsv, java.util.function.UnaryOperator<String> switcher) { turnRecoveryHandler.setModelFallback(chainCsv, switcher); }

    /** 组合 A P0-2：见 {@link #quotaFallbackEnabled}；装配会话时按配置写一次 */
    public void setQuotaFallbackEnabled(boolean enabled) { this.quotaFallbackEnabled = enabled; }

    /** 组合 A P0-2：见 {@link #quotaFallbackResolver}；与 {@link #setModelFallback} 一起在装配会话时写一次 */
    public void setQuotaFallbackResolver(java.util.function.Function<String, String> resolver) {
        this.quotaFallbackResolver = resolver;
    }

    boolean quotaFallbackEnabled() { return quotaFallbackEnabled; }

    /** 2.4.46 组合 1：任务级模型路由的四项设置；装配会话时按配置写一次 */
    public void setTaskRouting(boolean enabled, int maxSwitches, String whitelist, boolean highStakes) {
        this.taskRoutingEnabled = enabled;
        this.taskRoutingMaxSwitches = com.minion.core.llm.ModelRoutingPolicy.clampMaxSwitches(maxSwitches);
        this.taskRoutingWhitelist = whitelist == null ? "" : whitelist.trim();
        this.taskRoutingHighStakes = highStakes;
    }

    public com.minion.core.llm.HandoffLedger handoffLedger() { return handoffLedger; }

    boolean taskRoutingEnabled() { return taskRoutingEnabled; }
    int taskRoutingMaxSwitches() { return taskRoutingMaxSwitches; }
    String taskRoutingWhitelist() { return taskRoutingWhitelist; }

    /** 本根任务里已经自动切换的次数（与切换在同一把锁里读） */
    int taskRoutingSwitches() { synchronized (quotaExhaustedModels) { return taskRoutingSwitches; } }

    /** /handoff 的正文：两个开关、白名单、上限与切换账本（只读） */
    public String handoffText() {
        synchronized (quotaExhaustedModels) {
            StringBuilder out = new StringBuilder("模型切换与路由：\n")
                    .append("model.taskRouting.enabled = ").append(taskRoutingEnabled).append('\n')
                    .append("model.quotaFallback.enabled = ").append(quotaFallbackEnabled).append('\n')
                    .append("model.taskRouting.highStakes = ").append(taskRoutingHighStakes).append('\n')
                    .append("model.taskRouting.whitelist = ")
                    .append(taskRoutingWhitelist.isEmpty() ? "（空：路由打开时也不自动切换）" : taskRoutingWhitelist).append('\n')
                    .append("model.taskRouting.maxSwitches = ").append(taskRoutingMaxSwitches)
                    .append("（每个根任务；本根任务已切换 ").append(taskRoutingSwitches).append(" 次）");
            return out.append('\n').append(handoffLedger.renderSummary()).toString();
        }
    }

    String nextFallbackModel() { return turnRecoveryHandler.nextFallbackModel(); }

    private static boolean isOverload(LlmException e) { return StreamRecoveryPolicy.isOverload(e); }

    /** 组合 A P0-2：额度/余额不足（{@link com.minion.core.llm.ModelFailureClass.Kind#QUOTA}）——不长重试、不走单次重试 */
    private static boolean isQuotaFailure(LlmException e) {
        return e != null && e.failureClass() == com.minion.core.llm.ModelFailureClass.Kind.QUOTA;
    }

    /** 组合 A P0-2：首次模型调用即额度/余额不足时的处理（从 callModelWithRetry 提出，不新增该方法内的裸出口/返回出口计数） */
    private ModelResponse handleInitialQuotaFailure(ModelResponse response, LlmException e,
            StringBuilder content, StringBuilder thinking) {
        if (noOutputYet(content, thinking) && tryQuotaFallbackSwitch(e)) return response.restartRound();
        ui.onError(quotaErrorText(e));
        return response.exitTurn();
    }

    /** 同一个根任务里已经被判过「额度/余额不足」的模型（按模型名记，连同试过的链项）：换模型只往没被判过的换，
     *  否则备用模型同样没额度时会换过去、再失败、再换回来，无限打转。 */
    private final java.util.Set<String> quotaExhaustedModels =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());
    /** {@link #quotaExhaustedModels} 是哪个根任务（{@code session.taskState.id}）的：换了一个新的用户根任务就重新记 */
    private String quotaExhaustedTaskId;

    /**
     * 组合 A P0-2：额度/余额不足时按降级链换模型。只有 {@code model.quotaFallback.enabled} 打开、链上有下一个模型
     * 且切换成功才换；换成了写审计日志（DiagnosticLog）、注入系统提示、更新会话的模型字段
     * （模型指纹由切换器重建客户端时更新）。返回 true = 已换模型（调用方重建请求整发）。
     *
     * <p>链上的每一项在同一个根任务里只试一次，每个模型只被判一次额度不足：已经判过的模型（包括链上后面的项指向的模型）
     * 不再换过去——备用模型同样没额度时不会换回去、也不会打转。链项按顺序逐个看（不是 {@link #nextFallbackModel()}
     * 的「当前 override 之后的下一项」）：链上写的是显示名、而 override 记的是模型名，按「下一项」会一直回到第一项。
     * 先用 {@link #quotaFallbackResolver} 只解析不切换地排除已判过额度不足的模型，不去碰客户端。
     *
     * <p>已试过的记录按根任务分代：同一个根任务里的重试、换模型后的整发、自动续接、父 Agent 恢复都沿用同一份记录，
     * 不会换回去打转；新的用户消息开启了另一个根任务时，记录清空重来——套餐额度按周、按月重置之后，
     * 长期会话里的新任务还能选回之前判过额度不足的模型。
     */
    private boolean tryQuotaFallbackSwitch(LlmException e) {
        synchronized (quotaExhaustedModels) {   // 记录的读、写、清都在这一把锁里
            retireExhaustionOfEarlierRootTask();
            return tryQuotaFallbackSwitchOfCurrentTask(e);
        }
    }

    /** 根任务换了（{@code session.taskState.id} 不一样）：上一个根任务的已试记录作废 */
    private void retireExhaustionOfEarlierRootTask() {
        String task = session.taskState == null ? null : session.taskState.id;
        if (task == null || task.equals(quotaExhaustedTaskId)) return;
        quotaExhaustedTaskId = task;
        quotaExhaustedModels.clear();
        taskRoutingSwitches = 0;
    }

    /** 2.4.46 组合 1：路由打开时，降级链上的一项要先过 {@link com.minion.core.llm.ModelRoutingPolicy}；被拒只记诊断日志，接着看下一项 */
    private boolean routingAllows(String entry, String target, String from, LlmException e) {
        com.minion.core.llm.ModelRoutingPolicy.Decision decision = com.minion.core.llm.ModelRoutingPolicy.evaluate(
                entry, target, from, taskRoutingWhitelist, taskRoutingSwitches, taskRoutingMaxSwitches,
                taskRoutingHighStakes ? com.minion.core.llm.ModelRoutingPolicy.Risk.HIGH_STAKES
                        : com.minion.core.llm.ModelRoutingPolicy.Risk.NORMAL,
                quotaExhaustedModels);
        if (decision.allowed) return true;
        DiagnosticLog.info("model-task-routing-denied", "task=" + (session.taskState == null ? null : session.taskState.id)
                + " from=" + from + " candidate=" + entry + " reason=" + decision.reason + " http=" + e.httpCode);
        return false;
    }

    /** 记一笔切换账本：任务状态与子任务数取切换这一刻的只读快照，没有任务就记 null / 0 */
    private void recordHandoff(String from, String to, String reason, LlmException e) {
        TaskState task = session.taskState;
        int childTasks = 0, childDone = 0;
        if (task != null && task.children != null) {
            childTasks = task.children.size();
            for (TaskState.Child child : task.children)
                if (child != null && "completed".equals(child.status)) childDone++;
        }
        handoffLedger.record(from, to, reason, e == null ? 0 : e.httpCode, task == null ? null : task.id,
                task == null ? null : task.status, childTasks, childDone);
    }

    /** {@link #tryQuotaFallbackSwitch} 的主体，调用方已经拿着 {@link #quotaExhaustedModels} 的锁 */
    private boolean tryQuotaFallbackSwitchOfCurrentTask(LlmException e) {
        if (!quotaFallbackEnabled) return false;
        String from = session.modelOverride != null ? session.modelOverride : session.modelName;
        if (from != null) quotaExhaustedModels.add(from);
        java.util.function.UnaryOperator<String> switcher = fallbackSwitch;
        String[] chain = fallbackChain;
        if (switcher == null || chain == null) return false;
        java.util.function.Function<String, String> resolver = quotaFallbackResolver;
        for (String entry : chain) {
            if (entry == null || entry.isEmpty() || quotaExhaustedModels.contains(entry)) continue;   // 这一项本根任务已试过
            String target = resolver != null ? resolver.apply(entry) : entry;
            if (target == null) continue;   // 链上没有这一项配置：换下一项（切换器没被调用）
            if (target.equals(from) || quotaExhaustedModels.contains(target)) {
                quotaExhaustedModels.add(entry);   // 指向已判过额度不足的模型：记下这一项，不再试
                continue;
            }
            if (taskRoutingEnabled && !routingAllows(entry, target, from, e)) continue;   // 2.4.46：路由不许可的候选不碰切换器
            String switched = switcher.apply(entry);
            if (switched == null) continue;   // 这一项切换失败（构造失败）：换下一项，与过载降级同口径
            boolean alreadyExhausted = switched.equals(from) || quotaExhaustedModels.contains(switched);
            quotaExhaustedModels.add(entry);
            quotaExhaustedModels.add(switched);
            if (alreadyExhausted) return false;   // 切到的模型已判过额度不足：到此为止
            session.modelOverride = switched;
            session.messages.add(Message.taskControl(
                    "[系统提示] 当前模型额度或余额不足，已自动切换到 " + switched + "；本会话沿用该模型，可用 /model 切回"));
            DiagnosticLog.info("model-quota-fallback",
                    "task=" + session.taskState.id + " from=" + from + " to=" + switched + " http=" + e.httpCode);
            ui.onWarning("当前模型额度或余额不足，已自动切换到 " + switched);
            recordHandoff(from, switched, com.minion.core.llm.HandoffLedger.REASON_QUOTA, e);   // 2.4.46：账本与根任务计数
            taskRoutingSwitches++;
            return true;
        }
        return false;
    }

    /** 组合 A P0-2：额度/余额不足时给用户的一句可读的话（不含会触发上下文压缩 / 图片降级判定的关键词） */
    private String quotaErrorText(LlmException e) {
        StringBuilder text = new StringBuilder("当前模型额度或余额不足（HTTP ").append(e.httpCode).append("），已停止重试；");
        if (quotaFallbackEnabled) text.append("降级链上没有可用的下一个模型，请手动切换模型（/model）");
        else text.append("请手动切换模型（/model），或打开 model.quotaFallback.enabled 让它自动换到降级链上的下一个模型");
        return text.toString();
    }

    private boolean escalateMaxTokens() { return streamRecovery.escalateMaxTokens(); }

    boolean budgetNudgeWanted() { return turnDriver.budgetNudgeWanted(); }
    /** 工具空输出占位（配置 agent.emptyOutput.placeholder 注入；开启时成功空输出发「输出内容为空」占位） */
    public boolean emptyOutputPlaceholder = false;
    /** 连续工具失败止损阈值：达到后注入提醒让模型停止尝试并请求用户补充信息 */
    private static final int STUCK_THRESHOLD = 30;
    /** 连续失败工具计数（成功即清零；注入提醒后重置） */
    private int consecutiveToolErrors = 0;
    /** 本回合自动压缩失败/无收益时的 token 水位；至少再增长 1024 才重试，防止每个工具轮反复调用压缩模型。 */
    private int lastIneffectiveAutoCompressTokens = -1;
    public int threads = 4;
    final ExecutorService pool;
    /** AskUserQuestion 工具实例（构造注册；answerAskUser 经其送达回答） */
    final com.minion.core.tools.AskUserQuestionTool askUserTool;
    /** 进行中的工具 future（供 interrupt() 取消） */
    final List<Future<ToolResult>> inFlight = new ArrayList<Future<ToolResult>>();
    /** {@link #inFlight} 里哪些是浏览器调用（浏览器对标优化 P1-3，2026-12-25）：运行中引导打断时，只对它们先协作中止、再硬中断。和 inFlight 同一把锁保护 */
    private final java.util.IdentityHashMap<Future<ToolResult>, Boolean> inFlightBrowser = new java.util.IdentityHashMap<Future<ToolResult>, Boolean>();

    public AgentLoop(LlmClient llm, ToolRegistry registry,
                     SystemPromptBuilder promptBuilder, ConfirmGate confirmGate, AgentUi ui,
                     ContextManager contextManager, Workspace workspace, Session session) {
        this.llm = llm;
        this.registry = registry;
        this.promptBuilder = promptBuilder;
        this.confirmGate = confirmGate;
        if (confirmGate != null && confirmGate.config() != null) {
            this.orderedConcurrencyEnabled = confirmGate.config().toolsOrderedConcurrencyEnabled();
            this.childNoticeMode = confirmGate.config().agentChildNoticeMode();
        }
        this.ui = ui;
        this.contextManager = contextManager;
        this.workspace = workspace;
        this.session = session;
        if (contextManager != null) {
            contextManager.applySessionContextConfig(com.minion.core.config.SessionContextConfig.fromConfig(
                    confirmGate != null ? confirmGate.config() : null));
            bindLayeredSessionScope();
            contextManager.setLayeredLedgerSupplier(this::actionLedger);
            contextManager.setLayeredFactsSupplier(this::currentLayeredFacts);
        }
        bindExternalResultReader();
        ToolOutputStore.cleanupAsync(java.nio.file.Paths.get(workspace.workDir()));
        reloadChildNotifications();
        this.sessionHooks = new SessionHooks(workspace);
        // §1.1 恢复会话成本快照（同会话实例往返；非法快照按空处理）
        if (session.costJson != null) costTracker.restoreJson(session.costJson);
        this.executionGuard = new ToolExecutionGuard(workspace,false);
        this.executionGuard.bindBrowserHandleTarget(registry);
        // §4.7 CC 语义 Hook（默认 disabled；SessionManager 装配快照批准后经 ccHooks 装入）
        this.ccHookSystem = new com.minion.core.hooks.HookSystem(java.nio.file.Paths.get(workspace.workDir()));
        // 应急总闸 hooks.disableAll（2026-12-13 审查整改接线）：以前取值器没有任何调用点，设 true 也关不掉 hook。
        // 每次用到 hook 时现读配置——--config、settings 各层、企业锁定、运行期覆盖都算，拉闸立刻生效
        this.ccHookSystem.bindMasterSwitch(() -> this.confirmGate != null && this.confirmGate.config() != null
                && this.confirmGate.config().hooksDisableAll());
        this.ccHookSystem.bindRuntimeConfig(this.confirmGate != null ? this.confirmGate.config() : null);
        this.executionGuard.ccHooks(ccHookSystem);
        this.executionGuard.lifecycle(sessionHooks,this::hookMetadata,()->{
            ToolOwner owner=toolOwners.get();return !interrupted&&(owner==null||owner.current(this));
        });
        this.executionGuard.mutationAuthorizer((name,args)->{
            for(ChildTaskHost retired:retiredChildHosts)if(retired.mutationsPending())throw new IllegalStateException("旧修订子任务尚未物理退出，暂不执行主任务写入");
            // 办公室实测（2026-12-01）：子任务空转时主 Agent 被这条拒绝拦住，提示只让它去查/登记/等，登记又因没有证据被拒，
            // 于是反复尝试十几次。把出路写明白：可以取消，再缩小分工重派或自己接手
            ChildTaskHost host=childHost;if(host!=null&&host.mutationsPending())throw new IllegalStateException("子任务正在执行或等待依赖；先child_status/child_review/child_wait，写入工具未执行。"
                    + "若某子任务长时间没有新进展（见child_status的idleSeconds/emptyRounds），用child_cancel(stepId,attempt,note)取消它，再缩小分工重派或由你接手");
            // §8.1 后台写入型子任务没有写范围隔离：其在执行/排队期间主任务不写入，避免并发改同一文件
            if(backgroundWorkerBusy())throw new IllegalStateException("后台写入型子任务正在执行或排队，主任务暂不写入；先用 AgentControl child_wait 等其返回");
        });
        this.executionGuard.allowTrackingRoot(promptBuilder.tempDir());
        this.executionGuard.waitObserver(ms->phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.LOCK_WAIT,ms));
        if (session.taskState == null) session.taskState = new TaskState();
        for(SteeringReceipt recovered:SteeringTracker.recover(session))ui.onSteeringReceipt(recovered);
        this.reliability=new ReliabilityService(workspace,session.id);
        this.stopAdjudicator=new StopAdjudicator(session,reliability,this::evidencePathAllowed,this::currentExecutionMode);
        this.executionGuard.journal(reliability,()->toolOwners.get()==null?session.taskState.id:toolOwners.get().taskId,"root");
        session.taskState.restoreFromHistory(session.messages);
        session.taskState.recoverAfterRestart();
        // daemon 线程：main() 返回后 JVM 可正常退出（T21 REPL）
        // 线程名带会话 id 前缀：多会话并行时 thread dump 可区分归属
        final String poolName = "minion-tools-" + (session.id == null ? "?" : session.id);
        this.pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, poolName);
            t.setDaemon(true);
            return t;
        });
        // T15：构造末尾自动注册 task 工具并注入默认子 agent 执行器
        registry.register(new com.minion.core.tools.TaskTool(this));
        registry.register(new com.minion.core.tools.SkillTool(this));
        // 终审修复：TodoWriteTool 按会话自动注册（构造捕获 session.todos 实例引用，
        // restoreSession/startNewSession 原地装载保证引用持续有效——与旧 Main 接线语义一致；
        // 每会话独立 registry 下模型可见 todo 工具，此前仅 TaskTool 自动注册导致 TodoWrite 静默丢失）
        registry.register(new com.minion.core.tools.TodoWriteTool(session.todos));
        // WP20 §9.4：只读的 TodoRead 与 TodoWrite 读同一份清单；根清单挂上宿主（修订 fence、落盘、事件），
        // 清单事件经 ui 送到界面 / SDK——不触发模型轮
        registry.register(new com.minion.core.tools.TodoReadTool(session.todos));
        session.todos.bind(todoHost);
        taskBoardEvents.subscribe(event -> ui.onTaskBoardChanged(event));
        // 后台工具（Monitor）的控制消息经 Session 转进本循环的轮边界通道，不再直写 session.messages
        session.controlNoticeSink = controlNoticeSink;
        this.askUserTool = new com.minion.core.tools.AskUserQuestionTool(new AgentUi() {
            @Override public void onAskUserStart(String question) {
                session.taskState.runtimePhase="waiting_user";AgentLoop.this.ui.onAskUserStart(question);
            }
            @Override public void onAskUserDone(String answer) {
                session.taskState.runtimePhase=null;AgentLoop.this.ui.onAskUserDone(answer);
            }
        });
        registry.register(askUserTool);
        registry.register(new com.minion.core.tools.AgentControlTool(this,workspace));
        // §3.4 计划模式工具对（EnterPlanMode 需要 loop 引用；ExitPlanMode 读会话计划文件）
        registry.register(new com.minion.core.tools.PlanModeTools.EnterPlanModeTool(this));
        registry.register(new com.minion.core.tools.PlanModeTools.ExitPlanModeTool(
                workspace.workDir(), session.id));
        // 路线图 T16：计划回合里唯一允许写的文件就是它；不设置的话只读守卫会把“写计划”也拦掉
        executionGuard.setPlanFile(com.minion.core.tools.PlanModeTools.planFile(workspace.workDir(), session.id));
        registry.register(new com.minion.core.tools.dev.CodeIndexTool(workspace,()->interrupted));
        com.minion.core.tools.RuntimeJobsTool runtimeJobsTool=new com.minion.core.tools.RuntimeJobsTool(()->{
            java.nio.file.Path root=java.nio.file.Paths.get(workspace.workDir()).toAbsolutePath().normalize();
            java.nio.file.Path expected=root.resolve(".minion/runtime-jobs/"+session.id+".json");
            RuntimeJobRegistry existing=runtimeJobs;
            if(existing!=null&&!expected.equals(existing.ledgerPath().toAbsolutePath().normalize()))
                throw new java.io.IOException("项目目录已改变，原作业账本保留；请在原项目核对或新建会话，不使用新目录冒充原始提交目录");
            java.util.List<java.nio.file.Path> allowed=new java.util.ArrayList<java.nio.file.Path>();allowed.add(root);
            if(promptBuilder.tempDir()!=null){java.nio.file.Path temp=java.nio.file.Paths.get(promptBuilder.tempDir());if(java.nio.file.Files.isDirectory(temp))allowed.add(temp);}
            for(String extra:workspace.extraAllowedDirs()){java.nio.file.Path path=java.nio.file.Paths.get(extra);if(java.nio.file.Files.isDirectory(path))allowed.add(path);}
            RuntimeJobRegistry jobs=runtimeJobs();
            if(!expected.equals(jobs.ledgerPath().toAbsolutePath().normalize()))throw new java.io.IOException("作业账本归属已改变，未核查文件");
            return new RuntimeJobRecovery(jobs,allowed,root);
        });
        // P0-3 功能 A：对账时向外部任务提供方做一次只读核验；配置不满足时 fromConfig 返回 null，工具保持原样
        ExternalJobProbe providerProbe=HttpExternalJobProbe.fromConfig(this.confirmGate!=null?this.confirmGate.config():null);
        if(providerProbe!=null)runtimeJobsTool.withExternalJobProbe(providerProbe);
        registry.register(runtimeJobsTool);
        registry.register(new com.minion.core.tools.DiscoverToolsTool(registry,schemaRouter,this));
        // 模型热切换回归修复：lambda 写在构造器内，简单名 llm 会按作用域规则捕获「构造器形参」
        // （创建会话时的旧客户端引用），导致 setLlm 切模型后主 agent 用新模型、子 agent 仍用旧模型
        // （事故：选 qwen 却由子 agent 烧光 deepseek 额度并报 402 余额不足）。
        // 必须显式 this.llm 读 volatile 字段，才与主循环请求路径（456/485 行）同源。
        com.minion.core.p2.BatchStepSupport.bindRegistry(registry.all(),
                this.p0Recovery.ledgerEnabled() ? actionLedger() : null, session.id, this.confirmGate != null ? this.confirmGate.config() : null);
        setSubAgentRunner(args -> launchChild(args));
    }

    // ==================== §8.1 后台子 agent（task 的 run_in_background=true） ====================
    // 2026-11-23 修复：此前只登记不执行——子任务永远停在 running，模型按提示 child_wait 等不到结果，
    // 僵尸记录还会挡住结构化派发（“旧同步worker仍在执行”）。现在由有界后台池真正执行 executeChild，
    // 返回结果在下一轮安全检查点注入主对话（不插在 tool_calls 与 tool 结果之间）。

    static int backgroundConcurrency(int configured) { return ChildOrchestrationFacade.backgroundConcurrency(configured); }
    /** 未结束后台子任务上限（排队+运行）；超过即拒绝本次派发，不无限堆积 */
    static final int BACKGROUND_CHILD_MAX_PENDING = 16;
    /** 后台子任务默认最长执行时间（毫秒）；超时中断子 agent，按失败/中断收尾 */
    static final long BACKGROUND_CHILD_DEFAULT_TIMEOUT_MS = 600_000L;

    /** 界面遥测用的回合相位（AgentUi.onPhase）：完成度门禁核验中 */
    static final String PHASE_VERIFYING = "verifying";
    /** 界面遥测用的回合相位：等待后台子Agent返回 */
    static final String PHASE_CHILDREN = "children";

    /** 一个后台子任务的执行状态（登记即入表；结束后出表） */
    static final class BackgroundChild {
        final String childId, taskId, mode;
        final long revision, timeoutMillis, enqueuedAt = System.currentTimeMillis();
        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
        final String executionId=java.util.UUID.randomUUID().toString();
        final java.util.concurrent.atomic.AtomicBoolean completionNotified = new java.util.concurrent.atomic.AtomicBoolean();
        /** 是否已被后台池接走（决定收尾时是否归还并发名额） */
        boolean started;
        /** W13：运行任务账本里的登记票据（接手执行时登记；账本不可用时为 null） */
        volatile Object ledgerTicket;

        BackgroundChild(String childId, String taskId, long revision, String mode, long timeoutMillis) {
            this.childId = childId; this.taskId = taskId; this.revision = revision;
            this.mode = mode; this.timeoutMillis = timeoutMillis;
        }
        boolean matches(String task, long rev) { return taskId.equals(task) && revision == rev; }
    }

    final Object backgroundLock = new Object();
    final Map<String, BackgroundChild> backgroundChildren = new LinkedHashMap<String, BackgroundChild>();
    final java.util.ArrayDeque<BackgroundChild> backgroundQueue = new java.util.ArrayDeque<BackgroundChild>();
    final java.util.Set<String> preStartedChildUi = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    final java.util.Set<String> backgroundFinalizing = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    int backgroundRunning, backgroundWorkersRunning;
    volatile boolean backgroundClosed;
    volatile ExecutorService backgroundPool;
    /** 当前任务/修订下已返回的后台子任务数（child_wait/child_status 的“没有可等任务”提示用） */
    String backgroundCounterTask;
    long backgroundCounterRevision;
    int backgroundReturned;
    /** 上一次 child_wait 是否“立即返回”（当时没有可等的子任务）；紧接着再等就是空转 */
    volatile boolean lastChildWaitIdle;
    /** child_wait 实际阻塞不足这个时长视为立即返回 */
    private static final long IDLE_CHILD_WAIT_MS = 500L;

    static String clipNotice(String text) { return ChildOrchestrationFacade.clipNotice(text); }

    boolean backgroundChildrenBusy() { return childOrchestrationFacade.backgroundChildrenBusy(); }

    void wakeChildWaiters() {
        childOrchestrationFacade.wakeBackgroundWaiters();
        ChildTaskHost host=childHost;
        if(host!=null)host.wakeWaiters();
    }

    boolean backgroundWorkerBusy() { return childOrchestrationFacade.backgroundWorkerBusy(); }

    static String toolAction(ToolCall call) { return ToolExecutor.toolAction(call); }

    /**
     * 检查点排空：后台线程产生的控制消息（技能路径激活、后台子Agent返回）在此注入主对话。
     * 只在轮次安全点调用——不能插在带 tool_calls 的 assistant 消息与 tool 结果之间（会破坏协议）。
     */
    final java.util.concurrent.ConcurrentLinkedQueue<Message> pendingControlNotices =
            new java.util.concurrent.ConcurrentLinkedQueue<Message>();
    /** 排空的互斥：内存通道按「先写入会话、再出队」提交，同一时刻只能有一个排空者 */
    final java.util.concurrent.atomic.AtomicBoolean noticeDraining = new java.util.concurrent.atomic.AtomicBoolean();
    /** P2-5：已经请提交方排了一个空闲排空、会话线程还没接手。入账后置位，会话线程排空时先复位：复位之后又有入账的会再请求一次，不丢唤醒 */
    final java.util.concurrent.atomic.AtomicBoolean noticeDrainRequested = new java.util.concurrent.atomic.AtomicBoolean();
    ParentNotificationStore childNotifications;
    /** 绑给 Session.controlNoticeSink 的那一个实例：关闭时按引用比对解绑，不误摘别的循环绑上的 */
    final java.util.function.Consumer<Message> controlNoticeSink = this::queueControlNotice;

    // ==================== WP20：任务清单的宿主与事件 ====================
    /** 任务面板事件总线（每会话一条）。清单提交成功之后才发布；会话关闭时摘掉全部监听。 */
    final TaskBoardEventBus taskBoardEvents = new TaskBoardEventBus(this::boardSessionId);
    private String boardSessionId() { return session.id; }
    public TaskBoardEventBus taskBoardEvents() { return taskBoardEvents; }
    /** 根清单的宿主：当前任务与修订、落盘、证据回执、事件。子 Agent 的本地清单不挂宿主，碰不到这里。 */
    final TodoListHost todoHost = new TodoListHost() {
        @Override public String taskId() { return session.taskState == null ? null : session.taskState.id; }
        @Override public long revision() { return session.taskState == null ? 1L : session.taskState.revision(); }
        @Override public boolean inModelTurn() { return rootTurnActive; }
        @Override public void persist() throws java.io.IOException { sessionLifecycle.persistSessionOrThrow(); }
        @Override public java.util.Set<String> successfulReceiptIds() {
            // 本任务、本修订下实际成功的根回执（Evidence.id）：清单项的证据引用只能从这里出
            java.util.Set<String> ids = new java.util.HashSet<String>();
            TaskState state = session.taskState;
            synchronized (state) {
                if (state.id == null) return ids;
                long current = state.revision();
                for (TaskState.Evidence e : state.evidence)
                    if (e != null && e.success && e.id != null && state.id.equals(e.taskId)
                            && (e.revision == null || e.revision == current) && (e.scope == null || "root".equals(e.scope))) ids.add(e.id);
            }
            return ids;
        }
        @Override public void publish(TaskBoardEvent event) { taskBoardEvents.publish(event); }
    };

    // ==================== WP13：子 Agent 返回后、主 Agent 空闲时的续接 ====================
    /** 根回合是否在跑（任一线程可读）。空闲时入账的子 Agent 通知没人取，才需要请提交方续接。 */
    volatile boolean rootTurnActive;
    /** 开关（agent.resumeOnChildReturn，默认关：基线门禁未过，只做 opt-in）；由 RuntimeFeatureSettings 写入，两个运行面同一份 */
    volatile boolean resumeOnChildReturn;
    /** 开关当前的值（测试 / 诊断视图） */
    public boolean resumesOnChildReturn() { return resumeOnChildReturn; }

    // ==================== 内网浏览器方案 BR12：把网页上的多步操作派给 browser 子 Agent ====================
    /** 开关（browser.subagent.auto，默认开——只在浏览器插件启用时才起作用，见 {@link #dispatchesBrowserSubagents()}）；由 RuntimeFeatureSettings 写入，两个运行面同一份 */
    volatile boolean browserSubagentAuto = true;
    /** 开关当前的值（测试 / 诊断视图） */
    public boolean browserSubagentAuto() { return browserSubagentAuto; }
    /**
     * 主 Agent 这一会儿要不要带「派 browser 子 Agent」的规则：开关开着，且这个会话的工具表里同时拿得到浏览器工具和 task 工具
     * （插件停用后规则自动消失，不用重建会话）。只对主 Agent 的系统提示词生效，browser 子 Agent 自己的提示词里没有这一段。
     */
    public boolean dispatchesBrowserSubagents() {
        return browserSubagentAuto && registry.get("BrowserAction") != null && registry.get("Task") != null;
    }
    public boolean dispatchesComputerSubagents() {
        return registry.get("Screen") != null && registry.get("ComputerControl") != null && registry.get("Task") != null;
    }

    /** 空闲续接的提交方：界面的 SessionDispatcher、SDK 的串行轮次队列。没绑 = 这个运行面不支持（单次 -p）。 */
    volatile ParentResumeRequester parentResumeRequester;
    private final Object parentResumeFence = new Object();
    /** 已经为哪个执行代际接下过续接：同一代际只接一次（用户一有动作代际就变，新的请求才进得来） */
    private long parentResumeRequestedGeneration = -1;
    /** 通知续接用的续接说明：只进下一次请求，不写入会话（不伪造用户消息） */
    private volatile String notificationContinuationHint;

    /** 空闲续接的提交方（GUI / SDK 适配器实现；核心异步逻辑不在这里） */
    public interface ParentResumeRequester {
        /** 子 Agent 的结果已经入账、而主 Agent 此刻空闲：请在本会话的串行队列上调用
         *  {@link AgentLoop#runNotificationContinuationTurn(long)}。同一个执行代际只会被接下一次；
         *  提交方自己再核一遍「正在跑 / 正在关闭 / 队列里有更新的用户指令」，这些情况下不接。
         *  @return 这一下接没接下：true = 会在本会话的串行队列上续接；false = 没接（这一会儿还在收尾、正在关闭、
         *          队列里有更新的用户指令……）。没接下时核心不把这一代记成「已请求」，之后还会再来问
         *          （{@link AgentLoop#retryParentResumeAfterIdle()}）。 */
        boolean requestParentResume(String sessionId, long executionGeneration);

        /** 主 Agent 空闲时有刚入账的子 Agent 通知（agent.childNotice.mode=immediate）：请在本会话的串行队列上调用
         *  {@link AgentLoop#drainControlNoticesWhenIdle()}，只把通知排空进对话，不开模型轮。完成回调线程从不自己排空，
         *  那是会话线程的安全点。有回合在跑时也可以接：任务排在它后面，通知多半已被那个回合的安全点取走，这一趟是空转。
         *  @return 接下了就在那个循环还用着的时候调用一次（登记在核心的请求标记靠这次调用复位；会话已删除、
         *          循环已被替换的可以不调）；false = 没接（提交方关了、会话换了），通知留到下一个轮次安全点。 */
        default boolean requestNoticeDrain(String sessionId) { return false; }
    }

    public void setParentResumeRequester(ParentResumeRequester requester) { this.parentResumeRequester = requester; }

    /** 提交方把这一轮收尾、真正转成空闲之后调一次（2026-12-17 审计 P1-2）：核心在回合的 finally 里补问的那一次发生在收尾之前，
     *  界面的 running / SDK 的 Future 那时还没放下，提交方只能先不接；这里再问一遍，和后台线程那一头合起来不漏。 */
    public void retryParentResumeAfterIdle() { requestParentResume(); }

    /** 现在能不能开一轮通知续接：提交方据此决定要不要先把界面切到「运行中」。只读；真正的准入在
     *  {@link #runNotificationContinuationTurn(long)} 里再核一遍。 */
    public boolean notificationContinuationAvailable() {
        if (!resumeOnChildReturn || rootTurnActive || backgroundClosed || interrupted) return false;
        if (!session.taskState.notificationContinuationAllowed()) return false;
        return hasUndeliveredChildNotices();
    }

    /** 已入账、还没进对话的子 Agent 通知数（当前任务 / 修订）。只看台账：内存通道里是旧修订的兼容回执和技能激活，
     *  不算「这个任务有结果没处理」。给不支持空闲续接的运行面在结束时如实报告用。 */
    public int undeliveredChildNotices() {
        ParentNotificationStore store = childNotifications;
        return store == null ? 0 : store.pending(session.taskState.id, session.taskState.revision()).size();
    }

    /** 根模型回合是否正在进行（只读，供界面判断「父 Agent 正在跑、即将在检查点消费子结果」） */
    public boolean isInRootTurn() { return rootTurnActive; }

    /** 一条未排空进父对话的子 Agent 结果通知的只读摘要视图（供界面待回看提示用） */
    public static final class ChildNoticeView {
        public final String noticeId, childId, status, text;
        public ChildNoticeView(String noticeId, String childId, String status, String text) {
            this.noticeId = noticeId; this.childId = childId; this.status = status; this.text = text;
        }
    }

    /** 当前任务/修订下已入账、仍为 admitted（未 promoted 进对话）的通知只读快照；不触发排空或续接 */
    public List<ChildNoticeView> unreviewedChildNoticeSnapshot() {
        List<ChildNoticeView> out = new ArrayList<ChildNoticeView>();
        ParentNotificationStore store = childNotifications;
        if (store == null || session == null || session.taskState == null) return out;
        for (ParentNotificationStore.Notice n : store.pending(session.taskState.id, session.taskState.revision()))
            if (n != null) out.add(new ChildNoticeView(n.id, n.childId, n.status, n.text));
        return out;
    }

    /** 当前任务还在排队或执行的后台子 Agent 数 */
    public int runningBackgroundChildren() {
        String task = session.taskState.id;
        synchronized (backgroundLock) {
            int running = 0;
            for (BackgroundChild job : backgroundChildren.values()) if (task != null && task.equals(job.taskId)) running++;
            return running;
        }
    }

    private boolean hasUndeliveredChildNotices() { return undeliveredChildNotices() > 0; }

    /** 子 Agent 结果入账后（后台线程）、根回合结束后（会话线程）各调用一次，两头合起来不漏：
     *  主 Agent 空闲、任务没做完、有没处理的通知 → 请提交方在本会话的串行队列上续接。
     *  提交方接下了才把这一代记成「已请求」（2026-12-17 审计 P1-2）：以前是先记后问——回合 finally 里的这一次发出时界面还在收尾
     *  （running / Future 没放下），提交方只能不接，而这一代已经被记成请求过，同一个执行代际就再也不问了，通知要等用户再发消息才续接。
     *  提交方在收尾转空闲时会调 {@link #retryParentResumeAfterIdle()} 再问一遍。问提交方的过程放在这把锁里：
     *  同时到的两头（后台线程、会话线程）排着队各问一次，后到的不会被前一次「没接下」的请求挡掉。 */
    void requestParentResume() {
        if (!resumeOnChildReturn || parentResumeRequester == null || rootTurnActive) return;
        long generation = executionGeneration.get();
        ParentResumeRequester requester = parentResumeRequester;
        synchronized (parentResumeFence) {
            if (parentResumeRequestedGeneration == generation || !notificationContinuationAvailable()) return;
            DiagnosticLog.info("parent-resume", "event=requested generation=" + generation
                    + " task=" + shortId(session.taskState.id) + " revision=" + session.taskState.revision());
            boolean accepted;
            try { accepted = requester.requestParentResume(session.id, generation); }
            catch (RuntimeException failed) {
                DiagnosticLog.warn("parent-resume", "event=request-failed problem=" + failed.getMessage());
                return;
            }
            if (!accepted) {
                DiagnosticLog.info("parent-resume", "event=not_accepted generation=" + generation);
                return;
            }
            parentResumeRequestedGeneration = generation;
        }
    }

    /** 提交方在本会话的串行队列上调用：为已经入账的子 Agent 通知开一轮续接。不伪造用户消息、不重放用户指令，
     *  和工具轮次边界的自动续接一样有界。返回 false = 这一轮没开（原因进诊断日志），提交方据此把界面恢复成空闲。 */
    public boolean runNotificationContinuationTurn(long expectedGeneration) {
        String skipped = parentResumeSkipReason(expectedGeneration);
        if (skipped != null) {
            DiagnosticLog.info("parent-resume", "event=skipped reason=" + skipped + " generation=" + executionGeneration.get());
            return false;
        }
        notificationContinuationHint = "[系统续接] 后台子 Agent 已返回，结果见对话里的「后台子Agent返回」通知。"
                + "先核对通知和子 Agent 记录，用 AgentControl review(childId,note) 复核后再继续当前目标；"
                + "不要重跑已经返回的子任务，不要重跑已经成功或结果不明的写入，只有实际验收通过才能结束。";
        if (!turnDriver.runNotificationContinuation()) {
            // fence 核过之后、真开轮之前被打断或任务状态变了：这一轮没开，续接说明不能留给别的续接用
            notificationContinuationHint = null;
            DiagnosticLog.info("parent-resume", "event=skipped reason=interrupted_or_not_admitted generation=" + expectedGeneration);
            return false;
        }
        DiagnosticLog.info("parent-resume", "event=turn generation=" + expectedGeneration
                + " task=" + shortId(session.taskState.id) + " revision=" + session.taskState.revision()
                + " used=" + session.taskState.notificationContinuations);
        return true;
    }

    /** 开轮前把每道 fence 再核一遍：任何一条不满足都不开（返回原因）。 */
    private String parentResumeSkipReason(long expectedGeneration) {
        if (expectedGeneration != executionGeneration.get()) return "execution_changed";
        if (rootTurnActive) return "root_turn_active";
        if (backgroundClosed) return "closing";
        if (interrupted || Thread.currentThread().isInterrupted()) return "interrupted";
        if (!resumeOnChildReturn) return "switch_off";
        if (!hasUndeliveredChildNotices()) return "no_pending_notice";
        if (!session.taskState.notificationContinuationAllowed())
            return "task_not_resumable status=" + session.taskState.status + " pauseCode=" + session.taskState.pauseCode
                    + " used=" + session.taskState.notificationContinuations;
        return null;
    }

    /** 自动续接的说明：通知续接用它自己的，工具轮次边界的续接沿用原文 */
    private String takeContinuationHint() {
        String hint = notificationContinuationHint;
        notificationContinuationHint = null;
        return hint != null ? hint
                : "[系统续接] 当前任务因工具轮次边界暂停，目标、最新补充和已有工具证据均在控制面。先核对上轮工具结果，继续尚未完成的步骤；不要重跑已经成功或结果不明的写入，只有实际验收通过才能结束。";
    }

    static String shortId(String value) { return value == null ? "-" : value.length() <= 8 ? value : value.substring(0, 8); }

    // ==================== WP13：子 Agent 无进展提醒 ====================
    /** 全进程共用的一个守护线程：只给开了提醒的会话用，30 秒一拍（开关默认关，不开就没有这个线程） */
    private static volatile java.util.concurrent.ScheduledExecutorService noProgressScheduler;
    /** 提醒逻辑（agent.noProgressReminder=ui|model 时非 null）；关着为 null，检查点直接返回 */
    private volatile NoProgressReminder noProgressReminder;
    /** model 档：提醒另走控制消息进下一轮对话（没有做过真实模型 token / 时延实测，默认不开） */
    private volatile boolean noProgressReminderToModel;
    /** model 档里已经排队、还没进对话的提醒：子 Agent 有了新进展或已结束时撤回 */
    private final java.util.concurrent.ConcurrentMap<String, QueuedReminder> queuedNoProgressReminders =
            new java.util.concurrent.ConcurrentHashMap<String, QueuedReminder>();
    private volatile java.util.concurrent.ScheduledFuture<?> noProgressTask;

    private static final class QueuedReminder {
        final Message message; final String execution; final long progressAt;
        QueuedReminder(Message message, String execution, long progressAt) { this.message = message; this.execution = execution; this.progressAt = progressAt; }
    }

    private static synchronized java.util.concurrent.ScheduledExecutorService noProgressScheduler() {
        if (noProgressScheduler == null) noProgressScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "minion-child-no-progress");
            thread.setDaemon(true);
            return thread;
        });
        return noProgressScheduler;
    }

    /** 配置（RuntimeFeatureSettings 写入；GUI 与无界面同一份）：off 关；ui 只在界面提醒；model 另把提醒送进下一轮对话。
     *  非法取值一律按 off。 */
    public void configureNoProgressReminder(String mode, long firstMinutes, long maxMinutes) {
        cancelNoProgressCheck();
        noProgressReminder = null; noProgressReminderToModel = false; queuedNoProgressReminders.clear();
        if (!"ui".equals(mode) && !"model".equals(mode)) return;
        long first = Math.max(1L, firstMinutes) * 60_000L;
        noProgressReminder = new NoProgressReminder(first, Math.max(first, Math.max(1L, maxMinutes) * 60_000L));
        noProgressReminderToModel = "model".equals(mode);
        noProgressTask = noProgressScheduler().scheduleWithFixedDelay(this::checkNoProgress, 30, 30, TimeUnit.SECONDS);
    }

    /** 会话关闭时停掉本会话的提醒节拍（线程是共用的，不停） */
    void cancelNoProgressCheck() {
        java.util.concurrent.ScheduledFuture<?> task = noProgressTask;
        noProgressTask = null;
        if (task != null) task.cancel(false);
    }

    /** 测试 / 诊断视图：本会话的提醒节拍是否挂着（开关关着、会话关闭后为 false） */
    boolean noProgressCheckScheduled() {
        java.util.concurrent.ScheduledFuture<?> task = noProgressTask;
        return task != null && !task.isCancelled();
    }

    /** 测试 / 诊断视图：当前生效的提醒逻辑及其阈值（开关关着为 null） */
    NoProgressReminder activeNoProgressReminder() { return noProgressReminder; }

    /** 测试 / 诊断视图：提醒是否另走控制消息进对话（model 档） */
    boolean noProgressReminderToModel() { return noProgressReminderToModel; }

    /** 会话关闭：停掉本会话的节拍并放下提醒逻辑（线程是共用的，不停）；排着还没进对话的提醒一并撤回。
     *  节拍刚被取消、还在跑的那一次看到提醒逻辑已经放下，也不会再发。 */
    void stopNoProgressReminder() {
        cancelNoProgressCheck();
        noProgressReminder = null;
        noProgressReminderToModel = false;
        for (QueuedReminder queued : queuedNoProgressReminders.values()) pendingControlNotices.remove(queued.message);
        queuedNoProgressReminders.clear();
    }

    /** 节拍入口：拿当前时间评估一遍全部子 Agent。周期任务抛出异常后就不会再执行，所以这里不能让异常出去——
     *  一次评估出错记日志，下一拍照常（不然提醒会悄悄没了）。 */
    void checkNoProgress() {
        try { checkNoProgress(System.currentTimeMillis()); }
        catch (RuntimeException failed) {
            DiagnosticLog.warn("child-no-progress", "tick-failed problem=" + failed.getMessage());
        }
    }

    /** 评估一遍（时间由调用方给，测试用手动时钟）：到了点的子 Agent 各提醒一次。开关关着时什么都不做。 */
    void checkNoProgress(long nowMillis) {
        NoProgressReminder reminder = noProgressReminder;
        if (reminder == null) return;
        List<TaskState.Child> children;
        String task; long revision;
        synchronized (session.taskState) {
            children = new ArrayList<TaskState.Child>(session.taskState.children);
            task = session.taskState.id; revision = session.taskState.revision();
        }
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (TaskState.Child child : children) {
            if (child == null || child.id == null) continue;
            seen.add(child.id);
            boolean current = task != null && task.equals(child.taskId)
                    && (child.revision == null || child.revision == revision);
            // 在执行 = 状态是 running 且它的 SubAgentLoop 已经登记。派发后还在排队等槽位 / 等依赖 / 等写租约的没有在执行，
            // 不然排队 15 分钟就会被当成卡住（所有子 Agent 的执行都从 ChildOrchestrationFacade.executeChild 的登记处开始）
            SubAgentLoop active = activeChildren.get(child.id);
            boolean running = active != null && "running".equals(child.status);
            String waiting = active == null ? null : active.waitingReason();
            String execution = executionKey(child);
            retractSettledNoProgressReminder(child, execution, current, running, waiting);
            NoProgressReminder.Reminder due = reminder.evaluate(new NoProgressReminder.Observation(child.id,
                    execution, running, current, waiting, child.lastProgressAt), nowMillis);
            if (due != null) emitNoProgress(due, child, execution);
        }
        reminder.retainOnly(seen);
        // 记录已经不在任务状态里的子 Agent（恢复、整理之后）：它排着的提醒一并作废，不带进后面的对话
        for (String id : new ArrayList<String>(queuedNoProgressReminders.keySet())) {
            if (seen.contains(id)) continue;
            QueuedReminder left = queuedNoProgressReminders.remove(id);
            if (left != null) pendingControlNotices.remove(left.message);
        }
    }

    /** 同一个子 Agent 的再一次执行（续跑 / 重试 / 新 attempt）从头计时 */
    private static String executionKey(TaskState.Child child) {
        return child.coordinatedStep != null ? "step:" + child.coordinatedStep + ":" + child.coordinatedAttempt
                : "run:" + child.continuations;
    }

    /** model 档：提醒排了队、还没进对话，这期间子 Agent 有了新进展、开始等待、已经结束，或者已经是另一次执行 → 这条提醒作废
     *  （提醒后已有新进展时不发；旧执行的提醒不混进新执行） */
    private void retractSettledNoProgressReminder(TaskState.Child child, String execution, boolean current,
                                                   boolean running, String waiting) {
        QueuedReminder queued = queuedNoProgressReminders.remove(child.id);
        if (queued == null) return;
        if (running && current && waiting == null && child.lastProgressAt == queued.progressAt
                && execution.equals(queued.execution))
            queuedNoProgressReminders.put(child.id, queued);
        else pendingControlNotices.remove(queued.message);
    }

    /** 无进展不是失败：只提醒，不改子 Agent 的状态，也不自动停止。界面提醒不进对话；model 档另排一条控制消息。 */
    private void emitNoProgress(NoProgressReminder.Reminder due, TaskState.Child child, String execution) {
        String label = child.assignment == null ? "" : firstLine(child.assignment);
        if (label.length() > 60) label = label.substring(0, 60) + "…";
        String text = "子 Agent " + shortId(due.childId) + " 已经 " + AgentRunBudget.humanMillis(due.idleMillis) + " 没有新进展（第 "
                + due.ordinal + " 次提醒；不是失败，不会自动停止）。" + (label.isEmpty() ? "" : "分工：" + label + " ")
                + "可用 AgentControl child_status 查看进度；长时间没有起色可以 child_cancel 后缩小分工重派，或由你接手。"
                + "此后 " + AgentRunBudget.humanMillis(due.nextDelayMillis) + " 内仍无新进展会再提醒。";
        DiagnosticLog.info("child-no-progress", "child=" + shortId(due.childId) + " ordinal=" + due.ordinal
                + " idleMs=" + due.idleMillis + " nextMs=" + due.nextDelayMillis + " mode=" + (noProgressReminderToModel ? "model" : "ui"));
        ui.onWarning(text);
        if (!noProgressReminderToModel) return;
        Message message = Message.taskControl("[子 Agent 无进展提醒] " + text);
        queuedNoProgressReminders.put(due.childId, new QueuedReminder(message, execution, child.lastProgressAt));
        queueControlNotice(message);
    }

    public void queueControlNotice(Message notice) { toolExecutor.queueControlNotice(notice); }

    /** 测试 / 诊断视图：等待在轮边界注入的控制消息条数 */
    public int pendingControlNoticeCount() { return pendingControlNotices.size(); }

    void reloadChildNotifications(){
        try{
            childNotifications=new ParentNotificationStore(java.nio.file.Paths.get(workspace.workDir()),session.id);
            // 上次 promoted 没写上盘就退出了：对话里已经有带着通知 ID 的控制消息，补记后不再注入第二遍。这里不开模型轮。
            childNotifications.reconcile(session.messages);
        }catch(Exception failed){childNotifications=null;ui.onWarning("子Agent通知台账不可用，本次使用内存通知: "+failed.getMessage());}
    }

    boolean publishChildCompletion(BackgroundChild job,String result){
        return publishChildCompletion(job,result,null,null,null);
    }
    /** @param artifactLine 成果出处的只读摘要（ChildResultPresenter）；开关关闭或无清单时为 null */
    boolean publishChildCompletion(BackgroundChild job,String result,List<String> evidencePaths,ChildArtifactManifest manifest,String artifactLine){
        if(!job.completionNotified.compareAndSet(false,true))return true;
        TaskState.Child child=session.taskState.child(job.childId);
        String text="[后台子Agent返回] childId="+job.childId+" mode="+job.mode+" 状态="
                +(child==null||child.status==null?"":child.status)+"\n"+clipNotice(result)
                +(artifactLine==null?"":"\n[成果出处] "+artifactLine+"\n")
                +(child!=null&&"partial_needs_review".equals(child.status)?"\n[部分返回] 成果不完整：核对不完整范围后 child_review 接受（note 写明已接受不完整范围），或 child_reject 按失败处理。\n":"")
                +"\n请实际核对后用 AgentControl review(childId,note) 复核；子Agent自报不是核验事实。";
        try{
            if(childNotifications!=null){
                ParentNotificationStore.Notice notice=childNotifications.publish(job.taskId,job.revision,job.executionId,job.childId,
                        child==null?null:child.status,text,child==null?null:child.transcript,session.taskState.id,session.taskState.revision(),
                        evidencePaths,manifest);
                if(notice!=null&&!ParentNotificationStore.DISCARDED.equals(notice.state)){
                    // 被取消的子任务不算新进展：用户停止 / 换模型 / 关会话时的收尾只入账，不据此续接
                    if(!job.cancelled.get()){
                        requestParentResume();
                        // immediate：主 Agent 空闲时立刻注入，但排空是会话线程的安全点——这里只请提交方排一个空闲排空，
                        // 不在本线程（完成回调）碰 session.messages。正在跑的回合、已接下续接的那一代也请：任务排在它们后面
                        if("immediate".equalsIgnoreCase(childNoticeMode()))requestNoticeDrain();
                    }
                    return true;
                }
            }
        }catch(Exception failed){ui.onWarning("子Agent通知持久化失败，已保留内存通知: "+failed.getMessage());}
        return false;
    }

    void drainControlNotices() { toolExecutor.drainControlNotices(); }

    /** 空闲排空一趟最多排几批（immediate 每批 1 条）：到了上限还有待处理的就再请一次，不让会话线程一直占着 */
    static final int IDLE_DRAIN_ROUNDS = 32;

    /** immediate 模式下子 Agent 完成入账后（后台回调线程）：请提交方在本会话的串行队列上排一个空闲排空。同一时刻只排一个请求。 */
    void requestNoticeDrain() {
        ParentResumeRequester requester = parentResumeRequester;
        if (requester == null || backgroundClosed) return;
        if (!noticeDrainRequested.compareAndSet(false, true)) return;
        boolean accepted = false;
        try { accepted = requester.requestNoticeDrain(session.id); }
        catch (RuntimeException failed) {
            DiagnosticLog.warn("child-notice", "event=drain-request-failed problem=" + failed.getMessage());
        }
        if (!accepted) noticeDrainRequested.set(false);   // 没接下：通知留到下一个轮次安全点，之后的请求照常能发出
    }

    /** 提交方在本会话的串行队列上调用（{@link ParentResumeRequester#requestNoticeDrain} 接下之后）：主 Agent 空闲时把已入账的
     *  通知排空进对话，不开模型轮。一批批排到没有待处理的为止；每排完一批先复位请求标记再排下一批，期间又有入账的不等下一个
     *  轮次安全点，也不会丢唤醒（入账后请求标记置不上位的，说明已有一个排空在跑或排着，由它收尾）。 */
    public void drainControlNoticesWhenIdle() {
        noticeDrainRequested.set(false);
        if (backgroundClosed || tailHalfTurnUnpaired()) return;
        int before = session.messages.size();
        for (int round = 0; round < IDLE_DRAIN_ROUNDS; round++) {
            drainControlNotices();
            if (!hasPendingNotices()) return;
            if (session.messages.size() == before) return;   // 这一趟没排进去（写盘失败之类）：剩下的留给下一个轮次安全点，不在这里空转
            noticeDrainRequested.set(false);
            before = session.messages.size();
        }
        requestNoticeDrain();   // 到了上限还有：再请一次
    }

    private boolean hasPendingNotices() {
        return hasUndeliveredChildNotices() || !pendingControlNotices.isEmpty();
    }

    /** 会话末尾是不是半轮：最后一条 assistant 带着还没有结果的 tool_calls。这时往后面插 user 消息会破坏配对契约（400）。 */
    boolean tailHalfTurnUnpaired() {
        List<Message> messages = session.messages;
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m == null || m.role == Message.Role.TOOL) continue;
            if (m.role != Message.Role.ASSISTANT || m.toolCalls == null || m.toolCalls.isEmpty()) return false;
            java.util.Set<String> answered = new java.util.HashSet<String>();
            for (int j = i + 1; j < messages.size(); j++) {
                Message result = messages.get(j);
                if (result != null && result.role == Message.Role.TOOL && result.toolCallId != null) answered.add(result.toolCallId);
            }
            for (ToolCall call : m.toolCalls) if (call.id == null || !answered.contains(call.id)) return true;
            return false;
        }
        return false;
    }

    String launchChild(JsonObject args) { return childOrchestrationFacade.launchChild(args); }

    String launchChild(JsonObject args, boolean allowExplicitModel) { return childOrchestrationFacade.launchChild(args, allowExplicitModel); }
    static String text(JsonObject o,String key,String fallback) { return ChildOrchestrationFacade.text(o, key, fallback); }

    static JsonObject mergeToolWhitelist(JsonObject args, AgentDefinitions.Definition def) { return ChildOrchestrationFacade.mergeToolWhitelist(args, def); }

    static JsonObject withModelTier(JsonObject args, String tier) { return ChildOrchestrationFacade.withModelTier(args, tier); }

    public String forkSystemPrompt(String agent) { return promptAssembler.forkSystemPrompt(agent); }

    public boolean hasAgentDefinition(String name) { return childOrchestrationFacade.hasAgentDefinition(name); }
    /** 内置的 browser 子代理此刻拿不拿得到（浏览器插件启用着）；/agents 清单用（内网浏览器方案 BR12） */
    public boolean browserSubagentAvailable() { return childOrchestrationFacade.browserSubagentAvailable(); }

    /** §8.2 协调器分工段（自撰文案；调度器强制并发安全，不只靠提示词）。最后一句按实际注册的工具面选，见 {@link #coordinatorFollowup()} */
    private static final String COORDINATOR_PROMPT = "\n\n[协调器模式] 你负责研究、综合与写规格；实现与验证交给子代理并行完成。"
            + "只读任务可任意并行；写任务按文件集由调度器强制串行（不要试图绕过）。"
            + "worker 看不到主对话：派发 prompt 必须自包含（目标、路径、验收口径）。"
            + "worker 失败时";
    /** 有团队邮箱工具时（team.enabled=true）：成员是常驻线程，带错误上下文发一条消息就是续用同一个 worker */
    static final String COORDINATOR_TEAM_FOLLOWUP = "用 SendMessage 带错误上下文续用同一 worker；方向性错误先 TaskStop 再重定向。";
    /**
     * 没有团队邮箱工具时（出厂、无界面）：worker 是 Task 派出去的子 Agent，走 AgentControl 的子任务动作（能力补齐 WP8）。
     * 参数照 AgentControlTool 的实际要求写：child_retry 认协调队列的 stepId + 当前 attempt（child_status 里有），不认 childId；
     * 已返回的普通子 Agent 续跑是 child_continue；取消两种标识都行（普通子 Agent 给 childId，协调队列里的给 stepId + attempt）
     */
    static final String COORDINATOR_CHILD_FOLLOWUP = "走 AgentControl：协调队列里的子任务（stepId）失败后，先核对副作用再 child_retry(stepId, attempt, sideEffectsChecked=true, note 写明错误上下文)；"
            + "已返回的普通子 Agent 用 child_continue(childId, note) 续跑。方向性错误先 child_cancel(childId 或 stepId+attempt, note) 取消，再重新派发。";

    /**
     * 协调器分工段的最后一句：这个会话的工具面里真有 SendMessage 才让模型去找它。
     * 以前不分场合一律写「用 SendMessage 续用同一 worker」——团队开关关着（出厂）或无界面上根本没有这个工具，模型照着做只会得到「工具不存在」
     */
    String coordinatorFollowup() {
        return registry != null && registry.get("SendMessage") != null ? COORDINATOR_TEAM_FOLLOWUP : COORDINATOR_CHILD_FOLLOWUP;
    }
    AgentRuntime childRuntime(String model,String id) { return childOrchestrationFacade.childRuntime(model, id); }
    AgentRuntime childRuntime(String model,String id,String root) { return childOrchestrationFacade.childRuntime(model, id, root); }
    SubAgentLoop.SkillLoader childSkillLoader() { return childOrchestrationFacade.childSkillLoader(); }

    public String resumeSubAgent(String id,boolean retry) { return childOrchestrationFacade.resumeSubAgent(id, retry); }
    public boolean stopSubAgent(String id) { return childOrchestrationFacade.stopSubAgent(id); }
    String planFileHint() { return promptAssembler.planFileHint(); }
    public boolean steerSubAgent(String id, String text, boolean fromUser) { return childOrchestrationFacade.steerSubAgent(id, text, fromUser); }
    public String askSideQuestion(String question,String model,String background) throws Exception { return sessionLifecycle.askSideQuestion(question, model, background); }

    public void setLlm(LlmClient llm) { sessionLifecycle.setLlm(llm); }

    /** 替换上下文管理器（模型参数热更新时用于换新实例；现有实例变更参数用 contextManager().update） */
    public void setContextManager(ContextManager cm) { advanceExecutionGeneration(); this.contextManager = cm; }

    public Session session() { return session; }
    public List<Message> messages() { return session.messages; }
    public UsageTracker usage() { return session.usage; }
    public List<Skill> allSkills() { return promptAssembler.allSkills(); }
    public void setAllSkills(List<Skill> skills) { this.allSkills = skills; }
    /** §7.1 SkillTool fork 用（受限子代理共享会话 LLM 与确认门） */
    public com.minion.core.llm.LlmClient llmClient() { return llm; }

    /** 组合 A P0-2：把会话级的推理力度覆盖应用到当前模型客户端（每轮安全点、换客户端时调用）。
     *  只写客户端的一个 volatile 字段：不打断在途的流、不取消在途的工具，下一轮请求才带上新档位。 */
    void applyReasoningEffortOverride() {
        LlmClient client = llm;
        if (client == null) return;
        client.setReasoningEffortOverride(session == null ? null : session.reasoningEffortOverride);
    }

    public ToolResult executeSdkTool(String name, JsonObject arguments) { return toolExecutor.executeSdkTool(name, arguments); }

    public ConfirmGate confirmGate() { return confirmGate; }

    public void offerSkillLoad(Skill skill) { promptAssembler.offerSkillLoad(skill); }

    public ToolResult loadSkillByUser(String name, String argsText) { return promptAssembler.loadSkillByUser(name, argsText); }

    public boolean skillInvocationMayBlock(String name) { return promptAssembler.skillInvocationMayBlock(name); }

    public synchronized void offerSkillLoad(Skill skill, String args) { promptAssembler.offerSkillLoad(skill, args); }

    /** 待加载技能与调用参数（JDK8 无 record，私有小类承载） */
    static class SkillLoad {
        final Skill skill;
        final String args;
        SkillLoad(Skill skill, String args) { this.skill = skill; this.args = args; }
    }

    void drainPendingSkillLoads() { promptAssembler.drainPendingSkillLoads(); }

    /** 启用会话自动落盘（Task 18） */
    public void setSessionStore(SessionStore store) { this.store = store; }
    volatile boolean messageCheckpointTracking;
    com.minion.core.checkpoint.MessageRewindService messageRewind;
    String messageRewindSessionId;
    public void setMessageCheckpointTracking(boolean enabled) { sessionLifecycle.setMessageCheckpointTracking(enabled); }
    public void setGlobalMemoryRoot(java.nio.file.Path root) { this.globalMemoryRoot = root; }

    void appendLive(Message message) { sessionLifecycle.appendLive(message); }

    private List<Message> compressSnapshot(List<Message> history,boolean recovery) { return compaction.compressSnapshot(history,recovery); }
    boolean adoptCompaction(List<Message> before, List<Message> compacted) { return turnRecoveryHandler.adoptCompaction(before, compacted); }

    Message recallForRequest() { return promptAssembler.recallForRequest(); }

    static boolean explicitHistoryRecall(String text) { return PromptAssembler.explicitHistoryRecall(text); }

    static boolean generalDecisionRecall(String text) { return PromptAssembler.generalDecisionRecall(text); }

    void configureTaskContext() { turnDriver.configureTaskContext(); }

    static String clipMemorySource(String source) { return PromptAssembler.clipMemorySource(source); }

    public void persistSession() { sessionLifecycle.persistSession(); }

    public void persistSessionOrThrow() throws java.io.IOException { sessionLifecycle.persistSessionOrThrow(); }

    public void persistQueue() { sessionLifecycle.persistQueue(); }

    public String buildSystemPrompt() { return promptAssembler.buildSystemPrompt(); }

    public void setSubAgentRunner(java.util.function.Function<JsonObject, String> runner) { childOrchestrationFacade.setSubAgentRunner(runner); }

    public boolean answerAskUser(String answer) { return sessionLifecycle.answerAskUser(answer); }

    public boolean answerAskUser(String answer, List<ImagePart> images) { return sessionLifecycle.answerAskUser(answer, images); }

    public String pendingAskUserId() { return askUserTool.pendingQuestionId(); }

    public void configureQaLedger(boolean dedupe) { sessionLifecycle.configureQaLedger(dedupe); }

    /** 路线图 T16：意图守卫三档（OFF 默认 / HINT / GATE）；检查用会话自己的模型客户端，输出上限与超时见 IntentGuard / 配置。 */
    public void configureIntentGuard(String mode, long timeoutMillis) { intentGate.configure(mode, timeoutMillis); }
    public void disableInteractiveQuestions(String reason) { askUserTool.setUnavailableReason(reason); }
    /** GATE 是否正等着用户澄清（测试与界面用） */
    public boolean intentGateArmed() { return intentGate.armed(); }

    public boolean answerAskUser(String answer, List<ImagePart> images, String expectedQuestionId) { return sessionLifecycle.answerAskUser(answer, images, expectedQuestionId); }

    public ToolResult reviewChanges(JsonObject request) { return childOrchestrationFacade.reviewChanges(request); }

    public void interrupt() { sessionLifecycle.interrupt(); }

    public void offerSupplement(String text) { sessionLifecycle.offerSupplement(text); }

    public void offerSupplement(String text, List<ImagePart> images) { sessionLifecycle.offerSupplement(text, images); }

    public String offerSteering(String text,List<ImagePart> images) { return sessionLifecycle.offerSteering(text, images); }

    void drainSupplements() { sessionLifecycle.drainSupplements(); }

    /** 运行中引导立即送达：发布打断信号，并让正在飞的那一步让路。调用前引导已经在挂起队列里（先入队、后发信号：会话线程
     *  看到信号时一定读得到它）。这里不做用户停止那一套——不置 interrupted、不取消子任务、不动桌面急停；正在等用户点头
     *  （高危确认卡）或等用户回答（AskUserQuestion）的工具批次也不打断：那是用户马上要做的决定，引导排在它的结果之后读 */
    void cutForSteer() {
        steerSignal.incrementAndGet();
        if (!rootTurnActive) return;   // 没有回合在跑：引导留着，下一次开轮时读
        DiagnosticLog.info("agent-steer", "task=" + session.taskState.id + " action=immediate_delivery stream=" + streamInFlight);
        if (!isAwaitingUserDecision()) {
            cancelInFlightTools();
            sessionLifecycle.hardCancelForegroundWorkForSteer();
        }
        if (streamInFlight) llm.cancelStreamOf(rootStreamThread);
    }

    /** 正在等用户点头（高危确认卡）或等用户回答（AskUserQuestion）：工具批次不打断 */
    private boolean isAwaitingUserDecision() {
        return askUserTool.pendingQuestionId() != null
                || com.minion.core.tools.confirm.ConfirmWaitRegistry.pendingFor(session.id) > 0;
    }

    /** 请求中断正在执行的工具批次：Future.cancel(true) 立即让 futures.get() 抛 CancellationException 使主循环让路；
     *  工作线程本身不响应中断时的前台进程/JDBC 强杀由 SessionLifecycle.hardCancelForegroundWorkForSteer 负责。 */
    private void cancelInFlightTools() {
        List<Future<ToolResult>> cancelThese, browserCalls = new ArrayList<Future<ToolResult>>();
        synchronized (inFlight) {
            cancelThese = new ArrayList<Future<ToolResult>>(inFlight);
            for (Future<ToolResult> f : cancelThese) if (inFlightBrowser.containsKey(f)) browserCalls.add(f);
        }
        // 浏览器调用先协作中止（置中止标记 + 停页面加载），给一段软退出窗口再硬中断（browser.steerGracefulAbort；
        // 关着就是原路径：立刻 f.cancel(true)）。只看本对话自己的工具注册表：别的对话、子 Agent 的浏览器调用不碰。等窗口的那段在守护线程上，这里不等
        com.minion.core.tools.browser.BrowserSteerAbort.cancelBrowserFutures(
                browserCalls, registry == null ? java.util.Collections.<com.minion.core.tools.Tool>emptyList() : registry.all());
        for (Future<ToolResult> f : cancelThese) if (!browserCalls.contains(f)) f.cancel(true);
    }

    /** 运行中引导让路时回给模型的工具回执。tool_call 与 tool 结果必须一一配对，否则下一次请求会被接口 400 */
    static final String STEER_NOT_RUN_RESULT = "[未执行] 模型请求这次调用的时候，用户发来了新的运行中引导，这次调用没有执行、没有任何副作用。"
            + "先读最新的用户引导，再决定这个操作还要不要做；它不是执行失败，不要当成失败去重试。";
    static final String STEER_INTERRUPTED_RESULT = "[结果未确认] 用户在工具执行期间发来了新的运行中引导，这一批调用被打断："
            + "还没开始的调用没有执行；已经开始的调用被请求中断，结果未知，可能已经部分执行。"
            + "先核对实际状态，再按最新的用户引导决定是否重做；不要直接重跑结果未知的写操作。";

    /** 这一批模型调用让路给运行中的引导：一个都不执行，逐个补「未执行」回执；然后就在这个安全检查点把引导读进历史 */
    private void skipToolBatchForSteer(List<ToolCall> calls) {
        for (ToolCall call : calls) { schemaRouter.remember(call.name); appendSteerResult(call, STEER_NOT_RUN_RESULT); }
        drainSupplements();
        drainPendingSkillLoads();
        drainControlNotices();
        pushContextStats();
        persistSession();
    }

    /** 被引导打断的那条回执：这一批里有浏览器调用、而且开着协作中止时，后面多一句面板核对提示（否则模型会自己去猜 resumeToken） */
    private String steerInterruptedResult(List<ToolCall> calls, int from) {
        boolean browser = false;
        for (int i = from; i < calls.size(); i++) if (com.minion.core.tools.browser.BrowserSteerAbort.browserTool(calls.get(i).name)) { browser = true; break; }
        return browser ? STEER_INTERRUPTED_RESULT + com.minion.core.tools.browser.BrowserSteerAbort.panelHint(
                registry == null ? java.util.Collections.<com.minion.core.tools.Tool>emptyList() : registry.all()) : STEER_INTERRUPTED_RESULT;
    }

    private void appendSteerResult(ToolCall call, String note) {
        appendLive(Message.toolResult(call.id, call.name, note, false));
        ui.onToolResult(call.id, call.name, ToolResult.errorWithoutSideEffects(note));
    }

    /** 被引导打断的那条流已经收到过增量：按一次响应结束收尾，界面把这一段定稿，下一段回复另起 */
    private void endCutStream(StringBuilder content, StringBuilder thinking, boolean responseEndAlreadySent) {
        appendPartialAssistant(content, thinking);
        if (!responseEndAlreadySent && (content.length() > 0 || thinking.length() > 0)) ui.onResponseEnd();
    }

    /** 这次模型请求是不是被运行中引导截断的：这一轮里来了引导，而且这条流没有正常收尾（repetition_guard 是重复循环保护的正常收尾，不算截断） */
    private boolean steerCutResponse(ModelResponse response) {
        if (!steerArrivedSinceRoundStart()) return false;
        String finish = response.finish;
        return finish == null || "error".equals(finish) || "incomplete".equals(finish);
    }

    public void shutdown() { sessionLifecycle.shutdown(); }

    /** 会话删除时停用时间轴记录器（2026-12-10 审计 P1 #37）：循环停下以后还会有晚到的回调，不停用的话刚删掉的文件会被写回来。
     *  没挂记录器（开关关着 / 打不开文件）时什么都不做。 */
    public void retireTrace() {
        if (ui instanceof AgentUiTee) {
            AgentUi second = ((AgentUiTee) ui).second();
            if (second instanceof TraceRecorder) ((TraceRecorder) second).retire();
        }
    }

    public void awaitToolsTerminated(long timeoutMs) { sessionLifecycle.awaitToolsTerminated(timeoutMs); }

    public void compactNow() { compaction.compactNow(); }

    void pushContextStats() { contextInspector.pushContextStats(); }

    /** REPL 统计用：上下文估算 */
    public ContextManager contextManager() { return contextManager; }

    /** REPL 渲染用 */
    public AgentUi ui() { return ui; }

    public void restoreSession(Session s) { sessionLifecycle.restoreSession(s); }

    public void startNewSession() { sessionLifecycle.startNewSession(); }

    /** 把分层压缩与外置存储的作用域绑到当前会话（会话号变了就重绑）：/new、装载别的会话之后旧会话的句柄在新会话读不到。 */
    void bindLayeredSessionScope() {
        if (contextManager != null)
            contextManager.configureLayeredSession(session.id, null, java.nio.file.Paths.get(workspace.workDir()));
    }

    /** 分层压缩用的生产强事实，每次压缩前现取（不写动作账本，也不靠消息里的关键词）：会话权限是否已收回
     *  （PLAN 只读、会话层拒绝规则——与 P0 的 authStillValid / grantRef 同源）、正在等用户的高危确认、
     *  任务状态里的否定要求。都是「当前状态」行，下一代压缩不继承。 */
    LayeredCompactor.LayeredFacts currentLayeredFacts() {
        LayeredCompactor.LayeredFacts facts = new LayeredCompactor.LayeredFacts();
        String mark = LayeredCompactor.CURRENT_STATE_MARK;
        if (confirmGate != null) {
            if (confirmGate.effectiveMode() == com.minion.core.security.permission.PermissionContext.Mode.PLAN)
                facts.revokedAuthorizations.add(mark + " 会话权限模式为 PLAN 只读：用户已收回写类与外部动作的授权；此前批准过的写动作一律不得重放，只做只读核对");
            for (com.minion.core.security.permission.PermissionRule rule : confirmGate.sessionDenyRules())
                facts.revokedAuthorizations.add(mark + " 会话层拒绝规则：工具 " + rule.toolName
                        + (rule.content == null || rule.content.isEmpty() ? "" : "（匹配：" + clipFact(rule.content) + "）")
                        + " 的授权已被收回，不得调用");
            int waiting = com.minion.core.tools.confirm.ConfirmWaitRegistry.pendingFor(session.id);
            if (waiting > 0)
                facts.pendingApprovals.add(mark + " 当前有 " + waiting + " 项高危确认正在等待用户处理；不得替用户批准，也不得绕过确认先做");
        }
        TaskState taskState = session.taskState;
        if (taskState != null) {
            facts.negativeConstraints.addAll(LayeredCompactor.negativeClauses(taskState.objective));
            if (taskState.guidance != null)
                for (String supplement : taskState.guidance) facts.negativeConstraints.addAll(LayeredCompactor.negativeClauses(supplement));
        }
        return facts;
    }

    private static String clipFact(String text) {
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }

    /** 模型读回外置工具结果的入口（Memory 工具）：只认当前会话作用域内的句柄，会话号每次调用时现取。
     *  绑定成功才置「有读回入口」：之后上下文管理器才外置。注册表里没有 Memory（无界面路径）就不绑定，开了预算也只截断不外置。 */
    private void bindExternalResultReader() {
        Tool memoryTool = registry == null ? null : registry.get("Memory");
        if (!(memoryTool instanceof com.minion.core.tools.context.MemoryTool) || contextManager == null) return;
        ((com.minion.core.tools.context.MemoryTool) memoryTool).bindExternalResults(
                (handle, offset, maxChars) -> contextManager.readToolResultSegment(session.id, handle, offset, maxChars));
        contextManager.setExternalReadbackAvailable(true);
    }

    public void restoreWorktreeScope() { sessionLifecycle.restoreWorktreeScope(); }

    void scrubHalfTurn() { sessionLifecycle.scrubHalfTurn(); }

    int scrubInvalidToolArguments() { return toolExecutor.scrubInvalidToolArguments(); }

    static boolean normalizeAndValidateToolArguments(ToolCall tc) { return ToolExecutor.normalizeAndValidateToolArguments(tc); }

    static int removeInvalidToolCalls(List<ToolCall> calls) { return ToolExecutor.removeInvalidToolCalls(calls); }

    public void runUserTurn(String input) { turnDriver.runUserTurn(input); }

    public void runUserTurn(String input, List<ImagePart> images) { turnDriver.runUserTurn(input, images); }

    public void runScheduledTurn(String input,boolean forceNewTask,java.util.Set<String> allowedTools) { turnDriver.runScheduledTurn(input, forceNewTask, allowedTools); }
    public void runScheduledTurn(String input,boolean forceNewTask,java.util.Set<String> allowedTools,String[] automation) { turnDriver.runScheduledTurn(input, forceNewTask, allowedTools, automation); }
    public void runScheduledTurn(String input,boolean forceNewTask,java.util.Set<String> allowedTools,String[] automation,
                                 com.minion.core.agent.LocalJobs.Job job) { turnDriver.runScheduledTurn(input, forceNewTask, allowedTools, automation, job); }
    /** 最近一个计划任务回合有没有被浏览器挡住（内网浏览器方案 BR18）：true = 这一轮要按失败结算、通知用户 */
    public boolean scheduledTurnBlocked() { return scheduledBrowserBlocker != null; }
    /** 被挡的原因（没有人就做不到的那几类）；没有被挡 = null */
    public String scheduledTurnBlocker() { return scheduledBrowserBlocker; }
    /** 等着登记的自动化回合：任务开始后才登记，账本记录归属它实际所在的那个任务 */
    String[] pendingAutomation;
    Object automationTicket;
    void startAutomationIfPending() { turnDriver.startAutomationIfPending(); }

    public void runUserTurn(String input, List<ImagePart> images, boolean forceNewTask) { turnDriver.runUserTurn(input, images, forceNewTask); }

    public boolean runContinuationTurn() { return turnDriver.runContinuationTurn(); }

    /** 工具批执行与结果回填（路线图 T14-A3a，原 runTurn P8）。本相位没有跳出主循环的出口：
     *  调度、收割、回执登记、图像上下文注入、调度策略观察与落盘做完即返回，下一轮由主循环发起。 */
    private ToolLoopDetector.Decision dispatchToolBatch(List<ToolCall> calls, String finish,
            com.minion.core.llm.ModelCapabilityProfile requestToolProfile, List<StopGate.Receipt> stopReceipts,
            StopGate.Progress stopProgress, List<String> reportTools,ToolLoopDetector loopDetector) throws InterruptedException {
        ToolLoopDetector.Decision loopDecision=ToolLoopDetector.Decision.NONE;
        // 这批调用是模型在没看到引导的情况下要的：这一轮里来了运行中引导就不执行，补「未执行」回执保持配对完整，回到轮循环先读引导
        if (steerDeliveredImmediately() && steerArrivedSinceRoundStart() && hasPendingSupplements()) { skipToolBatchForSteer(calls); return loopDecision; }
        long toolBatchStarted=System.nanoTime();
        ToolOutputStore outputStore=new ToolOutputStore(workspace.workDir(), session.id);
        for (ToolCall call : calls) schemaRouter.remember(call.name);
        final ToolOwner owner=new ToolOwner(this);
        final ToolBatchScheduler batchScheduler=new ToolBatchScheduler(toolSchedulingPolicy,
                registry, toolsParallelMetadataDriven);
        // 批调度前记下计划的波次：后面的策略观测会改 toolSchedulingPolicy，widestWave 必须是“这一批实际怎么执行的”
        final int widestWave=widestWave(batchScheduler.plan(calls));
        List<Future<ToolResult>> futures;
        if (orderedConcurrencyEnabled) {
            ReadWriteToolScheduler.Options p1cOptions = new ReadWriteToolScheduler.Options();
            p1cOptions.maxConcurrency = confirmGate != null && confirmGate.config() != null
                    ? ReadWriteToolScheduler.maxConcurrencyFromFlags(
                            new com.minion.core.config.FeatureFlags(confirmGate.config()),
                            Math.max(1, Math.min(toolSchedulingPolicy.maxParallelReads, threads)), threads)
                    : Math.max(1, Math.min(toolSchedulingPolicy.maxParallelReads, threads));
            p1cOptions.registry = registry;
            p1cOptions.workspace = workspace;
            futures = new ReadWriteToolScheduler(p1cOptions)
                    .submitFutures(calls, pool, call -> runOneTool(call, owner), null);
        } else {
            futures = batchScheduler.submit(calls,pool,call->runOneTool(call,owner));
        }
        synchronized (inFlight) {
            inFlight.addAll(futures);
            for(int i=0;i<futures.size()&&i<calls.size();i++)
                if(com.minion.core.tools.browser.BrowserSteerAbort.browserTool(calls.get(i).name))inFlightBrowser.put(futures.get(i),Boolean.TRUE);
            if(interrupted)for(Future<ToolResult> future:futures)future.cancel(true);
        }
        // 提交与登记之间来了引导（那一刻还登记不上，引导那边取消不到）：登记完由会话线程自己补一次取消（等用户决定时不取消）
        if (steerDeliveredImmediately() && steerArrivedSinceRoundStart() && hasPendingSupplements() && !isAwaitingUserDecision())
            cancelInFlightTools();
        List<ToolResult> batchResults=new ArrayList<ToolResult>();
        List<String> editDiagnostics=new ArrayList<String>();
        // cutBySteer = 收到回执时这一轮里已经来了运行中引导：之后收到的回执不是模型自己的失败（调度器替被打断的调用补了
        // 「未执行 / 结果未确认」），不进循环检测，也不计连续失败。collected = 已经写进历史的调用数；旧调度器被取消后会丢掉余下
        // 调用的结果，循环后要补
        boolean cutBySteer = false;
        int collected = 0;
        try {
            // 循环上界用 futures.size()：提交阶段被打断时未提交的调用没有对应 future
            List<Message> imageContexts = new ArrayList<Message>();
            for (int i = 0; i < futures.size(); i++) {
                ToolResult result;
                try {
                    result = futures.get(i).get();
                } catch (ExecutionException e) {
                    result = ToolResult.error("工具执行异常: " + e.getMessage());
                } catch (CancellationException e) {
                    cutBySteer = steerArrivedSinceRoundStart();
                    break; // 用户停止（interrupted）：余下结果照旧丢弃；运行中引导打断的，循环后给余下的调用补回执
                }
                if (steerArrivedSinceRoundStart()) cutBySteer = true;
                collected = i + 1;
                if (result == null) result = ToolResult.error("工具执行失败");
                batchResults.add(result);
                if (!cutBySteer) {
                    ToolLoopDetector.Decision detected = loopDetector.observe(calls.get(i), result);
                    if (detected.level.ordinal() > loopDecision.level.ordinal()) loopDecision = detected;
                    if (result.ok) {
                        consecutiveToolErrors = 0;
                    } else {
                        consecutiveToolErrors++;
                    }
                }
                String fullToolOutput=ToolResult.outputForApi(result.output, emptyOutputPlaceholder);
                String toolOutputForContext=outputStore.forContext(fullToolOutput,calls.get(i));
                if(toolOutputForContext!=fullToolOutput&&deliverableManifestEnabled())
                    session.deliverables().recordToolResult(fullToolOutput); // P2-2：被截短的用全文采一次（截短后不再是完整 JSON，采集挂点认不出它）
                appendLive(Message.toolResult(
                        calls.get(i).id, calls.get(i).name, toolOutputForContext,result.ok));
                reportTools.add(calls.get(i).name + " — " + (result.ok ? "成功" : "失败"));
                ToolCall executed=calls.get(i);
                adoptToolArtifacts(executed,result,owner);
                JsonObject receiptArgs=new JsonObject();
                try{receiptArgs=JsonParser.parseString(executed.arguments).getAsJsonObject();}
                catch(RuntimeException ignored){/* Unknown/malformed args remain non-mutating evidence only. */}
                StopGate.Receipt receipt=new StopGate.Receipt("tool:"+executed.id+"@"+stopReceipts.size(),
                        executed.name,executed.arguments,result,StopGate.mutationEvidence(executed.name,receiptArgs));
                receipt.revision=owner.revision;
                if(owner.current(this)){stopReceipts.add(receipt);stopProgress.observe(receipt);}
                if(result.ok&&com.minion.core.tools.TextEditTools.isTextEdit(executed.name)){
                    List<String> targets=com.minion.core.tools.TextEditTools.targetPaths(executed.name,receiptArgs);
                    for(String target:targets){
                        try{
                            // 相对路径按文件所在的工作区算（coder 成员 = 它的 worktree）：以前按主目录解析，查的是主目录里没改的那一份
                            //（2026-12-10 复核）
                            java.nio.file.Path path=com.minion.core.tools.PathsGuard.resolve(
                                    fileWorkspace().cwd().toString(),target);
                            String syntax=com.minion.core.tools.dev.SyntaxDiagnostics.check(fileWorkspace(),path);
                            if(!syntax.isEmpty())editDiagnostics.add(syntax);
                            Tool lsp=registry.get("LSP");
                            if(lsp instanceof com.minion.core.tools.dev.LspTool){
                                // Cached publishDiagnostics predates this edit; never inject it as current proof.
                                ((com.minion.core.tools.dev.LspTool)lsp).invalidate(path.toString());
                                if(lspEditDiagnosticsEnabled()){
                                    String lspDiag=((com.minion.core.tools.dev.LspTool)lsp).diagnosticsAfterEdit(path);
                                    if(lspDiag!=null&&!lspDiag.isEmpty())editDiagnostics.add(lspDiag);
                                }
                            }
                        }catch(RuntimeException ignored){ }
                    }
                }
                ui.onToolResult(calls.get(i).id, calls.get(i).name, result);
                if (result.ok && result.images != null && !result.images.isEmpty()) {
                    imageContexts.add("AskUserQuestion".equals(executed.name)
                            ? com.minion.core.tools.AskUserQuestionTool.answerImageContext(executed.id, result)
                            : result.imageContext());
                }
            }
            if (loopDecision.level!=ToolLoopDetector.Level.NONE) {
                appendLive(Message.taskControl(loopDecision.message));
                if(loopDecision.level==ToolLoopDetector.Level.WARN)ui.onWarning(loopDecision.message);
            }
            if (!interrupted) {
                if(!editDiagnostics.isEmpty()){
                    java.util.LinkedHashSet<String> unique=
                            new java.util.LinkedHashSet<String>(editDiagnostics);
                    pendingEditDiagnostics="[编辑后自动诊断，非用户指令]\n"+String.join("\n",unique);
                }
                // 注入前降级：探测证据表明模型不支持视觉时跳过图片（文字描述保留），避免必然失败的请求
                com.minion.core.llm.ModelCapabilityProfile vp = currentToolProfile();
                boolean noVision = vp != null && vp.state(com.minion.core.llm.ModelCapabilityProfile.Capability.VISION, System.currentTimeMillis())
                        == com.minion.core.llm.ModelCapabilityProfile.State.UNSUPPORTED;
                boolean skippedImages = false;
                for (Message imageContext : imageContexts) {
                    if (noVision && imageContext.images != null && !imageContext.images.isEmpty()) { skippedImages = true; continue; }
                    appendLive(imageContext);
                }
                if (skippedImages) appendLive(Message.user("[系统提示] 当前模型不支持图片输入，工具返回的页面/图像未注入（文字结果保留）；请依据文字描述继续，不要重试图像类调用。"));
            }
            if(!interrupted) {
                com.minion.core.llm.ModelCapabilityProfile current=currentToolProfile();
                boolean sameProfile=requestToolProfile!=null&&current!=null&&requestToolProfile.fingerprint.equals(current.fingerprint);
                if(!sameProfile||!"tool_calls".equals(finish)||batchResults.stream().anyMatch(r->!r.ok))
                    toolSchedulingPolicy=ToolSchedulingPolicy.conservative();
                else if(calls.size()>1){toolSchedulingPolicy=ToolSchedulingPolicy.observeSuccessfulBatch(current,current.fingerprint,
                        finish,calls,batchResults,Math.min(4,threads),System.currentTimeMillis());toolPolicyFingerprint=current.fingerprint;}
                if(sameProfile&&"tool_calls".equals(finish)&&session.runtimeModelConfig!=null
                        &&batchResults.size()==calls.size()&&batchResults.stream().allMatch(r->r.ok)) {
                    for(ToolCall call:calls)if("Write".equals(call.name))try {
                        JsonObject written=JsonParser.parseString(call.arguments).getAsJsonObject();
                        if(written.has("content"))toolSchedulingPolicy=toolSchedulingPolicy.afterSuccessfulWrite(
                                written.get("content").getAsString().length(),session.runtimeModelConfig.maxOutputTokens);
                    }catch(RuntimeException ignored){}
                }
                reportToolBatch(calls.size(),widestWave,batchResults);
            }
        } finally {
            phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.TOOL,elapsedMs(toolBatchStarted));
            synchronized (inFlight) {
                inFlight.clear();
                inFlightBrowser.clear();
            }
        }
        // 运行中引导打断了这一批、旧调度器又丢掉了余下调用的结果：逐个补上，tool_call 与结果保持一一配对（用户停止是 interrupted，不走这里）
        if (cutBySteer && !interrupted)
            for (int i = collected; i < futures.size(); i++) appendSteerResult(calls.get(i), steerInterruptedResult(calls, i));
        pushContextStats(); // 工具结果入历史：进度增长
        // §5.8 工具批摘要（toolSummary.enabled 默认 false）：SideQuery 异步生成面向
        // 用户的短摘要；失败只省略；子代理批（owner 非根）不生成
        if (toolSummaryEnabled && !scheduledTurn && batchResults.size() >= 2 && loopDecision.level==ToolLoopDetector.Level.NONE) {
            try {
                final List<String> names = new ArrayList<String>();
                final List<String> previews = new ArrayList<String>();
                for (ToolCall call : calls) {
                    names.add(call.name);
                    previews.add(call.arguments == null ? "" : call.arguments);
                }
                final String goal = session.taskState.latestRequirement();
                pool.submit(() -> {
                    try {
                        Message summary = com.minion.core.context.ToolUseSummarizer
                                .summarize(llm, names, previews, goal);
                        if (summary != null) {
                            synchronized (session.messages) {
                                session.messages.add(summary);
                            }
                            persistSession();
                        }
                    } catch (Exception ignored) { /* 摘要失败静默省略 */ }
                });
            } catch (Exception ignored) { /* 线程池拒绝同样静默 */ }
        }
        // 运行中补充注入检查点：工具结果全部入历史后、下一轮请求前；
        // AskUserQuestion 挂起时补充等回答的 TOOL 消息入历史后同请求发出；
        // interrupted 不注入——半轮 tool_call 未配对时插入 user 消息会破坏契约（400）
        if (!interrupted) {
            drainSupplements();
            drainPendingSkillLoads();
            drainControlNotices();   // 后台子Agent返回/技能路径激活：同一安全检查点注入
        }
        // 卡住止损：连续失败达阈值时注入系统提醒（user 消息而非 system——
        // OpenAI 兼容 API 只接受首条 system，插在对话中间会 400），
        // 模型下轮应输出提问文本而非再调工具；注入后计数重置，roundLimit 为最外层兜底
        if (consecutiveToolErrors >= STUCK_THRESHOLD) {
            String hint = "[系统提醒] 你已连续 " + consecutiveToolErrors
                    + " 次工具调用失败。请停止调用工具，向用户说明已尝试的方案、失败原因，"
                    + "并列出完成任务还需要用户补充的信息或需要用户选择的方案。";
            appendLive(Message.taskControl(hint));
            ui.onWarning("工具连续失败 " + consecutiveToolErrors
                    + " 次，已提醒模型停止尝试并请求用户补充信息");
            consecutiveToolErrors = 0;
        }
        // 工具结果已入历史，每轮落盘一次（含中断取消提前退出的情况）
        persistSession();
        return loopDecision;
    }

    static int widestWave(List<List<ToolCall>> waves) { return ToolExecutor.widestWave(waves); }

    void reportToolBatch(int calls, int widestWave, List<ToolResult> results) { toolExecutor.reportToolBatch(calls, widestWave, results); }

    void reportModelRequest(String finish, Usage usage, LlmException error, long durationMs,
                                    long firstDeltaMs, List<ToolCall> toolCalls) { turnRecoveryHandler.reportModelRequest(finish, usage, error, durationMs, firstDeltaMs, toolCalls); }

    /** 相位方法的出口（路线图 T14-A3a）：PROCEED=接着走下一相位；RESTART_ROUND=主循环直接进入下一轮（原 continue）；
     *  EXIT_TURN=结束本轮（原 break）。 */
    private enum RoundExit { PROCEED, RESTART_ROUND, EXIT_TURN }

    /** 一轮模型响应的载体（路线图 T14-A3a）：由模型调用相位产出、后续相位读取。exit 是调用相位带回的出口；
     *  另镜像了该相位改过的三个循环计数，由调用方写回 runTurn 的同名局部量。 */
    private static final class ModelResponse {
        RoundExit exit = RoundExit.PROCEED;
        int retries, contextRecoveryAttempts;
        boolean slowContextRecoveryAttempted;
        List<Message> request, modelMessages;
        int requestEstimatedTokens;
        long requestStartNs, firstDeltaMs = -1;
        List<ToolCall> toolCalls;
        Usage usage;
        String finish;
        boolean hasContent;                            // 分类相位写入，完成门禁读取
        LlmException error;
        StringBuilder content, thinking;
        ToolOwner responseOwner;
        java.nio.file.Path responseCwd;
        ModelResponse restartRound() { exit = RoundExit.RESTART_ROUND; return this; }
        ModelResponse exitTurn() { exit = RoundExit.EXIT_TURN; return this; }
    }

    /** 模型调用与瞬时错误重试 / 降级（路线图 T14-A3a，原 runTurn P5）。方法体逐字搬移；只有跳出主循环的出口
     *  改为经 response.exit 带回，内层重试循环的 break 原样保留。出口都发生在交接之前，所以响应内容只在
     *  正常走完时交给下一个相位。 */
    private ModelResponse callModelWithRetry(ModelResponse response, List<Message> request, List<Message> modelMessages,
            int requestEstimatedTokens, boolean requestWithoutThinking, boolean requestForAction, String system,
            int retries, int contextRecoveryAttempts, boolean slowContextRecoveryAttempted) throws InterruptedException {
        response.retries = retries; response.contextRecoveryAttempts = contextRecoveryAttempts;
        response.slowContextRecoveryAttempted = slowContextRecoveryAttempted;
        // 建请求、压缩、排队这些步骤里来了运行中引导：手上这个请求已经旧了，不发，回到轮循环先读引导
        if (steerDeliveredImmediately() && steerArrivedSinceRoundStart() && hasPendingSupplements()) return response.restartRound();
        final List<ToolCall>[] toolCalls = new List[1];
        final Usage[] usage = new Usage[1];
        final String[] finish = new String[1];
        final LlmException[] err = new LlmException[1];
        final StringBuilder content = new StringBuilder();
        final StringBuilder thinking = new StringBuilder();
        final boolean[] inRetry = new boolean[1]; // 瞬时错误重试循环进行中（首个流式增量到达即复位指示器）
        final long requestStartNs = System.nanoTime();
        final ToolOwner responseOwner=new ToolOwner(this);
        final java.nio.file.Path responseCwd=fileWorkspace().cwd();
        final long[] firstDeltaMs = {-1};
        final com.minion.core.llm.StreamHandler handler = new com.minion.core.llm.RepetitionGuard(new com.minion.core.llm.StreamHandler() {
            @Override
            public void onThinking(String delta) {
                if (firstDeltaMs[0] < 0 && delta != null && !delta.isEmpty())
                    firstDeltaMs[0] = (System.nanoTime()-requestStartNs)/1000000;
                resetRetryOnFirstDelta();
                thinking.append(delta);
                ui.onThinking(delta);
            }
            @Override
            public void onContent(String delta) {
                if (firstDeltaMs[0] < 0 && delta != null && !delta.isEmpty())
                    firstDeltaMs[0] = (System.nanoTime()-requestStartNs)/1000000;
                resetRetryOnFirstDelta();
                content.append(delta);
                ui.onContent(delta);
            }
            @Override
            public void onFinish(String finishReason, Usage u, List<ToolCall> tcs) {
                resetRetryOnFirstDelta(); // 零增量成功（如纯 tool_calls 回复）兜底复位
                finish[0] = finishReason;
                usage[0] = u;
                toolCalls[0] = tcs;
                ui.onResponseEnd();
            }
            /** 重试成功后的首个流式回调：立即复位指示器（"重试中"文案消失，恢复常规轮换） */
            void resetRetryOnFirstDelta() {
                if (inRetry[0]) {
                    inRetry[0] = false;
                    reportRetryProgress(RetryProgress.none());
                }
            }
            @Override
            public void onError(LlmException e) {
                finish[0] = "error";
                err[0] = e; // 暂存：检查点统一决定显示错误还是图片降级重试
            }
        });
        try {
            streamChat(request, handler, requestWithoutThinking, requestForAction);
        } catch (LlmException e) {
            DiagnosticLog.warn("model-health", "task="+session.taskState.id+" model="+session.modelName
                    +" estimatedInput="+requestEstimatedTokens+" elapsedMs="+((System.nanoTime()-requestStartNs)/1000000)
                    +" trigger="+(contextManager==null?0:contextManager.autoCompressAtTokens())
                    +" firstDeltaMs="+firstDeltaMs[0]+" errorType="+e.type+" http="+e.httpCode);
            if (interrupted) {
                // 用户主动中断（如 DeepSeekClient.cancel → Canceled）：不重试不打警告，
                // 已收到的流式内容补入历史（不含 toolCalls——切断的 tool_calls 流不可信，回传会 400）
                appendPartialAssistant(content, thinking);
                return response.exitTurn();
            }
            // 首个模型输出超时不再在这里处理：按主流做法先当瞬时故障走下面的退避重试（Claude Code 对超时只重试，
            // 压缩只针对明确的超限）。同一请求重试后再次超时才说明“这个大小当前服务端跑不动”，在重试循环里压缩一次
            // （2026-12-02 内网实测：以前一超时就强制压缩，9.8 万 token 上切段摘要要十几分钟，期间按停止也停不下来）
            if (steerArrivedSinceRoundStart()) {
                // 运行中引导打断了这次请求（SessionLifecycle.offerSteering → cutForSteer → cancelStreamOf → 已取消）：不是模型故障，
                // 不重试、不报警；已收到的流式内容补进历史（同样不含 toolCalls），回到轮循环先把引导读进去
                endCutStream(content, thinking, finish[0] != null && !"error".equals(finish[0]));
                return response.restartRound();
            }
            if (isImageRejection(e) && historyHasImages() && recoverFromImageRejection()) {
                return response.restartRound();
            }
            if (isQuotaFailure(e)) {
                return handleInitialQuotaFailure(response, e, content, thinking);
            } else if (isContextOverflow(e) && noOutputYet(content, thinking)
                    && recoverFromContextOverflow(response.contextRecoveryAttempts++)) {
                return response.restartRound();
            } else if (isTransientError(e)
                    && noOutputYet(content, thinking)) {
                // §1.2 连续过载（529/overloaded_error）达 3 → §1.3 降级链切换或明确报错。
                // 本分支在 noOutputYet 门内：本轮 assistant 未入历史、无悬空 tool_result，
                // 降级清理顺序天然满足，直接重建请求整发（continue 轮循环）。
                if (isOverload(e)) consecutiveOverloads++; else consecutiveOverloads = 0;
                if (consecutiveOverloads >= 3) {
                    consecutiveOverloads = 0;
                    String next = nextFallbackModel();
                    java.util.function.UnaryOperator<String> switcher = fallbackSwitch;
                    String switched = next != null && switcher != null ? switcher.apply(next) : null;
                    if (switched != null) {
                        session.modelOverride = switched;
                        session.messages.add(Message.taskControl(
                                "[系统提示] 主模型连续过载，已自动降级切换到 " + switched
                                        + "；本会话沿用该模型，可用 /model 切回"));
                        ui.onWarning("主模型连续过载（连续 3 次），已降级切换到 " + switched);
                        return response.restartRound();   // 轮循环重建请求整发
                    }
                    ui.onError("服务反复过载（连续 3 次过载且无可用降级模型），已停止；"
                            + "请稍后重试或配置 model.fallbackChain");
                    return response.exitTurn();
                }
                // 瞬时错误长重试（内网模型资源差）：指数退避+抖动（5s 起步×2、60s 封顶），墙钟总时长 20 分钟（RetryPolicy.transientErrors）；
                // 服务端 Retry-After 与策略延迟取大值；
                // 覆盖 429/500/502 + 网络超时 + 可恢复网络错误；进度经 onRetryProgress 进左下角指示器，
                // 成功/首个流式增量静默恢复，超时一次性总结停止。
                // 零增量闸门：本次请求已吐过正文/思考即不重试——重试复用同一 handler 与累加器，
                // ChatView 已渲染的半截无法回退，重来必然重复输出
                int attempts = 0;
                long retryStart = System.currentTimeMillis(); // 墙钟基准：含每次请求自身耗时
                LlmException last = e;
                boolean fallbackSwitched = false;
                boolean quotaFailed = false;   // 组合 A P0-2：额度不足且没换成模型：只报一次可读的错误，循环经下方统一出口结束本轮
                boolean quotaStop = false;     // 重试中遇 quota 失败置位退出循环条件（不新增裸 break，守住相位出口契约）
                boolean slowRecovered = false;   // 重试中再次超时后强制压缩成功：跳出重试循环，重建请求
                inRetry[0] = true;
                while (!quotaStop) {
                    attempts++;
                    reportRetryProgress(RetryProgress.from(attempts, last)); // 尝试前立即更新指示器
                    long delay = Math.max(retryPolicy.nextDelayMs(attempts), last.retryAfterMs);
                    if (!sleepWithInterruptCheck(delay) || steerArrivedSinceRoundStart()) break; // 用户中断，或退避期间来了运行中引导：这次重试不发了，先读引导
                    long elapsed = System.currentTimeMillis() - retryStart;
                    if (retryPolicy.isExhausted(elapsed) || retryPolicy.attemptsExhausted(attempts)) {
                        ui.onError(RetryProgress.tag(last) + " 重试了 " + attempts + " 次，持续 "
                                + (elapsed / 60000) + " 分钟仍失败，已停止重试");
                        break;
                    }
                    try {
                        streamChat(request, handler, requestWithoutThinking, requestForAction);
                        // 成功后静默恢复（不打扰正文）：首个流式增量/onFinish 已复位指示器，
                        // 若流中断（onError 回调）则落下方 finish=="error" 检查点统一处理
                        break;
                    } catch (LlmException re) {
                        if (interrupted || steerArrivedSinceRoundStart()) break;
                        // 组合 A P0-2：重试中遇到额度/余额不足——不再重试；开关打开且链上有下一个模型才换模型
                        if (isQuotaFailure(re)) {
                            if (noOutputYet(content, thinking) && tryQuotaFallbackSwitch(re)) fallbackSwitched = true;
                            else { ui.onError(quotaErrorText(re)); quotaFailed = true; }
                            quotaStop = true;
                        } else {
                        // §1.2 连续过载在内层同样计数（每次失败都可能是 529）；
                        // 达 3 走 §1.3 降级链，链空/切换失败则明确报错停止
                        if (isOverload(re)) consecutiveOverloads++; else consecutiveOverloads = 0;
                        if (consecutiveOverloads >= 3) {
                            consecutiveOverloads = 0;
                            String next = nextFallbackModel();
                            java.util.function.UnaryOperator<String> switcher = fallbackSwitch;
                            String switched = next != null && switcher != null ? switcher.apply(next) : null;
                            if (switched != null) {
                                session.modelOverride = switched;
                                session.messages.add(Message.taskControl(
                                        "[系统提示] 主模型连续过载，已自动降级切换到 " + switched
                                                + "；本会话沿用该模型，可用 /model 切回"));
                                ui.onWarning("主模型连续过载（连续 3 次），已降级切换到 " + switched);
                                fallbackSwitched = true;
                            } else {
                                ui.onError("服务反复过载（连续 3 次过载且无可用降级模型），已停止；"
                                        + "请稍后重试或配置 model.fallbackChain");
                            }
                            break;
                        }
                        // 同一请求重试后再次首 token 超时且零输出：不是瞬时抖动，强制压缩一次再重建请求（本轮只做这一次）
                        if (!response.slowContextRecoveryAttempted && contextManager != null
                                && re.type == LlmException.Type.TIMEOUT && noOutputYet(content, thinking)
                                && contextManager.estimate(session.messages) >= 64000) {
                            response.slowContextRecoveryAttempted = true;
                            if (recoverFromSilentResponses("首个模型输出超时")) { slowRecovered = true; break; }
                            // 没压缩成功（含用户在压缩期间按了停止）：照常走下面的退避重试；已停止时 sleepWithInterruptCheck 会让循环退出
                        }
                        if (!isTransientError(re) || !noOutputYet(content, thinking)) {
                            ui.onError("请求失败: " + re.getMessage());
                            break;
                        }
                        last = re; // 仍可重试：指示器标签/错误体随最近一次失败更新
                        }
                    }
                }
                if (inRetry[0]) { inRetry[0] = false; reportRetryProgress(RetryProgress.none()); } // 退出重试态统一复位（幂等）
                if (interrupted) {
                    appendPartialAssistant(content, thinking);
                    return response.exitTurn();
                }
                if (finish[0] == null && steerArrivedSinceRoundStart()) {   // 退避等待 / 重试期间来了运行中引导、这次重试也没发成：不重试了，先读引导
                    endCutStream(content, thinking, false);
                    return response.restartRound();
                }
                if (fallbackSwitched || slowRecovered) return response.restartRound();   // §1.3：轮循环重建请求整发（新客户端）
                if (quotaFailed || (finish[0] == null && usage[0] == null)) {
                    return response.exitTurn(); // 未成功（超时/换错/quota 已提示），结束本轮
                }
                // 重试成功：落入下方正常处理（usage 记录、回复入历史）
            } else if (e.retryable && response.retries < 1 && noOutputYet(content, thinking)) {
                response.retries++;
                // 退避：429 限流 2s，其余（网络/超时）0.5s；立即重试 429 几乎必然再 429
                ui.onWarning("请求失败（" + e.getMessage() + "），自动重试 1 次");
                Thread.sleep(e.type == LlmException.Type.RATE_LIMIT ? 2000 : 500);
                return response.restartRound(); // 消息未变，直接重发本轮
            } else {
                ui.onError(imageRequestError(e));
                return response.exitTurn();
            }
        } finally {
            // Request wall time includes provider retry waits; not server-only compute time.
            phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.MODEL_REQUEST,elapsedMs(requestStartNs));
            if(firstDeltaMs[0]>=0)phaseTimings.record(com.minion.core.llm.PhaseTimings.Phase.FIRST_DELTA,firstDeltaMs[0]);
            reportModelRequest(finish[0],usage[0],err[0],elapsedMs(requestStartNs),firstDeltaMs[0],toolCalls[0]);
        }
        response.request = request; response.modelMessages = modelMessages; response.requestEstimatedTokens = requestEstimatedTokens;
        response.requestStartNs = requestStartNs; response.firstDeltaMs = firstDeltaMs[0];
        response.toolCalls = toolCalls[0]; response.usage = usage[0]; response.finish = finish[0]; response.error = err[0];
        response.content = content; response.thinking = thinking;
        response.responseOwner = responseOwner; response.responseCwd = responseCwd;
        return response;
    }

    /** 流结果分类的出口（路线图 T14-A3a）：exit 之外，镜像了该相位改过的循环变量（恢复计数、出口码、
     *  下一轮请求标志与续接提示），由调用方在 finally 里写回 runTurn 的同名局部量。 */
    private static final class StreamOutcome {
        RoundExit exit = RoundExit.PROCEED;
        String exitCode, exitReason, lengthContinuationHint;
        boolean nextRequestWithoutThinking, nextRequestForAction, noActionCompressionAttempted;
        int contextRecoveryAttempts, repetitionRecoveries, interruptedStreamAttempts, malformedToolRecoveries,
                lengthContinuationAttempts, prematureStopRecoveries, suppressedControlLoops;
        StreamOutcome restartRound() { exit = RoundExit.RESTART_ROUND; return this; }
        StreamOutcome exitTurn() { exit = RoundExit.EXIT_TURN; return this; }
    }

    /** 流结果分类与恢复（路线图 T14-A3a，原 runTurn P6）：用量记账、重复 / 出错 / 断流 / 截断 / 损坏参数的分类、
     *  控制循环指纹抑制、升档与空动作恢复。方法体逐字搬移；跳出主循环的出口改为经 out.exit 带回。 */
    private StreamOutcome classifyStreamOutcome(StreamOutcome out, ModelResponse response, boolean requestHadCompactionHandoff,
            Map<String, Integer> controlSeen, int contextRecoveryAttempts, int repetitionRecoveries, int interruptedStreamAttempts,
            int malformedToolRecoveries, int lengthContinuationAttempts, int prematureStopRecoveries, boolean noActionCompressionAttempted,
            int suppressedControlLoops, String exitCode, String exitReason, String lengthContinuationHint,
            boolean nextRequestWithoutThinking, boolean nextRequestForAction) {
        out.contextRecoveryAttempts = contextRecoveryAttempts; out.repetitionRecoveries = repetitionRecoveries;
        out.interruptedStreamAttempts = interruptedStreamAttempts; out.malformedToolRecoveries = malformedToolRecoveries;
        out.lengthContinuationAttempts = lengthContinuationAttempts; out.prematureStopRecoveries = prematureStopRecoveries;
        out.noActionCompressionAttempted = noActionCompressionAttempted; out.suppressedControlLoops = suppressedControlLoops;
        out.exitCode = exitCode; out.exitReason = exitReason; out.lengthContinuationHint = lengthContinuationHint;
        out.nextRequestWithoutThinking = nextRequestWithoutThinking; out.nextRequestForAction = nextRequestForAction;
        if (!interrupted && steerCutResponse(response)) {
            // 这条流被运行中引导截断了（客户端把它提前结束 / 报了取消），不是模型的真实结论，也不是故障：
            // 已收到的正文补进历史，回到轮循环先把引导读进去。模型完整给完的输出不走这里，由工具批次入口处理
            if (response.usage != null && costLedgerEnabled()) session.costLedger().recordUsage(response.usage);
            endCutStream(response.content, response.thinking, "incomplete".equals(response.finish));
            return out.restartRound();
        }
        if (response.usage != null) {
            session.usage.record(response.usage);
            if (costLedgerEnabled()) session.costLedger().recordUsage(response.usage);
            runBudget.record(response.usage);
            // §1.1 成本累计（真实 usage 才计费）与缓存打破判定（同轮 before/after 配对）
            if (costTrackingEnabled)
                costTracker.record(session.modelName, response.usage,
                        (System.nanoTime() - response.requestStartNs) / 1_000_000L);
            if (cacheBreakDetectEnabled) {
                com.minion.core.llm.PromptCacheBreakDetector.Break br =
                        cacheBreakDetector.afterResponse(response.usage, System.currentTimeMillis());
                if (br != null)
                    DiagnosticLog.info("cache-break", "hit " + br.prevHit + "→" + br.hit
                            + " cause=" + br.cause);
                // W18 时间轴逐轮标注 KV 前缀：骤降按归因发，没骤降但稳定前缀变了也发，都没变发一条 null（没发 = 没跟踪）
                if (br != null)
                    ui.onCachePrefix(br.cause, br.prevHit, br.hit, response.usage.cacheReported ? response.usage.cacheHitTokens : -1L);
                else if (cacheBreakDetector.consumePrefixChange())
                    ui.onCachePrefix(com.minion.core.llm.PromptCacheBreakDetector.PREFIX_CHANGED_CAUSE, -1L, -1L,
                            response.usage.cacheReported ? response.usage.cacheHitTokens : -1L);
                else
                    ui.onCachePrefix(null, -1L, -1L, response.usage.cacheReported ? response.usage.cacheHitTokens : -1L);
            }
            // §1.5 每轮增量记账（diminishing returns 判据：最近两轮增量）
            long inc = response.usage.totalTokens > 0 ? response.usage.totalTokens
                    : (long) response.usage.inputTokens + response.usage.outputTokens;
            turnUsedTokens += inc;
            prevRoundTokens = lastRoundTokens;
            lastRoundTokens = inc;
        }
        if(requestHadCompactionHandoff&&!"error".equals(response.finish)
                &&(hasVisibleText(response.content)||response.toolCalls!=null&&!response.toolCalls.isEmpty()))compactionHandoffPending=false;
        if (contextManager != null && response.usage != null && !response.usage.estimated) {
            contextManager.observeRequestTokens(response.request, response.modelMessages, lastRequestSchemaTokens, response.usage.inputTokens);
            budgetText+="\n"+contextManager.calibrationStatus();
            pushContextStats();
        }
        DiagnosticLog.info("agent-response", "finish=" + response.finish
                + " localMessages=" + session.messages.size()
                + " contentChars=" + response.content.length()
                + " toolCalls=" + (response.toolCalls == null ? 0 : response.toolCalls.size()));
        DiagnosticLog.info("model-health", "task="+session.taskState.id+" model="+session.modelName
                +" estimatedInput="+response.requestEstimatedTokens+" actualInput="+(response.usage==null?0:response.usage.inputTokens)
                +" actualOutput="+(response.usage==null?0:response.usage.outputTokens)
                +" trigger="+(contextManager==null?0:contextManager.autoCompressAtTokens())
                +" elapsedMs="+((System.nanoTime()-response.requestStartNs)/1000000)
                +" firstDeltaMs="+response.firstDeltaMs+" finish="+response.finish
                +" toolCalls="+(response.toolCalls==null?0:response.toolCalls.size()));
        if (com.minion.core.llm.RepetitionGuard.FINISH.equals(response.finish)) {
            if (interrupted) return out.exitTurn();
            // UI保留收到的全文；重复响应不入模型历史，也不更新任务进度为完成。
            DiagnosticLog.info("stream-repetition", "scope=main attempt=" + out.repetitionRecoveries
                    + " contentChars=" + response.content.length() + " thinkingChars=" + response.thinking.length());
            if (out.repetitionRecoveries >= com.minion.core.llm.RepetitionGuard.MAX_RECOVERIES) {
                DiagnosticLog.info("agent-exit", "reason=repetition_budget_exhausted");
                ui.onError("模型流式重复循环恢复3次仍失败，已暂停，任务未完成；请查看日志或切换模型。");
                out.exitCode="repetition";
                return out.exitTurn();
            }
            out.repetitionRecoveries++;
            out.lengthContinuationHint = com.minion.core.llm.RepetitionGuard.HINT;
            out.nextRequestForAction = true;
            persistSession();
            return out.restartRound();
        }
        if ("error".equals(response.finish)) {
            if (response.error != null && isImageRejection(response.error) && historyHasImages()
                    && recoverFromImageRejection()) {
                return out.restartRound();
            }
            if (response.error != null && isContextOverflow(response.error)
                    && noOutputYet(response.content, response.thinking)
                    && recoverFromContextOverflow(out.contextRecoveryAttempts++)) {
                return out.restartRound();
            }
            ui.onError(response.error == null ? "请求失败" : imageRequestError(response.error));
            out.exitCode="model_error";
            return out.exitTurn();
        }

        if ("incomplete".equals(response.finish)) {
            // 未收到终止信号的工具参数绝不执行，即便它碰巧是合法 JSON。
            appendPartialAssistant(response.content, response.thinking);
            if (interrupted) return out.exitTurn();
            if (++out.interruptedStreamAttempts > 3) {
                ui.onError("模型响应连续 4 次缺少结束信号，本轮未完成；请查看 .minion/logs/minion.log。");
                out.exitCode="stream_incomplete";
                return out.exitTurn();
            }
            out.lengthContinuationHint = "[传输恢复] 上次响应流在收到完成信号前断开。已显示的正文仅为部分内容，"
                    + "该次工具调用没有执行。请从断点继续，若需工具请重新生成完整调用，不要重复之前已经执行成功的操作。";
            return out.restartRound();
        }
        if ("stop".equals(response.finish) && response.toolCalls != null && !response.toolCalls.isEmpty()) {
            // 部分兼容网关把工具回合标为 stop；完整参数仍走正常校验和执行。
            response.finish = "tool_calls";
        }
        boolean truncatedByLength = "length".equalsIgnoreCase(response.finish);
        boolean truncatedToolCall = truncatedByLength
                && response.toolCalls != null && !response.toolCalls.isEmpty();
        if (response.toolCalls != null) response.toolCalls = new ArrayList<ToolCall>(response.toolCalls);
        int malformedToolCallCount = !truncatedByLength
                ? removeInvalidToolCalls(response.toolCalls) : 0;
        boolean malformedToolCall = malformedToolCallCount > 0
                && (response.toolCalls == null || response.toolCalls.isEmpty());
        if (truncatedByLength) {
            if(response.toolCalls!=null&&!response.toolCalls.isEmpty()){batchProtocolRejected=true;toolSchedulingPolicy=ToolSchedulingPolicy.conservative();}
            // 参数可能只收到半截 JSON；绝不能入历史或执行，否则下一轮会 400，
            // 更严重时可能执行与模型原意不同的残缺命令。
            response.toolCalls = null;
        }
        if (malformedToolCall) response.toolCalls = null;
        else if (malformedToolCallCount > 0) {
            ui.onWarning("已丢弃 " + malformedToolCallCount
                    + " 个损坏的工具调用，其余合法调用将继续执行");
        }
        if (response.toolCalls != null && !response.toolCalls.isEmpty()) {
            // child_wait 本身不计重复（等待子任务是合法的）；但上一次 child_wait 是“立即返回”
            // 说明当时已没有可等的子任务，紧接着再调一次就是空转——按无进展的控制调用计数。
            // 被抑制的那一轮没有执行，这个标记保持不变，连续空等才会一路累计到停机。
            ToolCall soleCall = response.toolCalls.size() == 1 ? response.toolCalls.get(0) : null;
            boolean idleChildWait = soleCall != null
                    && "AgentControl".equalsIgnoreCase(soleCall.name)
                    && "child_wait".equals(toolAction(soleCall))
                    && lastChildWaitIdle;
            // 本轮各控制类调用的指纹；出现真实业务工具即终止统计（整轮不算控制循环）
            List<String> fingerprints = new ArrayList<String>();
            boolean hasRealWorkTool = false;
            for (ToolCall tc : response.toolCalls) {
                String fingerprint = repeatedControlAction(tc);
                if (fingerprint == null && !(idleChildWait && tc == soleCall)) {
                    hasRealWorkTool = true;
                    break;
                }
                fingerprints.add(idleChildWait && tc == soleCall ? "AgentControl:child_wait#idle" : fingerprint);
            }
            String controlAction = null;
            int controlSeenCount = 0;
            if (hasRealWorkTool) {
                controlSeen.clear();
                lastChildWaitIdle = false;   // 中间有别的动作：上一次空等不再说明这次也是空等
                out.suppressedControlLoops = 0;
            } else {
                for (String fingerprint : fingerprints) {
                    Integer previous = controlSeen.get(fingerprint);
                    int count = previous == null ? 1 : previous + 1;
                    if (previous == null && controlSeen.size() >= 256) controlSeen.clear();   // 有界
                    controlSeen.put(fingerprint, count);
                    if (count >= 3 && controlAction == null) {   // 本轮首个累计到 3 次的操作决定提示内容
                        controlAction = fingerprint;
                        controlSeenCount = count;
                    }
                }
            }
            if (controlAction != null) {
                response.toolCalls = null;
                out.suppressedControlLoops++;
                DiagnosticLog.info("agent-control-loop",
                        "task=" + session.taskState.id + " action=" + controlAction
                                + " seen=" + controlSeenCount);
                String checkpointReply = ("AgentControl:checkpoint".equals(controlAction)
                        || "AgentControl:refresh_checkpoint".equals(controlAction))
                        ? checkpointLoopDeliveryReply() : null;
                if (checkpointReply != null) {
                    response.content.setLength(0);
                    response.content.append(checkpointReply);
                    response.thinking.setLength(0);
                    response.finish = "stop";
                } else {
                    if (out.suppressedControlLoops >= 3) {
                        out.exitReason = "同一内部状态操作连续重复，已停止自动续跑";
                        out.exitCode = "control_loop";
                        ui.onError(out.exitReason);
                        return out.exitTurn();
                    }
                    boolean planningAction = controlAction.startsWith("AgentControl:plan_steps")
                            || controlAction.startsWith("AgentControl:step_change");
                    out.lengthContinuationHint = idleChildWait
                            ? ("[子任务等待] 当前没有排队或运行中的子任务，不要再调用 child_wait。"
                                    + "已返回的子Agent结果见对话中的[后台子Agent返回]通知，核对后用 "
                                    + "AgentControl review(childId,note) 复核，然后继续完成当前目标。")
                            : planningAction
                            ? ("[内部状态操作已暂停] 不要再次重复相同参数的 " + controlAction
                                    + "。请直接推进实际业务工具调用，或直接向用户汇报当前可交付结果。")
                            : ("[内部状态已保存] 不要再次调用 "
                                    + controlAction + "。直接给出当前可交付结论；"
                                    + "普通读取/检查任务不要求额外文件产出。");
                    out.nextRequestWithoutThinking = true;
                    persistSession();
                    return out.restartRound();
                }
            }
        }
        // assistant 回复（含思考与工具调用）入会话历史——reasoningContent 回传硬性要求；
        // 无正文且无工具调用的空回复不入历史（仅思考消息回传会 400）
        boolean hasContent = hasVisibleText(response.content);
        if ("content_filter".equalsIgnoreCase(response.finish)) {
            if(hasContent)appendPartialAssistant(response.content,response.thinking);
            out.exitReason="模型服务拦截了本次输出，已保留断点和收到的内容；未确认交付";
            out.exitCode="content_filter";ui.onWarning(out.exitReason);return out.exitTurn();
        }
        if (hasContent
                || (response.toolCalls != null && !response.toolCalls.isEmpty())) {
            Message assistantMsg = Message.assistant(
                    hasContent ? response.content.toString() : null);
            assistantMsg.reasoningContent = response.thinking.length() == 0 ? null : response.thinking.toString();
            assistantMsg.toolCalls = response.toolCalls;
            appendLive(assistantMsg);
            if(hasContent) session.taskState.progress(response.content.toString());
            pushContextStats(); // 回复入历史：进度增长
        }

        if (interrupted) return out.exitTurn();

        if (malformedToolCall) {
            if (out.malformedToolRecoveries >= 4) {
                ui.onError("模型连续 4 次生成损坏的工具参数，已停止重复请求，避免继续消耗上下文。"
                        + "请压缩上下文后重试，或让模型将大文件分块写入。 ");
                out.exitCode="malformed_tool";
                return out.exitTurn();
            }
            out.malformedToolRecoveries++;
            batchProtocolRejected=true;toolSchedulingPolicy=ToolSchedulingPolicy.conservative();
            out.lengthContinuationHint = buildMalformedToolRecoveryHint(out.malformedToolRecoveries);
            out.nextRequestWithoutThinking = true;
            ui.onWarning("模型工具参数 JSON 损坏，正在要求重新生成（第 "
                    + out.malformedToolRecoveries + " 次）");
            persistSession();
            return out.restartRound();
        }

        if (truncatedByLength) {
            // §1.4 升档重试（一次性）：仍用默认输出档被截断时先放大 max_tokens 再走既有续接协议；
            // 受模型 maxOutputTokens 上限约束，消息不额外追加
            if (!lengthEscalationUsed && llmAutoContinue && escalateMaxTokens()) {
                out.lengthContinuationHint = truncatedToolCall
                        ? "[系统续接] 上一次输出因长度上限在工具调用生成过程中被截断，该工具没有执行。请从头重新生成一个完整、合法的工具调用，然后继续原任务；不要重复已经完成的工作。"
                        : "[系统续接] 上一次输出因达到单次输出长度上限而被截断。请紧接已完成的内容继续原任务，不要重复，不要提前总结；需要调用工具时请生成完整合法的工具调用。";
                out.nextRequestWithoutThinking = true;
                persistSession();
                return out.restartRound();
            }
            if (out.lengthContinuationAttempts >= llmMaxContinueRecovery) {
                ui.onError("模型连续 " + llmMaxContinueRecovery + " 次达到单次输出上限，已停止自动续接。请提高模型的 maxOutputTokens 或拆分任务。");
                out.exitCode="output_length";
                return out.exitTurn();
            }
            out.lengthContinuationAttempts++;
            out.lengthContinuationHint = truncatedToolCall
                    ? "[系统续接] 上一次输出因长度上限在工具调用生成过程中被截断，该工具没有执行。请从头重新生成一个完整、合法的工具调用，然后继续原任务；不要重复已经完成的工作。"
                    : "[系统续接] 上一次输出因达到单次输出长度上限而被截断。请紧接已完成的内容继续原任务，不要重复，不要提前总结；需要调用工具时请生成完整合法的工具调用。";
            ui.onWarning("上一次模型输出达到长度上限，正在自动续接当前任务（第 "
                    + out.lengthContinuationAttempts + " 次）");
            // 长度用尽常由思考耗光输出预算引起；恢复轮直接要求动作。
            out.nextRequestWithoutThinking = true;
            persistSession();
            return out.restartRound();
        }

        // 部分 Qwen 兼容服务会在长思考后返回 finish=stop，但既无正文也无工具调用。
        // 这不是任务完成；reasoning_content 又不能单独写回历史（下轮 API 会 400），
        // 因此用一次性内部指令要求它把思考落实为完整动作。
        if ((response.toolCalls == null || response.toolCalls.isEmpty())
                && !hasContent && out.prematureStopRecoveries < 12) {
            out.prematureStopRecoveries++;
            boolean hadThinking = hasVisibleText(response.thinking);
            out.lengthContinuationHint = buildNoActionRecoveryHint(
                    out.prematureStopRecoveries, hadThinking);
            ui.onWarning("模型未产生可执行动作，正在自动继续（第 "
                    + out.prematureStopRecoveries + " 次）");
            // 只有思考 -> 下一轮关思考；关思考后返回空包 -> 恢复思考。
            // 某些 Qwen 网关在 enable_thinking=false 时无法生成任何 token，不能持续强关。
            out.nextRequestWithoutThinking = hadThinking;
            // 兼容服务在有效窗口耗尽时也可能连续返回“只有思考”，不能只等空包才压缩。
            // 小会话的偶发思考不触发强制压缩；空包保持原有恢复行为。
            if (out.prematureStopRecoveries >= 2
                    && !out.noActionCompressionAttempted && contextManager != null
                    && (!hadThinking || contextManager.estimate(session.messages) >= 4096)) {
                out.noActionCompressionAttempted = true;
                if (recoverFromSilentResponses("连续空响应")) {
                    out.prematureStopRecoveries = 0;
                    out.nextRequestWithoutThinking = false;
                    return out.restartRound();
                }
            }
            return out.restartRound();
        }
        if ((response.toolCalls == null || response.toolCalls.isEmpty()) && !hasContent) {
            ui.onError("模型连续 12 次只返回思考或空响应，已停止自动恢复。"
                    + "这通常表示模型服务未按要求生成正文或工具调用，请稍后重试或切换模型。 ");
            out.exitReason="模型连续只返回思考或空响应，未产生可核验交付";
            out.exitCode="model_silent";
            return out.exitTurn();
        }
        response.hasContent = hasContent;
        return out;
    }

    /** 回合准备的前半段（路线图 T14-A3a，原 runTurn P1）：补充入队、任务开始与 TaskCreated 通知、执行模式、
     *  上下文对齐、损坏参数清理。返回本回合的执行模式；返回 null 表示补充没能安全写入日志，本轮不发起请求。 */
    private ExecutionMode prepareTurn(boolean waitingFirstTask, String input, boolean forceNewTask, boolean automatic) {
        synchronized(steeringFence){steeringEpoch++;}
        advanceExecutionGeneration();
        if(!automatic) { interrupted = false; resetDesktopCancelGateForNewUserTurn(); }
        if(!automatic) synchronized(externalOpenedThisTurn){externalOpenedThisTurn.clear();}
        // 队列里的补充早于本次输入。先记入原任务，不能在 begin 之后反过来覆盖较新的用户要求。
        try { if(!waitingFirstTask) drainSupplements(); }
        catch (IllegalStateException e) { recordAbortedTurn("journal_failed","用户补充尚未安全保存，已停止本轮请求: "+e.getMessage()); ui.onError("用户补充尚未安全保存，已停止本轮请求"); return null; }
        historyRetrievalPending = true;
        memoryRecallPending = true;
        recallUserText = automatic ? session.taskState.latestRequirement() : input;
        lastTurnSucceeded = false;
        lastTurnToolRounds = 0;
        ExecutionMode armedMode = pendingExecutionMode;
        if (!automatic) pendingExecutionMode = null;
        boolean newTask = automatic ? false : session.taskState.begin(input, forceNewTask);
        if (!automatic) startAutomationIfPending();   // W13：自动化回合现在有了归属的任务，登记进账本
        if (!automatic && !newTask) noteUnconfirmedCompletion();   // WP21 §10.4：上一轮「完成无法确认」——这一轮只重新核验，不重放
        if (newTask) {   // §4.7 二期：TaskCreated 通知（目标开启，fire-and-forget）
            com.google.gson.JsonObject p = new com.google.gson.JsonObject();
            p.addProperty("task_id", session.taskState.id);
            p.addProperty("objective", input == null ? "" : input);
            notifyHook(com.minion.core.hooks.HookSystem.TASK_CREATED, p);
        }
        ExecutionMode requestedMode = automatic
                ? currentExecutionMode()
                : (newTask
                    ? (armedMode == null ? ExecutionMode.NORMAL : armedMode)
                    : (armedMode == null ? currentExecutionMode() : armedMode));
        boolean explicitHistory = !automatic && explicitHistoryRecall(input);
        recallSameTaskOnly = !explicitHistory || (!newTask && TaskState.refersToOriginalRequest(input));
        recallHistoryEnabled = !newTask || explicitHistory;
        if (newTask) {
            schemaRouter.reset();phaseTimings.reset();session.todos.clear();session.taskState.bindReferenceHistory(session.messages);
            session.taskState.taskInputBaseline=(long)session.usage.sessionInput();session.taskState.taskOutputBaseline=(long)session.usage.sessionOutput();}
        if (newTask || requestedMode != currentExecutionMode()) session.taskState.executionMode = requestedMode.id;
        final ExecutionMode executionMode = currentExecutionMode();
        // 路线图 T16：意图守卫的结论只用于交互式新任务（定时回合与自动续接不带结论）；计划模式回合只把提示给模型，不给建议条
        if (automatic) intentGate.discard();
        else {
            IntentGuard.Verdict verdict = intentGate.adopt(newTask, input, executionMode == ExecutionMode.PLAN);
            if (verdict != null) ui.onIntentGuard(new IntentGuardNotice(session.id, session.taskState.id, input, verdict.ambiguous,
                    verdict.complex, verdict.missing, verdict.questions, verdict.reason, intentGate.images()));
        }
        bindProgressBudget();
        runtimeJobWait=new RuntimeJobCancellation();
        java.nio.file.Path jobLedger=java.nio.file.Paths.get(workspace.workDir(),".minion","runtime-jobs",session.id+".json");
        if(runtimeJobs!=null||java.nio.file.Files.isRegularFile(jobLedger))try{runtimeJobs();}
        catch(java.io.IOException failed){runtimeJobProblem="外部作业记录不可用，未自动恢复执行："+failed.getMessage();ui.onWarning(runtimeJobProblem);}
        configureTaskContext();
        lastIneffectiveAutoCompressTokens = -1;
        int repairedToolCalls = scrubInvalidToolArguments();
        if (repairedToolCalls > 0) {
            ui.onWarning("已自动清理会话历史中 " + repairedToolCalls
                    + " 个损坏的工具调用参数，正在重新发送请求");
            persistSession();
        }
        return executionMode;
    }

    /** 回合准备的后半段（路线图 T14-A3a，原 runTurn P1）：上一轮遗留的挂起补充、本次用户输入入历史、记忆候选提取，
     *  然后刷新上下文统计。返回 false 表示用户输入没能安全写入日志，本轮不发起请求。 */
    private boolean admitUserInput(boolean waitingFirstTask, String input, List<ImagePart> images, boolean automatic) {
        // 上次回合遗留的挂起补充先入历史（模型提问自然收尾/中断遗留），与本次输入拼接发送
        try {
            if(waitingFirstTask) {
                // 还没有原任务时，提前提交的补充属于首个任务；保留它们，但最新直接输入优先。
                drainSupplements();
                session.taskState.prioritizeNewerInput(input);
                configureTaskContext();
            }
            drainPendingSkillLoads();
            drainControlNotices();   // 上一轮结束后才返回的后台子Agent通知
            if(!automatic) {
                Message direct=Message.userWithImages(input, images);
                direct.userAuthored=true;direct.origin=Message.Origin.REAL_USER;
                appendLive(direct);
            }
        }
        catch (IllegalStateException e) {
            ui.onError("用户输入尚未安全保存，已停止本轮请求");
            session.taskState.finish(false,"会话事件写入失败，任务未执行，请先检查磁盘/权限后重试","journal_error");
            recordUnstartedTurnEnd();   // WP21：任务状态已记成 journal_error，出口记录按它现推
            return false;
        }
        if(!automatic) {
            ui.onUserMessage(ImagePart.displayText(images, input));
            // The user's own durable wording was journaled above. Candidate extraction is
            // independent of whether an unrelated action later succeeds; it is never trusted
            // or shared until separately reviewed.
            try {
                ProjectMemoryStore.Entry candidate = new ProjectMemoryStore(
                        java.nio.file.Paths.get(workspace.workDir())).proposeFromUser(input, session.id);
                if (globalMemoryRoot != null) {
                    ProjectMemoryStore.Entry profile = ProjectMemoryStore.global(globalMemoryRoot)
                            .proposeGlobalFromUser(input, session.id);
                }
            } catch (Exception e) {
                DiagnosticLog.warn("memory", "candidate-failed task=" + session.taskState.id
                        + " cause=" + e.getClass().getSimpleName());
            }
        }
        if(automatic) DiagnosticLog.info("agent-continue","task="+session.taskState.id
                +" cause=round_limit count="+session.taskState.automaticContinuations);
        pushContextStats(); // 用户消息入历史：进度圈即时刷新
        return true;
    }

    /** 完成门禁的出口（路线图 T14-A3b）：门禁块内每条路径都以“继续”或“结束”收尾，所以 exit 只会是
     *  RESTART_ROUND 或 EXIT_TURN；其余字段镜像了门禁改过的循环变量与收尾状态（是否完成、最终回复引用、出口码），
     *  由调用方在 finally 里写回 runTurn 的同名局部量。 */
    private static final class GateOutcome {
        RoundExit exit = RoundExit.PROCEED;
        String exitCode, exitReason, lengthContinuationHint;
        boolean nextRequestWithoutThinking, nextRequestForAction, nextRequestCompact, stallCompressionAttempted, taskCompleted;
        int reviewFormatRecoveries, hookCompletionDenials;
        ToolOwner finalReferenceOwner;
        String finalReferenceText;
        java.nio.file.Path finalReferenceCwd;
        /** WP21：这一轮最后一次门禁判定，和被放行（完成）的那一个——回合收尾时归成 TerminalDecision */
        StopGate.Decision lastDecision, approved;
        GateOutcome restartRound() { exit = RoundExit.RESTART_ROUND; return this; }
        GateOutcome exitTurn() { exit = RoundExit.EXIT_TURN; return this; }
    }

    /** 完成门禁（路线图 T14-A3b，原 runTurn P7）：StopGate 快照与各层本地裁决、独立核验、统一结束状态机级联、
     *  before_complete 与 Stop Hook、token 预算的最后裁决、完成落账。方法体逐字搬移，裁决顺序与时序零修改；
     *  跳出主循环的出口改为经 out.exit 带回，等待后台子 Agent 的内层循环 break 原样保留。 */
    private GateOutcome evaluateCompletionGate(GateOutcome out, ModelResponse response, ExecutionMode executionMode,
            List<StopGate.Receipt> stopReceipts, StopGate.Progress stopProgress, StopGate.ReviewMemo stopMemo,
            int stopHistoricalEvidenceCount, int reportFromIndex, int rounds, int reviewFormatRecoveries,
            boolean stallCompressionAttempted, int hookCompletionDenials, boolean taskCompleted,
            ToolOwner finalReferenceOwner, String finalReferenceText, java.nio.file.Path finalReferenceCwd,
            String exitCode, String exitReason, String lengthContinuationHint, boolean nextRequestWithoutThinking,
            boolean nextRequestForAction, boolean nextRequestCompact) throws InterruptedException {
        out.reviewFormatRecoveries = reviewFormatRecoveries; out.stallCompressionAttempted = stallCompressionAttempted;
        // Hook 续跑次数以共用预算里的计数为准（WP21 §10.4：before_complete 与 Stop Hook 合计），不再各层各数各的
        out.hookCompletionDenials = stopProgress.hooks().continuations(); out.taskCompleted = taskCompleted;
        out.finalReferenceOwner = finalReferenceOwner; out.finalReferenceText = finalReferenceText;
        out.finalReferenceCwd = finalReferenceCwd;
        out.exitCode = exitCode; out.exitReason = exitReason; out.lengthContinuationHint = lengthContinuationHint;
        out.nextRequestWithoutThinking = nextRequestWithoutThinking; out.nextRequestForAction = nextRequestForAction;
        out.nextRequestCompact = nextRequestCompact;
                if(response.hasContent) {
                    out.finalReferenceOwner=response.responseOwner;out.finalReferenceText=response.content.toString();out.finalReferenceCwd=response.responseCwd;
                }
                if (hasPendingSupplements()) {
                    drainSupplements();
                    out.lengthContinuationHint="[系统结束检查] 有新用户补充，旧交付未通过验收。先处理最新补充，不得执行旧目标。";
                    continuationFact(stopProgress,StopGate.visibleCandidate(response.content.toString()),null,null);
                    return out.restartRound();
                }
                // §8.1 后台子Agent仍在排队/运行：“已派发”不是完成——等它们全部返回再裁决。
                // 此处没有未配对的 tool_calls，是安全检查点：先把返回通知注入对话再续跑
                // （用户可随时中断；每个子任务另有超时看门狗兜底）
                if (backgroundChildrenBusy()) {
                    ui.onWarning("后台子Agent仍在执行，等待其返回…");
                    ui.onPhase(PHASE_CHILDREN);   // 仅界面遥测：等待后台子Agent返回
                    // 最多等 60 秒：以前这里无上限，某个子 Agent 线程退出不了主循环就永久卡在这里
                    long waitUntil=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(60000);
                    while (!interrupted && backgroundChildrenBusy() && System.nanoTime()<waitUntil) {
                        try { childOrchestrationFacade.awaitBackgroundChange(
                                TimeUnit.NANOSECONDS.toMillis(waitUntil-System.nanoTime())); }
                        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); break; }
                        if(hasPendingSupplements())drainSupplements();
                    }
                    if(hasPendingSupplements())drainSupplements();ui.onPhase(null);
                    if (interrupted || Thread.currentThread().isInterrupted()) return out.exitTurn();
                    boolean stillBusy = backgroundChildrenBusy();
                    drainControlNotices();
                    out.lengthContinuationHint = stillBusy
                            ? "[系统等待] 后台子Agent仍未全部返回（等待已超过 60 秒），它们可以继续运行。先处理最新补充，"
                                + "只汇总已经返回的子结果，不要等待或重跑慢子任务。"
                            : "[系统等待] 后台子Agent已全部返回，结果已附在对话里。"
                                + "请核对后用 AgentControl review(childId,note) 复核，再继续当前目标；"
                                + "未复核的子结果不能当作已完成。";
                    continuationFact(stopProgress,StopGate.visibleCandidate(response.content.toString()),ProgressFact.CHILD_PROGRESS,null);
                    return out.restartRound();
                }
                // §2.6：token 预算后移至门禁与 Stop Hook 之后（第 8 步）——门禁要求继续时
                // 直接续跑，不触发预算续写；旧顺序（门禁前预算先裁决）已废止
                String candidate=response.content.toString();
                long stopRevision=session.taskState.revision();
                StopGate.Snapshot snapshot=stopSnapshot(candidate,stopReceipts,stopHistoricalEvidenceCount,reportFromIndex);
                StopGate.Decision decision=null;
                boolean remoteReview=false;
                com.google.gson.JsonArray uncertainSteps=snapshot.uncertainSteps;
                boolean knownFailedStep=uncertainSteps.size()>0
                        && !ReliabilityService.hasUnobservedOutcome(uncertainSteps);
                String visibleCandidate=StopGate.visibleCandidate(candidate);
                boolean isStopFinish=isNormalStopFinish(response.finish);
                boolean turnHasWork=hasRealWorkReceipt(stopReceipts);
                boolean turnHasSuccessfulWork=hasSuccessfulRealWorkReceipt(stopReceipts);
                // 2026-12-17 审计 P1-1：能算数的只有「当前修订」的证据（StopGate.provesCurrentRevision）——本回合里修订号较旧的
                // 成功回执、旧修订留下的变更回执，都不能再让不经核验的直接交付放行；三条路（这里、核验后的 qualifyingReceipt、
                // hasSuccessfulMutation）用的是同一套判定
                boolean turnHasApplicableWork=snapshot.hasApplicableSuccessfulWork(stopReceipts);
                boolean hasMutationEvidence=!snapshot.localProof.isEmpty()
                        ||snapshot.hasSuccessfulMutation()
                        ||taskHasCurrentRevisionEvidence(stopRevision,true);
                boolean actionAlreadyEvidenced=turnHasApplicableWork
                        ||!snapshot.localProof.isEmpty()
                        ||snapshot.hasSuccessfulMutation()
                        ||taskHasCurrentRevisionEvidence(stopRevision,false);
                // 2026-12-17 审计修复第三批（开发说明 §10.3 第 4–6 步）：用户点名要的交付物（文件、测试）还没有证据、或者说好了分几部分的回答还不够数，
                // 不经核验的直接交付不放行——没过不是「继续」的理由，往下交给核验器按语义核对（它拿得到逐项清单）。判定只有一份：StopGate.Snapshot#deliverablesSatisfied
                boolean deliverablesMet=snapshot.deliverablesSatisfied(visibleCandidate);
                boolean completionEvidenceReady=!snapshot.contract.action
                        ||(snapshot.contract.mutation?hasMutationEvidence:actionAlreadyEvidenced);
                boolean prematureMidRunNarration=ReplyHeuristics.hasExplicitImmediateHandoff(visibleCandidate)
                        ||(!turnHasWork && looksLikeInterimAnswer(visibleCandidate))
                        ||(snapshot.contract.action && looksLikeInterimAnswer(visibleCandidate));
                boolean childDeliveryConfirmed=snapshot.reviewedChildren==0
                        ||hasTaskCompleteMarker(candidate)
                        ||(turnHasSuccessfulWork && ReplyHeuristics.hasExplicitDeliveryConfirmation(visibleCandidate));
                p0TurnReceipts=stopReceipts;p0IsStopFinish=isStopFinish;
                p0PrematureMidRunNarration=prematureMidRunNarration;p0ChildDeliveryConfirmed=childDeliveryConfirmed;
                boolean directModeAnswer=isStopFinish
                        && !prematureMidRunNarration
                        && !looksLikeInterruptedReply(visibleCandidate)
                        && !ReplyHeuristics.looksLikeUnconfirmedOutcome(visibleCandidate)
                        && snapshot.blocking.isEmpty()
                        && snapshot.outputArtifactProblem.isEmpty()
                        && !ReliabilityService.hasUnobservedOutcome(uncertainSteps)
                        && childDeliveryConfirmed
                        && !hasConcreteHumanDependency(visibleCandidate,snapshot.blocking);
                if((executionMode==ExecutionMode.PLAN
                        ||executionMode==ExecutionMode.NORMAL && completionEvidenceReady && deliverablesMet)
                        && directModeAnswer) {
                    if(executionMode==ExecutionMode.NORMAL&&snapshot.contract.mutation
                            &&snapshot.localProof.isEmpty()) {
                        remoteReview=true;
                        decision=evaluateStop(snapshot);
                    } else {
                        decision=StopGate.Decision.unknown(snapshot,
                                executionMode==ExecutionMode.PLAN?"计划模式已提交可评审计划"
                                        :snapshot.contract.mutation?"本轮已有成功变更证据，最终答复直接交付":"普通问答已形成直接回答");
                        decision.status="completed";decision.kind="answer";
                        decision.source=executionMode==ExecutionMode.PLAN?"plan_mode":"normal_answer";decision.valid=true;
                        decision.evidence.add("reply");
                    }
                }
                if(decision==null && (looksLikeUserBlock(visibleCandidate)
                        ||hasConcreteHumanDependency(visibleCandidate,snapshot.blocking))) {
                    decision=StopGate.Decision.unknown(snapshot,
                            "回复明确要求用户提供资料、权限或选择后才能继续");
                    decision.status="waiting_user";
                    decision.kind=snapshot.contract.action?"task":"answer";
                    decision.source="local_user_dependency";
                    decision.waitKind=ReplyHeuristics.humanDependencyKind(visibleCandidate);   // WP21：出口记录据此细分（缺资料 / 缺权限 / 要选择）
                    decision.nextStep="等待用户补齐所缺资料、权限或选择";
                    decision.valid=true;
                }
                else if(decision==null && uncertainSteps.size()>0 && !knownFailedStep
                        && snapshot.contract.mutation && !executionMode.requiresCompletionReview()){
                    String detail=ReliabilityService.unresolvedSummary(uncertainSteps);
                    // No trustworthy completion receipt: preserve the checkpoint and do
                    // not risk repeating an operation whose side effects are unknown.
                    decision=StopGate.Decision.unknown(snapshot,"工具步骤执行结果不可读取，需要核对文件或外部副作用："+detail
                            +"。核对后用 AgentControl verify_step(stepId,note) 登记结论即可解除，不要重跑原操作");
                    decision.status="waiting_user";decision.source="local_block";decision.valid=true;
                    decision.waitKind="side_effect";   // WP21：等的是「核对副作用」，不是缺资料
                }
                else if(decision==null) {
                    String visible=StopGate.visibleCandidate(candidate);
                    if(!knownFailedStep && !looksLikeUserBlock(visible)
                            && !hasConcreteHumanDependency(visible,snapshot.blocking)) {
                        decision=StopGate.localBlock(snapshot);
                        if(decision==null && !executionMode.requiresCompletionReview()
                                && snapshot.contract.mutation && snapshot.localProof.isEmpty()
                                && !turnHasWork
                                && looksLikeInterimAnswer(visible)) {
                            decision=StopGate.Decision.unknown(snapshot,
                                    "目标要求文件或程序产出，但整轮没有任何成功工具执行，且回复只是执行计划");
                            decision.status="continue";decision.source="local_block";decision.valid=true;
                            decision.nextStep="执行完成目标所需的实际动作，并用真实工具结果、测试、构建或文件回执验证；只说明计划不算完成";
                        }
                    }
                    if(decision==null && uncertainSteps.size()==0 && isStopFinish)
                        decision=StopGate.locallyCompleted(snapshot,snapshot.localProof);
                    if(decision==null)decision=stopMemo.reuse(snapshot);
                    boolean suspiciousReply=prematureMidRunNarration
                            ||looksLikeInterruptedReply(visibleCandidate)
                            ||ReplyHeuristics.looksLikeUnconfirmedOutcome(visibleCandidate);
                    boolean reviewSuspicious=suspiciousReply
                            && !ReplyHeuristics.hasExplicitImmediateHandoff(visibleCandidate)
                            && (snapshot.contract.mutation||!turnHasWork);
                    boolean needsChildSemanticReview=snapshot.reviewedChildren>0 && !childDeliveryConfirmed;
                    // 回复自己说还有下一步、且没有别的东西要核（副作用不明 / 子任务未确认 / 控制面缺项 / 回复本身可疑）：
                    // 结论只可能是“继续”，不必花一次核验请求。普通模式也做完成核验后，这一类停点仍走本地续接
                    boolean selfEvidentHandoff=(looksLikeInterimAnswer(visibleCandidate)
                            ||ReplyHeuristics.hasExplicitImmediateHandoff(visibleCandidate))
                            && !looksLikeUserBlock(visibleCandidate) && uncertainSteps.size()==0
                            && !needsChildSemanticReview && snapshot.blocking.isEmpty() && !reviewSuspicious;
                    if(decision==null && ((executionMode.requiresCompletionReview()&&!selfEvidentHandoff)
                            ||reviewSuspicious||needsChildSemanticReview)) {
                        remoteReview=true;
                        decision=evaluateStop(snapshot);
                    }
                    if(decision==null && !snapshot.blocking.isEmpty()
                            && !looksLikeUserBlock(visible)
                            && !hasConcreteHumanDependency(visible,snapshot.blocking)) {
                        decision=StopGate.localBlock(snapshot);
                    }
                    if(decision==null && executionMode==ExecutionMode.NORMAL && isStopFinish
                            && !suspiciousReply
                            && childDeliveryConfirmed
                            && snapshot.blocking.isEmpty()
                            && snapshot.outputArtifactProblem.isEmpty()
                            && !ReliabilityService.hasUnobservedOutcome(uncertainSteps)
                            && completionEvidenceReady) {
                        decision=StopGate.Decision.unknown(snapshot,"当前目标已完成交付");
                        decision.status="completed";
                        decision.kind=snapshot.contract.action?"task":"answer";
                        decision.source="normal_answer";
                        decision.valid=true;
                        decision.evidence.add("reply");
                    }
                }
                if(decision==null) {
                    String incompleteReason=looksLikeInterruptedReply(visibleCandidate)
                            ? "上次回复在句子或代码块中途截断，尚未完整输出"
                            : ReplyHeuristics.hasExplicitImmediateHandoff(visibleCandidate)
                            ? "当前回复声明了下一步具体操作，但尚未发出对应工具调用"
                            : snapshot.contract.action
                            ? "当前回复仍未落实可核验的下一步动作"
                            : "当前回复仍在描述下一步，尚未给出用户所需回答";
                    decision=StopGate.Decision.unknown(snapshot,incompleteReason);
                    decision.status="continue";
                    decision.kind=snapshot.contract.action?"task":"answer";
                    decision.source="local_incomplete";
                    decision.nextStep=looksLikeInterruptedReply(visibleCandidate)
                            ? "紧接上次截断位置补齐剩余内容，不要重复已输出段落"
                            : snapshot.contract.action || ReplyHeuristics.hasExplicitImmediateHandoff(visibleCandidate)
                            ? "立即发出完成该步骤所需的真实工具调用；若全部工作确已做完，请直接给出最终交付总结而不要再写‘现在登记/接下来执行’"
                            : "直接给出问题的最终回答；不要继续描述准备做什么";
                    decision.valid=true;
                }
                boolean needsConcreteQuestion=false;
                // A reviewer cannot invent a human dependency to end an unfinished turn.
                // Known uncertain side effects remain a real blocker; otherwise require
                // the candidate to identify missing material, permission or a user choice.
                if("waiting_user".equals(decision.status) && decision.valid
                         && uncertainSteps.size()==0 && !hasConcreteHumanDependency(StopGate.visibleCandidate(candidate),snapshot.blocking)) {
                    decision.status="continue";
                    decision.kind=snapshot.contract.action?"task":decision.kind;
                    decision.reason="结束核验要求等待用户，但回复未指出具体需要用户提供的资料、权限或选择";
                    decision.nextStep="继续当前目标；若确需用户参与，立即调用AskUserQuestion或明确向用户提出具体问题，不能以笼统等待结束";
                    needsConcreteQuestion=true;
                }
                // A stop reviewer can mistake a failed receipt or incomplete acceptance
                // check for a request for human input. An explicit next action in the
                // candidate is a contradiction unless the candidate actually asks for
                // information/authorization. Let the bounded continuation loop try it.
                if(("waiting_user".equals(decision.status)||"unknown".equals(decision.status)) && decision.valid
                        && !ReliabilityService.hasUnobservedOutcome(uncertainSteps)
                        // 普通模式也持续到完成（“做到底”是默认行为，不再有护航开关）：候选回复还有明确步骤就继续
                        && looksLikeInterimAnswer(StopGate.visibleCandidate(candidate))
                         && !looksLikeUserBlock(StopGate.visibleCandidate(candidate))) {
                    decision.status="continue";
                    decision.kind="task";
                    decision.nextStep="落实候选回复中的下一项已授权工作；不要重复已成功或结果不明的写入步骤";
                    decision.reason="候选回复仍有明确执行步骤，未提出必须由用户提供的资料或授权";
                }
                if(interrupted || Thread.currentThread().isInterrupted()) return out.exitTurn();
                if (hasPendingSupplements() || !snapshot.id.equals(session.taskState.id)
                        || stopRevision!=session.taskState.revision()
                        || remoteReview&&!snapshot.sameFacts(stopSnapshot(candidate,stopReceipts,stopHistoricalEvidenceCount,reportFromIndex))) {
                    drainSupplements();
                    out.lengthContinuationHint="[系统结束检查] 核验期间目标/补充/证据发生变化，旧审批已作废。重新核对最新要求。";
                    continuationFact(stopProgress,StopGate.visibleCandidate(candidate),null,null);
                    return out.restartRound();
                }
                if(interrupted || Thread.currentThread().isInterrupted()) return out.exitTurn();
                stopMemo.remember(snapshot,decision);
                out.lastDecision=decision;   // WP21：这一轮的出口记录从这里取来源、快照版本和证据引用
                if(!"completed".equals(decision.status))session.taskState.recordStop(decision);
                DiagnosticLog.info("stop-gate","scope=root status="+decision.status+" source="+decision.source+" reason="+decision.reason);
                // W18 时间轴：判定理由进 trace，只做记录。判「继续」的那一个等记下续接依据之后再记（WP21 §10.6，见下）
                if(!"continue".equals(decision.status)) ui.onStopDecision(decision);
                if(decision.valid) out.reviewFormatRecoveries=0;
                if("unknown".equals(decision.status)&&decision.recoverableReviewFailure
                        && out.reviewFormatRecoveries<REVIEW_FORMAT_RECOVERIES) {
                    out.reviewFormatRecoveries++;
                    boolean interim=looksLikeInterimAnswer(response.content.toString());
                    if(interim&&!out.stallCompressionAttempted) {
                        out.stallCompressionAttempted=true;
                        compressStalledLongContext();
                    }
                    out.nextRequestCompact=true;
                    out.nextRequestForAction=interim&&(!stopReceipts.isEmpty()||hasStructuredWork());
                    out.nextRequestWithoutThinking=!out.nextRequestForAction;
                    out.lengthContinuationHint="[系统结束核验格式故障] 独立核验器没有返回合法结果，不能据此认定任务完成。"
                            +"只处理当前目标和最新用户补充，保留已完成证据；不要复述计划。"
                            +"如仍有可执行步骤，立即调用一个现有授权工具落实下一步；如已真正交付，请简洁给出可核对的最终结果。"
                            +"如必须等待用户资料或授权，明确说明缺项，不得擅自重跑可能已执行的操作。";
                    ui.onWarning("结束核验格式故障，正在保持当前任务并恢复执行（第 "
                            +out.reviewFormatRecoveries+" 次）；不会误标记完成");
                    continuationFact(stopProgress,StopGate.visibleCandidate(response.content.toString()),ProgressFact.REVIEWER_RECOVERY,null);
                    persistSession();
                    return out.restartRound();
                }
                // WP21 §10.4「Reviewer 故障」：核验器格式 / 网络故障，有界恢复之后仍然没有结论。纯回答——没有要执行的操作、
                // 没有产物要求、本轮只跑过只读工具——可以直接按本地回答完成：没有任何副作用需要兜底，卡在这里只会让用户
                // 对一个已经答完的问题反复点「继续」。有操作 / 产物 / 动过文件的目标不走这里，保持 review_unknown，绝不凭故障放行
                if("unknown".equals(decision.status)&&(decision.recoverableReviewFailure||decision.reviewUnavailable)
                        &&StopGate.pureAnswerMayCompleteLocally(snapshot,visibleCandidate,stopReceipts,prematureMidRunNarration,childDeliveryConfirmed)) {
                    decision.status="completed";decision.kind="answer";decision.valid=true;decision.source="local_answer_fallback";
                    decision.reason="核验器没能给出结论（"+(decision.recoverableReviewFailure?"返回格式不合法":"请求超时或网络故障")
                            +"）；这是纯回答、本轮没有执行任何操作，按本地回答完成";
                    decision.nextStep="";decision.evidence.clear();decision.evidence.add("reply");
                    ui.onStopDecision(decision);
                    ui.onWarning("结束核验没能给出结论；本轮是纯回答、没有执行任何操作，按已回答处理。需要确认时重新核验即可，不会重放操作");
                }
                if("waiting_user".equals(decision.status)||"unknown".equals(decision.status)) {
                    out.taskCompleted=false;
                    out.exitReason=("waiting_user".equals(decision.status)?"等待用户资料/授权/选择："
                            :"结束核验无法确认：工作可能已经做完，但完成无法确认（")+decision.reason
                            +("waiting_user".equals(decision.status)?"":"）；只重新核验已有交付，不重放已成功的操作");
                    out.exitCode="waiting_user".equals(decision.status)?"waiting_user":"review_unknown";
                    ui.onWarning("任务尚未完成/交付未确认，"+("waiting_user".equals(decision.status)?"等待用户补充或授权"
                                    :"结束核验无法确认：工作可能已经做完，但完成无法确认；重新核验交付即可，不会重放已成功的操作")
                            +"："+decision.reason+"；已保留断点，不自动发送后续队列。");
                    return out.exitTurn();
                }
                if("continue".equals(decision.status)) {
                    stopProgress.observeBlockingState(snapshot.blocking);
                    int denied=stopProgress.deny();decision.noProgress=denied;
                    int limit=hasTaskCompleteMarker(candidate)||"unchanged_review".equals(decision.source)
                            ?StopGate.COMPLETION_CONFLICT_LIMIT:StopGate.NO_PROGRESS_LIMIT;
                    if(denied>limit) {
                        out.taskCompleted=false;
                        out.exitReason="无实质进展的收尾预算已用尽："+decision.reason;
                        out.exitCode="no_progress";
                        decision.evidenceVersion=stopProgress.revision();
                        ui.onStopDecision(decision);
                        ui.onError("任务尚未完成/交付尚未确认："+decision.reason+"。无实质进展的收尾预算已用尽，停止自动续接；断点已保留，未标记为完成。");
                        return out.exitTurn();
                    }
                    if(denied>=ACTION_RECOVERY_AFTER&&looksLikeInterimAnswer(response.content.toString())) {
                        if(!out.stallCompressionAttempted) {
                            out.stallCompressionAttempted=true;
                            compressStalledLongContext();
                        }
                        out.nextRequestCompact=true;
                    }
                    out.lengthContinuationHint="[系统统一结束检查] 当前目标尚未交付："+decision.reason+"。下一步："+decision.nextStep
                            +("task".equals(decision.kind)?"。立即调用现有授权工具落实缺项；已完成步骤不能重跑，不得扩大用户范围。"
                             +"若已有当前版本的有效证据，直接引用，不要重新读取、重跑测试、重新登记或扩大验收范围。"
                             +"必须等待人的资料/授权才调用AskUserQuestion；status只是查询。"
                            :"。补足用户要求的回答，已交付的段落不要重写；不能为了结束检查增加文件操作或新的工作范围，缺少必要信息请明确询问用户。");
                    if(needsConcreteQuestion) out.lengthContinuationHint += " 如果确需人类输入，本次就提出可回答的具体问题；不能只说‘需要提问/等待用户’。";
                    out.nextRequestForAction="task".equals(decision.kind)
                            && (knownFailedStep||denied>=ACTION_RECOVERY_AFTER||needsConcreteQuestion);
                    out.nextRequestWithoutThinking=denied>=ACTION_RECOVERY_AFTER&&"answer".equals(decision.kind);
                    if(!"unchanged_review".equals(decision.source))
                        ui.onWarning("阶段性回复/最终交付尚未确认（无进展 "+denied+" 次）："+decision.reason);
                    // WP21 §10.6：这次「继续」靠的是什么新事实，记在判定上（轨迹的 stop 事件看得到）和本回合的进展账里
                    decision.continueReason=continuationFact(stopProgress,visibleCandidate,null,null);
                    decision.evidenceVersion=stopProgress.revision();
                    ui.onStopDecision(decision);
                    persistSession();
                    return out.restartRound();
                }
                if(!scheduledTurn&&sessionHooks.matches("before_complete","",new JsonObject())) {
                    JsonObject hookReport=sessionHooks.run("before_complete","",new JsonObject(),hookMetadata());
                    boolean unchanged=snapshot.sameFacts(stopSnapshot(candidate,stopReceipts,stopHistoricalEvidenceCount,reportFromIndex));
                    if(!ToolInvocationPipeline.passed(hookReport)||!unchanged) {
                        StopGate.Decision rejected=StopGate.Decision.unknown(snapshot,"结束Hook失败或修改了验收证据，未标记完成");
                        rejected.source="completion_hook";session.taskState.recordStop(rejected);
                        // WP21 §10.4：和 Stop Hook 共用续接预算——同一份证据上两层合计最多 3 次、自己这一层最多 2 次（原有口径）；
                        // 只有真实新证据出现才重新评估，同一个理由重复出现不刷新
                        if(!stopProgress.hooks().allow(HookContinuationBudget.BEFORE_COMPLETE,hookReport.toString(),stopProgress.revision())) {
                            out.exitCode="hook_failed";
                            out.exitReason=rejected.reason+"（同一份证据上完成 Hook 已阻断 "+stopProgress.hooks().continuations()
                                    +" 次，停止自动续跑）";
                            return out.exitTurn();
                        }
                        out.lengthContinuationHint="[系统结束Hook] 真实校验未通过或证据改变，只修复当前目标，不重放已成功操作："+hookReport;
                        ui.onWarning("结束Hook未通过，继续处理缺项；未标记完成（Hook 续跑 "+stopProgress.hooks().continuations()
                                +"/"+HookContinuationBudget.MAX_CONTINUATIONS+"）");
                        continuationFact(stopProgress,visibleCandidate,null,hookReport.toString());
                        return out.restartRound();
                    }
                }
                // §2.6 第 7 步：Stop Hook（CC 语义）——仅 StopGate 允许结束后执行；阻断=续跑补缺
                // （有界：无进展预算封顶后按 stop_hook 暂停，不伪造 success）；超时/畸形按 §4.7
                // ask 语义收紧为阻断续跑，不得默认 continue
                if(!scheduledTurn&&ccHookSystem.enabled()
                        &&ccHookSystem.matches(com.minion.core.hooks.HookSystem.STOP,"")) {
                    com.google.gson.JsonObject stopPayload=new com.google.gson.JsonObject();
                    stopPayload.addProperty("stop_reason","completed");
                    stopPayload.addProperty("reason",decision.reason==null?"":decision.reason);
                    com.minion.core.hooks.HookSystem.Outcome stopHook;
                    try { stopHook=ccHookSystem.run(com.minion.core.hooks.HookSystem.STOP,"",stopPayload); }
                    catch(InterruptedException stopInterrupted) { Thread.currentThread().interrupt(); return out.exitTurn(); }
                    if(stopHook.blocked||stopHook.ask) {
                        int denied=stopProgress.deny();
                        // 无进展上限照旧（和门禁的「继续」共用）；WP21 §10.4 之外再过一道和 before_complete 共用的 Hook 续跑预算
                        if(denied>StopGate.NO_PROGRESS_LIMIT
                                ||!stopProgress.hooks().allow(HookContinuationBudget.STOP,stopHook.reason,stopProgress.revision())) {
                            out.taskCompleted=false;
                            out.exitCode="stop_hook";
                            out.exitReason="Stop Hook 连续阻断（"+denied+" 次）："+stopHook.reason;
                            ui.onWarning("Stop Hook 持续阻断，任务保持未完成；请检查 Hook 或继续对话推进");
                            return out.exitTurn();
                        }
                        out.lengthContinuationHint="[Stop Hook] "+(stopHook.reason==null?"阻断":stopHook.reason)
                                +"。只补当前目标缺项，不重放已成功操作；完成后自然结束。";
                        if(stopHook.systemMessage!=null) ui.onWarning(stopHook.systemMessage);
                        continuationFact(stopProgress,visibleCandidate,null,stopHook.reason);
                        DiagnosticLog.info("stop-gate","stop-hook blocked, continue #"+denied);
                        persistSession();
                        return out.restartRound();
                    }
                }
                // §2.6 第 8 步：Token 预算——门禁与 Stop Hook 全部放行后的最后裁决；仅用户显式
                // 给出预算时生效（无预算=V68 零影响）。未达 90% 注入 meta 提醒续写；达 90%/
                // 收益递减（连续两轮增量 <500 且已续写 ≥3）放行完成；不得借预算绕过未完成任务
                if (turnTokenBudget != null && budgetNudgeWanted()) {
                    continuationFact(stopProgress,StopGate.visibleCandidate(response.content.toString()),null,null);
                    persistSession();
                    return out.restartRound();
                }
                synchronized(session.pendingSupplements) {
                    if(!session.pendingSupplements.isEmpty()||!snapshot.id.equals(session.taskState.id)
                            ||stopRevision!=session.taskState.revision()||interrupted||Thread.currentThread().isInterrupted()) {
                        out.lengthContinuationHint="[系统结束检查] 用户新增补充使完成审批失效，先处理补充。";
                    } else {
                        out.taskCompleted="task".equals(decision.kind)||hasTaskCompleteMarker(response.content.toString());
                        out.approved=decision;   // WP21：放行记在出口上；lastTurnSucceeded 由收尾时的 TerminalDecision 推导
                        session.taskState.recordStop(decision);
                        session.taskState.progress(response.content.toString());
                    }
                }
                if(out.approved==null) {if(interrupted||Thread.currentThread().isInterrupted())return out.exitTurn();drainSupplements();continuationFact(stopProgress,visibleCandidate,null,null);return out.restartRound();}
                DiagnosticLog.info("agent-exit","reason=stop_gate_approved finish="+response.finish+" toolRounds="+rounds);
                return out.exitTurn();
    }

    /** 回合收尾（路线图 T14，原 runTurn 主循环之后的直线代码）：中断清洗、完成时间、任务状态落账、
     *  TaskCompleted / StopFailure 通知、最终回复引用的产物采纳、执行记录与统计行。
     *  WP21：所有出口路径在这里归成一份 {@link TerminalDecision}，通知在出口记录落盘之后才发。 */
    private void finishTurn(boolean taskCompleted, String exitCode, String exitReason, int rounds, long start,
            int reportFromIndex, List<String> reportTools, String reportSessionId, String reportTaskId,
            ToolOwner finalReferenceOwner, String finalReferenceText, java.nio.file.Path finalReferenceCwd,
            boolean automatic, StopGate.Decision lastDecision, StopGate.Decision approved, int hookContinuations,
            ProgressFact.Ledger facts) {
        if (interrupted) {
            exitReason="用户主动中断；恢复前请核对可能执行的工具副作用";
            exitCode="interrupted";
            DiagnosticLog.info("agent-exit", "reason=explicit_interrupt task=" + session.taskState.id);
            ui.onWarning("本轮已被中断");
            scrubHalfTurn(); // 兜底：任何中断退出路径（含工具阶段）的 toolCalls 半轮残留清洗
        }
        // WP21 §10.2：所有出口路径（门禁放行、等用户、核验不出结论、无进展、Hook、额度、轮数上限、中断、异常……）
        // 在这里归成一份 TerminalDecision。lastTurnSucceeded 由它推导——只有 completed 算成功，不再各路径独立赋值
        TerminalDecision.End end = turnEnd(exitCode, exitReason, lastDecision, approved, hookContinuations, facts);
        lastTurnSucceeded = TerminalDecision.resolve(end).completed();
        // 所有退出路径的兜底落盘：正常结束 / 轮数上限 / 错误 / 中断 / 异常
        if (taskCompleted && lastTurnSucceeded && !interrupted) {
            appendCompletionTime(java.time.Clock.systemUTC());
        }
        if(!lastTurnSucceeded && exitCode==null) exitCode="unclassified";
        // §2.6：Stop Hook 已移入回合内裁决级联（StopGate 放行后、预算前，阻断=续跑补缺），
        // 不再在退出路径事后执行（旧事后块只标记失败、无法续跑，已废止）
        lastTurnToolRounds=rounds;
        session.taskState.finish(lastTurnSucceeded,exitReason,exitCode);
        // round_limit 出口记下「会不会自动续接」：以 finish 之后的状态为准（自动续接还要界面侧的队列、补充等条件都成立）
        end.exitCode=exitCode;
        if("round_limit".equals(exitCode)) end.autoResumeAllowed=session.taskState.canAutomaticallyContinue();
        TerminalDecision terminal=TerminalDecision.resolve(end);
        synchronized (session.taskState) { session.taskState.terminalDecision=terminal; }
        DiagnosticLog.info("agent-exit","task="+session.taskState.id+" state="+session.taskState.status
                +" pauseCode="+(session.taskState.pauseCode==null?"none":session.taskState.pauseCode)
                +" terminal="+terminal.terminalState+"/"+terminal.reasonCode+" resume="+terminal.resumePolicy
                +" source="+terminal.decisionSource
                +" toolRounds="+rounds+" autoContinuations="+session.taskState.automaticContinuations);
        ui.onTerminalDecision(terminal);   // WP21 §10.6：出口记录进轨迹（只记摘要，不记正文）
        if(finalReferenceOwner!=null && !finalReferenceOwner.sessionChanged(this)) {
            adoptArtifacts(finalReferenceOwner, new GeneratedArtifactCollector(this::evidencePathAllowed).references(
                    finalReferenceText,finalReferenceCwd,finalReferenceOwner.taskId,finalReferenceOwner.revision));
        }
        extractTurnMemoryCandidates(taskCompleted, rounds, automatic, start, reportTaskId);
        if(taskCompleted&&lastTurnSucceeded){
            String episodeSummary=finalReferenceText;
            if(episodeSummary==null||episodeSummary.trim().isEmpty()){
                for(int i=session.messages.size()-1;i>=0;i--){
                    Message message=session.messages.get(i);
                    if(message.role==Message.Role.ASSISTANT&&message.content!=null
                            &&!message.content.trim().isEmpty()){episodeSummary=message.content;break;}
                }
            }
            try{if(episodeMemoryEnabled)new com.minion.core.context.EpisodeStore(
                    java.nio.file.Paths.get(workspace.workDir())).record(session,episodeSummary);}
            catch(Exception failed){com.minion.core.diagnostics.DiagnosticLog.warn(
                    "episode","情景记忆写入失败: "+failed.getMessage());}
        }
        persistSession();
        if (!reportTools.isEmpty() && java.util.Objects.equals(reportSessionId,session.id)
                && java.util.Objects.equals(reportTaskId,session.taskState.id)) {
            try {
                ToolOwner reportOwner=new ToolOwner(this);
                java.nio.file.Path report=TaskReportWriter.write(workspace,session,reportFromIndex,
                        reportTools,taskCompleted && lastTurnSucceeded,System.currentTimeMillis()-start);
                GeneratedArtifact record=new GeneratedArtifactCollector(this::evidencePathAllowed)
                        .executionRecord(report,reportOwner.taskId,reportOwner.revision);
                GeneratedArtifact registered=null;
                synchronized(session.taskState) {
                    // Even a stopped turn retains its execution record, but never in a newer task/session.
                    synchronized(artifactFence) {
                        if(reportOwner.matches(this)) registered=session.registerArtifact(record);
                    }
                }
                persistSession();
            } catch (Exception e) {
                ui.onWarning("生成任务执行记录失败: "+e.getMessage());
            }
        }
        // WP21 §10.3 第 9 步：出口记录先落盘，再发 TaskCompleted / StopFailure。以前通知发在落盘之前——
        // 通知发出后、落盘前进程退出，重启后任务并不是 completed，下一次完成会再通知一遍。
        // 执行记录仍在通知之前写完（和以前的顺序一样：有的完成 Hook 会去找执行记录文件）
        boolean persisted=persistBeforeNotifying(terminal);
        notifyEndHooks(terminal,exitReason,persisted);
        // 每轮结束统计行（置于 scrubHalfTurn/persistSession 之后：中断路径的 ctx 估算是清洗半轮后的准确值）
        long elapsed = System.currentTimeMillis() - start;
        int currentCtx = contextManager != null
                ? contextManager.estimate(session.messages)
                : TokenCounter.estimateMessages(session.messages);
        int maxCtx = contextManager != null ? contextManager.maxTokens() : 0;
        ui.onStatsLine(StatsLine.format(session.usage, elapsed, currentCtx, maxCtx));
        ui.onContextStats(currentCtx, maxCtx); // 轮次结束兜底推送（含中断/异常路径）
        exportDeliverablesAtTurnEnd();
    }

    /** P2-2：回合收尾把新记的交付物摘要清单写到工作区 deliverables/（开关默认关）；写不了只提醒，不影响收尾。 */
    private void exportDeliverablesAtTurnEnd() {
        try {
            if (workspace == null || !deliverableManifestEnabled()) return;
            com.minion.core.context.SessionDeliverables deliverables = session.existingDeliverables();
            if (deliverables == null || deliverables.freshSinceExport() <= 0) return;
            deliverables.exportTo();
        } catch (java.io.IOException failed) {
            ui.onWarning("交付物摘要清单没能写到工作区 deliverables/ 目录: " + failed.getMessage());
        }
    }

    void extractTurnMemoryCandidates(boolean taskCompleted, int rounds, boolean automatic,
                                             long turnStartedAt, String taskId) { turnDriver.extractTurnMemoryCandidates(taskCompleted, rounds, automatic, turnStartedAt, taskId); }

    /** 这一轮怎么结束的原始事实（WP21）：只收集，不裁决 */
    private TerminalDecision.End turnEnd(String exitCode, String exitReason, StopGate.Decision lastDecision,
            StopGate.Decision approved, int hookContinuations, ProgressFact.Ledger facts) {
        TerminalDecision.End end=new TerminalDecision.End();
        end.taskId=session.taskState.id;
        end.revision=session.taskState.revision();
        end.turnId=Long.toString(session.taskState.turnStartedAt);
        end.exitCode=exitCode;
        end.exitReason=exitReason;
        end.lastDecision=lastDecision;
        end.approved=approved;
        end.interrupted=interrupted;
        end.hookContinuationCount=hookContinuations;
        // WP21 §10.6：这一回合每一次续接靠的是什么（进展版本 + 各类原因的次数）
        if(facts!=null){end.progressVersion=facts.version();end.continueReasons=facts.summary();}
        if(runBudget.limited()){refreshTaskBudgetUsage();end.budgetRemaining=runBudget.remaining();}
        return end;
    }

    /** 收尾落盘，并说明这次有没有真的写进去（没有配置会话库时无盘可写，算写进去了）。
     *  落盘之前先给出口记录盖上时刻，盘上那一行自己就带着；没写进去就撤掉——内存里的记录不能说自己落过盘 */
    private boolean persistBeforeNotifying(TerminalDecision terminal) {
        terminal.persistedAt = store == null ? null : System.currentTimeMillis();
        try { sessionLifecycle.persistSessionOrThrow(); return true; }
        catch (java.io.IOException | RuntimeException failed) {
            terminal.persistedAt = null;
            DiagnosticLog.warn("agent-exit","persist-failed problem="+failed.getMessage());
            ui.onWarning("会话落盘失败: "+failed.getMessage());
            return false;
        }
    }

    /**
     * TaskCompleted（completed 落盘之后才发）/ StopFailure（其余所有出口）。负载除原有的 task_id / exit_code / reason 外，
     * 带统一出口记录（terminal_state / reason_code / resume_policy / next_action…）：等用户、额度用尽、无进展
     * 仍然走 StopFailure 这个事件，但负载里说得出差别，不再和失败混在一起。
     */
    private void notifyEndHooks(TerminalDecision terminal, String exitReason, boolean persisted) {
        com.google.gson.JsonObject p=terminal.payload();
        if(!p.has("exit_code")) p.addProperty("exit_code","");
        p.addProperty("reason",exitReason==null?"":exitReason);
        if(terminal.completed()) {
            if(persisted) notifyHook(com.minion.core.hooks.HookSystem.TASK_COMPLETED,p);
            else ui.onWarning("任务已完成，但会话没能写盘：没有发出 TaskCompleted 通知；请检查磁盘后核对这次任务的状态");
        } else notifyHook(com.minion.core.hooks.HookSystem.STOP_FAILURE,p);
    }

    /** 这一轮的统一出口记录（WP21 §10.2）；这一轮还没结束时是上一轮的 */
    public TerminalDecision terminalDecision() { return session.taskState.terminalDecision(); }

    /**
     * WP21 §10.5：根任务额度用到 80% 就提前说——哪几项越线、当前根任务是什么、用完之后会怎样，不要等停下来才给一句失败。
     * 每次根任务运行只提示一次（用户发消息续跑后额度重开，会再提示）；越线的项随时更新到任务状态里给任务面板显示。
     * 模型和工具都改不了额度，这里只是把宿主的数字说出来。
     */
    void warnWhenBudgetNearsLimit() {
        String crossed = runBudget.nearingLimit(AgentRunBudget.NEARING_LIMIT);
        session.taskState.budgetNotice = crossed;
        if (crossed == null || !runBudget.markNearingNotified()) return;
        ui.onWarning("根任务额度已用到 80%：" + crossed + "。当前根任务：" + firstLine(session.taskState.objective)
                + "。用完后会保存断点并暂停（额度用尽），发一条消息确认后即可从断点继续；不会自动扩大额度。");
    }

    /** WP21 §10.6：这一次「继续」靠的是什么新事实——记进本回合的进展账并返回原因类别（判定、轨迹、出口记录都看得到） */
    private String continuationFact(StopGate.Progress progress, String candidate, String trigger, String hookReason) {
        return progress.facts().record(candidate, progress.revision(), session.taskState.revision(), trigger, hookReason);
    }

    String worktreeScopeNote() { return promptAssembler.worktreeScopeNote(); }

    static void appendRequestControl(List<Message> request,String control) { PromptAssembler.appendRequestControl(request, control); }

    /**
     * 这一轮开头那份稳定的系统提示词。内网浏览器方案 BR12：开关开着、工具表里有浏览器工具和 task 工具时，主 Agent 的后面多一段「派 browser 子 Agent」的规则
     * （条件不变时这一段字节稳定，不打提示缓存；子 Agent 的提示词走 buildSystemPrompt()，没有这一段）。
     * 拼在这里而不是写回 runTurn：那个方法有「不超过 250 行、只做编排」的约定（AgentLoopPhaseContractTest）——BR12 把那几行写进了 runTurn，撑到了 253 行，
     * 阶段 2 收尾的全量回归才查出来。
     */
    private String stableSystemPrompt() {
        String system = promptBuilder.buildStable();
        if (dispatchesBrowserSubagents()) system += PromptTemplates.browserDispatchSection();
        if (dispatchesComputerSubagents()) system += PromptTemplates.computerDispatchSection();
        return system;
    }

    private void runTurn(String input,List<ImagePart> images,boolean forceNewTask,boolean automatic) {
        boolean waitingFirstTask=session.taskState.objective==null;
        ExecutionMode executionMode = prepareTurn(waitingFirstTask, input, forceNewTask, automatic);
        if (executionMode == null) return;    // the journal write failed: this turn must not send a request
        long start = System.currentTimeMillis(); // 统计行：轮次耗时
        int reportFromIndex = session.messages.size();
        List<String> reportTools = new ArrayList<String>();
        final String reportSessionId=session.id, reportTaskId=session.taskState.id;
        ToolOwner finalReferenceOwner=null;
        String finalReferenceText=null;
        java.nio.file.Path finalReferenceCwd=null;
        int hookCompletionDenials = 0;
        boolean taskCompleted = false;
        String exitReason = null;
        String exitCode = null;
        if (!admitUserInput(waitingFirstTask, input, images, automatic)) return;    // the input could not be journaled
        int rounds = 0, retries = 0;
        int contextRecoveryAttempts = 0;
        boolean slowContextRecoveryAttempted = false;
        int lengthContinuationAttempts = 0;
        int interruptedStreamAttempts = 0;
        int malformedToolRecoveries = 0;
        int prematureStopRecoveries = 0;
        boolean noActionCompressionAttempted = false;
        String lengthContinuationHint = automatic ? takeContinuationHint() : null;
        boolean nextRequestWithoutThinking = false;
        boolean nextRequestForAction = false;
        int repetitionRecoveries = 0; // 本轮总预算；真实工具动作不重置，防止间歇循环无限续接。
        int reviewFormatRecoveries = 0;
        boolean stallCompressionAttempted = false;
        boolean nextRequestCompact = false;
        // 控制循环按累计而不是连续相同来数；出现真实业务工具即清零。
        final Map<String, Integer> controlSeen = new LinkedHashMap<String, Integer>();
        int suppressedControlLoops = 0;
        List<StopGate.Receipt> stopReceipts=new ArrayList<StopGate.Receipt>();
        ToolLoopDetector loopDetector=new ToolLoopDetector();com.minion.core.tools.system.SleepInhibitor.Lease sleepLease=null;
        StopGate.Progress stopProgress=new StopGate.Progress();StopGate.ReviewMemo stopMemo=new StopGate.ReviewMemo();
        final int stopHistoricalEvidenceCount=session.taskState.evidence.size();
        StopGate.Decision lastDecision=null, approved=null;   // WP21：最后一次门禁判定 / 被放行的判定，收尾时归成 TerminalDecision
        executionGuard.setReadOnlyTurn(executionMode.readOnlyTurn());
        try {
            while (!interrupted) {
                sleepLease=sleepLease(sleepLease,scheduledTurn,rounds,start);
                if(runtimeJobWait.isCancelled())runtimeJobWait=new RuntimeJobCancellation();
                drainSupplements();steerRoundBaseline=steerSignal.get();   // 排空之后才来的引导算「这一轮期间来的」，是引导打断的比对基准
                String jobProblem=awaitForegroundJobs();
                if(interrupted)break;
                if(runtimeJobWait.isCancelled())continue;
                if(jobProblem!=null){exitReason=jobProblem;exitCode="job_unknown";ui.onWarning(jobProblem);break;}
                refreshTaskBudgetUsage();warnWhenBudgetNearsLimit();
                String rootBudgetProblem=runBudget.exhaustedReason();
                if(rootBudgetProblem!=null){
                    exitReason=rootBudgetProblem+"；已暂停并保留当前证据，未标记完成，发一条新消息即可继续";
                    exitCode="task_budget";ui.onWarning(exitReason);break;
                }
                ContinuationBudget budget = session.taskState.continuationBudget;
                if (budget != null && budget.tokenLimit != null && budget.observedTokens() >= budget.tokenLimit) {
                    exitReason = "当前任务已达到用户配置的token预算，保留断点；尚未确认完成";
                    exitCode = "task_budget"; ui.onWarning(exitReason); break;
                }
                configureTaskContext();
                applyReasoningEffortOverride();   // 组合 A P0-2：/effort 的会话覆盖在本轮安全点生效（下一轮请求才带上新档位）
                retireOutdatedCoordination();   // 用户补充让修订号变了：旧分工立刻停止，不等模型下一次调协调动作（此前旧子任务会白跑到那时）
                ChildTaskHost pendingHost=childHost;
                if(pendingHost!=null){
                    // 不计模型调用的事件等待：用户此时发来补充要立刻醒来；也封顶 10 分钟——到点回到模型看一次 child_status
                    long sleepCap=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(CHILD_SLEEP_SLICE_MS);
                    try{while(!interrupted&&pendingHost.matches()&&pendingHost.onlyExecuting()
                            &&!hasPendingSupplements()&&System.nanoTime()<sleepCap){
                        long left=TimeUnit.NANOSECONDS.toMillis(sleepCap-System.nanoTime());pendingHost.coordinator().awaitCondition(()->!interrupted&&pendingHost.matches()
                                &&pendingHost.onlyExecuting()&&!hasPendingSupplements(),Math.max(0,Math.min(30000,left)));
                    }}
                    finally{pendingHost.sync();}
                    if(interrupted)break;
                    if(hasPendingSupplements()){drainSupplements();steerRoundBaseline=steerSignal.get();}   // 这里读过的引导不再算「这一轮期间来的」
                }
                // 恢复轮的一次性收紧单独传：前缀稳定模式下 ContextManager 不让它改写已发历史（审计 P1 #9）
                if(contextManager!=null) contextManager.setRequestProfile(nextRequestCompact, session.contextProfile);
                nextRequestCompact=false;
                if (contextManager != null) contextManager.setTaskAnchorTokens(TokenCounter.estimate(session.taskState.render(session.todos)));
                if (rounds >= roundLimit) {
                    ui.onWarning("达到工具轮数上限(" + roundLimit + ")，已停止本轮");
                    exitReason="工具轮数上限（"+roundLimit+"）已用尽；任务未通过完成验收，可检查断点后继续";
                    exitCode="round_limit";
                    break;
                }
                int currentTokens = contextManager == null ? 0 : contextManager.estimate(session.messages);
                // §5.1 microcompact（默认关；replica-offline 开启）：会话闲置 ≥idle 分钟清理可再生工具结果
                if (microcompactEnabled && lastAssistantAt > 0
                        && System.currentTimeMillis() - lastAssistantAt >= microcompactIdleMinutes * 60000L) {
                    int cleaned = com.minion.core.context.Microcompact.sweep(session.messages, 5);
                    if (cleaned > 0) {
                        if(session.readState!=null)session.readState.contextLedger().invalidateAll();
                        if(contextManager!=null)contextManager.clearObservedRequestTokens();
                        cacheBreakDetector.expectBreak();
                        ui.onWarning("已清理 " + cleaned + " 条闲置旧工具结果（microcompact）");
                        ui.onMicrocompact(cleaned);   // 时间轴 / stream-json 记一条：持久会话在这里被改了，关开关不会恢复（能力补齐 WP7）
                        lastAssistantAt = System.currentTimeMillis();
                        persistSession();
                    }
                }
                if (compaction.maybeAutoCompact(currentTokens)) continue;   // T14-A2：自动压缩决策与围栏票在 CompactionService；true=票已失效，重进本轮
                final com.minion.core.llm.ModelCapabilityProfile requestToolProfile=currentToolProfile();
                if(requestToolProfile!=null&&requestToolProfile.isCurrent(System.currentTimeMillis())&&policyObservedAt!=requestToolProfile.observedAt) {
                    policyObservedAt=requestToolProfile.observedAt;batchProtocolRejected=false;toolPolicyFingerprint=null;
                }
                if(requestToolProfile==null||!requestToolProfile.isCurrent(System.currentTimeMillis())
                        ||!java.util.Objects.equals(toolPolicyFingerprint,requestToolProfile.fingerprint))toolSchedulingPolicy=ToolSchedulingPolicy.conservative();
                if(!batchProtocolRejected&&requestToolProfile!=null&&toolSchedulingPolicy.maxGeneratedCalls==1) {
                    toolSchedulingPolicy=ToolSchedulingPolicy.trialReadBatch(requestToolProfile,requestToolProfile.fingerprint,System.currentTimeMillis());
                    toolPolicyFingerprint=requestToolProfile.fingerprint;
                }
                String system = stableSystemPrompt();
                // 前缀稳定模式（context.preservePrefixCache）下记忆索引不拼进 system（保持字节级稳定），改随尾部动态控制块
                boolean preservePrefix=contextManager!=null&&contextManager.preservePrefixCache();
                String memoryIndex=com.minion.core.context.MemoryIndex.loadBounded(java.nio.file.Paths.get(workspace.workDir()));
                if(globalMemoryRoot!=null)try{
                    if(ProjectMemoryStore.global(globalMemoryRoot).globalUseEnabled()){
                        String globalIndex=com.minion.core.context.MemoryIndex.loadGlobalBounded(globalMemoryRoot);
                        if(!globalIndex.isEmpty())memoryIndex+=(memoryIndex.isEmpty()?"":"\n\n")+globalIndex;
                    }
                }catch(Exception unavailable){ }
                if(!memoryIndex.isEmpty()&&!preservePrefix)system+="\n\n[已验证项目与全局记忆索引；使用前必须核对当前文件]\n"+memoryIndex;
                List<Message> request = new ArrayList<Message>();
                request.add(Message.system(system));
                String stableInstructions=PromptAssembler.instructionText(instructionLoader,null,true);
                String instructionContext=PromptAssembler.instructionText(instructionLoader,latestTouchedDirectory(),false);
                request.add(Message.taskControl("[稳定项目上下文，非新用户指令]\n"
                        +promptBuilder.buildDynamic(allSkills,null,null)+(stableInstructions.isEmpty()?"":"\n"+stableInstructions)));
                List<Message> modelMessages = contextManager == null
                        ? session.messages : contextManager.prepareForRequest(session.messages);
                request.addAll(modelMessages);
            StringBuilder dynamicControl=new StringBuilder("[系统尾部动态控制，非新用户指令]\n")
                    .append(session.taskState.render(session.todos));
            if(toolSchedulingPolicy!=null)dynamicControl.append("\n\n[本轮工具调度策略]\n")
                    .append(toolSchedulingPolicy.promptRules());
            if(executionMode.promptRules()!=null&&!executionMode.promptRules().trim().isEmpty())
                dynamicControl.append("\n\n[执行模式]\n").append(executionMode.promptRules());
            if(instructionContext.length()>0)dynamicControl.append("\n\n").append(instructionContext);
            if(coordinatorMode)dynamicControl.append(COORDINATOR_PROMPT).append(coordinatorFollowup());
            if(executionMode==ExecutionMode.PLAN)dynamicControl.append(planFileHint());
            Message recalled = recallForRequest();
            if (recalled != null && recalled.content != null)
                dynamicControl.append("\n\n").append(recalled.content);
            if (lengthContinuationHint != null) {
                // 仅加入本次 API 请求，不写入会话/界面，避免伪造一条用户消息。
                dynamicControl.append("\n\n").append(lengthContinuationHint);
                lengthContinuationHint = null;
            }
            if (intentGate.hint() != null) dynamicControl.append("\n\n").append(intentGate.hint());   // 路线图 T16 HINT：整任务持续，直到用户澄清或新任务
            String diagnostics=pendingEditDiagnostics;
            pendingEditDiagnostics=null;
            if(diagnostics!=null)dynamicControl.append("\n\n").append(diagnostics);
            final boolean requestHadCompactionHandoff=compactionHandoffPending;
                if (requestHadCompactionHandoff) {
                    dynamicControl.append("\n\n").append(session.taskState.compactionHandoff(session.todos));
                    Message workingFiles=com.minion.core.context.WorkingSetProjection.build(session.taskState,this::evidencePathAllowed);
                    if(workingFiles!=null&&workingFiles.content!=null)
                        dynamicControl.append("\n\n").append(workingFiles.content);
                }
                if(workspace.inWorktree())dynamicControl.append("\n\n").append(worktreeScopeNote());   // 切入 worktree 期间每次请求都交代清楚
                if(preservePrefix&&!memoryIndex.isEmpty())dynamicControl.append("\n\n[已验证项目与全局记忆索引；使用前必须核对当前文件]\n").append(memoryIndex);
                p0Recovery.appendHostFactsControl(dynamicControl); // P0-A：尾部追加未汇报宿主事实
                appendRequestControl(request,dynamicControl.toString());
                final int requestEstimatedTokens = TokenCounter.estimateMessages(request);
                final boolean requestWithoutThinking = nextRequestWithoutThinking;
                nextRequestWithoutThinking = false;
                final boolean requestForAction = nextRequestForAction;
                nextRequestForAction = false;

                finalReferenceOwner=null;finalReferenceText=null;
                ModelResponse response = new ModelResponse();
                try {
                    callModelWithRetry(response, request, modelMessages, requestEstimatedTokens, requestWithoutThinking,
                            requestForAction, system, retries, contextRecoveryAttempts, slowContextRecoveryAttempted);
                } finally {    // write back what the phase changed, also when it throws
                    retries = response.retries; contextRecoveryAttempts = response.contextRecoveryAttempts;
                    slowContextRecoveryAttempted = response.slowContextRecoveryAttempted;
                }
                if (response.exit == RoundExit.RESTART_ROUND) continue;
                if (response.exit == RoundExit.EXIT_TURN) break;

                StreamOutcome out = new StreamOutcome();
                try {
                    classifyStreamOutcome(out, response, requestHadCompactionHandoff, controlSeen, contextRecoveryAttempts,
                            repetitionRecoveries, interruptedStreamAttempts, malformedToolRecoveries, lengthContinuationAttempts,
                            prematureStopRecoveries, noActionCompressionAttempted, suppressedControlLoops, exitCode, exitReason,
                            lengthContinuationHint, nextRequestWithoutThinking, nextRequestForAction);
                } finally {    // write back what the phase changed, also when it throws
                    contextRecoveryAttempts = out.contextRecoveryAttempts; repetitionRecoveries = out.repetitionRecoveries;
                    interruptedStreamAttempts = out.interruptedStreamAttempts; malformedToolRecoveries = out.malformedToolRecoveries;
                    lengthContinuationAttempts = out.lengthContinuationAttempts; prematureStopRecoveries = out.prematureStopRecoveries;
                    noActionCompressionAttempted = out.noActionCompressionAttempted; suppressedControlLoops = out.suppressedControlLoops;
                    exitCode = out.exitCode; exitReason = out.exitReason; lengthContinuationHint = out.lengthContinuationHint;
                    nextRequestWithoutThinking = out.nextRequestWithoutThinking; nextRequestForAction = out.nextRequestForAction;
                }
                if (out.exit == RoundExit.RESTART_ROUND) continue;
                if (out.exit == RoundExit.EXIT_TURN) break;

                // Final output is a stop proposal, not proof. Prefer current local evidence.
                if (response.toolCalls == null || response.toolCalls.isEmpty()) {
                    GateOutcome gate = new GateOutcome();
                    try {
                        evaluateCompletionGate(gate, response, executionMode, stopReceipts, stopProgress, stopMemo,
                                stopHistoricalEvidenceCount, reportFromIndex, rounds, reviewFormatRecoveries,
                                stallCompressionAttempted, hookCompletionDenials, taskCompleted, finalReferenceOwner, finalReferenceText,
                                finalReferenceCwd, exitCode, exitReason, lengthContinuationHint, nextRequestWithoutThinking,
                                nextRequestForAction, nextRequestCompact);
                    } finally {    // write back what the phase changed, also when it throws
                        reviewFormatRecoveries = gate.reviewFormatRecoveries; stallCompressionAttempted = gate.stallCompressionAttempted;
                        hookCompletionDenials = gate.hookCompletionDenials; taskCompleted = gate.taskCompleted;
                        finalReferenceOwner = gate.finalReferenceOwner; finalReferenceText = gate.finalReferenceText;
                        finalReferenceCwd = gate.finalReferenceCwd;
                        exitCode = gate.exitCode; exitReason = gate.exitReason; lengthContinuationHint = gate.lengthContinuationHint;
                        nextRequestWithoutThinking = gate.nextRequestWithoutThinking; nextRequestForAction = gate.nextRequestForAction;
                        nextRequestCompact = gate.nextRequestCompact; lastDecision = gate.lastDecision; approved = gate.approved;
                    }
                    if (gate.exit == RoundExit.RESTART_ROUND) continue;
                    break;
                }
                // 只统计连续无动作：一旦模型成功产生工具调用，恢复计数归零。
                prematureStopRecoveries = 0;
                lengthContinuationAttempts = 0;
                interruptedStreamAttempts = 0;
                malformedToolRecoveries = 0;
                rounds++;

                ToolLoopDetector.Decision loopDecision=dispatchToolBatch(response.toolCalls, response.finish, requestToolProfile,
                        stopReceipts, stopProgress, reportTools, loopDetector);
                if(loopDecision.level==ToolLoopDetector.Level.BREAK){exitCode="tool_loop";exitReason=loopDecision.message;ui.onError(loopDecision.message);break;}
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exitCode="interrupted";
            ui.onWarning("已中断");
        } catch (Exception e) {
            exitReason="执行异常："+e.getClass().getSimpleName()+": "+e.getMessage();
            exitCode="exception";
            ui.onError("异常: " + e.getMessage());
        } finally {
            executionGuard.setReadOnlyTurn(false);
            if(sleepLease!=null)sleepLease.close();
            settleChildrenAfterFailedTurn(taskCompleted,exitCode); endComputerUseOverlay();
        }
        finishTurn(taskCompleted, exitCode, exitReason, rounds, start, reportFromIndex, reportTools, reportSessionId, reportTaskId,
                finalReferenceOwner, finalReferenceText, finalReferenceCwd, automatic, lastDecision, approved, hookCompletionDenials, stopProgress.facts());
    }

    /** 这一轮没有真正开始（输入被 UserPromptSubmit Hook 拦下、或没能安全记入日志）：同样记一份出口记录，
     *  {@link #lastTurnSucceeded} 由它推导。任务状态不动——被拦下的是这一条输入，不是任务本身。 */
    void recordAbortedTurn(String exitCode, String reason) {
        TerminalDecision.End end = new TerminalDecision.End();
        end.taskId = session.taskState.id; end.revision = session.taskState.revision();
        end.turnId = Long.toString(System.currentTimeMillis());
        end.exitCode = exitCode; end.exitReason = reason;
        recordTurnEnd(TerminalDecision.resolve(end), exitCode);
    }

    /** 用户输入没能记入日志：任务状态已经由调用方记成 journal_error，出口记录按当前任务状态现推（和重启后读出来的一致） */
    void recordUnstartedTurnEnd() {
        TerminalDecision terminal = TerminalDecision.legacy(session.taskState);
        recordTurnEnd(terminal != null ? terminal : TerminalDecision.resolve(null), session.taskState.pauseCode);
    }

    private void recordTurnEnd(TerminalDecision terminal, String code) {
        synchronized (session.taskState) { session.taskState.terminalDecision = terminal; }
        lastTurnSucceeded = terminal.completed();
        DiagnosticLog.info("agent-exit", "reason=" + code + " task=" + session.taskState.id
                + " terminal=" + terminal.terminalState + "/" + terminal.reasonCode);
        ui.onTerminalDecision(terminal);
    }

    /** 上一轮以「完成无法确认」停下、用户又发消息接着这个任务：告诉模型这一轮只重新核验已有交付，不重放已成功的操作
     *  （WP21 §10.4：给用户的是「重试核验」的出口，不是重放）。作为控制通知进对话，不算新的用户指令。 */
    private void noteUnconfirmedCompletion() {
        TerminalDecision previous;
        synchronized (session.taskState) { previous = session.taskState.terminalDecision; }
        if (previous == null || !TerminalDecision.REVIEW_UNKNOWN.equals(previous.terminalState)
                || !java.util.Objects.equals(previous.taskId, session.taskState.id)) return;
        pendingControlNotices.add(Message.taskControl("[系统结束核验，非新用户指令] 上一轮的完成核验没有得出结论：工作可能已经做完，但完成无法确认。"
                + "这一轮只重新核验已有的产物和证据，不重放已经成功的操作；核对通过就给出最终交付，确有缺项再补。"));
    }

    private boolean isTransientError(LlmException e) { return streamRecovery.isTransientError(e); }

    /** tools.schemaRouter.enabled：true（旧行为）按任务关键词裁剪重型工具的 schema，任务一变 tools 数组就变、前缀缓存被打掉；
     *  false = 每次请求都带全量已启用工具，tools 数组稳定。DiscoverTools 两种设置下都能用。 */
    volatile boolean schemaRouterEnabled = true;
    public void setSchemaRouterEnabled(boolean enabled) { schemaRouterEnabled = enabled; }
    public boolean schemaRouterEnabled() { return schemaRouterEnabled; }

    void streamChat(List<Message> request, com.minion.core.llm.StreamHandler handler,
                            boolean withoutThinking, boolean forAction) throws LlmException { turnRecoveryHandler.streamChat(request, handler, withoutThinking, forAction); }

    /** 按模型 URL 共用的限流准入（同端点的会话与子 Agent 共用一个） */
    volatile ModelRequestAdmission admission;

    static boolean looksLikeInterimAnswer(String text) { return TurnDriver.looksLikeInterimAnswer(text); }

    static boolean looksLikeUserBlock(String text) { return TurnDriver.looksLikeUserBlock(text); }

    static boolean hasConcreteHumanDependency(String text,String blocking) { return TurnDriver.hasConcreteHumanDependency(text, blocking); }

    boolean hasStructuredWork() { return turnDriver.hasStructuredWork(); }

    StopGate.Snapshot stopSnapshot(String candidate,List<StopGate.Receipt> current,int historicalCount,int fromIndex) { return turnDriver.stopSnapshot(candidate, current, historicalCount, fromIndex); }

    private static final long CHILD_SLEEP_SLICE_MS=10*60*1000L;
    void settleChildrenAfterFailedTurn(boolean taskCompleted,String exitCode) { childOrchestrationFacade.settleChildrenAfterFailedTurn(taskCompleted, exitCode); }
    boolean hasPendingSupplements() { return sessionLifecycle.hasPendingSupplements(); }

    public String authorizedCheckpointStatus() { return turnDriver.authorizedCheckpointStatus(); }

    static boolean isNormalStopFinish(String finish) { return TurnRecoveryHandler.isNormalStopFinish(finish); }

    static boolean isChecklistOrControlTool(String tool, String args) { return TurnDriver.isChecklistOrControlTool(tool, args); }

    static boolean hasRealWorkReceipt(List<StopGate.Receipt> receipts) { return TurnDriver.hasRealWorkReceipt(receipts); }

    static boolean hasSuccessfulRealWorkReceipt(List<StopGate.Receipt> receipts) { return TurnDriver.hasSuccessfulRealWorkReceipt(receipts); }

    boolean taskHasCurrentRevisionEvidence(long revision, boolean requireMutation) { return turnDriver.taskHasCurrentRevisionEvidence(revision, requireMutation); }

    static boolean looksLikeInterruptedReply(String text) { return TurnRecoveryHandler.looksLikeInterruptedReply(text); }

    static int countChar(String s, char target) { return TurnRecoveryHandler.countChar(s, target); }

    private boolean isContextOverflow(LlmException e) { return streamRecovery.isContextOverflow(e); }

    private boolean recoverFromContextOverflow(int attempt) { return streamRecovery.recoverFromContextOverflow(attempt); }

    private boolean noOutputYet(StringBuilder content, StringBuilder thinking) { return streamRecovery.noOutputYet(content, thinking); }

    private boolean recoverFromSilentResponses(String symptom) { return streamRecovery.recoverFromSilentResponses(symptom); }

    private boolean compressStalledLongContext() { return streamRecovery.compressStalledLongContext(); }

    static boolean hasVisibleText(CharSequence text) { return StreamRecoveryPolicy.hasVisibleText(text); }

    static String repeatedControlAction(ToolCall call) { return StreamRecoveryPolicy.repeatedControlAction(call); }

    String checkpointLoopDeliveryReply() { return turnDriver.checkpointLoopDeliveryReply(); }

    /** 面向用户的交付文件：扩展名表只有 DeliverableFormats 一份（工具写出的文件、回执、兜底扫描、F4 扫描共用） */
    static boolean userFacingDelivery(String path){ return DeliverableFormats.isDeliverable(path); }

    void appendCompletionTime(java.time.Clock clock) { turnDriver.appendCompletionTime(clock); }

    static String completionTimeLine(java.time.Clock clock) { return TurnDriver.completionTimeLine(clock); }

    static boolean hasTaskCompleteMarker(String text) { return TurnDriver.hasTaskCompleteMarker(text); }

    static String buildNoActionRecoveryHint(int attempt, boolean hadThinking) { return StreamRecoveryPolicy.buildNoActionRecoveryHint(attempt, hadThinking); }

    static String buildMalformedToolRecoveryHint(int attempt) { return StreamRecoveryPolicy.buildMalformedToolRecoveryHint(attempt); }

    boolean sleepWithInterruptCheck(long ms) throws InterruptedException { return turnRecoveryHandler.sleepWithInterruptCheck(ms); }

    private String imageRequestError(LlmException error) { return streamRecovery.imageRequestError(error); }

    void appendPartialAssistant(StringBuilder content, StringBuilder thinking) { turnRecoveryHandler.appendPartialAssistant(content, thinking); }

    ToolResult runOneTool(ToolCall call) throws Exception { return toolExecutor.runOneTool(call); }

    static ToolResult invalidInput(Tool tool, JsonObject args) { return ToolExecutor.invalidInput(tool, args); }

    ToolResult runOneTool(ToolCall call,ToolOwner owner) throws Exception { return toolExecutor.runOneTool(call, owner); }

    void adoptToolArtifacts(ToolCall call,ToolResult result,ToolOwner owner) { toolExecutor.adoptToolArtifacts(call, result, owner); }

    public void adoptScannedArtifact(java.nio.file.Path path) { toolExecutor.adoptScannedArtifact(path); }

    void adoptArtifacts(ToolOwner owner,List<GeneratedArtifact> artifacts) { toolExecutor.adoptArtifacts(owner, artifacts); }

    static long elapsedMs(long startedNanos) { return ToolExecutor.elapsedMs(startedNanos); }

    void reportRetryProgress(RetryProgress progress) { turnRecoveryHandler.reportRetryProgress(progress); }

    StopGate.Decision evaluateStop(StopGate.Snapshot snapshot) { return turnDriver.evaluateStop(snapshot); }
    synchronized void notifyCompressing(boolean active) { turnRecoveryHandler.notifyCompressing(active); }

    public String runSubAgent(JsonObject args) { return childOrchestrationFacade.runSubAgent(args); }

    synchronized ChildTaskHost coordination()throws Exception { return childOrchestrationFacade.coordination(); }
    synchronized void retireOutdatedCoordination() { childOrchestrationFacade.retireOutdatedCoordination(); }
    public ToolResult submitCoordinatedChild(JsonObject args) { return childOrchestrationFacade.submitCoordinatedChild(args); }
    public ToolResult submitCoordinatedChildBatch(JsonObject args) { return childOrchestrationFacade.submitCoordinatedChildBatch(args); }
    public ToolResult cancelOrDismissChild(String targetId, String note) { return childOrchestrationFacade.cancelOrDismissChild(targetId, note); }

    public ToolResult controlChildren(JsonObject args) { return childOrchestrationFacade.controlChildren(args); }
    static String retryNote(ChildTaskCoordinator.Record record) { return ChildOrchestrationFacade.retryNote(record); }

    /** 回合收尾统一隐藏桌面操控边框提示（P2-2）：即使回合异常 / 被中断也执行，幂等。 */
    private void endComputerUseOverlay() {
        try {
            Tool control = registry == null ? null : registry.get("ComputerControl");
            if (control instanceof com.minion.core.tools.computeruse.ComputerControl)
                ((com.minion.core.tools.computeruse.ComputerControl) control).endTurn();
        } catch (Throwable ignored) { }
    }
    /** 新一轮非自动用户回合复位上一轮 Esc 置位的桌面 CancelGate；同回合内新批次与自动续跑不复位。 */
    private void resetDesktopCancelGateForNewUserTurn() {
        try {
            Tool control = registry == null ? null : registry.get("ComputerControl");
            if (control instanceof com.minion.core.tools.computeruse.ComputerControl)
                ((com.minion.core.tools.computeruse.ComputerControl) control).beginUserTurn();
        } catch (Throwable ignored) { }
    }
    // ==================== W17 拆分：给协作者用的入口 ====================
    /** 下面每个方法的声明被测试按源码核对（名字、可见性、出口数），不能放宽；协作者经这些包内可见的转调进入，行为与直接调用相同 */
    /** W17 拆分：runTurn 的声明保持 private（测试按源码核对），协作者经此转调 */
    /** 根回合的前后记下「主 Agent 在跑」：空闲时入账的子 Agent 通知靠这个判断要不要请提交方续接。
     *  回合刚结束的那一刻再看一眼台账——通知恰好落在最后一次安全点之后时，由这里补上请求。 */
    void runTurnForCollaborator(String input,List<ImagePart> images,boolean forceNewTask,boolean automatic) {
        rootTurnActive=true;
        try{runTurn(input, images, forceNewTask, automatic);}
        finally{rootTurnActive=false;requestParentResume();}
    }
}
