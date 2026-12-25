package com.minion.core.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.minion.core.tools.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.*;

/** Proven resource locks, conservative unknown-code exclusion, and stale-read rejection. */
public final class ToolExecutionGuard {
    // Unknown code can touch shared directories outside its project. Known resources
    // share the read gate and take ordered PathLocks; unknown scopes take the write gate.
    // 2026-12-03：按仓库根 striped（与 PathLocks 同口径）——以前每个新根（每个子任务 / worktree）都新增一把永不释放的
    // ReentrantReadWriteLock，常驻进程里只增不减；同一根永远落在同一条带上，正确性不变，代价是极少数不同根伪冲突。
    private static final int FILE_LOCK_STRIPES = 64;
    private static final ReentrantReadWriteLock[] FILE_LOCKS = new ReentrantReadWriteLock[FILE_LOCK_STRIPES];
    static { for (int i = 0; i < FILE_LOCK_STRIPES; i++) FILE_LOCKS[i] = new ReentrantReadWriteLock(true); }
    private static final ReentrantLock BROWSER_LOCK=new ReentrantLock(true);
    /**
     * 浏览器写调用的页签条带（browser.lockMode=tabStripe，浏览器对标优化 P0-2，2026-12-25）：固定 16 条，按目标页签取模，
     * 内存里预先建好，不随页签数增长。只有连的是浏览器级端点（扁平模式）才用——见 BrowserLockPolicy；直连模式一律回到上面那把全局锁
     */
    private static final int BROWSER_LOCK_STRIPES=16;
    private static final ReentrantLock[] BROWSER_STRIPES=new ReentrantLock[BROWSER_LOCK_STRIPES];
    static{for(int i=0;i<BROWSER_LOCK_STRIPES;i++)BROWSER_STRIPES[i]=new ReentrantLock(true);}
    /** 浏览器调用在守卫里最多等多久 */
    static final long BROWSER_LOCK_WAIT_MS=2000;
    private static ReentrantReadWriteLock fileLock(Path root){
        Path base=root==null?Paths.get("."):root.toAbsolutePath().normalize();
        try{base=PathIdentity.canonical(base);}catch(java.io.IOException ignored){/* lexical fallback */}
        String key=base.toString();
        if(System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win"))
            key=key.toLowerCase(Locale.ROOT);
        return FILE_LOCKS[(key.hashCode() & 0x7fffffff) % FILE_LOCK_STRIPES];
    }
    public static Lock exclusiveWorkspaceLock(Path root){return fileLock(root).writeLock();}
    /** Compatibility for callers that intentionally need the legacy process-wide bucket. */
    public static Lock exclusiveWorkspaceLock(){return exclusiveWorkspaceLock(Paths.get("__minion_global__"));}
    private final Workspace workspace;
    private final boolean child;
    private final AtomicLong lastWaitNanos=new AtomicLong();
    private final AtomicLong totalWaitNanos=new AtomicLong();
    private final AtomicLong lockAttempts=new AtomicLong();
    private volatile java.util.function.LongConsumer waitObserver;
    /** Called on the acquiring worker once per attempt, in milliseconds; never includes tool execution. */
    public void waitObserver(java.util.function.LongConsumer observer){waitObserver=observer;}
    /** Most recently finished acquisition attempt, including interrupted/timeout attempts. */
    public long lastLockWaitMillis(){return TimeUnit.NANOSECONDS.toMillis(lastWaitNanos.get());}
    public long totalLockWaitMillis(){return TimeUnit.NANOSECONDS.toMillis(totalWaitNanos.get());}
    public long lockAttemptCount(){return lockAttempts.get();}
    public interface MutationAuthorizer { void authorize(String name,JsonObject args)throws Exception; }
    private MutationAuthorizer mutationAuthorizer;
    public void mutationAuthorizer(MutationAuthorizer authorizer){mutationAuthorizer=authorizer;}
    private ReliabilityService reliability;
    // The agent dispatches tool calls on worker threads, so this turn-scoped policy
    // must be visible across that pool. SessionManager serializes turns per session.
    private volatile Set<String> scheduledTools;
    /** W14：这项计划任务拿到的扩展授权（用户在工作台授予、创建期过了一次确认）。只对代表它执行的那一回合有效 */
    private volatile List<String> scheduledGrants;
    private volatile java.nio.file.Path scheduledDeliverDir, scheduledWorkspaceRoot;
    public void scheduledReadOnly(Set<String> allowed){
        scheduledTools=Collections.unmodifiableSet(new HashSet<String>(allowed));
        scheduledGrants=null;scheduledDeliverDir=null;scheduledWorkspaceRoot=null;
    }
    /** 计划任务的扩展授权：只读之外多出来的能力（{@link AutomationGrants#covers}）。调用前先 scheduledReadOnly */
    public void scheduledGrant(List<String> grants,java.nio.file.Path deliverDir,java.nio.file.Path workspaceRoot){
        scheduledGrants=grants==null?Collections.<String>emptyList():Collections.unmodifiableList(new ArrayList<String>(grants));
        scheduledDeliverDir=deliverDir;scheduledWorkspaceRoot=workspaceRoot;
    }
    public void clearScheduled(){scheduledTools=null;scheduledGrants=null;scheduledDeliverDir=null;scheduledWorkspaceRoot=null;}
    /** 计划任务回合里这个调用会不会被“只读清单 + 扩展授权”拦下：会就返回拦截结果，不会返回 null。
     *  主循环在问用户之前先问它——反正批了也执行不了（W14） */
    public ToolResult scheduledRefusal(Tool tool,JsonObject args) {
        return scheduledBlocked(tool,args)?ToolResult.errorWithoutSideEffects("计划任务不允许此工具动作"):null;
    }
    /** 计划任务回合里这个调用被拦吗：不在只读清单里、也不是用户授予的扩展能力 */
    private boolean scheduledBlocked(Tool tool,JsonObject args) {
        Set<String> scheduled=scheduledTools;
        if(scheduled==null)return false;
        if(scheduled.contains(tool.name())&&readOnly(tool,args))return false;
        return !AutomationGrants.covers(scheduledGrants,scheduledDeliverDir,scheduledWorkspaceRoot,tool.name(),args);
    }
    /** PLAN/REVIEW are mechanically read-only even if the model ignores its prompt rules. */
    private volatile boolean readOnlyTurn;
    public void setReadOnlyTurn(boolean enabled){readOnlyTurn=enabled;}
    /** 本会话的计划文件（路线图 T16）：计划/审查回合里唯一允许写入的文件；未设置时计划回合不含任何写入口。 */
    private volatile java.nio.file.Path planFile;
    public void setPlanFile(java.nio.file.Path file){planFile=PathIdentity.canonicalOrNormalized(file);}
    /** 计划回合的放行例外：提问、进出计划模式本身没有副作用；写操作只放行“写计划文件本身”。
     *  只作用于 readOnlyTurn 的两处检查——静态 readOnly() 另被 StopGate 当作“变更证据”判定，不能动。 */
    private boolean planTurnAllowed(String name,JsonObject args) {
        if("AskUserQuestion".equals(name)||"EnterPlanMode".equals(name)||"ExitPlanMode".equals(name))return true;
        java.nio.file.Path target=planFile;
        if(target==null||!("Write".equals(name)||"Edit".equals(name))||args==null||!args.has("path")||args.get("path").isJsonNull())return false;
        // 相对路径按 Write / Edit 实际使用的 cwd 解析；短路径、符号链接与真实路径按同一文件身份比较。
        try{return PathIdentity.canonicalOrNormalized(PathsGuard.resolve(workspace.cwd().toString(),args.get("path").getAsString())).equals(target);}
        catch(RuntimeException invalid){return false;}
    }
    private java.util.function.Supplier<String> taskId;
    private String scope="root";
    public void journal(ReliabilityService service,java.util.function.Supplier<String> task,String scope){this.reliability=service;this.taskId=task;this.scope=scope;}
    private final List<String> extraRoots=new ArrayList<String>();
    public void allowTrackingRoot(String root) { if(root!=null&&!root.isEmpty()) extraRoots.add(root); }
    private boolean trackable(Path path) {
        if(PathsGuard.inside(workspace.workDir(),path)||PathsGuard.insideExtra(workspace,path)) return true;
        for(String root:extraRoots) if(PathsGuard.inside(root,path)) return true;
        return false;
    }
    private final Map<String,String> observed=new HashMap<String,String>();
    public ToolExecutionGuard(Workspace workspace,boolean child) { this.workspace=workspace; this.child=child; }
    /** 子 Agent 只读工具等主目录读锁的上限（毫秒；agent.child.readLockWaitMs，默认 2000；<0 = 一直等）。
     *  主 Agent 跑长命令期间握着主目录写锁，非隔离 explore 子任务的 Read/Grep 会一直排队（2026-12-03）：
     *  超时后不再等、直接读——读到的可能正在被写，子 Agent 自己的“读后已变”校验仍管后续写入 */
    private volatile long readLockWaitMillis = -1;
    public void readLockWaitMillis(long millis) { readLockWaitMillis = millis; }
    public long readLockWaitMillis() { return readLockWaitMillis; }
    /** 诊断：因超时而跳过读锁的次数 */
    private final AtomicLong readLockSkipped = new AtomicLong();
    public long readLockSkippedCount() { return readLockSkipped.get(); }
    private ReentrantReadWriteLock fileLock(){
        return fileLock(Paths.get(workspace.workDir()));
    }
    private static boolean control(String name) {
        return Arrays.asList("task","AgentControl","TodoWrite","AskUserQuestion","Skill","Context","DiscoverTools").contains(name);
    }
    private static boolean browser(String name,JsonObject args) {
        // Browser calls can wait for navigation/downloads. They share BrowserSession's
        // own monitor, but must not hold the process-wide file lock while waiting.
        if("ArtifactVerification".equals(name)&&args.has("action")&&"webpage".equals(args.get("action").getAsString()))return true;
        return Arrays.asList("Browser","BrowserAction","BrowserEval","BrowserDebug","BrowserScreenshot")
                .contains(name);
    }
    /** 这个对话浏览器句柄当前绑定的 targetId（由 AgentLoop / SubAgentLoop 接上工具句柄；没接或没绑 = 空串） */
    private volatile java.util.function.Supplier<String> browserHandleTarget;

    /** 接上本对话浏览器工具句柄的 targetId 来源：守卫没带显式 targetId 的写动作也按实际句柄页算条带 */
    public void browserHandleTarget(java.util.function.Supplier<String> supplier) { this.browserHandleTarget = supplier; }

    /** 便捷接线：从本对话工具注册表里的 BrowserAction / Browser 工具读句柄当前绑定的 targetId */
    public void bindBrowserHandleTarget(ToolRegistry registry) {
        if (registry == null) return;
        browserHandleTarget(() -> {
            Tool action = registry.get("BrowserAction");
            if (action instanceof com.minion.core.tools.browser.BrowserActionTool)
                return ((com.minion.core.tools.browser.BrowserActionTool) action).boundTargetId();
            Tool browser = registry.get("Browser");
            if (browser instanceof com.minion.core.tools.browser.BrowserTool)
                return ((com.minion.core.tools.browser.BrowserTool) browser).boundTargetId();
            return "";
        });
    }

    /** 实际目标页：显式 targetId 优先，否则本对话句柄已绑定的 targetId；都拿不到是空串 */
    private String resolvedBrowserTarget(JsonObject args){
        String target=primitiveText(args,"targetId");
        if(target!=null&&!target.trim().isEmpty())return target.trim();
        java.util.function.Supplier<String> supplier=browserHandleTarget;
        if(supplier!=null){
            try{String bound=supplier.get();if(bound!=null&&!bound.trim().isEmpty())return bound.trim();}
            catch(RuntimeException ignored){}
        }
        return "";
    }

    /**
     * 按页签分条带时这个写调用算在哪一条上：按解析出的实际目标页（显式 targetId 或句柄已绑页）算 "tab:..."；
     * 实在解析不出页签（还没绑）才退回本对话守卫键
     */
    private String browserStripeKey(JsonObject args){
        String target=resolvedBrowserTarget(args);
        return !target.isEmpty()?"tab:"+target:"session:"+System.identityHashCode(this);
    }
    /** 只读清单里其实会动页面的三个 BrowserAction：scroll（滚视口）、paginate（点下一页）、manual_takeover（写暂停闩锁）——按写调用上条带 */
    private static boolean browserWriteDespiteReadOnly(String name,JsonObject args){
        if(!"BrowserAction".equals(name))return false;
        String action=primitiveText(args,"action");
        if(action==null)return false;
        String a=action.trim().toLowerCase(Locale.ROOT);
        return "scroll".equals(a)||"paginate".equals(a)||"manual_takeover".equals(a);
    }
    /** 同一个页签上的另一个动作还没做完：结构化的「没执行」（code=TAB_BUSY）。不说「去停掉别的对话」——多个对话各自用各自的页签，等一下就好 */
    static String tabBusy(String targetId){
        JsonObject out=new JsonObject();
        out.addProperty("ok",false);out.addProperty("code","TAB_BUSY");
        out.addProperty("message","该标签页正忙（同一个页签上的另一个动作还没做完），本次未执行；稍后重试");
        out.addProperty("targetId",targetId==null?"":targetId);
        out.addProperty("elapsedMs",BROWSER_LOCK_WAIT_MS);out.addProperty("retryAfterMs",800);
        out.addProperty("noSideEffect",true);
        return out.toString();
    }
    /** 字符串参数只认 JsonPrimitive（数组/对象/JsonNull 都不算），与 BrowserActionTool.isReadOnly 同一 fail-closed 口径。 */
    private static String primitiveText(JsonObject args,String key){
        if(args==null||!args.has(key))return null;
        JsonElement value=args.get(key);
        if(value==null||value.isJsonNull()||!value.isJsonPrimitive())return null;
        try{return value.getAsString();}catch(RuntimeException bad){return null;}
    }
    public static boolean readOnly(String name,JsonObject args) {
        if("WebFetch".equals(name)) return true;
        String actionRaw=primitiveText(args,"action");
        String action=actionRaw==null?null:actionRaw.toLowerCase(Locale.ROOT);
        if("Files".equals(name)&&action!=null)
            return Arrays.asList("tree","search","read","read_chunk","summary","metadata","list").contains(action);
        if("Browser".equals(name)&&action!=null)
            return "status".equals(action);
        if("BrowserAction".equals(name))
            return actionRaw!=null&&com.minion.core.tools.browser.BrowserActionTool.readOnlyAction(actionRaw);
        if("BrowserDebug".equals(name))
            return com.minion.core.tools.browser.BrowserDebugTool.readOnlyAction(args);
        if("AgentControl".equals(name))return "help".equals(action);
        if("Process".equals(name)&&actionRaw!=null)
            return Arrays.asList("list","status","output","wait").contains(actionRaw);
        if(Arrays.asList("Read","ViewImage","Glob","Grep","CodeIndex","LSP","Sleep","TaskOutput","StructuredOutput").contains(name)) return true;   // StructuredOutput 只输出结果，不该拿主目录写锁
        if("RuntimeJobs".equals(name)&&actionRaw!=null)return Arrays.asList("list","inspect","reconcile").contains(actionRaw);
        String command=primitiveText(args,"command");
        if("Bash".equals(name)&&command!=null)
            return BashTool.provablyReadOnly(command);
        if(action!=null) {
            if("ArtifactVerification".equals(name))return com.minion.core.tools.dev.ArtifactVerificationTool.readOnlyAction(action);
            if("Git".equals(name))return Arrays.asList("status","diff","log","branches","review","review_snapshot","worktree_list").contains(action);
            if("Build".equals(name))return Arrays.asList("detect","artifacts","verify").contains(action);
            if("Artwork".equals(name))return com.minion.core.tools.artwork.ArtworkTool.readOnlyAction(action);
            if("Chart".equals(name))return com.minion.core.tools.chart.ChartTool.readOnlyAction(action);
            if("Document".equals(name))return com.minion.core.tools.data.DocumentTool.readOnlyAction(action);
            if("SiteSearch".equals(name))return com.minion.core.tools.knowledge.SiteSearchTool.readOnlyAction(action);
            if("Excel".equals(name)){
                if(!com.minion.core.tools.data.ExcelTool.readOnlyAction(action))return false;
                JsonElement filter=args==null?null:args.get("filter");
                if(filter==null||filter.isJsonNull())return true;
                String filterText=primitiveText(args,"filter");
                return filterText!=null&&filterText.trim().isEmpty();
            }
        }
        return "Knowledge".equals(name)&&actionRaw!=null&&Arrays.asList("search","list","read").contains(actionRaw);
    }

    /** Prefer a tool's audited declaration, while retaining the central compatibility whitelist. */
    private static boolean readOnly(Tool tool, JsonObject args) {
        try {
            return tool.isReadOnly(args) || readOnly(tool.name(), args);
        } catch (RuntimeException malformed) {
            return readOnly(tool.name(), args);
        }
    }
    private SessionHooks hooks;
    private com.minion.core.hooks.HookSystem ccHooks;
    /** §4.7 CC 语义 Hook（默认 null=未接线；工具事件点见 runCcPreToolUse/noteCcPostToolUse） */
    public void ccHooks(com.minion.core.hooks.HookSystem system){this.ccHooks=system;}

    /** §4.7 PreToolUse 结果（先于权限管线执行；调用方按 blocked/ask/updatedInput 处理） */
    public static final class PreToolUseOutcome {
        public final boolean blocked;
        public final boolean ask;
        public final String reason;
        public final JsonObject updatedInput;
        PreToolUseOutcome(boolean blocked, boolean ask, String reason, JsonObject updatedInput) {
            this.blocked = blocked; this.ask = ask; this.reason = reason; this.updatedInput = updatedInput;
        }
        public static final PreToolUseOutcome PASS = new PreToolUseOutcome(false, false, null, null);
    }

    /**
     * §4.7 PreToolUse：<b>调用方必须在权限门禁（ConfirmGate.check）之前调用本方法</b>——
     * hook deny 阻断；updatedInput 返回给调用方替换 args 后重过输入校验与完整权限管线；
     * ask 返回 true 时调用方须执行显式询问（hook allow 不放宽任何后续检查）。
     */
    public PreToolUseOutcome runCcPreToolUse(Tool tool, JsonObject args) throws InterruptedException {
        com.minion.core.hooks.HookSystem cc = ccHooks;
        if (cc == null || !cc.enabled()
                || !cc.matches(com.minion.core.hooks.HookSystem.PRE_TOOL_USE, tool.name()))
            return PreToolUseOutcome.PASS;
        JsonObject payload = metadata.get().deepCopy();
        payload.addProperty("tool_name", tool.name());
        payload.add("tool_input", args.deepCopy());
        com.minion.core.hooks.HookSystem.Outcome pre =
                cc.run(com.minion.core.hooks.HookSystem.PRE_TOOL_USE, tool.name(), payload);
        if (pre.blocked) return new PreToolUseOutcome(true, false, pre.reason, pre.updatedInput);
        return new PreToolUseOutcome(false, pre.ask, pre.reason, pre.updatedInput);
    }

    /** §4.7 PostToolUse/Failure（事后反馈；阻断仅记录无法回滚） */
    public void noteCcPostToolUse(String toolName, JsonObject args, ToolResult result) {
        com.minion.core.hooks.HookSystem cc = ccHooks;
        if (cc == null || !cc.enabled()) return;
        String event = result.ok ? com.minion.core.hooks.HookSystem.POST_TOOL_USE
                : com.minion.core.hooks.HookSystem.POST_TOOL_USE_FAILURE;
        if (!cc.matches(event, toolName)) return;
        try {
            JsonObject payload = metadata.get().deepCopy();
            payload.addProperty("tool_name", toolName);
            payload.add("tool_input", args.deepCopy());
            payload.addProperty("tool_response", result.preview());
            com.minion.core.hooks.HookSystem.Outcome post = cc.run(event, toolName, payload);
            if (post.blocked) com.minion.core.diagnostics.DiagnosticLog.warn("hooks",
                    "PostToolUse hook 阻断（事后，仅记录）: " + post.reason);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private java.util.function.Supplier<JsonObject> metadata=JsonObject::new;
    private java.util.function.BooleanSupplier admission=()->true;
    public void lifecycle(SessionHooks hooks,java.util.function.Supplier<JsonObject> metadata,
                          java.util.function.BooleanSupplier admission){
        this.hooks=hooks;if(metadata!=null)this.metadata=metadata;if(admission!=null)this.admission=admission;
    }
    public ToolResult execute(Tool tool,JsonObject args) throws Exception {
        // §4.7 PreToolUse 已上移至 runOneTool（权限门禁之前）；guard 内只保留
        // PostToolUse/Failure 事后通知（见 runCcPreToolUse/noteCcPostToolUse 注释）
        // 模型把历史参数压缩占位原样抄了回来（旧回合里参数过长的任何工具都可能出现）：不是可执行参数，
        // 任何工具都不执行，也不进步骤账本。task / AgentControl 在自己的 execute 里拒绝并给出针对性的重派指引，这里不抢在它们前面
        if(!(tool instanceof com.minion.core.tools.TaskTool||tool instanceof com.minion.core.tools.AgentControlTool)
                &&com.minion.core.tools.ToolArguments.isCompactedPlaceholder(args))
            return ToolResult.errorWithoutSideEffects(tool.name()+" 收到的是历史参数压缩占位，不是可执行参数，本次未执行；不能照抄 _minion_compacted，请按当前需要重新生成完整参数");
        if(readOnlyTurn&&!readOnly(tool,args)&&!planTurnAllowed(tool.name(),args))
            return ToolResult.errorWithoutSideEffects("当前为计划/审查只读回合；"+tool.name()+" 的此动作不会执行");
        Set<String> scheduled=scheduledTools;
        if(scheduledBlocked(tool,args))
            return ToolResult.errorWithoutSideEffects("计划任务不允许此工具动作");
        if(reliability!=null&&!reliability.permits(tool.name(),args))return ToolResult.errorWithoutSideEffects("本地兼容模式禁止此工具");
        // Approved commands may touch unknown resources; serialize only matching hook invocations.
        boolean hooked=scheduled==null&&hooks!=null&&(hooks.matches("before_tool",tool.name(),args)||hooks.matches("after_tool",tool.name(),args));
        ReentrantReadWriteLock fileLock=fileLock();
        if(hooked)fileLock.writeLock().lockInterruptibly();
        try{ToolResult result=ToolInvocationPipeline.run(tool.name(),args,hooked?hooks:null,metadata.get(),admission,
                ()->executeCore(tool,args));
            noteCcPostToolUse(tool.name(), args, result);
            return result;
        }
        catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw cancelled;}
        finally{if(hooked)fileLock.writeLock().unlock();}
    }
    /**
     * 会话切入 worktree 期间（EnterWorktree）：带路径的写操作只能落在 worktree 里，主目录的文件要改先 ExitWorktree。
     * 只拦“项目根之内、worktree 之外”的目标；临时目录、技能目录这些额外放行目录不受影响。
     * Bash 这类不带路径的命令管不到（本机没有 OS 沙箱），它们的当前目录就是 worktree。
     */
    private ToolResult worktreeWriteBoundary(Tool tool,JsonObject args){
        Path worktree=workspace.worktreeRoot();if(worktree==null||args==null)return null;
        worktree=PathIdentity.canonicalOrNormalized(worktree);
        Path project=PathIdentity.canonicalOrNormalized(Paths.get(workspace.workDir()));
        java.util.List<String> raws=new ArrayList<String>(com.minion.core.tools.TextEditTools.targetPaths(tool.name(),args));
        for(String key:new String[]{"path","notebook_path","outputPath","cwd"})
            if(args.has(key)&&args.get(key).isJsonPrimitive()&&args.get(key).getAsJsonPrimitive().isString())raws.add(args.get(key).getAsString());
        for(String raw:raws){
            if(raw==null||raw.trim().isEmpty())continue;
            Path target;
            try{target=PathIdentity.canonicalOrNormalized(PathsGuard.resolve(workspace.cwd().toString(),raw));}
            catch(java.nio.file.InvalidPathException unparsable){return blockedByWorktree(worktree,raw);}   // 解析不了的路径：不放行
            if(target.startsWith(worktree)||!target.startsWith(project))continue;
            return blockedByWorktree(worktree,target.toString());
        }
        return null;
    }
    private static ToolResult blockedByWorktree(Path worktree,String target){
        return ToolResult.errorWithoutSideEffects("当前已切入 worktree（"+worktree+"），不能改主目录的文件: "+target
                +"；要改主目录的文件请先 ExitWorktree");
    }
    private ToolResult executeCore(Tool tool,JsonObject args) throws Exception {
        if(readOnlyTurn&&!readOnly(tool,args)&&!planTurnAllowed(tool.name(),args))
            return ToolResult.error("当前为计划/审查只读回合，禁止写入、执行型命令或外部副作用: "+tool.name());
        Set<String> scheduled=scheduledTools;
        if(scheduledBlocked(tool,args))
            return ToolResult.error("本地计划任务仅允许已选定的只读动作；请手动启动需要写入或执行代码的任务: "+tool.name());
        if(reliability!=null&&!reliability.permits(tool.name(),args))return ToolResult.error("严格本地兼容模式禁止此工具: "+tool.name()+"。请使用固定Document/Excel工作流或由用户调整模式；此模式不是OS沙箱。");
        if(control(tool.name())) { // Never hold workspace locks while waiting for a child/user.
            ReliabilityService.Step step=reliability==null?null:reliability.start(taskId.get(),scope,tool.name(),args,"task".equals(tool.name()));
            // finish 必须在 finally：控制类工具抛异常/中断时若漏 finish，步骤永久停在
            // started → pendingMutations 永久占用 → 完成门禁无限 block（停不下来的实证根因）
            ToolResult result;
            try { result=tool.execute(args); }
            catch(Throwable failure) {
                if(step!=null)try{reliability.finish(step,ToolResult.error("步骤异常终止: "+failure.getClass().getSimpleName()+": "+failure.getMessage()));}
                catch(java.io.IOException journalFailure){/* 账本写失败不能掩盖原始异常 */}
                throw failure;
            }
            if(step!=null)reliability.finish(step,result);
            return result;
        }
        ToolResourceScope resources=ToolResourceScope.resolve(tool.name(),args,workspace);
        boolean browserCall=browser(tool.name(),args);
        // SiteSearch 的 refresh 是一轮限速抓取（可能长达几分钟），只写自己的 .session/site-cache，不攥进程级文件锁
        boolean networkOnly=tool instanceof com.minion.core.tools.db.DbTool||"WebFetch".equals(tool.name())||"SiteSearch".equals(tool.name())||("ArtifactVerification".equals(tool.name())&&args.has("action")&&"http".equals(args.get("action").getAsString()));
        // BrowserSession is shared across conversations. A stuck download must not
        // make another browser turn wait forever for its synchronized methods.
        boolean processObservation="Process".equals(tool.name())&&readOnly(tool.name(),args);
        ReentrantReadWriteLock fileLock=fileLock();
        Lock held=browserCall||networkOnly||processObservation?null:(resources.known||readOnly(tool,args)?fileLock.readLock():fileLock.writeLock());
        List<ReentrantLock> acquired=new ArrayList<ReentrantLock>();
        boolean browserAcquired=false,gateAcquired=false;
        ReentrantLock browserStripe=null;boolean browserStripeAcquired=false;
        Boolean browserReadOnlyMark=null;
        String browserTarget=browserCall?resolvedBrowserTarget(args):primitiveText(args,"targetId");
        // 读动作（scroll / paginate / manual_takeover 这三个会动页面的除外）在按页签分条带时不占任何锁
        boolean browserReadOnlyCall=browserCall&&readOnly(tool,args)&&!browserWriteDespiteReadOnly(tool.name(),args);
        try {
            long waitStarted=System.nanoTime();
            try {
                if(browserCall&&com.minion.core.tools.browser.BrowserLockPolicy.striped()){
                    // 按页签分条带：不同页签上的写调用并行，同一个页签上的有界等待；读调用不占锁
                    if(!browserReadOnlyCall){
                        browserStripe=BROWSER_STRIPES[(browserStripeKey(args).hashCode()&0x7fffffff)%BROWSER_LOCK_STRIPES];
                        browserStripeAcquired=browserStripe.tryLock(BROWSER_LOCK_WAIT_MS,TimeUnit.MILLISECONDS);
                        if(!browserStripeAcquired)return ToolResult.errorWithoutSideEffects(tabBusy(browserTarget));
                    }
                }else if(browserCall){
                    browserAcquired=BROWSER_LOCK.tryLock(2,TimeUnit.SECONDS);
                    if(!browserAcquired)return ToolResult.errorWithoutSideEffects("浏览器正在被另一会话使用；本次未执行，请稍后重试或先停止占用浏览器的会话");
                }
                if(held!=null){
                    if(child&&readLockWaitMillis>=0&&held==fileLock.readLock()){
                        // 子 Agent 的只读工具：主 Agent 跑长命令（握写锁）时最多等 readLockWaitMillis，之后直接读
                        gateAcquired=held.tryLock(readLockWaitMillis,TimeUnit.MILLISECONDS);
                        if(!gateAcquired){held=null;readLockSkipped.incrementAndGet();
                            com.minion.core.diagnostics.DiagnosticLog.info("guard","子Agent只读工具等主目录读锁 "+readLockWaitMillis+"ms 超时，不再排队直接读");}
                    } else {held.lockInterruptibly();gateAcquired=true;}
                }
                // Stripe order avoids AB/BA deadlocks, including hash collisions and aliases.
                for(ReentrantLock resourceLock:PathLocks.forPaths(resources.paths)){
                    resourceLock.lockInterruptibly();acquired.add(resourceLock);
                }
            } finally {
                long waited=System.nanoTime()-waitStarted;
                lastWaitNanos.set(waited);totalWaitNanos.addAndGet(waited);lockAttempts.incrementAndGet();
                java.util.function.LongConsumer observer=waitObserver;
                if(observer!=null)try{observer.accept(TimeUnit.NANOSECONDS.toMillis(waited));}
                catch(RuntimeException ignored){/* Telemetry must not alter authorization or leak locks. */}
            }
            List<Path> guardedPaths=new ArrayList<Path>();
            if("Read".equals(tool.name())&&args.has("path")) {
                Path read=PathsGuard.resolve(workspace.cwd().toString(),args.get("path").getAsString()).toAbsolutePath().normalize();
                if(Files.exists(read))read=read.toRealPath();
                if(trackable(read))guardedPaths.add(read);
            } else if(com.minion.core.tools.TextEditTools.isTextEdit(tool.name())) {
                for(String raw:com.minion.core.tools.TextEditTools.targetPaths(tool.name(),args)){
                    Path target=PathsGuard.resolve(workspace.cwd().toString(),raw).toAbsolutePath().normalize();
                    if(Files.exists(target))target=target.toRealPath();
                    if(!trackable(target)||guardedPaths.contains(target))continue;
                    guardedPaths.add(target);
                }
            }
            if(!"Read".equals(tool.name()))for(Path guarded:guardedPaths) {
                String key=guarded.toString().toLowerCase(Locale.ROOT);
                String current=FileEvidence.digest(guarded), seen;
                synchronized(observed) { seen=observed.get(key); }
                if(seen!=null&&!seen.equals(current)) return ToolResult.error("并行文件冲突：文件在上次Read之后已改变，未执行写入。请重新Read并合并修改: "+guarded);
                if(child&&Files.exists(guarded)&&seen==null) return ToolResult.error("子Agent修改已有文件必须先Read，避免覆盖其他Agent结果: "+guarded);
            }
            boolean sideEffect=!readOnly(tool,args);
            if(sideEffect){ToolResult outside=worktreeWriteBoundary(tool,args);if(outside!=null)return outside;}
            boolean mutation=sideEffect&&!ReliabilityService.repeatableValidation(tool.name(),args);
            if(sideEffect&&mutationAuthorizer!=null)try{mutationAuthorizer.authorize(tool.name(),args);}
            catch(Exception denied){if(denied instanceof InterruptedException)Thread.currentThread().interrupt();return ToolResult.errorWithoutSideEffects("写入范围/调度核对未通过，本次未执行: "+denied.getMessage());}
            ReliabilityService.Step step=reliability==null?null:reliability.start(taskId.get(),scope,tool.name(),args,mutation);
            ToolResult result;
            com.minion.core.checkpoint.CheckpointStore.beginGroup(step==null?UUID.randomUUID().toString():step.id);
            boolean succeeded=false;
            // 浏览器调用是不是只读，告诉会话（句柄第一次绑页签时：只读调用不专门去建专属页签）；跑完还原，嵌套的（流程里的每一步）各记各的
            if(browserCall)browserReadOnlyMark=com.minion.core.tools.browser.BrowserCallContext.readOnly(Boolean.valueOf(browserReadOnlyCall));
            try {result=tool.execute(args);succeeded=result.ok;}
            catch(Throwable failure) {
                // finish 必须兜底：工具异常时步骤按“结果不确定”收账（mutation 步骤进 uncertain），
                // 否则永久停在 started，完成门禁会无限 block 且无解除入口
                if(step!=null)try{reliability.finish(step,ToolResult.error("工具异常终止: "+failure.getClass().getSimpleName()+": "+failure.getMessage()));}
                catch(java.io.IOException journalFailure){/* 账本写失败不能掩盖原始异常 */}
                throw failure;
            }
            finally {
                com.minion.core.checkpoint.CheckpointStore.endGroup(succeeded);
                if(browserCall)com.minion.core.tools.browser.BrowserCallContext.readOnly(browserReadOnlyMark);
            }
            if(step!=null)reliability.finish(step,result);
            if(result.ok)for(Path guarded:guardedPaths)synchronized(observed) {
                String key=guarded.toString().toLowerCase(Locale.ROOT);
                if(Files.exists(guarded)) observed.put(key,FileEvidence.digest(guarded));
                else observed.remove(key);
            }
            return result;
        } finally {
            for(int i=acquired.size()-1;i>=0;i--)acquired.get(i).unlock();
            if(gateAcquired)held.unlock();
            if(browserStripeAcquired)browserStripe.unlock();
            if(browserAcquired)BROWSER_LOCK.unlock();
        }
    }
}
