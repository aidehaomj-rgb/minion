package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import com.minion.core.diagnostics.DiagnosticLog;

import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 右侧「浏览器」面板的实时画面与用户输入通道：一条独立调试连接附着到指定页签，模型会话不经过它。
 *
 * <p>不碰 {@link BrowserSession} 的连接和锁：只读 Chrome 的调试端口，唯一的写操作是帧回执（{@code Page.screencastFrameAck}）。
 * 帧不进 {@link CdpClient} 的事件环形缓冲（{@link CdpClient.FrameListener}）。2 秒没有新帧时先问清楚窗口 / 页面现在是什么状态，
 * 再定时抓截图兜底（Chrome 没在监听时只显示「未启动」，<b>绝不启动 Chrome</b>）。面板不可见时必须 {@link #stop()}：线程、连接都关掉。
 *
 * <p>画面停了的原因（2026-12-18，内网 Chrome 109 上右侧一片黑、只剩一句截图超时）：窗口最小化了，或者被别的窗口完全挡住——
 * 这两种情况 Chrome 都把页面当成「看不见」，不再出帧；旧版 Chrome 上连兜底截图都不回来。所以画面一停就查这两件事
 * （{@link #diagnose}）：查出来就把原因写到状态行、告诉面板 {@link Listener#stalled}（面板给出「显示窗口」的入口），
 * 页面看不见时的截图只等一小会儿、卡住了不反复试。把窗口还原 / 提到前面会抢走前台，<b>只在用户点了「显示窗口」才做</b>
 * （{@link #showWindow()}）。「被挡住」本身靠启动参数解决（{@link ChromeLauncher#KEEP_RENDERING_FLAGS}）；最小化的窗口没有参数可救。
 *
 * <p>线程：一个守护线程负责连接 / 重连 / 查状态 / 兜底截图；帧在 OkHttp 的读线程上到（监听者要轻，自己转线程）。
 * {@link Source} 会在镜像线程上调，里面可能拿会话的锁——所以 {@link #stop()} 直接断连接，不等线程。
 *
 * <p>换页签时沿用连接（浏览器对标 P1-4，2026-12-25）：端点没变、这条连接还活着，只是要看的页签换了（跟着模型切页、用户手动选页签），
 * 就不再整条断开重连——在同一条连接上停掉旧页签的推流、把它解附着（{@code Target.detachFromTarget}），再附着新的
 * （{@code Target.attachToTarget}）、开页面域和推流；少一次握手，画面切得快。中途任何一步不成自动退回原来的断开重连，
 * 画面不会卡住。tools.json 的 {@code browser.mirrorReuseConnection=false} 恢复每次换页签都断开重连。</p>
 *
 * <p>单帧字节预算（P0-4，2026-12-27，默认关）：开着时超过预算的超大帧最多每隔 {@code browser.mirrorByteBudgetIntervalMs}
 * 毫秒交给面板一张，间隔里到的只回执、不交付（省面板解码和内存，推流不会卡住）；没超过预算的帧照常。
 * 面板经 {@link #setByteBudgetSuppliers} 接 tools.json 的 {@code browser.mirrorByteBudgetEnabled} /
 * {@code mirrorFrameByteBudget} / {@code mirrorByteBudgetIntervalMs}，每帧现看；没接就按关，和没有这个功能时一样。</p>
 */
public final class BrowserMirror implements AutoCloseable {

    /** 一帧画面和它的位置信息（都在镜像线程或读线程上调；实现里自己转界面线程）：offsetX / offsetY = 这一帧在页面上的位置，viewportWidth / viewportHeight = 视口大小（兜底截图四项都是 0） */
    public interface Listener {
        void frame(byte[] jpeg, int offsetX, int offsetY, int viewportWidth, int viewportHeight);
        /** 连接状态：connected = 现在收得到画面；text 是给用户看的一句 */
        void status(String text, boolean connected);
        /** 开始镜像另一个页签 */
        void target(String targetId);
        /**
         * 画面收不到、而且只能等用户处理：面板给出「显示窗口」的入口（{@link BrowserMirror#showWindow()}）。画面回来了、换了页签、断开了，再报一次
         * {@link Stall#NONE}。在镜像线程上调，实现里自己转界面线程。
         */
        default void stalled(Stall stall) {}
        /**
         * 「指选元素」的结果（M4-A）：成功时 pick 非空、error 空；读不到元素 / 无连接 / 出错时 pick 空、error 一句人话。
         * 在镜像线程上调，实现里自己转界面线程。
         */
        default void picked(BrowserPick pick, String error) {}
    }

    /** 画面为什么收不到 */
    public enum Stall {
        /** 收得到（或者 Chrome 没起来、没有页签——那不是「卡住」，状态行另有话说） */
        NONE,
        /** 浏览器窗口最小化了：Chrome 不给最小化的窗口出画面，只能把窗口还原 */
        MINIMIZED,
        /** 窗口在，但页面被 Chrome 当成看不见：被别的窗口完全挡住，或者这个页签不在它那个窗口的最前面 */
        HIDDEN
    }

    /** 怎么建调试连接（测试换成记命令的假连接）；默认新建一条 okhttp WebSocket 连接 */
    public interface Clients { CdpClient create(); }

    /** 去哪儿找 Chrome、附着哪个页签（面板实现；都在镜像线程上调） */
    public interface Source {
        /** 浏览器级调试端点；Chrome 没在监听 / 没配置时 null。只查询，不能启动 Chrome */
        String browserEndpoint();
        /** 要镜像的页签；没有页签是空串 */
        String targetId();
        /** false = 不收帧（tools.json 的 browser.screencast=false），只连着看状态 */
        boolean screencastEnabled();
    }

    /** 多久回头看一眼端点和目标页签（切页签之后最迟这么久跟上） */
    static final long CHECK_MS = 1500;
    /** 这么久没有新帧就当画面停了，开始截图兜底 */
    static final long IDLE_MS = 2000;
    /** 兜底截图的间隔 */
    static final long POLL_MS = 1500;
    /** 画面停着、而且已经看不见了的时候，多久重新问一次「最小化了吗 / 看得见吗」（用户把窗口让开之后最迟这么久画面回来）；看得见时每张截图前都问 */
    static final long DIAGNOSE_MS = 3000;
    /** 问状态、以及页面看不见时的兜底截图，每条命令最多等这么久：旧版 Chrome 上这种截图一直不回来，不值得等满默认的 10 秒 */
    static final int PROBE_TIMEOUT_MS = 2500;
    /** 页面看不见时的兜底截图卡住过之后，隔这么久再试一次（也许只是那一下没回来） */
    static final long HIDDEN_RETRY_MS = 15000;
    static final int FRAME_QUALITY = 60, SHOT_QUALITY = 50, MAX_WIDTH = 1100, MAX_HEIGHT = 700, EVERY_NTH = 2;
    /** 单帧字节预算的出厂阈值（字节）和超大帧慢刷保底的出厂间隔（毫秒）：tools.json 的 browser.mirrorFrameByteBudget / mirrorByteBudgetIntervalMs */
    static final int DEFAULT_FRAME_BYTE_BUDGET = 262144;
    static final long DEFAULT_BYTE_BUDGET_INTERVAL_MS = 2000L;
    /** 预算和间隔的下限：再小就起不到保护作用 */
    static final int MIN_FRAME_BYTE_BUDGET = 65536;
    static final long MIN_BYTE_BUDGET_INTERVAL_MS = 200L;

    static final String MINIMIZED_TEXT = "浏览器窗口最小化了，收不到画面：Chrome 不给最小化的窗口出画面，点「显示窗口」把它还原";
    static final String HIDDEN_TEXT = "浏览器窗口被挡住了、或者这个页签不在最前面，收不到画面：点「显示窗口」，或者让开挡住它的窗口";
    static final String MINIMIZED_SHOT_TEXT = "浏览器窗口最小化了：画面按截图更新";
    static final String HIDDEN_SHOT_TEXT = "浏览器窗口被挡住了、或者这个页签不在最前面：画面按截图更新";
    static final String SHOWN_TEXT = "已把浏览器窗口显示到前面";

    /**
     * 这一条连接上问到的窗口 / 页面状态（换连接就整个作废重来）。只在镜像线程上碰。
     */
    private static final class State {
        /** 上一次问到窗口 / 页面状态的时间；0 = 这条连接上还没问过 */
        long diagnosedAt;
        /** 问到了（Chrome 认这两个命令）；false = 不知道，按「看得见」处理——和以前一样只抓兜底截图 */
        boolean known;
        /** 窗口最小化了 */
        boolean minimized;
        /** 页面被 Chrome 当成看不见（最小化也算） */
        boolean hidden;
        /** {@code Browser.getWindowForTarget} 给的窗口号（给「显示窗口」还原窗口用）；-1 = 不知道 */
        long windowId = -1;
        /** 页面看不见时的兜底截图卡住的时间；0 = 没卡住 */
        long hungAt;
        /** 上一次兜底截图的时间 */
        long lastPollAt;
        /** 2.4.46 非最小化后台页连续截图失败的次数：成功即清零；下一次重试换一种取图方式。只在镜像线程上读写 */
        int shotFailStreak;
        /** 最小化了，或者页面被当成看不见 */
        boolean offScreen() { return known && (minimized || hidden); }
        boolean hanging() { return hungAt != 0; }
    }

    private final Source source;
    private final Listener listener;
    /** 每秒最多交给监听者几帧（0 = 不限）：到得更密的推流帧照样回执，只是不交出去（browser.screencast.fps，省 CPU） */
    private final int maxFps;
    private final BrowserDiagnostics diagnostics = new BrowserDiagnostics();
    private volatile long lastAgentActivityAtMs;
    private volatile int appliedEveryNth = EVERY_NTH;
    private volatile int appliedMaxFps;
    private BooleanSupplier adaptiveEnabled = () -> true;
    private IntSupplier adaptiveTargetFps = () -> 15;
    private LongSupplier adaptiveHoldMs = () -> 3000L;
    /** 上一帧交给监听者的时间 */
    private volatile long lastDeliveredAt;
    private volatile double lastFrameTimestamp;
    private final Object startStop = new Object();
    private Thread worker;
    /** 新连接怎么建（测试替换） */
    private volatile Clients clients = () -> new CdpClient(5000, 10000);
    /** 换页签时这条连接留不留：面板接 tools.json 的 browser.mirrorReuseConnection，每次换页签现看；没接就按留 */
    private volatile BooleanSupplier reuseConnection = () -> true;
    /** 单帧字节预算开不开（tools.json 的 browser.mirrorByteBudgetEnabled）：每帧现看；没接就按关，和没有这个功能时一样 */
    private volatile BooleanSupplier byteBudgetEnabled = () -> false;
    /** 单帧 JPEG 超过多少字节算超大帧、两张超大帧之间最少隔多久（毫秒）：tools.json 的 browser.mirrorFrameByteBudget / mirrorByteBudgetIntervalMs */
    private volatile IntSupplier byteBudgetBytes = () -> DEFAULT_FRAME_BYTE_BUDGET;
    private volatile LongSupplier byteBudgetInterval = () -> DEFAULT_BYTE_BUDGET_INTERVAL_MS;
    /** 2.4.46 后台页兜底截图恢复（默认不注入 = 旧行为）：非最小化的后台页用更快的截图参数，截图失败后隔 hiddenRetryMs 重试 */
    private volatile BooleanSupplier hiddenShotRecoverEnabled = () -> false;
    private volatile IntSupplier hiddenRetryMs = () -> 4000;
    /** 2.4.46 主窗口最小化时挂起观看：不抓兜底截图，也不把画面交给面板（推流回执照发，连接不断） */
    private volatile BooleanSupplier viewerSuspended = () -> false;
    /** 上一张超大帧交给监听者的时间，和它是哪个页面会话的（换了页面会话就重新算：新连接的第一张超大帧不用等） */
    private volatile long lastOversizedAt;
    private volatile String oversizedSession = "";
    /** 上一张超大帧的时间「读、判断间隔、更新」只许一个线程同时做：两个线程同时进到超大帧分支时，一个间隔里最多放一张 */
    private final Object byteBudgetLock = new Object();
    /** 被预算跳过的帧数（累计） */
    private final AtomicLong skippedByByteBudget = new AtomicLong();
    /** 预算量间隔用的时间（测试换成假时钟）；只在开关打开时读 */
    private volatile LongSupplier byteBudgetClock = System::currentTimeMillis;
    /** Chrome 报过「附着断了」的最近一个页签：同连接换页签时它那一边不用再发解附着（对已经没了的页面会话发会报错） */
    private volatile String lastDetachedTargetId = "";
    private final CdpClient.SessionListener detachNotes = new CdpClient.SessionListener() {
        @Override public void attachedToTarget(String parentSessionId, String sessionId, String targetId, String type) { }
        @Override public void detachedFromTarget(String parentSessionId, String targetId) {
            if (targetId != null && !targetId.isEmpty()) lastDetachedTargetId = targetId;
        }
    };
    private volatile boolean running;
    /** 被换页签 / 换端点时置位：下一圈立刻重查，不用等 CHECK_MS */
    private volatile boolean poked;
    private volatile CdpClient client;
    private volatile String activeSessionId;
    private volatile int liveCastEveryNth = EVERY_NTH;
    private volatile int liveCastMaxFps;
    private volatile boolean screencast;
    private Supplier<String> chromeVersionSupplier = () -> null;
    private volatile String inputTarget = "";
    private final Object earlyFrameLock = new Object();
    private final java.util.List<PendingFrame> earlyFrames = new java.util.ArrayList<PendingFrame>();
    private boolean earlyFrameBuffering;
    private static final class PendingFrame {
        final CdpClient from;
        final String sid;
        final JsonObject params;
        PendingFrame(CdpClient from, String sid, JsonObject params) { this.from = from; this.sid = sid; this.params = params; }
    }
    private final ConcurrentLinkedQueue<PendingInput> inputs = new ConcurrentLinkedQueue<PendingInput>();
    private final ConcurrentLinkedQueue<PendingPick> picks = new ConcurrentLinkedQueue<PendingPick>();
    private static final int MAX_PENDING_PICKS = 8;
    private static final class PendingPick {
        final String target;
        final double x, y;
        PendingPick(String target, double x, double y) { this.target = target; this.x = x; this.y = y; }
    }
    private static final class PendingInput {
        final String target;
        final JsonObject event;
        PendingInput(String target, JsonObject event) { this.target = target; this.event = event; }
    }
    /** 最近一帧推流帧到的时间（连接刚建好时也记一次，兜底截图从这之后 2 秒才开始） */
    private volatile long lastFrameAt;
    /** 用户在面板上点了「显示窗口」：下一圈去做（只在镜像线程上做——它用的是镜像自己的连接） */
    private volatile boolean showRequested;
    /** 现在报给面板的「画面为什么收不到」（Stall.NONE = 收得到）；只在镜像线程上碰 */
    private Stall stall = Stall.NONE;

    public BrowserMirror(Source source, Listener listener) {
        this(source, listener, 0);
    }

    /** @param maxFps 每秒最多交给监听者几帧（<= 0 = 不限） */
    public BrowserMirror(Source source, Listener listener, int maxFps) {
        if (source == null || listener == null) throw new IllegalArgumentException("BrowserMirror 需要 Source 和 Listener");
        this.source = source;
        this.listener = listener;
        this.maxFps = maxFps <= 0 ? 0 : maxFps;
        this.appliedMaxFps = this.maxFps;
    }

    /** 同上，另外指定怎么建调试连接（测试用：看换页签时连接留没留、发了哪些命令；生产走上面两个构造器） */
    BrowserMirror(Source source, Listener listener, int maxFps, Clients clients) {
        this(source, listener, maxFps);
        if (clients != null) this.clients = clients;
    }

    /** 换页签时这条连接留不留（tools.json 的 browser.mirrorReuseConnection）：每次换页签现看这个来源，改了配置不用重建镜像 */
    public void setReuseConnectionSupplier(BooleanSupplier supplier) {
        if (supplier != null) reuseConnection = supplier;
    }
    public BrowserDiagnostics diagnostics() { return diagnostics; }
    /** Records a model-agent action for adaptive streaming policy consumers. */
    public void onAgentActivity(long nowMs) { lastAgentActivityAtMs = nowMs; }
    public void resetAgentActivity() { lastAgentActivityAtMs = 0; }
    public void setAdaptiveSuppliers(BooleanSupplier enabled, IntSupplier target, LongSupplier hold) {
        if (enabled != null) adaptiveEnabled = enabled;
        if (target != null) adaptiveTargetFps = target;
        if (hold != null) adaptiveHoldMs = hold;
    }

    /**
     * 单帧字节预算（tools.json 的 browser.mirrorByteBudgetEnabled / mirrorFrameByteBudget / mirrorByteBudgetIntervalMs）：
     * 开着时超过预算的超大帧最多每隔一段间隔交给监听者一张，其余只回执、不交付；没接就按关。
     * 每帧现看这几个来源，改了配置不用重建镜像。预算最小按 64KB、间隔最小按 200 毫秒生效。
     */
    public void setByteBudgetSuppliers(BooleanSupplier enabled, IntSupplier budgetBytes, LongSupplier intervalMs) {
        if (enabled != null) byteBudgetEnabled = enabled;
        if (budgetBytes != null) byteBudgetBytes = budgetBytes;
        if (intervalMs != null) byteBudgetInterval = intervalMs;
    }

    /** 2.4.46 后台页兜底截图恢复：enabled 开关、retryMs 非最小化后台页截图超时后的重试间隔（毫秒）。没注入就按旧行为 */
    public void setHiddenShotRecoverSuppliers(BooleanSupplier enabled, IntSupplier retryMs) {
        if (enabled != null) hiddenShotRecoverEnabled = enabled;
        if (retryMs != null) hiddenRetryMs = retryMs;
    }

    /** 2.4.46 主窗口最小化时挂起观看（面板接 Stage 的 iconified）；没注入就不挂起 */
    public void setViewerSuspendedSupplier(BooleanSupplier supplier) {
        if (supplier != null) viewerSuspended = supplier;
    }

    /** 页面看不见时兜底截图的重试间隔：最小化恒 15 秒（旧契约不变）；开关没开恒 15 秒；否则取配置值夹在 1500..15000 */
    long hiddenRetryAfterMs(State state) { return hiddenRetryAfterMs(state.minimized); }

    long hiddenRetryAfterMs(boolean minimized) {
        if (minimized) return HIDDEN_RETRY_MS;
        if (!hiddenShotRecoverEnabled.getAsBoolean()) return HIDDEN_RETRY_MS;
        long v = hiddenRetryMs.getAsInt();
        if (v < 1500L) return 1500L;
        if (v > HIDDEN_RETRY_MS) return HIDDEN_RETRY_MS;
        return v;
    }

    /** 兜底截图的参数：看得见的页面、最小化、或开关没开时就是原来那两个；只有非最小化的后台页且开关开着才用快速截图参数，
     *  上一次截图失败后的那一次（连续失败次数为奇数）再换成不走合成器的取图方式 */
    JsonObject buildIdleShotParams(State state, boolean off) {
        return buildIdleShotParams(state.minimized, off, state.shotFailStreak);
    }

    JsonObject buildIdleShotParams(boolean minimized, boolean off, int shotFailStreak) {
        JsonObject shot = legacyShotParams();
        if (!off || minimized || !hiddenShotRecoverEnabled.getAsBoolean()) return shot;
        shot.addProperty("captureBeyondViewport", false);
        shot.addProperty("optimizeForSpeed", true);
        if (shotFailStreak > 0 && shotFailStreak % 2 == 1) shot.addProperty("fromSurface", false);
        return shot;
    }

    private static JsonObject legacyShotParams() {
        JsonObject shot = new JsonObject();
        shot.addProperty("format", "jpeg");
        shot.addProperty("quality", SHOT_QUALITY);
        return shot;
    }

    /** Chrome 不认这组参数时的报错（Invalid parameters / -32602 / Unknown parameter） */
    static boolean isCdpParamRejected(Throwable failure) {
        String message = failure == null ? null : failure.getMessage();
        if (message == null) return false;
        return message.contains("Invalid parameters") || message.contains("-32602") || message.contains("Unknown parameter");
    }

    /** 发一条兜底截图命令：页面看不见时用短超时（旧版 Chrome 上这种截图可能一直不回来）；
     *  只有非最小化的后台页、而且 Chrome 明确不认这组参数时返回 null，由调用方决定要不要用原来的参数补发 */
    private JsonObject capture(CdpClient link, String sessionId, JsonObject shot, boolean off, boolean mayFallBack) throws IOException {
        try {
            return off ? link.command(sessionId, "Page.captureScreenshot", shot, PROBE_TIMEOUT_MS)
                    : link.command(sessionId, "Page.captureScreenshot", shot);
        } catch (IOException | RuntimeException shotFailed) {
            if (mayFallBack && isCdpParamRejected(shotFailed)) return null;
            throw shotFailed;
        }
    }
    /** 被单帧字节预算跳过的帧数（累计）：测试和诊断读 */
    public long framesSkippedByByteBudget() { return skippedByByteBudget.get(); }
    /** 预算量间隔用的时间（测试换成假时钟） */
    void setByteBudgetClock(LongSupplier clock) { if (clock != null) byteBudgetClock = clock; }
    /** 生效的单帧预算（字节）：不低于 64KB */
    int effectiveByteBudget() { return Math.max(MIN_FRAME_BYTE_BUDGET, byteBudgetBytes.getAsInt()); }
    /** 生效的超大帧间隔（毫秒）：不低于 200 */
    long effectiveByteBudgetIntervalMs() { return Math.max(MIN_BYTE_BUDGET_INTERVAL_MS, byteBudgetInterval.getAsLong()); }

    public void setChromeVersionSupplier(Supplier<String> supplier) {
        if (supplier != null) chromeVersionSupplier = supplier;
    }
    int desiredEveryNth(long now) { return adaptiveEnabled.getAsBoolean() && lastAgentActivityAtMs > 0 && now - lastAgentActivityAtMs <= adaptiveHoldMs.getAsLong() ? 1 : EVERY_NTH; }
    int desiredMaxFps(long now) { return adaptiveEnabled.getAsBoolean() && lastAgentActivityAtMs > 0 && now - lastAgentActivityAtMs <= adaptiveHoldMs.getAsLong() ? adaptiveTargetFps.getAsInt() : maxFps; }
    int appliedEveryNth() { return appliedEveryNth; }
    int appliedMaxFps() { return appliedMaxFps; }

    /** 开始（已经在跑就只当催一下）；Chrome 没起来也没关系——线程会每 1.5 秒看一眼，起来了自动连上 */
    public void start() {
        synchronized (startStop) {
            running = true;
            if (worker == null || !worker.isAlive()) {
                worker = new Thread(this::loop, "minion-browser-mirror");
                worker.setDaemon(true);
                worker.start();
            }
        }
    }

    /** 停：先断连接（面板已经看不到了，别再占 Chrome），再叫停线程。不阻塞等线程 */
    public void stop() {
        CdpClient current;
        synchronized (startStop) {
            running = false;
            current = client;
        }
        if (current != null) current.disconnect();
        clearEarlyFrameBuffer();
        inputTarget = ""; inputs.clear();
        picks.clear();
        Thread thread = worker;
        if (thread != null && thread != Thread.currentThread()) thread.interrupt();
    }

    /** 面板切了页签 / 换了会话：让它尽快重查目标 */
    public void poke() { poked = true; }

    /** 用户在当前画面上的一次输入；只进入当前页签的串行队列，绝不启动 Chrome。 */
    public boolean input(JsonObject event) {
        String target = inputTarget;
        if (!running || target.isEmpty() || event == null || BrowserInput.calls(event).isEmpty() || inputs.size() >= 256) return false;
        inputs.add(new PendingInput(target, event.deepCopy()));
        poked = true;
        return true;
    }

    /**
     * 「指选元素」（M4-A）：用户在当前画面上点了一个 CSS 视口坐标，排队让镜像连接只读地读元素角色 / 文本 / 选择器 / 框
     * （DOM.getNodeForLocation + DOM.describeNode + DOM.getBoxModel），结果经 {@link Listener#picked} 回报。
     * 不启动 Chrome、不点页面、不改页面；没有连接 / 页签时返回 false，面板明确提示。
     */
    public boolean pick(double cssX, double cssY) {
        String target = inputTarget;
        if (!running || target.isEmpty() || Double.isNaN(cssX) || Double.isNaN(cssY) || cssX < 0 || cssY < 0
                || picks.size() >= MAX_PENDING_PICKS) return false;
        picks.add(new PendingPick(target, cssX, cssY));
        poked = true;
        return true;
    }

    int pendingPicks() { return picks.size(); }

    int pendingInputs() { return inputs.size(); }
    public void discardPendingInputs() {
        java.util.List<PendingInput> releases = new java.util.ArrayList<PendingInput>();
        PendingInput next;
        while ((next = inputs.poll()) != null) {
            String action = next.event.has("action") ? next.event.get("action").getAsString() : "";
            if ("mouseReleased".equals(action) || "keyUp".equals(action)) releases.add(next);
        }
        inputs.addAll(releases);
    }

    /**
     * 用户点了面板上的「显示窗口」：浏览器窗口最小化了就把它还原，被挡住就把它提到前面。<b>会激活浏览器窗口（抢走前台）</b>，
     * 所以只由用户亲手点，镜像自己绝不调。还没连上时这个请求留着，连上之后做。
     */
    public void showWindow() { showRequested = true; }

    /** 「显示窗口」的请求还挂着没做（面板还没连上 Chrome，或者镜像线程还没轮到）；测试 / 诊断用 */
    public boolean showWindowRequested() { return showRequested; }

    public boolean running() { return running; }

    /** 镜像线程还在不在（测试用：停了之后等它真的退出） */
    boolean workerAlive() {
        Thread thread = worker;
        return thread != null && thread.isAlive();
    }

    @Override public void close() { stop(); }

    private void loop() {
        CdpClient mine = null;
        String endpoint = null, targetId = "", sessionId = null;
        // 这条连接上问到的窗口 / 页面状态；没连着时 null
        State state = null;
        long lastCheckAt = 0;
        lastStatusKey = "";
        while (running) {
            long now = System.currentTimeMillis();
            try {
                if (now - lastCheckAt >= CHECK_MS || poked) {
                    lastCheckAt = now;
                    poked = false;
                    String found = source.browserEndpoint();
                    String target = found == null ? "" : source.targetId();
                    boolean stream = source.screencastEnabled();
                    if (found == null) {
                        drop("未启动：Chrome 还没有起来（模型第一次用浏览器工具时会自动启动）", false);
                        endpoint = null; targetId = ""; sessionId = null; activeSessionId = null; mine = null; state = null;
                    } else if (target.isEmpty()) {
                        drop("Chrome 已启动，但没有可以显示的页签", false);
                        endpoint = null; targetId = ""; sessionId = null; activeSessionId = null; mine = null; state = null;
                    } else if (mine == null || !found.equals(endpoint) || !target.equals(targetId) || stream != screencast) {
                        // 只是换了页签、端点没变、这条连接还活着：不断线，在同一条连接上换附着的页签（P1-4）；换不成再走下面的断开重连
                        String reused = null;
                        beginEarlyFrameBuffer();
                        if (mine != null && stream == screencast && found.equals(endpoint) && reuseConnection.getAsBoolean() && mine.isConnected())
                            reused = switchTarget(mine, sessionId, targetId, found, target, stream);
                        if (reused != null) {
                            sessionId = reused;
                            targetId = target;
                            inputTarget = target;
                            inputs.clear();
                            picks.clear();
                            lastFrameAt = now;
                            lastFrameTimestamp = 0;
                            state = new State();
                            listener.target(target);
                            finishEarlyFrameBufferAndFlush();
                            report(stream ? "已连接" : "已连接（实时画面已关：只看状态）", true);
                        } else {
                            // 新连接 / 换了端点 / 同连接换页签没成 / 推流开关变了：旧连接整个不要（旧页签的 startScreencast 随连接一起失效）
                            if (mine != null) mine.disconnect();
                            beginEarlyFrameBuffer();
                            CdpClient fresh = clients.create();
                            final CdpClient owner = fresh;
                            fresh.setFrameListener((sid, params) -> onPushedFrame(owner, sid, params));
                            fresh.setSessionListener(detachNotes);
                            try {
                                fresh.connect(found);
                                String sid = attachAndStart(fresh, found, target, stream);
                                mine = fresh;
                                client = fresh;
                                endpoint = found;
                                targetId = target;
                                sessionId = sid;
                                inputTarget = target;
                                inputs.clear();
                                picks.clear();
                                screencast = stream;
                                lastFrameAt = now;
                                lastFrameTimestamp = 0;
                                state = new State();
                                listener.target(target);
                                finishEarlyFrameBufferAndFlush();
                                report(stream ? "已连接" : "已连接（实时画面已关：只看状态）", true);
                            } catch (IOException | RuntimeException problem) {
                                clearEarlyFrameBuffer();
                                fresh.disconnect();
                                if (client == fresh) client = null;
                                activeSessionId = null;
                                mine = null; endpoint = null; targetId = ""; sessionId = null; state = null; inputTarget = ""; inputs.clear(); picks.clear();
                                report("连接失败：" + problem.getMessage(), false);
                            }
                        }
                    }
                }
                if (mine != null && sessionId != null && state != null) {
                    drainInputs(mine, sessionId, targetId);
                    drainPicks(mine, sessionId, targetId);
                    if (!mine.isConnected()) {           // Chrome 关了 / 调试连接断了：下一圈重查端点
                        drop("连接已断开", false);
                        mine.disconnect(); mine = null; endpoint = null; sessionId = null; activeSessionId = null; client = null; state = null; inputTarget = ""; inputs.clear(); picks.clear();
                    } else if (showRequested) {
                        showRequested = false;
                        showWindow(mine, sessionId, targetId, state);
                    } else if (screencast && !viewerSuspended.getAsBoolean() && now - lastFrameAt >= IDLE_MS) {
                        // 兜底：画面停了两秒（页面不动 / 窗口最小化 / 被遮挡）——先查清楚为什么，再定时抓一张
                        idle(mine, sessionId, targetId, state);
                    } else if (stall != Stall.NONE) {
                        // 推流帧又来了：画面回来了
                        state.hungAt = 0;
                        setStall(Stall.NONE);
                        report("已连接", true);
                    }
                }
            } catch (RuntimeException problem) {
                clearEarlyFrameBuffer();
                report("镜像出错：" + problem.getMessage(), false);
            }
            if (!running) break;
            applyAdaptiveTick(System.currentTimeMillis());
            try { Thread.sleep(200); }
            catch (InterruptedException interrupted) { break; }
        }
        if (mine != null) mine.disconnect();
        if (client == mine) client = null;
        setStall(Stall.NONE);
        // 停了之后又被很快 start()：那一次 start() 看到本线程还没退就没有另起线程——由本线程在退出前补起一个
        synchronized (startStop) { if (worker == Thread.currentThread()) worker = null; }
        if (running) start();
    }

    /**
     * 同一条连接上换附着的页签（P1-4）：旧页签的推流停掉、把它从这条连接上解附着，再附着新页签、开页面域和推流。返回新的页面会话 id；
     * 中途任何一步不成返回 null，由调用方走原来的断开重连（旧内核不认解附着、附着失败、连接断了……画面不会卡在旧页上）。
     * 旧页签已经被 Chrome 关掉了（报过附着断开）的就不用再对它发命令——对已经没了的页面会话发会报错，白白重连一次。
     * 只在镜像线程上调。
     */
    private String switchTarget(CdpClient link, String oldSessionId, String oldTargetId, String endpoint, String target, boolean stream) {
        try {
            boolean oldAlreadyGone = !oldTargetId.isEmpty() && oldTargetId.equals(lastDetachedTargetId);
            if (!oldAlreadyGone && oldSessionId != null) {
                try { link.command(oldSessionId, "Page.stopScreencast", new JsonObject()); }
                catch (IOException | RuntimeException oldTabIsQuietAlready) { /* 旧页签已经不出帧了（正在跳转 / 没响应）：接着换 */ }
                JsonObject detach = new JsonObject();
                detach.addProperty("sessionId", oldSessionId);
                link.command(CdpClient.BROWSER, "Target.detachFromTarget", detach);
            }
            return attachAndStart(link, endpoint, target, stream);
        } catch (IOException | RuntimeException problem) {
            DiagnosticLog.info("browser", "镜像同连接换页签没有成，退回断开重连: " + problem.getMessage());
            activeSessionId = null;
            return null;
        }
    }

    /**
     * 在这条连接上附着到 target（扁平化）、开页面域、要画面就开推流；返回页面会话 id。新连接之后的第一次附着和同一条连接上换页签
     * 都走这里，推流参数和 {@link #appliedEveryNth} / {@link #appliedMaxFps} 的记法两条路一致（自适应推流据此接着调）。只在镜像线程上调。
     */
    private String attachAndStart(CdpClient link, String endpoint, String target, boolean stream) throws IOException {
        JsonObject attach = new JsonObject();
        attach.addProperty("targetId", target);
        attach.addProperty("flatten", true);
        String sid = text(link.command(CdpClient.BROWSER, "Target.attachToTarget", attach), "sessionId");
        if (sid.isEmpty()) throw new IOException("附着页签失败");
        activeSessionId = sid;   // 从这一刻起只认这个页面会话的帧：换页签时旧页签迟到的帧丢掉
        link.command(sid, "Page.enable", new JsonObject());
        if (stream) {
            long castNow = System.currentTimeMillis();
            int initialNth = desiredEveryNth(castNow);
            int initialFps = desiredMaxFps(castNow);
            link.command(sid, "Page.startScreencast", castParameters(initialNth));
            appliedEveryNth = initialNth;
            appliedMaxFps = initialFps;
            liveCastEveryNth = initialNth;
            liveCastMaxFps = initialFps;
            logConnection(endpoint, target, sid);
        }
        return sid;
    }

    private void drainInputs(CdpClient link, String sessionId, String targetId) {
        PendingInput next;
        int count = 0;
        while (running && count++ < 64 && (next = inputs.poll()) != null) {
            if (!next.target.equals(targetId)) continue;
            try {
                for (BrowserInput.Call call : BrowserInput.calls(next.event)) link.command(sessionId, call.method, call.params);
            } catch (IOException | RuntimeException problem) {
                report("输入没有做成：" + problem.getMessage(), false);
            }
        }
    }

    /** 只读指选：每圈最多处理 4 个排队的点击；结果 / 错误都经 Listener.picked 回给面板 */
    private void drainPicks(CdpClient link, String sessionId, String targetId) {
        PendingPick next;
        int count = 0;
        while (running && count++ < 4 && (next = picks.poll()) != null) {
            if (!next.target.equals(targetId)) continue;
            try {
                JsonObject located = link.command(sessionId, "DOM.getNodeForLocation", BrowserPick.nodeForLocationParams(next.x, next.y));
                int backend = number(located, "backendNodeId");
                if (backend <= 0) { listener.picked(null, "这个位置没有页面元素"); continue; }
                JsonObject described = link.command(sessionId, "DOM.describeNode", BrowserPick.describeNodeParams(backend));
                JsonObject box = null;
                try { box = link.command(sessionId, "DOM.getBoxModel", BrowserPick.boxModelParams(backend)); }
                catch (IOException | RuntimeException noBox) { box = null; }
                BrowserPick picked = BrowserPick.fromResponses(described, box);
                if (picked == null) listener.picked(null, "这个元素读不出信息（可能被页面移除或不可见）");
                else listener.picked(picked, null);
            } catch (IOException | RuntimeException failed) {
                String detail = failed.getMessage() == null || failed.getMessage().trim().isEmpty() ? failed.toString() : failed.getMessage();
                listener.picked(null, "指选失败：" + detail);
            }
        }
    }

    private void drop(String text, boolean connected) {
        CdpClient old = client;
        client = null;
        inputTarget = ""; inputs.clear(); picks.clear();
        if (old != null) old.disconnect();
        setStall(Stall.NONE);
        report(text, connected);
    }

    /** 画面为什么收不到变了才告诉面板（同一句不反复报）。只在镜像线程上调 */
    private void setStall(Stall now) {
        if (stall == now) return;
        stall = now;
        listener.stalled(now);
    }

    private static String stallText(State state) {
        return state.minimized ? MINIMIZED_TEXT : HIDDEN_TEXT;
    }

    /**
     * 画面停了（这么久没有新帧）：先弄清楚窗口 / 页面现在是什么状态，再把原因说清楚、决定要不要抓兜底截图。只在镜像线程上调。
     * 页面看得见（或者不知道）：和以前一样每 {@link #POLL_MS} 抓一张。页面看不见：截图只等 {@link #PROBE_TIMEOUT_MS}——新版 Chrome 上它照常回来
     * （画面按截图更新），旧版 Chrome 上它一直不回来，那就报原因、隔 {@link #HIDDEN_RETRY_MS} 再试一次，不占着线程也不反复报超时。
     */
    private void idle(CdpClient link, String sessionId, String targetId, State state) {
        long now = System.currentTimeMillis();
        // 页面看得见：每张截图之前都重新问一遍状态（两条小命令）——窗口刚被挡住 / 最小化的话，这张截图不能按「看得见」去等满默认超时；
        // 已经看不见了：隔久一点再问，等用户把窗口让开
        if (state.diagnosedAt == 0 || now - state.diagnosedAt >= (state.offScreen() ? DIAGNOSE_MS : POLL_MS)) {
            diagnose(link, sessionId, targetId, state);
            if (!state.offScreen()) state.hungAt = 0;    // 页面又看得见了：之前卡住的截图可以再试
        }
        boolean off = state.offScreen();
        Stall because = off && state.hanging() ? (state.minimized ? Stall.MINIMIZED : Stall.HIDDEN) : Stall.NONE;
        setStall(because);
        if (because != Stall.NONE) {
            report(stallText(state), false);
            if (now - state.hungAt < hiddenRetryAfterMs(state)) return;   // 旧版 Chrome 上这种截图一直不回来：隔一阵再试一次（非最小化后台页按配置，默认 4 秒）
        }
        if (now - state.lastPollAt < POLL_MS) return;
        state.lastPollAt = now;
        try {
            boolean recover = off && !state.minimized && hiddenShotRecoverEnabled.getAsBoolean();
            JsonObject shot = buildIdleShotParams(state, off);
            JsonObject picture = capture(link, sessionId, shot, off, recover);
            if (picture == null) {   // 非最小化的后台页，这台 Chrome 不认快速截图参数：立刻用原来的参数补发一次
                state.shotFailStreak = 0;
                picture = capture(link, sessionId, legacyShotParams(), off, false);
            }
            deliver(link, sessionId, picture, false);
            // 不动 lastFrameAt：截图不算「画面回来了」，下一张只按 POLL_MS 的间隔来；真有推流帧到了它自己会把 lastFrameAt 推上去
            if (off) {
                state.hungAt = 0;
                setStall(Stall.NONE);
                report(state.minimized ? MINIMIZED_SHOT_TEXT : HIDDEN_SHOT_TEXT, true);
            } else {
                report("已连接", true);
            }
            state.shotFailStreak = 0;
        } catch (IOException | RuntimeException shotFailed) {
            if (off) {
                state.hungAt = now;
                state.shotFailStreak++;
                setStall(state.minimized ? Stall.MINIMIZED : Stall.HIDDEN);
                report(stallText(state), false);
            } else {
                report("截图失败：" + shotFailed.getMessage(), false);
                state.diagnosedAt = 0;   // 没回来：下一圈先重新问一遍状态（多半是窗口刚被挡住 / 最小化）
            }
        }
    }

    /**
     * 问 Chrome 两件事：这个页签所在的窗口是不是最小化的（{@code Browser.getWindowForTarget}）、页面自己觉得看不看得见
     * （{@code document.visibilityState}）。两个命令都可能不认（无头 Chrome、旧版本）或者问的时候出错（页面正在换地址、弹窗挡着）：
     * 那就按「不知道」处理，和以前一样只抓兜底截图。只在镜像线程上调。
     */
    private void diagnose(CdpClient link, String sessionId, String targetId, State state) {
        state.diagnosedAt = System.currentTimeMillis();
        boolean known = false, minimized = false, hidden = false;
        try {
            JsonObject ask = new JsonObject();
            ask.addProperty("targetId", targetId);
            JsonObject window = link.command(CdpClient.BROWSER, "Browser.getWindowForTarget", ask, PROBE_TIMEOUT_MS);
            JsonObject bounds = window.has("bounds") && window.get("bounds").isJsonObject() ? window.getAsJsonObject("bounds") : null;
            minimized = bounds != null && "minimized".equals(text(bounds, "windowState"));
            if (window.has("windowId") && window.get("windowId").isJsonPrimitive()) state.windowId = window.get("windowId").getAsLong();
            known = true;
        } catch (IOException | RuntimeException noWindowAnswer) { /* 不认这个命令：下面只看页面自己怎么说 */ }
        if (!minimized) {
            try {
                JsonObject ask = new JsonObject();
                ask.addProperty("expression", "document.visibilityState");
                JsonObject reply = link.command(sessionId, "Runtime.evaluate", ask, PROBE_TIMEOUT_MS);
                JsonObject result = reply.has("result") && reply.get("result").isJsonObject() ? reply.getAsJsonObject("result") : null;
                hidden = result != null && "hidden".equals(text(result, "value"));
                known = true;
            } catch (IOException | RuntimeException noPageAnswer) { /* 这一轮不知道 */ }
        }
        state.known = known;
        state.minimized = minimized;
        state.hidden = minimized || hidden;
    }

    /**
     * 用户点了「显示窗口」：窗口最小化了就还原它（{@code Browser.setWindowBounds}），否则把这个页签提到最前面（{@code Page.bringToFront}）。
     * 两者都会激活浏览器窗口——所以只由 {@link #showWindow()} 触发。只在镜像线程上调。
     */
    private void showWindow(CdpClient link, String sessionId, String targetId, State state) {
        try {
            if (state.diagnosedAt == 0) diagnose(link, sessionId, targetId, state);
            if (state.minimized && state.windowId >= 0) {
                JsonObject set = new JsonObject();
                set.addProperty("windowId", state.windowId);
                JsonObject bounds = new JsonObject();
                bounds.addProperty("windowState", "normal");
                set.add("bounds", bounds);
                link.command(CdpClient.BROWSER, "Browser.setWindowBounds", set, PROBE_TIMEOUT_MS);
            } else {
                link.command(sessionId, "Page.bringToFront", new JsonObject(), PROBE_TIMEOUT_MS);
            }
            report(SHOWN_TEXT, true);
        } catch (IOException | RuntimeException problem) {
            report("显示窗口没有做成：" + problem.getMessage(), false);
        }
        // 窗口刚被动过：下一圈重新问，别拿旧结论（「最小化」）接着报
        state.diagnosedAt = 0;
        state.hungAt = 0;
    }

    /** 上一次报出去的状态（只在镜像线程上碰） */
    private String lastStatusKey = "";
    void applyAdaptiveTick(long nowMs) {
        boolean enabled = adaptiveEnabled.getAsBoolean();
        int nth = enabled ? desiredEveryNth(nowMs) : EVERY_NTH;
        int fps = enabled ? desiredMaxFps(nowMs) : maxFps;
        if (nth == appliedEveryNth && fps == appliedMaxFps) return;

        CdpClient link = client;
        String sid = activeSessionId;
        if (link == null || sid == null || !screencast || !link.isConnected()) {
            appliedEveryNth = nth;
            appliedMaxFps = fps;
            return;
        }
        try {
            link.command(sid, "Page.stopScreencast", new JsonObject());
            appliedEveryNth = nth;
            appliedMaxFps = fps;
            link.command(sid, "Page.startScreencast", castParameters(nth));
            liveCastEveryNth = nth;
            liveCastMaxFps = fps;
        } catch (IOException | RuntimeException problem) {
            DiagnosticLog.warn("browser", "自适应推流重配失败，回退旧参数并重连: " + problem.getMessage());
            appliedEveryNth = liveCastEveryNth;
            appliedMaxFps = liveCastMaxFps;
            try { link.disconnect(); } catch (RuntimeException ignored) { }
            poked = true;
        }
    }

    private JsonObject castParameters(int nth) {
        JsonObject cast = new JsonObject();
        cast.addProperty("format", "jpeg");
        cast.addProperty("quality", FRAME_QUALITY);
        cast.addProperty("maxWidth", MAX_WIDTH);
        cast.addProperty("maxHeight", MAX_HEIGHT);
        cast.addProperty("everyNthFrame", nth);
        return cast;
    }

    private void logConnection(String endpoint, String targetId, String sid) {
        String masked = sid == null ? "" : sid.length() <= 6 ? sid : sid.substring(0, 6) + "?";
        DiagnosticLog.info("browser", "浏览器推流已连接: endpoint=" + endpoint + " targetId=" + targetId
                + " sessionId=" + masked + "，推流参数已下发");
        String version = null;
        try { version = chromeVersionSupplier.get(); } catch (RuntimeException ignored) { }
        if (version != null) {
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("(?:HeadlessChrome|Chrome)/(\\d+)").matcher(version);
            if (match.find()) {
                try {
                    if (Integer.parseInt(match.group(1)) < 109) {
                        DiagnosticLog.warn("browser", "WARN 检测到 Chrome 版本低于 109（" + version + "），screencast/Input 协议行为可能存在差异");
                    }
                } catch (NumberFormatException ignored) { }
            }
        }
    }

    /** 同一句状态不重复报：Chrome 没起来时每 1.5 秒查一次，面板不需要一直重画同一行字 */
    private void report(String text, boolean connected) {
        String key = (connected ? "+" : "-") + text;
        if (key.equals(lastStatusKey)) return;
        lastStatusKey = key;
        listener.status(text, connected);
    }

    private void beginEarlyFrameBuffer() {
        synchronized (earlyFrameLock) { earlyFrames.clear(); earlyFrameBuffering = true; }
    }

    private void clearEarlyFrameBuffer() {
        synchronized (earlyFrameLock) { earlyFrameBuffering = false; earlyFrames.clear(); }
    }

    /** 附着/开推流期间推流先于 startScreencast 响应到达：先暂存，等 inputTarget 与 listener.target 就绪后按原序补交（锁内回执通知均非阻塞） */
    private void finishEarlyFrameBufferAndFlush() {
        synchronized (earlyFrameLock) {
            if (!earlyFrameBuffering) return;
            earlyFrameBuffering = false;
            try {
                for (PendingFrame f : earlyFrames) deliver(f.from, f.sid, f.params, true);
            } finally {
                earlyFrames.clear();
            }
        }
    }

    private void onPushedFrame(CdpClient from, String sid, JsonObject params) {
        synchronized (earlyFrameLock) {
            if (earlyFrameBuffering) { earlyFrames.add(new PendingFrame(from, sid, params)); return; }
        }
        deliver(from, sid, params, true);
    }

    /** 一帧（startScreencast 推来的，带 metadata）或一张兜底截图（没有位置信息）；先回执再交出去 */
    private void deliver(CdpClient from, String sid, JsonObject params, boolean pushed) {
        if (pushed) {
            // 同一条连接上换了附着的页签之后，旧页签迟到的帧：不回执、不交出去（它那个会话马上就没了）
            String live = activeSessionId;
            if (live != null && sid != null && !sid.equals(live)) return;
            lastFrameAt = System.currentTimeMillis();
            diagnostics.recordFrameReceived(lastFrameAt);
            if (params.has("sessionId") && !params.get("sessionId").isJsonNull()) {
                JsonObject ack = new JsonObject();
                ack.add("sessionId", params.get("sessionId"));
                from.notify(sid, "Page.screencastFrameAck", ack);
                diagnostics.recordAck();
            }
            // 2.4.46 主窗口最小化时挂起观看：回执照发、lastFrameAt 照常更新（连接不断），画面不交给面板
            if (viewerSuspended.getAsBoolean()) return;
            // 到得太密：回执照发（不让 Chrome 停下来），这一帧不交给面板
            int lim = appliedMaxFps;
            if (lim > 0 && lastFrameAt - lastDeliveredAt < 1000L / lim) { diagnostics.recordDroppedByLimit(); return; }
        }
        if (!pushed && viewerSuspended.getAsBoolean()) return;   // 兜底截图：挂起期间已经抓到的那一张也不交（idle 那边不再发新的）
        String data = text(params, "data");
        if (data.isEmpty()) return;
        byte[] jpeg;
        try { jpeg = Base64.getDecoder().decode(data); }
        catch (IllegalArgumentException broken) { return; }
        JsonObject meta = params.has("metadata") && params.get("metadata").isJsonObject() ? params.getAsJsonObject("metadata") : null;
        if (!JpegInfo.aspectMatches(jpeg, number(meta, "deviceWidth"), number(meta, "deviceHeight"))) return;
        double timestamp = decimal(meta, "timestamp");
        if (pushed && timestamp > 0 && timestamp <= lastFrameTimestamp) return;
        if (timestamp > 0) lastFrameTimestamp = timestamp;
        // 单帧字节预算（开关关着时到这里只是看一眼开关，下面的路和原来一样）：保底间隔里到的超大帧只回执过、不交给面板
        if (byteBudgetEnabled.getAsBoolean() && jpeg.length > effectiveByteBudget()) {
            long now = byteBudgetClock.getAsLong();
            synchronized (byteBudgetLock) {
                if (sid != null && sid.equals(oversizedSession) && lastOversizedAt != 0 && now - lastOversizedAt < effectiveByteBudgetIntervalMs()) {
                    skippedByByteBudget.incrementAndGet();
                    return;
                }
                lastOversizedAt = now;
                oversizedSession = sid == null ? "" : sid;
            }
        }
        // 元数据（ScreencastFrameMetadata）：offsetX / offsetY 是这一帧在页面上的位置，deviceWidth / deviceHeight 是视口大小；兜底截图没有这些
        lastDeliveredAt = System.currentTimeMillis();
        diagnostics.recordDelivered(lastDeliveredAt);
        listener.frame(jpeg, number(meta, "offsetX"), number(meta, "offsetY"), number(meta, "deviceWidth"), number(meta, "deviceHeight"));
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static int number(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : 0;
    }

    private static double decimal(JsonObject o, String key) {
        try { return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsDouble() : 0; }
        catch (RuntimeException invalid) { return 0; }
    }
}
