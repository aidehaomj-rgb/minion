package com.minion.core.cli;

import com.google.gson.JsonObject;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * 真实入口（另起一个 CLI 进程：com.minion.Boot -p）下的企业安全键锁定（2026-12-13 WP4）：
 * 没带 --settings、没有环境变量映射时企业策略也要生效；--config 压不过锁定键；进程里的 /config（Config 工具）
 * 报出锁定值和被忽略的来源，标准错误上报出锁了什么。模型是本机假服务（只听回路地址）。
 *
 * <p>进程的 jar 目录用一个临时目录充当：Boot 类单独放在它的 anchor 子目录里——Boot 按「自己从哪个目录加载」的上一级
 * 定 jar 目录，所以配置、会话都落在这个临时目录里，不碰仓库。模型地址只指向本机假服务：断言先看有没有请求打到假服务，
 * 没有就失败，绝不让测试去连真实网关。
 */
public class HeadlessEnterpriseLockProcessTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static MockResponse sse(String content) {
        String body = "data: {\"choices\":[{\"delta\":" + content + ",\"finish_reason\":\""
                + (content.contains("tool_calls") ? "tool_calls" : "stop") + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    @Test public void aRealCliProcessHonoursTheEnterpriseLock() throws Exception {
        // 假模型：第一回让它调 Config 工具查 team.enabled，第二回把请求正文记下来（里面是工具结果）再收尾
        List<String> requests = new ArrayList<String>();
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            volatile int n;
            @Override public MockResponse dispatch(RecordedRequest request) {
                requests.add(request.getBody().readUtf8());
                if (++n == 1) return sse("{\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"Config\",\"arguments\":\"{\\\"query\\\":\\\"team.enabled\\\"}\"}}]}");
                return sse("{\"content\":\"完成。" + com.minion.core.agent.AgentLoop.TASK_COMPLETE_MARKER + "\"}");
            }
        });
        server.start();
        try {
            // Boot 按自己从哪个目录加载的上一级当 jar 目录（按 jar 布局算的）：所以 jar 目录是 home，Boot 类放在 home/anchor
            Path home = tmp.newFolder("home").toPath();
            Path anchor = home.resolve("anchor");
            Path packageDir = anchor.resolve("com").resolve("minion");
            Files.createDirectories(packageDir);
            Path classes = Paths.get(com.minion.Boot.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            try (DirectoryStream<Path> boot = Files.newDirectoryStream(classes.resolve("com").resolve("minion"), "Boot*.class")) {
                for (Path file : boot) Files.copy(file, packageDir.resolve(file.getFileName()));
            }
            write(home.resolve("config.properties"), "model.thinking=false\n");
            write(home.resolve("model.json"), "{\"models\":[{\"displayName\":\"进程\",\"url\":\""
                    + server.url("/chat/completions") + "\",\"apiKey\":\"test\",\"modelName\":\"m\",\"provider\":\"\","
                    + "\"thinking\":false,\"reasoningEffort\":\"max\",\"maxOutputTokens\":4096,\"maxContextTokens\":65536,"
                    + "\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                    + "\"currentModelName\":\"进程\",\"defaultModelName\":\"进程\"}");
            Path policy = tmp.newFolder("programdata", "x").toPath().getParent();
            write(policy.resolve("minion").resolve("settings.json"),
                    "{\"management\":{\"lockedKeys\":[\"team.enabled\"]},\"team.enabled\":false}");
            Path work = tmp.newFolder("ws", "x").toPath().getParent();
            Path logDir = tmp.newFolder("logs", "x").toPath().getParent();
            Path out = logDir.resolve("out.txt"), err = logDir.resolve("err.txt");

            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            ProcessBuilder pb = new ProcessBuilder(
                    Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dfile.encoding=UTF-8",
                    // 保险：万一子进程没用上 model.json，回退到的出厂地址是公网网关——把子进程的 HTTP 代理指到本机死端口，
                    // 回路地址不走代理（JDK 默认 nonProxyHosts），所以假模型照常可达，出不了本机
                    "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=9",
                    "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=9",
                    "-cp", anchor + File.pathSeparator + classpath, com.minion.Boot.class.getName(),
                    "-p", "看一下 team.enabled 的配置", "--output-format", "json", "--permission-mode", "bypassPermissions",
                    "--config", "team.enabled=true");
            pb.environment().put("ProgramData", policy.toString());
            // 子进程的环境里不带任何 MINION_* 映射：要证明的正是「没有环境变量映射时企业策略也生效」
            pb.directory(work.toFile());
            pb.redirectOutput(out.toFile());
            pb.redirectError(err.toFile());
            Process process = pb.start();
            assertTrue("CLI 进程没有在限时内结束", process.waitFor(180, TimeUnit.SECONDS));
            int exit = process.exitValue();
            String stderr = read(err);
            assertEquals("假模型没有收到请求：子进程没有用上临时目录里的 model.json（见标准错误）", 2, requests.size());
            assertEquals("标准输出: " + read(out) + "\n标准错误: " + stderr, 0, exit);

            // 没带 --settings、没有环境变量映射：企业策略照样生效，并说在标准错误上
            assertTrue(stderr, stderr.contains("[minion] 企业策略：已锁定 team.enabled=false"));
            // 进程里的 /config：值来自企业策略，--config 被点名忽略
            assertEquals(2, requests.size());
            String toolResult = requests.get(1);
            assertTrue(toolResult, toolResult.contains("企业策略（已锁定）"));
            assertTrue(toolResult, toolResult.contains("[企业锁定；已忽略：--config]"));
            assertFalse(toolResult, toolResult.contains("运行期覆盖（--config）"));
        } finally {
            server.shutdown();
        }
    }
}
