package com.minion.core.tools.plugin;

import com.minion.core.tools.browser.BrowserAudit;
import com.minion.core.tools.browser.BrowserPolicy;
import com.minion.core.tools.browser.BrowserSession;
import com.minion.core.tools.browser.CdpClient;
import com.minion.core.tools.browser.ChromeLauncher;
import com.minion.core.tools.browser.BrowserWindow;
import com.minion.core.tools.browser.SiteLockManager;
import com.minion.core.tools.browser.BrowserSiteStore;

import java.nio.file.Paths;
import java.util.function.LongSupplier;

/**
 * 浏览器运行期句柄：持有当前 BrowserSession（懒建，构造对象不拉 Chrome 进程，
 * 真正启动发生在首次 CDP 调用 ChromeLauncher.pageEndpoint()）。
 * 工具对象持有本类引用而非 BrowserSession —— 配置改动 reconfigure 重建后，
 * 各会话 registry 里的浏览器工具无需替换，下一次调用自动用新 session。
 */
public class BrowserManager {

    /** 未就绪（未配置 path）时 4 个浏览器工具共用的指引文案 */
    public static final String NOT_READY =
            "浏览器未就绪：请在 设置 → 插件与工具 → 浏览器操作 → 配置 中填写浏览器路径";

    private BrowserConfig config;
    private ChromeLauncher launcher;
    private BrowserSession session;
    /** 浏览器动作审计（内网浏览器方案 BR8）：BrowserPlugin 建工具时绑上；没绑就不记 */
    private volatile BrowserAudit audit;
    /** ofSession 构造的固定注入模式（测试用）：reconfigure/shutdown 无操作 */
    private final boolean fixed;

    public BrowserManager(BrowserConfig config) {
        this.config = config == null ? new BrowserConfig() : config;
        this.fixed = false;
    }

    private BrowserManager(BrowserSession fixedSession) {
        this.config = new BrowserConfig();
        this.session = fixedSession;
        this.fixed = true;
        wireAgentCursor(fixedSession);   // 工作区可视化指针的开关：hub 每次订阅 / 发射都现看配置（固定注入的会话按默认开）
        if (fixedSession != null) fixedSession.adoptConfig(config);   // 浏览器对标优化 A 组的开关：固定会话也接上（ofSession(null) 是既有测试在用的写法）
    }

    /** 固定 session 注入（测试用）：session() 恒返回它 */
    public static BrowserManager ofSession(BrowserSession s) { return new BrowserManager(s); }

    /** 当前配置（GUI 弹窗预填、SessionManager 判断是否装配用） */
    public BrowserConfig config() { return config; }

    /** 绑上审计（BrowserPlugin 建工具时调；测试里指向临时目录）。只记一个引用，不建目录、不建文件 */
    public void bindAudit(BrowserAudit audit) { this.audit = audit; }

    /** 现在该往哪记：没绑、或者 tools.json 里 browser.auditEnabled=false = null（不记）。开关每次都现看，改了配置不用重建工具 */
    public BrowserAudit audit() { return config.auditEnabled ? audit : null; }

    /** 绑着的那个审计，不管开关（BrowserDebug audit 看最近记录用：关掉开关之后之前的记录还看得到） */
    public BrowserAudit boundAudit() { return audit; }

    // ==================== 站点档案（内网浏览器方案 BR15） ====================

    /** 站点档案目录：默认整个 minion 共用的那一份（<程序目录>/.minion/browser/sites）；测试换成自己的临时目录 */
    private BrowserSiteStore sites = BrowserSiteStore.shared();

    /** 现在用的站点档案目录 */
    public synchronized BrowserSiteStore sites() { return sites; }

    /** 换站点档案目录（测试用）：已经建出来的会话也跟着换，不用重建 */
    public synchronized void setSites(BrowserSiteStore store) {
        sites = store;
        if (session != null) session.setSites(store);
    }

    // ==================== 可复用流程（内网浏览器方案 BR16） ====================

    /** 可复用流程目录：默认整个 minion 共用的那一份（<程序目录>/.minion/browser/flows）；测试换成自己的临时目录 */
    private com.minion.core.tools.browser.BrowserFlowStore flows = com.minion.core.tools.browser.BrowserFlowStore.shared();

