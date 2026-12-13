package com.minion.core.checkpoint;

import com.minion.core.agent.Session;
import com.minion.core.llm.Message;
import com.minion.core.storage.SessionStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.Assert.*;

public class MessageRewindServiceTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path work;
    private CheckpointStore store;
    private MessageRewindService service;
    private Session session;

    private void setup() throws Exception {
        work = tmp.newFolder("workspace").toPath();
        store = new CheckpointStore(work, work.resolve(".minion/checkpoints/s1"));
        service = new MessageRewindService(store);
        session = Session.create(work.toString(), "model");
        session.id = "s1";
    }

    private Message user(String text) {
        Message message = Message.realUser(text);
        session.messages.add(message);
        return message;
    }

    private CheckpointStore.Entry write(Path file, byte[] content, String action) throws Exception {
        CheckpointStore.Entry entry = store.create(file, action);
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.write(file, content);
        store.seal(entry);
        return entry;
    }

    private CheckpointStore.Entry write(Path file, String text) throws Exception {
        return write(file, text.getBytes(StandardCharsets.UTF_8), "Write");
    }

    private static String text(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void normalAgentEditsAreNotConflictsAndBothReturnsToBeforeTargetMessage() throws Exception {
        setup();
        Path file = work.resolve("a.txt");
        Files.write(file, "v0".getBytes(StandardCharsets.UTF_8));
        Message first = user("first");
        service.capture(first);
        write(file, "v1");
        session.messages.add(Message.user("tool receipt"));
        Message second = user("second");
        service.capture(second);
        write(file, "v2");
        session.messages.add(Message.assistant("done"));

        MessageRewindService.Result result = service.rewind(session, first.eventId, "both", null);
        assertTrue(result.notes.toString(), result.ok);
        assertTrue(result.conflicts.isEmpty());
        assertEquals("v0", text(file));
        assertEquals(1, session.messages.size());
        assertEquals(first.eventId, session.messages.get(0).eventId);
        assertEquals(1, result.backupIds.size());
    }

    // ---- WP20 §9.3 / §9.6 第 6 条：回退对话时清单随任务状态一起重置，不把被移除那段对话的清单留在当前 ----

    @Test public void conversationRewindClearsTheTodoListRegisteredAfterTheTargetMessage() throws Exception {
        setup();
        Message target = user("target");
        session.todos.replace(Arrays.asList(new com.minion.core.agent.TodoList.TodoItem("目标之后才登记的项", false)));
        session.messages.add(Message.assistant("later"));
        long listVersion = session.todos.listVersion();

        MessageRewindService.Result result = service.rewind(session, target.eventId, "conversation", null);

        assertTrue(result.ok);
        assertEquals(1, session.messages.size());
        assertEquals("清单随任务状态一起重置", 0, session.todos.items.size());
        assertTrue(result.notes.toString(), result.notes.toString().contains("任务清单已清空"));
        assertEquals("内容变了（清空），清单版本照常递增：宿主不会把清空后的清单当成之前那一份", listVersion + 1,
                session.todos.listVersion());
    }

    @Test public void codeOnlyRewindLeavesTheTodoListAlone() throws Exception {
        setup();
        Message target = user("target");
        session.todos.replace(Arrays.asList(new com.minion.core.agent.TodoList.TodoItem("仍在进行的项", false)));
        service.rewind(session, target.eventId, "code", null);
        assertEquals("只回退代码：对话和清单都不动", 1, session.todos.items.size());
    }

    @Test public void rewindSurvivesRestartWithoutBringingTheRemovedTodoListBack() throws Exception {
        setup();
        SessionStore store = new SessionStore(tmp.newFolder("sessions").toPath());
        Message target = user("target");
        session.todos.replace(Arrays.asList(new com.minion.core.agent.TodoList.TodoItem("目标之后才登记的项", true)));
        session.messages.add(Message.assistant("later"));
        store.save(session);                       // 带这份清单的会话快照

        assertTrue(service.rewind(session, target.eventId, "conversation", store).ok);

        Session reloaded = store.load(session.id);
        assertEquals(1, reloaded.messages.size());
        assertEquals("重启后不会把被移除那段对话的清单读回来", 0, reloaded.todos.items.size());
    }

    @Test public void aFailedJournalWriteLeavesTheTodoListUntouched() throws Exception {
        setup();
        Message target = user("target");
        session.todos.replace(Arrays.asList(new com.minion.core.agent.TodoList.TodoItem("登记过的项", true)));
        session.messages.add(Message.assistant("later"));
        long listVersion = session.todos.listVersion();
        SessionStore failing = new SessionStore(tmp.newFolder("sessions").toPath()) {
            @Override public void recordCompactionTransition(Session s, java.util.List<Message> after) throws IOException {
                throw new IOException("日志写不进去");
            }
        };
        try {
            service.rewind(session, target.eventId, "conversation", failing);
            fail("日志写不进去应该抛出来");
        } catch (IOException expected) {
            assertEquals("对话没被截断", 2, session.messages.size());
            assertEquals("清单原样恢复（还是原地那一份）", 1, session.todos.items.size());
            assertTrue(session.todos.items.get(0).done);
            assertEquals("清单版本也回到修改前（这次清空没人看见过）", listVersion, session.todos.listVersion());
        }
    }

    @Test public void oneExternalConflictPreventsEveryFileAndConversationFromChanging() throws Exception {
        setup();
        Path a = work.resolve("a.txt"), b = work.resolve("b.txt");
        Files.write(a, "a0".getBytes(StandardCharsets.UTF_8));
        Files.write(b, "b0".getBytes(StandardCharsets.UTF_8));
        Message target = user("target");
        service.capture(target);
        write(a, "a1");
        write(b, "b1");
        session.messages.add(Message.assistant("later"));
        Files.write(b, "external".getBytes(StandardCharsets.UTF_8));

        MessageRewindService.Result result = service.rewind(session, target.eventId, "both", null);
        assertFalse(result.ok);
        assertEquals(1, result.conflicts.size());
        assertEquals(b.toString(), result.conflicts.get(0).path);
        assertEquals("a1", text(a));
        assertEquals("external", text(b));
        assertEquals(2, session.messages.size());
    }

    @Test public void createdBinaryAndChildMergedFilesUseTheSameRestoreChain() throws Exception {
        setup();
        byte[] original = new byte[] {0, 1, 2, 3};
        Path binary = work.resolve("image.bin"), created = work.resolve("created.txt");
        Files.write(binary, original);
        Message target = user("target");
        service.capture(target);
        write(binary, new byte[] {9, 0, 8}, "child-merge");
        write(created, "new".getBytes(StandardCharsets.UTF_8), "child-merge");
        session.messages.add(Message.assistant("later"));

        MessageRewindService.Result result = service.rewind(session, target.eventId, "code", null);
        assertTrue(result.notes.toString(), result.ok);
        assertArrayEquals(original, Files.readAllBytes(binary));
        assertFalse(Files.exists(created));
        assertEquals(1, result.filesRestored);
        assertEquals(1, result.filesDeleted);
        assertEquals(2, session.messages.size());
    }

    @Test public void durableConversationReplacementSurvivesReload() throws Exception {
        setup();
        Message target = user("keep");
        service.capture(target);
        session.messages.add(Message.assistant("remove"));
        SessionStore sessions = new SessionStore(tmp.newFolder("sessions").toPath());
        sessions.save(session);

        MessageRewindService.Result result = service.rewind(session, target.eventId, "conversation", sessions);
        assertTrue(result.ok);
        sessions.save(session);
        Session reloaded = sessions.load(session.id);
        assertEquals(1, reloaded.messages.size());
        assertEquals(target.eventId, reloaded.messages.get(0).eventId);
    }

    @Test public void journalFailureRollsRestoredCodeForwardAndKeepsConversation() throws Exception {
        setup();
        Path file = work.resolve("a.txt");
        Files.write(file, "v0".getBytes(StandardCharsets.UTF_8));
        Message target = user("target");
        service.capture(target);
        write(file, "v1");
        session.messages.add(Message.assistant("later"));
        session.taskState.id = "future-task";
        session.taskState.objective = "future objective";
        session.taskState.status = "completed";
        session.taskState.pauseCode = "round_limit";
        com.minion.core.agent.TaskState originalTaskState = session.taskState;
        SessionStore broken = new SessionStore(tmp.newFolder("broken-sessions").toPath()) {
            @Override public void recordCompactionTransition(Session s, java.util.List<Message> after) throws IOException {
                throw new IOException("injected journal failure");
            }
        };
        try {
            service.rewind(session, target.eventId, "both", broken);
            fail("journal failure must not report success");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("injected"));
        }
        assertEquals("v1", text(file));
        assertEquals(2, session.messages.size());
        assertSame("日志失败必须恢复完整的原任务对象", originalTaskState, session.taskState);
        assertEquals("completed", session.taskState.status);
        assertEquals("round_limit", session.taskState.pauseCode);
    }

    @Test public void conversationRewindClearsFutureTaskStateButKeepsSessionQaAfterReload() throws Exception {
        setup();
        Message target = user("keep");
        service.capture(target);
        session.taskState.begin("future objective", true);
        session.taskState.latestUserEventId = "removed-event";
        session.taskState.recordEvidence("root", "Write", true, "future write", null);
        session.taskState.startChild("future child");
        session.taskState.recordQa("内网地址是什么？", "http://llm.internal", "question-1");
        session.taskState.finish(false, "future pause", "round_limit");
        session.messages.add(Message.assistant("remove"));
        SessionStore sessions = new SessionStore(tmp.newFolder("rewound-task-sessions").toPath());
        sessions.save(session);

        MessageRewindService.Result result = service.rewind(session, target.eventId, "conversation", sessions);
        assertTrue(result.notes.toString(), result.ok);
        assertNull(session.taskState.objective);
        assertEquals("idle", session.taskState.status);
        assertNull(session.taskState.pauseCode);
        assertTrue(session.taskState.evidence.isEmpty());
        assertTrue(session.taskState.children.isEmpty());
        assertEquals("http://llm.internal", session.taskState.findAnswered("内网地址是什么？").answer);

        Session reloaded = sessions.load(session.id);
        assertEquals(1, reloaded.messages.size());
        assertNull("compact 事件不得恢复被移除未来的任务", reloaded.taskState.objective);
        assertEquals("idle", reloaded.taskState.status);
        assertTrue(reloaded.taskState.evidence.isEmpty());
        assertTrue(reloaded.taskState.children.isEmpty());
        assertEquals("http://llm.internal", reloaded.taskState.findAnswered("内网地址是什么？").answer);
    }

    @Test public void checkpointOrderAndWatermarksSurviveStoreRecreation() throws Exception {
        setup();
        Path file = work.resolve("a.txt");
        Files.write(file, "v0".getBytes(StandardCharsets.UTF_8));
        CheckpointStore.Entry before = store.create(file, "Edit");
        store.seal(before);
        store = new CheckpointStore(work, store.root());
        service = new MessageRewindService(store);
        Message target = user("target");
        service.capture(target);
        CheckpointStore.Entry after = write(file, "v1");
        assertTrue(" recreated store must continue the durable ordering", after.createdAt > before.createdAt);
        MessageRewindService.Result result = service.rewind(session, target.eventId, "code", null);
        assertTrue(result.notes.toString(), result.ok);
        assertEquals("v0", text(file));
    }

    @Test public void legacyMessageWithoutWatermarkIsRefused() throws Exception {
        setup();
        Message target = user("legacy");
        MessageRewindService.Result result = service.rewind(session, target.eventId, "both", null);
        assertFalse(result.ok);
        assertTrue(result.notes.get(0).contains("拒绝猜测"));
        assertEquals(1, session.messages.size());
    }

    @Test public void prunedCheckpointHistoryFailsClosed() throws Exception {
        setup();
        CheckpointStore.retain(2);
        try {
            Path file = work.resolve("a.txt");
            Files.write(file, "v0".getBytes(StandardCharsets.UTF_8));
            Message target = user("target");
            service.capture(target);
            for (int i = 1; i <= 4; i++) write(file, "v" + i);
            MessageRewindService.Result result = service.rewind(session, target.eventId, "code", null);
            assertFalse(result.ok);
            assertTrue(result.notes.get(0).contains("历史不完整"));
            assertEquals("v4", text(file));
        } finally { CheckpointStore.retain(300); }
    }

    @Test public void summarizeHonestlyReportsTruncationWithoutSemanticSummary() throws Exception {
        setup();
        Message target = user("keep");
        session.messages.add(Message.assistant("remove"));
        MessageRewindService.Result result = service.rewind(session, target.eventId, "summarize", null);
        assertTrue(result.ok);
        assertEquals(1, session.messages.size());
        assertTrue(result.notes.get(0).contains("未调用模型生成摘要"));
    }
}
