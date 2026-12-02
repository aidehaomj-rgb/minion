package com.minion.core.team;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** §8.3 TeammateRunner 验收：启动/状态转换/shutdown_request 停止/stopAll（不跑实际 LLM） */
public class TeammateRunnerTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    /** 启动 teammate → 邮箱收到 shutdown_request → 线程停止 */
    @Test public void teammateLifecycleWithShutdown() throws Exception {
        Path work = tmp.newFolder().toPath();
        com.minion.core.config.Config config =
                com.minion.core.config.Config.load(work);
        TeammateRunner runner = new TeammateRunner(work.toString(), config);

        // 建团队 + 启动 teammate
        TeamMailbox mailbox = new TeamMailbox(
                work.resolve(".minion").resolve("teams"), "test");
        mailbox.create(java.util.Arrays.asList("lead", "worker1"));
        TeammateRunner.Teammate t = runner.start("test", "worker1");
        assertNotNull(t);
        assertTrue(t.thread.isAlive());
        assertEquals("worker1", t.name);

        // 发 shutdown_request → 等线程退出
        mailbox.send("lead", "worker1", "shutdown_request", "收工");
        long deadline = System.currentTimeMillis() + 10000;
        while (t.thread.isAlive() && System.currentTimeMillis() < deadline)
            Thread.sleep(200);
        assertFalse("teammate 应在 shutdown_request 后停止", t.thread.isAlive());
        assertEquals("stopped", t.status);
        runner.stopAll();
    }

    /** 回执写不回去（lead 的邮箱锁被占）：重试后仍失败就记事件、照常 ack——不重放（重放=再跑一遍有副作用的工具），
     *  也不记成“消息处理失败”（那一轮其实成功了） */
    @Test public void undeliverableReplyIsReportedAndStillAcked() throws Exception {
        Path work = tmp.newFolder().toPath();
        com.minion.core.config.Config config = com.minion.core.config.Config.load(work);
        com.minion.core.llm.FakeLlmClient llm = new com.minion.core.llm.FakeLlmClient();
        llm.addTurn("完成：已读 3 个文件");
        com.minion.core.config.ModelConfig mc = new com.minion.core.config.ModelConfig();
        mc.modelName = "fake"; mc.displayName = "fake";
        TeammateRunner runner = new TeammateRunner(work.toString(), config, () -> mc, m -> llm);
        TeamMailbox mailbox = new TeamMailbox(work.resolve(".minion").resolve("teams"), "t2");
        mailbox.create(java.util.Arrays.asList("lead", "worker1"));
        TeammateRunner.Teammate t = runner.start("t2", "worker1");
        Path lock = work.resolve(".minion").resolve("teams").resolve("t2")
                .resolve("inboxes").resolve("lead.json.lock");
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock held = ch.lock()) {
            assertEquals(1, mailbox.send("lead", "worker1", "text", "去看看"));
            long deadline = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < deadline
                    && (!runner.events().toString().contains("reply-undelivered") || !"idle".equals(t.status())))
                Thread.sleep(100);
            assertTrue(runner.events().toString(), runner.events().toString().contains("reply-undelivered"));
            assertFalse(runner.events().toString(), runner.events().toString().contains("message-failed"));
            assertEquals("idle", t.status());
        }
        // 确实 ack 了：worker1 不会再收到这条消息（不会重跑）
        assertTrue(mailbox.receive("worker1").isEmpty());
        assertTrue(mailbox.inboxSnapshot("lead").isEmpty());
        runner.stopAll();
    }

    /** 锁只是被短暂占着：投递会隔 REPLY_RETRY_MS 重试，锁一释放就送达；一直占着则试满 REPLY_ATTEMPTS 次才放弃 */
    @Test public void replyDeliveryRetriesUntilTheLockIsReleased() throws Exception {
        Path work = tmp.newFolder().toPath();
        TeamMailbox mailbox = new TeamMailbox(work.resolve(".minion").resolve("teams"), "t3");
        mailbox.create(java.util.Arrays.asList("lead", "worker1"));
        TeamMailbox.Message msg = new TeamMailbox.Message();
        msg.from = "lead";
        TeammateRunner.Teammate worker = new TeammateRunner.Teammate("t3", "worker1", null, mailbox);
        Path lock = work.resolve(".minion").resolve("teams").resolve("t3")
                .resolve("inboxes").resolve("lead.json.lock");
        final java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
        final java.nio.channels.FileLock held = ch.lock();
        Thread releaser = new Thread(() -> {
            try { Thread.sleep(900); held.release(); ch.close(); }
            catch (Exception e) { throw new RuntimeException(e); }
        }, "release-lead-lock");
        releaser.start();
        try {
            long started = System.currentTimeMillis();
            assertTrue(TeammateRunner.deliverReply(worker, msg, "完成"));
            long elapsed = System.currentTimeMillis() - started;
            assertTrue("第一次投递就成功了（" + elapsed + " 毫秒），没有走到重试", elapsed >= TeammateRunner.REPLY_RETRY_MS);
            assertEquals("完成", mailbox.inboxSnapshot("lead").get(0).text);
        } finally {
            releaser.join(5000);
        }

        // 一直占着：试满次数才放弃
        try (java.nio.channels.FileChannel held2 = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock ignored = held2.lock()) {
            long started = System.currentTimeMillis();
            assertFalse(TeammateRunner.deliverReply(worker, msg, "完成"));
            long elapsed = System.currentTimeMillis() - started;
            assertTrue("只等了 " + elapsed + " 毫秒", elapsed >= TeammateRunner.REPLY_RETRY_MS * (TeammateRunner.REPLY_ATTEMPTS - 1));
        }
        assertEquals(1, mailbox.inboxSnapshot("lead").size());
    }

    /** start 同名 teammate 幂等（活线程不重复启动） */
    @Test public void startSameNameIsIdempotent() throws Exception {
        Path work = tmp.newFolder().toPath();
        com.minion.core.config.Config config =
                com.minion.core.config.Config.load(work);
        TeammateRunner runner = new TeammateRunner(work.toString(), config);
        com.minion.core.team.TeammateRunner.Teammate first = runner.start("test", "w");
        com.minion.core.team.TeammateRunner.Teammate second = runner.start("test", "w");
        assertSame(first, second);
        runner.stopAll();
    }

    @Test public void sameRoleNameCanRunInDifferentTeams() throws Exception {
        Path work = tmp.newFolder().toPath();
        com.minion.core.config.Config config = com.minion.core.config.Config.load(work);
        TeammateRunner runner = new TeammateRunner(work.toString(), config);
        TeammateRunner.Teammate first = runner.start("team-a", "coder");
        TeammateRunner.Teammate second = runner.start("team-b", "coder");
        assertNotSame(first, second);
        assertEquals(2, runner.active().size());
        runner.stopAll();
        assertTrue(runner.active().isEmpty());
    }
}