    /** 现在用的流程目录 */
    public synchronized com.minion.core.tools.browser.BrowserFlowStore flows() { return flows; }

    /** 换流程目录（测试用）。流程只有 BrowserAction 的 flow_* 动作在读，会话里不留副本，所以只换这一处 */
    public synchronized void setFlows(com.minion.core.tools.browser.BrowserFlowStore store) { flows = store; }

    // ==================== 右侧「浏览器」面板要用的几个入口（内网浏览器方案 BR13） ====================

    /** 各 minion 会话绑定的页签句柄：BrowserPlugin 建工具时按会话 id 登记（每次建工具注册表都会换一个新的） */
    private final java.util.concurrent.ConcurrentMap<String, com.minion.core.tools.browser.BrowserTabHandle> tabHandles =
            new java.util.concurrent.ConcurrentHashMap<String, com.minion.core.tools.browser.BrowserTabHandle>();

    /** 登记某个会话这一份工具用的页签句柄；会话 id 空白或不带句柄就什么都不做 */
    public void bindTabHandle(String sessionId, com.minion.core.tools.browser.BrowserTabHandle handle) {
        if (sessionId == null || sessionId.trim().isEmpty() || handle == null) return;
        handle.own(sessionId);   // 页签租约、用户接管的作用域都按它算（浏览器对标优化 P0-1 / P0-6）
        // browser.preserveLeaseOnRebind=false：换了新句柄就不认这个对话原来的专属页签（先放掉旧租约、旧句柄，再登记新句柄）
        if (!config.preserveLeaseOnRebind) releaseTabLease(sessionId);
        tabHandles.put(sessionId, handle);
    }

    /** 某个会话登记的页签句柄；没登记过是 null */
    public com.minion.core.tools.browser.BrowserTabHandle tabHandle(String sessionId) {
        return sessionId == null ? null : tabHandles.get(sessionId);
    }

    /**
     * 这个对话放开它的页签租约（对话关掉 / 删除的时候调；页签本身不关，只是不再算它的专属页）。
     * 不连接、不启动 Chrome。由 SessionManager 删除会话 / 删工作区 / 关闭时的清理挂钩调用
     */
    public void releaseTabLease(String sessionId) {
        BrowserSession s = existingSession();
        if (s == null || sessionId == null || sessionId.trim().isEmpty()) return;
        s.releaseOwnedLease(sessionId, "session_end");   // 带原因记审计
        com.minion.core.tools.browser.BrowserTabHandle handle = tabHandles.remove(sessionId);
        // 严格隔离：句柄解绑——不然它还指着那张已经放开的页签，下一次调用会被当成「指错页」挡回去
        if (handle != null && config.tabLeaseEnforced) handle.reset();
    }

    /** 2.4.46：放开一整个对话家族的页签租约——主会话本身，加上它派出的子 Agent（会话号以「主会话号-agent-」开头）。
     *  不连 Chrome、不关页面，只放开租约、解绑句柄。「s10-agent-」「s1-agent2-」这种长得像但不是同一家族的键不碰 */
    public void releaseTabLeaseFamily(String rootSessionId) {
        if (rootSessionId == null || rootSessionId.trim().isEmpty()) return;
        String root = rootSessionId.trim(), prefix = root + "-agent-";
        java.util.TreeSet<String> keys = new java.util.TreeSet<String>();
        keys.add(root);
        for (String key : tabHandles.keySet()) if (familyKey(key, root, prefix)) keys.add(key);
        BrowserSession s = existingSession();
        if (s != null) {
            for (com.minion.core.tools.browser.TabLeaseRegistry.Lease lease : s.browserLeaseSnapshot()) {
                if (lease != null && familyKey(lease.ownerKey, root, prefix)) keys.add(lease.ownerKey);
            }
        }
        for (String key : keys) { try { releaseTabLease(key); } catch (RuntimeException oneKeyFailed) { /* 一个放不开不挡其余 */ } }
    }

    private static boolean familyKey(String key, String root, String prefix) {
        return key != null && (key.equals(root) || (key.startsWith(prefix) && key.length() > prefix.length()));
    }

