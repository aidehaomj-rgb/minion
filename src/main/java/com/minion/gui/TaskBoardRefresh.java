package com.minion.gui;

import com.minion.core.agent.TaskBoardEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * WP20 §9.4.4 / §9.4.5：任务清单事件 → 界面线程的合并刷新。
 *
 * <p>事件只是「该重画了」的提示：重画时读的是会话里当前的权威快照（清单、对账状态），所以迟到的事件最多多画一次，
 * 不会把旧内容画回去。同一个界面拍（FX pulse）之前到的多个事件只排一次重画；同一会话里板面版本不比已处理的新的事件
 * （迟到、重复）直接丢弃；不是当前显示的会话的事件只记版本、不重画（后台会话的清单不在画面上）。
 *
 * <p>不依赖 JavaFX：把「排到界面线程」做成可注入的执行器，headless 测试里用一个队列就能验证
 * 「事件在下一拍可见」「合并」「迟到丢弃」，不用睡眠等时间。
 */
public final class TaskBoardRefresh {

    private final Consumer<Runnable> fx;
    private final Predicate<Object> shown;
    private final Runnable redraw;
    /** 每个会话（按句柄记）已经处理到的板面版本；只增不减 */
    private final Map<Object, Long> seen = new HashMap<Object, Long>();
    private boolean scheduled;
    private boolean stopped;

    /**
     * @param fx     把重画排到界面线程（界面上是 Platform.runLater）
     * @param shown  此刻画面上显示的是不是这个会话句柄；事件到达的线程上调用
     * @param redraw 重画（在界面线程上执行；自己读当前会话的权威快照）
     */
    public TaskBoardRefresh(Consumer<Runnable> fx, Predicate<Object> shown, Runnable redraw) {
        this.fx = fx;
        this.shown = shown;
        this.redraw = redraw;
    }

    /**
     * 一个清单事件到了。返回 true = 已排重画（或已有排队的重画把它盖住了）；
     * false = 不用画：迟到 / 重复的旧事件，或不是当前显示的会话。
     */
    public boolean offer(Object owner, TaskBoardEvent event) {
        if (event == null || owner == null) return false;
        synchronized (this) {
            if (stopped) return false;
            Long done = seen.get(owner);
            if (done != null && event.boardVersion <= done) return false;
            seen.put(owner, event.boardVersion);
            if (!shown.test(owner)) return false;
            if (scheduled) return true;
            scheduled = true;
        }
        fx.accept(this::flush);
        return true;
    }

    /** 会话切换 / 删除 / 重新装载：不等事件，立即排一次重画——从权威快照重画，不残留上一个会话的内容 */
    public void invalidate() {
        synchronized (this) {
            if (stopped || scheduled) return;
            scheduled = true;
        }
        fx.accept(this::flush);
    }

    /** 已经排了重画还没执行（测试用） */
    public synchronized boolean pending() { return scheduled; }

    /** 组件销毁：之后的事件不再排重画，已经排着的那个执行到时也什么都不做 */
    public synchronized void stop() { stopped = true; }

    /** 窗口重显等场景重新启用泵（与 stop 配对；清空遗留排队标志，由后续 invalidate/refresh 重画）。 */
    public synchronized void restart() { stopped = false; scheduled = false; }

    private void flush() {
        synchronized (this) {
            if (!scheduled || stopped) return;
            scheduled = false;
        }
        redraw.run();
    }
}
