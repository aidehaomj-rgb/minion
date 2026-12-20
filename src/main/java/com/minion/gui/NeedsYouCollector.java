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
            sources.add(new SessionSource() {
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
            });
        }
        return collect(sources);
    }

    private static List<NeedsYouModel.Signal> collectSourcesWithoutBrowser(final SessionManager manager) {
        List<SessionSource> sources = new ArrayList<SessionSource>();
        for (final SessionHandle h : manager.allSessions()) {
            if (h == null || h.deleted) continue;
            sources.add(new SessionSource() {
                @Override public String id() { return h.id; }
                @Override public String title() { return h.title; }
                @Override public boolean deleted() { return h.deleted; }
                @Override public boolean askPending() { return h.askPending; }
                @Override public int pendingConfirms() { return ConfirmWaitRegistry.pendingFor(h.id); }
                @Override public String browserNeedsYou() { return null; }
                @Override public String desktopNeedsYou() {
                    try {
                        if (h.loop == null || h.loop.registry() == null) return null;
                        Tool tool = h.loop.registry().get("ComputerControl");
                        return tool instanceof ComputerControl ? ((ComputerControl) tool).needsYouLabel() : null;
                    } catch (Throwable unavailable) { return null; }
                }
            });
        }
        return collect(sources);
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
