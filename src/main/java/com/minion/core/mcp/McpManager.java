package com.minion.core.mcp;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.diagnostics.DiagnosticLog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** MCP 管理器：状态机 + 惰性连接（首次 ensureConnectedAsync 才建连接）+ 全局工具表 + 路由（基于 aj-mcp-client 标准实现）
 *  2026-12-07 W6：另有一类<b>托管</b>服务器（插件声明的 mcpServers，名字形如 plugin:&lt;插件&gt;:&lt;服务&gt;），
 *  只登记在内存里、不进 mcp.json；连接 / 调用 / 心跳 / 清单与用户配置的服务器一视同仁，由装配方在插件停用或卸载时注销。
 *  2026-12-07 W10：自有的三种传输（子进程进 Windows Job、SSE 自定义请求头、企业根证书）、断连即时回调、
 *  短超时的并行心跳、指数退避重连与熔断、Roots / tools/list_changed / elicitation 接线。 */
public class McpManager {

    /** 重连（同步等待）上限：设置页「重连」与 call 路由的等待时间 */
    private static final long RECONNECT_TIMEOUT_MS = 10_000;
    /** 托管服务器名字前缀（插件声明） */
    public static final String MANAGED_PREFIX = "plugin:";
    /** 心跳探测的超时：挂死的服务器只拖这一次探测（以前用 120s 的调用超时，一个挂死的服务器就把整个心跳线程占住） */
    static final long HEARTBEAT_TIMEOUT_MS = 5_000;
    /** 心跳与重连的线程池：1 个线程跑定时的心跳协调（等结果），其余的并行探测，多个服务器互不队头阻塞 */
    static final int HEARTBEAT_THREADS = 5;
    /** 自动重连的退避：5s → 15s → 45s（之后一直是 45s）；测试把它改短 */
    static final long[] BACKOFF_MS = {5_000, 15_000, 45_000};
    private volatile long[] backoff = BACKOFF_MS;
    /** 连续失败这么多次就熔断：不再自动重连，等手动重连（设置页按钮 / 开关 / 改配置） */
    static final int BREAKER_AFTER = 5;
    /** 连接活了这么久才算稳：它再断的时候失败计数清零，重新给满重试次数 */
    static final long STABLE_MS = 60_000;

    /**
     * 托管服务器连接时要叠到启动配置上的运行时值（能力补齐 WP16：插件的 userConfig）——stdio 的环境变量、
     * 远程传输的请求头。声明里写的是 {@code ${userConfig.键}}，留在 {@link McpServer#env} / {@link McpServer#headers} 里进信任指纹；
     * 真正的值只在这个对象里、只在内存里，信任复核过了才叠到这一次连接的启动配置上。
     * 叠层按值比较：密钥轮换过再登记就算配置变了，断开旧的重新连接
     */
    public static final class LaunchOverlay {
        public final Map<String, String> env;
        public final Map<String, String> headers;

        public LaunchOverlay(Map<String, String> env, Map<String, String> headers) {
            this.env = java.util.Collections.unmodifiableMap(new java.util.TreeMap<String, String>(env));
            this.headers = java.util.Collections.unmodifiableMap(new java.util.TreeMap<String, String>(headers));
        }

        void applyTo(McpServer launch) {
            launch.env.putAll(env);
            launch.headers.putAll(headers);
        }

        boolean sameAs(LaunchOverlay other) {
            return other != null && env.equals(other.env) && headers.equals(other.headers);
        }
    }

    /** 托管服务器登记项：配置 + 登记时的信任规格（stdio 才有本地子进程）与它所在的信任库 */
    public static final class Managed {
        final McpServer server;
        /** stdio 且开着信任复核时的规格；远程传输或复核关闭 = null（连接前不复核） */
        final com.minion.core.security.TrustedExecutable spec;
        final com.minion.core.security.ProjectTrustStore trustStore;
        /** 所属插件的权限声明记录（2026-12-07 W8）：连接前一并复核；没有 = null */
        final com.minion.core.security.TrustedExecutable permissionSpec;
        /** WP16：连接时叠上去的用户配置的值；这个服务器不读用户配置 = null */
        final LaunchOverlay overlay;

        Managed(McpServer server, com.minion.core.security.TrustedExecutable spec,
                com.minion.core.security.ProjectTrustStore trustStore) {
            this(server, spec, trustStore, null, null);
        }

        Managed(McpServer server, com.minion.core.security.TrustedExecutable spec,
                com.minion.core.security.ProjectTrustStore trustStore,
                com.minion.core.security.TrustedExecutable permissionSpec) {
            this(server, spec, trustStore, permissionSpec, null);
        }

        Managed(McpServer server, com.minion.core.security.TrustedExecutable spec,
                com.minion.core.security.ProjectTrustStore trustStore,
                com.minion.core.security.TrustedExecutable permissionSpec, LaunchOverlay overlay) {
            this.server = server;
            this.spec = spec;
            this.trustStore = trustStore;
            this.permissionSpec = permissionSpec;
            this.overlay = overlay;
        }
    }

    public interface Listener {
        /** 状态或工具表变化（连接成功/失败/断开/工具更新） */
        void onStateChanged(McpServer server);
    }

