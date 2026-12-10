package com.minion.core.mcp;

import com.ajaxjs.mcp.client.transport.McpTransport;
import com.ajaxjs.mcp.common.JsonUtils;
import com.ajaxjs.mcp.protocol.McpRequest;
import com.ajaxjs.mcp.protocol.initialize.InitializationNotification;
import com.fasterxml.jackson.databind.JsonNode;
import com.minion.core.tools.ProcessCleanup;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 自有的 stdio 传输（2026-12-07 W10）。库里的 StdioTransport 自己 new ProcessBuilder，子进程没法在启动的那一刻
 * 就挂进 Windows Job——{@code cmd /c npx.cmd} 这类启动方式留下的孙进程（node、conhost）在连接关闭后容易泄漏。
 * 这里自己起进程：启动后立即 {@link ProcessCleanup#track} 挂进 Job，关闭时 {@link ProcessCleanup#terminate}
 * 整棵树回收；进程一退出就判在途请求失败并回调管理器（不用等下一次心跳），stderr 的末尾几行留在失败原因里。
 *
 * <p>报文是 JSON Lines，一律 UTF-8（库用的是平台代码页，中文路径与参数在 GBK 的 Windows 上会乱）。
 * stdout 里不是 JSON 的行（服务端启动横幅）跳过。
 */
public final class McpStdioTransport extends McpTransport implements McpOwnTransport {

    private static final int STDERR_TAIL = 20;
    private static final long EXIT_WAIT_MS = 2000;

    private final List<String> command;
    private final Map<String, String> environment;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ConcurrentLinkedDeque<String> stderrTail = new ConcurrentLinkedDeque<String>();
    private volatile Process process;
    private volatile OutputStream stdin;
    private volatile Consumer<String> onLost;
    private volatile java.util.function.Predicate<JsonNode> interceptor;
    private volatile String exitDetail;
    private volatile JsonNode initializeResult;
    private Thread stdoutReader;
    private Thread stderrReader;

    public McpStdioTransport(List<String> command, Map<String, String> environment) {
        this.command = command;
        this.environment = environment;
    }

    /** 进程意外退出（不是我们关的）时在读线程上调它，一次；参数是原因（退出码 + stderr 末尾） */
    @Override public void onLost(Consumer<String> listener) {
        this.onLost = listener;
    }

    @Override public void intercept(java.util.function.Predicate<JsonNode> handler) {
        this.interceptor = handler;
    }

    /** 先给预处理器（要等用户的服务端请求），没处理的才交给库 */
    private void route(JsonNode node) {
        java.util.function.Predicate<JsonNode> before = interceptor;
        if (before != null)
            try {
                if (before.test(node)) return;
            } catch (RuntimeException broken) {
                com.minion.core.diagnostics.DiagnosticLog.warn("mcp", "MCP 服务端请求预处理出错（交给库按默认处理）: " + broken);
            }
        handle(node);
    }

    /** 最近几行 stderr：握手失败、进程退出时放进原因 */
    public String stderrTail() {
        StringBuilder sb = new StringBuilder();
        for (String line : stderrTail) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(line);
        }
        return sb.toString();
    }

    @Override public synchronized void start(Map<Long, CompletableFuture<JsonNode>> pending) {
        if (closed.get()) throw new IllegalStateException("MCP stdio 传输已关闭");
        if (process != null) throw new IllegalStateException("MCP stdio 传输已经启动过");
        setPendingRequests(pending);
        ProcessBuilder builder = new ProcessBuilder(command);
        // 插件的 MCP 服务端在插件目录里跑 Python：默认不写字节码缓存（2026-12-09 审计 P0-2）；
        // 放在服务端自己的 env 之前，用户在配置里显式写了就以配置为准
        com.minion.core.tools.python.PythonRuntime.noBytecode(builder);
        // 评测子进程里：配置覆盖项（可能有明文 model.key）不交给服务端起的进程（2026-12-10 复核）；配置里显式写了以配置为准
        com.minion.core.config.ConfigOverrides.hideFromChildren(builder);
        if (environment != null && !environment.isEmpty()) builder.environment().putAll(environment);
        Process started;
        try {
            started = builder.start();
        } catch (IOException e) {
            throw new UncheckedIOException("MCP 子进程启动失败: " + String.join(" ", command) + " — " + e.getMessage(), e);
        }
        process = started;
        stdin = new BufferedOutputStream(started.getOutputStream());
        ProcessCleanup.track(started);   // 越早越好：孙进程一出生就在 Job 里，关连接时整棵树回收
        stdoutReader = reader("minion-mcp-stdout", this::readStdout);
        stderrReader = reader("minion-mcp-stderr", this::readStderr);
    }

    private Thread reader(String name, Runnable body) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private void readStdout() {
        Process current = process;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(current.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || !line.startsWith("{")) continue;
                JsonNode node;
                try {
                    node = JsonUtils.OBJECT_MAPPER.readTree(line);
                } catch (IOException notJson) {
                    continue;
                }
                if (node != null && node.isObject()) route(node);
            }
        } catch (IOException streamClosed) {
            // 我们关的：下面统一收尾
        } finally {
            processEnded();
        }
    }

    private void readStderr() {
        Process current = process;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(current.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (stderrTail.size() >= STDERR_TAIL) stderrTail.pollFirst();
                stderrTail.addLast(line.length() > 300 ? line.substring(0, 300) + "…" : line);
            }
        } catch (IOException streamClosed) {
            // 我们关的
        }
    }

    /** stdout 关了（进程退出或被杀）：等进程落地，记下退出码，判在途请求失败，回调管理器 */
    private void processEnded() {
        Process current = process;
        Integer code = null;
        if (current != null) {
            try {
                current.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS);
                if (!current.isAlive()) code = current.exitValue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        exitDetail = code == null ? "" : "（退出码 " + code + "）";
        ProcessCleanup.release(current);
        if (closed.get()) return;
        failPendingRequests(new IOException("MCP 子进程已退出" + exitDetail));
        Consumer<String> callback = onLost;
        if (callback != null)
            try {
                callback.accept("MCP 子进程已退出" + detail());
            } catch (RuntimeException ignored) { /* 回调出错不影响收尾 */ }
    }

    @Override public CompletableFuture<JsonNode> initialize(com.ajaxjs.mcp.protocol.initialize.InitializeRequest request) {
        return send(request).thenCompose(node -> {
            initializeResult = node.path("result").isObject() ? node.path("result") : node;
            // 握手响应到了才发 initialized 通知（与库里的顺序一致）
            write(JsonUtils.toJson(new InitializationNotification()));
            return CompletableFuture.completedFuture(node);
        });
    }

    /** 握手响应的 result（协议版本、服务端能力）；还没握手 = null */
    public JsonNode initializeResult() { return initializeResult; }

    @Override public CompletableFuture<JsonNode> sendRequestWithResponse(McpRequest request) {
        requireInitialized();
        return send(request);
    }

    @Override public void sendRequestWithoutResponse(McpRequest request) {
        write(JsonUtils.toJson(request));
    }

    private CompletableFuture<JsonNode> send(com.ajaxjs.mcp.protocol.BaseJsonRpcMessage request) {
        Long id = numericId(request.getId());
        CompletableFuture<JsonNode> future = new CompletableFuture<JsonNode>();
        if (id != null) saveRequest(id, future);
        if (!write(JsonUtils.toJson(request)))
            future.completeExceptionally(new IOException("MCP 子进程没有在运行，请求没有发出" + detail()));
        return future;
    }

    /** 写一行 JSON；子进程已经不在了就判在途请求失败并返回 false */
    private boolean write(String json) {
        OutputStream out = stdin;
        Process current = process;
        boolean alive = out != null && current != null && current.isAlive() && !closed.get();
        if (!alive) {
            failPendingRequests(new IOException("MCP 子进程没有在运行" + detail()));
            return false;
        }
        try {
            synchronized (this) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
                out.flush();
            }
            return true;
        } catch (IOException brokenPipe) {
            failPendingRequests(new IOException("MCP 子进程已停止响应: " + brokenPipe.getMessage()));
            return false;
        }
    }

    /** 回给服务器的响应 / 通知（基类 handle 分发服务端请求后调它） */
    @Override protected void sendJson(JsonNode node) {
        write(JsonUtils.toJson(node));
    }

    @Override public void reply(JsonNode message) {
        sendJson(message);
    }

    @Override public void checkHealth() {
        Process current = process;
        if (closed.get() || current == null || !current.isAlive())
            throw new IllegalStateException("MCP 子进程没有在运行" + detail());
    }

    /** 关闭传输：整棵进程树回收（Job），在途请求全部判失败。幂等 */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Process current = process;
        if (current != null) {
            ProcessCleanup.terminate(current);   // 没挂上 Job 时它自己会退到 taskkill /T 与 destroyForcibly
            ProcessCleanup.release(current);
        }
        OutputStream out = stdin;
        if (out != null)
            try {
                out.close();
            } catch (IOException ignored) { }
        if (stdoutReader != null) stdoutReader.interrupt();
        if (stderrReader != null) stderrReader.interrupt();
        failPendingRequests(new IOException("MCP 传输已关闭"));
    }

    /** 这个进程有没有挂进 Windows Job（测试 / 诊断看） */
    public boolean isTracked() {
        return process != null && ProcessCleanup.isTracked(process);
    }

    private String detail() {
        String tail = stderrTail();
        return exitDetail + (tail.isEmpty() ? "" : "；stderr: " + tail);
    }
}
