package com.minion.gui.command;

import com.google.gson.JsonObject;
import com.minion.core.plugins.PluginLoader.PluginCommand;
import com.minion.core.skills.Skill;
import com.minion.core.tools.Tool;
import com.minion.core.tools.ToolResult;
import com.minion.core.tools.context.MemoryTool;
import com.minion.core.agent.ExecutionMode;
import com.minion.gui.session.SessionHandle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 斜杠命令本地分发（恢复 CLI 语义）：返回 null = 非命令（按普通消息发送）；
 *  非 null = 已本地执行的命令展示文本。命令结果永不发给 LLM。 */
public class CommandDispatcher {

    public CommandDispatcher() { }

    /** /config 的 FeatureFlags 视图（§13.1：值、来源、生效范围）；未接线时命令返回不可用提示 */
    private java.util.function.Supplier<com.minion.core.config.FeatureFlags> flags = () -> null;

    /** /stats 本地使用统计视图（§13.3）；未接线时命令返回不可用提示 */
    private java.util.function.Supplier<String> stats = () -> null;

    /** /doctor 环境与配置诊断（§13.1）；未接线时命令返回不可用提示 */
    private java.util.function.Supplier<String> doctor = () -> null;

    /** §7.2 /plugin 插件管理（列表/安装/启停/回退/市场）；未接线时返回提示 */
    private java.util.function.Function<String[], String> plugin = parts -> null;

    /** §12.3 /ide 本地 IDE 桥接命令处理（status/start/stop/selection/diagnostics/open） */
    private java.util.function.BiFunction<SessionHandle, String[], String> ideHandler = (h, parts) -> null;
    private java.util.function.BiFunction<SessionHandle, String[], String> computerHandler = (h, parts) -> null;

    /** §10.7 会话 → 后台任务注册表（ProcessTool 唯一真源；null=无后台段） */
    private java.util.function.Function<SessionHandle, com.minion.core.agent.RuntimeJobRegistry>
            taskRegistry = h -> null;

    /** §10.5 会话 → 输出样式目录（内置+user+project 合并；null=未接线） */
    private java.util.function.Function<SessionHandle, com.minion.core.ui.outputstyles.OutputStyleCatalog>
            styleCatalog = h -> null;

    /** §10.5 样式选择落盘（config output.style；新会话生效） */
    private java.util.function.BiConsumer<SessionHandle, String> styleSetter = (h, name) -> { };

    /** §10.5 主题落盘（config ui.theme；界面随重启/重开完全应用） */
    private java.util.function.Consumer<String> themeSetter = id -> { };

    /** §3.7 MCP prompts 命名空间命令：输入 /server:prompt args → 返回结果文本（null=非 prompt 命令） */
    private java.util.function.BiFunction<SessionHandle, String, String> mcpPrompt
            = (h, rest) -> null;

    public CommandDispatcher mcpPrompt(java.util.function.BiFunction<SessionHandle, String, String> handler) {
        this.mcpPrompt = handler;
        return this;
    }

    /** /mcp：MCP 服务器清单与状态（装配方从 McpManager 取；null=未接线）。2026-12-07 W4 以前调的是全库不存在的 "MCP" 工具 */
    private volatile java.util.function.Supplier<String> mcpStatus = () -> null;

    public CommandDispatcher mcpStatus(java.util.function.Supplier<String> supplier) {
        this.mcpStatus = supplier;
        return this;
    }

    /** /skill-eval <技能名|all>（2026-12-07 W10）：后台跑技能的金样例评测；返回一句“已开始”，结果稍后回系统行。未接线 = null */
    private volatile java.util.function.BiFunction<SessionHandle, String, String> skillEval = (h, target) -> null;

    public CommandDispatcher skillEval(java.util.function.BiFunction<SessionHandle, String, String> handler) {
        this.skillEval = handler;
        return this;
    }

    /** /btw <旁支问题>（组合 A P0-1）：旁路只读问答。异步——立即返回一句「已发出」，答案稍后经会话的
     *  命令回复行回显（不进 LLM 历史）。未接线（无界面 / 测试）时返回 null，命令退回接线前的占位提示。 */
    private volatile java.util.function.BiFunction<SessionHandle, String, String> sideConversation = (h, question) -> null;

    public CommandDispatcher sideConversation(java.util.function.BiFunction<SessionHandle, String, String> handler) {
        this.sideConversation = handler == null ? (h, question) -> null : handler;
        return this;
    }

    /** /effort [low|medium|high|xhigh|max|inherit]（组合 A P0-2）：本会话的推理力度覆盖（下一轮请求生效）。
     *  参数原文传进去（空串 = 查看当前生效档位）；返回 null = 没接线，回到接线前的那句提示。 */
    private volatile java.util.function.BiFunction<SessionHandle, String, String> effort = (h, argument) -> null;

    public CommandDispatcher effort(java.util.function.BiFunction<SessionHandle, String, String> handler) {
        this.effort = handler == null ? (h, argument) -> null : handler;
        return this;
    }

    /** /handoff（2.4.46 组合 1）：本会话的模型切换账本与路由开关，只读。参数固定为空串；返回 null = 没接线。 */
    private static final String HANDOFF_UNWIRED = "模型切换与路由：当前环境没有接线的会话，/handoff 在图形界面的会话里查看";
    private volatile java.util.function.BiFunction<SessionHandle, String, String> handoff = (h, argument) -> null;

    public CommandDispatcher handoff(java.util.function.BiFunction<SessionHandle, String, String> handler) {
        this.handoff = handler == null ? (h, argument) -> null : handler;
        return this;
    }

    private static final List<PluginCommand> NO_PLUGIN_COMMANDS = java.util.Collections.emptyList();
    /** §7.2 插件命令清单（已启用插件的 commands/*.md）；每次分发时取，/plugin reload 之后立即跟着变 */
    private volatile java.util.function.Supplier<List<PluginCommand>> pluginCommands = () -> NO_PLUGIN_COMMANDS;
    /** 插件命令展开后的发送通道：把文本作为用户消息发进该会话（没接线就只展开不发送） */
    private volatile java.util.function.BiConsumer<SessionHandle, String> pluginPromptSender = (h, text) -> { };

    public CommandDispatcher pluginCommands(java.util.function.Supplier<List<PluginCommand>> supplier) {
        this.pluginCommands = supplier == null ? () -> NO_PLUGIN_COMMANDS : supplier;
        return this;
    }

    public CommandDispatcher pluginPromptSender(java.util.function.BiConsumer<SessionHandle, String> sender) {
        this.pluginPromptSender = sender == null ? (h, text) -> { } : sender;
        return this;
    }

    /** /sites：站点档案目录（内网浏览器方案 BR15；装配方接上浏览器插件那一份）。null = 这个界面没有挂档案目录 */
    private volatile java.util.function.Supplier<com.minion.core.tools.browser.BrowserSiteStore> siteStore = () -> null;

    public CommandDispatcher siteStore(java.util.function.Supplier<com.minion.core.tools.browser.BrowserSiteStore> supplier) {
        this.siteStore = supplier == null ? () -> null : supplier;
        return this;
    }

    /** /sites 健康摘要读取的浏览器开关实时配置（tools.json browser 段；null = 按 BrowserConfig 默认值显示） */
    private volatile java.util.function.Supplier<com.minion.core.tools.plugin.BrowserConfig> browserConfig = () -> null;

    public CommandDispatcher browserConfig(java.util.function.Supplier<com.minion.core.tools.plugin.BrowserConfig> supplier) {
        this.browserConfig = supplier == null ? () -> null : supplier;
        return this;
    }

    /** /flow：可复用流程目录（内网浏览器方案 BR16；装配方接上浏览器插件那一份）。null = 这个界面没有挂流程目录 */
    private volatile java.util.function.Supplier<com.minion.core.tools.browser.BrowserFlowStore> flowStore = () -> null;

    public CommandDispatcher flowStore(java.util.function.Supplier<com.minion.core.tools.browser.BrowserFlowStore> supplier) {
        this.flowStore = supplier == null ? () -> null : supplier;
        return this;
    }

    /** /preset office 的基准目录（config.properties 与 tools.json 所在目录；默认 Config.jarDir()，测试注入临时目录） */
    private volatile java.util.function.Supplier<java.nio.file.Path> presetJarDir = com.minion.core.config.Config::jarDir;

    public CommandDispatcher presetJarDir(java.util.function.Supplier<java.nio.file.Path> supplier) {
        this.presetJarDir = supplier == null ? com.minion.core.config.Config::jarDir : supplier;
        return this;
    }

    /** /queue add 的优先发送通道（§2.3 now 含中断在途）；未接线时走普通入队 */
    public interface QueuePriority {
        void apply(SessionHandle h, String text, String priority);
    }

    private volatile QueuePriority queuePriority;

    public CommandDispatcher queuePriority(QueuePriority channel) {
        this.queuePriority = channel;
        return this;
    }

    public CommandDispatcher doctor(java.util.function.Supplier<String> supplier) {
        this.doctor = supplier;
        return this;
    }

    /** /doctor lsp：LSP 服务器配置与本机候选的只读报告；未接线时命令返回不可用提示 */
    private volatile java.util.function.Supplier<String> lspDoctor = () -> null;

    public CommandDispatcher lspDoctor(java.util.function.Supplier<String> supplier) {
        this.lspDoctor = supplier == null ? () -> null : supplier;
        return this;
    }