    private final McpStore store;
    /** §10.9 持续信任闸门（可空=不复核：单测/旧装配；stdio 启动子进程前必须通过） */
    private volatile com.minion.core.security.TrustGate trustGate;
    /** 连接线程、心跳线程、传输读线程触发通知，FX 线程增删；COW 迭代器天然支持回调中 removeListener 自注销 */
    private final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<Listener>();
    /** name → 已建立的客户端（连接成功后放入，disconnect/shutdown 移除） */
    private final Map<String, McpHandle> clients = new ConcurrentHashMap<String, McpHandle>();
    /** 托管服务器（插件声明）：name → 登记项。登记 / 注销走 synchronized 方法，读走并发表 */
    private final Map<String, Managed> managed = new ConcurrentHashMap<String, Managed>();
    private final Map<String, Integer> heartbeatFailures = new ConcurrentHashMap<String, Integer>();
    /** 连续失败次数（连接失败、或没活满一分钟的连接断掉）：决定退避与熔断 */
    private final Map<String, Integer> failures = new ConcurrentHashMap<String, Integer>();
    /** 连上的时刻：断的时候看它活了多久 */
    private final Map<String, Long> connectedAt = new ConcurrentHashMap<String, Long>();
    /** 熔断中的服务器：不再自动重连 */
    private final Set<String> paused = ConcurrentHashMap.newKeySet();
    /** 用户手动断开的：不自动重连（开关 / 重连 / 惰性连接会解除） */
    private final Set<String> held = ConcurrentHashMap.newKeySet();
    private final java.util.List<String> roots = new java.util.concurrent.CopyOnWriteArrayList<String>();
    private final ScheduledExecutorService heartbeat = Executors.newScheduledThreadPool(HEARTBEAT_THREADS, r -> {
        Thread t = new Thread(r, "minion-mcp-heartbeat");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;
    /** 企业根证书（mcp.ssl.trustStore）：null = 只有 JVM 默认信任 */
    private volatile javax.net.ssl.X509TrustManager trustManager;
    private volatile String sslWarning;
    private volatile okhttp3.OkHttpClient httpClient;
    /** elicitation 的界面入口（W10）：没接 = 服务器来问就回绝，不阻塞 */
    private volatile Function<McpElicitation.Request, McpElicitation.Response> elicitationUi;

    public McpManager(McpStore store) {
        this.store = store;
        heartbeat.scheduleWithFixedDelay(this::heartbeatTick, 30, 30, TimeUnit.SECONDS);
    }

    /** §10.9 装配信任闸门（Main/SessionManager；stdio 服务器启动命令/参数/env 指纹持久信任） */
    public void setTrustGate(com.minion.core.security.TrustGate gate) { this.trustGate = gate; }

    /**
     * 装配来自配置的东西（W10）：企业根证书。不调 = 只有 JVM 默认信任。
     * 信任库读不了不抛：记下原因（{@link #sslWarning}），连接失败的原因里带着它。
     */
    public synchronized McpManager configure(Config config) {
        if (config == null) return this;
        httpClient = null;
        try {
            trustManager = McpSsl.trustManager(config.mcpSslTrustStore(), config.mcpSslTrustStorePassword());
            sslWarning = null;
        } catch (Exception unreadable) {
            trustManager = null;
            sslWarning = "mcp.ssl.trustStore 读不了，企业根证书没有生效: " + unreadable.getMessage();
            DiagnosticLog.error("mcp", sslWarning);
        }
        return this;
    }

    /** 企业根证书那一项的警告（/doctor 与设置页用）；没有 = null */
    public String sslWarning() { return sslWarning; }

    /** 接上 elicitation 的界面（W10）：服务器向用户要输入时调它，在传输的读线程上，返回 null = 回绝。没接就回绝 */
    public void setElicitationUi(Function<McpElicitation.Request, McpElicitation.Response> ui) {
        this.elicitationUi = ui;
    }

    /** mcp.json 里的服务器（可改：设置页增删、SDK 覆盖都直接动这个表）；不含插件声明的托管服务器 */
    public List<McpServer> servers() { return store.list(); }

    /** 用户配置的 + 托管的（插件声明），按名字排序的只读快照。要改 mcp.json 里的服务器仍用 {@link #servers()} */
    public List<McpServer> allServers() {
        List<McpServer> out = new ArrayList<McpServer>(servers());
        if (!managed.isEmpty()) {
            List<String> names = new ArrayList<String>(managed.keySet());
            java.util.Collections.sort(names);
            for (String name : names) out.add(managed.get(name).server);
        }
        return out;
    }

    /**
     * 登记一个托管服务器（插件声明）。名字须以 {@link #MANAGED_PREFIX} 开头、且不与现有服务器重名；
     * 同一份声明重复登记是空操作，声明变了（插件升级）先断开旧的再换新的。返回 null = 成功，否则是原因。
     * 登记不等于连接：连接仍然惰性，由 {@link #ensureConnectedAsync} 触发。
     */
    public synchronized String registerManaged(McpServer server,
            com.minion.core.security.TrustedExecutable spec,
            com.minion.core.security.ProjectTrustStore trustStore) {
        return registerManaged(server, spec, trustStore, null);
    }

    /** 同上，并带上所属插件的权限声明记录（W8）：连接前与 spec 一起复核 */
    public synchronized String registerManaged(McpServer server,
            com.minion.core.security.TrustedExecutable spec,
            com.minion.core.security.ProjectTrustStore trustStore,
            com.minion.core.security.TrustedExecutable permissionSpec) {
        return registerManaged(server, spec, trustStore, permissionSpec, null);
    }

    /** 同上，并带上连接时要叠上去的用户配置的值（WP16，{@link LaunchOverlay}）：叠层变了（密钥轮换过）也按配置变了处理 */
    public synchronized String registerManaged(McpServer server,
            com.minion.core.security.TrustedExecutable spec,
            com.minion.core.security.ProjectTrustStore trustStore,
            com.minion.core.security.TrustedExecutable permissionSpec, LaunchOverlay overlay) {
        if (server == null || server.name == null || server.name.trim().isEmpty()) return "托管服务器缺少名字";
        if (!server.name.startsWith(MANAGED_PREFIX))
            return "托管服务器名必须以 " + MANAGED_PREFIX + " 开头: " + server.name;
        Managed old = managed.get(server.name);
        boolean sameOverlay = old == null || (old.overlay == null ? overlay == null : old.overlay.sameAs(overlay));
        if (old != null && sameConfig(old.server, server) && sameSpec(old.permissionSpec, permissionSpec) && sameOverlay)
            return null;
        if (old != null) drop(old.server);
        managed.remove(server.name);
        if (find(server.name) != null) return "与已有 MCP 服务器重名: " + server.name;
        server.enabled = true;
        managed.put(server.name, new Managed(server, spec, trustStore, permissionSpec, overlay));
        resume(server.name);   // （重新）登记 = 配置变了：退避与熔断从头来
        return null;
    }

    /** 注销托管服务器：先从登记表摘掉，再断开连接（子进程随连接关闭回收）。返回 false = 没有这个托管服务器 */
    public synchronized boolean unregisterManaged(String name) {
        Managed m = managed.remove(name);
        if (m == null) return false;
        drop(m.server);
        return true;
    }

    public boolean isManaged(String name) { return name != null && managed.containsKey(name); }

    /** 两次声明是不是同一份配置（命令 / 参数 / 环境变量 / 地址） */
    private static boolean sameConfig(McpServer a, McpServer b) {
        return java.util.Objects.equals(a.transport, b.transport) && java.util.Objects.equals(a.command, b.command)
                && java.util.Objects.equals(a.args, b.args) && java.util.Objects.equals(a.env, b.env)
                && java.util.Objects.equals(a.url, b.url) && java.util.Objects.equals(a.headers, b.headers);
    }

    /** 两份信任规格是不是同一份（按指纹比：TrustedExecutable 没有重写 equals） */
    private static boolean sameSpec(com.minion.core.security.TrustedExecutable a,
            com.minion.core.security.TrustedExecutable b) {
        if (a == null || b == null) return a == b;
        return a.fingerprint().equals(b.fingerprint());
    }

    /** 持久化服务器配置（设置页新建/编辑/删除后调用） */
    public void save() { store.save(); }

    /** mcp.json 的凭据状态，供 /doctor 提示（有解不开的引用或密钥库退回明文时是一句警告，否则 null） */
    public String credentialWarning() { return store.credentialWarning(); }

    /** 服务器的落盘声明（凭据格是 secret: 引用，不是密钥值）：信任指纹按它算，见 {@link McpStore#declared} */
    public McpServer declared(McpServer server) { return store.declared(server); }

    public void addListener(Listener l) { if (l != null) listeners.add(l); }

    /** 注销监听（设置窗关闭时自注销，防反复开关累积面板引用） */
    public void removeListener(Listener l) { listeners.remove(l); }

    /** 惰性连接入口（幂等）：CONNECTING/CONNECTED 直接返回；否则后台线程连接。显式调用解除「手动断开」 */
    public void ensureConnectedAsync(final String name) {
        held.remove(name);
        McpServer s = find(name);
        if (s == null || !s.enabled) return;
        ensureConnectedAsyncInternal(name, s);
    }

    /** 连接流程（连接线程内执行）：信任复核（stdio）→ 建客户端 → 握手 → 工具清单 → CONNECTED；异常 → FAILED + 原因 */
    private void doConnect(McpServer s) {
        try {
            Managed owner = managed.get(s.name);
            // 整次连接按这一刻的启动配置（2026-12-14）：握手换版本重试时每建一条新传输都用它，不读服务器对象上此刻的值。
            // 以前每次重试都现读 s 上的命令 / 参数 / env，而信任复核只在最前面做一次——复核之后设置窗口改了这个服务器
            // （原地改的就是同一个对象），后面的重试就按改过的命令启动子进程，没有再复核（McpManagerLaunchSnapshotTest）
            final McpServer launch = McpServer.launchSnapshot(s);
            if (owner != null) {
                managedTrustCheck(owner);
                // WP16：信任复核过了，才把用户配置的值叠到这一次连接的启动配置上（信任记录里只有 ${userConfig.键}，没有值）
                if (owner.overlay != null) owner.overlay.applyTo(launch);
            } else trustCheck(launch);
            McpHandle client = newClient(s, launch);
            try {
                client.connect();
                List<McpToolInfo> tools = client.listTools();
                boolean dropped;
                synchronized (this) {
                    // 握手要几秒，这期间管理器可能已经关闭、服务器被停用/删除，或用户点了“断开”。以前照样放进来：
                    // 关停后多出一个没人管的子进程，用户的“断开”也被盖成“已连接”（2026-12-01 审查）
                    dropped = closed || s.state != McpServer.State.CONNECTING || !allServers().contains(s)
                            || !s.enabled;
                    if (dropped) {
                        discard(client);
                    } else {
                        clients.put(s.name, client);
                        s.tools = new ArrayList<McpToolInfo>(tools);
                        s.state = McpServer.State.CONNECTED;
                        connectedAt.put(s.name, System.currentTimeMillis());
                    }
                }
                if (dropped) {
                    abandoned(s);   // 做到一半被停用：出了锁再把 CONNECTING 放下来（其它原因被丢弃的它不动）
                    return;
                }
                heartbeatFailures.remove(s.name);
            } catch (Exception e) {
                discard(client);
                throw e;
            }
        } catch (Exception e) {
            int count = 0;
            boolean stale;
            synchronized (this) {
                // 连接的这会儿用户点了「断开」/ 关停 / 停用：保留用户看到的状态，不计失败、不重试
                stale = closed || !s.enabled || s.state != McpServer.State.CONNECTING;
                if (!stale) {
                    count = failures.merge(s.name, 1, Integer::sum);
                    // 先写原因再写状态：别的线程看到 FAILED 时原因一定已经在（两个字段分开读，中间不能让人读到空）
                    s.failReason = (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                            + sslNote(s) + retryNote(count);
                    s.state = McpServer.State.FAILED;
                }
            }
            if (stale) {
                abandoned(s);
                return;
            }
            afterFailure(s.name, count);
        }
        notifyListeners(s);   // 成功与失败都要通知（会话管理器靠它把工具补进各会话）；上面被丢弃的那条路径直接 return
    }

    /** 一次失败之后：没到熔断线就按退避安排重连，到了就停下来等手动重连 */
    private void afterFailure(String name, int count) {
        if (count >= BREAKER_AFTER) {
            trip(name);
            return;
        }
        scheduleRetry(name, backoffMs(count));
    }

    /**
     * 连接做到一半服务器被停用：状态不能留在 CONNECTING 上（2026-12-09 审计 P1 #19）——
     * 以后再启用时 ensureConnectedAsync 看到 CONNECTING 就不连了，这台服务器从此一直显示“连接中”。
     * 仍然启用、或状态已被别人改过的，不碰
     */
    private void abandoned(McpServer s) {
        boolean reset;
        synchronized (this) {
            reset = !closed && !s.enabled && s.state == McpServer.State.CONNECTING;
            if (reset) {
                s.state = McpServer.State.DISCONNECTED;
                s.failReason = null;
            }
        }
        if (reset) notifyListeners(s);
    }

    /** 企业根证书没读进来（{@link #sslWarning}）的时候，HTTPS 连接失败的原因后面补一句：多半就是它的事 */
    private String sslNote(McpServer s) {
        String warning = sslWarning;
        return warning != null && s.url != null && s.url.trim().toLowerCase(java.util.Locale.ROOT).startsWith("https:")
                ? "；" + warning : "";
    }

    /** 一个建好的连接：协商协议、报根目录、接 tools/list_changed、断连回调、elicitation。
     *  launch 是这次连接冻结下来的启动配置——每次握手各建一条新传输，都按它建；s 只用于回调（刷新工具清单、断连） */
    private McpHandle newClient(final McpServer s, final McpServer launch) throws McpException {
        AjMcpClient client = new AjMcpClient(version -> {
            try {
                return transportOf(launch);
            } catch (McpException broken) {   // 传输造不出来（缺 URL / HTTPS 初始化失败）：按握手失败报
                throw new IllegalStateException(broken.getMessage(), broken);
            }
        }).named(s.name);
        final McpHandle[] self = new McpHandle[1];
        self[0] = client;
        client.setRoots(roots());
        client.setOnToolsListChanged(() -> refreshTools(s.name));
        client.setOnDisconnect(() -> connectionLost(s, self[0]));
        Function<McpElicitation.Request, McpElicitation.Response> ui = elicitationUi;
        if (ui != null) client.setElicitationHandler(ui);
        return client;
    }

    private static void discard(McpHandle client) {
        try { client.close(); } catch (RuntimeException ignored) { }
    }

    /**
     * 托管 stdio 服务器启动前复核（W6）：登记时的规格（命令 / 参数 / env / 引用脚本内容）指纹须仍在它的信任库里。
     * 批准之后被改过、或批准被撤销 → 不启动子进程，状态 FAILED、原因可见。登记时没有规格（远程传输、或复核已关闭）则不复核。
     */
    private static void managedTrustCheck(Managed owner) throws McpException {
        if (owner.trustStore == null) return;
        // 所属插件的权限声明（W8）：声明变了 / 批准撤销了，不连接（本地与远程传输一视同仁）
        if (owner.permissionSpec != null && !owner.trustStore.isTrusted(owner.permissionSpec))
            throw new McpException("插件 MCP 服务器 " + owner.server.name
                    + " 所属插件的权限声明在批准之后发生了变化（或批准已被撤销），重新批准前不连接：/plugin approve <插件名>");
        if (owner.spec == null) return;
        if (!owner.trustStore.isTrusted(owner.spec))
            throw new McpException("插件 MCP 服务器 " + owner.server.name
                    + " 的命令或脚本在批准之后发生了变化（或批准已被撤销），重新批准前不启动子进程：/plugin approve <插件名>");
    }

    /**
     * §10.9 stdio 启动前持续信任复核：命令/参数/env（及引用脚本内容）指纹须与持久批准一致；
     * 变化或未批准 → 抛异常（连接 FAILED，原因可见），不启动子进程。sse/streamable 无本地子进程，不适用。
     *
     * <p>2026-12-13 WP3：指纹按落盘声明算（{@link McpStore#declared}）——凭据格以它的 secret: 引用入指纹，密钥值不入。
     * 所以轮换密钥不用重新批准；改命令、改别的参数、改 env 变量名才要。批准弹窗和信任记录里看到的也是引用，不是密钥
     */
    private void trustCheck(McpServer s) throws McpException {
        com.minion.core.security.TrustGate gate = trustGate;
        if (gate == null || !McpServer.STDIO.equals(McpServer.normalizedTransport(s.transport))) return;
        java.nio.file.Path confRoot = store.file() == null ? null : store.file().getParent();
        McpServer declared = store.declared(s);
        // 命令和每个参数各算一个词（2026-12-09 审计 P0-3）：以前拼成一串再按空白切，带空格的脚本路径被切碎、不进指纹
        com.minion.core.security.TrustedExecutable spec = com.minion.core.security.TrustedExecutable.of(
                com.minion.core.security.TrustedExecutable.TYPE_MCP, s.name, "user",
                s.command, declared.args, declared.env, "",
                com.minion.core.security.TrustedExecutable.referencedScripts(s.command, declared.args, confRoot));
        if (!gate.ensureTrusted(spec))
            throw new McpException("MCP 服务器 " + s.name + " 启动命令未通过持续信任复核（命令/参数/env 已变化或未批准，§10.9），已拒绝启动子进程");
    }

    /**
     * 按传输类型造一条传输（2026-12-07 W10 起都是自有的）：stdio 子进程挂进 Windows Job；
     * streamable 带请求头、开事件流；sse（旧版端点）也带请求头；HTTPS 可以带企业根证书。
     */
    private com.ajaxjs.mcp.client.transport.McpTransport transportOf(McpServer s) throws McpException {
        String t = McpServer.normalizedTransport(s.transport);
        if (McpServer.STREAMABLE.equals(t) || McpServer.SSE.equals(t)) {
            if (s.url == null || s.url.trim().isEmpty())
                throw new McpException("MCP 服务器缺少 URL 配置: " + s.name);
            okhttp3.OkHttpClient http;
            try {
                http = httpClient();
            } catch (McpException broken) {
                throw new McpException(broken.getMessage() + (sslWarning == null ? "" : "；" + sslWarning));
            }
            if (McpServer.STREAMABLE.equals(t)) return new McpStreamableHttpTransport(http, s.url.trim(), s.headers);
            return new McpLegacySseTransport(http, s.url.trim(), s.headers);
        }
        return new McpStdioTransport(McpCommands.build(s.command, s.args), s.env);
    }

    private synchronized okhttp3.OkHttpClient httpClient() throws McpException {
        if (httpClient == null)
            try {
                httpClient = McpHttpTransport.okHttpClient(trustManager);
            } catch (java.security.GeneralSecurityException e) {
                throw new McpException("MCP 的 HTTPS 初始化失败: " + e.getMessage());
            }
        return httpClient;
    }

    /** 用户断开：清状态、回收子进程，并且不再自动重连（开关 / 重连按钮 / 惰性连接会解除） */
    public void disconnect(String name) {
        McpServer s = find(name);
        if (s == null) return;
        held.add(name);
        drop(s);
    }

    /** 断开并清状态（用户配置的服务器与托管服务器共用）：移除客户端句柄 → 状态 DISCONNECTED → 关连接（回收子进程）→ 通知 */
    private void drop(McpServer s) {
        McpHandle c;
        synchronized (this) {
            c = clients.remove(s.name);
            s.state = McpServer.State.DISCONNECTED;
            s.tools = new ArrayList<McpToolInfo>();
            s.failReason = null;
            heartbeatFailures.remove(s.name);
            connectedAt.remove(s.name);
        }
        if (c != null) discard(c);
        notifyListeners(s);
    }

    /** 用户点的重连：解除「手动断开」与熔断，失败计数从头来，立刻连一次并等结果（≤10s） */
    public void reconnect(String name) {
        McpServer s = find(name);
        if (s == null) return;
        resume(name);
        ensureConnectedAsync(name);
        awaitSettled(s);
    }

    /**
     * 调用路由前的自动重连（同步等结果）。停用的、用户手动断开的、已经熔断的都不连（2026-12-09 审计 P1 #19）：
     * 以前只看「手动断开」——停用的服务器照样起连接，连接流程发现它已停用就把客户端丢掉直接返回，
     * 状态却留在 CONNECTING 上再也下不来；熔断的服务器每来一次工具调用就再连一次，熔断等于没有
     */
    private void reconnectForCall(String name) {
        McpServer s = find(name);
        if (s == null || !s.enabled || held.contains(name) || paused.contains(name)) return;
        ensureConnectedAsyncInternal(name, s);
        awaitSettled(s);
    }

    private void awaitSettled(McpServer s) {
        long deadline = System.currentTimeMillis() + RECONNECT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (s.state == McpServer.State.CONNECTED || s.state == McpServer.State.FAILED
                    || s.state == McpServer.State.DISCONNECTED) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ==================== 2026-12-07 W10：断连、退避重连与熔断 ====================

    /**
     * 连接意外断了（子进程退出、事件流断掉、心跳探测失败、调用撞上连接层错误）：当场切状态、回收连接、按退避安排重连。
     * 传输的读线程、心跳线程、调用线程都可能调它。
     *
     * @param expected 出错的那条连接；它已经不是当前连接（这期间已经重连出了新的）就什么也不做——
     *                 别把刚连上的新连接一起关掉（2026-12-01 审查）
     */
    private void connectionLost(McpServer s, McpHandle expected) {
        connectionLost(s, expected, null);
    }

    /** 同上，带上这次撞到的错误（调用超时 / 心跳探测失败）；没给就从传输那里取它报上来的原因 */
    private void connectionLost(McpServer s, McpHandle expected, String cause) {
        McpHandle client;
        long lived;
        boolean stable;
        int count;
        String why = cause;
        synchronized (this) {
            // 当前句柄在锁里取（2026-12-09 审计 P1 #19）。以前在锁外读、拿到锁里再用：读到旧连接 c1 之后、进锁之前，
            // 新连接 c2 已经换上，下面两句判断照样通过（拿 c1 比 expected、状态是 c2 的 CONNECTED），
            // 摘掉的却是 c2——刚连上的新连接成了没人管的孤儿，子进程也随之留着
            client = clients.get(s.name);
            if (closed || client == null || s.state != McpServer.State.CONNECTED) return;
            if (expected != null && client != expected) return;
            // 传输报上来的原因更具体（子进程退出码 + stderr 末尾）：有它就用它
            if (client instanceof AjMcpClient) {
                String reported = ((AjMcpClient) client).disconnectReason();
                if (reported != null && !reported.trim().isEmpty()) why = reported;
            }
            clients.remove(s.name);
            s.tools = new ArrayList<McpToolInfo>();
            Long since = connectedAt.remove(s.name);
            lived = since == null ? Long.MAX_VALUE : System.currentTimeMillis() - since;
            stable = lived >= STABLE_MS;
            if (stable) failures.remove(s.name);   // 活够久的连接断了：不算它失败，重试次数给满
            count = failures.merge(s.name, 1, Integer::sum);
            // 先写原因再写状态：别的线程看到 DISCONNECTED 时原因一定已经在
            s.failReason = "连接断开" + (why == null || why.trim().isEmpty() ? "" : "：" + clip(why, REASON_CHARS))
                    + (since == null ? "" : "（连接活了 " + lived / 1000 + " 秒）") + retryNote(count);
            s.state = McpServer.State.DISCONNECTED;
        }
        discard(client);
        notifyListeners(s);
        afterFailure(s.name, count);
    }

    /** 断连原因在状态里最多留这么多字（stderr 末尾可能很长） */
    static final int REASON_CHARS = 200;

    static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /** 失败说明后面跟的一句：多久后自动重试，或者已经熔断 */
    String retryNote(int count) {
        if (count >= BREAKER_AFTER)
            return "（连续 " + count + " 次失败，已暂停自动重连；在设置页点「重连」或开关一次即可恢复）";
        long delay = backoffMs(count);
        return "（第 " + count + " 次失败，" + (delay % 1000 == 0 ? delay / 1000 : String.format(java.util.Locale.ROOT,
                "%.1f", delay / 1000.0)) + " 秒后自动重试）";
    }

    long backoffMs(int count) {
        long[] steps = backoff;
        return steps[Math.max(0, Math.min(count, steps.length) - 1)];
    }

    /** 测试用：把退避改短（单测等不了 5s → 45s），用完 {@link #restoreBackoff} */
    void backoffForTest(long... steps) { backoff = steps; }

    void restoreBackoff() { backoff = BACKOFF_MS; }

    /** 按退避安排一次自动重连；熔断 / 用户断开 / 已关闭的不安排 */
    private void scheduleRetry(String name, long delayMs) {
        if (paused.contains(name) || held.contains(name) || closed) return;
        try {
            heartbeat.schedule(new Runnable() {
                @Override public void run() { retry(name); }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException shutdown) {
            // 关停了
        }
    }

    /** 到点的那一次自动重连：服务器还在、还启用、熔断与手动断开都没挡着、状态是失败 / 断开，才连 */
    private void retry(String name) {
        if (closed || paused.contains(name) || held.contains(name)) return;
        McpServer s = find(name);
        if (s == null || !s.enabled) return;
        if (s.state != McpServer.State.FAILED && s.state != McpServer.State.DISCONNECTED) return;
        ensureConnectedAsyncInternal(name, s);
    }

    /** ensureConnectedAsync 的主体：不动「手动断开」标记（自动重连用）。停用的服务器不连 */
    private void ensureConnectedAsyncInternal(String name, McpServer s) {
        synchronized (this) {
            if (!s.enabled || s.state == McpServer.State.CONNECTING || s.state == McpServer.State.CONNECTED) return;
            s.state = McpServer.State.CONNECTING;
            s.failReason = null;
        }
        notifyListeners(s);
        Thread t = new Thread(new Runnable() {
            @Override public void run() { doConnect(s); }
        }, "mcp-connect-" + name);
        t.setDaemon(true);
        t.start();
    }

    /** 解除熔断，失败计数从头来（手动重连、重新登记、改配置） */
    public void resume(String name) {
        paused.remove(name);
        held.remove(name);
        failures.remove(name);
    }

    /** 熔断：连续失败到了线，停掉自动重连（设置页的状态里写明；手动重连解除） */
    private void trip(String name) {
        paused.add(name);
    }

    /** 现在是不是熔断中（设置页展示；测试断言） */
    public boolean isPaused(String name) { return paused.contains(name); }

    /** 连续失败次数（设置页展示；测试断言） */
    public int failuresOf(String name) { return failures.getOrDefault(name, 0); }

    public List<McpToolInfo> toolsOf(String name) {
        synchronized(this){
            McpServer s = find(name);
            return s == null ? new ArrayList<McpToolInfo>() : new ArrayList<McpToolInfo>(s.tools);
        }
    }

    /**
     * 把工作区根目录报给 MCP 服务器（W10 真正接通）：服务端问 roots/list 时按它答；
     * 连着的服务器当场收到 notifications/roots/list_changed，没连的下次握手时带上。
     */
    public void setRoots(java.util.List<String> values) {
        List<String> kept = new ArrayList<String>();
        if (values != null) for (String value : values)
            if (value != null && !value.trim().isEmpty()) kept.add(value.trim());
        roots.clear();
        roots.addAll(kept);
        for (McpHandle client : clients.values())
            try {
                client.setRoots(kept);
            } catch (RuntimeException notSupported) { /* 不支持 roots 的服务器：忽略 */ }
    }
    public java.util.List<String> roots() { return new ArrayList<String>(roots); }

    /** 重新取工具清单（不重连）；tools/list_changed 或设置页刷新时调 */
    public void refreshTools(String name) {
        McpHandle client;
        McpServer server = find(name);
        if (server == null) return;
        synchronized (this) { client = clients.get(name); }
        if (client == null) return;
        try {
            List<McpToolInfo> tools = client.listTools();
            synchronized(this){
                if (clients.get(name) != client) return;   // 取清单的这会儿换了连接：以新连接的为准
                String before = new com.google.gson.Gson().toJson(server.tools);
                String after = new com.google.gson.Gson().toJson(tools);
                if (before.equals(after)) return;
                server.tools = new ArrayList<McpToolInfo>(tools);
            }
            notifyListeners(server);
        } catch (Exception e) {
            com.minion.core.diagnostics.DiagnosticLog.warn("mcp", "工具清单刷新失败 " + name + ": " + e.getMessage());
        }
    }

    /** Adapter entry for notifications/tools/list_changed; never reconnects the server. */
    public void onToolsListChanged(String name){ refreshTools(name); }

    /** 工具调用的结构化结果（W10）：文本 + 图片（给视觉模型）+ structuredContent。失败抛 McpException */
    public McpToolResult callToolResult(String serverName, String toolName, JsonObject args) throws Exception {
        McpServer s = find(serverName);
        if (s == null) throw new McpException("MCP 服务器不存在: " + serverName);
        McpHandle c;
        synchronized (this) {
            c = clients.get(serverName);
        }
        if (c == null) {
            reconnectForCall(serverName);
            synchronized (this) {
                c = clients.get(serverName);
            }
        }
        if (c == null) {
            String reason = s.failReason == null ? "未连接" : s.failReason;
            throw new McpException("MCP 服务器不可用(" + serverName + "): " + reason);
        }
        try {
            return c.callToolResult(toolName, args);
        } catch (McpConnectionException e) {
            // 连接层失败（进程退出/流断开/空闲超时）：当场断开并按退避重连；这一次调用照常报错
            connectionLost(s, c, e.getMessage());
            throw e;
        }
    }

    // ==================== §3.7 二期：resources / prompts（委托已连接客户端） ====================

    /** 资源清单（服务器未连接/无客户端返回空表） */
    public List<String> resourcesOf(String serverName) throws Exception {
        McpHandle c = clients.get(serverName);
        return c == null ? new ArrayList<String>() : c.listResources();
    }

    /** 读资源 */
    public String readResource(String serverName, String uri) throws Exception {
        McpHandle c = clients.get(serverName);
        if (c == null) throw new McpException("MCP 服务器未连接: " + serverName);
        return c.readResource(uri);
    }

    /** 提示清单 */
    public List<String> promptsOf(String serverName) throws Exception {
        McpHandle c = clients.get(serverName);
        return c == null ? new ArrayList<String>() : c.listPrompts();
    }

    /** 取提示（展开消息文本） */
    public String getPrompt(String serverName, String promptName,
            java.util.Map<String, Object> arguments) throws Exception {
        McpHandle c = clients.get(serverName);
        if (c == null) throw new McpException("MCP 服务器未连接: " + serverName);
        return c.getPrompt(promptName, arguments);
    }

    /** 路由工具调用：未连接先同步重连（≤10s）；失败抛 McpException（上层映射 ToolResult.error） */
    public String call(String serverName, String toolName, JsonObject args) throws Exception {
        McpServer s = find(serverName);
        if (s == null) throw new McpException("MCP 服务器不存在: " + serverName);
        McpHandle c;
        synchronized (this) {
            c = clients.get(serverName);
        }
        if (c == null) {
            reconnectForCall(serverName);
            synchronized (this) {
                c = clients.get(serverName);
            }
        }
        if (c == null) {
            String reason = s.failReason == null ? "未连接" : s.failReason;
            throw new McpException("MCP 服务器不可用(" + serverName + "): " + reason);
        }
        try {
            return c.callTool(toolName, args);
        } catch (McpConnectionException e) {
            // 连接层失败（进程退出/流断开/空闲超时）：当场断开并按退避重连；这一次调用照常报错
            connectionLost(s, c, e.getMessage());
            throw e;
        }
    }

    /** 退出关停：全部断开（含插件声明的托管服务器），登记表清空 */
    public void shutdown() {
        closed = true;
        heartbeat.shutdownNow();
        List<Managed> leftovers = new ArrayList<Managed>(managed.values());
        managed.clear();
        for (McpServer s : new ArrayList<McpServer>(servers())) {
            drop(s);
        }
        for (Managed m : leftovers) drop(m.server);
    }

    /**
     * 一次心跳：每个连着的服务器一个探测任务，丢进线程池并行跑，全部回来才返回。
     * 以前在唯一的那个心跳线程上一个接一个地探测，探测又用 120s 的调用超时——排在挂死服务器后面的都得等它超时
     * （队头阻塞）。现在每个探测最多 5s、彼此并行；协调线程自己不探测，只等结果。
     */
    private void heartbeatTick() {
        if (closed) return;
        List<McpServer> connected = new ArrayList<McpServer>();
        for (McpServer server : allServers()) if (server.state == McpServer.State.CONNECTED) connected.add(server);
        if (connected.isEmpty()) return;
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(connected.size());
        for (final McpServer server : connected) {
            try {
                heartbeat.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            probe(server);
                        } catch (Exception unexpected) {
                            // 单个服务器的意外异常（畸形响应、监听器抛错）不能把别的探测带走
                            DiagnosticLog.warn("mcp", "心跳检查异常 " + server.name + ": " + unexpected);
                        } finally {
                            done.countDown();
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException shutdown) {
                return;
            }
        }
        try {
            // 探测最多 5s；留足余量等它们全部回来（关停时 shutdownNow 会把这段等待打断）
            done.await(HEARTBEAT_TIMEOUT_MS + 15_000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        }
    }

    private void probe(McpServer server) throws McpException {
        if (server.state != McpServer.State.CONNECTED) return;
        McpHandle client = clients.get(server.name);
        if (client == null) return;
        try {
            client.ping(HEARTBEAT_TIMEOUT_MS);
            heartbeatFailures.remove(server.name);
        } catch (McpConnectionException failure) {
            // 连着两次探测都失败才断：网络抖一下不重连。子进程退出一般等不到这里——传输的读线程先回调 connectionLost
            int count = heartbeatFailures.merge(server.name, 1, Integer::sum);
            if (count < 2) return;
            heartbeatFailures.remove(server.name);
            connectionLost(server, client, failure.getMessage());
        } catch (McpException protocol) {
            if (methodNotFound(protocol)) {
                heartbeatFailures.remove(server.name);
            }
        }
    }

    private static boolean methodNotFound(McpException failure) {
        String message = failure.getMessage();
        return message != null && (message.contains("-32601")
                || message.toLowerCase(java.util.Locale.ROOT).contains("method not found")
                || message.contains("不支持"));
    }

    private McpServer find(String name) {
        for (McpServer s : allServers()) {
            if (s.name != null && s.name.equals(name)) return s;
        }
        return null;
    }

    /** 一个监听器抛错不影响其它监听器，也不往调用方（连接线程/心跳线程/设置页）冒泡 */
    private void notifyListeners(McpServer s) {
        for (Listener l : listeners) {
            try {
                l.onStateChanged(s);
            } catch (RuntimeException broken) {
                com.minion.core.diagnostics.DiagnosticLog.warn("mcp", "MCP 状态监听器异常（已忽略）: " + broken);
            }
        }
    }
}
