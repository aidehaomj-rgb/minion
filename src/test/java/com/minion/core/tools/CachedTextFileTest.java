package com.minion.core.tools;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 2026-12-07 W1：每轮请求都要读的小文本文件（project.md、项目指令）按 (mtime, 大小) 缓存。
 * 没改过不再读盘解码；改过必须立刻读到新内容。
 */
public class CachedTextFileTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Before public void clearCache() { CachedTextFile.clear(); }

    private static final CachedTextFile.Decoder UTF8 = bytes -> new String(bytes, StandardCharsets.UTF_8);

    private Path file(String name, String text) throws Exception {
        Path p = tmp.getRoot().toPath().resolve(name);
        Files.write(p, text.getBytes(StandardCharsets.UTF_8));
        return p;
    }

    /** 把 mtime 拨到很久以前，模拟“早就写好、每轮都在读”的 project.md / MINION.md */
    private static void age(Path p, long millisAgo) throws Exception {
        Files.setLastModifiedTime(p, FileTime.fromMillis(System.currentTimeMillis() - millisAgo));
    }

    @Test public void unchangedStableFileIsDecodedOnce() throws Exception {
        Path p = file("a.md", "第一版");
        age(p, 60_000);
        final AtomicInteger decoded = new AtomicInteger();
        CachedTextFile.Decoder counting = bytes -> { decoded.incrementAndGet(); return UTF8.decode(bytes); };
        assertEquals("第一版", CachedTextFile.read(p, counting));
        assertEquals("第一版", CachedTextFile.read(p, counting));
        assertEquals("第一版", CachedTextFile.read(p, counting));
        assertEquals("没改过的文件只解码一次", 1, decoded.get());
    }

    @Test public void editedFileIsReadAgain() throws Exception {
        Path p = file("b.md", "第一版");
        age(p, 60_000);
        assertEquals("第一版", CachedTextFile.read(p, UTF8));
        Files.write(p, "第二版（更长）".getBytes(StandardCharsets.UTF_8));
        age(p, 30_000);   // 大小和 mtime 都变了
        assertEquals("第二版（更长）", CachedTextFile.read(p, UTF8));
        Files.write(p, "第三版（更粗）".getBytes(StandardCharsets.UTF_8));
        age(p, 20_000);   // 大小相同、只有 mtime 变了
        assertEquals("第三版（更粗）", CachedTextFile.read(p, UTF8));
    }

    /** 时间戳刻度比墙钟粗：同一刻度内连续两次写入可能 mtime 与大小都不变，所以刚写的文件不进缓存 */
    @Test public void freshlyWrittenFileIsAlwaysReadFromDisk() throws Exception {
        Path p = file("c.md", "aaaa");
        assertEquals("aaaa", CachedTextFile.read(p, UTF8));
        Files.write(p, "bbbb".getBytes(StandardCharsets.UTF_8));
        assertEquals("bbbb", CachedTextFile.read(p, UTF8));
        assertEquals("刚写的文件不进缓存", 0, CachedTextFile.cachedEntries());
    }

    @Test public void missingFileRaisesIOExceptionLikeDirectRead() throws Exception {
        Path missing = tmp.getRoot().toPath().resolve("nope.md");
        try {
            CachedTextFile.read(missing, UTF8);
            fail("文件不存在应当抛 IOException");
        } catch (IOException expected) {
            // 与直接读盘一致：调用方按“读不到”处理
        }
    }
}
