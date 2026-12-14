package com.minion.core.config;

import com.google.gson.JsonObject;

/**
 * 上下文策略的实际生效情况（能力补齐 WP7）。
 *
 * <p>“前缀稳定”（{@code context.preservePrefixCache}，出厂开）与“工具结果预算”（{@code toolResults.budget.enabled}，
 * 出厂关）目的相反：前者要求发出去的历史逐字节不变、只追加，后者要把已经发过的旧工具输出原地折叠。
 * 前缀稳定投影因此不做预算（ContextManager 的 preserveProjection），两个都开着时预算是<b>假开启</b>——
 * 配置里写着 true，实际不生效。这里只负责把这件事算清楚、说明白：/config、命令行 doctor、界面 /doctor、
 * 无界面 init 事件用的是同一份结论。<b>不替用户改任何一个键</b>（不为了开预算去关前缀稳定），选哪种由用户自己定。
 *
 * <p>三种组合（开发说明 WP7 的 A / B 两个 profile，外加一个“只关前缀稳定、没开预算”）：
 * <ul>
 *   <li>{@link #PREFIX_STABLE}：{@code context.preservePrefixCache=true}。成功的工具输出按内容截短（与它排在第几条无关），
 *       失败的整段保留；工具结果预算不生效；上下文只靠正式压缩收敛。</li>
 *   <li>{@link #BOUNDED}：{@code context.preservePrefixCache=false} 且 {@code toolResults.budget.enabled=true}。
 *       还在保护窗（最近 12 条消息）里的一条消息，内容投影与 A 相同（内容被截短的另附一行来源引用）；滑出保护窗之后，
 *       超过预算的工具结果在请求副本里折叠（成功的只留开头 500 字符，失败的只留结尾 1500 字符）；跨轮的旧消息另按
 *       旧投影的位置规则处理（降限额、去重等）。会话原文不动，关掉开关就停止折叠。</li>
 *   <li>{@link #LEGACY_PROJECTION}：{@code context.preservePrefixCache=false}、预算没开。旧投影，但不按预算折叠。</li>
 * </ul>
 * microcompact（{@code microcompact.enabled}）与上面三种正交，单独算一个变量（开发说明里的 C）：它按闲置时间
 * 把<b>会话</b>里较早的可再生工具结果换成占位符（占位符随下一次完整保存写进快照，在那之前重启读回的是原文），
 * 关掉开关不会恢复已经写进快照的占位符。
 */
public final class ContextStrategy {

    /** A：前缀稳定（出厂默认） */
    public static final String PREFIX_STABLE = "A 前缀稳定";
    /** B：有界历史（{@code context.preservePrefixCache=false} + {@code toolResults.budget.enabled=true}） */
    public static final String BOUNDED = "B 有界历史";
    /** 只关了前缀稳定、没开预算：旧投影，不折叠 */
    public static final String LEGACY_PROJECTION = "旧投影（不按预算折叠）";

    /** 与 ContextManager.setToolResultBudget 同一个下限 */
    static final int MIN_BUDGET_CHARS = 500;

    private ContextStrategy() { }

    /** 一次判定。字段都是最终生效的值：{@link #budgetEffective} 以外的“开着”都不算数 */
    public static final class Effective {
        public final boolean preservePrefixCache;
        /** 配置里 toolResults.budget.enabled 的值（开着不等于生效） */
        public final boolean budgetRequested;
        /** 预算真正生效：开了预算，并且没有开着前缀稳定 */
        public final boolean budgetEffective;
        /** 假开启：配置里开了预算，但被 context.preservePrefixCache=true 压住 */
        public final boolean budgetMasked;
        /** 超过多少字符的旧工具结果折叠（与 ContextManager 一样不低于 500） */
        public final int budgetChars;
        public final boolean microcompact;
        public final int microcompactIdleMinutes;

