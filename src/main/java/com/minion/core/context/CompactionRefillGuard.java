package com.minion.core.context;

/**
 * 组合 A P0-3：自动压缩「刚压完又被撑满」的保护（纯逻辑，不碰会话、界面、模型与磁盘）。
 *
 * <p>记下每一次<b>被采纳</b>的自动压缩发生在第几轮（turnCounter）与压缩后的 token 数（afterTokens）。
 * 上一次成功压缩之后 {@link #RAPID_WINDOW_TURNS} 轮以内又发生一次被采纳的自动压缩，算一次「快速回填」；
 * 连续 {@link #TRIP_AFTER} 次快速回填就把本会话的自动压缩挂起（{@link #suspended()}）。
 * 间隔超过窗口期的压缩、或窗口期过去仍没有再压缩（正常推进），都会把连续计数清零。
 * 压缩失败（含 429/529 限流）既不算快速回填、也不重置计数，由调用方直接不喂进来。</p>
 *
 * <p>挂起只表示「不再做自动压缩」：手动 /compact 照常可用，成功后调用方调 {@link #reset()} 显式重置；
 * 新会话 = 新实例。开关关掉（{@code compaction.refillGuard.enabled=false}）时调用方根本不喂数据，行为与接线前一致。</p>
 *
 * <p>本类不做任何等待、不读时间、不抛异常；一轮 = 一次自动压缩决策（每个模型轮次一次）。</p>
 */
public final class CompactionRefillGuard {

    /** 上一次成功压缩之后这么多轮以内再压一次，算「快速回填」 */
    public static final int RAPID_WINDOW_TURNS = 3;
    /** 连续这么多次快速回填就挂起本会话的自动压缩 */
    public static final int TRIP_AFTER = 3;

    /** 挂起时给用户的一句中文建议（只提示，不挡模型请求） */
    public static final String ADVICE =
            "自动压缩已连续 3 次在压缩后 3 轮内又被撑满，本会话已暂停自动压缩；"
                    + "请手动 /compact、缩小工具结果（让工具少返回大段内容），或开新会话。"
                    + "正常对话不受影响，手动 /compact 成功后自动压缩会恢复";

    private long lastAcceptedTurn = -1L;
    private int lastAcceptedAfterTokens;
    private int rapidRefills;
    private boolean suspended;

    /**
     * 一轮里没有发生被采纳的自动压缩（没到阈值 / 尝试失败 / 票失效重进）：按「正常推进」处理。
     * 离上一次成功压缩已经超过窗口期，连续计数清零。失败与限流本身不计数、也不清零——这里只看轮次有没有走远。
     */
    public void onRoundWithoutCompaction(long turn) {
        if (lastAcceptedTurn >= 0 && turn - lastAcceptedTurn > RAPID_WINDOW_TURNS) rapidRefills = 0;
    }

    /**
     * 一次被采纳的自动压缩。
     *
     * @param turn        这次压缩发生在第几轮
     * @param afterTokens 压缩后的 token 数（只记录，用于诊断）
     * @return true = 这次采纳让连续快速回填达到上限，本会话的自动压缩从此挂起（只返回一次 true）
     */
    public boolean onAutoCompactionAccepted(long turn, int afterTokens) {
        if (suspended) return false; // 已挂起：不再记录、也不再报第二次；只有 reset() 能解除
        boolean rapid = lastAcceptedTurn >= 0 && turn - lastAcceptedTurn <= RAPID_WINDOW_TURNS;
        rapidRefills = rapid ? rapidRefills + 1 : 0;
        lastAcceptedTurn = turn;
        lastAcceptedAfterTokens = afterTokens;
        if (rapidRefills >= TRIP_AFTER) {
            suspended = true;
            return true;
        }
        return false;
    }

    /** 本会话的自动压缩是否已挂起 */
    public boolean suspended() { return suspended; }

    /** 当前连续快速回填次数 */
    public int rapidRefills() { return rapidRefills; }

    /** 上一次被采纳的自动压缩所在的轮次；还没有成功压缩过返回 -1 */
    public long lastAcceptedTurn() { return lastAcceptedTurn; }

    /** 上一次被采纳的自动压缩之后的 token 数 */
    public int lastAcceptedAfterTokens() { return lastAcceptedAfterTokens; }

    /** 显式重置（新会话由调用方新建实例；手动 /compact 成功后调用）：解除挂起并清空计数 */
    public void reset() {
        lastAcceptedTurn = -1L;
        lastAcceptedAfterTokens = 0;
        rapidRefills = 0;
        suspended = false;
    }
}
