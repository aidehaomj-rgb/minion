package com.minion.core.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 按 (真实路径, mtime, 大小) 缓存小文本文件的读取结果。每轮请求都要读的 project.md、项目指令这类文件
 * 没改过就不再反复读盘解码；改过（mtime 或大小变化）立即重读。
 *
 * <p>刚修改不到 {@link #STABLE_AFTER_MS} 的文件不进缓存：文件时间戳的刻度比墙钟粗（NTFS 约 1~15 毫秒，
 * FAT32 / exFAT 的 U 盘是 2 秒），同一刻度内连续两次写入可能 mtime 与大小都不变，这类文件每次都实读。
 */
public final class CachedTextFile {
    /** 修改后超过这个时间才认为稳定、可以缓存；取值盖过 FAT32 的 2 秒刻度 */
    static final long STABLE_AFTER_MS = 4000;
    private static final int MAX_ENTRIES = 256;
    private static final ConcurrentMap<String, Cached> CACHE = new ConcurrentHashMap<String, Cached>();

    private CachedTextFile() { }

    /** 把字节解码成文本；解码方式由调用方决定（严格 UTF-8、GBK 回退等） */
    public interface Decoder {
        String decode(byte[] bytes) throws IOException;
    }

    private static final class Cached {
        final long modified;
        final long size;
        final String text;
        Cached(long modified, long size, String text) {
            this.modified = modified;
            this.size = size;
            this.text = text;
        }
    }

    /** 读取（必要时解码并缓存）。文件不存在或不可读时抛 IOException，与直接读盘一致。 */
    public static String read(Path file, Decoder decoder) throws IOException {
        Path real = file.toRealPath();
        BasicFileAttributes attrs = Files.readAttributes(real, BasicFileAttributes.class);
        long modified = attrs.lastModifiedTime().toMillis();
        String key = real.toString();
        Cached hit = CACHE.get(key);
        if (hit != null && hit.modified == modified && hit.size == attrs.size()) return hit.text;
        String text = decoder.decode(Files.readAllBytes(real));
        if (System.currentTimeMillis() - modified >= STABLE_AFTER_MS) {
            if (CACHE.size() >= MAX_ENTRIES) CACHE.clear();
            CACHE.put(key, new Cached(modified, attrs.size(), text));
        }
        return text;
    }

    /** 测试用：当前缓存的条目数 */
    public static int cachedEntries() { return CACHE.size(); }

    /** 测试用：清空缓存 */
    public static void clear() { CACHE.clear(); }
}
