package com.minion.core.cli;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.config.ModelConfig;
import com.minion.core.context.ContextManager;
import com.minion.core.llm.DeepSeekClient;
import com.minion.core.llm.LlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * CLI 非交互执行入口（§11.1 -p/--print）：零 JavaFX——构造 HeadlessConfirmUi + 最小工具注册表，
 * 跑单轮 AgentLoop，输出 text 或 stream-json。GUI 的 SessionManager 装配链不复用（其依赖
 * JavaFX ConfirmUi）；工具集按 §11.1 --allowedTools 过滤，缺省注册核心安全子集。
 */
public final class HeadlessRunner {

    private final MinionCli.Args args;
    private final Path jarDir;
    private final StreamJsonProtocol protocol;

    public HeadlessRunner(MinionCli.Args args, Path jarDir, StreamJsonProtocol protocol) {
        this.args = args;
        this.jarDir = jarDir;
        this.protocol = protocol;
    }

    /** --settings 字符串列表 → Path 列表 */
    private static java.util.List<Path> toPaths(java.util.List<String> files) {
        java.util.List<Path> out = new java.util.ArrayList<Path>();
        for (String f : files) out.add(Paths.get(f));
        return out;
    }

    /** 执行单次 prompt；返回 exitCode（0=成功） */
    public int run() {
        long start = System.currentTimeMillis();
        Config config = Config.load(jarDir);
        // --config key=value：只覆盖本次进程，不写文件（冒烟 / 评测给单个用例换输出上限、上下文窗口）
        com.minion.core.config.ConfigOverrides.apply(config, args.configOverrides);
        // 模型客户端的出厂值按配置统一设置（与界面 SessionManager 同一口径）
        com.minion.core.llm.DeepSeekClient.setQwenParallelToolCallsDefault(config.qwenParallelToolCalls());
        Path workDir = args.sessionDir != null ? Paths.get(args.sessionDir)
                : Paths.get(System.getProperty("user.dir"));
        Workspace workspace = new Workspace(workDir.toString());
        // §13.1 settings.json 分层链（含 --settings CLI 层与 env 显式映射；--bare 跳过项目层自动发现仅指
        // hooks/MINION.md，settings 分层仍装配——env/CLI 层是显式输入，不属于「自动发现」）
        // 2026-12-13 WP4：本机有企业策略文件时也装配。以前只有带 --settings 或环境变量映射才装配，企业策略
        // （含 management.lockedKeys 锁定的键）在 -p / SDK 里根本不生效
        if (!args.settingsFiles.isEmpty() || !com.minion.core.config.EnvMapping.resolved().isEmpty()
                || com.minion.core.config.SettingsChain.enterprisePolicyPresent())
            config.attachSettingsChain(com.minion.core.config.SettingsChain.load(jarDir,
                    args.bare ? null : workDir, toPaths(args.settingsFiles)));
        // 企业锁定键与策略里的问题说在标准错误上（无界面没有 doctor 可看）
        for (String note : config.lockedKeys().notes()) System.err.println("[minion] 企业策略：" + note);

        final com.minion.core.storage.SessionStore sessionStore = HeadlessSessions.store(workDir);
        Session resumed = null;
        if (args.resume) {
            try { resumed = HeadlessSessions.resume(sessionStore, workDir, args.resumeId); }
            catch (Exception unavailable) {
                System.err.println("[minion] 会话续跑失败: " + unavailable.getMessage());
                return 1;
            }
        }
        final Session restored = resumed;

        // 模型：显式 --model 优先；续跑未显式指定时沿用原会话的连接配置和实际模型名。
        String modelSelector = args.model;
        boolean modelFlag = modelSelector != null && !modelSelector.trim().isEmpty();
        if (!modelFlag && restored != null)
            modelSelector = restored.modelDisplayName == null || restored.modelDisplayName.trim().isEmpty()
                    ? restored.modelName : restored.modelDisplayName;
        final com.minion.core.config.HeadlessModelConfig.Resolved resolvedModel = com.minion.core.config.HeadlessModelConfig
                .resolve(jarDir, config, modelSelector, args.configOverrides);
        final ModelConfig modelConfig = resolvedModel.model;
        // 2026-12-13 WP3：model.json 里只有密钥引用、又解不开时，模型拿到的是空密钥——先说清楚原因，别让人对着 401 猜
        if (resolvedModel.credentialWarning != null)
            System.err.println("[minion] model.json：" + resolvedModel.credentialWarning);
        // model.json 在、但读不了：说清楚。以前一声不响地当作没有这个文件，接着退回 config.properties
        if (resolvedModel.storedProblem != null)
            System.err.println("[minion] model.json 没有用上（" + resolvedModel.storedProblem + "）");
        // 2026-12-13 审查整改：照这个配置发请求只会打到出厂的公网地址、带着空密钥——这是配置错误，不是「模型失败」。
        // 以前只警告一句就继续：密钥解不开、密钥为空、model.json 读不了、没配置过模型，都会悄悄退回 config.properties。
        // 现在在创建模型客户端之前就退出，一个模型请求都不发；退出码 2 与「跑了但失败」的 1 区分开
        if (resolvedModel.configurationError != null) {
            System.err.println("[minion] 模型配置有误，按配置错误退出（未发起任何模型请求，退出码 2）："
                    + resolvedModel.configurationError);
            // 别只教人给密钥：显式给了 model.key 就按 config.properties 取地址，config.properties 没写地址时是出厂公网地址
            System.err.println("[minion] 处理：在界面里配置或重新保存一次模型（会重写 model.json）；或本次运行把地址和密钥一并给出"
                    + "（--config model.url=… --config model.key=…）");
            return 2;
        }
        boolean modelNameOverridden = false;
        if (args.configOverrides != null) for (String override : args.configOverrides)
            if (override != null && override.startsWith("model.name=")) modelNameOverridden = true;
        // modelDisplayName identifies the stored endpoint/credentials. A later SDK set_model changes
        // only modelName; resolving the named profile alone would silently resurrect its old model.
        if (!modelFlag && !modelNameOverridden && restored != null
                && restored.modelName != null && !restored.modelName.trim().isEmpty())
            modelConfig.modelName = restored.modelName.trim();
        String model = modelConfig.modelName;
        LlmClient llm = newLlmClient(modelConfig, modelConfig.modelName);

        // 工具注册表（安全子集；--allowedTools 过滤）；ReadStateStore 共享（seed_read_state 可同步）
        final com.minion.core.security.ReadStateStore readState =
                new com.minion.core.security.ReadStateStore();

        // 确认：--dangerously-skip-permissions 或 ask→deny；SDK 双向模式经宿主 can_use_tool
        boolean bypass = "bypassPermissions".equals(args.permissionMode)
                || "full".equals(args.permissionMode);
        ConfirmUi confirmUi = new HeadlessConfirmUi(bypass);
        ConfirmGate gate = new ConfirmGate(config, confirmUi);
        gate.setWorkspaceRoot(workDir);
        if(args.permissionMode!=null&&!args.permissionMode.trim().isEmpty())
            gate.setSessionPermissionMode(args.permissionMode);
        boolean sdkDuplex = "stream-json".equals(args.inputFormat) && "stream-json".equals(args.outputFormat);
        if (!sdkDuplex)
            // -p 单次执行没有 minion.log：诊断行镜像到 stderr（评测收进 <用例>.err.log）。SDK 双向模式保持安静
            com.minion.core.diagnostics.DiagnosticLog.mirrorToStderr(true);
        // §12.2 SDK 双向：宿主桥（can_use_tool 往返 pending 管理；超时 fail-closed deny）。
        // 工具链路由 AgentLoop 内嵌 CanUseToolCallback 完整复用（evaluatePolicy → 宿主 →
        // updatedInput 重校验 PreToolUse+Policy → guard），不做装饰器二次包装（防双重往返）
        final SdkHostBridge bridge = sdkDuplex ? new SdkHostBridge(protocol, SdkHostBridge.DEFAULT_TIMEOUT_MS) : null;

        // 会话：新会话立即落盘；续跑保留原 ID、消息、任务状态和原 cwd。
        Session session = restored == null ? Session.create(workDir.toString(), model) : restored;
        // 活跃会话锁：清理方按它判断有没有别的进程正在用这个会话；和 llm 一起在各出口的关闭处释放
        final com.minion.core.storage.SessionLock sessionLock = sessionStore.acquireSessionLock(session.id);
        session.modelName = modelConfig.modelName;
        session.modelDisplayName = modelConfig.displayName;
        session.runtimeModelConfig = modelConfig.copy();
        session.readState=readState;
        ToolRegistry registry = withConfigTool(
                newRegistry(workspace, config, readState, args.allowedTools, session.id), config, args.allowedTools);
        // 插件（2026-12-07 W8）：内置工具插件按 tools.json 的启用状态进注册表（受 --allowedTools 约束）；
        // 包插件（默认已启用的 + --plugin-dir 指定的目录）在会话建好后应用。--bare 极简模式不装插件。
        // 没有审批界面：可执行能力只续用界面上批准过的
        final HeadlessPlugins headlessPlugins = args.bare ? null
                : HeadlessPlugins.attach(config, jarDir, args.pluginDirs, registry, workspace, gate, args.allowedTools);
        HeadlessUi ui = new HeadlessUi(protocol, session.id);

        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(workDir.resolve("project.md").toString());
        // --system-prompt / --append-system-prompt：通过指令注入层追加（Builder 无替换口时用
        // InstructionLoader 请求侧注入实现追加语义；替换需 §11.3 系统提示词重构接线）

        int contextWindow=Math.max(8192,modelConfig.maxContextTokens);
        double compressThreshold=modelConfig.compressThreshold;
        ContextManager context=new ContextManager(contextWindow,compressThreshold,50,llm,0);
        // 2026-12-13 WP2：读配置 → 写到会话，与界面（RuntimeConfigurer）同一份 RuntimeFeatureSettings。
        // 以前这里只应用了前缀缓存、schema 路由、根任务额度、子 Agent 轮次、情节记忆与召回，其余停在硬编码默认上。
        // 无界面扣下不用的键（tools.parallel.metadataDriven）见 RuntimeFeatureSettings.HEADLESS_HELD_BACK
        final com.minion.core.agent.RuntimeFeatureSettings runtime =
                com.minion.core.agent.RuntimeFeatureSettings.forHeadless(config);
        runtime.applyContext(context);
        // W18：单次任务同样落结构化时间轴（<工作目录>/.minion/traces/<会话>.jsonl），与界面同一份格式；trace.enabled 可关
        AgentLoop loop = new AgentLoop(llm, registry, promptBuilder, gate,
                com.minion.core.agent.TraceRecorder.attach(ui, workspace, session, config), context, workspace, session);
        runtime.apply(loop);
        if (args.maxBudget >= 0) loop.runBudget = runtime.runBudget(args.maxBudget);   // --max-budget 只换根任务的 token 额度
        loop.setSessionStore(sessionStore);
        loop.setMessageCheckpointTracking(config.checkpointMessageLevel());
        if (restored != null) loop.restoreSession(session);
        try { sessionStore.saveState(session); }
        catch (java.io.IOException persistenceFailure) {
            System.err.println("[minion] headless 会话初始落盘失败，未发起模型请求: " + persistenceFailure.getMessage());
            try { llm.close(); } catch (Exception ignored) { }
            sessionLock.close();
            return 1;
        }
        // 与界面同一个来源（工作区 .minion/model-capabilities，按模型配置指纹归档）：做过“模型自检”且档案仍有效时，
        // 无界面会话才会进入只读工具批量试用。以前这里从不设置，-p 模式永远单调用，冒烟测不出模型支不支持并行调用
        final Path profileWorkspace = workDir;
        loop.setToolProfileSupplier(() -> capabilityProfile(profileWorkspace, modelConfig));
        // §10.9 持续信任：附加 workspace 信任库并尝试恢复（仅续用已批准指纹；无弹窗，新/变化项保持禁用）
        if (config.trustStoreEnabled() && !args.bare) {
            loop.ccHookSystem().attachTrustStore(
                    com.minion.core.security.ProjectTrustStore.load(workDir));
            loop.ccHookSystem().tryResumeFromTrust();
        }
        if (args.maxTurns > 0) loop.roundLimit = args.maxTurns;
        if (args.bare) {
            // --bare：跳过 hooks/MINION.md/插件（指令发现不启用）
            loop.setInstructionLoader(null);
        } else {
            loop.setInstructionLoader(config.instructionsEnabled()
                    ?new com.minion.core.context.InstructionLoader(workDir,jarDir,true):null);
        }
        final int childContextWindow=contextWindow;
        final double childThreshold=compressThreshold;
        final java.util.concurrent.atomic.AtomicReference<String> activeModel =
                new java.util.concurrent.atomic.AtomicReference<String>(model);
        loop.setRootedRuntimeFactory((requestedModel,id,executionRoot)->{
            Path childDir=executionRoot==null||executionRoot.trim().isEmpty()?workDir:Paths.get(executionRoot);
            Workspace childWorkspace=new Workspace(childDir.toString());
            com.minion.core.security.ReadStateStore childReadState=new com.minion.core.security.ReadStateStore();
            ToolRegistry childTools=newRegistry(childWorkspace,config,childReadState,args.allowedTools,null);
            // 子代理的注册表同样带上内置工具插件（W8）：与根会话看到同一套工具
            if (headlessPlugins != null)
                headlessPlugins.builtinsInto(childTools, childWorkspace, gate, args.allowedTools);
            String childModel=requestedModel==null||requestedModel.trim().isEmpty()?activeModel.get():requestedModel.trim();
            LlmClient childClient=newLlmClient(modelConfig,childModel);
            return new com.minion.core.agent.AgentRuntime(childClient,childModel,childContextWindow,childThreshold,
                    context.outputReserveTokens(),context.configuredStableContextTokens(),childTools,childWorkspace,true);
        });
        // 插件的技能、子代理定义、已批准的 Hook 与脚本工具装到这个会话上（W8）；装载问题写到 stderr（SDK 双向模式保持安静）
        java.util.List<String> pluginConfigMissing = java.util.Collections.<String>emptyList();
        if (headlessPlugins != null) {
            com.minion.core.plugins.PluginLoader.Runtime plugins = headlessPlugins.apply(loop, workspace,
                    Paths.get(System.getProperty("java.io.tmpdir")), args.allowedTools, null);
            pluginConfigMissing = plugins.unconfiguredPlugins;
            if (!sdkDuplex) {
                for (String issue : plugins.loadIssues) System.err.println("[minion] 插件装载: " + issue);
                for (String pending : plugins.pendingTrust) System.err.println("[minion] 插件: " + pending);
                if (!plugins.trustNotices.isEmpty()) System.err.println("[minion] 插件: " + plugins.trustNotices);
            }
        }
        // WP16：已启用的插件因为用户配置不齐整包没装载。无界面没有地方当场补填——单次运行明确失败，不带着缺了的插件去问模型；
        // SDK 双向是长驻会话，不掐断：init 之后发一帧 system 说明（subtype plugin_config_missing），补填后 reload_plugins 就恢复
        if (!pluginConfigMissing.isEmpty() && !sdkDuplex) {
            for (String reason : pluginConfigMissing)
                System.err.println("[minion] 已启用的插件没有装载，本次运行没有发起模型请求: " + reason);
            try { llm.close(); } catch (Exception ignored) { }
            sessionLock.close();
            return 1;
        }
        // init 里带上实际装到这个会话上的上下文策略（能力补齐 WP7）：报的是 applyContext / apply 用过的那一份设置，
        // 不是配置文件里写的——前缀稳定压着工具结果预算时，这里是 budget_effective=false
        protocol.systemInit(session.id, model, registry.schemas().size(), args.permissionMode,
                com.minion.core.config.ContextStrategy.of(runtime.preservePrefixCache, runtime.toolResultsBudgetEnabled,
                        runtime.toolResultsBudgetChars, runtime.microcompactEnabled, runtime.microcompactIdleMinutes).toJson());
        if (sdkDuplex)
            for (String reason : pluginConfigMissing) protocol.systemNotice(session.id, "plugin_config_missing", reason);

        // §12.2 SDK 双向模式：stdin/stdout NDJSON 循环（initialize/interrupt/can_use_tool/
        // set_permission_mode/set_model/keep_alive + user 帧串行跑轮）
        if (sdkDuplex) {
            final Config cfg = config;
            final AgentLoop sdkLoop = loop;
            // 宿主 can_use_tool 回调：完整链路由 AgentLoop 内嵌（evaluatePolicy → 宿主 →
            // updatedInput 重校验 → guard）；桥超时 fail-closed deny
            loop.setCanUseToolCallback(new AgentLoop.CanUseToolCallback() {
                @Override public boolean requireForAllTools() { return false; }
                @Override public AgentLoop.CanUseToolCallback.Decision check(
                        String toolUseId, com.minion.core.tools.Tool tool,
                        com.google.gson.JsonObject input) {
                    com.google.gson.JsonObject resp = bridge.canUseTool(tool.name(), input);
                    if (resp == null)
                        return AgentLoop.CanUseToolCallback.Decision.deny("宿主无响应（超时/断连/背压）");
                    String behavior = resp.has("behavior") && resp.get("behavior").isJsonPrimitive()
                            ? resp.get("behavior").getAsString() : "";
                    if ("allow".equals(behavior))
                        return AgentLoop.CanUseToolCallback.Decision.allow(
                                resp.has("updatedInput") && resp.get("updatedInput").isJsonObject()
                                        ? resp.getAsJsonObject("updatedInput") : null,
                                resp.has("permissionUpdates") && resp.get("permissionUpdates").isJsonArray()
                                        ? resp.getAsJsonArray("permissionUpdates") : null);
                    return AgentLoop.CanUseToolCallback.Decision.deny(
                            "deny".equals(behavior) ? "宿主拒绝"
                                    : "ask".equals(behavior) ? "宿主要求人工确认（SDK 无交互通道）"
                                    : "behavior 非法: " + behavior);
                }
            });
            // SDK 模式的 MCP 管理器是这个进程自己建的（mcp.json + 插件托管）：退出时要关停，所以声明在 try 外面
            com.minion.core.mcp.McpManager sdkMcp = null;
            try {
                // §12.2 二期控制请求装配（mcp 非 bare 装配；rewind/read_state/context/settings/
                // plugins/stop_task 按可用子系统；不可用项返回明确 unavailable）
                com.minion.core.security.ProjectTrustStore sdkTrust = null;
                if (!args.bare) {
                    sdkTrust = com.minion.core.security.ProjectTrustStore.load(jarDir);
                    // 2026-12-07 W4：mcp.json 里的凭据同样收口进 SecretStore（与 GUI 共用同一套文件与开关）
                    sdkMcp = new com.minion.core.mcp.McpManager(com.minion.core.mcp.McpStore.load(jarDir,
                            com.minion.core.security.SecretStore.shared(jarDir, config.secretStoreV2()),
                            config.credentialsProtect()));
                    sdkMcp.configure(config);   // 企业根证书等（2026-12-07 W10）；headless 没有界面，elicitation 一律回绝
                    sdkMcp.setTrustGate(new com.minion.core.security.TrustGate(
                            sdkTrust, config.trustStoreEnabled(),
                            com.minion.core.security.TrustGate.DENY));   // headless 无 UI：未批准不连
                }
                // 插件声明的托管 MCP（W8）：headless 没有审批界面，只续用界面上批准过的
                if (sdkMcp != null && headlessPlugins != null)
                    headlessPlugins.apply(loop, workspace, Paths.get(System.getProperty("java.io.tmpdir")), args.allowedTools, sdkMcp);
                final com.minion.core.mcp.McpManager activeMcp = sdkMcp;
                java.util.Map<String, SdkRequestHandler> handlers = SdkControlHandlers.build(
                        config, jarDir, workDir, sdkMcp, sdkTrust, loop, null,
                        readState, session, registry, sessionStore,
                        headlessPlugins == null ? null : () -> headlessPlugins.apply(loop, workspace,
                                Paths.get(System.getProperty("java.io.tmpdir")), args.allowedTools, activeMcp));
                SdkDuplex duplex = new SdkDuplex(protocol, new SdkDuplex.TurnEngine() {
                    @Override public String sessionId() { return sdkLoop.session().id; }
                    @Override public void runUserTurn(String prompt) throws Exception { sdkLoop.runUserTurn(prompt); }
                    @Override public boolean lastTurnSucceeded() { return sdkLoop.lastTurnSucceeded(); }
                    @Override public int lastTurnToolRounds() { return sdkLoop.lastTurnToolRounds(); }
                    @Override public String pauseCode() { return sdkLoop.session().taskState.pauseCode; }
                    // WP21：这一轮怎么结束的统一出口记录，result 帧带上
                    @Override public com.minion.core.agent.TerminalDecision terminalDecision() { return sdkLoop.terminalDecision(); }
                    // WP13：子 Agent 返回时主 Agent 空闲——由 SdkDuplex 排进跑用户回合的同一个串行队列
                    @Override public boolean notificationContinuationAvailable() { return sdkLoop.notificationContinuationAvailable(); }
                    @Override public boolean runNotificationContinuationTurn(long generation) { return sdkLoop.runNotificationContinuationTurn(generation); }
                    // 2026-12-17 审计 P1-2：回合收尾、Future 结束之后把没被接下的续接请求再问一遍
                    @Override public void retryParentResumeAfterIdle() { sdkLoop.retryParentResumeAfterIdle(); }
                    // P2-5：immediate 模式下主 Agent 空闲时的通知排空（不开模型轮）
                    @Override public void drainControlNoticesWhenIdle() { sdkLoop.drainControlNoticesWhenIdle(); }
                    @Override public void interrupt() { sdkLoop.interrupt(); }
                    @Override public String setPermissionMode(String mode) {
                        return gate.setSessionPermissionMode(mode) ? null
                                : "mode 仅支持 read-only|workspace-write|acceptEdits|full|plan|bypassPermissions";
                    }
                    @Override public String setModel(String name) {
                        if (name == null || name.trim().isEmpty()) return "缺少 model";
                        String selected = name.trim();
                        LlmClient previous = sdkLoop.llmClient();
                        LlmClient replacement = null;
                        String previousName = sdkLoop.session().modelName;
                        String previousOverride = sdkLoop.session().modelOverride;
                        com.minion.core.config.ModelConfig previousConfig = sdkLoop.session().runtimeModelConfig;
                        String previousActive = activeModel.get();
                        try {
                            com.minion.core.config.ModelConfig selectedConfig = modelConfig.copy();
                            selectedConfig.modelName = selected;
                            replacement = newLlmClient(selectedConfig, selected);
                            sdkLoop.setLlm(replacement);
                            context.setLlm(replacement);
                            sdkLoop.session().modelName = selected;
                            sdkLoop.session().modelOverride = null;
                            sdkLoop.session().runtimeModelConfig = selectedConfig;
                            activeModel.set(selected);
                            sdkLoop.persistSessionOrThrow();
                            if (previous != null) try { previous.close(); } catch (Exception ignored) { }
                            return null;
                        } catch (Exception e) {
                            // A failed durable save must not be reported as failure while the live
                            // client has already changed. Restore both planes and retain the old client.
                            if (replacement != null) {
                                try {
                                    sdkLoop.setLlm(previous);
                                    context.setLlm(previous);
                                    sdkLoop.session().modelName = previousName;
                                    sdkLoop.session().modelOverride = previousOverride;
                                    sdkLoop.session().runtimeModelConfig = previousConfig;
                                    activeModel.set(previousActive);
                                    sdkLoop.persistSession();
                                } catch (Exception rollbackFailure) { e.addSuppressed(rollbackFailure); }
                                try { replacement.close(); } catch (Exception closeFailure) { e.addSuppressed(closeFailure); }
                            }
                            return "模型切换失败: " + e.getMessage();
                        }
                    }
                }, bridge, handlers);
                duplex.bindParentResume(sdkLoop);
                return duplex.run(new java.io.BufferedReader(new java.io.InputStreamReader(
                        System.in, java.nio.charset.StandardCharsets.UTF_8)));
            } catch (java.io.IOException e) {
                System.err.println("[sdk] stdin 读取失败: " + e.getMessage());
                return 1;
            } finally {
                loop.persistSession();
                try { if (loop.llmClient() != null) loop.llmClient().close(); } catch (Exception ignored) { }
                sessionLock.close();
                // 退出时关停 MCP（2026-12-09 审计 P1 #17）：以前漏了这一步，连着的 stdio 子进程、事件流、
                // 心跳线程在这次运行返回之后都没人收（界面退出时是关的，这里与它对齐）
                try { if (sdkMcp != null) sdkMcp.shutdown(); } catch (RuntimeException ignored) { }
            }
        }

        // 单次执行
        String prompt = args.prompt != null ? args.prompt : "";
        if (prompt.isEmpty()) {
            protocol.result(session.id, false, "error_empty_prompt", 0, 0);
            System.err.println("[minion] -p 模式需要 prompt（位置参数或 --print 后跟文本）");
            return 1;
        }

        try {
            loop.runUserTurn(prompt);
            boolean ok = loop.lastTurnSucceeded();
            String exitCode = session.taskState.pauseCode != null ? session.taskState.pauseCode
                    : ok ? "success" : "error_max_turns";
            reportUndeliveredChildResults(protocol, loop, session);   // WP13 §6.6-14：单次运行做不到的事，在 result 之前说
            protocol.result(session.id, ok, exitCode,
                    System.currentTimeMillis() - start, loop.lastTurnToolRounds(), loop.terminalDecision());
            // text 模式输出最终回复
            if (!"stream-json".equals(args.outputFormat)) {
                for (int i = session.messages.size() - 1; i >= 0; i--) {
                    com.minion.core.llm.Message m = session.messages.get(i);
                    if (m.role == com.minion.core.llm.Message.Role.ASSISTANT
                            && m.content != null && !m.content.trim().isEmpty()) {
                        System.out.println(m.content);
                        break;
                    }
                }
            }
            return ok ? 0 : 1;
        } catch (Exception e) {
            reportUndeliveredChildResults(protocol, loop, session);
            protocol.result(session.id, false, "error_exception",
                    System.currentTimeMillis() - start, 0);
            System.err.println("[minion] 执行失败: " + e.getMessage());
            return 1;
        } finally {
            loop.persistSession();
            try { llm.close(); } catch (Exception ignored) { }
            sessionLock.close();
        }
    }

