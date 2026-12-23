package com.minion.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本分支仍未接线键（FeatureFlags.UNWIRED）的说明与已生效替代/迁移元数据。
 * 其中 3 项是跨并行分支 EXTERNAL_WIRED_PENDING_MERGE（运行逻辑由 P1-A/P1-C 提供），1 项 glob.ccSemantics 为明确弃用忽略，
 * 2 项 recovery.* 是 P0-A 预留。P1-D 已接线的 5 个键不再出现在这里，由 FeatureWiringStatusCatalog 给出真实生效状态。
 */
public final class UnwiredFlagCatalog {

    private static final String LABEL = "未接线不生效";

    private static final Map<String, String> REPLACEMENTS = buildReplacements();

    private UnwiredFlagCatalog() { }

    private static Map<String, String> buildReplacements() {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("tools.maxConcurrency", FeatureWiringStatusCatalog.statusLabel("tools.maxConcurrency")
                + "；P1-C 并发执行器分支提供运行逻辑。合并前实际并发由固定线程池 AgentLoop.threads（默认 4）与 ToolSchedulingPolicy/ToolBatchScheduler 决定；"
                + "集成负责人在合并后只需把 FeatureWiringStatusCatalog.MERGED_TOOLS_MAX_CONCURRENCY 改为 true（并同步 UNWIRED 目录）即可标为 WIRED。");
        m.put("bash.autoBackground", FeatureWiringStatusCatalog.statusLabel("bash.autoBackground")
                + "；P1-A ProcessTool 分支提供运行逻辑。合并前命令超时不会自动转后台，需显式传 Bash 的 run_in_background=true（TaskOutput/TaskStop 管理）；"
                + "合并后翻转 FeatureWiringStatusCatalog.MERGED_BASH_AUTO_BACKGROUND。");
        m.put("bash.sessionEnv.enabled", FeatureWiringStatusCatalog.statusLabel("bash.sessionEnv.enabled")
                + "；P1-A ProcessTool 分支提供运行逻辑。合并前 export 不跨 Bash 调用保留，可用 bash.snapshot.enabled=true 或单条命令内串联 export VAR=x && 命令；"
                + "合并后翻转 FeatureWiringStatusCatalog.MERGED_BASH_SESSION_ENV。");
        m.put("glob.ccSemantics", "明确弃用忽略（当前版本不生效）。Glob 固定使用现有 GlobTool 匹配与路径守卫实现，本键不改变规则；"
                + "建议从配置删除或保持 false，保留旧键导入不报错不丢值。");
        m.put("recovery.autoRetry.maxAttempts", "生产当前只做动作账本观测、Esc 中断宿主事实提示与人工核对入口提示，"
                + "不自动查票、不自动重发非幂等动作（RecoverySupport.beforeToolExecution 固定 allowAutoRetry=false）。"
                + "本上限当前无生产消费效果，仅在隔离测试夹具或显式传参构造 RecoveryDecisionSupport 时生效；"
                + "当前替代为按宿主事实块的人工核对步骤先只读核对票据/实际状态后再决定是否重发。");
        m.put("recovery.ticketQuery.timeoutMs", "生产当前不自动查询业务票据：自动票据查询与恢复引擎未接进生产自动链路，"
                + "超时参数当前无生产消费效果，仅在隔离测试夹具或显式传参构造 HttpTicketQuerier(url, timeoutMs) 时生效。"
                + "当前替代为账本观测 + Esc 宿主事实提示 + 人工核对入口（按提示只读核对票据与业务流水）。");
        return Collections.unmodifiableMap(m);
    }

    public static boolean isUnwired(String key) { return key != null && FeatureFlags.UNWIRED.contains(key); }

    /** 状态标签：UNWIRED 键恒返回「未接线不生效」，其它键返回空串（九项统一展示状态见 FeatureWiringStatusCatalog）。 */
    public static String statusLabel(String key) { return isUnwired(key) ? LABEL : ""; }

    public static String replacement(String key) { return REPLACEMENTS.get(key); }

    /** 面向管理员的一段完整说明；非 UNWIRED 键返回空串。 */
    public static String describeForAdmin(String key, Config config) {
        if (!isUnwired(key)) return "";
        String alt = REPLACEMENTS.get(key);
        String current = config != null ? config.get(key, null) : null;
        String valueNote = current == null ? "" : "（当前写入值 " + current + " 本分支运行期尚未消费）";
        return LABEL + valueNote + "。状态与迁移说明：" + alt;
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

    public static List<String> rows(Config config) {
        List<String> lines = new ArrayList<String>();
        for (Map.Entry<String, String> e : describeAll(config).entrySet()) {
            String value = config != null ? config.get(e.getKey(), null) : null;
            lines.add(e.getKey() + "=" + (value == null ? "(未设置)" : value) + " | " + e.getValue());
        }
        return lines;
    }

    /** /doctor 汇总：6 个 UNWIRED 键，其中 3 个外部待合并、1 个弃用、2 个恢复预留。 */
    public static String doctorSummary(Config config) {
        StringBuilder sb = new StringBuilder("未接线不生效配置共 ").append(describeAll(config).size())
                .append(" 项（3 项由并行开发包提供运行逻辑合并后生效、glob.ccSemantics 已弃用、2 项 P0-A 预留；当前版本写入均不改变运行逻辑）：");
        boolean first = true;
        for (Map.Entry<String, String> e : describeAll(config).entrySet()) {
            if (!first) sb.append("；");
            first = false;
            sb.append(e.getKey()).append("（").append(summaryOf(e.getKey())).append("）");
        }
        sb.append("；全部 Hook 紧急总闸仍为 hooks.disableAll=true（hooks.enabled=false 关不掉插件/安全策略 Hook）");
        return sb.toString();
    }

    private static String summaryOf(String key) {
        if ("tools.maxConcurrency".equals(key)) return "EXTERNAL_WIRED_PENDING_MERGE：P1-C 并行开发包提供运行逻辑，合并后自动生效；当前版本不生效";
        if ("bash.autoBackground".equals(key)) return "EXTERNAL_WIRED_PENDING_MERGE：P1-A 并行开发包提供运行逻辑，合并后自动生效；当前版本不生效";
        if ("bash.sessionEnv.enabled".equals(key)) return "EXTERNAL_WIRED_PENDING_MERGE：P1-A 并行开发包提供运行逻辑，合并后自动生效；当前版本不生效";
        if ("glob.ccSemantics".equals(key)) return "DEPRECATED_IGNORED：已弃用忽略，当前版本不生效";
        if ("recovery.autoRetry.maxAttempts".equals(key)) return "生产不自动重发（allowAutoRetry=false），仅测试/显式传参引擎生效";
        if ("recovery.ticketQuery.timeoutMs".equals(key)) return "生产不自动查票，超时参数仅测试/显式传参查询器生效";
        return LABEL;
    }
}