        Effective(boolean preservePrefixCache, boolean budgetRequested, int budgetChars, boolean microcompact,
                  int microcompactIdleMinutes) {
            this.preservePrefixCache = preservePrefixCache;
            this.budgetRequested = budgetRequested;
            this.budgetEffective = budgetRequested && !preservePrefixCache;
            this.budgetMasked = budgetRequested && preservePrefixCache;
            this.budgetChars = Math.max(MIN_BUDGET_CHARS, budgetChars);
            this.microcompact = microcompact;
            this.microcompactIdleMinutes = microcompactIdleMinutes;
        }

        /** A / B / 旧投影 */
        public String name() {
            if (preservePrefixCache) return PREFIX_STABLE;
            return budgetRequested ? BOUNDED : LEGACY_PROJECTION;
        }

        /** 一行说明：实际生效的是什么（不含告警） */
        public String describe() {
            StringBuilder sb = new StringBuilder(name())
                    .append("（context.preservePrefixCache=").append(preservePrefixCache);
            if (!budgetRequested) sb.append("，toolResults.budget.enabled=false（不折叠旧工具结果）");
            else if (budgetMasked) sb.append("，toolResults.budget.enabled=true 但不生效（被 context.preservePrefixCache 压住）");
            else sb.append("，toolResults.budget.enabled=true：保护窗外超过 ").append(budgetChars)
                    .append(" 字符的旧工具结果在请求副本里折叠，会话原文不动");
            return sb.append("，microcompact.enabled=").append(microcompact).append("）").toString();
        }

        /** 假开启的告警（怎么处理写在里面）；没有假开启返回 null */
        public String warning() {
            if (!budgetMasked) return null;
            return "[警告] 假开启：toolResults.budget.enabled=true，但 context.preservePrefixCache=true 时工具结果预算不生效"
                    + "（前缀稳定要求已发历史逐字节不变，预算要原地折叠旧工具输出，两者目的相反，只能二选一）。"
                    + "要用预算请显式设 context.preservePrefixCache=false（策略 B）；Minion 不会替你切换。";
        }

        /** microcompact 开着时的提示（它会改会话内容）；关着返回 null */
        public String microcompactNote() {
            if (!microcompact) return null;
            return "[提示] microcompact.enabled=true：会话闲置满 " + microcompactIdleMinutes
                    + " 分钟后，把会话里较早的可再生工具结果（Read / Bash / Grep / Glob / Edit / Write / NotebookEdit / WebFetch /"
                    + " TaskOutput，最近 5 条除外）的正文换成占位符。改的是会话内容（不像预算只改请求副本），关掉开关不会恢复已清理的正文；"
                    + "拿真实会话做实验前先备份会话目录。";
        }

        /** 界面 /doctor 的一项、命令行 doctor 的一行：说明 + 告警 + 提示 */
        public String doctorLine() {
            StringBuilder sb = new StringBuilder(describe());
            String w = warning();
            if (w != null) sb.append("  ").append(w);
            String n = microcompactNote();
            if (n != null) sb.append("  ").append(n);
            return sb.toString();
        }

        /** 无界面 init 事件里的 context_strategy：只有策略名、几个开关和数字，没有路径 */
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("name", name());
            o.addProperty("preserve_prefix_cache", preservePrefixCache);
            o.addProperty("budget_enabled", budgetRequested);
            o.addProperty("budget_effective", budgetEffective);
            o.addProperty("budget_chars", budgetChars);
            o.addProperty("microcompact", microcompact);
            o.addProperty("microcompact_idle_minutes", microcompactIdleMinutes);
            return o;
        }
    }

    public static Effective of(boolean preservePrefixCache, boolean budgetRequested, int budgetChars,
                               boolean microcompact, int microcompactIdleMinutes) {
        return new Effective(preservePrefixCache, budgetRequested, budgetChars, microcompact, microcompactIdleMinutes);
    }

    /** 按配置判定（取值口径与会话实际读的相同：企业锁定 → 运行期覆盖 → 分层 → config.properties → 默认） */
    public static Effective of(Config config) {
        return of(config.preservePrefixCache(), config.toolResultsBudgetEnabled(), config.toolResultsBudgetChars(),
                config.microcompactEnabled(), config.microcompactIdleMinutes());
    }
}
