package com.minion.core.hooks;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.diagnostics.DiagnosticLog;
import com.minion.core.tools.ProcessCleanup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * CC 语义 Hook 系统（开发说明 v2.4 §4.7；hooks.enabled 只管用户项目 hook 且未显式配置时保持旧行为）。
 *
 * <p>事件点：PreToolUse、PostToolUse、PostToolUseFailure、Notification、UserPromptSubmit、
 * SessionStart、SessionEnd、Stop、SubagentStart、SubagentStop、PreCompact、PostCompact、
 * PermissionRequest、InstructionsLoaded。
 *
 * <p>配置 {root}/.minion/cc-hooks.json（CC 结构）：{@code {"hooks":{"PreToolUse":[
 * {"matcher":"Bash|Write","hooks":[{"type":"command","command":"...","timeout":5000}]}]}}}。
 * 快照批准制沿 V68 信任模型：配置哈希经用户确认（approve）后才执行，改动即失效——
 * §4.7 的 10.9 可执行配置复核在此以更强口径先行落地。
 *
 * <p>matcher 三态：空/`*` 全匹配；纯字母数字+`|` 精确/列表；否则正则（非法记日志返回 false）。
 * stdin JSON：session_id、transcript_path、cwd、permission_mode、hook_event_name + tool_name/tool_input
 * （工具事件）+ tool_response（PostToolUse）。stdout JSON：continue、decision(approve|block)、reason、
 * systemMessage、permissionDecision(allow/deny/ask)、updatedInput（须重新过输入校验与权限管线）。
 *
 * <p><b>退出码 2 = 阻断</b>，stderr 反馈模型。超时默认 600s（SessionEnd 1.5s）；超时杀进程树后按
 * hooks.timeoutBehavior 处理（ask=按 ask，默认；deny=阻断），启动失败/输出畸形/进程异常仍按 ask 处理；
 * headless 由调用方把 ask 转 deny。hooks.enabled 只控制显式配置下的用户项目 hook，插件/安全策略 hook 不看它，
 * 全部 hook 的唯一紧急总闸是 hooks.disableAll。同事件多 hook 并行，权限决策按最严格合并。Hook allow 不跳过任何工具自检、
 * safetyCheck 或宿主权限回调（PreToolUse 先于权限管线但只收紧不放宽）。
 *
 * <p>2026-12-07（内网效能升级 W6）：除了项目的 cc-hooks.json，还可以附着<b>插件 hook</b>
 * （{@link PluginHook}，来自插件包的 hooks/hooks.json）。两者共用事件点、匹配与执行，区别是：
 * 插件 hook 在插件目录里运行，信任规格记在 jar 目录的用户级信任库（类型 plugin），执行前按它逐条复核；
 * 装配方只附着已批准的条目。hook 进程现在挂进 Windows Job，正常退出后它留下的后台子孙进程一并结束。
 */
public final class HookSystem {

    public static final String PRE_TOOL_USE = "PreToolUse";
    public static final String POST_TOOL_USE = "PostToolUse";
    public static final String POST_TOOL_USE_FAILURE = "PostToolUseFailure";
    public static final String NOTIFICATION = "Notification";
    public static final String USER_PROMPT_SUBMIT = "UserPromptSubmit";
    public static final String SESSION_START = "SessionStart";
    public static final String SESSION_END = "SessionEnd";
    public static final String STOP = "Stop";
    public static final String SUBAGENT_START = "SubagentStart";
    public static final String SUBAGENT_STOP = "SubagentStop";
    public static final String PRE_COMPACT = "PreCompact";
    public static final String POST_COMPACT = "PostCompact";
    public static final String PERMISSION_REQUEST = "PermissionRequest";
    public static final String INSTRUCTIONS_LOADED = "InstructionsLoaded";
    // ===== 二期事件（v2.4 §4.7/§14.4，切片 37a）：通知类，阻断仅对带 decision 语义的生效 =====
    public static final String PERMISSION_DENIED = "PermissionDenied";
    public static final String STOP_FAILURE = "StopFailure";
    public static final String TEAMMATE_IDLE = "TeammateIdle";
    public static final String TASK_CREATED = "TaskCreated";
    public static final String TASK_COMPLETED = "TaskCompleted";
    public static final String CONFIG_CHANGE = "ConfigChange";
    public static final String WORKTREE_CREATE = "WorktreeCreate";
    public static final String WORKTREE_REMOVE = "WorktreeRemove";