    /** Browser 工具的审计记不记动作页签的真实地址（tools.json 的 browser.auditActualTargetUrl 与 actionAuditActualTargetUrl 配套 AND） */
    public boolean auditActualTargetUrl() { return config.auditActualTargetUrlEnabled(); }

    /** 某个页签现在已知的地址（只读内存，不探页面、不拿会话锁）；没建会话、不认识这个页签是空串 */
    public String knownTabUrl(String targetId) {
        BrowserSession s = existingSession();
        return s == null ? "" : s.knownTabUrl(targetId);
    }

    /**
     * 面板自动展开时优先显示的页签（只读内存、不改任何绑定）：优先这次触发会话自己的句柄页签，
     * 再退到当前主会话家族里正在跑浏览器动作的子会话句柄页签、其它已绑定的子会话句柄页签、主会话句柄页签。
     */
    public String familyActiveTargetId(String sessionId, String mainSessionId) {
        com.minion.core.tools.browser.BrowserTabHandle own = tabHandle(sessionId);
        if (own != null && own.bound() && !own.targetId().isEmpty()) return own.targetId();
        if (mainSessionId == null || mainSessionId.isEmpty()) return null;
        String childPrefix = mainSessionId + "-agent-";
        com.minion.core.tools.browser.BrowserTabHandle inFlightBest = null, childBound = null, mainBound = null;
        long inFlightStarted = -1L;
        for (java.util.Map.Entry<String, com.minion.core.tools.browser.BrowserTabHandle> e : tabHandles.entrySet()) {
            String key = e.getKey();
            com.minion.core.tools.browser.BrowserTabHandle h = e.getValue();
            if (key == null || h == null || !h.bound() || h.targetId().isEmpty()) continue;
            boolean child = key.startsWith(childPrefix) && key.length() > childPrefix.length();
            if (!child && !key.equals(mainSessionId)) continue;
            com.minion.core.tools.browser.BrowserTabHandle.Step step = h.inFlight();
            if (step != null && step.startedAt() >= inFlightStarted) { inFlightBest = h; inFlightStarted = step.startedAt(); }
            if (child && childBound == null) childBound = h;
            if (!child) mainBound = h;
        }
        if (inFlightBest != null) return inFlightBest.targetId();
        if (childBound != null) return childBound.targetId();
        if (mainBound != null) return mainBound.targetId();
        return null;
    }

    /**
     * 某个会话此刻正在跑的浏览器动作（内网浏览器方案 BR14）——主 Agent 直接调的，或它派出的 browser 子 Agent 调的（两边共用同一个句柄）；
     * 没有就 null。只读句柄上的一个字段，不拿任何锁：界面线程上调也不卡。
     */
    public com.minion.core.tools.browser.BrowserTabHandle.Step inFlightBrowserAction(String sessionId) {
        com.minion.core.tools.browser.BrowserTabHandle handle = tabHandle(sessionId);
        return handle == null ? null : handle.inFlight();
    }

    /** 某个会话最近 20 步浏览器动作的摘要「动作 ✓ 用时」（新的在后，不含参数值）；没登记过句柄的会话是空表 */
    public java.util.List<String> recentBrowserSteps(String sessionId) {
        com.minion.core.tools.browser.BrowserTabHandle handle = tabHandle(sessionId);
        return handle == null ? java.util.Collections.<String>emptyList() : handle.recentSteps();
    }

    public com.google.gson.JsonObject hostFacts() {
        BrowserSession current = session();
        return current == null ? new com.google.gson.JsonObject() : current.hostFacts();
    }

    /**
     * 镜像面板要附着的目标页签：这个会话绑过页签就用它；没绑过用会话当前的默认页签；没配置 / 一次都没连过时是空串。
     * 会拿一下会话的锁去问默认页签——只能在后台线程上调（界面上不能等一个正在跑的浏览器工具）。
     */
    public String mirrorTargetId(String sessionId) {
        BrowserSession s = session();
        if (s == null) return "";
        com.minion.core.tools.browser.BrowserTabHandle handle = tabHandle(sessionId);
        if (handle != null && handle.bound()) return handle.targetId();
        return s.currentTabId();
    }

