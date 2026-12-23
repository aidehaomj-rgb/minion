package com.minion.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P1-D 九项原未接线配置的统一真实生效状态目录（/config、设置窗「配置状态」页、doctor 共用）。
 * 集成合并后按代码真实消费情况固定：5 项 WIRED + tools.maxConcurrency 有条件 WIRED（受 tools.orderedConcurrency.enabled 门控）
 * + bash.autoBackground / bash.sessionEnv.enabled 未接线延期（DEFERRED_UNWIRED）+ glob.ccSemantics 弃用忽略。
 */
public final class FeatureWiringStatusCatalog {

    /** 配置状态页的说明：整页只读，输入框只是展示（已接线的项也不能在那里改）；要改去 config.properties 或 /config，改之前先看该项的生效前提。 */
    public static final String READ_ONLY_NOTE = "本页只读总览，修改请用配置文件并看生效前提说明";

    public enum Status {
        WIRED("已接线生效"),
        PARTIAL("部分接线生效"),
        DEFERRED_UNWIRED("未接线延期（当前版本不生效）"),
        DEPRECATED_IGNORED("已弃用忽略（当前版本不生效）");

        private final String label;
        Status(String label) { this.label = label; }
        public String label() { return label; }
    }

    public static final class Row {
        public final String key, value, statusCode, statusLabel, condition, migration, summary;
        public final Status status;
        public final boolean uiEditable;

        Row(String key, String value, Status status, String condition, String migration, boolean uiEditable) {
            this.key = key;
            this.value = value;
            this.status = status;
            this.statusCode = status.name();
            this.statusLabel = status.label();
            this.condition = condition;
            this.migration = migration;
            this.uiEditable = uiEditable;
            this.summary = key + " = " + value + " | " + statusLabel + " | " + READ_ONLY_NOTE + " | " + condition;
        }
    }

    public static final List<String> NINE_KEYS = Collections.unmodifiableList(java.util.Arrays.asList(
            "hooks.enabled", "hooks.timeoutBehavior", "tools.maxConcurrency", "bash.autoBackground",
            "bash.sessionEnv.enabled", "mcp.trustedConcurrencyServers", "skills.shellInjection",
            "session.cleanupPeriodDays", "glob.ccSemantics"));

    private static final Map<String, String[]> META = buildMeta();

    private FeatureWiringStatusCatalog() { }

