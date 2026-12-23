package com.minion.core.context;

import com.minion.core.agent.ToolOutputStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 验证 ExternalToolResultStore（tool-results-ext）与基线 ToolOutputStore（tool-results）双向零误删。 */
public class ExternalVsToolOutputStoreIsolationTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static String text(String marker, int chars) {
        StringBuilder sb = new StringBuilder(chars + 64);
        sb.append("BEGIN_").append(marker).append('\n');
        while (sb.length() < chars) sb.append("0123456789abcdef-ASCII-PAYLOAD-");
        sb.setLength(chars - 32);
        sb.append("\nEND_").append(marker).append('_').append("TAIL");
        return sb.toString();
    }

    private static final class Archive {
        final Path file;
        final String content;
        Archive(Path file, String content) { this.file = file; this.content = content; }
    }

    private static List<Archive> writeToolOutputs(Path workDir, String sessionId, int count) throws Exception {
        ToolOutputStore tos = new ToolOutputStore(workDir.toString(), sessionId);
        List<Archive> out = new ArrayList<Archive>();
        for (int i = 0; i < count; i++) {
            String original = text("TOS-" + i + "-", 9000 + i * 137);
            String ptr = tos.forContext(original);
            int a = ptr.indexOf("完整内容已保存: ");
            int b = a >= 0 ? ptr.indexOf("。需要时用 Read", a + 10) : -1;
            assertTrue("forContext 应返回真实存档指针: " + ptr, a >= 0 && b > a);
            Path file = Paths.get(ptr.substring(a + "完整内容已保存: ".length(), b));
            assertTrue(Files.isRegularFile(file));
            assertTrue("返回指针指向文件当前可读回原文",
                    original.equals(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
            out.add(new Archive(file, original));
        }
        return out;
    }

    private static void assertArchivesIntact(List<Archive> archives) throws Exception {
        for (Archive a : archives) {
            assertTrue("ToolOutputStore 存档必须仍在: " + a.file, Files.exists(a.file));
            assertEquals(a.content, new String(Files.readAllBytes(a.file), StandardCharsets.UTF_8));
        }
    }

    private static String readViaStore(ExternalToolResultStore store, String sessionId, String handle) {
        StringBuilder sb = new StringBuilder();
        int off = 0;
        while (true) {
            ExternalToolResultStore.ReadResult r = store.read(sessionId, handle, off, 3072);
            assertTrue(r.errorCategory + ":" + r.message, r.ok);
            sb.append(r.content);
            if (!r.hasMore) break;
            assertTrue(r.nextOffset > off);
            off = r.nextOffset;
        }
        return sb.toString();
    }

    private static String readViaContextManager(ContextManager cm, String sessionId, String handle) {
        StringBuilder sb = new StringBuilder();
        int off = 0;
        while (true) {
            ExternalToolResultStore.ReadResult r = cm.readToolResultSegment(sessionId, handle, off, 3072);
            assertTrue(r.errorCategory + ":" + r.message, r.ok);
            sb.append(r.content);
            if (!r.hasMore) break;
            assertTrue(r.nextOffset > off);
            off = r.nextOffset;
        }
        return sb.toString();
    }

    private static List<Path> matching(Path dir, String glob) throws Exception {
        List<Path> list = new ArrayList<Path>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) list.add(p);
        }
        return list;
    }

    @Test public void testA_externalCleanupsNeverDeleteToolOutputArchives() throws Exception {
        Path workDir = tmp.newFolder("iso-a").toPath();
        String sessionId = "iso-sess-a";
        List<Archive> archives = writeToolOutputs(workDir, sessionId, 3);

        ExternalToolResultStore store = new ExternalToolResultStore(workDir, sessionId, 65536L, 16, 60_000L);
        Path sessionDir = store.sessionDir();
        assertTrue(sessionDir.toString().contains("tool-results-ext"));
        assertFalse("外置目录不得位于 ToolOutputStore 的 tool-results 树内",
                sessionDir.startsWith(workDir.resolve(".minion").resolve("tool-results")));

        // 1) 外置溢出淘汰：同时目录里放陌生 .txt / .meta.json 也不被删
        List<String> extHandles = new ArrayList<String>();
        for (int i = 0; i < 4; i++) {
            ExternalToolResultStore.ExternalResult ext = store.externalize(text("ext-init-" + i, 12000), "Read");
            assertTrue(ext.ok);
            extHandles.add(ext.handle);
        }
        Path notes = sessionDir.resolve("notes.txt");
        Path cnNotes = sessionDir.resolve("其它文件.txt");
        Path foreignMeta = sessionDir.resolve("foreign.meta.json");
        Files.write(notes, "keep-notes".getBytes(StandardCharsets.UTF_8));
        Files.write(cnNotes, "keep-cn".getBytes(StandardCharsets.UTF_8));
        Files.write(foreignMeta, "{}".getBytes(StandardCharsets.UTF_8));

        for (int i = 0; i < 25; i++) store.externalize(text("evict-" + i + "-", 12000), "Read");
        assertTrue(Files.exists(notes) && Files.exists(cnNotes) && Files.exists(foreignMeta));
        assertTrue("自身句柄淘汰后 meta 数量不超过上限", matching(sessionDir, "*.meta.json").size() - 1 <= 16);
        assertArchivesIntact(archives);

        // 2) 过期清理（实例 + 静态）：把自身与陌生文件 mtime 都调旧，只清自身命名文件
        long ancient = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(10);
        for (Path p : matching(sessionDir, "*")) Files.setLastModifiedTime(p, FileTime.fromMillis(ancient));
        store.cleanupExpiredRetention();
        ExternalToolResultStore.cleanupExpired(workDir, 60_000L);
        assertTrue(Files.exists(notes) && Files.exists(cnNotes) && Files.exists(foreignMeta));
        assertArchivesIntact(archives);

        // 3) cleanupSession：清自己的目录树，不碰 .minion/tool-results 兄弟树
        ExternalToolResultStore.ExternalResult fresh = store.externalize(text("fresh-for-cleanup", 12000), "Read");
        assertTrue(fresh.ok);
        assertTrue(store.read(sessionId, fresh.handle, 0, 20000).ok);
        store.cleanupSession();
        assertFalse(Files.exists(sessionDir.resolve(fresh.handle + ".txt")));
        assertTrue(Files.isDirectory(workDir.resolve(".minion/tool-results")));
        assertArchivesIntact(archives);
    }

    @Test public void testB_toolOutputStoreAggressiveCleanupNeverTouchesExternalResults() throws Exception {
        Path workDir = tmp.newFolder("iso-b").toPath();
        String sessionId = "iso-sess-b";
        List<Archive> archives = writeToolOutputs(workDir, sessionId, 3);

        ContextManager cm = new ContextManager(100000, 0.8, 20, null, 0);
        cm.configureLayeredSession(sessionId, null, workDir);
        ExternalToolResultStore store = cm.externalToolResultStore();
        assertNotNull(store);

        List<String> originals = new ArrayList<String>();
        List<String> handles = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            String original = text("EXT-orig-" + i + "-", 12000 + i * 211);
            ExternalToolResultStore.ExternalResult ext = store.externalize(original, "Read");
            assertTrue(ext.ok);
            originals.add(original);
            handles.add(ext.handle);
        }

        Thread.sleep(50L);
        int deleted = ToolOutputStore.cleanup(workDir, 0L);
        assertTrue("确认基线 cleanup(workDir,0) 确实执行并删光了 tool-results 下的过期 txt", deleted >= 3);
        for (Archive a : archives) assertFalse("基线自身的存档按预期被清掉", Files.exists(a.file));

        for (int i = 0; i < handles.size(); i++) {
            String h = handles.get(i);
            Path txt = store.sessionDir().resolve(h + ".txt");
            Path meta = store.sessionDir().resolve(h + ".meta.json");
            assertTrue("外置正文 .txt 100% 保留", Files.isRegularFile(txt));
            assertTrue("外置 meta.json 100% 保留", Files.isRegularFile(meta));
            assertEquals("store.read 全文一致", originals.get(i), readViaStore(store, sessionId, h));
            assertEquals("ContextManager.readToolResultSegment 全文一致", originals.get(i),
                    readViaContextManager(cm, sessionId, h));
        }
        assertFalse("跨会话拒绝断言不弱化", cm.readToolResultSegment("foreign-session", handles.get(0), 0, 100).ok);
    }

    @Test public void testC_unknownFilesInSessionDirSurviveEveryExternalDeletionPath() throws Exception {
        Path workDir = tmp.newFolder("iso-c").toPath();
        ExternalToolResultStore store = new ExternalToolResultStore(workDir, "iso-sess-c", 65536L, 16, 60_000L);
        ExternalToolResultStore.ExternalResult first = store.externalize(text("seed", 12000), "Read");
        assertTrue(first.ok);
        Path dir = store.sessionDir();

        Path notes = dir.resolve("notes.txt");
        Path cnNotes = dir.resolve("其它文件.txt");
        Path shortHandleTxt = dir.resolve("abc.txt");
        Path foreignMeta = dir.resolve("random.meta.json");
        Files.write(notes, "foreign-notes".getBytes(StandardCharsets.UTF_8));
        Files.write(cnNotes, "foreign-cn".getBytes(StandardCharsets.UTF_8));
        Files.write(shortHandleTxt, "foreign-short".getBytes(StandardCharsets.UTF_8));
        Files.write(foreignMeta, "{\"foreign\":true}".getBytes(StandardCharsets.UTF_8));

        Path ownTmp = dir.resolve(first.handle + ".meta.json." + UUID.randomUUID() + ".tmp");
        Files.write(ownTmp, "tmp-fragment".getBytes(StandardCharsets.UTF_8));

        long ancient = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(10);
        for (Path p : matching(dir, "*")) Files.setLastModifiedTime(p, FileTime.fromMillis(ancient));

        store.cleanupExpiredRetention();
        assertFalse("自身过期 owned 文件被删", Files.exists(dir.resolve(first.handle + ".txt")));
        assertFalse("自身 owned 临时 .tmp 被删", Files.exists(ownTmp));
        assertTrue(Files.exists(notes) && Files.exists(cnNotes) && Files.exists(shortHandleTxt) && Files.exists(foreignMeta));

        ExternalToolResultStore.cleanupExpired(workDir, 60_000L);
        assertTrue(Files.exists(notes) && Files.exists(cnNotes) && Files.exists(shortHandleTxt) && Files.exists(foreignMeta));

        for (int i = 0; i < 25; i++) store.externalize(text("evict-c-" + i + "-", 12000), "Read");
        assertTrue("evictOverflow 不碰陌生 meta/txt", Files.exists(foreignMeta) && Files.exists(notes));
        assertEquals("foreign-notes", new String(Files.readAllBytes(notes), StandardCharsets.UTF_8));
        assertEquals("foreign-cn", new String(Files.readAllBytes(cnNotes), StandardCharsets.UTF_8));

        store.cleanupSession();
        assertTrue("cleanupSession 不删非自有命名陌生文件", Files.exists(notes));
        assertTrue(Files.exists(cnNotes) && Files.exists(shortHandleTxt) && Files.exists(foreignMeta));
        assertEquals("foreign-notes", new String(Files.readAllBytes(notes), StandardCharsets.UTF_8));
    }
}
