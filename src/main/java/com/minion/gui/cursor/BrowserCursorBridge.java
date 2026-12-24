package com.minion.gui.cursor;

import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.core.tools.browser.cursor.BrowserAgentActionFilter;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.HashSet;
import java.util.Set;
import com.minion.core.tools.browser.ViewportTransform;

/**
 * 工作区可视化光标桥（事件流 → {@link AgentCursorOverlay} / 运动模型）。
 *
 * <p>hub 回调线程只做有界队列 enqueue 与单次调度位投递，不调用 {@link BrowserSession} 的同步阻塞方法；
 * 真正的事件应用在 poster（界面线程）上严格 FIFO 排空，并在应用那一刻做代次过滤（{@link BrowserAgentActionFilter}）。
 * 普通 {@code RELEASE} 只让光标微移到松开点、不画「待确认」圈；随后的 {@code STATUS(phase=done)} 结果才调一次
 * {@code release} 按 verified / failed 画绿 / 红 / 橙，避免 Kimi 模型按 actionSeq 去重把最终结果吞掉、也避免橙圈盖绿圈。</p>
 */
public final class BrowserCursorBridge {
    /** 结果状态只认这两个字段；SCROLL 的 deltaY 为 0 时的默认方向幅度（CSS 像素）。 */
    static final int DEFAULT_SCROLL_DELTA = 120;
    private static final int MAX_PENDING = 512;

