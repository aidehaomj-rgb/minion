package com.minion.core.tools.browser;

import java.util.ArrayDeque;

/**
 * 浏览器活动事件的有界、非阻塞节流器（M4-A，2026-12-20）：工具线程只调 {@link #offer(Object)}，绝不等待；
 * 后台守护线程（{@link #start()} 后）按 {@code intervalMs}（默认 66ms）取出最新一条交给下游。
 * 同一节流窗口里连到多条事件只保留最新一条（HUD 要的是“现在在做什么”，不补播历史）；队列满了丢最旧的。
 * 纯 Java，不依赖 JavaFX；{@link #pollDue()} 可配合假时钟做确定性测试。
 */
public final class ActivityThrottle<T> implements AutoCloseable {
    public interface Sink<T> { void accept(T event) throws Exception; }

    /** 时间源（测试替换） */
    public interface Clock { long nanoTime(); }

    public static final long INTERVAL_MS = 66;
    public static final int DEFAULT_CAPACITY = 64;

    private final long intervalNanos;
    private final int capacity;
    private final Sink<T> sink;
    private final Clock clock;
    private final Object lock = new Object();
    private final ArrayDeque<T> pending = new ArrayDeque<T>();
    private long lastEmitNanos = Long.MIN_VALUE;
    private long dropped;
    private volatile boolean closed;
    private Thread worker;

    public ActivityThrottle(Sink<T> sink) {
        this(INTERVAL_MS, DEFAULT_CAPACITY, sink, new Clock() { public long nanoTime() { return System.nanoTime(); } });
    }

    public ActivityThrottle(long intervalMs, int capacity, Sink<T> sink, Clock clock) {
        if (sink == null) throw new IllegalArgumentException("sink");
        this.intervalNanos = Math.max(0L, intervalMs) * 1_000_000L;
        this.capacity = Math.max(1, capacity);
        this.sink = sink;
        this.clock = clock == null ? new Clock() { public long nanoTime() { return System.nanoTime(); } } : clock;
    }

    /** 放入一条事件；队列满了丢最旧的一条，不阻塞调用线程。关闭后返回 false */
    public boolean offer(T event) {
        if (event == null || closed) return false;
        synchronized (lock) {
            if (closed) return false;
            if (pending.size() >= capacity) {
                pending.pollFirst();
                dropped++;
            }
            pending.addLast(event);
            lock.notifyAll();
            return true;
        }
    }

    /** 到下一条该发的事件了没有；到了就把积压合并成最新一条并清空队列。测试可直接调用 */
    public T pollDue() {
        synchronized (lock) {
            if (pending.isEmpty() || closed) return null;
            long now = clock.nanoTime();
            if (lastEmitNanos != Long.MIN_VALUE && now - lastEmitNanos < intervalNanos) return null;
            lastEmitNanos = now;
            T latest = pending.peekLast();
            dropped += Math.max(0, pending.size() - 1);
            pending.clear();
            return latest;
        }
    }

    /** 启动后台线程（幂等）；线程只做节流和回调，名字带 minion-browser-activity */
    public void start() {
        synchronized (lock) {
            if (worker != null || closed) return;
            worker = new Thread(new Runnable() {
                @Override public void run() { loop(); }
            }, "minion-browser-activity");
            worker.setDaemon(true);
            worker.start();
        }
    }

    public boolean isRunning() { synchronized (lock) { return worker != null && !closed; } }

    /** 当前排队条数（测试 / 诊断） */
    public int queued() { synchronized (lock) { return pending.size(); } }

    public long dropped() { synchronized (lock) { return dropped; } }

    private void loop() {
        while (!closed) {
            T next;
            long waitMs = 0;
            synchronized (lock) {
                next = pollDueLocked();
                if (next == null) {
                    if (pending.isEmpty()) {
                        try { lock.wait(); } catch (InterruptedException interrupted) { return; }
                        continue;
                    }
                    long now = clock.nanoTime();
                    long waitNanos = lastEmitNanos == Long.MIN_VALUE ? 0 : intervalNanos - (now - lastEmitNanos);
                    if (waitNanos > 0) waitMs = Math.max(1L, (waitNanos + 999_999L) / 1_000_000L);
                    if (waitMs > 0) {
                        try { lock.wait(waitMs); } catch (InterruptedException interrupted) { return; }
                    }
                    continue;
                }
            }
            if (next != null) {
                try { sink.accept(next); }
                catch (Exception ignored) { /* 下游（HUD / UI）出错不能拖垮节流线程 */ }
            }
        }
    }

    private T pollDueLocked() {
        if (pending.isEmpty()) return null;
        long now = clock.nanoTime();
        if (lastEmitNanos != Long.MIN_VALUE && now - lastEmitNanos < intervalNanos) return null;
        lastEmitNanos = now;
        T latest = pending.peekLast();
        dropped += Math.max(0, pending.size() - 1);
        pending.clear();
        return latest;
    }

    @Override public void close() {
        Thread thread;
        synchronized (lock) {
            closed = true;
            pending.clear();
            thread = worker;
            worker = null;
            lock.notifyAll();
        }
        if (thread != null && thread != Thread.currentThread()) thread.interrupt();
    }
}
