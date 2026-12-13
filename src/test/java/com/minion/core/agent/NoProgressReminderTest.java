package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.junit.Assert.*;

/**
 * WP13 §6.5-5 / §6.6-13：子 Agent 无进展提醒。纯逻辑，时间全部由测试给（手动时钟），不 sleep。
 * 出厂值：首次 15 分钟，之后每次间隔翻倍，最长 4 小时一次。
 */
public class NoProgressReminderTest {
    private static final long MINUTE = 60_000L, T0 = 1_700_000_000_000L;

    private static NoProgressReminder standard() { return new NoProgressReminder(15 * MINUTE, 240 * MINUTE); }

    private static NoProgressReminder.Observation child(String id, String execution, boolean running, boolean current,
                                                         String waiting, long progressAt) {
        return new NoProgressReminder.Observation(id, execution, running, current, waiting, progressAt);
    }

    /** 正在执行、属于当前任务的子 Agent（执行编号 run:0） */
    private static NoProgressReminder.Observation working(String id, long progressAt) {
        return child(id, "run:0", true, true, null, progressAt);
    }

    private static NoProgressReminder.Observation waitingFor(String reason) {
        return child("c1", "run:0", true, true, reason, T0);
    }

    private static void assertReminder(String reason, NoProgressReminder.Reminder reminder, String id, int ordinal,
                                       long idle, long next) {
        assertNotNull(reason, reminder);
        assertEquals(id, reminder.childId);
        assertEquals(reason + "／第几次提醒", ordinal, reminder.ordinal);
        assertEquals(reason + "／距最近一次有效进展", idle, reminder.idleMillis);
        assertEquals(reason + "／下一次提醒的间隔", next, reminder.nextDelayMillis);
    }

    private static void assertReminder(NoProgressReminder.Reminder reminder, String id, int ordinal, long idle, long next) {
        assertReminder("", reminder, id, ordinal, idle, next);
    }

