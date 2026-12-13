package com.minion.core.checkpoint;

import com.minion.core.agent.Session;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Production /rewind backed by the same tool checkpoints that recorded the actual writes. */
public final class MessageRewindService {
    public static final class Conflict {
        public String checkpointId;
        public String path;
        public String reason;
    }

    public static final class Result {
        public boolean ok;
        public String mode;
        public String targetMessageId;
        public int messagesBefore;
        public int messagesAfter;
        public int filesRestored;
        public int filesUnchanged;
        public int filesDeleted;
        public final List<Conflict> conflicts = new ArrayList<Conflict>();
        public final List<String> backupIds = new ArrayList<String>();
        public final List<String> notes = new ArrayList<String>();
    }

    private final CheckpointStore checkpoints;
    private final MessageCheckpointIndex index;

    public MessageRewindService(Path workDir, String sessionId) {
        this(TurnChanges.store(workDir, sessionId));
    }

    public MessageRewindService(CheckpointStore checkpoints) {
        this.checkpoints = checkpoints;
        this.index = new MessageCheckpointIndex(checkpoints.root());
    }

    /** Capture before the corresponding user event and before any tool from its turn. */
    public void capture(Message message) throws IOException {
        if (message != null && message.isUserInstruction()) index.capture(message.eventId, checkpoints);
    }

