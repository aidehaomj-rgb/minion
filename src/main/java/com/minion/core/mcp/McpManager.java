package com.minion.core.mcp;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** MCP 管理器：状态机 + 惰性连接（首次 ensureConnectedAsync 才建连接）+ 全局工具表 + 路由（基于 aj-mcp-client 标准实现）
 *  2026-12-07 W6：另有一类<b>托管</b>服务器（插件声明的 mcpServers，名字形如 plugin:&lt;插件&gt;:&lt;服务&gt;），
 *  只登记在内存里、不进 mcp.json；连接 / 调用 / 心跳 / 清单与用户配置的服务器一视同仁，由装配方在插件停用或卸载时注销。 */
public class McpManager {

    /** 重连（同步等待）上限：设置页「重连」与 call 路由的等待时间 */
    private static final long RECONNECT_TIMEOUT_MS = 10_000;
    /** 托管服务器名字前缀（插件声明） */
    public static final String MANAGED_PREFIX = "plugin:";

    /** 托管服务器登记项：配置 + 登记时的信任规格（stdio 才有本地子进程）与它所在的信任库 */
    public static final class Managed {
        final McpServer server;
        /** stdio 且开着信任复核时的规格；远程传输或复核关闭 = null（连接前不复核） */
        final com.minion.core.security.TrustedExecutable spec;
        final com.minion.core.security.ProjectTrustStore trustStore;
        /** 所属插件的权限声明记录（2026-12-07 W8）：连接前一并复核；没有 = null */
        final com.minion.core.security.TrustedExecutable permissionSpec;

        Managed(McpServer server, com.minion.core.security.TrustedExecutable spec,
                com.minion.core.security.ProjectTrustStore trustStore) {
            this(server, spec, trustStore, null);
        }

        Managed(McpServer server, com.minion.core.security.TrustedExecutable spec,
                com.minion.core.security.ProjectTrustStore trustStore,
                com.minion.core.security.TrustedExecutable permissionSpec) {
            this.server = server;
            this.spec = spec;
            this.trustStore = trustStore;
            this.permissionSpec = permissionSpec;
        }
    }

    public interface Listener {
        /** 状态或工具表变化（连接成功/失败/断开/工具更新） */
        void onStateChanged(McpServer server);
    }

