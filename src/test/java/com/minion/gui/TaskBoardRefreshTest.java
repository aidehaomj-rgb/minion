package com.minion.gui;

import com.google.gson.JsonObject;
import com.minion.core.agent.TaskBoardEvent;
import com.minion.core.agent.TodoList;
import com.minion.core.agent.TodoList.TodoItem;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.function.Predicate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * WP20 §9.4.4 / §9.4.5：清单事件 → 界面线程的合并刷新（不依赖 JavaFX，也不用睡眠等时间）。
 * 「FX 队列」是一个普通队列，测试手动拍一拍（执行排队的重画）；重画读的是测试里的权威快照。
 */
public class TaskBoardRefreshTest {

    /** 手动的 FX 队列：排进来的任务由测试决定什么时候执行 */
    private static final class Fx {
        final Deque<Runnable> queue = new ArrayDeque<Runnable>();
        void post(Runnable work) { queue.add(work); }
        void pulse() { while (!queue.isEmpty()) queue.poll().run(); }   // 一拍：执行到这一刻排着的全部任务
        void pulseOne() { Runnable next = queue.poll(); if (next != null) next.run(); }   // 只执行队头那一个
    }

    private final Fx fx = new Fx();
    /** 权威快照：重画时读它 */
    private final AtomicReference<String> snapshot = new AtomicReference<String>("");
    /** 画面此刻显示的会话 */
    private final AtomicReference<Object> shown = new AtomicReference<Object>();
    private final AtomicInteger redraws = new AtomicInteger();
    private final StringBuilder painted = new StringBuilder();
    private final Object A = new Object(), B = new Object();
    /** 画面此刻显示的是不是这个会话句柄 */
    private final Predicate<Object> isShown = owner -> shown.get() == owner;

    private TaskBoardRefresh pump() {
        return new TaskBoardRefresh(fx::post, isShown, () -> { redraws.incrementAndGet(); painted.append(snapshot.get()).append(';'); });
    }

    private static TaskBoardEvent event(String sessionId, long boardVersion) {
        return TaskBoardEvent.published(sessionId, null, 0, 1, boardVersion, TaskBoardEvent.TODO_UPDATED, TodoList.CURRENT,
                null, "", Collections.<String>emptyList(), Collections.<TodoItem>emptyList(), new JsonObject());
    }

    /** 画面上这份快照里带着清单版本，测试好核对「画出来的是不是最新的」 */
    private static String snapshotOf(long listVersion) { return "v" + listVersion; }

    @Test public void eventIsVisibleOnTheNextPulseWithoutWaitingForTheTimer() {
        shown.set(A);
        TaskBoardRefresh pump = pump();
        assertEquals("之前没画过", 0, redraws.get());

        snapshot.set(snapshotOf(7));                 // 清单已提交（内存事实先变）
        assertTrue(pump.offer(A, event("s", 1)));

        assertEquals("还没拍：画面没动", 0, redraws.get());
        assertEquals("队列里排着一次重画", 1, fx.queue.size());
        fx.pulse();                                  // 下一个 FX pulse
        assertEquals("下一拍就画出来了，不用等 1 秒 tick", 1, redraws.get());
        assertEquals(snapshotOf(7) + ";", painted.toString());
    }

    @Test public void severalEventsBeforeOnePulseRedrawOnceWithTheLatestState() {
        shown.set(A);
        TaskBoardRefresh pump = pump();
        for (long v = 1; v <= 5; v++) {
            snapshot.set(snapshotOf(v));
            assertTrue(pump.offer(A, event("s", v)));
        }
        assertEquals("同一拍之前到的 5 个事件只排 1 次重画", 1, fx.queue.size());
        fx.pulse();
        assertEquals(1, redraws.get());
        assertEquals("画的是最新的事实", snapshotOf(5) + ";", painted.toString());
    }

    @Test public void lateAndDuplicateEventsAreDropped() {
        shown.set(A);
        TaskBoardRefresh pump = pump();
        assertTrue(pump.offer(A, event("s", 5)));
        fx.pulse();
        assertEquals(1, redraws.get());

        assertFalse("重复的事件", pump.offer(A, event("s", 5)));
        assertFalse("迟到的旧事件（板面版本更小）", pump.offer(A, event("s", 3)));
        assertEquals("都不排重画", 0, fx.queue.size());
        assertEquals(1, redraws.get());

        assertTrue("比已处理的新才会画", pump.offer(A, event("s", 6)));
        assertEquals(1, fx.queue.size());
    }