    /** 2.4.46 只读：镜像观看用的本会话租约页签（读页签租约表，不受工具注册表重建换句柄的影响；不启动 Chrome、不改租约）。 */
    public String leasedMirrorTargetId(String sessionId) {
        BrowserSession s = existingSession();
        return s == null ? null : s.leasedTargetForOwner(sessionId);
    }

    /** 2.4.46 只读：本对话家族（本会话，或会话号以「主会话号-agent-」开头的子 Agent）最近活跃的租约页签（按最近使用时间最大的那个）。
     *  不启动 Chrome、不改租约；没有是 null */
    public String familyRecentLeasedTargetId(String mainSessionId) {
        if (mainSessionId == null || mainSessionId.trim().isEmpty()) return null;
        BrowserSession s = existingSession();
        return s == null ? null : pickFamilyRecentLeaseTarget(s.browserLeaseSnapshot(), mainSessionId.trim());
    }

    /** 纯函数：从租约快照里挑本对话家族最近活跃的页签。「s10-agent-」「s1-agent2-」这种长得像但不是同一家族的绝不入选 */
    static String pickFamilyRecentLeaseTarget(java.util.List<com.minion.core.tools.browser.TabLeaseRegistry.Lease> leases, String mainSessionId) {
        if (leases == null || mainSessionId == null || mainSessionId.trim().isEmpty()) return null;
        String main = mainSessionId.trim(), childPrefix = main + "-agent-", best = null;
        long bestAt = Long.MIN_VALUE;
        for (com.minion.core.tools.browser.TabLeaseRegistry.Lease lease : leases) {
            if (lease == null || lease.ownerKey == null || lease.targetId == null || lease.targetId.trim().isEmpty()) continue;
            boolean isOwn = lease.ownerKey.equals(main);
            boolean isChild = lease.ownerKey.startsWith(childPrefix) && lease.ownerKey.length() > childPrefix.length();
            if (!isOwn && !isChild) continue;
            if (lease.lastUsedAt() >= bestAt) { bestAt = lease.lastUsedAt(); best = lease.targetId.trim(); }
        }
        return best;
    }

    /** 2.4.46 只读：页签租约归属的会话号（供下拉框标「当前对话 / 子任务 / 其它对话」，不连 Chrome）；没有租约是 null */
    public String leaseOwnerOfTarget(String targetId) {
        BrowserSession s = existingSession();
        return s == null ? null : s.leaseOwnerOfTarget(targetId);
    }

    /** 2.4.46 只读：「运行」页按会话家族过滤浏览器回执用的页签集合——主会话自己的租约页、家族（主会话或「主会话号-agent-」子会话）的租约页、
     *  家族已绑句柄的页签。只是内存快照，不启动 Chrome、不改租约 */
    public java.util.Set<String> familyTargetIds(String mainSessionId) {
        java.util.Set<String> out = new java.util.TreeSet<String>();
        if (mainSessionId == null || mainSessionId.trim().isEmpty()) return java.util.Collections.unmodifiableSet(out);
        String root = mainSessionId.trim(), prefix = root + "-agent-";
        for (java.util.Map.Entry<String, com.minion.core.tools.browser.BrowserTabHandle> e : tabHandles.entrySet())
            if (familyKey(e.getKey(), root, prefix) && e.getValue() != null && e.getValue().bound()
                    && e.getValue().targetId() != null && !e.getValue().targetId().isEmpty()) out.add(e.getValue().targetId());
        BrowserSession s = existingSession();
        if (s != null) {
            for (com.minion.core.tools.browser.TabLeaseRegistry.Lease lease : s.browserLeaseSnapshot())
                if (lease != null && familyKey(lease.ownerKey, root, prefix) && lease.targetId != null && !lease.targetId.trim().isEmpty()) out.add(lease.targetId.trim());
        }
        return java.util.Collections.unmodifiableSet(out);
    }

    /** 镜像面板上一次查端点时 Chrome 报的版本（只读一个 volatile 字段，哪个线程上调都不卡）；没查到过是 null */
    private volatile String mirrorVersion;

    public String mirrorVersion() { return mirrorVersion; }

