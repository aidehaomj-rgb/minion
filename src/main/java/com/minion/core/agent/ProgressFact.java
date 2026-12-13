package com.minion.core.agent;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 一次「继续」的事实依据（WP21 §10.6）。回合里的每一次续跑都要答得上：哪一个新事实使这次请求可能产生不同结果？
 * 没有任何新事实就不该再请求；允许的原因只有几个明确的类别。
 *
 * <p>原因类别（按「最具体的新事实」优先）：</p>
 * <ul>
 *   <li>{@link #USER_CONTEXT}：用户给了新的补充 / 引导（任务修订前进）。</li>
 *   <li>{@link #NEW_EVIDENCE}：出现了真实新证据（业务工具成功且内容 / 文件版本有变化，见 {@link StopGate.Progress#revision()}）。</li>
 *   <li>{@link #REVIEWER_RECOVERY}：核验器临时故障的有界恢复（不是对交付的判断）。</li>
 *   <li>{@link #HOOK_CONTEXT}：Hook 给出了本回合没出现过的新理由。</li>
 *   <li>{@link #CHILD_PROGRESS}：等到了后台子 Agent 的返回。</li>
 *   <li>{@link #CANDIDATE_CHANGED}：以上都没有，但这次的回复和上一次被挡下的不一样（交付候选本身改变）。</li>
 *   <li>{@link #NONE}：什么新事实都没有——同一份回复、同一份证据又被要求继续。这种续接是白跑，要在出口记录里看得见。</li>
 * </ul>
 *
 * <p>只做登记和分类，不改任何裁决：要不要续跑仍由门禁、无进展预算和 Hook 预算决定。</p>
 */
final class ProgressFact {
    static final String USER_CONTEXT = "user_context", NEW_EVIDENCE = "new_evidence", REVIEWER_RECOVERY = "reviewer_recovery",
            HOOK_CONTEXT = "hook_context", CHILD_PROGRESS = "child_progress", CANDIDATE_CHANGED = "candidate_changed", NONE = "none";
    /** 摘要里的固定顺序（人读的时候稳定的排法） */
    private static final String[] ORDER = {USER_CONTEXT, NEW_EVIDENCE, REVIEWER_RECOVERY, HOOK_CONTEXT, CHILD_PROGRESS,
            CANDIDATE_CHANGED, NONE};

    private ProgressFact() { }

    /** 一个回合的进展账：每次续接记一笔，收尾时归进出口记录 */
    static final class Ledger {
        private boolean started;
        private long evidence, taskRevision;
        private String candidate = "";
        private final Set<String> hookReasons = new HashSet<String>();
        private final Map<String, Integer> counts = new LinkedHashMap<String, Integer>();

        /**
         * 记一次续接，返回原因类别。
         *
         * @param candidateText       这次被挡下的回复（用来判断「交付候选本身有没有变」）
         * @param evidenceRevision    此刻的真实证据版本
         * @param currentTaskRevision 此刻的任务修订（用户补充 / 引导会让它前进）
         * @param trigger             续接的直接起因：{@link #REVIEWER_RECOVERY} / {@link #CHILD_PROGRESS}；门禁判定、Hook、预算等为空
         * @param hookReason          Hook 阻断时给的理由；不是 Hook 引起的为空
         */
        synchronized String record(String candidateText, long evidenceRevision, long currentTaskRevision,
                String trigger, String hookReason) {
            boolean userContext = started && currentTaskRevision > taskRevision;
            boolean newEvidence = evidenceRevision > evidence;   // 回合开始时证据版本是 0：这一轮里第一次出现新证据也算
            // 空回复（有的续接点拿不到回复原文）不参与比较：既不算「变了」，也不拿它覆盖上一次的基线
            String digest = candidateText == null || candidateText.trim().isEmpty() ? null : StopGate.digest(candidateText.trim());
            boolean candidateChanged = digest != null && started && !digest.equals(candidate);
            boolean newHookReason = false;
            if (hookReason != null) newHookReason = hookReasons.add(HookContinuationBudget.fingerprint(hookReason));
            started = true;
            evidence = evidenceRevision;
            taskRevision = currentTaskRevision;
            if (digest != null) candidate = digest;
            String reason;
            if (userContext) reason = USER_CONTEXT;
            else if (newEvidence) reason = NEW_EVIDENCE;
            else if (REVIEWER_RECOVERY.equals(trigger)) reason = REVIEWER_RECOVERY;
            else if (newHookReason) reason = HOOK_CONTEXT;
            else if (CHILD_PROGRESS.equals(trigger)) reason = CHILD_PROGRESS;
            else if (candidateChanged) reason = CANDIDATE_CHANGED;
            else reason = NONE;
            Integer prior = counts.get(reason);
            counts.put(reason, prior == null ? 1 : prior + 1);
            return reason;
        }

        /** 本回合一共续接了几次 */
        synchronized int continuations() {
            int total = 0;
            for (int count : counts.values()) total += count;
            return total;
        }

        /** 没有任何新事实的续接次数 */
        synchronized int withoutAnyNewFact() { return counts.containsKey(NONE) ? counts.get(NONE) : 0; }

        /** 各类原因的次数，一句话：「用户补充 1、无新事实 2」；没续接过为空串 */
        synchronized String summary() {
            StringBuilder sb = new StringBuilder();
            for (String reason : ORDER) {
                Integer count = counts.get(reason);
                if (count == null) continue;
                if (sb.length() > 0) sb.append("、");
                sb.append(label(reason)).append(' ').append(count);
            }
            return sb.toString();
        }

        /** 进展版本：证据版本 / 任务修订 / 续接次数（出口记录、轨迹用）；这一回合一次都没续接过时为空 */
        synchronized String version() {
            return continuations() == 0 ? null : "e" + evidence + "/r" + taskRevision + "/c" + continuations();
        }
    }

    static String label(String reason) {
        if (USER_CONTEXT.equals(reason)) return "用户新补充";
        if (NEW_EVIDENCE.equals(reason)) return "新证据";
        if (REVIEWER_RECOVERY.equals(reason)) return "核验器故障恢复";
        if (HOOK_CONTEXT.equals(reason)) return "Hook 新理由";
        if (CHILD_PROGRESS.equals(reason)) return "子 Agent 返回";
        if (CANDIDATE_CHANGED.equals(reason)) return "回复有变化";
        if (NONE.equals(reason)) return "无新事实";
        return reason == null ? "" : reason;
    }
}