    /** /work（2.4.46 组合 2 第三批）：多对话任务只读总览。参数是命令后面的原文；返回 null = 没接线。 */
    private static final String WORK_UNWIRED = "多对话任务总览：当前环境没有接线的会话，/work 在图形界面的会话里查看";
    private volatile java.util.function.Function<String, String> workQueue = argument -> null;

    public CommandDispatcher workQueue(java.util.function.Function<String, String> handler) {
        this.workQueue = handler == null ? argument -> null : handler;
        return this;
    }

    public CommandDispatcher plugin(java.util.function.Function<String[], String> handler) {
        this.plugin = handler;
        return this;
    }

    public CommandDispatcher ide(java.util.function.BiFunction<SessionHandle, String[], String> handler) {
        this.ideHandler = handler;
        return this;
    }

    public CommandDispatcher computer(java.util.function.BiFunction<SessionHandle, String[], String> handler) {
        this.computerHandler = handler;
        return this;
    }

    public CommandDispatcher taskRegistry(
            java.util.function.Function<SessionHandle, com.minion.core.agent.RuntimeJobRegistry> registryOf) {
        this.taskRegistry = registryOf;
        return this;
    }

    public CommandDispatcher styleCatalog(java.util.function.Function<SessionHandle,
            com.minion.core.ui.outputstyles.OutputStyleCatalog> catalog) {
        this.styleCatalog = catalog;
        return this;
    }

    public CommandDispatcher styleSetter(java.util.function.BiConsumer<SessionHandle, String> setter) {
        this.styleSetter = setter;
        return this;
    }

    public CommandDispatcher themeSetter(java.util.function.Consumer<String> setter) {
        this.themeSetter = setter;
        return this;
    }

    /** /rewind 回退执行器（§9.3）：list=列出可回退消息；execute=按 eventId+mode 回退 */
    public interface RewindApi {
        String list(com.minion.core.agent.Session session);
        String execute(com.minion.core.agent.Session session, String eventId, String mode);
    }

    private volatile RewindApi rewind;

    public CommandDispatcher rewind(RewindApi api) { this.rewind = api; return this; }

    /** /rewind 无参时打开回退选择器（对话框）。未接线（无界面 / 测试）时命令退回文本清单 */
    private volatile java.util.function.Consumer<SessionHandle> rewindOpener;

    public CommandDispatcher rewindOpener(java.util.function.Consumer<SessionHandle> opener) {
        this.rewindOpener = opener;
        return this;
    }

    /** 会话级开关（输入舱的两个下拉与斜杠命令是同一套开关的两个入口）：/model、/auto、/full、/default 与 /new
     *  由会话管理器执行真正的切换并返回反馈文案；分发器不认识 SessionManager，没接线时命令回「未接线」。 */
    public interface SessionControls {
        /** 可用模型的显示名 */
        List<String> models();
        /** 当前会话所用模型的显示名 */
        String currentModel(SessionHandle h);
        /** 把当前会话切到指定模型（显示名或服务端模型名）；返回反馈文案 */
        String switchModel(SessionHandle h, String name);
        /** 对话权限：default / auto / full；返回反馈文案 */
        String setPermission(String choice);
        /** 在指定项目新建对话并打开（项目名留空 = 当前项目）；返回反馈文案 */
        String newConversation(String projectQuery);
    }

    private volatile SessionControls sessionControls;

    public CommandDispatcher sessionControls(SessionControls controls) {
        this.sessionControls = controls;
        return this;
    }

    public CommandDispatcher featureFlags(java.util.function.Supplier<com.minion.core.config.FeatureFlags> supplier) {
        this.flags = supplier;
        return this;
    }

    public CommandDispatcher stats(java.util.function.Supplier<String> supplier) {
        this.stats = supplier;
        return this;
    }