    /**
     * Chrome 正在调试端口上监听时返回浏览器级调试端点；没在监听、或者浏览器插件没配置时返回 null。
     * 只查询，绝不启动 Chrome——打开面板不能把浏览器拉起来。不拿管理器的锁：里面有一次最多 2 秒的 HTTP 查询，
     * 不能让界面线程上只读一个字段的 reportedVersion() 跟着等。
     */
    public String browserEndpointIfRunning() {
        if (fixed) return null;
        String path = config.path == null ? "" : config.path.trim();
        if (path.isEmpty() && !config.attach) return null;
        ChromeLauncher probe = probeLauncher();
        String endpoint = probe.browserEndpointIfRunning();
        mirrorVersion = probe.reportedVersion();
        return endpoint;
    }

    /** 查端点用的那个一次性的启动器（只查询、不启动）。单独一个方法是为了测试能换成「会记下有没有去起进程」的替身 */
    protected ChromeLauncher probeLauncher() {
        String path = config.path == null ? "" : config.path.trim();
        return new ChromeLauncher(path, config.port, Paths.get(config.userDataDir),
                config.headless, config.timeoutMs, config.attach);
    }

    // ==================== 窗口与「打开了页面」（2026-12-18，用户要求：minion 一打开浏览器，工作区右侧就直接显示页面） ====================

    /** 模型打开了页面时要告诉谁（主窗口据此把工作区切到「浏览器」页）。在工具线程上调，实现里要快、不抛 */
    public interface Listener {
        /** 这个 minion 会话里打开了页面（{@code Browser open}、{@code new_tab}）；sessionId 是建工具时登记的那个，认不出是 null */
        void pageOpened(String sessionId);
    }

    private volatile Listener listener;
    /** minion 主窗口的原生句柄（界面登记，用的时候现取）；没登记是 null */
    private volatile LongSupplier mainWindow;
    /** minion 自己启动的那个 Chrome 的窗口：放到 minion 主窗口后面（第一次真要动窗口时才加载本地库） */
    private volatile BrowserWindow window = new BrowserWindow();

    public void setListener(Listener who) { this.listener = who; }

    /** 告诉它 minion 主窗口是哪个（原生句柄）：minion 自己启动的 Chrome 会放到这个窗口后面 */
    public void setMainWindow(LongSupplier nativeHandle) { this.mainWindow = nativeHandle; }

    /** 模型在这个句柄所属的会话里打开了页面（BrowserTool / BrowserActionTool 在打开成功之后调）：转给界面 */
    public void pageOpened(com.minion.core.tools.browser.BrowserTabHandle handle) {
        Listener who = listener;
        if (who == null) return;
        try { who.pageOpened(sessionOf(handle)); } catch (RuntimeException uiBusy) { /* 界面那边的异常不能连累工具 */ }
    }

    /** 模型在某个会话里做了真实的页面动作（看快照、点击、输入等）时要告诉谁（主窗口据此把工作区挂到这个动作实际作用的页签）。在工具线程上调，实现里要快、不抛 */
    public interface ActivityListener {
        /** sessionId 是这个句柄登记给的 minion 会话（认不出是 null，这时不会调）；targetId 是动作真正落在的页签；action 是动作名 */
        void onBrowserActivity(String sessionId, String targetId, String action);
    }

    private volatile ActivityListener activityListener;

    public void setActivityListener(ActivityListener who) { this.activityListener = who; }

    /** 模型做了一次真实的页面动作并且成功（BrowserActionTool 收尾时调）：只转给界面。不改句柄、不碰租约、不切页签；
     *  不调 {@link #pageOpened}——open、new_tab 成功时已经各通知过一次，这里再通知会重复 */
    public void browserActivity(com.minion.core.tools.browser.BrowserTabHandle handle, String targetId, String action) {
        ActivityListener who = activityListener;
        if (who == null) return;
        String sid = sessionOf(handle);
        if (sid == null || sid.trim().isEmpty() || targetId == null || targetId.trim().isEmpty()) return;
        try { who.onBrowserActivity(sid, targetId.trim(), action); } catch (RuntimeException uiBusy) { /* 界面那边的异常不能连累工具 */ }
    }

