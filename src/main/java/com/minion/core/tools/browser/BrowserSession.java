package com.minion.core.tools.browser;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub;
import com.minion.core.tools.browser.cursor.BrowserAgentActionNames;

/**
 * 浏览器会话:懒启动 Chrome、封装 CDP 命令、网络/console 事件查询。
 * 应用内单例。所有对话的浏览器工具都经 {@link #withHandle} 进来，落在各自的页签上。
 *
 * <p>连接有两种形态。「直连」连的是单个页面的调试端点，整条连接只服务一个页签（测试替身与老路径）。
 * 「扁平化附着」连浏览器级端点，一条连接上用 Target.attachToTarget(flatten=true) 挂多个页签，
 * 每个页签各有自己的会话与 AX 快照，切换页签不断线；跨进程 iframe（OOPIF）由 Target.setAutoAttach
 * 自动挂到所属页签的会话下。两条路径对外的方法完全一样。</p>
 *
 * <p>互斥（浏览器对标优化 P0-2，2026-12-25）：原来公开方法全靠会话监视器（synchronized）把所有页签串成一队。
 * 现在 tools.json 的 browser.sessionMonitorNarrowing=true 且是扁平模式时，每次调用只拿自己页签的那把锁
 * （{@link #locked}），不同页签上的调用并行，页签记在 {@link #cur()} 这条线程的调用作用域里；
 * 关着、或者直连模式，走的还是原来那一把会话监视器。方法都写成「公开的壳负责上锁 + xxxLocked 方法体」。</p>
 */
public class BrowserSession {

    /** 一次页签作用域内的调用 */
    public interface TabCall<T> { T run() throws IOException; }

    /** 一个页签（或扁平化附着后的一个 Target/Session）；直连时只有一个 targetId 为空串的页签 */
    private static final class Tab {
        final String targetId;
        String sessionId;
        /** 这个页签上的调用互斥（browser.sessionMonitorNarrowing）：锁挂在页签对象上，随页签生灭；不同页签互不相干 */
        final ReentrantLock callLock = new ReentrantLock(true);
        boolean domainsEnabled, helperInjected, autoAttached;
        /** 页签被关掉后由 CDP 事件置位（别的线程写） */
        volatile boolean detached;
        volatile boolean crashed;
        volatile long accessibilitySnapshotVersion;
        volatile AccessibilitySnapshot accessibilitySnapshot;
        /** 取完上一份 AX 快照之后页签主框架是否发生过导航（跨页后旧焦点/旧节点失效） */
        volatile boolean navigatedSinceSnapshot;
        /** 取完上一份 AX 快照之后是否做过可能移动焦点的动作（click / xy_click / type / press_key / select_option / 弹窗处理等） */
        volatile boolean focusStale;
        /** 快照生成时页面焦点是否落在快照引用之外的节点上 */
        volatile boolean focusOutside;
        BrowserVisual.Observation visualObservation;
        /** 被页面弹窗打断、还没做完的那个动作（一个页签最多记一个）；弹窗处理之后接着做 */
        Interrupted interrupted;
        /**
         * 页签主框架现在所在的地址（内网浏览器方案 BR8）：附着时从 /json 取，之后由导航事件（读线程写）、open / switchTab 更新。
         * 站点策略按它判；从来没取到过就是空串
         */
        volatile String url;
        Tab(String targetId, String sessionId, String url) { this.targetId = targetId; this.sessionId = sessionId; this.url = url == null ? "" : url; }
    }

    /**
     * 被页面弹窗打断的动作（内网浏览器方案 BR3，2026-12-15）：点击已经发到页面上了，页面停在自己弹出的 alert / confirm / prompt 上。
     * 弹窗处理完，那条被打断的命令会自己回来（{@link CdpClient#awaitInterrupted}），然后接着核对回执——不让模型当成「没点」再来一遍。
     */
    private static final class Interrupted {
        final CdpClient.DialogInterrupted command;
        /** 原动作的名字：ax_click / selector_click / … */
        final String kind;
        /** 原动作的参数 */
        final JsonObject args;
        /** 回执在哪核对：null = 这个动作没有回执要核对 */
        final String receiptSelector;
        /** selector 路径的回执到哪个 frame 里找 */
        final String frame;
        final int timeoutMs;
        /** ref 路径回执要用的几样 */
        final AccessibilitySnapshot.Ref target;
        final long snapshotVersion;
        final JsonObject beforePage;
        final String objectGroup, frameSession;
        /** 这一下走的是原生输入还是脚本 */
        String input = "js";

        Interrupted(CdpClient.DialogInterrupted command, String kind, JsonObject args, String receiptSelector, String frame, int timeoutMs,
                    AccessibilitySnapshot.Ref target, long snapshotVersion, JsonObject beforePage, String objectGroup, String frameSession) {
            this.command = command; this.kind = kind; this.args = args; this.receiptSelector = receiptSelector; this.frame = frame;
            this.timeoutMs = timeoutMs; this.target = target; this.snapshotVersion = snapshotVersion; this.beforePage = beforePage;
            this.objectGroup = objectGroup == null ? "" : objectGroup; this.frameSession = frameSession == null ? "" : frameSession;
        }
    }

    /** 页面上挂着弹窗，命令发不出去（发出去也只会等到超时）；{@link #dialog} 是弹窗信息 */
    public static final class DialogPending extends IOException {
        public final JsonObject dialog;
        DialogPending(JsonObject dialog) {
            super(new CdpClient.DialogInterrupted("", dialog, 0, "").getMessage());
            this.dialog = dialog;
        }
    }

    /** 页面弹出 alert / confirm / prompt 时的策略（tools.json 的 browser.dialogPolicy）：ask = 停下来让模型 / 用户决定；accept / dismiss = 替用户点确定 / 取消 */
    public static final String DIALOG_ASK = "ask", DIALOG_ACCEPT = "accept", DIALOG_DISMISS = "dismiss";
    private volatile String dialogPolicy = DIALOG_ASK;
    /** 这次运行里替用户处理过的弹窗（最多留 20 条，给动作结果带上） */
    private final JsonArray handledDialogs = new JsonArray();
    /** 面板实时 HUD / 指选 / 抽屉 / 回执缩略图（M4-A，2026-12-20）：core 只放纯 Java 模型，不依赖 JavaFX */
    public interface ActivityListener { void activity(BrowserActivity event); }
    private final Object activityLock = new Object();
    private final List<ActivityListener> activityListeners = new ArrayList<ActivityListener>();
    private ActivityThrottle<BrowserActivity> activityThrottle;
    private final BrowserActivityFeed activityFeed = new BrowserActivityFeed();
    private final BrowserReceiptThumbnails.Store receiptThumbnails = new BrowserReceiptThumbnails.Store();
    private final ExecutorService receiptWorker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(4), new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable, "minion-browser-receipt");
                    thread.setDaemon(true);
                    return thread;
                }
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private volatile boolean closed;
    /** 工作区可视化光标的动作事件流（2026-12-23）：真实动作链路上只发元数据，发射不抛异常、不等订阅方 */
    private final BrowserAgentActionHub agentActions = new BrowserAgentActionHub();
    /**
     * 当前这一次动作的发射句柄；没有动作时是空句柄。按线程记（浏览器对标优化 P0-2，2026-12-25）：会话监视器收窄之后
     * 不同页签上的动作在不同的线程上并行，一次动作的句柄只属于发它的那条线程；同一条线程上嵌套的动作（流程里的步骤）由 cursorBegin / cursorEnd 存取还原
     */
    private final ThreadLocal<BrowserAgentActionHub.Action> cursorAction = new ThreadLocal<BrowserAgentActionHub.Action>() {
        @Override protected BrowserAgentActionHub.Action initialValue() { return BrowserAgentActionHub.Action.none(); }
    };
    /** 最近一个已知指针 CSS 坐标（供无自身坐标的 scroll / 导航提示锚点使用，不碰 CDP） */
    private volatile boolean hasLastCursorCss;
    private volatile double lastCursorCssX, lastCursorCssY;
    /** 站点策略 / 危险动作（tools.json 的 browser.allowedOrigins / deniedOrigins / dangerousPatterns；BR8）。默认 = 没有任何限制 */
    private volatile BrowserPolicy policy = BrowserPolicy.none();
    /**
     * 这一下调用是要离开当前页面（open / back）：当前页面在策略里是什么待遇，不关这次导航的事。按线程记：它是「这一次调用」的标记，
     * 收窄之后各个页签上的调用各记各的
     */
    private final ThreadLocal<Boolean> leaving = new ThreadLocal<Boolean>();
    private boolean isLeaving() { return Boolean.TRUE.equals(leaving.get()); }
    /** 站点并发锁（内网浏览器方案 BR10）：tools.json 的 browser.siteLockTimeoutMs，<= 0 = 不加锁。默认 = 整个 JVM 共用的那一份、没开 */
    private volatile SiteLockManager siteLocks = SiteLockManager.shared();
    private volatile long siteLockTimeoutMs = 0;
    /** 站点档案（内网浏览器方案 BR15）：当前页面属于哪个站点、那个站点不要点哪些字样。null = 没有档案目录 */
    private volatile BrowserSiteStore sites;

    // ==================== 新窗口 / popup 跟踪（内网浏览器方案 BR4，2026-12-15） ====================
    /** 发现到的一个页面 target（只记 type=page）：最新的 targetInfo、第一次看到的时间、是不是已经关了 */
    private static final class SeenPage {
        final JsonObject info;
        final long born;
        /** 收到过它的 targetDestroyed。关了的还留一小会儿：刚开就自己关掉的新窗口，点击结果里也要说一声 */
        volatile boolean closed;
        SeenPage(JsonObject info, long born) { this.info = info; this.born = born; }
    }
    /** 发现到的页面 target：targetId → 记录。读线程写、别的线程读，所以用并发表 */
    private final ConcurrentMap<String, SeenPage> pages = new ConcurrentHashMap<String, SeenPage>();
    /** 页签 → 窗口（规格 35 的 A2）：只是租约之外的对照表，不代表谁能操作哪个页签 */
    private final BrowserWindowRegistry windows = new BrowserWindowRegistry();
    /** 单调递增的观察代数：快照生成、主框架导航或快照失效时递增（供闭环回执绑定回查，只读）。 */
    private final java.util.concurrent.atomic.AtomicLong observationEpoch = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean discoveryOn;
    /** 每个页签「已经报告过的新窗口」报到什么时候（born 时间），免得同一个新窗口在每次结果里都出现 */
    private final Map<String, Long> popupsReportedUpTo = new LinkedHashMap<String, Long>();
    /**
     * 点击之后最多再等这么久看有没有新页签冒出来。新页签是在点击的处理里同步开的，等回执的那几个来回早就够它报到了，
     * 这里只是兜住调度上的零头；不给长是为了不让每一次普通点击都白等。更晚才开的（定时器里的 window.open）挂到这个页签的下一次 status 上
     */
    private static final long POPUP_WAIT_MS = 80;
    /** 页面上的 window.open 观察器：幂等，不改返回值，只记「调过、开没开成」。只看得到顶层文档里的调用 */
    private static final String POPUP_OBSERVER = "(function(){try{"
            + "if(!window.__minionOpenLog){var log=[];var nativeOpen=window.open;"
            + "window.open=function(){var w;try{w=nativeOpen.apply(this,arguments);}catch(e){log.push({url:String(arguments[0]),opened:false});throw e;}"
            + "log.push({url:String(arguments[0]),opened:!!w});return w;};window.__minionOpenLog=log;}"
            + "return window.__minionOpenLog.length;}catch(e){return -1;}})()";

    /** 快照时的一个 frame：frameId 是 CDP 标识，sessionId 为 null 表示与页签同会话（进程内 iframe） */
    static final class FrameInfo {
        String frameId = "", parentId = "", url = "", sessionId;
        /** 是它所在会话的根文档（页签的主框架、跨进程 iframe 自己的根）；跨进程 iframe 里再嵌的进程内 iframe 不是 */
        boolean sessionRoot;
        int order;
    }

    /** 一次 ax_snapshot 里用到的 frame 清单（按 parentId 可以拼出父子关系） */
    private static final class FrameList {
        final Map<String, FrameInfo> byId = new LinkedHashMap<String, FrameInfo>();
        FrameInfo main;
    }

    /** 最多遍历这么多个 frame，防止广告位把快照拖垮；超出的算截断 */
    static final int MAX_FRAMES = 30;

    private final ChromeLauncher launcher;
    private final CdpClient client;
    private volatile boolean flatten;
    private volatile String currentUrl = "";
    private final Map<String, Tab> tabs = new LinkedHashMap<String, Tab>();
    /** 同一张表的并发副本：CDP 读线程（targetInfoChanged）要按 targetId 找页签，不能拿会话的锁 */
    private final ConcurrentMap<String, Tab> tabsById = new ConcurrentHashMap<String, Tab>();
    /** 会话 id → 所属页签（扁平化）：页签自己的会话和它下面跨进程 iframe 的会话都登记在这里 */
    private final ConcurrentMap<String, Tab> tabBySession = new ConcurrentHashMap<String, Tab>();
    /** 跨进程 iframe 的会话 id → frameId(即 targetId)，由 setAutoAttach 的事件维护 */
    private final ConcurrentMap<String, String> frameBySession = new ConcurrentHashMap<String, String>();
    /** 已经在它自己的会话上请求过自动挂接的跨进程 iframe：一个会话只请求一次 */
    private final java.util.Set<String> autoAttachRequested =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    /**
     * 所有对话共用的「默认页签」。带句柄的调用经 {@link #withHandle} 落在句柄自己绑的页签上，不动它；
     * 没有句柄的用法（固定会话、测试）和没开关收窄的旧路径才在它上面做。有测试用反射直接写它，字段名和类型不要改。
     */
    private volatile Tab current;

    // ==================== 调用作用域与页签级互斥（浏览器对标优化 P0-2，2026-12-25） ====================
    /**
     * 一次调用在这条线程上的上下文。{@code browser.sessionMonitorNarrowing=true} 且连的是扁平模式（一条连接上多个页签）时，
     * 每次调用只锁自己页签的那把锁、页签记在这里，不去改所有对话共用的 {@link #current}；别的对话在别的页签上的调用照常并行。
     * 收窄关着、或者直连模式：{@link #tab} 为 null，照旧走会话监视器（{@link #locked} 里就是 synchronized (this)，和外面的 synchronized (session) 是同一把锁）。
     */
    private static final class CallScope {
        /** 这次调用的页签；null = 沿用共用的 current（旧路径） */
        final Tab tab;
        /** 发起调用的句柄；没有（固定会话的用法）为 null */
        final BrowserTabHandle handle;
        /** 这次调用里「上次 open 的地址」的副本；null = 沿用共用的 currentUrl */
        String url;
        /** 中止代次的基线是按哪个页签记的（旧路径下调用进来时还不知道会落在哪个页签上，切过去之后才记） */
        volatile Tab epochTab;
        /** 那个页签在记基线时的中止代次：之后有人请求中止（运行中引导），轮询循环看到代次变了就退出 */
        volatile long abortEpoch;
        /** 被请求中止（运行中引导的软退出）：在飞的调用直接标上，轮询循环下一轮就退 */
        volatile boolean aborted;
        /** 正在等页面加载（导航之后的 waitForPage）：被中止时先停掉页面加载 */
        volatile boolean loading;
        /** 这次调用已经结束 */
        volatile boolean finished;
        CallScope(Tab tab, BrowserTabHandle handle, String url, long abortEpoch) {
            this.tab = tab; this.handle = handle; this.url = url; this.abortEpoch = abortEpoch; this.epochTab = tab;
        }
    }

    /** 这次调用现在落在 {@code tab} 上：按它记中止代次的基线（第一次、或者旧路径刚切到别的页签上） */
    private void watchAbort(CallScope scope, Tab tab) {
        if (scope == null || tab == null || tab == scope.epochTab) return;
        scope.epochTab = tab;
        scope.abortEpoch = abortEpoch(tab.targetId);
    }

    private final ThreadLocal<CallScope> callScope = new ThreadLocal<CallScope>();
    /** 这条线程上刚跑完的那一次调用 */
    private static final class LastCall {
        final Tab tab;
        /** 那个页签当时的地址；不知道是空串 */
        final String url;
        /** 这次调用没带句柄（固定会话、测试的用法）：之后的「当前页签」跟着它走 */
        final boolean ownerless;
        LastCall(Tab tab, String url, boolean ownerless) { this.tab = tab; this.url = url == null ? "" : url; this.ownerless = ownerless; }
    }

    /**
     * 这条线程上刚跑完的那次调用落在哪个页签（收窄模式下才有）。两处用它：
     * 调用之外、同一条线程上紧接着问「当前地址」的（几个工具记审计那几行）拿到的是它刚动过的页签的地址——各对话用各的页签之后，
     * 共用的默认页签多半是空白页，再按它记就记错了；不带句柄的用法（测试、固定会话）之后的调用跟着它走，
     * 和 2.4.40 在同一条线程上的表现一样，但不动共用的默认页签
     */
    private final ThreadLocal<LastCall> lastCall = new ThreadLocal<LastCall>();

    /**
     * 这条线程「此刻在哪个页签上」。在调用里面是这次调用自己的页签；不在调用里、这条线程上一次的调用没带句柄的，是那个页签；
     * 其余是共用的默认页签。带句柄的调用不走这里（它落在句柄绑的页签上）
     */
    private Tab threadTab() {
        if (callScope.get() != null) return cur();
        Tab followed = followedTab();
        return followed != null ? followed : current;
    }

    /** 这条线程上一次不带句柄的调用落在哪个页签；没有、带的是句柄、或者那个页签已经没了，是 null */
    private Tab followedTab() {
        LastCall last = lastCall.get();
        if (last == null || !last.ownerless || last.tab == null) return null;
        // 从在用的页签表里找，不认手里那个旧对象：页签刚被关掉时 Chrome 的分离事件还没到，旧对象上还没有标记
        Tab live = tabsById.get(last.tab.targetId);
        return live == null || live.detached ? null : live;
    }

    /**
     * 这条线程上、最外面那次调用里用不带句柄的 switchTab 切过去的页签（点击带 follow=true 就是这一种：切页签发生在点击那次调用的里面）。
     * 调用收尾时「这条线程的当前页签」按它算，不然会被外层那个页签盖回去（2.4.40 是直接改共用的当前页签，所以留得住）
     */
    private final ThreadLocal<Tab> switchedWithoutHandle = new ThreadLocal<Tab>();

    /**
     * 不带句柄的一次 switchTab 切到了这个页签上：切页签自己就是最外面那次调用（switch_tab、new_tab switch=true）的直接记下；
     * 嵌在别的调用里面的（点击带 follow=true），等最外面那次收尾时再算——在那之前出去，外层那个页签还在用
     */
    private void rememberSwitch(Tab tab) {
        if (callHandle() != null || tab == null) return;
        if (callScope.get() == null) lastCall.set(new LastCall(tab, tab.url, true));
        else switchedWithoutHandle.set(tab);
    }

    /** 所有对话共用的那个默认页签（诊断 / 测试看「有没有被谁改走」用）；没有是空串 */
    String sharedDefaultTabId() { return current == null ? "" : current.targetId; }

    /** 还没结束的调用（按对象认）：协作中止从这里找在飞的浏览器调用 */
    private final ConcurrentMap<CallScope, Boolean> activeScopes = new ConcurrentHashMap<CallScope, Boolean>();
    /** 会话结构（建连接、附着页签、页签表增删、选默认页签）的锁：都是短临界区，拿着它的时候不等任何页签的锁 */
    private final Object structureLock = new Object();

    /** 这次调用所在的页签：收窄时是调用自己的页签，否则是共用的 current（没连上、没有页签时为 null） */
    private Tab cur() { CallScope c = callScope.get(); return c != null && c.tab != null ? c.tab : current; }
    private String curUrl() { CallScope c = callScope.get(); return c != null && c.url != null ? c.url : currentUrl; }
    private void setCurUrl(String url) {
        CallScope c = callScope.get();
        if (c != null && c.url != null) c.url = url; else currentUrl = url;
    }
    /** 发起这次调用的句柄（调用之外为 null） */
    private BrowserTabHandle callHandle() { CallScope c = callScope.get(); return c == null ? null : c.handle; }
    /** 工具入口显式带进来的所属对话（如 new_tab / switch_tab 等不经过 withHandle 的页签管理动作）；没设 = null */
    private final ThreadLocal<String> toolOwnerScope = new ThreadLocal<String>();

    /** 发起这次调用的对话（优先工具入口显式给的归属，其次 CallScope 句柄登记的会话号）；没有为 空串 */
    private String callOwner() {
        String scoped = toolOwnerScope.get();
        if (scoped != null) return scoped;
        BrowserTabHandle h = callHandle();
        return h == null ? "" : h.ownerKey();
    }

    /** P1-1：页签归属审计用的当前调用方会话键（无归属为空串）。 */
    public String auditCallOwner() { return callOwner(); }

    private void auditTab(String eventType, String owner, String targetId, String action, String releaseReason, String detail) {
        if (!cfg().tabAuditEnabled) return;
        try {
            String o = owner != null && !owner.isEmpty() ? owner : callOwner();
            TabAuditJournal.shared().record(eventType, o, o, targetId == null ? "" : targetId,
                    action == null ? "" : action, releaseReason == null ? "" : releaseReason, detail, null);
        } catch (RuntimeException ignored) { /* 审计绝不阻断真实操作 */ }
    }

    private void auditLeaseBind(String owner, String targetId) {
        if (owner != null && !owner.isEmpty() && owner.equals(leases.ownerOf(targetId)))
            auditTab("bind", owner, targetId, "bind_lease", "", "租约绑定到会话");
    }

    private boolean releaseTargetAudited(String targetId, String reason) {
        String owner = leases.ownerOf(targetId);
        boolean done = leases.releaseTarget(targetId);
        if (done) auditTab("release", owner, targetId, "lease_release", reason, "释放页签租约");
        return done;
    }

    private boolean releaseOwnerAudited(String ownerKey, String reason) {
        String target = leases.targetOf(ownerKey);
        boolean done = leases.release(ownerKey);
        if (done) auditTab("release", ownerKey, target, "lease_release", reason, "释放会话租约");
        return done;
    }

    /** 带释放原因释放某会话持有的页签租约（测试与后续超时/steer 释放调用方共用入口）；无租约时不写 release 事件。 */
    public boolean releaseOwnedLease(String ownerKey, String releaseReason) {
        String reason = releaseReason == null || releaseReason.trim().isEmpty() ? "manual" : releaseReason.trim();
        return releaseOwnerAudited(ownerKey, reason);
    }

    /** 只读：某个会话 ownerKey 当前持有的页签租约 targetId（无锁读 ConcurrentMap，不拿会话锁、不连 Chrome、不启动 Chrome）。供右侧工作区「看哪一页」使用，不改任何租约。 */
    public String leasedTargetForOwner(String ownerKey) {
        if (ownerKey == null || ownerKey.trim().isEmpty()) return null;
        String t = leases.targetOf(ownerKey.trim());
        return t == null || t.trim().isEmpty() ? null : t.trim();
    }

    /** 只读：当前页签租约快照副本（不拿会话锁、不改租约）。 */
    public java.util.List<TabLeaseRegistry.Lease> browserLeaseSnapshot() {
        return leases.snapshot();
    }

    /** 只读：某个页签当前租约持有者 ownerKey（没有租约为 null）。 */
    public String leaseOwnerOfTarget(String targetId) {
        if (targetId == null || targetId.trim().isEmpty()) return null;
        return leases.ownerOf(targetId.trim());
    }

    /** 在这一个工具调用里把所属对话号固定为 {@code ownerKey}（会话页签管理动作不经过 withHandle 时也能拿到本对话 owner） */
    public <T> T asToolOwner(String ownerKey, java.util.concurrent.Callable<T> call) throws IOException {
        String previous = toolOwnerScope.get();
        toolOwnerScope.set(ownerKey == null ? "" : ownerKey);
        try { return call.call(); }
        catch (IOException io) { throw io; }
        catch (RuntimeException runtime) { throw runtime; }
        catch (Exception other) { throw new IOException(other.getMessage() == null ? other.toString() : other.getMessage(), other); }
        finally { if (previous != null) toolOwnerScope.set(previous); else toolOwnerScope.remove(); }
    }

    /** 这份会话的开关来源：BrowserManager 取会话时接上 tools.json 的那一份（同一个对象，改了立刻生效）；没接过按出厂值 */
    private volatile BrowserConfig options = new BrowserConfig();
    /** 接上开关来源（null = 恢复出厂值） */
    public void adoptConfig(BrowserConfig config) { options = config == null ? new BrowserConfig() : config; }
    BrowserConfig cfg() { BrowserConfig c = options; return c == null ? new BrowserConfig() : c; }
    /**
     * 这次要不要按页签并行：开关开着，并且连的是浏览器级端点（扁平模式）。直连模式切页签要断开重连，
     * 绝不能并发，一律串行
     */
    private boolean narrowed() { return flatten && cfg().sessionMonitorNarrowing; }

    /** 还没有页签时（没连上）用的那一把：不代表任何页签 */
    private final ReentrantLock noTabLock = new ReentrantLock(true);
    /** 拿页签锁最多等多久：和执行守卫里原来那把全局锁一样是有界等待，等不到回 TAB_BUSY，不无限排队 */
    static final long TAB_LOCK_WAIT_MS = 2000;
    static final String TAB_BUSY_CODE = "TAB_BUSY";
    /** 页签级互斥：锁挂在页签对象上（随页签生灭，不是一张只增不减的锁表），不同页签互不相干，不会因为哈希撞车互相等 */
    private ReentrantLock tabCallLock(Tab tab) { return tab == null ? noTabLock : tab.callLock; }
    /** 页签正忙时给模型的结构化结果（没有执行、没有副作用；不说「去停掉别的对话」） */
    static String tabBusyMessage(String targetId) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false); out.addProperty("code", TAB_BUSY_CODE);
        out.addProperty("message", "该标签页正忙（同一个页签上的另一个动作还没做完），本次未执行；稍后重试");
        out.addProperty("targetId", targetId == null ? "" : targetId);
        out.addProperty("elapsedMs", TAB_LOCK_WAIT_MS); out.addProperty("retryAfterMs", 800);
        out.addProperty("noSideEffect", true);
        return out.toString();
    }
    @FunctionalInterface
    private interface Body<T, E extends Throwable> { T call() throws E; }
    /**
     * 一次页签级临界区（原来靠方法上的 synchronized）。收窄时拿本线程所在页签的锁锁（有界等待；同一条线程重入直接过），
     * 旧路径就是会话监视器——和 BrowserActionTool 外面那个 synchronized (session) 仍是同一把锁。
     * 方法体抛什么受检异常，这里就原样抛什么（E 按方法体推出来），不用每个壳方法都写 throws IOException。
     * 锁的顺序永远是 会话监视器 → 页签锁 → 结构锁（拿着结构锁的时候不等页签锁），不会反过来
     */
    private <T, E extends Throwable> T locked(Body<T, E> body) throws E {
        // 没经过调用入口、直接调进来的（固定会话的用法、测试）：探针脚本同样按会话的配置决定版本串带不带目标指纹
        boolean versionScope = callScope.get() == null;
        if (versionScope) BrowserReliability.scopedPageVersion(cfg().scopedPageVersion);
        try {
            if (!narrowed()) { synchronized (this) { return body.call(); } }
            ReentrantLock lock = tabCallLock(cur());
            if (!acquireTabLock(lock, TAB_LOCK_WAIT_MS)) return busy(cur() == null ? "" : cur().targetId);
            try { return body.call(); } finally { lock.unlock(); }
        } finally { if (versionScope) BrowserReliability.scopedPageVersion(false); }
    }
    /** 页签正忙：从 throws E 的方法里把「没执行」抛出去（E 是按调用方推出来的类型变量，这里按它的上界转一次） */
    private static <T, E extends Throwable> T busy(String targetId) throws E {
        throw (E) new NotDispatched(tabBusyMessage(targetId));
    }
    /** 同 {@link #locked}，给方法体声明了别的受检异常（throws Exception）的方法用 */
    private <T> T lockedCall(java.util.concurrent.Callable<T> body) throws Exception { return locked(body::call); }
    private boolean acquireTabLock(ReentrantLock lock) { return acquireTabLock(lock, TAB_LOCK_WAIT_MS); }
    /** 拿页签锁，最多等 waitMs；被中断按没拿到 */
    private boolean acquireTabLock(ReentrantLock lock, long waitMs) {
        if (lock.tryLock()) return true;
        try { return lock.tryLock(waitMs, TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
    }

    /** 附着模式下 minion 自己开的页签：不动用户手工打开的页签 */
    private volatile String ownedTargetId = "";
    /**
     * 暂停 / 不确定这些状态按页签记（2026-12-09 审计 P1 #23）：一个页签里等登录，不该把别的页签、别的会话一起锁住。
     * 键是页签的 targetId；页签关了再开、断线后重新附着，状态还在。空闲（没暂停、没不确定）的条目在页签关掉时删掉。
     */
    private final ConcurrentMap<String, BrowserReliability> reliabilityByTab = new ConcurrentHashMap<String, BrowserReliability>();
    /** 还没连上浏览器（没有当前页签）时用的那一个：不代表任何页签 */
    private final BrowserReliability noTab = new BrowserReliability(this);
    private Path downloadDirectory;
    private long downloadCursor;
    private final java.util.Map<Path,String> existingDownloads = new java.util.HashMap<Path,String>();
    private volatile DownloadAction lastDownloadAction;
    private final ConcurrentMap<String, JsonObject> downloadAssociations = new ConcurrentHashMap<String, JsonObject>();
    private final ConcurrentMap<String, String> dangerousDownloads = new ConcurrentHashMap<String, String>();
    private final ConcurrentMap<String, Long> dangerousDownloadTimes = new ConcurrentHashMap<String, Long>();
    private static final class DownloadAction {
        final String id, kind, targetId, origin;
        final long at;
        DownloadAction(String id, String kind, String targetId, String origin, long at) {
            this.id = id; this.kind = kind; this.targetId = targetId; this.origin = origin; this.at = at;
        }
    }
    private static final String SET_VALUE_HELPER = "window.__minion_set_value=function(el,v){var d=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el),'value');if(d&&d.set){d.set.call(el,v);}else{el.value=v;}el.dispatchEvent(new el.ownerDocument.defaultView.Event('input',{bubbles:true}));el.dispatchEvent(new el.ownerDocument.defaultView.Event('change',{bubbles:true}));};";

    /** 当前页签的状态；还没连上浏览器（没有当前页签）时是那一个不代表任何页签的 */
    BrowserReliability reliability() { return cur() == null ? noTab : reliabilityFor(cur().targetId); }

    /**
     * 用户在右侧面板上点了「接管」（内网浏览器方案 BR13）：暂停 / 不确定是按页签记的，用户接管记在会话这一层。
     * 用户在动手期间，被接管的那个对话（browser.userTakeoverScope=browser 时是所有对话）的模型动作落到哪个页签上都停
     * （{@link #assertAutomaticAllowed}、{@link #checkLatch}、{@link #assertAutomaticAllowedOn} 三个闸口都查它），
     * 直到用户点「继续」。不落盘：minion 重启之后就没有了。字段名和类型不要改：BrowserNeedsYouTest 用反射直接写它。
     */
    private volatile boolean userTakeover;
    private volatile long userTakeoverExpiresAt;
    static final long USER_TAKEOVER_TTL_MS = 15 * 60 * 1000L;
    static boolean takeoverExpired(long expiresAt, long now) { return expiresAt > 0 && expiresAt < now; }
    /** 亲手在面板上点的按钮（{@link #asUser}）在这条线程上：用户正在接管时照做——接管拦的是模型的自动动作，不拦用户自己 */
    private final ThreadLocal<Boolean> userDriving = new ThreadLocal<Boolean>();
    /** 这次接管停哪些对话（browser.userTakeoverScope=sessionTabs）：被接管对话的会话号；takeoverScopeAll 时是整个浏览器都停，这张表不用 */
    private final java.util.Set<String> takeoverOwners = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private volatile boolean takeoverScopeAll = true;
    /** 这次接管的范围是没带会话号的那一路（光标桥）按「最近一次调用是谁」猜的：紧接着带会话号的精确那一路来了，就按它重算 */
    private volatile boolean takeoverGuessed;
    /** 只保护「置位 + 作用域 + 过期时间」这一小段：不拿会话监视器、不在这里面发 CDP，点「接管」不用等正在跑的长动作 */
    private final Object takeoverLock = new Object();
    /** 最近一次带句柄的调用是哪个对话、落在哪个页签：没带会话号的「接管」按它算范围；面板不带页签问状态时也看它 */
    private volatile String lastCallOwner = "";
    private volatile Tab lastCallTab;

    /** 这次调用是不是被「用户接管」停住（模型那条 resume 也看它）。没有会话号的调用按整个浏览器算，和 2.4.40 一样 */
    boolean userTakeover() { return takeoverAppliesTo(callOwner()); }

    /** 这次接管停不停这个对话的调用 */
    private boolean takeoverAppliesTo(String owner) {
        if (!userTakeover) return false;
        if (takeoverScopeAll) return true;
        if (owner == null || owner.isEmpty()) return false;   // sessionTabs 下不知道归属的调用不默认算全被拦，按页签租约归属另判
        return takeoverOwners.contains(owner);
    }

    /** 这个页签是不是被接管的对话正在用的（登记了租约的按租约算；整个浏览器都停、或者范围是直接写标记弄出来的，都算） */
    private boolean takeoverCoversTab(String targetId) {
        if (!userTakeover) return false;
        if (takeoverScopeAll || takeoverOwners.isEmpty()) return true;
        String holder = leases.ownerOf(targetId);
        return holder != null && takeoverOwners.contains(holder);
    }

    /** 闸口：用户正在接管就拒绝模型的动作（面板上用户亲手点的除外） */
    private void refuseDuringUserTakeover() throws IOException { refuseDuringUserTakeover(callOwner()); }
    private void refuseDuringUserTakeover(String owner) throws IOException {
        if (!takeoverAppliesTo(owner) || userDriving.get() != null) return;
        throw new NotDispatched("waiting_user: " + BrowserReliability.TAKEOVER_REASON
                + "；只能由用户在右侧面板上点「继续」解除，不要用 resume、也不要换到别的页签操作");
    }

    /**
     * 用户亲手在面板上点的按钮（打开 / 后退 / 前进 / 刷新 / 截图）在这一个里面调：用户正在接管时照做。
     * 站点策略和这个页签原来的暂停 / 不确定闩锁照旧把关（面板不替用户绕过那些）。
     */
    public <T> T asUser(java.util.concurrent.Callable<T> action) throws IOException {
        userDriving.set(Boolean.TRUE);
        try { return action.call(); }
        catch (IOException | RuntimeException problem) { throw problem; }
        catch (Exception problem) { throw new IOException(problem.getMessage(), problem); }
        finally { userDriving.remove(); }
    }

    /**
     * 用户在右侧面板上点了「接管」（内网浏览器方案 BR13）：之后模型的下一个动作会停下并看到原因是「用户正在接管」。
     * 还没连上浏览器（一次都没打开过页面）时报错说明——不会因为点了面板上的按钮就去连接 / 启动 Chrome。
     * 不拿会话锁（浏览器对标优化 P0-6，2026-12-25）：模型正在跑长动作时也立刻置位，正在等的那几个循环看到就退。
     * 作用域按 browser.userTakeoverScope：sessionTabs 只停发起调用的那个对话（在调用之外调，按最近一次调用是谁），browser 停整个浏览器。
     */
    public JsonObject pauseForUserTakeover() throws IOException { return pauseForUserTakeover(null, "", false); }

    /** 同上，面板带着会话号的那一路：{@code ownerKey} 是被接管那个对话的会话号（范围按它算，不猜） */
    public JsonObject pauseForUserTakeover(String ownerKey) throws IOException { return pauseForUserTakeover(ownerKey, "", true); }

    /** 同上；{@code targetId} 是那个对话绑的页签——返回的状态按这个页签自己的暂停 / 不确定算（不知道它的页签就按最近的调用算） */
    public JsonObject pauseForUserTakeover(String ownerKey, String targetId) throws IOException { return pauseForUserTakeover(ownerKey, targetId, true); }

    private JsonObject pauseForUserTakeover(String ownerKey, String targetId, boolean precise) throws IOException {
        if (current == null) throw new IOException("还没有打开任何页面，没有可以接管的浏览器会话");
        String owner = precise ? ownerKey == null ? "" : ownerKey.trim() : callOwner().isEmpty() ? lastCallOwner : callOwner();
        String tab = targetId != null && !targetId.isEmpty() ? targetId
                : owner.length() > 0 && owner.equals(lastCallOwner) && lastCallTab != null ? lastCallTab.targetId : "";
        synchronized (takeoverLock) {
            boolean wasActive = userTakeover;
            userTakeover = true;
            userTakeoverExpiresAt = System.currentTimeMillis() + USER_TAKEOVER_TTL_MS;
            if (cfg().takeoverStopsWholeBrowser() || owner.isEmpty()) {
                takeoverScopeAll = true; takeoverOwners.clear(); takeoverGuessed = false;
            } else if (!wasActive) {
                takeoverScopeAll = false; takeoverOwners.clear(); takeoverOwners.add(owner); takeoverGuessed = !precise;
            } else if (takeoverScopeAll) {
                takeoverGuessed = false;   // 已经是整个浏览器都停：保持
            } else if (precise) {
                if (takeoverGuessed) takeoverOwners.clear();
                takeoverOwners.add(owner); takeoverGuessed = false;
            }
            // 没带会话号的那一路撞上已经在进行的接管：不扩大范围
        }
        auditTab("takeover_pause", owner, tab, "pause_for_user_takeover", "manual", "人工接管暂停自动操作");
        return takeoverBrief(tab);
    }

    /** 只读内存的闩锁摘要（不带回执清单、不探页面、不拿会话锁）：置位和面板状态行都用它。给了页签按那个页签的暂停 / 不确定算 */
    private JsonObject takeoverBrief(String targetId) {
        BrowserReliability own;
        if (targetId != null && !targetId.isEmpty()) own = reliabilityByTab.getOrDefault(targetId, noTab);
        else { Tab tab = cur(); own = tab == null ? noTab : reliabilityFor(tab.targetId); }
        JsonObject out = own.briefState();
        String briefOwner = callOwner();
        String briefTarget = targetId != null && !targetId.isEmpty() ? targetId : (cur() == null ? "" : cur().targetId);
        if (userTakeover && (briefOwner.isEmpty() ? takeoverCoversTab(briefTarget) : takeoverAppliesTo(briefOwner))) {
            out.addProperty("status", "waiting_user");
            if (text(out, "reason").isEmpty()) out.addProperty("reason", BrowserReliability.TAKEOVER_REASON);
            out.addProperty("userTakeover", true);
            out.addProperty("takeoverExpiresAt", userTakeoverExpiresAt);
            out.addProperty("takeoverExpired", takeoverExpired(userTakeoverExpiresAt, System.currentTimeMillis()));
        }
        return out;
    }

    private void clearTakeover() {
        boolean was;
        synchronized (takeoverLock) {
            was = userTakeover || !takeoverOwners.isEmpty();
            userTakeover = false; userTakeoverExpiresAt = 0;
            takeoverScopeAll = true; takeoverOwners.clear(); takeoverGuessed = false;
        }
        if (was) auditTab("takeover_resume", callOwner(), cur() == null ? "" : cur().targetId, "resume_takeover", "completed", "人工接管结束恢复");
    }

    /** 这个页签所属对话的接管结束；被接管的对话都没有了，整件接管结束 */
    private void releaseTakeoverForTab(String targetId, String ownerKey) {
        synchronized (takeoverLock) {
            if (!userTakeover) return;
            String owner = ownerKey != null && !ownerKey.isEmpty() ? ownerKey : leases.ownerOf(targetId);
            if (takeoverScopeAll || owner == null || owner.isEmpty()) { takeoverScopeAll = true; takeoverOwners.clear(); }
            else takeoverOwners.remove(owner);
            takeoverGuessed = false;
            if (takeoverOwners.isEmpty()) { userTakeover = false; userTakeoverExpiresAt = 0; takeoverScopeAll = true; }
        }
    }

    /**
     * 用户在面板上点了「继续」：核对当前页稳不稳（还在跳转 / 停在登录页 / 还有登录验证码控件就拒绝并说清原因），稳就记一条回执、
     * 清掉「用户接管」。这个页签原来的登录暂停照旧留着，要模型按规矩 resume。同样只能在后台线程上调。
     * browser.takeoverTtlEnforced=true 才按 15 分钟过期拒绝（2.4.40 的限制）；默认只标过期不拦。
     */
    public JsonObject resumeFromUserTakeover() throws IOException { return locked(() -> resumeFromUserTakeoverLocked()); }
    private JsonObject resumeFromUserTakeoverLocked() throws IOException {
        if (!userTakeover) throw new IOException("当前没有「用户接管」，不能从面板上继续");
        if (cur() == null) throw new IOException("还没有打开任何页面，没有可以继续的浏览器会话");
        if (cfg().takeoverTtlEnforced && takeoverExpired(userTakeoverExpiresAt, System.currentTimeMillis()))
            throw new IOException("这次接管已超过 15 分钟，旧恢复授权已过期；请重新点「接管」核对当前页面，再点「继续」");
        JsonObject scene = reliability().userTakeoverFinished();
        clearTakeover();
        JsonObject out = latchState(); out.addProperty("userTakeoverDone", true); out.add("page", scene); return out;
    }

    // ==================== 面板「接管 / 继续」的统一状态与恢复（浏览器对标优化 P0-6，2026-12-25） ====================

    public static final String STATE_IDLE = "IDLE", STATE_USER_TAKEOVER = "USER_TAKEOVER", STATE_PAUSED_LOGIN = "PAUSED_LOGIN",
            STATE_UNCERTAIN_WRITE = "UNCERTAIN_WRITE", STATE_PAUSED_OTHER = "PAUSED_OTHER";
    /** 面板「继续」最多等这个页签上正在跑的动作多久 */
    static final long PANEL_RESUME_WAIT_MS = 3000;

    private String panelStateOf(BrowserReliability r, boolean underTakeover) {
        if (underTakeover) return STATE_USER_TAKEOVER;
        if (r == null) return STATE_IDLE;
        if (!r.uncertainAction().isEmpty()) return STATE_UNCERTAIN_WRITE;
        if (!r.pauseReasonText().isEmpty()) return r.loginPause() ? STATE_PAUSED_LOGIN : STATE_PAUSED_OTHER;
        return STATE_IDLE;
    }

    /**
     * 面板不带页签问：最近一次调用所在的页签（只有一个对话在用浏览器时就是面板正显示的那个）。
     * 多个对话并行、面板要看的那一个不一定最近用过时，用 {@link #panelTakeoverStatus(String, String)}。
     */
    public JsonObject panelTakeoverStatus() { return panelTakeoverStatus(lastCallTab == null ? "" : lastCallTab.targetId, ""); }

    /** 同上，按页签问 */
    public JsonObject panelTakeoverStatus(String targetId) { return panelTakeoverStatus(targetId, ""); }

    /**
     * 面板的状态：不拿会话大锁、不探页面，只读内存。
     * {@code state}：IDLE / USER_TAKEOVER / PAUSED_LOGIN（登录 / 验证码暂停）/ UNCERTAIN_WRITE（有发出去但没核对的写动作）/ PAUSED_OTHER（别的人工暂停）。
     * {@code ownerKey} 是面板那个对话的会话号：没登记租约的页签按它判断在不在接管范围里。
     */
    public JsonObject panelTakeoverStatus(String targetId, String ownerKey) {
        String id = targetId == null ? "" : targetId, owner = safe(ownerKey);
        BrowserReliability r = id.isEmpty() || current == null ? (current == null ? noTab : reliabilityFor(current.targetId))
                : reliabilityByTab.getOrDefault(id, noTab);
        boolean under = takeoverCovers(id, owner);
        String state = panelStateOf(r, under);
        JsonObject out = new JsonObject();
        out.addProperty("state", state);
        out.addProperty("latchState", latchDescription(state));
        out.addProperty("userTakeover", under);
        out.addProperty("paused", !r.pauseReasonText().isEmpty());
        out.addProperty("uncertain", !r.uncertainAction().isEmpty());
        out.addProperty("targetId", id);
        if (under) {
            out.addProperty("takeoverExpiresAt", userTakeoverExpiresAt);
            out.addProperty("takeoverExpired", takeoverExpired(userTakeoverExpiresAt, System.currentTimeMillis()));
        }
        return out;
    }

    /** 这个页签在不在接管范围里：给了会话号按对话算（那个对话的调用在哪个页签上都停），没给按页签算 */
    private boolean takeoverCovers(String targetId, String owner) {
        return owner.isEmpty() ? takeoverCoversTab(targetId) : takeoverAppliesTo(owner);
    }

    private static String latchDescription(String state) {
        if (STATE_USER_TAKEOVER.equals(state)) return "你正在接管：这个页签上模型的操作已停，等你点「继续」";
        if (STATE_UNCERTAIN_WRITE.equals(state)) return "有一个动作已经发出、结果没有核对：请在面板上选「已生效」或「未生效」";
        if (STATE_PAUSED_LOGIN.equals(state)) return "停在登录 / 验证码这一步，等你处理完点「继续」";
        if (STATE_PAUSED_OTHER.equals(state)) return "模型停下来等人工处理，处理完点「继续」";
        return "没有接管，也没有暂停";
    }

    /** 面板不带页签：最近一次调用所在的页签 */
    public JsonObject resumeFromPanel(String resolution) throws IOException {
        return resumeFromPanel(lastCallTab == null ? "" : lastCallTab.targetId, "", resolution);
    }

    /** 同上，按页签 */
    public JsonObject resumeFromPanel(String targetId, String resolution) throws IOException {
        return resumeFromPanel(targetId, "", resolution);
    }

    /**
     * 面板「继续」的统一恢复，只给面板在用户亲手点按钮之后调（Java 代码里调，不是工具入口；模型那边要解开暂停仍然只能走
     * BrowserReliability.resume：userConfirmed + resumeToken）。返回 {ok, message, state}：
     * <ul>
     * <li>IDLE：不报错，告诉你本来就没事。</li>
     * <li>USER_TAKEOVER：核对当前页（稳定、不在登录页、没有可见的登录 / 验证码控件）通过才结束接管；同一页签上残留的登录暂停核对通过了一并解开。</li>
     * <li>PAUSED_LOGIN / PAUSED_OTHER：resolution 是 "" 或 confirm_login 时按人工确认核对（登记过锚点要锚点可见），通过就解开，写一条人工回执。</li>
     * <li>UNCERTAIN_WRITE：不给 resolution 保持不动；applied / not_applied 记下人工核对结果再解开。</li>
     * </ul>
     * browser.takeoverUnifiedResume=false：退回旧严格逻辑（没接管就报「当前没有用户接管」）。
     */
    public JsonObject resumeFromPanel(String targetId, String ownerKey, String resolution) throws IOException {
        final String choice = resolution == null ? "" : resolution.trim();
        final String id = targetId == null ? "" : targetId, owner = safe(ownerKey);
        final JsonObject out = new JsonObject();
        out.addProperty("targetId", id);
        if (!cfg().takeoverUnifiedResume) return resumeFromPanelLegacy(out);
        if (current == null && !client.isConnected()) {
            out.addProperty("ok", false); out.addProperty("state", STATE_IDLE);
            out.addProperty("message", "还没有打开任何页面，没有可以继续的浏览器会话");
            return out;
        }
        final Tab tab = panelTab(id);
        if (tab == null) {
            String gone = id.isEmpty() ? STATE_IDLE : panelStateOf(reliabilityByTab.getOrDefault(id, noTab), takeoverCovers(id, owner));
            out.addProperty("ok", STATE_IDLE.equals(gone)); out.addProperty("state", gone);
            out.addProperty("message", STATE_IDLE.equals(gone) ? "当前没有接管或暂停，模型可以直接操作"
                    : "这个页签已经不在了（关掉了，或者浏览器重连过）；它上面还挂着暂停，但没处核对页面");
            return out;
        }
        final BrowserReliability r = reliabilityFor(tab.targetId);
        String state = panelStateOf(r, takeoverCovers(tab.targetId, owner));
        if (STATE_IDLE.equals(state)) {
            out.addProperty("ok", true); out.addProperty("state", STATE_IDLE);
            out.addProperty("message", "当前没有接管或暂停，模型可以直接操作");
            return out;
        }
        if (!choice.isEmpty() && !"confirm_login".equals(choice) && !"applied".equals(choice) && !"not_applied".equals(choice)) {
            out.addProperty("ok", false); out.addProperty("state", state);
            out.addProperty("message", "不认识的 resolution「" + cut(choice, 40) + "」：可以不填（继续）、confirm_login（登录已完成）、applied / not_applied（上一次动作已生效 / 未生效）");
            return out;
        }
        try {
            return asUser(() -> runOnTab(tab, null, PANEL_RESUME_WAIT_MS, () -> resumeFromPanelOn(tab, r, owner, choice, out)));
        } catch (IOException | RuntimeException problem) {
            String state2 = panelStateOf(reliabilityFor(tab.targetId), takeoverCovers(tab.targetId, owner));
            out.addProperty("ok", false); out.addProperty("state", state2);
            out.addProperty("message", problem.getMessage() == null ? problem.toString() : problem.getMessage());
            return out;
        }
    }

    private JsonObject resumeFromPanelLegacy(JsonObject out) {
        try {
            JsonObject resumed = resumeFromUserTakeover();
            out.addProperty("ok", true); out.addProperty("state", STATE_IDLE);
            out.addProperty("message", "已继续：模型可以接着操作浏览器");
            out.add("detail", resumed);
        } catch (IOException | RuntimeException problem) {
            out.addProperty("ok", false);
            out.addProperty("state", userTakeover ? STATE_USER_TAKEOVER : STATE_IDLE);
            out.addProperty("message", problem.getMessage() == null ? problem.toString() : problem.getMessage());
        }
        return out;
    }

    /** 统一恢复的主体：已经在这个页签的临界区里（模型的动作进不来） */
    private JsonObject resumeFromPanelOn(Tab tab, BrowserReliability r, String owner, String choice, JsonObject out) throws IOException {
        boolean under = takeoverCovers(tab.targetId, owner);
        boolean answered = "applied".equals(choice) || "not_applied".equals(choice);
        String needChoice = "这个页签有一个动作已经发出、结果没有核对：请在面板上选「已生效」或「未生效」；模型不会自己重放";
        // ① 结束接管：先核对当前页（稳定、不在登录页、没有可见的登录 / 验证码控件），没过就保持接管、说清原因
        if (under) {
            // browser.takeoverTtlEnforced=true 才保留 2.4.40 的限制（接管超过 15 分钟要重新点「接管」）；默认只标过期不拦
            if (cfg().takeoverTtlEnforced && takeoverExpired(userTakeoverExpiresAt, System.currentTimeMillis()))
                throw new IOException("这次接管已超过 15 分钟，旧恢复授权已过期；请重新点「接管」核对当前页面，再点「继续」");
            r.userTakeoverFinished();
            releaseTakeoverForTab(tab.targetId, owner);
            under = takeoverCovers(tab.targetId, owner);
            needChoice = "接管已结束；" + needChoice;
        }
        // ② 不确定动作：不替用户猜，applied / not_applied 是用户亲手选的才解开
        if (!r.uncertainAction().isEmpty() && !answered) {
            out.addProperty("ok", false); out.addProperty("state", STATE_UNCERTAIN_WRITE);
            out.addProperty("message", needChoice);
            return out;
        }
        if (!r.uncertainAction().isEmpty())
            r.clearAfterHuman("用户在面板上核对了上一次动作的结果", r.quietScene(), choice);
        // ③ 残留的人工暂停（登录 / 验证码 / 模型请人做的事）：用户点「继续」就是人工确认，核对通过才解开
        if (!r.pauseReasonText().isEmpty()) {
            if (answered) {
                out.addProperty("ok", false); out.addProperty("state", panelStateOf(r, under));
                out.addProperty("message", "核对结果已记下；这个页签还在等人工处理（登录 / 验证码 / 模型请你做的事），处理完点「继续」");
                return out;
            }
            r.clearAfterHuman(r.loginPause() ? "用户在面板上确认登录 / 验证码已处理完" : "用户在面板上确认人工处理已完成",
                    r.panelVerified(), "");
        }
        String state = panelStateOf(r, under);
        out.addProperty("ok", true); out.addProperty("state", state);
        if (STATE_USER_TAKEOVER.equals(state)) out.addProperty("message", "核对结果已记下；你还在接管中，点「继续」结束接管");
        else out.addProperty("message", "已继续：模型可以接着操作浏览器");
        return out;
    }

    /**
     * 面板要问的那个页签：指定了按 targetId 找（没附着过、已经关了为 null）；没指定用最近一次调用的，再没有用共用默认页签。
     * 指定的页签不在了、它上面却还挂着暂停：那个暂停只认得出状态，没处核对页面
     */
    private Tab panelTab(String targetId) {
        if (targetId.isEmpty()) {
            if (lastCallTab != null && !lastCallTab.detached && tabsById.containsKey(lastCallTab.targetId)) return lastCallTab;
            return cur();
        }
        Tab tab = cur() != null && targetId.equals(cur().targetId) ? cur() : tabsById.get(targetId);
        return tab == null || tab.detached ? null : tab;
    }

    private static String safe(String s) { return s == null ? "" : s.trim(); }
    private static String cut(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    /** 给模型和面板看的闩锁状态：当前页签自己的暂停 / 不确定，加上「用户接管」（只读内存，不探页面）。接管按作用域算：别的对话被接管，这里不带 */
    public JsonObject latchState() { return locked(() -> latchStateLocked()); }
    private JsonObject latchStateLocked() {
        JsonObject out = reliability().state();
        String latchOwner = callOwner();
        if (latchOwner.isEmpty() ? takeoverCoversTab(cur() == null ? "" : cur().targetId) : takeoverAppliesTo(latchOwner)) {
            out.addProperty("status", "waiting_user");
            if (text(out, "reason").isEmpty()) out.addProperty("reason", BrowserReliability.TAKEOVER_REASON);
            out.addProperty("userTakeover", true);
            out.addProperty("takeoverExpiresAt", userTakeoverExpiresAt);
            out.addProperty("takeoverExpired", takeoverExpired(userTakeoverExpiresAt, System.currentTimeMillis()));
        }
        return out;
    }

    /**
     * Needs You 聚合用的无锁只读快照（不探页面、不拿会话锁、不读原因正文）：null = 这个会话不需要人工；
     * 否则返回不含敏感内容的一类标签。targetId 优先取会话绑定的页签，没有绑定就看当前页签。
     */
    public String needsYouLabel(String targetId) {
        BrowserReliability r;
        if (targetId != null && !targetId.isEmpty()) {
            Tab tab = cur();
            if (userTakeover && takeoverCoversTab(targetId) && (reliabilityByTab.containsKey(targetId)
                    || tab != null && targetId.equals(tab.targetId))) return "浏览器由你接管中";
            r = reliabilityByTab.get(targetId);
        } else {
            Tab tab = cur();
            if (userTakeover && takeoverCoversTab(tab == null ? "" : tab.targetId)) return "浏览器由你接管中";
            r = tab == null ? noTab : reliabilityByTab.get(tab.targetId);
        }
        if (r != null && r.waitingForUser()) return r.blockCode.isEmpty() ? "浏览器等待人工处理" : "浏览器等待人工处理（" + r.blockCode + "）";
        return null;
    }
    private BrowserReliability reliabilityFor(String targetId) {
        return reliabilityByTab.computeIfAbsent(targetId, id -> new BrowserReliability(this));
    }
    /**
     * 自动动作的闸口：暂停 / 不确定闩锁，加上站点策略（内网浏览器方案 BR8）——当前页签在策略拒绝的站点上，什么页面动作都不做。
     * 只读的 status / pageInfo、页签管理（tabs / open / switch_tab）和处理弹窗不走这里，否则被拒之后连「怎么知道怎么回事」「怎么离开」都没了。
     * 当前页签在登录页上（按地址认，内网浏览器方案 BR9）也在这里停下来：暂停会话、带回 resumeToken，等用户手工登录之后 resume。
     * 已经暂停 / 不确定的先按原来的话说，不再压一条新的暂停原因。用户正在面板上接管时也在这里停下（按整个浏览器记）。
     */
    public void assertAutomaticAllowed() throws IOException { locked(() -> { assertAutomaticAllowedLocked(); return null; }); }
    private void assertAutomaticAllowedLocked() throws IOException {
        forgetSettledInterrupted();
        refuseDuringUserTakeover();
        String where = tabUrl(cur());
        // 不知道页签在哪个地址上（只有直连、而且连 /json 都取不到才会这样）：不因为「不知道」拒绝。知道的一律按策略判。
        // 闸口的三处拒绝都是写前预检（动作还没发出去），一律带 NotDispatched：工具层据此回 noSideEffect，不看报错文字
        try {
            if (!where.isEmpty()) checkSitePolicy(where);
            reliability().assertAutomaticAllowed();
            if (!where.isEmpty()) checkLoginPage(where);
        } catch (NotDispatched alreadyTyped) { throw alreadyTyped; }
        catch (IOException refused) { throw new NotDispatched(refused.getMessage()); }
    }

    /** 只查暂停 / 不确定闩锁（要看别的地址、或者本来就不碰页面的动作用）；用户正在接管时同样停下 */
    private void checkLatch() throws IOException { forgetSettledInterrupted(); refuseDuringUserTakeover(); reliability().assertAutomaticAllowed(); }

    // ==================== 登录态（内网浏览器方案 BR9，2026-12-15） ====================

    /** 需要登录时写在暂停原因后面的那一句：由人登录，模型只负责在登录之后 resume */
    static final String LOGIN_HINT = "请用户在这个 Chrome 里手工登录（账号、UKey、验证码都由人来），登录完成后用 resume"
            + "（userConfirmed=true + resumeToken + 登录成功后才有的可见锚点 selector）继续；不要替用户填账号密码、不要处理验证码";

    /** 当前页签在登录页上（只看跟着导航事件记下来的地址，不再问浏览器）：暂停会话，带回状态（含 resumeToken） */
    private void checkLoginPage(String where) throws IOException {
        String reason = BrowserLogin.loginPageReason(where);
        if (reason == null) return;
        reliability().pause("需要登录：当前在登录页（" + reason + "）：" + where + "。" + LOGIN_HINT, null, BrowserReliability.PAUSE_LOGIN);
        throw new IOException(reliability().state().toString());
    }

    /**
     * 登录态检查（{@code ensure_login}）。带了锚点（登录成功后才有的唯一可见元素）就按锚点算：可见 = 已登录；没带按通用规则
     * （{@link BrowserLogin}：地址像登录页，或者页面有可见的登录 / 验证码控件）。看着是登录了返回 {@code loggedIn=true}；
     * 否则暂停会话（记下锚点，resume 不带 selector 就用它）并返回 {@code loggedIn=false} + 原因 + resumeToken。不看暂停状态——暂停了正是要用它。
     * 还没打开任何页面时不暂停，只报「先 open」。
     */
    public JsonObject ensureLogin(String anchor, String frame) throws IOException { return locked(() -> ensureLoginLocked(anchor, frame)); }
    private JsonObject ensureLoginLocked(String anchor, String frame) throws IOException {
        forgetSettledInterrupted();
        JsonObject out = new JsonObject();
        if (!client.isConnected() || cur() == null) {
            out.addProperty("loggedIn", false);
            out.addProperty("loginProblem", "还没有打开任何页面；先 Browser open，再 ensure_login");
            return out;
        }
        String url = currentPageUrl(), live = "";
        JsonObject page = null;
        try {
            // 页面停在弹窗上时不探（探测本身会被弹窗挡住，内网浏览器方案 BR3）：只按地址判
            if (client.rawPendingDialog(cur().sessionId) == null) {
                page = reliability().probe("", "", false);
                live = text(page, "url");
            }
        } catch (IOException | RuntimeException probing) { page = null; live = ""; }   // 探不出来（导航途中之类）：只按记下的地址判，不因为探不出来就说没登录
        if (!live.isEmpty()) url = live;
        out.addProperty("url", url);
        String problem;
        if (anchor != null && !anchor.trim().isEmpty()) {
            JsonObject scene = reliability().probe(anchor, frame, false);
            if (BrowserReliability.bool(scene, "visible")) {
                // 锚点可见：人还停在登录页上的话不算登录完成（有的登录页上也有同名的元素）
                String onLoginPage = BrowserLogin.loginPageReason(text(scene, "url").isEmpty() ? url : text(scene, "url"));
                problem = onLoginPage == null ? null : "锚点可见，但当前仍在登录页（" + onLoginPage + "）";
            } else {
                String generic = BrowserLogin.problem(url, page);
                problem = "登录成功后才有的锚点「" + anchor.trim() + "」不可见" + (generic == null ? "" : "；" + generic);
            }
        } else problem = BrowserLogin.problem(url, page);
        if (problem == null) {
            out.addProperty("loggedIn", true);
            out.addProperty("basis", anchor != null && !anchor.trim().isEmpty() ? "登录锚点可见"
                    : "不在登录页、没有可见的登录 / 验证码控件（通用规则，不证明业务上一定已登录；要确定就带 selector 给一个登录成功后才有的锚点）");
            return out;
        }
        JsonObject paused = reliability().pause("需要登录：" + problem + "。" + LOGIN_HINT, anchor, BrowserReliability.PAUSE_LOGIN);
        paused.addProperty("loggedIn", false);
        paused.addProperty("loginProblem", problem);
        paused.addProperty("url", url);
        paused.addProperty("manualTakeover", "告诉用户需要登录；用户在这个 Chrome 里手工登录之后，带 userConfirmed=true、resumeToken"
                + (anchor != null && !anchor.trim().isEmpty() ? "（selector 可以不带，用 ensure_login 给过的锚点）" : " 和登录成功后才有的可见锚点 selector") + " 调 resume");
        return paused;
    }

    // ==================== 站点策略（内网浏览器方案 BR8，2026-12-15） ====================

    /** 站点策略（BrowserManager 建会话时按 tools.json 设） */
    public void setPolicy(BrowserPolicy policy) { this.policy = policy == null ? BrowserPolicy.none() : policy; }

    /** 现在生效的站点策略 */
    public BrowserPolicy policy() { return policy; }

    // ==================== 站点档案（内网浏览器方案 BR15，2026-12-16） ====================

    /** 站点档案（BrowserManager 建会话时挂上）：null = 没有档案目录，当作没有档案 */
    public void setSites(BrowserSiteStore sites) { this.sites = sites; }

    public BrowserSiteStore sites() { return sites; }

    /** 当前页面属于哪个站点（按当前页面的源比档案里的源）；没打开页面、不属于任何站点、没有档案目录 = null */
    public BrowserSite currentSite() { return locked(() -> currentSiteLocked()); }
    private BrowserSite currentSiteLocked() {
        BrowserSiteStore store = sites;
        return store == null ? null : store.match(currentPageUrl());
    }

    /** 给模型 / 面板的站点摘要：{id, name, notes（截到 600 字）, denyClickText}；当前页面不属于任何站点 = null */
    public JsonObject siteSummary() { return locked(() -> siteSummaryLocked()); }
    private JsonObject siteSummaryLocked() {
        BrowserSite site = currentSite();
        if (site == null) return null;
        JsonObject out = new JsonObject();
        out.addProperty("id", site.id);
        out.addProperty("name", site.name);
        out.addProperty("notes", site.briefNotes(600));
        JsonArray deny = new JsonArray();
        for (String word : site.denyClickText) deny.add(new JsonPrimitive(word));
        out.add("denyClickText", deny);
        return out;
    }

    /**
     * 无锁按给定地址算危险动作清单：tools.json 的 browser.dangerousPatterns 加上该地址所属站点的 denyClickText（内网浏览器方案 BR15）。
     * 不加 BrowserSession 监视器（isHighRisk 等元信息路径在界面 / 权限线程上调用时不能被浏览器执行锁卡住）；
     * policy / sites 都是 volatile，多页签时按目标页签的 URL 取对应站点，不读全局 current。
     */
    public BrowserPolicy dangerPolicyForUrl(String url) {
        BrowserSiteStore store = sites;
        BrowserPolicy base = policy;
        BrowserSite site = store == null ? null : store.match(url == null ? "" : url);
        return site == null ? base : base.plusDangerTexts(site.denyClickText);
    }

    /**
     * 点击之前用的那份危险动作清单：tools.json 的 browser.dangerousPatterns 加上当前页面所属站点的 denyClickText（内网浏览器方案 BR15）。
     * 站点清单（允许 / 拒绝）不受影响。每次现算：换了页面就换
     */
    public BrowserPolicy dangerPolicy() { return locked(() -> dangerPolicyLocked()); }
    private BrowserPolicy dangerPolicyLocked() {
        return dangerPolicyForUrl(currentPageUrl());
    }

    // ==================== 站点并发锁（内网浏览器方案 BR10，2026-12-15） ====================

    /** 站点并发锁（BrowserManager 建会话时按 tools.json 设）：{@code timeoutMs} <= 0 = 不加锁；{@code locks} 为 null 用共用的那一份 */
    public void setSiteLock(SiteLockManager locks, long timeoutMs) {
        this.siteLocks = locks == null ? SiteLockManager.shared() : locks;
        this.siteLockTimeoutMs = Math.max(0L, timeoutMs);
    }

    /** 写动作在同一个站点的锁上最多等多久（毫秒）；0 = 没开站点锁 */
    public long siteLockTimeoutMs() { return siteLockTimeoutMs; }

    /** 这个会话用的站点锁（诊断 / 测试用；改配置请走 {@link #setSiteLock}） */
    public SiteLockManager siteLocks() { return siteLocks; }

    /**
     * 在当前页签所在站点的锁里跑一段写动作（{@link SiteLockManager}）：没开、或者不知道在哪个站点上（空白页、file:）就直接跑；
     * 别的会话正拿着这个站点的锁就排队，等到上限还没轮到抛 IOException（说清哪个站点、等了多久、没有执行）。
     * 调用方已经过了暂停 / 策略那一关；这里只管「同一个站点不并着写」
     */
    public <T> T onSiteLock(final TabCall<T> call) throws IOException {
        return siteLocks.run(SiteLockManager.site(tabUrl(cur())), siteLockTimeoutMs, call::run);
    }

    /** 给 status 看的：开没开、等多久、当前页签在哪个站点、那个站点现在有没有人拿着 / 几个在排队 */
    JsonObject siteLockStatus() throws IOException {
        JsonObject out = new JsonObject();
        out.addProperty("timeoutMs", siteLockTimeoutMs);
        if (siteLockTimeoutMs <= 0) return out;
        String site = SiteLockManager.site(tabUrl(cur()));
        out.addProperty("site", site);
        out.addProperty("heldByAnother", !site.isEmpty() && siteLocks.held(site));
        out.addProperty("queued", siteLocks.queued(site));
        return out;
    }

    /** 下载动作不带 path 时用的目录（tools.json 的 browser.downloadDir；内网浏览器方案 BR11）：相对工作区；空 = browser-downloads */
    private volatile String defaultDownloadDir = DEFAULT_DOWNLOAD_DIR;
    /** 不配下载目录时的默认值：工作区下的 browser-downloads */
    public static final String DEFAULT_DOWNLOAD_DIR = "browser-downloads";

    /** 下载动作不带 path 时用的目录（BrowserManager 建会话时按 tools.json 设）；空白 = 默认值。只能在工作区内，用的时候才判 */
    public void setDefaultDownloadDir(String dir) {
        defaultDownloadDir = dir == null || dir.trim().isEmpty() ? DEFAULT_DOWNLOAD_DIR : dir.trim();
    }

    /** 现在生效的默认下载目录（相对工作区；没有配就是 browser-downloads） */
    public String defaultDownloadDir() { return defaultDownloadDir; }

    /** 可能触发下载的动作票据；后续只读状态查询不会覆盖它。 */
    public void noteDownloadAction(String kind, String targetId) { locked(() -> { noteDownloadActionLocked(kind, targetId); return null; }); }
    private void noteDownloadActionLocked(String kind, String targetId) {
        String target = targetId == null || targetId.trim().isEmpty() ? cur() == null ? "" : cur().targetId : targetId.trim();
        lastDownloadAction = new DownloadAction(UUID.randomUUID().toString(), kind, target, currentOrigin(), System.currentTimeMillis());
    }

    /** CDP 读线程：只做并发登记和非阻塞取消，不拿会话锁、不等命令结果。 */
    void downloadEvent(String method, JsonObject params) {
        if (params == null) return;
        String guid = value(params, "guid");
        if (guid.isEmpty()) return;
        if (method.endsWith("downloadWillBegin")) {
            String suggested = value(params, "suggestedFilename");
            activityFeed.recordDownload(guid, value(params, "url"), suggested, "inProgress", "");
            if (BrowserDownloadGuard.dangerous(suggested) && dangerousDownloads.putIfAbsent(guid, suggested) == null) {
                dangerousDownloadTimes.put(guid, System.currentTimeMillis());
                JsonObject cancel = new JsonObject(); cancel.addProperty("guid", guid);
                client.notify(CdpClient.BROWSER, "Browser.cancelDownload", cancel);
            }
            DownloadAction action = lastDownloadAction;
            long now = System.currentTimeMillis();
            String frame = value(params, "frameId");
            if (action != null && BrowserDownloadGuard.associable(action.at, now)
                    && (frame.isEmpty() || action.targetId.isEmpty() || action.targetId.equals(frame))) {
                JsonObject association = new JsonObject();
                association.addProperty("actionId", action.id); association.addProperty("action", action.kind);
                association.addProperty("targetId", action.targetId); association.addProperty("origin", action.origin);
                association.addProperty("actionAt", action.at); association.addProperty("downloadAt", now);
                downloadAssociations.put(guid, association);
            }
        } else if (method.endsWith("downloadProgress")) {
            activityFeed.recordDownload(guid, "", "", value(params, "state"), value(params, "filePath"));
        }
        pruneDownloadAssociations();
    }

    private void pruneDownloadAssociations() {
        long cutoff = System.currentTimeMillis() - BrowserDownloadGuard.ASSOCIATION_TTL_MS;
        for (java.util.Map.Entry<String, JsonObject> entry : downloadAssociations.entrySet())
            if (entry.getValue().has("downloadAt") && entry.getValue().get("downloadAt").getAsLong() < cutoff)
                downloadAssociations.remove(entry.getKey(), entry.getValue());
        for (java.util.Map.Entry<String, Long> entry : dangerousDownloadTimes.entrySet())
            if (entry.getValue() < cutoff) {
                dangerousDownloadTimes.remove(entry.getKey(), entry.getValue()); dangerousDownloads.remove(entry.getKey());
            }
    }

    JsonObject downloadAssociation(String guid) {
        JsonObject out = downloadAssociations.get(guid);
        return out == null ? null : out.deepCopy();
    }

    /** 宿主直接读取的事实，不经过子 Agent 摘要；不连接、不启动浏览器。 */
    public JsonObject hostFacts() { return locked(() -> hostFactsLocked()); }
    private JsonObject hostFactsLocked() {
        JsonObject out = automationState();
        out.addProperty("url", currentPageUrl()); out.addProperty("origin", currentOrigin());
        pruneDownloadAssociations();
        JsonArray downloads = downloadRows();
        out.add("downloads", downloads);
        return out;
    }

    /** 已登记的下载逐条现状（在 downloadLock 里读会话级的那几张表） */
    private JsonArray downloadRows() {
        synchronized (downloadLock) {
        JsonArray downloads = new JsonArray();
        java.util.Set<String> ids = new java.util.HashSet<String>();
        ids.addAll(downloadAssociations.keySet()); ids.addAll(trackedDownloads.keySet()); ids.addAll(dangerousDownloads.keySet());
        for (String guid : ids) {
            JsonObject association = downloadAssociations.get(guid);
            JsonObject row = association == null ? new JsonObject() : association.deepCopy();
            row.addProperty("guid", guid);
            TrackedDownload tracked = trackedDownloads.get(guid);
            if (tracked != null) { row.addProperty("browserState", tracked.state); row.addProperty("settled", tracked.done); }
            if (dangerousDownloads.containsKey(guid)) row.addProperty("blocked", true);
            downloads.add(row);
        }
        return downloads;
        }
    }

    /** 这个地址按策略放不放行；不放行就抛，说明是哪个站点、撞了哪个清单、怎么办 */
    void checkSitePolicy(String url) throws IOException {
        BrowserPolicy.Decision decision = policy.check(url);
        if (decision.allowed) return;
        String how = decision.origin.isEmpty() ? "在 tools.json 的 browser.allowedOrigins / deniedOrigins 里改清单"
                : "把 " + decision.origin + " 加进 browser.allowedOrigins（或从 deniedOrigins 里去掉）";
        throw new IOException(decision.reason + "；未执行。要继续：" + how + "，或用 Browser open 打开允许的站点");
    }

    /**
     * 一个页签主框架所在的地址：导航事件记下的 → open / 切页签记下的 → 向浏览器问一次（浏览器级命令，不碰页面，不会被弹窗挡住）。
     * 直连没有页签 id，问不了：回空串 = 不知道
     */
    private String tabUrl(Tab tab) throws IOException {
        if (tab == null) return "";
        if (!tab.url.isEmpty()) return tab.url;
        if (tab == cur() && !curUrl().isEmpty()) return curUrl();
        if (!flatten || tab.targetId.isEmpty() || !client.isConnected()) return "";
        for (JsonObject t : pageTargets())
            if (tab.targetId.equals(value(t, "targetId")) && "page".equals(value(t, "type"))) { tab.url = value(t, "url"); break; }
        return tab.url;
    }

    /** 当前页签所在的源（给审计记站点用）；不知道是空串 */
    public String currentOrigin() { return locked(() -> currentOriginLocked()); }
    private String currentOriginLocked() {
        String where;
        try { where = tabUrl(cur()); } catch (IOException | RuntimeException unknown) { where = ""; }
        return policy.origin(where);
    }

    /**
     * 导航事件（读线程调，不能拿会话的锁）：记下页签主框架到了哪个地址。扁平化下跨进程 iframe 的会话也登记在 tabBySession 里，
     * 只认页签自己的会话；子框架的导航 CdpClient 已经不报了。
     */
    public long observationEpoch() { return observationEpoch.get(); }

    private void noteNavigation(String sessionId, String url) {
        observationEpoch.incrementAndGet();
        if (!flatten) {
            if (cur() != null) {
                cur().url = url;
                cur().navigatedSinceSnapshot = true;
                cur().focusStale = true;
            }
            agentActions.advanceEpoch("页面跳转");   // 可视化光标：旧页面上的指针、轨迹作废
            return;
        }
        Tab tab = tabBySession.get(sessionId);
        if (tab != null && sessionId != null && sessionId.equals(tab.sessionId)) {
            tab.url = url;
            tab.navigatedSinceSnapshot = true;
            tab.focusStale = true;
            if (tab == cur()) agentActions.advanceEpoch("页面跳转");
        }
    }

    /** 页面 target 的信息变了（地址、标题）：是已经附着的页签就跟着记地址；地址变了按导航失效处理 */
    private void noteTabUrl(String targetId, String url) {
        Tab tab = tabsById.get(targetId);
        if (tab != null && !url.isEmpty()) {
            if (!url.equals(tab.url)) {
                observationEpoch.incrementAndGet();
                tab.navigatedSinceSnapshot = true;
                tab.focusStale = true;
            }
            tab.url = url;
        }
    }

    /**
     * 当前页签真正所在的地址（重定向之后落在哪）：页面停在弹窗上就不问（问也只会等到超时），回已知的那个。
     * 只在配了站点策略时才用——没配的话多这一趟往返没有意义
     */
    private String landedUrl() {
        Tab tab = cur();
        if (tab == null) return curUrl();
        if (client.rawPendingDialog(tab.sessionId) != null) return curUrl();
        return pageInfoUrl();
    }

    /** 导航完成之后按落地地址过一遍策略：重定向到清单之外的，页面是打开了，但从这一句起这个页面上的动作都不执行 */
    private void checkLanded() throws IOException {
        if (!policy.restricted()) return;
        String landed = landedUrl();
        setCurUrl(landed);
        if (cur() != null) cur().url = landed;
        checkSitePolicy(landed);
    }

    /** 当前页签按站点策略不放行的原因；放行、没配策略、不知道在哪个地址 = null */
    public String policyRefusal() { return locked(() -> policyRefusalLocked()); }
    private String policyRefusalLocked() {
        if (!policy.restricted()) return null;
        try {
            String where = tabUrl(cur());
            if (where.isEmpty()) return null;
            BrowserPolicy.Decision decision = policy.check(where);
            return decision.allowed ? null : decision.reason;
        } catch (IOException | RuntimeException unknown) { return null; }
    }

    /**
     * 当前上下文页签的地址（与 {@link #threadTab()} / {@link #currentTabId()} 同一页签口径：调用里是当前调用页，调用外是这条线程跟随的页或共用当前页）；
     * 不知道是空串。只读已记下的，不问浏览器、不拿页签的锁，也不看任何审计开关——审计记动作页地址的在调用内当场捕获。
     */
    public String currentPageUrl() {
        Tab tab = threadTab();
        return tab != null && !tab.url.isEmpty() ? tab.url : curUrl();
    }
    /** 当前页签的暂停 / 不确定状态（带页签 id），加上整个浏览器的「用户接管」（内网浏览器方案 BR13） */
    public JsonObject automationState() { return locked(() -> automationStateLocked()); }
    private JsonObject automationStateLocked() {
        JsonObject state = latchState();
        state.addProperty("tab", cur() == null ? "" : cur().targetId);
        return state;
    }

    /** 是否连在浏览器级端点上（一条连接多个页签） */
    public boolean isFlatten() { return flatten; }

    /**
     * 放弃这条会话（配置变更/退出）：只断开自己的调试连接，不关用户自己启动的 Chrome；清掉 HUD 监听与回执线程。
     * 旧路径下拿着会话监视器做（和还在跑的调用互斥）；页签表这些结构在结构锁里清
     */
    public void close() {
        closed = true;
        try { agentActions.close("会话关闭"); } catch (RuntimeException ignored) { /* 可视化收尾失败不影响断开 */ }
        synchronized (activityLock) {
            activityListeners.clear();
            if (activityThrottle != null) { activityThrottle.close(); activityThrottle = null; }
        }
        receiptWorker.shutdownNow();
        synchronized (this) { synchronized (structureLock) {
            client.disconnect();
            current = null; currentUrl = ""; clearTakeover(); lastCallOwner = ""; lastCallTab = null; activeScopes.clear(); lastDownloadAction = null;
            tabAbortEpoch.clear();
            for (TabLeaseRegistry.Lease lease : leases.snapshot()) auditTab("release", lease.ownerKey, lease.targetId, "lease_release", "completed", "会话清理释放租约");
            leases.clear();
            downloadAssociations.clear(); dangerousDownloads.clear(); dangerousDownloadTimes.clear();
            tabs.clear(); tabsById.clear(); tabBySession.clear(); frameBySession.clear(); autoAttachRequested.clear();
            reliabilityByTab.clear(); forgetPages();
        } }
    }

    /** 面板 / 运行页 / 回执卡读取的弹窗与文件抽屉（内存、有界、已脱敏） */
    public BrowserActivityFeed activityFeed() { return activityFeed; }

    /** 写动作后的局部回执缩略图（内存、有界） */
    public BrowserReceiptThumbnails.Store receiptThumbnails() { return receiptThumbnails; }

    /** 工作区可视化光标的动作事件 hub（界面订阅 / 人工接管入口都在它上面；纯内存，不连浏览器） */
    public BrowserAgentActionHub agentActions() { return agentActions; }

    /**
     * 工作区可视化指针的开关来源（{@code BrowserManager} 接 tools.json 的 {@code browser.agentCursorEnabled}）：
     * hub 每次订阅 / 发射都现看，改了配置不用重建会话。
     */
    public void setAgentCursorEnabledBy(java.util.function.BooleanSupplier live) {
        agentActions.setEnabledBy(live);
    }

    // ==================== 工作区可视化光标（2026-12-23）：真实动作链路上的发射点 ====================
    // 这些方法全都不抛异常、不等订阅方；没有订阅者时是空操作。结果状态只跟着现有口径走：
    // 已验证 = 现有代码把 status=passed 的回执记进账本；未执行 = 现有的明确未执行证据（NotDispatched / FormFailure）；其余一律「已发出但没有验证」。

    static final String CURSOR_VERIFIED = "已验证";
    static final String CURSOR_UNVERIFIED = "已发出，未核对业务结果";
    static final String CURSOR_UNCERTAIN = "可能已执行：结果不确定，待人工核对";
    static final String CURSOR_DIALOG = "已发出，等弹窗处理后核对";
    static final String CURSOR_BLOCKED_BY_DIALOG = "页面弹窗挡住了";

    /** 一次动作开始：拿发射句柄（没有订阅者时是空句柄）。返回上一层的那一个，收尾时 {@link #cursorEnd} 还回去 */
    BrowserAgentActionHub.Action cursorBegin(String action) {
        BrowserAgentActionHub.Action previous = cursorAction.get();
        Tab tab = cur();
        cursorAction.set(agentActions.begin(BrowserAgentActionNames.label(action), BrowserAgentActionNames.phase(action))
                .on(tab == null ? "" : tab.targetId));
        return previous;
    }

    void cursorEnd(BrowserAgentActionHub.Action previous) {
        cursorAction.get().end();
        cursorAction.set(previous);
    }

    /** 当前这一次动作的发射句柄（选择器路径的 BrowserReliability 用；没有动作时是空句柄） */
    BrowserAgentActionHub.Action cursor() { return cursorAction.get(); }

    void noteCursorCss(double x, double y) {
        if (!Double.isNaN(x) && !Double.isInfinite(x) && !Double.isNaN(y) && !Double.isInfinite(y)) {
            lastCursorCssX = x; lastCursorCssY = y; hasLastCursorCss = true;
        }
    }

    private boolean cursorEmittingNow() { return agentActions.isEnabled() && agentActions.subscriptionCount() > 0; }

    /** 光标锚点 CSS 坐标：优先最近指针位置，否则取主视口中心（仅在已有光标订阅者时读布局视口；取不到退回 800x600 的中心） */
    double[] cursorAnchorCss() {
        if (hasLastCursorCss) return new double[]{lastCursorCssX, lastCursorCssY};
        Tab tab = cur();
        if (tab == null) return new double[]{400.0, 300.0};
        try {
            JsonObject metrics = cmd(tab, "Page.getLayoutMetrics", new JsonObject());
            JsonObject viewport = metrics.has("cssLayoutViewport") && metrics.get("cssLayoutViewport").isJsonObject()
                    ? metrics.getAsJsonObject("cssLayoutViewport")
                    : metrics.has("layoutViewport") && metrics.get("layoutViewport").isJsonObject()
                    ? metrics.getAsJsonObject("layoutViewport") : null;
            if (viewport != null) {
                int w = integer(viewport, "clientWidth", 0), h = integer(viewport, "clientHeight", 0);
                if (w > 0 && h > 0) return new double[]{w / 2.0, h / 2.0};
            }
        } catch (Exception unavailable) { }
        return new double[]{400.0, 300.0};
    }

    /** 导航类动作开始：带 CSS 锚点位置的 loading 阶段提示（非终态，不占动作深度） */
    void cursorNavStart(String label) {
        if (!cursorEmittingNow()) return;
        double[] p = cursorAnchorCss();
        noteCursorCss(p[0], p[1]);
        agentActions.signalStatus(label, BrowserAgentActionEvent.PHASE_LOADING, label, p[0], p[1], true);
    }

    /** 导航类动作完成：调用方确保 advanceEpoch 之后发，带当前 hub 新代次与 CSS 锚点位置，桥清旧画面后在新页面重新画出指针 */
    void cursorNavDone(String label) {
        if (!cursorEmittingNow()) return;
        double[] p = cursorAnchorCss();
        noteCursorCss(p[0], p[1]);
        agentActions.signalStatus(label, BrowserAgentActionEvent.PHASE_BROWSING, label, p[0], p[1], true);
    }

    /** 目标框中心的估算点：没有真实计划点的动作用（脚本点击、输入、选择、上传）；没有框就不带坐标 */
    private void cursorAimAtRect(Plan plan) {
        if (plan != null && plan.hasRect) {
            noteCursorCss(plan.rectX + plan.rectW / 2.0, plan.rectY + plan.rectH / 2.0);
            cursorAction.get().aim(plan.rectX + plan.rectW / 2.0, plan.rectY + plan.rectH / 2.0,
                    BrowserAgentActionEvent.RECT_CENTER_ESTIMATE);
        }
    }

    /** 明确未执行：detail 只放 minion 自己写的拒绝原因（不放假动作从页面读回来的文字） */
    private void cursorFail(String detail) {
        String reason = detail == null ? "" : detail.trim();
        if (reason.startsWith("AX 动作明确未执行: ")) reason = reason.substring("AX 动作明确未执行: ".length());   // NotExecuted 自己带的前缀
        cursorAction.get().result(false, true, reason.isEmpty() ? "未执行" : "未执行：" + reason);
    }

    private void cursorPending(String statusText) {
        cursorAction.get().result(false, false, statusText);
    }

    /** 面板可见时挂活动监听（HUD 用）；不可见 / 关闭时摘掉，不能泄漏监听或线程 */
    public void addActivityListener(ActivityListener listener) {
        if (listener == null) return;
        synchronized (activityLock) {
            if (closed || activityListeners.contains(listener)) return;
            activityListeners.add(listener);
            if (activityThrottle == null) {
                activityThrottle = new ActivityThrottle<BrowserActivity>(new ActivityThrottle.Sink<BrowserActivity>() {
                    @Override public void accept(BrowserActivity event) { dispatchActivity(event); }
                });
            }
        }
    }

    public void removeActivityListener(ActivityListener listener) {
        if (listener == null) return;
        synchronized (activityLock) {
            activityListeners.remove(listener);
            if (activityListeners.isEmpty() && activityThrottle != null) {
                activityThrottle.close();
                activityThrottle = null;
            }
        }
    }

    int activityListenerCount() {
        synchronized (activityLock) { return activityListeners.size(); }
    }

    /**
     * 广播一条浏览器活动（HUD 实时层）：事件过 66ms 节流的 {@link ActivityThrottle}，调用线程只入有界队列、
     * 绝不等待；没有监听者时直接返回。写动作且带目标框时顺带在后台线程裁一张局部回执缩略图（只有挂了活动监听、
     * 会话已连上时才拍，避免无界面时多打截图命令 / 干扰测试替身）。
     */
    public void broadcastActivity(BrowserActivity activity) {
        if (activity == null || closed) return;
        ActivityThrottle<BrowserActivity> throttle;
        synchronized (activityLock) {
            if (activityListeners.isEmpty() || activityThrottle == null) return;
            throttle = activityThrottle;
        }
        if (throttle.offer(activity)) throttle.start();
        if (writeAction(activity.action) && activity.hasRect()) scheduleReceipt(activity);
    }

    private static boolean writeAction(String action) {
        return "click".equals(action) || "type".equals(action) || "select".equals(action)
                || "select_option".equals(action) || "check".equals(action) || "uncheck".equals(action)
                || "clear".equals(action) || "press_key".equals(action) || "upload".equals(action);
    }

    private void dispatchActivity(BrowserActivity event) {
        List<ActivityListener> snapshot;
        synchronized (activityLock) {
            if (activityListeners.isEmpty()) return;
            snapshot = new ArrayList<ActivityListener>(activityListeners);
        }
        for (ActivityListener listener : snapshot) {
            try { listener.activity(event); }
            catch (RuntimeException ignored) { /* 下游界面异常不能拖垮节流线程 */ }
        }
    }

    private void scheduleReceipt(final BrowserActivity activity) {
        if (closed || receiptWorker.isShutdown()) return;
        synchronized (activityLock) {
            if (activityListeners.isEmpty()) return;   // 没有界面监听就不多拍：避免无界面会话多打 CDP 截图命令
        }
        try {
            receiptWorker.execute(new Runnable() {
                @Override public void run() {
                    try { captureReceipt(activity); }
                    catch (Throwable quietly) { /* 异常 / 无 rect / 无截图安静跳过，不能影响主流程 */ }
                }
            });
        } catch (RuntimeException rejected) { /* 队列满 / 已关闭：丢弃，不阻塞工具执行 */ }
    }

    /**
     * 后台线程：按目标 cssRect 扩边 48px 裁局部缩略图；PNG 只留内存。等这个页签上的动作放开页签（旧路径是会话锁）再截，不挡主流程。
     * 收窄之后按活动自己的页签来：等的是那个页签，别的页签上的动作再长也不耽误
     */
    private void captureReceipt(BrowserActivity activity) {
        if (closed || activity == null || !activity.hasRect()) return;
        if (!narrowed()) { synchronized (this) { captureReceiptOn(activity); } return; }
        if (activity.targetId == null || activity.targetId.isEmpty()) return;
        Tab target = tabsById.get(activity.targetId);
        if (target == null || target.detached || !client.isConnected()) return;
        ReentrantLock lock = tabCallLock(target);
        lock.lock();
        CallScope previous = callScope.get();
        boolean entered = false;
        try {
            callScope.set(new CallScope(target, null, currentUrl, abortEpoch(target.targetId))); entered = true;
            captureReceiptOn(activity);
        } finally {
            if (entered) { if (previous != null) callScope.set(previous); else callScope.remove(); }
            lock.unlock();
        }
    }

    /** 已经在页签（旧路径：会话）的临界区里 */
    private void captureReceiptOn(BrowserActivity activity) {
        if (closed || cur() == null || !client.isConnected() || activity == null || !activity.hasRect()) return;
        // 锁内核对活动归属：跨页签 / 空 targetId 不能截当前页签冒充原会话回执
        if (activity.targetId == null || activity.targetId.isEmpty() || !activity.targetId.equals(cur().targetId)) return;
        double cssWidth = 0, cssHeight = 0;
        try {
            JsonObject metrics = cmd("Page.getLayoutMetrics", new JsonObject());
            JsonObject viewport = metrics.has("cssLayoutViewport") && metrics.get("cssLayoutViewport").isJsonObject()
                    ? metrics.getAsJsonObject("cssLayoutViewport") : null;
            if (viewport == null && metrics.has("layoutViewport") && metrics.get("layoutViewport").isJsonObject())
                viewport = metrics.getAsJsonObject("layoutViewport");
            if (viewport != null) {
                cssWidth = numeric(viewport, "clientWidth");
                cssHeight = numeric(viewport, "clientHeight");
            }
        } catch (IOException | RuntimeException ignoredMetrics) { /* 取不到视口就按截图尺寸近似 */ }
        byte[] screenshot;
        try { screenshot = capturePng(false); }
        catch (IOException | RuntimeException noShot) { return; }
        BrowserReceiptThumbnails.Cropped cropped = BrowserReceiptThumbnails.crop(screenshot, activity, cssWidth, cssHeight);
        if (cropped == null) return;
        receiptThumbnails.add(activity.action, activity.targetLabel, activity.targetId, cropped.png, cropped.width, cropped.height);
    }

    private static double numeric(JsonObject o, String key) {
        try {
            if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) return 0;
            return o.get(key).getAsDouble();
        } catch (RuntimeException invalid) { return 0; }
    }

    public BrowserSession(ChromeLauncher launcher, CdpClient client) {
        this.launcher = launcher;
        this.client = client;
        client.setSessionListener(new CdpClient.SessionListener() {
            @Override public void attachedToTarget(String parent, String sessionId, String targetId, String type) {
                if (!"iframe".equals(type) || sessionId == null || sessionId.isEmpty() || parent == null) return;
                Tab owner = tabBySession.get(parent);
                if (owner == null) return;
                tabBySession.put(sessionId, owner);
                frameBySession.put(sessionId, targetId);
                watchDialogs(sessionId);   // 跨进程 iframe 里弹出的对话框在它自己的会话上报事件
            }
            @Override public void detachedFromTarget(String sessionId, String targetId) {
                if (sessionId == null || sessionId.isEmpty()) return;
                frameBySession.remove(sessionId);
                Tab tab = tabBySession.remove(sessionId);
                if (tab != null && sessionId.equals(tab.sessionId)) tab.detached = true;
            }
            @Override public void targetCrashed(String sessionId) {
                Tab tab=sessionId==null||sessionId.isEmpty()?null:tabBySession.get(sessionId);
                if(tab==null&&cur()!=null&&java.util.Objects.equals(sessionId,cur().sessionId))tab=cur();
                if(tab!=null)tab.crashed=true;
            }
        });
        // 页面 target 的开、变、关（Target.setDiscoverTargets 之后才有）：只碰并发表，读线程上不能去拿会话的锁
        client.setTargetListener(new CdpClient.TargetListener() {
            @Override public void targetCreated(JsonObject info) { notePage(info); }
            @Override public void targetInfoChanged(JsonObject info) { notePage(info); }
            @Override public void targetDestroyed(String targetId) {
                SeenPage gone = pages.get(targetId);
                if (gone != null) gone.closed = true;
                releaseTargetAudited(targetId, "manual");   // 页签关了，它的租约作废
                windows.closed(targetId);
            }
        });
        // 主框架导航（内网浏览器方案 BR8）：页签换地址了，站点策略跟着看
        client.setNavigationListener(new CdpClient.NavigationListener() {
            @Override public void mainFrameNavigated(String sessionId, String frameId, String url) { noteNavigation(sessionId, url); }
        });
        // 弹窗出现 / 关闭（M4-A 抽屉）：CDP 读线程上只记一条内存摘要，不拿会话锁
        client.setDialogListener(new CdpClient.DialogListener() {
            @Override public void dialogOpened(String sessionId, JsonObject dialog) {
                activityFeed.dialogOpened(sessionId, value(dialog, "url"), value(dialog, "type"), value(dialog, "message"));
            }
            @Override public void dialogClosed(String sessionId, String result) {
                activityFeed.dialogClosed(sessionId, result);
            }
        });
        client.setDownloadListener(this::downloadEvent);
    }

    private void notePage(JsonObject info) {
        if (!"page".equals(value(info, "type"))) return;   // 发现事件里还有 service worker、地址栏下拉之类的 target，一律不记
        String id = value(info, "targetId");
        if (id.isEmpty()) return;
        long now = System.currentTimeMillis();
        SeenPage old = pages.get(id);
        pages.put(id, new SeenPage(info, old == null ? now : old.born));
        noteTabUrl(id, value(info, "url"));
        if (windows.ofTarget(id) == null) {
            // 不是模型建的、也不是从某个页签弹出来的 = 用户自己的窗口：只登记，不接管。是谁建的、窗口号是多少由建它的那一路随后补上
            String opener = value(info, "openerId");
            windows.register("", id, safe(leases.ownerOf(id)), opener, false, opener.isEmpty());
        }
        pruneClosed(now);
    }

    /** 关掉的页面记录：留一分钟、最多 20 个，表不会一直长 */
    private void pruneClosed(long now) {
        if (pages.size() <= 20) return;
        for (Map.Entry<String, SeenPage> e : pages.entrySet())
            if (e.getValue().closed && now - e.getValue().born > 60000) pages.remove(e.getKey());
        if (pages.size() <= 20) return;
        for (Map.Entry<String, SeenPage> e : pages.entrySet())
            if (e.getValue().closed) pages.remove(e.getKey());
    }

    /** 打开 target 发现（只在连着浏览器级端点时）。拿不到也不影响别的功能，只是点击结果里不再带新窗口 */
    private void enableTargetDiscovery() {
        try {
            JsonObject p = new JsonObject(); p.addProperty("discover", true);
            browserCommand("Target.setDiscoverTargets", p);
            JsonArray infos = browserCommand("Target.getTargets", new JsonObject()).getAsJsonArray("targetInfos");
            if (infos != null) for (JsonElement e : infos) if (e.isJsonObject()) notePage(e.getAsJsonObject());
            discoveryOn = true;
        } catch (IOException | RuntimeException unavailable) { discoveryOn = false; }
    }

    private void forgetPages() {
        pages.clear(); discoveryOn = false;
        windows.clear();
        synchronized (popupsReportedUpTo) { popupsReportedUpTo.clear(); }
    }

    // 注意：AgentLoop 同回合并行执行工具。建连接（可能要启动 Chrome）在结构锁里做，两个工具同时触发也只会连一次。
    // 连上之后每次调用各自拿自己页签的锁（见 locked）：browser.sessionMonitorNarrowing=true 且是扁平模式时不同页签并行，
    // 关着、或者直连模式，仍然是原来那一把会话监视器。

    private void ensureConnected() throws IOException {
        if (client.isConnected()) {
            if (flatten) ensureCurrentTab();
            else if (current == null) current = new Tab("", null, "");
            return;
        }
        synchronized (structureLock) {
            if (client.isConnected()) {
                if (flatten) ensureCurrentTab();
                else if (current == null) current = new Tab("", null, "");
                return;
            }
            // 断线重连:旧页面的域启用/辅助函数注入均失效,需重新执行
            String listed = "";
            try {
                String browserWs = launcher.browserEndpoint();
                if (browserWs != null) {
                    client.connect(browserWs);
                    flatten = true;
                } else {
                    String endpoint = launcher.pageEndpoint();
                    client.connect(endpoint);
                    flatten = false;
                    listed = listedPageUrl(endpoint);   // 直连只有这一个页签：地址取 /json 里对得上这条端点的那个
                }
            } catch (Exception e) {
                throw new IOException("浏览器启动失败: " + e.getMessage());
            }
            tabs.clear(); tabsById.clear();
            tabBySession.clear();
            frameBySession.clear();
            autoAttachRequested.clear();
            current = null;
            forgetPages();
            if (flatten) { enableTargetDiscovery(); ensureCurrentTab(); }
            else { current = new Tab("", null, listed); currentUrl = listed; }
            // 重连之后租约只留页签还在的（Chrome 没重启时页签都还在，各对话的专属页照旧）
            leases.retain(id -> pages.containsKey(id) && !pages.get(id).closed);
            agentActions.advanceEpoch("连接浏览器");
            BrowserLockPolicy.attached(cfg(), flatten);   // 执行守卫据它决定浏览器调用怎么上锁：直连模式一律全局串行
            if(downloadDirectory!=null)restoreDownloadBehavior();
        }
    }
    private void restoreDownloadBehavior() throws IOException {
        JsonObject p=new JsonObject();p.addProperty("behavior","allow");p.addProperty("downloadPath",downloadDirectory.toString());p.addProperty("eventsEnabled",true);
        try{browserCommand("Browser.setDownloadBehavior",p);}catch(IOException oldChrome){cmd("Page.setDownloadBehavior",p);}
        synchronized (downloadLock) { downloadCursor=client.eventCursor(); }
    }

    /**
     * 扁平化下选定默认页签：附着模式用 minion 自己开的页签（没有就开一个），启动模式用第一个页面。
     * 这个页签是所有对话共用的（没有句柄的用法、没赶上专属页签的对话才用它）：不能落在谁的专属页（租约页）上，
     * 第一个页面已经被租走就换一个没被租的，都租出去了就另开一个空白页
     */
    private void ensureCurrentTab() throws IOException {
        if (current != null && !current.detached) return;
        synchronized (structureLock) {
            if (current != null && !current.detached) return;
            current = null;
            if (launcher.attachOnly()) {
                Tab owned = ownedTargetId.isEmpty() ? null : attachExisting(ownedTargetId, false);
                if (owned != null && leases.ownerOf(owned.targetId) != null) owned = null;   // 已经被某个对话显式认领：不再当共用的默认页签
                if (owned == null) {
                    String id = createBlankTarget();
                    if (id.isEmpty()) throw new IOException("无法在已运行的 Chrome 里打开页签");
                    ownedTargetId = id;
                    owned = attach(id, "about:blank");
                }
                current = owned;
            } else {
                JsonObject first = firstUnleasedPage();
                String firstId = first == null ? "" : value(first, "id");
                if (firstId.isEmpty()) {
                    firstId = firstPageTarget();
                    if (!firstId.isEmpty() && leases.ownerOf(firstId) != null) firstId = "";
                }
                if (firstId.isEmpty()) firstId = createBlankTarget();
                if (firstId.isEmpty()) throw new IOException("Chrome 里没有可用的页面标签");
                current = attach(firstId, first != null && firstId.equals(value(first, "id")) ? value(first, "url") : "");
            }
            client.setDefaultSession(current.sessionId);
        }
    }

    /** 新开一个空白页，返回 targetId（开不出来是空串） */
    private String createBlankTarget() throws IOException {
        JsonObject p = new JsonObject(); p.addProperty("url", "about:blank");
        return value(browserCommand("Target.createTarget", p), "targetId");
    }

    /** /json 列表里第一个没被别的对话租着的页面（没开专属页签时就是第一个页面）；取不到是 null */
    private JsonObject firstUnleasedPage() {
        try {
            JsonArray pages = JsonParser.parseString(launcher.pagesJson()).getAsJsonArray();
            for (JsonElement e : pages)
                if (e.isJsonObject()) {
                    JsonObject p = e.getAsJsonObject();
                    if (!"page".equals(value(p, "type")) || value(p, "id").isEmpty()) continue;
                    if (leases.ownerOf(value(p, "id")) != null) continue;
                    return p;
                }
        } catch (RuntimeException | IOException unavailable) { }
        return null;
    }

    /**
     * 启动模式的默认页签：沿用原来直连路径的口径——/json 列表里的第一个页面（页签顺序稳定）。
     * Target.getTargets 的顺序会变（同一进程里连续两次取「第一个页面」可能拿到不同页签，A/B 时实际碰到），
     * 只在 /json 取不到时兜底。
     */
    private String firstPageTarget() throws IOException {
        JsonObject listed = firstPageFromList();
        if (listed != null) return value(listed, "id");
        for (JsonObject t : pageTargets())
            if (value(t, "type").equals("page")) return value(t, "targetId");
        return "";
    }

    /** /json 列表里的第一个页面（带 id / url）；取不到是 null */
    private JsonObject firstPageFromList() {
        try {
            JsonArray pages = JsonParser.parseString(launcher.pagesJson()).getAsJsonArray();
            for (JsonElement e : pages)
                if (e.isJsonObject() && "page".equals(value(e.getAsJsonObject(), "type")) && !value(e.getAsJsonObject(), "id").isEmpty())
                    return e.getAsJsonObject();
        } catch (RuntimeException | IOException unavailable) { }
        return null;
    }

    /** 直连时 /json 里对应这条页面端点的那个页签的地址；对不上是空串（问的是 HTTP 接口，不碰页面） */
    private String listedPageUrl(String endpoint) {
        try {
            JsonArray pages = JsonParser.parseString(launcher.pagesJson()).getAsJsonArray();
            for (JsonElement e : pages) {
                JsonObject p = e.getAsJsonObject();
                if (endpoint != null && endpoint.equals(value(p, "webSocketDebuggerUrl"))) return value(p, "url");
            }
        } catch (RuntimeException | IOException unavailable) { }
        return "";
    }

    private List<JsonObject> pageTargets() throws IOException {
        List<JsonObject> out = new ArrayList<JsonObject>();
        JsonObject result = browserCommand("Target.getTargets", new JsonObject());
        JsonArray infos = result.getAsJsonArray("targetInfos");
        if (infos != null) for (JsonElement e : infos) if (e.isJsonObject()) out.add(e.getAsJsonObject());
        return out;
    }

    /** 扁平化附着一个页签并请求自动挂接它的跨进程 iframe；url = 附着时已知的地址（站点策略用；不知道传空串） */
    private Tab attach(String targetId, String url) throws IOException {
        JsonObject p = new JsonObject(); p.addProperty("targetId", targetId); p.addProperty("flatten", true);
        String sessionId = value(client.command(CdpClient.BROWSER, "Target.attachToTarget", p), "sessionId");
        if (sessionId.isEmpty()) throw new IOException("附着页签失败: " + targetId);
        Tab tab = new Tab(targetId, sessionId, url);
        synchronized (structureLock) {
            tabs.put(targetId, tab); tabsById.put(targetId, tab);
            tabBySession.put(sessionId, tab);
        }
        watchDialogs(sessionId);
        return tab;
    }

    // ==================== 页面上的 JS 弹窗（内网浏览器方案 BR3，2026-12-15） ====================

    /** 不认识的值一律当 ask：宁可停下来问，也不替用户点确定 */
    public static String normalizeDialogPolicy(String policy) {
        return DIALOG_ACCEPT.equals(policy) ? DIALOG_ACCEPT : DIALOG_DISMISS.equals(policy) ? DIALOG_DISMISS : DIALOG_ASK;
    }

    /** 弹窗策略（BrowserManager 建会话时按 tools.json 设） */
    public void setDialogPolicy(String policy) { dialogPolicy = normalizeDialogPolicy(policy); }

    /** 现在生效的弹窗策略（ask / accept / dismiss） */
    public String dialogPolicy() { return dialogPolicy; }

    private void watchDialogs(String sessionId) {
        client.setDialogWatch(sessionId, new CdpClient.DialogWatch() {
            @Override public Decision onDialog(JsonObject dialog) {
                // 要用户输入内容的 prompt 不在「自动点确定 / 取消」的范围里：无论策略是什么都停下来问，不替用户往页面里填东西
                if (DIALOG_ASK.equals(dialogPolicy) || "prompt".equals(value(dialog, "type"))) return Decision.RETURN;
                String policy = dialogPolicy;   // 策略是会话级的：reconfigure 会换一个会话
                if (DIALOG_ACCEPT.equals(policy)) { noteHandled(sessionId, dialog, "accept"); return Decision.ACCEPT; }
                noteHandled(sessionId, dialog, "dismiss");
                return Decision.DISMISS;
            }
        });
    }

    /** 替用户处理掉一个弹窗：会话级的清单，自己的小锁（不再靠会话监视器：不同页签上的调用并行时也在记） */
    private void noteHandled(String sessionId, JsonObject dialog, String how) {
        JsonObject entry = dialog.deepCopy();
        entry.addProperty("handled", how);
        synchronized (handledDialogs) {
            handledDialogs.add(entry);
            if (handledDialogs.size() > 20) handledDialogs.remove(0);
        }
        activityFeed.dialogAnswered(sessionId, value(dialog, "url"), value(dialog, "type"), value(dialog, "message"),
                "agent", how);
    }

    /** 当前页签（含它下面跨进程 iframe 的会话）上挂着的弹窗；没有 = null */
    public JsonObject pendingDialog() { return locked(() -> pendingDialogLocked()); }
    private JsonObject pendingDialogLocked() {
        return cur() == null ? null : pendingDialogOf(cur());
    }

    private JsonObject pendingDialogOf(Tab tab) {
        if (tab == null) return null;
        JsonObject own = client.pendingDialog(tab.sessionId);
        if (own != null) return own;
        for (java.util.Map.Entry<String, Tab> e : tabBySession.entrySet())
            if (e.getValue() == tab) { JsonObject inside = client.pendingDialog(e.getKey()); if (inside != null) return inside; }
        return null;
    }

    /** 挂着的弹窗在哪个会话上（页签自己的，或者它下面某个跨进程 iframe 的） */
    private String dialogSession(Tab tab) {
        if (tab == null) return null;
        if (client.pendingDialog(tab.sessionId) != null) return tab.sessionId;
        for (java.util.Map.Entry<String, Tab> e : tabBySession.entrySet())
            if (e.getValue() == tab && client.pendingDialog(e.getKey()) != null) return e.getKey();
        return null;
    }

    private static final String ACTION_HINT = "页面停在这个弹窗上，别的操作都做不了。看清 type / message 之后用 BrowserAction dialog_accept（prompt 可带 promptText）"
            + "或 dialog_dismiss 处理；不要重复点击。interruptedAction 是被它打断的动作，处理之后会接着核对它的回执";
    private static final String NAVIGATION_HINT = "页面停在这个弹窗上，别的操作都做不了。看清 type / message 之后用 BrowserAction dialog_accept（prompt 可带 promptText）"
            + "或 dialog_dismiss 处理。interruptedAction 是被它打断的导航（离开确认这类弹窗在导航途中弹出）：处理之后导航自己继续（确定）或留在原页面（取消），"
            + "没有回执可核对；用 Browser status 看当前地址，不要重复导航";

    /** 页面卡在弹窗上时给模型的结构化结果 */
    public static JsonObject waitingForDialog(JsonObject dialog, String interruptedAction) {
        return waitingForDialog(dialog, interruptedAction, false);
    }

    /** 同上；navigation = 被打断的是导航（open / back / refresh）：处理之后没有回执可核对，下一步是看 status */
    public static JsonObject waitingForDialog(JsonObject dialog, String interruptedAction, boolean navigation) {
        JsonObject out = new JsonObject();
        out.addProperty("status", "waiting_user");
        out.add("dialog", CdpClient.publicDialog(dialog));   // 带的可能是登记着的对象本身：内部字段不外传
        if (interruptedAction != null && !interruptedAction.isEmpty()) out.addProperty("interruptedAction", interruptedAction);
        out.addProperty("hint", navigation ? NAVIGATION_HINT : ACTION_HINT);
        return out;
    }

    /**
     * 处理当前页签上挂着的弹窗；之前有动作被它打断的话，接着把那个动作做完（等那条命令回来、核对回执）。
     * 输入到 prompt 里的文字只回长度，不进结果。
     */
    public JsonObject handleDialog(boolean accept, String promptText) throws IOException { return locked(() -> handleDialogLocked(accept, promptText)); }
    private JsonObject handleDialogLocked(boolean accept, String promptText) throws IOException {
        Tab tab = cur();
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        String session = dialogSession(tab);
        JsonObject dialog = session == null ? null : client.pendingDialog(session);
        if (dialog == null) throw new IOException("当前页签没有待处理的弹窗");
        boolean withText = promptText != null && !promptText.isEmpty();
        if (!accept && withText)
            throw new IOException("dialog_dismiss 不接受 promptText：取消就是取消，不会往页面里输入任何内容");
        if (accept && withText && !"prompt".equals(value(dialog, "type")))
            throw new IOException("只有 prompt 弹窗可以带 promptText；这个弹窗是 " + value(dialog, "type"));
        // 先看被打断的记录：它等的要是别的、已经关了的弹窗，就收尾掉（要在关闭事件把它从登记里拿掉之前判断）
        forgetSettledInterrupted(tab);
        activityFeed.dialogAnswered(session, value(dialog, "url"), value(dialog, "type"), value(dialog, "message"),
                "agent", accept ? "accept" : "dismiss");
        client.handleJavaScriptDialog(session, accept, withText ? promptText : null);
        long end = System.currentTimeMillis() + 3000;
        while (client.pendingDialog(session) != null && System.currentTimeMillis() < end) ArtifactVerifier.pause(20);
        if (client.pendingDialog(session) != null)
            throw new IOException("处理弹窗的命令已经发出，但没有等到弹窗关闭的事件；用 status 再看一眼");
        JsonObject out = new JsonObject();
        out.addProperty("status", "handled");
        out.addProperty("handled", accept ? "accept" : "dismiss");
        out.add("dialog", dialog);
        if (accept && promptText != null && !promptText.isEmpty()) out.addProperty("promptLength", promptText.length());
        Interrupted was = tab.interrupted;
        tab.interrupted = null;
        tab.focusStale = true;   // 弹窗处理（以及被打断的动作续做）都可能改页面焦点
        if (was != null) {
            try { out.add("action", resumeInterrupted(tab, was)); }
            catch (IOException | RuntimeException e) { out.add("action", failedResume(tab, was, e)); }
        }
        return out;
    }

    private JsonObject failedResume(Tab tab, Interrupted was, Exception e) throws IOException {
        reliabilityFor(tab.targetId).failedUncertain("弹窗处理之后被打断的动作没能接着做完，人工核对后恢复: " + e.getMessage());
        JsonObject out = new JsonObject();
        out.addProperty("status", "uncertain");
        out.addProperty("interruptedAction", was.kind);
        out.addProperty("reason", e.getMessage() == null ? e.toString() : e.getMessage());
        return out;
    }

    /**
     * 被弹窗打断的记录：当时那个弹窗已经不在了、又不是 minion 处理的（用户自己在浏览器窗口里点了确定 / 取消，或者处理命令发出去之前它就关了）。
     * 没人会来续做它——留着的话，下一次处理别的弹窗时会把它当成刚被打断的动作去续做、去核对一份早就过去的回执。
     * 所以：记录作废、留着没放的引用放掉；那次动作到底做没做成没有核对，转成带 resumeToken 的暂停，人工核对之后 resume。
     */
    private void forgetSettledInterrupted(Tab tab) {
        Interrupted was = tab.interrupted;
        if (was == null || client.isPendingDialog(was.command.dialog)) return;
        tab.interrupted = null;
        try {
            if (!was.objectGroup.isEmpty()) { release(was.objectGroup, was.frameSession); release(was.objectGroup, tab.sessionId); }
        } catch (RuntimeException gone) { /* 引用随页面走了 */ }
        reliabilityFor(tab.targetId).pause("页面弹窗已经关了（不是 minion 处理的），被打断的「" + was.kind + "」没有核对回执；人工核对后 resume", null,
                BrowserReliability.PAUSE_INTERRUPTED);
    }

    /** 当前页签上有没有「弹窗已经关了、却没人续做」的被打断动作（有就按上面的办法收尾）：处理别的弹窗之前、看状态之前、允许自动操作之前都要过一遍 */
    void forgetSettledInterrupted() { locked(() -> { forgetSettledInterruptedLocked(); return null; }); }
    private void forgetSettledInterruptedLocked() {
        if (cur() != null) forgetSettledInterrupted(cur());
    }

    /** 弹窗处理之后，把被打断的动作做完：等那条命令回来，核对回执，解开不确定闩锁 */
    private JsonObject resumeInterrupted(Tab tab, Interrupted was) throws IOException {
        BrowserReliability r = reliabilityFor(tab.targetId);
        JsonObject original = null;
        try { original = client.awaitInterrupted(was.command, 5000); }
        catch (IOException | RuntimeException notBack) { original = null; }   // 那条命令的结果拿不到了：下面只按回执判断
        if (!was.objectGroup.isEmpty()) { release(was.objectGroup, was.frameSession); release(was.objectGroup, tab.sessionId); }
        JsonObject receipt = new JsonObject();
        receipt.addProperty("action", was.kind);
        if (original != null) receipt.add("originalResult", original);
        if (was.receiptSelector == null || was.receiptSelector.isEmpty()) { r.finishUncertain(); receipt.addProperty("status", "passed"); return receipt; }
        JsonObject after;
        try { after = awaitReceipt(was, r); }
        catch (IOException | RuntimeException e) {
            r.failedUncertain("弹窗处理之后动作的回执没等到，人工核对后恢复: " + e.getMessage());
            JsonObject out = r.state();
            out.addProperty("status", "uncertain");
            out.addProperty("interruptedAction", was.kind);
            return out;
        }
        r.finishUncertain();
        receipt.addProperty("status", "passed");
        receipt.addProperty("interruptedAction", was.kind);
        if (was.target != null) {
            receipt.addProperty("ref", was.target.ref);
            receipt.addProperty("frame", was.target.frameRef);
            receipt.addProperty("input", was.input);
            receipt.addProperty("role", was.target.role);
            receipt.addProperty("name", was.target.name);
            receipt.addProperty("snapshotVersion", "ax-" + was.snapshotVersion);
            receipt.add("beforePage", was.beforePage);
            receipt.add("afterPage", after);
            receipt.add("receipt", after);
        } else {
            receipt.add("receipt", after);
        }
        r.addReceipt(receipt);
        return receipt;
    }

    private JsonObject awaitReceipt(Interrupted was, BrowserReliability r) throws IOException {
        long end = BrowserReliability.deadline(was.timeoutMs);
        JsonObject after = null;
        do {
            checkWait(true);   // 动作早发出去了（被弹窗打断的那一个）
            after = was.target != null ? receiptProbe(was.args, was.receiptSelector, false) : r.probe(was.receiptSelector, was.frame, false);
            if (BrowserReliability.bool(after, "authRequired")) throw new IOException("动作后登录失效/验证码");
            if (BrowserReliability.matches(after, text(was.args, "receiptText"))) return after;
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("动作后回执等待超时: " + after);
    }

    /** 从这里起替用户处理过哪些弹窗（给动作结果带上） */
    int dialogMark() { synchronized (handledDialogs) { return handledDialogs.size(); } }

    /**
     * 标记之后替用户处理掉的弹窗。只带这次调用所在页签（含它下面的跨进程 iframe）上的：不同页签上的调用并行时，
     * 别的页签处理掉的弹窗不混进这一次动作的结果
     */
    JsonArray dialogsSince(int mark) {
        JsonArray out = new JsonArray();
        Tab tab = cur();
        synchronized (handledDialogs) {
            for (int i = mark; i < handledDialogs.size(); i++) {
                JsonObject entry = handledDialogs.get(i).getAsJsonObject();
                String where = value(entry, "sessionId");
                if (tab != null && tab.sessionId != null && !where.isEmpty() && !where.equals(tab.sessionId) && tabBySession.get(where) != tab) continue;
                out.add(entry);
            }
        }
        return out;
    }

    /** selector 路径的动作被弹窗打断（BrowserReliability.act 里那句 evaluate 中的 e.click() 触发的）：记到当前页签上，弹窗处理之后接着核对回执 */
    void noteInterrupted(String action, JsonObject args, String receiptSelector, String frame, int timeoutMs, CdpClient.DialogInterrupted opened) { locked(() -> { noteInterruptedLocked(action, args, receiptSelector, frame, timeoutMs, opened); return null; }); }
    private void noteInterruptedLocked(String action, JsonObject args, String receiptSelector, String frame, int timeoutMs, CdpClient.DialogInterrupted opened) {
        if (cur() == null) return;
        cur().interrupted = new Interrupted(opened, "selector_" + action, args.deepCopy(), receiptSelector, frame, timeoutMs, null, 0, null, "", "");
    }

    /** 这次调用所在页签的会话号：事件查询按它取，不跟着连接上共用的默认会话走（直连为 null） */
    private String tabSession() { return cur() == null ? null : cur().sessionId; }

    /** 浏览器级命令（Target.* / Browser.*）：扁平化走浏览器会话，直连走页面连接 */
    private JsonObject browserCommand(String method, JsonObject params) throws IOException {
        return flatten ? client.command(CdpClient.BROWSER, method, params) : client.command(method, params);
    }

    /** Network/Runtime 事件域启用(幂等):网络记录与 console 日志的前提 */
    private void enableDomains() throws IOException {
        Tab tab = cur();
        if (tab == null || tab.domainsEnabled) return;
        // 刚连上 / 刚切过来的页签：闸口（assertAutomaticAllowed）跑的时候它还不存在，地址是附着时才知道的——在这里补判一次站点策略
        // （内网浏览器方案 BR8）。要离开当前页面的 open / back 不算
        if (!isLeaving()) { String where = tabUrl(tab); if (!where.isEmpty()) checkSitePolicy(where); }
        cmd("Network.enable", new JsonObject());
        cmd("Runtime.enable", new JsonObject());
        cmd("Page.enable", new JsonObject());
        tab.domainsEnabled = true;
        if (flatten && !tab.autoAttached) {
            JsonObject p = new JsonObject();
            p.addProperty("autoAttach", true);
            p.addProperty("waitForDebuggerOnStart", false);
            p.addProperty("flatten", true);
            client.command(tab.sessionId, "Target.setAutoAttach", p);
            tab.autoAttached = true;
        }
    }

    /**
     * 注入页面级辅助函数(幂等):__minion_set_value(el, v) ——
     * React/Vue 受控组件填值:原生 value setter + 触发 input 事件,
     * 模型填表时直接用,不用手写事件细节。
     */
    private void ensureHelper() throws IOException {
        Tab tab = cur();
        if (tab == null || tab.helperInjected) return;
        JsonObject params = new JsonObject();
        params.addProperty("expression", SET_VALUE_HELPER);
        params.addProperty("returnByValue", true);
        cmd("Runtime.evaluate", params);
        tab.helperInjected = true;
    }

    private JsonObject cmd(String method, JsonObject params) throws IOException {
        return cmd(cur(), method, params);
    }

    /** 在页签会话上发命令；直连（sessionId 为 null）等同不带 sessionId。页面上挂着弹窗时直接拒绝，不发出去等超时 */
    private JsonObject cmd(Tab tab, String method, JsonObject params) throws IOException {
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        noDialogOn(tab.sessionId);
        return client.command(tab.sessionId, method, params);
    }

    /** 在某个 frame 上发命令：frame 有自己的会话（跨进程 iframe）就用它，否则用页签会话 */
    JsonObject cmdInFrame(String frameSessionId, String method, JsonObject params) throws IOException {
        Tab tab = cur();
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        String session = frameSessionId == null ? tab.sessionId : frameSessionId;
        noDialogOn(session);
        return client.command(session, method, params);
    }

    /** 页面停在这个会话的弹窗上：命令发出去只会等到超时，不如直接说清楚（处理弹窗的那一条不走这里）。带的是登记着的那个弹窗对象本身 */
    private void noDialogOn(String sessionId) throws IOException {
        JsonObject dialog = client.rawPendingDialog(sessionId);
        if (dialog != null) throw new DialogPending(dialog);
    }

    /** 当前页签的 CDP 会话（直连时为 null） */
    String mainSession() { return cur() == null ? null : cur().sessionId; }

    /** 取某个 frame 的 iframe 元素对象（在它父文档的执行环境里）；frame 已不在页面上时抛 IOException */
    String frameOwnerObject(String frameId) throws IOException {
        return frameOwnerObject(mainSession(), frameId);
    }

    /**
     * 在指定的会话上取：进程内 iframe（与页签同会话，或者嵌在某个跨进程 iframe 里面、跟它共用会话），
     * 它的 iframe 元素在它父 frame 的文档里，要用它所在会话去查。
     */
    String frameOwnerObject(String sessionId, String frameId) throws IOException {
        ensureConnected();
        JsonObject p = new JsonObject(); p.addProperty("frameId", frameId);
        JsonObject owner = cmdInFrame(sessionId, "DOM.getFrameOwner", p);
        if (!owner.has("backendNodeId")) throw new IOException("frame 已不在页面上: " + frameId);
        JsonObject resolve = new JsonObject();
        resolve.addProperty("backendNodeId", owner.get("backendNodeId").getAsInt());
        resolve.addProperty("objectGroup", "minion-probe");
        JsonObject resolved = cmdInFrame(sessionId, "DOM.resolveNode", resolve);
        String objectId = resolved.has("object") ? value(resolved.getAsJsonObject("object"), "objectId") : "";
        if (objectId.isEmpty()) throw new IOException("取不到 frame 的 iframe 元素: " + frameId);
        return objectId;
    }

    /**
     * 回执/状态到哪个文档里探测：receiptFrame（本次快照里的 frame 编号，如 f2）优先，其次 frameSelector
     * （顶层文档里某个同源 iframe 的选择器），都没有就是顶层文档。
     */
    public JsonObject receiptProbe(JsonObject args, String selector, boolean interactive) throws IOException { return locked(() -> receiptProbeLocked(args, selector, interactive)); }
    private JsonObject receiptProbeLocked(JsonObject args, String selector, boolean interactive) throws IOException {
        String label = text(args, "receiptFrame").trim().toLowerCase(Locale.ROOT);
        String frameSelector = text(args, "frameSelector");
        if (label.isEmpty()) return reliability().probe(selector, frameSelector, interactive);
        if (!frameSelector.isEmpty()) throw new IOException("frameSelector 与 receiptFrame 只能指定一个");
        AccessibilitySnapshot snapshot = cur() == null ? null : cur().accessibilitySnapshot;
        if (snapshot == null) throw new IOException("ref 动作需要先执行 ax_snapshot；未执行");
        if (label.startsWith("f")) label = label.substring(1);
        int index = -1;
        try { index = Integer.parseInt(label); } catch (RuntimeException invalid) { index = -1; }
        List<AccessibilitySnapshot.Frame> frames = snapshot.frames();
        if (index < 1 || index >= frames.size()) throw new IOException("receiptFrame 不是本次快照里的 frame: " + label);
        return reliability().probeIn(frames.get(index), selector, interactive);
    }

    /** 同 {@link #receiptProbe} 的探测范围，等到元素真正可见为止 */
    public JsonObject receiptWait(JsonObject args, String selector, int timeout) throws IOException { return locked(() -> receiptWaitLocked(args, selector, timeout)); }
    private JsonObject receiptWaitLocked(JsonObject args, String selector, int timeout) throws IOException {
        if (text(args, "receiptFrame").trim().isEmpty()) return reliability().waitFor(selector, text(args, "frameSelector"), false, timeout);
        long end = BrowserReliability.deadline(timeout);
        JsonObject last;
        do {
            checkWait(false);
            last = receiptProbe(args, selector, false);
            if (BrowserReliability.bool(last, "authRequired")) {
                reliability().pause("检测到可见登录/验证码控件，需要人工接管", null, BrowserReliability.PAUSE_LOGIN);
                throw new IOException(reliability().state().toString());
            }
            if (BrowserReliability.bool(last, "visible")) return last;
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("等待真正可见/可交互元素超时: " + last);
    }

    // ==================== 页签租约（浏览器对标优化 P0-1，2026-12-25） ====================
    /** 哪个对话专属用哪个页签：每个浏览器会话一份（Chrome 重启就重来）。挂在这儿，BrowserManager 和工具都够得着 */
    private final TabLeaseRegistry leases = new TabLeaseRegistry();

    /** 这份会话的页签租约表（只读查询用：谁租着哪个页签、现在几张） */
    public TabLeaseRegistry leases() { return leases; }

    /** 某个页签现在已知的地址（只读内存，不探页面、不拿页签的锁）；不认识这个页签是空串 */
    public String knownTabUrl(String targetId) {
        Tab tab = targetId == null || targetId.isEmpty() ? current : tabsById.get(targetId);
        return tab == null ? "" : tab.url;
    }

    /** 页签隔离拒绝的统一前缀：工具层据此跳过失败之后的页签探测（闭环收尾、阻断分类），不再去碰那个不属于本对话的页签 */
    static final String LEASE_REFUSAL_MARK = "【页签隔离】";

    /** 别的对话的专属页签：挡回去时说的话（不说「去停掉那个对话」） */
    private static String leaseRefusal(String targetId) {
        return LEASE_REFUSAL_MARK + "标签页 " + targetId + " 是另一个对话的专属页签；本次未执行。请用 new_tab 建立自己的页签，或者 switch_tab 回自己的页签";
    }

    /** 严格隔离：专属页签的名额用完了（新建、认领都做不了） */
    static String leaseCapRefusal(int max) {
        return LEASE_REFUSAL_MARK + "当前浏览器专属页签已达上限 " + max + "（browser.maxTabLeases）：本次未执行，没有落到任何页签上。"
                + "请先关闭其它对话闲置的标签页（关掉对话即释放），或者调高 browser.maxTabLeases 后重试";
    }

    /** 严格隔离：句柄指着的页签不在本对话名下（面板切过显示、用户亲手操作过、或者租约已经被释放） */
    private static String staleHandleRefusal(String targetId, String holder) {
        return LEASE_REFUSAL_MARK + "句柄指着的标签页 " + targetId
                + (holder == null || holder.isEmpty() ? " 没有登记在本对话名下" : " 是另一个对话的专属页签")
                + "；本次未执行，句柄已解绑。请重新发起调用（本对话会回到自己的专属页签），"
                + "或者用 switch_tab 显式切到它（切换后登记为本对话的专属页签）";
    }

    /** 严格隔离：不开自动新建时，这个对话还没有自己的专属页签 */
    private static String noOwnTabRefusal() {
        return LEASE_REFUSAL_MARK + "严格隔离已开启（browser.tabLeaseEnforced=true）且 browser.tabLeaseAutoCreate=false："
                + "这个对话还没有自己的专属页签，本次未执行。请先 new_tab 建立自己的页签，或者 switch_tab 到一个没有被别的对话占用的页签";
    }

    /** 严格隔离：专属页签没建出来 */
    private static String dedicatedTabFailed(String why) {
        return LEASE_REFUSAL_MARK + "没能给这个对话新建专属页签，本次未执行，没有落到任何页签上：" + (why == null || why.isEmpty() ? "未知原因" : why);
    }

    /** 严格隔离：动作下发前核对失败（租约在绑定之后、命令发出之前被释放或换走） */
    private static String leaseLostBeforeDispatch(String targetId) {
        return LEASE_REFUSAL_MARK + "标签页 " + targetId + " 在动作下发前已经不在本对话的租约表里；本次未执行。请重新观察后再发起";
    }

    /**
     * 这个页签是别的对话登记了租约的专属页：挡回去。tabLeaseEnforced=false 不查；用户亲手点的（面板）不查；
     * tabLeaseAutoCreate=false 也照查——不开自动新建不等于可以动别人已经租着的页签
     */
    private void refuseForeignLease(String owner, String targetId) throws IOException {
        if (!cfg().tabLeaseEnforced || userDriving.get() != null || targetId == null || targetId.isEmpty()) return;
        if (leases.leasedByOther(owner == null ? "" : owner, targetId)) throw new LeaseRefusal(leaseRefusal(targetId));
    }

    /** 开着强制、连的是扁平浏览器端点、而且这是一个对话的句柄（登记了会话号）：走严格隔离；无会话号的句柄是独立的直接作用域 */
    boolean enforcedHandle(BrowserTabHandle handle) {
        return handle != null && flatten && cfg().tabLeaseEnforced && !handle.ownerKey().isEmpty();
    }

    /** 同上，而且不是用户亲手点的（面板上的按钮走用户路径） */
    private boolean strictHandle(BrowserTabHandle handle) {
        return enforcedHandle(handle) && userDriving.get() == null;
    }

    /**
     * 动作下发前的最后一道核对：这个页签此刻仍是本对话的租约页（在页签锁里面、发第一条命令之前做）。
     * 无会话号的直接作用域、直连模式、用户亲手点的都不查
     */
    private void assertLeaseBeforeDispatch(String targetId) throws IOException {
        if (!flatten || !cfg().tabLeaseEnforced || userDriving.get() != null) return;
        String owner = callOwner();
        if (owner.isEmpty()) return;
        if (targetId == null || targetId.isEmpty() || !owner.equals(leases.ownerOf(targetId)))
            throw new LeaseRefusal(leaseLostBeforeDispatch(targetId == null ? "" : targetId));
    }

    /**
     * 显式认领（switch_tab / new_tab switch=true / 动作参数里的 targetId / click follow）：检查和登记租约在同一个 leases 临界区里完成。
     * 别人的租约页挡回去；没被租的页签登记成本对话的专属页签（换页签就是换租约，原来那张放开，变成谁也不会自动认领的普通页）；
     * 名额满了挡回去。tabLeaseEnforced=false、直连模式、无会话号、用户亲手点的：不查也不登记
     */
    private String claimExplicitTarget(String owner, String targetId) throws IOException {
        if (!flatten || !cfg().tabLeaseEnforced || userDriving.get() != null
                || owner == null || owner.isEmpty() || targetId == null || targetId.isEmpty()) return null;
        leases.retain(this::tabAlive);   // 先把已经关掉的页签的租约清掉，免得死租约占着名额
        int max = cfg().maxTabLeasesClamped();
        synchronized (leases) {
            String holder = leases.ownerOf(targetId);
            if (holder != null && !holder.equals(owner)) throw new LeaseRefusal(leaseRefusal(targetId));
            String previous = leases.targetOf(owner);
            if (!leases.bindWithinLimit(owner, targetId, max)) throw new LeaseRefusal(leaseCapRefusal(max));
            if (previous != null && !previous.equals(targetId))
                auditTab("release", owner, previous, "lease_release", "rebind", "换页签让出旧页租约");
            auditLeaseBind(owner, targetId);
            leases.touch(owner);
            return previous;
        }
    }

    /** 认领之后切换本身没成（站点策略等）：把租约放回原处，句柄和租约不留半截（已经不在本对话名下就不动） */
    private void rollbackClaim(String owner, String targetId, String previous) {
        if (!flatten || !cfg().tabLeaseEnforced || owner == null || owner.isEmpty()
                || targetId == null || targetId.isEmpty()) return;
        synchronized (leases) {
            if (!owner.equals(leases.ownerOf(targetId))) return;
            leases.releaseTarget(targetId);
            if (previous != null && !previous.equals(targetId) && leases.ownerOf(previous) == null) leases.bind(owner, previous);
        }
        auditTab("release", owner, targetId, "lease_release", "switch_failed", "切换没有做成，撤回认领");
    }

    /**
     * 严格隔离：共用的默认页签被某个对话显式认领之后就不再是「共用」的——马上换一个没被租的页签顶上（没有就另开一个空白页），
     * 免得没有会话号的调用、或者用户面板上没绑页签的动作，落在某个对话的专属页上。
     * browser.switchTabTouchGlobalCurrent=true（回退开关）时不换：共用的默认页签照 2.4.40 的口径跟着显式切换走
     */
    private void retireSharedDefaultIfLeased(String targetId) {
        if (!flatten || !cfg().tabLeaseEnforced || cfg().switchTabTouchGlobalCurrent
                || targetId == null || targetId.isEmpty()) return;
        Tab now = current;
        if (now == null || now.detached || !targetId.equals(now.targetId) || leases.ownerOf(targetId) == null) return;
        synchronized (structureLock) {
            if (current != now) return;
            current = null;
            try { ensureCurrentTab(); }
            catch (IOException failed) { current = now; }   // 换不出来：维持原样，总比没有默认页签强
        }
    }

    /** 把已经关掉的页签的租约清掉（名额不会被死租约占着） */
    void sweepDeadLeases() { leases.retain(this::tabAlive); }

    /** 严格隔离：按现有租约和预订，这个对话再要一张专属页签的名额还有没有（只读判断，给 new_tab 建页之前用） */
    boolean hasLeaseSlotFor(String ownerKey) { return leases.hasSlotFor(ownerKey, cfg().maxTabLeasesClamped()); }

    /** 新建的页签没能登记成本对话的专属页签（名额刚被占满）：把它关掉，不留无主的空白页；关掉了返回 true */
    boolean discardNewTab(String targetId) {
        if (targetId == null || targetId.isEmpty() || leases.ownerOf(targetId) != null) return false;
        closeTargetQuietly(targetId);
        return true;
    }

    /** 共用的默认页签是哪个（没连上为 null） */
    private Tab defaultTab() { return current; }

    /**
     * 这次调用会不会改页面。标记说了算（执行守卫给每次浏览器调用设的只读 / 会改，Browser 工具给导航设的）；
     * 没设过标记的——不经守卫的直接调用（固定会话的用法、面板上用户亲手点的、测试）——只有导航算会改，其余按 2.4.40 的方式绑定
     */
    private boolean callChangesPage() {
        Boolean mark = BrowserCallContext.readOnlyMark();
        if (mark != null) return !mark;
        return BrowserCallContext.navigation();
    }

    /**
     * 这个句柄这次调用落在哪个页签上：
     * <ul>
     * <li>tabLeaseAutoCreate=false（或者直连模式、句柄没登记会话号）：和 2.4.40 一样，直接绑这条线程当前的页签。</li>
     * <li>这个对话原来就有专属页签（重建过句柄）：接着用。</li>
     * <li>还没绑、这次不改页面（只读、或者没设过标记）：临时绑在这条线程当前的页签上（多半是所有对话共用的默认页签），不专门建页签。</li>
     * <li>这次要改页面：临时绑着的那个页签不是空白页（用户在面板里给它打开过页面）就认领它——这个对话接着用这个页面，
     *   不另开空白页；其余情况新建专属页签并登记租约。</li>
     * <li>还是临时绑定：共用的默认页签换过了跟着换；这个对话自己 new_tab / switch_tab 切走了就按切走的算。</li>
     * </ul>
     * 返回 true = 这次刚换到新建的专属页签上（调用方据此把依据旧页签观察的动作挡回去）。
     */
    private boolean bindForCall(BrowserTabHandle handle) throws IOException {
        if (handle.bound() && !handle.provisional()) return false;
        // 先连上再判断：应用启动后第一次浏览器调用同时也是建连接的那一次，连上之前还不知道是不是扁平模式（能不能开专属页签）
        ensureConnected();
        String owner = handle.ownerKey();
        boolean auto = cfg().tabLeaseAutoCreate && flatten && !owner.isEmpty();
        boolean changes = auto && callChangesPage();
        if (!handle.bound()) {
            if (!auto) {   // 和 2.4.40 一样：绑当时的默认页签
                Tab now = cur(); handle.bind(now == null ? "" : now.targetId);
                return false;
            }
            Tab held = liveLeasedTab(owner);
            if (held != null) { handle.provisional(false); handle.bind(held.targetId); return false; }   // 这个对话原来就有的专属页签：接着用
            Tab now = current;   // 临时绑定、到上限时的回退：都只落所有对话共用的默认页签，不取别的对话正在用的
            if (now == null) now = cur();
            if (!changes) {
                handle.bind(now == null ? "" : now.targetId); handle.provisional(now == null ? "" : now.targetId);
                return false;
            }
            if (claimableBy(owner, now)) { handle.provisional(false); handle.bind(now.targetId); return false; }
            Tab created = createDedicatedTab(owner);
            if (created != null) { handle.provisional(false); handle.bind(created.targetId); return true; }
            handle.bind(now == null ? "" : now.targetId);   // 到上限了：沿用当前的页签（旧行为）
            return false;
        }
        if (!handle.targetId().equals(handle.provisionalTarget())) {   // 这个对话自己 new_tab / switch_tab 切到别的页签上了
            handle.provisional(false);
            return false;
        }
        if (!changes) {
            // 还只是看看：临时绑着的那个共用的默认页签换过了就跟着换
            Tab shared = current;
            if (shared != null && !shared.targetId.isEmpty() && !shared.targetId.equals(handle.targetId())) { handle.bind(shared.targetId); handle.provisional(shared.targetId); }
            return false;
        }
        if (claimableBy(owner, tabsById.get(handle.targetId()))) { handle.provisional(false); return false; }   // 这个页签上已经打开过页面：认领
        Tab created = createDedicatedTab(owner);
        if (created == null) { handle.provisional(false); return false; }   // 到上限了：就在原来那个页签上做（旧行为）
        handle.provisional(false); handle.bind(created.targetId); return true;
    }

    /**
     * 这个页签能不能给这个对话当专属页签用（认领）：还在、没被别的对话租着、而且上面已经打开过页面（不是空白页）。
     * 认领之后它不再当所有对话共用的默认页签——下一次要默认页签时另挑一个没被租的（或者新开一个空白页）
     */
    private boolean claimableBy(String owner, Tab tab) {
        if (tab == null || tab.detached || tab.targetId.isEmpty()) return false;
        if (blankPage(tab.url)) return false;
        synchronized (leases) {   // 检查和认领同一临界区；登记不上（刚被别的对话租走）就不算认领
            String holder = leases.ownerOf(tab.targetId);
            if (holder != null && !holder.equals(owner)) return false;
            if (!leases.bind(owner, tab.targetId)) return false;
        }
        auditTab("claim", owner, tab.targetId, "claim_tab", "", "认领专属页签");
        if (tab == current) current = null;
        return true;
    }

    /** 空白页：没有地址、about:blank、浏览器的「新标签页」 */
    static boolean blankPage(String url) {
        String u = url == null ? "" : url.trim();
        return u.isEmpty() || "about:blank".equals(u) || u.startsWith("chrome://newtab") || u.startsWith("chrome://new-tab-page") || u.startsWith("chrome://newtab-page");
    }

    /** 这个对话原来租着的专属页签；已经关掉了（或者不保留）为 null，顺手把作废的租约去掉 */
    private Tab liveLeasedTab(String owner) throws IOException {
        String held = leases.targetOf(owner);
        if (held == null) return null;
        if (!cfg().preserveLeaseOnRebind) { releaseOwnerAudited(owner, "completed"); return null; }
        try { Tab live = lookupTab(held); if (live != null && !live.detached) return live; }
        catch (IOException | RuntimeException gone) { /* 页签关掉了：下面重新建 */ }
        releaseTargetAudited(held, "destroyed");
        return null;
    }

    /**
     * 给这个对话新开一个专属页签（空白页）并登记租约。到了上限（browser.maxTabLeases）、开不出来：返回 null，
     * 调用方退回共用的默认页签（旧行为），不去抢别人的租约页
     */
    private Tab createDedicatedTab(String owner) throws IOException {
        ensureConnected();
        leases.retain(this::tabAlive);
        if (!leases.tryReserveSlot(owner, cfg().maxTabLeasesClamped())) {
            com.minion.core.diagnostics.DiagnosticLog.info("browser-lease", "专属页签已达上限 " + cfg().maxTabLeasesClamped()
                    + "，这个对话沿用共用的默认页签");
            return null;
        }
        String id = "";
        try {
            id = createBlankTarget();
            if (id.isEmpty()) return null;
            attach(id, "about:blank");
        } catch (IOException | RuntimeException notAttachable) {
            if (!id.isEmpty()) closeTargetQuietly(id);   // 刚建的空白页 attach 失败：回收掉，不留无主孤儿空白页
            return null;
        } finally {
            leases.cancelReservation(owner);
        }
        if (!leases.bindWithinLimit(owner, id, cfg().maxTabLeasesClamped())) {
            closeTargetQuietly(id);
            return null;
        }
        return tabsById.get(id);
    }

    /**
     * 严格隔离下这个对话这次调用落在哪个页签上：只认自己租约表里的页签，句柄绑定和租约核对在同一个 leases 临界区里完成。
     * <ul>
     * <li>句柄指着的页签不在本对话名下（面板切过显示、用户亲手操作过、租约已被释放）：解绑并拒绝，什么都不发；
     *   自己那一页被关掉了就当没有专属页签，下面另建。</li>
     * <li>这个对话原来就有专属页签：核对仍是自己的租约才绑上去接着用。</li>
     * <li>还没有：tabLeaseAutoCreate=false 就拒绝（请先 new_tab / switch_tab）；否则新建专属页签并登记租约。
     *   名额满了、新建失败一律拒绝——绝不退回共用的默认页签，也绝不落别人的页签。</li>
     * </ul>
     * 返回 true = 刚新建了专属页签，而且这次调用会改页面（调用方据此把依据旧观察的动作挡回去）。
     */
    private boolean bindForCallStrict(BrowserTabHandle handle) throws IOException {
        String owner = handle.ownerKey();
        boolean wasBound = handle.bound();
        String held;
        synchronized (leases) {
            String bound = wasBound ? handle.targetId() : "";
            if (!bound.isEmpty() && !owner.equals(leases.ownerOf(bound))) {
                String holder = leases.ownerOf(bound);
                if (tabAlive(bound)) { handle.reset(); throw new LeaseRefusal(staleHandleRefusal(bound, holder)); }
                releaseTargetAudited(bound, "destroyed");
                handle.reset();
            }
            held = leases.targetOf(owner);
            if (held == null) handle.reset();
            else if (!wasBound && !cfg().preserveLeaseOnRebind) { releaseOwnerAudited(owner, "completed"); handle.reset(); held = null; }
            else { handle.provisional(false); handle.bind(held); }
        }
        if (held != null) {
            Tab live = null;
            try { live = lookupTab(held); } catch (IOException | RuntimeException gone) { live = null; }
            if (live != null && !live.detached) return false;
            releaseTargetAudited(held, "destroyed");   // 页签已经关了：租约作废，下面另建
            handle.reset();
        }
        if (!cfg().tabLeaseAutoCreate) throw new LeaseRefusal(noOwnTabRefusal());
        Tab created = createDedicatedTabStrict(owner);
        synchronized (leases) {
            if (!owner.equals(leases.ownerOf(created.targetId))) {
                handle.reset();
                closeTargetQuietly(created.targetId);
                throw new LeaseRefusal(leaseLostBeforeDispatch(created.targetId));
            }
            handle.provisional(false); handle.bind(created.targetId);
        }
        return callChangesPage();
    }

    /**
     * 用户在面板上亲手点的（asUser）：不认领、不抢、不解绑、不新建——句柄已经绑着就用它那一页（哪怕那一页此刻登记在别的对话名下，
     * 那是用户自己的决定；模型的下一次调用会被严格隔离挡回去）；还没绑、这个对话有自己的专属页签就用它；
     * 都没有：就在当前的页签上做，句柄不绑、租约不登记——用户自己打开的页面留给用户，模型下一次调用会另开自己的专属页签
     */
    private void bindForUserStrict(BrowserTabHandle handle) throws IOException {
        if (handle.bound()) return;
        Tab held = liveLeasedTab(handle.ownerKey());
        if (held != null) { handle.provisional(false); handle.bind(held.targetId); }
    }

    /**
     * 句柄这次落在哪个页签上（租约和句柄绑定一次定下来）；返回 true = 刚新建了专属页签、而且这次调用会改页面。
     * 严格隔离走 {@link #bindForCallStrict}（用户亲手点的走 {@link #bindForUserStrict}）；其余按 2.4.44 的老路
     */
    private boolean bindHandleForCall(BrowserTabHandle handle) throws IOException {
        if (!enforcedHandle(handle)) {
            boolean fresh = bindForCall(handle);
            followLease(handle);
            return fresh;
        }
        if (userDriving.get() != null) { bindForUserStrict(handle); return false; }
        return bindForCallStrict(handle);
    }

    /**
     * 严格隔离：给这个对话新开一个专属页签（空白页）并登记租约。名额满了、新建 / 附着失败、登记失败：一律抛 {@link LeaseRefusal}，
     * 刚建的页签回收掉——调用方绝不退回共用的默认页签。CDP 建页在 leases 锁外做，锁只护名额预订和登记
     */
    private Tab createDedicatedTabStrict(String owner) throws IOException {
        ensureConnected();
        leases.retain(this::tabAlive);
        int max = cfg().maxTabLeasesClamped();
        if (!leases.tryReserveSlot(owner, max)) throw new LeaseRefusal(leaseCapRefusal(max));
        String id = "";
        try {
            id = createBlankTarget();
            if (!id.isEmpty()) attach(id, "about:blank");
        } catch (IOException | RuntimeException notAttachable) {
            if (!id.isEmpty()) closeTargetQuietly(id);   // 刚建的空白页 attach 失败：回收掉，不留无主孤儿空白页
            throw new LeaseRefusal(dedicatedTabFailed(notAttachable.getMessage()));
        } finally {
            leases.cancelReservation(owner);
        }
        if (id.isEmpty()) throw new LeaseRefusal(dedicatedTabFailed("浏览器没有返回新页签"));
        boolean bound;
        synchronized (leases) { bound = leases.bindWithinLimit(owner, id, max); }
        if (!bound) { closeTargetQuietly(id); throw new LeaseRefusal(leaseCapRefusal(max)); }
        Tab tab = tabsById.get(id);
        if (tab == null) { releaseTargetAudited(id, "destroyed"); throw new LeaseRefusal(dedicatedTabFailed("新页签没有附着上")); }
        return tab;
    }

    /** 新建专属页后放弃时的兜底回收：尽力 Target.closeTarget，并清掉本地附着记录 */
    private void closeTargetQuietly(String targetId) {
        try {
            JsonObject p = new JsonObject(); p.addProperty("targetId", targetId);
            browserCommand("Target.closeTarget", p);
        } catch (Exception ignored) { /* best-effort：已经尽力关 */ }
        synchronized (structureLock) {
            Tab t = tabs.remove(targetId);
            tabsById.remove(targetId);
            if (t != null) { t.detached = true; tabBySession.remove(t.sessionId); }
        }
    }

    /** 页签还在不在：附着过的看附着记录，没附着过的看发现到的页面 */
    private boolean tabAlive(String targetId) {
        Tab tab = tabsById.get(targetId);
        if (tab != null) return !tab.detached;
        SeenPage page = pages.get(targetId);
        return page != null && !page.closed;
    }

    /** 已经绑好的句柄：租约跟着句柄走（换页签就是换租约）；是别人的专属页就挡回去 */
    private void followLease(BrowserTabHandle handle) throws IOException {
        String owner = handle.ownerKey(), target = handle.targetId();
        if (owner.isEmpty() || target.isEmpty()) return;
        synchronized (leases) {
            refuseForeignLease(owner, target);
            if (cfg().tabLeaseAutoCreate) {
                boolean shared = defaultTab() != null && target.equals(defaultTab().targetId);   // 共用的默认页签不登记成谁的租约
                if (!shared) {
                    leases.bindWithinLimit(owner, target, cfg().maxTabLeasesClamped());
                    auditLeaseBind(owner, target);
                } else if (leases.targetOf(owner) != null) releaseOwnerAudited(owner, "rebind");
            }
            leases.touch(owner);
        }
    }

    /**
     * 模型 new_tab / switch_tab / follow 切完页之后改绑句柄：租约登记（或放开）与句柄绑定在同一个 leases 临界区里完成，
     * 不留「句柄已指到新页、租约还留在旧页」的窗口；页签租约属于别人时抛拒绝、句柄不动。
     */
    public void bindHandleAndLease(BrowserTabHandle handle, String targetId) throws IOException {
        if (handle == null || targetId == null || targetId.isEmpty()) return;
        String owner = handle.ownerKey();
        if (strictHandle(handle)) {
            // 严格隔离：认领（检查 + 登记租约）和句柄绑定在同一个临界区里完成；登记不上句柄就不动
            synchronized (leases) {
                claimExplicitTarget(owner, targetId);
                handle.provisional(false);
                handle.bind(targetId);
            }
            retireSharedDefaultIfLeased(targetId);
            windows.claim(targetId, owner);
            return;
        }
        windows.claim(targetId, owner);
        synchronized (leases) {
            refuseForeignLease(owner, targetId);
            if (cfg().tabLeaseAutoCreate && !owner.isEmpty()) {
                boolean shared = defaultTab() != null && targetId.equals(defaultTab().targetId);
                if (shared) { if (leases.targetOf(owner) != null) releaseOwnerAudited(owner, "rebind"); }
                else leases.bindWithinLimit(owner, targetId, cfg().maxTabLeasesClamped());
                auditLeaseBind(owner, targetId);
                leases.touch(owner);
            }
            handle.provisional(false);
            handle.bind(targetId);
        }
    }

    /** 刚换到新建的专属页签上：依据别的页签上的观察做出来的动作挡回去，让模型在新页签上重新观察 */
    private NotDispatched refuseOnFreshTab(BrowserTabHandle handle, boolean strict) {
        String message = "这个对话第一次使用浏览器：已经为它建了专属页签（targetId=" + handle.targetId()
                + "），这次调用没有执行——它依据的是" + (strict ? "别的页签" : "共用页签") + "上的观察。请先在专属页签上重新观察（Browser open 打开要去的地址，"
                + "或 BrowserAction status / ax_snapshot / 截图）再动作";
        return strict ? new LeaseRefusal(LEASE_REFUSAL_MARK + message) : new NotDispatched(message);
    }

    /** 绑着的页签没了（被关掉了）：租约作废、句柄解绑。下一次调用给这个对话另建专属页签，不会落回共用的默认页签 */
    private void leaseLost(BrowserTabHandle handle) {
        if (handle == null) return;
        releaseTargetAudited(handle.targetId(), "crash");
        handle.reset();
    }

    /** 按指定 targetId 建立独立调用作用域执行只读探测并恢复；目标页不存在或属于其它会话租约时抛 IOException，绝不落到共享默认页，也不改全局 current。 */
    public <T> T callOnTargetTab(String targetId, String ownerKey, TabCall<T> call) throws IOException {
        if (targetId == null || targetId.trim().isEmpty()) throw new IOException("目标页签 targetId 为空");
        Tab tab;
        synchronized (structureLock) {
            ensureConnected();
            tab = lookupTab(targetId.trim());
        }
        if (tab == null || tab.detached) throw new IOException("标签页不存在: " + targetId);
        String leaseOwner = leases.ownerOf(tab.targetId);
        if (leaseOwner != null && !leaseOwner.isEmpty() && !leaseOwner.equals(ownerKey == null ? "" : ownerKey))
            throw new IOException("目标页签属于其他会话租约，跳过探测");
        if (ownerKey == null || ownerKey.trim().isEmpty()) return runOnTab(tab, callHandle(), TAB_LOCK_WAIT_MS, call);
        final String owner = ownerKey.trim();   // 严格隔离：下发前按发起方核对租约（没登记在本对话名下的页签不探）
        return asToolOwner(owner, () -> runOnTab(tab, callHandle(), TAB_LOCK_WAIT_MS, call));
    }

    /** 在指定页签上执行一次调用；targetId 为空用默认页签。别的会话切页签不影响这里。 */
    public <T> T onTab(String targetId, TabCall<T> call) throws IOException {
        if (narrowed()) {
            // 收窄：不动共用的 current。解析页签（必要时附着）在结构锁里，整次调用只拿这个页签的锁
            Tab tab;
            synchronized (structureLock) { ensureConnected(); tab = resolveTab(targetId); }
            return runOnTab(tab, callHandle(), TAB_LOCK_WAIT_MS, call);
        }
        return locked(() -> onTabLocked(targetId, call));
    }

    /** 同上；{@code ownerKey} = 发起这次调用的对话（工具入口显式带进来）：下发前按它核对页签租约，不属于它的页签不碰 */
    public <T> T onTab(String targetId, String ownerKey, TabCall<T> call) throws IOException {
        if (ownerKey == null || ownerKey.trim().isEmpty()) return onTab(targetId, call);
        final String owner = ownerKey.trim();
        return asToolOwner(owner, () -> onTab(targetId, call));
    }

    private <T> T onTabLocked(String targetId, TabCall<T> call) throws IOException {
        ensureConnected();
        Tab tab = current;
        if (targetId != null && !targetId.isEmpty() && !targetId.equals(tab.targetId)) tab = lookupTab(targetId);
        assertLeaseBeforeDispatch(tab == null ? "" : tab.targetId);
        Tab previous = current;
        if (tab != previous) {
            current = tab;
            client.setDefaultSession(tab.sessionId);
            enableDomains();
        }
        watchAbort(callScope.get(), current);
        try { return call.run(); }
        finally {
            if (previous != null && previous != current) {
                current = previous;
                client.setDefaultSession(previous.sessionId);
            }
        }
    }

    /** 这次调用要落的页签：指定了就找那个（不在就抛「标签页不存在」），没指定用当前页签 */
    private Tab resolveTab(String targetId) throws IOException {
        Tab tab = threadTab();
        if (targetId != null && !targetId.isEmpty() && (tab == null || !targetId.equals(tab.targetId))) tab = lookupTab(targetId);
        return tab;
    }

    /**
     * 在这个页签上跑一次调用（收窄路径）：拿它的页签锁（最多等 waitMs，同一条线程、同一个页签重入直接过），进调用作用域。
     * 调用期间 CDP 命令都显式带这个页签的会话号，不去改连接上共用的默认会话
     */
    private <T> T runOnTab(Tab tab, BrowserTabHandle handle, long waitMs, TabCall<T> call) throws IOException {
        CallScope previous = callScope.get();
        boolean reentrant = previous != null && previous.tab == tab && tab != null;   // 嵌套在同一条线程、同一个页签的调用里
        ReentrantLock lock = tabCallLock(tab);
        if (!reentrant && !acquireTabLock(lock, waitMs)) throw new NotDispatched(tabBusyMessage(tab == null ? "" : tab.targetId));
        boolean entered = false;
        try {
            CallScope mine = new CallScope(tab, handle, currentUrl, abortEpoch(tab == null ? "" : tab.targetId));
            callScope.set(mine); activeScopes.put(mine, Boolean.TRUE); entered = true;
            if (previous == null) BrowserReliability.scopedPageVersion(cfg().scopedPageVersion);   // 探针脚本按它决定版本串带不带目标指纹
            noteCaller(handle, tab);
            assertLeaseBeforeDispatch(tab == null ? "" : tab.targetId);   // 页签锁已拿到、第一条命令还没发：此刻核对租约
            enableDomains();
            return call.run();
        } finally {
            if (entered) {
                CallScope mine = callScope.get();
                if (mine != null) { mine.finished = true; activeScopes.remove(mine); }
                // 调用之外、同一条线程上紧接着问「当前地址」的（记审计那几行）：拿到的是这一次的页签。
                // 「这条线程在哪个页签上」（不带句柄的用法跟着它走）只被显式的 switchTab 改变：别的页签上的调用——带句柄的工具、
                // 动作之后工具回到原来那个页签做的收尾——都不改变它
                Tab ended = cur();
                String endedUrl = ended != null && !ended.url.isEmpty() ? ended.url : curUrl();
                LastCall done;
                Tab switched = switchedWithoutHandle.get();
                switchedWithoutHandle.remove();
                Tab followed = followedTab();
                if (switched != null && !switched.detached) done = new LastCall(switched, switched.url, true);
                else if (followed != null) done = new LastCall(followed, followed.url, true);
                else done = new LastCall(ended, endedUrl == null ? "" : endedUrl, handle == null);
                if (previous != null) callScope.set(previous);
                else { callScope.remove(); lastCall.set(done); BrowserReliability.scopedPageVersion(false); }
            }
            if (!reentrant) lock.unlock();
        }
    }

    /** 这次调用是谁、落在哪个页签：没带会话号的「接管」、面板不带页签问状态，都按它算 */
    private void noteCaller(BrowserTabHandle handle, Tab tab) {
        if (tab != null) lastCallTab = tab;
        if (handle != null && !handle.ownerKey().isEmpty()) { lastCallOwner = handle.ownerKey(); leases.touch(handle.ownerKey()); }
    }

    /**
     * 一个 minion 会话的 5 个浏览器工具共用一个 handle：第一次调用时绑定当时的默认页签，
     * 之后别的会话 switch_tab 不会把它带走；本会话自己 switch_tab / 传 targetId 才会改绑。
     * 开了专属页签（browser.tabLeaseAutoCreate）时第一次调用拿到的是这个对话自己的页签，见 {@link #bindForCall}。
     */
    public <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException {
        return withHandle(handle, "", call);
    }

    /**
     * 同 {@link #withHandle(BrowserTabHandle, TabCall)}，只是这一次调用指定了页签（动作参数里的 targetId）：先确认那个页签还在，才把绑定改过去。
     * 页签不存在时直接报「标签页不存在」，原来的绑定原样留着（以前是先改绑再报错，一次手误就把有效的绑定冲掉了）。
     * 绑着的页签没了之后句柄解绑；开着专属页签时下一次调用另建专属页签，不会落回共用的默认页签。
     */
    public <T> T withHandle(BrowserTabHandle handle, String targetId, TabCall<T> call) throws IOException {
        // 带句柄的调用反正都要先连上（和 2.4.40 一样）：先连，再判断走哪条路。不然应用启动后头两个对话同时来，
        // 后进来的那个看到「还没连上」走了串行的老路，得等第一个对话整次调用做完
        if (handle != null) { synchronized (structureLock) { ensureConnected(); } }
        if (!narrowed()) return locked(() -> withHandleLocked(handle, targetId, call));
        return withHandleNarrowed(handle, targetId, call);
    }

    /** 旧路径（直连、或者关着收窄）：整次调用拿会话监视器，页签照旧走共用的 current */
    private <T> T withHandleLocked(BrowserTabHandle handle, String targetId, TabCall<T> call) throws IOException {
        // 没有页签绑定（固定 session 的用法）就不在这里建连接：参数校验类的失败应该先于「浏览器启动失败」
        if (handle == null) return inLegacyScope(null, call);
        return inLegacyScope(handle, new TabCall<T>() {
            @Override public T run() throws IOException {
                ensureConnected();
                if (!targetId.isEmpty()) {
                    Tab tab = resolveTab(targetId);   // 不存在就在这里抛「标签页不存在」
                    if (strictHandle(handle)) {
                        synchronized (leases) {   // 显式指定页签 = 显式认领：登记不上句柄就不动
                            claimExplicitTarget(handle.ownerKey(), tab.targetId);
                            handle.provisional(false); handle.bind(tab.targetId);
                        }
                        retireSharedDefaultIfLeased(tab.targetId);
                    } else {
                        refuseForeignLease(handle.ownerKey(), tab.targetId);
                        handle.provisional(false); handle.bind(tab.targetId);
                    }
                }
                boolean fresh = bindHandleForCall(handle);
                noteCaller(handle, null);
                if (fresh && !BrowserCallContext.navigation() && userDriving.get() == null) throw refuseOnFreshTab(handle, enforcedHandle(handle));
                try { return onTab(handle.targetId(), call); }
                catch (IOException e) {
                    if (e.getMessage() != null && e.getMessage().startsWith("标签页不存在")) leaseLost(handle);
                    throw e;
                }
            }
        });
    }

    /** 旧路径的一次调用：在会话监视器里跑，登记成一次在飞的调用（协作中止、按调用方算的接管都要认得它） */
    private <T> T inLegacyScope(BrowserTabHandle handle, TabCall<T> call) throws IOException {
        synchronized (this) {
            CallScope previous = callScope.get();
            CallScope mine = new CallScope(null, handle, null, 0);
            callScope.set(mine); activeScopes.put(mine, Boolean.TRUE);
            if (previous == null) BrowserReliability.scopedPageVersion(cfg().scopedPageVersion);
            try { return call.run(); }
            finally {
                mine.finished = true; activeScopes.remove(mine);
                // 口径同 {@link #runOnTab} 的收尾：不带句柄的 switchTab 切过去的页签算数；没有在跟随的页签就从这一次所在的开始
                Tab switched = switchedWithoutHandle.get();
                switchedWithoutHandle.remove();
                if (switched != null && !switched.detached) lastCall.set(new LastCall(switched, switched.url, true));
                else if (followedTab() == null) {
                    Tab ended = cur();
                    lastCall.set(new LastCall(ended, ended == null || ended.url.isEmpty() ? "" : ended.url, handle == null));
                }
                if (previous != null) callScope.set(previous);
                else { callScope.remove(); BrowserReliability.scopedPageVersion(false); }
            }
        }
    }

    /** 收窄路径：绑定在结构锁里定下来，调用本身只拿句柄那个页签的锁 */
    private <T> T withHandleNarrowed(BrowserTabHandle handle, String targetId, TabCall<T> call) throws IOException {
        if (handle == null) {
            Tab tab;
            synchronized (structureLock) { ensureConnected(); tab = resolveTab(""); }
            return runOnTab(tab, null, TAB_LOCK_WAIT_MS, call);
        }
        boolean fresh;
        Tab tab;
        synchronized (structureLock) {
            ensureConnected();
            if (!targetId.isEmpty()) {
                tab = resolveTab(targetId);   // 不存在就在这里抛「标签页不存在」
                if (strictHandle(handle)) {
                    synchronized (leases) {   // 显式指定页签 = 显式认领：登记不上句柄就不动
                        claimExplicitTarget(handle.ownerKey(), tab.targetId);
                        handle.provisional(false); handle.bind(tab.targetId);
                    }
                    retireSharedDefaultIfLeased(tab.targetId);
                } else {
                    refuseForeignLease(handle.ownerKey(), tab.targetId);
                    handle.provisional(false); handle.bind(tab.targetId);
                }
            }
            fresh = bindHandleForCall(handle);
            try { tab = resolveTab(handle.targetId()); }
            catch (IOException gone) { leaseLost(handle); throw gone; }
        }
        if (fresh && !BrowserCallContext.navigation() && userDriving.get() == null) throw refuseOnFreshTab(handle, enforcedHandle(handle));
        return runOnTab(tab, handle, TAB_LOCK_WAIT_MS, call);
    }

    private Tab lookupTab(String targetId) throws IOException {
        if (!flatten) { switchLegacy(targetId); return current; }
        Tab tab = tabsById.get(targetId);
        if (tab != null && !tab.detached) return tab;
        Tab found = attachExisting(targetId, true);
        return found;
    }

    // ==================== 协作中止（运行中引导打断浏览器调用，浏览器对标优化 P1-3，2026-12-25） ====================

    /**
     * 一次等待被协作中止（运行中引导的软退出）。{@code dispatched} = 中止之前动作已经发到页面上了（结果不确定，闩锁照留）；
     * false = 还没发出（没有副作用）
     */
    public static final class BrowserActionAborted extends IOException {
        private static final long serialVersionUID = 1L;
        public final boolean dispatched;
        public final String targetId;
        BrowserActionAborted(boolean dispatched, String targetId) {
            super("已中止：用户发来了新的运行中引导，这次等待提前结束（动作" + (dispatched ? "已经发出，结果还没有核对" : "还没有发出") + "）");
            this.dispatched = dispatched; this.targetId = targetId == null ? "" : targetId;
        }
    }

    /** 页签的中止代次：targetId → 代次。请求中止时 +1，在飞的轮询循环看到代次变了就退出；无锁读、无锁写 */
    private final ConcurrentHashMap<String, AtomicLong> tabAbortEpoch = new ConcurrentHashMap<String, AtomicLong>();

    private long abortEpoch(String targetId) {
        AtomicLong epoch = tabAbortEpoch.get(targetId == null ? "" : targetId);
        return epoch == null ? 0 : epoch.get();
    }

    /** 请求中止某个页签上正在进行的等待：这个页签的中止代次 +1，在飞的调用立刻标记成已中止。不拿任何会话锁，返回新的代次 */
    public long requestAbortTab(String targetId, String reason) {
        String id = targetId == null ? "" : targetId;
        AtomicLong epoch = tabAbortEpoch.get(id);
        if (epoch == null) {
            AtomicLong fresh = new AtomicLong();
            AtomicLong raced = tabAbortEpoch.putIfAbsent(id, fresh);
            epoch = raced == null ? fresh : raced;
        }
        long now = epoch.incrementAndGet();
        for (CallScope c : activeScopes.keySet())
            if (c.tab != null && id.equals(c.tab.targetId)) c.aborted = true;
        return now;
    }

    /** 请求中止全部在飞的浏览器调用（不分哪个对话） */
    public AbortTicket requestAbortInFlightBrowserCalls(String reason) {
        List<CallScope> hit = new ArrayList<CallScope>(activeScopes.keySet());
        return abortScopes(hit, reason);
    }

    /** 只中止这个句柄（这个对话）在飞的调用：别的对话在同一浏览器里的调用不动。返回「退出票据」 */
    public AbortTicket requestAbortForHandle(BrowserTabHandle handle, String reason) {
        List<CallScope> hit = new ArrayList<CallScope>();
        for (CallScope c : activeScopes.keySet()) if (c.handle == handle) hit.add(c);
        return abortScopes(hit, reason);
    }

    private AbortTicket abortScopes(List<CallScope> hit, String reason) {
        // 只标本句柄 / 本次选中的 CallScope：不推页签代次、不把共享同一页签的其它会话 scope 标中止
        for (CallScope c : hit) {
            if (c.finished) continue;
            c.aborted = true;
        }
        return new AbortTicket(hit);
    }

    /** 协作中止的退出票据：看着的那几个调用都退出了 {@link #settled()} 就是 true */
    public static final class AbortTicket {
        private final List<CallScope> watched;
        AbortTicket(List<CallScope> watched) { this.watched = new ArrayList<CallScope>(watched); }
        public int count() { return watched.size(); }
        public boolean settled() {
            for (CallScope c : watched) if (!c.finished) return false;
            return true;
        }
    }

    /** 轮询循环每一轮开头调：这次调用被请求中止（运行中引导的软退出）就抛 {@link BrowserActionAborted}；还在等页面加载的先停掉加载 */
    void checkAborted(boolean dispatched) throws IOException {
        CallScope c = callScope.get();
        if (c == null || c.finished) return;
        Tab tab = c.tab != null ? c.tab : cur();
        watchAbort(c, tab);   // 旧路径下第一次查的时候才记基线：记基线之前请求的中止不算在这次调用头上
        if (!c.aborted && tab != null && c.abortEpoch != abortEpoch(tab.targetId)) c.aborted = true;
        if (!c.aborted) return;
        if (c.loading && tab != null) stopLoading(tab);
        throw new BrowserActionAborted(dispatched, tab == null ? "" : tab.targetId);
    }

    /** 等待类循环每一轮开头调：被请求中止、或者用户在面板上点了接管，就不等了。dispatched 的意思同 {@link #checkAborted} */
    void checkWait(boolean dispatched) throws IOException {
        checkAborted(dispatched);
        if (!takeoverAppliesTo(callOwner()) || userDriving.get() != null) return;
        if (dispatched) throw new IOException("用户正在接管浏览器；动作已经发出，回执没有核对");
        throw new NotDispatched("waiting_user: " + BrowserReliability.TAKEOVER_REASON + "；动作还没有发出，这次等待提前结束");
    }

    /** 协作中止：让页面停止加载（Chrome 74 / 109 都支持 Page.stopLoading）。只发不等；没连上、老内核不认、发不出去都当没有，不影响主流程 */
    private void stopLoading(Tab tab) {
        if (tab == null || tab.sessionId == null || !client.isConnected()) return;
        try { client.notify(tab.sessionId, "Page.stopLoading", new JsonObject()); }
        catch (RuntimeException unsupported) { /* 降级：停不了就只退出等待 */ }
    }

    /** 已知 targetId 的页签不在表里（附着后第一次用、或别的客户端先附着过）：确认还在就附着 */
    private Tab attachExisting(String targetId, boolean required) throws IOException {
        for (JsonObject t : pageTargets()) {
            if (targetId.equals(value(t, "targetId")) && value(t, "type").equals("page")) return attach(targetId, value(t, "url"));
        }
        if (required) throw new IOException("标签页不存在: " + targetId + "（可能已关闭或浏览器已重启；可用 tabs 查看后 switch_tab）");
        return null;
    }

    /** 直连只有一条连接：切页签就是断开再连那个页面的端点（老路径） */
    private void switchLegacy(String targetId) throws IOException {
        JsonArray pages = JsonParser.parseString(launcher.pagesJson()).getAsJsonArray();
        String endpoint = null, url = "";
        for (JsonElement e : pages) { JsonObject p = e.getAsJsonObject(); if (targetId.equals(value(p, "id"))) { endpoint = value(p, "webSocketDebuggerUrl"); url = value(p, "url"); break; } }
        if (endpoint == null || endpoint.isEmpty()) throw new IOException("标签页不存在: " + targetId);
        client.disconnect(); current = null; client.connect(endpoint); current = new Tab("", null, url); currentUrl = url; enableDomains();
    }

    private void invalidateAccessibilitySnapshot() {
        Tab tab = cur();
        if (tab == null) return;
        tab.accessibilitySnapshotVersion++;
        observationEpoch.incrementAndGet();
        tab.accessibilitySnapshot = null;
        tab.navigatedSinceSnapshot = true;
        tab.focusStale = true;
        tab.focusOutside = true;
        tab.visualObservation = null;
    }

    public String open(String url) throws IOException { return locked(() -> openLocked(url)); }
    private String openLocked(String url) throws IOException {
        // 站点策略看的是要去的地方，不是现在所在的页面（不然被拒之后连离开都不行）；闩锁照旧（内网浏览器方案 BR8）。
        // 放在建连接之前：参数层面的拒绝先于「浏览器启动失败」
        checkLatch();
        checkSitePolicy(url);
        leaving.set(Boolean.TRUE);
        try {
            String opened = navigate(url);
            // 打开来就是登录页（登录过期被跳到 SSO 之类）：这一次 open 就带回暂停状态和 resumeToken，不等下一个动作才发现（内网浏览器方案 BR9）
            checkLoginPage(tabUrl(cur()));
            return opened;
        } finally { leaving.remove(); }
    }

    /** 导航之后等 readyState=complete 最多等多久（毫秒）；两种口径共用，单测调小 */
    volatile int navigationWaitMs = 15000;

    private String navigate(String url) throws IOException {
        ensureConnected();
        enableDomains();
        JsonObject params = new JsonObject();
        params.addProperty("url", url);
        JsonObject navigation = cmd("Page.navigate", params);
        if (navigation.has("errorText")) throw new IOException("导航失败: " + navigation.get("errorText").getAsString());
        cur().helperInjected = false;
        invalidateAccessibilitySnapshot();
        setCurUrl(url);
        if (cur() != null) cur().url = url;
        if (navigation.has("loaderId")) waitForLoader(navigation.get("loaderId").getAsString(),15000);
        if (!cfg().openVerifyContent) {
            waitForPage(navigationWaitMs);
            checkLanded();   // 重定向到清单之外的：页面是打开了，但从这一句起这个页面上的动作都不执行
            return "已打开: " + url;
        }
        // 浏览器对标优化 P0-4：到点还没加载完不抛「未确认导航完成」（模型会当成没打开，再去刷新一遍），探一次落地页如实带回
        JsonObject wait = waitForPageState(navigationWaitMs);
        checkLanded();
        return landingReceipt("open", url, wait, "已打开");
    }

    /** 落地探针（一次求值，只读）：真实落地的地址、标题、readyState、节点数、正文字数和开头 */
    private static final String LANDING_PROBE = "(function(){try{var d=document,t='';try{t=String(d.body&&(d.body.innerText||d.body.textContent)||'');}catch(e){}"
            + "t=t.replace(/\\s+/g,' ').trim();var u='';try{u=String(d.location.href||d.URL||'');}catch(e){}"
            + "return {url:u,title:String(d.title||''),readyState:String(d.readyState||''),"
            + "domNodes:d.getElementsByTagName?Math.min(20000,d.getElementsByTagName('*').length):0,"
            + "bodyTextChars:t.length,bodyPreview:t.slice(0,200),childElementCount:d.documentElement?d.documentElement.childElementCount:0};}"
            + "catch(e){return {probeError:String(e&&e.message||e)};}})()";

    /** 探一次落地页；探不到（页面还在换文档、脚本不让跑）回空对象：只少几项，不影响导航本身的结论 */
    private JsonObject landingProbe() {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", LANDING_PROBE);
            params.addProperty("returnByValue", true);
            JsonObject r = cmd("Runtime.evaluate", params);
            if (r.has("exceptionDetails")) return new JsonObject();
            JsonElement value = r.has("result") ? r.getAsJsonObject("result").get("value") : null;
            return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
        } catch (IOException | RuntimeException notProbed) { return new JsonObject(); }
    }

    /** 主框架在 CDP 里的地址：浏览器的错误页（打不开的地址）在这里是 chrome-error://…，页面里的 location.href 反而还显示原来的地址 */
    private String mainFrameUrl() {
        try {
            JsonObject tree = cmd("Page.getFrameTree", new JsonObject());
            return tree.has("frameTree") && tree.getAsJsonObject("frameTree").has("frame")
                    ? value(tree.getAsJsonObject("frameTree").getAsJsonObject("frame"), "url") : "";
        } catch (IOException | RuntimeException unknown) { return ""; }
    }

    /**
     * 导航之后的落地回执（browser.openVerifyContent）：第一行是人话，第二行是结构化的一行 JSON——真实落地的地址、标题、readyState、
     * 节点数、正文字数、是不是空白 / 还在加载。没加载完、疑似空白都不写成「已经打开好了」。
     * {@code head} 是动作原来那一句话的开头（已打开 / 已后退 / 已刷新 / 已前进）；页面正常时第一行和 2.4.40 一样
     */
    private String landingReceipt(String action, String requested, JsonObject wait, String head) throws IOException {
        JsonObject landing = landingProbe();
        String url = text(landing, "url");
        if (url.isEmpty()) url = tabUrl(cur());
        String frameUrl = mainFrameUrl();
        if (url.startsWith("chrome-error://") || frameUrl.startsWith("chrome-error://"))
            throw new IOException("导航失败: 页面打不开（浏览器给了错误页）" + (requested.isEmpty() ? "" : "：" + requested));
        boolean complete = BrowserReliability.bool(wait, "complete");
        int domNodes = integer(landing, "domNodes", -1), bodyChars = integer(landing, "bodyTextChars", -1);
        boolean known = domNodes >= 0 && bodyChars >= 0;
        boolean aboutBlank = url.isEmpty() || "about:blank".equals(url);
        boolean blank = known && (aboutBlank || (domNodes <= 3 && bodyChars == 0));
        boolean spaShell = known && complete && !aboutBlank && domNodes > 30 && bodyChars < 30;
        String ready = !text(landing, "readyState").isEmpty() ? text(landing, "readyState") : text(wait, "readyState");
        String status, line;
        if (!complete) {
            status = "opened_loading";
            line = "页面已响应，但到现在还没加载完（readyState=" + (ready.isEmpty() ? "未知" : ready) + "）: " + url;
        } else if (blank) {
            status = "opened_blank_or_loading";
            line = "页面已响应，但内容是空的（空白页 / 单页应用还没渲染出来 / 中间跳转页）: " + url;
        } else {
            status = "opened";
            line = "open".equals(action) ? head + ": " + url : head;
        }
        JsonObject out = new JsonObject();
        out.addProperty("status", status); out.addProperty("action", action);
        out.addProperty("targetId", cur() == null ? "" : cur().targetId);
        out.addProperty("url", url);
        if (!requested.isEmpty() && !requested.equals(url)) out.addProperty("requestedUrl", requested);
        if (!text(landing, "title").isEmpty()) out.addProperty("title", text(landing, "title"));
        out.addProperty("readyState", ready); out.addProperty("complete", complete);
        if (known) { out.addProperty("domNodes", domNodes); out.addProperty("bodyTextChars", bodyChars); out.addProperty("nonBlank", !blank); }
        else out.addProperty("nonBlank", "unknown");
        out.addProperty("blankSuspected", blank); out.addProperty("spaShellOnly", spaShell);
        if (landing.has("probeError")) out.addProperty("probeError", text(landing, "probeError"));
        if (blank) out.addProperty("hint", "内容还没出来：先用 wait_text / wait_selector 确认要的东西出来没有，不要重复 open 刷新");
        else if (!complete) out.addProperty("hint", "页面还在加载：先 wait / network_idle 或直接 ax_snapshot 看现状，不要重复 open 刷新");
        else if (spaShell) out.addProperty("hint", "页面节点不少但几乎还没有文字：单页应用可能还在渲染，先 wait_text 确认");
        return line + "\n" + out.toString();
    }

    public String back() throws IOException { return locked(() -> backLocked()); }
    private String backLocked() throws IOException {
        checkLatch();   // 后退去哪由历史决定：落地地址在导航之后判（BR8）
        leaving.set(Boolean.TRUE);
        try {
            ensureConnected();
            enableDomains();
            JsonObject history = cmd("Page.getNavigationHistory", new JsonObject());
            int index = history.get("currentIndex").getAsInt();
            if (index <= 0) throw new IOException("没有可后退的历史页面");
            JsonObject back = new JsonObject();
            back.addProperty("entryId", history.getAsJsonArray("entries").get(index - 1).getAsJsonObject().get("id").getAsInt());
            cmd("Page.navigateToHistoryEntry", back);
            cur().helperInjected = false;
            invalidateAccessibilitySnapshot();
            if (cfg().openVerifyContent) { JsonObject wait = waitForPageState(navigationWaitMs); checkLanded(); return landingReceipt("back", "", wait, "已后退"); }
            waitForPage(navigationWaitMs);
            checkLanded();
            return "已后退";
        } finally { leaving.remove(); }
    }

    /** 前进一步（右侧「浏览器」面板的「前进」按钮用，内网浏览器方案 BR13）；没有可前进的历史页面时报错。规矩同 {@link #back()} */
    public String forward() throws IOException { return locked(() -> forwardLocked()); }
    private String forwardLocked() throws IOException {
        checkLatch();
        leaving.set(Boolean.TRUE);
        try {
            ensureConnected();
            enableDomains();
            JsonObject history = cmd("Page.getNavigationHistory", new JsonObject());
            int index = history.get("currentIndex").getAsInt();
            JsonArray entries = history.getAsJsonArray("entries");
            if (index + 1 >= entries.size()) throw new IOException("没有可前进的历史页面");
            JsonObject forward = new JsonObject();
            forward.addProperty("entryId", entries.get(index + 1).getAsJsonObject().get("id").getAsInt());
            cmd("Page.navigateToHistoryEntry", forward);
            cur().helperInjected = false;
            invalidateAccessibilitySnapshot();
            if (cfg().openVerifyContent) { JsonObject wait = waitForPageState(navigationWaitMs); checkLanded(); return landingReceipt("forward", "", wait, "已前进"); }
            waitForPage(navigationWaitMs);
            checkLanded();
            return "已前进";
        } finally { leaving.remove(); }
    }

    public String refresh() throws IOException { return locked(() -> refreshLocked()); }
    private String refreshLocked() throws IOException {
        // 开头那一次闸口已经包含「当前在登录页上就停」；刷新 / 后退之后落到登录页的，下一个动作会停下来（不在落地这里再判一次：
        // 那一刻页面脚本可能还在往登录页跳，地址还没换过来）
        assertAutomaticAllowed();
        ensureConnected();
        enableDomains();
        cmd("Page.reload", new JsonObject());
        cur().crashed=false;
        cur().helperInjected = false;
        invalidateAccessibilitySnapshot();
        if (cfg().openVerifyContent) { JsonObject wait = waitForPageState(navigationWaitMs); checkLanded(); return landingReceipt("refresh", "", wait, "已刷新"); }
        waitForPage(navigationWaitMs);
        checkLanded();
        return "已刷新";
    }

    /** 等待页面加载完成(readyState=complete,上限 timeoutMs;未连接/SPA 无 load 事件时不阻塞) */
    public void waitForPage(int timeoutMs) throws IOException { locked(() -> { waitForPageLocked(timeoutMs); return null; }); }
    private void waitForPageLocked(int timeoutMs) throws IOException {
        JsonObject state = waitForPageState(timeoutMs);
        // 旧口径（browser.openVerifyContent=false）：到点还没到 complete 就抛原来的错
        if (!cfg().openVerifyContent && BrowserReliability.bool(state, "checked") && !BrowserReliability.bool(state, "complete"))
            throw new IOException("等待页面readyState=complete超时，未确认导航完成");
    }

    /**
     * 等页面加载到 readyState=complete。返回这一刻的真实状态 {checked, complete, readyState}：到点没等到不抛错，如实带回
     * （没连接、没有页签时 checked=false）。每一轮开头先看这次调用是不是被请求中止（运行中引导）、用户是不是点了接管
     */
    private JsonObject waitForPageState(int timeoutMs) throws IOException {
        JsonObject state = new JsonObject();
        state.addProperty("checked", false); state.addProperty("complete", false); state.addProperty("readyState", "");
        if (!client.isConnected() || cur() == null) return state; // 未连接由后续 ensureConnected 负责
        state.addProperty("checked", true);
        CallScope scope = callScope.get();
        if (scope != null) scope.loading = true;   // 正在等页面加载：被协作中止时先停掉加载
        try {
            long deadline = BrowserReliability.deadline(timeoutMs);
            while (System.nanoTime() < deadline) {
                checkWait(true);   // 导航已经发出去了：被中止、被接管都按「已发出」处理
                try {
                    JsonObject params = new JsonObject();
                    params.addProperty("expression", "document.readyState");
                    params.addProperty("returnByValue", true);
                    JsonObject r = cmd("Runtime.evaluate", params);
                    if(r.has("exceptionDetails"))throw new IOException("JS 异常: "+r.getAsJsonObject("exceptionDetails"));
                    if (r.has("result") && r.getAsJsonObject("result").has("value") && r.getAsJsonObject("result").get("value").isJsonPrimitive()) {
                        String ready = r.getAsJsonObject("result").get("value").getAsString();
                        state.addProperty("readyState", ready);
                        if ("complete".equals(ready)) { state.addProperty("complete", true); return state; }
                    }
                } catch (IOException e) {
                    String message = e.getMessage() == null ? "" : e.getMessage();
                    if(!message.contains("Execution context was destroyed")&&!message.contains("Cannot find context"))throw e;
                }
                try { Thread.sleep(300); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("等待页面已取消", e); }
            }
            return state;
        } finally { if (scope != null) scope.loading = false; }
    }

    private void waitForLoader(String loaderId,int timeoutMs)throws IOException{
        CallScope scope = callScope.get();
        if (scope != null) scope.loading = true;   // 也是在等页面加载：被协作中止时先停掉加载
        try {
            long end=BrowserReliability.deadline(timeoutMs);
            do {
                checkWait(true);   // 导航已经发出去了：被中止、被接管都按「已发出」处理
                JsonObject tree=cmd("Page.getFrameTree",new JsonObject());
                if(tree.has("frameTree")&&loaderId.equals(value(tree.getAsJsonObject("frameTree").getAsJsonObject("frame"),"loaderId")))return;
                ArtifactVerifier.pause(100);
            }while(System.nanoTime()<end);
            throw new IOException("导航loader未更新，旧页面不能当新页面完成");
        } finally { if (scope != null) scope.loading = false; }
    }

    /** 执行 JS 并返回值;JS 异常附最近 3 条 console 错误 */
    public String evaluate(String expression) throws IOException { return locked(() -> evaluateLocked(expression)); }
    private String evaluateLocked(String expression) throws IOException {
        assertAutomaticAllowed();
        try { return inspect(expression); }
        finally { markFocusStale(); }   // 页面脚本可能改焦点：fail-closed 当作焦点可能已变
    }

    /** 仅包内固定探针使用；不可向模型暴露为任意 JS 绕过接管闩锁。 */
    String inspect(String expression) throws IOException { return locked(() -> inspectLocked(expression)); }
    private String inspectLocked(String expression) throws IOException {
        ensureConnected();
        enableDomains();
        ensureHelper();
        JsonObject params = new JsonObject();
        // 语义click/SPA/用户导航可替换document，不能仅依赖Java侧helperInjected缓存。
        params.addProperty("expression", "if(typeof window.__minion_set_value!=='function'){"+SET_VALUE_HELPER+"}\n"+expression);
        params.addProperty("returnByValue", true);
        JsonObject r = cmd("Runtime.evaluate", params);
        if (r.has("exceptionDetails")) {
            String text = r.getAsJsonObject("exceptionDetails").get("text").getAsString();
            throw new IOException("JS 异常: " + text + consoleErrors(3));
        }
        JsonObject result = r.has("result") ? r.getAsJsonObject("result") : new JsonObject();
        if (!result.has("value")) return "(无返回值)";
        return String.valueOf(result.get("value"));
    }

    /** M2 余项（extract_content / read_all）用的只读脚本前置：和 inspect 一样确保连接、域和页面辅助已就绪 */
    void preparePageScript() throws IOException { locked(() -> { preparePageScriptLocked(); return null; }); }
    private void preparePageScriptLocked() throws IOException {
        ensureConnected();
        enableDomains();
        ensureHelper();
    }

    /** 只读探测脚本：可带对象组、可按值或返回远程对象句柄；失败时抛 JS 异常并附最近 console 错误 */
    JsonObject evaluateScript(String expression, String objectGroup, boolean returnByValue) throws IOException { return locked(() -> evaluateScriptLocked(expression, objectGroup, returnByValue)); }
    private JsonObject evaluateScriptLocked(String expression, String objectGroup, boolean returnByValue) throws IOException {
        preparePageScript();
        JsonObject params = new JsonObject();
        params.addProperty("expression", expression);
        params.addProperty("returnByValue", returnByValue);
        if (objectGroup != null && !objectGroup.isEmpty()) params.addProperty("objectGroup", objectGroup);
        return scriptResult(cmd("Runtime.evaluate", params));
    }

    /** 在当前页签会话里对远程对象调用函数（可返回对象句柄或按值返回） */
    JsonObject callOnResult(String objectId, String objectGroup, String functionDeclaration, boolean returnByValue, String... args) throws IOException { return locked(() -> callOnResultLocked(objectId, objectGroup, functionDeclaration, returnByValue, args)); }
    private JsonObject callOnResultLocked(String objectId, String objectGroup, String functionDeclaration, boolean returnByValue, String... args) throws IOException {
        preparePageScript();
        JsonObject call = new JsonObject();
        call.addProperty("objectId", objectId);
        if (objectGroup != null && !objectGroup.isEmpty()) call.addProperty("objectGroup", objectGroup);
        call.addProperty("returnByValue", returnByValue);
        call.addProperty("functionDeclaration", functionDeclaration);
        if (args != null && args.length > 0) {
            JsonArray list = new JsonArray();
            for (String arg : args) { JsonObject one = new JsonObject(); one.addProperty("value", arg); list.add(one); }
            call.add("arguments", list);
        }
        return scriptResult(cmd("Runtime.callFunctionOn", call));
    }

    /** 当前页签会话里远程对象的自有属性（读记录元素句柄用） */
    JsonObject objectProperties(String objectId, String objectGroup) throws IOException { return locked(() -> objectPropertiesLocked(objectId, objectGroup)); }
    private JsonObject objectPropertiesLocked(String objectId, String objectGroup) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("objectId", objectId);
        params.addProperty("ownProperties", true);
        if (objectGroup != null && !objectGroup.isEmpty()) params.addProperty("objectGroup", objectGroup);
        return cmd("Runtime.getProperties", params);
    }

    /** 远程对象对应的 backendNodeId；取不到返回 0（read_all 附 ref 用） */
    int backendNodeIdOfObject(String objectId, String objectGroup) throws IOException { return locked(() -> backendNodeIdOfObjectLocked(objectId, objectGroup)); }
    private int backendNodeIdOfObjectLocked(String objectId, String objectGroup) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("objectId", objectId);
        params.addProperty("depth", 0);
        if (objectGroup != null && !objectGroup.isEmpty()) params.addProperty("objectGroup", objectGroup);
        JsonObject described = cmd("DOM.describeNode", params);
        if (!described.has("node") || !described.get("node").isJsonObject()) return 0;
        return integer(described.getAsJsonObject("node"), "backendNodeId", 0);
    }

    String currentTabSessionId() { return cur() == null ? "" : cur().sessionId; }

    void releaseScriptGroup(String objectGroup) { locked(() -> { releaseScriptGroupLocked(objectGroup); return null; }); }
    private void releaseScriptGroupLocked(String objectGroup) { releaseScriptGroups(objectGroup, null); }

    void releaseScriptGroups(String objectGroup, String frameSession) { locked(() -> { releaseScriptGroupsLocked(objectGroup, frameSession); return null; }); }
    private void releaseScriptGroupsLocked(String objectGroup, String frameSession) {
        if (objectGroup == null || objectGroup.isEmpty()) return;
        if (frameSession != null && !frameSession.isEmpty()) release(objectGroup, frameSession);
        if (cur() != null) release(objectGroup, cur().sessionId);
    }

    private JsonObject scriptResult(JsonObject response) throws IOException {
        if (response != null && response.has("exceptionDetails") && response.get("exceptionDetails").isJsonObject()) {
            JsonObject detail = response.getAsJsonObject("exceptionDetails");
            String desc = "";
            if (detail.has("exception") && detail.get("exception").isJsonObject())
                desc = value(detail.getAsJsonObject("exception"), "description");
            if (desc.isEmpty()) desc = value(detail, "text");
            throw new IOException("JS 异常: " + (desc.isEmpty() ? "页面脚本执行失败" : desc) + consoleErrors(3));
        }
        return response != null && response.has("result") && response.get("result").isJsonObject()
                ? response.getAsJsonObject("result") : new JsonObject();
    }

    /** 截图(路径已由工具层守卫;fullPage=true 时 captureBeyondViewport 截全页) */
    public String screenshot(String absPath, boolean fullPage) throws IOException { return locked(() -> screenshotLocked(absPath, fullPage)); }
    private String screenshotLocked(String absPath, boolean fullPage) throws IOException {
        byte[] png = capturePng(fullPage);
        Path target = Paths.get(absPath);
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Files.write(target, png);
        return "截图已保存: " + absPath;
    }

    private byte[] capturePng(boolean fullPage) throws IOException {
        ensureConnected();
        JsonObject params = new JsonObject();
        if (fullPage) params.addProperty("captureBeyondViewport", true);
        JsonObject result = cmd("Page.captureScreenshot", params);
        if (!result.has("data")) throw new IOException("截图失败: 无数据");
        return Base64.getDecoder().decode(result.get("data").getAsString());
    }

    private byte[] captureElementPng(JsonObject args) throws IOException {
        ensureConnected();enableDomains();
        String objectId,sessionId=cur().sessionId;String group="minion-element-shot-"+UUID.randomUUID();
        try {
            if(!text(args,"ref").isEmpty()) {
                AxContext context=axContext(args,true);sessionId=context.target.sessionFor(context.tab.sessionId);
                objectId=resolveAxObject(context.target,group,sessionId);
            } else objectId=nodeInFrame(text(args,"frameSelector"),text(args,"selector"),"截图元素");
            if(!java.util.Objects.equals(sessionId,cur().sessionId))
                throw new IOException("跨进程子框架元素截图缺少可靠的页面坐标偏移，已停止；请截取顶层元素");
            JsonObject query=new JsonObject();query.addProperty("objectId",objectId);
            JsonObject quads=cmdInFrame(sessionId,"DOM.getContentQuads",query);
            if(!quads.has("quads")||!quads.get("quads").isJsonArray()||quads.getAsJsonArray("quads").size()==0)throw new IOException("元素没有可截图区域");
            double left=Double.MAX_VALUE,top=Double.MAX_VALUE,right=-Double.MAX_VALUE,bottom=-Double.MAX_VALUE;
            for(JsonElement item:quads.getAsJsonArray("quads")) {
                if(!item.isJsonArray()||item.getAsJsonArray().size()<8)continue;
                JsonArray q=item.getAsJsonArray();
                for(int i=0;i<8;i+=2){double x=q.get(i).getAsDouble(),y=q.get(i+1).getAsDouble();left=Math.min(left,x);right=Math.max(right,x);top=Math.min(top,y);bottom=Math.max(bottom,y);}
            }
            JsonObject scrollParams=new JsonObject();scrollParams.addProperty("expression","({x:window.scrollX||window.pageXOffset||0,y:window.scrollY||window.pageYOffset||0})");scrollParams.addProperty("returnByValue",true);
            JsonObject scroll=cmd("Runtime.evaluate",scrollParams).getAsJsonObject("result");
            JsonObject scrollValue=scroll==null?null:scroll.getAsJsonObject("value");
            if(scrollValue!=null){double sx=scrollValue.has("x")?scrollValue.get("x").getAsDouble():0,sy=scrollValue.has("y")?scrollValue.get("y").getAsDouble():0;left+=sx;right+=sx;top+=sy;bottom+=sy;}
            double width=right-left,height=bottom-top;
            if(width<=0||height<=0||width>4000||height>4000)throw new IOException("元素截图宽高须为 0..4000 CSS 像素");
            JsonObject clip=new JsonObject();clip.addProperty("x",left);clip.addProperty("y",top);clip.addProperty("width",width);clip.addProperty("height",height);clip.addProperty("scale",1);
            JsonObject params=new JsonObject();params.add("clip",clip);params.addProperty("captureBeyondViewport",true);
            JsonObject result=cmd("Page.captureScreenshot",params);if(!result.has("data"))throw new IOException("截图失败: 无数据");
            return Base64.getDecoder().decode(result.get("data").getAsString());
        } finally {
            JsonObject release=new JsonObject();release.addProperty("objectGroup",group);
            try{cmdInFrame(sessionId,"Runtime.releaseObjectGroup",release);}catch(IOException|RuntimeException ignored){}
        }
    }

    /** 保存原始 PNG，同时给模型返回有界图片和可执行的视觉观察。 */
    public BrowserVisual.Capture visualScreenshot(String absPath, boolean fullPage, JsonObject args) throws IOException { return locked(() -> visualScreenshotLocked(absPath, fullPage, args)); }
    private BrowserVisual.Capture visualScreenshotLocked(String absPath, boolean fullPage, JsonObject args) throws IOException {
        boolean element=args!=null&&(!text(args,"selector").isEmpty()||!text(args,"ref").isEmpty());
        byte[] bytes = element?captureElementPng(args):capturePng(fullPage);
        Path target = Paths.get(absPath);
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Files.write(target, bytes);
        BufferedImage original = BrowserVisual.decode(bytes);
        int[] viewport = cssViewport(original);
        BufferedImage shown = original;
        BrowserVisual.Observation observation = null;
        String caption = "截图已保存: " + absPath;
        boolean zoom = args != null && (args.has("x") || args.has("y") || args.has("w") || args.has("h"));
        if (zoom) {
            BrowserVisual.Observation base = requireVisual(args);
            int x = visualInt(args, "x", base.imageWidth, false), y = visualInt(args, "y", base.imageHeight, false);
            int w = visualInt(args, "w", base.imageWidth, true), h = visualInt(args, "h", base.imageHeight, true);
            if (x + w > base.imageWidth || y + h > base.imageHeight) throw new IOException("局部放大区域超出观察图片；未执行");
            JsonObject scene = visualScene();
            assertVisualScene(base, scene);
            String now = text(scene, "pageVersion");
            double cssX = base.cssX(x), cssY = base.cssY(y);
            double cssW = w * base.cssWidth / base.imageWidth, cssH = h * base.cssHeight / base.imageHeight;
            int rawX = (int) Math.floor(cssX * original.getWidth() / viewport[0]);
            int rawY = (int) Math.floor(cssY * original.getHeight() / viewport[1]);
            int rawRight = (int) Math.ceil((cssX + cssW) * original.getWidth() / viewport[0]);
            int rawBottom = (int) Math.ceil((cssY + cssH) * original.getHeight() / viewport[1]);
            shown = BrowserVisual.crop(original, rawX, rawY, rawRight - rawX, rawBottom - rawY);
            caption += "\n局部放大：原观察 " + base.id + "，CSS 区域=" + cssX + "," + cssY + " " + cssW + "x" + cssH;
            observation = visualObservation(cur(), shown, cssX, cssY, cssW, cssH, now);
            applyVisualScene(observation, scene);
        } else if (!fullPage && !element && cur() != null) {
            cur().visualObservation = null;
            JsonObject scene = visualScene();
            String pageVersion = text(scene, "pageVersion");
            if (!pageVersion.isEmpty()) {
                observation = visualObservation(cur(), shown, 0, 0, viewport[0], viewport[1], pageVersion);
                applyVisualScene(observation, scene);
            }
        } else if (cur() != null) cur().visualObservation = null;
        if(element&&cur()!=null)cur().visualObservation=null;
        shown = BrowserVisual.bounded(shown);
        if (observation != null) {
            observation.imageWidth = shown.getWidth(); observation.imageHeight = shown.getHeight();
            cur().visualObservation = observation;
            caption += "\nobservationId=" + observation.id + "；pageVersion=" + observation.pageVersion
                    + "；图像=" + shown.getWidth() + "x" + shown.getHeight()
                    + "；CSS区域=" + observation.cssX + "," + observation.cssY + " " + observation.cssWidth + "x" + observation.cssHeight
                    + "；滚动=" + observation.scrollX + "," + observation.scrollY + "；视口=" + observation.rootCssWidth + "x" + observation.rootCssHeight
                    + "。坐标动作必须带此 observationId 和 expectedVersion；局部放大后的坐标仍由本观察自动映射。";
        } else caption += "\n本次没有可执行视觉观察（全页截图、页面跳转或弹窗中）；不要据旧观察执行坐标动作。";
        return new BrowserVisual.Capture(caption, BrowserVisual.png(shown));
    }

    private BrowserVisual.Observation visualObservation(Tab tab, BufferedImage image, double x, double y,
                                                         double width, double height, String pageVersion) {
        BrowserVisual.Observation observation = new BrowserVisual.Observation();
        observation.id = "visual-" + UUID.randomUUID().toString();
        observation.targetId = tab.targetId;
        observation.pageVersion = pageVersion;
        observation.imageWidth = image.getWidth(); observation.imageHeight = image.getHeight();
        observation.cssX = x; observation.cssY = y; observation.cssWidth = width; observation.cssHeight = height;
        return observation;
    }

    private int[] cssViewport(BufferedImage image) {
        try {
            JsonObject metrics = cmd("Page.getLayoutMetrics", new JsonObject());
            JsonObject viewport = metrics.has("cssLayoutViewport") ? metrics.getAsJsonObject("cssLayoutViewport")
                    : metrics.getAsJsonObject("layoutViewport");
            int width = viewport == null ? 0 : integer(viewport, "clientWidth", 0);
            int height = viewport == null ? 0 : integer(viewport, "clientHeight", 0);
            if (width > 0 && height > 0) return new int[]{width, height};
        } catch (IOException | RuntimeException unavailable) { }
        return new int[]{image.getWidth(), image.getHeight()};
    }

    private JsonObject visualScene() {
        try { return reliability().probe("", "", false); }
        catch (IOException | RuntimeException unavailable) { return null; }
    }

    private static double sceneNumber(JsonObject scene, String key) {
        if (scene == null || !scene.has(key) || !scene.get(key).isJsonPrimitive()) return 0;
        try { return scene.get(key).getAsDouble(); } catch (RuntimeException invalid) { return Double.NaN; }
    }

    private static void applyVisualScene(BrowserVisual.Observation observation, JsonObject scene) {
        observation.scrollX = sceneNumber(scene, "scrollX"); observation.scrollY = sceneNumber(scene, "scrollY");
        observation.rootCssWidth = sceneNumber(scene, "viewportWidth");
        observation.rootCssHeight = sceneNumber(scene, "viewportHeight");
    }

    private static void assertVisualScene(BrowserVisual.Observation observation, JsonObject scene) throws IOException {
        if (scene == null || observation.pageVersion.isEmpty() || !observation.pageVersion.equals(text(scene, "pageVersion"))
                || Math.abs(observation.scrollX - sceneNumber(scene, "scrollX")) > .5
                || Math.abs(observation.scrollY - sceneNumber(scene, "scrollY")) > .5
                || Math.abs(observation.rootCssWidth - sceneNumber(scene, "viewportWidth")) > .5
                || Math.abs(observation.rootCssHeight - sceneNumber(scene, "viewportHeight")) > .5)
            throw new IOException("stale_page: 截图后的页面、滚动位置或视口已变化；未执行，请重新截图");
    }

    private BrowserVisual.Observation requireVisual(JsonObject args) throws IOException {
        if (cur() == null || cur().visualObservation == null) throw new IOException("缺少当前页签的视觉观察；先 BrowserScreenshot");
        BrowserVisual.Observation observation = cur().visualObservation;
        String id = text(args, "observationId"), expected = text(args, "expectedVersion");
        if (!observation.id.equals(id)) throw new IOException("stale_visual_observation: 观察已过期；请重新 BrowserScreenshot");
        if (expected.isEmpty() || !expected.equals(observation.pageVersion))
            throw new IOException("视觉坐标动作需要截图返回的 expectedVersion；未执行");
        return observation;
    }

    private static int visualInt(JsonObject args, String key, int limit, boolean positive) throws IOException {
        if (args == null || !args.has(key) || !args.get(key).isJsonPrimitive() || !args.get(key).getAsJsonPrimitive().isNumber())
            throw new IOException("视觉动作需要整数参数 " + key + "；未执行");
        double value = args.get(key).getAsDouble();
        if (!Double.isFinite(value) || value != Math.rint(value) || value < (positive ? 1 : 0) || value > limit)
            throw new IOException("视觉动作参数 " + key + " 超出观察范围；未执行");
        return (int) value;
    }

    /** 坐标动作执行前解析并实时复核页面版本；返回的 x/y 是主视口 CSS 坐标。 */
    public JsonObject visualTarget(JsonObject args) throws IOException { return locked(() -> visualTargetLocked(args)); }

    /** 只读返回当前作用域页签视觉观察的图像宽高 [imageWidth, imageHeight]，无观察时返回 null（供坐标兜底写前范围预检）。 */
    public int[] visualImageBounds() {
        Tab t = cur();
        BrowserVisual.Observation ob = t != null ? t.visualObservation : null;
        return ob == null ? null : new int[]{ob.imageWidth, ob.imageHeight};
    }
    private JsonObject visualTargetLocked(JsonObject args) throws IOException {
        BrowserVisual.Observation observation = requireVisual(args);
        JsonObject scene = visualScene();
        assertVisualScene(observation, scene);
        JsonObject out = new JsonObject();
        int x = visualInt(args, "x", observation.imageWidth, false), y = visualInt(args, "y", observation.imageHeight, false);
        out.addProperty("x", observation.cssX(x)); out.addProperty("y", observation.cssY(y));
        out.addProperty("observationId", observation.id); out.addProperty("pageVersion", observation.pageVersion);
        return out;
    }

    /** 坐标命中元素的危险字样与原生提交检查，和语义点击共用同一段探针。 */
    public JsonObject dangerProbeAt(double x, double y) throws IOException { return locked(() -> dangerProbeAtLocked(x, y)); }
    private JsonObject dangerProbeAtLocked(double x, double y) throws IOException {
        BrowserPolicy policy = dangerPolicy();
        String expression = "(function(){" + BrowserDom.DEEP_JS
                + "var e=deepHit(document," + x + "," + y + ");if(!e)return {executed:false,error:'no element'};"
                + "return (" + BrowserPolicy.DANGER_ON_NODE + ").call(e," + BrowserReliability.js(policy.textsJson())
                + "," + BrowserReliability.js(policy.selectorsJson()) + ");})()";
        return BrowserReliability.object(inspect(expression));
    }

    public JsonObject visualAction(String action, JsonObject args) throws IOException { return locked(() -> visualActionLocked(action, args)); }
    private JsonObject visualActionLocked(String action, JsonObject args) throws IOException {
        BrowserVisual.Observation observation = requireVisual(args);
        JsonObject target = visualTarget(args);
        BrowserAgentActionHub.Action cursorWas = cursorBegin(action);
        reliability().beginUncertain(action);
        boolean verified = false;
        try {
            if ("xy_drag".equals(action)) {
                int x2 = visualInt(args, "x2", observation.imageWidth, false), y2 = visualInt(args, "y2", observation.imageHeight, false);
                dragVisual(target.get("x").getAsDouble(), target.get("y").getAsDouble(), observation.cssX(x2), observation.cssY(y2));
            } else if ("xy_scroll".equals(action)) {
                JsonObject wheel = new JsonObject();
                wheel.addProperty("type", "mouseWheel"); wheel.add("x", target.get("x")); wheel.add("y", target.get("y"));
                wheel.addProperty("deltaX", Math.max(-10000, Math.min(10000, integer(args, "deltaX", 0))));
                wheel.addProperty("deltaY", Math.max(-10000, Math.min(10000, integer(args, "deltaY", 600))));
                cmd("Input.dispatchMouseEvent", wheel);
                cursorAction.get().scroll(target.get("x").getAsDouble(), target.get("y").getAsDouble(), BrowserAgentActionEvent.PLAN_POINT,
                        wheel.get("deltaX").getAsDouble(), wheel.get("deltaY").getAsDouble());
            } else {
                String button = "xy_rightclick".equals(action) ? "right" : "left";
                int count = "xy_doubleclick".equals(action) ? 2 : 1;
                clickVisual(target.get("x").getAsDouble(), target.get("y").getAsDouble(), button, count);
            }
            JsonObject out = target.deepCopy(); out.addProperty("action", action); out.addProperty("input", "native");
            String receipt = text(args, "receiptSelector");
            if (!receipt.isEmpty() && !"xy_scroll".equals(action) && !"xy_drag".equals(action)) {
                JsonObject observed = receiptWait(args, receipt, integer(args, "timeoutMs", 10000));
                if (!BrowserReliability.matches(observed, text(args, "receiptText"))) throw new IOException("视觉动作回执不匹配");
                out.add("receipt", observed); out.addProperty("status", "passed"); verified = true;
            } else {
                out.addProperty("status", "executed_unverified");
                out.addProperty("hint", "输入事件已发送，但未证明业务结果；重新截图或指定 receiptSelector 核对，不要重复动作");
            }
            reliability().finishUncertain(); cur().visualObservation = null;
            markFocusStale();
            String hudAction = "xy_scroll".equals(action) ? "scroll" : "xy_drag".equals(action) ? "drag" : "click";
            broadcastActivity(BrowserActivity.point(hudAction, "坐标", target.get("x").getAsDouble(), target.get("y").getAsDouble(), currentTabId()));
            if (verified) reliability().addReceipt(out);
            cursorAction.get().result(verified, false, verified ? CURSOR_VERIFIED : CURSOR_UNVERIFIED);
            return out;
        } catch (IOException | RuntimeException e) {
            reliability().failedUncertain("视觉动作已尝试发送，结果不确定，禁止自动重放: " + e.getMessage());
            cursorPending(CURSOR_UNCERTAIN);
            throw e;
        } finally {
            cursorEnd(cursorWas);
        }
    }

    private void clickVisual(double x, double y, String button, int count) throws IOException {
        noteCursorCss(x, y);
        cursorAction.get().aim(x, y, BrowserAgentActionEvent.PLAN_POINT);
        mouseMove(cur().sessionId, x, y);
        for (int i = 1; i <= count; i++) {
            JsonObject press = new JsonObject(); press.addProperty("type", "mousePressed");
            press.addProperty("x", x); press.addProperty("y", y); press.addProperty("button", button); press.addProperty("clickCount", i);
            cmd("Input.dispatchMouseEvent", press);
            cursorAction.get().press(x, y);
            JsonObject release = press.deepCopy(); release.addProperty("type", "mouseReleased");
            cmd("Input.dispatchMouseEvent", release);
            cursorAction.get().release(x, y);
        }
    }

    private void dragVisual(double x1, double y1, double x2, double y2) throws IOException {
        cursorAction.get().aim(x1, y1, BrowserAgentActionEvent.PLAN_POINT);
        mouseMove(cur().sessionId, x1, y1);
        JsonObject press = new JsonObject(); press.addProperty("type", "mousePressed");
        press.addProperty("x", x1); press.addProperty("y", y1); press.addProperty("button", "left"); press.addProperty("clickCount", 1);
        cmd("Input.dispatchMouseEvent", press);
        cursorAction.get().press(x1, y1);
        for (int i = 1; i <= 12; i++) {
            double sx = x1 + (x2 - x1) * i / 12, sy = y1 + (y2 - y1) * i / 12;
            mouseMove(cur().sessionId, sx, sy);
            cursorAction.get().aim(sx, sy, BrowserAgentActionEvent.PLAN_POINT);   // 拖动跟着真实的采样点走
        }
        JsonObject release = press.deepCopy(); release.addProperty("type", "mouseReleased"); release.addProperty("x", x2); release.addProperty("y", y2);
        cmd("Input.dispatchMouseEvent", release);
        cursorAction.get().release(x2, y2);
    }

    public String debugNetwork(int limit) { return debugNetwork(limit,"",0,false); }
    /** O(N) 关联请求、响应与失败事件；默认只取最新 limit 条。 */
    public String debugNetwork(int limit,String urlContains,int statusMin,boolean failedOnly) {
        List<JsonObject> sent=eventData("Network.requestWillBeSent");
        Map<String,JsonObject> responses=new HashMap<String,JsonObject>(),failures=new HashMap<String,JsonObject>();
        for(JsonObject e:eventData("Network.responseReceived"))responses.put(value(e,"requestId"),e);
        for(JsonObject e:eventData("Network.loadingFailed"))failures.put(value(e,"requestId"),e);
        List<String> rows=new ArrayList<String>();
        for(JsonObject e:sent) {
            String id=value(e,"requestId");JsonObject request=e.getAsJsonObject("request");
            if(request==null)continue;
            String url=value(request,"url");if(!urlContains.isEmpty()&&!url.contains(urlContains))continue;
            JsonObject response=responses.get(id),failure=failures.get(id);int status=-1;
            if(response!=null&&response.has("response"))status=integer(response.getAsJsonObject("response"),"status",-1);
            if(statusMin>0&&status<statusMin)continue;
            if(failedOnly&&failure==null&&status<400)continue;
            double started=e.has("timestamp")?e.get("timestamp").getAsDouble():0;
            double ended=response!=null&&response.has("timestamp")?response.get("timestamp").getAsDouble():0;
            String tail=failure!=null?" → FAILED "+truncate(value(failure,"errorText"),160):status>=0?" → "+status:" → pending";
            if(started>0&&ended>0)tail+=", "+Math.round((ended-started)*1000)+"ms";
            rows.add(value(request,"method")+" "+truncate(url,120)+tail+" [requestId="+id+"]");
        }
        StringBuilder out=new StringBuilder();
        int from=Math.max(0,rows.size()-Math.max(1,Math.min(500,limit)));
        for(int i=from;i<rows.size();i++) {
            if(out.length()+rows.get(i).length()+2>20000){out.append("... 输出过长已截断\n");break;}
            out.append(rows.get(i)).append('\n');
        }
        return out.length()==0?"暂无匹配的网络记录(需先打开页面)":out.toString();
    }

    /** 只读获取已记录请求的响应正文；二进制正文不转码回显。 */
    public String responseBody(String requestId, int maxChars) throws IOException { return locked(() -> responseBodyLocked(requestId, maxChars)); }
    private String responseBodyLocked(String requestId, int maxChars) throws IOException {
        if(requestId==null||requestId.trim().isEmpty())throw new IOException("response_body 需要 requestId");
        ensureConnected();enableDomains();
        String where=cur()==null?"":tabUrl(cur());if(!where.isEmpty())checkSitePolicy(where);
        String id=requestId.trim();boolean recorded=false;
        for(JsonObject event:eventData("Network.requestWillBeSent")) {
            if(!id.equals(value(event,"requestId")))continue;
            JsonObject request=event.getAsJsonObject("request");String requestUrl=request==null?"":value(request,"url");
            if(requestUrl.isEmpty())continue;
            recorded=true;checkSitePolicy(requestUrl);
        }
        if(policy.restricted()&&!recorded)throw new IOException("response_body 找不到该 requestId 的请求 URL 记录，站点策略下拒绝读取");
        JsonObject params=new JsonObject();params.addProperty("requestId",id);
        JsonObject result=cmd("Network.getResponseBody",params);
        JsonObject out=new JsonObject();out.addProperty("requestId",requestId.trim());
        boolean base64=result.has("base64Encoded")&&result.get("base64Encoded").getAsBoolean();out.addProperty("base64Encoded",base64);
        if(base64){out.addProperty("bodyOmitted",true);out.addProperty("reason","base64 二进制正文不回显");return out.toString();}
        String body=com.minion.core.diagnostics.SecretRedactor.redact(value(result,"body"))
                .replaceAll("(?im)(cookie|authorization)\\s*:\\s*[^\\r\\n]*","$1: <redacted>");
        int bound=Math.max(256,Math.min(16000,maxChars));boolean truncated=body.length()>bound;
        if(truncated){int end=bound;if(Character.isHighSurrogate(body.charAt(end-1)))end--;body=body.substring(0,end);}
        out.addProperty("body",body);out.addProperty("truncated",truncated);out.addProperty("maxChars",bound);return out.toString();
    }

    /** console 与未捕获异常按事件顺序合并；RemoteObject 缺 value 时保留可读描述。 */
    public String debugConsole(int limit) {
        List<String> rows=new ArrayList<String>();
        for(JsonObject raw:client.events(tabSession(), "Runtime.")) {
            String method=value(raw,"method");JsonObject e=raw.has("params")?raw.getAsJsonObject("params"):raw;
            if("Runtime.exceptionThrown".equals(method)) {
                JsonObject detail=e.has("exceptionDetails")?e.getAsJsonObject("exceptionDetails"):new JsonObject();
                String description=value(detail,"text");JsonObject exception=detail.getAsJsonObject("exception");
                String remote=remoteValue(exception);if(!remote.isEmpty())description+=(description.isEmpty()?"":" ")+remote;
                rows.add("[EXCEPTION] "+description);continue;
            }
            if(!"Runtime.consoleAPICalled".equals(method))continue;
            String type=value(e,"type");StringBuilder args=new StringBuilder();
            if(e.has("args")&&e.get("args").isJsonArray())for(JsonElement item:e.getAsJsonArray("args")) {
                if(item.isJsonObject())args.append(remoteValue(item.getAsJsonObject())).append(' ');
            }
            rows.add(("error".equals(type)?"[ERROR] ":"["+type+"] ")+args);
        }
        StringBuilder out=new StringBuilder();int from=Math.max(0,rows.size()-Math.max(1,limit));
        for(int i=from;i<rows.size();i++)out.append(rows.get(i)).append('\n');
        return out.length()==0?"暂无 console 日志":out.toString();
    }
    private static String remoteValue(JsonObject object) {
        if(object==null)return "";
        if(object.has("value"))return String.valueOf(object.get("value"));
        if(object.has("description"))return value(object,"description");
        return value(object,"unserializableValue");
    }

    /** evaluate 异常时附带的 console 错误摘要 */
    private String consoleErrors(int n) {
        List<JsonObject> logs = eventData("Runtime.consoleAPICalled");
        StringBuilder sb = new StringBuilder();
        int from = Math.max(0, logs.size() - n);
        for (int i = from; i < logs.size(); i++) {
            JsonObject e = logs.get(i);
            if (!"error".equals(e.get("type").getAsString())) continue;
            JsonElement argsArr = e.get("args");
            if (argsArr != null && argsArr.isJsonArray()) {
                for (JsonElement a : argsArr.getAsJsonArray()) {
                    JsonObject o = a.getAsJsonObject();
                    sb.append(' ').append(remoteValue(o));
                }
            }
        }
        return sb.length() == 0 ? "" : "\n最近 console 错误:" + sb;
    }

    /** 当前页面信息:标题 + URL(已连接时实时查询;未连接提示先 open)。页面停在弹窗上时末尾多一行弹窗的 type / message（内网浏览器方案 BR3）；
     *  站点策略拒绝了这个页面、或者清单写错了的时候末尾多一行原因（BR8——status 不受策略限制，模型 / 用户靠它知道为什么动作都不执行）；
     *  当前页签按地址看着是登录页时也多一行（BR9） */
    public String pageInfo() {
        Tab tab = cur();
        if (!client.isConnected() || tab == null) {
            return "当前页面: (未打开,可用 action=open 打开)";
        }
        String info = null;
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", "document.title + ' | ' + location.href");
            params.addProperty("returnByValue", true);
            JsonObject r = client.command(tab.sessionId, "Runtime.evaluate", params);
            if (r.has("result") && r.getAsJsonObject("result").has("value")) {
                info = "当前页面: " + r.getAsJsonObject("result").get("value").getAsString();
            }
        } catch (IOException ignored) { }
        if (info == null) info = "当前页面: " + (curUrl().isEmpty() ? "(未知)" : curUrl());
        JsonObject dialog = pendingDialogOf(tab);
        if (dialog != null) info += "\n页面停在弹窗上（别的操作都做不了）: " + value(dialog, "type") + " " + value(dialog, "message") + "；用 BrowserAction dialog_accept / dialog_dismiss 处理";
        String refused = policyRefusal();
        if (refused != null) info += "\n站点策略拒绝：" + refused;
        if (!policy.problem().isEmpty()) info += "\n站点策略配置有误（按全部拒绝处理）：" + policy.problem();
        // 当前页面属于哪个站点档案（内网浏览器方案 BR15）：说一句名字和备注，不要点的字样列出来；完整的档案用 BrowserAction site_get
        BrowserSite site = currentSite();
        if (site != null) {
            info += "\n站点档案: " + site.title() + (site.notes.trim().isEmpty() ? "" : "—— " + site.briefNotes(300));
            if (!site.denyClickText.isEmpty()) info += "\n  不要点: " + String.join("、", site.denyClickText) + "（这个站点的规矩，点了要用户确认）";
        }
        // 当前页签按地址看着是登录页（内网浏览器方案 BR9）：说一句，模型 / 用户知道接下来该由人登录
        String loginPage = BrowserLogin.loginPageReason(!tab.url.isEmpty() ? tab.url : curUrl());
        if (loginPage != null) info += "\n需要登录：当前在登录页（" + loginPage + "）；由用户在这个 Chrome 里手工登录，之后 BrowserAction resume（resumeToken + 登录成功后才有的锚点 selector）";
        return info;
    }

    /** 当前页面的标题（document.title）；没连接、没页面、取不到 = 空串。新建站点档案时名字的默认值用（内网浏览器方案 BR15） */
    public String currentPageTitle() { return locked(() -> currentPageTitleLocked()); }
    private String currentPageTitleLocked() {
        Tab tab = cur();
        if (!client.isConnected() || tab == null) return "";
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", "document.title");
            params.addProperty("returnByValue", true);
            JsonObject r = client.command(tab.sessionId, "Runtime.evaluate", params);
            if (r.has("result") && r.getAsJsonObject("result").has("value") && r.getAsJsonObject("result").get("value").isJsonPrimitive())
                return r.getAsJsonObject("result").get("value").getAsString();
        } catch (IOException | RuntimeException ignored) { }
        return "";
    }

    /** 等到 performance 资源数稳定一段时间，适配 SPA/Ajax 页面。 */
    public String waitForNetworkIdle(int timeoutMs, int idleMs) throws IOException { return locked(() -> waitForNetworkIdleLocked(timeoutMs, idleMs)); }
    private String waitForNetworkIdleLocked(int timeoutMs, int idleMs) throws IOException {
        assertAutomaticAllowed();ensureConnected(); enableDomains();
        long end=BrowserReliability.deadline(timeoutMs),stableAt=System.nanoTime(),previous=-1;
        do {
            checkWait(false);
            int active=client.inflightCount(cur()==null?null:cur().sessionId);
            long cursor=client.networkActivitySequence();
            if(active>0||cursor!=previous){stableAt=System.nanoTime();previous=cursor;}
            String ready=inspect("document.readyState");
            if(active==0&&("\"complete\"".equals(ready)||"complete".equals(ready))&&System.nanoTime()-stableAt>=Math.max(200,Math.min(idleMs,5000))*1000000L)
                return "观察窗口内无在途请求（不证明业务数据/未来请求完成）";
            ArtifactVerifier.pause(100);
        }while(System.nanoTime()<end);
        throw new IOException("等待网络空闲超时，未证明页面完成");
    }

    /** 使用 CDP 为 file input 设置本机文件，绕过脚本无法写入 input.files 的浏览器限制。 */
    public String upload(String selector, List<String> files) throws IOException { return locked(() -> uploadLocked(selector, files)); }
    private String uploadLocked(String selector, List<String> files) throws IOException {
        assertAutomaticAllowed();
        return uploadUnchecked(selector, "", files);
    }

    /** selector 在顶层文档里找；给了 frameSelector 就在那个 frame 的文档里找（同源 frame，跨域报错不回退顶层）。 */
    String uploadUnchecked(String selector, String frame, List<String> files) throws IOException { return locked(() -> uploadUncheckedLocked(selector, frame, files)); }
    private String uploadUncheckedLocked(String selector, String frame, List<String> files) throws IOException {
        ensureConnected();
        // 顶层和 frame 都走页面脚本里的 deepQueryAll：DOM.querySelectorAll 不穿透开放 shadowRoot
        String objectId = nodeInFrame(frame, selector);
        setFiles(cur().sessionId, 0, 0, objectId, files);
        return "已选择 " + files.size() + " 个文件（尚未验证上传成功，必须核对服务端页面回执）";
    }

    /** 在 frameSelector 指向的文档里按选择器取唯一节点，返回它的远程对象 id；匹配不唯一/不是同源 frame 都报错 */
    private String nodeInFrame(String frame, String selector) throws IOException { return nodeInFrame(frame,selector,"上传控件"); }
    private String nodeInFrame(String frame, String selector,String label) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("expression", "(function(){" + BrowserReliability.documentScript(frame)
                + "var list=deepQueryAll(d," + BrowserReliability.js(selector) + ");if(list.length!==1)throw Error('"+label+"必须唯一匹配');return list[0];})()");
        JsonObject r = cmd("Runtime.evaluate", params);
        if (r.has("exceptionDetails")) {
            JsonObject detail = r.getAsJsonObject("exceptionDetails");
            String reason = value(detail.getAsJsonObject("exception"), "description");
            throw new IOException("frame 内取不到"+label+": " + (reason.isEmpty() ? value(detail, "text") : reason));
        }
        String objectId = r.has("result") ? value(r.getAsJsonObject("result"), "objectId") : "";
        if (objectId.isEmpty()) throw new IOException("frame 内取不到"+label+": " + selector);
        return objectId;
    }

    /** DOM.setFileInputFiles：节点标识（nodeId / backendNodeId / objectId）只在拿到它的那条会话里有意义，会话必须跟节点走 */
    private void setFiles(String sessionId, int nodeId, int backendNodeId, String objectId, List<String> files) throws IOException {
        JsonObject params = new JsonObject();
        if (nodeId > 0) params.addProperty("nodeId", nodeId);
        if (backendNodeId > 0) params.addProperty("backendNodeId", backendNodeId);
        if (objectId != null && !objectId.isEmpty()) params.addProperty("objectId", objectId);
        JsonArray paths = new JsonArray(); for (String file : files) paths.add(file);
        params.add("files", paths);
        cmdInFrame(sessionId, "DOM.setFileInputFiles", params);
    }

    public String configureDownloads(String path) throws IOException { return locked(() -> configureDownloadsLocked(path)); }
    private String configureDownloadsLocked(String path) throws IOException {
        assertAutomaticAllowed();
        ensureConnected();JsonObject p=new JsonObject();p.addProperty("behavior","allow");p.addProperty("downloadPath",path);p.addProperty("eventsEnabled",true);
        try{browserCommand("Browser.setDownloadBehavior",p);}catch(IOException e){cmd("Page.setDownloadBehavior",p);}
        synchronized (downloadLock) {
        downloadDirectory = Paths.get(path).toAbsolutePath().normalize(); downloadCursor = client.eventCursor();
        existingDownloads.clear();
        // W13：上一轮还没记终态的下载，之后的事件不再覆盖它们——记成“状态不明”，不猜它完成还是没完成
        for (TrackedDownload tracked : trackedDownloads.values())
            if (tracked.ticket != null && !tracked.done) downloadLedger.update(tracked.ticket,
                    com.minion.core.tools.BackgroundWorkLedger.UNKNOWN,null,"下载目录已重新配置，之后的下载事件不再覆盖它；是否完成未核验");
        trackedDownloads.clear();
        try(java.nio.file.DirectoryStream<Path> files=Files.newDirectoryStream(downloadDirectory)){
            for(Path file:files){if(existingDownloads.size()>=10000)throw new IOException("下载目录文件过多，请使用新的独立目录");if(Files.isRegularFile(file))existingDownloads.put(file.toAbsolutePath().normalize(),Files.size(file)+"|"+Files.getLastModifiedTime(file).toMillis());}
        }
        return "下载目录已配置（不表示已下载）: "+path+"；完成需download_status校验CDP completed、真实稳定文件与SHA-256；旧Chrome无下载事件时为unknown";
        }
    }

    /** 页签清单：一行一个页签「id  标题  地址」；由某个页签打开的新窗口在行尾多一段「opener=<打开它的页签>」（内网浏览器方案 BR4） */
    /**
     * 页签清单的结构化版本（右侧「浏览器」面板的下拉框用，内网浏览器方案 BR13）：每项 {targetId, title, url}，顺序同 /json。
     * 只问调试端点的 HTTP 接口，不碰页面；端口不可用时抛 IOException。
     */
    public List<String[]> tabSummaries() throws IOException { return locked(() -> tabSummariesLocked()); }
    private List<String[]> tabSummariesLocked() throws IOException {
        List<String[]> out = new ArrayList<String[]>();
        for (JsonElement e : JsonParser.parseString(launcher.pagesJson()).getAsJsonArray()) {
            JsonObject p = e.getAsJsonObject();
            if (!"page".equals(value(p, "type"))) continue;
            out.add(new String[]{value(p, "id"), value(p, "title"), value(p, "url")});
        }
        return out;
    }

    public String tabs() throws IOException { return locked(() -> tabsLocked()); }
    private String tabsLocked() throws IOException {
        JsonArray listed=JsonParser.parseString(launcher.pagesJson()).getAsJsonArray();StringBuilder out=new StringBuilder();
        for(JsonElement e:listed){JsonObject p=e.getAsJsonObject();if(!"page".equals(value(p,"type")))continue;
            out.append(value(p,"id")).append("  ").append(value(p,"title")).append("  ").append(value(p,"url"));
            SeenPage seen=pages.get(value(p,"id"));
            String opener=seen==null?"":value(seen.info,"openerId");
            if(!opener.isEmpty())out.append("  opener=").append(opener);
            if(cfg().multiWindowEnabled){
                // 清单里有、对照表里还没有的 = 不是模型建的（用户自己开的窗口，或者别的会话建的）：只登记，不认领
                if(windows.ofTarget(value(p,"id"))==null)windows.register("",value(p,"id"),safe(leases.ownerOf(value(p,"id"))),"",false,true);
                String wid=windowIdLocked(value(p,"id"));if(!wid.isEmpty())out.append("  window=").append(wid);}
            // 配了站点策略时标出不能操作的页签：模型挑页签的时候就知道哪个切不过去（内网浏览器方案 BR8）
            if(policy.restricted()&&!policy.check(value(p,"url")).allowed)out.append("  站点策略拒绝");
            out.append('\n');}
        return out.length()==0?"没有标签页":out.toString().trim();
    }

    // ==================== 新窗口 / popup 跟踪（内网浏览器方案 BR4，2026-12-15） ====================

    /** 一次点击开始之前记下的几样，点击之后据此判断「开没开新窗口、有没有 window.open 被拦」 */
    static final class PopupWatch {
        final long since = System.currentTimeMillis();
        /** 页面上的 window.open 观察器里已经有几条；-1 = 观察器装不上（这个页面就没法知道有没有被拦） */
        int observed = -1;
    }

    /** 点击之前调（只对 click）：记下时间，并在页面的顶层文档里装 window.open 观察器 */
    PopupWatch beforeClick(Tab tab) {
        PopupWatch w = new PopupWatch();
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", POPUP_OBSERVER);
            params.addProperty("returnByValue", true);
            w.observed = integer(cmd(tab, "Runtime.evaluate", params).getAsJsonObject("result"), "value", -1);
        } catch (IOException | RuntimeException notInstallable) { w.observed = -1; }
        return w;
    }

    /**
     * 点击之后调：结果里挂上这次点击打开的新页签（newTab）和被浏览器拦下的 window.open（popupBlocked）。
     * 新页签一般在点击的当下就开，这里只再有上限地等一小会儿；定时器里更晚才开的，挂到这个页签之后的 status 上。
     *
     * @param nativeInput 这一下是不是原生输入（false = 脚本点击，本身就带不动新窗口，提示语不一样）
     */
    JsonObject notePopups(Tab tab, PopupWatch w, JsonObject out, boolean nativeInput) {
        JsonArray opened = new JsonArray();
        long end = System.currentTimeMillis() + POPUP_WAIT_MS;
        do {
            opened = popupsOpenedBy(tab, w.since);
            // 新页签刚建出来时地址还是空的，随后才有：有上限地等它把地址补上
            boolean settled = opened.size() > 0 && !value(opened.get(0).getAsJsonObject(), "url").isEmpty();
            if (settled || System.currentTimeMillis() >= end) break;
            try { ArtifactVerifier.pause(20); } catch (IOException interrupted) { break; }   // 等待被打断就不等了：动作本身已经做完
        } while (true);
        if (opened.size() > 0) {
            out.add("newTab", opened.get(0));
            if (opened.size() > 1) out.addProperty("moreNewTabs", opened.size() - 1);
            boolean closed = opened.get(0).getAsJsonObject().get("closed") != null && opened.get(0).getAsJsonObject().get("closed").getAsBoolean();
            out.addProperty("hint", closed
                    ? "这次点击打开的新页签已经自己关掉了（newTab.closed=true）。内容没留下就不用跟；要用 click 的 follow=true 才能在它开着的时候跟过去"
                    : "这次点击打开了新页签（newTab）。要操作它：switch_tab 传 targetId 或 opener=" + tab.targetId
                      + "；click 带 follow=true 可以直接跟过去。不跟就还留在这个页签");
            markPopupsReported(tab);
        }
        JsonArray blocked = blockedOpens(tab, w);
        if (blocked.size() > 0) {
            out.add("popupBlocked", blocked);
            out.addProperty("popupHint", nativeInput
                    ? "页面调用 window.open 被浏览器拦下了（一次用户手势只放行一个弹窗）。需要那个页面就用 new_tab 直接打开它的地址"
                    : "页面调用 window.open 被浏览器拦下了：选择器 click 是脚本点击，没有用户手势。改用 ax_snapshot + ax_click（原生点击），或用 new_tab 直接打开它的地址");
        }
        return out;
    }

    /**
     * 这个页签打开的、born 不早于 since、还没报告过的新页签（刚开就关了的也算，带 closed=true）。
     * 带 openerId 的是确定的；没带 openerId（noopener）但窗口里只新开了这一个，也算它，标 inferred
     */
    private JsonArray popupsOpenedBy(Tab tab, long since) {
        Long upTo;
        synchronized (popupsReportedUpTo) { upTo = popupsReportedUpTo.get(tab.targetId); }
        long reportedUpTo = upTo == null ? Long.MIN_VALUE : upTo;
        String bestId = "", onlyId = "";
        SeenPage best = null, onlyFresh = null;
        int fresh = 0;
        for (Map.Entry<String, SeenPage> e : pages.entrySet()) {
            SeenPage p = e.getValue();
            if (p.born < since || p.born <= reportedUpTo || e.getKey().equals(tab.targetId)) continue;
            fresh++;
            if (tab.targetId.equals(value(p.info, "openerId"))) {
                if (best == null || p.born < best.born) { best = p; bestId = e.getKey(); }
            } else if (onlyFresh == null) { onlyFresh = p; onlyId = e.getKey(); }
        }
        JsonArray out = new JsonArray();
        if (best != null) out.add(popupSummary(bestId, best));
        else if (fresh == 1 && onlyFresh != null) { JsonObject inferred = popupSummary(onlyId, onlyFresh); inferred.addProperty("inferred", true); out.add(inferred); }
        return out;
    }

    private JsonObject popupSummary(String targetId, SeenPage p) {
        JsonObject out = new JsonObject();
        out.addProperty("targetId", targetId);
        out.addProperty("url", value(p.info, "url"));
        out.addProperty("title", value(p.info, "title"));
        String opener = value(p.info, "openerId");
        if (!opener.isEmpty()) out.addProperty("openerId", opener);
        if (p.closed) out.addProperty("closed", true);
        return out;
    }

    private void markPopupsReported(Tab tab) {
        long now = System.currentTimeMillis();
        synchronized (popupsReportedUpTo) {
            Long upTo = popupsReportedUpTo.get(tab.targetId);
            if (upTo == null || now > upTo) popupsReportedUpTo.put(tab.targetId, now);
        }
    }

    /** 当前页签打开的、还开着、还没报告过的新窗口（上一次动作之后更晚才开的，比如定时器里的 window.open）；给 status 用 */
    public JsonArray pendingPopups() { return locked(() -> pendingPopupsLocked()); }
    private JsonArray pendingPopupsLocked() {
        JsonArray out = new JsonArray();
        if (cur() == null || cur().targetId.isEmpty()) return out;
        Long upTo;
        synchronized (popupsReportedUpTo) { upTo = popupsReportedUpTo.get(cur().targetId); }
        long reportedUpTo = upTo == null ? Long.MIN_VALUE : upTo;
        for (Map.Entry<String, SeenPage> e : pages.entrySet()) {
            SeenPage p = e.getValue();
            if (p.closed || p.born <= reportedUpTo || !cur().targetId.equals(value(p.info, "openerId"))) continue;
            // 新页签刚建出来时地址还是空的（Target.targetCreated），随后 targetInfoChanged 才补上：地址没到先不报——
            // 这里只补报一次，不能拿一个空地址把这一次用掉（真浏览器上 BrowserPopupTest 曾因此偶发失败，2026-12-18）
            if (value(p.info, "url").isEmpty()) continue;
            out.add(popupSummary(e.getKey(), p));
        }
        if (out.size() > 0) markPopupsReported(cur());
        return out;
    }

    /** 观察器里这次点击之后新增的「没开成」的 window.open */
    private JsonArray blockedOpens(Tab tab, PopupWatch w) {
        JsonArray out = new JsonArray();
        if (w.observed < 0) return out;
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", "(function(){try{return window.__minionOpenLog?window.__minionOpenLog.slice(" + w.observed + "):[];}catch(e){return [];}})()");
            params.addProperty("returnByValue", true);
            JsonElement seen = cmd(tab, "Runtime.evaluate", params).getAsJsonObject("result").get("value");
            if (seen != null && seen.isJsonArray())
                for (JsonElement e : seen.getAsJsonArray()) {
                    if (!e.isJsonObject() || !e.getAsJsonObject().has("opened") || e.getAsJsonObject().get("opened").getAsBoolean()) continue;
                    JsonObject call = new JsonObject();
                    call.addProperty("url", value(e.getAsJsonObject(), "url"));
                    out.add(call);
                }
        } catch (IOException | RuntimeException unreadable) { /* 读不到就不报拦截，不影响动作结果 */ }
        return out;
    }

    /** 给选择器路径（BrowserReliability.act）用的两个入口：都作用在会话当前页签上 */
    PopupWatch beforeClick() { return cur() == null ? null : beforeClick(cur()); }

    /** 当前页签的 targetId（直连的老路径上是空串） */
    /**
     * 这次调用落在哪个页签上；直连的老路径上是空串。只读，不拿页签的锁。在调用里面是调用自己的页签；
     * 不带句柄的用法在同一条线程上跟着上一次的页签走（{@link #threadTab}）；其余是共用的默认页签
     */
    public String currentTabId() {
        Tab followed = callScope.get() == null ? followedTab() : null;
        if (followed != null) return followed.targetId;
        return cur() == null ? "" : cur().targetId;
    }

    /**
     * 闭环只读回读：按 ref 在最新快照里找到 backendNodeId，在其原 frame 会话上做只读属性探针（不回写、不点按）。
     * 密码框只回非空布尔与长度，绝不回传密码明文；节点已被替换找不到时回 found=false 由调用方降级判断。
     */
    JsonObject readbackRefNode(String ref) throws IOException { return locked(() -> readbackRefNodeLocked(ref)); }
    private JsonObject readbackRefNodeLocked(String ref) throws IOException {
        Tab tab = cur();
        JsonObject out = new JsonObject();
        AccessibilitySnapshot snapshot = tab == null ? null : tab.accessibilitySnapshot;
        AccessibilitySnapshot.Ref target = snapshot == null ? null : snapshot.resolve(ref);
        if (target == null || target.backendNodeId == null) { out.addProperty("found", false); return out; }
        String objectGroup = "minion-rb-" + UUID.randomUUID();
        String frameSession = target.sessionFor(tab.sessionId);
        try {
            String objectId = resolveAxObject(target, objectGroup, frameSession);
            String fn = "function(){var e=this;if(!e||!e.isConnected)return {found:false};"
                    + "var it=e.tagName==='INPUT'?String(e.type||'').toLowerCase():'';var pw=it==='password';"
                    + "var ce=!!e.isContentEditable;var v=pw?(e.value?'***':''):(ce?String(e.textContent||''):String(e.value==null?'':e.value));"
                    + "return {found:true,password:pw,tag:String(e.tagName||''),type:it,value:v,"
                    + "valueLength:(ce?String(e.textContent||'').length:String(e.value==null?'':e.value).length),"
                    + "nonEmpty:v.length>0,checked:typeof e.checked==='boolean'?e.checked:null,"
                    + "text:String(e.innerText||e.textContent||'').slice(0,800),disabled:!!(e.disabled||e.getAttribute('aria-disabled')==='true'),url:e.ownerDocument.location.href};}";
            JsonObject r = callOn(objectGroup, frameSession, objectId, fn);
            r.addProperty("ref", target.ref);
            r.addProperty("frameRef", target.frameRef);
            r.addProperty("role", target.role == null ? "" : target.role);
            return r;
        } finally {
            release(objectGroup, frameSession);
            release(objectGroup, tab.sessionId);
        }
    }

    /**
     * 受控重新观察（只重观察定位，不执行动作）：重新拉一份 ax_snapshot，在相同 frame 内按 role+name 找未禁用候选。
     * 只有候选恰好 1 个且未禁用才回 ok=true 与新 ref/expectedVersion；0 个、多个或禁用都回 ok=false 与 candidateCount。
     */
    JsonObject reobserveRef(String ref) throws IOException { return locked(() -> reobserveRefLocked(ref)); }
    private JsonObject reobserveRefLocked(String ref) throws IOException {
        JsonObject out = new JsonObject();
        Tab tab = cur();
        AccessibilitySnapshot old = tab == null ? null : tab.accessibilitySnapshot;
        AccessibilitySnapshot.Ref original = old == null ? null : old.resolve(ref);
        if (original == null) {
            out.addProperty("ok", false); out.addProperty("candidateCount", 0);
            out.addProperty("reason", "原引用不在当前快照中，无法确认原 role/name 语义");
            return out;
        }
        assertAutomaticAllowed();
        String policyProblem = policyRefusal();
        if (policyProblem != null && !policyProblem.isEmpty()) {
            out.addProperty("ok", false); out.addProperty("candidateCount", 0);
            out.addProperty("reason", "站点策略拒绝当前页面：" + policyProblem);
            return out;
        }
        accessibilitySnapshot(false);
        AccessibilitySnapshot fresh = tab.accessibilitySnapshot;
        List<AccessibilitySnapshot.Ref> candidates = new ArrayList<AccessibilitySnapshot.Ref>();
        String expectedRole = original.role == null ? "" : original.role.trim();
        String expectedName = original.name == null ? "" : original.name.trim();
        for (AccessibilitySnapshot.Ref r : fresh.refs()) {
            String role = r.role == null ? "" : r.role.trim();
            String name = r.name == null ? "" : r.name.trim();
            boolean sameFrame = (original.frameId != null && !original.frameId.isEmpty() && original.frameId.equals(r.frameId))
                    || (original.frameRef != null && original.frameRef.equals(r.frameRef));
            if (sameFrame && role.equalsIgnoreCase(expectedRole) && name.equals(expectedName)) candidates.add(r);
        }
        out.addProperty("candidateCount", candidates.size());
        out.addProperty("role", original.role == null ? "" : original.role);
        out.addProperty("name", expectedName);
        if (candidates.size() != 1) {
            out.addProperty("ok", false);
            out.addProperty("reason", "重观察后同 frame 同名候选数为 " + candidates.size() + "（要求恰好 1 个）");
            return out;
        }
        AccessibilitySnapshot.Ref picked = candidates.get(0);
        if (picked.disabled) {
            out.addProperty("ok", false);
            out.addProperty("reason", "重观察后唯一目标处于 disabled 状态");
            return out;
        }
        out.addProperty("ok", true);
        out.addProperty("ref", picked.ref);
        out.addProperty("frame", picked.frameRef == null ? "" : picked.frameRef);
        out.addProperty("expectedVersion", "ax-" + fresh.version());
        out.addProperty("observationEpoch", observationEpoch.get());
        return out;
    }

    void notePopups(PopupWatch w, JsonObject out, boolean nativeInput) {
        if (w != null && cur() != null) notePopups(cur(), w, out, nativeInput);
    }

    /**
     * 选择器点中的东西会不会在新窗口打开（链接 / 表单的 target=_blank）：会的话返回它的地址，不会返回空串。
     * 选择器 click 是脚本点击，这类链接点了也不会有反应（本机 Chrome 159 实测），所以要提前拦下来
     */
    String newWindowTarget(String selector, String frame) throws IOException {
        String found = inspect(BrowserReliability.script(frame, selector, true,
                "var t=String((e&&e.target)||'').toLowerCase();if((e.tagName==='A'||e.tagName==='AREA')&&(t==='_blank'||t==='blank'))return {minionNewWindow:String(e.href||'')};"
                        + "if(e.tagName==='FORM'&&(t==='_blank'||t==='blank'))return {minionNewWindow:String(e.action||'')};return {minionNewWindow:''};"));
        // inspect() 回的是求值结果的 JSON 文本：只认带 minionNewWindow 这个键的对象（那个链接的地址），别的返回值一律当「不是新窗口链接」
        try {
            JsonElement v = found == null ? null : new JsonParser().parseString(found);
            if (v != null && v.isJsonObject() && v.getAsJsonObject().has("minionNewWindow") && v.getAsJsonObject().get("minionNewWindow").isJsonPrimitive())
                return v.getAsJsonObject().get("minionNewWindow").getAsString().trim();
        } catch (RuntimeException notJson) { }
        return "";
    }

    /**
     * switch_tab 的参数解析：targetId 原样；否则 opener = 打开它的页签（取最新的那个）；否则 index = 页签清单里的第几个（从 1 起）。
     * 返回要切到的 targetId；指不出来就报错
     */
    public String resolveTabRef(String targetId, int index, String opener) throws IOException { return locked(() -> resolveTabRefLocked(targetId, index, opener)); }
    private String resolveTabRefLocked(String targetId, int index, String opener) throws IOException {
        if (targetId != null && !targetId.trim().isEmpty()) return targetId.trim();
        if (opener != null && !opener.trim().isEmpty()) {
            String newestId = "";
            long newestBorn = Long.MIN_VALUE;
            for (Map.Entry<String, SeenPage> e : pages.entrySet()) {
                SeenPage p = e.getValue();
                if (p.closed || !opener.trim().equals(value(p.info, "openerId")) || p.born <= newestBorn) continue;
                newestBorn = p.born; newestId = e.getKey();
            }
            if (newestId.isEmpty()) throw new IOException("没有由 " + opener.trim() + " 打开的新页签（可能已经关了）；用 tabs 看看现有页签");
            return newestId;
        }
        if (index >= 1) {
            int n = 0;
            for (JsonElement e : JsonParser.parseString(launcher.pagesJson()).getAsJsonArray()) {
                JsonObject p = e.getAsJsonObject();
                if (!"page".equals(value(p, "type"))) continue;
                if (++n == index) return value(p, "id");
            }
            throw new IOException("页签清单里没有第 " + index + " 个页签（一共 " + n + " 个）");
        }
        throw new IOException("switch_tab 需要 targetId、index（页签清单里第几个，从 1 起）或 opener（打开它的页签的 targetId）");
    }

    public String newTab(String url) throws IOException { return locked(() -> newTabLocked(url)); }
    private String newTabLocked(String url) throws IOException {
        String id = createTab(url);
        return "已创建标签页: "+(id.isEmpty()?"完成":id);
    }

    /**
     * 按某个页签的暂停 / 不确定状态把关（{@code latchTab} 为空 = 会话当前页签）。暂停是按页签记的，
     * 会话当前页签却是所有会话共用的：按它判的话，别的会话一暂停当前页签，这里就什么都做不了（2026-12-10 复核）
     */
    public void assertAutomaticAllowedOn(String latchTab) throws IOException { locked(() -> { assertAutomaticAllowedOnLocked(latchTab); return null; }); }
    private void assertAutomaticAllowedOnLocked(String latchTab) throws IOException {
        refuseDuringUserTakeover(callerOwner(latchTab));   // sessionTabs：只停被接管对话自己的调用 / 页签，别会话照常
        if (latchTab == null || latchTab.trim().isEmpty()) { assertAutomaticAllowed(); return; }
        reliabilityFor(latchTab).assertAutomaticAllowed();
    }

    /** 新建页签并返回 targetId（直连的老路径拿不到 id 时为空串）；新页签不会自动成为当前页签 */
    public String createTab(String url) throws IOException { return locked(() -> createTabLocked(url)); }
    private String createTabLocked(String url) throws IOException { return createTab(url, null); }

    /** 同上；{@code latchTab} = 按哪个页签的暂停状态把关（null = 会话当前页签，见 {@link #assertAutomaticAllowedOn}） */
    public String createTab(String url, String latchTab) throws IOException { return locked(() -> createTabLocked(url, latchTab)); }
    private String createTabLocked(String url, String latchTab) throws IOException {
        assertAutomaticAllowedOn(latchTab);
        String target=url==null||url.trim().isEmpty()?"about:blank":url;
        checkSitePolicy(target);   // 新页签要去的地方（内网浏览器方案 BR8）：去不了的就不开
        ensureConnected();
        JsonObject p=new JsonObject();p.addProperty("url",target);
        return value(browserCommand("Target.createTarget",p),"targetId");
    }

    /**
     * 新建一个独立窗口并在里面打开 url，返回 targetId（规格 35 的 A2）。只有 browser.multiWindowEnabled=true 时才建，否则是写前拒绝；
     * 这里只多登记窗口号和「是模型建的」，谁能操作它照旧由页签租约决定（switch_tab / bindHandleAndLease 里的 refuseForeignLease）
     */
    public String createWindowTab(String url, String latchTab) throws IOException { return locked(() -> createWindowTabLocked(url, latchTab)); }
    private String createWindowTabLocked(String url, String latchTab) throws IOException {
        if (!cfg().multiWindowEnabled)
            throw new NotDispatched("new_tab(newWindow=true) 未执行：需要 tools.json 的 browser.multiWindowEnabled=true（默认关）；要新页签请用不带 newWindow 的 new_tab");
        assertAutomaticAllowedOn(latchTab);
        String target = url == null || url.trim().isEmpty() ? "about:blank" : url;
        checkSitePolicy(target);
        ensureConnected();
        JsonObject p = new JsonObject();
        p.addProperty("url", target);
        p.addProperty("newWindow", true);
        p.addProperty("background", true);
        String id = value(browserCommand("Target.createTarget", p), "targetId");
        if (id.isEmpty()) throw new IOException("浏览器没有返回新窗口的页签");
        windows.register("", id, callerOwner(latchTab), "", true, false);
        windows.attachWindow(id, windowIdLocked(id));
        return id;
    }

    /** 这个页签所在的窗口号：登记过的直接给；没登记过的问一次浏览器（问不到是空串，不编一个） */
    public String windowIdOf(String targetId) throws IOException { return locked(() -> windowIdLocked(targetId)); }
    private String windowIdLocked(String targetId) {
        String known = windows.windowIdOf(targetId);
        if (!known.isEmpty() || targetId == null || targetId.isEmpty()) return known;
        try {
            JsonObject p = new JsonObject();
            p.addProperty("targetId", targetId);
            String asked = value(browserCommand("Browser.getWindowForTarget", p), "windowId");
            windows.attachWindow(targetId, asked);
            return asked;
        } catch (IOException | RuntimeException noWindow) { return ""; }
    }

    /** 页签 → 窗口对照表的当前内容（只读副本） */
    List<WindowBinding> windowBindings() { return windows.snapshot(); }

    /** 调试连接现在通不通：只看状态，不连接，也不替调用方启动浏览器 */
    boolean browserConnected() { return client.isConnected(); }

    /** 某个页签的暂停 / 不确定闩锁（规格 35 的 A2 阻断分类用）；页签为空看当前页签 */
    BrowserReliability reliabilityOn(String targetId) {
        Tab tab = cur();
        return reliabilityFor(targetId == null || targetId.isEmpty() ? tab == null ? "" : tab.targetId : targetId);
    }

    public String switchTab(String targetId) throws IOException { return locked(() -> switchTabLocked(targetId)); }
    private String switchTabLocked(String targetId) throws IOException { return switchTab(targetId, null); }

    /** 发起页签管理动作的对话：调用里有句柄按句柄登记的会话号算；没有就按 latchTab（调用方句柄当时绑的页签）的租约持有者算 */
    private String callerOwner(String latchTab) {
        String owner = callOwner();
        // 严格隔离：只认这次调用自己带的会话号，不按「闩锁页签的租约持有者」推定归属（没有会话号的调用不能冒充那个持有者去认领别的页签）
        if (!owner.isEmpty() || cfg().tabLeaseEnforced) return owner;
        return latchTab != null && !latchTab.trim().isEmpty() ? safe(leases.ownerOf(latchTab)) : owner;
    }

    /** 同上；{@code latchTab} 的意思见 {@link #createTab(String, String)} */
    public String switchTab(String targetId, String latchTab) throws IOException { return locked(() -> switchTabLocked(targetId, latchTab)); }
    private String switchTabLocked(String targetId, String latchTab) throws IOException {
        assertAutomaticAllowedOn(latchTab);
        refuseForeignLease(callerOwner(latchTab), targetId);   // browser.tabLeaseEnforced：别的对话的专属页签不切过去
        ensureConnected();
        // 已经知道那个页签在策略拒绝的站点上：不切过去（切过去之后的动作也都会被拒），先说清楚（BR8）
        SeenPage known=pages.get(targetId);
        if(known!=null)checkSitePolicy(value(known.info,"url"));
        Tab tab = lookupTab(targetId);
        String caller = callerOwner(latchTab);
        String leaseBefore = claimExplicitTarget(caller, targetId);   // 严格隔离：显式切换就是显式认领（别人的租约页 / 名额满了在这里挡回去）
        try { String switched = switchTabOn(targetId, tab); retireSharedDefaultIfLeased(targetId); return switched; }
        catch (IOException | RuntimeException failed) {
            rollbackClaim(caller, targetId, leaseBefore);   // 切换本身没成（站点策略等）：认领撤回，句柄和租约不留半截
            throw failed;
        }
    }

    /** 目标页签已经找到、认领也办完了之后的切换本身（三种口径见 {@link #switchTab(String, String)}） */
    private String switchTabOn(String targetId, Tab tab) throws IOException {
        if (!cfg().switchTabTouchGlobalCurrent) {
            // browser.switchTabTouchGlobalCurrent=false（默认）：只进到这个页签的上下文——共用的 current、连接上的默认会话、
            // 全局光标代次都不动（调用方随后自己 handle.bind）。收窄时拿目标页签的锁，不在人家正在跑的动作中间插进去
            if (narrowed()) {
                String out = runOnTab(tab, callHandle(), TAB_LOCK_WAIT_MS, new TabCall<String>() {
                    @Override public String run() throws IOException { return switchedTo(targetId, tab); }
                });
                rememberSwitch(tab);
                return out;
            }
            CallScope previous = callScope.get();
            callScope.set(new CallScope(tab, callHandle(), null, abortEpoch(tab.targetId)));
            BrowserReliability.scopedPageVersion(cfg().scopedPageVersion);
            try { return switchedTo(targetId, tab); }
            finally {
                BrowserReliability.scopedPageVersion(previous == null ? false : cfg().scopedPageVersion);
                if (previous != null) callScope.set(previous); else callScope.remove();
                rememberSwitch(tab);
            }
        }
        assertLeaseBeforeDispatch(tab.targetId);
        current = tab;
        agentActions.advanceEpoch("切换页签");   // 可视化光标：别的页签上的指针不该留在这一个上
        String url = currentUrl;   // 直连路径在 lookupTab 里已经切过去并记下了地址
        if (flatten) {
            client.setDefaultSession(tab.sessionId);
            enableDomains();
            String probed = probePageUrl();   // 问不到是空串：这时别拿别的页签的地址当它的
            if (!probed.isEmpty()) { url = probed; currentUrl = probed; current.url = probed; }
            else url = current.url;
        } else if (!url.isEmpty()) current.url = url;
        if(policy.restricted()&&!url.isEmpty())checkSitePolicy(url);
        return "已切换标签页: "+targetId+"  "+url;
    }

    /** 已经在目标页签的上下文里：把域启用、地址问清楚（switchTabTouchGlobalCurrent=false 的那一条路） */
    private String switchedTo(String targetId, Tab tab) throws IOException {
        assertLeaseBeforeDispatch(tab.targetId);
        enableDomains();
        String url;
        if (flatten) {
            String probed = probePageUrl();   // 问不到是空串：这时别拿别的页签的地址当它的
            url = probed.isEmpty() ? tab.url : probed;
            if (!probed.isEmpty()) tab.url = probed;
        } else { url = curUrl(); if (!url.isEmpty()) tab.url = url; }   // 直连路径在 lookupTab 里已经切过去并记下了地址
        if (policy.restricted() && !url.isEmpty()) checkSitePolicy(url);
        return "已切换标签页: " + targetId + "  " + url;
    }

    /** 当前页签的地址（查不到时退回上次 open 的地址） */
    private String pageInfoUrl() {
        String url = probePageUrl();
        return url.isEmpty() ? curUrl() : url;
    }

    /** 问一下当前页签的地址；问不到是空串 */
    private String probePageUrl() {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", "location.href");
            params.addProperty("returnByValue", true);
            String url = value(client.command(cur().sessionId, "Runtime.evaluate", params).getAsJsonObject("result"), "value");
            return url;
        } catch (RuntimeException | IOException ignored) { return ""; }
    }

    public String closeTab(String targetId) throws IOException { return locked(() -> closeTabLocked(targetId)); }
    private String closeTabLocked(String targetId) throws IOException { return closeTab(targetId, null); }

    /** 同上；{@code latchTab} 的意思见 {@link #createTab(String, String)} */
    public String closeTab(String targetId, String latchTab) throws IOException { return locked(() -> closeTabLocked(targetId, latchTab)); }
    private String closeTabLocked(String targetId, String latchTab) throws IOException {
        assertAutomaticAllowedOn(latchTab);
        refuseForeignLease(callerOwner(latchTab), targetId);   // browser.tabLeaseEnforced：别的对话的专属页签不关
        String closer = callOwner();
        if (flatten && cfg().tabLeaseEnforced && !closer.isEmpty() && userDriving.get() == null
                && !closer.equals(leases.ownerOf(targetId)))
            throw new LeaseRefusal(LEASE_REFUSAL_MARK + "标签页 " + targetId + " 不是本对话的专属页签；本次未执行。"
                    + "对话只能关闭自己租约表里的页签（用户自己开的页签留给用户）");
        ensureConnected();JsonObject p=new JsonObject();p.addProperty("targetId",targetId);browserCommand("Target.closeTarget",p);
        synchronized (structureLock) {
            Tab closed = tabs.remove(targetId); tabsById.remove(targetId);
            if (closed != null) { closed.detached = true; tabBySession.remove(closed.sessionId); }   // 不等 Chrome 的分离事件：关了就是关了
            if (ownedTargetId.equals(targetId)) ownedTargetId = "";
            if (closed != null && closed == current) { current = null; agentActions.advanceEpoch("关闭页签"); }
        }
        releaseTargetAudited(targetId, "manual");   // 页签关了，它的租约作废
        // 这个页签的暂停 / 不确定还挂着就留着（同一个页签再打开，仍然要人工确认过才能继续）；空闲的删掉
        BrowserReliability state = reliabilityByTab.get(targetId);
        if (state != null && state.idle()) reliabilityByTab.remove(targetId);
        return "已关闭标签页: "+targetId;
    }

    private static String value(JsonObject o,String key){
        if(o==null||!o.has(key))return "";
        JsonElement v=o.get(key);
        if(v==null||v.isJsonNull()||!v.isJsonPrimitive())return "";
        try{return v.getAsString();}catch(RuntimeException invalid){return "";}
    }
    private static String text(JsonObject o,String key){return value(o,key);}
    private static int integer(JsonObject o,String key,int fallback){
        try{return o!=null&&o.has(key)&&!o.get(key).isJsonNull()?o.get(key).getAsInt():fallback;}
        catch(RuntimeException invalid){return fallback;}
    }

    /** Bounded CDP event view used by business truth verification. */
    public long truthEventCursor() { return client.eventCursor(); }
    public List<JsonObject> truthEventsSince(long cursor) { return client.eventsSince(tabSession(), "Network.", cursor); }
    public boolean truthEventGap(long cursor) { return client.hasEventGap(cursor); }

    private List<JsonObject> eventData(String prefix) {
        List<JsonObject> out = new java.util.ArrayList<JsonObject>();
        for (JsonObject e : client.events(tabSession(), prefix)) out.add(e.has("params") ? e.getAsJsonObject("params") : e);
        return out;
    }

    /** 本页签下挂着的跨进程 iframe 会话：[frameId, sessionId]，按 frameId 排序让每次快照的编号稳定 */
    private List<String[]> frameSessions(Tab tab) {
        List<String[]> out = new ArrayList<String[]>();
        for (Map.Entry<String, String> e : frameBySession.entrySet())
            if (tab == tabBySession.get(e.getKey())) out.add(new String[]{e.getValue(), e.getKey()});
        Collections.sort(out, new Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) { return a[0].compareTo(b[0]); }
        });
        return out;
    }

    /**
     * 列出页签里的全部 frame。Page.getFrameTree 只有进程内的 frame（远程 frame 不在内），
     * 跨进程 iframe 各自在它的会话上再取一次，根节点的 parentId 指回它的父 frame。
     */
    private FrameList collectFrames(Tab tab) throws IOException {
        FrameList out = new FrameList();
        JsonObject tree = cmd(tab, "Page.getFrameTree", new JsonObject());
        if (!tree.has("frameTree") || !tree.get("frameTree").isJsonObject()) return out;
        // 进程内 frame 的 sessionId 记为 null（= 与页签同会话）；只有跨进程 iframe 才有自己的会话
        walkLocal(tree.getAsJsonObject("frameTree"), "", null, out, new int[1]);
        for (FrameInfo first : out.byId.values()) { out.main = first; break; }
        List<String[]> sessions = frameSessions(tab);
        int[] remoteOrder = {1000};
        for (int pass = 0; pass < 4; pass++) {
            int before = out.byId.size();
            boolean requested = requestAutoAttach(sessions);
            if (requested) sessions = awaitNestedSessions(tab, sessions);
            for (String[] fs : sessions) {
                if (out.byId.containsKey(fs[0])) continue;
                try {
                    JsonObject t = client.command(fs[1], "Page.getFrameTree", new JsonObject());
                    if (!t.has("frameTree") || !t.get("frameTree").isJsonObject()) continue;
                    JsonObject root = t.getAsJsonObject("frameTree").getAsJsonObject("frame");
                    // 父 frame 还没入表（嵌套在另一个跨进程 iframe 里）：等下一轮
                    if (!value(root, "parentId").isEmpty() && !out.byId.containsKey(value(root, "parentId"))) continue;
                    walkLocal(t.getAsJsonObject("frameTree"), value(root, "parentId"), fs[1], out, remoteOrder);
                } catch (IOException gone) { /* 这个跨进程 iframe 已经随导航离开了 */ }
            }
            if (out.byId.size() == before && !requested) break;
        }
        return out;
    }

    /**
     * 在每个跨进程 iframe 自己的会话上请求自动挂接（一个会话只请求一次）。页签那次的 setAutoAttach 不会传到
     * 跨进程 iframe 里面：它里面再嵌的跨进程 iframe 要在它自己的会话上再请求一次才挂得上来（实测，三层时最里层整层不在快照里）。
     * 返回这次有没有发出新的请求。
     */
    private boolean requestAutoAttach(List<String[]> sessions) {
        boolean requested = false;
        for (String[] fs : sessions) {
            if (!autoAttachRequested.add(fs[1])) continue;
            JsonObject p = new JsonObject();
            p.addProperty("autoAttach", true);
            p.addProperty("waitForDebuggerOnStart", false);
            p.addProperty("flatten", true);
            try {
                client.command(fs[1], "Target.setAutoAttach", p);
                requested = true;
            } catch (IOException | RuntimeException gone) {
                autoAttachRequested.remove(fs[1]);   // 这个 iframe 已经走了；会话还在的话下次再请求
            }
        }
        return requested;
    }

    /** 刚请求过自动挂接：给刚挂上来的嵌套 iframe 一点时间（最多 400ms），数目一变就回来 */
    private List<String[]> awaitNestedSessions(Tab tab, List<String[]> sessions) throws IOException {
        long end = System.currentTimeMillis() + 400;
        while (System.currentTimeMillis() < end) {
            List<String[]> now = frameSessions(tab);
            if (now.size() != sessions.size()) return now;
            ArtifactVerifier.pause(25);
        }
        return sessions;
    }

    private static void walkLocal(JsonObject node, String parentId, String sessionId, FrameList out, int[] counter) {
        walkLocal(node, parentId, sessionId, true, out, counter);
    }

    /** sessionRoot：这一层是不是这棵 frame 树的根（Page.getFrameTree 返回的最外面那个 frame） */
    private static void walkLocal(JsonObject node, String parentId, String sessionId, boolean sessionRoot, FrameList out, int[] counter) {
        if (!node.has("frame") || !node.get("frame").isJsonObject()) return;
        JsonObject frame = node.getAsJsonObject("frame");
        FrameInfo info = new FrameInfo();
        info.frameId = value(frame, "id"); info.parentId = parentId; info.sessionId = sessionId; info.url = value(frame, "url");
        info.sessionRoot = sessionRoot;
        info.order = counter[0]++;
        if (!info.frameId.isEmpty() && !out.byId.containsKey(info.frameId)) out.byId.put(info.frameId, info);
        if (node.has("childFrames") && node.get("childFrames").isJsonArray())
            for (JsonElement child : node.getAsJsonArray("childFrames")) if (child.isJsonObject())
                walkLocal(child.getAsJsonObject(), info.frameId, sessionId, false, out, counter);
    }

    /** 父子在前的深度优先顺序（同一父 frame 下先进程内的、后跨进程的），最多 MAX_FRAMES 个 */
    private static List<FrameInfo> orderFrames(FrameList frames) {
        List<FrameInfo> out = new ArrayList<FrameInfo>();
        if (frames.main == null) return out;
        List<FrameInfo> all = new ArrayList<FrameInfo>(frames.byId.values());
        Collections.sort(all, new Comparator<FrameInfo>() {
            @Override public int compare(FrameInfo a, FrameInfo b) {
                return a.order != b.order ? Integer.compare(a.order, b.order) : a.frameId.compareTo(b.frameId);
            }
        });
        java.util.Set<String> visited = new java.util.HashSet<String>();
        java.util.ArrayDeque<FrameInfo> stack = new java.util.ArrayDeque<FrameInfo>();
        stack.push(frames.main);
        while (!stack.isEmpty() && out.size() < MAX_FRAMES) {
            FrameInfo frame = stack.pop();
            if (!visited.add(frame.frameId)) continue;
            out.add(frame);
            List<FrameInfo> children = new ArrayList<FrameInfo>();
            for (FrameInfo candidate : all) if (candidate.parentId.equals(frame.frameId)) children.add(candidate);
            for (int i = children.size() - 1; i >= 0; i--) stack.push(children.get(i));
        }
        return out;
    }

    /**
     * Read the current page's accessibility tree and assign model-facing refs e1..eN.
     * Layout bounds are best-effort; semantic nodes remain usable when DOMSnapshot is unavailable.
     *
     * <p>子 frame 的内容不在主框架的 AX 树里（主树里只有一个 Iframe 节点），要逐帧取：进程内 frame 用 frameId
     * 在页签会话上取，跨进程 iframe 在它自己的会话上取。引用全页连续编号，子 frame 带 f 前缀（f1:e12）。</p>
     */
    public JsonObject accessibilityFind(String query, int maxResults) throws IOException { return locked(() -> accessibilityFindLocked(query, maxResults)); }
    private JsonObject accessibilityFindLocked(String query, int maxResults) throws IOException {
        if (cur() == null || cur().accessibilitySnapshot == null)
            throw new IOException("先执行 ax_snapshot，再在当前快照里查找；未执行");
        if (query == null || query.trim().isEmpty()) throw new IOException("ax_find 需要 value（要找的文字）");
        return cur().accessibilitySnapshot.find(query, maxResults);
    }

    public JsonObject accessibilitySubtree(String ref) throws IOException { return locked(() -> accessibilitySubtreeLocked(ref)); }
    private JsonObject accessibilitySubtreeLocked(String ref) throws IOException {
        if (cur() == null || cur().accessibilitySnapshot == null)
            throw new IOException("先执行 ax_snapshot，再读取局部子树；未执行");
        JsonObject out = cur().accessibilitySnapshot.subtree(ref);
        if (out == null) throw new IOException("ref 不在当前快照里；请重新 ax_snapshot");
        return out;
    }

    public JsonObject visiblePageText(int maxChars) throws IOException { return locked(() -> visiblePageTextLocked(maxChars)); }
    private JsonObject visiblePageTextLocked(int maxChars) throws IOException {
        int limit = Math.max(1000, Math.min(maxChars, 50000));
        String expression = "(function(){" + BrowserDom.DEEP_JS
                + "var d=document,root=deepQuery(d,'main')||deepQuery(d,'article')||deepQuery(d,'[role=main]')||d.body;"
                + "var text=root?String(root.innerText||''):'';if(root&&typeof deepShadowText==='function'){var st=deepShadowText(root);if(st)text+='\\n'+st;}"
                + "return {url:location.href,title:document.title,truncated:text.length>" + limit
                + ",text:text.slice(0," + limit + ")};})()";
        return BrowserReliability.object(inspect(expression));
    }

    public JsonObject accessibilitySnapshot() throws IOException { return locked(() -> accessibilitySnapshotLocked()); }
    private JsonObject accessibilitySnapshotLocked() throws IOException { return accessibilitySnapshot(false); }

    /**
     * diff=true（2026-12-20 对标优化）：引用沿用这个页签上一份快照的，输出只给相对它的增量。
     * 没有上一份、页面跳转过、frame 结构变了，就还是给全量并说明原因（diffUnavailable）——节点都对不上，增量没有意义。
     */
    public JsonObject accessibilitySnapshot(boolean diff) throws IOException { return locked(() -> accessibilitySnapshotLocked(diff)); }
    private JsonObject accessibilitySnapshotLocked(boolean diff) throws IOException {
        // 页面停在弹窗上：先说弹窗（它正是不确定闩锁留着的原因），别只报一句「结果不确定」
        JsonObject stuck = pendingDialog();
        if (stuck != null) throw new DialogPending(stuck);
        assertAutomaticAllowed();
        ensureConnected();
        enableDomains();
        Tab tab = cur();
        SnapshotTaken taken = collectAccessibilitySnapshot(tab, diff, tab.accessibilitySnapshotVersion + 1);
        AccessibilitySnapshot snapshot = taken.snapshot;
        tab.accessibilitySnapshotVersion = taken.version;
        noteFrameVersions(tab, snapshot);
        tab.accessibilitySnapshot = snapshot;
        observationEpoch.incrementAndGet();
        tab.navigatedSinceSnapshot = false;
        tab.focusStale = false;
        tab.focusOutside = snapshot.focusOutside();
        noteScroll(tab, snapshot);
        JsonObject out = snapshot.toJson();
        if (diff) {
            if (taken.previous == null) out.addProperty("diffUnavailable", "这是这个页签的第一份快照，没有可比的上一份：给的是全量");
            else if (!taken.sameDocument) out.addProperty("diffUnavailable", "上一份快照之后页面跳转 / 重新加载过，那份里的节点已经不在了：给的是全量");
            else if (!snapshot.refsCarried())
                out.addProperty("diffUnavailable", "页面的 frame 结构和上一份不一样（或者引用编号快用完了），节点对不上：给的是全量");
            else out = snapshot.diffJson(taken.previous);
        }
        if (taken.framesTruncated) out.addProperty("framesTruncated", true);
        return out;
    }

    /**
     * 取一份快照但不记成页签的新快照（表单预演的执行前核对用）：取法和 ax_snapshot 相同，可是不换快照版本号、不进观察代数、
     * 不动导航 / 焦点标记 —— 模型手里的 ref + expectedVersion 和 expectedObservationEpoch 照常有效，这次核对不算一次新观察。
     * 在会话此刻的当前页签上取；弹窗、暂停这些闸口不在这里查（随后真正执行的动作自己会查）。
     */
    public AccessibilitySnapshot accessibilitySnapshotPeek() throws IOException {
        return locked(() -> {
            Tab tab = cur();
            return collectAccessibilitySnapshot(tab, false, tab.accessibilitySnapshotVersion + 1).snapshot;
        });
    }

    /** 一次取快照的结果：拼好的快照对象，和记到页签上、输出增量时要用的几项。取的过程不写页签上的任何状态 */
    private static final class SnapshotTaken {
        final AccessibilitySnapshot snapshot;
        final long version;
        final AccessibilitySnapshot previous;
        final boolean sameDocument, framesTruncated;
        SnapshotTaken(AccessibilitySnapshot snapshot, long version, AccessibilitySnapshot previous, boolean sameDocument, boolean framesTruncated) {
            this.snapshot = snapshot; this.version = version; this.previous = previous;
            this.sameDocument = sameDocument; this.framesTruncated = framesTruncated;
        }
    }

    /** 取一次 AX 快照要的数据并拼成快照对象；diff=true 且和上一份是同一文档时沿用上一份的引用 */
    private SnapshotTaken collectAccessibilitySnapshot(Tab tab, boolean diff, long version) throws IOException {
        cmd("Accessibility.enable", new JsonObject());
        cmd("DOM.enable", new JsonObject());
        FrameList frames = collectFrames(tab);
        JsonObject treeParams = new JsonObject();
        treeParams.addProperty("depth", -1);
        treeParams.addProperty("fetchRelatives", false);
        JsonObject mainTree = cmd("Accessibility.getFullAXTree", treeParams);
        JsonObject domSnapshot = new JsonObject();
        try {
            JsonObject params = new JsonObject();
            params.addProperty("includeDOMRects", true);
            domSnapshot = cmd("DOMSnapshot.captureSnapshot", params);
        } catch (IOException unavailable) {
            // Bounds are advisory. Visibility filtering still uses CDP's ignored/hidden flags.
        }
        int width = 0, height = 0;
        try {
            JsonObject metrics = cmd("Page.getLayoutMetrics", new JsonObject());
            JsonObject viewport = metrics.has("cssLayoutViewport")
                    ? metrics.getAsJsonObject("cssLayoutViewport")
                    : metrics.has("layoutViewport") ? metrics.getAsJsonObject("layoutViewport") : null;
            if (viewport != null) {
                width = integer(viewport, "clientWidth", 0);
                height = integer(viewport, "clientHeight", 0);
            }
        } catch (IOException ignored) { }
        JsonObject page = reliability().probe("", "", false);
        List<AccessibilitySnapshot.Frame> parts = new ArrayList<AccessibilitySnapshot.Frame>();
        List<FrameInfo> ordered = orderFrames(frames);
        FrameInfo main = ordered.isEmpty() ? null : ordered.get(0);
        parts.add(new AccessibilitySnapshot.Frame(main == null ? "" : main.frameId, null, "", main == null ? "" : main.url, mainTree, domSnapshot));
        for (int i = 1; i < ordered.size(); i++) {
            FrameInfo f = ordered.get(i);
            JsonObject params = new JsonObject();
            params.addProperty("depth", -1);
            params.addProperty("fetchRelatives", false);
            // 不是所在会话的根文档（进程内 iframe）必须带 frameId：不带取到的是那个会话根文档的整棵树
            // （跨进程 iframe 里再嵌的进程内 iframe 跟它共用会话，以前就是这样把外层的树重复抓了一遍）
            if (!f.sessionRoot) params.addProperty("frameId", f.frameId);
            JsonObject ax;
            try {
                ax = cmdInFrame(f.sessionId, "Accessibility.getFullAXTree", params);
            } catch (IOException gone) {
                continue; // 这个 frame 在取树的过程中随导航消失了，本次快照不含它
            }
            JsonObject layout = f.sessionId == null ? domSnapshot : null;
            parts.add(new AccessibilitySnapshot.Frame(f.frameId, f.sessionId, f.parentId, f.url, ax,
                    layout, layout == null, f.sessionRoot));
        }
        String pageVersion = value(page, "pageVersion");
        AccessibilitySnapshot previous = tab.accessibilitySnapshot;
        boolean sameDocument = AccessibilitySnapshot.sameDocument(previous == null ? "" : previous.pageVersion(), pageVersion);
        AccessibilitySnapshot snapshot = AccessibilitySnapshot.from(parts, width, height, version, pageVersion,
                value(page, "title"), value(page, "url"), diff && sameDocument ? previous : null);
        return new SnapshotTaken(snapshot, version, previous, sameDocument, frames.byId.size() > ordered.size());
    }

    /**
     * 高危判定（BrowserActionTool.isHighRisk）用的纯内存只读状态：只看已经取到的 AX 快照和页签上的失效标志，
     * 不连接、不启动浏览器、不发 CDP、不拿浏览器锁之外的东西。targetId 为空 = 当前页签；指定了但还没附着 / 不存在 = available=false（fail-closed）。
     */
    public static final class EnterContext {
        public final boolean available;
        public final AccessibilitySnapshot snapshot;
        public final long snapshotVersion;
        public final boolean navigatedSinceSnapshot, focusStale, focusOutside;
        public final String tabUrl;
        /** 按目标页签 URL 算好的危险动作清单（无锁只读；isHighRisk 不再调 synchronized dangerPolicy()） */
        public final BrowserPolicy dangerPolicy;
        EnterContext(boolean available, AccessibilitySnapshot snapshot, long snapshotVersion,
                     boolean navigatedSinceSnapshot, boolean focusStale, boolean focusOutside, String tabUrl,
                     BrowserPolicy dangerPolicy) {
            this.available = available; this.snapshot = snapshot; this.snapshotVersion = snapshotVersion;
            this.navigatedSinceSnapshot = navigatedSinceSnapshot; this.focusStale = focusStale;
            this.focusOutside = focusOutside; this.tabUrl = tabUrl == null ? "" : tabUrl;
            this.dangerPolicy = dangerPolicy == null ? BrowserPolicy.none() : dangerPolicy;
        }
        static EnterContext missing() {
            return new EnterContext(false, null, -1, true, true, true, "", BrowserPolicy.none());
        }
    }

    /** 纯内存只读：只碰 volatile 字段和并发表，不同步、不连接、不启动、不探测（权限解释 / 界面线程也可安全调用） */
    public EnterContext enterContext(String targetId) {
        Tab tab;
        if (targetId == null || targetId.isEmpty()) tab = cur();
        else if (cur() != null && targetId.equals(cur().targetId)) tab = cur();
        else tab = tabsById.get(targetId);
        if (tab == null || tab.detached) return EnterContext.missing();
        AccessibilitySnapshot snap = tab.accessibilitySnapshot;
        return new EnterContext(true, snap, tab.accessibilitySnapshotVersion, tab.navigatedSinceSnapshot,
                tab.focusStale, tab.focusOutside || (snap != null && snap.focusOutside()), tab.url,
                dangerPolicyForUrl(tab.url));
    }

    /** 可能移动焦点的动作做完后调用：这份快照上的焦点不再可信，无 ref 的回车退化为需要确认。 */
    void markFocusStale() { locked(() -> { markFocusStaleLocked(); return null; }); }
    private void markFocusStaleLocked() {
        if (cur() != null) cur().focusStale = true;
    }

    /** 把主文档里能滚的地方（文档自己 + 会滚的容器）还剩多少标到快照上；探不到就不标，不影响快照 */
    private void noteScroll(Tab tab, AccessibilitySnapshot snapshot) {
        try {
            snapshot.noteScroll(scrollProbe(tab));
        } catch (IOException | RuntimeException advisory) {
            // 只是附带的标注：探不到（页面不让跑脚本、会话正忙）就算了
        }
    }

    /** 主文档里能滚的容器（overflow 会滚、看得见、不太小；最多 60 个，够挑出前 12 个）。第 0 项是文档自己 */
    private static final String SCROLLABLES = "(function(){var d=document,de=d.scrollingElement||d.documentElement,out=[];"
            + "if(!de||de.scrollHeight-de.clientHeight<2)return out;"
            + "out.push({doc:true,up:Math.max(0,Math.round(de.scrollTop)),down:Math.max(0,Math.round(de.scrollHeight-de.clientHeight-de.scrollTop)),"
            + "left:Math.max(0,Math.round(de.scrollLeft)),right:Math.max(0,Math.round(de.scrollWidth-de.clientWidth-de.scrollLeft))});"
            + "var all=d.body?deepQueryAll(d.body,'*'):[];"
            + "for(var i=0;i<all.length&&out.length<60;i++){var e=all[i],t=String(e.tagName||'');"
            + "if(t==='TEXTAREA'||t==='SELECT'||t==='SCRIPT'||t==='STYLE')continue;"
            + "var sy=e.scrollHeight-e.clientHeight>1,sx=e.scrollWidth-e.clientWidth>1;if(!sy&&!sx)continue;"
            + "var cs=getComputedStyle(e);if(!((sy&&/(auto|scroll)/.test(cs.overflowY))||(sx&&/(auto|scroll)/.test(cs.overflowX))))continue;"
            + "var b=e.getBoundingClientRect();if(b.width<40||b.height<40)continue;out.push(e);}"
            + BrowserDom.DEEP_JS + "return out;})()";
    /** 在上面那个数组上跑：文档和每个容器的余量（CSS 像素）、容器长什么样 */
    private static final String SCROLLABLE_INFO = "function(){var out={doc:null,items:[]};"
            + "function rem(e){return {up:Math.max(0,Math.round(e.scrollTop)),down:Math.max(0,Math.round(e.scrollHeight-e.clientHeight-e.scrollTop)),"
            + "left:Math.max(0,Math.round(e.scrollLeft)),right:Math.max(0,Math.round(e.scrollWidth-e.clientWidth-e.scrollLeft))};}"
            + "if(this.length&&this[0]&&this[0].doc){var d=this[0];out.doc={up:d.up,down:d.down,left:d.left,right:d.right};}"
            + "for(var i=1;i<this.length&&out.items.length<12;i++){var e=this[i],b=e.getBoundingClientRect(),r=rem(e),c=e.className;"
            + "out.items.push({tag:String(e.tagName||''),id:String(e.id||''),className:String(c&&c.baseVal!==undefined?c.baseVal:c||'').slice(0,80),"
            + "label:String(e.innerText||e.textContent||'').replace(/\\s+/g,' ').trim().slice(0,30),x:Math.round(b.left),y:Math.round(b.top),"
            + "width:Math.round(b.width),height:Math.round(b.height),up:r.up,down:r.down,left:r.left,right:r.right});}"
            + "return out;}";

    /**
     * 探测主文档里能滚的地方还剩多少：{doc:{up,down,left,right}, items:[{backendNodeId,tag,id,className,label,x,y,width,height,up,down,left,right}]}。
     * 全是只读的：不改页面、不挂全局变量，远程对象记在一个 objectGroup 里、用完就释放。backendNodeId 靠 DOM.describeNode 逐个取
     * （最多 12 个），用来把容器对到快照里的引用上；取不到的容器只列出来、不挂引用。
     */
    private JsonObject scrollProbe(Tab tab) throws IOException {
        String group = "minion-scroll-" + UUID.randomUUID();
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", SCROLLABLES);
            params.addProperty("objectGroup", group);
            params.addProperty("returnByValue", false);
            JsonObject evaluated = cmdInFrame(tab.sessionId, "Runtime.evaluate", params);
            JsonObject found = evaluated.has("result") && evaluated.get("result").isJsonObject() ? evaluated.getAsJsonObject("result") : null;
            if (found == null || !found.has("objectId")) return null;
            String array = value(found, "objectId");
            JsonObject call = new JsonObject();
            call.addProperty("objectId", array); call.addProperty("objectGroup", group); call.addProperty("returnByValue", true);
            call.addProperty("functionDeclaration", SCROLLABLE_INFO);
            JsonObject described = cmdInFrame(tab.sessionId, "Runtime.callFunctionOn", call);
            if (described.has("exceptionDetails") || !described.has("result") || !described.get("result").isJsonObject()) return null;
            JsonObject result = described.getAsJsonObject("result");
            if (!result.has("value") || !result.get("value").isJsonObject()) return null;
            JsonObject info = result.getAsJsonObject("value");
            JsonArray items = info.has("items") && info.get("items").isJsonArray() ? info.getAsJsonArray("items") : new JsonArray();
            JsonObject properties = new JsonObject();
            properties.addProperty("objectId", array); properties.addProperty("ownProperties", true);
            JsonObject listed = cmdInFrame(tab.sessionId, "Runtime.getProperties", properties);
            JsonArray entries = listed.has("result") && listed.get("result").isJsonArray() ? listed.getAsJsonArray("result") : new JsonArray();
            for (JsonElement raw : entries) {
                if (!raw.isJsonObject()) continue;
                JsonObject entry = raw.getAsJsonObject();
                int index;
                try { index = Integer.parseInt(value(entry, "name")) - 1; }
                catch (RuntimeException notAnIndex) { continue; }
                if (index < 0 || index >= Math.min(items.size(), 12) || !entry.has("value") || !entry.get("value").isJsonObject()) continue;
                String objectId = value(entry.getAsJsonObject("value"), "objectId");
                if (objectId.isEmpty()) continue;
                JsonObject describe = new JsonObject();
                describe.addProperty("objectId", objectId); describe.addProperty("objectGroup", group);
                JsonObject node = cmdInFrame(tab.sessionId, "DOM.describeNode", describe);
                if (node.has("node") && node.get("node").isJsonObject() && node.getAsJsonObject("node").has("backendNodeId"))
                    items.get(index).getAsJsonObject().addProperty("backendNodeId", node.getAsJsonObject("node").get("backendNodeId").getAsInt());
            }
            return info;
        } finally {
            release(group, tab.sessionId);
        }
    }

    /** 记下每个子 frame 取快照时的文档版本：之后在它里面做动作前要原样对上，对不上就是 stale_page */
    private void noteFrameVersions(Tab tab, AccessibilitySnapshot snapshot) throws IOException {
        String objectGroup = "minion-axv-" + UUID.randomUUID();
        try {
            for (final AccessibilitySnapshot.Frame frame : snapshot.frames()) {
                if (frame.frameId.isEmpty()) continue;
                List<AccessibilitySnapshot.Ref> refs = snapshot.refsOf(labelOf(snapshot, frame.frameId));
                if (refs.isEmpty()) continue;
                final AccessibilitySnapshot.Ref ref = refs.get(0);
                String sessionId = ref.sessionFor(tab.sessionId);
                JsonObject resolve = new JsonObject();
                resolve.addProperty("backendNodeId", ref.backendNodeId);
                resolve.addProperty("objectGroup", objectGroup);
                JsonObject resolved = cmdInFrame(sessionId, "DOM.resolveNode", resolve);
                String objectId = resolved.has("object") ? value(resolved.getAsJsonObject("object"), "objectId") : "";
                if (objectId.isEmpty()) continue;
                JsonObject version = callOn(objectGroup, sessionId, objectId, docVersionFunction());
                if (!value(version, "version").isEmpty()) snapshot.noteFrameVersion(frame.frameId, value(version, "version"));
            }
        } catch (IOException unavailable) {
            // 取不到版本不算失败：没有记录版本的 frame 在动作时不做版本比对
        } finally {
            release(objectGroup, tab.sessionId);
            for (AccessibilitySnapshot.Frame frame : snapshot.frames()) release(objectGroup, frame.sessionId);
        }
    }

    private void release(String objectGroup, String sessionId) {
        try {
            JsonObject release = new JsonObject();
            release.addProperty("objectGroup", objectGroup);
            cmdInFrame(sessionId, "Runtime.releaseObjectGroup", release);
        } catch (IOException ignored) { }
    }

    private static String labelOf(AccessibilitySnapshot snapshot, String frameId) {
        for (AccessibilitySnapshot.Ref ref : snapshot.refs()) if (ref.frameId.equals(frameId)) return ref.frameRef;
        return "";
    }

    /** 文档版本：与 BrowserReliability.script 里的 version() 同一套（首次调用时挂 MutationObserver），在节点自己的执行环境里跑 */
    private static String docVersionExpression() {
        return "(function(x){if(!x)return '';if(!x.__minionVersion){x.__minionVersion={id:Date.now()+'-'+Math.random(),rev:0};"
                + "try{var ob=new x.defaultView.MutationObserver(function(){x.__minionVersion.rev++});"
                + "ob.observe(x,{subtree:true,childList:true,attributes:true,characterData:true});x.__minionVersion.ob=ob;}catch(e){}}"
                + "return x.__minionVersion.id+'|'+x.location.href+'|'+x.__minionVersion.rev;})";
    }

    private static String docVersionFunction() {
        return "function(){return {version:(" + docVersionExpression() + ")(this.ownerDocument)};}";
    }

    /** 在节点对象上执行函数（带 objectGroup 便于回收）；JS 异常按失败处理 */
    JsonObject callOn(String objectGroup, String sessionId, String objectId, String function, String... args) throws IOException {
        JsonObject call = new JsonObject();
        call.addProperty("objectId", objectId);
        call.addProperty("objectGroup", objectGroup);
        call.addProperty("returnByValue", true);
        call.addProperty("awaitPromise", false);
        call.addProperty("functionDeclaration", function);
        if (args.length > 0) {
            JsonArray arguments = new JsonArray();
            for (String arg : args) { JsonObject a = new JsonObject(); a.addProperty("value", arg); arguments.add(a); }
            call.add("arguments", arguments);
        }
        JsonObject response = cmdInFrame(sessionId, "Runtime.callFunctionOn", call);
        if (response.has("exceptionDetails")) {
            throw new IOException("AX 动作 JS 异常: " + value(response.getAsJsonObject("exceptionDetails"), "text"));
        }
        return response.has("result") && response.get("result").isJsonObject() && response.getAsJsonObject("result").has("value")
                && response.getAsJsonObject("result").get("value").isJsonObject()
                ? response.getAsJsonObject("result").getAsJsonObject("value") : new JsonObject();
    }

    /** 动作还没发出去就确定不会执行（被遮挡、不是文件框、frame 已不在） */
    private static final class NotExecuted extends NotDispatched {
        NotExecuted(String reason) { super("AX 动作明确未执行: " + reason); }
    }

    /** 发送前的准备结果：nativeInput=true 走 CDP 原生输入，否则走脚本；dateType 非空 = 日期 / 时间框，按原生 setter 写 */
    private static final class Plan {
        String objectId, frameSession;
        boolean nativeInput;
        double x, y;
        String before = "";
        String dateType;
        double rectX, rectY, rectW, rectH;
        boolean hasRect;
    }

    /** 一次 ref 动作的定位信息 */
    private static final class FrameGeometry { double offsetX, offsetY; String outermostFrameId = ""; }

    /**
     * Execute a semantic action against a ref from the latest accessibility snapshot.
     * click/hover 走 CDP 鼠标事件、type 走 Input.insertText（isTrusted=true，老系统的 isTrusted 校验能过）；
     * 拿不到可见盒模型时才退回脚本 click()。目标在哪个 frame 就在哪条会话上解析。
     */
    public JsonObject accessibilityAction(String action, JsonObject args) throws IOException { return locked(() -> accessibilityActionLocked(action, args)); }
    private JsonObject accessibilityActionLocked(String action, JsonObject args) throws IOException {
        if (FORM_ACTIONS.contains(action)) return accessibilityFormAction(action, args);   // 富表单动作（BR5）：自己的流程，前置检查相同
        boolean sideEffect = Arrays.asList("click", "type", "select", "upload").contains(action);
        // type 的 mode / submit（2026-12-20 对标优化）：写法不对就在动任何东西之前拒绝
        boolean appending = false, submitting = false;
        if ("type".equals(action)) {
            String mode = typeMode(args);
            if (mode == null) throw new NotExecuted("type 的 mode 只能是 replace（整段换掉，默认）或 append（接在已有内容后面）；未执行");
            appending = "append".equals(mode);
            submitting = submits(args);
        }
        AxContext c = axContext(args, sideEffect);
        Tab tab = c.tab;
        AccessibilitySnapshot snapshot = c.snapshot;
        AccessibilitySnapshot.Ref target = c.target;
        JsonObject beforePage = c.beforePage;

        // 回执到哪个文档里核对由 frameSelector / receiptFrame 指定；目标在哪由 ref（连同它的 frame）决定
        String receiptSelector = text(args, "receiptSelector");
        if ("click".equals(action)) {
            if (receiptSelector.isEmpty())
                throw new NotDispatched("click 必须指定动作后 receiptSelector，禁止无回执提交");
            JsonObject prior = receiptProbe(args, receiptSelector, false);
            // 回执还在，但它可能是严格模式那次业务没确认的点击留下的（BrowserReliability.unconfirmedClick）：人核对恢复之后，同一个引用、
            // 同一个回执条件、页面一点没变时这一下照常发出；回执已经不在了，那一次的机会也就作废（选择器点击是同一条规矩）
            boolean holds = BrowserReliability.matches(prior, text(args, "receiptText"));
            if (holds && !reliability().leftByUnconfirmedClick("", target.ref, "", receiptSelector, text(args, "receiptText"), beforePage)) {
                JsonObject out = new JsonObject();
                out.addProperty("status", "already_satisfied");
                out.addProperty("actionExecuted", false);
                out.addProperty("ref", target.ref);
                out.add("receipt", prior);
                return out;
            }
            if (!holds) reliability().leftByUnconfirmedClick("", target.ref, "", receiptSelector, text(args, "receiptText"), beforePage);
        }
        if ("upload".equals(action) && files(args).isEmpty())
            throw new IOException("upload 需要上传的文件路径；未执行");

        String objectGroup = "minion-ax-" + UUID.randomUUID();
        String frameSession = target.sessionFor(tab.sessionId);
        boolean uncertainStarted = false;
        boolean definiteNoExecution = false;
        // 被页面弹窗打断：远程对象组先不释放（释放本身也是一条会被弹窗挡住的命令），等弹窗处理完在 resumeInterrupted 里释放
        boolean deferredRelease = false;
        int dialogMark = dialogMark();
        Plan plan = null;
        PopupWatch popupWatch = null;   // 只有点击才有：动作发出去之前记下「已知的页签」，之后据此认出新窗口（内网浏览器方案 BR4）
        BrowserAgentActionHub.Action cursorWas = cursorBegin(action);
        try {
            JsonObject resolve = new JsonObject();
            resolve.addProperty("backendNodeId", target.backendNodeId);
            resolve.addProperty("objectGroup", objectGroup);
            JsonObject resolved = cmdInFrame(frameSession, "DOM.resolveNode", resolve);
            if (!resolved.has("object") || !resolved.getAsJsonObject("object").has("objectId"))
                throw new IOException("AX ref 无法解析到 DOM 节点；未执行");
            String objectId = resolved.getAsJsonObject("object").get("objectId").getAsString();

            String value = text(args, "value");
            // 节点状态 + 所在 frame 的版本 + 滚动/聚焦 + 坐标与命中：这些都还没发出动作，失败就是「明确未执行」
            JsonObject state = callOn(objectGroup, frameSession, objectId, precheckFunction(), action, value);
            if (!"true".equals(value(state, "executed"))) {
                definiteNoExecution = true;
                // scopedPageVersion：页面级核对不再因为「同一个 frame 里别处变了」拦下，节点被换过的情况走到这里才认出来——
                // 按绑定的是过期观察处理（没发出、可以受控重观察），和 2.4.40 在页面级核对上拦下是同一个结论
                if (cfg().scopedPageVersion && "not_connected".equals(value(state, "reason")))
                    throw new StaleObservation("stale_page: 引用指向的节点已经不在页面上了，请重新执行 ax_snapshot；未执行");
                throw new IOException("AX 动作明确未执行: " + value(state, "reason"));
            }
            String recorded = snapshot.frameVersion(target.frameId);
            String currentVersion = value(state, "docVersion");
            if (!recorded.isEmpty() && !currentVersion.isEmpty() && !sameFrameTarget(recorded, currentVersion, frameSession, target, snapshot))
                throw new StaleObservation("stale_page: AX 快照生成后目标所在的 frame 变了（换了文档，或目标节点自己变了），请重新执行 ax_snapshot；未执行");
            plan = planRef(tab, snapshot, target, objectGroup, frameSession, objectId, action, value, appending);
            if (sideEffect) {
                reliability().beginUncertain("ax_" + action + ":" + target.ref);
                uncertainStarted = true;
            }
            if ("click".equals(action)) {
                popupWatch = beforeClick(tab);
                reliability().noteClickDispatched("", target.ref, "", receiptSelector, text(args, "receiptText"), beforePage);
            }
            JsonObject observed = executeRef(tab, target, objectGroup, plan, action, value, files(args), appending);
            if (!"true".equals(value(observed, "executed"))) {
                if (uncertainStarted) {
                    reliability().finishUncertain();
                    uncertainStarted = false;
                }
                definiteNoExecution = true;
                throw new IOException("AX 动作明确未执行: " + value(observed, "reason"));
            }
            emitRefActivity(action, target, plan);
            tab.focusStale = true;   // click / type / select / upload / hover 等动作都可能改焦点
            // submit=true：输完按一次回车。回车可能提交表单，所以 BrowserActionTool.isHighRisk 对它和 press_key Enter 一样要确认
            if (submitting) pressEnterOn(tab.sessionId);

            JsonObject after;
            if ("click".equals(action)) after = awaitClickReceipt(args, receiptSelector, integer(args, "timeoutMs", 10000));
            else after = reliability().probe("", "", false);
            if (uncertainStarted) {
                reliability().finishUncertain();
                uncertainStarted = false;
            }
            JsonObject receipt = new JsonObject();
            receipt.addProperty("status", "passed");
            receipt.addProperty("action", action);
            receipt.addProperty("ref", target.ref);
            receipt.addProperty("frame", target.frameRef);
            receipt.addProperty("input", value(observed, "input"));
            receipt.addProperty("role", target.role);
            receipt.addProperty("name", target.name);
            receipt.addProperty("snapshotVersion", "ax-" + snapshot.version());
            if ("type".equals(action)) {
                receipt.addProperty("mode", appending ? "append" : "replace");
                receipt.addProperty("submitted", submitting);
            }
            receipt.add("beforePage", beforePage);
            receipt.add("afterPage", after);
            if ("click".equals(action)) receipt.add("receipt", after);   // 动作后核对到的那份回执
            receipt.add("executedNode", observed);
            JsonArray dialogs = dialogsSince(dialogMark);
            if (dialogs.size() > 0) receipt.add("dialogsHandled", dialogs);   // 策略是 accept / dismiss 时这次动作里替用户处理掉的弹窗
            if (popupWatch != null) notePopups(tab, popupWatch, receipt, plan != null && plan.nativeInput);   // 开没开新窗口、有没有 window.open 被拦
            reliability().addReceipt(receipt);
            cursorAction.get().result(true, false, CURSOR_VERIFIED);
            return receipt;
        } catch (CdpClient.DialogInterrupted opened) {
            if (!uncertainStarted) {
                // 动作还没发出去（预检、定位阶段）就被弹窗挡住：明确未执行
                definiteNoExecution = true;
                cursorFail(CURSOR_BLOCKED_BY_DIALOG);
                throw new DialogPending(opened.dialog);
            }
            // 动作已经发到页面上了：页面停在自己弹出的对话框上。不算「结果不确定」，记下被打断的动作，
            // 不确定闩锁先留着（动作确实还没做完），等 dialog_accept / dialog_dismiss 之后接着核对回执
            tab.interrupted = interruptedByDialog(opened, "ax_" + action, args, receiptSelector, target, snapshot, beforePage, objectGroup, frameSession, plan);
            deferredRelease = true;
            cursorPending(CURSOR_DIALOG);
            return waitingForDialog(opened.dialog, "ax_" + action);
        } catch (DialogPending pendingDialog) {
            // 动作已经发出去了、核对回执的时候页面又弹出别的对话框：和上面一样记下来，弹窗处理完接着核对
            if (!uncertainStarted) { definiteNoExecution = true; cursorFail(CURSOR_BLOCKED_BY_DIALOG); throw pendingDialog; }
            tab.interrupted = interruptedByDialog(new CdpClient.DialogInterrupted(tab.sessionId, pendingDialog.dialog, -1, ""), "ax_" + action, args,
                    receiptSelector, target, snapshot, beforePage, objectGroup, frameSession, plan);
            deferredRelease = true;
            cursorPending(CURSOR_DIALOG);
            return waitingForDialog(pendingDialog.dialog, "ax_" + action);
        } catch (NotDispatched e) {
            // 写前预检拒绝原样往外带（类型就是「没发出」的证据，不能在这里重新包成普通 IOException）
            definiteNoExecution = true;
            cursorFail(e.getMessage());
            throw e;
        } catch (IOException e) {
            if (uncertainStarted) {
                reliability().failedUncertain("AX ref 动作结果不确定，禁止重试；请人工核对页面/服务端回执: " + e.getMessage());
                cursorPending(CURSOR_UNCERTAIN);
                throw new IOException(reliability().state().toString(), e);
            }
            if (definiteNoExecution) {
                cursorFail(e.getMessage());
                throw e;
            }
            cursorPending("出错，结果未核实");
            throw new IOException(e.getMessage(), e);
        } finally {
            if (!deferredRelease) {
                release(objectGroup, frameSession);
                release(objectGroup, tab.sessionId);
            }
            cursorEnd(cursorWas);
        }
    }

    // ===================== 富表单动作（内网浏览器方案 BR5，2026-12-15） =====================

    /** 富表单动作：都要带快照版本、都会改页面；流程和 click / type 那一套分开，前置检查一样 */
    static final java.util.Set<String> FORM_ACTIONS = Collections.unmodifiableSet(
            new java.util.HashSet<String>(Arrays.asList("select_option", "check", "uncheck", "clear", "press_key")));

    /** 富表单动作有了明确结果、不用人工接管的那种失败（选项不存在、点了没变、值没写进去）：不暂停、不重试，直接报出去 */
    static class FormFailure extends IOException {
        private static final long serialVersionUID = 1L;
        FormFailure(String message) { super(message); }
    }

    /**
     * 写前预检拒绝（2026-12-22 审查返工 P1-1）：抛出它的那一处确定动作还没有发到页面上——闸口（暂停 / 不确定 / 接管 / 站点策略 / 登录页）、
     * 参数、快照版本、引用解析、定位和预检阶段。已经发出动作（脚本点击、原生鼠标 / 按键 / insertText、页面里的清空）之后的失败
     * 一律抛别的（{@link FormFailure} 或普通 IOException），哪怕文字上说「没写进去」「未执行」。
     * 工具层只认它（和自己直接返回的 ToolResult.errorWithoutSideEffects）作为「没发出」的证据：闭环标 not_sent、结果带 noSideEffect、
     * 账本记 not_sent；别的失败不看报错文字、也不看动作之后会话停没停，一律按「可能已发出」处理。
     */
    static class NotDispatched extends FormFailure {
        private static final long serialVersionUID = 1L;
        NotDispatched(String message) { super(message); }
    }

    /** 页签隔离拒绝（严格隔离）：动作确定没有发到页面上，文字以 {@link #LEASE_REFUSAL_MARK} 开头 */
    static final class LeaseRefusal extends NotDispatched {
        private static final long serialVersionUID = 1L;
        LeaseRefusal(String message) { super(message); }
    }

    /** 写前预检拒绝里的一种：绑定的是过期的观察（快照版本 / 页面版本变了，或者引用已经不在快照里）。reobserve=true 只对它做受控重观察 */
    static final class StaleObservation extends NotDispatched {
        private static final long serialVersionUID = 1L;
        StaleObservation(String message) { super(message); }
    }

    /** 阶段二活 DOM 复核没通过（免确认回车的实时焦点已漂移或不是安全多行文本域）：动作明确未执行、不挂不确定闩锁。 */
    static final class EnterReviewFailure extends NotDispatched {
        private static final long serialVersionUID = 1L;
        EnterReviewFailure(String message) { super(message); }
    }

    /** 自定义下拉点了展开之后，最多这么久等选项出现（再久多半是认不出这个控件） */
    static final int DROPDOWN_WAIT_MS = 3000;

    /** 一次 ref 动作的公共前置：弹窗、闩锁、引用解析、快照版本、登录检测、页面版本（click / type / … 和富表单动作共用） */
    private static final class AxContext {
        Tab tab;
        AccessibilitySnapshot snapshot;
        AccessibilitySnapshot.Ref target;
        JsonObject beforePage;
    }

    /**
     * 快照时和现在是不是同一个页面（browser.scopedPageVersion）：开着时页面别处的无关变化——时钟、角标轮询、鼠标悬停改的 class——
     * 不算过期，只看有没有换过文档（文档 id + 地址）；关着时和 2.4.40 一样整串 pageVersion 相等才算
     */
    private boolean samePageSinceSnapshot(String snapshotVersion, String now) {
        return cfg().scopedPageVersion ? BrowserReliability.documentEpoch(snapshotVersion).equals(BrowserReliability.documentEpoch(now))
                : snapshotVersion.equals(now);
    }

    /**
     * 目标所在的 frame 从快照到现在变没变（写前预检，动作还没发出）。browser.scopedPageVersion=false：整串相等。
     * 开着：frame 没换过文档（文档 id + 地址）、目标节点自己也没变（角色 + 名字，按 CDP 的无障碍节点比，和快照同一个来源）、
     * 同角色同名的在它所在的 frame 里仍然只有一个，才算没变；同一个 frame 里别处的变化（时钟、角标、日志多了一行）不再让它误报过期。
     * 节点信息读不出来时退回整串相等——读不出按不合格算
     */
    private boolean sameFrameTarget(String recorded, String current, String frameSession, AccessibilitySnapshot.Ref target,
                                    AccessibilitySnapshot snapshot) throws IOException {
        if (recorded.equals(current)) return true;
        if (!cfg().scopedPageVersion) return false;
        if (!BrowserReliability.documentEpoch(recorded).equals(BrowserReliability.documentEpoch(current))) return false;
        return targetUnchanged(frameSession, target, snapshot);
    }

    /**
     * 目标还是不是快照里那一个、在它所在的 frame 里是不是还唯一——按 CDP 的无障碍节点比（和快照同一个来源）：
     * 目标节点还在、角色和名字没变，而且 frame 里同角色同名的语义节点仍然只有它一个。页面别处变了不算；
     * 同名的控件多出来一个（模型当初认的就是「角色 + 名字」），旧引用就不能再用了。读不出来回 false
     */
    private boolean targetUnchanged(String frameSession, AccessibilitySnapshot.Ref target, AccessibilitySnapshot snapshot) throws IOException {
        if (target == null || target.backendNodeId <= 0) return false;
        try {
            JsonObject p = new JsonObject();
            p.addProperty("depth", -1);
            p.addProperty("fetchRelatives", false);
            List<AccessibilitySnapshot.Frame> frames = snapshot.frames();
            AccessibilitySnapshot.Frame frame = snapshot.frame(target.frameId);
            boolean main = frames.isEmpty() || target.frameId.equals(frames.get(0).frameId);
            if (!main && frame != null && frame.sessionId == null) p.addProperty("frameId", target.frameId);   // 进程内的子 frame：要指明是哪个
            JsonObject tree = cmdInFrame(frameSession, "Accessibility.getFullAXTree", p);
            if (!tree.has("nodes") || !tree.get("nodes").isJsonArray()) return false;
            boolean found = false;
            int same = 0;
            for (JsonElement raw : tree.getAsJsonArray("nodes")) {
                if (raw == null || !raw.isJsonObject()) continue;
                JsonObject node = raw.getAsJsonObject();
                if (BrowserReliability.bool(node, "ignored") || axFlag(node, "hidden") || axFlag(node, "invisible")) continue;
                if (!sameAxText(axValue(node, "role"), target.role, Integer.MAX_VALUE) || !sameAxText(axValue(node, "name"), target.name, 180)) continue;
                int backend = integer(node, "backendDOMNodeId", 0);
                if (target.interactive && backend <= 0) continue;
                same++;
                if (backend == target.backendNodeId) found = true;
            }
            return found && same == 1;
        } catch (IOException | RuntimeException unreadable) { return false; }
    }

    /** 无障碍节点上某个属性的值（role / name 这种 {value: …} 的） */
    private static String axValue(JsonObject node, String key) {
        return node != null && node.has(key) && node.get(key).isJsonObject() ? value(node.getAsJsonObject(key), "value") : "";
    }

    /** 无障碍节点的布尔属性（hidden / invisible 这种放在 properties 数组里的） */
    private static boolean axFlag(JsonObject node, String name) {
        if (!node.has("properties") || !node.get("properties").isJsonArray()) return false;
        for (JsonElement raw : node.getAsJsonArray("properties")) {
            if (raw == null || !raw.isJsonObject()) continue;
            JsonObject property = raw.getAsJsonObject();
            if (!name.equals(value(property, "name")) || !property.has("value") || !property.get("value").isJsonObject()) continue;
            JsonElement flag = property.getAsJsonObject("value").get("value");
            if (flag != null && flag.isJsonPrimitive()) return flag.getAsBoolean();
        }
        return false;
    }

    /** 无障碍节点上的文字比不比得上：空白归一；名字在快照里截到 180 字（更长的带省略号），所以只比前 180 个字 */
    private static boolean sameAxText(String now, String recorded, int limit) {
        String a = now == null ? "" : now.replaceAll("\\s+", " ").trim(), b = recorded == null ? "" : recorded.replaceAll("\\s+", " ").trim();
        int n = Math.min(limit, Math.min(a.length(), b.length()));
        if (n == 0) return a.isEmpty() && b.isEmpty();
        return a.substring(0, n).equals(b.substring(0, n));
    }

    /** 任何一步不过都抛 IOException——动作还没发出去，就是明确未执行。有副作用的动作必须带快照版本 */
    private AxContext axContext(JsonObject args, boolean sideEffect) throws IOException {
        JsonObject stuck = pendingDialog();
        if (stuck != null) throw new DialogPending(stuck);   // 先于闩锁检查：被弹窗打断的动作留着闩锁，要说的是弹窗
        assertAutomaticAllowed();
        ensureConnected();
        enableDomains();
        Tab tab = cur();
        AccessibilitySnapshot snapshot = tab.accessibilitySnapshot;
        AccessibilitySnapshot.Ref target = snapshot == null ? null : snapshot.resolve(text(args, "ref"));
        if (snapshot == null || target == null)
            throw new StaleObservation("ref 不存在或快照已失效；请先执行 action=ax_snapshot");
        String expected = text(args, "expectedVersion");
        if (expected.isEmpty() && sideEffect)
            throw new NotDispatched("ref 动作需要 ax_snapshot 返回的 expectedVersion；未执行");
        if (!expected.isEmpty() && !expected.equals("ax-" + snapshot.version())
                && !expected.equals(String.valueOf(snapshot.version())))
            throw new StaleObservation("stale_ax_snapshot: 页面快照已改变，请重新执行 ax_snapshot；未执行");
        JsonObject beforePage = reliability().probe("", "", false);
        if (BrowserReliability.bool(beforePage, "authRequired")) {
            reliability().pause("检测到可见登录/验证码控件，需要人工接管", null, BrowserReliability.PAUSE_LOGIN);
            throw new NotDispatched(reliability().state().toString());
        }
        if (!snapshot.pageVersion().isEmpty() && !samePageSinceSnapshot(snapshot.pageVersion(), text(beforePage, "pageVersion")))
            throw new StaleObservation("stale_page: AX 快照生成后页面已变化，请重新执行 ax_snapshot；未执行");
        AxContext c = new AxContext();
        c.tab = tab; c.snapshot = snapshot; c.target = target; c.beforePage = beforePage;
        return c;
    }

    /** 把 ref 解析成页面里的对象句柄 */
    String resolveAxObject(AccessibilitySnapshot.Ref target, String objectGroup, String frameSession) throws IOException {
        JsonObject resolve = new JsonObject();
        resolve.addProperty("backendNodeId", target.backendNodeId);
        resolve.addProperty("objectGroup", objectGroup);
        JsonObject resolved = cmdInFrame(frameSession, "DOM.resolveNode", resolve);
        if (!resolved.has("object") || !resolved.getAsJsonObject("object").has("objectId"))
            throw new NotDispatched("AX ref 无法解析到 DOM 节点；未执行");
        return resolved.getAsJsonObject("object").get("objectId").getAsString();
    }

    // ==================== 危险动作探测（内网浏览器方案 BR8，2026-12-15） ====================

    /** 选择器路径点击之前：在选中的那个元素上跑 {@link BrowserPolicy} 的探测函数。只读、不点；选不中唯一元素时回 executed=false */
    JsonObject dangerProbeSelector(String selector, String frame) throws IOException {
        return BrowserReliability.object(inspect(BrowserReliability.script(frame, selector, false, dangerPolicy().dangerBody())));
    }

    /** 引用路径点击之前：同上，在 ref 对应的节点上跑。ref 不对 / 快照没了回 null（交给后面的动作报它自己的错） */
    JsonObject dangerProbeRef(String ref) throws IOException {
        Tab tab = cur();
        AccessibilitySnapshot snapshot = tab == null ? null : tab.accessibilitySnapshot;
        AccessibilitySnapshot.Ref target = snapshot == null ? null : snapshot.resolve(ref);
        if (target == null) return null;
        String objectGroup = "minion-danger-" + UUID.randomUUID();
        String frameSession = target.sessionFor(tab.sessionId);
        // 探测和把关用同一份清单（dangerPolicy：配置的 + 当前站点档案的），所以这里先取一次
        BrowserPolicy danger = dangerPolicy();
        try {
            return callOn(objectGroup, frameSession, resolveAxObject(target, objectGroup, frameSession),
                    BrowserPolicy.dangerFunction(), danger.textsJson(), danger.selectorsJson());
        } finally { release(objectGroup, frameSession); release(objectGroup, tab.sessionId); }
    }

    /** 在节点上跑页面里的那段表单函数（BrowserForm.FN），按值返回 */
    private JsonObject form(String objectGroup, String frameSession, String objectId, String what, String a, String b) throws IOException {
        return callOn(objectGroup, frameSession, objectId, BrowserForm.onNode(), what, a, b);
    }

    /** 同 {@link #callOn}，但要的是返回的对象句柄（returnByValue=false），不是值 */
    private String callOnObject(String objectGroup, String sessionId, String objectId, String function, String... args) throws IOException {
        JsonObject call = new JsonObject();
        call.addProperty("objectId", objectId);
        call.addProperty("objectGroup", objectGroup);
        call.addProperty("returnByValue", false);
        call.addProperty("functionDeclaration", function);
        JsonArray arguments = new JsonArray();
        for (String arg : args) { JsonObject a = new JsonObject(); a.addProperty("value", arg); arguments.add(a); }
        call.add("arguments", arguments);
        JsonObject response = cmdInFrame(sessionId, "Runtime.callFunctionOn", call);
        if (response.has("exceptionDetails"))
            throw new IOException("AX 动作 JS 异常: " + value(response.getAsJsonObject("exceptionDetails"), "text"));
        JsonObject result = response.has("result") && response.get("result").isJsonObject() ? response.getAsJsonObject("result") : null;
        return result != null && result.has("objectId") ? result.get("objectId").getAsString() : "";
    }

    /** 对象句柄对应的节点号（给定位用：和 click 一样按节点取盒模型） */
    private int backendNodeOf(String frameSession, String objectId) throws IOException {
        JsonObject p = new JsonObject();
        p.addProperty("objectId", objectId);
        p.addProperty("depth", 0);
        JsonObject node = cmdInFrame(frameSession, "DOM.describeNode", p);
        if (!node.has("node") || !node.getAsJsonObject("node").has("backendNodeId"))
            throw new FormFailure("取不到选项节点的位置；没有点任何选项");
        return node.getAsJsonObject("node").get("backendNodeId").getAsInt();
    }

    /**
     * ref 路径的富表单动作。每个动作都回读（选中的是哪一项 / 勾没勾上 / 值成了什么 / 焦点落在谁上）写进结果；
     * 对不上就明确报错（{@link FormFailure}），不暂停也不重试。被页面弹窗打断时和别的动作一样记下来，弹窗处理之后收尾。
     */
    private JsonObject accessibilityFormAction(String action, JsonObject args) throws IOException {
        AxContext c = axContext(args, true);
        Tab tab = c.tab;
        String frameSession = c.target.sessionFor(tab.sessionId);
        String objectGroup = "minion-ax-" + UUID.randomUUID();
        String kind = "ax_" + action;
        boolean uncertainStarted = false, deferredRelease = false;
        int dialogMark = dialogMark();
        BrowserAgentActionHub.Action cursorWas = cursorBegin(action);
        try {
            String objectId = resolveAxObject(c.target, objectGroup, frameSession);
            // 节点状态 + 所在 frame 的版本：这些都还没发出动作
            JsonObject state = callOn(objectGroup, frameSession, objectId, precheckFunction(), action, "");
            if (!"true".equals(value(state, "executed"))) throw new NotExecuted(value(state, "reason"));
            String recorded = c.snapshot.frameVersion(c.target.frameId), currentVersion = value(state, "docVersion");
            if (!recorded.isEmpty() && !currentVersion.isEmpty() && !sameFrameTarget(recorded, currentVersion, frameSession, c.target, c.snapshot))
                throw new StaleObservation("stale_page: AX 快照生成后目标所在的 frame 变了（换了文档，或目标节点自己变了），请重新执行 ax_snapshot；未执行");

            String value = text(args, "value");
            int index = integer(args, "index", 0);
            boolean want = "check".equals(action);
            JsonObject done = new JsonObject();
            String latch = kind + ":" + c.target.ref;
            if ("select_option".equals(action)) {
                JsonObject element = form(objectGroup, frameSession, objectId, "kind", "", "");
                if (BrowserReliability.bool(element, "select")) {
                    List<BrowserForm.Option> options = BrowserForm.options(form(objectGroup, frameSession, objectId, "nativeOptions", "", ""));
                    BrowserForm.Pick pick = BrowserForm.pick(options, value, index);   // 找不到：什么都还没发出去
                    refuseDisabled(options.get(pick.at));
                    reliability().beginUncertain(latch); uncertainStarted = true;
                    done = nativeSet(objectGroup, frameSession, objectId, pick.at);
                    done.addProperty("matchedBy", pick.by);
                } else {
                    if (!BrowserReliability.bool(element, "marked") && !BrowserReliability.bool(args, "custom"))
                        throw new NotExecuted("not_a_dropdown: 这个元素不是原生 select，也不带下拉语义（没有 aria-haspopup / aria-expanded / "
                                + "role=combobox，class 里也没有 select / dropdown / picker / combo）；确定它是自定义下拉就带 custom=true；");
                    reliability().beginUncertain(latch); uncertainStarted = true;
                    done = customSelect(tab, c.snapshot, c.target, objectGroup, frameSession, objectId, value, index, integer(args, "timeoutMs", 10000));
                }
            } else if (want || "uncheck".equals(action)) {
                JsonObject toggle = form(objectGroup, frameSession, objectId, "toggle", "", "");
                if (!BrowserReliability.bool(toggle, "executed"))
                    throw new NotExecuted("not_a_toggle: 这个元素不是复选框 / 单选框（" + value(toggle, "tag")
                            + (value(toggle, "role").isEmpty() ? "" : " role=" + value(toggle, "role"))
                            + (value(toggle, "type").isEmpty() ? "" : " type=" + value(toggle, "type")) + "）");
                if (!want && BrowserReliability.bool(toggle, "radio"))
                    throw new NotExecuted("radio_cannot_uncheck: 单选框取消不了勾选；要换选项请对另一个单选框 check");
                if (BrowserReliability.bool(toggle, "checked") == want) {
                    JsonObject out = new JsonObject();   // 已经是想要的状态：不点
                    out.addProperty("status", "already_satisfied");
                    out.addProperty("actionExecuted", false);
                    out.addProperty("action", action);
                    out.addProperty("ref", c.target.ref);
                    out.addProperty("frame", c.target.frameRef);
                    out.addProperty("checked", want);
                    return out;
                }
                reliability().beginUncertain(latch); uncertainStarted = true;
                Plan plan = planRef(tab, c.snapshot, c.target, objectGroup, frameSession, objectId, "click", "");
                JsonObject clicked = executeRef(tab, c.target, objectGroup, plan, "click", "", new ArrayList<String>());
                JsonObject after = form(objectGroup, frameSession, objectId, "toggle", "", "");
                if (BrowserReliability.bool(after, "checked") != want)
                    throw new FormFailure("点了之后" + (want ? "没有勾上" : "没有取消勾选") + "（页面可能拦下了点击，或是要先展开的自定义控件）；只点了一次，没有重试");
                done.addProperty("checked", want);
                done.addProperty("changed", true);
                done.addProperty("toggle", BrowserReliability.bool(after, "native") ? "native" : "aria");
                done.addProperty("input", value(clicked, "input"));
            } else if ("clear".equals(action)) {
                reliability().beginUncertain(latch); uncertainStarted = true;
                done = nativeClear(objectGroup, frameSession, objectId);
            } else {
                BrowserKeys.Press press = BrowserKeys.parse(text(args, "key"), text(args, "modifiers"));   // 不认识的按键：还没发出去就报错
                if (!BrowserReliability.bool(form(objectGroup, frameSession, objectId, "focus", "", ""), "focused"))
                    throw new NotExecuted("cannot_focus: 聚焦不到这个元素，按键没有发出去");
                if (BrowserActionTool.enterExemptionFor(args)) {
                    // 阶段二：免确认放行之后，发键之前再按活 DOM 复核真实落焦元素（防快照后焦点漂移）
                    try {
                        JsonObject active = form(objectGroup, frameSession, objectId, "active", "", "");
                        BrowserActionTool.verifyLiveEnter(active, dangerPolicyForUrl(currentPageUrl()));
                    } catch (EnterReviewFailure review) {
                        throw review;
                    } catch (IOException | RuntimeException probeFailure) {
                        String detail = probeFailure.getMessage() == null || probeFailure.getMessage().isEmpty()
                                ? probeFailure.getClass().getSimpleName() : probeFailure.getMessage();
                        throw new EnterReviewFailure("实时焦点复核探针失败，已阻止免确认回车：" + detail);
                    }
                }
                reliability().beginUncertain(latch); uncertainStarted = true;
                dispatchKey(tab, press);
                done = keyReceipt(press, form(objectGroup, frameSession, objectId, "active", "", ""));
            }
            if (uncertainStarted) { reliability().finishUncertain(); uncertainStarted = false; }
            tab.focusStale = true;
            emitRefActivity(action, c.target, null);
            JsonObject receipt = new JsonObject();
            receipt.addProperty("status", "passed");
            receipt.addProperty("action", action);
            receipt.addProperty("ref", c.target.ref);
            receipt.addProperty("frame", c.target.frameRef);
            receipt.addProperty("role", c.target.role);
            receipt.addProperty("name", c.target.name);
            receipt.addProperty("snapshotVersion", "ax-" + c.snapshot.version());
            for (Map.Entry<String, JsonElement> field : done.entrySet()) receipt.add(field.getKey(), field.getValue());
            receipt.add("beforePage", c.beforePage);
            receipt.add("afterPage", reliability().probe("", "", false));
            JsonArray dialogs = dialogsSince(dialogMark);
            if (dialogs.size() > 0) receipt.add("dialogsHandled", dialogs);   // 策略是 accept / dismiss 时这次动作里替用户处理掉的弹窗
            reliability().addReceipt(receipt);
            cursorAction.get().result(true, false, CURSOR_VERIFIED);
            return receipt;
        } catch (CdpClient.DialogInterrupted opened) {
            if (!uncertainStarted) { cursorFail(CURSOR_BLOCKED_BY_DIALOG); throw new DialogPending(opened.dialog); }   // 还没发出动作就被弹窗挡住：明确未执行
            Interrupted was = interruptedByDialog(opened, kind, args, "", c.target, c.snapshot, c.beforePage, objectGroup, frameSession, null);
            was.input = "native";   // 按键 / 原生点击引发的弹窗
            tab.interrupted = was;
            deferredRelease = true;
            cursorPending(CURSOR_DIALOG);
            return waitingForDialog(opened.dialog, kind);
        } catch (DialogPending pendingDialog) {
            if (!uncertainStarted) { cursorFail(CURSOR_BLOCKED_BY_DIALOG); throw pendingDialog; }
            Interrupted was = interruptedByDialog(new CdpClient.DialogInterrupted(tab.sessionId, pendingDialog.dialog, -1, ""), kind, args, "",
                    c.target, c.snapshot, c.beforePage, objectGroup, frameSession, null);
            was.input = "native";
            tab.interrupted = was;
            deferredRelease = true;
            cursorPending(CURSOR_DIALOG);
            return waitingForDialog(pendingDialog.dialog, kind);
        } catch (FormFailure definite) {   // 含写前预检拒绝（NotDispatched）：结果是明确的，不留不确定闩锁
            if (uncertainStarted) reliability().finishUncertain();
            cursorAction.get().result(false, true, "未达成");   // 含写前预检拒绝；原因里可能带着页面上的文字，不往外带
            throw definite;
        } catch (IOException e) {
            if (uncertainStarted) {
                reliability().failedUncertain("AX 表单动作结果不确定，禁止重试；请人工核对页面: " + e.getMessage());
                cursorPending(CURSOR_UNCERTAIN);
                throw new IOException(reliability().state().toString(), e);
            }
            cursorPending("出错，结果未核实");
            throw e;
        } finally {
            if (!deferredRelease) {
                release(objectGroup, frameSession);
                release(objectGroup, tab.sessionId);
            }
            cursorEnd(cursorWas);
        }
    }

    private static void refuseDisabled(BrowserForm.Option option) throws FormFailure {
        if (option.disabled) throw new FormFailure("选项「" + option.text + "」是禁用的；没有点它");
    }

    /** 原生 select：改值 + input / change 事件，回读选中的那一项 */
    private JsonObject nativeSet(String objectGroup, String frameSession, String objectId, int at) throws IOException {
        JsonObject set = form(objectGroup, frameSession, objectId, "nativeSet", String.valueOf(at), "");
        if (!BrowserReliability.bool(set, "executed"))
            throw new FormFailure("原生下拉没有接受第 " + (at + 1) + " 个选项；没有改成别的选项");
        JsonObject out = new JsonObject();
        out.addProperty("kind", "native_select");
        out.addProperty("input", "js");
        out.add("option", set.get("option").deepCopy());
        out.addProperty("display", value(set, "display"));
        return out;
    }

    /**
     * 自定义下拉：没开着就点开（原生鼠标，拿不到位置就脚本 click）→ 等选项出现 → 按值 / 文字 / 序号找到那一项 →
     * 用和 click 同一套定位去点它 → 回读触发元素上显示的文字。选项是页面里现找的（BrowserForm.FN 的 options）。
     */
    private JsonObject customSelect(Tab tab, AccessibilitySnapshot snapshot, AccessibilitySnapshot.Ref target, String objectGroup,
                                    String frameSession, String objectId, String value, int index, int timeoutMs) throws IOException {
        String nonce = UUID.randomUUID().toString();
        JsonObject element = form(objectGroup, frameSession, objectId, "kind", "", "");
        String input = "js";
        // aria-expanded=true 是已经开着：不再点（点了反而是收起）；没报 expanded 的一律点一下
        boolean open = element.has("expanded") && !element.get("expanded").isJsonNull() && element.get("expanded").getAsBoolean();
        if (!open) {
            form(objectGroup, frameSession, objectId, "tag", "", nonce);   // 展开之前：把现在看得见的 li / dd 打上记号
            Plan plan = planRef(tab, snapshot, target, objectGroup, frameSession, objectId, "click", "");
            input = value(executeRef(tab, target, objectGroup, plan, "click", "", new ArrayList<String>()), "input");
        }
        int wait = Math.max(200, Math.min(timeoutMs, DROPDOWN_WAIT_MS));
        long end = BrowserReliability.deadline(wait);
        List<BrowserForm.Option> options;
        do {
            checkWait(true);   // 展开那一下可能已经点出去了
            options = BrowserForm.options(form(objectGroup, frameSession, objectId, "options", "", nonce));
            if (!options.isEmpty()) break;
            ArtifactVerifier.pause(50);
        } while (System.nanoTime() < end);
        if (options.isEmpty())
            throw new FormFailure("点了展开，但没有等到选项出现（最多等了 " + wait + " 毫秒；只认 role=option，或者展开之后才出现的 li / dd）；"
                    + "没有点任何选项。这类控件请按「click 展开 → ax_snapshot 取选项 → click 目标」一步步操作");
        // 找不到要的那一项：结果是明确的（只点了展开），不按「结果不确定」暂停
        BrowserForm.Pick pick;
        try { pick = BrowserForm.pick(options, value, index); }
        catch (IOException notFound) { throw new FormFailure(notFound.getMessage() + "；只点了展开，没有点任何选项"); }
        BrowserForm.Option chosen = options.get(pick.at);
        refuseDisabled(chosen);
        String optionObject = callOnObject(objectGroup, frameSession, objectId, BrowserForm.elementAt(), String.valueOf(chosen.index), nonce);
        if (optionObject.isEmpty())
            throw new FormFailure("选项「" + chosen.text + "」还没点就不在了（列表变了）；没有点任何选项，请重新 ax_snapshot");
        // 选项节点合成一个 ref：和触发元素在同一个 frame 里，走 click 同一套定位（滚进视野、命中测试、原生鼠标）
        AccessibilitySnapshot.Ref optionRef = new AccessibilitySnapshot.Ref();
        optionRef.backendNodeId = backendNodeOf(frameSession, optionObject);
        optionRef.frameRef = target.frameRef;
        optionRef.frameId = target.frameId;
        optionRef.sessionId = target.sessionId;
        Plan plan = planRef(tab, snapshot, optionRef, objectGroup, frameSession, optionObject, "click", "");
        String optionInput = value(executeRef(tab, optionRef, objectGroup, plan, "click", "", new ArrayList<String>()), "input");
        JsonObject face = form(objectGroup, frameSession, objectId, "face", "", nonce);
        JsonObject out = new JsonObject();
        out.addProperty("kind", "custom");
        out.addProperty("input", optionInput);
        out.addProperty("expandInput", input);
        out.addProperty("matchedBy", pick.by);
        JsonObject option = new JsonObject();
        option.addProperty("text", chosen.text);
        option.addProperty("value", chosen.value);
        option.addProperty("index", chosen.index);
        out.add("option", option);
        out.addProperty("display", value(face, "display"));
        if (face.has("expanded") && !face.get("expanded").isJsonNull()) out.addProperty("expanded", face.get("expanded").getAsBoolean());
        return out;
    }

    /** 清空：聚焦、全选（contenteditable 全选内容），原生 insertText("") 删掉选中部分，再补 change 事件、回读 */
    private JsonObject nativeClear(String objectGroup, String frameSession, String objectId) throws IOException {
        if (!"true".equals(value(callOn(objectGroup, frameSession, objectId, clearPrepareFunction()), "focused")))
            throw new NotExecuted("cannot_focus: 聚焦不到这个元素，清不了");
        JsonObject insert = new JsonObject();
        insert.addProperty("text", "");
        cmdInFrame(null, "Input.insertText", insert);
        cursorAction.get().status(BrowserAgentActionEvent.PHASE_TYPING, "清空");
        JsonObject after = callOn(objectGroup, frameSession, objectId, clearFinishFunction());
        if (!"true".equals(value(after, "executed")))
            throw new FormFailure("清空之后值还是「" + value(after, "value") + "」（页面可能不让清空）；只试了一次，没有重试");
        JsonObject out = new JsonObject();
        out.addProperty("cleared", true);
        out.addProperty("value", "");
        out.addProperty("input", "native");
        return out;
    }

    /** 按键发到页签上（浏览器把它交给聚焦着的元素 / frame） */
    void dispatchKey(Tab tab, BrowserKeys.Press press) throws IOException {
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        cmdInFrame(tab.sessionId, "Input.dispatchKeyEvent", press.down);
        cmdInFrame(tab.sessionId, "Input.dispatchKeyEvent", press.up);
        cursorAction.get().status(BrowserAgentActionEvent.PHASE_TYPING, "按键");
    }

    /**
     * type 带 submit=true：输完按一次回车，发给这条页签会话。单独成一个方法，测试里换成只记录的
     * （回车可能提交表单：BrowserActionTool.isHighRisk 对它和 press_key Enter 一样要确认）
     */
    void pressEnterOn(String sessionId) throws IOException {
        BrowserKeys.Press enter = BrowserKeys.parse("Enter", "");
        cmdInFrame(sessionId, "Input.dispatchKeyEvent", enter.down);
        cmdInFrame(sessionId, "Input.dispatchKeyEvent", enter.up);
        cursorAction.get().status(BrowserAgentActionEvent.PHASE_TYPING, "按回车");
    }

    /** 会话当前页签上按回车（按选择器的 type 路径用） */
    void pressEnterOnCurrentTab() throws IOException {
        Tab tab = cur();
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        pressEnterOn(tab.sessionId);
    }

    /** press_key 的回执：按了什么、带没带修饰键、现在聚焦在谁上（active 是页面里 active 那一步的返回） */
    static JsonObject keyReceipt(BrowserKeys.Press press, JsonObject active) {
        JsonObject out = new JsonObject();
        out.addProperty("input", "native");
        out.addProperty("key", press.name);
        out.addProperty("modifiers", press.modifiers);
        out.addProperty("modifierNames", press.modifierNames());
        if (active != null && active.has("target") && active.get("target").isJsonObject())
            out.add("target", active.getAsJsonObject("target").deepCopy());
        return out;
    }

    /** 在页签会话上按 CSS 像素坐标发一次原生点击（目标在主文档里；子 frame 的坐标要换算，选择器路径不发原生点击） */
    void clickAt(double x, double y) throws IOException {
        Tab tab = cur();
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        dispatchMouse(tab.sessionId, x, y, true);
    }

    /** 按键发给当前聚焦的元素（不带 selector / ref 的 press_key） */
    void dispatchKey(BrowserKeys.Press press) throws IOException { dispatchKey(cur(), press); }

    /** 在页签会话上插一段文字（Input.insertText，isTrusted 的 input 事件） */
    void insertText(String text) throws IOException {
        if (cur() == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        JsonObject insert = new JsonObject();
        insert.addProperty("text", text);
        cmdInFrame(null, "Input.insertText", insert);
        cursorAction.get().status(BrowserAgentActionEvent.PHASE_TYPING, "输入");
    }

    /** ref 路径的动作被弹窗打断时记下的那一份（两个 catch 共用） */
    private Interrupted interruptedByDialog(CdpClient.DialogInterrupted opened, String kind, JsonObject args, String receiptSelector,
                                            AccessibilitySnapshot.Ref target, AccessibilitySnapshot snapshot, JsonObject beforePage,
                                            String objectGroup, String frameSession, Plan plan) {
        Interrupted was = new Interrupted(opened, kind, args.deepCopy(), receiptSelector, "", integer(args, "timeoutMs", 10000),
                target, snapshot.version(), beforePage, objectGroup, frameSession);
        was.input = plan != null && plan.nativeInput ? "native" : "js";
        return was;
    }

    /** click 之后的回执：等到真正可见、文字对得上为止；对不上就明确报超时，不当成成功 */
    private JsonObject awaitClickReceipt(JsonObject args, String receiptSelector, int timeoutMs) throws IOException {
        long end = BrowserReliability.deadline(timeoutMs);
        JsonObject after = null;
        do {
            checkWait(true);   // 点击已经发出去了
            after = receiptProbe(args, receiptSelector, false);
            if (BrowserReliability.bool(after, "authRequired"))
                throw new IOException("动作后登录失效/验证码");
            String landed = BrowserLogin.landedOnLoginPage(after);   // 没有密码框的登录页只凭地址认：不用等到回执超时（内网浏览器方案 BR9）
            if (landed != null) throw new IOException(landed);
            if (BrowserReliability.matches(after, text(args, "receiptText"))) return after;
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("动作后回执等待超时: " + after);
    }

    /** type 的 mode：replace（默认，整段换掉）或 append（接在已有内容后面）；别的写法 = null（调用之前就拒绝） */
    static String typeMode(JsonObject args) {
        String raw = text(args, "mode").trim().toLowerCase(java.util.Locale.ROOT);
        if (raw.isEmpty()) return "replace";
        return "replace".equals(raw) || "append".equals(raw) ? raw : null;
    }

    /** type 带 submit=true：输完按一次回车 */
    static boolean submits(JsonObject args) { return ToolArguments.bool(args, "submit", false); }

    /** ref 动作成功后广播 HUD 活动（目标名 + 视口 CSS 目标框 / 光标点）；无目标框时退回快照里的 rect */
    private void emitRefActivity(String action, AccessibilitySnapshot.Ref target, Plan plan) {
        double x = 0, y = 0, w = 0, h = 0, px = -1, py = -1;
        if (plan != null && plan.hasRect) {
            x = plan.rectX; y = plan.rectY; w = plan.rectW; h = plan.rectH;
            if (plan.nativeInput && ("click".equals(action) || "hover".equals(action))) { px = plan.x; py = plan.y; }
            else { px = x + w / 2.0; py = y + h / 2.0; }
        } else if (target != null && target.rect != null && target.rect.width > 0 && target.rect.height > 0) {
            x = target.rect.x; y = target.rect.y; w = target.rect.width; h = target.rect.height;
            px = x + w / 2.0; py = y + h / 2.0;
        }
        broadcastActivity(BrowserActivity.fromRef(action, target, x, y, w, h, px, py, currentTabId()));
    }

    /** 发送动作前的定位：聚焦/滚动、取盒模型、frame 坐标换算、命中测试 */
    private Plan planRef(Tab tab, AccessibilitySnapshot snapshot, AccessibilitySnapshot.Ref target,
                         String objectGroup, String frameSession, String objectId, String action, String value) throws IOException {
        return planRef(tab, snapshot, target, objectGroup, frameSession, objectId, action, value, false);
    }

    /** append=true 只对 type 有意义：不全选旧值，把光标放到末尾 */
    private Plan planRef(Tab tab, AccessibilitySnapshot snapshot, AccessibilitySnapshot.Ref target,
                         String objectGroup, String frameSession, String objectId, String action, String value, boolean append) throws IOException {
        Plan plan = new Plan();
        plan.objectId = objectId;
        plan.frameSession = frameSession;
        if (target.rect != null && target.rect.width > 0 && target.rect.height > 0) {
            plan.rectX = target.rect.x; plan.rectY = target.rect.y;
            plan.rectW = target.rect.width; plan.rectH = target.rect.height;
            plan.hasRect = true;
        }
        if ("type".equals(action)) {
            // 日期 / 时间框：键盘打不进去，按原生 setter 写；格式先按类型校验（不对的话浏览器会静默清空，所以明确不执行）
            JsonObject date = callOn(objectGroup, frameSession, objectId, dateHostFunction());
            if (BrowserReliability.bool(date, "date")) {
                if (append) throw new NotExecuted("date_append: 日期 / 时间框的值是整体的，只能整段替换（不带 mode 或 mode=replace）；未执行");
                BrowserForm.checkDate(value(date, "type"), value);
                plan.dateType = value(date, "type");
                return plan;
            }
        }
        JsonObject prepared = callOn(objectGroup, frameSession, objectId, prepareFunction(append), action, value);
        if (!"true".equals(value(prepared, "executed")))
            throw new NotExecuted(value(prepared, "reason"));
        if ("type".equals(action)) {
            // 聚焦不了（不可编辑的节点、或被 inert 挡住）：文本会打进别的元素，必须退回脚本赋值
            plan.nativeInput = "true".equals(value(prepared, "focused"));
            plan.before = value(prepared, "before");
            return plan;
        }
        if ("upload".equals(action)) {
            JsonObject kind = callOn(objectGroup, frameSession, objectId,
                    "function(){return {executed:this.tagName==='INPUT'&&String(this.type).toLowerCase()==='file'};}");
            if (!"true".equals(value(kind, "executed"))) throw new NotExecuted("not_file_input");
            plan.nativeInput = true;
            return plan;
        }
        // select / scroll_into_view 走脚本（scroll_into_view 的滚动已经在 prepare 里做完）
        if (!"click".equals(action) && !"hover".equals(action)) return plan;
        try {
            // 目标在子 frame 里：它的位置要靠外面的文档一起算，鼠标事件也要靠浏览器把它路由进去。
            // 看引用的 frame 前缀（f1:e12），不看 frameId 在不在这份快照的 frame 表里——主框架自己就在表里（第 0 个）、
            // frameId 也不为空，那样判的话主文档上每一次点击都当成子 frame：多等两轮绘制（后台页签各等满 400ms）、
            // 再发鼠标移动去探，探不到就误报 frame_not_ready（2026-12-10 复核，50a99dd 引入）
            boolean inChildFrame = !target.frameRef.isEmpty();
            if (inChildFrame) {
                // 上面刚把目标滚进视野：先等浏览器把它画到新位置，坐标才是现在的
                awaitPaint(frameSession);
                prepared = callOn(objectGroup, frameSession, objectId, prepareFunction(false), action, value);
                if (!"true".equals(value(prepared, "executed"))) throw new NotExecuted(value(prepared, "reason"));
            }
            double[] box = contentBox(frameSession, target.backendNodeId);
            // 没有可见盒模型（display:contents、零尺寸的自绘控件、取不到位置）：退回脚本
            if (box == null || box[2] <= 0 || box[3] <= 0) return plan;
            // frame 内的遮挡判断要用 frame 自己的坐标系（getBoundingClientRect）；盒模型可能是主视口坐标
            JsonObject local = prepared.has("rect") && prepared.get("rect").isJsonObject() ? prepared.getAsJsonObject("rect") : null;
            if (local == null) return plan;
            if (!"true".equals(value(callOn(objectGroup, frameSession, objectId, hitSelfFunction(),
                    local.get("x").getAsString(), local.get("y").getAsString(),
                    local.get("width").getAsString(), local.get("height").getAsString()), "hit")))
                throw new NotExecuted("covered");
            FrameGeometry geometry = frameGeometry(tab, snapshot, target);
            plan.x = geometry.offsetX + box[4];
            plan.y = geometry.offsetY + box[5];
            plan.rectX = geometry.offsetX + box[0];
            plan.rectY = geometry.offsetY + box[1];
            plan.rectW = box[2];
            plan.rectH = box[3];
            plan.hasRect = plan.rectW > 0 && plan.rectH > 0;
            if (!geometry.outermostFrameId.isEmpty()) {
                // 目标在子 frame 里：主文档的这个坐标上必须是那个 iframe 元素本身，不能是盖在上面的别的东西
                JsonObject p = new JsonObject(); p.addProperty("frameId", geometry.outermostFrameId);
                JsonObject owner = cmdInFrame(tab.sessionId, "DOM.getFrameOwner", p);
                JsonObject resolve = new JsonObject();
                resolve.addProperty("backendNodeId", owner.get("backendNodeId").getAsInt());
                resolve.addProperty("objectGroup", objectGroup);
                JsonObject resolved = cmdInFrame(tab.sessionId, "DOM.resolveNode", resolve);
                String ownerObject = resolved.has("object") ? value(resolved.getAsJsonObject("object"), "objectId") : "";
                if (ownerObject.isEmpty() || !"true".equals(value(callOn(objectGroup, tab.sessionId, ownerObject,
                        hitOwnerFunction(), String.valueOf(plan.x), String.valueOf(plan.y)), "hit")))
                    throw new NotExecuted("covered");
            }
            if (inChildFrame) awaitInputRouting(tab, objectGroup, frameSession, objectId, plan.x, plan.y);
            plan.nativeInput = true;
        } catch (NotExecuted covered) {
            throw covered;
        } catch (IOException | RuntimeException noGeometry) {
            // 取不到 frame 的位置就退回脚本路径（它自己还有一层 frame 内的遮挡判断）
            plan.nativeInput = false;
        }
        return plan;
    }

    /** 等页面把下一帧画出来：目标 frame 和主文档各走出两帧动画帧（页面在后台时动画帧不走，最多等 400ms） */
    private void awaitPaint(String frameSession) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("expression", PAINT_WAIT);
        params.addProperty("awaitPromise", true);
        params.addProperty("returnByValue", true);
        cmdInFrame(frameSession, "Runtime.evaluate", params);
        cmdInFrame(null, "Runtime.evaluate", params);
    }

    private static final String PAINT_WAIT = "new Promise(function(done){var left=2,timer=setTimeout(function(){done('timeout');},400);"
            + "function step(){if(--left<=0){clearTimeout(timer);done('painted');}else requestAnimationFrame(step);}requestAnimationFrame(step);})";
    /** 鼠标事件进不了目标 frame 时，最多这么久就明确不执行 */
    private static final long ROUTING_TIMEOUT_MS = 2_000;
    /** 在目标所在 frame 的窗口上记一笔「收到过 mousemove」（每个窗口只挂一次监听，每次探测前把记录清掉） */
    private static final String ARM_MOUSE_PROBE = "function(){var w=this.ownerDocument.defaultView;if(!w)return {armed:false};"
            + "w.__minionMouseHit=false;if(!w.__minionMouseArmed){w.__minionMouseArmed=true;"
            + "w.addEventListener('mousemove',function(){w.__minionMouseHit=true;},true);}return {armed:true};}";
    private static final String MOUSE_PROBE = "function(){var w=this.ownerDocument.defaultView;return {hit:!!(w&&w.__minionMouseHit)};}";

    /**
     * 发点击之前确认一下：鼠标事件能进到目标所在的 frame。
     * 跨进程 iframe 刚被滚回视口时浏览器还没把它算进鼠标的落点，紧跟着发的鼠标事件会落到主文档的同一个坐标上——
     * 那一点上是什么就点什么（实测：滚过视口上方的跨进程 iframe，十次里七次左右）。
     * 先发鼠标移动，目标 frame 的文档收到 mousemove 才算通；一直收不到就明确不执行。
     * 这个 frame 不让跑脚本（探测装不上）时按原来的办法直接发。
     */
    private void awaitInputRouting(Tab tab, String objectGroup, String frameSession, String objectId, double x, double y) throws IOException {
        try {
            if (!"true".equals(value(callOn(objectGroup, frameSession, objectId, ARM_MOUSE_PROBE), "armed"))) return;
        } catch (IOException | RuntimeException cannotRunScripts) {
            return;
        }
        long deadline = System.currentTimeMillis() + ROUTING_TIMEOUT_MS;
        while (true) {
            checkWait(false);   // 还在探路，点击没有发出
            mouseMove(tab.sessionId, x, y);
            if ("true".equals(value(callOn(objectGroup, frameSession, objectId, MOUSE_PROBE), "hit"))) return;
            if (System.currentTimeMillis() >= deadline)
                throw new NotExecuted("frame_not_ready: 鼠标事件进不了目标所在的 frame（多半是刚滚动、浏览器还没画完）；请重新 ax_snapshot 后再试");
            ArtifactVerifier.pause(50);
        }
    }

    private JsonObject executeRef(Tab tab, AccessibilitySnapshot.Ref target, String objectGroup, Plan plan,
                                  String action, String value, List<String> files) throws IOException {
        return executeRef(tab, target, objectGroup, plan, action, value, files, false);
    }

    /** append=true 只对 type 有意义：光标已经在末尾，insertText 接在后面；回读按「原来的 + 新输入的」核对 */
    private JsonObject executeRef(Tab tab, AccessibilitySnapshot.Ref target, String objectGroup, Plan plan,
                                  String action, String value, List<String> files, boolean append) throws IOException {
        JsonObject info = new JsonObject();
        boolean mouseAction = plan.nativeInput && ("click".equals(action) || "hover".equals(action));
        if (!mouseAction) cursorAimAtRect(plan);   // 鼠标动作的真实计划点在 dispatchMouse 里报；其余动作只有目标框
        if ("upload".equals(action)) {
            setFiles(plan.frameSession, 0, target.backendNodeId, null, files);
            info.addProperty("executed", true);
            info.addProperty("input", "native");
            info.addProperty("files", files.size());
            return info;
        }
        if ("type".equals(action) && plan.dateType != null) {
            info = callOn(objectGroup, plan.frameSession, plan.objectId, dateSetFunction(), value);
            info.addProperty("input", "js");   // 浏览器没接受这个值时 executed=false，调用方按「明确未执行」处理
            return info;
        }
        if ("type".equals(action) && plan.nativeInput) {
            JsonObject insert = new JsonObject();
            insert.addProperty("text", value);
            cmdInFrame(tab.sessionId, "Input.insertText", insert);
            cursorAction.get().status(BrowserAgentActionEvent.PHASE_TYPING, "输入");
            info = callOn(objectGroup, plan.frameSession, plan.objectId, typeFinishFunction(), append ? plan.before + value : value, plan.before);
            info.addProperty("input", "native");
            return info;
        }
        if (plan.nativeInput) {
            dispatchMouse(tab.sessionId, plan.x, plan.y, "click".equals(action));
            info.addProperty("executed", true);
            info.addProperty("input", "native");
            info.addProperty("x", plan.x);
            info.addProperty("y", plan.y);
            return info;
        }
        info = callOn(objectGroup, plan.frameSession, plan.objectId, accessibilityFunction(), action, value, append ? "append" : "replace");
        info.addProperty("input", "js");
        if ("type".equals(action)) cursorAction.get().status(BrowserAgentActionEvent.PHASE_TYPING, "输入");
        else if ("scroll_into_view".equals(action)) cursorAction.get().scroll(0, 0, BrowserAgentActionEvent.NONE, 0, 0);   // 滚动是脚本做的，没有滚轮点
        return info;
    }

    /** CDP 鼠标事件一律发在页签会话上：浏览器按坐标把事件路由到进程内或跨进程的 frame */
    private void dispatchMouse(String sessionId, double x, double y, boolean click) throws IOException {
        noteCursorCss(x, y);
        cursorAction.get().aim(x, y, BrowserAgentActionEvent.PLAN_POINT);
        mouseMove(sessionId, x, y);
        if (!click) return;
        JsonObject press = new JsonObject();
        press.addProperty("type", "mousePressed"); press.addProperty("x", x); press.addProperty("y", y);
        press.addProperty("button", "left"); press.addProperty("clickCount", 1);
        cmdInFrame(sessionId, "Input.dispatchMouseEvent", press);
        cursorAction.get().press(x, y);
        JsonObject release = new JsonObject();
        release.addProperty("type", "mouseReleased"); release.addProperty("x", x); release.addProperty("y", y);
        release.addProperty("button", "left"); release.addProperty("clickCount", 1);
        cmdInFrame(sessionId, "Input.dispatchMouseEvent", release);
        cursorAction.get().release(x, y);
    }

    private void mouseMove(String sessionId, double x, double y) throws IOException {
        JsonObject move = new JsonObject();
        move.addProperty("type", "mouseMoved"); move.addProperty("x", x); move.addProperty("y", y);
        cmdInFrame(sessionId, "Input.dispatchMouseEvent", move);
    }

    /**
     * 目标所在 frame 的坐标系换算。进程内 frame 的盒模型本来就是主视口坐标；只有跨进程 iframe（有自己的会话）
     * 的盒模型是相对它自己的视口，要用父 frame 里的 iframe 元素逐级把偏移加回来。
     */
    private FrameGeometry frameGeometry(Tab tab, AccessibilitySnapshot snapshot, AccessibilitySnapshot.Ref target) throws IOException {
        FrameGeometry geometry = new FrameGeometry();
        List<AccessibilitySnapshot.Frame> frames = snapshot.frames();
        String mainId = frames.isEmpty() ? "" : frames.get(0).frameId;
        if (target.frameId.isEmpty() || mainId.isEmpty()) return geometry;
        String frameId = target.frameId;
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int hop = 0; hop < 8 && !frameId.isEmpty() && !frameId.equals(mainId) && seen.add(frameId); hop++) {
            AccessibilitySnapshot.Frame frame = snapshot.frame(frameId);
            if (frame == null) break;
            boolean topLevel = frame.parentId.isEmpty() || frame.parentId.equals(mainId);
            String own = frame.sessionId == null ? tab.sessionId : frame.sessionId;
            AccessibilitySnapshot.Frame parent = frame.parentId.equals(mainId) ? null : snapshot.frame(frame.parentId);
            String parentSession = parent == null || parent.sessionId == null ? tab.sessionId : parent.sessionId;
            // 直连时页签和进程内 frame 都没有会话 id（都是 null）：按「同一个会话」算，不能拿它去调方法
            boolean sameSession = java.util.Objects.equals(own, parentSession);
            if (topLevel) geometry.outermostFrameId = frameId;
            if (sameSession && !topLevel) { frameId = frame.parentId; continue; }
            JsonObject p = new JsonObject(); p.addProperty("frameId", frameId);
            JsonObject owner = cmdInFrame(parentSession, "DOM.getFrameOwner", p);
            double[] box = owner.has("backendNodeId") ? contentBox(parentSession, owner.get("backendNodeId").getAsInt()) : null;
            if (box != null && !sameSession) { geometry.offsetX += box[0]; geometry.offsetY += box[1]; }
            frameId = frame.parentId;
        }
        return geometry;
    }

    /** DOM.getBoxModel 的内容盒：[x, y, 宽, 高, 中心x, 中心y]；没有盒模型返回 null */
    private double[] contentBox(String sessionId, int backendNodeId) throws IOException {
        JsonObject p = new JsonObject(); p.addProperty("backendNodeId", backendNodeId);
        return contentQuad(cmdInFrame(sessionId, "DOM.getBoxModel", p));
    }

    private static double[] contentQuad(JsonObject response) {
        try {
            JsonObject model = response.has("model") ? response.getAsJsonObject("model") : response;
            JsonArray quad = model.getAsJsonArray("content");
            if (quad == null || quad.size() < 8) return null;
            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (int i = 0; i < 8; i += 2) {
                double px = quad.get(i).getAsDouble(), py = quad.get(i + 1).getAsDouble();
                if (Double.isNaN(px) || Double.isNaN(py)) return null;
                minX = Math.min(minX, px); maxX = Math.max(maxX, px);
                minY = Math.min(minY, py); maxY = Math.max(maxY, py);
            }
            return new double[]{minX, minY, maxX - minX, maxY - minY, (minX + maxX) / 2, (minY + maxY) / 2};
        } catch (RuntimeException invalid) { return null; }
    }

    private static List<String> files(JsonObject args) {
        List<String> out = new ArrayList<String>();
            if (args.has("files") && args.get("files").isJsonArray())
                for (JsonElement e : args.getAsJsonArray("files")) if (e != null && e.isJsonPrimitive()) out.add(e.getAsString());
        return out;
    }

    /** 节点状态 + 所在 frame 的文档版本；不是可见、可用的节点就明确不执行 */
    private static String precheckFunction() {
        return "function(action,value){"
                + "var e=this;if(!e||!e.isConnected)return {executed:false,reason:'not_connected'};"
                + "var x=e.ownerDocument,w=x.defaultView;"
                + "function up(n){if(!n)return null;var p=n.parentElement||null;if(p)return p;try{var r=n.getRootNode&&n.getRootNode();if(r&&r.host)return r.host;}catch(e){}return null;}"
                + "function visible(el){if(!el||!el.getClientRects().length)return false;for(var n=el;n&&n.nodeType===1;n=up(n)){var s=w.getComputedStyle(n);if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0)return false;}return true;}"
                + "if(!visible(e))return {executed:false,reason:'not_visible'};"
                + "var disabled=!!(e.disabled||e.matches(':disabled')||e.closest('[inert],[aria-disabled=true]'));"
                + "if(disabled)return {executed:false,reason:'disabled'};"
                + "return {executed:true,docVersion:(" + docVersionExpression() + ")(x)};}";
    }

    /**
     * 点击/悬停先滚进视野；type 先聚焦并全选（insertText 会替换选中的旧值：输入框用 select()，contenteditable 全选内容）。
     * append=true 不全选、把光标放到末尾：insertText 就接在已有内容后面（输入框用 setSelectionRange，不支持的类型聚焦后光标本来就在末尾；
     * contenteditable 把选区折叠到末尾）
     */
    private static String prepareFunction(boolean append) {
        return "function(action,value){"
                + "var e=this,x=e.ownerDocument;"
                + "function deepActive(d){var a=d?d.activeElement:null;while(a&&a.shadowRoot&&a.shadowRoot.activeElement)a=a.shadowRoot.activeElement;return a;}"
                + "if(action==='type'){var ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);"
                + "var before=(!ce&&e.value!==undefined&&e.value!==null)?String(e.value):String(e.textContent||'');e.focus();"
                + (append
                    ? "try{if(!ce&&typeof e.setSelectionRange==='function'){var n=String(e.value==null?'':e.value).length;e.setSelectionRange(n,n);}"
                      + "else if(x.defaultView.getSelection){var sg=x.defaultView.getSelection();if(sg){var rg=x.createRange();rg.selectNodeContents(e);rg.collapse(false);sg.removeAllRanges();sg.addRange(rg);}}}catch(err){}"
                    : "if(!ce&&e.select){try{e.select();}catch(err){}}"
                      + "else if(x.defaultView.getSelection){try{x.defaultView.getSelection().selectAllChildren(e);}catch(err){}}")
                + "return {executed:true,focused:deepActive(x)===e,before:before};}"
                + "e.scrollIntoView({block:'center',inline:'nearest'});var r=e.getBoundingClientRect();"
                + "return {executed:true,rect:{x:r.left,y:r.top,width:r.width,height:r.height}};}";
    }

    /**
     * insertText 之后：取值没变就是没输进去（被页面拒绝了）；要写进去的不是空、结果却空了也算（本机探针里出现过一次
     * insertText 进 contenteditable 只删不写，单独重放没复现——出现时明确报错）。都没问题就补一个 change 事件（与脚本路径一致）
     */
    private static String typeFinishFunction() {
        return "function(value,before){"
                + "var e=this,w=e.ownerDocument.defaultView,ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);"
                + "var now=(!ce&&e.value!==undefined&&e.value!==null)?String(e.value):String(e.textContent||'');"
                + "if(now===before&&now!==value)return {executed:false,reason:'value_unchanged',value:now};"
                + "if(now===''&&String(value)!=='')return {executed:false,reason:'value_not_inserted',value:now};"
                + "e.dispatchEvent(new w.Event('change',{bubbles:true}));"
                + "return {executed:true,value:now,text:String(e.innerText||e.textContent||'').slice(0,300)};}";
    }

    /** 这个节点是不是日期 / 时间框：input 自己，或者它内部字段里的节点（年 / 月 / 日那些数字框在浏览器的内部 shadow root 里，host 才是那个 input） */
    private static String dateHostFunction() {
        return "function(){var e=this;if(e&&e.getRootNode){var h=e.getRootNode().host;if(h&&h.tagName==='INPUT')e=h;}"
                + "if(!e||e.tagName!=='INPUT'||!/^(date|month|week|time|datetime-local)$/.test(String(e.type)))return {executed:true,date:false};"
                + "return {executed:true,date:true,type:String(e.type)};}";
    }

    /** 日期 / 时间框用原生 setter 写（键盘打不进去），写完核对浏览器是不是接受了这个值 */
    private static String dateSetFunction() {
        return "function(value){var e=this,w=e.ownerDocument.defaultView;if(e.getRootNode){var h=e.getRootNode().host;if(h&&h.tagName==='INPUT')e=h;}"
                + "var pd=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');if(pd&&pd.set)pd.set.call(e,value);else e.value=value;"
                + "if(e.value!==value)return {executed:false,reason:'date_value_rejected: 浏览器没有接受「'+value+'」（不是有效的日期 / 时间）',value:String(e.value)};"
                + "e.dispatchEvent(new w.Event('input',{bubbles:true}));e.dispatchEvent(new w.Event('change',{bubbles:true}));"
                + "return {executed:true,value:String(e.value)};}";
    }

    /** clear 的准备：聚焦并全选（contenteditable 全选内容） */
    private static String clearPrepareFunction() {
        return "function(){var e=this,x=e.ownerDocument,ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);e.focus();"
                + "function deepActive(d){var a=d?d.activeElement:null;while(a&&a.shadowRoot&&a.shadowRoot.activeElement)a=a.shadowRoot.activeElement;return a;}"
                + "try{if(!ce&&e.select)e.select();else if(x.defaultView.getSelection)x.defaultView.getSelection().selectAllChildren(e);}catch(err){}"
                + "return {executed:true,focused:deepActive(x)===e};}";
    }

    /** insertText("") 之后：补 change 事件、回读；值没空就是没清掉 */
    private static String clearFinishFunction() {
        return "function(){var e=this,w=e.ownerDocument.defaultView,ce=!!(e.isContentEditable||e.getAttribute('contenteditable')!==null);"
                + "var now=ce?String(e.textContent||''):String(e.value==null?'':e.value);"
                + "e.dispatchEvent(new w.Event('change',{bubbles:true}));"
                + "return {executed:now.trim()==='',value:String(now).slice(0,300)};}";
    }

    /** frame 内的命中：这块矩形（frame 自己的坐标系，取自 getBoundingClientRect）中心点最上面的元素得是目标或它的子孙 */
    private static String hitSelfFunction() {
        return "function(x,y,w,h){var cx=Number(x)+Number(w)/2,cy=Number(y)+Number(h)/2;"
                + "var h=this.ownerDocument.elementFromPoint(Number(x)+Number(w)/2,Number(y)+Number(h)/2);"
                + "while(h&&h.shadowRoot){var n=null;try{n=h.shadowRoot.elementFromPoint?h.shadowRoot.elementFromPoint(cx,cy):null;}catch(e){n=null;}if(!n||n===h)break;h=n;}"
                + "function contains(a,n){var cur=n,guard=0;while(cur&&guard++<2000){if(cur===a)return true;if(cur.parentNode)cur=cur.parentNode;else if(cur.host)cur=cur.host;else break;}return false;}"
                + "return {hit:!!h&&(h===this||contains(this,h))};}";
    }

    /** 主文档里的命中：这个坐标上必须正是那个 iframe 元素 */
    private static String hitOwnerFunction() {
        return "function(cx,cy){var x=Number(cx),y=Number(cy);var h=document.elementFromPoint(x,y);"
                + "while(h&&h.shadowRoot){var n=null;try{n=h.shadowRoot.elementFromPoint?h.shadowRoot.elementFromPoint(x,y):null;}catch(e){n=null;}if(!n||n===h)break;h=n;}"
                + "return {hit:h===this};}";
    }

    /** 脚本路径（select / scroll_into_view，以及拿不到盒模型时的 click / 聚焦不了的 type） */
    private static String accessibilityFunction() {
        // mode（replace 整段换掉 / append 接在后面）只对 type 有意义，是第三个实参：声明保持 function(action,value){（BrowserToolsTest 的契约），
        // 从 arguments[2] 取
        return "function(action,value){"
                + "var e=this;if(!e||!e.isConnected)return {executed:false,reason:'not_connected'};"
                + "var w=e.ownerDocument.defaultView;"
                + "function up(n){if(!n)return null;var p=n.parentElement||null;if(p)return p;try{var r=n.getRootNode&&n.getRootNode();if(r&&r.host)return r.host;}catch(e){}return null;}"
                + "function contains(a,n){var cur=n,guard=0;while(cur&&guard++<2000){if(cur===a)return true;if(cur.parentNode)cur=cur.parentNode;else if(cur.host)cur=cur.host;else break;}return false;}"
                + "function hitAt(d,x,y){if(!d||!d.elementFromPoint)return null;var h=d.elementFromPoint(x,y),guard=0;while(h&&h.shadowRoot&&guard++<50){var n=null;try{n=h.shadowRoot.elementFromPoint?h.shadowRoot.elementFromPoint(x,y):null;}catch(e){n=null;}if(!n||n===h)break;h=n;}return h;}"
                + "function visible(x){if(!x||!x.getClientRects().length)return false;for(var n=x;n&&n.nodeType===1;n=up(n)){var s=w.getComputedStyle(n);if(s.display==='none'||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0)return false;}return true;}"
                + "if(!visible(e))return {executed:false,reason:'not_visible'};"
                + "e.scrollIntoView({block:'center',inline:'nearest'});var r=e.getBoundingClientRect();"
                + "var disabled=!!(e.disabled||e.matches(':disabled')||e.closest('[inert],[aria-disabled=true]'));"
                + "if(disabled)return {executed:false,reason:'disabled'};"
                + "var info={tag:String(e.tagName||''),role:String(e.getAttribute('role')||''),text:String(e.innerText||e.textContent||'').slice(0,300),rect:{x:r.left,y:r.top,width:r.width,height:r.height}};"
                + "if(action==='click'){var hit=hitAt(e.ownerDocument,r.left+r.width/2,r.top+r.height/2);if(!hit||(hit!==e&&!contains(e,hit)))return {executed:false,reason:'covered'};e.click();info.executed=true;return info;}"
                + "if(action==='type'){e.focus();var ap=arguments.length>2&&arguments[2]==='append',old=String(e.textContent||'');if(e.isContentEditable||e.getAttribute('contenteditable')!==null){var s=e.ownerDocument.getSelection();if(ap){try{if(s){var rg=e.ownerDocument.createRange();rg.selectNodeContents(e);rg.collapse(false);s.removeAllRanges();s.addRange(rg);}}catch(x){}}else if(s&&s.selectAllChildren){try{s.selectAllChildren(e);}catch(x){}}var ok=false;try{if(e.ownerDocument.execCommand)ok=e.ownerDocument.execCommand('insertText',false,value);}catch(x){}if(!ok)e.textContent=(ap?old:'')+value;}else{var pd=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');var nv=ap?String(e.value==null?'':e.value)+value:value;if(pd&&pd.set)pd.set.call(e,nv);else e.value=nv;}e.dispatchEvent(new w.Event('input',{bubbles:true}));e.dispatchEvent(new w.Event('change',{bubbles:true}));info.executed=true;return info;}"
                + "if(action==='select'){if(String(e.tagName)!=='SELECT')return {executed:false,reason:'not_select'};e.focus();e.value=value;if(e.value!==value)return {executed:false,reason:'option_not_found'};e.dispatchEvent(new w.Event('change',{bubbles:true}));info.executed=true;return info;}"
                + "if(action==='hover'){e.dispatchEvent(new w.MouseEvent('mouseover',{bubbles:true,view:w}));e.dispatchEvent(new w.MouseEvent('mouseenter',{bubbles:false,view:w}));info.executed=true;return info;}"
                + "if(action==='scroll_into_view'){info.executed=true;return info;}"
                + "return {executed:false,reason:'unsupported_action'};}";
    }

    public long diagnosticCursor() throws IOException { return locked(() -> diagnosticCursorLocked()); }
    private long diagnosticCursorLocked() throws IOException { ensureConnected(); enableDomains(); return client.eventCursor(); }

    public JsonObject diagnosticsSince(long cursor) { return locked(() -> diagnosticsSinceLocked(cursor)); }
    private JsonObject diagnosticsSinceLocked(long cursor) {
        JsonObject out = new JsonObject(); JsonArray console = new JsonArray(), failed = new JsonArray(), responses = new JsonArray();
        for (JsonObject event : client.eventsSince(tabSession(), "", cursor)) {
            String method = value(event,"method"); JsonObject p = event.has("params") ? event.getAsJsonObject("params") : event;
            if ("Runtime.consoleAPICalled".equals(method) && "error".equals(value(p,"type"))) console.add(p.deepCopy());
            if ("Runtime.exceptionThrown".equals(method)) console.add(p.deepCopy());
            if ("Network.loadingFailed".equals(method)) failed.add(p.deepCopy());
            if ("Network.responseReceived".equals(method)) {
                JsonObject response = p.getAsJsonObject("response"); responses.add(response.deepCopy());
                if (response.has("status") && response.get("status").getAsInt() >= 400) failed.add(response.deepCopy());
            }
        }
        boolean gap = client.hasEventGap(cursor);
        out.addProperty("eventsComplete", !gap); out.addProperty("cursor", cursor); out.addProperty("endCursor", client.eventCursor());
        out.add("consoleErrors", console); out.add("failedRequests", failed); out.add("responses", responses);
        out.addProperty("status", console.size()>0 || failed.size()>0 ? "failed" : gap ? "unknown" : "passed");
        out.addProperty("scope", "observed_events_only_not_future_errors"); return out;
    }

    public JsonObject visibleElement(String selector, String frame, int timeoutMs) throws IOException { return locked(() -> visibleElementLocked(selector, frame, timeoutMs)); }
    private JsonObject visibleElementLocked(String selector, String frame, int timeoutMs) throws IOException {
        return reliability().waitFor(selector, frame == null ? "" : frame, false, timeoutMs);
    }

    /** 固定语义交互入口；供验证工具复用，仍执行版本/登录/回执闩锁。 */
    public JsonObject verifiedClick(JsonObject args) throws IOException { return locked(() -> verifiedClickLocked(args)); }
    private JsonObject verifiedClickLocked(JsonObject args) throws IOException {
        return reliability().act("click",args);
    }

    public JsonObject pageSnapshot(String selector, String frame) throws IOException { return locked(() -> pageSnapshotLocked(selector, frame)); }
    private JsonObject pageSnapshotLocked(String selector, String frame) throws IOException {
        return reliability().probe(selector,frame==null?"":frame,false);
    }

    public JsonObject downloadStatus(String guid, Path file, int timeoutMs, java.util.function.Predicate<Path> allowed) throws Exception { return lockedCall(() -> downloadStatusLocked(guid, file, timeoutMs, allowed)); }
    private JsonObject downloadStatusLocked(String guid, Path file, int timeoutMs, java.util.function.Predicate<Path> allowed) throws Exception {
        return downloadStatus(guid,file,timeoutMs,allowed,null);
    }

    /**
     * 等一个下载到终态（内网浏览器方案 BR7）：guid 为空 = 配置下载目录之后最近开始的那个下载。
     * 到 completed 就走 {@link #downloadStatus} 的那套核验（文件稳定、大小和浏览器报的对得上、不是配置前就有的旧文件、SHA-256）；
     * canceled 回 failed；等到超时还没有终态（或者根本没看到下载开始）回 unknown——不猜它成没成。
     */
    public JsonObject downloadWait(String guid, Path dir, int timeoutMs, java.util.function.Predicate<Path> allowed, com.minion.core.tools.BackgroundWorkLedger ledger) throws Exception { return lockedCall(() -> downloadWaitLocked(guid, dir, timeoutMs, allowed, ledger)); }
    private JsonObject downloadWaitLocked(String guid, Path dir, int timeoutMs, java.util.function.Predicate<Path> allowed, com.minion.core.tools.BackgroundWorkLedger ledger) throws Exception {
        synchronized (downloadLock) {
        if (downloadDirectory == null) throw new IOException("请先配置受控下载目录（download_setup）");
        if (!downloadDirectory.equals(dir.toAbsolutePath().normalize()))
            throw new IOException("下载目录和 download_setup 配置的不一样（配置的是 " + downloadDirectory + "）");
        long end = BrowserReliability.deadline(timeoutMs), started = System.nanoTime();
        JsonObject seen;
        String state = "";
        do {
            checkWait(true);
            seen = latestDownload(guid);
            state = seen.has("progress") ? value(seen.getAsJsonObject("progress"), "state") : "";
            if ("completed".equals(state) || "canceled".equals(state)) {
                JsonObject begin = seen.getAsJsonObject("download"), progress = seen.getAsJsonObject("progress");
                String reported = value(progress, "filePath");
                Path file = reported.isEmpty() ? dir.toAbsolutePath().normalize().resolve(BrowserDownloadGuard.safeFilename(value(begin, "suggestedFilename")))
                        : Paths.get(reported).toAbsolutePath().normalize();
                long left = Math.max(0, (end - System.nanoTime()) / 1000000L);
                JsonObject out = downloadStatus(value(seen, "guid"), file, (int) Math.max(200, Math.min(left, timeoutMs)), allowed, ledger);
                out.addProperty("waitedMs", (System.nanoTime() - started) / 1000000L);
                return out;
            }
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        seen.addProperty("status", "unknown");
        seen.addProperty("reason", "等待超时（" + timeoutMs + " ms）：" + (seen.has("download")
                ? "浏览器报的状态还是 " + (state.isEmpty() ? "（报了开始，还没有进度）" : state)
                : "还没有看到下载开始（配置下载目录之后浏览器没有报 downloadWillBegin）"));
        return seen;
        }   // downloadLock
    }

    /** 某个下载（guid 为空：最近开始的那个）到现在的开始事件和最新进度；一个都没开始过就是空对象 */
    private JsonObject latestDownload(String guid) {
        JsonObject out = new JsonObject();
        JsonObject begin = null, progress = null;
        for (JsonObject e : client.allEventsSince(downloadCursor)) {
            JsonObject p = e.has("params") ? e.getAsJsonObject("params") : new JsonObject();
            if (!guid.isEmpty() && !guid.equals(value(p, "guid"))) continue;
            if (value(e, "method").endsWith("downloadWillBegin")) { begin = p; progress = null; }   // 同一个 guid 又报了一次开始：以最新的一次为准
            else if (value(e, "method").endsWith("downloadProgress") && begin != null && value(p, "guid").equals(value(begin, "guid"))) progress = p;
        }
        if (begin == null) return out;
        out.addProperty("guid", value(begin, "guid"));
        JsonObject association = downloadAssociation(value(begin, "guid"));
        if (association != null) out.add("association", association);
        if (dangerousDownloads.containsKey(value(begin, "guid"))) {
            out.addProperty("blocked", true); out.addProperty("reason", "危险文件类型已请求取消：" + dangerousDownloads.get(value(begin, "guid")));
        }
        out.add("download", begin.deepCopy());
        if (progress != null) out.add("progress", progress.deepCopy());
        return out;
    }

    /** 账本里的作业种类（停止时按前缀 browser: 分发到 {@link #requestDownloadCancel}） */
    public static final String DOWNLOAD_JOB_KIND = "browser:download";

    /**
     * W13：ledger 不为 null 时，把这次看到的下载登记进运行任务账本（右侧「运行」面板和别的后台作业一起看、一起停）。
     * 浏览器报什么就记什么：inProgress 记「等待外部」，completed 记「核验中」，canceled 记「已取消」；
     * guid 这一个的终态留给下面的核验结论，不替它收尾。账本只是登记，不改变核验口径。
     */
    public JsonObject downloadStatus(String guid, Path file, int timeoutMs, java.util.function.Predicate<Path> allowed, com.minion.core.tools.BackgroundWorkLedger ledger) throws Exception { return lockedCall(() -> downloadStatusLocked(guid, file, timeoutMs, allowed, ledger)); }
    private JsonObject downloadStatusLocked(String guid, Path file, int timeoutMs, java.util.function.Predicate<Path> allowed, com.minion.core.tools.BackgroundWorkLedger ledger) throws Exception {
        synchronized (downloadLock) {
        if (downloadDirectory == null) throw new IOException("请先配置受控下载目录");
        ArtifactVerifier.checkPath(file, allowed);
        if (!PathsGuard.inside(downloadDirectory.toString(), file)) throw new IOException("文件不在本次下载目录内");
        JsonObject out = new JsonObject(); out.addProperty("status","unknown"); out.addProperty("guid",guid);
        JsonObject association = downloadAssociation(guid);
        if (association != null) out.add("association", association);
        observeDownloads(ledger, guid);
        if (dangerousDownloads.containsKey(guid)) {
            out.addProperty("status", "failed"); out.addProperty("blocked", true);
            out.addProperty("reason", "危险文件类型已请求取消：" + dangerousDownloads.get(guid));
            activityFeed.recordDownload(guid, "", "", "失败", "");
            settleDownload(guid,com.minion.core.tools.BackgroundWorkLedger.CANCELLED,null,"危险文件类型，已请求取消"); return out;
        }
        // 下载事件是浏览器级的，不带 sessionId：扁平化附着下也必须跨会话看
        if (guid.isEmpty()) { JsonArray downloads = new JsonArray();
            for (JsonObject e : client.allEventsSince(downloadCursor)) if (value(e,"method").endsWith("downloadWillBegin")) downloads.add(e.getAsJsonObject("params").deepCopy());
            out.add("downloads", downloads); out.addProperty("reason","选择明确guid及其文件路径后核验；没有事件不等于完成"); return out;
        }
        JsonObject begin = null, progress = null;
        for (JsonObject e : client.allEventsSince(downloadCursor)) {
            String method = value(e,"method"); JsonObject p = e.has("params") ? e.getAsJsonObject("params") : new JsonObject();
            if (!guid.equals(value(p,"guid"))) continue;
            if (method.endsWith("downloadWillBegin")) begin=p;
            if (method.endsWith("downloadProgress")) progress=p;
        }
        if (begin != null) out.add("download",begin.deepCopy()); if (progress != null) out.add("progress",progress.deepCopy());
        out.addProperty("eventsComplete",!client.hasEventGap(downloadCursor));
        if (progress != null && "canceled".equals(value(progress,"state"))) {
            activityFeed.recordDownload(guid, "", "", "已取消", "");
            out.addProperty("status","failed"); settleDownload(guid,com.minion.core.tools.BackgroundWorkLedger.CANCELLED,null,"浏览器报告下载已取消"); return out;
        }
        if (begin==null || progress==null || !"completed".equals(value(progress,"state")) || client.hasEventGap(downloadCursor)) {
            out.addProperty("reason","下载事件缺失/未完成/截断，不能认定完成"); return out;
        }
        JsonObject receipt;
        try {
            String actual = value(progress,"filePath");
            if (!actual.isEmpty() ? !Paths.get(actual).toAbsolutePath().normalize().equals(file.toAbsolutePath().normalize())
                    : !BrowserDownloadGuard.safeFilename(value(begin,"suggestedFilename")).equals(file.getFileName().toString())) throw new IOException("guid与文件名不匹配，不能将其他文件当下载成果");
            receipt = ArtifactVerifier.stableFile(file,500,timeoutMs,allowed);
            long size = receipt.get("size").getAsLong();
            String baseline=existingDownloads.get(file.toAbsolutePath().normalize());
            if(baseline!=null&&baseline.equals(size+"|"+receipt.get("modifiedAt").getAsLong()))throw new IOException("文件与下载配置前相同，不能将已有文件冒充新下载");
            if (progress.has("receivedBytes") && progress.get("receivedBytes").getAsLong()!=size) throw new IOException("实际文件大小与下载接收字节不符");
            if (progress.has("totalBytes") && progress.get("totalBytes").getAsLong()>0 && progress.get("totalBytes").getAsLong()!=size) throw new IOException("下载总字节不符");
        } catch (IOException verificationFailed) {   // 核验没过：账本里记失败，不能留着“浏览器说完成了”
            activityFeed.recordDownload(guid, "", "", "失败", file.toString());
            settleDownload(guid,com.minion.core.tools.BackgroundWorkLedger.FAILED,null,"下载没有通过核验："+verificationFailed.getMessage());
            throw verificationFailed;
        }
        out.add("file",receipt); out.addProperty("status","passed"); out.addProperty("scope","cdp_completed_and_stable_file_not_content_validation");
        activityFeed.recordDownload(guid, "", "", "已完成（已核验）", file.toString());
        settleDownload(guid,com.minion.core.tools.BackgroundWorkLedger.COMPLETED,file.toString(),
                "CDP 报告 completed 且文件稳定（大小 / 修改时间 / SHA-256 见回执）；不含内容校验");
        return out;
        }   // downloadLock
    }

    /** 一件已登记的下载：票据可能为 null（账本不可用），done = 已经记过终态 */
    private static final class TrackedDownload { Object ticket; String state = ""; boolean done; }
    private final java.util.Map<String, TrackedDownload> trackedDownloads = new java.util.HashMap<String, TrackedDownload>();
    /** 下载相关的会话级状态（目录、游标、已有文件、登记过的下载）的小锁：拿它的顺序永远在页签锁 / 结构锁之后 */
    private final Object downloadLock = new Object();
    private com.minion.core.tools.BackgroundWorkLedger downloadLedger;

    /** 浏览器报过的每个下载：没登记的登记，状态变了的更新；except 这个的终态由核验结论给 */
    private void observeDownloads(com.minion.core.tools.BackgroundWorkLedger ledger, String except) {
        if (ledger == null) return;
        downloadLedger = ledger;
        java.util.LinkedHashMap<String,JsonObject> begins = new java.util.LinkedHashMap<String,JsonObject>();
        java.util.LinkedHashMap<String,JsonObject> latest = new java.util.LinkedHashMap<String,JsonObject>();
        for (JsonObject e : client.allEventsSince(downloadCursor)) {
            String method = value(e,"method"); JsonObject p = e.has("params") ? e.getAsJsonObject("params") : new JsonObject();
            if (method.endsWith("downloadWillBegin")) begins.put(value(p,"guid"), p);
            else if (method.endsWith("downloadProgress")) latest.put(value(p,"guid"), p);
        }
        for (java.util.Map.Entry<String,JsonObject> entry : begins.entrySet()) {
            String guid = entry.getKey(); JsonObject progress = latest.get(guid);
            if (progress == null) continue;   // 只有开始事件、浏览器还没报过它的状态
            TrackedDownload tracked = trackedDownloads.get(guid);
            if (tracked != null && tracked.done) continue;
            String state = value(progress,"state");
            if (tracked == null) {
                tracked = new TrackedDownload();
                // 登记那一刻就是“进行中”的：started 已经带着这个状态，下面不必再补一条相同的更新
                tracked.state = "inProgress".equals(state) ? state : "";
                tracked.ticket = ledger.started(DOWNLOAD_JOB_KIND,"浏览器下载："+value(entry.getValue(),"suggestedFilename"),guid,null,
                        com.minion.core.tools.BackgroundWorkLedger.WAITING_EXTERNAL,downloadDetail(progress));
                trackedDownloads.put(guid, tracked);
            }
            if (state.equals(tracked.state)) continue;
            tracked.state = state;
            if (tracked.ticket == null) continue;
            if ("inProgress".equals(state)) {
                ledger.update(tracked.ticket,com.minion.core.tools.BackgroundWorkLedger.WAITING_EXTERNAL,null,downloadDetail(progress));
            } else if ("completed".equals(state)) {
                // 没经 download_status 核验的下载不能记成完成：停在「核验中」，等模型核验；不核验就一直停着（重启后转 unknown）
                ledger.update(tracked.ticket,com.minion.core.tools.BackgroundWorkLedger.VERIFYING,null,
                        "浏览器报告下载完成；尚未经 download_status 核验文件是否完好");
            } else if (!guid.equals(except)) {
                settleDownload(guid,"canceled".equals(state)?com.minion.core.tools.BackgroundWorkLedger.CANCELLED
                        :com.minion.core.tools.BackgroundWorkLedger.FAILED,null,"浏览器报告下载没有完成（state="+state+"）");
            }
        }
    }

    /** 给某个下载记终态；没登记过（或账本不可用）时只标 done，不补写 */
    private void settleDownload(String guid,String status,String resultPath,String detail) {
        TrackedDownload tracked = trackedDownloads.get(guid);
        if (tracked == null || tracked.done) return;
        tracked.done = true;
        if (tracked.ticket != null) downloadLedger.update(tracked.ticket,status,resultPath,detail);
    }

    private static String downloadDetail(JsonObject progress) {
        String detail = "浏览器报告状态：" + value(progress,"state");
        if (progress.has("receivedBytes")) detail += "；已接收 " + progress.get("receivedBytes").getAsLong() + " 字节";
        if (progress.has("totalBytes") && progress.get("totalBytes").getAsLong() > 0) detail += " / 共 " + progress.get("totalBytes").getAsLong() + " 字节";
        return detail;
    }

    /**
     * 请求浏览器取消某个下载（Browser.cancelDownload）。不占会话锁：面板线程调它时，模型线程可能正拿着锁做别的浏览器操作。
     * 只表示“请求已送达”，下载是否真的停下要等浏览器的 canceled 事件。浏览器没连上返回 false。
     */
    /** P1-4：只读查询浏览器当前报告的 guid 下载进度状态（不重复发送取消命令）；无记录或未知返回空串。 */
    public String browserDownloadProgressState(String guid) {
        String g = guid == null ? "" : guid.trim();
        if (g.isEmpty()) return "";
        JsonObject latest = latestDownload(g);
        return latest.has("progress") && latest.get("progress").isJsonObject()
                ? value(latest.getAsJsonObject("progress"), "state") : "";
    }

    public boolean requestDownloadCancel(String guid) {
        if (guid == null || guid.trim().isEmpty() || !client.isConnected()) return false;
        JsonObject params = new JsonObject(); params.addProperty("guid", guid);
        try { browserCommand("Browser.cancelDownload", params); return true; }
        catch (IOException | RuntimeException notDelivered) { return false; }
    }

    private static String truncate(String s, int n) {
        return s.length() > n ? s.substring(0, n) + "..." : s;
    }
}
