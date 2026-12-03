package com.minion.core.checkpoint;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class CheckpointStoreTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void restoresExistingAndOriginallyMissingFile() throws Exception {
        Path work = tmp.newFolder("work").toPath();
        CheckpointStore store = new CheckpointStore(work, work.resolve(".minion/checkpoints/s1"));
        Path existing = work.resolve("a.txt");
        Files.write(existing, "old".getBytes(StandardCharsets.UTF_8));
        CheckpointStore.Entry first = store.create(existing, "Edit");
        Files.write(existing, "new".getBytes(StandardCharsets.UTF_8));
        store.restore(first.id);
        assertEquals("old", new String(Files.readAllBytes(existing), StandardCharsets.UTF_8));

        Path created = work.resolve("new.txt");
        CheckpointStore.Entry second = store.create(created, "Write");
        Files.write(created, "x".getBytes(StandardCharsets.UTF_8));
        store.restore(second.id);
        assertFalse(Files.exists(created));
        assertEquals(2, store.list(10).size());
    }

    @Test(expected = java.io.IOException.class)
    public void rejectsOutsideWorkspace() throws Exception {
        Path work = tmp.newFolder("work2").toPath();
        CheckpointStore store = new CheckpointStore(work, work.resolve(".minion/checkpoints/s1"));
        store.create(tmp.newFile("outside.txt").toPath(), "Write");
    }

    /** 2026-12-03：检查点目录只增不减——现在按 checkpoint.maxEntries 淘汰最旧的（条目与它的快照一起删）；0 = 不淘汰 */
    @Test public void oldestEntriesArePrunedBeyondTheRetainLimit() throws Exception {
        CheckpointStore.retain(5);
        try {
            Path work = tmp.newFolder("work3").toPath();
            CheckpointStore store = new CheckpointStore(work, work.resolve(".minion/checkpoints/s1"));
            Path file = work.resolve("a.txt");
            Files.write(file, "v0".getBytes(StandardCharsets.UTF_8));
            CheckpointStore.Entry oldest = store.create(file, "Edit");
            for (int i = 1; i <= 6; i++) { Files.write(file, ("v" + i).getBytes(StandardCharsets.UTF_8)); store.create(file, "Edit"); }
            assertEquals("超出上限后只留 5 条", 5, store.list(10).size());
            for (CheckpointStore.Entry e : store.list(10)) assertFalse("最旧的条目被淘汰: " + e.id, e.id.equals(oldest.id));
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(store.root())) {
               for (Path p : stream) assertFalse("快照随条目一起删: " + p, p.getFileName().toString().startsWith(oldest.id));
            }
            // 0 = 不淘汰
            CheckpointStore.retain(0);
            for (int i = 0; i < 4; i++) { Files.write(file, ("w" + i).getBytes(StandardCharsets.UTF_8)); store.create(file, "Edit"); }
            assertEquals(9, store.list(100).size());
        } finally { CheckpointStore.retain(300); }
    }
}
