package com.minion.core.storage;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** SessionCleanup 独立安全测试：遗留锁文件不算在用、近期写入宽限、动态保护集、junction 不穿透与其它目录不动。 */
public class SessionCleanupKimiSafetyTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void writeAt(Path p, String content, long mtime) throws Exception {
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
    }

    private static boolean junction(Path link, Path target) {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) return false;
        try {
            Process p = new ProcessBuilder("cmd.exe", "/d", "/s", "/c",
                    "mklink /J \"" + link + "\" \"" + target + "\"").redirectErrorStream(true).start();
            byte[] buf = new byte[1024];
            while (p.getInputStream().read(buf) >= 0) { /* drain */ }
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) { return false; }
    }

    @Test public void lockFilesRecentWritesAndProtectedIdsSurviveWhileOldUnprotectedRemoved() throws Exception {
        Path sdir = tmp.newFolder("sessions").toPath();
        long now = System.currentTimeMillis();
        long old = now - TimeUnit.DAYS.toMillis(10);
        long recent = now - TimeUnit.HOURS.toMillis(1);

        writeAt(sdir.resolve("old001.json"), "{}", old);
        writeAt(sdir.resolve("old001.queue.json"), "{}", old);

        writeAt(sdir.resolve("recent002.json"), "{}", old);
        writeAt(sdir.resolve(".events/recent002/1.json"), "{}", recent);

        writeAt(sdir.resolve("recent003.json"), "{}", old);
        writeAt(sdir.resolve("recent003.queue.json"), "{}", recent);

        writeAt(sdir.resolve("locked004.json"), "{}", old);
        writeAt(sdir.resolve("locked004.lock"), "lock", old); // 只有锁文件、没人持有：不算在用，照样清理

        writeAt(sdir.resolve("locked004c.json"), "{}", old);
        writeAt(sdir.resolve(".locks/locked004c.lock"), "lock", old); // 真实活跃锁下的遗留文件：没人持有过锁，不算在用

        writeAt(sdir.resolve("keep005.json"), "{}", old);
        writeAt(sdir.resolve(".session-index"), "keep-index", old);
        writeAt(sdir.resolve("notes.txt"), "keep-notes", old);

        // 外部兄弟目录与未知目录不受清理影响
        Path sibling = sdir.resolveSibling("other-dir");
        writeAt(sibling.resolve("old001.json"), "outside", old);

        Set<String> keep = new HashSet<String>(Collections.singleton("keep005"));
        assertEquals("days=0 永不清理", 0, SessionCleanup.cleanup(sdir, 0, keep, now));
        assertTrue(Files.exists(sdir.resolve("old001.json")));

        int cleaned = SessionCleanup.cleanup(sdir, 7, keep, now);
        assertEquals("old001 与两个只有遗留锁文件的会话一起清掉", 3, cleaned);
        assertFalse(Files.exists(sdir.resolve("old001.json")));
        assertFalse(Files.exists(sdir.resolve("old001.queue.json")));
        assertTrue(Files.exists(sdir.resolve("recent002.json")));
        assertTrue(Files.exists(sdir.resolve("recent003.json")));
        assertFalse("遗留的平铺锁文件不保护会话", Files.exists(sdir.resolve("locked004.json")));
        assertFalse("遗留的 .locks/<id>.lock 不保护会话", Files.exists(sdir.resolve("locked004c.json")));
        assertTrue(Files.exists(sdir.resolve("keep005.json")));
        assertTrue(Files.exists(sdir.resolve(".session-index")));
        assertTrue(Files.exists(sdir.resolve("notes.txt")));
        assertEquals("outside", new String(Files.readAllBytes(sibling.resolve("old001.json")), StandardCharsets.UTF_8));
    }

    @Test public void dynamicProtectionSupplierAndJunctionNoFollowEnforced() throws Exception {
        Path base = tmp.newFolder("jc-base").toPath();
        Path sdir = base.resolve("sessions"); Files.createDirectories(sdir);
        long old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(10);

        writeAt(sdir.resolve("dyn006.json"), "{}", old);
        assertEquals("执行时动态保护名单命中则跳过", 0,
                SessionCleanup.cleanupGuarded(sdir, 7, () -> Collections.singleton("dyn006"), System.currentTimeMillis()));
        assertTrue(Files.exists(sdir.resolve("dyn006.json")));

        writeAt(sdir.resolve("old007.json"), "{}", old);
        Path outside = base.resolve("precious-events");
        Files.createDirectories(outside);
        writeAt(outside.resolve("1.json"), "{\"important\":true}", old); // 后缀也是 .json，跨目录穿透也绝不能删
        Path evLink = sdir.resolve(".events/old007");
        boolean linked = junction(evLink, outside);

        int cleaned = SessionCleanup.cleanup(sdir, 7, Collections.singleton("dyn006"), System.currentTimeMillis());
        assertEquals(1, cleaned);
        assertFalse(Files.exists(sdir.resolve("old007.json")));
        assertTrue(Files.exists(sdir.resolve("dyn006.json")));
        assertTrue("外部目标目录及其中 .json 必须原样保留",
                Files.exists(outside.resolve("1.json")));
        assertEquals("{\"important\":true}", new String(Files.readAllBytes(outside.resolve("1.json")), StandardCharsets.UTF_8));
        if (linked) assertFalse(Files.exists(evLink)); // 链接本身已清掉
    }
}
