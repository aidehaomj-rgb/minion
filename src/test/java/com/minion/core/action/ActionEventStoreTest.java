package com.minion.core.action;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ActionEventStoreTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private ActionEvent event(String id, String session, long rev, ActionStatus st, long ts) {
        return ActionEvent.builder(id).eventId("evt-" + id + "-" + ts).sessionId(session)
                .taskRevision(rev).status(st).timestampMillis(ts).summary("摘要-" + id).build();
    }

    @Test
    public void appendReadFilterAndLatestFold() throws Exception {
        Path dir = temp.newFolder("store").toPath();
        ActionEventStore store = new ActionEventStore(dir);
        assertEquals("action-events.jsonl", store.filePath().getFileName().toString());

        store.append(event("a1", "s1", 1L, ActionStatus.UNKNOWN, 100L));
        store.append(event("a2", "s1", 1L, ActionStatus.OBSERVED, 150L));
        store.append(event("a1", "s1", 1L, ActionStatus.VERIFIED, 200L));
        store.append(event("a1", "s1", 2L, ActionStatus.NOT_SENT, 300L));
        store.append(event("a1", "s2", 1L, ActionStatus.OBSERVED, 500L));

        assertEquals(5, store.readAll().size());
        assertEquals(4, store.forSession("s1").size());
        assertEquals(0, store.forSession("nobody").size());

        Map<String, ActionEvent> s1r1 = store.latestByActionId("s1", 1L);
        assertEquals(2, s1r1.size());
        assertEquals(ActionStatus.VERIFIED, s1r1.get("a1").getStatus());
        assertEquals(ActionStatus.OBSERVED, s1r1.get("a2").getStatus());

        store.append(event("a2", "s1", 1L, ActionStatus.NOT_SENT, 200L));
        store.append(event("a2", "s1", 1L, ActionStatus.VERIFIED, 200L));
        assertEquals(ActionStatus.VERIFIED, store.latestByActionId("s1", 1L).get("a2").getStatus());

        assertEquals(2, store.latestByActionId("s1", -1L).size());
        assertEquals(ActionStatus.NOT_SENT, store.latestByActionId(null, 2L).get("a1").getStatus());
        assertEquals(0L, store.skippedCorruptLines());
    }

    @Test
    public void corruptTailAndHalfLineRecoveryThenAppend() throws Exception {
        Path dir = temp.newFolder("corrupt").toPath();
        ActionEventStore store = new ActionEventStore(dir);
        store.append(event("good1", "s1", 1L, ActionStatus.OBSERVED, 10L));

        Path file = store.filePath();
        String mixed = "{broken json\n"
                + "{\"actionId\":\"old-missing-fields\"}\n"
                + "{\"actionId\":\"future-status\",\"status\":\"brand_new_state\"}\n"
                + "{\"actionId\":\"\"}\n";
        Files.write(file, mixed.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        Files.write(file, new byte[]{(byte) 0xFF, (byte) 0xFE, '\n'}, StandardOpenOption.APPEND);
        Files.write(file, "{\"actionId\":\"half-line\",\"stat".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);

        List<ActionEvent> list = store.readAll();
        assertEquals(3, list.size()); // good1 + old-missing-fields + future-status
        assertEquals(ActionStatus.UNKNOWN, list.get(2).getStatus());
        assertEquals(4L, store.lastReadSkippedCorruptLines());
        assertEquals(4L, store.skippedCorruptLines());

        // 在半行后直接 append：store 先补换行，新记录完整可读
        store.append(event("after-corrupt", "s1", 1L, ActionStatus.VERIFIED, 20L));
        List<ActionEvent> after = store.readAll();
        assertEquals(4, after.size());
        assertEquals("after-corrupt", after.get(3).getActionId());
        assertEquals(4L, store.lastReadSkippedCorruptLines());
    }

    @Test
    public void backwardAndForwardCompatibility() throws Exception {
        Path dir = temp.newFolder("compat").toPath();
        ActionEventStore writer = new ActionEventStore(dir);
        writer.append(event("new-1", "s1", 5L, ActionStatus.VERIFIED, 100L));

        Path file = writer.filePath();
        // 旧格式行：字段名一致但缺大量新字段，含额外未知字段
        String oldJson = "{\"actionId\":\"old-1\",\"sessionId\":\"s1\",\"tool\":\"Write\","
                + "\"status\":\"observed\",\"taskRevision\":5,\"timestampMillis\":50,\"extraLegacy\":true}\n";
        Files.write(file, oldJson.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);

        // 新实例读：新写旧读 + 旧写新读均可解析
        ActionEventStore reader = new ActionEventStore(file);
        List<ActionEvent> all = reader.readAll();
        assertEquals(2, all.size());
        assertEquals(0L, reader.skippedCorruptLines());
        assertEquals("old-1", all.get(1).getActionId());
        assertEquals(ActionStatus.OBSERVED, all.get(1).getStatus());
        assertEquals(5L, all.get(1).getTaskRevision());

        // 模拟另一进程/版本手工写入省略可选字段且带未来字段的行
        Files.write(file, "{\"actionId\":\"future-1\",\"taskRevision\":5,\"status\":\"future_x\",\"newField\":[1,2]}\n"
                .getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        assertEquals(3, reader.readAll().size());
        assertEquals(ActionStatus.UNKNOWN, reader.latestByActionId(null, -1L).get("future-1").getStatus());
    }

    @Test
    public void concurrentAppendFourThreadsFiftyEach() throws Exception {
        final Path dir = temp.newFolder("concurrent").toPath();
        final ActionEventStore shared = new ActionEventStore(dir);
        final int threads = 4;
        final int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(pool.submit(new Runnable() {
                    @Override public void run() {
                        try {
                            start.await(5, TimeUnit.SECONDS);
                            // 一半用共享实例，一半用独立实例，覆盖实例内与跨实例并发
                            ActionEventStore store = (tid % 2 == 0) ? shared : new ActionEventStore(dir);
                            for (int i = 0; i < perThread; i++) {
                                store.append(event("t" + tid + "-" + i, "sess-" + tid, tid,
                                        ActionStatus.OBSERVED, 1000L + i));
                            }
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }

        List<ActionEvent> all = new ActionEventStore(dir).readAll();
        assertEquals(threads * perThread, all.size());
        assertEquals(0L, shared.lastReadSkippedCorruptLines());
        for (int t = 0; t < threads; t++) {
            assertEquals(perThread, new ActionEventStore(dir).forSession("sess-" + t).size());
        }
    }

    @Test
    public void fileLockWaitHasBoundAndThrowsClearIOException() throws Exception {
        Path dir = temp.newFolder("lock").toPath();
        final ActionEventStore store = new ActionEventStore(dir);
        store.append(event("pre", "s1", 1L, ActionStatus.UNKNOWN, 1L));
        Path lockPath = store.filePath().resolveSibling(store.filePath().getFileName() + ".lock");

        // 直接用另一条线程持有 OS 文件锁（绕过本类 JVM 锁），验证跨进程锁超时上界
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(new Runnable() {
            @Override public void run() {
                try (RandomAccessFile raf = new RandomAccessFile(lockPath.toFile(), "rw");
                     FileChannel ch = raf.getChannel();
                     FileLock lock = ch.lock()) {
                    locked.countDown();
                    release.await(10, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // closing
                }
            }
        }, "lock-holder");
        holder.start();
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            store.setLockTimeoutMillis(200L);
            long start = System.currentTimeMillis();
            try {
                store.append(event("blocked", "s1", 1L, ActionStatus.UNKNOWN, 2L));
                fail("锁被占用时应在超时后抛 IOException");
            } catch (java.io.IOException e) {
                long elapsed = System.currentTimeMillis() - start;
                assertTrue("应快速超时返回，实际耗时 " + elapsed + "ms", elapsed < 4000L);
                assertTrue(e.getMessage().contains("锁"));
            }
        } finally {
            release.countDown();
            holder.join(5000L);
        }
        store.setLockTimeoutMillis(2000L);
        store.append(event("after", "s1", 1L, ActionStatus.VERIFIED, 3L));
        assertEquals(2, store.readAll().size());
    }
}
