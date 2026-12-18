package com.minion.gui.chat;

import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** 流式增量合并闸门：间隔内的增量攒起来一次交出；非增量事件把它前面的增量先冲出去，顺序不变 */
public class StreamCoalescerTest {
    private static Ev delta(String s) { return new Ev(Kind.CONTENT, s, null); }

    @Test public void deltasInsideTheIntervalAreMergedAndFlushedOnTheTimer() {
        AtomicLong now = new AtomicLong(0);
        StreamCoalescer c = new StreamCoalescer(80_000_000L, now::get);
        List<Ev> out = new ArrayList<Ev>();
        // 第一段直接过
        out.addAll(c.offer(delta("你")));
        assertFalse("第一段之后不需要定时器", c.timerNeeded());
        // 间隔内 100 段
        now.set(10_000_000L);
        boolean timerNeeded = false;
        for (int i = 0; i < 100; i++) {
            out.addAll(c.offer(delta("好")));
            if (c.timerNeeded()) timerNeeded = true;
        }
        assertTrue("间隔内的第一段要安排一次到点刷新", timerNeeded);
        assertEquals("间隔内一段都不该交给界面", 1, out.size());
        assertTrue(c.hasBuffered());
        // 没到点就 flush 不该发生（这里是调用方的事），到点后一次交出合并结果
        now.set(80_000_000L);
        List<Ev> flushed = c.flush();
        assertEquals(1, flushed.size());
        assertEquals(repeat("好", 100), flushed.get(0).text);
        assertFalse(c.hasBuffered());
        assertTrue(c.flush().isEmpty());
        // 到点之后再来的增量：距上次刷新又满一个间隔才直接过
        now.set(160_000_000L);
        assertEquals(1, c.offer(delta("！")).size());
    }

    @Test public void nonDeltaEventsFlushBufferedDeltasFirstInOrder() {
        AtomicLong now = new AtomicLong(0);
        StreamCoalescer c = new StreamCoalescer(80_000_000L, now::get);
        assertEquals("第一段直接过", 1, c.offer(delta("答")).size());
        now.set(5_000_000L);
        assertTrue(c.offer(delta("案")).isEmpty());
        c.offer(new Ev(Kind.THINKING, "思考", null));
        c.offer(new Ev(Kind.THINKING, "继续", null));
        Ev tool = new Ev(Kind.TOOL_CALL, "Read", null, null, "call-1");
        List<Ev> out = c.offer(tool);
        assertEquals(3, out.size());
        assertEquals(Kind.CONTENT, out.get(0).kind);
        assertEquals("案", out.get(0).text);
        assertEquals(Kind.THINKING, out.get(1).kind);
        assertEquals("思考继续", out.get(1).text);
        assertSame(tool, out.get(2));
        assertFalse(c.hasBuffered());
        // 非增量事件也算一次刷新：紧跟着的增量要等一个间隔
        now.set(6_000_000L);
        assertTrue(c.offer(delta("x")).isEmpty());
    }

    @Test public void differentSubAgentsOrPayloadsAreNotMergedTogether() {
        AtomicLong now = new AtomicLong(0);
        StreamCoalescer c = new StreamCoalescer(80_000_000L, now::get);
        assertEquals(1, c.offer(new Ev(Kind.SUB_AGENT_DELTA, "a", null, "s1")).size());
        now.set(1_000_000L);
        c.offer(new Ev(Kind.SUB_AGENT_DELTA, "b", null, "s1"));
        c.offer(new Ev(Kind.SUB_AGENT_DELTA, "x", null, "s2"));
        c.offer(new Ev(Kind.CONTENT, "主", "payload"));
        c.offer(new Ev(Kind.CONTENT, "文", "payload"));
        List<Ev> out = c.flush();
        assertEquals(3, out.size());
        assertEquals("b", out.get(0).text);
        assertEquals("s1", out.get(0).subAgentId);
        assertEquals("x", out.get(1).text);
        assertEquals("s2", out.get(1).subAgentId);
        assertEquals("主文", out.get(2).text);
        assertEquals("payload", out.get(2).data);
    }

