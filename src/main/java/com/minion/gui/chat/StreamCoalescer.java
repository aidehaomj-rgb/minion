package com.minion.gui.chat;

import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.EventList.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 流式增量的合并闸门：模型吐字可能一秒几十上百段，界面每收到一段就把整段回答重新解析、重新排版一次
 * （实测 12K 字时一次约 10 毫秒的界面线程时间，还没算排版），几十段/秒界面就饱和了。
 * 这里保证两次刷新之间至少隔 {@code intervalNanos}，间隔内的增量先攒着，到点后合并成一个事件再交给界面。
 * 结束类事件（工具调用、回合结束等）到达时先把它前面的增量冲出去，顺序不变。纯逻辑，时钟可注入，便于测试。
 */
final class StreamCoalescer {

    static final long DEFAULT_INTERVAL_NANOS = 80_000_000L;

    /** 两个刷新之间至少隔多久；测试可以改成 0（每段立即上屏） */
    static volatile long viewIntervalNanos = DEFAULT_INTERVAL_NANOS;

    private final long intervalNanos;
    private final LongSupplier clock;
    private final List<Ev> buffered = new ArrayList<Ev>();
    private long lastFlushNanos;
    private boolean neverFlushed = true;
    private boolean timerArmed;

    StreamCoalescer(long intervalNanos, LongSupplier clock) {
        this.intervalNanos = intervalNanos;
        this.clock = clock;
    }

    static boolean isDelta(Kind kind) {
        return kind == Kind.CONTENT || kind == Kind.THINKING || kind == Kind.SUB_AGENT_DELTA;
    }

    /** 第一段到达就立刻上屏（首字延迟不受合并影响），之后的段按间隔合并。
     *  只说明“间隔够了”：前面还有攒着的增量时仍不能直通，见 {@link #offer} */
    private boolean due(long now) {
        return neverFlushed || now - lastFlushNanos >= intervalNanos;
    }

    /**
     * 交给界面一个事件。返回现在就该送到界面的事件（可能为空）；返回后用 {@link #timerNeeded()} 判断
     * 调用方是否需要安排一次到点刷新（每个间隔最多安排一次）。
     */
    List<Ev> offer(Ev e) {
        List<Ev> out = new ArrayList<Ev>();
        long now = clock.getAsLong();
        if (!isDelta(e.kind)) {
            if (!buffered.isEmpty()) out.addAll(drain(now));
            lastFlushNanos = now;
            neverFlushed = false;
            out.add(e);
            return out;
        }
        // 前面还有攒着没交出去的增量时不直通：定时器是按“第一段进缓冲的时刻 + 一个间隔”到点的，界面线程一忙它就迟到，
        // 这中间到的段如果直接交出去，就排到了前面那些段的前面（正文里的词组错位）。排到它们后面，等定时器一起交出去
        if (due(now) && buffered.isEmpty()) {
            out.add(e);
            lastFlushNanos = now;
            neverFlushed = false;
            return out;
        }
        buffered.add(e);
        if (!timerArmed) {
            timerArmed = true;
            timerNeeded = true;
        }
        return out;
    }

    private boolean timerNeeded;

    /** 上一次 {@link #offer} 之后是否需要（重新）安排一次到点刷新 */
    boolean timerNeeded() {
        boolean needed = timerNeeded;
        timerNeeded = false;
        return needed;
    }

    /** 到点：把攒下的增量合并后交出。没攒下任何东西返回空表 */
    List<Ev> flush() {
        return drain(clock.getAsLong());
    }

    /** 丢弃攒下的增量（视图解绑、切到历史页时用） */
    void reset() {
        buffered.clear();
        timerArmed = false;
        timerNeeded = false;
        neverFlushed = true;
    }

    boolean hasBuffered() { return !buffered.isEmpty(); }

    private List<Ev> drain(long now) {
        timerArmed = false;
        lastFlushNanos = now;
        neverFlushed = false;
        List<Ev> out = new ArrayList<Ev>();
        if (buffered.isEmpty()) return out;
        Ev merged = null;
        StringBuilder text = null;
        for (Ev e : buffered) {
            boolean same = merged != null && merged.kind == e.kind
                    && Objects.equals(merged.subAgentId, e.subAgentId) && Objects.equals(merged.data, e.data);
            if (!same) {
                if (merged != null) out.add(copy(merged, text.toString()));
                merged = e;
                text = new StringBuilder();
            }
            if (e.text != null) text.append(e.text);
        }
        if (merged != null) out.add(copy(merged, text.toString()));
        buffered.clear();
        return out;
    }

    private static Ev copy(Ev first, String text) {
        return new Ev(first.kind, text, first.data, first.subAgentId, first.toolCallId, first.at, first.control);
    }
}
