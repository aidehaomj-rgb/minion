package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.security.permission.PermissionContext;
import com.minion.core.security.permission.PermissionEngine;
import com.minion.core.security.permission.PermissionRule;
import com.minion.core.security.permission.RuleStore;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.PathIdentity;
import com.minion.core.tools.Tool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 高危操作确认门（开发说明 v2.4 §4.1）。
 *
 * <p>双引擎：{@code permission.engine.v2=true}（默认）时 check() 委托
 * {@link PermissionEngine} 的 13 步统一裁决——deny 前置、内容级 deny 免疫 bypass、
 * 模式映射（read-only→plan / workspace-write→acceptEdits / full→bypass）；
 * ask 结果走既有 ConfirmUi 交互（允许一次 / 写会话规则 / 本会话允许 / 拒绝）。
 * {@code false} 时完整保留 V68 旧管线（read-only 拒绝 → isHighRisk → bypass →
 * 白名单 → 弹窗），仅用于 legacy 对照排障。
 *
 * <p>规则来源（v2）：企业策略与用户层 settings.json（构造时惰性加载）→
 * 项目/本地层（{@link #setProjectSettings} 由 SessionManager 装配时注入）→
 * V68 旧白名单运行时迁移为用户级 allow。
 *
 * <p>W14 会话级权限隔离：一扇门有两层——项目门（{@link ConfirmGate#ConfirmGate(Config, ConfirmUi)}）
 * 持有全项目共享的东西：落盘规则库、工作区根、设置文件、询问队列、确认界面；
 * {@link #forSession} 给每个对话一个会话视图，只有它自己的运行时状态：会话模式
 * （{@code sessionModeOverride} / {@code sessionBypass} / 自动审批）、临时允许规则、切入的 worktree。
 * 在对话 A 里切 {@code /auto}、{@code /full} 不再波及同一项目的对话 B。
 * 单独构造、不建视图的门（无界面模式、团队成员、测试）两层合一，行为与以前一致。
 */
public class ConfirmGate {

    private final Config config;
    private final ConfirmUi ui;
    /** 项目门：会话视图共享它的规则库、工作区根、设置文件和询问队列；null = 这扇门自己就是项目门 */
    private final ConfirmGate project;
    /** 会话视图对应的会话号（诊断用）；项目门为 null */
    private final String sessionId;
    /** 只有真正弹给用户看的询问才通知；自动批准与后台拒绝不暂停墙钟。 */
    public interface UserWaitListener { void waiting(boolean started); }
    public interface UserWaitBody<T> { T run() throws Exception; }
    private static final ThreadLocal<UserWaitListener> USER_WAIT_LISTENER=new ThreadLocal<UserWaitListener>();

    /** 确认门的规则库在整个工作区共享，监听器必须随工具执行线程传递，不能暂停其它会话的预算。 */
    public static <T> T withUserWaitListener(UserWaitListener listener,UserWaitBody<T> body)throws Exception{
        UserWaitListener previous=USER_WAIT_LISTENER.get();
        USER_WAIT_LISTENER.set(listener);
        try{return body.run();}
        finally{if(previous==null)USER_WAIT_LISTENER.remove();else USER_WAIT_LISTENER.set(previous);}
    }
    /** 当前线程上已安装的用户等待监听器（嵌套安装时用来接上外层的那一个）；没有则 null */
    public static UserWaitListener currentUserWaitListener(){return USER_WAIT_LISTENER.get();}
    private boolean sessionBypass = false;          // legacy 全局放行 + v2 BYPASS 提升
    private volatile boolean sessionAutoApprove = false;   // H2 对话级"自动审批/完全授权"的内存执行态；选择由 WorkspaceManager 持久化
    private volatile PermissionContext.Mode sessionModeOverride; // §12.2 会话级模式覆盖（不写盘、不影响其他会话）
    private volatile RuleStore ruleStore;           // v2 惰性构建（项目规则库；项目门自己持有）
    /** 会话视图的规则库：只放本会话的临时规则，查询落到项目规则库（W14） */
    private volatile RuleStore sessionRules;
    private volatile Path projectSettings, localSettings;
    private volatile Path workspaceRoot;

    public ConfirmGate(Config config, ConfirmUi ui) {
        this.project = null;
        this.sessionId = null;
        this.config = config;
        this.ui = ui;
    }

    private ConfirmGate(ConfirmGate project, String sessionId) {
        this.project = project;
        this.sessionId = sessionId;
        this.config = project.config;
        this.ui = project.ui;
    }

    /** 这扇门读的配置（AgentLoop 给 hook 应急总闸 hooks.disableAll 绑定读取点用） */
    public Config config() { return config; }

    /**
     * W14：这扇门的会话视图。与项目门共享规则库（落盘的规则全项目一致）、工作区根、设置文件、
     * 确认界面和询问队列（同一时刻仍然只有一张确认卡）；会话模式、自动审批、临时允许规则、
     * 切入的 worktree 各会话各一份，互不影响。
     */
    public ConfirmGate forSession(String sessionId) {
        return new ConfirmGate(this, sessionId == null ? "" : sessionId.trim());
    }

    /**
     * 2.4.46 委托批：内置 browser 子 Agent 的浏览器工具用的派生确认门（子 Agent 循环的外层检查和工具里是同一个实例）。契约：
     * <ul>
     *   <li>共享父门的项目规则库和确认界面：POLICY / USER / PROJECT / LOCAL 的规则照常生效，deny、ask 的优先级不变，
     *       需要用户决定时还是同一张确认卡队列；</li>
     *   <li>只从父门带回会话层的 ALLOW 和 DENY（父会话明确允许过的，子不再问；父会话收回过的，子也绕不过）；
     *       其它来源的规则本来就在共享的规则链上，不另抄；</li>
     *   <li>不带父门的会话模式覆盖（BYPASS / FULL）、对话级自动审批、计划任务的扩展授权、审批窗口、无人值守标记：
     *       这些是父会话自己的执行态，子一律从头算（{@link #forSession} 新建的视图默认全空、全关）；</li>
     *   <li>子后来自己产生的会话规则只写进它自己的会话表，不反向写父门。</li>
     * </ul>
     *
     * @throws IllegalArgumentException parentGate 为 null
     */
    public static ConfirmGate forBrowserChild(ConfirmGate parentGate, String childSessionId) {
        if (parentGate == null) throw new IllegalArgumentException("parentGate == null");
        ConfirmGate g = parentGate.forSession(childSessionId);
        java.util.List<PermissionRule> inherited = parentGate.ruleSnapshot();
        if (inherited == null) return g;
        for (PermissionRule rule : inherited) {
            if (rule == null || rule.source != PermissionRule.Source.SESSION) continue;
            if (rule.toolName == null || rule.toolName.isEmpty()) continue;
            if (rule.behavior == PermissionRule.Behavior.ALLOW) g.sessionRules().sessionAllow(rule.toolName, rule.content);
            else if (rule.behavior == PermissionRule.Behavior.DENY) g.sessionRules().sessionDeny(rule.toolName, rule.content);
        }
        return g;
    }

    /** 会话视图对应的会话号；项目门为 null */
    public String sessionId() { return sessionId; }

    /** 这扇门信任的会话 worktree 根（没有切入就是 null）。会话视图各自记各自的（测试与诊断用） */
    public Path sessionWorktreeRoot() { return sessionWorktreeRoot; }

    /**
     * W14：计划任务的扩展授权（{@link com.minion.core.agent.AutomationGrants#covers}）。裁决为“要问用户”的调用如果落在
     * 授权范围内就直接放行——用户在创建这项任务时确认过；deny 规则照旧。回合结束由调用方清掉。
     * 记在门上而不是线程上：主循环的工具在线程池里执行，线程作用域传不过去。
     */
    public void setScheduledGrant(java.util.function.BiPredicate<String, JsonObject> covers) { this.scheduledGrant = covers; }
    private volatile java.util.function.BiPredicate<String, JsonObject> scheduledGrant;

    /** 项目门；自己就是项目门时返回 this */
    /** 根项目门（自己就是根时返回自己）。沿 project 链一直走到头：会话视图上面可能还套着一层视图
     *  （内置 browser 子 Agent 的派生门挂在父会话视图上），而询问锁、设置文件、工作区根、规则库缓存都只存在根门上，所有视图共用同一份 */
    private ConfirmGate owner() {
        ConfirmGate p = this;
        while (p.project != null) p = p.project;
        return p;
    }

    /** Relative paths in file tools are resolved against the active workspace, never JVM user.dir. */
    public void setWorkspaceRoot(Path root) {
        owner().workspaceRoot = root == null ? null : canonicalOrNormalized(root);
    }

    private Path workspaceRoot() { return owner().workspaceRoot; }

    // ==================== G2：后台子 agent 非交互作用域 ====================

    private static final ThreadLocal<Boolean> NON_INTERACTIVE = new ThreadLocal<Boolean>();
    private static final ThreadLocal<java.util.List<Path>> TRUSTED_EXECUTION_ROOTS =
            new ThreadLocal<java.util.List<Path>>();

    /** 后台子 agent 执行作用域：期间一切交互确认自动拒绝（不弹卡、不持锁等待）；前台路径不包则逐字不变。
     *  W13：处在冒泡作用域（{@link #bubblingFrom}）且界面支持时，改为带着来源标记交给用户决定。 */
    public static <T> T nonInteractive(java.util.function.Supplier<T> body) {
        Boolean prev = NON_INTERACTIVE.get();
        NON_INTERACTIVE.set(Boolean.TRUE);
        try { return body.get(); }
        finally {
            if (prev == null) NON_INTERACTIVE.remove(); else NON_INTERACTIVE.set(prev);
        }
    }

    public static boolean isNonInteractive() { return Boolean.TRUE.equals(NON_INTERACTIVE.get()); }

    // ==================== W13：后台子 Agent 的权限冒泡 ====================

    private static final ThreadLocal<String> BUBBLE_SOURCE = new ThreadLocal<String>();

    /** 工具线程的可恢复上下文快照；嵌套调用在 finally 恢复原线程状态。 */
    public static final class ExecutionContext {
        private final Boolean nonInteractive;
        private final java.util.List<Path> roots;
        private final String bubble;
        private final UserWaitListener listener;
        private ExecutionContext(Boolean nonInteractive,java.util.List<Path> roots,String bubble,UserWaitListener listener) {
            this.nonInteractive=nonInteractive;this.roots=roots;this.bubble=bubble;this.listener=listener;
        }
        public static ExecutionContext capture() {
            java.util.List<Path> roots=TRUSTED_EXECUTION_ROOTS.get();
            return new ExecutionContext(NON_INTERACTIVE.get(),roots==null?null:java.util.Collections.unmodifiableList(new java.util.ArrayList<Path>(roots)),
                    BUBBLE_SOURCE.get(),USER_WAIT_LISTENER.get());
        }
        private void install() {
            if(nonInteractive==null)NON_INTERACTIVE.remove();else NON_INTERACTIVE.set(nonInteractive);
            if(roots==null)TRUSTED_EXECUTION_ROOTS.remove();else TRUSTED_EXECUTION_ROOTS.set(roots);
            if(bubble==null)BUBBLE_SOURCE.remove();else BUBBLE_SOURCE.set(bubble);
            if(listener==null)USER_WAIT_LISTENER.remove();else USER_WAIT_LISTENER.set(listener);
        }
        public <T> T run(java.util.function.Supplier<T> body) {
            ExecutionContext previous=capture();install();
            try{return body.get();}finally{previous.install();}
        }
    }

    /**
     * 冒泡作用域：非交互作用域里遇到需要用户决定的确认时不再直接拒绝，而是带着来源标记（如「子Agent:c-3/worker」）
     * 交给界面并挂起等待。只对声明支持冒泡的界面生效（{@link ConfirmUi#supportsBubble}）；其余界面逐字保持“问 = 拒”。
     */
    public static <T> T bubblingFrom(String source, java.util.function.Supplier<T> body) {
        String previous = BUBBLE_SOURCE.get();
        BUBBLE_SOURCE.set(source == null || source.trim().isEmpty() ? null : source.trim());
        try { return body.get(); }
        finally { if (previous == null) BUBBLE_SOURCE.remove(); else BUBBLE_SOURCE.set(previous); }
    }

    /** 当前线程是否处在冒泡作用域里（诊断与测试用） */
    static String bubbleSource() { return BUBBLE_SOURCE.get(); }

    /** 当前提问的界面能否把后台的确认请求冒泡给用户 */
    public boolean supportsBubble() { return ui.supportsBubble(); }

    // ==================== W13：整条循环都无人值守（团队成员） ====================
    // 子 Agent 在自己的线程里跑工具，线程上的非交互作用域够用；团队成员是整条 AgentLoop，工具在线程池里执行，
    // 线程作用域传不过去。所以把“无人值守”记在这扇门上：需要用户决定时同样冒泡 / 拒绝，而不是卡在没人回答的询问上。

    /** null = 交互式；空串 = 无人值守、问即拒；其它 = 无人值守、需要用户决定时带着这个来源冒泡 */
    private volatile String unattendedSource;

    /**
     * 把这扇门标成无人值守。bubbleSource 为空 = 问答即拒；非空 = 需要用户决定时带着它冒泡到界面。
     * trustedRoot 是这条循环的可信执行根（worktree / 输出目录），在它之下的读写不按敏感路径逐次询问。
     */
    public void setUnattended(String bubbleSource, Path trustedRoot) {
        this.unattendedSource = bubbleSource == null ? "" : bubbleSource.trim();
        if (trustedRoot != null) setSessionWorktreeRoot(trustedRoot);
    }
    /** 这扇门是否无人值守：线程上带着非交互作用域，或者门上标了 */
    private boolean unattended() { return isNonInteractive() || unattendedSource != null; }

    /** 非交互作用域里的询问：处于冒泡作用域且界面支持时交给用户决定，否则拒绝 */
    private ConfirmUi.Decision bubbleOrReject(PermissionExplainer.Explanation ex, String prompt) {
        String threadSource = BUBBLE_SOURCE.get();
        final String source = threadSource != null ? threadSource
                : unattendedSource != null && !unattendedSource.isEmpty() ? unattendedSource : null;
        if (source == null || !ui.supportsBubble()) {
            DiagnosticLog.info("permission", "DENY non-interactive " + prompt);
            return ConfirmUi.Decision.REJECT;
        }
        DiagnosticLog.info("permission", "BUBBLE " + source + " " + prompt);
        return waitingForUser(() -> ui.askBubbled(source, ex, prompt));
    }

    /**
     * Trust only the already-authorized execution root for sensitive-path prompts.
     * Worktree/output isolation lives below .minion by design; without this scope the
     * background deny-on-ask path would reject the worker's own Read/Write calls.
     */
    public static <T> T nonInteractiveWithin(Path executionRoot, java.util.function.Supplier<T> body) {
        Boolean previousNonInteractive = NON_INTERACTIVE.get();
        java.util.List<Path> previousRoots = TRUSTED_EXECUTION_ROOTS.get();
        java.util.List<Path> roots = previousRoots == null
                ? new java.util.ArrayList<Path>() : new java.util.ArrayList<Path>(previousRoots);
        if (executionRoot != null) roots.add(canonicalOrNormalized(executionRoot));
        NON_INTERACTIVE.set(Boolean.TRUE);
        TRUSTED_EXECUTION_ROOTS.set(roots);
        try { return body.get(); }
        finally {
            if (previousNonInteractive == null) NON_INTERACTIVE.remove();
            else NON_INTERACTIVE.set(previousNonInteractive);
            if (previousRoots == null) TRUSTED_EXECUTION_ROOTS.remove();
            else TRUSTED_EXECUTION_ROOTS.set(previousRoots);
        }
    }

    /** 会话切入的 worktree（EnterWorktree）：它在外层 .minion 之下，文件工具不该因此每次都弹敏感路径确认；
     *  worktree 内部的 .git / .minion / .vscode 照旧敏感（sensitiveTarget 只剥掉可信根自己的祖先段）。 */
    private volatile Path sessionWorktreeRoot;
    public void setSessionWorktreeRoot(Path root) {
        sessionWorktreeRoot = root == null ? null : canonicalOrNormalized(root);
    }

    private Path trustedExecutionRoot(Path path) {
        if (path == null) return null;
        java.util.List<Path> roots = TRUSTED_EXECUTION_ROOTS.get();
        if (roots == null) {
            Path session = sessionWorktreeRoot;
            if (session == null) return null;
            roots = java.util.Collections.singletonList(session);
        }
        Path normalized = canonicalOrNormalized(path);
        Path best = null;
        for (Path root : roots) {
            if (normalized.startsWith(root) && (best == null || root.getNameCount() > best.getNameCount()))
                best = root;
        }
        return best;
    }

    /**
     * Only strip the trusted execution root's own ancestors (for example the worktree's outer
     * .minion prefix). Sensitive segments inside that root still ask/deny as usual.
     */
    private boolean sensitiveTarget(Path lexical, Path real) {
        if (hasUnresolvedSymlink(lexical)) return true; // dangling link: fail closed
        Path root = trustedExecutionRoot(lexical);
        if (root == null) root = trustedExecutionRoot(real);
        if (root == null)
            return com.minion.core.security.permission.SensitivePaths.hits(lexical)
                    || com.minion.core.security.permission.SensitivePaths.hits(real);
        Path safeReal = canonicalOrNormalized(real);
        if (!safeReal.startsWith(root)) return true; // symlink/junction escape through an authorized root
        Path canonicalLexical = canonicalOrNormalized(lexical);
        Path relativeLexical = canonicalLexical != null && canonicalLexical.startsWith(root)
                ? root.relativize(canonicalLexical) : lexical;
        Path relativeReal = root.relativize(safeReal);
        return com.minion.core.security.permission.SensitivePaths.hits(relativeLexical)
                || com.minion.core.security.permission.SensitivePaths.hits(relativeReal);
    }

    private static boolean hasUnresolvedSymlink(Path path){
        Path probe=path==null?null:path.toAbsolutePath().normalize();
        while(probe!=null){
            if(Files.isSymbolicLink(probe)&&!Files.exists(probe))
                return true;
            probe=probe.getParent();
        }
        return false;
    }

    private void notifyUserWait(boolean started){
        UserWaitListener listener=USER_WAIT_LISTENER.get();
        if(listener==null)return;
        try{listener.waiting(started);}
        catch(RuntimeException listenerFailed){DiagnosticLog.warn("permission","等待通知的监听器出错: "+listenerFailed);}
    }
    /** 嵌套等待的深度：W13 起冒泡询问套在“排队等询问锁”的等待里，只由最外层通知监听器（开始、结束各一次） */
    private static final ThreadLocal<int[]> WAIT_DEPTH = new ThreadLocal<int[]>();

    private ConfirmUi.Decision waitingForUser(java.util.function.Supplier<ConfirmUi.Decision> ask){
        int[] depth=WAIT_DEPTH.get();
        if(depth==null){depth=new int[1];WAIT_DEPTH.set(depth);}
        String waitSessionId=sessionId();
        if(depth[0]++==0){ConfirmWaitRegistry.begin(waitSessionId);notifyUserWait(true);}
        try{return ask.get();}
        finally{if(--depth[0]==0){WAIT_DEPTH.remove();ConfirmWaitRegistry.end(waitSessionId);notifyUserWait(false);}}
    }

    private ConfirmUi.Decision askUser(String prompt) {
        ConfirmUi.Decision d = askUserOrBubble(null, prompt);
        return d != null ? d : waitingForUser(()->ui.ask(prompt));
    }

    private ConfirmUi.Decision askUserDetailed(PermissionExplainer.Explanation ex, String prompt) {
        ConfirmUi.Decision d = askUserOrBubble(ex, prompt);
        return d != null ? d : waitingForUser(()->ui.askDetailed(ex, prompt));
    }

    /** 不经界面就能定的结论：自动批准，或非交互作用域（冒泡给用户 / 拒绝）；返回 null = 需要交给界面询问 */
    private ConfirmUi.Decision askUserOrBubble(PermissionExplainer.Explanation ex, String prompt) {
        if (sessionAutoApprove) {
            DiagnosticLog.info("permission", "ALLOW session-auto " + prompt);
            return ConfirmUi.Decision.APPROVE;
        }
        if (unattended()) return bubbleOrReject(ex, prompt);
        return null;
    }

    /** §12.2 设置当前会话权限模式（仅影响本会话，不落盘）；未知模式返回 false */
    public synchronized boolean setSessionPermissionMode(String rawMode) {
        PermissionContext.Mode parsed = PermissionContext.parseMode(rawMode);
        if (parsed == null) return false;
        this.sessionModeOverride = parsed;
        this.sessionBypass = (parsed == PermissionContext.Mode.BYPASS);
        return true;
    }

    /** H2：清除会话模式覆盖，回到全局 config 默认（选择器"默认"项） */
    public synchronized void clearSessionPermissionMode() {
        this.sessionModeOverride = null;
        this.sessionBypass = false;
        DiagnosticLog.info("permission", "SESSION mode-override cleared");
    }

    /** H2：对话级自动审批——凡裁决为 ask 的一律自动 APPROVE（主/子agent、前台/后台都不弹卡）；
     *  deny 裁决与 plan 只读拦截不受影响。本字段是运行态，持久化由 SessionManager/WorkspaceManager 负责。 */
    public synchronized void setSessionAutoApprove(boolean on) {
        this.sessionAutoApprove = on;
        DiagnosticLog.info("permission", "SESSION auto-approve " + (on ? "ON" : "OFF"));
    }

    public boolean sessionAutoApprove() { return sessionAutoApprove; }

    /** 当前生效的权限模式（会话覆盖优先于全局 config） */
    public PermissionContext.Mode effectiveMode() {
        if (sessionBypass) return PermissionContext.Mode.BYPASS;
        PermissionContext.Mode ov = sessionModeOverride;
        return ov != null ? ov : PermissionContext.mapLegacyMode(config.permissionMode());
    }

    /**
     * §12.2 应用宿主 can_use_tool 返回的会话级 permissionUpdates（仅写会话规则层，不落盘、
     * 不能覆盖策略 deny）。支持每项含 {@code behavior}（allow/deny/ask）、{@code tool}、可选 {@code pattern}。
     */
    public synchronized void applySessionPermissionUpdates(com.google.gson.JsonArray updates) {
        if (updates == null || updates.size() == 0) return;
        RuleStore store = rules();
        for (int i = 0; i < updates.size(); i++) {
            if (!updates.get(i).isJsonObject()) continue;
            JsonObject item = updates.get(i).getAsJsonObject();
            String behavior = item.has("behavior") && !item.get("behavior").isJsonNull()
                    ? item.get("behavior").getAsString().trim().toLowerCase(java.util.Locale.ROOT) : "";
            String tool = item.has("tool") && !item.get("tool").isJsonNull()
                    ? item.get("tool").getAsString().trim() : "";
            String pattern = item.has("pattern") && !item.get("pattern").isJsonNull()
                    ? item.get("pattern").getAsString().trim() : null;
            if (tool.isEmpty()) continue;
            if ("allow".equals(behavior)) store.sessionAllow(tool, pattern);
            else if ("deny".equals(behavior)) store.sessionDeny(tool, pattern);
            else if ("ask".equals(behavior)) store.sessionAsk(tool, pattern);
        }
    }

    /** 本会话生效的会话层拒绝规则（SDK 宿主 permissionUpdates 写入的 deny）：供压缩强事实写明哪些工具的授权已被收回。只读。 */
    public synchronized java.util.List<PermissionRule> sessionDenyRules() {
        java.util.List<PermissionRule> out = new java.util.ArrayList<PermissionRule>();
        for (PermissionRule rule : rules().snapshot())
            if (rule.behavior == PermissionRule.Behavior.DENY && rule.source == PermissionRule.Source.SESSION) out.add(rule);
        return out;
    }

    /**
     * §12.2 仅运行权限策略评估（不弹 ConfirmUi），供 SDK 双向模式在调用宿主 can_use_tool 前后
     * 执行完整 13 步权限管线（含只读数据工作流前置、敏感路径与内容级 deny）。
     */
    public synchronized PermissionEngine.Verdict evaluatePolicy(Tool tool, JsonObject args) {
        if (readOnlyDataWorkflowDeny(tool, args)) {
            return PermissionEngine.Verdict.deny(0, "read-only 模式禁止数据写入工作流");
        }
        String content = contentOf(tool, args);
        java.util.List<Path> targets=pathsOf(tool.name(),args);
        PermissionContext.ToolCheck tc = toolCheckFor(tool, args);
        if (tool instanceof com.minion.core.tools.mcp.McpProxyTool
                && rules().has(((com.minion.core.tools.mcp.McpProxyTool) tool).serverWhitelistKey(),
                        null, PermissionRule.Behavior.ALLOW)
                && !rules().has(tool.name().toLowerCase(java.util.Locale.ROOT), null, PermissionRule.Behavior.DENY)) {
            return PermissionEngine.Verdict.allow(6, "mcp-server allow 规则");
        }
        // 只评估、不执行：不带给窗口键，窗口放行在这条路径上不会出现，也就不会扣次数
        return evaluateTargets(tool.name(), content, targets, tc, isBash(tool) && content != null, null);
    }

    /**
     * 对工具涉及的全部目标路径各跑一遍 13 步裁决：全部放行才放行，任一被拒即拒绝，否则取第一个需要询问的结论。
     * 2026-12-01 审查：以前只对第一个目标求值——ApplyPatch 把无害文件排在首位，就能绕过针对另一个目录的
     * deny 规则；反过来，放行规则只覆盖第一个目标所在的目录时，整份补丁也会被放行。敏感路径本来就遍历全部目标。
     * 调用方持有锁（读会话模式与规则库）。
     *
     * <p>shell = 这是 Bash 的一条命令：内容级规则按 {@link #evaluateBash} 的口径判。
     *
     * <p>windowKey = 会话短时审批窗口的键（P0-3 功能 B），只有本地确认路径传、只评估的路径传 null。
     * 返回之后 {@link #verdictReliesOnWindow} 说明这次放行有没有用到窗口：只要有一个目标靠窗口放行就算用到，由调用方扣一次。
     */
    private PermissionEngine.Verdict evaluateTargets(String toolName, String content, java.util.List<Path> targets,
                                                     PermissionContext.ToolCheck tc, boolean shell, String windowKey) {
        if (targets.isEmpty()) targets = java.util.Collections.<Path>singletonList(null);
        boolean sensitive = false;
        for (Path candidate : targets) sensitive |= sensitiveTarget(candidate, toReal(candidate));
        PermissionEngine engine = new PermissionEngine();
        PermissionEngine.Verdict allowed = null, ask = null;
        boolean windowUsed = false;
        for (Path target : targets) {
            // acceptEdits / workspace-write 只对“全部目标都在同一个根里”的工具调用生效（与原先对首个目标的判定一致）
            Path contextRoot = target == null ? workspaceRoot() : effectiveWorkspaceRoot(target);
            if (contextRoot != null)
                for (Path candidate : targets)
                    if (candidate != null && !canonicalOrNormalized(candidate).startsWith(contextRoot)) { contextRoot = null; break; }
            PermissionContext ctx = new PermissionContext(effectiveMode(), tc, false, sensitive, target, toReal(target), contextRoot, windowKey);
            PermissionEngine.Verdict v = shell ? evaluateBash(engine, toolName, content, rules(), ctx)
                    : engine.evaluate(toolName, content, rules(), ctx);
            if (v.denied()) { verdictReliesOnWindow = false; return v; }
            if (v.allowed()) {
                if (isWindowAllow(v)) windowUsed = true;
                if (allowed == null) allowed = v;
            }
            else if (ask == null) ask = v;
        }
        verdictReliesOnWindow = windowUsed;
        return ask != null ? ask : allowed;
    }

    /**
     * Bash 的内容级规则按「真正要执行的命令」判（2026-12-10 复核；旧引擎的 {@link CommandWhitelist} 是同一个口径）。
     * 拒绝 / 询问规则两种写法都查：原命令全文、去掉包装之后的那条。放行规则只认去掉包装之后的那条——
     * 规则 {@code Bash(mvn:*)} 照样放行 {@code env X=1 mvn clean}，规则 {@code Bash(env:*)} 不再放行 {@code env X=1 rm -rf /}。
     * 包装认不出、或者命令里带替换 / 文件重定向时（{@link BashRuleTarget#forAllow} 返回 null），内容级放行规则
     * 一律不生效——对一条「没有内容」的命令求值即可：内容级规则都不命中，只剩 bypass 和整工具放行，否则询问。
     *
     * <p>两种写法哪一种「明确要问」（第 4～8 步：ask 规则、敏感路径、工具自检）就问；第 13 步的默认询问不算——
     * 原命令全文没有命中放行规则、去掉包装之后的那条命中了，正是 {@code env X=1 mvn clean} 配规则 {@code Bash(mvn:*)} 的正常情形。
     * dontAsk 模式下默认询问被收紧成 DENY@13，同样不算拒绝（2026-12-10 终审）：否则带包装的命令在 dontAsk 下
     * 进不到解包放行那一步，配了 {@code Bash(mvn:*)}，{@code env X=1 mvn test} 照样被拒。第 13 步只可能是默认询问，
     * 真正的拒绝规则都带自己的步骤号。
     */
    private PermissionEngine.Verdict evaluateBash(PermissionEngine engine, String toolName, String command,
                                                  RuleStore rules, PermissionContext ctx) {
        PermissionEngine.Verdict raw = engine.evaluate(toolName, command, rules, ctx);
        String target = BashRuleTarget.forAllow(command);
        if (target == null) {
            if (raw.denied() || explicitAsk(raw)) return raw;
            return engine.evaluate(toolName, null, rules, ctx);
        }
        if (target.equals(command.trim())) return raw;
        PermissionEngine.Verdict unwrapped = engine.evaluate(toolName, target, rules, ctx);
        if (raw.denied() && raw.step != 13) return raw;
        if (unwrapped.denied()) return unwrapped;
        if (explicitAsk(raw)) return raw;
        if (explicitAsk(unwrapped)) return unwrapped;
        return unwrapped;
    }

    /** 第 13 步是「没有规则说了算」的默认询问，不是哪条规则要求问 */
    private static boolean explicitAsk(PermissionEngine.Verdict v) {
        return v.needsAsk() && v.step != 13;
    }

    /** §4.8 SSH TOFU 首次主机指纹确认：不走规则，直接问用户；APPROVE 系（一次/白名单/会话）均算信任 */
    public boolean askHostKeyTrust(String host, int port, String fingerprint) {
        ConfirmUi.Decision d = askUser("SSH 首次连接未知主机: " + host + ":" + port
                + "\n主机公钥指纹: " + fingerprint
                + "\n确认信任并记录到 known_hosts？（拒绝将不发送任何凭据）");
        return d == ConfirmUi.Decision.APPROVE || d == ConfirmUi.Decision.APPROVE_WHITELIST
                || d == ConfirmUi.Decision.APPROVE_SESSION;
    }

    /**
     * §4.7 PreToolUse permissionDecision=ask 的显式询问：hook ask 必须真正问到用户，
     * 不能被低危直通路径吞掉（只收紧不放宽）；拒绝/关闭视为否。
     */
    public boolean hookAsk(Tool tool, com.google.gson.JsonObject args) {
        String detail = highRiskDetail(tool, args);
        ConfirmUi.Decision d = askUser("! Hook 要求确认 " + detail);
        DiagnosticLog.info("permission", (d == ConfirmUi.Decision.APPROVE
                || d == ConfirmUi.Decision.APPROVE_WHITELIST
                || d == ConfirmUi.Decision.APPROVE_SESSION ? "ALLOW" : "DENY")
                + " hook-ask " + detail);
        return d == ConfirmUi.Decision.APPROVE || d == ConfirmUi.Decision.APPROVE_WHITELIST
                || d == ConfirmUi.Decision.APPROVE_SESSION;
    }

    /** §4.8：ssh.strictHostKey（默认 true）；false 时 SshExecutor 回退 StrictHostKeyChecking=no */
    public boolean sshTofuEnabled() { return config.sshStrictHostKey(); }

    /** 项目/本地层 settings.json（SessionManager 装配时按 workspace 注入；规则下次构建时生效）。全项目共享：写在项目门上 */
    public void setProjectSettings(Path projectSettings, Path localSettings) {
        ConfirmGate owner = owner();
        owner.projectSettings = projectSettings;
        owner.localSettings = localSettings;
        owner.ruleStore = null;   // 失效重建
    }

    private Path projectSettingsFile() { return owner().projectSettings; }

    private Path localSettingsFile() { return owner().localSettings; }

    /** 返回 true = 放行执行 */
    public boolean check(Tool tool, JsonObject args) {
        if (readOnlyDataWorkflowDeny(tool, args)) return false;
        if (config.permissionEngineV2()) return checkV2(tool, args);
        synchronized (this) { return checkLegacy(tool, args); }
    }

    // ==================== V68 read-only 数据工作流前置（两种引擎共用） ====================

    /** P1-D：Plan 模式下经信任目录证明 isReadOnly 的 MCP 工具按只读自检 ALLOW 放行；其它模式 toolCheck 完全不变（不附带免审） */
    private PermissionContext.ToolCheck toolCheckFor(Tool tool, JsonObject args) {
        if (effectiveMode() == PermissionContext.Mode.PLAN && tool.isReadOnly(args)) return PermissionContext.ToolCheck.ALLOW;
        return tool.isHighRisk(args) ? PermissionContext.ToolCheck.PASSTHROUGH : PermissionContext.ToolCheck.ALLOW;
    }

    private boolean readOnlyDataWorkflowDeny(Tool tool, JsonObject args) {
        if (effectiveMode() != PermissionContext.Mode.PLAN) return false;
        String action = args.has("action") && !args.get("action").isJsonNull()
                ? args.get("action").getAsString().toLowerCase(java.util.Locale.ROOT) : "";
        if ((tool instanceof com.minion.core.tools.data.ExcelTool && !com.minion.core.tools.data.ExcelTool.readOnlyAction(action))
                || (tool instanceof com.minion.core.tools.data.DocumentTool && !com.minion.core.tools.data.DocumentTool.readOnlyAction(action))
                || (tool instanceof com.minion.core.tools.data.ExcelTool && args.has("filter") && !args.get("filter").isJsonNull() && !args.get("filter").getAsString().trim().isEmpty())) {
            DiagnosticLog.info("permission", "DENY read-only data workflow " + tool.name() + "." + action);
            return true;
        }
        return false;
    }

    // ==================== v2：13 步裁决 + 交互 ====================

    /** 裁决之后还需要用户回答的部分 */
    private static final class PendingAsk {
        final PermissionExplainer.Explanation explanation;
        final String detail, content;
        /** 产生这次询问的裁决步号：只有第 13 步默认询问才可能开审批窗口 */
        final int step;
        /** 这次调用的参数规范形式（参数为空时是 null）：开窗口时用的就是裁决时那一个值 */
        final String windowKey;
        /** 用户在确认卡上编辑的规则文本（「允许并写规则」）：还在询问锁里就读出来，见 askInTurn */
        String editedRule;
        PendingAsk(PermissionExplainer.Explanation explanation, String detail, String content, int step, String windowKey) {
            this.explanation = explanation; this.detail = detail; this.content = content;
            this.step = step; this.windowKey = windowKey;
        }
    }

    /** 最近一次 evaluateTargets 的放行是否用到了任何一个目标上的审批窗口（多目标也只记一个「用到了」）；持锁读写 */
    private boolean verdictReliesOnWindow;

    /** 等用户回答期间串行化询问：同一时刻只有一个询问在等回答；不与裁决阶段共用 ConfirmGate 自己的监视器。
     *  全项目一把（会话视图用的是项目门的）：不同对话的确认卡照样排队，不会叠在一起 */
    private final java.util.concurrent.locks.ReentrantLock askLock = new java.util.concurrent.locks.ReentrantLock(true);

    /** 此刻调用线程是不是正拿着询问锁。测试用：断言某一步发生在锁里 */
    boolean askLockHeldByCurrentThread() { return owner().askLock.isHeldByCurrentThread(); }

    /** v2：裁决阶段持锁（读会话模式与规则库），询问阶段不持锁。确认卡可能开很久（用户离开了），
     *  持锁等用户会让后台子 Agent 的每一次工具调用都卡在这把锁上——它们与主循环共用同一个确认门，
     *  而协调器的超时照常计时（2026-12-01 审查）。裁决顺序本身不变。 */
    private boolean checkV2(Tool tool, JsonObject args) {
        Object outcome;
        synchronized (this) { outcome = adjudicate(tool, args); }
        if (outcome instanceof Boolean) return (Boolean) outcome;
        PendingAsk pending = (PendingAsk) outcome;
        // W13：排队等前一张确认卡的时间同样算“等用户”（监听器据此不扣子任务执行时限与根任务墙钟）——先登记等待，再排询问队列
        ConfirmUi.Decision d = waitingForUser(() -> askInTurn(pending));
        synchronized (this) { return applyUserDecision(tool, args, pending, d); }
    }

    /** 排队问用户（持询问锁）。回合已被停止——线程带着中断标志进来，或排队中被中断——时拿不到锁，
     *  直接按拒绝返回，不再弹卡 */
    private ConfirmUi.Decision askInTurn(PendingAsk pending) {
        try { owner().askLock.lockInterruptibly(); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return ConfirmUi.Decision.REJECT; }
        try {
            String prompt = "! 高危操作 " + pending.detail;
            ConfirmUi.Decision d = askUserOrBubble(pending.explanation, prompt);
            if (d == null) d = ui.askDetailed(pending.explanation, prompt);
            // 「允许并写规则」要带用户编辑的规则文本。还在询问锁里就把它读出来：界面上的那份文本是所有对话共用的，
            // 放了锁再读，中间可能已经排进别的对话的询问，读到的就是别人卡上的文字（2026-12-10 审计 P1 #27）
            pending.editedRule = ui.editedRule();
            return d;
        } finally { owner().askLock.unlock(); }
    }

    /** 裁决（持锁调用）：返回 Boolean.TRUE / FALSE（已判定）或 PendingAsk（需要问用户） */
    private Object adjudicate(Tool tool, JsonObject args) {
        String content = contentOf(tool, args);
        java.util.List<Path> targets=pathsOf(tool.name(),args);
        // §2.1 工具自检接线前的过渡映射：低危工具（isHighRisk=false）按自检 allow 放行（等价 V68
        // 不弹窗行为，经第 10 步生效、仍受 1-8 步 deny/ask/safetyCheck 约束）；高危工具走完整管线
        PermissionContext.ToolCheck tc = toolCheckFor(tool, args);
        // MCP 整 server allow 规则（§3.7）：server 键形如 mcp:<server>，作为独立工具名域匹配
        if (tool instanceof com.minion.core.tools.mcp.McpProxyTool
                && rules().has(((com.minion.core.tools.mcp.McpProxyTool) tool).serverWhitelistKey(),
                        null, PermissionRule.Behavior.ALLOW)
                && !rules().has(tool.name().toLowerCase(java.util.Locale.ROOT), null, PermissionRule.Behavior.DENY)) {
            DiagnosticLog.info("permission", "ALLOW v2 mcp-server " + tool.name());
            return Boolean.TRUE;
        }
        boolean shell = isBash(tool) && content != null;
        // P0-3 功能 B：审批窗口的键是整份参数的规范形式，空参数（各种人工确认卡）为 null，不开窗也不被窗口放行。
        // 只在这条本地确认路径上传给引擎；evaluatePolicy 那条只评估的路径传 null。开关关着时连键都不算：
        // 每次高危调用不必白做一遍参数规范化，运行中把开关关掉之后已开的窗口也立刻不再生效（关着就是每次都问）
        String windowKey = config.permissionWindowEnabled() ? RuleStore.windowKey(args) : null;
        PermissionEngine.Verdict v = evaluateTargets(tool.name(), content, targets, tc, shell, windowKey);
        if (v.allowed()) {
            // 唯一的真实放行点：放行用到了窗口，就在这里扣一次名额（多目标也只扣一次）
            if (verdictReliesOnWindow && !rules().consumeWindow(tool.name().toLowerCase(java.util.Locale.ROOT), windowKey)) {
                // 要用窗口却扣不到名额（刚过期、被清掉、并发下刚用完）：不放行也不拒绝，按没有窗口重新裁决，走原来的默认询问
                DiagnosticLog.info("permission", "ASK v2 window-unavailable " + tool.name());
                v = evaluateTargets(tool.name(), content, targets, tc, shell, null);
            } else {
                DiagnosticLog.info("permission", "ALLOW v2 step" + v.step + " " + tool.name() + " " + v.reason);
                return Boolean.TRUE;
            }
        }
        if (v.denied()) {
            DiagnosticLog.info("permission", "DENY v2 step" + v.step + " " + tool.name() + " " + v.reason);
            return Boolean.FALSE;
        }
        // W14：计划任务的扩展授权——用户在创建这项任务时确认过。规则没有放行、也没有拒绝的调用，落在授权范围内就不再问；
        // deny 规则与内容级 deny 仍然在上一步生效（先判 deny，再看授权）
        java.util.function.BiPredicate<String, JsonObject> grant = scheduledGrant;
        if (grant != null && grant.test(tool.name(), args)) {
            DiagnosticLog.info("permission", "ALLOW scheduled-grant " + highRiskDetail(tool, args));
            return Boolean.TRUE;
        }
        // ask：交互决策（拒绝理由回传见 §10.3 UI 增强）
        String detail = highRiskDetail(tool, args);
        // §10.3 结构化解释（来源/风险/diff/可编辑规则建议）；默认实现回落纯文本询问
        PermissionExplainer.Explanation ex =
                PermissionExplainer.explain(v, tool, args, content);
        return new PendingAsk(ex, detail, content, v.step, windowKey);
    }

    private static boolean isWindowAllow(PermissionEngine.Verdict v) {
        return v.step == 12 && v.reason != null && v.reason.startsWith(PermissionEngine.WINDOW_ALLOW_PREFIX);
    }

    /** 用户回答之后（持锁调用）：按回答放行 / 拒绝 / 记规则 */
    private boolean applyUserDecision(Tool tool, JsonObject args, PendingAsk pending, ConfirmUi.Decision d) {
        String detail = pending.detail;
        if (d == ConfirmUi.Decision.APPROVE) {
            DiagnosticLog.info("permission", "ALLOW once(v2) " + detail);
            openApprovalWindow(tool, pending);
            return true;
        }
        if (d == ConfirmUi.Decision.REJECT) {
            DiagnosticLog.info("permission", "DENY user(v2) " + detail);
            return false;
        }
        if (d == ConfirmUi.Decision.APPROVE_WHITELIST) {
            rememberAllow(tool, args, pending.content, pending.explanation, pending.editedRule);
            return true;
        }
        if (d == ConfirmUi.Decision.APPROVE_SESSION) {
            rules().sessionAllow(tool.name(), null);   // 会话层整工具 allow（比 V68 全局 bypass 收紧）
            DiagnosticLog.info("permission", "ALLOW session(v2) " + detail);
            return true;
        }
        return false;
    }

    /**
     * P0-3 功能 B：用户在确认卡上点了「允许一次」之后，给本会话开一条短时审批窗口。开关、名单、时限、次数只来自
     * 宿主的 Config，工具参数里写什么都不算。五条全满足才开，缺一条就什么都不做、行为与没有这个功能时一样：
     * 开关打开；名单里有这个工具；这次询问是第 13 步默认询问；不是 Bash；参数非空（各种人工确认卡都是空参数）。
     * 仅托管（managedOnly）的项目里会话层的临时放行一律失效，窗口不会被认，所以也不开。
     */
    private void openApprovalWindow(Tool tool, PendingAsk pending) {
        if (!config.permissionWindowEnabled()) return;
        if (!approvalWindowLists(tool.name())) return;
        if (pending.step != 13) return;
        if (isBash(tool)) return;
        if (pending.windowKey == null) return;
        if (rules().managedOnly()) return;
        rules().addSessionApprovalWindow(tool.name(), pending.windowKey,
                config.permissionWindowTtlMs(), config.permissionWindowMaxUses());
    }

    /** 名单按逗号拆开、每项 trim、不分大小写；名单为空时谁都不在其中 */
    private boolean approvalWindowLists(String toolName) {
        for (String item : config.permissionWindowTools().split(","))
            if (item.trim().equalsIgnoreCase(toolName)) return true;
        return false;
    }

    /** P0-3 功能 B：清掉本会话视图的审批窗口（会话结束时调）；在项目门上调就是清项目门自己那一份 */
    public void clearSessionApprovalWindows() { rules().clearSessionApprovalWindows(); }

    /**
     * 用户选择「允许并写规则」（§10.3）：会话规则立即生效 + 按作用域落盘 settings.json
     * permissions.allow（原子写保留其他键；用户编辑文本优先）+ 落盘失败回落 V68 旧白名单。
     * 落盘成功后重建规则库（新规则经完整管线生效，不形成第二真源）。
     */
    private void rememberAllow(Tool tool, JsonObject args, String content,
            PermissionExplainer.Explanation ex, String editedRule) {
        String spec = editedRule != null && !editedRule.trim().isEmpty()
                ? editedRule.trim() : ex.suggestedRule;
        try {
            com.minion.core.security.permission.PermissionRule parsed =
                    com.minion.core.security.permission.PermissionRule.parse(spec,
                            com.minion.core.security.permission.PermissionRule.Behavior.ALLOW,
                            com.minion.core.security.permission.PermissionRule.Source.PROJECT);
            rules().sessionAllow(parsed.toolName, parsed.content);   // 会话层立即生效（含内容限定）
        } catch (Exception bad) {
            rules().sessionAllow(tool.name(), null);
        }
        Path settingsFile = "local".equals(ex.ruleScope) ? localSettingsFile() : projectSettingsFile();
        if (settingsFile != null) {
            try {
                com.minion.core.security.permission.RuleWriter.writeAllow(settingsFile, spec);
                DiagnosticLog.info("permission", "RULE saved " + spec + " → " + settingsFile);
                invalidateRules();   // 下次构建重读（新规则经完整管线生效）
                return;
            } catch (Exception e) {
                DiagnosticLog.warn("permission", "规则落盘失败（会话规则仍生效）: " + e.getMessage());
            }
        }
        // 落盘不可用（无 workspace 注入）或失败：回落 V68 旧白名单双写
        if (isBash(tool) && args.has("command")) {
            config.appendWhitelist("confirm.whitelist.commands",
                    BashRuleTarget.prefixWord(args.get("command").getAsString()));
        } else {
            config.appendWhitelist("confirm.whitelist.tools", tool.name());
        }
    }

    private RuleStore rules() {
        if (project != null) return sessionRules();
        RuleStore rs = ruleStore;
        if (rs == null) {
            synchronized (this) {
                if (ruleStore == null) {
                    rs = new RuleStore();
                    String programData = System.getenv("ProgramData");
                    if (programData != null)
                        rs.addSource(Paths.get(programData, "minion", "settings.json"), PermissionRule.Source.POLICY);
                    Path jarDir = config.jarDir();
                    if (jarDir != null)
                        rs.addSource(jarDir.resolve(".minion").resolve("settings.json"), PermissionRule.Source.USER);
                    if (projectSettings != null)
                        rs.addSource(projectSettings, PermissionRule.Source.PROJECT);
                    if (localSettings != null)
                        rs.addSource(localSettings, PermissionRule.Source.LOCAL);
                    rs.migrateLegacyWhitelist(config);
                    ruleStore = rs;
                }
                rs = ruleStore;
            }
        }
        return rs;
    }

    /** 会话视图的规则库：自己的表只放本会话的临时规则，其余查询落到项目规则库；项目规则库重建后跟着换上级 */
    private RuleStore sessionRules() {
        RuleStore view = sessionRules;
        if (view == null) {
            synchronized (this) {
                if (sessionRules == null) sessionRules = project.rules().sessionView();
                view = sessionRules;
            }
        }
        view.follow(project.rules());
        return sessionRules;
    }

    /** 规则落盘之后让规则库下次重读。会话视图重建的是项目规则库——落盘的规则全项目都看得见；临时规则留着 */
    private void invalidateRules() {
        ConfirmGate owner = owner();
        synchronized (owner) { owner.ruleStore = null; }
    }

    /** 工具级内容：Bash / Process / SshExec 的命令全文、Python 的代码或脚本路径。
     *  以前只有 BashTool 提供，针对 Python、Process、SshExec 的内容级 deny / ask / allow 规则永远匹配不上
     *  （MCP 用 server 键前缀待 §4.1 命名统一后接入） */
    private static String contentOf(Tool tool, JsonObject args) {
        if (args == null) return null;
        if ((isBash(tool) || tool instanceof com.minion.core.tools.dev.ProcessTool
                || tool instanceof com.minion.core.tools.ssh.SshExecTool)
                && args.has("command") && args.get("command").isJsonPrimitive())
            return args.get("command").getAsString();
        if (tool instanceof com.minion.core.tools.python.PythonTool) {
            if (args.has("code") && args.get("code").isJsonPrimitive() && !args.get("code").getAsString().trim().isEmpty())
                return args.get("code").getAsString();
            if (args.has("path") && args.get("path").isJsonPrimitive()) return args.get("path").getAsString();
        }
        return null;
    }

    private java.util.List<Path> pathsOf(String toolName,JsonObject args){
        java.util.List<String> raw=new java.util.ArrayList<String>();
        if(args==null)return new java.util.ArrayList<Path>();
        if(args.has("path")&&args.get("path").isJsonPrimitive())raw.add(args.get("path").getAsString());
        if(args.has("outputPath")&&args.get("outputPath").isJsonPrimitive()&&!args.get("outputPath").isJsonNull())
            raw.add(args.get("outputPath").getAsString());
        if("ApplyPatch".equals(toolName))
            raw.addAll(com.minion.core.tools.ApplyPatchTool.targetPaths(text(args,"patch")));
        java.util.List<Path> out=new java.util.ArrayList<Path>();
        java.util.List<Path> roots=TRUSTED_EXECUTION_ROOTS.get();
        Path base=roots!=null&&!roots.isEmpty()?roots.get(roots.size()-1):workspaceRoot();
        for(String item:raw){
            if(item==null||item.trim().isEmpty())continue;
            try{
                Path value=Paths.get(item);
                out.add((value.isAbsolute()?value:(base==null?value.toAbsolutePath():base.resolve(value))).normalize());
            }catch(RuntimeException invalid){/* malformed target stays absent and fails closed downstream */}
        }
        return out;
    }

    private Path effectiveWorkspaceRoot(Path target){
        Path trusted=trustedExecutionRoot(target);
        if(unattended())return trusted;
        return trusted!=null?trusted:workspaceRoot();
    }
    private static String text(JsonObject args,String key){
        return args!=null&&args.has(key)&&!args.get(key).isJsonNull()?args.get(key).getAsString():"";
    }

    private static Path toReal(Path path) {
        if (path == null) return null;
        return canonicalOrNormalized(path);
    }

    private static Path canonicalOrNormalized(Path path) {
        if (path == null) return null;
        try { return PathIdentity.canonical(path); }
        catch (Exception unavailable) { return path.toAbsolutePath().normalize(); }
    }

    // ==================== legacy：V68 原管线（permission.engine.v2=false 对照） ====================

    private boolean checkLegacy(Tool tool, JsonObject args) {
        if (!tool.isHighRisk(args)) return true;
        String mode = config.permissionMode();
        if ("read-only".equals(mode)) { if (tool.isReadOnly(args)) return true; DiagnosticLog.info("permission", "DENY read-only " + highRiskDetail(tool,args)); return false; }
        if ("full".equals(mode) || sessionBypass || config.confirmSkip()) { DiagnosticLog.info("permission", "ALLOW bypass " + highRiskDetail(tool,args)); return true; }
        if (isWhitelisted(tool, args)) { DiagnosticLog.info("permission", "ALLOW whitelist " + highRiskDetail(tool,args)); return true; }
        java.util.function.BiPredicate<String, JsonObject> grant = scheduledGrant;
        if (grant != null && grant.test(tool.name(), args)) { DiagnosticLog.info("permission", "ALLOW scheduled-grant " + highRiskDetail(tool,args)); return true; }

        String detail = highRiskDetail(tool, args);
        // ⚠ 在 mintty 默认字体链中渲染为 ?，高危确认用 ASCII 的 !
        ConfirmUi.Decision d = askUser("! 高危操作 " + detail);
        if (d == ConfirmUi.Decision.APPROVE) { DiagnosticLog.info("permission", "ALLOW once " + detail); return true; }
        if (d == ConfirmUi.Decision.REJECT) { DiagnosticLog.info("permission", "DENY user " + detail); return false; }
        if (d == ConfirmUi.Decision.APPROVE_WHITELIST) {
            addToWhitelist(tool, args);
            return true;
        }
        if (d == ConfirmUi.Decision.APPROVE_SESSION) {
            sessionBypass = true;
            return true;
        }
        return false;
    }

    // ==================== 旁路审批（越界读写；§4.3 统一前保持 V68 语义） ====================

    /** 越界读审批：开关开或会话放行 → 直接放行；否则弹确认（Y 放行本次 / N 拒绝 / A/W 置位会话放行）。
     *  W 对越界读按会话放行处理、不落持久化白名单（与高危操作的白名单语义区分，YAGNI）。 */
    public synchronized boolean checkReadOutside(Tool tool, JsonObject args, String path) {
        return checkOutside(tool, args, path, "越界读取");
    }

    /** 越界写审批（截图等输出类工具）：与越界读同语义，仅弹窗文案区分，避免"越界读取"误导 */
    public synchronized boolean checkWriteOutside(Tool tool, JsonObject args, String path) {
        return checkOutside(tool, args, path, "越界写入");
    }

    /** 空间外写审批（Write/Edit 越界写专用）：
     *  开关关 → 直接拒绝（不弹框，无视会话放行/确认跳过/白名单）；
     *  开关开 → 高危放行链：会话放行/确认跳过/白名单命中即放行，否则弹框。
     *  与 checkWriteOutside 语义不同，勿混用。 */
    public synchronized boolean checkEscapeWrite(Tool tool, JsonObject args, String path) {
        if (!config.writeAllowOutside()) return false;
        if (sessionBypass || config.confirmSkip()) return true;
        if (isWhitelisted(tool, args)) return true;
        ConfirmUi.Decision d = askUser("! 越界写入 " + tool.name() + " → " + path);
        if (d == ConfirmUi.Decision.APPROVE) return true;
        if (d == ConfirmUi.Decision.REJECT) return false;
        sessionBypass = true;
        return true;
    }

    private synchronized boolean checkOutside(Tool tool, JsonObject args, String path, String label) {
        if ("full".equals(config.permissionMode()) || config.readAllowOutside() || sessionBypass) return true;
        if ("read-only".equals(config.permissionMode()) && "越界写入".equals(label)) { DiagnosticLog.info("permission", "DENY read-only outside-write " + path); return false; }
        String detail = tool.name() + " → " + path;
        ConfirmUi.Decision d = askUser("! " + label + " " + detail);
        if (d == ConfirmUi.Decision.APPROVE) return true;
        if (d == ConfirmUi.Decision.REJECT) return false;
        sessionBypass = true;
        return true;
    }

    // ==================== 共用辅助 ====================

    /** 是不是 Bash 工具：按类型认，也按名字认。团队成员的工具外面包了一层角色口径（TeamRoleTools.Gated），对外仍叫 Bash——
     *  只按类型认的话，成员的命令没有“内容”：按命令写的规则（如 Bash(git push*)）匹配不上，确认卡上也只写着“Bash”
     *  看不到要批准的是哪条命令（2026-12-10 审计 P1 #25） */
    private static boolean isBash(Tool tool) {
        return tool instanceof BashTool || "Bash".equalsIgnoreCase(tool.name());
    }

    private boolean isWhitelisted(Tool tool, JsonObject args) {
        String toolName = tool.name().toLowerCase();
        if (config.whitelistTools().contains(toolName)) return true;
        // MCP 整 server 放行：白名单配置 mcp:<server>（v2.4 §3.7——免确认只认用户存过的 allow 规则）
        if (tool instanceof com.minion.core.tools.mcp.McpProxyTool
                && config.whitelistTools().contains(((com.minion.core.tools.mcp.McpProxyTool) tool).serverWhitelistKey()))
            return true;
        if (isBash(tool) && args.has("command")) {
            return CommandWhitelist.matches(args.get("command").getAsString(), config.whitelistCommands());
        }
        return false;
    }

    private void addToWhitelist(Tool tool, JsonObject args) {
        if (isBash(tool) && args.has("command")) {
            config.appendWhitelist("confirm.whitelist.commands",
                    BashRuleTarget.prefixWord(args.get("command").getAsString()));
        } else {
            config.appendWhitelist("confirm.whitelist.tools", tool.name());
        }
    }

    private String highRiskDetail(Tool tool, JsonObject args) {
        String own = tool.riskDetail(args);   // 工具自己说得清的（脚本工具等没有命令参数的动态工具）优先
        if (own != null && !own.trim().isEmpty()) return own;
        if (isBash(tool) && args.has("command")) {
            return "Bash → " + args.get("command").getAsString();
        }
        if (args.has("path")) {
            return tool.name() + " → " + args.get("path").getAsString();
        }
        return tool.name();
    }

    /** 测试与诊断：当前规则快照 */
    public java.util.List<PermissionRule> ruleSnapshot() { return rules().snapshot(); }
}
