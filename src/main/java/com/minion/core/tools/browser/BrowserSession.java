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
import com.minion.core.tools.dev.ArtifactVerifier;
import com.minion.core.tools.PathsGuard;
import com.minion.core.tools.ToolArguments;
import com.minion.core.tools.browser.cursor.BrowserAgentActionEvent;
import com.minion.core.tools.browser.cursor.BrowserAgentActionHub;
import com.minion.core.tools.browser.cursor.BrowserAgentActionNames;

/**
 * 浏览器会话:懒启动 Chrome、封装 CDP 命令、网络/console 事件查询。
 * 应用内单例(BrowserSession 非线程安全,工具执行已串行化)。
 *
 * <p>连接有两种形态。「直连」连的是单个页面的调试端点，整条连接只服务一个页签（测试替身与老路径）。
 * 「扁平化附着」连浏览器级端点，一条连接上用 Target.attachToTarget(flatten=true) 挂多个页签，
 * 每个页签各有自己的会话与 AX 快照，切换页签不断线；跨进程 iframe（OOPIF）由 Target.setAutoAttach
 * 自动挂到所属页签的会话下。两条路径对外的方法完全一样。</p>
 */
public class BrowserSession {

    /** 一次页签作用域内的调用 */
    public interface TabCall<T> { T run() throws IOException; }

    /** 一个页签（或扁平化附着后的一个 Target/Session）；直连时只有一个 targetId 为空串的页签 */
    private static final class Tab {
        final String targetId;
        String sessionId;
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
    /** 当前这一次动作的发射句柄；动作方法都在会话锁里串行跑，普通字段就够。没有动作时是空句柄 */
    private volatile BrowserAgentActionHub.Action cursorAction = BrowserAgentActionHub.Action.none();
    /** 最近一个已知指针 CSS 坐标（供无自身坐标的 scroll / 导航提示锚点使用，不碰 CDP） */
    private volatile boolean hasLastCursorCss;
    private volatile double lastCursorCssX, lastCursorCssY;
    /** 站点策略 / 危险动作（tools.json 的 browser.allowedOrigins / deniedOrigins / dangerousPatterns；BR8）。默认 = 没有任何限制 */
    private volatile BrowserPolicy policy = BrowserPolicy.none();
    /** 这一下调用是要离开当前页面（open / back）：当前页面在策略里是什么待遇，不关这次导航的事。公开方法都是 synchronized 的，普通字段就够 */
    private boolean leaving;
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
    private volatile Tab current;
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
    BrowserReliability reliability() { return current == null ? noTab : reliabilityFor(current.targetId); }

    /**
     * 用户在右侧面板上点了「接管」（内网浏览器方案 BR13）：按整个浏览器记——暂停 / 不确定是按页签记的，用户接管却是整个浏览器的事。
     * 用户在动手期间，模型的动作落到哪个页签上都要停（{@link #assertAutomaticAllowed}、{@link #checkLatch}、{@link #assertAutomaticAllowedOn} 三个闸口都查它），
     * 直到用户点「继续」。不落盘：minion 重启之后就没有了。
     */
    private volatile boolean userTakeover;
    private volatile long userTakeoverExpiresAt;
    static final long USER_TAKEOVER_TTL_MS = 15 * 60 * 1000L;
    static boolean takeoverExpired(long expiresAt, long now) { return expiresAt > 0 && expiresAt < now; }
    /** 亲手在面板上点的按钮（{@link #asUser}）在这条线程上：用户正在接管时照做——接管拦的是模型的自动动作，不拦用户自己 */
    private final ThreadLocal<Boolean> userDriving = new ThreadLocal<Boolean>();

    boolean userTakeover() { return userTakeover; }

