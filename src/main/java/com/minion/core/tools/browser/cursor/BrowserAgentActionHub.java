package com.minion.core.tools.browser.cursor;

import com.google.gson.JsonObject;
import com.minion.core.tools.browser.BrowserSession;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * 浏览器动作事件流的 hub（工作区可视化光标用，2026-12-23）：{@code BrowserSession} 在真实动作的链路上发，
 * 界面侧 {@link #subscribe} 订阅。只传元数据，自己不碰浏览器，也不往页面多发任何输入。
 *
 * <p><b>发射侧（动作线程、CDP 读线程）</b>：{@link #begin} 拿到一次动作的句柄（{@link Action}），
 * 之后 aim / press / release / scroll / result；{@link #advanceEpoch} 在会话切换、主框架导航时换代次；
 * {@link #clear} 立刻清屏。发射方法全都不抛异常、不等待、不在调用线程上调订阅方——没有订阅者、开关关着时直接返回。</p>
 *
 * <p><b>顺序与丢弃</b>：事件带 hub 内单调递增的 {@code seq}，每个订阅各有一条有界队列、各有一条守护线程，
 * 按 seq 顺序回调。能丢的只有两类：队列里紧挨着的 AIM 只留最新一条；满了先丢最旧的 AIM，再丢最旧的中间状态。
 * 关键事件（PRESS / RELEASE / SCROLL / CLEAR / 带结果的 STATUS）排在后面只有关键事件时照收，
 * 一直到硬上限（容量的 {@value #HARD_CAPACITY_FACTOR} 倍，订阅方已经卡死几千次动作）才丢最旧的，并计入
 * {@link Subscription#criticalDropped()}。</p>
 *
 * <p><b>代次</b>：{@code sessionEpoch} 取自 JVM 级的计数，每次会话切换、主导航、清屏都换成更大的值，跨会话也不倒退。
 * 一次动作的事件都带动作开始时的代次。每个订阅只认自己见过的最大代次：清屏、换页之后，旧代次上迟到的事件
 * （比如接管那一刻还没跑完的动作余下的 RELEASE）在投递时就不交给订阅方，计入 {@link Subscription#staleDropped()}。
 * 事件先投递到界面线程再应用的话，投递前过了也不算，应用的时候用 {@link BrowserAgentActionFilter} 再核一次。</p>
 *
 * <p><b>开关</b>：纯显示开关，由 {@link #setEnabledBy} 给一个现读的来源（{@code BrowserManager} 接的是 tools.json 的
 * {@code browser.agentCursorEnabled}），每次订阅、发射都现看。关着的时候订阅登记不上、发射是空操作。</p>
 */
public final class BrowserAgentActionHub implements AutoCloseable {
    public static final int DEFAULT_CAPACITY = 256;
    public static final String LABEL_TAKEOVER = "用户接管";
    public static final String LABEL_DISABLED = "可视化光标已关闭";
    static final int HARD_CAPACITY_FACTOR = 8;
    static final long WORKER_IDLE_MS = 30_000L;
    private static final AtomicLong EPOCHS = new AtomicLong();
    private static final AtomicLong HUB_NUMBERS = new AtomicLong();
    private static final BooleanSupplier ALWAYS_ON = new BooleanSupplier() {
        @Override public boolean getAsBoolean() { return true; }
    };
    private static final BooleanSupplier ALWAYS_OFF = new BooleanSupplier() {
        @Override public boolean getAsBoolean() { return false; }
    };

    /** 一次订阅；{@link #close()} 注销：立刻停回调、丢掉还没送的 */
    public interface Subscription extends AutoCloseable {
        boolean isOpen();
        @Override void close();
        /** 被更新的一条 AIM 顶掉的 AIM 条数 */
        long merged();
        /** 因为队列满丢掉的 AIM / 中间状态条数 */
        long dropped();
        /** 代次已经过去、投递时没交给订阅方的条数（清屏之后旧动作余下的事件、换了会话的旧事件） */
        long staleDropped();
        /** 到了硬上限才丢的关键事件条数；正常情况恒为 0 */
        long criticalDropped();
        /** 回调抛异常的次数 */
        long listenerErrors();
        int queued();
    }

    /** 一次真实动作的发射句柄。方法都不抛异常、不阻塞；hub 上没有订阅者时拿到的是空句柄，调什么都是空操作 */
    public static final class Action {
        private static final Action NONE = new Action(null, 0, 0, "", "");

        private final BrowserAgentActionHub hub;
        /** 这次动作的编号，hub 内唯一递增；空句柄是 0 */
        public final long id;
        /** 动作开始时的代次 */
        public final long epoch;
        private final String label;
        private final String phase;
        private volatile String targetId = "";
        private boolean emitted;      // hub.lock
        private boolean terminal;     // hub.lock
        private boolean ended;        // hub.lock

        private Action(BrowserAgentActionHub hub, long id, long epoch, String label, String phase) {
            this.hub = hub;
            this.id = id;
            this.epoch = epoch;
            this.label = label;
            this.phase = phase;
        }

        /** 空句柄（{@code BrowserSession} 里「当前没有动作」的初值） */
        public static Action none() { return NONE; }

        public boolean isNone() { return hub == null; }

        /** 动作落在哪个页签；之后这条动作的事件都带上它 */
        public Action on(String tabId) {
            this.targetId = tabId == null ? "" : tabId;
            return this;
        }

        /** 目标确定了，指针移过去。{@code positionKind} 是 PLAN_POINT 或 RECT_CENTER_ESTIMATE；别的一律按没有坐标 */
        public long aim(double x, double y, String positionKind) {
            return fire(BrowserAgentActionEvent.AIM, x, y, positionKind, false, false, "", 0, 0, phase, label);
        }

        /** 鼠标真的按下去了（那一条输入已经被浏览器接受） */
        public long press(double x, double y) {
            return fire(BrowserAgentActionEvent.PRESS, x, y, BrowserAgentActionEvent.PLAN_POINT, false, false, "", 0, 0, phase, label);
        }

        /** 鼠标真的松开了（那一条输入已经被浏览器接受）。结果还没核对：verified / failed 都是 false */
        public long release(double x, double y) {
            return fire(BrowserAgentActionEvent.RELEASE, x, y, BrowserAgentActionEvent.PLAN_POINT, false, false, "", 0, 0, phase, label);
        }

        /** 真的发了滚轮。{@code positionKind} 是 PLAN_POINT 或 NONE */
        public long scroll(double x, double y, String positionKind, double deltaX, double deltaY) {
            return fire(BrowserAgentActionEvent.SCROLL, x, y, positionKind, false, false, "", deltaX, deltaY, phase, label);
        }

        /** 中间状态（正在输入之类），不带结果；队列满的时候可以丢 */
        public long status(String phase, String label) {
            return fire(BrowserAgentActionEvent.STATUS, 0, 0, BrowserAgentActionEvent.NONE, false, false, "", 0, 0, phase, label);
        }

        /**
         * 这次动作的结果，整次动作只认第一条。{@code verified} 只能来自现有的回执核对；{@code failed} 只能来自现有的
         * 「明确未执行」证据；两个都给不了就是「已发出但没有验证」。
         */
        public long result(boolean verified, boolean failed, String statusText) {
            try {
                if (hub == null) return 0;
                synchronized (hub.lock) {
                    if (terminal) return 0;
                    return hub.fireLocked(this, BrowserAgentActionEvent.STATUS, 0, 0, BrowserAgentActionEvent.NONE,
                            verified, failed, statusText, 0, 0, BrowserAgentActionEvent.PHASE_DONE, label);
                }
            } catch (Throwable never) {
                return 0;
            }
        }

        /** 动作收尾（放在 finally 里）：发过事件却一直没有结果的，补一条「结果未报告」；没发过事件就什么都不发 */
        public void end() {
            if (hub == null) return;
            try {
                synchronized (hub.lock) {
                    if (ended) return;
                    ended = true;
                    try {
                        if (emitted && !terminal)
                            hub.fireLocked(this, BrowserAgentActionEvent.STATUS, 0, 0, BrowserAgentActionEvent.NONE,
                                    false, false, "已结束，结果未报告", 0, 0, BrowserAgentActionEvent.PHASE_DONE, label);
                    } finally {
                        if (hub.depth > 0) hub.depth--;
                    }
                }
            } catch (Throwable never) {
                /* 收尾失败不影响动作线程 */
            }
        }

        private long fire(String kind, double x, double y, String positionKind, boolean verified, boolean failed,
                          String statusText, double deltaX, double deltaY, String eventPhase, String eventLabel) {
            try {
                if (hub == null) return 0;
                synchronized (hub.lock) {
                    return hub.fireLocked(this, kind, x, y, positionKind, verified, failed, statusText,
                            deltaX, deltaY, eventPhase, eventLabel);
                }
            } catch (Throwable never) {
                return 0;
            }
        }
    }

    /** 一次订阅的有界队列 + 它自己的守护线程 */
    private final class Queue implements Subscription, Runnable {
        private final BrowserAgentActionListener listener;
        private final Object monitor = new Object();
        private final ArrayDeque<BrowserAgentActionEvent> pending = new ArrayDeque<BrowserAgentActionEvent>();
        private final String threadName;
        private volatile boolean accepting = true;
        private Thread worker;
        /** 这个订阅已经交出去的事件里最大的代次；比它旧的不再交 */
        private long maxEpoch = Long.MIN_VALUE;
        private long merged, dropped, stale, criticalDropped, errors;

        Queue(BrowserAgentActionListener listener) {
            this.listener = listener;
            this.threadName = workerPrefix + (++queueNumbers);
        }

        @Override public boolean isOpen() { return accepting; }

        /** 注销：立刻停回调，还没送的丢掉 */
        @Override public void close() {
            synchronized (monitor) {
                accepting = false;
                pending.clear();
                monitor.notifyAll();
            }
        }

        /** 不再收新事件，已经排队的照原顺序送完再收线程 */
        void finish() {
            synchronized (monitor) {
                accepting = false;
                monitor.notifyAll();
            }
        }

        @Override public long merged() { synchronized (monitor) { return merged; } }
        @Override public long dropped() { synchronized (monitor) { return dropped; } }
        @Override public long staleDropped() { synchronized (monitor) { return stale; } }
        @Override public long criticalDropped() { synchronized (monitor) { return criticalDropped; } }
        @Override public long listenerErrors() { synchronized (monitor) { return errors; } }
        @Override public int queued() { synchronized (monitor) { return pending.size(); } }

        /** 只在 hub 的锁里调：队列操作不等任何东西 */
        void offer(BrowserAgentActionEvent event) {
            synchronized (monitor) {
                if (!accepting) return;
                if (BrowserAgentActionEvent.AIM.equals(event.kind)) {
                    BrowserAgentActionEvent tail = pending.peekLast();
                    if (tail != null && BrowserAgentActionEvent.AIM.equals(tail.kind)) {
                        pending.pollLast();
                        merged++;
                        pending.addLast(event);
                        wake();
                        return;
                    }
                }
                if (pending.size() >= capacity && !evict()) {
                    if (!event.critical) {
                        dropped++;
                        return;
                    }
                    if (pending.size() >= hardCapacity) {
                        pending.pollFirst();
                        criticalDropped++;
                    }
                }
                pending.addLast(event);
                wake();
            }
        }

        /** 先丢最旧的 AIM，再丢最旧的中间状态；队列里只剩关键事件时返回 false */
        private boolean evict() {
            return evictOldest(true) || evictOldest(false);
        }

        private boolean evictOldest(boolean aimsOnly) {
            Iterator<BrowserAgentActionEvent> it = pending.iterator();
            while (it.hasNext()) {
                BrowserAgentActionEvent head = it.next();
                boolean aim = BrowserAgentActionEvent.AIM.equals(head.kind);
                if (aim || (!head.critical && !aimsOnly)) {
                    it.remove();
                    dropped++;
                    return true;
                }
            }
            return false;
        }

        private void wake() {
            if (worker != null) {
                monitor.notifyAll();
                return;
            }
            Thread thread = new Thread(this, threadName);
            thread.setDaemon(true);
            worker = thread;
            thread.start();
        }

        @Override public void run() {
            while (true) {
                BrowserAgentActionEvent event;
                synchronized (monitor) {
                    while (pending.isEmpty()) {
                        if (!accepting) return;
                        try {
                            monitor.wait(WORKER_IDLE_MS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (pending.isEmpty() && accepting) {
                            if (worker == Thread.currentThread()) worker = null;   // 空闲太久：收线程，下次有事件再起
                            return;
                        }
                    }
                    event = pending.pollFirst();
                    if (event.sessionEpoch < maxEpoch) {
                        stale++;        // 清屏 / 换页之后旧代次上迟到的事件：不交给订阅方
                        continue;
                    }
                    maxEpoch = event.sessionEpoch;
                }
                try {
                    listener.onAgentAction(event);
                } catch (Throwable listenerFault) {
                    synchronized (monitor) { errors++; }
                }
            }
        }
    }

    private final Object lock = new Object();
    private final String workerPrefix;
    private final int capacity;
    private final int hardCapacity;
    private final List<Queue> subscriptions = new ArrayList<Queue>();
    private long epoch = EPOCHS.incrementAndGet();
    private long lastSeq;
    private long lastActionId;
    private int depth;                       // 正在跑的动作层数（begin 到 end 之间）
    private int queueNumbers;
    private volatile BooleanSupplier switchSource = ALWAYS_ON;
    private volatile boolean closed;
    /** 开关关着、hub 已关闭时 subscribe 给的句柄：没打开，什么都不做 */
    private static final Subscription NOT_SUBSCRIBED = new Subscription() {
        @Override public boolean isOpen() { return false; }
        @Override public void close() { }
        @Override public long merged() { return 0; }
        @Override public long dropped() { return 0; }
        @Override public long staleDropped() { return 0; }
        @Override public long criticalDropped() { return 0; }
        @Override public long listenerErrors() { return 0; }
        @Override public int queued() { return 0; }
    };

    public BrowserAgentActionHub() {
        this(DEFAULT_CAPACITY);
    }

    /** @param capacity 每个订阅排队的条数上限（至少 8） */
    public BrowserAgentActionHub(int capacity) {
        this.capacity = Math.max(8, capacity);
        this.hardCapacity = this.capacity * HARD_CAPACITY_FACTOR;
        this.workerPrefix = "minion-browser-cursor-" + HUB_NUMBERS.incrementAndGet() + "-";
    }

    // ==================== 订阅侧（界面） ====================

    /**
     * 订阅动作事件。返回的句柄注销用（面板隐藏 / 关闭、换了会话时调 {@link Subscription#close()}）。
     * 开关关着、或 hub 已经关闭时返回一个没打开的句柄：不登记、不起线程。
     */
    public Subscription subscribe(BrowserAgentActionListener listener) {
        if (listener == null) return NOT_SUBSCRIBED;
        try {
            synchronized (lock) {
                if (closed || !enabledNow()) return NOT_SUBSCRIBED;
                pruneLocked();
                Queue queue = new Queue(listener);
                subscriptions.add(queue);
                return queue;
            }
        } catch (Throwable unavailable) {
            return NOT_SUBSCRIBED;
        }
    }

    /** 开关现在开着没有：每次都问来源，不缓存 */
    public boolean isEnabled() { return enabledNow(); }

    /**
     * 纯显示开关的来源：每次订阅、发射都现看，改了配置不用重建会话（{@code BrowserManager} 接的是 tools.json 的
     * {@code browser.agentCursorEnabled}）。来源抛异常的那一次按关掉算。null = 恒开。
     */
    public void setEnabledBy(BooleanSupplier source) {
        switchSource = source == null ? ALWAYS_ON : source;
    }

    /**
     * 把开关定成常量。关掉：先给现有订阅发一条 CLEAR，再把它们全部注销——之后发射是空操作、订阅也登记不上；
     * 重新打开后界面要重新订阅。
     */
    public void setEnabled(boolean on) {
        if (on) {
            setEnabledBy(ALWAYS_ON);
            return;
        }
        try {
            synchronized (lock) {
                switchSource = ALWAYS_OFF;
                if (closed) return;
                clearLocked(LABEL_DISABLED, "可视化光标已关闭");
                for (Queue queue : subscriptions) queue.finish();
                subscriptions.clear();
            }
        } catch (Throwable never) {
            /* 开关失败不影响动作线程 */
        }
    }

    private boolean enabledNow() {
        try {
            return switchSource.getAsBoolean();
        } catch (Throwable broken) {
            return false;   // 取不到开关的值：按关掉算，宁可少画
        }
    }

    /** 当前代次 */
    public long epoch() {
        synchronized (lock) { return epoch; }
    }

    public int depth() {
        synchronized (lock) { return depth; }
    }

    /** 还登记着的订阅数（已注销、还没清掉的会在下一次发射 / 订阅时清掉） */
    public int subscriptionCount() {
        synchronized (lock) {
            pruneLocked();
            return subscriptions.size();
        }
    }

    /**
     * 立刻清屏：发一条 CLEAR（代次换成更大的）。从这条起，代次比它旧的事件（清屏那一刻还没跑完的动作余下的 RELEASE、
     * 结果之类）投递时不再交给订阅方；订阅方手里已经投递到界面线程、还没应用的旧事件用 {@link BrowserAgentActionFilter} 丢。
     * 「停止」按钮、面板隐藏时用；人工接管走 {@link #requestTakeover}。
     *
     * @return 这条 CLEAR 的序号；没有订阅者时是 0
     */
    public long clear(String label) {
        try {
            synchronized (lock) {
                return closed ? 0 : clearLocked(label, "已停止显示");
            }
        } catch (Throwable never) {
            return 0;
        }
    }

    /**
     * 「暂停、人工接管」入口，界面按钮<b>在后台线程上</b>调（它要拿会话锁，界面上不能等一个正在跑的浏览器工具）。
     * 先发一条 CLEAR——视觉层马上清屏停画，不等正在跑的那个动作；再调 {@code BrowserSession} 现有的接管机制
     * {@link BrowserSession#pauseForUserTakeover()}：从这以后模型的动作都停在「用户正在接管」，直到用户点「继续」。
     * 正在跑 / 排着队的那个动作这里不打断（会话没有这个入口，硬加会和现有的取消、闩锁打架）：它剩下的事件带着清屏之前的代次，
     * 投递时就被丢掉，订阅方不会在清屏之后再看到它。接管没做成时异常照常抛出，清屏已经发出去了。
     *
     * @param label 清屏原因（状态条用）；空白按「用户接管」
     * @return {@code pauseForUserTakeover()} 给的闩锁状态
     */
    public static JsonObject requestTakeover(BrowserSession session, String label) throws IOException {
        if (session == null) throw new IOException("没有可以接管的浏览器会话");
        BrowserAgentActionHub hub = session.agentActions();
        try {
            hub.clear(label == null || label.trim().isEmpty() ? LABEL_TAKEOVER : label.trim());
        } catch (Throwable never) {
            /* 清屏发不出去也要照常接管 */
        }
        return session.pauseForUserTakeover();
    }

    /** 会话放弃时调：发一条 CLEAR，让订阅方把排队的事件送完再收线程 */
    @Override public void close() {
        close("会话关闭");
    }

    public void close(String label) {
        try {
            synchronized (lock) {
                if (closed) return;
                clearLocked(label, "浏览器会话已关闭");
                closed = true;
                for (Queue queue : subscriptions) queue.finish();
                subscriptions.clear();
                depth = 0;
            }
        } catch (Throwable never) {
            closed = true;
        }
    }

    // ==================== 发射侧（BrowserSession） ====================

    /**
     * 一次动作开始。必须和 {@link Action#end()} 成对（放在 finally 里）。
     * 没有订阅者、开关关着、hub 已关闭时返回空句柄：不占动作编号。
     */
    public Action begin(String label, String phase) {
        try {
            synchronized (lock) {
                if (!liveLocked()) return Action.NONE;
                pruneLocked();
                if (subscriptions.isEmpty()) return Action.NONE;
                depth++;
                return new Action(this, ++lastActionId, epoch, clean(label, 16), clean(phase, 16));
            }
        } catch (Throwable never) {
            return Action.NONE;
        }
    }

    /**
     * 会话切换、当前页签主框架导航：代次换成更大的值。没有动作在跑时顺手发一条 CLEAR（旧页面上的指针、轨迹全部作废）；
     * 有动作在跑时只换代次、不清屏——这次动作自己的结果还要照常送到，由视觉层按空闲淡出收尾，
     * 下一次动作带着新代次来时视觉层先清再画。CDP 读线程上也能调：不等任何锁。
     */
    public void advanceEpoch(String label) {
        try {
            synchronized (lock) {
                if (closed || !enabledNow()) return;
                if (depth > 0) {
                    epoch = EPOCHS.incrementAndGet();
                    return;
                }
                clearLocked(label, "页面已切换");
            }
        } catch (Throwable never) {
            /* 换代次失败不影响导航 */
        }
    }

    /**
     * 独立的非终态阶段提示（不建 Action 句柄、不增减 depth、不会触发 {@code Action.end()} 的兜底结果）。
     * 导航开始/完成等没有长动作句柄的阶段用它：{@code hasPosition=true} 时带 PLAN_POINT 坐标，订阅方把指针移到该位置并更新阶段文字，不画结果环。
     * 使用 hub 当前 {@code epoch}：页面跳转 {@link #advanceEpoch} 之后调用，发出的正是新页面代次的事件。
     */
    public long signalStatus(String label, String phase, String statusText, double cssX, double cssY, boolean hasPosition) {
        try {
            synchronized (lock) {
                if (!liveLocked()) return 0;
                pruneLocked();
                if (subscriptions.isEmpty()) return 0;
                BrowserAgentActionEvent event = new BrowserAgentActionEvent(epoch, ++lastSeq, 0, "",
                        BrowserAgentActionEvent.STATUS, hasPosition ? cssX : 0, hasPosition ? cssY : 0,
                        hasPosition ? BrowserAgentActionEvent.PLAN_POINT : BrowserAgentActionEvent.NONE,
                        phase, clean(label, 16), false, false, clean(statusText, 60), 0, 0, System.nanoTime());
                for (int i = 0; i < subscriptions.size(); i++) subscriptions.get(i).offer(event);
                return event.seq;
            }
        } catch (Throwable never) {
            return 0;
        }
    }

    // ==================== 内部 ====================

    private boolean liveLocked() {
        return enabledNow() && !closed && !subscriptions.isEmpty();
    }

    private long clearLocked(String label, String statusText) {
        epoch = EPOCHS.incrementAndGet();
        pruneLocked();
        if (subscriptions.isEmpty()) return 0;
        BrowserAgentActionEvent event = new BrowserAgentActionEvent(epoch, ++lastSeq, 0, "", BrowserAgentActionEvent.CLEAR,
                0, 0, BrowserAgentActionEvent.NONE, BrowserAgentActionEvent.PHASE_DONE, clean(label, 16),
                false, false, clean(statusText, 60), 0, 0, System.nanoTime());
        for (int i = 0; i < subscriptions.size(); i++) subscriptions.get(i).offer(event);
        return event.seq;
    }

    private void pruneLocked() {
        Iterator<Queue> it = subscriptions.iterator();
        while (it.hasNext()) if (!it.next().accepting) it.remove();
    }

    private long fireLocked(Action action, String kind, double x, double y, String positionKind, boolean verified,
                            boolean failed, String statusText, double deltaX, double deltaY, String phase, String label) {
        if (!liveLocked()) return 0;
        pruneLocked();
        if (subscriptions.isEmpty()) return 0;
        BrowserAgentActionEvent event = new BrowserAgentActionEvent(action.epoch, ++lastSeq, action.id, action.targetId, kind,
                x, y, positionKind, phase, clean(label, 16), verified, failed, clean(statusText, 80), deltaX, deltaY,
                System.nanoTime());
        action.emitted = true;
        if (event.isTerminal()) action.terminal = true;
        for (int i = 0; i < subscriptions.size(); i++) subscriptions.get(i).offer(event);
        return event.seq;
    }

    /** 只留干净短句：换行 / 制表当空格，其余控制符、格式符去掉，连续空白压成一个，首尾空白去掉，超长截断 */
    static String clean(String text, int max) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(Math.min(text.length(), max));
        boolean lastWasSpace = false;
        for (int i = 0; i < text.length() && out.length() < max; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') c = ' ';
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) continue;
            boolean space = Character.isWhitespace(c);
            if (space && (lastWasSpace || out.length() == 0)) continue;
            out.append(space ? ' ' : c);
            lastWasSpace = space;
        }
        return out.toString().trim();
    }
}
