package com.minion.core.storage;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 会话清理对真实活跃锁的让路：.locks/&lt;id&gt;.lock 上的排他文件锁被同一 JVM 的另一个通道或另一个进程持有时，
 * 这个会话一个文件都不删；锁释放后过期且不在保护名单里的会话照常清理；只有遗留锁文件、没人持有的不算在用。
 */
public class SessionCleanupCrossProcessLockTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 子进程：锁住 args[0] → 写出 args[1]（握手）→ 等 args[2]（放行文件）出现后释放并退出。 */
    public static final class Holder {
        public static void main(String[] args) throws Exception {
            FileChannel channel = FileChannel.open(Paths.get(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = channel.tryLock();
            if (lock == null) System.exit(2);
            Files.write(Paths.get(args[1]), new byte[0]);
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(90);
            while (!Files.exists(Paths.get(args[2]))) {
                if (System.currentTimeMillis() > deadline) System.exit(3);
                Thread.sleep(20L);
            }
            lock.release();
            channel.close();
        }
    }

    /** 本机绊线：子进程的代理都指到这里，收不到连接就说明它没有往任何外部地址发起过连接。 */
    private static final class Tripwire implements Closeable {
        private final ServerSocket server = new ServerSocket();
        private final AtomicInteger connections0 = new AtomicInteger();
        private final Thread acceptor;

        Tripwire() throws IOException {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            acceptor = new Thread(() -> {
                while (!server.isClosed()) {
                    Socket socket;
                    try { socket = server.accept(); }
                    catch (IOException closed) { return; }
                    connections0.incrementAndGet();
                    try { socket.close(); } catch (IOException ignored) { }
                }
            }, "session-lock-tripwire");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() { return server.getLocalPort(); }
        int connections() { return connections0.get(); }

        @Override public void close() throws IOException {
            server.close();
            try { acceptor.join(TimeUnit.SECONDS.toMillis(5)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private static final String HELD = "held001", FREE = "free002", STALE = "stale003", RECENT = "recent004", KEEP = "keep005";

    private static void writeAt(Path p, String content, long mtime) throws Exception {
        Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(p, FileTime.fromMillis(mtime));
    }

    /** 过期 10 天的 held001 / free002 / stale003，1 小时前有事件的 recent004，保护名单里的 keep005；stale003 只有遗留锁文件。 */
    private static long[] fixture(Path sdir) throws Exception {
        long now = System.currentTimeMillis();
        long old = now - TimeUnit.DAYS.toMillis(10);
        writeAt(sdir.resolve(HELD + ".json"), "{}", old);
        writeAt(sdir.resolve(HELD + ".queue.json"), "{}", old);
        writeAt(sdir.resolve(".history/" + HELD + "/1.json"), "{}", old);
        writeAt(sdir.resolve(".events/" + HELD + "/1.json"), "{}", old);
        writeAt(sdir.resolve(FREE + ".json"), "{}", old);
        writeAt(sdir.resolve(FREE + ".queue.json"), "{}", old);
        writeAt(sdir.resolve(".events/" + FREE + "/1.json"), "{}", old);
        writeAt(sdir.resolve(STALE + ".json"), "{}", old);
        writeAt(sdir.resolve(".locks/" + STALE + ".lock"), "lock", old);
        writeAt(sdir.resolve(RECENT + ".json"), "{}", old);
        writeAt(sdir.resolve(".events/" + RECENT + "/1.json"), "{}", now - TimeUnit.HOURS.toMillis(1));
        writeAt(sdir.resolve(KEEP + ".json"), "{}", old);
        return new long[]{now, old};
    }

    private static Set<String> keep() {
        return new HashSet<String>(Collections.singleton(KEEP));
    }

    private static List<Path> filesOf(String id) {
        return Arrays.asList(
                Paths.get(id + ".json"), Paths.get(id + ".queue.json"),
                Paths.get(".history/" + id + "/1.json"), Paths.get(".events/" + id + "/1.json"));
    }

    private static void assertHeldSessionUntouched(Path sdir) {
        for (Path rel : filesOf(HELD))
            assertTrue("持锁期间不得删除 " + sdir.resolve(rel), Files.exists(sdir.resolve(rel)));
    }

    /** Windows 上句柄没关就删不掉目录：整个目录删干净说明本次打开的句柄都已关闭。 */
    private static void assertAllHandlesClosed(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d); return FileVisitResult.CONTINUE;
            }
        });
        assertFalse("会话目录删不掉：还有句柄没关", Files.exists(dir));
    }

    private static Process spawnHolder(Path lockFile, Path ready, Path release, Tripwire tripwire) throws IOException {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        List<String> command = Arrays.asList(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=UTF-8",
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=" + tripwire.port(),
                "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=" + tripwire.port(),
                "-DsocksProxyHost=127.0.0.1", "-DsocksProxyPort=" + tripwire.port(),
                "-cp", classpath, Holder.class.getName(), lockFile.toString(), ready.toString(), release.toString());
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(lockFile.getParent().getParent().toFile());
        pb.redirectErrorStream(true);
        return pb.start();
    }

    /** 按条件等握手文件出现（10ms 一查，上限 60 秒），不靠长 sleep。 */
    private static void await(Path file) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file) && System.nanoTime() < deadline) Thread.sleep(10L);
        assertTrue("超时：没等到子进程写出 " + file, Files.exists(file));
    }

    @Test public void anotherChannelInTheSameJvmHoldingTheLockProtectsEveryFileOfThatSession() throws Exception {
        Path sdir = tmp.newFolder("sessions-same-jvm").toPath();
        long[] times = fixture(sdir);
        Path lockFile = sdir.resolve(".locks").resolve(HELD + ".lock");
        FileChannel other = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock held = other.tryLock();
        assertNotNull(held);
        try {
            assertEquals("持锁期间只清掉没人持有的 free002 与只有遗留锁文件的 stale003", 2,
                    SessionCleanup.cleanup(sdir, 7, keep(), times[0]));
            assertHeldSessionUntouched(sdir);
            assertFalse(Files.exists(sdir.resolve(FREE + ".json")));
            assertFalse("只有锁文件、没人持有不算在用", Files.exists(sdir.resolve(STALE + ".json")));
            assertTrue(Files.exists(sdir.resolve(RECENT + ".json")));
            assertTrue(Files.exists(sdir.resolve(KEEP + ".json")));
        } finally {
            held.release();
            other.close();
        }
        assertEquals("锁释放后过期且不在保护名单里的会话照常清理", 1, SessionCleanup.cleanup(sdir, 7, keep(), times[0]));
        for (Path rel : filesOf(HELD)) assertFalse(rel.toString(), Files.exists(sdir.resolve(rel)));
        assertTrue(Files.exists(sdir.resolve(RECENT + ".json")));
        assertTrue(Files.exists(sdir.resolve(KEEP + ".json")));
        assertAllHandlesClosed(sdir);
    }

    @Test public void anotherProcessHoldingTheLockProtectsTheSessionUntilItReleases() throws Exception {
        Path sdir = tmp.newFolder("sessions-other-process").toPath();
        long[] times = fixture(sdir);
        Tripwire tripwire = new Tripwire();
        Process holder = null;
        try {
            holder = spawnHolder(sdir.resolve(".locks").resolve(HELD + ".lock"),
                    sdir.resolve("ready.tmp"), sdir.resolve("release.tmp"), tripwire);
            await(sdir.resolve("ready.tmp"));
            assertEquals("另一个进程持锁期间只清掉 free002 与 stale003", 2, SessionCleanup.cleanup(sdir, 7, keep(), times[0]));
            assertHeldSessionUntouched(sdir);
            assertFalse(Files.exists(sdir.resolve(STALE + ".json")));

            Files.write(sdir.resolve("release.tmp"), new byte[0]);
            assertTrue("持锁子进程没有在 60 秒内退出", holder.waitFor(60, TimeUnit.SECONDS));
            assertEquals(new String(readAll(holder.getInputStream()), StandardCharsets.UTF_8), 0, holder.exitValue());
            assertEquals("子进程释放并退出后这个会话才被清理", 1, SessionCleanup.cleanup(sdir, 7, keep(), times[0]));
            for (Path rel : filesOf(HELD)) assertFalse(rel.toString(), Files.exists(sdir.resolve(rel)));
        } finally {
            if (holder != null) holder.destroyForcibly();
            tripwire.close();
        }
        assertEquals("持锁子进程不该连任何外部地址", 0, tripwire.connections());
        assertAllHandlesClosed(sdir);
    }

    private static byte[] readAll(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        for (int n; (n = in.read(chunk)) >= 0; ) buffer.write(chunk, 0, n);
        return buffer.toByteArray();
    }

    @Test public void zeroDaysNeverCleansAndProbingLeavesNoLockFilesBehind() throws Exception {
        Path sdir = tmp.newFolder("sessions-zero-days").toPath();
        long[] times = fixture(sdir);
        Files.delete(sdir.resolve(".locks/" + STALE + ".lock"));
        Files.delete(sdir.resolve(".locks"));
        assertEquals("days=0 时即使没有任何锁也什么都不清理", 0, SessionCleanup.cleanup(sdir, 0, keep(), times[0]));
        for (String id : new String[]{HELD, FREE, STALE, RECENT, KEEP})
            assertTrue(id, Files.exists(sdir.resolve(id + ".json")));
        for (Path rel : filesOf(HELD)) assertTrue(rel.toString(), Files.exists(sdir.resolve(rel)));

        assertEquals(3, SessionCleanup.cleanup(sdir, 7, keep(), times[0]));
        assertFalse("只有锁文件路径、没人持有过的 held001 也按规则清理", Files.exists(sdir.resolve(HELD + ".json")));
        assertTrue(Files.exists(sdir.resolve(RECENT + ".json")));
        assertTrue(Files.exists(sdir.resolve(KEEP + ".json")));
        assertFalse("探测不留文件：没人持有过就不该凭空造出 .locks 目录", Files.exists(sdir.resolve(".locks")));
        assertAllHandlesClosed(sdir);
    }
}