    /**
     * WP13 §6.6-14：单次运行（-p）跑完进程就退出，没有可以续接的串行队列。结束时还有后台子 Agent 没返回、
     * 或有子 Agent 结果没进对话：明确说出来、给出接着办的办法——不静默，也不算作已完成。
     * SDK 双向模式有串行轮次队列，不走这里。返回没处理完的条数（0 = 没有可报的）。
     * 在 result 帧之前发：宿主常常读到 result 就不再读了。
     * public：核心包里的测试直接核对它对各条口径的说法（ParentNotificationDeliveryTest）。
     */
    public static int reportUndeliveredChildResults(StreamJsonProtocol protocol, AgentLoop loop, Session session) {
        try {
            int running = loop.runningBackgroundChildren(), undelivered = loop.undeliveredChildNotices();
            if (running == 0 && undelivered == 0) return 0;
            String message = "能力限制：单次运行（-p）到此结束，"
                    + (running > 0 ? "还有 " + running + " 个后台子 Agent 没返回（进程退出时中断，不算完成）" : "")
                    + (running > 0 && undelivered > 0 ? "；" : "")
                    + (undelivered > 0 ? "还有 " + undelivered + " 条子 Agent 结果没处理" : "")
                    + "。单次运行不会自己续开模型轮：用 -c 或 -r " + session.id + " 再跑一次，或改用 SDK 双向模式"
                    + "（--input-format stream-json；子 Agent 返回后主 Agent 空闲时自动续接，开关 agent.resumeOnChildReturn）。";
            System.err.println("[minion] " + message);
            protocol.systemNotice(session.id, "capability_limit", message);
            return running + undelivered;
        } catch (RuntimeException failed) {   // 这只是一段说明：它出问题不能改变这一次运行的结果
            com.minion.core.diagnostics.DiagnosticLog.warn("child-notice", "capability-limit-report-failed problem=" + failed.getMessage());
            return 0;
        }
    }