    /** 视觉层出口：便于无头测试替换；默认实现直接转发给 {@link AgentCursorOverlay}。 */
    public interface Sink {
        void setEnabled(boolean enabled);
        void setVisible(boolean visible);
        void setViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight,
                                double cssWidth, double cssHeight);
        void aim(long sessionEpoch, long seq, double cssX, double cssY,
                 boolean hasPosition, String phase, String label);
        void press(long sessionEpoch, long actionSeq, double cssX, double cssY);
        void release(long sessionEpoch, long actionSeq, boolean verified, boolean failed, String statusText);
        void scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY);
        void clearAndStop();
    }

    /** 与 BrowserDockPane 里 BrowserInput.map 互逆的画面内容区映射参数（overlay 本地坐标系）。 */
    public static final class ViewportMapping {
        public final double offsetX, offsetY, viewWidth, viewHeight, cssWidth, cssHeight;

        public ViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight,
                               double cssWidth, double cssHeight) {
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.viewWidth = viewWidth;
            this.viewHeight = viewHeight;
            this.cssWidth = cssWidth;
            this.cssHeight = cssHeight;
        }

        public static ViewportMapping invalid() {
            return new ViewportMapping(0, 0, 0, 0, 0, 0);
        }

        /**
         * viewW/viewH 与 BrowserInput.map 取同一套 ImageView 局部尺寸，viewOriginX/Y 是 ImageView 左上角在 overlay 内的位置；
         * imageW/imageH 是解码后帧像素宽高，cssW/cssH 是同一帧的主视口 CSS 视口宽高（不重复乘 DPR / zoom）。
         */
        public static ViewportMapping of(double viewW, double viewH, double viewOriginX, double viewOriginY,
                                         double imageW, double imageH, double cssW, double cssH) {
            if (!positiveFinite(viewW) || !positiveFinite(viewH) || !positiveFinite(imageW) || !positiveFinite(imageH)
                    || !positiveFinite(cssW) || !positiveFinite(cssH) || !finite(viewOriginX) || !finite(viewOriginY)) {
                return invalid();
            }
            double[] rect = ViewportTransform.contentRect(viewW, viewH, imageW, imageH);
            if (rect == null) return invalid();
            double contentW = rect[2], contentH = rect[3];
            double left = viewOriginX + rect[0];
            double top = viewOriginY + rect[1];
            return new ViewportMapping(left, top, contentW, contentH, cssW, cssH);
        }

        public boolean isValid() {
            return positiveFinite(viewWidth) && positiveFinite(viewHeight)
                    && positiveFinite(cssWidth) && positiveFinite(cssHeight)
                    && finite(offsetX) && finite(offsetY);
        }

        public double viewX(double cssX) { return ViewportTransform.cssToView(cssX, offsetX, viewWidth, cssWidth); }
        public double viewY(double cssY) { return ViewportTransform.cssToView(cssY, offsetY, viewHeight, cssHeight); }

        private static boolean finite(double v) { return !Double.isNaN(v) && !Double.isInfinite(v); }
        private static boolean positiveFinite(double v) { return finite(v) && v > 0.0; }

        boolean sameAs(ViewportMapping other) {
            return other != null && Double.compare(offsetX, other.offsetX) == 0
                    && Double.compare(offsetY, other.offsetY) == 0
                    && Double.compare(viewWidth, other.viewWidth) == 0
                    && Double.compare(viewHeight, other.viewHeight) == 0
                    && Double.compare(cssWidth, other.cssWidth) == 0
                    && Double.compare(cssHeight, other.cssHeight) == 0;
        }
    }

    private static Sink overlaySink(final AgentCursorOverlay overlay) {
        Objects.requireNonNull(overlay, "overlay");
        return new Sink() {
            @Override public void setEnabled(boolean enabled) { overlay.setEnabled(enabled); }
            @Override public void setVisible(boolean visible) { overlay.view().setVisible(visible); }
            @Override public void setViewportMapping(double offsetX, double offsetY, double viewWidth, double viewHeight,
                                                     double cssWidth, double cssHeight) {
                overlay.setViewportMapping(offsetX, offsetY, viewWidth, viewHeight, cssWidth, cssHeight);
            }
            @Override public void aim(long sessionEpoch, long seq, double cssX, double cssY,
                                      boolean hasPosition, String phase, String label) {
                overlay.aim(sessionEpoch, seq, cssX, cssY, hasPosition, phase, label);
            }
            @Override public void press(long sessionEpoch, long actionSeq, double cssX, double cssY) {
                overlay.press(sessionEpoch, actionSeq, cssX, cssY);
            }
            @Override public void release(long sessionEpoch, long actionSeq, boolean verified, boolean failed, String statusText) {
                overlay.release(sessionEpoch, actionSeq, verified, failed, statusText);
            }
            @Override public void scrollHint(long sessionEpoch, double cssX, double cssY, int deltaY) {
                overlay.scrollHint(sessionEpoch, cssX, cssY, deltaY);
            }
            @Override public void clearAndStop() { overlay.clearAndStop(); }
        };
    }

    private final Sink sink;
    private final Supplier<BrowserSession> sessionSupplier;
    private final BooleanSupplier switchSupplier;
    private final Runnable autoShowAction;
    private final Supplier<ViewportMapping> mappingSupplier;
    private volatile BooleanSupplier autoShowSuppressSupplier;
    private volatile Runnable actionObservedHook;
    private static final class QueuedEvent {
        final long gen;
        final BrowserAgentActionEvent event;
        QueuedEvent(long gen, BrowserAgentActionEvent event) { this.gen = gen; this.event = event; }
    }

    private final Consumer<Runnable> poster;
    private final BrowserAgentActionFilter epochFilter = new BrowserAgentActionFilter();
    private final Object queueLock = new Object();
    private final ArrayDeque<QueuedEvent> pending = new ArrayDeque<QueuedEvent>();
    private final ScheduledExecutorService binder;

    private volatile boolean closed;
    private volatile long queueGeneration;
    private volatile BrowserSession lastResolvedSession;
    private volatile boolean lastResolvedSwitch;
    private boolean resolvedOnce;

    private boolean drainScheduled;          // queueLock
    private long applyFailureCount;          // queueLock，被隔离跳过的坏事件计数
    private BrowserAgentActionHub.Subscription subscription; // poster（FX）线程
    private volatile BrowserSession attachedSession;         // poster（FX）线程写；latchTakeover 跨线程读
    private boolean switchStateKnown, lastSwitchOn;          // poster（FX）线程
    private ViewportMapping lastMapping;                     // poster（FX）线程
    private boolean autoShown;                               // poster（FX）线程
    private int autoShowCount;                               // poster（FX）线程，诊断 / 测试用
    private boolean hasLastCss;                              // poster（FX）线程：最近一个已知画面位置，供无坐标状态文字保留指针
    private double lastCssX, lastCssY;                       // poster（FX）线程
    private BrowserSession lastLoggedSession;                 // poster（FX）线程：开关 / 订阅诊断日志去重
    private boolean lastLoggedSwitchOn, lastLoggedSubscribed, cursorLogWritten;
    private volatile boolean takeoverLatched;
    private volatile BrowserSession takeoverLatchSession;
    private final Object takeoverLock = new Object();
    private long takeoverAttemptSeq;
    private volatile String lastObservedTargetId = "";
    private long lastClickSeq;
    private final Set<Long> completedClickSeqs = new HashSet<Long>();
    private static final int MAX_COMPLETED_CLICK_SEQS = 256;

    public boolean isTakeoverLatched() { return takeoverLatched; }
    public String lastObservedTargetId() { return lastObservedTargetId; }
    public long lastClickSeq() { return lastClickSeq; }
    public void latchTakeover() { beginTakeoverLatch(); }
    private long beginTakeoverLatch() {
        long attempt;
        synchronized (takeoverLock) {
            attempt = ++takeoverAttemptSeq;
            takeoverLatchSession = attachedSession;
            takeoverLatched = true;
        }
        try { poster.accept(() -> { if (!closed) sink.clearAndStop(); }); } catch (RuntimeException ignored) { }
        return attempt;
    }
    private void releaseTakeoverLatchIfAttempt(long attempt) {
        synchronized (takeoverLock) {
            if (!closed && takeoverAttemptSeq == attempt) releaseTakeoverLatch();
        }
    }
    public void releaseTakeoverLatch() {
        synchronized (takeoverLock) {
            takeoverLatched = false;
            takeoverLatchSession = null;
        }
    }
    public void releaseTakeoverLatchIfResumed(boolean resumeSucceeded) {
        if (resumeSucceeded) releaseTakeoverLatch();
    }

    public static String normalizePhase(String phase, String kind) {
        String p = phase == null ? "" : phase.trim().toLowerCase(java.util.Locale.ROOT);
        String k = kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        if ("press".equals(p) || "release".equals(p) || "click".equals(p) || "press".equals(k) || "release".equals(k)) return "clicking";
        if ("scroll".equals(p) || "scrolling".equals(p) || "scroll".equals(k)) return "scrolling";
        if ("typing".equals(p) || "phase_typing".equals(p)) return "typing";
        if ("thinking".equals(p) || "phase_thinking".equals(p)) return "thinking";
        if ("loading".equals(p) || "phase_loading".equals(p)) return "loading";
        if ("done".equals(p) || "phase_done".equals(p)) return "done";
        if ("idle".equals(p)) return "idle";
        if ("browsing".equals(p)) return "browsing";
        return BrowserAgentActionEvent.CLEAR.equals(k) ? "idle" : "browsing";
    }

    public BrowserCursorBridge(AgentCursorOverlay overlay,
                               Supplier<BrowserSession> sessionSupplier,
                               BooleanSupplier switchSupplier,
                               Runnable autoShowAction,
                               Supplier<ViewportMapping> mappingSupplier,
                               Consumer<Runnable> poster) {
        this(overlaySink(overlay), sessionSupplier, switchSupplier, autoShowAction, mappingSupplier, poster, true);
    }

    public BrowserCursorBridge(Sink sink,
                               Supplier<BrowserSession> sessionSupplier,
                               BooleanSupplier switchSupplier,
                               Runnable autoShowAction,
                               Supplier<ViewportMapping> mappingSupplier,
                               Consumer<Runnable> poster,
                               boolean periodicBind) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.sessionSupplier = sessionSupplier;
        this.switchSupplier = switchSupplier;
        this.autoShowAction = autoShowAction;
        this.mappingSupplier = mappingSupplier;
        this.poster = Objects.requireNonNull(poster, "poster");
        if (periodicBind) {
            binder = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "minion-browser-cursor-bind");
                t.setDaemon(true);
                return t;
            });
            binder.scheduleWithFixedDelay(this::pollSessionAndSwitchQuietly, 0, 1, TimeUnit.SECONDS);
        } else {
            binder = null;
        }
    }

    /** 会话 / 开关现读放在后台 binder 线程，避免在界面线程调 BrowserManager.existingSession() 等会话锁。 */
    private void pollSessionAndSwitchQuietly() {
        if (closed) return;
        try {
            final boolean on = readSwitch();
            final BrowserSession session = on && sessionSupplier != null ? sessionSupplier.get() : null;
            if (resolvedOnce && session == lastResolvedSession && on == lastResolvedSwitch) return;
            resolvedOnce = true;
            lastResolvedSession = session;
            lastResolvedSwitch = on;
            poster.accept(() -> applyRefresh(session, on));
        } catch (RuntimeException ignored) {
            // 取会话失败这一轮跳过，下一秒再试；绝不影响界面
        }
    }

    /** 面板显示 / 会话切换时立即催一次绑定（只调度后台读取，不在调用线程等会话锁）。 */
    public void triggerRefresh() {
        if (closed) return;
        if (binder != null) binder.execute(this::pollSessionAndSwitchQuietly);
        else {
            final boolean on = readSwitch();
            final BrowserSession session = on && sessionSupplier != null ? sessionSupplier.get() : null;
            poster.accept(() -> applyRefresh(session, on));
        }
    }

    /** 同步在 poster 线程执行一次刷新（测试或确定已在界面线程时用）。 */
    public void refreshNow() {
        final boolean on = readSwitch();
        final BrowserSession session = on && sessionSupplier != null ? sessionSupplier.get() : null;
        applyRefresh(session, on);
    }

    private void applyRefresh(BrowserSession session, boolean on) {
        if (closed) return;
        if (!on) {
            closeSubscription();
            invalidateQueue();
            attachedSession = null;
            epochFilter.reset();
            hasLastCss = false;
            if (!switchStateKnown || lastSwitchOn) {
                sink.setEnabled(false);
                sink.setVisible(false);
                sink.clearAndStop();
            }
            switchStateKnown = true;
            lastSwitchOn = false;
            logCursorBinding(session, false);
            return;
        }
        if (!switchStateKnown || !lastSwitchOn) {
            sink.setEnabled(true);
            sink.setVisible(true);
            epochFilter.reset();
            hasLastCss = false;
            autoShown = false;
            lastSwitchOn = true;
            switchStateKnown = true;
        }
        if (session != attachedSession) {
            closeSubscription();
            invalidateQueue();
            attachedSession = session;
            epochFilter.reset();
            hasLastCss = false;
            autoShown = false;
            lastMapping = null;
            sink.clearAndStop();
            completedClickSeqs.clear();
            lastClickSeq = 0;
            if (session != null) {
                BrowserAgentActionHub hub = session.agentActions();
                if (hub != null && hub.isEnabled()) subscription = hub.subscribe(new BrowserAgentActionListenerImpl(queueGeneration));
            }
        } else if (session != null && (subscription == null || !subscription.isOpen())) {
            BrowserAgentActionHub hub = session.agentActions();
            if (hub != null && hub.isEnabled()) {
                closeSubscription();
                final long gen = invalidateQueue();
                subscription = hub.subscribe(new BrowserAgentActionListenerImpl(gen));
            }
        }
        logCursorBinding(session, on);
    }

    private void logCursorBinding(BrowserSession session, boolean switchOn) {
        boolean subscribed = switchOn && subscription != null && subscription.isOpen();
        if (cursorLogWritten && lastLoggedSwitchOn == switchOn && lastLoggedSubscribed == subscribed
                && lastLoggedSession == session) return;
        cursorLogWritten = true;
        lastLoggedSwitchOn = switchOn;
        lastLoggedSubscribed = subscribed;
        lastLoggedSession = session;
        com.minion.core.diagnostics.DiagnosticLog.info("browser-cursor",
                "browser.agentCursorEnabled=" + switchOn + " hubSubscribed=" + subscribed + " sessionAttached=" + (session != null));
    }

    /** 「本轮不要自动拽回」的来源（生产接 SessionHandle.suppressBrowserAutoShow / 窗口最小化）。 */
    public void setAutoShowSuppressSupplier(BooleanSupplier supplier) { this.autoShowSuppressSupplier = supplier; }

    /** 桥在 poster 线程应用一条非 CLEAR 且未被代次过滤丢弃的动作事件后回调（缺帧状态诊断用）。 */
    public void setActionObservedHook(Runnable hook) { this.actionObservedHook = hook; }

    private boolean autoShowSuppressed() {
        BooleanSupplier supplier = autoShowSuppressSupplier;
        if (supplier == null) return false;
        try { return supplier.getAsBoolean(); } catch (RuntimeException broken) { return true; }
    }

    private long invalidateQueue() {
        synchronized (queueLock) {
            queueGeneration++;
            pending.clear();
            return queueGeneration;
        }
    }

    private void closeSubscription() {
        if (subscription != null) {
            try { subscription.close(); } catch (RuntimeException ignored) { }
            subscription = null;
        }
    }

    private boolean readSwitch() {
        try { return switchSupplier == null || switchSupplier.getAsBoolean(); }
        catch (RuntimeException broken) { return false; }
    }

    /** 每次订阅单独创建并捕获当次订阅的队列代次 gen：换订阅后旧回调迟到的事件带旧 gen，一律丢弃。 */
    private final class BrowserAgentActionListenerImpl implements com.minion.core.tools.browser.cursor.BrowserAgentActionListener {
        private final long gen;
        BrowserAgentActionListenerImpl(long gen) { this.gen = gen; }
        @Override public void onAgentAction(BrowserAgentActionEvent event) { enqueue(gen, event); }
    }

    public void enqueue(BrowserAgentActionEvent event) {
        enqueue(queueGeneration, event);
    }

    void enqueue(long gen, BrowserAgentActionEvent event) {
        if (event == null || closed) return;
        boolean schedule = false;
        synchronized (queueLock) {
            if (closed || gen != queueGeneration) return;   // 旧订阅回调迟到：直接不入队
            if (pending.size() >= MAX_PENDING) {
                QueuedEvent victim = null;
                for (QueuedEvent candidate : pending) {
                    if (!candidate.event.critical) { victim = candidate; break; }
                }
                if (victim == null) {
                    for (QueuedEvent candidate : pending) {
                        if (!BrowserAgentActionEvent.CLEAR.equals(candidate.event.kind)) { victim = candidate; break; }
                    }
                }
                if (victim != null) pending.remove(victim);
                else if (!BrowserAgentActionEvent.CLEAR.equals(event.kind)) return;   // 全是 CLEAR 时绝不挤掉清屏
            }
            pending.addLast(new QueuedEvent(gen, event));
            if (!drainScheduled) { drainScheduled = true; schedule = true; }
        }
        if (schedule) {
            try {
                poster.accept(this::drainOnFx);
            } catch (RuntimeException postingFailed) {
                synchronized (queueLock) { drainScheduled = false; }
            }
        }
    }

    /** poster（FX）线程：严格 FIFO 排空；单条坏事件隔离跳过，绝不因异常把调度位卡死在 true。 */
    private void drainOnFx() {
        boolean finishedCleanly = false;
        try {
            while (!closed) {
                QueuedEvent item;
                synchronized (queueLock) {
                    item = pending.pollFirst();
                    if (item == null) {
                        drainScheduled = false;
                        finishedCleanly = true;
                        break;
                    }
                }
                if (item.gen != queueGeneration) continue;   // 出队应用前再核一次订阅代次，旧代次项直接跳过
                try {
                    applyOne(item.event);
                } catch (RuntimeException applyFailed) {
                    synchronized (queueLock) { applyFailureCount++; }
                    System.err.println("可视化事件应用失败已跳过 seq=" + item.event.seq + ": " + applyFailed.getMessage());
                }
            }
        } catch (RuntimeException drainFailure) {
            System.err.println("可视化事件排空异常：" + drainFailure.getMessage());
        } finally {
            Runnable repost = null;
            synchronized (queueLock) {
                if (closed || pending.isEmpty()) {
                    drainScheduled = false;
                } else if (!finishedCleanly || !drainScheduled) {
                    // 异常退出后队列仍有未处理项：补投一次 drain（poster 在锁外调用，同步 poster 也不会重入死锁）
                    drainScheduled = true;
                    repost = new Runnable() { @Override public void run() { drainOnFx(); } };
                }
            }
            if (repost != null) {
                try { poster.accept(repost); }
                catch (RuntimeException postFailed) { synchronized (queueLock) { drainScheduled = false; } }
            }
        }
    }

    /** 只在 poster 线程调用：应用这一刻的代次过滤 + 事件映射。 */
    private void applyOne(BrowserAgentActionEvent e) {
        if (closed) return;
        if (!readSwitch()) {
            if (lastSwitchOn || !switchStateKnown) applyRefresh(null, false);
            return;
        }
        if (BrowserAgentActionEvent.CLEAR.equals(e.kind)) {
            epochFilter.reset();
            epochFilter.accept(e);
            hasLastCss = false;
            sink.clearAndStop();
            return;
        }
        if (takeoverLatched && (takeoverLatchSession == null || takeoverLatchSession == attachedSession)) return;
        boolean newer = epochFilter.isNewerEpoch(e);
        if (!epochFilter.accept(e)) return;   // 清屏 / 换代次之后迟到的旧代次事件，在应用这一刻丢弃
        if (!e.targetId.isEmpty()) lastObservedTargetId = e.targetId;
        if (newer) {
            hasLastCss = false;
            sink.clearAndStop();        // 新代次先清旧画面并解绑视觉层 epoch，再绑定新 epoch
        }

        if (!autoShown && !autoShowSuppressed()) {
            autoShown = true;
            autoShowCount++;
            if (autoShowAction != null) {
                try { autoShowAction.run(); } catch (RuntimeException showFailed) {
                    System.err.println("浏览器面板自动显示失败（继续绘制光标）：" + showFailed.getMessage());
                }
            }
        }
        syncMappingNow();

        switch (e.kind) {
            case BrowserAgentActionEvent.AIM:
                sink.aim(e.sessionEpoch, e.seq, e.cssX, e.cssY, e.hasPosition, normalizePhase(e.phase, e.kind), e.label);
                break;
            case BrowserAgentActionEvent.PRESS:
                observeClickSeq(e);
                if (e.hasPosition) sink.press(e.sessionEpoch, e.seq, e.cssX, e.cssY);
                break;
            case BrowserAgentActionEvent.RELEASE:
                observeClickSeq(e);
                // 松开只微移到松开点，不画橙色待确认圈、也不消费 release 的 actionSeq；最终颜色等 STATUS(done)
                if (e.hasPosition) sink.aim(e.sessionEpoch, e.seq, e.cssX, e.cssY, true, normalizePhase(e.phase, e.kind), e.label);
                break;
            case BrowserAgentActionEvent.STATUS:
                if (BrowserAgentActionEvent.PHASE_DONE.equals(e.phase)) {
                    long click = e.actionId == 0 ? e.seq : e.actionId;
                    if (completedClickSeqs.contains(click)) break;
                    if (completedClickSeqs.size() >= MAX_COMPLETED_CLICK_SEQS) completedClickSeqs.clear();
                    completedClickSeqs.add(click);
                    if (click > lastClickSeq) lastClickSeq = click;
                    sink.release(e.sessionEpoch, e.seq, e.verified, e.failed, e.statusText);
                } else if (e.hasPosition) {
                    sink.aim(e.sessionEpoch, e.seq, e.cssX, e.cssY, true, normalizePhase(e.phase, e.kind), e.label);
                } else if (hasLastCss) {
                    // 无坐标中间状态（如 typing）：只更新状态胶囊并保持指针停在最近已知位置，不隐藏指针
                    sink.aim(e.sessionEpoch, e.seq, lastCssX, lastCssY, true, normalizePhase(e.phase, e.kind), e.label);
                } else {
                    // 没有坐标也不传假坐标：模型只更新状态文字/颜色，不隐藏已有指针（本来没指针则仍不显示）
                    sink.aim(e.sessionEpoch, e.seq, 0, 0, false, normalizePhase(e.phase, e.kind), e.label);
                }
                break;
            case BrowserAgentActionEvent.SCROLL:
                if (e.hasPosition) sink.scrollHint(e.sessionEpoch, e.cssX, e.cssY, scrollDeltaY(e.deltaY));
                break;
            default:
                break;
        }
        if (e.hasPosition) {
            hasLastCss = true;
            lastCssX = e.cssX;
            lastCssY = e.cssY;
        }
        Runnable observed = actionObservedHook;
        if (observed != null) {
            try { observed.run(); } catch (RuntimeException hookFailed) { /* 状态提示失败不影响光标绘制 */ }
        }
    }

    private void observeClickSeq(BrowserAgentActionEvent e) {
        long click = e.actionId == 0 ? e.seq : e.actionId;
        if (click > lastClickSeq) lastClickSeq = click;
    }

    private static int scrollDeltaY(double deltaY) {
        long rounded = Math.round(deltaY);
        if (rounded == 0L) return DEFAULT_SCROLL_DELTA;
        if (rounded > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        if (rounded < Integer.MIN_VALUE) return Integer.MIN_VALUE;
        return (int) rounded;
    }

    public void syncMappingNow() {
        if (mappingSupplier == null) return;
        ViewportMapping m = mappingSupplier.get();
        if (m == null) m = ViewportMapping.invalid();
        if (!m.sameAs(lastMapping)) {
            lastMapping = m;
            sink.setViewportMapping(m.offsetX, m.offsetY, m.viewWidth, m.viewHeight, m.cssWidth, m.cssHeight);
        }
    }

    public void triggerSyncMapping() {
        if (!closed) poster.accept(() -> { if (!closed) syncMappingNow(); });
    }

    /** 面板隐藏（切页签 / suspend 收起 / 启动默认收起）：只清指针视觉残留，不改 autoShown。
     *  首次自动弹出前若把 autoShown 锁成 true，启动 suspend 后就再也不会自动弹出；用户手动收起工作区走 suppressBrowserAutoShow。 */
    public void onPanelHidden() {
        poster.accept(() -> {
            if (closed) return;
            sink.clearAndStop();
        });
    }

    /** 新一轮对话开始（running false→true）：重置本会话自动弹出计数去抖，模型首次操作浏览器可再自动弹出一次。 */
    public void onNewTurnStarted() {
        poster.accept(() -> { if (!closed) autoShown = false; });
    }

    /** 会话 id 变了：重新允许本会话自动显示一次。 */
    public void onSessionIdChanged() {
        poster.accept(() -> {
            if (closed) return;
            autoShown = false;
            lastResolvedSession = null;   // 促使下一次 binder 重读会话
        });
        triggerRefresh();
    }

    public void onManualOpen() {
        poster.accept(() -> { if (!closed) autoShown = false; });
    }

    public int autoShowCount() { return autoShowCount; }

    public long applyFailureCount() { synchronized (queueLock) { return applyFailureCount; } }

    long queueGenerationForTest() { return queueGeneration; }

    int pendingCount() { synchronized (queueLock) { return pending.size(); } }

    /** 关闭面板时调用：注销订阅、停 binder、清队列并清视觉层。 */
    public void close() {
        synchronized (queueLock) {
            closed = true;
            releaseTakeoverLatch();
            lastObservedTargetId = "";
            queueGeneration++;
            pending.clear();
            drainScheduled = false;
        }
        if (binder != null) binder.shutdownNow();
        try {
            poster.accept(() -> {
                closeSubscription();
                attachedSession = null;
                epochFilter.reset();
                sink.clearAndStop();
                sink.setEnabled(false);
                sink.setVisible(false);
            });
        } catch (RuntimeException toolkitGone) {
            closeSubscription();
            attachedSession = null;
        }
    }

    /** 供无头测试或诊断观察当前订阅是否仍挂着。 */
    public boolean isSubscribed() {
        BrowserAgentActionHub.Subscription s = subscription;
        return s != null && s.isOpen();
    }

    /** 复用现有「接管」按钮：立即清屏，并在新建守护线程上发 CLEAR + 会话接管闩锁（绝不占 FX 线程）。 */
    public void requestTakeoverAsync(String label) {
        final long attempt = beginTakeoverLatch();
        final String cleanLabel = label == null || label.trim().isEmpty() ? "用户点击人工接管" : label;
        Thread worker = new Thread(() -> {
            boolean ok = false;
            try {
                BrowserSession session = sessionSupplier == null ? null : sessionSupplier.get();
                BrowserAgentActionHub.requestTakeover(session, cleanLabel);
                ok = true;
            } catch (Exception failure) {
                System.err.println("人工接管请求未完成（本地光标已清屏）：" + failure.getMessage());
            } finally {
                if (!ok) releaseTakeoverLatchIfAttempt(attempt);
            }
        }, "minion-browser-cursor-takeover");
        worker.setDaemon(true);
        worker.start();
    }
}
