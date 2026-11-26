package com.minion.core.checkpoint;

import com.minion.core.checkpoint.CheckpointStore.Entry;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** 单文件回滚（路线图 T08）：预检不过就整体不动；通过则先备份再还原；同一条链上的多次写入一起回到锚点之前 */
public class CheckpointStoreSingleRestoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private Path work;
    private CheckpointStore store;

    @Before public void setUp() throws IOException {
        work = tmp.newFolder().toPath();
        store = new CheckpointStore(work, work.resolve(".minion/checkpoints/s1"));
    }

    /** 与 Write/Edit 工具相同的顺序：建检查点 → 写入 → 登记修改后版本 */
    private Entry write(Path file, String content) throws IOException {
        Entry entry = store.create(file, "Write");
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        store.seal(entry);
        return entry;
    }

    private static String text(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test public void restoresTheFileToBeforeTheAnchorAndKeepsABackup() throws Exception {
        Path file = work.resolve("a.txt");
        Files.write(file, "v1".getBytes(StandardCharsets.UTF_8));
        Entry first = write(file, "v2");
        write(file, "v3");
        assertNull(store.preflightSingle(first.id));
        String result = store.restoreSingle(first.id);
        assertEquals("v1", text(file));
        assertTrue(result, result.contains("还原") && result.contains("备份"));
        Entry backup = null;
        for (Entry e : store.list(10)) if ("restore-backup".equals(e.action)) backup = e;
        assertNotNull("还原前自动备份", backup);
        assertEquals("备份里是还原前的内容", "v3", text(store.root().resolve(backup.dataFile)));
        assertNotNull("备份登记了修改后版本", backup.afterHash);
    }

    @Test public void refusesWhenTheFileChangedAfterTheLastRegisteredVersion() throws Exception {
        Path file = work.resolve("a.txt");
        Files.write(file, "v1".getBytes(StandardCharsets.UTF_8));
        Entry first = write(file, "v2");
        Files.write(file, "v3".getBytes(StandardCharsets.UTF_8));       // 之后的改动没有经过检查点
        int before = store.list(100).size();
        assertTrue(store.preflightSingle(first.id), store.preflightSingle(first.id).contains("又被改动"));
        try {
            store.restoreSingle(first.id);
            fail("预检不过必须拒绝");
        } catch (IOException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("预检失败"));
        }
        assertEquals("文件原样不动", "v3", text(file));
        assertEquals("也没有留下备份", before, store.list(100).size());
    }

    @Test public void refusesWhenNoAfterVersionWasRegistered() throws Exception {
        Path file = work.resolve("a.txt");
        Files.write(file, "v1".getBytes(StandardCharsets.UTF_8));
        Entry entry = store.create(file, "Write");
        Files.write(file, "v2".getBytes(StandardCharsets.UTF_8));       // 没有登记修改后版本
        assertTrue(store.preflightSingle(entry.id), store.preflightSingle(entry.id).contains("没有登记修改后版本"));
        try {
            store.restoreSingle(entry.id);
            fail();
        } catch (IOException refused) {
            assertTrue(refused.getMessage().contains("预检失败"));
        }
        assertEquals("v2", text(file));
    }

    @Test public void refusesWhenTheOldImageIsCorrupted() throws Exception {
        Path file = work.resolve("a.txt");
        Files.write(file, "v1".getBytes(StandardCharsets.UTF_8));
        Entry entry = write(file, "v2");
        Files.write(store.root().resolve(entry.dataFile), "tampered".getBytes(StandardCharsets.UTF_8));
        assertTrue(store.preflightSingle(entry.id), store.preflightSingle(entry.id).contains("损坏"));
        try {
            store.restoreSingle(entry.id);
            fail();
        } catch (IOException refused) {
            assertTrue(refused.getMessage().contains("预检失败"));
        }
        assertEquals("v2", text(file));
    }

    @Test public void rollingBackAFileCreatedInThisTurnDeletesItWithABackup() throws Exception {
        Path file = work.resolve("new.txt");
        Entry entry = write(file, "x");
        assertFalse(entry.existed);
        assertNull(store.preflightSingle(entry.id));
        store.restoreSingle(entry.id);
        assertFalse("本轮新建的文件：还原 = 删除", Files.exists(file));
        Entry backup = null;
        for (Entry e : store.list(10)) if ("restore-backup".equals(e.action)) backup = e;
        assertNotNull(backup);
        assertEquals("x", text(store.root().resolve(backup.dataFile)));
    }

    @Test public void aRollbackCanItselfBeUndoneBecauseTheBackupIsAnOrdinaryCheckpoint() throws Exception {
        Path file = work.resolve("a.txt");
        Files.write(file, "v1".getBytes(StandardCharsets.UTF_8));
        Entry first = write(file, "v2");
        store.restoreSingle(first.id);
        assertEquals("v1", text(file));
        Entry backup = null;
        for (Entry e : store.list(10)) if ("restore-backup".equals(e.action)) backup = e;
        store.restoreSingle(backup.id);
        assertEquals("把备份当锚点再还原一次 = 撤销刚才的回滚", "v2", text(file));
    }
}