    /** 与 SessionManager.newLlm 同一个构造；modelName 非空时替换模型名（子 Agent 指定了别的模型） */
    public static LlmClient newLlmClient(ModelConfig modelConfig, String modelName) {
        return new DeepSeekClient(modelConfig.url, modelConfig.apiKey, modelName,
                modelConfig.thinking, modelConfig.reasoningEffort, modelConfig.provider,
                modelConfig.maxOutputTokens, modelConfig.sessionId);
    }

    /** 与 SessionManager 同一个读取方式（工作区 .minion/model-capabilities，按模型配置指纹归档）；
     *  任何异常都按“没有档案”处理——退回单调用，不影响会话。 */
    static com.minion.core.llm.ModelCapabilityProfile capabilityProfile(Path workDir, ModelConfig model) {
        try {
            Path root = workDir.resolve(".minion/model-capabilities");
            if (!com.minion.core.tools.PathsGuard.inside(workDir.toString(), root)) return null;
            return new com.minion.core.llm.ModelCapabilityStore(root)
                    .load(com.minion.core.agent.ModelProbe.fingerprint(model.copy()));
        } catch (Exception unavailable) { return null; }
    }

    /** 无界面的固定安全子集（Read / Glob / Grep / 写入类 / Bash / Files / Git / NotebookEdit / StructuredOutput），受 --allowedTools 过滤。
     *  Task / Skill / TodoWrite / TodoRead 几个控制工具由 AgentLoop 构造时自己注册；团队、LSP、WebFetch、Office 这些只在界面的 ToolAssembler 里 */
    static ToolRegistry newRegistry(Workspace workspace,Config config,
            com.minion.core.security.ReadStateStore readState,java.util.List<String> allowedTools,
            String checkpointSessionId){
        ToolRegistry registry=new ToolRegistry();
        com.minion.core.checkpoint.CheckpointStore checkpoints=checkpointSessionId==null?null
                :com.minion.core.checkpoint.TurnChanges.store(
                        java.nio.file.Paths.get(workspace.workDir()),checkpointSessionId);
        registry.register(new com.minion.core.tools.ReadTool(workspace,null,null,null,
                readState,config.readCcSemantics()));
        registry.register(new com.minion.core.tools.GlobTool(workspace));
        registry.register(new com.minion.core.tools.GrepTool(workspace));
        registry.register(new com.minion.core.tools.WriteTool(workspace,null,null,checkpoints,null,
                readState,config.readCcSemantics()));
        com.minion.core.tools.EditTool editTool = new com.minion.core.tools.EditTool(workspace,null,null,checkpoints,null,
                readState,config.readCcSemantics());
        editTool.setConfig(config);
        registry.register(editTool);
        registry.register(new com.minion.core.tools.MultiEditTool(workspace,null,null,checkpoints,null,
                readState,config.readCcSemantics()));
        com.minion.core.tools.ApplyPatchTool applyPatch = new com.minion.core.tools.ApplyPatchTool(workspace,null,null,checkpoints,null,
                readState,config.readCcSemantics());
        applyPatch.setConfig(config);
        registry.register(applyPatch);
        registry.register(new com.minion.core.tools.BashTool(workspace,null,config));
        registry.register(new com.minion.core.tools.dev.FilesTool(workspace));
        registry.register(new com.minion.core.tools.dev.GitTool(workspace));
        registry.register(new com.minion.core.tools.NotebookEditTool(workspace));
        registry.register(new com.minion.core.tools.StructuredOutputTool());
        return allowedTools==null||allowedTools.isEmpty()?registry:filterRegistry(registry,allowedTools);
    }

