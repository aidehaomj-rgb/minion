package com.minion.core.agent;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * before_complete 与 Stop Hook 共用的每回合续接预算（WP21 §10.4「Hook 过严」）。
 *
 * <p>以前两层各数各的：before_complete 最多续 2 次（第 3 次阻断才退出），Stop Hook 最多 4 次（还和门禁的「继续」
 * 共用一个计数）。一个每轮都阻断的 Hook，一个回合最多能逼出 6 次续跑；两层都配上同一个检查时交替阻断，谁的上限都碰不到。
 * 现在两层共用一个计数：同一份真实证据上，Hook 逼出来的续跑合计最多 {@link #MAX_CONTINUATIONS} 次，
 * 每一层自己的上限照旧（只紧不松）。</p>
 *
 * <p>只有真实新证据（证据版本前进，口径见 {@link StopGate.Progress#revision()}）才重新评估；同一个理由重复出现
 * 不刷新预算。原因指纹只用来回答「这个理由是不是又来了」，进轨迹和出口记录。</p>
 */
final class HookContinuationBudget {
    /** 同一份证据上两层合计的续跑上限 */
    static final int MAX_CONTINUATIONS = 3;
    /** before_complete 自己的上限（原有口径：第 3 次阻断退出） */
    static final int COMPLETION_HOOK_LIMIT = 2;

    static final String BEFORE_COMPLETE = "before_complete", STOP = "stop";

    private final Set<String> fingerprints = new HashSet<String>();
    private long evidence = -1;
    private int continued, completionHookContinued;

    /**
     * 某一层 Hook 又阻断了一次：还能不能带着这条原因续跑。
     *
     * @param layer          {@link #BEFORE_COMPLETE} 或 {@link #STOP}
     * @param reason         Hook 给的原因（可以为空）
     * @param evidenceVersion 当前真实证据版本；和上一次阻断时不同 = 中间出现了真实新证据，重新评估
     */
    boolean allow(String layer, String reason, long evidenceVersion) {
        fingerprints.add(layer + ":" + fingerprint(reason));
        if (evidenceVersion != evidence) {
            evidence = evidenceVersion;
            continued = 0;
            completionHookContinued = 0;
        }
        continued++;
        if (BEFORE_COMPLETE.equals(layer)) completionHookContinued++;
        return continued <= MAX_CONTINUATIONS && completionHookContinued <= COMPLETION_HOOK_LIMIT;
    }

    /** 这一份证据上，Hook 已经逼出来的续跑次数（出口记录的 hookContinuationCount） */
    int continuations() { return continued; }

    /** 这个理由在这一层是不是已经出现过（相同原因重复阻断） */
    boolean repeated(String layer, String reason) { return fingerprints.contains(layer + ":" + fingerprint(reason)); }

    /** 出现过几个不同的「层 + 理由」 */
    int distinctReasons() { return fingerprints.size(); }

    /** 原因指纹：去掉首尾空白、连续空白合一、不区分大小写；太长的只取前 200 个字符 */
    static String fingerprint(String reason) {
        if (reason == null) return "";
        String text = reason.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return text.length() <= 200 ? text : text.substring(0, 200);
    }
}