    private static Map<String, String[]> buildMeta() {
        Map<String, String[]> m = new LinkedHashMap<String, String[]>();
        m.put("hooks.enabled", new String[]{
                "只控制用户自定义 .minion/cc-hooks.json 项目 hook：显式 false 暂停项目 hook；未设置时保持 2.4.32 已批准项目 hook 行为。插件 hook 与安全审批策略 hook 不受它关闭，仍需信任与快照批准；全部 hook 紧急总闸仍是 hooks.disableAll=true。",
                "回滚：删除 config.properties 中的 hooks.enabled 行即恢复 2.4.32 项目 hook 行为；紧急全停请用 hooks.disableAll=true（不是 hooks.enabled=false）。"});
        m.put("hooks.timeoutBehavior", new String[]{
                "已接入 HookSystem 超时分支：ask（默认，保持 fail-ask，headless 由调用方转 deny）| deny（超时杀进程树后直接阻断）。仅作用于超时；畸形输出与执行失败仍 fail-ask，显式 exit 2 仍阻断。",
                "回滚：改回 ask 或删除该键即恢复 2.4.32 固定 ask 行为。"});
        m.put("tools.maxConcurrency", new String[]{
                maxConcurrencyCondition(null),
                "迁移：保留 tools.maxConcurrency 旧值即可（默认 legacy 沿用原线程池/波次宽度）；回滚：设回 legacy 或保持 tools.orderedConcurrency.enabled=false。"});
        m.put("bash.autoBackground", new String[]{
                "当前版本未接线，不生效（本次开发未接入 ProcessTool/后台调度）：命令超时不会自动转后台，需显式传 Bash 的 run_in_background=true（由 TaskOutput/TaskStop 管理）。",
                "迁移：保留旧键值即可，导入兼容不丢值不报错；后台执行用 Bash run_in_background=true + TaskOutput。"});
        m.put("bash.sessionEnv.enabled", new String[]{
                "当前版本未接线，不生效（本次开发未接入 ProcessTool/后台调度）：export 环境变量不跨 Bash 调用保留。",
                "迁移：保留旧键值即可，导入兼容不丢值不报错；跨命令环境可用 bash.snapshot.enabled=true 或单条命令内 export A=1 && ...。"});
        m.put("mcp.trustedConcurrencyServers", new String[]{
                "已接线为 MCP parallelSafe 的候选 server 白名单（逗号分隔）：非空时 server 必须在名单内；无论名单是否包含，仍须 mcp-readonly-trust.json 登记授予 parallelSafe=true 且连接身份、工具版本（登记时）、schema 指纹全部匹配。未登记或指纹漂移一律不授予并发；readOnly 不受此白名单影响。",
                "回滚：清空 mcp.trustedConcurrencyServers 只取消白名单收窄（仍受信任目录约束）；要全部恢复串行请移除信任文件中 parallelSafe=true 的登记。"});
        m.put("skills.shellInjection", new String[]{
                "已接入 SkillTool 内联 shell 展开前置闸门，出厂安全默认 false（禁内联 shell）。显式 true 后仍只允许非插件来源技能，并逐条过 Shell 分析器、PermissionEngine/ConfirmGate 与 §10.9 持续信任。",
                "回滚：设 false 即关闭内联 shell。风险提示：开启会允许技能正文执行 shell 命令，虽有审批与信任链仍扩大命令执行面，内网非必要不开。"});
        m.put("session.cleanupPeriodDays", new String[]{
                "已接线：0（默认）不清理；N>0 时在工作空间会话目录初始化时按最后活动时间（快照与 .events 事件日志较新者）清理早于 N 天、且不在当前活跃保护名单里的会话文件并同步会话索引；不跟随符号链接，不动 .session-index 与未知文件。",
                "回滚：改回 0 停止后续清理（已删除的过期会话文件不恢复，开启前建议备份 session 目录）。"});
        m.put("glob.ccSemantics", new String[]{
                "明确弃用忽略（当前版本不生效）：Claude Code glob 兼容语义未立项做半截实现，GlobTool 固定走现有匹配与路径守卫语义。设置页禁止当作可生效开关编辑。",
                "迁移：从 config.properties / 离线预设删除该键或保持 false 即可，无需改其它键；回滚：2.4.32 同样忽略此键，导入不会丢值。"});
        return Collections.unmodifiableMap(m);
    }

    public static boolean isNine(String key) { return NINE_KEYS.contains(key); }

    public static Status statusOf(String key) {
        if (key == null) return Status.DEFERRED_UNWIRED;
        if ("tools.maxConcurrency".equals(key)) return Status.WIRED;
        if ("bash.autoBackground".equals(key) || "bash.sessionEnv.enabled".equals(key))
            return Status.DEFERRED_UNWIRED;
        if ("glob.ccSemantics".equals(key)) return Status.DEPRECATED_IGNORED;
        if (NINE_KEYS.contains(key)) return Status.WIRED;
        return FeatureFlags.UNWIRED.contains(key) ? Status.DEFERRED_UNWIRED : Status.WIRED;
    }

    /** 状态页的输入框只是展示：已接线的项正常显示，未接线延期 / 弃用忽略项置灰（uiEditable=false）。 */
    public static boolean uiEditable(String key) { return statusOf(key) == Status.WIRED; }

    public static String statusLabel(String key) { return statusOf(key).label(); }

    public static String currentValue(String key, Config config) {
        String def = defaultOf(key);
        if (config == null) return def;
        return config.get(key, def);
    }

    private static String defaultOf(String key) {
        for (FeatureFlags.Flag f : FeatureFlags.catalog()) if (f.key.equals(key)) return f.legacyDefault;
        return "";
    }

    public static Row row(String key, Config config) {
        Status st = statusOf(key);
        String[] meta = META.get(key);
        String cond = meta != null ? meta[0] : "";
        if ("tools.maxConcurrency".equals(key))
            cond = maxConcurrencyCondition(config == null ? null : config.toolsOrderedConcurrencyEnabled());
        String mig = meta != null ? meta[1] : "";
        return new Row(key, currentValue(key, config), st, cond, mig, st == Status.WIRED);
    }

    public static List<Row> rows(Config config) {
        List<Row> out = new ArrayList<Row>();
        for (String k : NINE_KEYS) out.add(row(k, config));
        return out;
    }

