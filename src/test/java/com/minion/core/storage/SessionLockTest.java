package com.minion.core.storage;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 会话活跃锁本身：同 JVM 互斥、探测不留文件、释放后可重新取得、会话号校验、锁路径上的目录联接不跟随。 */
public class SessionLockTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static boolean junction(Path link, Path target) throws Exception {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) return false;
        Process p = new ProcessBuilder("cmd.exe", "/d", "/s", "/c",
                "mklink /J \"" + link + "\" \"" + target + "\"").redirectErrorStream(true).start();
        byte[] buf = new byte[1024];
        while (p.getInputStream().read(buf) >= 0) { /* drain */ }
        return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
    }

    @Test public void theLockIsExclusiveInsideTheJvmAndReleasedByClose() throws Exception {
        Path dir = tmp.newFolder("s").toPath();
        assertFalse("锁文件不存在就是没人持有", SessionLock.isHeld(dir, "s1"));
        assertFalse("探测不留文件", Files.exists(dir.resolve(".locks")));

        SessionLock first = SessionLock.acquire(dir, "s1");
        assertTrue(first.held());
        assertTrue(Files.isRegularFile(SessionLock.lockFile(dir, "s1")));
        assertTrue(SessionLock.isHeld(dir, "s1"));

        SessionLock second = SessionLock.acquire(dir, "s1");
        assertFalse("同一 JVM 里重复加锁拿不到（OverlappingFileLockException）", second.held());
        assertTrue("拿不到不等于没人持有", SessionLock.isHeld(dir, "s1"));
        second.close();
        assertTrue("没拿到锁的占位 close 不影响持有方", SessionLock.isHeld(dir, "s1"));

        SessionLock other = SessionLock.acquire(dir, "s2");
        assertTrue("别的会话各锁各的", other.held());
        assertTrue(SessionLock.isHeld(dir, "s2"));
        assertTrue(SessionLock.isHeld(dir, "s1"));

        first.close();
        first.close();
        assertFalse("关闭即释放", SessionLock.isHeld(dir, "s1"));
        assertFalse(first.held());
        assertTrue("别的会话不受影响", SessionLock.isHeld(dir, "s2"));
        other.close();
        assertFalse(SessionLock.isHeld(dir, "s2"));

        SessionLock again = SessionLock.acquire(dir, "s1");
        assertTrue("释放后可以重新取得", again.held());
        again.close();
        assertFalse(SessionLock.isHeld(dir, "s1"));
    }

    @Test public void badIdsNeverLockAndCountAsInUseWhenProbed() throws Exception {
        Path dir = tmp.newFolder("s").toPath();
        String[] bad = {"", "../escape", "a/b", "a\\b", ".locks", "sp ace"};
        for (String id : bad) assertFalse("不合法的会话号「" + id + "」", SessionLock.acquire(dir, id).held());
        assertFalse(SessionLock.acquire(dir, null).held());
        assertFalse(SessionLock.acquire(null, "s1").held());
        for (String id : bad) assertTrue("认不出会话号时按有人在用处理「" + id + "」", SessionLock.isHeld(dir, id));
        assertTrue(SessionLock.isHeld(dir, null));
        try (DirectoryStream<Path> created = Files.newDirectoryStream(dir)) {
            assertFalse("不合法的会话号不该留下任何文件", created.iterator().hasNext());
        }
    }

    @Test public void theStoreHandsOutLocksOfItsOwnDirectory() throws Exception {
        Path dir = tmp.newFolder("s").toPath();
        SessionStore store = new SessionStore(dir);
        SessionLock lock = store.acquireSessionLock("ok-1_X");
        assertTrue(lock.held());
        assertTrue(Files.isRegularFile(dir.resolve(".locks").resolve("ok-1_X.lock")));
        assertTrue(SessionLock.isHeld(dir, "ok-1_X"));
        lock.close();
        assertFalse(SessionLock.isHeld(dir, "ok-1_X"));
    }

    @Test public void aJunctionOnTheLockPathIsNeverFollowed() throws Exception {
        Path dir = tmp.newFolder("s").toPath();
        Path outside = tmp.newFolder("precious").toPath();
        Files.write(outside.resolve("s1.lock"), new byte[0]);
        boolean linked = junction(dir.resolve(".locks"), outside);
        Assume.assumeTrue("这台机器建不了目录联接", linked);
        try {
            assertFalse("锁路径上的目录是联接就不拿锁", SessionLock.acquire(dir, "s1").held());
            assertTrue("认不出锁状态时按有人在用处理", SessionLock.isHeld(dir, "s1"));
            assertFalse("没往联接指向的目录里新建别的锁文件", Files.exists(outside.resolve("s2.lock")));
            Files.delete(outside.resolve("s1.lock"));
            assertFalse("外部文件没有被打开着（Windows 上打开着就删不掉）", Files.exists(outside.resolve("s1.lock")));
        } finally {
            Files.deleteIfExists(dir.resolve(".locks"));
        }
        assertTrue("只删联接本身，目标目录还在", Files.isDirectory(outside));
    }
}
