package com.minion.core.llm;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;

/**
 * 模型切换账本：本会话里每一次自动换模型（额度不足降级、任务级路由）记一条，线程安全、有界。
 * 每个会话最多保留最近 {@link #CAPACITY} 条，淘汰最旧的；总次数单独计数、不随淘汰减少。
 * 只做记录，不参与任何切换判定。
 */
public final class HandoffLedger {
    public static final int CAPACITY = 100;
    public static final String REASON_QUOTA = "quota";
    public static final String REASON_ROUTING = "routing";

    /** 一条切换记录。任务状态与子任务数是切换那一刻的只读快照；会话里没有任务时任务状态为 null、计数为 0 */
    public static final class Entry {
        public final int index;
        public final long time;
        public final String fromModel;
        public final String toModel;
        /** {@link #REASON_QUOTA} / {@link #REASON_ROUTING} */
        public final String reason;
        public final int httpCode;
        public final String rootTaskId;
        public final String taskStatus;
        public final int childTasks;
        public final int childDone;

        Entry(int index, long time, String fromModel, String toModel, String reason, int httpCode,
              String rootTaskId, String taskStatus, int childTasks, int childDone) {
            this.index = index;
            this.time = time;
            this.fromModel = fromModel;
            this.toModel = toModel;
            this.reason = reason;
            this.httpCode = httpCode;
            this.rootTaskId = rootTaskId;
            this.taskStatus = taskStatus;
            this.childTasks = childTasks;
            this.childDone = childDone;
        }

        @Override public String toString() {
            return "#" + index + " " + fromModel + " -> " + toModel + " (" + reason + ", http=" + httpCode + ")";
        }
    }

    /** 账本某一刻的只读副本：条目按追加顺序，不可修改 */
    public static final class Snapshot {
        private final List<Entry> entries;
        private final int total;
        Snapshot(List<Entry> entries, int total) {
            this.entries = Collections.unmodifiableList(new ArrayList<Entry>(entries));
            this.total = total;
        }
        public List<Entry> entries() { return entries; }
        /** 账本建立以来切换的总次数（含已被淘汰的条目） */
        public int total() { return total; }
    }

    private final LinkedList<Entry> entries = new LinkedList<Entry>();
    private int total;

    /** 追加一条记录，返回这条记录 */
    public synchronized Entry record(String fromModel, String toModel, String reason, int httpCode,
                                     String taskId, String taskStatus, int childTasks, int childDone) {
        total++;
        Entry entry = new Entry(total, System.currentTimeMillis(), fromModel, toModel, reason, httpCode,
                taskId, taskStatus, childTasks, childDone);
        entries.addLast(entry);
        while (entries.size() > CAPACITY) entries.removeFirst();
        return entry;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(entries, total);
    }

    /** 给用户看的中文摘要：每条一行「序号 时间 原模型 → 新模型 原因 HTTP 任务状态 子任务」 */
    public String renderSummary() {
        Snapshot snapshot = snapshot();
        if (snapshot.entries.isEmpty()) return "模型切换记录：无（本会话还没有自动换过模型）";
        SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss");
        StringBuilder out = new StringBuilder("模型切换记录：共 ").append(snapshot.total).append(" 次，保留最近 ")
                .append(snapshot.entries.size()).append(" 条");
        for (Entry entry : snapshot.entries) {
            out.append("\n#").append(entry.index).append(' ').append(clock.format(new Date(entry.time)))
                    .append(' ').append(entry.fromModel).append(" → ").append(entry.toModel)
                    .append("  原因=").append(reasonText(entry.reason))
                    .append("  HTTP=").append(entry.httpCode);
            out.append("  任务状态=").append(entry.taskStatus == null ? "无任务" : entry.taskStatus);
            if (entry.childTasks > 0) out.append("  子任务完成=").append(entry.childDone).append('/').append(entry.childTasks);
            else out.append("  子任务完成=0/0（当时没有子任务）");
        }
        return out.toString();
    }

    public static String reasonText(String reason) {
        if (REASON_QUOTA.equals(reason)) return "额度不足";
        if (REASON_ROUTING.equals(reason)) return "任务路由";
        return reason == null ? "未知" : reason;
    }
}
