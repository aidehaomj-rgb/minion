package com.minion.core.team;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class TeamDeliveryLedgerRecoveryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void liveLeaseFromAnotherOwnerIsNotRecovered() throws Exception {
        Path root = tmp.newFolder().toPath();
        TeamDeliveryLedger ledger = new TeamDeliveryLedger(root, "lease");
        long previousTtl = TeamDeliveryLedger.leaseTtlMillis;
        TeamDeliveryLedger.leaseTtlMillis = 60_000L;
        try {
            TeamDeliveryLedger.ExecutionAttempt attempt = ledger.begin("worker1", "m1", "owner-a", false);
            ledger.markRunning("worker1", attempt.attemptId, "owner-a");
            assertTrue(ledger.heartbeat("worker1", attempt.attemptId, "owner-a"));
            assertEquals("另一个进程的租约仍新鲜，不能被启动恢复误杀", 0,
                    ledger.recoverInterrupted("worker1", "startup"));
            assertEquals(TeamDeliveryLedger.RUNNING,
                    ledger.latestFor("worker1", "m1").status);
        } finally {
            TeamDeliveryLedger.leaseTtlMillis = previousTtl;
        }
    }

    @Test public void expiredLeaseBecomesNeedsReviewWithoutReplay() throws Exception {
        Path root = tmp.newFolder().toPath();
        TeamDeliveryLedger ledger = new TeamDeliveryLedger(root, "expired");
        long previousTtl = TeamDeliveryLedger.leaseTtlMillis;
        TeamDeliveryLedger.leaseTtlMillis = 1L;
        try {
            TeamDeliveryLedger.ExecutionAttempt attempt = ledger.begin("worker1", "m1", "dead-owner", false);
            ledger.markRunning("worker1", attempt.attemptId, "dead-owner");
            Thread.sleep(20L);
            assertEquals(1, ledger.recoverInterrupted("worker1", "expired"));
            assertEquals(TeamDeliveryLedger.INTERRUPTED_NEEDS_REVIEW,
                    ledger.latestFor("worker1", "m1").status);
            assertNull("过期后也不得自动补建 attempt",
                    ledger.begin("worker1", "m1", "owner-b", true));
        } finally {
            TeamDeliveryLedger.leaseTtlMillis = previousTtl;
        }
    }

    @Test public void deadLetterIsNeverReportedAsDelivered() throws Exception {
        Path root = tmp.newFolder().toPath();
        TeamDeliveryLedger ledger = new TeamDeliveryLedger(root, "outbox");
        int previous = TeamDeliveryLedger.maxDeliveryAttempts;
        TeamDeliveryLedger.maxDeliveryAttempts = 1;
        try {
            TeamDeliveryLedger.ExecutionAttempt attempt = ledger.begin("worker1", "m1", "owner", false);
            ledger.markRunning("worker1", attempt.attemptId, "owner");
            TeamDeliveryLedger.OutboxRecord record = ledger.persistResult(
                    "worker1", attempt.attemptId, "m1", "lead", "完成");
            TeamDeliveryLedger.DeliveryResult result = ledger.deliverPending("worker1",
                    new TeamDeliveryLedger.Sender() {
                        @Override public void send(String deliveryId, String from, String to, String type, String text)
                                throws IOException {
                            throw new IOException("offline");
                        }
                    });
            assertFalse(result.delivered("m1"));
            assertTrue(result.deliveredMessageIds.isEmpty());
            assertTrue(result.deadLetterMessageIds.contains("m1"));
            assertEquals(TeamDeliveryLedger.OUTBOX_DEAD_LETTER, ledger.outbox("worker1").get(0).status);
            assertEquals(record.outboxId, ledger.deadLetters("worker1").get(0).outboxId);
        } finally {
            TeamDeliveryLedger.maxDeliveryAttempts = previous;
        }
    }

    @Test public void retryUsesStableOutboxIdAndDoesNotDuplicateVisibleMessage() throws Exception {
        Path root = tmp.newFolder().toPath();
        TeamMailbox mailbox = new TeamMailbox(root, "stable");
        mailbox.create(java.util.Arrays.asList("lead", "worker1"));
        TeamDeliveryLedger ledger = mailbox.ledger();
        TeamDeliveryLedger.ExecutionAttempt attempt = ledger.begin("worker1", "m1", "owner", false);
        ledger.markRunning("worker1", attempt.attemptId, "owner");
        ledger.persistResult("worker1", attempt.attemptId, "m1", "lead", "只出现一次");
        final String[] sentId = new String[1];
        TeamDeliveryLedger.Sender sender = new TeamDeliveryLedger.Sender() {
            @Override public void send(String deliveryId, String from, String to, String type, String text)
                    throws IOException {
                sentId[0] = deliveryId;
                mailbox.send(from, to, type, text, deliveryId);
            }
        };
        TeamDeliveryLedger.DeliveryResult first = ledger.deliverPending("worker1", sender);
        assertTrue(first.delivered("m1"));
        TeamDeliveryLedger.DeliveryResult second = ledger.deliverPending("worker1", sender);
        assertTrue(second.delivered("m1"));
        assertEquals(1, mailbox.inboxSnapshot("lead").size());
        assertEquals(ledger.outbox("worker1").get(0).outboxId, sentId[0]);
    }

    @Test public void ledgerLockHeldByAnotherProcessFailsWithinBound() throws Exception {
        Path root = tmp.newFolder().toPath();
        TeamDeliveryLedger ledger = new TeamDeliveryLedger(root, "locked");
        Path lock = root.resolve("locked").resolve("ledger-worker1.lock");
        java.nio.file.Files.createDirectories(lock.getParent());
        Process holder = LockHolder.hold(lock.toString(), 6000L);
        int previous = TeamDeliveryLedger.lockWaitSeconds;
        TeamDeliveryLedger.lockWaitSeconds = 1;
        try {
            long started = System.currentTimeMillis();
            try {
                ledger.attempts("worker1");
                fail("另一个进程持锁时不能无界等待");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("占用"));
            }
            assertTrue(System.currentTimeMillis() - started < 5000L);
        } finally {
            TeamDeliveryLedger.lockWaitSeconds = previous;
            holder.destroyForcibly();
        }
    }
}