    /** 这个句柄是登记给哪个会话的（BrowserPlugin 建工具时登记的那个）；没登记过是 null */
    private String sessionOf(com.minion.core.tools.browser.BrowserTabHandle handle) {
        if (handle == null) return null;
        for (java.util.Map.Entry<String, com.minion.core.tools.browser.BrowserTabHandle> e : tabHandles.entrySet())
            if (e.getValue() == handle) return e.getKey();
        return null;
    }

    /** 右侧面板发现「被盖住就不出画面」（旧版 Chrome 上防遮挡参数不起作用）：把我们放到 minion 后面的那个窗口放回前面，只做得到一次。
     *  有没有动到窗口；false = 不是我们放到后面的（窗口本来就在前面 / 是用户自己最小化的），面板照常出「显示窗口」 */
    public boolean revealPlacedWindow() { return window.bringToFront(); }

    /** 测试用：换掉管窗口的那一个（不碰真窗口） */
    void useWindow(BrowserWindow replacement) { window = replacement; }

    /** 测试用：这个 Chrome 的窗口是不是已经放到 minion 后面了 */
    boolean placedBehind() { return window.behind(); }

    /** session() 里建启动器的那一下（测试换成替身，看 minion 自己启动 Chrome 之后的那件事有没有登记上） */
    protected ChromeLauncher newLauncher(String path) {
        return new ChromeLauncher(path, config.port, Paths.get(config.userDataDir),
                config.headless, config.timeoutMs, config.attach);
    }

    /**
     * 用户在面板上点了「接管」/「继续」，按某个 minion 会话来：它绑过页签就在那个页签上做（回执记在那个页签上，模型在自己的 status 里看得到），
     * 没登记句柄、或者句柄还没绑页签的用浏览器会话当前的页签。都不会去连接 / 启动 Chrome（没打开过页面时报错说明）。
     */
    public com.google.gson.JsonObject pauseForUserTakeover(String sessionId) throws java.io.IOException {
        BrowserSession s = session();
        if (s == null) throw new java.io.IOException("浏览器插件没有配置，没有可以接管的浏览器会话");
        // 点「接管」不去拿会话大锁（浏览器对标优化 P0-6）：带着会话号直接置位，模型正在跑长动作时也立刻生效；
        // 作用域按这个会话算（browser.userTakeoverScope=sessionTabs 只停这个对话，别的对话照常）
        return s.pauseForUserTakeover(sessionId, boundTarget(sessionId));
    }

    public com.google.gson.JsonObject resumeFromUserTakeover(String sessionId) throws java.io.IOException {
        BrowserSession s = session();
        if (s == null) throw new java.io.IOException("浏览器插件没有配置，没有可以继续的浏览器会话");
        return onSessionTab(sessionId, s, new BrowserSession.TabCall<com.google.gson.JsonObject>() {
            @Override public com.google.gson.JsonObject run() throws java.io.IOException { return s.resumeFromUserTakeover(); }
        });
    }

    // ==================== 面板「接管 / 继续」的统一状态与恢复（浏览器对标优化 P0-6，2026-12-25） ====================

    /**
     * 面板的状态行：{state, latchState, userTakeover, paused, uncertain, targetId}。不拿会话大锁、不探页面、不启动 Chrome。
     * state：IDLE / USER_TAKEOVER / PAUSED_LOGIN / UNCERTAIN_WRITE / PAUSED_OTHER；按这个会话登记的页签和会话号算
     */
    public com.google.gson.JsonObject panelTakeoverStatus(String sessionId) {
        com.google.gson.JsonObject idle = new com.google.gson.JsonObject();
        BrowserSession s = existingSession();
        if (s == null) {
            idle.addProperty("state", BrowserSession.STATE_IDLE); idle.addProperty("latchState", "浏览器还没有打开过页面");
            idle.addProperty("userTakeover", false); idle.addProperty("paused", false); idle.addProperty("uncertain", false); idle.addProperty("targetId", "");
            return idle;
        }
        return s.panelTakeoverStatus(boundTarget(sessionId), sessionId == null ? "" : sessionId);
    }

