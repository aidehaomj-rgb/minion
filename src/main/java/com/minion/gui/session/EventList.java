package com.minion.gui.session;

import com.minion.core.agent.SteeringReceipt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话 UI 事件流：会话激活时事件直通监听器（FX 线程包装由监听器负责），
 * 未激活（切到其他会话/工作空间）时只入缓冲；切换回来 setActive(true) 重放全部存量。
 * 纯逻辑、无 JavaFX 依赖，可单测。
 */
public class EventList {

    public enum Kind {
        USER_MESSAGE, USER_SUPPLEMENT, THINKING, CONTENT, TOOL_CALL, TOOL_OUTPUT, TOOL_RESULT, RESPONSE_END,
        SUB_AGENT_START, SUB_AGENT_DELTA, SUB_AGENT_DONE, STATS, SYSTEM, ERROR, WARNING, ARTIFACT,
        STEERING_UPDATE, ARTIFACT_ARCHIVE
    }

    public static class Ev {
        public final Kind kind;
        public final String text;
        public final Object data;
        public final String subAgentId;
        /** 工具调用的稳定 ID：TOOL_CALL 与它的 TOOL_RESULT 相同（主 agent 只读并行批次可能乱序返回）；
         *  旧事件与不带 ID 的来源为 null。 */
        public final String toolCallId;
        /** 事件到达时间（毫秒）：计算工具耗时与执行过程总时长用；重放历史时取重放时刻 */
        public final long at;
        /** true=内核控制消息（技能激活提示、后台子Agent返回通知等），不是用户输入；重放历史时标记 */
        public final boolean control;

        public Ev(Kind kind, String text, Object data) {
            this(kind, text, data, null);
        }
        public Ev(Kind kind, String text, Object data, String subAgentId) {
            this(kind, text, data, subAgentId, null);
        }
        public Ev(Kind kind, String text, Object data, String subAgentId, String toolCallId) {
            this(kind, text, data, subAgentId, toolCallId, System.currentTimeMillis(), false);
        }
        public Ev(Kind kind, String text, Object data, String subAgentId, String toolCallId,
                 long at, boolean control) {
            this.kind = kind;
            this.text = text;
            this.data = data;
            this.subAgentId = subAgentId;
            this.toolCallId = toolCallId;
            this.at = at;
            this.control = control;
        }
    }

    public interface Listener {
        void onEvent(Ev e);
    }

    private final List<Ev> events = new ArrayList<Ev>();
    /** 状态索引独立于分页；原引导正文及所有原始事件仍保留，不按 token 扫描历史。 */
    private final Map<String, SteeringReceipt> steeringReceipts = new HashMap<String, SteeringReceipt>();
    private volatile boolean active = false;
    private volatile Listener listener;
    /** 事件缓冲上限：超限后一次裁掉最旧 20%，防超长会话的流式 delta 永久驻留内存。
     *  被裁事件不再可分页回看（会话 JSON 落盘仍完整，模型上下文不受影响）；
     *  ChatView 持有的旧游标对越界值由 rebindRecent/pageBefore 自动钳制，优雅降级。 */
    private static final int MAX_BUFFER_EVENTS = 20000;

    /** 激活：重放存量后直通；去激活：listener 置空，事件只入缓冲 */
    public synchronized void setActive(boolean active, Listener listener) {
        this.active = active;
        this.listener = active ? listener : null;
        if (active && listener != null) {
            for (Ev e : events) listener.onEvent(e);
        }
    }

    /**
     * 增量重放 + 注册直通（原子）：锁内快照 [from, size) 并设 active/listener。
     * 拆两步有竞态——先取尾部快照后注册，间隙 add 的事件会丢（进缓冲但 listener 未注册）；
     * 先注册后取快照，间隙 add 的事件重复（既入缓冲又直通）。锁内一步完成两者，add 同锁互斥。
     * 返回 [from, size) 的副本，调用方锁外渲染（新增直通事件经 runLater 入队，顺序由 FX 队列 FIFO 保证）。
     */
    public synchronized List<Ev> rebind(Listener listener, int from) {
        this.active = true;
        this.listener = listener;
        int n = events.size();
        if (from >= n) return new ArrayList<Ev>();
        return new ArrayList<Ev>(events.subList(Math.max(0, from), n));
    }

    /**
     * 聊天视图只显示最近的事件。限制首次/重绑重放量，避免长会话一次创建成千上万个
     * JavaFX TextArea；完整事件和会话消息仍保留，模型上下文不受影响。
     * 快照、游标和直通监听器在同一把锁下确定，避免重绑间隙丢失或重复事件。
     */
    public synchronized Replay rebindRecent(Listener listener, int from, int maxEvents, int maxChars) {
        int end = events.size();
        int requested = Math.min(end, Math.max(0, from));
        int start = Math.max(requested, end - Math.max(1, maxEvents));
        long chars = 0;
        for (int i = end - 1; i >= start; i--) {
            Ev e = events.get(i);
            long cost = (e.text == null ? 0 : e.text.length())
                    + (e.data == null ? 0 : e.data.toString().length());
            if (i < end - 1 && chars + cost > Math.max(1, maxChars)) {
                start = i + 1;
                break;
            }
            chars += cost;
        }
        this.active = true;
        this.listener = listener;
        return new Replay(new ArrayList<Ev>(events.subList(start, end)), end, start - requested);
    }

    public static class Replay {
        public final List<Ev> events;
        public final int nextIndex;
        public final int skipped;

