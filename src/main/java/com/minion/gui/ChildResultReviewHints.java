package com.minion.gui;

import com.minion.core.agent.AgentLoop;
import com.minion.core.llm.ModelErrorAdvisor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 2.4.44 M7：子任务成果待回看提示的纯逻辑（无 JavaFX）。
 *
 * <p>只消费真实已入账但还没排空进父对话的后台子 Agent 通知（{@code ParentNotificationStore} 里
 * 当前任务/修订下状态为 admitted 的记录，由 {@link AgentLoop#unreviewedChildNoticeSnapshot()} 只读给出）。
 * 被父 Agent 消费（promoted）后自然从快照消失；用户在界面查看该会话或点击提示项后按通知 ID 记为已看，
 * 不重复提醒同一条已读项；新完成入账的通知是新 ID，仍会再次提示。不自动重放、不自动续接、不审批任何操作。</p>
 */
public final class ChildResultReviewHints {
    public static final String ENABLED_KEY = "ui.childResultReviewHint.enabled";
    public static final int SUMMARY_MAX_CHARS = 60;
    private static final int MAX_VIEWED_MARKERS = 1024;

    /** 界面已查看过的通知 ID（有上限的有界集合；不存正文、不落盘、不用 ThreadLocal） */
    private static final LinkedHashSet<String> VIEWED_IDS = new LinkedHashSet<String>();

    private ChildResultReviewHints() { }

    /** 一条候选待回看子结果（只含身份、状态与已截断的正文摘录） */
    public static final class Candidate {
        public final String noticeId;
        public final String childId;
        public final String status;
        public final String text;

        public Candidate(String noticeId, String childId, String status, String text) {
            this.noticeId = noticeId == null ? "" : noticeId;
            this.childId = childId == null ? "" : childId;
            this.status = status == null ? "" : status;
            this.text = text == null ? "" : text;
        }
    }

    /** 过滤出需要提示的候选：未读过、状态非 running/queued/cancelled 且非空，按 noticeId 去重保持顺序 */
    public static List<Candidate> unviewed(Collection<Candidate> admitted, Set<String> viewedIds) {
        List<Candidate> out = new ArrayList<Candidate>();
        if (admitted == null) return out;
        Set<String> seen = new HashSet<String>();
        Set<String> viewed = viewedIds == null ? java.util.Collections.<String>emptySet() : viewedIds;
        for (Candidate c : admitted) {
            if (c == null || c.noticeId.trim().isEmpty() || viewed.contains(c.noticeId) || !seen.add(c.noticeId)) continue;
            String status = c.status.trim().toLowerCase(Locale.ROOT);
            if (status.isEmpty() || "running".equals(status) || "queued".equals(status)
                    || "cancelled".equals(status) || "canceled".equals(status)) continue;
            out.add(c);
        }
        return out;
    }

    /** 每个父会话聚成一条 NeedsYou 信号（复用 badge 计数与点击跳转）；无待看项返回 null */
    public static NeedsYouModel.Signal signalFor(String sessionId, String sessionTitle, List<Candidate> unviewed) {
        if (unviewed == null || unviewed.isEmpty()) return null;
        return new NeedsYouModel.Signal(sessionId, sessionTitle, NeedsYouModel.Kind.CHILD_RESULT,
                unviewed.size(), summaryOf(unviewed.get(0), unviewed.size()));
    }

    /** 简短脱敏摘要：先掩密钥再清洗截断到 60 字；只取首条文本或子任务短标识，绝不带长正文 */
    public static String summaryOf(Candidate first, int totalCount) {
        String base;
        if (first != null && !first.text.trim().isEmpty()) {
            String statusTag = first.status.isEmpty() ? "" : "[" + statusTagSafe(first.status) + "] ";
            base = statusTag + ModelErrorAdvisor.mask(first.text);
        } else if (first != null && !first.childId.isEmpty()) {
            base = "子 Agent " + ModelErrorAdvisor.mask(first.childId) + " 已返回（" + statusTagSafe(first.status) + "）";
        } else {
            base = "子 Agent 结果已返回待核对";
        }
        String clean = NeedsYouModel.cleanDetail(base);
        return clean.length() > SUMMARY_MAX_CHARS ? clean.substring(0, SUMMARY_MAX_CHARS - 1) + "…" : clean;
    }

    private static String statusTagSafe(String status) {
        String s = NeedsYouModel.cleanDetail(status == null ? "" : status);
        return s.length() > 20 ? s.substring(0, 20) : s;
    }

    public static void markViewed(Collection<String> noticeIds) {
        if (noticeIds == null || noticeIds.isEmpty()) return;
        synchronized (VIEWED_IDS) {
            for (String id : noticeIds) if (id != null && !id.trim().isEmpty()) VIEWED_IDS.add(id);
            while (VIEWED_IDS.size() > MAX_VIEWED_MARKERS) {
                java.util.Iterator<String> it = VIEWED_IDS.iterator();
                it.next();
                it.remove();
            }
        }
    }

    public static Set<String> viewedSnapshot() {
        synchronized (VIEWED_IDS) {
            return new java.util.HashSet<String>(VIEWED_IDS);
        }
    }

    /** 把某个会话当前所有未消费通知标为已看（用户激活/点开该会话时调用；只读台账快照，不写文件） */
    public static void markViewedFromLoop(AgentLoop loop) {
        if (loop == null) return;
        List<AgentLoop.ChildNoticeView> views = loop.unreviewedChildNoticeSnapshot();
        List<String> ids = new ArrayList<String>(views.size());
        for (AgentLoop.ChildNoticeView v : views) if (v != null) ids.add(v.noticeId);
        markViewed(ids);
    }

    static void clearViewedMarkersForTest() {
        synchronized (VIEWED_IDS) { VIEWED_IDS.clear(); }
    }
}
