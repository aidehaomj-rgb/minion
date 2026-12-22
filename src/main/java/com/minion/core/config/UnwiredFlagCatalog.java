package com.minion.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 未接线开关（FeatureFlags.UNWIRED）的「未接线不生效」说明与已生效替代方案元数据。
 * 说明只陈述代码事实，不承诺任何写入效果；由 FeatureFlags.render（/config、Config 工具）
 * 与 PluginCenter.doctorText（/doctor）共同调用。
 */
public final class UnwiredFlagCatalog {

    private static final String LABEL = "未接线不生效";

    private static final Map<String, String> REPLACEMENTS = buildReplacements();

    private UnwiredFlagCatalog() { }

    private static Map<String, String> buildReplacements() {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("hooks.enabled", "真正关停请设 hooks.disableAll=true（HookSystem.disabledBySwitch() 唯一总闸）。"
                + "Hook 是否执行只看总闸与是否有已批准的项目 Hook 或插件 Hook（HookSystem.enabled()），设 hooks.enabled=false 关不掉 Hook，设 true 也不能代替快照批准。");
        m.put("hooks.timeoutBehavior", "Hook 超时后代码固定按 ask 处理（headless 由调用方转 deny），设 ask/deny 均不改行为。"
                + "超时毫秒数请改 .minion/cc-hooks.json 中各 hook 的 timeout 字段（允许 100–600000ms；SessionEnd 未显式配 timeout 时默认 1500ms）。");
        m.put("tools.maxConcurrency", "当前无替代配置键：实际工具并发由固定线程池 AgentLoop.threads（默认 4）与 ToolSchedulingPolicy/ToolBatchScheduler "
                + "按工具并发元数据及模型并行能力证据门控决定（模型并行上限还受 min(4, threads) 约束）；写 tools.maxConcurrency 不改变线程池或波次宽度。");
        m.put("bash.autoBackground", "当前无替代开关：命令超时不会自动转后台。需后台执行请显式传 Bash 工具的 run_in_background=true "
                + "（交 ProcessTool 后台账本管理，用 TaskOutput 读输出、TaskStop 停止）。");
        m.put("bash.sessionEnv.enabled", "当前无同名开关替代：export 的环境变量不跨 Bash 调用保留（纯 cd 命令会更新会话 cwd）。"
                + "如需跨命令复用 shell 函数/别名/环境可设 bash.snapshot.enabled=true（会话创建时捕获 ShellSnapshot），或在单条命令里写 export VAR=x && 命令。");
        m.put("mcp.trustedConcurrencyServers", "当前无替代开关：MCP 工具并发执行恒关闭（McpProxyTool.isConcurrencySafe() 恒 false），"
                + "任何服务器名单都不会让 MCP 工具进入并行波次；需要并发请由宿主/工作流侧显式串行分批调度。");
        m.put("skills.shellInjection", "技能内联 shell（!`cmd` 展开）只看技能来源而非本键：Skill.shellInjectionAllowed() 对插件来源（SOURCE_PLUGIN）禁止，"
                + "其余来源展开后仍须过 Shell 分析器、PermissionEngine 与 §10.9 信任复核。想禁插件技能注入无需配置（默认即禁），其余技能按来源与信任管理。");
        m.put("session.cleanupPeriodDays", "当前无替代配置键：会话记录不按本键清理天数变化。代码里实际自动清理的是工具大输出外置文件，"
                + "固定保留 3 天（ToolOutputStore.DEFAULT_RETENTION_MS = 3 天，新建 AgentLoop 时 cleanupAsync 异步清理）。");
        m.put("glob.ccSemantics", "当前无替代开关：Glob 工具固定使用现有 GlobTool 的文件匹配与路径守卫实现，"
                + "本键不改变匹配规则；如需特定过滤请调整 Glob 的 pattern/path 参数。");
        m.put("recovery.autoRetry.maxAttempts", "生产当前只做动作账本观测、Esc 中断宿主事实提示与人工核对入口提示，"
                + "不自动查票、不自动重发非幂等动作（RecoverySupport.beforeToolExecution 固定 allowAutoRetry=false）。"
                + "本上限当前无生产消费效果，仅在隔离测试夹具（30/30 为隔离引擎夹具指标）或显式传参构造 RecoveryDecisionSupport 时生效；"
                + "当前替代为按宿主事实块的人工核对步骤先只读核对票据/实际状态后再决定是否重发。");
        m.put("recovery.ticketQuery.timeoutMs", "生产当前不自动查询业务票据：自动票据查询与恢复引擎未接进生产自动链路，"
                + "超时参数当前无生产消费效果，仅在隔离测试夹具或显式传参构造 HttpTicketQuerier(url, timeoutMs) 时生效。"
                + "当前替代为账本观测 + Esc 宿主事实提示 + 人工核对入口（按提示只读核对票据与业务流水）。");
        return Collections.unmodifiableMap(m);
    }