    public static String describe(String key, Config config) {
        Row r = row(key, config);
        return "真实生效状态=" + r.statusCode + "（" + r.statusLabel + "）；当前值=" + r.value
                + "；生效条件/范围：" + r.condition + " 迁移与回滚：" + r.migration;
    }

    /** FeatureFlags.render 行尾后缀与说明：已接线键附状态说明，未接线/弃用键给出明确原因（由 render 拼接）。
     *  不知道当前配置时，tools.maxConcurrency 按规则写；知道配置时见 {@link #renderSuffix(String, boolean, Config)}。 */
    public static String renderSuffix(String key, boolean featureFlagsWired) {
        return renderSuffix(key, featureFlagsWired, null);
    }

    /** 同上；config 不为 null 时，tools.maxConcurrency 的后缀写当前门控是开还是关。门控没开时把「不生效」放在最前，
     *  不让人只看「已接线生效」就当它当前生效。 */
    public static String renderSuffix(String key, boolean featureFlagsWired, Config config) {
        if (!isNine(key)) return featureFlagsWired ? "" : "  [未接线：设了不生效]";
        Status st = statusOf(key);
        if (st == Status.WIRED) {
            if ("tools.maxConcurrency".equals(key) && (config == null || !config.toolsOrderedConcurrencyEnabled()))
                return "  [门控未开启时不生效（开启 tools.orderedConcurrency.enabled 后按上限并行）；已接线生效]";
            return "  [已接线生效：" + shortScope(key) + "]";
        }
        return "  [" + st.name() + "：" + st.label() + "]";
    }

    private static final String MAX_CONCURRENCY_HOW =
            "由 ReadWriteToolScheduler 按该上限并行（经 FeatureFlags 读取，支持 legacy 回落或正整数并夹在 1..ceiling）";

    /** tools.maxConcurrency 的生效条件：先说当前门控开着还是关着，再说怎么开、怎么用；不知道配置时按规则写。 */
    private static String maxConcurrencyCondition(Boolean gateOpen) {
        if (gateOpen == null)
            return "门控未开启时不生效：开启 tools.orderedConcurrency.enabled=true 后" + MAX_CONCURRENCY_HOW
                    + "；默认 tools.orderedConcurrency.enabled=false 走旧 ToolBatchScheduler 调度路径。";
        if (gateOpen)
            return "当前门控已开启（tools.orderedConcurrency.enabled=true）：" + MAX_CONCURRENCY_HOW
                    + "；关闭后走旧 ToolBatchScheduler 调度路径，该值不生效。";
        return "当前门控未开启（tools.orderedConcurrency.enabled=false）：该值不生效，走旧 ToolBatchScheduler 调度路径；"
                + "开启 tools.orderedConcurrency.enabled=true 后" + MAX_CONCURRENCY_HOW + "。";
    }

    private static String shortScope(String key) {
        if ("hooks.enabled".equals(key)) return "仅用户项目 Hook，插件/安全策略 Hook 不受它关闭";
        if ("mcp.trustedConcurrencyServers".equals(key)) return "白名单候选范围，仍须信任目录 parallelSafe 证明";
        if ("skills.shellInjection".equals(key)) return "安全默认 false 关闭，开启仍需审批与信任";
        if ("session.cleanupPeriodDays".equals(key)) return "默认 0 不清理，>0 才按天数清理过期会话";
        if ("tools.maxConcurrency".equals(key)) return "门控已开启，按该上限并行";
        return statusLabel(key);
    }

    /** 供 UI 面板（含非布尔值项）使用的纯 Java 展示模型。 */
    public static Map<String, Row> byKey(Config config) {
        Map<String, Row> m = new LinkedHashMap<String, Row>();
        for (Row r : rows(config)) m.put(r.key, r);
        return m;
    }

    /** /doctor 一行汇总九项真实状态（逐项键名、当前值、状态码，方便复制进合并单）。 */
    public static String doctorLine(Config config) {
        StringBuilder sb = new StringBuilder("九项原未接线配置当前状态（详情见 /config 或设置→配置状态）：");
        for (int i = 0; i < NINE_KEYS.size(); i++) {
            Row r = row(NINE_KEYS.get(i), config);
            if (i > 0) sb.append("；");
            sb.append(r.key).append("=").append(r.value).append(" [").append(r.statusCode).append(']');
        }
        return sb.toString();
    }
}