    private static final List<String> EVENTS = Collections.unmodifiableList(Arrays.asList(
            PRE_TOOL_USE, POST_TOOL_USE, POST_TOOL_USE_FAILURE, NOTIFICATION, USER_PROMPT_SUBMIT,
            SESSION_START, SESSION_END, STOP, SUBAGENT_START, SUBAGENT_STOP, PRE_COMPACT,
            POST_COMPACT, PERMISSION_REQUEST, INSTRUCTIONS_LOADED,
            PERMISSION_DENIED, STOP_FAILURE, TEAMMATE_IDLE, TASK_CREATED, TASK_COMPLETED,
            CONFIG_CHANGE, WORKTREE_CREATE, WORKTREE_REMOVE));

    private static final int MAX_CONFIG = 65536, MAX_OUTPUT = 16384;
    private static final long DEFAULT_TIMEOUT_MS = 600_000L;
    /** SessionEnd 默认 1.5s（规格 §4.7）：会话收尾不得被慢 hook 拖住 */
    private static final long SESSION_END_TIMEOUT_MS = 1500L;

    /** 单事件聚合结果：blocked/ask/提示与 updatedInput（调用方须重新校验后才可使用） */
    public static final class Outcome {
        public final boolean blocked;
        public final boolean ask;
        public final String reason;             // 阻断/询问原因（exit2=stderr；否则 stdout reason）
        public final String systemMessage;      // hook systemMessage（反馈 UI，可空）
        public final JsonObject updatedInput;   // PreToolUse updatedInput（可空；须重过校验/权限）
        public final int executed;              // 实际执行的 hook 数

        static final Outcome PASS = new Outcome(false, false, null, null, null, 0);

        Outcome(boolean blocked, boolean ask, String reason, String systemMessage,
                JsonObject updatedInput, int executed) {
            this.blocked = blocked;
            this.ask = ask;
            this.reason = reason;
            this.systemMessage = systemMessage;
            this.updatedInput = updatedInput;
            this.executed = executed;
        }
    }

    private static final class Hook {
        String event, matcher, command;
        long timeoutMs = DEFAULT_TIMEOUT_MS;
        boolean explicitTimeout;
        /** 插件 hook 专有（项目 hook 全为 null，指纹口径不变）：进程工作目录、信任规格的类型 / 编号 / 作用域、复核用的信任库 */
        Path dir;
        String trustType, trustId, scope;
        com.minion.core.security.ProjectTrustStore pluginTrust;
        /** 所属插件的权限声明（W8）：执行前连同它一起复核。项目 hook、没声明权限的插件为 null */
        com.minion.core.security.TrustedExecutable permissionSpec;
        /** 所属插件的数据目录（WP16 第 5 条）：执行时经 MINION_PLUGIN_DATA 交给 hook 进程。项目 hook、插件没声明 pluginData 时为 null */
        Path pluginData;
    }

    /**
     * 插件贡献的一条 hook（2026-12-07 W6）：来自插件包的 hooks/hooks.json（与本系统同一结构）。
     * 由 {@link #parsePluginHooks} 解析；装配方只把<b>已过信任复核</b>的条目经 {@link #attachPluginHooks} 附到会话上。
     */
    public static final class PluginHook {
        final Hook hook;
        PluginHook(Hook hook) { this.hook = hook; }

        public String event() { return hook.event; }
        public String matcher() { return hook.matcher == null ? "" : hook.matcher; }
        public String command() { return hook.command; }
        /** 信任规格：命令 / 引用脚本内容都在指纹里，批准落盘后任一变化即失效 */
        public com.minion.core.security.TrustedExecutable spec() { return HookSystem.specOf(hook, hook.dir); }

        /** 挂上所属插件的权限声明（装配方在复核通过后调）：以后每次执行前连同它一起复核，与脚本工具 / MCP 同一口径 */
        public void bindPermission(com.minion.core.security.TrustedExecutable permission) { hook.permissionSpec = permission; }

        /** 挂上所属插件的数据目录（装配方在复核通过后调）：以后每次执行经 MINION_PLUGIN_DATA 交给 hook 进程。不进指纹 */
        public void bindDataDir(Path dataDir) { hook.pluginData = dataDir; }