    /**
     * Code returns to immediately before the target user message; conversation keeps that message
     * and removes later messages. For both, every file is preflighted and restored before the
     * durable conversation replacement is written. A code conflict never truncates conversation.
     */
    public Result rewind(Session session, String eventId, String mode, SessionStore sessions) throws IOException {
        Result result = new Result();
        result.mode = mode;
        result.targetMessageId = eventId;
        result.messagesBefore = session.messages == null ? 0 : session.messages.size();
        result.messagesAfter = result.messagesBefore;
        if (!("code".equals(mode) || "conversation".equals(mode) || "both".equals(mode) || "summarize".equals(mode)))
            throw new IllegalArgumentException("mode 只支持 code/conversation/both/summarize");
        int target = targetIndex(session, eventId);
        if (target < 0) {
            result.notes.add("会话内未找到目标用户消息 eventId，未做任何改动");
            return result;
        }

        boolean restoreCode = "code".equals(mode) || "both".equals(mode);
        CheckpointStore.RestoreBatchResult restored = null;
        if (restoreCode) {
            Long highWater = index.highWater(eventId);
            if (highWater == null) {
                result.notes.add("该消息没有持久检查点水位（旧消息或跟踪当时关闭），已拒绝猜测代码恢复范围");
                return result;
            }
            long prunedThrough = checkpoints.prunedThrough();
            if (prunedThrough > highWater) {
                result.notes.add("该回退点之后的部分检查点已因保留上限淘汰，代码历史不完整；未做任何改动");
                return result;
            }
            Map<String, CheckpointStore.Entry> earliest = new LinkedHashMap<String, CheckpointStore.Entry>();
            List<CheckpointStore.Entry> entries = checkpoints.list(Integer.MAX_VALUE);
            entries.sort((a, b) -> Long.compare(a.createdAt, b.createdAt));
            for (CheckpointStore.Entry entry : entries)
                if (entry != null && entry.target != null && entry.createdAt > highWater
                        && !earliest.containsKey(entry.target)) earliest.put(entry.target, entry);
            List<String> anchors = new ArrayList<String>();
            for (CheckpointStore.Entry entry : earliest.values()) {
                String reason = checkpoints.preflightSingle(entry.id);
                if (reason == null) anchors.add(entry.id);
                else {
                    Conflict conflict = new Conflict();
                    conflict.checkpointId = entry.id;
                    conflict.path = entry.target;
                    conflict.reason = reason;
                    result.conflicts.add(conflict);
                }
            }
            if (!result.conflicts.isEmpty()) {
                result.notes.add("发现 " + result.conflicts.size() + " 个冲突/损坏文件；所有文件和对话均未改动");
                return result;
            }
            if (!anchors.isEmpty()) restored = checkpoints.restoreAnchors(anchors);
            if (restored != null) {
                result.filesRestored = restored.restored;
                result.filesUnchanged = restored.unchanged;
                result.filesDeleted = restored.deleted;
                result.backupIds.addAll(restored.backupIds);
            }
            result.notes.add(earliest.isEmpty()
                    ? "该消息之后没有已登记的受检文件修改，代码无需恢复"
                    : "代码已回到该用户消息执行前；恢复前备份ID: " + result.backupIds);
            result.notes.add("覆盖范围限于带检查点的文件工具和子Agent合并；任意Shell/外部写入不能保证恢复");
        }

        if ("conversation".equals(mode) || "both".equals(mode) || "summarize".equals(mode)) {
            List<Message> after = new ArrayList<Message>(session.messages.subList(0, target + 1));
            // There is no reliable per-message control-plane history. Fail closed rather than
            // carrying completion, evidence, children or pause codes from the removed future.
            // QA answers are explicitly session-scoped and remain useful after a rewind.
            com.minion.core.agent.TaskState previousTaskState = session.taskState;
            com.minion.core.agent.TaskState rewoundTaskState = new com.minion.core.agent.TaskState();
            if (previousTaskState != null) rewoundTaskState.qaLedger = previousTaskState.qaLedger;
            // WP20 §9.3：清单同样是执行状态——被移除那段对话里登记的清单项不能留成当前计划（原地清空，工具手里的引用不变）
            com.minion.core.agent.TodoList previousTodos = session.todos == null ? null : session.todos.detachedCopy();
            session.taskState = rewoundTaskState;
            // 先只改内存、不发事件：写前日志成功之后才通知界面（失败就原样恢复，界面不会看到「已清空」的中间状态）
            if (session.todos != null) session.todos.clear(false);
            if (sessions != null) {
                try {
                    // Journal first: save() alone would replay the removed tail on the next load.
                    // compact also snapshots taskState and the todo list, so the resets above must precede this write.
                    // 对话和清单在同一条 compact 事件里回退（WP20 §9.3），不分两次写
                    sessions.recordCompactionTransition(session, after);
                } catch (IOException persistenceFailure) {
                    session.taskState = previousTaskState;
                    if (session.todos != null && previousTodos != null) session.todos.adopt(previousTodos);
                    if (restored != null && !restored.backupIds.isEmpty()) {
                        try {
                            checkpoints.restoreAnchors(restored.backupIds);
                            persistenceFailure.addSuppressed(new IOException("代码已用恢复前备份回滚，代码、对话和任务状态均保持原状"));
                        } catch (IOException rollbackFailure) {
                            persistenceFailure.addSuppressed(new IOException("对话日志写入失败且代码回滚失败，请立即按备份ID人工恢复: "
                                    + restored.backupIds + "；原因: " + rollbackFailure.getMessage(), rollbackFailure));
                        }
                    }
                    throw persistenceFailure;
                }
            }
            session.messages = after;
            result.messagesAfter = after.size();
            if (session.readState != null) session.readState.contextLedger().invalidateAll();
            if (session.todos != null && previousTodos != null && !previousTodos.items.isEmpty()) session.todos.publishCurrent("clear");
            result.notes.add("summarize".equals(mode)
                    ? "对话已截断到目标消息（当前版本未调用模型生成摘要，不把它冒称为语义压缩）"
                    : "对话已回退到目标消息（保留目标消息；原事件仍保留在审计日志中）");
            result.notes.add("任务执行状态已重置，不沿用被移除消息之后的完成状态、证据、子Agent或暂停码；会话级已答问题台账保留");
            result.notes.add("任务清单已清空：被移除那段对话里登记的清单项不再当作当前计划；此前的清单仍留在会话写前日志里可供核对");
        }
        result.ok = true;
        return result;
    }

    private static int targetIndex(Session session, String eventId) {
        if (session.messages == null || eventId == null) return -1;
        for (int i = session.messages.size() - 1; i >= 0; i--) {
            Message message = session.messages.get(i);
            if (eventId.equals(message.eventId)) return message.isUserInstruction() ? i : -1;
        }
        return -1;
    }
}
