package com.minion.core.agent;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 子 Agent 无进展提醒（WP13）：多久没有新进展就提醒一次，间隔指数退避、有上限。
 *
 * <p>纯逻辑，不带线程：时间由调用方给（生产是 {@link AgentLoop#checkNoProgress()} 的 30 秒节拍，测试用手动时钟）。
 * 进展时刻沿用子 Agent 自己的心跳 {@code TaskState.Child.lastProgressAt}（每次执行一开始就写一次），等待原因由调用方按子 Agent 的实际状态给出。
 *
 * <p>不提醒的情况（{@link #evaluate} 返回 null）：没在执行（排队等槽位 / 已返回 / 已取消 / 已复核 / 已作废）、属于旧任务或旧修订、
 * 正在等权限或等用户（等待不是卡住）、还没到点。提醒之后只要重新有了活动（新进展、再次执行、等待结束）就从头计时，之前排到的提醒作废。
 * 无进展不是失败：这里只产生提醒，不改变任何子 Agent 的状态。
 */
final class NoProgressReminder {
    /** 一次评估用到的子 Agent 现状（调用方按任务状态快照构造）。 */
    static final class Observation {
        final String childId;
        /** 区分同一个子 Agent 的再一次执行（续跑 / 重试 / 新 attempt）：换了执行就从头计时 */
        final String execution;
        /** 正在执行（排队等槽位、等依赖的不算） */
        final boolean running;
        /** 属于当前任务、当前修订 */
        final boolean current;
        /** permission / user / external；null = 没在等 */
        final String waitingReason;
        /** 最近一次有效进展的时刻（毫秒）；0 = 还没有过进展心跳，从第一次看到它执行起算 */
        final long lastProgressAt;

        Observation(String childId, String execution, boolean running, boolean current, String waitingReason, long lastProgressAt) {
            this.childId = childId; this.execution = execution; this.running = running; this.current = current;
            this.waitingReason = waitingReason; this.lastProgressAt = lastProgressAt;
        }
    }

    /** 到点的一条提醒。 */
    static final class Reminder {
        final String childId;
        /** 这是该子 Agent 这一次执行的第几次提醒（从 1 起） */
        final int ordinal;
        /** 距最近一次有效进展多久 */
        final long idleMillis;
        /** 下一次提醒的间隔（这期间没有新进展才提醒） */
        final long nextDelayMillis;

        Reminder(String childId, int ordinal, long idleMillis, long nextDelayMillis) {
            this.childId = childId; this.ordinal = ordinal; this.idleMillis = idleMillis; this.nextDelayMillis = nextDelayMillis;
        }
    }

    private static final class State {
        String execution;
        /** 上一次评估时在不在执行：从不在执行变成在执行 = 新的一次执行，从头计时 */
        boolean running;
        /** 上一次评估时在不在等待：等待结束也算一次活动，从头计时 */
        boolean waiting;
        long progressAt, anchorAt, dueAt;
        int sent;
    }

    private final long firstMillis, maxMillis;
    private final Map<String, State> states = new HashMap<String, State>();

    /** @param firstMillis 多久没进展第一次提醒；@param maxMillis 间隔的上限（比 firstMillis 小时按 firstMillis 算） */
    NoProgressReminder(long firstMillis, long maxMillis) {
        if (firstMillis <= 0) throw new IllegalArgumentException("首次提醒阈值必须大于 0");
        this.firstMillis = firstMillis;
        this.maxMillis = Math.max(firstMillis, maxMillis);
    }

    long firstMillis() { return firstMillis; }
    long maxMillis() { return maxMillis; }

    /** 第 sent 次提醒之后再等多久：15 → 30 → 60 → 120 → 240 → 240 … 分钟（从 firstMillis 起每次翻倍，到 maxMillis 封顶） */
    long intervalMillis(int sent) {
        long interval = firstMillis;
        for (int doublings = 1; doublings < sent && interval < maxMillis; doublings++) interval *= 2;
        return Math.min(interval, maxMillis);
    }

    /** 评估一个子 Agent：到了提醒的时刻就返回这一条；其余返回 null。 */
    synchronized Reminder evaluate(Observation child, long nowMillis) {
        if (child == null || child.childId == null) return null;
        State state = states.get(child.childId);
        if (!child.running || !child.current) {
            // 已结束 / 已取消 / 排队等槽位 / 旧任务旧修订：不计时，排着的提醒作废。记录留着（随 retainOnly 清）：
            // 下次再看到它在执行，就知道那是新的一次执行，不拿上一次留下的心跳当这次的起点
            if (state != null) { state.running = false; state.sent = 0; }
            return null;
        }
        if (child.waitingReason != null) {
            if (state == null) { state = new State(); states.put(child.childId, state); }
            state.waiting = true;   // 在等权限 / 等用户 / 等外部作业：不是卡住
            return null;
        }
        long progressAt = Math.max(0L, child.lastProgressAt);
        boolean sameRun = state != null && state.running && !state.waiting && Objects.equals(state.execution, child.execution);
        if (state == null || !sameRun || state.progressAt != progressAt) {
            boolean firstSeen = state == null;
            if (firstSeen) { state = new State(); states.put(child.childId, state); }
            boolean newHeartbeat = progressAt != state.progressAt;
            state.execution = child.execution;
            state.running = true;
            state.waiting = false;
            state.sent = 0;
            state.progressAt = progressAt;
            if (firstSeen) {
                // 第一次看到它在执行：按它自己的心跳算（还没有心跳就从现在算；开关中途打开时已经卡了很久的照常提醒）
                state.anchorAt = progressAt > 0 ? progressAt : nowMillis;
            } else if (sameRun || newHeartbeat) {
                // 提醒之后有了新进展，或者刚开始执行 / 刚等完并且子 Agent 已经把这一刻写成了心跳：按心跳的时刻从头计时
                state.anchorAt = progressAt;
            } else {
                // 再次执行 / 等待结束，但心跳还没换：任务状态里的心跳可能是上一次执行、等待之前留下的，从这一刻算
                state.anchorAt = nowMillis;
            }
            state.dueAt = state.anchorAt + firstMillis;
        }
        if (nowMillis < state.dueAt) return null;
        state.sent++;
        long interval = intervalMillis(state.sent);
        state.dueAt = nowMillis + interval;
        return new Reminder(child.childId, state.sent, nowMillis - state.anchorAt, interval);
    }

    /** 每次评估完调用：把已经不在任务状态里的子 Agent 的记录清掉（换了任务、清单重置），不无限增长。 */
    synchronized void retainOnly(java.util.Set<String> childIds) { states.keySet().retainAll(childIds); }

    /** 正在计时的子 Agent 数（在执行、属于当前任务、不在等待） */
    synchronized int tracked() {
        int count = 0;
        for (State state : states.values()) if (state.running && !state.waiting) count++;
        return count;
    }

    /** 持有的记录数（含已结束子 Agent 的占位，用来查会不会无限增长） */
    synchronized int records() { return states.size(); }

    /** 某个子 Agent 这一次执行已经提醒过几次（测试 / 诊断；没有记录为 0） */
    synchronized int sent(String childId) {
        State state = states.get(childId);
        return state == null ? 0 : state.sent;
    }
}