    /** 15 分钟之前不提醒；第一次在 15 分钟，之后每次间隔翻倍（15 → 30 → 60 → 120 → 240 分钟），到 4 小时封顶：
     *  第 2..6 次落在 30 / 60 / 120 / 240 / 480 分钟 */
    @Test public void nothingBeforeFifteenMinutesThenDoublingIntervalsCappedAtFourHours() {
        NoProgressReminder reminder = standard();
        NoProgressReminder.Observation child = working("c1", T0);
        assertNull(reminder.evaluate(child, T0));
        assertNull("14 分 59 秒：不提醒", reminder.evaluate(child, T0 + 15 * MINUTE - 1));
        assertReminder(reminder.evaluate(child, T0 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        assertNull("到点之后不会每次评估都重复", reminder.evaluate(child, T0 + 16 * MINUTE));
        assertNull(reminder.evaluate(child, T0 + 30 * MINUTE - 1));
        assertReminder(reminder.evaluate(child, T0 + 30 * MINUTE), "c1", 2, 30 * MINUTE, 30 * MINUTE);
        assertReminder(reminder.evaluate(child, T0 + 60 * MINUTE), "c1", 3, 60 * MINUTE, 60 * MINUTE);
        assertReminder(reminder.evaluate(child, T0 + 120 * MINUTE), "c1", 4, 120 * MINUTE, 120 * MINUTE);
        assertReminder(reminder.evaluate(child, T0 + 240 * MINUTE), "c1", 5, 240 * MINUTE, 240 * MINUTE);
        assertReminder("间隔封顶：此后每 4 小时一次", reminder.evaluate(child, T0 + 480 * MINUTE), "c1", 6, 480 * MINUTE, 240 * MINUTE);
        assertReminder(reminder.evaluate(child, T0 + 720 * MINUTE), "c1", 7, 720 * MINUTE, 240 * MINUTE);
        assertEquals(7, reminder.sent("c1"));
    }

    /** 配置的首次阈值和上限生效：间隔从新的首次值起算；上限比首次值还小时按首次值算 */
    @Test public void theIntervalsFollowTheConfiguredThresholdAndCap() {
        NoProgressReminder reminder = new NoProgressReminder(5 * MINUTE, 20 * MINUTE);
        assertEquals(5 * MINUTE, reminder.firstMillis());
        assertEquals(5 * MINUTE, reminder.intervalMillis(1));
        assertEquals(10 * MINUTE, reminder.intervalMillis(2));
        assertEquals(20 * MINUTE, reminder.intervalMillis(3));
        assertEquals(20 * MINUTE, reminder.intervalMillis(9));
        NoProgressReminder raised = new NoProgressReminder(30 * MINUTE, 5 * MINUTE);
        assertEquals("上限不小于首次阈值", 30 * MINUTE, raised.maxMillis());
        assertEquals(30 * MINUTE, raised.intervalMillis(1));
        try { new NoProgressReminder(0, 60 * MINUTE); fail("首次阈值必须大于 0"); }
        catch (IllegalArgumentException expected) { }
    }

    /** 等权限、等用户、等外部作业不是卡住：等多久都不提醒；等完从那一刻重新计时，哪怕心跳还停在等待之前 */
    @Test public void waitingForPermissionOrTheUserIsNotBeingStuck() {
        NoProgressReminder reminder = standard();
        NoProgressReminder.Observation child = working("c1", T0);
        reminder.evaluate(child, T0 + 5 * MINUTE);
        long waitedFrom = T0 + 10 * MINUTE;
        for (String reason : new String[]{"permission", "user", "external"})
            assertNull(reason, reminder.evaluate(waitingFor(reason), waitedFrom + 9 * 60 * MINUTE));
        assertEquals("等待期间不计时", 0, reminder.tracked());
        long resumed = waitedFrom + 9 * 60 * MINUTE;
        assertNull("刚拿到权限，心跳还停在 T0：不能按 T0 算成早就该提醒", reminder.evaluate(child, resumed));
        assertNull(reminder.evaluate(child, resumed + 15 * MINUTE - 1));
        assertReminder(reminder.evaluate(child, resumed + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        // 一上来就在等的：同样不提醒
        NoProgressReminder fresh = standard();
        assertNull(fresh.evaluate(waitingFor("permission"), waitedFrom));
        assertNull(fresh.evaluate(waitingFor("permission"), waitedFrom + 8 * 60 * MINUTE));
        assertEquals(0, fresh.tracked());
    }

    /** 提醒之后有了新进展：从头计时，排着的下一次提醒作废（不是按原来的次数接着翻倍） */
    @Test public void progressAfterAReminderRestartsTheClock() {
        NoProgressReminder reminder = standard();
        NoProgressReminder.Observation child = working("c1", T0);
        assertReminder(reminder.evaluate(child, T0 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        long progress = T0 + 20 * MINUTE;
        assertNull(reminder.evaluate(working("c1", progress), progress + 15 * MINUTE - 1));
        assertReminder("新进展之后 15 分钟：又是一次全新的第 1 次提醒（次数不接着上一次，距进展时长按新进展算）",
                reminder.evaluate(working("c1", progress), progress + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        assertReminder("原定第 2 次（30 分钟、间隔 30 分钟）作废：新的第 2 次在新进展后 45 分钟、间隔 30 分钟",
                reminder.evaluate(working("c1", progress), progress + 45 * MINUTE), "c1", 2, 45 * MINUTE, 30 * MINUTE);
    }

    /** 已返回、已取消、已复核、已作废、排队等槽位的都不提醒，排着的提醒作废；属于旧任务 / 旧修订的也不提醒 */
    @Test public void finishedCancelledQueuedOrStaleChildrenAreNeverReminded() {
        NoProgressReminder reminder = standard();
        assertReminder(reminder.evaluate(working("c1", T0), T0 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        for (String ended : new String[]{"returned", "cancelled", "reviewed", "superseded", "queued"})
            assertNull(ended, reminder.evaluate(child("c1", "run:0", false, true, null, T0), T0 + 16 * MINUTE));
        assertEquals("已结束的子 Agent 不再计时", 0, reminder.tracked());
        assertEquals("提醒次数不留给下一次执行", 0, reminder.sent("c1"));
        assertNull("旧修订（任务被用户补充修订过）",
                reminder.evaluate(child("c2", "run:0", true, false, null, T0), T0 + 9 * 60 * MINUTE));
        assertEquals(0, reminder.tracked());
        // 旧修订的那次评估不能留下记录：记录数还是只有 c1 的那一条
        assertEquals(1, reminder.records());
        reminder.retainOnly(Collections.<String>emptySet());
        assertEquals(0, reminder.records());
    }

    /** 同一个子 Agent 的再一次执行（续跑）从头计时，不接着上一次的提醒次数，也不拿上一次留下的心跳当这次的起点 */
    @Test public void aNewExecutionOfTheSameChildStartsFromZero() {
        NoProgressReminder reminder = standard();
        assertReminder(reminder.evaluate(working("c1", T0), T0 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        // 返回了、过一会儿又续跑：任务状态里的心跳还停在 T0
        assertNull(reminder.evaluate(child("c1", "run:0", false, true, null, T0), T0 + 20 * MINUTE));
        long restarted = T0 + 40 * MINUTE;
        NoProgressReminder.Observation again = child("c1", "run:1", true, true, null, T0);
        assertNull("续跑刚开始不能按 T0 算成早就该提醒", reminder.evaluate(again, restarted));
        assertNull(reminder.evaluate(again, restarted + 14 * MINUTE));
        assertReminder(reminder.evaluate(again, restarted + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        // 结束和续跑都落在两拍之间（没看到它停下来）：靠执行编号认出这是新的一次执行
        NoProgressReminder.Observation quick = child("c1", "run:2", true, true, null, T0);
        long again2 = restarted + 50 * MINUTE;
        assertNull(reminder.evaluate(quick, again2));
        assertReminder(reminder.evaluate(quick, again2 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
        // 结构化子任务的重试换的是 attempt，同样是新的一次执行
        NoProgressReminder.Observation retry = child("c1", "step:s3:2", true, true, null, T0);
        long again3 = again2 + 30 * MINUTE;
        assertNull(reminder.evaluate(retry, again3));
        assertReminder(reminder.evaluate(retry, again3 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
    }

    /** 还没有过进展心跳的子 Agent：从第一次看到它执行起算；心跳来了按心跳的时刻算 */
    @Test public void withoutAHeartbeatTheClockStartsWhenTheChildIsFirstSeen() {
        NoProgressReminder reminder = standard();
        NoProgressReminder.Observation fresh = child("c9", "run:0", true, true, null, 0);
        assertNull(reminder.evaluate(fresh, T0));
        assertNull(reminder.evaluate(fresh, T0 + 14 * MINUTE));
        assertReminder(reminder.evaluate(fresh, T0 + 15 * MINUTE), "c9", 1, 15 * MINUTE, 15 * MINUTE);
        long progress = T0 + 16 * MINUTE;
        assertNull(reminder.evaluate(working("c9", progress), T0 + 30 * MINUTE));
        assertReminder(reminder.evaluate(working("c9", progress), progress + 15 * MINUTE), "c9", 1, 15 * MINUTE, 15 * MINUTE);
    }

    /** 开关中途打开时已经在跑的子 Agent：按它自己的心跳算，卡了很久的照常提醒 */
    @Test public void aChildAlreadyStalledWhenTheSwitchIsTurnedOnIsRemindedOnSchedule() {
        NoProgressReminder reminder = standard();
        NoProgressReminder.Observation stalled = working("c1", T0);
        assertNull(reminder.evaluate(stalled, T0 + 10 * MINUTE));
        assertReminder(reminder.evaluate(stalled, T0 + 15 * MINUTE), "c1", 1, 15 * MINUTE, 15 * MINUTE);
    }

    /** 换了任务、清单重置之后，已经不在任务状态里的子 Agent 的记录要清掉，不无限增长；留下的照常接着计时 */
    @Test public void recordsOfChildrenThatLeftTheTaskStateAreCleanedUp() {
        NoProgressReminder reminder = standard();
        for (String id : new String[]{"a", "b", "c"}) assertNull(reminder.evaluate(working(id, T0), T0));
        assertEquals(3, reminder.tracked());
        assertReminder(reminder.evaluate(working("c", T0), T0 + 15 * MINUTE), "c", 1, 15 * MINUTE, 15 * MINUTE);
        reminder.retainOnly(new HashSet<String>(Arrays.asList("b", "c")));
        assertEquals(2, reminder.records());
        assertEquals("a 的记录已清", 0, reminder.sent("a"));
        assertNull("c 留着的记录照常计时：30 分钟才是第 2 次", reminder.evaluate(working("c", T0), T0 + 16 * MINUTE));
        assertReminder(reminder.evaluate(working("c", T0), T0 + 30 * MINUTE), "c", 2, 30 * MINUTE, 30 * MINUTE);
        reminder.retainOnly(Collections.<String>emptySet());
        assertEquals(0, reminder.records());
        assertEquals(0, reminder.tracked());
    }

    /** 多个子 Agent 各算各的：一个有了新进展不影响另一个 */
    @Test public void childrenAreTrackedIndependently() {
        NoProgressReminder reminder = standard();
        reminder.evaluate(working("a", T0), T0);
        reminder.evaluate(working("b", T0), T0);
        assertReminder(reminder.evaluate(working("a", T0), T0 + 15 * MINUTE), "a", 1, 15 * MINUTE, 15 * MINUTE);
        assertEquals("b 没有被提醒", 0, reminder.sent("b"));
        assertReminder(reminder.evaluate(working("b", T0), T0 + 15 * MINUTE), "b", 1, 15 * MINUTE, 15 * MINUTE);
    }
}
