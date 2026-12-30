package com.minion.core.llm;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 任务级模型路由的判定规则（纯逻辑，不碰客户端、不碰会话）：一个候选模型在本根任务里现在能不能自动切过去。
 * 结论只看传进来的几项事实，每次调用独立；调用方（{@code AgentLoop}）负责按根任务记住已切换的次数和已试过的模型。
 *
 * <p>白名单是逗号分隔的模型名，<b>精确匹配</b>（忽略大小写、去掉首尾空白，不做前缀或通配匹配）；
 * 链上的显示名和它解析出的模型名，任意一个在白名单里就算在白名单内。
 */
public final class ModelRoutingPolicy {
    /** {@code model.taskRouting.maxSwitches} 的出厂值与允许范围 */
    public static final int DEFAULT_MAX_SWITCHES = 3;
    public static final int MIN_MAX_SWITCHES = 1;
    public static final int MAX_MAX_SWITCHES = 20;

    public enum Risk { NORMAL, HIGH_STAKES }

    /** 一次判定的结论：能不能切、切到哪一项、原因（短英文标识） */
    public static final class Decision {
        public final boolean allowed;
        /** 链上通过判定的那一项（显示名）；没通过时为 null */
        public final String candidate;
        public final String reason;

        private Decision(boolean allowed, String candidate, String reason) {
            this.allowed = allowed;
            this.candidate = candidate;
            this.reason = reason;
        }

        static Decision allow(String candidate) { return new Decision(true, candidate, "allowed"); }
        static Decision deny(String reason) { return new Decision(false, null, reason); }

        @Override public String toString() {
            return "Decision{" + (allowed ? "allow" : "deny") + ", candidate=" + candidate + ", reason=" + reason + '}';
        }
    }

    private ModelRoutingPolicy() { }

    /** 切换次数上限：配置读不出来按出厂值，超出范围收到 1..20 */
    public static int clampMaxSwitches(int configured) {
        if (configured < MIN_MAX_SWITCHES) return MIN_MAX_SWITCHES;
        return Math.min(configured, MAX_MAX_SWITCHES);
    }

    /** 配置里的上限：空白或不是整数按出厂值 */
    public static int parseMaxSwitches(String configured) {
        if (configured == null || configured.trim().isEmpty()) return DEFAULT_MAX_SWITCHES;
        try { return clampMaxSwitches(Integer.parseInt(configured.trim())); }
        catch (NumberFormatException notANumber) { return DEFAULT_MAX_SWITCHES; }
    }

    /** 白名单原文拆成小写集合；null / 空白得到空集合 */
    public static Set<String> parseWhitelist(String csv) {
        Set<String> out = new LinkedHashSet<String>();
        if (csv == null) return out;
        for (String item : csv.split(",")) {
            String name = item.trim();
            if (!name.isEmpty()) out.add(name.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /**
     * 判定降级链上的一项能不能自动切过去。任意一项不满足就拒绝，原因按下面的顺序取第一个命中的：
     * 空候选、高风险、达上限、当前模型、已试过、白名单为空、不在白名单内。
     *
     * @param entry         链上的显示名（可为 null）
     * @param resolvedModel 显示名解析出的模型名；没有解析器时与 entry 相同（可为 null）
     * @param currentModel  当前正在用的模型名
     * @param tried         本根任务里已经试过的模型 / 链项
     */
    public static Decision evaluate(String entry, String resolvedModel, String currentModel, String whitelistCsv,
                                    int switchesSoFar, int maxSwitches, Risk risk, Set<String> tried) {
        if (isBlank(entry) && isBlank(resolvedModel)) return Decision.deny("empty_candidate");
        if (risk == Risk.HIGH_STAKES) return Decision.deny("high_stakes");
        if (switchesSoFar >= clampMaxSwitches(maxSwitches)) return Decision.deny("max_switches");
        if (!isBlank(currentModel) && (same(entry, currentModel) || same(resolvedModel, currentModel)))
            return Decision.deny("current_model");
        if (contains(tried, entry) || contains(tried, resolvedModel)) return Decision.deny("already_tried");
        Set<String> whitelist = parseWhitelist(whitelistCsv);
        if (whitelist.isEmpty()) return Decision.deny("empty_whitelist");
        if (!whitelist.contains(norm(entry)) && !whitelist.contains(norm(resolvedModel)))
            return Decision.deny("not_in_whitelist");
        return Decision.allow(entry != null ? entry : resolvedModel);
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }

    private static String norm(String s) { return s == null ? "" : s.trim().toLowerCase(Locale.ROOT); }

    private static boolean same(String a, String b) {
        if (isBlank(a) || isBlank(b)) return false;
        return norm(a).equals(norm(b));
    }

    private static boolean contains(Set<String> set, String value) {
        if (set == null || isBlank(value)) return false;
        if (set.contains(value)) return true;
        for (String item : set) if (item != null && norm(item).equals(norm(value))) return true;
        return false;
    }
}