        Replay(List<Ev> events, int nextIndex, int skipped) {
            this.events = events;
            this.nextIndex = nextIndex;
            this.skipped = skipped;
        }
    }

    public synchronized void add(Ev e) {
        // Live tool output is volatile telemetry, not conversation history. It is useful only
        // while this view is active; retaining it would evict real messages from replay.
        if (e.kind == Kind.TOOL_OUTPUT) {
            if (active && listener != null) listener.onEvent(e);
            return;
        }
        if (isSteering(e)) {
            SteeringReceipt receipt = ((SteeringReceipt) e.data).copy();
            e = new Ev(e.kind, e.text, receipt, e.subAgentId);
            SteeringReceipt previous = steeringReceipts.get(receipt.id);
            if (previous == null || !olderReceipt(receipt, previous)) steeringReceipts.put(receipt.id, receipt.copy());
        }
        events.add(e);
        if (events.size() > MAX_BUFFER_EVENTS) {
            // 裁头留尾：尾部是活跃流，头部最旧；整批清除摊薄开销，避免每次 add 都裁
            events.subList(0, events.size() - MAX_BUFFER_EVENTS * 4 / 5).clear();
        }
        if (active && listener != null) listener.onEvent(e);
    }

    /** 返回隔离副本；旧页上的原引导行也可按 ID 取得最新回执。 */
    public synchronized SteeringReceipt steeringReceipt(String id) {
        SteeringReceipt receipt = steeringReceipts.get(id);
        return receipt == null ? null : receipt.copy();
    }

    static boolean olderReceipt(SteeringReceipt incoming, SteeringReceipt previous) {
        return incoming.updatedAt > 0 && previous.updatedAt > 0 && incoming.updatedAt < previous.updatedAt;
    }

    private static boolean isSteering(Ev e) {
        if (e.subAgentId != null || !(e.data instanceof SteeringReceipt)
                || (e.kind != Kind.USER_SUPPLEMENT && e.kind != Kind.STEERING_UPDATE)) return false;
        String id = ((SteeringReceipt) e.data).id;
        return id != null && !id.trim().isEmpty();
    }

    private Ev withLatestSteering(Ev e) {
        if (!isSteering(e)) return e;
        SteeringReceipt latest = steeringReceipts.get(((SteeringReceipt) e.data).id);
        return new Ev(e.kind, e.text, (latest == null ? (SteeringReceipt) e.data : latest).copy(), e.subAgentId);
    }

    /** Page boundaries never split a contiguous thinking/content stream into token fragments. */
    public synchronized Page pageBefore(int before, int limit) {
        int end = Math.min(Math.max(0, before), events.size());
        int start = end;
        List<Ev> result = new ArrayList<Ev>();
        int visible = 0;
        while (start > 0 && visible < Math.max(1, limit)) {
            int last = start - 1;
            Ev e = events.get(last);
            if (transparent(e)) { start--; continue; }
            int first = last;
            boolean stream = e.kind == Kind.CONTENT || e.kind == Kind.THINKING
                    || e.kind == Kind.SUB_AGENT_DELTA;
            if (stream) {
                while (first > 0 && (events.get(first - 1).kind == Kind.STEERING_UPDATE
                        || (java.util.Objects.equals(events.get(first - 1).subAgentId,e.subAgentId)
                        && (events.get(first - 1).kind == e.kind || emptyDelta(events.get(first - 1)))))) first--;
                StringBuilder text = new StringBuilder();
                for (int i = first; i <= last; i++) {
                    if (events.get(i).kind == e.kind && events.get(i).text != null) text.append(events.get(i).text);
                }
                result.add(0, new Ev(e.kind, text.toString(), e.data,e.subAgentId));
            } else result.add(0, withLatestSteering(e));
            // 结束标记只维护流边界，不占用一条可见内容的预算。
            if (e.kind != Kind.RESPONSE_END) visible++;
            start = first;
        }
        return new Page(result, start, end);
    }

    private static boolean emptyDelta(Ev e) {
        return (e.kind == Kind.CONTENT || e.kind == Kind.THINKING || e.kind == Kind.SUB_AGENT_DELTA)
                && (e.text == null || e.text.isEmpty());
    }

    private static boolean transparent(Ev e) {
        // 纯状态事件不占可见条数，也不把 CONTENT/THINKING 拆成多个历史段。
        return e.kind == Kind.STEERING_UPDATE || e.kind == Kind.TOOL_OUTPUT || emptyDelta(e);
    }

    public static class Page {
        public final List<Ev> events;
        public final int start, end;
        Page(List<Ev> events, int start, int end) {
            this.events = events;
            this.start = start;
            this.end = end;
        }
    }

    public synchronized List<Ev> snapshot() { return new ArrayList<Ev>(events); }

    /** Index of the newest visible user/assistant event containing the normalized text. */
    public synchronized int indexOfVisibleText(String query) {
        String needle = normalize(query);
        if (needle.isEmpty()) return -1;
        for (int i = events.size() - 1; i >= 0; i--) {
            Ev event = events.get(i);
            if (event.kind != Kind.USER_MESSAGE && event.kind != Kind.USER_SUPPLEMENT
                    && event.kind != Kind.CONTENT) continue;
            if (normalize(event.text).contains(needle)) return i;
        }
        return -1;
    }

    private static String normalize(String text) {
        return text == null ? "" : java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    public synchronized void clear() { events.clear(); steeringReceipts.clear(); }

    public synchronized int size() { return events.size(); }
}