    public String dispatch(SessionHandle h, String input) {
        if (input == null || !input.trim().startsWith("/")) return null;
        String[] parts = input.trim().split("\\s+");
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        if ("/help".equals(cmd)) return helpText();
        if ("/config".equals(cmd) || "/开关".equals(cmd)) return configText(parts);
        if ("/stats".equals(cmd) || "/统计".equals(cmd)) return statsText();
        if ("/rewind".equals(cmd) || "/回退".equals(cmd)) return rewindText(h, parts);
        if ("/cost".equals(cmd) || "/费用".equals(cmd)) return costText(h);
        if ("/output-style".equals(cmd) || "/输出样式".equals(cmd)) {
            // §10.5 输出样式：无参=列表；带名=选择落盘（新会话生效）
            com.minion.core.ui.outputstyles.OutputStyleCatalog catalog =
                    h == null ? null : styleCatalog.apply(h);
            if (catalog == null) return "输出样式未接线";
            if (parts.length < 2) {
                StringBuilder sb = new StringBuilder("输出样式（/output-style <名> 选择；新会话生效）：");
                for (com.minion.core.ui.outputstyles.OutputStyle s : catalog.all())
                    sb.append("\n  ").append(s.hint());
                return sb.toString();
            }
            com.minion.core.ui.outputstyles.OutputStyle picked = catalog.resolve(parts[1]);
            styleSetter.accept(h, picked.name);
            return "已选择输出样式 " + picked.name + "（新会话生效；default=不改动系统提示）";
        }
        if ("/theme".equals(cmd) || "/color".equals(cmd) || "/主题".equals(cmd)) {
            // §10.5 主题：列表与选择（ui.theme 持久化；界面随重启/重开窗口完全应用）
            StringBuilder sb = new StringBuilder();
            for (com.minion.gui.theme.Theme.Variant v : com.minion.gui.theme.Theme.Variant.values())
                sb.append("\n  ").append(v.id).append(" — ").append(v.label)
                        .append(com.minion.gui.theme.Theme.activeId().equals(v.id) ? "（当前）" : "");
            if (parts.length < 2)
                return "主题（/theme <id> 选择）：" + sb;
            com.minion.gui.theme.Theme.Variant picked = com.minion.gui.theme.Theme.variant(parts[1]);
            themeSetter.accept(picked.id);
            return "主题 " + picked.label + " 已保存（重启或重开窗口后完全应用）";
        }
        if ("/computer".equals(cmd)) {
            String result = computerHandler.apply(h, parts);
            return result == null ? "计算机使用插件未启用或未接线；请先在 设置 → 插件与工具 里启用" : result;
        }
        if ("/ide".equals(cmd)) {
            // §12.3 本地 IDE 桥接（路径 A）：状态查看、启停、选区/诊断/打开文件
            String result = ideHandler == null ? null : ideHandler.apply(h, parts);
            return result == null
                    ? "IDE 桥接未接线（配置 ide.bridge.enabled=true 或输入 /ide start 启动监听）"
                    : result;
        }
        if ("/tasks".equals(cmd) || "/bashes".equals(cmd) || "/任务面板".equals(cmd)) {
            // §10.6/§10.7 共用可视化模型（只读快照；变更走 TaskV2/TodoWrite/TaskStop 工具）
            if (h == null || h.loop == null) return "无活动会话";
            com.minion.core.agent.RuntimeJobRegistry jobs = null;
            try { jobs = taskRegistry.apply(h); } catch (Exception ignored) { }
            // WP20 §9.4.8：/tasks 与 TodoRead、界面、SDK 事件读同一份清单（带清单版本，方便对照）
            com.minion.core.agent.Session board = h.loop.session();
            return com.minion.core.agent.TaskBoardModel.render(
                    com.minion.core.agent.TaskBoardModel.snapshot(board, jobs),
                    com.minion.core.agent.TaskBoardModel.reconciliation(board),
                    com.minion.core.agent.TaskBoardModel.listVersion(board));
        }
        if ("/plugin".equals(cmd) || "/插件".equals(cmd) || "/plugins".equals(cmd) || "/reload-plugins".equals(cmd)) {
            // §7.2 /plugin 系（/plugins 等价 /plugin list，/reload-plugins 等价 /plugin reload）
            String[] effective = "/plugins".equals(cmd) ? new String[]{"/plugin", "list"}
                    : "/reload-plugins".equals(cmd) ? new String[]{"/plugin", "reload"} : parts;
            String result = plugin.apply(effective);
            return result == null ? "插件管理未接线" : result;
        }
        if ("/doctor".equals(cmd) || "/诊断环境".equals(cmd)) {
            if (parts.length > 1 && "lsp".equalsIgnoreCase(parts[1].trim())) {
                String report = lspDoctor.get();
                return report == null ? "/doctor lsp 不可用（LSP 诊断源未接线）" : report;
            }
            String text = doctor == null ? null : doctor.get();
            return text == null ? "/doctor 不可用（诊断源未接线）" : text;
        }
        // ==================== §11.2 补齐命令（v2.4 全清单） ====================
        if ("/new".equals(cmd) || "/新对话".equals(cmd)) return newText(joinTail(parts, 1));
        if ("/clear".equals(cmd) || "/reset".equals(cmd) || "/清空".equals(cmd))
            return "会话清空：请新建对话（/new 或 Ctrl+N）；CLI 用 minion -p（每次独立）";
        if ("/model".equals(cmd) || "/模型".equals(cmd)) return modelText(h, parts);
        // 对话级权限（只改本项目共用的那扇 ConfirmGate 的会话态，不落盘；deny 规则仍拒绝）。全局权限策略仍是 /permissions
        if ("/auto".equals(cmd) || "/自动审批".equals(cmd)) return permissionText("auto");
        if ("/full".equals(cmd) || "/完全授权".equals(cmd)) return permissionText("full");
        if ("/default".equals(cmd) || "/逐次确认".equals(cmd)) return permissionText("default");
        if ("/effort".equals(cmd)) return effortText(h, input);
        if ("/status".equals(cmd) || "/状态".equals(cmd)) return statusText(h);
        // 2.4.44 M2-4：不带参数的 /vim 是开关，会话层直接翻转；走到这里的给一句与实际行为一致的说明
        if ("/vim".equals(cmd)) return "Vim 模式：/vim 是开关，不带参数，再输一次 /vim 开启或关闭。开启后先是 NORMAL，按 i 进入插入模式输入，Esc 回到 NORMAL；NORMAL 下 ← →（或 h l）移动光标，Home / End（或 0 / $）到行首、行尾";
        if ("/add-dir".equals(cmd)) return addDirText(parts);
        if ("/resume".equals(cmd) || "/continue".equals(cmd) || "/恢复".equals(cmd)) return resumeText(h, parts);
        if ("/rename".equals(cmd) || "/改名".equals(cmd)) return renameText(h, parts);
        if ("/export".equals(cmd) || "/导出".equals(cmd)) return exportText(h);
        if ("/diff".equals(cmd) || "/变更".equals(cmd)) return dispatchLocalTool(h, "Git", gitDiffArgs());
        if ("/branch".equals(cmd) || "/fork".equals(cmd) || "/分叉".equals(cmd)) return branchText();
        if ("/btw".equals(cmd) || "/旁支".equals(cmd)) return btwText(h, input, parts);
        if ("/handoff".equals(cmd)) return handoffText(h);
        if ("/work".equals(cmd) || "/任务".equals(cmd) || "/任务队列".equals(cmd)) return workQueueText(arguments(input));
        if ("/insights".equals(cmd) || "/洞察".equals(cmd)) return "Insights 属 prompt 命令（分析历史会话）；请直接发送分析请求";
        if ("/mcp".equals(cmd)) return mcpStatusText(parts);
        if ("/security-review".equals(cmd) || "/安全审查".equals(cmd)) return armMode(h, ExecutionMode.REVIEW);
        if ("/commit".equals(cmd) || "/提交".equals(cmd)) return commitText(parts);
        if ("/statusline".equals(cmd)) return "StatusLine：随第 10 章 UI 切片实现";
        if ("/output-style".equals(cmd)) return "Output Style：随第 10 章 UI 切片实现";
        if ("/exit".equals(cmd) || "/quit".equals(cmd) || "/退出".equals(cmd)) return "退出：请关闭 GUI 窗口（CLI 自动退出）";
        if ("/init".equals(cmd) || "/初始化".equals(cmd)) return initText(h);
        // ==================== 既有命令 ====================
        if ("/skills".equals(cmd)) return skillsText(h);
        if ("/browser".equals(cmd) || "/浏览器".equals(cmd)) return dispatchBrowser(h, arguments(input));
        if ("/sites".equals(cmd) || "/站点".equals(cmd)) return sitesText(arguments(input));
        if ("/preset".equals(cmd)) return presetText(parts);
        if ("/flow".equals(cmd) || "/流程".equals(cmd)) return flowText(arguments(input));
        if ("/batch".equals(cmd) || "/批量".equals(cmd)) return dispatchBatch(h, arguments(input));
        if ("/skill-eval".equals(cmd) || "/技能评测".equals(cmd)) return skillEvalText(h, parts);
        if ("/skill".equals(cmd)) return dispatchSkill(h, parts);
        if ("/tokens".equals(cmd)) return tokensText(h);
        if ("/compact".equals(cmd)) return dispatchCompact(h);
        if ("/capabilities".equals(cmd) || "/能力".equals(cmd)) return capabilitiesText();
        if ("/diagnostics".equals(cmd) || "/诊断".equals(cmd)) return dispatchDiagnostics(h, parts);
        if ("/logs".equals(cmd) || "/日志".equals(cmd)) return dispatchLocalTool(h, "Logs", logsArgs(parts));
        if ("/update".equals(cmd) || "/更新".equals(cmd)) return dispatchLocalTool(h, "Update", updateArgs(parts));
        if ("/checkpoints".equals(cmd) || "/检查点".equals(cmd)) return dispatchLocalTool(h, "Checkpoint", checkpointArgs(parts));
        if ("/queue".equals(cmd) || "/队列".equals(cmd)) return dispatchQueue(h, parts);
        if ("/plan".equals(cmd) || "/计划".equals(cmd)) return armMode(h,ExecutionMode.PLAN);
        if ("/goal".equals(cmd) || "/目标".equals(cmd)) return armMode(h,ExecutionMode.GOAL);
        if ("/review".equals(cmd) || "/审查".equals(cmd)) return armMode(h,ExecutionMode.REVIEW);
        if ("/normal".equals(cmd) || "/普通".equals(cmd)) return armMode(h,ExecutionMode.NORMAL);
        if ("/task".equals(cmd) || "/agents".equals(cmd)) {
            // §7.3 /agents：任务视图 + 子代理清单（内置 + 项目 + 已启用插件，标明来源）
            StringBuilder taskView = new StringBuilder(h.session.taskState.render(h.session.todos));
            if ("/agents".equals(cmd) && h.loop != null)
                taskView.append(agentsText(h.loop.agentDefinitions(), h.loop.browserSubagentAvailable()));
            return taskView.toString();
        }
        if ("/context".equals(cmd) || "/上下文".equals(cmd)) {
            // §5.5 上下文占用视图；无循环运行时回退 Context 工具状态
            if (h.loop != null) return h.loop.contextView();
            return dispatchLocalTool(h, "Context", simpleAction(parts,"status"));
        }
        // 路线图 T17：把核心参考文件固定到上下文（压缩后优先重读）/ 取消固定。落盘放会话线程，结果回系统行
        if ("/pin".equals(cmd) || "/固定".equals(cmd) || "/unpin".equals(cmd) || "/取消固定".equals(cmd)) {
            if (h == null || h.loop == null) return "无活动会话";
            final boolean pin = !cmd.startsWith("/u");
            final String path = String.join(" ", java.util.Arrays.copyOfRange(parts, 1, parts.length)).replace("\"", "").trim();
            if (path.isEmpty()) return (pin ? "用法: /pin <工作区内的文件路径>（压缩后会优先重读）" : "用法: /unpin <文件路径>")
                    + "；/context 可查看已固定的文件";
            h.pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        boolean changed = pin ? h.loop.pinFile(path) : h.loop.unpinFile(path);
                        h.controller.onSystem(changed ? (pin ? "已固定到上下文：" : "已取消固定：") + path + "（下一次压缩后"
                                + (pin ? "会优先重读" : "不再重读") + "）" : (pin ? "这个文件已经固定过了：" : "这个文件没有固定过：") + path);
                    } catch (IllegalArgumentException invalid) {
                        h.controller.onSystem((pin ? "固定失败：" : "取消固定失败：") + invalid.getMessage());
                    }
                }
            });
            return pin ? "正在把文件固定到上下文…" : "正在取消固定…";
        }
        if ("/memory".equals(cmd) || "/记忆".equals(cmd)) return dispatchLocalTool(h, "Memory", memoryArgs(parts));
        if ("/permissions".equals(cmd) || "/权限".equals(cmd)) return dispatchLocalTool(h, "Permission", permissionArgs(parts));
        if ("/secrets".equals(cmd) || "/密钥".equals(cmd)) return dispatchLocalTool(h, "Secrets", simpleAction(parts,"list"));
        // §7.1 user-invocable 技能别名：/skill-name [参数] 等价 /skill <name> [参数]（内置命令优先）
        if (cmd.length() > 1) {
            for (Skill s : skillsOf(h)) {
                if (s.userInvocable && cmd.substring(1).equalsIgnoreCase(s.name)) {
                    String[] forwarded = new String[parts.length + 1];
                    forwarded[0] = "/skill";
                    forwarded[1] = s.name;
                    System.arraycopy(parts, 1, forwarded, 2, parts.length - 1);
                    return dispatchSkill(h, forwarded);
                }
            }
        }
        // §7.2 插件命令：/<插件>:<命令> [参数]（没有重名时 /<命令> 也行）。正文展开后作为用户消息发进当前会话，
        // 排在内置命令与技能别名之后、MCP 提示命令之前
        if (cmd.length() > 1) {
            String pluginHit = dispatchPluginCommand(h, cmd.substring(1), arguments(input));
            if (pluginHit != null) return pluginHit;
        }
        // §3.7 二期：MCP prompts 命名空间斜杠命令 /server:prompt [参数]——
        // server 前缀防命令冲突；展开后的消息作为 prompt 发送（走正常 send 路径）
        if (cmd.length() > 1 && cmd.indexOf(':') > 1) {
            String tail = joinTail(parts, 1);
            String rest = tail.isEmpty() ? cmd.substring(1)
                    : cmd.substring(1) + " " + tail;
            String result = mcpPrompt.apply(h, rest);
            if (result != null) return result;
        }
        return "未知命令 " + parts[0] + "（/help 查看）";
    }

    /** /config [过滤词]：FeatureFlags 值/来源/生效范围视图（§13.1；只读展示，修改走 config.properties） */
    private String configText(String[] parts) {
        com.minion.core.config.FeatureFlags view = flags.get();
        if (view == null) return "配置视图不可用（FeatureFlags 未接线）";
        return view.render(parts.length > 1 ? parts[1] : null);
    }

    /** /stats：本地使用统计（§13.3；会话/消息/token 累计，快照落 stats.json） */
    private String statsText() {
        String text = stats.get();
        return text == null ? "统计不可用（数据源未接线）" : text;
    }

    /** /rewind [list | eventId [conversation|summarize|code|both]]：无参打开回退选择器（§9.3） */
    private String rewindText(SessionHandle h, String[] parts) {
        RewindApi api = rewind;
        if (api == null) return "/rewind 不可用（回退执行器未接线）";
        if (h.session == null) return "/rewind 不可用（会话未装载）";
        if (parts.length == 2 && "list".equalsIgnoreCase(parts[1])) return api.list(h.session);
        if (parts.length == 1) {
            java.util.function.Consumer<SessionHandle> opener = rewindOpener;
            if (opener == null) return api.list(h.session);   // 没有界面选择器：退回文本清单
            if (h.deleted) return "/rewind 不可用（会话已删除）";
            if (h.running) return "/rewind 不可用：任务运行中不能回退，等它结束或先终止";
            opener.accept(h);
            return "已打开回退选择器（也可双击 Esc）。文本方式：/rewind list 查看可回退点";
        }
        String mode = parts.length >= 3 ? parts[2].toLowerCase(Locale.ROOT) : "conversation";
        return api.execute(h.session, parts[1], mode);
    }

    /** /cost：会话成本与缓存打破视图（§1.1；数据来自会话循环的 CostTracker） */
    private String costText(SessionHandle h) {
        if (h.loop == null) return "/cost 不可用（会话未装载）";
        return h.loop.costReport();
    }

    // ==================== §11.2 补齐命令的辅助方法 ====================

    /** /model：无参列出当前与可用模型；带名切换当前会话的模型（不动全局默认；运行中被拒时原因在反馈里） */
    private String modelText(SessionHandle h, String[] parts) {
        SessionControls controls = sessionControls;
        if (controls == null) return "模型切换未接线（命令分发器没有接到会话管理器）";
        List<String> names = controls.models();
        String available = names.isEmpty() ? "（还没有配置模型，请在设置里添加）" : String.join("、", names);
        String name = joinTail(parts, 1).trim();
        if (name.isEmpty())
            return "当前模型：" + controls.currentModel(h) + "\n可用：" + available + "\n切换（只影响本会话）：/model <模型名>";
        return controls.switchModel(h, name);
    }

    private String permissionText(String choice) {
        SessionControls controls = sessionControls;
        return controls == null ? "对话权限切换未接线（命令分发器没有接到会话管理器）" : controls.setPermission(choice);
    }

    /** /new [项目名]：在指定项目新建对话并打开；留空 = 当前项目 */
    private String newText(String projectQuery) {
        SessionControls controls = sessionControls;
        return controls == null ? "新建对话未接线（命令分发器没有接到会话管理器）" : controls.newConversation(projectQuery);
    }

    /** 是不是 /new（别名 /新对话）。没有打开的对话时，输入框要把它直接交给会话管理层，不能先建一个“载体”对话 */
    public static boolean isNewConversation(String input) {
        if (input == null || !input.trim().startsWith("/")) return false;
        String cmd = input.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        return "/new".equals(cmd) || "/新对话".equals(cmd);
    }

    /** 命令后面的参数原文（如 /new 的项目名，可含空格）；没有参数返回空串 */
    public static String arguments(String input) {
        String[] parts = input.trim().split("\\s+", 2);
        return parts.length > 1 ? parts[1].trim() : "";
    }

    /** 输入的是不是 /help 清单里列出的命令（不带参数也能执行的那些）。
     *  任务运行中在输入框里输入这类命令时立即执行，而不是把“/auto”这几个字排给下一个任务。 */
    public static boolean isDocumented(String input) {
        if (input == null || !input.trim().startsWith("/")) return false;
        String cmd = input.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        for (String[] entry : helpCatalog()) if (entry[0].equals(cmd)) return true;
        return false;
    }

    private String statusText(SessionHandle h) {
        return "会话: " + (h.title != null ? h.title : h.id)
                + "\n模型: " + (h.session != null ? h.session.modelName : "未知")
                + "\n运行中: " + h.isLoaded()
                + "\n工具: " + (h.loop != null ? h.loop.registry().schemas().size() : 0)
                + "\n上下文: " + (h.loop != null && h.loop.contextManager() != null
                        ? h.loop.contextManager().estimate(h.session.messagesSnapshot()) + " token" : "未启用");
    }

    private String addDirText(String[] parts) {
        if (parts.length < 2) return "用法: /add-dir <目录路径>";
        return "附加目录请在 GUI 设置窗口（工作空间管理）添加\n请求目录: " + parts[1];
    }

    private String resumeText(SessionHandle h, String[] parts) {
        return "会话恢复：请使用 GUI 侧边栏（历史会话列表）\n"
                + "当前会话: " + h.id + (parts.length > 1 ? "\n搜索词: " + parts[1] : "");
    }

    private String renameText(SessionHandle h, String[] parts) {
        if (parts.length < 2) return "用法: /rename <新标题>";
        return "会话改名: " + parts[1] + "（请通过 GUI 侧边栏右键操作）\n当前标题: " + h.title;
    }

    private String exportText(SessionHandle h) {
        return "导出会话：请使用 GUI 菜单（文件→导出 Markdown）\n会话: " + h.id + "（" + h.session.messages.size() + " 条消息）";
    }

    private static com.google.gson.JsonObject gitDiffArgs() {
        com.google.gson.JsonObject args = new com.google.gson.JsonObject();
        args.addProperty("action", "diff");
        return args;
    }

    private String branchText() {
        return "分叉会话：请使用 GUI 侧边栏（右键→分叉）";
    }

    /**
     * /btw 旁路只读问答（组合 A P0-1）。接了线就走 {@link #sideConversation}：
     * 没有问题给用法、开关关掉逐字回到接线前的占位提示、否则在旁路线程上发一次不带工具的请求并立即回一句「已发出」。
     * 没接线（无界面 / 测试 / 开关关闭）时与接线前逐字一致。
     */
    private String btwText(SessionHandle h, String input, String[] parts) {
        if (parts.length < 2) return com.minion.core.agent.SideConversationService.USAGE;
        java.util.function.BiFunction<SessionHandle, String, String> handler = sideConversation;
        String started = handler == null ? null : handler.apply(h, arguments(input));
        if (started != null) return started;
        return com.minion.core.agent.SideConversationService.NOT_AVAILABLE;
    }

    /**
     * /effort（组合 A P0-2）。接了线就走 {@link #effort}：不带参数看当前生效档位，
     * 带档位只写本会话的下一轮覆盖（不写全局模型配置、不打断在途的流）。没接线时与接线前逐字一致。
     */
    private String effortText(SessionHandle h, String input) {
        java.util.function.BiFunction<SessionHandle, String, String> handler = effort;
        String answer = handler == null ? null : handler.apply(h, arguments(input));
        if (answer != null) return answer;
        return "推理力度切换：请在设置窗口（模型配置）调整 model.reasoningEffort\n当前: "
                + (h != null && h.loop != null ? h.session.modelName : "未知");
    }

    /** /handoff（2.4.46 组合 1）：接了线就把正文交给会话层；没接线（无界面 / 测试）时给一句固定提示。 */
    private String handoffText(SessionHandle h) {
        java.util.function.BiFunction<SessionHandle, String, String> handler = handoff;
        String answer = handler == null ? null : handler.apply(h, "");
        return answer != null ? answer : HANDOFF_UNWIRED;
    }

    /** /work（2.4.46 组合 2 第三批）：接了线就把命令后面的参数交给会话层；没接线（无界面 / 测试）时给一句固定提示。 */
    private String workQueueText(String argument) {
        java.util.function.Function<String, String> handler = workQueue;
        String answer = handler == null ? null : handler.apply(argument);
        return answer != null ? answer : WORK_UNWIRED;
    }

    private String commitText(String[] parts) {
        return "Git 提交：请使用 Git 工具（stage → commit）\n"
                + "归因（attribution.commit 默认 true）自动追加 Generated with Minion + Co-Authored-By";
    }

    /** §6.3 /init：分析代码库生成 MINION.md（prompt 命令——展开为指导文本发模型） */
    private String initText(SessionHandle h) {
        return "[系统指令] 请分析当前代码库并生成 MINION.md 文件，写入项目根目录。要点：\n"
                + "1. 项目简介（一段话）\n2. 构建与测试命令\n3. 代码风格约定\n"
                + "4. 常见陷阱与注意事项\n5. 目录结构概览\n"
                + "使用 Read/Glob/Grep 工具探索代码后，用 Write 工具生成 MINION.md。";
    }

    /**
     * /skill-eval <技能名|all>（2026-12-07 W10）：跑该技能 golden.json 的金样例——每个金样例起一个无界面子进程跑真实模型，
     * 要几十秒到几分钟，所以装配方在后台跑，结果回系统行。命令本身立刻返回一句“已开始”。
     */
    private String skillEvalText(SessionHandle h, String[] parts) {
        String target = parts.length > 1 ? parts[1].trim() : "";
        if (target.isEmpty())
            return "用法: /skill-eval <技能名|all>（跑 skills/<技能名>/golden.json 的金样例；每个金样例起一个无界面子进程跑真实模型，"
                    + "结果稍后显示在这里，报告在工作区的 eval-report/skill-<名>/summary.md）";
        if (h == null) return "无活动会话";
        String started = skillEval.apply(h, target);
        return started == null ? "技能评测未接线" : started;
    }

    private static String helpText() {
        return "可用命令：\n"
                + "/help            显示本帮助\n"
                + "/config [过滤]   查看行为开关的值、来源与生效范围\n"
                + "/preset office   办公推荐预设：不带子命令或 preview 只读预览，apply 备份后写入白名单，reset 从备份回退\n"
                + "/skills          列出可用技能\n"
                + "/skill <名> [参数]  加载技能到当前会话（可附参数，下一轮请求生效）\n"
                + "/skill-eval <名|all>  跑技能的金样例评测（golden.json；真实模型，结果稍后显示在这里）\n"
                + "/browser <任务>  交给 browser 子 Agent 在浏览器里完成（主对话只收结论；要浏览器插件启用）\n"
                + "/computer [status|takeover|stop|resume|revoke]  桌面接管、停止与授权状态（resume 仍需确认卡）\n"
                + "/sites [list|show|remove|edit]  站点档案：list 列出、show <id> 看一份、remove <id> 删除、edit <id> 文件位置（browser 子 Agent 在内网站点上怎么走）\n"
                + "/flow [list|show|remove|edit]  可复用流程：list 列出、show <id> 看一份、remove <id> 删除、edit <id> 文件位置（在一个站点上反复做的同一串步骤，存一次、以后 flow_run）\n"
                + "/batch <流程> <输入表>  批量作业：按行跑同一个可复用流程（status <批次id> 看进度、stop <批次id> 停、resume <批次id> <流程> <输入表> 只跑没跑过的行；开跑前确认一次）\n"
                + "/compact         立即压缩上下文\n"
                + "/btw <旁支问题>  旁路只读问答：不打断主线，答案稍后显示在这里（不写进主对话历史）\n"
                + "/effort [low|medium|high|xhigh|max|inherit]  本会话推理力度：下一轮请求生效；不带参数 = 查看当前生效档位\n"
                + "/diagnostics [export]  运行环境诊断/导出报告\n"
                + "/handoff         查看模型切换账本：路由与额度降级开关、白名单、切换上限、每一次自动切换的记录\n"
                + "/work [list|show <序号>|open <序号>]  多对话任务总览：list 列出各对话状态，show <序号> 看一个对话的详情，open <序号> 打开它（只读，不自动接管浏览器）\n"
                + "/logs [行数|export|metrics|metrics-export]  查看/导出脱敏日志与本地指标\n"
                + "/update          检查离线更新包与备份\n"
                + "/checkpoints     查看文件修改检查点\n"
                + "/queue add <任务>  排队到当前任务结束后执行\n"
                + "/plan            下一条消息使用只读计划模式\n"
                + "/goal            下一条消息使用持续目标模式\n"
                + "/review          下一条消息使用独立只读审查模式\n"
                + "/normal          下一条消息恢复普通模式\n"
                + "/model [模型名]  查看可用模型，或切换本会话的模型\n"
                + "/auto            本项目全部对话自动审批（不再逐次确认）\n"
                + "/full            本项目全部对话完全授权（高危操作直接放行）\n"
                + "/default         本项目全部对话恢复逐次确认\n"
                + "/task /agents    查看当前目标、断点、子Agent分工与记录\n"
                + "/sessions [关键词]  搜索会话；/session fork|pin|archive|export\n"
                + "/new [项目名]   在指定项目新建对话（留空=当前项目）\n"
                + "/context         查看上下文组成与占用\n"
                + "/memory [status|list|global|search <词>|verify <短ID>|global_verify <短ID>|pin <短ID>|unpin <短ID>|forget <短ID>|rebuild]  管理项目与全局记忆\n"
                + "/permissions [模式]  查看或切换全局权限策略（落盘）\n"
                + "/secrets         列出已配置密钥名称\n"
                + "/mcp [list]      查看 MCP 服务器与连接状态\n"
                + "/plugin [list|health|install|enable|disable|rollback|approve|market ...]  插件管理"
                + "（/plugins 同 /plugin list；/plugin approve <名> 批准插件的 Hook / MCP / 脚本工具，技能目录里的脚本工具写作 skill:<技能名>；"
                + "插件命令写作 /<插件>:<命令>）\n"
                + "/capabilities    显示本机 Agent 能力与使用入口\n"
                + "/tokens          显示 token 用量统计";
    }

    /** 命令面板（Ctrl+K）用：把 /help 清单拆成「命令 | 说明」，清单只在 helpText 维护一处。
     *  写了参数用法的命令只取命令本身；一行多个命令（/task /agents）取第一个。
     *  另收录几条不在 /help 里、不带参数就能执行且常见的命令（{@link #CATALOG_EXTRAS}）。 */
    public static List<String[]> helpCatalog() {
        List<String[]> out = new ArrayList<String[]>();
        for (String line : helpText().split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("/")) continue;
            String[] parts = trimmed.split("\\s{2,}", 2);
            out.add(new String[] {parts[0].split("\\s+")[0], parts.length > 1 ? parts[1].trim() : ""});
        }
        for (String[] extra : CATALOG_EXTRAS) out.add(extra.clone());
        return out;
    }

    /** 面板额外收录的无参命令（不在 /help 清单里）：命令、说明 */
    private static final String[][] CATALOG_EXTRAS = {
            {"/doctor", "运行环境与配置诊断"},
            {"/status", "查看当前会话状态"},
            {"/stats", "本地使用统计"},
            {"/cost", "会话成本与缓存打破视图"},
            {"/diff", "查看工作区变更"},
            {"/rewind", "打开回退选择器（/rewind list 列出可回退消息）"}};

    private String armMode(SessionHandle h,ExecutionMode mode) {
        h.loop.requestExecutionMode(mode);
        return "执行模式已切换为「"+mode.label+"」，对下一条任务生效。";
    }

    private String capabilitiesText() {
        return "本机能力：\n"
                + "- Python/Anaconda：Python 工具（status/run_code/run_file）\n"
                + "- Excel/CSV：Excel 工具（inspect/read/write/append/merge/pivot/chart/export）\n"
                + "- SQLite：SQLite 工具（schema/query/execute）\n"
                + "- 本地知识库：Knowledge 工具（add/search/list/read/delete）\n"
                + "- 浏览器：Browser/BrowserAction/BrowserEval/BrowserScreenshot/BrowserDebug；仅打开 URL 用 OpenUrl\n"
                + "- 稳定性：Diagnostics、Logs、Checkpoint、Update、任务队列\n"
                + "- 开发构建：Read/Write/Edit/Glob/Grep/Bash、Git、后台进程与构建工具\n"
                + "- 扩展：Skills、MCP、子 Agent\n"
                + "可发送“检查 Python 环境”，Agent 会调用 Python status。";
    }


    /**
     * §7.2 插件命令（W6）：typed 是斜杠后面的第一个词（已转小写），arguments 是它后面的原文（不折叠空白）。
     * 「插件:命令」精确匹配；只写「命令」时要在已启用的插件里独一无二。返回 null = 不是插件命令，交给后面的分支。
     */
    private String dispatchPluginCommand(SessionHandle h, String typed, String arguments) {
        List<PluginCommand> commands = pluginCommands.get();
        if (commands == null || commands.isEmpty()) return null;
        PluginCommand command = null;
        List<PluginCommand> rivals = null;
        int colon = typed.indexOf(':');
        if (colon > 0) {
            String plugin = typed.substring(0, colon), name = typed.substring(colon + 1);
            for (PluginCommand c : commands)
                if (c.plugin.equalsIgnoreCase(plugin) && c.name.equalsIgnoreCase(name)) { command = c; break; }
            if (command == null) return null;   // 不是插件命令：可能是 MCP 提示命令
        } else {
            for (PluginCommand c : commands) {
                if (!c.name.equalsIgnoreCase(typed)) continue;
                if (command == null) command = c;
                else {
                    if (rivals == null) rivals = new ArrayList<PluginCommand>();
                    rivals.add(c);
                }
            }
            if (command == null) return null;
            if (rivals != null) {
                StringBuilder names = new StringBuilder("/" + command.qualified());
                for (PluginCommand r : rivals) names.append("、/").append(r.qualified());
                return "插件命令 /" + typed + " 在多个插件里都有（" + names + "），请写全 /<插件>:<命令>";
            }
        }
        // 只看模板正文：没有 $ARGUMENTS 的空模板带上参数时，展开结果只剩「参数: …」，那不是要发给模型的东西
        if (command.promptBody.trim().isEmpty())
            return "插件命令 /" + command.qualified() + " 没有正文（commands/" + command.name + ".md 是空文件或只有 frontmatter），未发送";
        String expanded = command.expand(arguments);
        pluginPromptSender.accept(h, expanded);
        return "已发送插件命令 /" + command.qualified() + "（" + command.summary() + "，展开 "
                + expanded.length() + " 字符）";
    }

    /** /agents 的子代理清单：内置三个 + 项目定义 + 已启用插件的定义，标明来源、工具面与模型层级；
     *  内置的 browser 子代理只在浏览器插件启用时列出（browserAvailable，内网浏览器方案 BR12） */
    static String agentsText(List<com.minion.core.agent.AgentDefinitions.Definition> definitions, boolean browserAvailable) {
        StringBuilder sb = new StringBuilder("\n\n子代理（task 工具的 subagent_type）：");
        sb.append("\n  [内置] general-purpose — 通用子代理，完整工具集");
        sb.append("\n  [内置] Explore — 只读调查（不改文件）");
        sb.append("\n  [内置] Plan — 只读规划");
        if (browserAvailable) {
            com.minion.core.agent.AgentDefinitions.Definition browser = com.minion.core.agent.AgentDefinitions.browser();
            sb.append("\n  [内置] ").append(browser.name).append(" — ").append(browser.description)
              .append("（tools: ").append(browser.tools).append("；/browser <任务> 直接交给它）");
        }
        for (com.minion.core.agent.AgentDefinitions.Definition d : definitions) {
            sb.append("\n  [").append(sourceLabel(d.source)).append("] ").append(d.name).append(" — ")
                    .append(d.description.isEmpty() ? "（无描述）" : d.description);
            if (!d.tools.isEmpty()) sb.append("（tools: ").append(d.tools).append("）");
            if (!d.modelTier.isEmpty()) sb.append("（模型层级: ").append(d.modelTier).append("）");
            if (!d.systemPrompt.isEmpty()) sb.append("（角色提示词 ").append(d.systemPrompt.length()).append(" 字符）");
        }
        sb.append("\n项目定义直接编辑 .minion/agents/*.md；插件定义随插件启用（/plugin list 查看）。");
        return sb.toString();
    }

    static String sourceLabel(String source) {
        if (source != null && source.startsWith("plugin:")) return "插件 " + source.substring("plugin:".length());
        if (com.minion.core.agent.AgentDefinitions.SOURCE_BUILTIN.equals(source)) return "内置";
        return "项目";
    }

    /**
     * /browser <任务>（内网浏览器方案 BR12）：把任务交给主 Agent，并说明用 browser 子 Agent 完成，主对话只收它的结论。
     * 做法和插件命令 / 技能一样——展开成一条指令，走正常的发送路径（pluginPromptSender），没有另开派发通道。
     * 浏览器插件没启用时不发送，直接告诉用户去哪里启用；不带任务只给用法。
     */
    private String dispatchBrowser(SessionHandle h, String task) {
        if (task == null || task.trim().isEmpty())
            return "用法: /browser <任务>（交给 browser 子 Agent 在浏览器里完成，主对话只收它的结论；"
                    + "例如 /browser 打开 http://oa.corp.local/ 查我本周的待办）";
        if (h == null || h.loop == null || h.loop.registry() == null || h.loop.registry().get("BrowserAction") == null)
            return "浏览器插件没有启用：设置 → 插件与工具 → 浏览器操作 → 勾选「启用」后再用 /browser；本次未发送";
        pluginPromptSender.accept(h, browserTaskInstruction(task));
        return "已交给 browser 子 Agent（任务 " + task.trim().length() + " 字符）";
    }

    /** /browser 展开出来的那条指令（静态：测试核对用） */
    static String browserTaskInstruction(String task) {
        return "[系统指令] 请用 browser 子 Agent 完成下面的浏览器任务：调用 task 工具，subagent_type=\"browser\"，description 里写清目标地址、"
                + "要做的事、要取的数据和返回格式（它看不到本对话）。不要自己直接调用浏览器工具，也不要替它复述页面内容；"
                + "主对话只收它的结论和证据，再据此答复用户。它报告需要登录 / 验证码 / 用户确认时，如实转告用户，由用户处理。\n\n任务：" + task.trim();
    }

    /**
     * /batch（内网浏览器方案 BR17）：批量作业的入口——按行跑同一个可复用流程，结果写回工作区 browser-batch/ 下的一张表。
     * 做法和 /browser 一样——展开成一条指令，走正常的发送路径（pluginPromptSender），由主 Agent 调 BrowserBatch 工具；
     * 开跑之前的那张确认卡仍然由用户在对话里点，这里不替用户点。浏览器插件没启用时不发送；不带参数只给用法（顺带列已有的流程）。
     */
    private String dispatchBatch(SessionHandle h, String args) {
        String a = args == null ? "" : args.trim();
        if (a.isEmpty()) return batchUsage();
        if (h == null || h.loop == null || h.loop.registry() == null || h.loop.registry().get("BrowserBatch") == null)
            return "浏览器插件没有启用（或者这个版本里没有批量作业）：设置 → 插件与工具 → 浏览器操作 → 勾选「启用」后再用 /batch；本次未发送";
        pluginPromptSender.accept(h, batchInstruction(a));
        return "已交给主 Agent（批量作业 " + a.length() + " 字符）";
    }

    /** /batch 展开出来的那条指令（静态：测试核对用） */
    static String batchInstruction(String args) {
        return "[系统指令] 用户要用浏览器批量作业（参数：" + args + "），请用 BrowserBatch 工具办理，不要自己一行一行地调浏览器工具：\n"
                + "- 开跑（<流程id> <输入表>，或者 start <流程id> <输入表> [sheet=工作表]）：action=start。开跑之前先向用户说清这一批要做什么——"
                + "流程叫什么、在哪个站点、输入表有几行数据、结果表会放在工作区的 browser-batch/ 下、流程里的危险点击会怎样（默认不放行）——"
                + "取得用户同意后带 userConfirmed=true 调用；用户点完确认卡之后，把批次 id、结果表位置告诉用户，再用 action=status 查进度、如实转告（哪几行失败、为什么）。\n"
                + "- 续跑（resume <批次id> <流程id> <输入表>）：action=start 带 resume=<批次id>，只跑没跑过的行。失败 / 超时 / 中断的行不会自动重做（它们可能做过一部分）；"
                + "用户要重做，就请他把那几行单独放进一份新的输入表。\n"
                + "- 看进度（status <批次id>，action=status）、要它停（stop <批次id>，action=stop）：直接调用并把结果告诉用户。\n"
                + "- 不要替用户把会话切到「自动批准 / 完全授权」，不要绕开确认卡，不要把一批拆成多次调用来躲开行数上限。";
    }

    /** /batch 不带参数：用法 + 已有的流程（接了流程目录的话） */
    private String batchUsage() {
        StringBuilder sb = new StringBuilder("用法: /batch <流程id> <输入表>（按行跑同一个可复用流程：输入表 CSV / XLSX，第一行列名、每一行一组参数；"
                + "一行做完再做下一行，结果写回工作区 browser-batch/ 下的一张表——原来的列 + 状态 / 原因 / 失败截图 / 每个输出一列）\n"
                + "  /batch <流程id> <输入表>（也可以写 start <流程id> <输入表> [sheet=工作表]）   开跑：开跑前在对话里确认一次；一次只跑一个批次\n"
                + "  /batch resume <批次id> <流程id> <输入表>   续跑：只跑没跑过的行（失败 / 超时 / 中断的行不自动重做）\n"
                + "  /batch status <批次id>                看进度（哪几行没做完、为什么）\n"
                + "  /batch stop <批次id>                  要它停（右侧「运行」面板里也能停）\n"
                + "流程里的危险点击默认不放行（所在的行按失败记）；没存过流程先让 browser 子 Agent 走通一遍再 flow_save。");
        com.minion.core.tools.browser.BrowserFlowStore store = flowStore.get();
        if (store == null) {
            sb.append("\n（这个界面没有接流程目录：流程清单看不到）");
        } else {
            List<com.minion.core.tools.browser.BrowserFlow> flows = store.list();
            sb.append(flows.isEmpty() ? "\n还没有流程（/flow 看怎么存）" : "\n已有的流程：");
            for (com.minion.core.tools.browser.BrowserFlow flow : flows) {
                sb.append("\n  ").append(flow.id).append("  ").append(flow.name);
                if (!flow.inputs.isEmpty()) sb.append("  参数: ").append(flowInputText(flow));
            }
        }
        return sb.toString();
    }

    private static final String SITES_NOT_WIRED = "站点档案没有接线：这个界面没有挂上档案目录（浏览器插件未装配时会出现）";

    /**
     * /sites [list | show <id> | remove <id> | edit <id>]（内网浏览器方案 BR15）：看站点档案——browser 子 Agent 在内网站点上「怎么走」的说明，
     * 存在 {@code <程序目录>/.minion/browser/sites/<id>.json}，全局共用。结果只回给用户，不发给模型。
     * 不带参数 = list。编辑直接改文件（edit 给出文件位置），保存后立即生效；新建走 browser 子 Agent 的 BrowserAction site_save（要用户在确认卡上同意）。
     */
    /** 2.4.44 M6：/preset office [preview|apply|reset]；preview 只读，apply/reset 只在显式子命令时动文件 */
    private String presetText(String[] parts) {
        if (parts.length < 2 || parts.length > 3 || !"office".equalsIgnoreCase(parts[1])) return OfficePreset.usage();
        String sub = parts.length < 3 ? "preview" : parts[2].toLowerCase(Locale.ROOT);
        java.nio.file.Path dir = presetJarDir.get();
        if (dir == null) dir = com.minion.core.config.Config.jarDir();
        if ("preview".equals(sub)) return OfficePreset.preview(dir);
        if ("apply".equals(sub)) return OfficePreset.apply(dir);
        if ("reset".equals(sub)) return OfficePreset.reset(dir);
        return OfficePreset.usage();
    }

    private String sitesText(String args) {
        String[] parts = args == null ? new String[0] : args.trim().split("\\s+");
        String sub = parts.length == 0 || parts[0].isEmpty() ? "list" : parts[0].toLowerCase(Locale.ROOT);
        if ("list".equals(sub) || "列表".equals(sub)) return sitesList();
        boolean show = "show".equals(sub) || "看".equals(sub), remove = "remove".equals(sub) || "删除".equals(sub), edit = "edit".equals(sub) || "编辑".equals(sub);
        if (!show && !remove && !edit)
            return "用法: /sites [list | show <id> | remove <id> | edit <id>]（list 列出站点档案；show <id> 看一份完整的；remove <id> 删一份；"
                    + "edit <id> 给出档案文件的位置，直接改文件，保存后立即生效。新建让 browser 子 Agent 调 BrowserAction site_save）";
        if (parts.length < 2 || parts[1].isEmpty()) return "用法: /sites " + sub + " <id>（先 /sites list 看有哪些）";
        com.minion.core.tools.browser.BrowserSiteStore store = siteStore.get();
        if (store == null) return SITES_NOT_WIRED;
        String id = parts[1];
        if (edit) {
            java.nio.file.Path file = store.fileOf(id);
            if (file == null || !java.nio.file.Files.isRegularFile(file)) return "没有这个站点档案：" + id + "（/sites list 看有哪些）";
            return "档案文件：" + file + "\n直接改这个文件，保存后立即生效（不用重启）。格式不对、或者 id 和文件名对不上的文件会被跳过，/sites list 里会说原因。";
        }
        com.minion.core.tools.browser.BrowserSite site = store.get(id);
        if (site == null) return "没有这个站点档案：" + id + "（/sites list 看有哪些）";
        if (show) return store.jsonOf(site) + "\n文件: " + store.fileOf(site.id);
        try {
            return store.remove(id) ? "已删除站点档案：" + id + "（" + store.fileOf(id) + "）" : "没有这个站点档案：" + id + "（/sites list 看有哪些）";
        } catch (java.io.IOException failed) {
            return "删除站点档案失败：" + id + "（" + failed.getMessage() + "）";
        }
    }

    private String sitesList() {
        com.minion.core.tools.browser.BrowserSiteStore store = siteStore.get();
        if (store == null) return SITES_NOT_WIRED;
        List<com.minion.core.tools.browser.BrowserSite> sites = store.list();
        StringBuilder sb = new StringBuilder(sites.isEmpty() ? "还没有站点档案" : "站点档案 " + sites.size() + " 个");
        sb.append("（目录 ").append(store.dir() == null ? "（没有）" : store.dir()).append("）");
        if (sites.isEmpty()) sb.append("：在站点页面上让 browser 子 Agent 调 BrowserAction site_save 新建");
        for (com.minion.core.tools.browser.BrowserSite site : sites) {
            sb.append("\n  ").append(site.id).append("  ").append(site.name).append("  ").append(String.join(" ", site.origins));
            if (!site.denyClickText.isEmpty()) sb.append("  不要点: ").append(String.join("、", site.denyClickText));
        }
        List<String> problems = store.problems();
        if (!problems.isEmpty()) {
            sb.append("\n读不出来的档案（已跳过）:");
            for (String problem : problems) sb.append("\n  ").append(problem);
        }
        // 2.4.44 M8：只在原列表后追加只读健康摘要段，不改原行；开关取浏览器插件实时 BrowserConfig
        com.minion.core.tools.plugin.BrowserConfig cfg = null;
        try { cfg = browserConfig.get(); } catch (Throwable ignored) { }
        return sb.toString() + "\n" + SitesHealthSummary.render(sites, cfg, store);
    }

    private static final String FLOW_NOT_WIRED = "流程没有接线：这个界面没有挂上流程目录（浏览器插件未装配时会出现）";

    /**
     * /flow [list | show &lt;id&gt; | remove &lt;id&gt; | edit &lt;id&gt;]（内网浏览器方案 BR16）：看可复用流程——在一个站点上反复要做的同一串步骤，
     * 存在 {@code <程序目录>/.minion/browser/flows/<id>.json}，全局共用。结果只回给用户，不发给模型。
     * 不带参数 = list。编辑直接改文件（edit 给出文件位置），保存后立即生效；新建 / 跑走 browser 子 Agent 的 BrowserAction flow_save / flow_run
     * （存要用户在确认卡上同意）。这里不跑流程：跑要落在会话自己的页签上，得由模型在那一边调工具。
     */
    private String flowText(String args) {
        String[] parts = args == null ? new String[0] : args.trim().split("\\s+");
        String sub = parts.length == 0 || parts[0].isEmpty() ? "list" : parts[0].toLowerCase(Locale.ROOT);
        if ("list".equals(sub) || "列表".equals(sub)) return flowList();
        boolean show = "show".equals(sub) || "看".equals(sub), remove = "remove".equals(sub) || "删除".equals(sub), edit = "edit".equals(sub) || "编辑".equals(sub);
        if (!show && !remove && !edit)
            return "用法: /flow [list | show <id> | remove <id> | edit <id>]（list 列出流程；show <id> 看一份完整的；remove <id> 删一份；"
                    + "edit <id> 给出流程文件的位置，直接改文件，保存后立即生效。新建让 browser 子 Agent 调 BrowserAction flow_save，跑用 flow_run）";
        if (parts.length < 2 || parts[1].isEmpty()) return "用法: /flow " + sub + " <id>（先 /flow list 看有哪些）";
        com.minion.core.tools.browser.BrowserFlowStore store = flowStore.get();
        if (store == null) return FLOW_NOT_WIRED;
        String id = parts[1];
        if (edit) {
            java.nio.file.Path file = store.fileOf(id);
            if (file == null || !java.nio.file.Files.isRegularFile(file)) return "没有这个流程：" + id + "（/flow list 看有哪些）";
            return "流程文件：" + file + "\n直接改这个文件，保存后立即生效（不用重启）。格式不对的文件会被跳过，/flow list 里会说原因；"
                    + "改完先让 browser 子 Agent 跑一遍看还走不走得通。";
        }
        com.minion.core.tools.browser.BrowserFlow flow = store.get(id);
        if (flow == null) return "没有这个流程：" + id + "（/flow list 看有哪些）";
        if (show) return store.toJson(flow) + "\n文件: " + store.fileOf(flow.id);
        try {
            return store.remove(id) ? "已删除流程：" + id + "（" + store.fileOf(id) + "）" : "没有这个流程：" + id + "（/flow list 看有哪些）";
        } catch (java.io.IOException failed) {
            return "删除流程失败：" + id + "（" + failed.getMessage() + "）";
        }
    }

    private String flowList() {
        com.minion.core.tools.browser.BrowserFlowStore store = flowStore.get();
        if (store == null) return FLOW_NOT_WIRED;
        List<com.minion.core.tools.browser.BrowserFlow> flows = store.list();
        StringBuilder sb = new StringBuilder(flows.isEmpty() ? "还没有流程" : "流程 " + flows.size() + " 个");
        sb.append("（目录 ").append(store.dir() == null ? "（没有）" : store.dir()).append("）");
        if (flows.isEmpty()) sb.append("：在一个站点上走通一遍之后，让 browser 子 Agent 调 BrowserAction flow_save 存下来");
        for (com.minion.core.tools.browser.BrowserFlow flow : flows) {
            sb.append("\n  ").append(flow.id).append("  ").append(flow.name);
            if (!flow.site.isEmpty()) sb.append("  [站点 ").append(flow.site).append(']');
            sb.append("  ").append(flow.steps.size()).append(" 步");
            if (!flow.inputs.isEmpty()) sb.append("  参数: ").append(flowInputText(flow));
        }
        List<String> problems = store.problems();
        if (!problems.isEmpty()) {
            sb.append("\n读不出来的流程（已跳过）:");
            for (String problem : problems) sb.append("\n  ").append(problem);
        }
        return sb.toString();
    }

    /** 流程的参数：「month（必填）、note」 */
    private static String flowInputText(com.minion.core.tools.browser.BrowserFlow flow) {
        StringBuilder sb = new StringBuilder();
        for (com.minion.core.tools.browser.BrowserFlow.Input in : flow.inputs) {
            if (sb.length() > 0) sb.append("、");
            sb.append(in.name).append(in.required ? "（必填）" : "");
        }
        return sb.toString();
    }

    /** 技能清单来自会话快照（每会话一份，切换会话/空间自然跟着变） */
    private static List<Skill> skillsOf(SessionHandle h) {
        return h == null || h.loop == null ? new ArrayList<Skill>() : h.loop.allSkills();
    }

    private String skillsText(SessionHandle h) {
        List<Skill> skills = skillsOf(h);
        if (skills.isEmpty()) {
            return "未发现可用技能。请检查 设置 → 基础设置 → 技能目录（skills.dir），"
                    + "或工作空间 → 项目级技能路径";
        }
        StringBuilder sb = new StringBuilder("可用技能（").append(skills.size()).append(" 个）：");
        for (Skill s : skills) sb.append('\n').append("- ").append(s.hint());
        return sb.toString();
    }

    /** /skill <名> [参数]：与模型调用同一条链路（AgentLoop.loadSkillByUser → SkillTool），
     *  正文展开、fork、常驻限额都不再被绕过。fork 子代理 / 内联 shell 会阻塞（模型调用、确认弹窗），
     *  而且可能跑很久：单独起线程，不占会话工作线程池（/compact、/pin 等命令还要用它），结果回到系统行。 */
    private String dispatchSkill(SessionHandle h, String[] parts) {
        if (parts.length < 2) return "用法: /skill <技能名> [参数]（/skills 查看列表）";
        String typed = parts[1], args = joinTail(parts, 2);
        Skill skill = null;
        for (Skill s : skillsOf(h)) if (s.name.equalsIgnoreCase(typed)) { skill = s; break; }
        if (skill == null || h.loop == null) return "未找到技能: " + typed + "（/skills 查看列表）";
        final String name = skill.name;   // 提示里用技能的规范名，不用用户敲的大小写
        if (h.loop.skillInvocationMayBlock(name)) {
            Thread runner = new Thread(new Runnable() {
                @Override public void run() {
                    h.controller.onSystem(skillLoadMessage(h.loop.loadSkillByUser(name, args), name, args));
                }
            }, "minion-skill-" + name);
            runner.setDaemon(true);
            runner.start();
            return "正在加载技能: " + name + "（要跑 fork 子代理或内联 shell，完成后在系统提示里给结果）";
        }
        return skillLoadMessage(h.loop.loadSkillByUser(name, args), name, args);
    }

    private static String skillLoadMessage(com.minion.core.tools.ToolResult result, String name, String args) {
        if (result == null) return "技能 " + name + " 加载失败：没有返回结果";
        if (result.output == null) return "技能 " + name + " 加载失败：没有返回结果";
        // 未找到、已常驻、超限、fork 结果：原样转述；只有真正加载成功才换成给用户的说法
        if (!result.ok || !result.output.startsWith("已加载技能")) return result.output;
        if (args.isEmpty()) return "已加载技能: " + name + "（正文将注入，下一轮请求生效）";
        return "已加载技能: " + name + "（含参数: " + args + "，下一轮请求生效）";
    }

    /** 尾随文字拼接为技能参数（split 已折叠连续空白，此处以单空格还原） */
    private static String joinTail(String[] parts, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < parts.length; i++) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private String tokensText(SessionHandle h) {
        com.minion.core.llm.UsageTracker t = h.loop.usage();
        return String.format(Locale.ROOT, "会话统计: in %d  out %d  thinking %d  合计 %d",
                t.sessionInput(), t.sessionOutput(), t.sessionThinking(), t.sessionTotal());
    }

    /** /compact 含阻塞 LLM 调用：提交会话工作线程执行，绝不在 FX 线程跑；运行中时排队等回合结束 */
    private String dispatchCompact(SessionHandle h) {
        h.pool.submit(new Runnable() {
            @Override public void run() { h.loop.compactNow(); }
        });
        return "已请求压缩上下文（会话空闲后执行）";
    }

    private String dispatchDiagnostics(final SessionHandle h, String[] parts) {
        final JsonObject args = new JsonObject();
        args.addProperty("action", parts.length > 1 && "export".equalsIgnoreCase(parts[1]) ? "export" : "run");
        h.pool.submit(new Runnable() {
            @Override public void run() { h.controller.onSystem(executeTool(h, "Diagnostics", args)); }
        });
        return "已开始环境诊断，完成后将在消息区显示结果";
    }

    private String dispatchLocalTool(SessionHandle h, String name, JsonObject args) {
        return executeTool(h, name, args);
    }

    private static String executeTool(SessionHandle h, String name, JsonObject args) {
        Tool tool = h.loop.registry().get(name);
        if (tool == null) return name + " 功能尚未注册";
        try {
            ToolResult result = tool instanceof MemoryTool&&"global_verify".equalsIgnoreCase(args.get("action").getAsString())
                    ?((MemoryTool)tool).executeUserCommand(args):tool.execute(args);
            return (result.ok ? "" : "失败: ") + result.output;
        } catch (Exception e) { return name + " 执行异常: " + e.getMessage(); }
    }

    /** /mcp [list]：MCP 服务器清单与状态（数据来自装配方接进来的 McpManager）；其它子命令给出用法 */
    private String mcpStatusText(String[] parts) {
        if (parts.length > 1 && !"list".equalsIgnoreCase(parts[1]))
            return "用法: /mcp [list]（列出 MCP 服务器与连接状态；增删改在设置窗口的「MCP」页）";
        String text = mcpStatus.get();
        return text == null ? "MCP 状态未接线（本会话没有装配 MCP 管理器）" : text;
    }

    private String dispatchQueue(SessionHandle h, String[] parts) {
        if (parts.length == 1 || "list".equalsIgnoreCase(parts[1])) {
            List<SessionHandle.QueuedMessage> list = h.queuedSnapshot();
            if (list.isEmpty()) return "任务队列为空";
            StringBuilder sb = new StringBuilder("任务队列（").append(list.size()).append("）：");
            for (int i = 0; i < list.size(); i++) sb.append('\n').append(i + 1).append(". ").append(preview(list.get(i).text));
            return sb.toString();
        }
        if ("add".equalsIgnoreCase(parts[1])) {
            // §2.3 三档：/queue add now|next|later <任务>（缺省 later）
            String priority = "later";
            int textFrom = 2;
            if (parts.length >= 4 && java.util.Arrays.asList("now", "next", "later").contains(parts[2].toLowerCase(Locale.ROOT))) {
                priority = parts[2].toLowerCase(Locale.ROOT);
                textFrom = 3;
            }
            String text = joinTail(parts, textFrom);
            if (text.isEmpty()) return "用法: /queue add [now|next|later] <任务内容>";
            int position;
            if (queuePriority != null) {   // 接线了优先发送（now 含中断在途）
                position = -1;
                queuePriority.apply(h, text, priority);
            } else {
                position = h.enqueue(text, null, false, priority);
                if (h.loop != null) h.loop.persistQueue();
            }
            return position < 0 ? "已按 " + priority + " 优先级提交" : "已加入任务队列，当前位置 " + position;
        }
        if ("remove".equalsIgnoreCase(parts[1])) {
            if (parts.length < 3) return "用法: /queue remove <序号>";
            try { boolean removed=h.removeQueued(Integer.parseInt(parts[2])); h.loop.persistQueue(); return removed ? "已移除队列任务" : "队列序号不存在"; }
            catch (NumberFormatException e) { return "队列序号必须是数字"; }
        }
        if ("clear".equalsIgnoreCase(parts[1])) { int count=h.clearQueued(); h.loop.persistQueue(); return "已清空队列任务 " + count + " 条"; }
        return "用法: /queue [list|add <任务>|remove <序号>|clear]";
    }

    private static JsonObject logsArgs(String[] parts) {
        JsonObject o = new JsonObject(); o.addProperty("action", "tail");
        if (parts.length > 1) {
            if ("export".equalsIgnoreCase(parts[1]) || "metrics-export".equalsIgnoreCase(parts[1])) {
                o.addProperty("action", parts[1].toLowerCase(java.util.Locale.ROOT));
                if (parts.length > 2) o.addProperty("path", parts[2]);
            }
            else if ("metrics".equalsIgnoreCase(parts[1]) || "status".equalsIgnoreCase(parts[1])
                    || "clear".equalsIgnoreCase(parts[1])) o.addProperty("action", parts[1].toLowerCase(java.util.Locale.ROOT));
            else o.addProperty("lines", parts[1]);
        }
        return o;
    }
    private static JsonObject updateArgs(String[] parts) {
        JsonObject o = new JsonObject(); o.addProperty("action", parts.length > 1 ? "verify" : "status");
        if (parts.length > 1) o.addProperty("packageDir", parts[1]);
        return o;
    }
    private static JsonObject checkpointArgs(String[] parts) {
        JsonObject o = new JsonObject(); o.addProperty("action", parts.length > 1 ? parts[1] : "list");
        if (parts.length > 2) o.addProperty("id", parts[2]);
        return o;
    }
    static JsonObject memoryArgs(String[] parts){
        JsonObject out=new JsonObject();
        String action=parts.length>1?parts[1].toLowerCase(Locale.ROOT):"status";
        if("global".equals(action))action="global_list";
        else if("rebuild".equals(action))action="rebuild_index";
        out.addProperty("action",action);
        if(parts.length>2){
            if("search".equals(action)||"global_search".equals(action))out.addProperty("query",joinTail(parts,2));
            else out.addProperty("id",parts[2]);
        }
        return out;
    }
    private static JsonObject simpleAction(String[] parts,String fallback){JsonObject o=new JsonObject();o.addProperty("action",parts.length>1?parts[1]:fallback);return o;}
    private static JsonObject permissionArgs(String[] parts){JsonObject o=new JsonObject();if(parts.length>1){o.addProperty("action","set");o.addProperty("mode",parts[1]);}else o.addProperty("action","status");return o;}
    private static String preview(String text) { return text.length() > 100 ? text.substring(0, 100) + "..." : text; }
}
