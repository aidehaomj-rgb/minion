package com.minion.core.agent;

import com.minion.core.config.Config;
import com.minion.core.llm.Message;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.*;

/** P1-C 后台子任务完成通知 A/B：立即单条注入 vs 批次边界合批注入。 */
public class ChildNoticeModeABTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class ModeMetrics {
        int modelTurns, noticeMessages, wakeRequests, duplicateWakeups, deliveredNotices;
        boolean inOrder;
        int messageListSize;
    }

    @Test public void defaultModeIsBatchBoundaryAndConfigSwitchReadsImmediate() throws Exception {
        Path defaultDir = tmp.newFolder("default-cfg").toPath();
        Config c = Config.load(defaultDir);
        assertEquals("batch_boundary", c.agentChildNoticeMode());
        assertFalse(c.toolsOrderedConcurrencyEnabled());

        Config c2 = Config.load(tmp.newFolder("imm-cfg").toPath());
        c2.set("agent.childNotice.mode", "immediate");
        c2.set("tools.orderedConcurrency.enabled", "true");
        assertEquals("immediate", Config.load(c2.externalFile().getParent()).agentChildNoticeMode());
        assertTrue(Config.load(c2.externalFile().getParent()).toolsOrderedConcurrencyEnabled());
        assertEquals("batch_boundary", c.agentChildNoticeMode());
    }

    @Test public void immediateVsBatchBoundaryDeterministicABComparison() throws Exception {
        ModeMetrics immediate = runScenario(ChildNoticeModeABTest.Mode.IMMEDIATE);
        ModeMetrics batch = runScenario(ChildNoticeModeABTest.Mode.BATCH_BOUNDARY);

        // 两组都必须完整投递 4 条子任务通知、顺序与完成顺序一致、不重复注入
        assertEquals(4, immediate.deliveredNotices);
        assertEquals(4, batch.deliveredNotices);
        assertTrue(immediate.inOrder);
        assertTrue(batch.inOrder);

        // A（立即式）：4 次独立模型轮与 4 条通知消息；批次结束再来一次检查唤醒时无新通知 → 重复唤醒 1 次
        assertEquals(4, immediate.modelTurns);
        assertEquals(4, immediate.noticeMessages);
        assertEquals(1, immediate.duplicateWakeups);
        // B（批次边界合批）：4 条通知合成 1 条控制消息、1 个通知驱动模型轮、0 重复唤醒
        assertEquals(1, batch.modelTurns);
        assertEquals(1, batch.noticeMessages);
        assertEquals(0, batch.duplicateWakeups);

        Properties p = new Properties();
        p.setProperty("scenario", "4 children complete at t=0,3,6 during model busy window [0,12); check at batch boundary t=12");
        p.setProperty("A.immediate.modelTurns", String.valueOf(immediate.modelTurns));
        p.setProperty("A.immediate.noticeMessages", String.valueOf(immediate.noticeMessages));
        p.setProperty("A.immediate.wakeRequests", String.valueOf(immediate.wakeRequests));
        p.setProperty("A.immediate.duplicateWakeups", String.valueOf(immediate.duplicateWakeups));
        p.setProperty("A.immediate.inOrder", String.valueOf(immediate.inOrder));
        p.setProperty("B.batchBoundary.modelTurns", String.valueOf(batch.modelTurns));
        p.setProperty("B.batchBoundary.noticeMessages", String.valueOf(batch.noticeMessages));
        p.setProperty("B.batchBoundary.wakeRequests", String.valueOf(batch.wakeRequests));
        p.setProperty("B.batchBoundary.duplicateWakeups", String.valueOf(batch.duplicateWakeups));
        p.setProperty("B.batchBoundary.inOrder", String.valueOf(batch.inOrder));
        ReadWriteOrderedConcurrencyTest.saveMetrics("notice-ab.properties", p);
        System.out.println("P1C_METRIC noticeAB A(turns=" + immediate.modelTurns + ",msgs=" + immediate.noticeMessages
                + ",dupWake=" + immediate.duplicateWakeups + ") B(turns=" + batch.modelTurns + ",msgs="
                + batch.noticeMessages + ",dupWake=" + batch.duplicateWakeups + ")");
    }

    private enum Mode { IMMEDIATE, BATCH_BOUNDARY }

    private ModeMetrics runScenario(Mode mode) throws Exception {
        Path root = tmp.newFolder(mode.name()).toPath();
        ParentNotificationStore store = new ParentNotificationStore(root, "sess-p1c");
        String taskId = "task-1";
        long revision = 1L;
        String[] childIds = {"child-A", "child-B", "child-C", "child-D"};
        List<Message> conversation = new ArrayList<Message>();
        ModeMetrics m = new ModeMetrics();
        List<String> deliveredChildOrder = new ArrayList<String>();

        // 阶段 1：主 Agent 模型轮进行中 [t=0..12)，子任务分别在 t=0,3,6,9 完成
        for (int i = 0; i < 4; i++) {
            ParentNotificationStore.Notice n = store.publish(taskId, revision, "exec-" + i, childIds[i], "completed",
                    "结果-" + childIds[i], null, taskId, revision);
            assertNotNull(n);
            if (mode == Mode.IMMEDIATE) {
                // 立即式：每次完成立即排空（单条），追加 1 条控制消息并立刻开 1 个模型轮
                List<ParentNotificationStore.Notice> batch = new ArrayList<ParentNotificationStore.Notice>();
                List<ParentNotificationStore.Notice> pending = store.pending(taskId, revision);
                if (!pending.isEmpty()) batch.add(pending.get(0));
                if (deliver(store, batch, taskId, revision, conversation, deliveredChildOrder)) {
                    m.noticeMessages++;
                    m.wakeRequests++;
                    m.modelTurns++;
                }
            }
            // batch_boundary 模式在模型运行期间只入账不投递，等批次边界统一注入
        }

        // 阶段 2：批次边界 t=12：主循环做一次排空 + 一次空闲续接询问（两种模式同口径）
        m.wakeRequests++;
        List<ParentNotificationStore.Notice> pending = store.pending(taskId, revision);
        if (!pending.isEmpty()) {
            List<ParentNotificationStore.Notice> batch = new ArrayList<ParentNotificationStore.Notice>(
                    pending.subList(0, Math.min(pending.size(), mode == Mode.IMMEDIATE ? 1 : 16)));
            int before = conversation.size();
            if (deliver(store, batch, taskId, revision, conversation, deliveredChildOrder)) {
                m.noticeMessages++;
                m.modelTurns++;
            }
            if (conversation.size() == before) m.duplicateWakeups++;
        } else {
            m.duplicateWakeups++;
        }

        // 幂等复核：再排空一次、按会话消息 reconcile，不得重复注入或把 promoted 回退成 admitted
        int messagesAfterFirstBoundary = conversation.size();
        assertTrue(store.pending(taskId, revision).isEmpty());
        assertEquals(0, store.reconcile(conversation));
        assertTrue(store.flush());
        assertTrue(store.promoted(new ArrayList<ParentNotificationStore.Notice>(), "unused"));

        List<String> expectedOrder = new ArrayList<String>();
        for (String id : childIds) expectedOrder.add(id);
        m.deliveredNotices = deliveredChildOrder.size();
        m.inOrder = expectedOrder.equals(deliveredChildOrder) && m.deliveredNotices == store.count(ParentNotificationStore.PROMOTED);
        m.messageListSize = messagesAfterFirstBoundary;
        assertEquals(messagesAfterFirstBoundary, conversation.size());
        assertEquals(4, store.count(ParentNotificationStore.PROMOTED));
        assertEquals(0, store.count(ParentNotificationStore.ADMITTED));
        assertEquals(mode == Mode.IMMEDIATE ? 4 : 1, conversation.size());
        assertEquals(m.noticeMessages, conversation.size());
        return m;
    }

    @Test public void toolExecutorDrainHonorsImmediateOnePerBatchAndDefaultBatchOfFive() throws Exception {
        Path rootImm = tmp.newFolder("drain-imm").toPath();
        Config cfgImm = Config.load(rootImm.resolve("cfg"));
        cfgImm.set("agent.childNotice.mode", "immediate");
        assertDrainCounts(rootImm, cfgImm, 5, 1);

        Path rootBatch = tmp.newFolder("drain-batch").toPath();
        Config cfgBatch = Config.load(rootBatch.resolve("cfg"));
        assertEquals("batch_boundary", cfgBatch.agentChildNoticeMode());
        assertDrainCounts(rootBatch, cfgBatch, 1, 1);
    }

    private void assertDrainCounts(Path root, Config cfg, int expectedDrainsToFinish, int firstBatchMessages) throws Exception {
        com.minion.core.tools.confirm.ConfirmGate gate = new com.minion.core.tools.confirm.ConfirmGate(cfg,
                new com.minion.core.tools.confirm.FakeConfirmUi(com.minion.core.tools.confirm.ConfirmUi.Decision.APPROVE));
        AgentLoop loop = new AgentLoop(new com.minion.core.llm.FakeLlmClient(), new com.minion.core.tools.ToolRegistry(),
                new SystemPromptBuilder(root.resolve("p.md").toString()), gate, new AgentUi() { }, null,
                new com.minion.core.tools.Workspace(root.toString()), Session.create(root.toString(), "test-model"));
        try {
            loop.session.taskState.begin("P1C 通知排空测试目标", false);
            String taskId = loop.session.taskState.id;
            long rev = loop.session.taskState.revision();
            for (int i = 0; i < 5; i++) {
                assertNotNull(loop.childNotifications.publish(taskId, rev, "exec-" + i, "child-" + i, "completed",
                        "通知正文-" + i, null, taskId, rev));
            }
            loop.drainControlNotices();
            int afterFirst = countNoticeMessages(loop.session.messages);
            assertEquals("首次排空产生的通知控制消息数", firstBatchMessages, afterFirst);
            int totalDrains = 1;
            while (loop.childNotifications.pending(taskId, rev).size() > 0 && totalDrains < 10) {
                loop.drainControlNotices();
                totalDrains++;
            }
            assertEquals(expectedDrainsToFinish, totalDrains);
            assertEquals(0, loop.childNotifications.pending(taskId, rev).size());
            assertEquals("immediate 5 条各成 1 条消息，batch_boundary 5 条合成 1 条消息",
                    cfg.agentChildNoticeMode().equals("immediate") ? 5 : 1, countNoticeMessages(loop.session.messages));
            assertEquals(5, loop.childNotifications.count(ParentNotificationStore.PROMOTED));
            // 重复排空 0 新消息
            int before = countNoticeMessages(loop.session.messages);
            loop.drainControlNotices();
            assertEquals(before, countNoticeMessages(loop.session.messages));
        } finally {
            loop.shutdown();
        }
    }

    private static int countNoticeMessages(List<Message> messages) {
        int n = 0;
        for (Message m : messages) if (m.noticeIds != null) n++;
        return n;
    }

    private boolean deliver(ParentNotificationStore store, List<ParentNotificationStore.Notice> batch,
                            String taskId, long revision, List<Message> conversation,
                            List<String> deliveredChildOrder) throws Exception {
        if (batch == null || batch.isEmpty()) return false;
        StringBuilder text = new StringBuilder();
        List<String> ids = new ArrayList<String>();
        for (ParentNotificationStore.Notice n : batch) {
            if (text.length() > 0) text.append("\n\n");
            text.append(n.text);
            ids.add(n.id);
            deliveredChildOrder.add(n.childId);
        }
        Message message = Message.taskControl(text.toString());
        message.noticeIds = java.util.Collections.unmodifiableList(ids);
        conversation.add(message);
        assertTrue(store.promoted(batch, message.eventId == null ? "m-" + conversation.size() : message.eventId));
        return true;
    }
}
