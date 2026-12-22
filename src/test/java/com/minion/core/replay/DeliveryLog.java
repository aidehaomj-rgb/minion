package com.minion.core.replay;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 测试侧客户端投递日志（DeliveryLog）：记录「计划动作 → 实际 socket 投递 → 客户端观察结果」。
 * <p>与 {@link BusinessWriteFixtureServer} 的 {@code server-access.log} 入口日志配对，可共同确认「未发出」：
 * 未发出对照在真正打开 socket 之前取消，因此只产生 {@link #OUTCOME_CANCELLED_BEFORE_SEND} 条目，
 * {@link #dispatchedCount(String)} 为 0，同时服务端 {@code getPostAttempts()} 也为 0。</p>
 */
public class DeliveryLog {

    public static final String OUTCOME_PLANNED = "PLANNED";
    public static final String OUTCOME_DISPATCHED = "DISPATCHED";
    public static final String OUTCOME_RECEIVED_OK = "RECEIVED_OK";
    public static final String OUTCOME_FAILED_UNKNOWN = "FAILED_UNKNOWN";
    public static final String OUTCOME_CANCELLED_BEFORE_SEND = "CANCELLED_BEFORE_SEND";

    public static final class Entry {
        private final String actionId;
        private final long taskRevision;
        private final long timestampMillis;
        private final String stage;
        private final String detail;

        Entry(String actionId, long taskRevision, long timestampMillis, String stage, String detail) {
            this.actionId = actionId;
            this.taskRevision = taskRevision;
            this.timestampMillis = timestampMillis;
            this.stage = stage;
            this.detail = detail == null ? "" : detail;
        }

        public String getActionId() { return actionId; }
        public long getTaskRevision() { return taskRevision; }
        public long getTimestampMillis() { return timestampMillis; }
        public String getStage() { return stage; }
        public String getDetail() { return detail; }
    }

    private final List<Entry> entries = Collections.synchronizedList(new ArrayList<Entry>());

    public void recordPlanned(String actionId, long taskRevision) {
        entries.add(new Entry(actionId, taskRevision, System.currentTimeMillis(), OUTCOME_PLANNED, "预记动作意图"));
    }

    /** 在真正向 socket 写出 POST 字节之前调用（客户端投递标记）。 */
    public void recordDispatched(String actionId, long taskRevision) {
        entries.add(new Entry(actionId, taskRevision, System.currentTimeMillis(), OUTCOME_DISPATCHED, "已发起 socket 投递"));
    }

    public void recordOutcome(String actionId, long taskRevision, String outcome, String detail) {
        entries.add(new Entry(actionId, taskRevision, System.currentTimeMillis(), outcome, detail));
    }

    public void recordCancelledBeforeSend(String actionId, long taskRevision, String reason) {
        entries.add(new Entry(actionId, taskRevision, System.currentTimeMillis(), OUTCOME_CANCELLED_BEFORE_SEND, reason));
    }

    /** 指定 actionId 实际发起 socket 投递的次数（不含未发出即取消的对照）。 */
    public int dispatchedCount(String actionId) {
        int n = 0;
        synchronized (entries) {
            for (Entry e : entries) {
                if (OUTCOME_DISPATCHED.equals(e.stage) && actionId != null && actionId.equals(e.actionId)) n++;
            }
        }
        return n;
    }

    public List<Entry> getEntries() {
        synchronized (entries) {
            return Collections.unmodifiableList(new ArrayList<Entry>(entries));
        }
    }

    public List<Entry> forAction(String actionId) {
        List<Entry> out = new ArrayList<Entry>();
        synchronized (entries) {
            for (Entry e : entries) {
                if (actionId == null ? e.actionId == null : actionId.equals(e.actionId)) out.add(e);
            }
        }
        return Collections.unmodifiableList(out);
    }
}
