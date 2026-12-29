package com.minion.core.context;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 组合 A P0-3：{@link CompactionRefillGuard} 纯逻辑——连续 3 次「成功压缩后 3 轮内又被撑满」才挂起，
 * 间隔超过窗口期或正常推进就打断连续计数，显式重置解除挂起。没有任何时间、线程、文件依赖。
 */
public class CompactionRefillGuardTest {

    @Test public void firstCompactionIsNeverARapidRefill() {
        CompactionRefillGuard g = new CompactionRefillGuard();
        assertFalse("还没有上一次成功压缩", g.onAutoCompactionAccepted(1, 800));
        assertEquals(0, g.rapidRefills());
        assertFalse(g.suspended());
        assertEquals(1L, g.lastAcceptedTurn());
        assertEquals(800, g.lastAcceptedAfterTokens());
    }

    @Test public void threeConsecutiveRapidRefillsSuspendAndOnlyReportOnce() {
        CompactionRefillGuard g = new CompactionRefillGuard();
        assertFalse(g.onAutoCompactionAccepted(10, 900));   // 第一次压缩
        assertFalse("第 1 次快速回填还不挂起", g.onAutoCompactionAccepted(11, 900));
        assertEquals(1, g.rapidRefills());
        assertFalse("第 2 次快速回填还不挂起", g.onAutoCompactionAccepted(13, 900));
        assertEquals(2, g.rapidRefills());
        assertFalse(g.suspended());
        assertTrue("第 3 次快速回填：挂起", g.onAutoCompactionAccepted(14, 900));
        assertTrue(g.suspended());
        assertEquals(3, g.rapidRefills());
        assertEquals("只报一次", false, g.onAutoCompactionAccepted(15, 900));
        assertEquals(14L, g.lastAcceptedTurn());
        assertEquals(900, g.lastAcceptedAfterTokens());
    }

    @Test public void refillExactlyAtTheWindowEdgeStillCountsAndOneTurnLaterDoesNot() {
        CompactionRefillGuard edge = new CompactionRefillGuard();
        edge.onAutoCompactionAccepted(10, 900);
        assertFalse("间隔恰好 3 轮算快速回填", edge.onAutoCompactionAccepted(13, 900));
        assertEquals(1, edge.rapidRefills());

        CompactionRefillGuard late = new CompactionRefillGuard();
        late.onAutoCompactionAccepted(10, 900);
        assertFalse("间隔 4 轮不算快速回填", late.onAutoCompactionAccepted(14, 900));
        assertEquals(0, late.rapidRefills());
        assertFalse(late.suspended());
    }

    @Test public void slowCompactionBreaksTheConsecutiveCount() {
        CompactionRefillGuard g = new CompactionRefillGuard();
        g.onAutoCompactionAccepted(1, 900);
        g.onAutoCompactionAccepted(2, 900);     // 快速 1
        g.onAutoCompactionAccepted(4, 900);     // 快速 2
        assertEquals(2, g.rapidRefills());
        assertFalse("间隔超过 3 轮：不是快速回填，连续计数清零", g.onAutoCompactionAccepted(9, 900));
        assertEquals(0, g.rapidRefills());
        g.onAutoCompactionAccepted(10, 900);    // 快速 1（从 0 重新数）
        assertEquals(1, g.rapidRefills());
        g.onAutoCompactionAccepted(11, 900);    // 快速 2
        assertEquals(2, g.rapidRefills());
        assertFalse("两次慢压缩之后只再快两次，不挂起", g.suspended());
    }

    @Test public void normalProgressBeyondTheWindowBreaksTheConsecutiveCount() {
        CompactionRefillGuard g = new CompactionRefillGuard();
        g.onAutoCompactionAccepted(1, 900);
        g.onAutoCompactionAccepted(2, 900);     // 快速 1
        g.onAutoCompactionAccepted(3, 900);     // 快速 2
        assertEquals(2, g.rapidRefills());
        g.onRoundWithoutCompaction(4);          // 离上一次成功压缩（轮 3）1 轮：还在窗口期内，不动
        assertEquals(2, g.rapidRefills());
        g.onRoundWithoutCompaction(6);          // 离轮 3 恰好 3 轮：窗口期边界，仍不动
        assertEquals(2, g.rapidRefills());
        g.onRoundWithoutCompaction(7);          // 7 - 3 = 4 > 3：正常推进，连续计数清零
        assertEquals(0, g.rapidRefills());
        assertFalse(g.suspended());
        // 清零之后隔了 5 轮再压一次：不是快速回填，计数仍是 0
        assertFalse(g.onAutoCompactionAccepted(8, 900));
        assertEquals(0, g.rapidRefills());
        // 从这次起重新数
        assertFalse(g.onAutoCompactionAccepted(9, 900));
        assertEquals(1, g.rapidRefills());
        assertFalse(g.suspended());
    }

    @Test public void roundsBeforeAnyCompactionChangeNothing() {
        CompactionRefillGuard g = new CompactionRefillGuard();
        g.onRoundWithoutCompaction(1);
        g.onRoundWithoutCompaction(2);
        assertEquals(-1L, g.lastAcceptedTurn());
        assertEquals(0, g.rapidRefills());
        assertFalse(g.onAutoCompactionAccepted(3, 900));
    }

    @Test public void suspendedGuardStaysSuspendedUntilExplicitReset() {
        CompactionRefillGuard g = new CompactionRefillGuard();
        g.onAutoCompactionAccepted(1, 900);
        g.onAutoCompactionAccepted(2, 900);
        g.onAutoCompactionAccepted(3, 900);
        assertTrue(g.onAutoCompactionAccepted(4, 900));
        // 挂起之后即使过了很久、轮次走远，也不自动解除
        g.onRoundWithoutCompaction(100);
        assertTrue(g.suspended());
        assertFalse(g.onAutoCompactionAccepted(200, 900));
        assertTrue(g.suspended());
        assertEquals("挂起后不再记录新的压缩", 4L, g.lastAcceptedTurn());

        g.reset();
        assertFalse("显式重置解除挂起", g.suspended());
        assertEquals(0, g.rapidRefills());
        assertEquals(-1L, g.lastAcceptedTurn());
        assertEquals(0, g.lastAcceptedAfterTokens());
        assertFalse("重置后第一次压缩不算快速回填", g.onAutoCompactionAccepted(201, 900));
        assertEquals(201L, g.lastAcceptedTurn());
        assertEquals(0, g.rapidRefills());
    }

    @Test public void adviceNamesTheThreeWaysOutAndSaysConversationContinues() {
        String advice = CompactionRefillGuard.ADVICE;
        assertTrue(advice, advice.contains("/compact"));
        assertTrue(advice, advice.contains("缩小工具结果"));
        assertTrue(advice, advice.contains("开新会话"));
        assertTrue(advice, advice.contains("暂停自动压缩"));
        assertTrue(advice, advice.contains("正常对话不受影响"));
        assertTrue(advice, advice.startsWith("自动压缩已连续 3 次在压缩后 3 轮内又被撑满"));
    }

    @Test public void windowAndTripConstantsAreThree() {
        assertEquals(3, CompactionRefillGuard.RAPID_WINDOW_TURNS);
        assertEquals(3, CompactionRefillGuard.TRIP_AFTER);
    }
}
