package com.minion.core.agent;

import com.minion.Main;
import com.minion.core.config.WorkspaceManager;
import com.minion.core.storage.SessionStore;
import com.minion.core.tools.OutputDump;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import static org.junit.Assert.*;

/** 2.4.45 启动提速：产物清理的引用集后台收集；清理线程等到完整引用集才删，等不到一律保留。 */
public class ArtifactCleanupAsyncGuardTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final long TEN_DAYS = 10L * 86400 * 1000;

    private Path expiredFile(Path dir, String name) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, new byte[]{1});
        Files.setLastModifiedTime(p, FileTime.fromMillis(System.currentTimeMillis() - TEN_DAYS));
        return p;
    }

    private Path tmpSessionDir(Path jarDir) throws Exception {
        Path dir = jarDir.resolve(".session").resolve("tmp").resolve("s1");
        Files.createDirectories(dir);
        return dir;
    }

    /** 默认工作空间里一个会话，它的产物登记引用 given 路径 */
    private void saveSessionReferencing(Path jarDir, Path referenced) throws Exception {
        Path workDir = temp.newFolder("ws").toPath();
        Session s = Session.create(workDir.toString(), "test-model");
        GeneratedArtifact a = new GeneratedArtifact();
        a.path = referenced.toString();
        a.kind = GeneratedArtifact.DELIVERABLE;
        a.title = referenced.getFileName().toString();
        a.taskId = s.taskState.id;
        a.revision = 1L;
        a.updatedAt = System.currentTimeMillis();
        a.size = Files.size(referenced);
        s.registerArtifact(a);
        new SessionStore(WorkspaceManager.sessionDirFor(jarDir, "default")).save(s);
    }

    /** 后台收集完成后清理与旧版等价：被引用的旧文件保留，无引用的旧文件删除 */
    @Test public void unreferencedAndReferencedOldFilesRespectKeepAfterAsyncBuild() throws Exception {
        Path jarDir = temp.newFolder("jar").toPath();
        Path dir = tmpSessionDir(jarDir);
        Path referenced = expiredFile(dir, "referenced.txt");
        Path unreferenced = expiredFile(dir, "unreferenced.txt");
        saveSessionReferencing(jarDir, referenced);

        Predicate<Path> keep = Main.artifactCleanupGuardAsync(jarDir, WorkspaceManager.load(jarDir));
        OutputDump.cleanup(jarDir.resolve(".session").resolve("tmp"), OutputDump.RETENTION_MS, keep);

        assertTrue("被产物引用的旧文件保留", Files.exists(referenced));
        assertFalse("无引用的旧文件删除", Files.exists(unreferenced));
    }

    /** 引用集构建抛异常：过期文件一个都不删 */
    @Test public void exceptionalFutureKeepsAllExpiredFiles() throws Exception {
        Path jarDir = temp.newFolder("jar").toPath();
        Path dir = tmpSessionDir(jarDir);
        Path a = expiredFile(dir, "a.txt");
        Path b = expiredFile(dir, "b.txt");
        CompletableFuture<Predicate<Path>> failed = new CompletableFuture<Predicate<Path>>();
        failed.completeExceptionally(new RuntimeException("simulated io error"));

        OutputDump.cleanup(jarDir.resolve(".session").resolve("tmp"), OutputDump.RETENTION_MS,
                Main.keepPredicateFromFuture(failed, 1000));

        assertTrue(Files.exists(a));
        assertTrue(Files.exists(b));
    }

    /** 引用集在等待时限内没建好：判定恒为保留，过期文件一个都不删（Future.get 到时抛超时，不靠计时） */
    @Test public void timeoutFutureKeepsAllExpiredFiles() throws Exception {
        Path jarDir = temp.newFolder("jar").toPath();
        Path dir = tmpSessionDir(jarDir);
        Path a = expiredFile(dir, "a.txt");
        Path b = expiredFile(dir, "b.txt");
        CompletableFuture<Predicate<Path>> uncompleted = new CompletableFuture<Predicate<Path>>();

        Predicate<Path> keep = Main.keepPredicateFromFuture(uncompleted, 30);
        assertTrue(keep.test(a));
        assertTrue(keep.test(jarDir.resolve("never-seen.txt")));
        OutputDump.cleanup(jarDir.resolve(".session").resolve("tmp"), OutputDump.RETENTION_MS, keep);

        assertTrue(Files.exists(a));
        assertTrue(Files.exists(b));
    }

    /** 取消 → null；等待中被中断 → null 且中断标志保留 */
    @Test public void cancelledAndInterruptedReturnNullAndRestoreFlag() throws Exception {
        CompletableFuture<Predicate<Path>> cancelled = new CompletableFuture<Predicate<Path>>();
        assertTrue(cancelled.cancel(false));
        assertNull(Main.awaitCleanupKeep(cancelled, 1000));

        CompletableFuture<Predicate<Path>> uncompleted = new CompletableFuture<Predicate<Path>>();
        try {
            Thread.currentThread().interrupt();
            assertNull(Main.awaitCleanupKeep(uncompleted, 1000));
            assertTrue("中断标志保留给调用方", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertFalse(Thread.currentThread().isInterrupted());
    }

    /** 已取消的 future 包成判定：恒保留 */
    @Test public void cancelledFutureKeepsEverything() throws Exception {
        CompletableFuture<Predicate<Path>> cancelled = new CompletableFuture<Predicate<Path>>();
        cancelled.cancel(false);
        Predicate<Path> keep = Main.keepPredicateFromFuture(cancelled, 1000);
        assertTrue(keep.test(java.nio.file.Paths.get("x.txt")));
    }

    /** 开关关掉走的同步守卫与后台收集结果一致 */
    @Test public void toggleFalseUsesOriginalSyncGuard() throws Exception {
        Path jarDir = temp.newFolder("jar").toPath();
        Path dir = tmpSessionDir(jarDir);
        Path referenced = expiredFile(dir, "referenced.txt");
        Path unreferenced = expiredFile(dir, "unreferenced.txt");
        saveSessionReferencing(jarDir, referenced);
        WorkspaceManager wm = WorkspaceManager.load(jarDir);

        Predicate<Path> sync = Main.artifactCleanupGuard(jarDir, wm);
        Predicate<Path> async = Main.artifactCleanupGuardAsync(jarDir, wm);
        for (Path p : Arrays.asList(referenced, unreferenced, dir.resolve("无关.txt"))) {
            assertEquals("同步与后台收集对 " + p + " 的判定一致", sync.test(p), async.test(p));
        }
        assertTrue(async.test(referenced));
        assertFalse(async.test(unreferenced));
    }

    /** 判定本身抛异常时也保留（双保险） */
    @Test public void failingKeepPredicateIsTreatedAsKeep() throws Exception {
        CompletableFuture<Predicate<Path>> done = CompletableFuture.completedFuture(
                (Predicate<Path>) p -> { throw new IllegalStateException("registry unreadable"); });
        assertTrue(Main.keepPredicateFromFuture(done, 1000).test(java.nio.file.Paths.get("x.txt")));
    }
}
