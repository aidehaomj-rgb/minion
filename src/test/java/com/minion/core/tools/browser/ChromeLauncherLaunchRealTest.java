package com.minion.core.tools.browser;

import com.google.gson.JsonObject;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * 「启动浏览器」在本机真实 Chrome 上（内网浏览器方案 BR9）：按配置弹窗那条路径（{@link ChromeLauncher#launchAttach()}）起一个实例、
 * 等到端口就绪、真的连得上；再启动一次不会起第二个。无头（不弹真窗口）、空闲端口、新建的临时用户目录，用完结束进程并删目录。
 * 没装 Chrome 的机器上跳过。有界面的那一次启动（给人登录用的）没有自动化用例，也没有人工点开看过。
 */
public class ChromeLauncherLaunchRealTest {
    @Test public void launchesARealInstanceThatCanBeAttachedToAndIsNotStartedTwice() throws Exception {
        ChromeLauncher.Detection detected = ChromeLauncher.detect();
        Assume.assumeTrue("本机没有安装 Chrome，跳过真实浏览器用例", detected.found());
        Path profile = Files.createTempDirectory("minion-browser-profile");
        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        // 退出钩子兜底：用例没走到清理那一步也不留下 Chrome 进程
        final Process[] started = new Process[1];
        ChromeLauncher launcher = new ChromeLauncher(detected.path, port, profile, true, 30000)
                .withSpawner(command -> { started[0] = new ProcessBuilder(command).redirectErrorStream(true).start(); return started[0]; });
        Thread hook = new Thread(launcher::stop, "minion-test-chrome-stop");
        Runtime.getRuntime().addShutdownHook(hook);
        CdpClient client = new CdpClient(5000, 5000);
        try {
            assertTrue("第一次：真的启动了", launcher.launchAttach(true));
            assertNotNull(launcher.browserEndpoint());
            assertTrue("连上之后以 Chrome 自己报的版本为准", launcher.reportedVersion().matches("\\d+(\\.\\d+){0,3}"));
            client.connect(launcher.browserEndpoint());
            JsonObject version = client.command(CdpClient.BROWSER, "Browser.getVersion", new JsonObject());
            assertTrue(version.toString(), version.has("product"));
            // 再点一次：端口上已经有了，不起第二个
            assertFalse("第二次：端口上已经有，没再启动", launcher.launchAttach(true));
        } finally {
            try { client.disconnect(); } catch (RuntimeException ignored) { }
            launcher.stop();
            if (started[0] != null) try { started[0].waitFor(10, TimeUnit.SECONDS); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException alreadyShuttingDown) { }
            deleteProfile(profile);
        }
    }

    /** Chrome 的子进程（crashpad、GPU、渲染进程）退得比主进程慢，文件还占着时删不掉：有上限地重试（最多约 10 秒，删掉了就停），不在临时目录里留用户目录 */
    private static void deleteProfile(Path profile) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 50 && Files.exists(profile); attempt++) {
            try (Stream<Path> walk = Files.walk(profile)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
            }
            if (Files.exists(profile)) Thread.sleep(200);
        }
    }
}
