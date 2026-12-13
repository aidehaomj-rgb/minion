package com.minion.core.agent;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * WP20 §9.4：任务面板事件。只在清单内容或对账状态真的变了才发；只通知界面 / 宿主，不触发模型轮。
 * 不可变：字段在发布时由 {@link TaskBoardEventBus} 盖上会话 ID 与板面版本。
 */
public final class TaskBoardEvent {

    /** 清单内容变了（listVersion 已递增） */
    public static final String TODO_UPDATED = "todo_updated";
    /** 只是对账状态变了：用户引导到达、修订推进、清单被新修订取代——业务状态没有改 */
    public static final String RECONCILIATION = "reconciliation";

    public final String sessionId;
    public final String taskId;
    /** 事件所属的任务修订 */
    public final long revision;
    /** 清单版本：内容没变就不递增 */
    public final long listVersion;
    /** 板面版本：整个进程内每发布一个事件递增、不回退（会话重新装载之后也不回退）。迟到的、重复的事件据此丢弃 */
    public final long boardVersion;
    public final String kind;
    public final String reconciliationState;
    public final String updateReason;
    public final String summary;
    /** 这次变了什么（给人看的一行一条；SDK 宿主用它，不用解析渲染文本） */
    public final List<String> changeSet;
    /** 事件发出时的当前项（只读副本；历史项不在其中） */
    public final List<TodoList.TodoItem> items;
    /** 事件发出时的权威快照，与上面的 listVersion 同版（和 TodoRead、/tasks、界面读到的同一份结构） */
    public final JsonObject snapshot;

    TaskBoardEvent(String sessionId, String taskId, long revision, long listVersion, long boardVersion, String kind,
                   String reconciliationState, String updateReason, String summary, List<String> changeSet,
                   List<TodoList.TodoItem> items, JsonObject snapshot) {
        this.sessionId = sessionId; this.taskId = taskId; this.revision = revision; this.listVersion = listVersion;
        this.boardVersion = boardVersion; this.kind = kind; this.reconciliationState = reconciliationState;
        this.updateReason = updateReason; this.summary = summary;
        this.changeSet = Collections.unmodifiableList(new ArrayList<String>(changeSet));
        List<TodoList.TodoItem> copies = new ArrayList<TodoList.TodoItem>();
        for (TodoList.TodoItem item : items) if (item != null) copies.add(item.copy());
        this.items = Collections.unmodifiableList(copies);
        this.snapshot = snapshot == null ? new JsonObject() : snapshot.deepCopy();
    }

    /** 发布前的事件（还没有会话 ID 和板面版本，由总线补） */
    static TaskBoardEvent unstamped(String taskId, long revision, long listVersion, String kind, String reconciliationState,
                                    String updateReason, String summary, List<String> changeSet,
                                    List<TodoList.TodoItem> items, JsonObject snapshot) {
        return published(null, taskId, revision, listVersion, 0L, kind, reconciliationState, updateReason, summary,
                changeSet, items, snapshot);
    }

    /** 字段齐全的事件（会话 ID 与板面版本已盖好）：总线发布时用，SDK 适配层 / 测试也可以直接构造 */
    public static TaskBoardEvent published(String sessionId, String taskId, long revision, long listVersion, long boardVersion,
                                           String kind, String reconciliationState, String updateReason, String summary,
                                           List<String> changeSet, List<TodoList.TodoItem> items, JsonObject snapshot) {
        return new TaskBoardEvent(sessionId, taskId, revision, listVersion, boardVersion, kind, reconciliationState, updateReason,
                summary, changeSet, items, snapshot);
    }

    TaskBoardEvent stamped(String sessionId, long boardVersion) {
        return published(sessionId, taskId, revision, listVersion, boardVersion, kind, reconciliationState,
                updateReason, summary, changeSet, items, snapshot);
    }

    @Override public String toString() {
        return kind + " task=" + taskId + " revision=" + revision + " listVersion=" + listVersion
                + " boardVersion=" + boardVersion + " state=" + reconciliationState + " changes=" + changeSet;
    }
}
