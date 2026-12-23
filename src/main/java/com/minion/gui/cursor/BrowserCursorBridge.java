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
            double scale = Math.min(viewW / imageW, viewH / imageH);
            double contentW = imageW * scale, contentH = imageH * scale;
            double left = viewOriginX + (viewW - contentW) / 2.0;
            double top = viewOriginY + (viewH - contentH) / 2.0;
            return new ViewportMapping(left, top, contentW, contentH, cssW, cssH);
        }

        public boolean isValid() {
            return positiveFinite(viewWidth) && positiveFinite(viewHeight)
                    && positiveFinite(cssWidth) && positiveFinite(cssHeight)
                    && finite(offsetX) && finite(offsetY);
        }

        public double viewX(double cssX) { return offsetX + cssX * viewWidth / cssWidth; }
        public double viewY(double cssY) { return offsetY + cssY * viewHeight / cssHeight; }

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
    private final Consumer<Runnable> poster;
    private final BrowserAgentActionListenerImpl listener = new BrowserAgentActionListenerImpl();
    private final BrowserAgentActionFilter epochFilter = new BrowserAgentActionFilter();
    private final Object queueLock = new Object();
    private final ArrayDeque<BrowserAgentActionEvent> pending = new ArrayDeque<BrowserAgentActionEvent>();
    private final ScheduledExecutorService binder;

    private volatile boolean closed;
    private volatile BrowserSession lastResolvedSession;
    private volatile boolean lastResolvedSwitch;
    private boolean resolvedOnce;

    private boolean drainScheduled;          // queueLock
    private BrowserAgentActionHub.Subscription subscription; // poster（FX）线程
    private BrowserSession attachedSession;                  // poster（FX）线程
    private boolean switchStateKnown, lastSwitchOn;          // poster（FX）线程
    private ViewportMapping lastMapping;                     // poster（FX）线程
    private boolean autoShown;                               // poster（FX）线程
    private int autoShowCount;                               // poster（FX）线程，诊断 / 测试用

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
            attachedSession = null;
            epochFilter.reset();
            if (!switchStateKnown || lastSwitchOn) {
                sink.setEnabled(false);
                sink.setVisible(false);
                sink.clearAndStop();
            }
            switchStateKnown = true;
            lastSwitchOn = false;
            return;
        }
        if (!switchStateKnown || !lastSwitchOn) {
            sink.setEnabled(true);
            sink.setVisible(true);
            epochFilter.reset();
            lastSwitchOn = true;
            switchStateKnown = true;
        }
        if (session != attachedSession) {
            closeSubscription();
            attachedSession = session;
            epochFilter.reset();
            autoShown = false;
            lastMapping = null;
            sink.clearAndStop();
            if (session != null) {
                BrowserAgentActionHub hub = session.agentActions();
                if (hub != null && hub.isEnabled()) subscription = hub.subscribe(listener);
            }
        } else if (session != null && subscription == null) {
            BrowserAgentActionHub hub = session.agentActions();
            if (hub != null && hub.isEnabled()) subscription = hub.subscribe(listener);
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

    /** hub 回调线程入口：只入队 + 单次调度，不碰会话同步方法、不调 overlay。 */
    private final class BrowserAgentActionListenerImpl implements com.minion.core.tools.browser.cursor.BrowserAgentActionListener {
        @Override public void onAgentAction(BrowserAgentActionEvent event) { enqueue(event); }
    }

    public void enqueue(BrowserAgentActionEvent event) {
        if (event == null || closed) return;
        boolean schedule = false;
        synchronized (queueLock) {
            if (closed) return;
            if (pending.size() >= MAX_PENDING) {
                BrowserAgentActionEvent victim = null;
                for (BrowserAgentActionEvent candidate : pending) {
                    if (!candidate.critical) { victim = candidate; break; }
                }
                if (victim != null) pending.remove(victim);
                else pending.pollFirst();
            }
            pending.addLast(event);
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

    /** poster（FX）线程：严格 FIFO 排空；CLEAR 与动作事件同队列保序。 */
    private void drainOnFx() {
        try {
            while (!closed) {
                BrowserAgentActionEvent event;
                synchronized (queueLock) {
                    event = pending.pollFirst();
                    if (event == null) {
                        drainScheduled = false;
                        return;
                    }
                }
                applyOne(event);
            }
        } finally {
            synchronized (queueLock) {
                if (closed || pending.isEmpty()) drainScheduled = false;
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
            sink.clearAndStop();
            return;
        }
        boolean newer = epochFilter.isNewerEpoch(e);
        if (!epochFilter.accept(e)) return;   // 清屏 / 换代次之后迟到的旧代次事件，在应用这一刻丢弃
        if (newer) sink.clearAndStop();        // 新代次先清旧画面并解绑视觉层 epoch，再绑定新 epoch

        if (!autoShown) {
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
                sink.aim(e.sessionEpoch, e.seq, e.cssX, e.cssY, e.hasPosition, e.phase, e.label);
                break;
            case BrowserAgentActionEvent.PRESS:
                if (e.hasPosition) sink.press(e.sessionEpoch, e.seq, e.cssX, e.cssY);
                break;
            case BrowserAgentActionEvent.RELEASE:
                // 松开只微移到松开点，不画橙色待确认圈、也不消费 release 的 actionSeq；最终颜色等 STATUS(done)
                if (e.hasPosition) sink.aim(e.sessionEpoch, e.seq, e.cssX, e.cssY, true, e.phase, e.label);
                break;
            case BrowserAgentActionEvent.STATUS:
                if (BrowserAgentActionEvent.PHASE_DONE.equals(e.phase)) {
                    sink.release(e.sessionEpoch, e.seq, e.verified, e.failed, e.statusText);
                } else {
                    sink.aim(e.sessionEpoch, e.seq, e.cssX, e.cssY, e.hasPosition, e.phase, e.label);
                }
                break;
            case BrowserAgentActionEvent.SCROLL:
                if (e.hasPosition) sink.scrollHint(e.sessionEpoch, e.cssX, e.cssY, scrollDeltaY(e.deltaY));
                break;
            default:
                break;
        }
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

    /** 面板隐藏：清掉指针视觉残留并记住「本会话不再自动拽回」，订阅保留以便会话切换后仍能重绑。 */
    public void onPanelHidden() {
        poster.accept(() -> {
            if (closed) return;
            autoShown = true;
            sink.clearAndStop();
        });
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

    /** 关闭面板时调用：注销订阅、停 binder、清队列并清视觉层。 */
    public void close() {
        synchronized (queueLock) {
            closed = true;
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
        poster.accept(() -> { if (!closed) sink.clearAndStop(); });
        final String cleanLabel = label == null || label.trim().isEmpty() ? "用户点击人工接管" : label;
        Thread worker = new Thread(() -> {
            try {
                BrowserSession session = sessionSupplier == null ? null : sessionSupplier.get();
                BrowserAgentActionHub.requestTakeover(session, cleanLabel);
            } catch (Exception failure) {
                System.err.println("人工接管请求未完成（本地光标已清屏）：" + failure.getMessage());
            }
        }, "minion-browser-cursor-takeover");
        worker.setDaemon(true);
        worker.start();
    }
}
