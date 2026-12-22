package com.minion.core.tools.browser;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 站点并发锁（内网浏览器方案 BR10，2026-12-15）：同一个站点（源 scheme://host[:port]）上同一时刻只让一段操作做「写动作」
 * （{@link #isWrite}：点击 / 输入 / 选择 / 上传 / 翻页 / 富表单动作），读动作（ax_snapshot / status / 截图 / 取表格 / 取链接）不受影响。
 * 拿着这个站点的锁的那一段没做完之前，别的写动作排队等；等到上限还没轮到就明确报错，不会偷偷并着做。
 *
 * <p><b>它现在管什么</b>：同一个 minion 进程里所有会话的浏览器工具共用一个 {@link BrowserSession}，每次工具调用本来就在它上面排成一队
 * （{@code BrowserActionTool} 整个调用在 {@code synchronized(session)} 里），所以经由工具动作时这把锁不会真的产生等待——前一个写动作做完、
 * 放开会话锁之后，后一个才走得到这里，一拿就拿到。它是按方案把「按站点排队」这一层单独做出来：给整段作业拿着站点的锁（BR17 批量作业，
 * 子 Agent 的写动作排队）和把会话锁收窄之后的多站点并行（P4-3）用。</p>
 *
 * <p>整个 JVM 共用一份（{@link #shared()}）。开不开、等多久由调用方给（tools.json 的 {@code browser.siteLockTimeoutMs}，0 = 不加锁）；
 * 传 0 或者取不出站点（空白页、file:、chrome://）就直接跑。公平锁（先来先得，不会一直排不上）；同一个线程可以重复拿同一个站点的锁
 * （翻页里面还要点击）。锁按站点记、用完留着（一个进程里用到的站点个数有限）。纯逻辑，不碰浏览器。</p>
 */
public final class SiteLockManager {
    /** 在锁里跑的一段；抛 IOException 就原样往外带 */
    public interface Locked<T> { T run() throws IOException; }

    private static final SiteLockManager SHARED = new SiteLockManager();

    private static final Set<String> WRITES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("click", "type", "select", "upload", "paginate", "select_option", "check", "uncheck", "clear", "press_key",
                    "xy_click", "xy_doubleclick", "xy_rightclick", "xy_drag", "xy_scroll")));

    private final Map<String, ReentrantLock> locks = new HashMap<String, ReentrantLock>();

    private SiteLockManager() { }

    /** 整个 JVM 共用的那一份 */
    public static SiteLockManager shared() { return SHARED; }

    /** 测试 / 别的用法自己建一份，和共用的那份互不相干 */
    public static SiteLockManager create() { return new SiteLockManager(); }

    /** 这个动作要不要拿站点锁：会改页面的才要 */
    public static boolean isWrite(String action) {
        return action != null && WRITES.contains(action.toLowerCase(Locale.ROOT));
    }

    /**
     * 在 {@code site} 的锁里跑一段。{@code timeoutMs} <= 0、或者 {@code site} 为空（不知道在哪个站点上）：直接跑，不排队。
     * 等到上限还没拿到锁抛 IOException（说清哪个站点、等了多久、没有执行）；排队时被中断也抛 IOException，中断标记留着。
     */
    public <T> T run(String site, long timeoutMs, Locked<T> locked) throws IOException {
        if (site == null || site.isEmpty() || timeoutMs <= 0) return locked.run();
        ReentrantLock lock = lockFor(site);
        boolean held;
        try {
            held = lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new BrowserSession.NotDispatched("站点 " + site + " 上另一个会话正在操作，等它的时候被中断；未执行");
        }
        // 没拿到锁 = 动作根本没开始做：带 NotDispatched，工具层据此回 noSideEffect（不看报错文字）
        if (!held) throw new BrowserSession.NotDispatched(busyMessage(site, timeoutMs));
        try {
            return locked.run();
        } finally {
            lock.unlock();
        }
    }

    /** 等不到锁的那句话：给模型看的，说清是哪个站点、等了多久、没有执行、接下来怎么办 */
    public static String busyMessage(String site, long timeoutMs) {
        return "站点 " + site + " 上另一个会话正在操作（同一个站点的写动作要排队），等了 " + timeoutMs + " ms 没等到；未执行。"
                + "稍后重试，或者先用 BrowserAction status 看这个页面的情况；不要换别的办法绕过去";
    }

    /** 现在有没有会话正拿着这个站点的锁（诊断 / status 用） */
    public synchronized boolean held(String site) {
        ReentrantLock lock = locks.get(site);
        return lock != null && lock.isLocked();
    }

    /** 有几个在排队等这个站点的锁（诊断 / status 用） */
    public synchronized int queued(String site) {
        ReentrantLock lock = locks.get(site);
        return lock == null ? 0 : lock.getQueueLength();
    }

    private synchronized ReentrantLock lockFor(String site) {
        ReentrantLock lock = locks.get(site);
        if (lock == null) {
            lock = new ReentrantLock(true);
            locks.put(site, lock);
        }
        return lock;
    }

    /** 地址里的 scheme://authority（不严格解析：地址里带空格、中文也能认出主机） */
    private static final Pattern ADDRESS = Pattern.compile("^(?i)\\s*(https?)://([^/?#]*)");

    /**
     * 地址的站点（scheme://host[:port]：主机小写，默认端口 80 / 443 不写，用户名密码不算）。不是 http / https、取不出主机名 = 空串。
     * 和站点策略（{@link BrowserPolicy#origin}，严格解析）是两套：这里故意宽松——内网页面的地址常带没转义的中文，严格解析会认不出主机，
     * 那样写动作就成了「不知道在哪个站点上」而不排队。
     */
    public static String site(String url) {
        if (url == null) return "";
        Matcher address = ADDRESS.matcher(url);
        if (!address.find()) return "";
        String scheme = address.group(1).toLowerCase(Locale.ROOT);
        String authority = address.group(2);
        String host = authority.substring(authority.lastIndexOf('@') + 1);   // 去掉 userinfo
        String portText = "";
        if (host.startsWith("[")) {                                             // IPv6：[::1] 或 [::1]:8080
            int end = host.indexOf(']');
            if (end < 0) return "";
            if (host.length() > end + 1 && host.charAt(end + 1) == ':') portText = host.substring(end + 2);
            host = host.substring(0, end + 1).toLowerCase(Locale.ROOT);
        } else {
            int colon = host.lastIndexOf(':');
            if (colon >= 0) {
                portText = host.substring(colon + 1);
                host = host.substring(0, colon);
            }
            host = host.toLowerCase(Locale.ROOT);
        }
        if (host.isEmpty()) return "";
        int port = -1;
        if (!portText.isEmpty()) {
            try { port = Integer.parseInt(portText); } catch (NumberFormatException notAPort) { port = -1; }   // 端口写错按没写
        }
        if (port < 0 || port > 65535 || "http".equals(scheme) && port == 80 || "https".equals(scheme) && port == 443) return scheme + "://" + host;
        return scheme + "://" + host + ":" + port;
    }
}