    /** 根会话的注册表加上 Config 只读视图（与界面同一个工具，2026-12-13 WP2）：受 --allowedTools 约束；
     *  子 Agent 的注册表不带它（与界面一致）。装配契约测试从这里看根会话真实拿到的工具 */
    static ToolRegistry withConfigTool(ToolRegistry registry, Config config, java.util.List<String> allowedTools) {
        if (toolAllowed("Config", allowedTools))
            registry.register(new com.minion.core.tools.ConfigViewTool(new com.minion.core.config.FeatureFlags(config)));
        return registry;
    }

    /** --allowedTools 为空 = 不限制；否则逐项按去掉首尾空白后的名字比（与插件工具同一个口径） */
    static boolean toolAllowed(String tool, java.util.List<String> allowedTools) {
        if (allowedTools == null || allowedTools.isEmpty()) return true;
        for (String candidate : allowedTools) if (candidate != null && candidate.trim().equals(tool)) return true;
        return false;
    }

    /** 工具白名单过滤：只保留 allowedTools 列出的工具 */
    private static ToolRegistry filterRegistry(ToolRegistry full, java.util.List<String> allowed) {
        ToolRegistry filtered = new ToolRegistry();
        for (String name : allowed) {
            com.minion.core.tools.Tool tool = full.get(name.trim());
            if (tool != null) filtered.register(tool);
        }
        return filtered;
    }
}
