package com.minion.core.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * 会话活跃锁：会话目录下 .locks/&lt;id&gt;.lock 上的跨进程排他文件锁（{@link FileChannel#tryLock()}）。
 * 会话装载 / 新建后由活跃句柄持有，关闭时释放；进程退出或崩溃由操作系统回收。
 * 有没有人正在用只看锁本身，磁盘上遗留的锁文件不代表有人持有。
 */
public final class SessionLock implements AutoCloseable {
    static final String DIR = ".locks";

    /** 没拿到锁时的占位：不持有任何东西，close 无效果。 */
    static final SessionLock UNHELD = new SessionLock(null, null);

    private final FileChannel channel;
    private volatile FileLock lock;

    private SessionLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /** 是否真的持有锁。 */
    public boolean held() { return lock != null; }

    public static Path lockFile(Path sessionDir, String id) {
        return sessionDir.resolve(DIR).resolve(id + ".lock");
    }

    /**
     * 持有式加锁。拿不到（别的进程或本进程的别的句柄正持有、目录或锁文件是链接、读写不了、会话号不合法）
     * 返回 {@link #UNHELD}：调用方按「有人在用、由持有方保护」处理，close 无效果。
     */
    public static SessionLock acquire(Path sessionDir, String id) {
        if (sessionDir == null || id == null || !isId(id)) return UNHELD;
        try {
            SessionLock held = open(sessionDir, id, true);
            return held == null ? UNHELD : held;
        } catch (IOException | RuntimeException unavailable) { return UNHELD; }
    }

    /** 探测：有人正持有（或探测不出）返回 true，没人持有返回 false。锁文件不存在就是没人持有，探测不留文件。 */
    public static boolean isHeld(Path sessionDir, String id) {
        if (sessionDir == null || id == null || !isId(id)) return true;
        if (!Files.exists(lockFile(sessionDir, id), LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            SessionLock probe = open(sessionDir, id, false);
            if (probe != null) probe.close();
            return probe == null;
        } catch (IOException | RuntimeException undetermined) { return true; }
    }

    private static boolean isId(String id) { return id.matches("[A-Za-z0-9_-]{1,100}"); }

    /** 返回 null 表示没拿到（有人持有，或目录 / 锁文件是链接而不能用）；调用方按「有人在用」处理。 */
    private static SessionLock open(Path sessionDir, String id, boolean create) throws IOException {
        Path locksDir = sessionDir.resolve(DIR);
        Path file = locksDir.resolve(id + ".lock");
        if (create) Files.createDirectories(locksDir);
        if (isPlantedLink(locksDir) || isPlantedLink(file)) return null;
        FileChannel channel = FileChannel.open(file, create
                ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.WRITE}
                : new StandardOpenOption[]{StandardOpenOption.WRITE});
        FileLock lock;
        try { lock = channel.tryLock(); }
        catch (RuntimeException overlapping) { channel.close(); return null; }
        if (lock == null) { channel.close(); return null; }
        return new SessionLock(channel, lock);
    }

    /** 锁路径上只认普通目录和普通文件：符号链接、目录联接（JDK 8 上只有 isOther 认得出）、其它重解析点都不跟随。 */
    private static boolean isPlantedLink(Path p) {
        if (Files.isSymbolicLink(p)) return true;
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            BasicFileAttributes attributes = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attributes.isOther() || SessionCleanup.isLinkOrReparse(p);
        } catch (IOException | RuntimeException undetermined) { return true; }
    }

    /** 释放锁并关闭句柄；重复调用无效果。 */
    @Override public void close() {
        FileLock current = lock;
        lock = null;
        if (current == null) return;
        try { current.release(); } catch (IOException ignored) { }
        try { channel.close(); } catch (IOException ignored) { }
    }
}
