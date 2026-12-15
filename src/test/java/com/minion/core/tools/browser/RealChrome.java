package com.minion.core.tools.browser;

import com.minion.core.tools.plugin.BrowserConfig;
import com.minion.core.tools.plugin.BrowserManager;
import org.junit.Assume;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 测试用的本机真实 Chrome（内网浏览器方案 BR2，2026-12-15）：每个用例类自己起一个，用完关掉。
 * 无头（{@code --headless=new}）、空闲端口、新建的临时用户目录、关闭后台联网的参数；{@link #close()} 结束进程并删临时目录，
 * 另挂一个退出钩子兜底（用例类没走到清理那一步时也不留下 Chrome 进程）。
 *
 * <p>安全口径：绝不附着用户正在运行的 Chrome，也绝不用用户的 profile——端口是现取的空闲端口，用户目录是新建的临时目录。
 * 要指向别的 Chrome（比如 109 便携版）：系统属性 {@code -Dminion.browser.chrome=<chrome.exe 的完整路径>}
 * （{@link ChromeLauncher#detect()} 的第一顺位）。没装 Chrome 的机器上 {@link #start()} 抛 JUnit 的「假设不成立」，整类跳过。</p>
 *
 * <p>页面只从 {@link BrowserFixtureServer}（本机回环）来。用法：{@code @BeforeClass} 里 {@code start()}，
 * 每个用例 {@code manager()} 各建一个附着到它的 {@link BrowserManager}，{@code @AfterClass} 里 {@code close()}。</p>
 */
final class RealChrome implements AutoCloseable {
    final String path;
    final int port;
    final Path profile;
    /** Chrome 在 /json/version 里自己报的版本（启动后就有了） */
    final String version;

    private final Process process;
    private final Thread hook;
    private boolean closed;

    private RealChrome(String path, int port, Path profile, String version, Process process) {
        this.path = path; this.port = port; this.profile = profile; this.version = version; this.process = process;
        hook = new Thread(this::closeQuietly, "minion-test-chrome-stop");
        Runtime.getRuntime().addShutdownHook(hook);
    }

    /** 起一个新的无头实例；没装 Chrome、或 30 秒内打不开调试端口时按「跳过」处理 */
    static RealChrome start() throws Exception {
        ChromeLauncher.Detection detected = ChromeLauncher.detect();
        Assume.assumeTrue("本机没有安装 Chrome，跳过真实浏览器用例", detected.found());
        Path profile = Files.createTempDirectory("minion-browser-profile");
        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        List<String> cmd = new ArrayList<String>();
        cmd.add(detected.path); cmd.add("--headless=new"); cmd.add("--remote-debugging-port=" + port);
        cmd.add("--user-data-dir=" + profile.toAbsolutePath()); cmd.add("--no-first-run"); cmd.add("--no-default-browser-check");
        cmd.add("--disable-background-networking"); cmd.add("--disable-component-update"); cmd.add("--disable-sync"); cmd.add("--disable-default-apps");
        cmd.add("--metrics-recording-only"); cmd.add("--disable-extensions"); cmd.add("--mute-audio"); cmd.add("--window-size=1200,800");
        cmd.add("about:blank");
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(profile.resolve("chrome-output.log").toFile())).start();
        // 等调试端口就绪：用附着模式的 launcher 探测，它绝不会替我们再起一个 Chrome
        ChromeLauncher probe = new ChromeLauncher(detected.path, port, profile, true, 30000, true);
        long end = System.currentTimeMillis() + 30000;
        String version = null;
        while (process.isAlive() && System.currentTimeMillis() < end && version == null) {
            try {
                String reported = ChromeLauncher.reportedVersionOf(probe.fetchJson("json/version"));
                if (reported != null && probe.browserEndpoint() != null) version = reported;
            } catch (IOException | RuntimeException notListeningYet) { version = null; }
            if (version == null) Thread.sleep(100);
        }
        if (version == null) {
            process.destroy();
            process.waitFor();
            deleteQuietly(profile);
            Assume.assumeTrue("Chrome 没能在 30 秒内打开调试端口", false);
        }
        return new RealChrome(detected.path, port, profile, version, process);
    }

    /** 附着到这一个实例的配置：不填路径（附着模式下允许为空）、无头、超时 20 秒 */
    BrowserConfig config() {
        BrowserConfig c = new BrowserConfig();
        c.path = ""; c.port = port; c.headless = true; c.timeoutMs = 20000; c.attach = true;
        return c;
    }

    /** 一个附着到这个实例的管理器（用完 {@code shutdown()}，只断开自己的调试连接，不结束 Chrome）。不挂审计：什么都不往磁盘上记 */
    BrowserManager manager() { return new BrowserManager(config()); }

    /** 同上，并把审计指到 {@code auditDir/audit.jsonl}（内网浏览器方案 BR8 的用例用；auditDir 是测试自己的临时目录） */
    BrowserManager manager(Path auditDir) {
        BrowserManager m = manager();
        m.bindAudit(new BrowserAudit(auditDir.resolve("audit.jsonl")));
        return m;
    }

    /** 带站点策略 / 危险动作的管理器：按 tools.json 三个键的原文字段走一遍 BrowserManager 的装配 */
    BrowserManager manager(String allowedOrigins, String deniedOrigins, String dangerousPatterns) {
        BrowserConfig c = config();
        c.allowedOrigins = allowedOrigins; c.deniedOrigins = deniedOrigins; c.dangerousPatterns = dangerousPatterns;
        return new BrowserManager(c);
    }

    /** 结束进程、删临时目录；重复调用无效果 */
    @Override public void close() {
        try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException alreadyShuttingDown) { }
        closeQuietly();
    }

    private synchronized void closeQuietly() {
        if (closed) return;
        closed = true;
        try { process.destroy(); process.waitFor(); } catch (RuntimeException | InterruptedException ignored) { }
        // Chrome 的子进程（GPU、渲染器、crashpad）退出得比主进程慢，它们都拿着输出日志的句柄、文件还占着时删不掉：有上限地重试
        // （最多约 10 秒，删掉了就停），不在系统临时目录里留用户目录
        for (int attempt = 0; attempt < 50; attempt++) {
            deleteQuietly(profile);
            if (!Files.exists(profile)) return;
            try { Thread.sleep(200); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
        }
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
        } catch (IOException | java.io.UncheckedIOException ignored) { }
    }
}
