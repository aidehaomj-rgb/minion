package com.minion.core.team;

import com.minion.core.team.TeamMailbox.Message;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 团队文件邮箱验收（v2.4 §8.3）：创建/收发/广播/游标去重/损坏重建/名称校验/删除。
 */
public class TeamMailboxTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private TeamMailbox box(String team) throws IOException {
        TeamMailbox mb = new TeamMailbox(tmp.newFolder("teams").toPath(), team);
        mb.create(Arrays.asList("lead", "dev1", "dev2"));
        return mb;
    }

    @Test public void createIsIdempotentAndListsMembers() throws Exception {
        TeamMailbox mb = box("alpha");
        mb.create(Arrays.asList("lead"));   // 重复创建不破坏
        assertEquals(Arrays.asList("dev1", "dev2", "lead"), mb.members());
    }

    @Test public void sendAndReceiveWithCursorDedup() throws Exception {
        TeamMailbox mb = box("alpha");
        mb.send("lead", "dev1", "text", "任务A");
        mb.send("lead", "dev1", "shutdown_request", "收尾");
        List<Message> first = mb.receive("dev1");
        assertEquals(2, first.size());
        assertEquals("任务A", first.get(0).text);
        assertEquals("shutdown_request", first.get(1).type);
        // ack 到最后一条后重读为空（游标持久化，重启不重复消费）
        mb.ack("dev1", first.get(1).messageId);
        assertTrue(mb.receive("dev1").isEmpty());
        // 新实例（模拟重启）同样不重复
        TeamMailbox reopened = new TeamMailbox(tmp.getRoot().toPath().resolve("teams"), "alpha");
        assertTrue(reopened.receive("dev1").isEmpty());
        // 未参与的成员不受影响
        assertTrue(mb.receive("dev2").isEmpty());
    }

    @Test public void explicitMessageIdMakesRepeatedDeliveryIdempotent() throws Exception {
        TeamMailbox mb = box("stable-id");
        mb.send("lead", "dev1", "text", "同一个结果", "stable-delivery-1");
        mb.send("lead", "dev1", "text", "同一个结果", "stable-delivery-1");
        List<Message> messages = mb.inboxSnapshot("dev1");
        assertEquals("稳定投递 id 重投不能产生第二条可见消息", 1, messages.size());
        assertEquals("stable-delivery-1", messages.get(0).messageId);
    }

    /** ack 前重读返回同批（at-least-once） */
    @Test public void receiveWithoutAckReplays() throws Exception {
        TeamMailbox mb = box("beta");
        mb.send("dev1", "lead", "text", "done");
        assertEquals(1, mb.receive("lead").size());
        assertEquals(1, mb.receive("lead").size());
    }

    /** 广播：除发送者外全送达，每人独立 messageId（各自 inbox 一份） */
    @Test public void broadcastReachesAllButSender() throws Exception {
        TeamMailbox mb = box("gamma");
        int n = mb.send("lead", TeamMailbox.BROADCAST, "text", "standup");
        assertEquals(2, n);
        assertEquals(0, mb.receive("lead").size());
        assertEquals(1, mb.receive("dev1").size());
        assertEquals(1, mb.receive("dev2").size());
        // 两条 messageId 不同（独立投递，不能因为去重互相吞）
        assertFalse(mb.receive("dev1").get(0).messageId.equals(mb.receive("dev2").get(0).messageId));
    }

    /** 发给不存在的成员：拒绝 */
    @Test public void sendToUnknownMemberFails() throws Exception {
        TeamMailbox mb = box("delta");
        try { mb.send("lead", "ghost", "text", "x"); fail(); }
        catch (IOException expected) { }
    }

    /** 损坏 inbox（2026-12-03 起不再按空重建）：复制为 .corrupt-{时间}、抛 IOException 停在 recovery_required；
     *  人工核对（删掉坏文件 / 用备份恢复）后才能继续，不静默清掉消息 */
    @Test public void corruptInboxIsQuarantinedAndStopsRecovery() throws Exception {
        Path root = tmp.newFolder("teams").toPath();
        TeamMailbox mb = new TeamMailbox(root, "eps");
        mb.create(Arrays.asList("lead", "dev1"));
        mb.send("lead", "dev1", "text", "old");
        Path inbox = root.resolve("eps").resolve("inboxes").resolve("dev1.json");
        Files.write(inbox, "not json".getBytes(StandardCharsets.UTF_8));
        try { mb.receive("dev1"); fail("损坏应停下，不能按空处理"); }
        catch (java.io.IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("损坏")); }
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(inbox.getParent(), "dev1.json.corrupt-*")) {
            assertTrue("应有隔离备份", ds.iterator().hasNext());
        }
        assertEquals("坏文件原样保留（不覆盖唯一副本）", "not json", new String(Files.readAllBytes(inbox), StandardCharsets.UTF_8).trim());
        // 往损坏的 inbox 追加同样拒绝（不能把新消息写进坏文件）
        try { mb.send("lead", "dev1", "text", "two"); fail("损坏的 inbox 不能追加"); }
        catch (java.io.IOException expected) { }
        // 人工恢复坏 inbox 后可继续收发
        Files.write(inbox, "[]".getBytes(StandardCharsets.UTF_8));
        assertTrue(mb.receive("dev1").isEmpty());
        mb.send("lead", "dev1", "text", "new");
        assertEquals(1, mb.receive("dev1").size());
        // 游标损坏同样停下：按“没有游标”处理会把整箱消息重投一遍（= 重复执行）
        Path root2 = tmp.newFolder("teams2").toPath();
        TeamMailbox mb2 = new TeamMailbox(root2, "cur");
        mb2.create(Arrays.asList("lead", "dev1"));
        mb2.send("lead", "dev1", "text", "one");
        mb2.ack("dev1", mb2.receive("dev1").get(0).messageId);
        Path cursor = root2.resolve("cur").resolve("read-cursors").resolve("dev1.json");
        Files.write(cursor, "{broken".getBytes(StandardCharsets.UTF_8));
        try { mb2.receive("dev1"); fail("游标损坏应停下"); }
        catch (java.io.IOException expected) { }
    }

    /** 非法团队/成员名拒绝（路径穿越防护） */
    @Test public void invalidNamesRejected() throws Exception {
        try { new TeamMailbox(tmp.newFolder().toPath(), "../evil"); fail(); }
        catch (IllegalArgumentException expected) { }
        TeamMailbox mb = box("zeta");
        try { mb.send("lead", "a/b", "text", "x"); fail(); }
        catch (IllegalArgumentException expected) { }
    }

    /** 游标指向已被淘汰/不存在的 messageId：返回全量（fail-open 到全读，由调用方幂等处理） */
    @Test public void staleCursorFallsBackToFullRead() throws Exception {
        TeamMailbox mb = box("eta");
        mb.send("lead", "dev1", "text", "m1");
        List<Message> got = mb.receive("dev1");
        mb.ack("dev1", got.get(0).messageId);
        // 手工重置 inbox（模拟历史清理）后 cursor 悬空
        writeInbox("eta", "dev1", "[]");
        mb.send("lead", "dev1", "text", "m2");
        List<Message> after = mb.receive("dev1");
        assertEquals(1, after.size());
        assertEquals("m2", after.get(0).text);
    }

    /** 删除团队：目录整体清除 */
    @Test public void deleteTeamRemovesEverything() throws Exception {
        TeamMailbox mb = box("theta");
        mb.send("lead", "dev1", "text", "bye");
        mb.deleteTeam();
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("teams").resolve("theta")));
        assertTrue(mb.members().isEmpty());
    }

    @Test public void snapshotDoesNotAdvanceCursorAndConcurrentDeliverKeepsMessages() throws Exception {
        TeamMailbox mb = box("snapshot");
        mb.send("lead", "dev1", "text", "first");
        assertEquals(1, mb.inboxSnapshot("dev1").size());
        assertEquals(1, mb.receive("dev1").size());
        Thread a = new Thread(() -> { try { mb.send("dev1", "lead", "text", "a"); } catch (Exception e) { throw new RuntimeException(e); } });
        Thread b = new Thread(() -> { try { mb.send("dev2", "lead", "text", "b"); } catch (Exception e) { throw new RuntimeException(e); } });
        a.start(); b.start(); a.join(); b.join();
        assertEquals(2, mb.inboxSnapshot("lead").size());
    }

    /** 另一个进程占着邮箱锁：最多等 lockWaitSeconds 秒就报错。以前是无限期 lock()，卡住时手里还攥着进程级的条带锁 */
    @Test public void lockHeldByAnotherProcessFailsWithinBound() throws Exception {
        TeamMailbox mb = box("iota");
        Path lock = tmp.getRoot().toPath().resolve("teams").resolve("iota")
                .resolve("inboxes").resolve("dev1.json.lock");
        Process holder = LockHolder.hold(lock.toString(), 6000);
        int previous = TeamMailbox.lockWaitSeconds;
        TeamMailbox.lockWaitSeconds = 1;
        try {
            long started = System.currentTimeMillis();
            try { mb.send("lead", "dev1", "text", "x"); fail("锁被别的进程占着，应该报错"); }
            catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("占用")); }
            long elapsed = System.currentTimeMillis() - started;
            assertTrue("等了 " + elapsed + " 毫秒", elapsed < 5000);
            assertTrue(mb.inboxSnapshot("dev1").isEmpty());   // 没写进去
        } finally {
            TeamMailbox.lockWaitSeconds = previous;
            holder.destroyForcibly();
        }
    }

    /** 同一进程里别处已占着这把锁：报成 IOException（SendMessage 能如实转给模型），不是未检查的 OverlappingFileLockException */
    @Test public void lockHeldElsewhereInThisProcessIsReportedAsIoError() throws Exception {
        TeamMailbox mb = box("kappa");
        Path lock = tmp.getRoot().toPath().resolve("teams").resolve("kappa")
                .resolve("inboxes").resolve("dev1.json.lock");
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock held = ch.lock()) {
            try { mb.send("lead", "dev1", "text", "x"); fail("应该报错"); }
            catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("重复获取")); }
        }
        // 锁释放后恢复
        mb.send("lead", "dev1", "text", "y");
        assertEquals(1, mb.inboxSnapshot("dev1").size());
    }

    private void writeInbox(String team, String agent, String json) throws IOException {
        Path inbox = tmp.getRoot().toPath().resolve("teams").resolve(team)
                .resolve("inboxes").resolve(agent + ".json");
        Files.write(inbox, json.getBytes(StandardCharsets.UTF_8));
    }
}