        /** 这条 hook 现在挂着的数据目录；没有 = null */
        public Path dataDir() { return hook.pluginData; }

        public com.minion.core.security.TrustedExecutable permissionSpec() { return hook.permissionSpec; }
    }
    private final Path root, config;
    private volatile List<Hook> approvedHooks;
    /** 已附着的插件 hook（每条自带工作目录与信任库；空 = 没有插件 hook） */
    private volatile List<Hook> pluginHooks = Collections.emptyList();
    private volatile String approvedHash;
    private final AtomicLong epoch = new AtomicLong();
    /** §10.9 持续信任：附加后 approve 落盘指纹、tryResumeFromTrust 跨会话续用、执行前逐条复核 */
    private volatile com.minion.core.security.ProjectTrustStore trustStore;
    /** 应急总闸 hooks.disableAll 的读取点；由 AgentLoop 构造时绑定。没绑定（单独构造的测试）视为没拉闸 */
    private volatile java.util.function.BooleanSupplier disabledByPolicy = () -> false;
    /** hooks.timeoutBehavior（P1-D 接线）：默认 ask 保持原 fail-ask；deny 时超时直接阻断 */
    private volatile java.util.function.Supplier<String> timeoutBehavior = () -> "ask";
    /** hooks.enabled 作用域：只控制用户项目 cc-hooks.json hook；插件 hook / 安全策略 hook 不看它。未绑定默认 true 保旧行为 */
    private volatile java.util.function.BooleanSupplier userProjectHooksEnabled = () -> true;

    /** 绑定运行时 Config（由 AgentLoop 构造时调用一次）；读取都是现读 lambda，配置覆盖即时生效 */
    public void bindRuntimeConfig(final com.minion.core.config.Config cfg) {
        if (cfg == null) return;
        this.timeoutBehavior = () -> cfg.hooksTimeoutBehavior();
        this.userProjectHooksEnabled = () -> cfg.hooksProjectEnabled();
    }

    public HookSystem(Path projectRoot) {
        this.root = projectRoot.toAbsolutePath().normalize();
        this.config = root.resolve(".minion").resolve("cc-hooks.json");
    }

    /**
     * 绑定应急总闸（{@code hooks.disableAll}，2026-12-13 审查整改接线）：每次用到 hook 时现问一次，返回 true 就一个 hook
     * 都不执行——项目 hook、插件 hook 一律，也不问「有没有匹配的」。批准记录原样保留，松闸后恢复。传 null 等于没绑
     */
    public void bindMasterSwitch(java.util.function.BooleanSupplier disabled) {
        this.disabledByPolicy = disabled == null ? () -> false : disabled;
    }

    /** 应急总闸现在是否拉下 */
    public boolean disabledBySwitch() { return disabledByPolicy.getAsBoolean(); }

    /** §10.9 附加持久信任存储（SessionManager/Headless/Teammate 装配；null=旧会话内快照模型） */
    public void attachTrustStore(com.minion.core.security.ProjectTrustStore store) { this.trustStore = store; }
    public com.minion.core.security.ProjectTrustStore trustStore() { return trustStore; }

    /**
     * 单 hook 的可执行指纹规格：id=event|matcher|command 压缩（重排不影响），引用脚本纳入内容。
     * 根目录取这条 hook 自己的：项目 hook 是项目目录，插件 hook 是插件目录（与装载时 {@link PluginHook#spec()} 同一口径）。
     */
    com.minion.core.security.TrustedExecutable specOf(Hook h) {
        return specOf(h, h.dir == null ? root : h.dir);
    }

    /** 项目 hook：类型 hook / 作用域 project / 根为项目目录（口径与 W6 之前逐字段相同，旧批准继续有效）；
     *  插件 hook：类型 plugin、编号 plugin:&lt;名&gt;:hook:&lt;短哈希&gt;、作用域 user、根为插件目录 */
    private static com.minion.core.security.TrustedExecutable specOf(Hook h, Path base) {
        String rawId = h.event + "|" + (h.matcher == null ? "" : h.matcher) + "|" + h.command;
        return com.minion.core.security.TrustedExecutable.of(
                h.trustType == null ? com.minion.core.security.TrustedExecutable.TYPE_HOOK : h.trustType,
                h.trustId == null ? com.minion.core.security.TrustedExecutable.shortId(rawId) : h.trustId,
                h.scope == null ? "project" : h.scope,
                h.command,
                java.util.Collections.<String>emptyList(),
                java.util.Collections.<String, String>emptyMap(),
                base.toString(),
                com.minion.core.security.TrustedExecutable.referencedScripts(h.command, base));
    }