    public static boolean isUnwired(String key) { return key != null && FeatureFlags.UNWIRED.contains(key); }

    /** 状态标签：未接线键恒返回「未接线不生效」，已接线键返回空串。 */
    public static String statusLabel(String key) { return isUnwired(key) ? LABEL : ""; }

    public static String replacement(String key) { return REPLACEMENTS.get(key); }

    /** 面向管理员的一段完整说明：包含「未接线不生效」与非空替代说明。非 UNWIRED 键返回空串。 */
    public static String describeForAdmin(String key, Config config) {
        if (!isUnwired(key)) return "";
        String alt = REPLACEMENTS.get(key);
        if ("hooks.enabled".equals(key)) {
            String current = config != null ? config.get(key, "false") : "false";
            return LABEL + "；真正关停请设 hooks.disableAll=true。当前配置的 hooks.enabled=" + current
                    + " 不会被读取（写 false 也不能关闭 Hook，写 true 也不能跳过批准）。已生效替代机制：" + alt;
        }
        String current = config != null ? config.get(key, null) : null;
        String valueNote = current == null ? "" : "（当前写入值 " + current + " 不被代码读取）";
        return LABEL + valueNote + "。替代说明：" + alt;
    }

    /** 全部 UNWIRED 键 → 说明（顺序固定）。 */
    public static Map<String, String> describeAll(Config config) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) {
            if (isUnwired(f.key)) out.put(f.key, describeForAdmin(f.key, config));
        }
        for (String key : FeatureFlags.UNWIRED) {
            if (!out.containsKey(key)) out.put(key, describeForAdmin(key, config));
        }
        return out;
    }

    /** 逐行清单：key = 当前显示值 | 说明。 */
    public static List<String> rows(Config config) {
        List<String> lines = new ArrayList<String>();
        for (Map.Entry<String, String> e : describeAll(config).entrySet()) {
            String value = config != null ? config.get(e.getKey(), null) : null;
            lines.add(e.getKey() + "=" + (value == null ? "(未设置)" : value) + " | " + e.getValue());
        }
        return lines;
    }

    /** /doctor 一行汇总（供 PluginCenter.doctorText 调用）。 */
    public static String doctorSummary(Config config) {
        StringBuilder sb = new StringBuilder("以下 ").append(describeAll(config).size())
                .append(" 项均为「未接线不生效」配置（写入不会生效）：");
        boolean first = true;
        for (Map.Entry<String, String> e : describeAll(config).entrySet()) {
            if (!first) sb.append("；");
            first = false;
            sb.append(e.getKey()).append("（").append(summaryOf(e.getKey())).append("）");
        }
        return sb.toString();
    }

    private static String summaryOf(String key) {
        if ("hooks.enabled".equals(key)) return "真正关停请设 hooks.disableAll=true";
        if ("hooks.timeoutBehavior".equals(key)) return "超时固定按 ask，超时毫秒改 cc-hooks.json 的 timeout";
        if ("tools.maxConcurrency".equals(key)) return "并发由 AgentLoop.threads=4 线程池与 ToolSchedulingPolicy 决定";
        if ("bash.autoBackground".equals(key)) return "无自动转后台；用 Bash run_in_background=true";
        if ("bash.sessionEnv.enabled".equals(key)) return "export 不跨命令保留；用 bash.snapshot.enabled 或单条命令内串联";
        if ("mcp.trustedConcurrencyServers".equals(key)) return "MCP 工具恒串行（isConcurrencySafe=false）";
        if ("skills.shellInjection".equals(key)) return "由技能来源 Skill.shellInjectionAllowed() 决定（插件来源禁）";
        if ("session.cleanupPeriodDays".equals(key)) return "不控制会话清理；工具外置输出固定保留 3 天";
        if ("glob.ccSemantics".equals(key)) return "Glob 固定走现有 GlobTool 语义";
        if ("recovery.autoRetry.maxAttempts".equals(key)) return "生产不自动重发（allowAutoRetry=false），仅测试/显式传参引擎生效";
        if ("recovery.ticketQuery.timeoutMs".equals(key)) return "生产不自动查票，超时参数仅测试/显式传参查询器生效";
        return LABEL;
    }
}