    /** 定时器按“第一段进缓冲的时刻 + 一个间隔”到点，直通却按“距上次刷新满一个间隔”算。上次刷新之后进过缓冲、
     *  界面线程又在忙（给上一批排版）时，落在这两个时刻之间的一段会被直接交出去，跑到前面攒着的增量前面——
     *  正文里的词组错位（“启动”显示成“动 启”）就是它造成的 */
    @Test public void aDueDeltaNeverPassesTheDeltasBufferedBeforeIt() {
        AtomicLong now = new AtomicLong(0);
        StreamCoalescer c = new StreamCoalescer(80_000_000L, now::get);
        StringBuilder shown = new StringBuilder(text(c.offer(delta("启"))));
        now.set(10_000_000L);                 // 进缓冲；调用方此刻安排定时器，90 毫秒才到点
        shown.append(text(c.offer(delta("动"))));
        assertTrue("间隔内的第一段要安排一次到点刷新", c.timerNeeded());
        now.set(30_000_000L); shown.append(text(c.offer(delta("日志"))));
        now.set(60_000_000L); shown.append(text(c.offer(delta("里"))));
        now.set(85_000_000L);                 // 距上次刷新满了 80 毫秒，定时器还没到点
        assertEquals("不能越过前面攒着的增量直接上屏", "", text(c.offer(delta("全"))));
        now.set(90_000_000L);
        shown.append(text(c.flush()));
        assertEquals("启动日志里全", shown.toString());
        // 定时器到点、缓冲已空之后：距上次刷新又满一个间隔的下一段照常直接过
        now.set(175_000_000L);
        assertEquals("！", text(c.offer(delta("！"))));
    }

    /** 任意到达节奏、定时器任意迟到（界面线程忙）：交出的事件按先后拼起来必须与进入时一模一样 */
    @Test public void orderSurvivesEveryArrivalPatternAndTimerLateness() {
        java.util.Random random = new java.util.Random(20261218L);
        final long interval = 80_000_000L;
        for (int round = 0; round < 400; round++) {
            final long[] now = {0};
            StreamCoalescer c = new StreamCoalescer(interval, () -> now[0]);
            StringBuilder shown = new StringBuilder(), expected = new StringBuilder();
            long timerAt = Long.MAX_VALUE;
            for (int i = 0; i < 40; i++) {
                now[0] += (long) (random.nextDouble() * 30_000_000L);     // 两段之间 0～30 毫秒
                if (now[0] >= timerAt) {                                   // 界面线程忙完，定时器到点
                    now[0] = timerAt; timerAt = Long.MAX_VALUE;
                    shown.append(text(c.flush()));
                }
                String piece = Integer.toString(i, 16) + ",";
                expected.append(piece);
                shown.append(text(c.offer(delta(piece))));
                if (c.timerNeeded()) timerAt = now[0] + interval + (long) (random.nextDouble() * 60_000_000L);
            }
            shown.append(text(c.flush()));
            assertEquals("第 " + round + " 轮", expected.toString(), shown.toString());
        }
    }

    private static String text(List<Ev> events) {
        StringBuilder sb = new StringBuilder();
        for (Ev e : events) sb.append(e.text);
        return sb.toString();
    }

    @Test public void resetDropsBufferedDeltasAndRearmsTheFirstPass() {
        AtomicLong now = new AtomicLong(0);
        StreamCoalescer c = new StreamCoalescer(80_000_000L, now::get);
        c.offer(delta("1"));
        now.set(5_000_000L);
        c.offer(delta("2"));
        c.reset();
        assertFalse(c.hasBuffered());
        now.set(6_000_000L);
        assertEquals("重置后第一段直接过", 1, c.offer(delta("3")).size());
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }
}
