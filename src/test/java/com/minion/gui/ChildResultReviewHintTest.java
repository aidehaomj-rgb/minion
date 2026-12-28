package com.minion.gui;

import com.minion.core.agent.AgentLoop;
import com.minion.core.agent.Session;
import com.minion.core.agent.SystemPromptBuilder;
import com.minion.core.config.Config;
import com.minion.core.config.FeatureFlags;
import com.minion.core.llm.FakeLlmClient;
import com.minion.core.tools.ToolRegistry;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.confirm.ConfirmGate;
import com.minion.core.tools.confirm.ConfirmUi;
import com.minion.core.tools.confirm.FakeConfirmUi;
import com.minion.gui.session.SessionController;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** 2.4.44 M7：子任务成果待回看提示（走公开入口 NeedsYouCollector.collect / NeedsYouModel.update / AgentLoop 只读快照）。 */
public class ChildResultReviewHintTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final AtomicLong SEQ = new AtomicLong();
    private AgentLoop loopToClose;

    @Before public void cleanMarkers() { ChildResultReviewHints.clearViewedMarkersForTest(); }
    @After public void cleanup() {
        ChildResultReviewHints.clearViewedMarkersForTest();
        if (loopToClose != null) loopToClose.shutdown();
    }

    /** 只覆盖 M7 关心的三个 default 方法的 SessionSource，其余走接口默认值 */
    private static final class ReviewSource implements NeedsYouCollector.SessionSource {
        final String id = "sess-1";
        String title = "数据核对会话";
        boolean enabled = true, busy = false, deleted = false;
        List<ChildResultReviewHints.Candidate> candidates = new ArrayList<ChildResultReviewHints.Candidate>();

        @Override public String id() { return id; }
        @Override public String title() { return title; }
        @Override public boolean deleted() { return deleted; }
        @Override public boolean askPending() { return false; }
        @Override public int pendingConfirms() { return 0; }
        @Override public String browserNeedsYou() { return null; }
        @Override public String desktopNeedsYou() { return null; }
        @Override public boolean childResultReviewEnabled() { return enabled; }
        @Override public boolean parentBusy() { return busy; }
        @Override public List<ChildResultReviewHints.Candidate> unreviewedChildResults() { return candidates; }
    }

    private static ChildResultReviewHints.Candidate cand(String id, String status, String text) {
        return new ChildResultReviewHints.Candidate(id, "child-" + id, status, text);
    }

    @Test public void idleParentWithUnconsumedTerminalChildResultsProducesOneNeedsYouItem() {
        ReviewSource s = new ReviewSource();
        s.candidates.add(cand("n1", "returned_needs_review", "报表已导出，共 120 行"));
        s.candidates.add(cand("n2", "failed", "导出第二步超时"));
        List<NeedsYouModel.Signal> signals = NeedsYouCollector.collect(Collections.singletonList(s));
        assertEquals(1, signals.size());
        NeedsYouModel.Signal sig = signals.get(0);
        assertEquals(NeedsYouModel.Kind.CHILD_RESULT, sig.kind);
        assertEquals("sess-1", sig.sessionId);
        assertEquals(2, sig.count);
        assertFalse("待回看是琥珀色非紧急提示，不用红色角标", sig.kind.urgent);

        NeedsYouModel model = new NeedsYouModel();
        model.update(signals);
        NeedsYouModel.Snapshot snap = model.snapshot();
        assertFalse(snap.isEmpty());
        assertEquals(1, snap.items.size());
        assertEquals(2, snap.total);
        assertFalse(snap.urgent);
        assertEquals(2, snap.count(NeedsYouModel.Kind.CHILD_RESULT));
        String line = snap.items.get(0).line();
        assertTrue(line, line.contains("子任务结果待回看") && line.contains("×2") && line.contains("报表已导出"));
    }

    @Test public void noHintWhenParentIsBusyOrFlagIsOffOrNothingPendingOrDeleted() {
        ReviewSource s = new ReviewSource();
        s.candidates.add(cand("n1", "returned_needs_review", "完成"));

        s.busy = true; // 父 Agent 正在跑：它会在下一个安全点消费，不打扰
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());

        s.busy = false;
        s.enabled = false; // 回退开关 ui.childResultReviewHint.enabled=false
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());

        s.enabled = true;
        s.candidates = Collections.singletonList(cand("n0", "cancelled", "被取消"));
        assertTrue("取消的子任务不算新成果", NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());
        s.candidates = Arrays.asList(cand("r", "running", "还在跑"), cand("q", "queued", "排队中"),
                cand("c2", "canceled", "取消"), cand("b", "  ", "无状态"), null);
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());

        s.deleted = true;
        s.candidates = Collections.singletonList(cand("n1", "failed", "失败"));
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());
    }

    @Test public void legacySessionSourcesWithoutM7OverridesStillEmitNothingExtra() {
        NeedsYouCollector.SessionSource legacy = new NeedsYouCollector.SessionSource() {
            @Override public String id() { return "s"; }
            @Override public String title() { return "旧来源"; }
            @Override public boolean deleted() { return false; }
            @Override public boolean askPending() { return false; }
            @Override public int pendingConfirms() { return 0; }
            @Override public String browserNeedsYou() { return null; }
            @Override public String desktopNeedsYou() { return null; }
        };
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(legacy)).isEmpty());
    }

    @Test public void viewedItemsAreNotRemindedAgainAndNewArrivalsStillShow() {
        ReviewSource s = new ReviewSource();
        s.candidates.add(cand("n1", "returned_needs_review", "第一份结果"));
        s.candidates.add(cand("n2", "returned_needs_review", "第二份结果"));

        assertEquals(1, NeedsYouCollector.collect(Collections.singletonList(s)).size());
        // 用户只看了其中一条：标记 n1 已读后，只剩 n2（count=1），不重复带 n1 摘要
        ChildResultReviewHints.markViewed(Collections.singletonList("n1"));
        List<NeedsYouModel.Signal> afterOneRead = NeedsYouCollector.collect(Collections.singletonList(s));
        assertEquals(1, afterOneRead.size());
        assertEquals(1, afterOneRead.get(0).count);
        assertFalse(afterOneRead.get(0).detail.contains("第一份结果"));

        // 用户查看剩余项后全部消除
        ChildResultReviewHints.markViewed(Collections.singletonList("n2"));
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());

        // 之后新完成的子结果（新 noticeId）仍会提示
        s.candidates.add(cand("n3", "failed", "新失败结果"));
        List<NeedsYouModel.Signal> fresh = NeedsYouCollector.collect(Collections.singletonList(s));
        assertEquals(1, fresh.size());
        assertEquals(1, fresh.get(0).count);
        assertTrue(fresh.get(0).detail.contains("新失败结果"));

        // 父循环消费（通知出快照）后也不再产出
        s.candidates = Collections.singletonList(cand("n3", "failed", "新失败结果"));
        ChildResultReviewHints.markViewed(Collections.singletonList("n3"));
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());
    }

    @Test public void summaryIsMaskedOfSecretsStrippedOfControlCharsAndCappedAt60Chars() {
        String key = "sk-proj-0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJ";
        String raw = "结论：ok\n\t\u202E 密钥 " + key + " api_key=abcdefgh12345678 " + repeat('长', 200);
        String detail = ChildResultReviewHints.summaryOf(cand("n1", "returned_needs_review", raw), 1);
        assertTrue("摘要最长 60 字: " + detail.length(), detail.length() <= ChildResultReviewHints.SUMMARY_MAX_CHARS);
        assertFalse("密钥必须脱敏: " + detail, detail.contains(key) || detail.contains("abcdefgh12345678"));
        assertTrue(detail, detail.contains("***"));
        assertFalse(detail.contains("\n") || detail.contains("\t") || detail.contains("\u202E"));

        ReviewSource s = new ReviewSource();
        s.candidates.add(cand("n1", "returned_needs_review", raw));
        NeedsYouModel model = new NeedsYouModel();
        model.update(NeedsYouCollector.collect(Collections.singletonList(s)));
        String line = model.snapshot().items.get(0).line();
        assertFalse(line.contains(key) || line.contains("\n") || line.contains("\u202E"));
        assertTrue(line, line.contains("子任务结果待回看"));
    }

    @Test public void configFlagDefaultsToTrueAndFeatureFlagsReadsItLive() {
        Path dir = tmp.getRoot().toPath().resolve("cfg");
        Config cfg = Config.load(dir);
        assertTrue(cfg.childResultReviewHintEnabled());
        FeatureFlags flags = new FeatureFlags(cfg);
        assertTrue(FeatureFlags.known("ui.childResultReviewHint.enabled"));
        assertTrue(FeatureFlags.wired("ui.childResultReviewHint.enabled"));
        assertTrue(flags.enabled("ui.childResultReviewHint.enabled"));
        cfg.set("ui.childResultReviewHint.enabled", "false");
        assertFalse(cfg.childResultReviewHintEnabled());
        assertFalse(flags.enabled("ui.childResultReviewHint.enabled"));
    }

    /** 真实数据链：真实 ParentNotificationStore 入账 → AgentLoop 公开只读快照 → NeedsYouCollector 适配 → promoted 消费后自动消失 */
    @Test public void realStoreToCollectorPipelineAndConsumptionAutoClears() throws Exception {
        Path work = tmp.getRoot().toPath().resolve("ws");
        java.nio.file.Files.createDirectories(work);
        Config config = Config.load(work.resolve("cfg"));
        Session session = Session.create(work.toString(), "m");
        loopToClose = new AgentLoop(new FakeLlmClient(), new ToolRegistry(), new SystemPromptBuilder(null),
                new ConfirmGate(config, new FakeConfirmUi(ConfirmUi.Decision.APPROVE)), new SessionController(), null,
                new Workspace(work.toString()), session);
        assertTrue(loopToClose.unreviewedChildNoticeSnapshot().isEmpty());
        assertFalse(loopToClose.isInRootTurn());

        // 用真实 ParentNotificationStore 建台账并入账一条当前任务/修订的通知
        Class<?> cls = Class.forName("com.minion.core.agent.ParentNotificationStore");
        Constructor<?> ctor = cls.getDeclaredConstructor(Path.class, String.class);
        ctor.setAccessible(true);
        Object store = ctor.newInstance(work, session.id);
        Method publish = cls.getDeclaredMethod("publish", String.class, long.class, String.class, String.class,
                String.class, String.class, String.class, String.class, long.class);
        publish.setAccessible(true);
        session.taskState.id = "task-m7-review";
        String taskId = session.taskState.id;
        long rev = session.taskState.revision();
        Object notice = publish.invoke(store, taskId, rev, "exec-1", "child-A", "returned_needs_review",
                "子任务结论：核对通过 42 项", null, taskId, rev);
        assertNotNull(notice);
        Field f = AgentLoop.class.getDeclaredField("childNotifications");
        f.setAccessible(true);
        f.set(loopToClose, store);

        assertEquals(1, loopToClose.undeliveredChildNotices());
        List<AgentLoop.ChildNoticeView> views = loopToClose.unreviewedChildNoticeSnapshot();
        assertEquals(1, views.size());
        assertEquals("child-A", views.get(0).childId);
        assertTrue(views.get(0).text.contains("核对通过 42 项"));

        // 直接走生产适配器对 SessionSource 的同一数据接口验证 collect 入口（不碰 FX）
        ReviewSource s = new ReviewSource();
        for (AgentLoop.ChildNoticeView v : views)
            s.candidates.add(new ChildResultReviewHints.Candidate(v.noticeId, v.childId, v.status, v.text));
        s.candidates = ChildResultReviewHints.unviewed(s.candidates, ChildResultReviewHints.viewedSnapshot());
        assertEquals(1, NeedsYouCollector.collect(Collections.singletonList(s)).size());

        // 模拟父会话消费：promoted 状态迁移后，公开快照与待回看提示都为空（无需用户手动清除）
        Method pending = cls.getDeclaredMethod("pending", String.class, long.class);
        pending.setAccessible(true);
        Object batch = pending.invoke(store, taskId, rev);
        Method promoted = cls.getDeclaredMethod("promoted", List.class, String.class);
        promoted.setAccessible(true);
        promoted.invoke(store, batch, "msg-1");

        assertEquals(0, loopToClose.undeliveredChildNotices());
        assertTrue(loopToClose.unreviewedChildNoticeSnapshot().isEmpty());
        s.candidates.clear();
        assertTrue(NeedsYouCollector.collect(Collections.singletonList(s)).isEmpty());
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }
}
