package com.minion.core.storage;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * session.cleanupPeriodDays 会话过期清理（P1-D）：
 * 0=关闭；days>0 时只清理「最后活动时间（快照 mtime 与 .events/&lt;id&gt;/*.json 最大 mtime 的较大者）早于 cutoff、
 * 且 id 不在 protectedIds 中」的 SessionStore 已知落盘文件，并同步 .session-index。
 * 永不跟随符号链接 / junction，不碰 .session-index、未知文件与未过期会话。
 */
public final class SessionCleanup {
    private SessionCleanup() { }

    /** 返回清理掉的会话个数（不是文件数）；非法参数或目录不存在/为符号链接返回 0。 */
    public static int cleanup(Path sessionDir, int days, Set<String> protectedIds, long nowMillis) {
        if (sessionDir == null || days <= 0 || unsafeOrMissingDir(sessionDir)) return 0;
        long cutoff = nowMillis - TimeUnit.DAYS.toMillis(days);
        Set<String> keep = protectedIds == null ? Collections.<String>emptySet() : protectedIds;
        SessionIndex index = new SessionIndex(sessionDir);
        int cleaned = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(sessionDir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.endsWith(".json") || name.startsWith(".") || !isRegularNoLink(entry)) continue;
                String id = name.substring(0, name.length() - 5);
                if (!id.matches("[A-Za-z0-9_-]{1,100}") || keep.contains(id)) continue;
                long last = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis();
                Path eventsDir = sessionDir.resolve(".events").resolve(id);
                if (!unsafeOrMissingDir(eventsDir)) {
                    try (DirectoryStream<Path> evs = Files.newDirectoryStream(eventsDir, "*.json")) {
                        for (Path ev : evs) if (isRegularNoLink(ev))
                            last = Math.max(last, Files.getLastModifiedTime(ev, LinkOption.NOFOLLOW_LINKS).toMillis());
                    }
                }
                if (last >= cutoff || last <= 0L) continue;
                Files.deleteIfExists(entry);
                Files.deleteIfExists(sessionDir.resolve(id + ".queue.json"));
                deleteTreeNoFollow(sessionDir.resolve(".history").resolve(id));
                deleteTreeNoFollow(eventsDir);
                index.deleted(id);
                cleaned++;
            }
        } catch (IOException | RuntimeException ignored) { }
        return cleaned;
    }

    public static int cleanup(Path sessionDir, int days, Set<String> protectedIds) {
        return cleanup(sessionDir, days, protectedIds, System.currentTimeMillis());
    }

    public static void cleanupAsync(final Path sessionDir, final int days, final Set<String> protectedIds) {
        if (days <= 0) return;
        final Set<String> copy = protectedIds == null ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new HashSet<String>(protectedIds));
        Thread t = new Thread(new Runnable() {
            @Override public void run() { cleanup(sessionDir, days, copy); }
        }, "minion-session-cleanup");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isRegularNoLink(Path p) {
        try {
            if (Files.isSymbolicLink(p)) return false;
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile();
        } catch (IOException | RuntimeException e) { return false; }
    }

    private static boolean unsafeOrMissingDir(Path p) {
        try {
            if (Files.isSymbolicLink(p)) return true;
            return !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
        } catch (RuntimeException e) { return true; }
    }

    private static void deleteTreeNoFollow(Path dir) {
        if (dir == null || Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> it = Files.newDirectoryStream(dir)) {
            for (Path child : it) {
                if (Files.isSymbolicLink(child)) continue;
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) deleteTreeNoFollow(child);
                else try { Files.deleteIfExists(child); } catch (IOException ignored) { }
            }
        } catch (IOException | RuntimeException ignored) { }
        try { Files.deleteIfExists(dir); } catch (IOException | RuntimeException ignored) { }
    }
}
