package com.minion.core.storage;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * session.cleanupPeriodDays 会话过期清理（P1-D）：
 * 0=关闭；days>0 时只清理「最后活动时间（快照 mtime 与 .events/&lt;id&gt;/*.json 最大 mtime 的较大者）早于 cutoff、
 * 且 id 不在 protectedIds 中、无会话锁文件、近期 ACTIVE_WRITE_GRACE_MS 内无写入」的 SessionStore 已知落盘文件，并同步 .session-index。
 * 永不跟随符号链接 / junction（重解析点只删链接本身，绝不递归目标），不碰 .session-index、未知文件与未过期会话。
 */
public final class SessionCleanup {
    /** 最近 6 小时内有写入（快照、队列、事件或目录活动）的会话视为仍活跃，即使不在当前窗口保护名单也跳过。 */
    public static final long ACTIVE_WRITE_GRACE_MS = TimeUnit.HOURS.toMillis(6);

    private SessionCleanup() { }

    /** 返回清理掉的会话个数（不是文件数）；非法参数或目录不存在/为符号链接返回 0。 */
    public static int cleanup(Path sessionDir, int days, Set<String> protectedIds, long nowMillis) {
        return cleanupGuarded(sessionDir, days, () -> protectedIds, nowMillis);
    }

    public static int cleanup(Path sessionDir, int days, Set<String> protectedIds) {
        return cleanup(sessionDir, days, protectedIds, System.currentTimeMillis());
    }

    /** 每次候选删除前重新读取保护名单（异步清理期间新加载/恢复的会话同样受保护）。 */
    public static int cleanupGuarded(Path sessionDir, int days, Supplier<Set<String>> protectedSupplier, long nowMillis) {
        if (sessionDir == null || days <= 0 || unsafeOrMissingDir(sessionDir)) return 0;
        long cutoff = nowMillis - TimeUnit.DAYS.toMillis(days);
        long graceCutoff = nowMillis - ACTIVE_WRITE_GRACE_MS;
        Path rootReal;
        try { rootReal = sessionDir.toRealPath(); } catch (IOException | RuntimeException e) { return 0; }
        SessionIndex index = new SessionIndex(sessionDir);
        int cleaned = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(sessionDir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.endsWith(".json") || name.startsWith(".") || name.endsWith(".queue.json") || !isRegularNoLink(entry)) continue;
                String id = name.substring(0, name.length() - 5);
                if (!id.matches("[A-Za-z0-9_-]{1,100}")) continue;
                Set<String> keepNow = protectedIds(protectedSupplier);
                if (keepNow.contains(id) || hasSessionLock(sessionDir, id)) continue;
                long last = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis();
                Path queue = sessionDir.resolve(id + ".queue.json");
                if (isRegularNoLink(queue))
                    last = Math.max(last, Files.getLastModifiedTime(queue, LinkOption.NOFOLLOW_LINKS).toMillis());
                Path eventsDir = sessionDir.resolve(".events").resolve(id);
                if (!unsafeOrMissingDir(eventsDir)) {
                    try (DirectoryStream<Path> evs = Files.newDirectoryStream(eventsDir, "*.json")) {
                        for (Path ev : evs) if (isRegularNoLink(ev))
                            last = Math.max(last, Files.getLastModifiedTime(ev, LinkOption.NOFOLLOW_LINKS).toMillis());
                    }
                }
                if (last <= 0L || last >= cutoff || last >= graceCutoff) continue;
                keepNow = protectedIds(protectedSupplier);
                if (keepNow.contains(id) || hasSessionLock(sessionDir, id)) continue;
                if (!entry.toRealPath().startsWith(rootReal)) continue;
                Files.deleteIfExists(entry);
                if (isRegularNoLink(queue)) Files.deleteIfExists(queue);
                deleteTreeNoFollow(sessionDir.resolve(".history").resolve(id), rootReal);
                deleteTreeNoFollow(eventsDir, rootReal);
                index.deleted(id);
                cleaned++;
            }
        } catch (IOException | RuntimeException ignored) { }
        return cleaned;
    }

    private static Set<String> protectedIds(Supplier<Set<String>> supplier) {
        try {
            Set<String> s = supplier != null ? supplier.get() : null;
            return s == null ? Collections.<String>emptySet() : s;
        } catch (RuntimeException e) { return Collections.singleton(""); }
    }

    private static boolean hasSessionLock(Path sessionDir, String id) {
        return Files.exists(sessionDir.resolve(id + ".lock"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(sessionDir.resolve("." + id + ".lock"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(sessionDir.resolve(".locks").resolve(id + ".lock"), LinkOption.NOFOLLOW_LINKS);
    }

    public static void cleanupAsync(final Path sessionDir, final int days, final Set<String> protectedIds) {
        if (days <= 0) return;
        final Set<String> copy = protectedIds == null ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new java.util.HashSet<String>(protectedIds));
        cleanupAsyncGuarded(sessionDir, days, () -> copy);
    }

    public static void cleanupAsyncGuarded(final Path sessionDir, final int days,
                                           final Supplier<Set<String>> protectedSupplier) {
        if (days <= 0) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { cleanupGuarded(sessionDir, days, protectedSupplier, System.currentTimeMillis()); }
        }, "minion-session-cleanup");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isLinkOrReparse(Path p) {
        try {
            if (Files.isSymbolicLink(p)) return true;
            return isReparsePoint(p);
        } catch (RuntimeException e) { return true; }
    }

    private static boolean isReparsePoint(Path p) {
        try {
            Object attrs = Files.getAttribute(p, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
            return attrs != null && attrs.toString().contains("REPARSE_POINT");
        } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
            try {
                Object rp = Files.getAttribute(p, "windows:reparsePoint", LinkOption.NOFOLLOW_LINKS);
                return Boolean.TRUE.equals(rp);
            } catch (Exception e2) { return false; }
        } catch (Exception e) { return true; }
    }

    private static boolean isRegularNoLink(Path p) {
        try {
            if (isLinkOrReparse(p)) return false;
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile() && !a.isOther();
        } catch (IOException | RuntimeException e) { return false; }
    }

    private static boolean unsafeOrMissingDir(Path p) {
        try {
            if (isLinkOrReparse(p)) return true;
            return !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
        } catch (RuntimeException e) { return true; }
    }

    private static void deleteTreeNoFollow(Path dir, Path rootReal) {
        if (dir == null || rootReal == null) return;
        if (isLinkOrReparse(dir)) {
            try { Files.deleteIfExists(dir); } catch (IOException | RuntimeException ignored) { }
            return;
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (!dir.toRealPath().startsWith(rootReal)) return;
        } catch (IOException | RuntimeException e) { return; }
        try (DirectoryStream<Path> it = Files.newDirectoryStream(dir)) {
            for (Path child : it) {
                if (isLinkOrReparse(child)) {
                    try { Files.deleteIfExists(child); } catch (IOException | RuntimeException ignored) { }
                    continue;
                }
                try { if (!child.toRealPath().startsWith(rootReal)) continue; } catch (IOException | RuntimeException e) { continue; }
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) deleteTreeNoFollow(child, rootReal);
                else if (isRegularNoLink(child)) try { Files.deleteIfExists(child); } catch (IOException ignored) { }
            }
        } catch (IOException | RuntimeException ignored) { }
        try { Files.deleteIfExists(dir); } catch (IOException | RuntimeException ignored) { }
    }
}
