package com.minion.core.cli;

import com.minion.core.agent.AgentLoop;
import com.minion.core.config.ModelManager;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 另起一个真实 CLI 进程（com.minion.Boot）的公共准备（2026-12-13）。
 *
 * <p>进程的 jar 目录用一个临时目录充当：Boot 类单独放在它的 anchor 子目录里——Boot 按「自己从哪个目录加载」的上一级
 * 定 jar 目录，所以配置、会话都落在这个临时目录里，不碰仓库。子进程的 HTTP / HTTPS 代理和 SOCKS 设置都指向
 * {@link Tripwire}（本机回路地址）：JDK 默认 nonProxyHosts 让回路地址直连（假模型照常可达），其余任何地址都只能
 * 连到绊线上被记一笔——万一子进程没用上临时目录里的 model.json、回退到出厂的公网地址，既出不了本机，也瞒不过断言。
 * 这些测试不连任何真实模型，也不用真实密钥。</p>
 */
final class CliProcessFixture {
    private CliProcessFixture() { }

    static final class Run {
        final int exit;
        final String out;
        final String err;
        Run(int exit, String out, String err) { this.exit = exit; this.out = out; this.err = err; }
    }

    /**
     * 本机「绊线」代理：进程里凡是走代理的连接（也就是所有非回路地址的请求）都会连到这里，记一笔后立刻断开。
     * 没有人来连过，就说明这个进程没有向任何外部地址发起过连接
     */
    static final class Tripwire implements Closeable {
        private final ServerSocket server;
        private final AtomicInteger connections = new AtomicInteger();
        private final Thread acceptor;

