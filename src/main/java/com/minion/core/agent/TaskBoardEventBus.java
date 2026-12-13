package com.minion.core.agent;

import com.minion.core.diagnostics.DiagnosticLog;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * WP20 §9.4：任务面板事件总线，每个会话循环一条。只做「清单提交成功之后通知界面 / 宿主」，不触发模型轮、不改任何状态。
 * 监听按会话句柄的生命周期解绑：会话关闭时 {@link #clear()}；一个监听者抛异常不影响别人，也不影响提交。
 */
public final class TaskBoardEventBus {

    public interface Listener {
        void onTaskBoardChanged(TaskBoardEvent event);
    }

    private final Supplier<String> sessionId;
    private final List<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    /**
     * 板面版本：整个进程内每发布一个事件递增，不回退。不用「每会话从 1 数」——会话关掉再装载会从头数，
     * 上一个循环迟到的旧事件反而显得更新。会话 ID 相同的事件之间仍然可以直接比大小。
     */
    private static final AtomicLong SEQUENCE = new AtomicLong();

    public TaskBoardEventBus(Supplier<String> sessionId) { this.sessionId = sessionId; }

    /** 订阅；返回的句柄用来退订（只能退订这一次登记的那个） */
    public AutoCloseable subscribe(Listener listener) {
        final Listener added = listener;
        listeners.add(added);
        return new AutoCloseable() {
            @Override public void close() { listeners.remove(added); }
        };
    }

    /** 已订阅的监听数（测试 / 诊断） */
    public int listenerCount() { return listeners.size(); }

    /** 最近一次发布的板面版本（测试用） */
    public long boardVersion() { return SEQUENCE.get(); }

    /** 发布：盖上会话 ID 和板面版本后依次通知。在清单锁之外调用。 */
    public void publish(TaskBoardEvent event) {
        if (event == null) return;
        TaskBoardEvent stamped = event.stamped(sessionId.get(), SEQUENCE.incrementAndGet());
        for (Listener listener : listeners) {
            try { listener.onTaskBoardChanged(stamped); }
            catch (RuntimeException failed) {
                DiagnosticLog.warn("task-board", "listener-failed problem=" + failed.getMessage());
            }
        }
    }

    /** 会话关闭：摘掉全部监听 */
    public void clear() { listeners.clear(); }

    /** 当前监听的只读副本（测试用） */
    List<Listener> listenersForTest() { return new ArrayList<Listener>(listeners); }
}