    @Test public void backgroundSessionEventsAreNotedButDoNotRedraw() {
        shown.set(A);
        TaskBoardRefresh pump = pump();
        snapshot.set(snapshotOf(1));
        assertTrue(pump.offer(A, event("s-a", 1)));
        fx.pulse();

        assertFalse("后台会话的清单不在画面上：不重画", pump.offer(B, event("s-b", 2)));
        assertEquals(0, fx.queue.size());
        assertEquals(1, redraws.get());

        // 切到后台会话：不等新事件，立即从权威快照重画
        shown.set(B);
        snapshot.set(snapshotOf(9));
        pump.invalidate();
        fx.pulse();
        assertEquals(2, redraws.get());
        assertTrue(painted.toString(), painted.toString().endsWith(snapshotOf(9) + ";"));
        assertFalse("切过来之前它的旧事件已经记过：不会再画", pump.offer(B, event("s-b", 2)));
        assertTrue(pump.offer(B, event("s-b", 3)));
    }

    @Test public void switchingSessionsRedrawsFromTheNewSnapshotWithoutResidue() {
        shown.set(A);
        TaskBoardRefresh pump = pump();
        snapshot.set("A 的清单");
        pump.invalidate();
        fx.pulse();
        assertEquals("A 的清单;", painted.toString());

        shown.set(B);
        snapshot.set("");
        pump.invalidate();
        fx.pulse();
        assertEquals("画面换成 B 的权威快照，不残留 A", "A 的清单;;", painted.toString());
    }

    @Test public void eventArrivingDuringARedrawIsNotLost() {
        shown.set(A);
        final TaskBoardRefresh[] self = new TaskBoardRefresh[1];
        self[0] = new TaskBoardRefresh(fx::post, isShown, () -> {
            redraws.incrementAndGet();
            painted.append(snapshot.get()).append(';');
            if (redraws.get() == 1) {                // 画到一半又提交了一次（另一个线程）
                snapshot.set(snapshotOf(2));
                self[0].offer(A, event("s", 2));
            }
        });
        snapshot.set(snapshotOf(1));
        assertTrue(self[0].offer(A, event("s", 1)));
        assertEquals(1, fx.queue.size());
        fx.pulseOne();                                 // 只执行这一刻已经排着的：第一次重画
        assertEquals(1, redraws.get());
        assertEquals("画的过程中到的事件另排一次，不会丢", 1, fx.queue.size());
        fx.pulseOne();                                 // 下一拍
        assertEquals(2, redraws.get());
        assertEquals("第一次画的是当时的事实，第二次是重画途中那次提交", snapshotOf(1) + ";" + snapshotOf(2) + ";", painted.toString());
    }

    @Test public void stoppedComponentIgnoresFurtherEventsAndQueuedWork() {
        shown.set(A);
        TaskBoardRefresh pump = pump();
        assertTrue(pump.offer(A, event("s", 1)));
        pump.stop();                                 // 窗口关了
        assertFalse(pump.offer(A, event("s", 2)));
        pump.invalidate();
        assertEquals(1, fx.queue.size());
        fx.pulse();
        assertEquals("已经排着的那次执行到时也什么都不做", 0, redraws.get());
    }

    @Test public void redrawFailureDoesNotWedgeThePump() {
        shown.set(A);
        final AtomicInteger calls = new AtomicInteger();
        TaskBoardRefresh pump = new TaskBoardRefresh(fx::post, isShown, () -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("界面异常");
            redraws.incrementAndGet();
        });
        assertTrue(pump.offer(A, event("s", 1)));
        try { fx.pulse(); fail("界面异常照旧往外抛，和没挂泵一样"); } catch (IllegalStateException expected) { }
        assertTrue("异常之后还能再排", pump.offer(A, event("s", 2)));
        fx.pulse();
        assertEquals(1, redraws.get());
    }
}