        Tripwire() throws IOException {
            server = new ServerSocket();
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            acceptor = new Thread(() -> {
                while (!server.isClosed()) {
                    Socket socket;
                    try { socket = server.accept(); }
                    catch (IOException closed) { return; }
                    connections.incrementAndGet();
                    try { socket.close(); } catch (IOException ignored) { }
                }
            }, "cli-tripwire");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() { return server.getLocalPort(); }

        int connections() { return connections.get(); }

        @Override public void close() throws IOException {
            server.close();
            try { acceptor.join(TimeUnit.SECONDS.toMillis(5)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    /** 本机假模型（只听回路地址）：能正常答一句收尾；记下收到的请求数和每个请求的 Authorization */
    static final class FakeModel {
        final List<String> authorization = new ArrayList<String>();
        private final MockWebServer server = new MockWebServer();

        FakeModel() throws IOException {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    authorization.add(String.valueOf(request.getHeader("Authorization")));
                    return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"完成。" + AgentLoop.TASK_COMPLETE_MARKER
                                    + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                                    + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n");
                }
            });
            server.start();
        }

        String url() { return server.url("/chat/completions").toString(); }

        void shutdown() throws IOException { server.shutdown(); }
    }

    static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /**
     * model.json 的内容：一个模型，显示名同时是默认模型和当前模型。用 Gson 拼——手拼 JSON 多一个引号，
     * 子进程就会把这个文件当作读不了（2026-12-13 踩过：夹具写坏了文件，子进程退回出厂公网地址，测试卡满 180 秒）
     */
    static String modelJson(String displayName, String url, String apiKeyOnDisk) {
        com.google.gson.JsonObject model = new com.google.gson.JsonObject();
        model.addProperty("displayName", displayName);
        model.addProperty("url", url);
        model.addProperty("apiKey", apiKeyOnDisk);
        model.addProperty("modelName", "m");
        model.addProperty("provider", "");
        model.addProperty("thinking", false);
        model.addProperty("reasoningEffort", "max");
        model.addProperty("maxOutputTokens", 4096);
        model.addProperty("maxContextTokens", 65536);
        model.addProperty("compressThreshold", 0.8);
        model.addProperty("stableContextTokens", 0);
        model.addProperty("keepRecentMessages", 50);
        com.google.gson.JsonArray models = new com.google.gson.JsonArray();
        models.add(model);
        com.google.gson.JsonObject root = new com.google.gson.JsonObject();
        root.add("models", models);
        root.addProperty("currentModelName", displayName);
        root.addProperty("defaultModelName", displayName);
        return new com.google.gson.Gson().toJson(root);
    }

    /** 把 model.json 写进 jar 目录，并当场核对一遍写得对不对：夹具自己坏了要在测试进程里就报出来，别让子进程去退回 */
    static void writeModelJson(Path home, String displayName, String url, String apiKeyOnDisk) throws IOException {
        String json = modelJson(displayName, url, apiKeyOnDisk);
        com.google.gson.JsonElement parsed = new com.google.gson.JsonParser().parse(json);
        assertTrue("夹具自检：model.json 必须是带模型的 JSON 对象", parsed.isJsonObject()
                && parsed.getAsJsonObject().getAsJsonArray("models").size() == 1);
        write(home.resolve(ModelManager.FILE_NAME), json);
    }

    /** 临时 jar 目录：home/anchor/com/minion/ 里放 Boot 类。目录已存在时直接用 */
    static Path home(Path home) throws Exception {
        Path packageDir = home.resolve("anchor").resolve("com").resolve("minion");
        Files.createDirectories(packageDir);
        Path classes = Paths.get(com.minion.Boot.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (DirectoryStream<Path> boot = Files.newDirectoryStream(classes.resolve("com").resolve("minion"), "Boot*.class")) {
            for (Path file : boot) Files.copy(file, packageDir.resolve(file.getFileName()));
        }
        return home;
    }

    /**
     * 起一个 CLI 进程并等它结束（最多 180 秒）。env 是要额外放进子进程环境的变量；logDir 里落 out.txt / err.txt
     */
    static Run run(Path home, Path work, Path logDir, Map<String, String> env, Tripwire tripwire, String... args)
            throws Exception {
        Files.createDirectories(logDir);
        Path out = logDir.resolve("out.txt"), err = logDir.resolve("err.txt");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        // 认进程用的标记：进程卡住时在 jps 输出里靠它找到这个进程，取线程栈。放在最前面——jps 只显示开头一段 JVM 参数
        String marker = Long.toHexString(System.nanoTime());
        ProcessBuilder pb = new ProcessBuilder(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dcli.process.fixture=" + marker,
                "-Dfile.encoding=UTF-8",
                "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=" + tripwire.port(),
                "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=" + tripwire.port(),
                // 第二层：JDK 里不带代理参数直接 new Socket() 的连接走默认 SOCKS 设置，同样只到得了绊线
                "-DsocksProxyHost=127.0.0.1", "-DsocksProxyPort=" + tripwire.port(),
                "-cp", home.resolve("anchor") + File.pathSeparator + classpath, com.minion.Boot.class.getName());
        for (String arg : args) pb.command().add(arg);
        if (env != null) for (Map.Entry<String, String> entry : env.entrySet())
            pb.environment().put(entry.getKey(), entry.getValue());
        pb.directory(work.toFile());
        pb.redirectOutput(out.toFile());
        pb.redirectError(err.toFile());
        Process process = pb.start();
        try {
            if (!process.waitFor(180, TimeUnit.SECONDS))
                fail("CLI 进程没有在限时内结束；绊线上记到的连接数 " + tripwire.connections()
                        + tail(out, "标准输出") + tail(err, "标准错误") + threads(marker));
            return new Run(process.exitValue(), read(out), read(err));
        } finally {
            process.destroyForcibly();
        }
    }

    /** 诊断用：日志文件已经写出来的最后 4000 字符（进程卡住时失败信息里要能看到它停在哪） */
    private static String tail(Path file, String label) throws IOException {
        if (!Files.isRegularFile(file)) return "";
        String text = read(file);
        return "\n" + label + "（末尾）: " + (text.length() > 4000 ? "…" + text.substring(text.length() - 4000) : text);
    }

    /** 诊断用：卡住的进程的线程栈（本 JDK 的 jps 认进程、jstack 取栈；取不到不影响结论） */
    private static String threads(String marker) {
        if (!Files.isRegularFile(Paths.get(tool("jps"))) || !Files.isRegularFile(Paths.get(tool("jstack")))) return "";
        try {
            String pid = null;
            for (String line : capture(tool("jps"), "-v").split("\\r?\\n"))
                if (line.contains("-Dcli.process.fixture=" + marker)) {
                    pid = line.trim().split("\\s+")[0];
                    break;
                }
            if (pid == null) return "\n线程栈：jps 里找不到这个进程";
            return "\n线程栈（jstack）:\n" + capture(tool("jstack"), pid);
        } catch (Exception unavailable) {
            return "\n线程栈取不到: " + unavailable;
        }
    }

    /** 本 JDK bin 下的工具（Windows 上带 .exe） */
    private static String tool(String name) {
        Path bin = Paths.get(System.getProperty("java.home"), "bin");
        return Files.isRegularFile(bin.resolve(name + ".exe")) ? bin.resolve(name + ".exe").toString() : bin.resolve(name).toString();
    }

    private static String capture(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream in = process.getInputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n = in.read(chunk)) > 0; ) buffer.write(chunk, 0, n);
            }
            if (!process.waitFor(30, TimeUnit.SECONDS)) return "";
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
        }
    }
}
