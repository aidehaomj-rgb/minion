package com.minion.core.tools.browser;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 正在跑的批量作业（内网浏览器方案 BR17）：整个 minion 同一时间只跑一个——所有浏览器调用本来就共用一个会话、一个页签，
 * 两批一起跑只会互相抢。这里只是「哪一个在跑、要不要停」的登记处；断点在 {@link BrowserBatchState} 的文件里。
 */
final class BrowserBatches {
    /** 在跑的那一个 */
    static final class Running {
        final String id;
        final long startedAt = System.currentTimeMillis();
        volatile Thread thread;
        /** 要它停 = true（批量线程每行之前、每行等待之中都会看） */
        volatile boolean cancel;

        Running(String id) { this.id = id; }
    }

    private static final AtomicReference<Running> CURRENT = new AtomicReference<Running>();

    private BrowserBatches() { }

    /** 开跑：已经有一个在跑就返回 null */
    static Running begin(String id) {
        Running running = new Running(id);
        return CURRENT.compareAndSet(null, running) ? running : null;
    }

    static void end(Running running) { CURRENT.compareAndSet(running, null); }

    static Running current() { return CURRENT.get(); }

    /** 这个 id 的批次在跑就返回它的登记，否则 null */
    static Running get(String id) {
        Running running = CURRENT.get();
        return running != null && running.id.equals(id) ? running : null;
    }

    /** 要一个批次停下。返回 false = 它不在跑（已经结束，或者从来没有） */
    static boolean stop(String id) {
        Running running = get(id);
        if (running == null) return false;
        running.cancel = true;
        return true;
    }
}
