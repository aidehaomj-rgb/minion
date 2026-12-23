package com.minion.core.tools.mcp.trust;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 按 mtime + size 热加载的信任目录持有者：文件变化自动重读，损坏时新快照为空目录（不回退旧授权）。 */
public final class McpTrustCatalogSource {
    private static final Map<String, McpTrustCatalogSource> SOURCES = new ConcurrentHashMap<String, McpTrustCatalogSource>();

    private static final class Snapshot {
        final boolean exists;
        final long mtime, size;
        final McpTrustCatalog catalog;
        Snapshot(boolean exists, long mtime, long size, McpTrustCatalog catalog) {
            this.exists = exists; this.mtime = mtime; this.size = size; this.catalog = catalog;
        }
    }

    private final Path file;
    private volatile Snapshot snapshot;

    public McpTrustCatalogSource(Path file) { this.file = file; }

    public Path file() { return file; }

    public static McpTrustCatalogSource shared(Path file) {
        String key = file.toAbsolutePath().normalize().toString();
        McpTrustCatalogSource existing = SOURCES.get(key);
        if (existing != null) return existing;
        McpTrustCatalogSource created = new McpTrustCatalogSource(file);
        McpTrustCatalogSource prev = SOURCES.putIfAbsent(key, created);
        return prev != null ? prev : created;
    }

    public static Path defaultPath() {
        String override = System.getProperty("minion.mcp.trustFile");
        if (override != null && !override.trim().isEmpty()) return java.nio.file.Paths.get(override.trim());
        return com.minion.core.config.Config.jarDir().resolve("mcp-readonly-trust.json");
    }

    public McpTrustCatalog current() {
        long mtime = 0L, size = -1L;
        boolean exists = file != null && Files.isRegularFile(file);
        if (exists) {
            try {
                mtime = Files.getLastModifiedTime(file).toMillis();
                size = Files.size(file);
            } catch (IOException unreadable) { exists = false; }
        }
        Snapshot cur = snapshot;
        if (cur != null && cur.exists == exists && (!exists || (cur.mtime == mtime && cur.size == size))) return cur.catalog;
        synchronized (this) {
            cur = snapshot;
            if (cur != null && cur.exists == exists && (!exists || (cur.mtime == mtime && cur.size == size))) return cur.catalog;
            McpTrustCatalog loaded = exists ? McpTrustCatalog.load(file, System.currentTimeMillis())
                    : McpTrustCatalog.empty("信任文件不存在");
            snapshot = new Snapshot(exists, mtime, size, loaded);
            return loaded;
        }
    }

    /** 显式作废缓存（测试或外部通知立即重读用）。 */
    public void invalidate() { snapshot = null; }
}