    /**
     * 面板「继续」的统一恢复：{ok, message, state}。resolution 不填 = 继续；confirm_login = 登录已完成；
     * applied / not_applied = 上一次结果不确定的动作，人工核对它是已生效 / 未生效。核对这个页签要探页面，所以只能在后台线程上调。
     */
    public com.google.gson.JsonObject resumeFromPanel(String sessionId, String resolution) throws java.io.IOException {
        BrowserSession s = session();
        if (s == null) throw new java.io.IOException("浏览器插件没有配置，没有可以继续的浏览器会话");
        return s.resumeFromPanel(boundTarget(sessionId), sessionId == null ? "" : sessionId, resolution);
    }

    /** 这个会话登记的句柄现在绑的页签；没登记、没绑是空串 */
    private String boundTarget(String sessionId) {
        com.minion.core.tools.browser.BrowserTabHandle handle = sessionId == null ? null : tabHandles.get(sessionId);
        return handle != null && handle.bound() ? handle.targetId() : "";
    }

    /** 这个会话那边的闩锁状态（页签自己的暂停 / 不确定 + 整个浏览器的「用户接管」；只读内存，不探页面）——面板的状态行用。同样只能在后台线程上调 */
    public com.google.gson.JsonObject latchState(String sessionId) throws java.io.IOException {
        BrowserSession s = session();
        if (s == null) throw new java.io.IOException("浏览器插件没有配置");
        return onSessionTab(sessionId, s, new BrowserSession.TabCall<com.google.gson.JsonObject>() {
            @Override public com.google.gson.JsonObject run() { return s.latchState(); }
        });
    }

    /**
     * Needs You 聚合专用：只读已建好的内存状态，不启动 / 连接 Chrome、不拿会话锁、不读暂停原因正文。
     * 返回 null = 这个会话没有浏览器等待；否则是一句不含敏感内容的标签。绝不触发 Chrome 路径探测。
     */
    public String existingNeedsYou(String sessionId) {
        BrowserSession s = existingSession();
        if (s == null) return null;
        com.minion.core.tools.browser.BrowserTabHandle handle = sessionId == null ? null : tabHandles.get(sessionId);
        // 只有真正绑定过页签的会话才算它的浏览器状态：未绑定会话不能回落全局 current / userTakeover 误报扇出
        if (handle == null || !handle.bound()) return null;
        try { return s.needsYouLabel(handle.targetId()); }
        catch (RuntimeException ignored) { return null; }
    }

    /** 在这个会话绑定的页签上调（绑过页签才切过去：没绑过的句柄走 withHandle 会去连浏览器，面板不能因此把 Chrome 拉起来） */
    private com.google.gson.JsonObject onSessionTab(String sessionId, BrowserSession s, BrowserSession.TabCall<com.google.gson.JsonObject> call) throws java.io.IOException {
        com.google.gson.JsonObject out;
        com.minion.core.tools.browser.BrowserTabHandle handle = sessionId == null ? null : tabHandles.get(sessionId);
        // 面板上用户亲手点的 / 面板读状态：按用户路径走，不套对话租约（句柄指着哪一页就读哪一页，不新建页签、不改绑定）
        if (handle != null && handle.bound()) out = s.asUser(() -> s.withHandle(handle, call));
        else out = call.run();
        return out;
    }

    /** Chrome 在 /json/version 里自己报的版本（如 109.0.5414.120）；这次运行还没有连过 Chrome、或这里是固定注入时为 null。
     *  只读内存里的一个字段，界面线程上调也不卡（探测—— {@code ChromeLauncher.detect()}——要问注册表，别在界面线程上调） */
    public synchronized String reportedVersion() { return launcher == null ? null : launcher.reportedVersion(); }

    /** 首次使用且路径为空时探测本机 Chrome；只在工具后台线程调用，不自动使用 Edge 或下载浏览器。 */
    protected ChromeLauncher.Detection detectBrowser() { return ChromeLauncher.detect(); }

    /**
     * 已经建出来的会话（纯内存，绝不触发 ChromeLauncher.detect / reg.exe，也不启动 Chrome）。
     * 权限解释 / 高危判定等纯元信息路径只能用它；真正执行动作仍走 session()。
     */
    public synchronized BrowserSession existingSession() {
        wireAgentCursor(session);
        return session;
    }