    /** 闸口：用户正在接管就拒绝模型的动作（面板上用户亲手点的除外） */
    private void refuseDuringUserTakeover() throws IOException {
        if (!userTakeover || userDriving.get() != null) return;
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
     * 要拿会话的锁：只能在后台线程上调（界面上不能等一个正在跑的浏览器工具）。
     */
    public synchronized JsonObject pauseForUserTakeover() throws IOException {
        if (current == null) throw new IOException("还没有打开任何页面，没有可以接管的浏览器会话");
        userTakeover = true;
        userTakeoverExpiresAt = System.currentTimeMillis() + USER_TAKEOVER_TTL_MS;
        return latchState();
    }

    /**
     * 用户在面板上点了「继续」：核对当前页稳不稳（还在跳转 / 停在登录页 / 还有登录验证码控件就拒绝并说清原因），稳就记一条回执、
     * 清掉「用户接管」。这个页签原来的登录暂停照旧留着，要模型按规矩 resume。同样只能在后台线程上调。
     */
    public synchronized JsonObject resumeFromUserTakeover() throws IOException {
        if (!userTakeover) throw new IOException("当前没有「用户接管」，不能从面板上继续");
        if (current == null) throw new IOException("还没有打开任何页面，没有可以继续的浏览器会话");
        if (takeoverExpired(userTakeoverExpiresAt, System.currentTimeMillis()))
            throw new IOException("这次接管已超过 15 分钟，旧恢复授权已过期；请重新点「接管」核对当前页面，再点「继续」");
        JsonObject scene = reliability().userTakeoverFinished();
        userTakeover = false; userTakeoverExpiresAt = 0;
        JsonObject out = latchState(); out.addProperty("userTakeoverDone", true); out.add("page", scene); return out;
    }

    /** 给模型和面板看的闩锁状态：当前页签自己的暂停 / 不确定，加上整个浏览器的「用户接管」（只读内存，不探页面） */
    public synchronized JsonObject latchState() {
        JsonObject out = reliability().state();
        if (userTakeover) {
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
            Tab tab = current;
            if (userTakeover && (reliabilityByTab.containsKey(targetId)
                    || tab != null && targetId.equals(tab.targetId))) return "浏览器由你接管中";
            r = reliabilityByTab.get(targetId);
        } else {
            if (userTakeover) return "浏览器由你接管中";
            Tab tab = current;
            r = tab == null ? noTab : reliabilityByTab.get(tab.targetId);
        }
        if (r != null && r.waitingForUser()) return "浏览器等待人工处理";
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
    public synchronized void assertAutomaticAllowed() throws IOException {
        forgetSettledInterrupted();
        refuseDuringUserTakeover();
        String where = tabUrl(current);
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
        reliability().pause("需要登录：当前在登录页（" + reason + "）：" + where + "。" + LOGIN_HINT);
        throw new IOException(reliability().state().toString());
    }

    /**
     * 登录态检查（{@code ensure_login}）。带了锚点（登录成功后才有的唯一可见元素）就按锚点算：可见 = 已登录；没带按通用规则
     * （{@link BrowserLogin}：地址像登录页，或者页面有可见的登录 / 验证码控件）。看着是登录了返回 {@code loggedIn=true}；
     * 否则暂停会话（记下锚点，resume 不带 selector 就用它）并返回 {@code loggedIn=false} + 原因 + resumeToken。不看暂停状态——暂停了正是要用它。
     * 还没打开任何页面时不暂停，只报「先 open」。
     */
    public synchronized JsonObject ensureLogin(String anchor, String frame) throws IOException {
        forgetSettledInterrupted();
        JsonObject out = new JsonObject();
        if (!client.isConnected() || current == null) {
            out.addProperty("loggedIn", false);
            out.addProperty("loginProblem", "还没有打开任何页面；先 Browser open，再 ensure_login");
            return out;
        }
        String url = currentPageUrl(), live = "";
        JsonObject page = null;
        try {
            // 页面停在弹窗上时不探（探测本身会被弹窗挡住，内网浏览器方案 BR3）：只按地址判
            if (client.rawPendingDialog(current.sessionId) == null) {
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
        JsonObject paused = reliability().pause("需要登录：" + problem + "。" + LOGIN_HINT, anchor);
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
    public synchronized BrowserSite currentSite() {
        BrowserSiteStore store = sites;
        return store == null ? null : store.match(currentPageUrl());
    }

    /** 给模型 / 面板的站点摘要：{id, name, notes（截到 600 字）, denyClickText}；当前页面不属于任何站点 = null */
    public synchronized JsonObject siteSummary() {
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
    public synchronized BrowserPolicy dangerPolicy() {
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
        return siteLocks.run(SiteLockManager.site(tabUrl(current)), siteLockTimeoutMs, call::run);
    }

    /** 给 status 看的：开没开、等多久、当前页签在哪个站点、那个站点现在有没有人拿着 / 几个在排队 */
    JsonObject siteLockStatus() throws IOException {
        JsonObject out = new JsonObject();
        out.addProperty("timeoutMs", siteLockTimeoutMs);
        if (siteLockTimeoutMs <= 0) return out;
        String site = SiteLockManager.site(tabUrl(current));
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
    public synchronized void noteDownloadAction(String kind, String targetId) {
        String target = targetId == null || targetId.trim().isEmpty() ? current == null ? "" : current.targetId : targetId.trim();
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
    public synchronized JsonObject hostFacts() {
        JsonObject out = automationState();
        out.addProperty("url", currentPageUrl()); out.addProperty("origin", currentOrigin());
        pruneDownloadAssociations();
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
        out.add("downloads", downloads);
        return out;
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
        if (tab == current && !currentUrl.isEmpty()) return currentUrl;
        if (!flatten || tab.targetId.isEmpty() || !client.isConnected()) return "";
        for (JsonObject t : pageTargets())
            if (tab.targetId.equals(value(t, "targetId")) && "page".equals(value(t, "type"))) { tab.url = value(t, "url"); break; }
        return tab.url;
    }

    /** 当前页签所在的源（给审计记站点用）；不知道是空串 */
    public synchronized String currentOrigin() {
        String where;
        try { where = tabUrl(current); } catch (IOException | RuntimeException unknown) { where = ""; }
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
            if (current != null) {
                current.url = url;
                current.navigatedSinceSnapshot = true;
                current.focusStale = true;
            }
            agentActions.advanceEpoch("页面跳转");   // 可视化光标：旧页面上的指针、轨迹作废
            return;
        }
        Tab tab = tabBySession.get(sessionId);
        if (tab != null && sessionId != null && sessionId.equals(tab.sessionId)) {
            tab.url = url;
            tab.navigatedSinceSnapshot = true;
            tab.focusStale = true;
            if (tab == current) agentActions.advanceEpoch("页面跳转");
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
        Tab tab = current;
        if (tab == null) return currentUrl;
        if (client.rawPendingDialog(tab.sessionId) != null) return currentUrl;
        return pageInfoUrl();
    }

    /** 导航完成之后按落地地址过一遍策略：重定向到清单之外的，页面是打开了，但从这一句起这个页面上的动作都不执行 */
    private void checkLanded() throws IOException {
        if (!policy.restricted()) return;
        String landed = landedUrl();
        currentUrl = landed;
        if (current != null) current.url = landed;
        checkSitePolicy(landed);
    }

    /** 当前页签按站点策略不放行的原因；放行、没配策略、不知道在哪个地址 = null */
    public synchronized String policyRefusal() {
        if (!policy.restricted()) return null;
        try {
            String where = tabUrl(current);
            if (where.isEmpty()) return null;
            BrowserPolicy.Decision decision = policy.check(where);
            return decision.allowed ? null : decision.reason;
        } catch (IOException | RuntimeException unknown) { return null; }
    }

    /** 当前页签所在的地址（给审计记「哪一次动作落在哪个页面」用）；不知道是空串。只读已记下的，不问浏览器 */
    public synchronized String currentPageUrl() { return current != null && !current.url.isEmpty() ? current.url : currentUrl; }
    /** 当前页签的暂停 / 不确定状态（带页签 id），加上整个浏览器的「用户接管」（内网浏览器方案 BR13） */
    public synchronized JsonObject automationState() {
        JsonObject state = latchState();
        state.addProperty("tab", current == null ? "" : current.targetId);
        return state;
    }

    /** 是否连在浏览器级端点上（一条连接多个页签） */
    public synchronized boolean isFlatten() { return flatten; }

    /** 放弃这条会话（配置变更/退出）：只断开自己的调试连接，不关用户自己启动的 Chrome；清掉 HUD 监听与回执线程 */
    public synchronized void close() {
        closed = true;
        try { agentActions.close("会话关闭"); } catch (RuntimeException ignored) { /* 可视化收尾失败不影响断开 */ }
        synchronized (activityLock) {
            activityListeners.clear();
            if (activityThrottle != null) { activityThrottle.close(); activityThrottle = null; }
        }
        receiptWorker.shutdownNow();
        client.disconnect();
        current = null; userTakeover = false; userTakeoverExpiresAt = 0; lastDownloadAction = null;
        downloadAssociations.clear(); dangerousDownloads.clear(); dangerousDownloadTimes.clear();
        tabs.clear(); tabsById.clear(); tabBySession.clear(); frameBySession.clear(); autoAttachRequested.clear();
        reliabilityByTab.clear(); forgetPages();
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
        BrowserAgentActionHub.Action previous = cursorAction;
        Tab tab = current;
        cursorAction = agentActions.begin(BrowserAgentActionNames.label(action), BrowserAgentActionNames.phase(action))
                .on(tab == null ? "" : tab.targetId);
        return previous;
    }

    void cursorEnd(BrowserAgentActionHub.Action previous) {
        cursorAction.end();
        cursorAction = previous;
    }

    /** 当前这一次动作的发射句柄（选择器路径的 BrowserReliability 用；没有动作时是空句柄） */
    BrowserAgentActionHub.Action cursor() { return cursorAction; }

    void noteCursorCss(double x, double y) {
        if (!Double.isNaN(x) && !Double.isInfinite(x) && !Double.isNaN(y) && !Double.isInfinite(y)) {
            lastCursorCssX = x; lastCursorCssY = y; hasLastCursorCss = true;
        }
    }

    private boolean cursorEmittingNow() { return agentActions.isEnabled() && agentActions.subscriptionCount() > 0; }

    /** 光标锚点 CSS 坐标：优先最近指针位置，否则取主视口中心（仅在已有光标订阅者时读布局视口；取不到退回 800x600 的中心） */
    double[] cursorAnchorCss() {
        if (hasLastCursorCss) return new double[]{lastCursorCssX, lastCursorCssY};
        Tab tab = current;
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
            cursorAction.aim(plan.rectX + plan.rectW / 2.0, plan.rectY + plan.rectH / 2.0,
                    BrowserAgentActionEvent.RECT_CENTER_ESTIMATE);
        }
    }

    /** 明确未执行：detail 只放 minion 自己写的拒绝原因（不放假动作从页面读回来的文字） */
    private void cursorFail(String detail) {
        String reason = detail == null ? "" : detail.trim();
        if (reason.startsWith("AX 动作明确未执行: ")) reason = reason.substring("AX 动作明确未执行: ".length());   // NotExecuted 自己带的前缀
        cursorAction.result(false, true, reason.isEmpty() ? "未执行" : "未执行：" + reason);
    }

    private void cursorPending(String statusText) {
        cursorAction.result(false, false, statusText);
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

    /** 后台线程：按目标 cssRect 扩边 48px 裁局部缩略图；PNG 只留内存。等当前动作释放会话锁后再截，不挡主流程 */
    private synchronized void captureReceipt(BrowserActivity activity) {
        if (closed || current == null || !client.isConnected() || activity == null || !activity.hasRect()) return;
        // 锁内核对活动归属：跨页签 / 空 targetId 不能截当前页签冒充原会话回执
        if (activity.targetId == null || activity.targetId.isEmpty() || !activity.targetId.equals(current.targetId)) return;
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
                if(tab==null&&current!=null&&java.util.Objects.equals(sessionId,current.sessionId))tab=current;
                if(tab!=null)tab.crashed=true;
            }
        });
        // 页面 target 的开、变、关（Target.setDiscoverTargets 之后才有）：只碰并发表，读线程上不能去拿会话的锁
        client.setTargetListener(new CdpClient.TargetListener() {
            @Override public void targetCreated(JsonObject info) { notePage(info); }
            @Override public void targetInfoChanged(JsonObject info) { notePage(info); }
            @Override public void targetDestroyed(String targetId) { SeenPage gone = pages.get(targetId); if (gone != null) gone.closed = true; }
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
        pages.clear(); popupsReportedUpTo.clear(); discoveryOn = false;
    }

    // 注意:AgentLoop 同回合并行执行工具,公开方法用 synchronized 串行化,
    // 避免多个工具并发触发 ensureConnected 的双连接竞态。

    private void ensureConnected() throws IOException {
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
        agentActions.advanceEpoch("连接浏览器");
        if(downloadDirectory!=null)restoreDownloadBehavior();
    }
    private void restoreDownloadBehavior() throws IOException {
        JsonObject p=new JsonObject();p.addProperty("behavior","allow");p.addProperty("downloadPath",downloadDirectory.toString());p.addProperty("eventsEnabled",true);
        try{browserCommand("Browser.setDownloadBehavior",p);}catch(IOException oldChrome){cmd("Page.setDownloadBehavior",p);}
        downloadCursor=client.eventCursor();
    }

    /** 扁平化下选定默认页签：附着模式用 minion 自己开的页签（没有就开一个），启动模式用第一个页面 */
    private void ensureCurrentTab() throws IOException {
        if (current != null && !current.detached) return;
        current = null;
        if (launcher.attachOnly()) {
            Tab owned = ownedTargetId.isEmpty() ? null : attachExisting(ownedTargetId, false);
            if (owned == null) {
                JsonObject p = new JsonObject(); p.addProperty("url", "about:blank");
                String id = value(browserCommand("Target.createTarget", p), "targetId");
                if (id.isEmpty()) throw new IOException("无法在已运行的 Chrome 里打开页签");
                ownedTargetId = id;
                owned = attach(id, "about:blank");
            }
            current = owned;
        } else {
            JsonObject first = firstPageFromList();
            String firstId = first == null ? firstPageTarget() : value(first, "id");
            if (firstId.isEmpty()) throw new IOException("Chrome 里没有可用的页面标签");
            current = attach(firstId, first == null ? "" : value(first, "url"));
        }
        client.setDefaultSession(current.sessionId);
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
        tabs.put(targetId, tab); tabsById.put(targetId, tab);
        tabBySession.put(sessionId, tab);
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
    public synchronized String dialogPolicy() { return dialogPolicy; }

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

    private synchronized void noteHandled(String sessionId, JsonObject dialog, String how) {
        JsonObject entry = dialog.deepCopy();
        entry.addProperty("handled", how);
        handledDialogs.add(entry);
        if (handledDialogs.size() > 20) handledDialogs.remove(0);
        activityFeed.dialogAnswered(sessionId, value(dialog, "url"), value(dialog, "type"), value(dialog, "message"),
                "agent", how);
    }

    /** 当前页签（含它下面跨进程 iframe 的会话）上挂着的弹窗；没有 = null */
    public synchronized JsonObject pendingDialog() {
        return current == null ? null : pendingDialogOf(current);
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
    public synchronized JsonObject handleDialog(boolean accept, String promptText) throws IOException {
        Tab tab = current;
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
        reliabilityFor(tab.targetId).pause("页面弹窗已经关了（不是 minion 处理的），被打断的「" + was.kind + "」没有核对回执；人工核对后 resume");
    }

    /** 当前页签上有没有「弹窗已经关了、却没人续做」的被打断动作（有就按上面的办法收尾）：处理别的弹窗之前、看状态之前、允许自动操作之前都要过一遍 */
    synchronized void forgetSettledInterrupted() {
        if (current != null) forgetSettledInterrupted(current);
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
            after = was.target != null ? receiptProbe(was.args, was.receiptSelector, false) : r.probe(was.receiptSelector, was.frame, false);
            if (BrowserReliability.bool(after, "authRequired")) throw new IOException("动作后登录失效/验证码");
            if (BrowserReliability.matches(after, text(was.args, "receiptText"))) return after;
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("动作后回执等待超时: " + after);
    }

    /** 从这里起替用户处理过哪些弹窗（给动作结果带上） */
    synchronized int dialogMark() { return handledDialogs.size(); }

    synchronized JsonArray dialogsSince(int mark) {
        JsonArray out = new JsonArray();
        for (int i = mark; i < handledDialogs.size(); i++) out.add(handledDialogs.get(i));
        return out;
    }

    /** selector 路径的动作被弹窗打断（BrowserReliability.act 里那句 evaluate 中的 e.click() 触发的）：记到当前页签上，弹窗处理之后接着核对回执 */
    synchronized void noteInterrupted(String action, JsonObject args, String receiptSelector, String frame, int timeoutMs, CdpClient.DialogInterrupted opened) {
        if (current == null) return;
        current.interrupted = new Interrupted(opened, "selector_" + action, args.deepCopy(), receiptSelector, frame, timeoutMs, null, 0, null, "", "");
    }

    /** 浏览器级命令（Target.* / Browser.*）：扁平化走浏览器会话，直连走页面连接 */
    private JsonObject browserCommand(String method, JsonObject params) throws IOException {
        return flatten ? client.command(CdpClient.BROWSER, method, params) : client.command(method, params);
    }

    /** Network/Runtime 事件域启用(幂等):网络记录与 console 日志的前提 */
    private void enableDomains() throws IOException {
        Tab tab = current;
        if (tab == null || tab.domainsEnabled) return;
        // 刚连上 / 刚切过来的页签：闸口（assertAutomaticAllowed）跑的时候它还不存在，地址是附着时才知道的——在这里补判一次站点策略
        // （内网浏览器方案 BR8）。要离开当前页面的 open / back 不算
        if (!leaving) { String where = tabUrl(tab); if (!where.isEmpty()) checkSitePolicy(where); }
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
        Tab tab = current;
        if (tab == null || tab.helperInjected) return;
        JsonObject params = new JsonObject();
        params.addProperty("expression", SET_VALUE_HELPER);
        params.addProperty("returnByValue", true);
        cmd("Runtime.evaluate", params);
        tab.helperInjected = true;
    }

    private JsonObject cmd(String method, JsonObject params) throws IOException {
        return cmd(current, method, params);
    }

    /** 在页签会话上发命令；直连（sessionId 为 null）等同不带 sessionId。页面上挂着弹窗时直接拒绝，不发出去等超时 */
    private JsonObject cmd(Tab tab, String method, JsonObject params) throws IOException {
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        noDialogOn(tab.sessionId);
        return client.command(tab.sessionId, method, params);
    }

    /** 在某个 frame 上发命令：frame 有自己的会话（跨进程 iframe）就用它，否则用页签会话 */
    JsonObject cmdInFrame(String frameSessionId, String method, JsonObject params) throws IOException {
        Tab tab = current;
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
    String mainSession() { return current == null ? null : current.sessionId; }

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
    public synchronized JsonObject receiptProbe(JsonObject args, String selector, boolean interactive) throws IOException {
        String label = text(args, "receiptFrame").trim().toLowerCase(Locale.ROOT);
        String frameSelector = text(args, "frameSelector");
        if (label.isEmpty()) return reliability().probe(selector, frameSelector, interactive);
        if (!frameSelector.isEmpty()) throw new IOException("frameSelector 与 receiptFrame 只能指定一个");
        AccessibilitySnapshot snapshot = current == null ? null : current.accessibilitySnapshot;
        if (snapshot == null) throw new IOException("ref 动作需要先执行 ax_snapshot；未执行");
        if (label.startsWith("f")) label = label.substring(1);
        int index = -1;
        try { index = Integer.parseInt(label); } catch (RuntimeException invalid) { index = -1; }
        List<AccessibilitySnapshot.Frame> frames = snapshot.frames();
        if (index < 1 || index >= frames.size()) throw new IOException("receiptFrame 不是本次快照里的 frame: " + label);
        return reliability().probeIn(frames.get(index), selector, interactive);
    }

    /** 同 {@link #receiptProbe} 的探测范围，等到元素真正可见为止 */
    public synchronized JsonObject receiptWait(JsonObject args, String selector, int timeout) throws IOException {
        if (text(args, "receiptFrame").trim().isEmpty()) return reliability().waitFor(selector, text(args, "frameSelector"), false, timeout);
        long end = BrowserReliability.deadline(timeout);
        JsonObject last;
        do {
            last = receiptProbe(args, selector, false);
            if (BrowserReliability.bool(last, "authRequired")) {
                reliability().pause("检测到可见登录/验证码控件，需要人工接管");
                throw new IOException(reliability().state().toString());
            }
            if (BrowserReliability.bool(last, "visible")) return last;
            ArtifactVerifier.pause(100);
        } while (System.nanoTime() < end);
        throw new IOException("等待真正可见/可交互元素超时: " + last);
    }

    /** 在指定页签上执行一次调用；targetId 为空用默认页签。别的会话切页签不影响这里。 */
    public synchronized <T> T onTab(String targetId, TabCall<T> call) throws IOException {
        ensureConnected();
        Tab tab = current;
        if (targetId != null && !targetId.isEmpty() && !targetId.equals(tab.targetId)) tab = lookupTab(targetId);
        Tab previous = current;
        if (tab != previous) {
            current = tab;
            client.setDefaultSession(tab.sessionId);
            enableDomains();
        }
        try { return call.run(); }
        finally {
            if (previous != null && previous != current) {
                current = previous;
                client.setDefaultSession(previous.sessionId);
            }
        }
    }

    /**
     * 一个 minion 会话的 5 个浏览器工具共用一个 handle：第一次调用时绑定当时的默认页签，
     * 之后别的会话 switch_tab 不会把它带走；本会话自己 switch_tab / 传 targetId 才会改绑。
     */
    public synchronized <T> T withHandle(BrowserTabHandle handle, TabCall<T> call) throws IOException {
        // 没有页签绑定（固定 session 的用法）就不在这里建连接：参数校验类的失败应该先于「浏览器启动失败」
        if (handle == null) return call.run();
        if (!handle.bound()) {
            ensureConnected();
            handle.bind(current == null ? "" : current.targetId);
        }
        try { return onTab(handle.targetId(), call); }
        catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("标签页不存在")) handle.reset();
            throw e;
        }
    }

    /**
     * 同 {@link #withHandle}，只是这一次调用指定了页签（动作参数里的 targetId）：先确认那个页签还在，才把绑定改过去。
     * 页签不存在时直接报「标签页不存在」，原来的绑定原样留着（以前是先改绑再报错，一次手误就把有效的绑定冲掉了）。
     */
    public synchronized <T> T withHandle(BrowserTabHandle handle, String targetId, TabCall<T> call) throws IOException {
        if (targetId == null || targetId.isEmpty()) return withHandle(handle, call);
        ensureConnected();
        Tab tab = targetId.equals(current.targetId) ? current : lookupTab(targetId);   // 不存在就在这里抛「标签页不存在」
        if (handle != null) handle.bind(tab.targetId);
        return withHandle(handle, call);
    }

    private Tab lookupTab(String targetId) throws IOException {
        if (!flatten) { switchLegacy(targetId); return current; }
        Tab tab = tabs.get(targetId);
        if (tab != null && !tab.detached) return tab;
        Tab found = attachExisting(targetId, true);
        return found;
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
        Tab tab = current;
        if (tab == null) return;
        tab.accessibilitySnapshotVersion++;
        observationEpoch.incrementAndGet();
        tab.accessibilitySnapshot = null;
        tab.navigatedSinceSnapshot = true;
        tab.focusStale = true;
        tab.focusOutside = true;
        tab.visualObservation = null;
    }

    public synchronized String open(String url) throws IOException {
        // 站点策略看的是要去的地方，不是现在所在的页面（不然被拒之后连离开都不行）；闩锁照旧（内网浏览器方案 BR8）。
        // 放在建连接之前：参数层面的拒绝先于「浏览器启动失败」
        checkLatch();
        checkSitePolicy(url);
        leaving = true;
        try {
            String opened = navigate(url);
            // 打开来就是登录页（登录过期被跳到 SSO 之类）：这一次 open 就带回暂停状态和 resumeToken，不等下一个动作才发现（内网浏览器方案 BR9）
            checkLoginPage(tabUrl(current));
            return opened;
        } finally { leaving = false; }
    }

    private String navigate(String url) throws IOException {
        ensureConnected();
        enableDomains();
        JsonObject params = new JsonObject();
        params.addProperty("url", url);
        JsonObject navigation = cmd("Page.navigate", params);
        if (navigation.has("errorText")) throw new IOException("导航失败: " + navigation.get("errorText").getAsString());
        current.helperInjected = false;
        invalidateAccessibilitySnapshot();
        currentUrl = url;
        if (current != null) current.url = url;
        if (navigation.has("loaderId")) waitForLoader(navigation.get("loaderId").getAsString(),15000);
        waitForPage(15000);
        checkLanded();   // 重定向到清单之外的：页面是打开了，但从这一句起这个页面上的动作都不执行
        return "已打开: " + url;
    }

    public synchronized String back() throws IOException {
        checkLatch();   // 后退去哪由历史决定：落地地址在导航之后判（BR8）
        leaving = true;
        try {
            ensureConnected();
            enableDomains();
            JsonObject history = cmd("Page.getNavigationHistory", new JsonObject());
            int index = history.get("currentIndex").getAsInt();
            if (index <= 0) throw new IOException("没有可后退的历史页面");
            JsonObject back = new JsonObject();
            back.addProperty("entryId", history.getAsJsonArray("entries").get(index - 1).getAsJsonObject().get("id").getAsInt());
            cmd("Page.navigateToHistoryEntry", back);
            current.helperInjected = false;
            invalidateAccessibilitySnapshot();
            waitForPage(15000);
            checkLanded();
            return "已后退";
        } finally { leaving = false; }
    }

    /** 前进一步（右侧「浏览器」面板的「前进」按钮用，内网浏览器方案 BR13）；没有可前进的历史页面时报错。规矩同 {@link #back()} */
    public synchronized String forward() throws IOException {
        checkLatch();
        leaving = true;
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
            current.helperInjected = false;
            invalidateAccessibilitySnapshot();
            waitForPage(15000);
            checkLanded();
            return "已前进";
        } finally { leaving = false; }
    }

    public synchronized String refresh() throws IOException {
        // 开头那一次闸口已经包含「当前在登录页上就停」；刷新 / 后退之后落到登录页的，下一个动作会停下来（不在落地这里再判一次：
        // 那一刻页面脚本可能还在往登录页跳，地址还没换过来）
        assertAutomaticAllowed();
        ensureConnected();
        enableDomains();
        cmd("Page.reload", new JsonObject());
        current.crashed=false;
        current.helperInjected = false;
        invalidateAccessibilitySnapshot();
        waitForPage(15000);
        checkLanded();
        return "已刷新";
    }

    /** 等待页面加载完成(readyState=complete,上限 timeoutMs;未连接/SPA 无 load 事件时不阻塞) */
    public synchronized void waitForPage(int timeoutMs) throws IOException {
        if (!client.isConnected() || current == null) return; // 未连接由后续 ensureConnected 负责
        long deadline = BrowserReliability.deadline(timeoutMs);
        while (System.nanoTime() < deadline) {
            try {
                JsonObject params = new JsonObject();
                params.addProperty("expression", "document.readyState");
                params.addProperty("returnByValue", true);
                JsonObject r = cmd("Runtime.evaluate", params);
                if(r.has("exceptionDetails"))throw new IOException("JS 异常: "+r.getAsJsonObject("exceptionDetails"));
                if (r.has("result") && r.getAsJsonObject("result").has("value")
                        && "complete".equals(r.getAsJsonObject("result").get("value").getAsString())) {
                    return;
                }
            } catch (IOException e) {
                if(!e.getMessage().contains("Execution context was destroyed")&&!e.getMessage().contains("Cannot find context"))throw e;
            }
            try { Thread.sleep(300); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("等待页面已取消", e); }
        }
        throw new IOException("等待页面readyState=complete超时，未确认导航完成");
    }

    private void waitForLoader(String loaderId,int timeoutMs)throws IOException {
        long end=BrowserReliability.deadline(timeoutMs);
        do {
            JsonObject tree=cmd("Page.getFrameTree",new JsonObject());
            if(tree.has("frameTree")&&loaderId.equals(value(tree.getAsJsonObject("frameTree").getAsJsonObject("frame"),"loaderId")))return;
            ArtifactVerifier.pause(100);
        }while(System.nanoTime()<end);
        throw new IOException("导航loader未更新，旧页面不能当新页面完成");
    }

    /** 执行 JS 并返回值;JS 异常附最近 3 条 console 错误 */
    public synchronized String evaluate(String expression) throws IOException {
        assertAutomaticAllowed();
        try { return inspect(expression); }
        finally { markFocusStale(); }   // 页面脚本可能改焦点：fail-closed 当作焦点可能已变
    }

    /** 仅包内固定探针使用；不可向模型暴露为任意 JS 绕过接管闩锁。 */
    synchronized String inspect(String expression) throws IOException {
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
    synchronized void preparePageScript() throws IOException {
        ensureConnected();
        enableDomains();
        ensureHelper();
    }

    /** 只读探测脚本：可带对象组、可按值或返回远程对象句柄；失败时抛 JS 异常并附最近 console 错误 */
    synchronized JsonObject evaluateScript(String expression, String objectGroup, boolean returnByValue) throws IOException {
        preparePageScript();
        JsonObject params = new JsonObject();
        params.addProperty("expression", expression);
        params.addProperty("returnByValue", returnByValue);
        if (objectGroup != null && !objectGroup.isEmpty()) params.addProperty("objectGroup", objectGroup);
        return scriptResult(cmd("Runtime.evaluate", params));
    }

    /** 在当前页签会话里对远程对象调用函数（可返回对象句柄或按值返回） */
    synchronized JsonObject callOnResult(String objectId, String objectGroup, String functionDeclaration,
                                         boolean returnByValue, String... args) throws IOException {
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
    synchronized JsonObject objectProperties(String objectId, String objectGroup) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("objectId", objectId);
        params.addProperty("ownProperties", true);
        if (objectGroup != null && !objectGroup.isEmpty()) params.addProperty("objectGroup", objectGroup);
        return cmd("Runtime.getProperties", params);
    }

    /** 远程对象对应的 backendNodeId；取不到返回 0（read_all 附 ref 用） */
    synchronized int backendNodeIdOfObject(String objectId, String objectGroup) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("objectId", objectId);
        params.addProperty("depth", 0);
        if (objectGroup != null && !objectGroup.isEmpty()) params.addProperty("objectGroup", objectGroup);
        JsonObject described = cmd("DOM.describeNode", params);
        if (!described.has("node") || !described.get("node").isJsonObject()) return 0;
        return integer(described.getAsJsonObject("node"), "backendNodeId", 0);
    }

    synchronized String currentTabSessionId() { return current == null ? "" : current.sessionId; }

    synchronized void releaseScriptGroup(String objectGroup) { releaseScriptGroups(objectGroup, null); }

    synchronized void releaseScriptGroups(String objectGroup, String frameSession) {
        if (objectGroup == null || objectGroup.isEmpty()) return;
        if (frameSession != null && !frameSession.isEmpty()) release(objectGroup, frameSession);
        if (current != null) release(objectGroup, current.sessionId);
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
    public synchronized String screenshot(String absPath, boolean fullPage) throws IOException {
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
        String objectId,sessionId=current.sessionId;String group="minion-element-shot-"+UUID.randomUUID();
        try {
            if(!text(args,"ref").isEmpty()) {
                AxContext context=axContext(args,true);sessionId=context.target.sessionFor(context.tab.sessionId);
                objectId=resolveAxObject(context.target,group,sessionId);
            } else objectId=nodeInFrame(text(args,"frameSelector"),text(args,"selector"),"截图元素");
            if(!java.util.Objects.equals(sessionId,current.sessionId))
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
    public synchronized BrowserVisual.Capture visualScreenshot(String absPath, boolean fullPage, JsonObject args) throws IOException {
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
            observation = visualObservation(current, shown, cssX, cssY, cssW, cssH, now);
            applyVisualScene(observation, scene);
        } else if (!fullPage && !element && current != null) {
            current.visualObservation = null;
            JsonObject scene = visualScene();
            String pageVersion = text(scene, "pageVersion");
            if (!pageVersion.isEmpty()) {
                observation = visualObservation(current, shown, 0, 0, viewport[0], viewport[1], pageVersion);
                applyVisualScene(observation, scene);
            }
        } else if (current != null) current.visualObservation = null;
        if(element&&current!=null)current.visualObservation=null;
        shown = BrowserVisual.bounded(shown);
        if (observation != null) {
            observation.imageWidth = shown.getWidth(); observation.imageHeight = shown.getHeight();
            current.visualObservation = observation;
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
        if (current == null || current.visualObservation == null) throw new IOException("缺少当前页签的视觉观察；先 BrowserScreenshot");
        BrowserVisual.Observation observation = current.visualObservation;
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
    public synchronized JsonObject visualTarget(JsonObject args) throws IOException {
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
    public synchronized JsonObject dangerProbeAt(double x, double y) throws IOException {
        BrowserPolicy policy = dangerPolicy();
        String expression = "(function(){" + BrowserDom.DEEP_JS
                + "var e=deepHit(document," + x + "," + y + ");if(!e)return {executed:false,error:'no element'};"
                + "return (" + BrowserPolicy.DANGER_ON_NODE + ").call(e," + BrowserReliability.js(policy.textsJson())
                + "," + BrowserReliability.js(policy.selectorsJson()) + ");})()";
        return BrowserReliability.object(inspect(expression));
    }

    public synchronized JsonObject visualAction(String action, JsonObject args) throws IOException {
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
                cursorAction.scroll(target.get("x").getAsDouble(), target.get("y").getAsDouble(), BrowserAgentActionEvent.PLAN_POINT,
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
            reliability().finishUncertain(); current.visualObservation = null;
            markFocusStale();
            String hudAction = "xy_scroll".equals(action) ? "scroll" : "xy_drag".equals(action) ? "drag" : "click";
            broadcastActivity(BrowserActivity.point(hudAction, "坐标", target.get("x").getAsDouble(), target.get("y").getAsDouble(), currentTabId()));
            if (verified) reliability().addReceipt(out);
            cursorAction.result(verified, false, verified ? CURSOR_VERIFIED : CURSOR_UNVERIFIED);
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
        cursorAction.aim(x, y, BrowserAgentActionEvent.PLAN_POINT);
        mouseMove(current.sessionId, x, y);
        for (int i = 1; i <= count; i++) {
            JsonObject press = new JsonObject(); press.addProperty("type", "mousePressed");
            press.addProperty("x", x); press.addProperty("y", y); press.addProperty("button", button); press.addProperty("clickCount", i);
            cmd("Input.dispatchMouseEvent", press);
            cursorAction.press(x, y);
            JsonObject release = press.deepCopy(); release.addProperty("type", "mouseReleased");
            cmd("Input.dispatchMouseEvent", release);
            cursorAction.release(x, y);
        }
    }

    private void dragVisual(double x1, double y1, double x2, double y2) throws IOException {
        cursorAction.aim(x1, y1, BrowserAgentActionEvent.PLAN_POINT);
        mouseMove(current.sessionId, x1, y1);
        JsonObject press = new JsonObject(); press.addProperty("type", "mousePressed");
        press.addProperty("x", x1); press.addProperty("y", y1); press.addProperty("button", "left"); press.addProperty("clickCount", 1);
        cmd("Input.dispatchMouseEvent", press);
        cursorAction.press(x1, y1);
        for (int i = 1; i <= 12; i++) {
            double sx = x1 + (x2 - x1) * i / 12, sy = y1 + (y2 - y1) * i / 12;
            mouseMove(current.sessionId, sx, sy);
            cursorAction.aim(sx, sy, BrowserAgentActionEvent.PLAN_POINT);   // 拖动跟着真实的采样点走
        }
        JsonObject release = press.deepCopy(); release.addProperty("type", "mouseReleased"); release.addProperty("x", x2); release.addProperty("y", y2);
        cmd("Input.dispatchMouseEvent", release);
        cursorAction.release(x2, y2);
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
    public synchronized String responseBody(String requestId,int maxChars) throws IOException {
        if(requestId==null||requestId.trim().isEmpty())throw new IOException("response_body 需要 requestId");
        ensureConnected();enableDomains();
        String where=current==null?"":tabUrl(current);if(!where.isEmpty())checkSitePolicy(where);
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
        for(JsonObject raw:client.events("Runtime.")) {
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
        Tab tab = current;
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
        if (info == null) info = "当前页面: " + (currentUrl.isEmpty() ? "(未知)" : currentUrl);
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
        String loginPage = BrowserLogin.loginPageReason(!tab.url.isEmpty() ? tab.url : currentUrl);
        if (loginPage != null) info += "\n需要登录：当前在登录页（" + loginPage + "）；由用户在这个 Chrome 里手工登录，之后 BrowserAction resume（resumeToken + 登录成功后才有的锚点 selector）";
        return info;
    }

    /** 当前页面的标题（document.title）；没连接、没页面、取不到 = 空串。新建站点档案时名字的默认值用（内网浏览器方案 BR15） */
    public synchronized String currentPageTitle() {
        Tab tab = current;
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
    public synchronized String waitForNetworkIdle(int timeoutMs, int idleMs) throws IOException {
        assertAutomaticAllowed();ensureConnected(); enableDomains();
        long end=BrowserReliability.deadline(timeoutMs),stableAt=System.nanoTime(),previous=-1;
        do {
            int active=client.inflightCount(current==null?null:current.sessionId);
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
    public synchronized String upload(String selector, List<String> files) throws IOException {
        assertAutomaticAllowed();
        return uploadUnchecked(selector, "", files);
    }

    /** selector 在顶层文档里找；给了 frameSelector 就在那个 frame 的文档里找（同源 frame，跨域报错不回退顶层）。 */
    synchronized String uploadUnchecked(String selector, String frame, List<String> files) throws IOException {
        ensureConnected();
        // 顶层和 frame 都走页面脚本里的 deepQueryAll：DOM.querySelectorAll 不穿透开放 shadowRoot
        String objectId = nodeInFrame(frame, selector);
        setFiles(current.sessionId, 0, 0, objectId, files);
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

    public synchronized String configureDownloads(String path) throws IOException {
        assertAutomaticAllowed();
        ensureConnected();JsonObject p=new JsonObject();p.addProperty("behavior","allow");p.addProperty("downloadPath",path);p.addProperty("eventsEnabled",true);
        try{browserCommand("Browser.setDownloadBehavior",p);}catch(IOException e){cmd("Page.setDownloadBehavior",p);}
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

    /** 页签清单：一行一个页签「id  标题  地址」；由某个页签打开的新窗口在行尾多一段「opener=<打开它的页签>」（内网浏览器方案 BR4） */
    /**
     * 页签清单的结构化版本（右侧「浏览器」面板的下拉框用，内网浏览器方案 BR13）：每项 {targetId, title, url}，顺序同 /json。
     * 只问调试端点的 HTTP 接口，不碰页面；端口不可用时抛 IOException。
     */
    public synchronized List<String[]> tabSummaries() throws IOException {
        List<String[]> out = new ArrayList<String[]>();
        for (JsonElement e : JsonParser.parseString(launcher.pagesJson()).getAsJsonArray()) {
            JsonObject p = e.getAsJsonObject();
            if (!"page".equals(value(p, "type"))) continue;
            out.add(new String[]{value(p, "id"), value(p, "title"), value(p, "url")});
        }
        return out;
    }

    public synchronized String tabs() throws IOException {
        JsonArray listed=JsonParser.parseString(launcher.pagesJson()).getAsJsonArray();StringBuilder out=new StringBuilder();
        for(JsonElement e:listed){JsonObject p=e.getAsJsonObject();if(!"page".equals(value(p,"type")))continue;
            out.append(value(p,"id")).append("  ").append(value(p,"title")).append("  ").append(value(p,"url"));
            SeenPage seen=pages.get(value(p,"id"));
            String opener=seen==null?"":value(seen.info,"openerId");
            if(!opener.isEmpty())out.append("  opener=").append(opener);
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
        Long upTo = popupsReportedUpTo.get(tab.targetId);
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
        Long upTo = popupsReportedUpTo.get(tab.targetId);
        if (upTo == null || now > upTo) popupsReportedUpTo.put(tab.targetId, now);
    }

    /** 当前页签打开的、还开着、还没报告过的新窗口（上一次动作之后更晚才开的，比如定时器里的 window.open）；给 status 用 */
    public synchronized JsonArray pendingPopups() {
        JsonArray out = new JsonArray();
        if (current == null || current.targetId.isEmpty()) return out;
        Long upTo = popupsReportedUpTo.get(current.targetId);
        long reportedUpTo = upTo == null ? Long.MIN_VALUE : upTo;
        for (Map.Entry<String, SeenPage> e : pages.entrySet()) {
            SeenPage p = e.getValue();
            if (p.closed || p.born <= reportedUpTo || !current.targetId.equals(value(p.info, "openerId"))) continue;
            // 新页签刚建出来时地址还是空的（Target.targetCreated），随后 targetInfoChanged 才补上：地址没到先不报——
            // 这里只补报一次，不能拿一个空地址把这一次用掉（真浏览器上 BrowserPopupTest 曾因此偶发失败，2026-12-18）
            if (value(p.info, "url").isEmpty()) continue;
            out.add(popupSummary(e.getKey(), p));
        }
        if (out.size() > 0) markPopupsReported(current);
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
    PopupWatch beforeClick() { return current == null ? null : beforeClick(current); }

    /** 当前页签的 targetId（直连的老路径上是空串） */
    public synchronized String currentTabId() { return current == null ? "" : current.targetId; }

    /**
     * 闭环只读回读：按 ref 在最新快照里找到 backendNodeId，在其原 frame 会话上做只读属性探针（不回写、不点按）。
     * 密码框只回非空布尔与长度，绝不回传密码明文；节点已被替换找不到时回 found=false 由调用方降级判断。
     */
    synchronized JsonObject readbackRefNode(String ref) throws IOException {
        Tab tab = current;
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
    synchronized JsonObject reobserveRef(String ref) throws IOException {
        JsonObject out = new JsonObject();
        Tab tab = current;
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
        if (w != null && current != null) notePopups(current, w, out, nativeInput);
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
    public synchronized String resolveTabRef(String targetId, int index, String opener) throws IOException {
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

    public synchronized String newTab(String url) throws IOException {
        String id = createTab(url);
        return "已创建标签页: "+(id.isEmpty()?"完成":id);
    }

    /**
     * 按某个页签的暂停 / 不确定状态把关（{@code latchTab} 为空 = 会话当前页签）。暂停是按页签记的，
     * 会话当前页签却是所有会话共用的：按它判的话，别的会话一暂停当前页签，这里就什么都做不了（2026-12-10 复核）
     */
    public synchronized void assertAutomaticAllowedOn(String latchTab) throws IOException {
        refuseDuringUserTakeover();   // 用户接管是整个浏览器的事：换到哪个页签上都一样停（内网浏览器方案 BR13）
        if (latchTab == null || latchTab.trim().isEmpty()) { assertAutomaticAllowed(); return; }
        reliabilityFor(latchTab).assertAutomaticAllowed();
    }

    /** 新建页签并返回 targetId（直连的老路径拿不到 id 时为空串）；新页签不会自动成为当前页签 */
    public synchronized String createTab(String url) throws IOException { return createTab(url, null); }

    /** 同上；{@code latchTab} = 按哪个页签的暂停状态把关（null = 会话当前页签，见 {@link #assertAutomaticAllowedOn}） */
    public synchronized String createTab(String url, String latchTab) throws IOException {
        assertAutomaticAllowedOn(latchTab);
        String target=url==null||url.trim().isEmpty()?"about:blank":url;
        checkSitePolicy(target);   // 新页签要去的地方（内网浏览器方案 BR8）：去不了的就不开
        ensureConnected();
        JsonObject p=new JsonObject();p.addProperty("url",target);
        return value(browserCommand("Target.createTarget",p),"targetId");
    }

    public synchronized String switchTab(String targetId) throws IOException { return switchTab(targetId, null); }

    /** 同上；{@code latchTab} 的意思见 {@link #createTab(String, String)} */
    public synchronized String switchTab(String targetId, String latchTab) throws IOException {
        assertAutomaticAllowedOn(latchTab);
        ensureConnected();
        // 已经知道那个页签在策略拒绝的站点上：不切过去（切过去之后的动作也都会被拒），先说清楚（BR8）
        SeenPage known=pages.get(targetId);
        if(known!=null)checkSitePolicy(value(known.info,"url"));
        Tab tab = lookupTab(targetId);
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

    /** 当前页签的地址（查不到时退回上次 open 的地址） */
    private String pageInfoUrl() {
        String url = probePageUrl();
        return url.isEmpty() ? currentUrl : url;
    }

    /** 问一下当前页签的地址；问不到是空串 */
    private String probePageUrl() {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("expression", "location.href");
            params.addProperty("returnByValue", true);
            String url = value(client.command(current.sessionId, "Runtime.evaluate", params).getAsJsonObject("result"), "value");
            return url;
        } catch (RuntimeException | IOException ignored) { return ""; }
    }

    public synchronized String closeTab(String targetId) throws IOException { return closeTab(targetId, null); }

    /** 同上；{@code latchTab} 的意思见 {@link #createTab(String, String)} */
    public synchronized String closeTab(String targetId, String latchTab) throws IOException {
        assertAutomaticAllowedOn(latchTab);
        ensureConnected();JsonObject p=new JsonObject();p.addProperty("targetId",targetId);browserCommand("Target.closeTarget",p);
        Tab closed = tabs.remove(targetId); tabsById.remove(targetId);
        if (closed != null) tabBySession.remove(closed.sessionId);
        if (ownedTargetId.equals(targetId)) ownedTargetId = "";
        if (closed != null && closed == current) { current = null; agentActions.advanceEpoch("关闭页签"); }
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

    private List<JsonObject> eventData(String prefix) {
        List<JsonObject> out = new java.util.ArrayList<JsonObject>();
        for (JsonObject e : client.events(prefix)) out.add(e.has("params") ? e.getAsJsonObject("params") : e);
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
    public synchronized JsonObject accessibilityFind(String query, int maxResults) throws IOException {
        if (current == null || current.accessibilitySnapshot == null)
            throw new IOException("先执行 ax_snapshot，再在当前快照里查找；未执行");
        if (query == null || query.trim().isEmpty()) throw new IOException("ax_find 需要 value（要找的文字）");
        return current.accessibilitySnapshot.find(query, maxResults);
    }

    public synchronized JsonObject accessibilitySubtree(String ref) throws IOException {
        if (current == null || current.accessibilitySnapshot == null)
            throw new IOException("先执行 ax_snapshot，再读取局部子树；未执行");
        JsonObject out = current.accessibilitySnapshot.subtree(ref);
        if (out == null) throw new IOException("ref 不在当前快照里；请重新 ax_snapshot");
        return out;
    }

    public synchronized JsonObject visiblePageText(int maxChars) throws IOException {
        int limit = Math.max(1000, Math.min(maxChars, 50000));
        String expression = "(function(){" + BrowserDom.DEEP_JS
                + "var d=document,root=deepQuery(d,'main')||deepQuery(d,'article')||deepQuery(d,'[role=main]')||d.body;"
                + "var text=root?String(root.innerText||''):'';if(root&&typeof deepShadowText==='function'){var st=deepShadowText(root);if(st)text+='\\n'+st;}"
                + "return {url:location.href,title:document.title,truncated:text.length>" + limit
                + ",text:text.slice(0," + limit + ")};})()";
        return BrowserReliability.object(inspect(expression));
    }

    public synchronized JsonObject accessibilitySnapshot() throws IOException { return accessibilitySnapshot(false); }

    /**
     * diff=true（2026-12-20 对标优化）：引用沿用这个页签上一份快照的，输出只给相对它的增量。
     * 没有上一份、页面跳转过、frame 结构变了，就还是给全量并说明原因（diffUnavailable）——节点都对不上，增量没有意义。
     */
    public synchronized JsonObject accessibilitySnapshot(boolean diff) throws IOException {
        // 页面停在弹窗上：先说弹窗（它正是不确定闩锁留着的原因），别只报一句「结果不确定」
        JsonObject stuck = pendingDialog();
        if (stuck != null) throw new DialogPending(stuck);
        assertAutomaticAllowed();
        ensureConnected();
        enableDomains();
        Tab tab = current;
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
        long version = ++tab.accessibilitySnapshotVersion;
        String pageVersion = value(page, "pageVersion");
        AccessibilitySnapshot previous = tab.accessibilitySnapshot;
        boolean sameDocument = AccessibilitySnapshot.sameDocument(previous == null ? "" : previous.pageVersion(), pageVersion);
        AccessibilitySnapshot snapshot = AccessibilitySnapshot.from(parts, width, height, version, pageVersion,
                value(page, "title"), value(page, "url"), diff && sameDocument ? previous : null);
        noteFrameVersions(tab, snapshot);
        tab.accessibilitySnapshot = snapshot;
        observationEpoch.incrementAndGet();
        tab.navigatedSinceSnapshot = false;
        tab.focusStale = false;
        tab.focusOutside = snapshot.focusOutside();
        noteScroll(tab, snapshot);
        JsonObject out = snapshot.toJson();
        if (diff) {
            if (previous == null) out.addProperty("diffUnavailable", "这是这个页签的第一份快照，没有可比的上一份：给的是全量");
            else if (!sameDocument) out.addProperty("diffUnavailable", "上一份快照之后页面跳转 / 重新加载过，那份里的节点已经不在了：给的是全量");
            else if (!snapshot.refsCarried())
                out.addProperty("diffUnavailable", "页面的 frame 结构和上一份不一样（或者引用编号快用完了），节点对不上：给的是全量");
            else out = snapshot.diffJson(previous);
        }
        if (frames.byId.size() > ordered.size()) out.addProperty("framesTruncated", true);
        return out;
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
        if (targetId == null || targetId.isEmpty()) tab = current;
        else if (current != null && targetId.equals(current.targetId)) tab = current;
        else tab = tabsById.get(targetId);
        if (tab == null || tab.detached) return EnterContext.missing();
        AccessibilitySnapshot snap = tab.accessibilitySnapshot;
        return new EnterContext(true, snap, tab.accessibilitySnapshotVersion, tab.navigatedSinceSnapshot,
                tab.focusStale, tab.focusOutside || (snap != null && snap.focusOutside()), tab.url,
                dangerPolicyForUrl(tab.url));
    }

    /** 可能移动焦点的动作做完后调用：这份快照上的焦点不再可信，无 ref 的回车退化为需要确认。 */
    synchronized void markFocusStale() {
        if (current != null) current.focusStale = true;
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
    public synchronized JsonObject accessibilityAction(String action, JsonObject args) throws IOException {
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
            if (BrowserReliability.matches(prior, text(args, "receiptText"))) {
                JsonObject out = new JsonObject();
                out.addProperty("status", "already_satisfied");
                out.addProperty("actionExecuted", false);
                out.addProperty("ref", target.ref);
                out.add("receipt", prior);
                return out;
            }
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
                throw new IOException("AX 动作明确未执行: " + value(state, "reason"));
            }
            String recorded = snapshot.frameVersion(target.frameId);
            String currentVersion = value(state, "docVersion");
            if (!recorded.isEmpty() && !currentVersion.isEmpty() && !recorded.equals(currentVersion))
                throw new StaleObservation("stale_page: AX 快照生成后该 frame 的内容已变化，请重新执行 ax_snapshot；未执行");
            plan = planRef(tab, snapshot, target, objectGroup, frameSession, objectId, action, value, appending);
            if (sideEffect) {
                reliability().beginUncertain("ax_" + action + ":" + target.ref);
                uncertainStarted = true;
            }
            if ("click".equals(action)) popupWatch = beforeClick(tab);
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
            cursorAction.result(true, false, CURSOR_VERIFIED);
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

    /** 任何一步不过都抛 IOException——动作还没发出去，就是明确未执行。有副作用的动作必须带快照版本 */
    private AxContext axContext(JsonObject args, boolean sideEffect) throws IOException {
        JsonObject stuck = pendingDialog();
        if (stuck != null) throw new DialogPending(stuck);   // 先于闩锁检查：被弹窗打断的动作留着闩锁，要说的是弹窗
        assertAutomaticAllowed();
        ensureConnected();
        enableDomains();
        Tab tab = current;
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
            reliability().pause("检测到可见登录/验证码控件，需要人工接管");
            throw new NotDispatched(reliability().state().toString());
        }
        if (!snapshot.pageVersion().isEmpty()
                && !snapshot.pageVersion().equals(text(beforePage, "pageVersion")))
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
        Tab tab = current;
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
            if (!recorded.isEmpty() && !currentVersion.isEmpty() && !recorded.equals(currentVersion))
                throw new StaleObservation("stale_page: AX 快照生成后该 frame 的内容已变化，请重新执行 ax_snapshot；未执行");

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
            cursorAction.result(true, false, CURSOR_VERIFIED);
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
            cursorAction.result(false, true, "未达成");   // 含写前预检拒绝；原因里可能带着页面上的文字，不往外带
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
        cursorAction.status(BrowserAgentActionEvent.PHASE_TYPING, "清空");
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
        cursorAction.status(BrowserAgentActionEvent.PHASE_TYPING, "按键");
    }

    /**
     * type 带 submit=true：输完按一次回车，发给这条页签会话。单独成一个方法，测试里换成只记录的
     * （回车可能提交表单：BrowserActionTool.isHighRisk 对它和 press_key Enter 一样要确认）
     */
    void pressEnterOn(String sessionId) throws IOException {
        BrowserKeys.Press enter = BrowserKeys.parse("Enter", "");
        cmdInFrame(sessionId, "Input.dispatchKeyEvent", enter.down);
        cmdInFrame(sessionId, "Input.dispatchKeyEvent", enter.up);
        cursorAction.status(BrowserAgentActionEvent.PHASE_TYPING, "按回车");
    }

    /** 会话当前页签上按回车（按选择器的 type 路径用） */
    void pressEnterOnCurrentTab() throws IOException {
        Tab tab = current;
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
        Tab tab = current;
        if (tab == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        dispatchMouse(tab.sessionId, x, y, true);
    }

    /** 按键发给当前聚焦的元素（不带 selector / ref 的 press_key） */
    void dispatchKey(BrowserKeys.Press press) throws IOException { dispatchKey(current, press); }

    /** 在页签会话上插一段文字（Input.insertText，isTrusted 的 input 事件） */
    void insertText(String text) throws IOException {
        if (current == null) throw new IOException("浏览器未连接,请先执行 Browser 工具");
        JsonObject insert = new JsonObject();
        insert.addProperty("text", text);
        cmdInFrame(null, "Input.insertText", insert);
        cursorAction.status(BrowserAgentActionEvent.PHASE_TYPING, "输入");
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
            cursorAction.status(BrowserAgentActionEvent.PHASE_TYPING, "输入");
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
        if ("type".equals(action)) cursorAction.status(BrowserAgentActionEvent.PHASE_TYPING, "输入");
        else if ("scroll_into_view".equals(action)) cursorAction.scroll(0, 0, BrowserAgentActionEvent.NONE, 0, 0);   // 滚动是脚本做的，没有滚轮点
        return info;
    }

    /** CDP 鼠标事件一律发在页签会话上：浏览器按坐标把事件路由到进程内或跨进程的 frame */
    private void dispatchMouse(String sessionId, double x, double y, boolean click) throws IOException {
        noteCursorCss(x, y);
        cursorAction.aim(x, y, BrowserAgentActionEvent.PLAN_POINT);
        mouseMove(sessionId, x, y);
        if (!click) return;
        JsonObject press = new JsonObject();
        press.addProperty("type", "mousePressed"); press.addProperty("x", x); press.addProperty("y", y);
        press.addProperty("button", "left"); press.addProperty("clickCount", 1);
        cmdInFrame(sessionId, "Input.dispatchMouseEvent", press);
        cursorAction.press(x, y);
        JsonObject release = new JsonObject();
        release.addProperty("type", "mouseReleased"); release.addProperty("x", x); release.addProperty("y", y);
        release.addProperty("button", "left"); release.addProperty("clickCount", 1);
        cmdInFrame(sessionId, "Input.dispatchMouseEvent", release);
        cursorAction.release(x, y);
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

    public synchronized long diagnosticCursor() throws IOException { ensureConnected(); enableDomains(); return client.eventCursor(); }

    public synchronized JsonObject diagnosticsSince(long cursor) {
        JsonObject out = new JsonObject(); JsonArray console = new JsonArray(), failed = new JsonArray(), responses = new JsonArray();
        for (JsonObject event : client.eventsSince("", cursor)) {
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

    public synchronized JsonObject visibleElement(String selector, String frame, int timeoutMs) throws IOException {
        return reliability().waitFor(selector, frame == null ? "" : frame, false, timeoutMs);
    }

    /** 固定语义交互入口；供验证工具复用，仍执行版本/登录/回执闩锁。 */
    public synchronized JsonObject verifiedClick(JsonObject args) throws IOException {
        return reliability().act("click",args);
    }

    public synchronized JsonObject pageSnapshot(String selector, String frame) throws IOException {
        return reliability().probe(selector,frame==null?"":frame,false);
    }

    public synchronized JsonObject downloadStatus(String guid, Path file, int timeoutMs, java.util.function.Predicate<Path> allowed) throws Exception {
        return downloadStatus(guid,file,timeoutMs,allowed,null);
    }

    /**
     * 等一个下载到终态（内网浏览器方案 BR7）：guid 为空 = 配置下载目录之后最近开始的那个下载。
     * 到 completed 就走 {@link #downloadStatus} 的那套核验（文件稳定、大小和浏览器报的对得上、不是配置前就有的旧文件、SHA-256）；
     * canceled 回 failed；等到超时还没有终态（或者根本没看到下载开始）回 unknown——不猜它成没成。
     */
    public synchronized JsonObject downloadWait(String guid, Path dir, int timeoutMs, java.util.function.Predicate<Path> allowed,
                                                 com.minion.core.tools.BackgroundWorkLedger ledger) throws Exception {
        if (downloadDirectory == null) throw new IOException("请先配置受控下载目录（download_setup）");
        if (!downloadDirectory.equals(dir.toAbsolutePath().normalize()))
            throw new IOException("下载目录和 download_setup 配置的不一样（配置的是 " + downloadDirectory + "）");
        long end = BrowserReliability.deadline(timeoutMs), started = System.nanoTime();
        JsonObject seen;
        String state = "";
        do {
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
    public synchronized JsonObject downloadStatus(String guid, Path file, int timeoutMs, java.util.function.Predicate<Path> allowed,
                                                  com.minion.core.tools.BackgroundWorkLedger ledger) throws Exception {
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
    }

    /** 一件已登记的下载：票据可能为 null（账本不可用），done = 已经记过终态 */
    private static final class TrackedDownload { Object ticket; String state = ""; boolean done; }
    private final java.util.Map<String, TrackedDownload> trackedDownloads = new java.util.HashMap<String, TrackedDownload>();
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
