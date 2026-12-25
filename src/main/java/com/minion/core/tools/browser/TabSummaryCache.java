package com.minion.core.tools.browser;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Chrome 页签摘要的只读快照（浏览器对标 P0-5，2026-12-25）：右侧「浏览器」面板要的「现在有哪些页签」从这里拿，读的人永远不等。
 *
 * <p>以前面板每 1.5 秒在镜像线程上调一次 {@link BrowserSession#tabSummaries()}：它是 {@code synchronized} 的，还会同步去请求调试端点的
 * {@code /json}——模型跑长动作的那几十秒里，镜像线程一直卡在会话的锁外面，连「画面看的是不是模型那一页」都判断不了。现在清单只在
 * 这一个类的守护线程上加载，加载完换掉一份 {@code volatile} 的不可变快照；镜像线程、界面线程只读快照，不持锁、不等 I/O。</p>
 *
 * <p>刷新靠催：面板看得见时镜像每次回头查目标（至多 1.5 秒一次）、面板重读页签清单、切会话，都来 {@link #refresh()} 一下。
 * 正在加载时来的催促合并成紧跟的一次（单次飞行，不排队）；这么久没人催线程自己退。清单和上一份不同时告诉监听者，
 * 面板据此催镜像重查目标。</p>
 *
 * <p>生产用的加载器 {@link #panelLoader} 优先不拿会话锁、直接问调试端点的 HTTP 接口；配置里还没有 Chrome 路径（也没开附着）时退回
 * 会话自己的页签清单——那可能要等会话的锁，等的是这个线程，读的人照旧不等。两种都只查询，绝不启动 Chrome。</p>
 */
public final class TabSummaryCache {

    /** 清单从哪儿来；会有 I/O、可能要等会话的锁——只在这个缓存自己的线程上调 */
    @FunctionalInterface
    public interface Loader { List<String[]> load() throws IOException; }

    /** 刷新完了（缓存线程上调，实现里自己转界面线程）：changed = 清单或可用性和上一份不同；problem = 这一串失败里第一条的原因 */
    public interface Listener { void refreshed(TabSummaryCache cache, boolean changed, String problem); }

    /** 一份不可变的清单快照 */
    public static final class Snapshot {
        private final List<String[]> rows;
        /** 最近一次加载成功的时间（毫秒）；0 = 从没成功过 */
        private final long loadedAtMs;
        /** 这一份 rows 那次 loader.load() 开始时的原子加载序号（不受墙钟粒度影响，严格单调递增） */
        private final long loadSeq;
        /** 清单现在算不算拿得到：连续失败几次之后是 false（面板显示空清单，不留旧的） */
        private final boolean available;

        private Snapshot(List<String[]> rows, long loadedAtMs, boolean available, long loadSeq) {
            this.rows = rows;
            this.loadedAtMs = loadedAtMs;
            this.available = available;
            this.loadSeq = loadSeq;
        }

        /** 每项 {targetId, title, url}，顺序同 /json；不可变 */
        public List<String[]> rows() { return rows; }
        public long loadedAtMs() { return loadedAtMs; }
        public long loadSeq() { return loadSeq; }
        public boolean available() { return available; }

        /** 这份清单现在还能不能当依据判断「某个页签还在不在」 */
        public boolean known(long nowMs, long freshMs) {
            return available && loadedAtMs > 0 && nowMs - loadedAtMs <= freshMs;
        }
    }

    /** 没人催这么久，线程自己退 */
    static final long IDLE_EXIT_MS = 30000L;
    /** 等催促时多久看一眼 */
    static final long WAIT_SLICE_MS = 50L;
    /** 连续失败这么多次就算清单拿不到了 */
    static final int UNAVAILABLE_AFTER = 3;

    private final Loader loader;
    private volatile Listener listener;
    private final Object life = new Object();
    private volatile Thread worker;
    /** 面板看得见（start 过、没 stop） */
    private volatile boolean active;
    /** 正在加载的是哪个线程（null = 没有在加载） */
    private volatile Thread loading;
    private volatile boolean wake;
    /** 每起一个新线程加一：停过再起之后，旧线程手里那一份迟到的结果不要 */
    private long generation;
    private volatile Snapshot snapshot = new Snapshot(Collections.<String[]>emptyList(), 0L, false, 0L);
    private volatile int failures;
    private volatile boolean problemReported;
    /** 一共加载过几次（测试 / 诊断） */
    private final java.util.concurrent.atomic.AtomicInteger loads = new java.util.concurrent.atomic.AtomicInteger();
    /** 每次 loader.load() 开始前的原子序号（从 1 递增；目标切换时记 currentLoadEpoch()，只有序号更大的快照才算切换后开始读的） */
    private final java.util.concurrent.atomic.AtomicLong loadEpoch = new java.util.concurrent.atomic.AtomicLong();

    public TabSummaryCache(Loader loader) {
        if (loader == null) throw new IllegalArgumentException("TabSummaryCache 需要 Loader");
        this.loader = loader;
    }

    /**
     * 面板用的加载器：配置里有 Chrome 路径（或者开着附着）就另起一个只查询的启动器直接请求 {@code /json}——不拿会话的锁，
     * 模型正跑着长动作也照常拿到最新清单；端口上没有 Chrome 在监听就是空清单（面板的状态行另有「未启动」）。拿不到启动器参数、
     * 或者根本没配置路径时，退回会话自己的页签清单（测试里的固定注入会话走的就是这一条）。都只查询，不启动 Chrome。
     */
    public static Loader panelLoader(final Supplier<BrowserManager> managers) {
        return () -> {
            BrowserManager manager = managers == null ? null : managers.get();
            if (manager == null) return Collections.<String[]>emptyList();
            BrowserConfig config = configOf(manager);
            String path = config.path == null ? "" : config.path.trim();
            if (!path.isEmpty() || config.attach) {
                try {
                    // pagesJson() 的 IOException 直接向上抛给缓存计失败：偶发一次抖动保留上一份好清单，连续失败达到宽限才判不可用；
                    // 不吞成「成功的空清单」误判页签已关（RuntimeException 是启动器参数本身拼不出，才回退会话清单）
                    return parsePages(new ChromeLauncher(path, config.port, Paths.get(config.userDataDir), config.headless, config.timeoutMs, config.attach).pagesJson());
                } catch (RuntimeException launcherNotUsable) { /* 配置拼不出启动器：走会话的清单 */ }
            }
            BrowserSession session = manager.existingSession();   // 纯内存
            return session == null ? Collections.<String[]>emptyList() : session.tabSummaries();
        };
    }

    private static BrowserConfig configOf(BrowserManager manager) {
        try {
            BrowserConfig config = manager.config();
            return config == null ? new BrowserConfig() : config;
        } catch (RuntimeException unreadable) { return new BrowserConfig(); }
    }

    /** 调试端点 {@code /json} 的内容 → 页签摘要（只留 page 类型的；同 {@link BrowserSession#tabSummaries()} 的口径） */
    public static List<String[]> parsePages(String json) {
        List<String[]> out = new ArrayList<String[]>();
        for (JsonElement element : JsonParser.parseString(json).getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            com.google.gson.JsonObject page = element.getAsJsonObject();
            if (!"page".equals(value(page, "type"))) continue;
            out.add(new String[]{value(page, "id"), value(page, "title"), value(page, "url")});
        }
        return out;
    }

    private static String value(com.google.gson.JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
    }

    public void setListener(Listener listener) { this.listener = listener; }

    /** 现在的快照：不等任何东西；从没加载过是空清单 */
    public List<String[]> rows() { return snapshot.rows(); }

    public Snapshot snapshot() { return snapshot; }

    public int loads() { return loads.get(); }

    /** 当前已经发出过的加载序号（下一次新加载的序号严格大于它）：给面板判断快照是否晚于某次目标切换开始加载用 */
    public long currentLoadEpoch() { return loadEpoch.get(); }

    /** 面板看得见了：开始刷新（已经在跑就只当催一下）。重复调是幂等的 */
    public void start() {
        synchronized (life) {
            boolean wasActive = active;
            active = true;
            wake = true;
            Thread current = worker;
            // 正在加载的旧线程是停过之前留下的（可能卡在会话的锁上）：不等它，另起一个；否则只催它
            if (current != null && current.isAlive() && !(loading == current && !wasActive)) {
                LockSupport.unpark(current);
                return;
            }
            final long mine = ++generation;
            Thread fresh = new Thread(() -> loop(mine), "minion-browser-tabs");
            fresh.setDaemon(true);
            worker = fresh;
            fresh.start();
        }
    }

    /** 面板看不见了：不再刷新。线程要是正卡在加载里，等它回来自己退 */
    public void stop() {
        Thread current;
        synchronized (life) {
            active = false;
            wake = true;
            generation++;
            current = worker;
        }
        if (current != null) LockSupport.unpark(current);
    }

    /** 催一下：马上（或等手上这次加载完）再刷新一次。正在加载时来的催促合并成一次，不排队。面板没显示时什么都不做 */
    public void refresh() {
        if (!active) return;
        wake = true;
        Thread current = worker;
        if (current != null && current.isAlive()) {
            LockSupport.unpark(current);
            return;
        }
        start();
    }

    /** 换了会话：递增代次（在飞的旧会话加载回来后会被丢弃）、清单从没加载过的状态重新来，并另起新代次线程 */
    public void reset() {
        synchronized (life) {
            generation++;
            failures = 0;
            problemReported = false;
            snapshot = new Snapshot(Collections.<String[]>emptyList(), 0L, false, 0L);
            worker = null;   // 旧 worker 看到 generation 变了会自己退；refresh 按新代次另起线程
        }
        refresh();
    }

    private void loop(final long mine) {
        while (true) {
            wake = false;
            loadOnce(mine);
            long waited = 0L;
            while (waited < IDLE_EXIT_MS) {
                if (!active || generation != mine) return;
                if (wake) break;
                LockSupport.parkNanos(WAIT_SLICE_MS * 1_000_000L);
                waited += WAIT_SLICE_MS;
            }
            if (waited >= IDLE_EXIT_MS) {
                // 这么久没人催：线程自己退。退出前再核对一次有没有人正好在催（他看到本线程还活着就没有另起）
                boolean again;
                synchronized (life) {
                    again = wake && active && generation == mine;
                    if (!again && worker == Thread.currentThread()) worker = null;
                }
                if (!again) return;
            }
        }
    }

    private void loadOnce(long mine) {
        loading = Thread.currentThread();
        loads.incrementAndGet();
        long loadSeq = loadEpoch.incrementAndGet();
        try {
            try {
                List<String[]> rows = copy(loader.load());
                if (!active || generation != mine) return;   // 停过 / 另起了新线程：这一份不要
                failures = 0;
                problemReported = false;
                publish(rows, System.currentTimeMillis(), true, null, loadSeq);
            } catch (IOException | RuntimeException problem) {
                if (!active || generation != mine) return;
                String why = problem.getMessage() == null || problem.getMessage().trim().isEmpty() ? problem.getClass().getSimpleName() : problem.getMessage().trim();
                int failed = failures + 1;
                failures = failed;
                Snapshot previous = snapshot;
                String first = problemReported ? null : why;
                problemReported = true;
                // 失败保留的是旧 rows，序号也沿用旧 rows 的序号：不能因为这次尝试失败就把旧清单伪装成「刚加载的新清单」
                publish(previous.rows(), previous.loadedAtMs(), failed < UNAVAILABLE_AFTER, first, previous.loadSeq());
            }
        } finally {
            if (loading == Thread.currentThread()) loading = null;   // 旧一代的线程迟到退出时不碰新线程的状态
        }
    }

    private void publish(List<String[]> rows, long loadedAtMs, boolean available, String problem, long loadSeq) {
        Snapshot previous = snapshot;
        Snapshot next = new Snapshot(rows, loadedAtMs, available, loadSeq);
        snapshot = next;
        boolean changed = previous.available() != available || !sameRows(previous.rows(), rows);
        Listener who = listener;
        if (who != null && (changed || problem != null)) {
            try { who.refreshed(this, changed, problem); }
            catch (RuntimeException listenerBug) { /* 监听者出错不能连累刷新 */ }
        }
    }

    /** 每一行都拷成刚好三项的数组，外面改不到缓存里的清单 */
    private static List<String[]> copy(List<String[]> rows) {
        List<String[]> out = new ArrayList<String[]>();
        if (rows != null) for (String[] row : rows) {
            if (row == null || row.length == 0 || row[0] == null) continue;
            out.add(new String[]{row[0], row.length > 1 && row[1] != null ? row[1] : "", row.length > 2 && row[2] != null ? row[2] : ""});
        }
        return Collections.unmodifiableList(out);
    }

    static boolean sameRows(List<String[]> a, List<String[]> b) {
        if (a == b) return true;
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            String[] x = a.get(i), y = b.get(i);
            if (!x[0].equals(y[0]) || !x[1].equals(y[1]) || !x[2].equals(y[2])) return false;
        }
        return true;
    }

    /** 测试 / 诊断：缓存线程还活着没有 */
    public boolean workerAlive() {
        Thread current = worker;
        return current != null && current.isAlive();
    }
}
