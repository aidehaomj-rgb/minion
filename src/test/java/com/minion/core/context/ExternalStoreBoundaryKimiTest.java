package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** ExternalToolResultStore 独立边界测试：emoji maxChars=1 连续读、junction 清理穿透、半写残片重写与链接拒绝。 */
public class ExternalStoreBoundaryKimiTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void emojiMaxCharsOneLoopReturnsExactTextInFiniteSteps() {
        Path ws = tmp.getRoot().toPath();
        ExternalToolResultStore store = new ExternalToolResultStore(ws, "sess-emoji");
        String original = "甲a\uD83D\uDE00乙\uD83C\uDF89\uD83D\uDE03c\uD83D\uDC36尾";
        ExternalToolResultStore.ExternalResult ext = store.externalize(original, "unit");
        assertTrue(ext.message, ext.ok);

        StringBuilder rebuilt = new StringBuilder();
        int offset = 0, steps = 0;
        while (true) {
            ExternalToolResultStore.ReadResult r = store.read("sess-emoji", ext.handle, offset, 1);
            assertTrue(r.errorCategory, r.ok);
            assertFalse("非末页不允许空内容", r.hasMore && r.content.isEmpty());
            assertTrue("hasMore 时 nextOffset 必须严格前进", !r.hasMore || r.nextOffset > offset);
            rebuilt.append(r.content);
            steps++;
            assertTrue("步数有限不死循环", steps <= original.length() + 4);
            if (!r.hasMore) break;
            offset = r.nextOffset;
        }
        assertEquals(original, rebuilt.toString());
        assertEquals(original.codePointCount(0, original.length()), steps);
        assertEquals(9, steps);
    }

    @Test public void emojiCodePointCountMatchesChunkCount() {
        ExternalToolResultStore store = new ExternalToolResultStore(tmp.getRoot().toPath(), "sess-cp");
        String s = "\uD83D\uDE00\uD83D\uDE00x";
        String h = store.externalize(s, "t").handle;
        StringBuilder b = new StringBuilder(); int off = 0, n = 0;
        while (true) {
            ExternalToolResultStore.ReadResult r = store.read("sess-cp", h, off, 1);
            assertTrue(r.ok); assertFalse(r.content.isEmpty());
            b.append(r.content); n++;
            if (!r.hasMore) break;
            assertTrue(r.nextOffset > off); off = r.nextOffset;
        }
        assertEquals(3, n);
        assertEquals(s, b.toString());
    }

    private static boolean makeJunction(Path link, Path target) {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) return false;
        try {
            Process p = new ProcessBuilder("cmd.exe", "/d", "/s", "/c",
                    "mklink /J \"" + link + "\" \"" + target + "\"").redirectErrorStream(true).start();
            byte[] buf = new byte[1024];
            while (p.getInputStream().read(buf) >= 0) { /* drain */ }
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0 && Files.exists(link);
        } catch (Exception e) { return false; }
    }

    @Test public void cleanupDoesNotTraverseJunctionIntoOutsideDirectory() throws Exception {
        Path base = tmp.newFolder("jbase").toPath();
        Path ws = base.resolve("ws"); Files.createDirectories(ws);
        Path outside = base.resolve("outside-target"); Files.createDirectories(outside);
        Path victim = outside.resolve("victim.txt");
        Files.write(victim, "outside-precious".getBytes(StandardCharsets.UTF_8));
        long ancient = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(10);
        Files.setLastModifiedTime(victim, FileTime.fromMillis(ancient));

        ExternalToolResultStore store = new ExternalToolResultStore(ws, "sess-j", 65536, 16, 60_000L);
        ExternalToolResultStore.ExternalResult ext = store.externalize("store-owned", "t");
        Path sessionDir = store.sessionDir();
        assertTrue(Files.exists(sessionDir.resolve(ext.handle + ".txt")));
        Files.setLastModifiedTime(sessionDir.resolve(ext.handle + ".txt"), FileTime.fromMillis(ancient));
        Files.setLastModifiedTime(sessionDir.resolve(ext.handle + ".meta.json"), FileTime.fromMillis(ancient));

        Path link = sessionDir.resolve("linked-dir");
        boolean junction = makeJunction(link, outside);
        if (junction) {
            assertFalse(Files.isSymbolicLink(link));
        }

        store.cleanupExpiredRetention();
        ExternalToolResultStore.cleanupExpired(ws, 60_000L);

        assertTrue("junction 目标目录内文件绝不能被删", Files.exists(victim, LinkOption.NOFOLLOW_LINKS));
        assertEquals("outside-precious", new String(Files.readAllBytes(victim), StandardCharsets.UTF_8));
        assertFalse("自身过期外置文件正常清理", Files.exists(sessionDir.resolve(ext.handle + ".txt")));
    }

    @Test public void halfWrittenRegularFragmentsAreCleanedAndRewritten() throws Exception {
        Path ws = tmp.newFolder("frag-ws").toPath();
        ExternalToolResultStore store = new ExternalToolResultStore(ws, "sess-frag");
        String text = "完整原文内容 hello 半写恢复 \uD83D\uDE00";
        ExternalToolResultStore.ExternalResult first = store.externalize(text, "t");
        assertTrue(first.ok);
        Path dir = store.sessionDir();
        Path txt = dir.resolve(first.handle + ".txt");
        Path meta = dir.resolve(first.handle + ".meta.json");

        // 1) 只剩 .txt（崩溃在写 meta 之前）且内容残缺
        assertTrue(Files.exists(meta));
        Files.deleteIfExists(meta);
        Files.write(txt, "partial".getBytes(StandardCharsets.UTF_8));
        ExternalToolResultStore.ExternalResult r1 = store.externalize(text, "t");
        assertTrue(r1.message, r1.ok);
        assertEquals(first.handle, r1.handle);
        assertEquals(text, readAll(store, r1.handle));

        // 2) 只剩损坏 .meta.json（.txt 缺失）
        Files.deleteIfExists(txt);
        Files.write(meta, "{broken".getBytes(StandardCharsets.UTF_8));
        ExternalToolResultStore.ExternalResult r2 = store.externalize(text, "t");
        assertTrue(r2.message, r2.ok);
        assertEquals(text, readAll(store, r2.handle));

        // 3) 完整 pair 重复外置幂等复用句柄
        ExternalToolResultStore.ExternalResult r3 = store.externalize(text, "t");
        assertTrue(r3.ok);
        assertEquals(r2.handle, r3.handle);
    }

    @Test public void linkOrReparseAtTargetStillRejectedAndTargetUntouched() throws Exception {
        Path base = tmp.newFolder("sec-ws").toPath();
        Path ws = base.resolve("ws"); Files.createDirectories(ws);
        Path outside = base.resolve("outside-dir"); Files.createDirectories(outside);
        ExternalToolResultStore store = new ExternalToolResultStore(ws, "sess-sec");
        String text = "security-check-content";
        // 先拿到确定性 handle（正常写一次），再制造链接残片并测试同内容重写拒绝
        String handle = store.externalize(text, "t").handle;
        Path txt = store.sessionDir().resolve(handle + ".txt");
        Path meta = store.sessionDir().resolve(handle + ".meta.json");
        Files.deleteIfExists(txt);
        Files.deleteIfExists(meta);

        boolean junctionAtTxt = makeJunction(txt, outside); // 目录 junction 放在 .txt 路径上：reparse point 必拒
        if (!junctionAtTxt) {
            org.junit.Assume.assumeTrue("当前环境不能创建 junction/symlink，跳过链接拒绝断言", false);
            return;
        }
        ExternalToolResultStore.ExternalResult bad = store.externalize(text, "t");
        assertFalse(bad.ok);
        assertEquals(ExternalToolResultStore.ERR_STORAGE, bad.errorCategory);
        assertTrue("junction 目录未被清空或替换", Files.isDirectory(txt, LinkOption.NOFOLLOW_LINKS));
        assertTrue("外部目标目录未被删改", Files.exists(outside));

        // symlink（有权限时同样验证拒绝，不穿透目标文件）
        Files.deleteIfExists(txt);
        Path outsideFile = outside.resolve("outside.txt");
        Files.write(outsideFile, "outside-data".getBytes(StandardCharsets.UTF_8));
        boolean symlinkMade = false;
        try {
            Files.createSymbolicLink(txt, outsideFile);
            symlinkMade = true;
        } catch (Exception unsupportedOrPrivilege) { /* 无符号链接权限时 junction 断言已覆盖 */ }
        if (symlinkMade) {
            ExternalToolResultStore.ExternalResult badLink = store.externalize(text, "t");
            assertFalse(badLink.ok);
            assertEquals(ExternalToolResultStore.ERR_STORAGE, badLink.errorCategory);
            assertTrue(Files.isSymbolicLink(txt));
            assertEquals("outside-data", new String(Files.readAllBytes(outsideFile), StandardCharsets.UTF_8));
            Files.deleteIfExists(txt);
        }

        // 清理残片后原内容可重写恢复
        Files.deleteIfExists(txt);
        assertTrue(store.externalize(text, "t").ok);
    }

    private static String readAll(ExternalToolResultStore store, String handle) {
        StringBuilder sb = new StringBuilder(); int off = 0;
        while (true) {
            ExternalToolResultStore.ReadResult r = store.read(store.sessionId(), handle, off, 5);
            assertTrue(r.errorCategory, r.ok);
            sb.append(r.content);
            if (!r.hasMore) return sb.toString();
            off = r.nextOffset;
        }
    }
}
