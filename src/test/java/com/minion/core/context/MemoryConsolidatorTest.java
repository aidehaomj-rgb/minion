package com.minion.core.context;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/** §6.2 MemoryConsolidator 验收：三重门各自拦截、锁抢占/回滚、整理合并+索引重建 */
public class MemoryConsolidatorTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private Path root() throws Exception { return tmp.newFolder().toPath(); }

    /** 整理与条目写操作互斥：写操作持锁期间整理要等它结束再取快照。不互斥的话，整理按过期快照写出的索引会被
     *  写操作末尾的“删掉 MEMORY.md”删掉（或反过来把刚删的条目又写回索引），下次整理默认要等 24 小时 */
    @Test public void consolidateWaitsForAnInFlightMutation() throws Exception {
        Path project = root();
        ProjectMemoryStore store = new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry = store.remember("project", "项目约定：报告使用 A4", "用户明确要求");
        store.setVerified(entry.id, true);
        final Object lock = store.mutationLock();
        final java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        Thread writer = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                try { Thread.sleep(600); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                try { store.setDisabled(entry.id, true); }
                catch (java.io.IOException ignored) { }
            }
        }, "mutation-holder");
        writer.start();
        assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS));
        new MemoryConsolidator(project, null, 24).consolidate();
        writer.join(10000);
        Path index = project.resolve(".minion").resolve("memory").resolve("MEMORY.md");
        assertTrue("整理结束后索引应在（写操作已先完成并删除旧索引，整理重写了新的）", Files.isRegularFile(index));
        String text = new String(Files.readAllBytes(index), StandardCharsets.UTF_8);
        assertFalse(text, text.contains("报告使用 A4"));   // 快照取自写操作之后
    }

    /** 时间门：上次整理 <24h 拦截 */
    @Test public void timeGateBlocksFreshConsolidation() throws Exception {
        Path project = root();
        MemoryConsolidator c = new MemoryConsolidator(project, null, 24);
        Path sessions = project.resolve("sessions");
        Files.createDirectories(sessions);
        for (int i = 0; i < 6; i++)
            Files.write(sessions.resolve("s" + i + ".json"), "{}".getBytes(StandardCharsets.UTF_8));
        // 首跑无锁：时间门过、会话门过、拿锁执行（空记忆目录无操作）
        String first = c.tryConsolidate(sessions, System.currentTimeMillis());
        assertNull(first);
        // 立即再跑：时间门拦截
        MemoryConsolidator again = new MemoryConsolidator(project, null, 24);
        String blocked = again.blockedBy(sessions, System.currentTimeMillis());
        assertNotNull(blocked);
        assertTrue(blocked.contains("时间门"));
    }

    /** 会话门：新会话 <5 拦截；排除当前会话 */
    @Test public void sessionGateRequiresFiveFreshSessions() throws Exception {
        Path project = root();
        Path sessions = project.resolve("sessions");
        Files.createDirectories(sessions);
        MemoryConsolidator c = new MemoryConsolidator(project, "current", 24);
        String blocked = c.blockedBy(sessions, System.currentTimeMillis());
        assertNotNull(blocked);
        assertTrue(blocked.contains("会话门"));
        // 5 个其他 + 1 个当前（不计入）
        for (int i = 0; i < 6; i++)
            Files.write(sessions.resolve((i == 0 ? "current" : "s" + i) + ".json"),
                    "{}".getBytes(StandardCharsets.UTF_8));
        String pass = c.sessionGate(sessions, System.currentTimeMillis());
        // 扫描节流：第二次 blockedBy 会命中节流——用新实例验证会话门通过
        assertNull(new MemoryConsolidator(project, "current", 24)
                .sessionGate(sessions, System.currentTimeMillis()));
    }

    /** 进程锁：死 PID（不存在的进程）可抢占；锁内容为本机 PID */
    @Test public void lockGateSeizesDeadHolderPid() throws Exception {
        Path project = root();
        Path lock = project.resolve(".minion").resolve(".consolidate-lock");
        Files.createDirectories(lock.getParent());
        Files.write(lock, "999999999".getBytes(StandardCharsets.UTF_8));   // 必死 PID
        Files.setLastModifiedTime(lock, java.nio.file.attribute.FileTime
                .fromMillis(System.currentTimeMillis() - 2 * 3600_000L));  // >1h 也允许抢占
        MemoryConsolidator c = new MemoryConsolidator(project, null, 24);
        String gate = c.lockGate(System.currentTimeMillis());
        assertNull(gate);
        String holder = new String(Files.readAllBytes(lock), StandardCharsets.UTF_8).trim();
        assertEquals(java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0],
                holder);
    }

    /** 整理只重建派生索引，不直接改写/删除来源条目。 */
    @Test public void consolidateOnlyRebuildsVerifiedIndex() throws Exception {
        Path project = root();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry a=store.remember("project","数据库连接约定：主机 10.0.0.1","用户明确要求");
        ProjectMemoryStore.Entry b=store.remember("project","数据库连接约定：端口 3306","用户明确要求");
        ProjectMemoryStore.Entry c=store.remember("project","独立事实：内容 C","用户明确要求");
        store.setVerified(a.id,true);store.setVerified(b.id,false);store.setVerified(c.id,true);
        Path aFile=Paths.get(store.read(a.id).location);
        String aBefore=new String(Files.readAllBytes(aFile),StandardCharsets.UTF_8);
        Files.createDirectories(project.resolve(".minion/memory"));
        new MemoryConsolidator(project, null, 24).consolidate();
        assertEquals(aBefore,new String(Files.readAllBytes(aFile),StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(Paths.get(store.read(a.id).location)));
        assertTrue(Files.isRegularFile(Paths.get(store.read(b.id).location)));
        String index = new String(Files.readAllBytes(project.resolve(".minion/memory/MEMORY.md")), StandardCharsets.UTF_8);
        assertTrue(index.contains("数据库连接约定"));
        assertTrue(index.contains("独立事实"));
        assertFalse(index.contains("端口 3306"));
        assertFalse(index.contains("MINION-METADATA"));
    }

    @Test public void sourceMutationInvalidatesDerivedMemoryIndexImmediately() throws Exception {
        Path project = root();
        ProjectMemoryStore store=new ProjectMemoryStore(project);
        ProjectMemoryStore.Entry entry=store.remember("project","项目约定：报告使用 A4","用户明确要求");
        store.setVerified(entry.id,true);
        new MemoryConsolidator(project,null,24).consolidate();
        Path index=project.resolve(".minion/memory/MEMORY.md");
        assertTrue(Files.isRegularFile(index));
        store.setDisabled(entry.id,true);
        assertFalse("禁用记忆后不得继续注入旧 MEMORY.md",Files.exists(index));
        new MemoryConsolidator(project,null,24).consolidate();
        assertFalse(new String(Files.readAllBytes(index),StandardCharsets.UTF_8).contains("报告使用 A4"));
    }
}
