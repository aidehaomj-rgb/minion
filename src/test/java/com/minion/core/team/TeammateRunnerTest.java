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

    /** 回执写不回去（lead 的邮箱锁被占，2026-12-03 开发说明 §4.2）：结果落 outbox、不 ack、不重跑；
     *  锁一释放下一轮先补投，补投成功才推进游标。全程只执行一次。 */
    @Test public void undeliverableReplyStaysInOutboxAndIsRedeliveredWithoutRerun() throws Exception {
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
            while (System.currentTimeMillis() < deadline && !runner.events().toString().contains("reply-undelivered"))
                Thread.sleep(100);
            assertTrue(runner.events().toString(), runner.events().toString().contains("reply-undelivered"));
            assertFalse(runner.events().toString(), runner.events().toString().contains("message-failed"));
            // 不 ack：消息仍在游标之后；结果已落 outbox
            assertEquals("没 ack，消息仍可读到", 1, mailbox.receive("worker1").size());
            java.util.List<TeamDeliveryLedger.OutboxRecord> outbox = mailbox.ledger().outbox("worker1");
            assertEquals(1, outbox.size());
            assertEquals(TeamDeliveryLedger.OUTBOX_PENDING, outbox.get(0).status);
            assertTrue(outbox.get(0).text, outbox.get(0).text.contains("完成：已读 3 个文件"));
            assertEquals("attempt 停在 returned_pending", TeamDeliveryLedger.RETURNED_PENDING,
                    mailbox.ledger().latestFor("worker1", mailbox.receive("worker1").get(0).messageId).status);
        }
        // 锁释放：下一轮补投成功，游标推进，不再重跑
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline && !runner.events().toString().contains("reply-redelivered"))
            Thread.sleep(100);
        assertTrue(runner.events().toString(), runner.events().toString().contains("reply-redelivered"));
        assertTrue(mailbox.receive("worker1").isEmpty());
        assertTrue(mailbox.inboxSnapshot("lead").get(0).text, mailbox.inboxSnapshot("lead").get(0).text.contains("完成：已读 3 个文件"));
        assertEquals(TeamDeliveryLedger.OUTBOX_DELIVERED, mailbox.ledger().outbox("worker1").get(0).status);
        assertEquals("只执行了一次（账本里只有一条尝试）", 1, mailbox.ledger().attempts("worker1").size());
        runner.stopAll();
    }

    /** 崩溃在 ack 前（2026-12-03 §4.2 第 5 条）：重启时 running 的尝试转 interrupted_needs_review，消息不重跑、游标推进、留记录 */
    @Test public void crashBeforeAckIsNotReplayedAfterRestart() throws Exception {
        Path work = tmp.newFolder().toPath();
        com.minion.core.config.Config config = com.minion.core.config.Config.load(work);
        com.minion.core.llm.FakeLlmClient llm = new com.minion.core.llm.FakeLlmClient();
        llm.addTurn("不该被跑到");
        com.minion.core.config.ModelConfig mc = new com.minion.core.config.ModelConfig();
        mc.modelName = "fake"; mc.displayName = "fake";
        TeamMailbox mailbox = new TeamMailbox(work.resolve(".minion").resolve("teams"), "t5");
        mailbox.create(java.util.Arrays.asList("lead", "worker1"));
        assertEquals(1, mailbox.send("lead", "worker1", "text", "上次跑到一半进程没了"));
        String messageId = mailbox.receive("worker1").get(0).messageId;
        // 模拟上一个进程：拿到租约、进入 running，然后消失（没 ack）
        TeamDeliveryLedger stale = mailbox.ledger();
        TeamDeliveryLedger.ExecutionAttempt ghost = stale.begin("worker1", messageId, "ghost-process", false);
        assertNotNull(ghost);
        TeammateRunner runner = new TeammateRunner(work.toString(), config, () -> mc, m -> llm);
        long previousLease = TeamDeliveryLedger.leaseTtlMillis;
        TeamDeliveryLedger.leaseTtlMillis = 1;
        stale.markRunning("worker1", ghost.attemptId, "ghost-process");
        Thread.sleep(20);
        try {
            TeammateRunner.Teammate t = runner.start("t5", "worker1");
            long deadline = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < deadline
                    && !TeamDeliveryLedger.INTERRUPTED_NEEDS_REVIEW.equals(
                    mailbox.ledger().latestFor("worker1", messageId).status))
                Thread.sleep(100);
            assertEquals("不得重跑（没有新尝试）", 1, mailbox.ledger().attempts("worker1").size());
            TeamDeliveryLedger.ExecutionAttempt latest = mailbox.ledger().latestFor("worker1", messageId);
            assertEquals(TeamDeliveryLedger.INTERRUPTED_NEEDS_REVIEW, latest.status);
            assertEquals("unknown", latest.sideEffectStatus);
            assertTrue("没有 delivered outbox 时不得 ack", !mailbox.receive("worker1").isEmpty());
            assertTrue(runner.events().toString(), runner.events().toString().contains("skipped"));
            assertTrue(mailbox.ledger().recoverySummary("worker1").contains("interrupted_needs_review"));
        } finally {
            TeamDeliveryLedger.leaseTtlMillis = previousLease;
            runner.stopAll();
        }
    }

    /** 已证明没开始执行（副作用 none）的终态尝试：允许按原 messageId 新建 attempt，旧的保留审计 */
    @Test public void provedNoSideEffectAttemptCanBeRetriedWithNewAttempt() throws Exception {
        Path work = tmp.newFolder().toPath();
        TeamMailbox mailbox = new TeamMailbox(work.resolve(".minion").resolve("teams"), "t6");
        mailbox.create(java.util.Arrays.asList("lead", "worker1"));
        TeamDeliveryLedger ledger = mailbox.ledger();
        TeamDeliveryLedger.ExecutionAttempt first = ledger.begin("worker1", "m1", "p1", false);
        ledger.finish("worker1", first.attemptId, TeamDeliveryLedger.FAILED, "none", "模型配置缺失，没开始执行");
        assertNull("终态且不允许新建：不重跑", ledger.begin("worker1", "m1", "p2", false));
        TeamDeliveryLedger.ExecutionAttempt second = ledger.begin("worker1", "m1", "p2", true);
        assertNotNull(second);
        assertNotEquals(first.attemptId, second.attemptId);
        assertEquals(2, ledger.attempts("worker1").size());
        assertEquals("旧尝试保留", TeamDeliveryLedger.FAILED, ledger.attempts("worker1").get(0).status);
        // 有副作用不确定的终态：即便 allowNewAttempt 也不重跑
        ledger.finish("worker1", second.attemptId, TeamDeliveryLedger.INTERRUPTED_NEEDS_REVIEW, "unknown", null);
        assertNull(ledger.begin("worker1", "m1", "p3", true));
        // 运行中：绝不重复启动
        TeamDeliveryLedger.ExecutionAttempt live = ledger.begin("worker1", "m2", "p3", false);
        ledger.markRunning("worker1", live.attemptId, "p3");
        assertNull(ledger.begin("worker1", "m2", "p4", true));
    }

    /** 身份（2026-12-03 §4.3）：成员以自己的名义发信；没有身份拒绝；非 lead 不能发 shutdown_request / 建 / 删团队 */
    @Test public void senderIdentityComesFromRuntimeNotFromModel() throws Exception {
        String workDir = tmp.newFolder().toPath().toString();
        TeamMailbox mailbox = new TeamMailbox(TeamTools.teamsRoot(workDir), "alpha");
        mailbox.create(java.util.Arrays.asList("lead", "dev1", "dev2"));
        com.google.gson.JsonObject args = new com.google.gson.JsonParser().parse(
                "{\"team\":\"alpha\",\"from\":\"lead\",\"to\":\"dev2\",\"text\":\"我这边完成了\"}").getAsJsonObject();
        com.minion.core.tools.ToolResult sent = new TeamTools.SendMessageTool(workDir, null, "dev1").execute(args);
        assertTrue(sent.output, sent.ok);
        assertEquals("忽略模型传的 from，用运行时身份", "dev1", mailbox.inboxSnapshot("dev2").get(0).from);
        com.minion.core.tools.ToolResult noIdentity = new TeamTools.SendMessageTool(workDir, null, null).execute(args);
        assertFalse(noIdentity.ok);
        assertTrue(noIdentity.output, noIdentity.output.contains("没有团队身份"));
        assertEquals(1, mailbox.inboxSnapshot("dev2").size());
        com.google.gson.JsonObject shutdown = new com.google.gson.JsonParser().parse(
                "{\"team\":\"alpha\",\"to\":\"dev2\",\"type\":\"shutdown_request\",\"text\":\"停\"}").getAsJsonObject();
        com.minion.core.tools.ToolResult forbidden = new TeamTools.SendMessageTool(workDir, null, "dev1").execute(shutdown);
        assertFalse("成员不能发 shutdown_request", forbidden.ok);
        assertFalse(new TeamTools.TeamCreateTool(workDir, false).execute(args).ok);
        assertFalse(new TeamTools.TeamDeleteTool(workDir, false).execute(args).ok);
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

    @Test public void sameWorkerReusesSessionAcrossMessages()throws Exception{
        Path work=tmp.newFolder().toPath();
        com.minion.core.config.Config config=com.minion.core.config.Config.load(work);
        com.minion.core.llm.FakeLlmClient llm=new com.minion.core.llm.FakeLlmClient();
        llm.addTurn("第一轮结论。"+com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
        llm.addTurn("第二轮已看到第一轮。"+com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
        com.minion.core.config.ModelConfig mc=new com.minion.core.config.ModelConfig();
        mc.modelName="fake";mc.displayName="fake";
        TeammateRunner runner=new TeammateRunner(work.toString(),config,()->mc,m->llm);
        TeamMailbox mailbox=new TeamMailbox(work.resolve(".minion").resolve("teams"),"persist");
        mailbox.create(java.util.Arrays.asList("lead","worker1"));
        runner.start("persist","worker1");
        try{
            mailbox.send("lead","worker1","text","第一条任务");
            awaitDelivered(mailbox,"worker1",1);
            mailbox.send("lead","worker1","text","第二条任务");
            awaitDelivered(mailbox,"worker1",2);
            assertTrue("至少两轮模型请求",llm.requests.size()>=2);
            assertTrue("第二轮请求必须包含第一轮真实结论",
                    llm.requests.get(1).messages.stream().anyMatch(m->
                            m.role==com.minion.core.llm.Message.Role.ASSISTANT
                                    &&m.content!=null&&m.content.contains("第一轮结论")));
            Path workerSession=work.resolve(".minion/teams/persist/workers/worker1/sessions");
            try(java.util.stream.Stream<Path> files=Files.list(workerSession)){
                assertTrue("持久成员必须有会话快照",files.anyMatch(p->p.getFileName().toString().endsWith(".json")));
            }
        }finally{runner.stopAll();}
    }

    @Test public void workerSessionSurvivesRunnerRestart()throws Exception{
        Path work=tmp.newFolder().toPath();
        com.minion.core.config.Config config=com.minion.core.config.Config.load(work);
        com.minion.core.config.ModelConfig mc=new com.minion.core.config.ModelConfig();
        mc.modelName="fake";mc.displayName="fake";
        TeamMailbox mailbox=new TeamMailbox(work.resolve(".minion").resolve("teams"),"restart");
        mailbox.create(java.util.Arrays.asList("lead","worker1"));
        com.minion.core.llm.FakeLlmClient first=new com.minion.core.llm.FakeLlmClient();
        first.addTurn("重启前的结论。"+com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
        TeammateRunner before=new TeammateRunner(work.toString(),config,()->mc,m->first);
        before.start("restart","worker1");
        try{
            mailbox.send("lead","worker1","text","重启前任务");
            awaitDelivered(mailbox,"worker1",1);
        }finally{before.stopAll();}

        com.minion.core.llm.FakeLlmClient after=new com.minion.core.llm.FakeLlmClient();
        after.addTurn("重启后继续。"+com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER);
        TeammateRunner restarted=new TeammateRunner(work.toString(),config,()->mc,m->after);
        restarted.start("restart","worker1");
        try{
            mailbox.send("lead","worker1","text","重启后任务");
            awaitDelivered(mailbox,"worker1",2);
            assertTrue("重启后的第二轮请求应恢复前一轮消息",
                    after.lastRequestMessages.stream().anyMatch(m->
                            m.role==com.minion.core.llm.Message.Role.ASSISTANT
                                    &&m.content!=null&&m.content.contains("重启前的结论")));
        }finally{restarted.stopAll();}
    }

    @Test public void stoppingOneTeammateDoesNotStopSibling()throws Exception{
        Path work=tmp.newFolder().toPath();
        com.minion.core.config.Config config=com.minion.core.config.Config.load(work);
        TeammateRunner runner=new TeammateRunner(work.toString(),config);
        new TeamMailbox(work.resolve(".minion").resolve("teams"),"owns").create(
                java.util.Arrays.asList("lead","worker1","worker2"));
        TeammateRunner.Teammate one=runner.start("owns","worker1");
        TeammateRunner.Teammate two=runner.start("owns","worker2");
        try{
            runner.stop("worker1");
            assertFalse(one.thread.isAlive());
            assertTrue("停止一个成员不能关闭另一个成员的线程",two.thread.isAlive());
        }finally{runner.stopAll();}
    }

    @Test public void resultPersistenceFailureNeverAcksTheMessage()throws Exception{
        Path work=tmp.newFolder().toPath();
        com.minion.core.config.Config config=com.minion.core.config.Config.load(work);
        com.minion.core.llm.FakeLlmClient llm=new com.minion.core.llm.FakeLlmClient();
        llm.addTurn("结果正文已经生成");
        com.minion.core.config.ModelConfig mc=new com.minion.core.config.ModelConfig();
        mc.modelName="fake";mc.displayName="fake";
        TeamMailbox mailbox=new TeamMailbox(work.resolve(".minion").resolve("teams"),"persist-fail");
        mailbox.create(java.util.Arrays.asList("lead","worker1"));
        Path blockedOutbox=work.resolve(".minion/teams/persist-fail/outbox");
        Files.write(blockedOutbox,new byte[]{1});
        TeammateRunner runner=new TeammateRunner(work.toString(),config,()->mc,m->llm);
        runner.start("persist-fail","worker1");
        try{
            mailbox.send("lead","worker1","text","生成结果");
            long deadline=System.currentTimeMillis()+20000;
            while(System.currentTimeMillis()<deadline&&!runner.events().toString().contains("persistence-failed"))
                Thread.sleep(100);
            assertTrue(runner.events().toString(),runner.events().toString().contains("persistence-failed"));
            assertEquals("outbox 落盘失败时必须保留未 ack 的原消息",1,mailbox.receive("worker1").size());
        }finally{runner.stopAll();}
    }

    @Test public void deadLetterIsNotAcknowledgedAsDelivered()throws Exception{
        Path work=tmp.newFolder().toPath();
        com.minion.core.config.Config config=com.minion.core.config.Config.load(work);
        com.minion.core.llm.FakeLlmClient llm=new com.minion.core.llm.FakeLlmClient();
        llm.addTurn("完成，但回执投不出去");
        com.minion.core.config.ModelConfig mc=new com.minion.core.config.ModelConfig();
        mc.modelName="fake";mc.displayName="fake";
        TeamMailbox mailbox=new TeamMailbox(work.resolve(".minion").resolve("teams"),"dead");
        mailbox.create(java.util.Arrays.asList("lead","worker1"));
        TeammateRunner runner=new TeammateRunner(work.toString(),config,()->mc,m->llm);
        int previous=TeamDeliveryLedger.maxDeliveryAttempts;
        TeamDeliveryLedger.maxDeliveryAttempts=1;
        Path lock=work.resolve(".minion/teams/dead/inboxes/lead.json.lock");
        try(java.nio.channels.FileChannel ch=java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.WRITE);
            java.nio.channels.FileLock held=ch.lock()){
            runner.start("dead","worker1");
            mailbox.send("lead","worker1","text","执行并回执");
            long deadline=System.currentTimeMillis()+20000;
            while(System.currentTimeMillis()<deadline&&mailbox.ledger().deadLetters("worker1").isEmpty())
                Thread.sleep(100);
            assertEquals("投递超界应进入 dead_letter",1,mailbox.ledger().deadLetters("worker1").size());
            assertEquals("dead_letter 不是 delivered，不能 ack",1,mailbox.receive("worker1").size());
            assertEquals(0,mailbox.inboxSnapshot("lead").size());
        }finally{
            TeamDeliveryLedger.maxDeliveryAttempts=previous;
            runner.stopAll();
        }
    }

    @Test public void sameWorkerCannotBeConsumedByTwoRunners()throws Exception{
        Path work=tmp.newFolder().toPath();
        com.minion.core.config.Config config=com.minion.core.config.Config.load(work);
        TeamMailbox mailbox=new TeamMailbox(work.resolve(".minion").resolve("teams"),"one-owner");
        mailbox.create(java.util.Arrays.asList("lead","worker1"));
        mailbox.send("lead","worker1","text","只允许一个消费者");
        Path lock=work.resolve(".minion/teams/one-owner/workers/worker1.runner.lock");
        Files.createDirectories(lock.getParent());
        try(java.nio.channels.FileChannel ch=java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.WRITE);
            java.nio.channels.FileLock held=ch.lock()){
            TeammateRunner runner=new TeammateRunner(work.toString(),config);
            try{
                TeammateRunner.Teammate t=runner.start("one-owner","worker1");
                long deadline=System.currentTimeMillis()+10000;
                while(System.currentTimeMillis()<deadline&&!runner.events().toString().contains("worker-lock"))
                    Thread.sleep(50);
                assertTrue(runner.events().toString(),runner.events().toString().contains("worker-lock"));
                assertEquals("recovery_required",t.status);
                assertEquals("未持有成员锁的 Runner 不得消费并 ack",1,mailbox.receive("worker1").size());
            }finally{runner.stopAll();}
        }
    }

    private static void awaitDelivered(TeamMailbox mailbox,String worker,int count)throws Exception{
        long deadline=System.currentTimeMillis()+20000;
        while(System.currentTimeMillis()<deadline){
            int delivered=0;
            for(TeamDeliveryLedger.OutboxRecord r:mailbox.ledger().outbox(worker))
                if(TeamDeliveryLedger.OUTBOX_DELIVERED.equals(r.status))delivered++;
            if(delivered>=count&&mailbox.receive(worker).isEmpty())return;
            Thread.sleep(50);
        }
        fail("worker 未在时限内完成并投递 "+count+" 条结果："+mailbox.ledger().recoverySummary(worker));
    }
}
