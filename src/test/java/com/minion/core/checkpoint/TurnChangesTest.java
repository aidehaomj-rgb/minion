package com.minion.core.checkpoint;

import com.minion.core.checkpoint.TurnChanges.FileChange;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/** 一轮任务里的文件变更（路线图 T08）：按时间窗口取检查点、同文件多次写入取最早镜像、更晚的写入用它的旧镜像当“之后” */
public class TurnChangesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path work;
    private CheckpointStore store;
    private long last;

    @Before public void setUp() throws IOException {
        work = tmp.newFolder("work").toPath();
        store = TurnChanges.store(work, "s1");
    }

    /** 建检查点 → 写入 → 登记修改后版本（与 Write/Edit 工具的顺序一致），并保证时间戳互不相同 */
    private CheckpointStore.Entry write(Path file, String content) throws Exception {
        while (System.currentTimeMillis() <= last) Thread.sleep(1);
        CheckpointStore.Entry entry = store.create(file, "Write");
        last = entry.createdAt;
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        store.seal(entry);
        return entry;
    }

    @Test public void listsFilesWrittenInTheWindowWithTheirLineCounts() throws Exception {
        Path a = work.resolve("a.txt"), b = work.resolve("docs").resolve("b.md");
        Files.createDirectories(b.getParent());
        Files.write(a, "l1\nl2\n".getBytes(StandardCharsets.UTF_8));
        CheckpointStore.Entry aEntry = write(a, "l1\nl2\nl3\n");     // 本轮：改了一个已有文件
        CheckpointStore.Entry bEntry = write(b, "x\ny\n");           // 本轮：新建了一个文件

        List<FileChange> changes = TurnChanges.load(work, "s1", 0, Long.MAX_VALUE);
        assertEquals(2, changes.size());
        FileChange first = changes.get(0);
        assertEquals("a.txt", first.path);
        assertTrue(first.existed);
        assertEquals(1, first.added);
        assertEquals(0, first.removed);
        assertTrue("磁盘上的当前文件就是这一轮的结果", first.isCurrent());
        assertEquals("回滚锚点是窗口内最早的检查点", aEntry.id, first.checkpointId);
        FileChange second = changes.get(1);
        assertEquals("工作区内显示相对路径", "docs" + java.io.File.separator + "b.md", second.path);
        assertFalse("锚点建立时文件还不存在", second.existed);
        assertEquals(2, second.added);
        assertEquals(bEntry.id, second.checkpointId);
    }

    @Test public void aLaterWriteMakesTheChangeHistoricalAndUsesThatEarlierImageAsTheAfterState() throws Exception {
        Path a = work.resolve("a.txt");
        Files.write(a, "l1\nl2\n".getBytes(StandardCharsets.UTF_8));
        CheckpointStore.Entry inTurn = write(a, "l1\nl2\nl3\n");
        CheckpointStore.Entry later = write(a, "l1\nl3\nl4\n");

        List<FileChange> changes = TurnChanges.load(work, "s1", 0, later.createdAt - TurnChanges.CLOCK_SLACK_MS - 1);
        assertEquals(1, changes.size());
        FileChange change = changes.get(0);
        assertEquals(inTurn.id, change.checkpointId);
        assertEquals("之后的那次写入的旧镜像 = 本轮结束时的样子", later.id, change.afterCheckpointId);
        assertFalse(change.isCurrent());
        assertEquals(1, change.added);
        assertEquals(0, change.removed);

        FileChange whole = TurnChanges.load(work, "s1", 0, Long.MAX_VALUE).get(0);
        assertTrue("窗口把两次写入都算进去时，当前文件就是结果", whole.isCurrent());
        assertNull(whole.afterCheckpointId);
        assertEquals("l1\nl2\n → l1\nl3\nl4\n", 2, whole.added);
        assertEquals(1, whole.removed);
    }

    @Test public void filesWithoutCheckpointsInTheWindowDoNotAppear() throws Exception {
        Path a = work.resolve("a.txt");
        Files.write(a, "old\n".getBytes(StandardCharsets.UTF_8));
        CheckpointStore.Entry entry = write(a, "new\n");
        assertTrue(TurnChanges.load(work, "s1", 0, entry.createdAt - TurnChanges.CLOCK_SLACK_MS - 1).isEmpty());
        assertTrue("别的会话没有检查点", TurnChanges.load(work, "s2", 0, Long.MAX_VALUE).isEmpty());
    }

    @Test public void aFileCreatedAndDeletedInTheTurnIsNotAChangeButADeletedFileIs() throws Exception {
        Path gone = work.resolve("gone.txt"), kept = work.resolve("kept.txt");
        CheckpointStore.Entry created = write(gone, "temp\n");
        Files.delete(gone);
        Path victim = work.resolve("victim.txt");
        Files.write(victim, "a\nb\nc\n".getBytes(StandardCharsets.UTF_8));
        CheckpointStore.Entry deleted = store.create(victim, "Delete");
        Files.delete(victim);
        store.seal(deleted);
        List<FileChange> changes = TurnChanges.load(work, "s1", 0, Long.MAX_VALUE);
        assertEquals("建了又删的不算；删掉的算删除 " + created.id, 1, changes.size());
        assertEquals("victim.txt", changes.get(0).path);
        assertEquals(0, changes.get(0).added);
        assertEquals(3, changes.get(0).removed);
        assertTrue(changes.get(0).isCurrent());
    }

    @Test public void binaryOrOversizedContentIsReportedWithoutLineCounts() throws Exception {
        Path bin = work.resolve("data.bin");
        CheckpointStore.Entry entry = store.create(bin, "Write");
        Files.write(bin, new byte[] {1, 0, 2, 3});
        store.seal(entry);
        FileChange change = TurnChanges.load(work, "s1", 0, Long.MAX_VALUE).get(0);
        assertTrue(change.binary);
        assertEquals(0, change.added);
        assertEquals(0, change.removed);
    }
}