    private final McpStore store;
    /** §10.9 持续信任闸门（可空=不复核：单测/旧装配；stdio 启动子进程前必须通过） */
    private volatile com.minion.core.security.TrustGate trustGate;
    /** 连接线程触发通知、FX 线程增删；COW 迭代器天然支持回调中 removeListener 自注销 */
    private final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<Listener>();
    /** name → 已建立的客户端（连接成功后放入，disconnect/shutdown 移除） */
    private final Map<String, McpHandle> clients = new ConcurrentHashMap<String, McpHandle>();
    /** 托管服务器（插件声明）：name → 登记项。登记 / 注销走 synchronized 方法，读走并发表 */
    private final Map<String, Managed> managed = new ConcurrentHashMap<String, Managed>();
    private final Map<String, Integer> heartbeatFailures = new ConcurrentHashMap<String, Integer>();
    private final java.util.List<String> roots = new java.util.concurrent.CopyOnWriteArrayList<String>();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "minion-mcp-heartbeat");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;

    public McpManager(McpStore store) {
        this.store = store;
        heartbeat.scheduleWithFixedDelay(this::heartbeatTick, 30, 30, TimeUnit.SECONDS);
    }

    /** §10.9 装配信任闸门（Main/SessionManager；stdio 服务器启动命令/参数/env 指纹持久信任） */
    public void setTrustGate(com.minion.core.security.TrustGate gate) { this.trustGate = gate; }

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
        if (server == null || server.name == null || server.name.trim().isEmpty()) return "托管服务器缺少名字";
        if (!server.name.startsWith(MANAGED_PREFIX))
            return "托管服务器名必须以 " + MANAGED_PREFIX + " 开头: " + server.name;
        Managed old = managed.get(server.name);
        if (old != null && sameConfig(old.server, server) && sameSpec(old.permissionSpec, permissionSpec))
            return null;
        if (old != null) drop(old.server);
        managed.remove(server.name);
        if (find(server.name) != null) return "与已有 MCP 服务器重名: " + server.name;
        server.enabled = true;
        managed.put(server.name, new Managed(server, spec, trustStore, permissionSpec));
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

    public void addListener(Listener l) { if (l != null) listeners.add(l); }

    /** 注销监听（设置窗关闭时自注销，防反复开关累积面板引用） */
    public void removeListener(Listener l) { listeners.remove(l); }

    /** 惰性连接入口（幂等）：CONNECTING/CONNECTED 直接返回；否则后台线程连接 */
    public void ensureConnectedAsync(final String name) {
        final McpServer s = find(name);
        if (s == null || !s.enabled) return;
        synchronized (this) {
            if (s.state == McpServer.State.CONNECTING || s.state == McpServer.State.CONNECTED) return;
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

    /** 连接流程（连接线程内执行）：信任复核（stdio）→ 建客户端 → 握手 → 工具清单 → CONNECTED；异常 → FAILED + 原因 */
    private void doConnect(McpServer s) {
        try {
            Managed owner = managed.get(s.name);
            if (owner != null) managedTrustCheck(owner); else trustCheck(s);
            McpHandle client = new AjMcpClient(transportOf(s));
            try {
                client.connect();
                List<McpToolInfo> tools = client.listTools();
                synchronized (this) {
                    // 握手要几秒，这期间管理器可能已经关闭、服务器被停用/删除，或用户点了“断开”。以前照样放进来：
                    // 关停后多出一个没人管的子进程，用户的“断开”也被盖成“已连接”（2026-12-01 审查）
                    if (closed || !s.enabled || s.state != McpServer.State.CONNECTING || !allServers().contains(s)) {
                        discard(client);
                        return;
                    }
                    clients.put(s.name, client);
                    s.tools = new ArrayList<McpToolInfo>(tools);
                    s.state = McpServer.State.CONNECTED;
                }
                heartbeatFailures.remove(s.name);
            } catch (Exception e) {
                discard(client);
                throw e;
            }
        } catch (Exception e) {
            synchronized (this) {
                s.state = McpServer.State.FAILED;
                s.failReason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
        notifyListeners(s);   // 成功与失败都要通知（会话管理器靠它把工具补进各会话）；上面被丢弃的那条路径直接 return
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
     */
    private void trustCheck(McpServer s) throws McpException {
        com.minion.core.security.TrustGate gate = trustGate;
        if (gate == null || !McpServer.STDIO.equals(McpServer.normalizedTransport(s.transport))) return;
        StringBuilder cmdLike = new StringBuilder(s.command == null ? "" : s.command);
        for (String a : s.args) cmdLike.append(' ').append(a);
        java.nio.file.Path confRoot = store.file() == null ? null : store.file().getParent();
        com.minion.core.security.TrustedExecutable spec = com.minion.core.security.TrustedExecutable.of(
                com.minion.core.security.TrustedExecutable.TYPE_MCP, s.name, "user",
                s.command, s.args, s.env, "",
                com.minion.core.security.TrustedExecutable.referencedScripts(cmdLike.toString(), confRoot));
        if (!gate.ensureTrusted(spec))
            throw new McpException("MCP 服务器 " + s.name + " 启动命令未通过持续信任复核（命令/参数/env 已变化或未批准，§10.9），已拒绝启动子进程");
    }

    /** 按传输类型构造库传输：stdio 经 McpCommands 组装命令；streamable 带请求头；sse 为旧版端点 */
    private static com.ajaxjs.mcp.client.transport.McpTransport transportOf(McpServer s) throws McpException {
        String t = McpServer.normalizedTransport(s.transport);
        if (McpServer.STREAMABLE.equals(t) || McpServer.SSE.equals(t)) {
            if (s.url == null || s.url.trim().isEmpty())
                throw new McpException("MCP 服务器缺少 URL 配置: " + s.name);
        }
        if (McpServer.STREAMABLE.equals(t)) {
            return com.ajaxjs.mcp.client.transport.StreamableHttpTransport.builder()
                    .endpointUrl(s.url.trim())
                    .openEventStream(false)
                    .timeout(java.time.Duration.ofMillis(McpHandle.CALL_TIMEOUT_MS))
                    .requestHeaders(s.headers)
                    .build();
        }
        if (McpServer.SSE.equals(t)) {
            return com.ajaxjs.mcp.client.transport.HttpMcpTransport.builder().sseUrl(s.url.trim()).build();
        }
        return com.ajaxjs.mcp.client.transport.StdioTransport.builder()
                .command(McpCommands.build(s.command, s.args))
                .environment(s.env)
                .logEvents(false)
                .build();
    }

    /** 关闭连接：进程销毁 + 状态 DISCONNECTED + 清工具表 */
    public void disconnect(String name) {
        disconnect(name, null);
    }

    /**
     * 只在当前连接仍是 expected 时才断开。call 超时到抛异常之间，心跳可能已经重连出了新连接：
     * 以前一律 disconnect(name)，把刚连上的新连接一起关掉（2026-12-01 审查）
     */
    private void disconnect(String name, McpHandle expected) {
        final McpServer s = find(name);
        if (s == null) return;
        synchronized (this) {
            if (expected != null && clients.get(name) != expected) return;
        }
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
        }
        if (c != null) c.close();
        notifyListeners(s);
    }

    /** 重连（同步等待结果 ≤10s）：设置页「重连」按钮与 call 路由前调用 */
    public void reconnect(String name) {
        final McpServer s = find(name);
        if (s == null) return;
        ensureConnectedAsync(name);
        long deadline = System.currentTimeMillis() + RECONNECT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (s.state == McpServer.State.CONNECTED || s.state == McpServer.State.FAILED) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public List<McpToolInfo> toolsOf(String name) {
        synchronized(this){
            McpServer s = find(name);
            return s == null ? new ArrayList<McpToolInfo>() : new ArrayList<McpToolInfo>(s.tools);
        }
    }

    /** Set the roots exposed by this host to MCP servers (kept local; roots/list is served by server adapters). */
    public void setRoots(java.util.List<String> values) {
        roots.clear();
        if (values != null) for (String value : values)
            if (value != null && !value.trim().isEmpty()) roots.add(value.trim());
    }
    public java.util.List<String> roots() { return new ArrayList<String>(roots); }

    /** Refresh tools without reconnecting; used by tools/list_changed or a settings refresh. */
    public void refreshTools(String name) {
        McpHandle client;
        synchronized (this) { client = clients.get(name); }
        if (client == null) return;
        try {
            List<McpToolInfo> tools = client.listTools();
            McpServer server;
            synchronized(this){
                server = find(name);
                if (server == null) return;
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
            reconnect(serverName);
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
            // 连接层失败（进程退出/流断开/空闲超时）：断开置 DISCONNECTED，下次调用走 reconnect 自动重建
            disconnect(serverName, c);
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
            disconnect(s.name);
        }
        for (Managed m : leftovers) drop(m.server);
    }

    private void heartbeatTick() {
        if (closed) return;
        for (McpServer server : allServers()) {
            // 单个服务器的意外异常（畸形响应、监听器抛错）不能把定时任务带走：scheduleWithFixedDelay
            // 里抛出来的异常会让之后的每一次心跳都不再执行，服务器断了也没人重连（2026-12-01 审查）
            try {
                probe(server);
            } catch (Exception unexpected) {
                com.minion.core.diagnostics.DiagnosticLog.warn("mcp",
                        "心跳检查异常 " + server.name + ": " + unexpected);
            }
        }
    }

    private void probe(McpServer server) throws McpException {
        if (server.state != McpServer.State.CONNECTED) return;
        McpHandle client = clients.get(server.name);
        if (client == null) return;
        try {
            client.ping();
            heartbeatFailures.remove(server.name);
        } catch (McpConnectionException failure) {
            int count = heartbeatFailures.merge(server.name, 1, Integer::sum);
            if (count >= 2) {
                heartbeatFailures.remove(server.name);
                disconnect(server.name, client);
                ensureConnectedAsync(server.name);
            }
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