    /**
     * 解析插件包的 hooks/hooks.json（结构与项目的 cc-hooks.json 相同）。命令里的 {@code ${CLAUDE_PLUGIN_ROOT}}
     * 换成插件目录的绝对路径（解析后才开始算指纹，所以写不写这个变量不影响批准）。配置无效抛 IOException（该插件不接 hook）。
     * 指纹里有插件目录与引用脚本的真实路径：插件升级换了缓存目录、或脚本内容变了，都要重新批准。
     */
    public static List<PluginHook> parsePluginHooks(Path pluginDir, String pluginName,
            com.minion.core.security.ProjectTrustStore trustStore) throws IOException {
        Path file = pluginDir.resolve("hooks").resolve("hooks.json");
        if (!Files.isRegularFile(file)) return Collections.emptyList();
        if (Files.size(file) > MAX_CONFIG) throw new IOException("hooks.json 超过 64KiB: " + file);
        List<Hook> parsed = parse(Files.readAllBytes(file));
        Path dir = pluginDir.toAbsolutePath().normalize();
        String prefix = "plugin:" + pluginName + ":hook:";
        List<PluginHook> out = new ArrayList<PluginHook>();
        for (Hook h : parsed) {
            h.command = h.command.replace("${CLAUDE_PLUGIN_ROOT}", dir.toString());
            h.dir = dir;
            h.trustType = com.minion.core.security.TrustedExecutable.TYPE_PLUGIN;
            h.trustId = prefix + com.minion.core.security.TrustedExecutable.shortId(
                    h.event + "|" + (h.matcher == null ? "" : h.matcher) + "|" + h.command);
            h.scope = "user";
            h.pluginTrust = trustStore;
            out.add(new PluginHook(h));
        }
        return out;
    }

    /** 附着插件 hook（装配方先做信任复核；这里不再问）。传空表 = 全部摘除，正在执行的那一次跑完为止 */
    public void attachPluginHooks(List<PluginHook> hooks) {
        if (hooks == null || hooks.isEmpty()) {
            pluginHooks = Collections.emptyList();
            return;
        }
        List<Hook> copy = new ArrayList<Hook>(hooks.size());
        for (PluginHook h : hooks) if (h != null && h.hook != null) copy.add(h.hook);
        pluginHooks = Collections.unmodifiableList(copy);
    }

    /** 当前参与匹配的 hook：已启用且已批准的项目 hook + 已附着的插件 hook（插件/安全策略 hook 不受 hooks.enabled 影响） */
    private List<Hook> activeHooks() {
        List<Hook> project = approvedHooks, plugin = pluginHooks;
        boolean userOn = true;
        try { userOn = userProjectHooksEnabled.getAsBoolean(); } catch (RuntimeException bad) { userOn = false; }
        if (!userOn || project == null || project.isEmpty())
            return plugin == null ? Collections.<Hook>emptyList() : plugin;
        if (plugin == null || plugin.isEmpty()) return project;
        List<Hook> both = new ArrayList<Hook>(project.size() + plugin.size());
        both.addAll(project);
        both.addAll(plugin);
        return both;
    }

    /**
     * §10.9 跨会话恢复：全部条目指纹与持久信任匹配才自动启用（未变化项免再批准）；
     * 任一变化/缺记录/库损坏 → false（走人工批准，approve 会重写整组指纹）。
     */
    public synchronized boolean tryResumeFromTrust() {
        com.minion.core.security.ProjectTrustStore ts = trustStore;
        if (ts == null || ts.corrupted()) return false;
        byte[] bytes;
        List<Hook> parsed;
        try {
            bytes = readConfig();
            parsed = parse(bytes);
        } catch (IOException e) {
            return false;   // 无配置/配置无效：保持禁用
        }
        for (Hook h : parsed) if (!ts.isTrusted(specOf(h))) return false;
        approvedHooks = parsed;
        approvedHash = sha256(bytes);
        return true;
    }