    /** 当前会话；浏览器默认启用，启动模式 path 为空时先自动探测；探测不到才返回 null */
    public synchronized BrowserSession session() {
        if (fixed) return session;
        String path = config.path == null ? "" : config.path.trim();
        if (path.isEmpty() && !config.attach) {
            ChromeLauncher.Detection detected = detectBrowser();
            if (detected != null && detected.found()) {
                config.path = detected.path;
                path = detected.path.trim();
            }
        }
        if (path.isEmpty() && !config.attach) return null;
        if (session == null) {
            launcher = newLauncher(path);
            // minion 自己启动的、有界面的 Chrome：窗口一出来就放到 minion 主窗口后面，页面在右侧面板里看（2026-12-18 用户要求）。
            // 附着模式不是 minion 起的、无头模式没有窗口，都不管
            if (!config.attach && !config.headless) launcher.afterLaunch(process -> window.putBehind(process, mainWindow));
            session = new BrowserSession(launcher, new CdpClient(10000, config.timeoutMs));
            session.setDialogPolicy(config.dialogPolicy);   // 页面弹窗：停下来问，还是替用户点确定 / 取消
            session.setPolicy(BrowserPolicy.parse(config.allowedOrigins, config.deniedOrigins, config.dangerousPatterns));   // 站点策略 / 危险动作（BR8）
            // 站点档案（内网浏览器方案 BR15）：当前页面属于哪个站点、它的 denyClickText 要不要确认，会话按这个目录里的档案现看
            session.setSites(sites);
            // 站点并发锁（内网浏览器方案 BR10）：整个 JVM 共用的那一份，各会话都挂在它上面；等多久按 tools.json（0 = 不加锁）
            session.setSiteLock(SiteLockManager.shared(), config.siteLockTimeoutMs);
            // 下载动作不带 path 时的目录（内网浏览器方案 BR11）：tools.json 的 browser.downloadDir，空 = 工作区下的 browser-downloads
            session.setDefaultDownloadDir(config.downloadDir);
        }
        wireAgentCursor(session);   // 幂等：无论 session 本次新建还是早已存在都确保开关来源已注入
        session.adoptConfig(config);   // 浏览器对标优化 A 组的开关（同一个对象，设置页改了立刻生效）
        return session;
    }

    private BrowserSession lastWiredCursorLogSession;

    /** 工作区可视化指针（tools.json 的 browser.agentCursorEnabled）：给会话一个现读的开关来源，和 auditEnabled 一样改了配置不用重建工具。
     *  每次取会话都幂等重设一次（纯设一个引用，无副作用），避免已存在的 session 被旁路后 hub 一直用默认恒开来源。 */
    private void wireAgentCursor(BrowserSession session) {
        if (session == null) return;   // ofSession(null) 是既有测试在用的写法
        session.setAgentCursorEnabledBy(() -> config.agentCursorEnabled);
        if (lastWiredCursorLogSession != session) {
            lastWiredCursorLogSession = session;
            com.minion.core.diagnostics.DiagnosticLog.info("browser-cursor",
                    "BrowserManager wireAgentCursor browser.agentCursorEnabled=" + config.agentCursorEnabled
                            + " hubEnabled=" + session.agentActions().isEnabled());
        }
    }

    /**
     * 配置变更：关掉 minion 自启的 Chrome（当前已打开页面会丢失），下次 session() 按新配置懒建。
     * 复用外部 Chrome 实例时 launcher.stop() 是空操作（process 为 null），只断开自己的调试连接。
     */
    public synchronized void reconfigure(BrowserConfig next) {
        if (fixed) return;
        if (next != null) config.copyFrom(next);
        stopLauncher();
        dropSession();
    }

    /** 退出钩子调用 */
    public synchronized void shutdown() {
        if (fixed) return;
        stopLauncher();
        dropSession();
    }

    private void dropSession() {
        if (session != null) {
            try { session.close(); } catch (RuntimeException ignored) { }
            session = null;
        }
    }

    private void stopLauncher() {
        if (launcher != null) {
            launcher.stop();
            launcher = null;
        }
        window.forget();   // 这个 Chrome 关了：它的窗口不再是「我们放到后面的」
    }
}
