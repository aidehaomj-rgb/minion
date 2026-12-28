package com.minion.gui;

import com.minion.core.tools.Tool;
import com.minion.core.tools.computeruse.ComputerControl;
import com.minion.core.tools.confirm.ConfirmWaitRegistry;
import com.minion.core.tools.plugin.BrowserManager;
import com.minion.gui.session.SessionHandle;
import com.minion.gui.session.SessionManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 把各会话的等待状态采集为 {@link NeedsYouModel.Signal}（M4-B）。
 *
 * <p>纯 Java、无 JavaFX：可在后台线程调用，只读内存字段 / 锁无关快照，不启动浏览器、不读确认正文、
 * 不拿浏览器会话锁。数据源：ConfirmGate 等待确认（{@link ConfirmWaitRegistry}）、AskUserQuestion
 * 挂起（{@code SessionHandle.askPending}）、浏览器等待人工（{@code BrowserManager.existingNeedsYou}）、
 * 桌面等待接管（{@code ComputerControl.needsYouLabel}）。</p>
 */
public final class NeedsYouCollector {
    /** 便于单测的会话只读视图；实际会话由 {@link #collect(SessionManager)} 适配 */
    public interface SessionSource {
        String id();
        String title();
        boolean deleted();
        boolean askPending();
        int pendingConfirms();
        String browserNeedsYou();
        String desktopNeedsYou();

        /** M7：子任务待回看开关（默认 false，保持未接适配器的旧 SessionSource 行为不变） */
        default boolean childResultReviewEnabled() { return false; }
        /** M7：父会话是否正在跑/正处于模型回合中（运行中父 Agent 即将在检查点消费，不提示） */
        default boolean parentBusy() { return false; }
        /** M7：已入账但尚未排空进父对话的后台子 Agent 结果候选 */
        default List<ChildResultReviewHints.Candidate> unreviewedChildResults() {
            return java.util.Collections.emptyList();
        }
    }

    private NeedsYouCollector() { }

    /** 纯逻辑采集：忽略已删除 / 空白 id 的会话；每种等待类型最多出一条 Signal */
    public static List<NeedsYouModel.Signal> collect(Collection<? extends SessionSource> sessions) {
        List<NeedsYouModel.Signal> out = new ArrayList<NeedsYouModel.Signal>();
        if (sessions == null) return out;
        for (SessionSource session : sessions) {
            if (session == null || session.deleted()) continue;
            String id = session.id() == null ? "" : session.id().trim();
            if (id.isEmpty()) continue;
            String title = session.title();
            int confirms = session.pendingConfirms();
            if (confirms > 0) out.add(new NeedsYouModel.Signal(id, title, NeedsYouModel.Kind.CONFIRM, confirms));
            if (session.askPending()) out.add(new NeedsYouModel.Signal(id, title, NeedsYouModel.Kind.QUESTION, 1));
            String browser = trimToNull(session.browserNeedsYou());
            if (browser != null) out.add(new NeedsYouModel.Signal(id, title, NeedsYouModel.Kind.BROWSER, 1));
            String desktop = trimToNull(session.desktopNeedsYou());
            if (desktop != null) out.add(new NeedsYouModel.Signal(id, title, NeedsYouModel.Kind.DESKTOP, 1));
            if (session.childResultReviewEnabled() && !session.parentBusy()) {
                List<ChildResultReviewHints.Candidate> pending = ChildResultReviewHints.unviewed(
                        session.unreviewedChildResults(), ChildResultReviewHints.viewedSnapshot());
                NeedsYouModel.Signal review = ChildResultReviewHints.signalFor(id, title, pending);
                if (review != null) out.add(review);
            }
        }
        return out;
    }

    /** 从真实会话管理器采集（后台线程安全；不触发 Chrome 探测 / 不碰确认 UI） */
    public static List<NeedsYouModel.Signal> collect(final SessionManager manager) {
        if (manager == null) return new ArrayList<NeedsYouModel.Signal>();
        final BrowserManager browsers;
        try { browsers = manager.plugins() == null ? null : manager.plugins().browserManager(); }
        catch (Throwable unavailable) { return collectSourcesWithoutBrowser(manager); }
        List<SessionSource> sources = new ArrayList<SessionSource>();
        for (final SessionHandle h : manager.allSessions()) {
            if (h == null || h.deleted) continue;
            sources.add(toSource(h, browsers, manager));
        }
        return collect(sources);
    }

    private static SessionSource toSource(final SessionHandle h, final BrowserManager browsers,
                                          final SessionManager manager) {
        return new SessionSource() {
            @Override public String id() { return h.id; }
            @Override public String title() { return h.title; }
            @Override public boolean deleted() { return h.deleted; }
            @Override public boolean askPending() { return h.askPending; }
            @Override public int pendingConfirms() {
                try { return ConfirmWaitRegistry.pendingFor(h.id); }
                catch (Throwable unavailable) { return 0; }
            }
            @Override public String browserNeedsYou() {
                if (browsers == null) return null;
                try { return browsers.existingNeedsYou(h.id); }
                catch (Throwable unavailable) { return null; }
            }
            @Override public String desktopNeedsYou() {
                try {
                    if (h.loop == null || h.loop.registry() == null) return null;
                    Tool tool = h.loop.registry().get("ComputerControl");
                    if (!(tool instanceof ComputerControl)) return null;
                    return ((ComputerControl) tool).needsYouLabel();
                } catch (Throwable unavailable) { return null; }
            }
            @Override public boolean childResultReviewEnabled() {
                try { return manager.childResultReviewHintEnabled(); }
                catch (Throwable unavailable) { return false; }
            }
            @Override public boolean parentBusy() {
                return h.running || (h.loop != null && h.loop.isInRootTurn());
            }
            @Override public List<ChildResultReviewHints.Candidate> unreviewedChildResults() {
                List<ChildResultReviewHints.Candidate> out = new ArrayList<ChildResultReviewHints.Candidate>();
                try {
                    if (h.loop == null) return out;
                    for (com.minion.core.agent.AgentLoop.ChildNoticeView v : h.loop.unreviewedChildNoticeSnapshot())
                        if (v != null) out.add(new ChildResultReviewHints.Candidate(v.noticeId, v.childId, v.status, v.text));
                } catch (Throwable unavailable) { return out; }
                return out;
            }
        };
    }

    private static List<NeedsYouModel.Signal> collectSourcesWithoutBrowser(final SessionManager manager) {
        List<SessionSource> sources = new ArrayList<SessionSource>();
        for (final SessionHandle h : manager.allSessions()) {
            if (h == null || h.deleted) continue;
            sources.add(toSource(h, null, manager));
        }
        return collect(sources);
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