    public Path configFile() { return config; }

    public String configurationPreview() throws IOException {
        byte[] bytes = readConfig();
        parse(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 用户确认后启用（UI 路由专用）；附加信任库后批准同时整组落盘指纹（§10.9 持续信任，
     *  已删除条目的旧信任一并清除），下个会话 tryResumeFromTrust 免提示续用 */
    public synchronized void approve(String expectedHash) throws IOException {
        byte[] bytes = readConfig();
        String actual = sha256(bytes);
        if (!actual.equals(expectedHash)) throw new IOException("cc-hooks.json 在预览后已改变，请重新查看并批准");
        approvedHooks = parse(bytes);
        approvedHash = actual;
        com.minion.core.security.ProjectTrustStore ts = trustStore;
        if (ts != null) {
            List<com.minion.core.security.TrustedExecutable> specs =
                    new ArrayList<com.minion.core.security.TrustedExecutable>();
            for (Hook h : approvedHooks) specs.add(specOf(h));
            ts.replaceType(com.minion.core.security.TrustedExecutable.TYPE_HOOK, specs);
        }
    }

    public synchronized void disable() {
        approvedHooks = null;
        approvedHash = null;
    }

    /** 有没有任何 hook 可跑（未被 hooks.enabled 暂停且已批准的项目 hook，或未暂停的插件 hook）；应急总闸拉下时恒为 false */
    public boolean enabled() { return !disabledBySwitch() && !activeHooks().isEmpty(); }

    /** 是否存在匹配该事件+目标（工具名等）的已批准 hook（先查后跑，便宜路径）；应急总闸拉下时恒为 false */
    public boolean matches(String event, String target) {
        if (disabledBySwitch()) return false;
        for (Hook h : activeHooks())
            if (h.event.equals(event) && matcherMatches(h.matcher, target)) return true;
        return false;
    }

    /**
     * 执行事件全部匹配 hook（并行），最严格合并。target 为工具名（工具事件）或空串。
     * payload 附加进 stdin JSON（tool_input/tool_response 由调用方放入）。
     * blocked=true 时调用方必须拒绝后续动作；ask=true 时 headless 场景按 deny 处理。
     * 应急总闸拉下时一个都不执行，直接放行。
     */
    public Outcome run(String event, String target, JsonObject payload) throws InterruptedException {
        if (disabledBySwitch()) return Outcome.PASS;
        List<Hook> hooks = activeHooks();
        if (hooks.isEmpty()) return Outcome.PASS;
        List<Hook> matched = new ArrayList<Hook>();
        for (Hook h : hooks) if (h.event.equals(event) && matcherMatches(h.matcher, target)) matched.add(h);
        if (matched.isEmpty()) return Outcome.PASS;

        long myEpoch = epoch.get();
        JsonObject stdin = new JsonObject();
        if (payload != null) for (String key : payload.keySet()) stdin.add(key, payload.get(key));
        stdin.addProperty("hook_event_name", event);
        stdin.addProperty("cwd", root.toString());

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, matched.size()));
        List<Future<Outcome>> futures = new ArrayList<Future<Outcome>>();
        try {
            for (final Hook h : matched)
                futures.add(pool.submit(() -> executeOne(h, stdin, myEpoch)));
            boolean blocked = false, ask = false, proceedStop = false;
            int executed = 0;   // 真正起了进程的条数；被信任复核跳过的不计
            String reason = null, systemMessage = null;
            JsonObject updated = null;
            for (Future<Outcome> f : futures) {
                Outcome one;
                try { one = f.get(); }
                catch (ExecutionException e) { one = new Outcome(false, true, "hook 执行异常", null, null, 1); }
                executed += one.executed;
                if (one.blocked) blocked = true;
                if (one.ask) ask = true;
                // 首个非空原因（阻断或 ask 的 reason 都要带回给调用方）
                if (reason == null && one.reason != null) reason = one.reason;
                if (one.systemMessage != null && systemMessage == null) systemMessage = one.systemMessage;
                if (one.updatedInput != null && updated == null) updated = one.updatedInput;
            }
            return new Outcome(blocked, ask, reason, systemMessage, updated, executed);
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== 单 hook 执行 ====================

    private Outcome executeOne(Hook h, JsonObject stdin, long myEpoch) {
        if (Thread.currentThread().isInterrupted()) return new Outcome(false, true, "hook 取消", null, null, 1);
        // §10.9 执行前逐条复核：指纹变化（git pull/外部编辑/引用脚本内容变化）→ 不执行新内容，
        // 该条跳过（视为不存在），其余未变化 hook 照常；零子进程保证——检查在 ProcessBuilder 之前
        // （插件 hook 查的是它自己的信任库；trustStore 为 null = 装配时就没有信任库这一层）
        com.minion.core.security.ProjectTrustStore ts =
                h.pluginTrust != null ? h.pluginTrust : trustStore;
        if (ts != null && !ts.isTrusted(specOf(h))) {
            DiagnosticLog.warn("hooks", "hook 指纹变化未重新批准，跳过执行: " + clip(h.command, 120));
            return new Outcome(false, false, null,
                    "Hook 配置已变化，未重新批准前不执行（" + clip(h.command, 80) + "）", null, 0);
        }
        // 所属插件的权限声明也要还批准着（与脚本工具 / MCP 同口径）。以前只在装载时看一次：权限批准被撤销之后，
        // 已经附着的插件 hook 凭自己那条批准照常执行，直到下次重载（2026-12-09 审计 P1 #11）
        if (h.permissionSpec != null && ts != null && !ts.isTrusted(h.permissionSpec)) {
            DiagnosticLog.warn("hooks", "所属插件的权限声明已撤销或变化，hook 不再执行: " + clip(h.command, 120));
            return new Outcome(false, false, null,
                    "所属插件的权限声明已撤销或变化，这个 Hook 不再执行（" + clip(h.command, 80) + "）", null, 0);
        }
        // SessionEnd 未显式配 timeout 时默认 1.5s（会话收尾不得被慢 hook 拖住）
        long timeout = SESSION_END.equals(h.event) && !h.explicitTimeout
                ? Math.min(SESSION_END_TIMEOUT_MS, h.timeoutMs) : h.timeoutMs;
        final Path workingDir = h.dir == null ? root : h.dir;   // 插件 hook 在插件目录里跑，命令里的相对脚本路径才找得到
        Process p = null;
        try {
            ProcessBuilder pb = onWindows()
                    ? new ProcessBuilder("cmd.exe", "/c", h.command)
                    : new ProcessBuilder("sh", "-c", h.command);
            pb.directory(workingDir.toFile());
            // 插件 hook 在插件目录里跑 Python：不写字节码缓存（2026-12-09 审计 P0-2，见 PythonRuntime.NO_BYTECODE_ENV）
            com.minion.core.tools.python.PythonRuntime.noBytecode(pb);
            // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给 Hook 起的进程（2026-12-10 复核）
            com.minion.core.config.ConfigOverrides.hideFromChildren(pb);
            // WP16 第 5 条：插件声明了数据目录时，路径经 MINION_PLUGIN_DATA 交给 hook 进程
            if (h.pluginData != null) pb.environment().put(com.minion.core.plugins.PluginDataStore.ENV, h.pluginData.toString());
            p = pb.start();
            final Process process = p;
            // W6：hook 进程挂进 Job——它带出来的子孙进程一并收入，超时 / 中断时整棵树回收，正常退出后也不留后台进程
            ProcessCleanup.track(process);
            final ByteArrayOutputStream stdout = new ByteArrayOutputStream(), stderr = new ByteArrayOutputStream();
            Thread drain = new Thread(() -> {
                try (InputStream in = process.getInputStream()) {
                    byte[] b = new byte[2048]; int n;
                    while ((n = in.read(b)) != -1) synchronized (stdout) {
                        int keep = Math.min(n, Math.max(0, MAX_OUTPUT - stdout.size()));
                        if (keep > 0) stdout.write(b, 0, keep);
                    }
                } catch (IOException ignored) { }
            }, "minion-cchook-out");
            Thread drainErr = new Thread(() -> {
                try (InputStream in = process.getErrorStream()) {
                    byte[] b = new byte[2048]; int n;
                    while ((n = in.read(b)) != -1) synchronized (stderr) {
                        int keep = Math.min(n, Math.max(0, MAX_OUTPUT - stderr.size()));
                        if (keep > 0) stderr.write(b, 0, keep);
                    }
                } catch (IOException ignored) { }
            }, "minion-cchook-err");
            drain.setDaemon(true);
            drainErr.setDaemon(true);
            drain.start();
            drainErr.start();
            try (OutputStream os = process.getOutputStream()) {
                os.write(stdin.toString().getBytes(StandardCharsets.UTF_8));
            } catch (IOException pipeClosed) { /* hook 提前退出不写 stdin：按其退出码处理 */ }
            if (!process.waitFor(timeout, TimeUnit.MILLISECONDS)) {
                ProcessCleanup.terminate(process);
                DiagnosticLog.warn("hooks", "hook 超时被杀（" + h.event + "）: " + h.command);
                String behavior = "ask";
                try { String b = timeoutBehavior.get(); if ("deny".equalsIgnoreCase(b)) behavior = "deny"; }
                catch (RuntimeException ignored) { }
                if ("deny".equals(behavior))
                    return new Outcome(true, false, "hook 超时（" + timeout + "ms），按 hooks.timeoutBehavior=deny 阻断", null, null, 1);
                return new Outcome(false, true, "hook 超时（" + timeout + "ms），按 ask 处理", null, null, 1);
            }
            // 先取退出码再关 Job：进程刚退出时关 Job 句柄，内核可能把退出码改写成 0（见 0678628），
            // hook 的“exit 2 = 阻断”就成了放行。release() 里有等待兜底，但这里不该依赖它（2026-12-09 审计 P1 #10）
            final int exit = process.exitValue();
            // 正常退出：关掉 Job 句柄，hook 留下的后台子孙进程随之结束
            ProcessCleanup.release(process);
            if (epoch.get() != myEpoch) return new Outcome(false, true, "hook 已取消", null, null, 1);
            joinQuietly(drain);
            joinQuietly(drainErr);
            String outText, errText;
            synchronized (stdout) { outText = new String(stdout.toByteArray(), StandardCharsets.UTF_8); }
            synchronized (stderr) { errText = new String(stderr.toByteArray(), StandardCharsets.UTF_8); }
            if (exit == 2)   // 退出码 2 = 阻断，stderr 反馈模型（规格 §4.7）
                return new Outcome(true, false, firstNonEmpty(errText, outText, "hook 阻断（exit 2）"), null, null, 1);
            if (exit != 0)
                return new Outcome(false, true, "hook 非零退出 " + exit + ": " + firstNonEmpty(errText, "", ""), null, null, 1);
            return parseStdout(outText);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            if (p != null) ProcessCleanup.terminate(p);
            return new Outcome(false, true, "hook 被中断", null, null, 1);
        } catch (Exception failed) {
            if (p != null) ProcessCleanup.terminate(p);
            DiagnosticLog.warn("hooks", "hook 启动/执行失败: " + failed.getMessage());
            return new Outcome(false, true, "hook 执行失败，按 ask 处理: " + failed.getMessage(), null, null, 1);
        }
    }

    /** stdout JSON → 决策；畸形输出 fail-ask（不 continue，规格 §4.7） */
    private static Outcome parseStdout(String text) {
        if (text == null || text.trim().isEmpty()) return new Outcome(false, false, null, null, null, 1);
        try {
            JsonElement e = JsonParser.parseString(text);
            if (!e.isJsonObject()) return malformed(text);
            JsonObject o = e.getAsJsonObject();
            boolean goOn = !o.has("continue") || !o.get("continue").isJsonPrimitive()
                    || o.get("continue").getAsBoolean();
            String reason = str(o, "reason");
            String systemMessage = str(o, "systemMessage");
            JsonObject updated = o.has("updatedInput") && o.get("updatedInput").isJsonObject()
                    ? o.getAsJsonObject("updatedInput") : null;
            String decision = str(o, "decision").toLowerCase(Locale.ROOT);
            if ("block".equals(decision) || !goOn)
                return new Outcome(true, false, reason != null ? reason : "hook 阻断（decision=block / continue=false）",
                        systemMessage, updated, 1);
            String perm = str(o, "permissionDecision").toLowerCase(Locale.ROOT);
            if ("deny".equals(perm)) return new Outcome(true, false, reason != null ? reason : "hook permissionDecision=deny", systemMessage, updated, 1);
            if ("ask".equals(perm)) return new Outcome(false, true, reason, systemMessage, updated, 1);
            return new Outcome(false, false, reason, systemMessage, updated, 1);   // allow/approve：只表示同意，不放宽
        } catch (RuntimeException malformed) {
            return malformed(text);
        }
    }

    private static Outcome malformed(String text) {
        DiagnosticLog.warn("hooks", "hook stdout 非法 JSON（按 ask 处理）: " + clip(text, 200));
        return new Outcome(false, true, "hook stdout 非法 JSON，按 ask 处理", null, null, 1);
    }

    // ==================== matcher / 配置 ====================

    /** 空/`*` 全匹配；纯字母数字+`|` 精确列表；否则正则（非法记日志返回 false=不执行，fail-closed） */
    static boolean matcherMatches(String matcher, String target) {
        if (target == null) target = "";
        String m = matcher == null ? "" : matcher.trim();
        if (m.isEmpty() || "*".equals(m)) return true;
        if (m.matches("[A-Za-z0-9_|]+")) {
            for (String part : m.split("\\|")) if (part.equals(target)) return true;
            return false;
        }
        try {
            return Pattern.compile(m).matcher(target).find();
        } catch (PatternSyntaxException invalid) {
            DiagnosticLog.warn("hooks", "matcher 非正则且非精确列表，不执行: " + m);
            return false;
        }
    }

    private byte[] readConfig() throws IOException {
        if (!Files.isRegularFile(config) || Files.size(config) > MAX_CONFIG)
            throw new IOException("cc-hooks.json 不存在或超过 64KiB: " + config);
        return Files.readAllBytes(config);
    }

    private static List<Hook> parse(byte[] bytes) throws IOException {
        try {
            JsonObject root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject events = root.getAsJsonObject("hooks");
            if (events == null) throw new IllegalArgumentException("缺少 hooks 键");
            List<Hook> out = new ArrayList<Hook>();
            for (String event : events.keySet()) {
                if (!EVENTS.contains(event)) throw new IllegalArgumentException("未知事件: " + event);
                JsonArray groups = events.getAsJsonArray(event);
                for (JsonElement g : groups) {
                    JsonObject group = g.getAsJsonObject();
                    String matcher = str(group, "matcher");
                    JsonArray commands = group.getAsJsonArray("hooks");
                    if (commands == null) throw new IllegalArgumentException(event + " 组缺少 hooks 数组");
                    for (JsonElement c : commands) {
                        JsonObject cmd = c.getAsJsonObject();
                        Hook h = new Hook();
                        h.event = event;
                        h.matcher = matcher;
                        if (!"command".equals(str(cmd, "type")))
                            throw new IllegalArgumentException("仅支持 type=command");
                        h.command = str(cmd, "command");
                        if (h.command.isEmpty() || h.command.length() > 4096)
                            throw new IllegalArgumentException("command 非法");
                        h.timeoutMs = cmd.has("timeout") && cmd.get("timeout").isJsonPrimitive()
                                ? cmd.get("timeout").getAsLong() : DEFAULT_TIMEOUT_MS;
                        h.explicitTimeout = cmd.has("timeout") && cmd.get("timeout").isJsonPrimitive();
                        if (h.timeoutMs < 100 || h.timeoutMs > DEFAULT_TIMEOUT_MS)
                            throw new IllegalArgumentException("timeout 范围 100.." + DEFAULT_TIMEOUT_MS + "ms");
                        out.add(h);
                    }
                }
            }
            if (out.size() > 32) throw new IllegalArgumentException("hook 总数上限 32");
            return out;
        } catch (RuntimeException e) {
            throw new IOException("cc-hooks.json 无效: " + e.getMessage(), e);
        }
    }

    private static boolean onWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static String firstNonEmpty(String a, String b, String c) {
        if (a != null && !a.trim().isEmpty()) return a;
        if (b != null && !b.trim().isEmpty()) return b;
        return c;
    }

    private static String clip(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max) + "…");
    }

    private static void joinQuietly(Thread t) {
        try { t.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder s = new StringBuilder();
            for (byte b : d) s.append(String.format("%02x", b & 255));
            return s.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
