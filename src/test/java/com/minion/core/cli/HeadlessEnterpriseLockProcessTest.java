package com.minion.core.cli;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static com.minion.core.cli.CliProcessFixture.*;

/**
 * 真实入口（另起一个 CLI 进程：com.minion.Boot -p）下的企业安全键锁定（2026-12-13 WP4）：
 * 没带 --settings、没有环境变量映射时企业策略也要生效；--config 压不过锁定键；进程里的 /config（Config 工具）
 * 报出锁定值和被忽略的来源，标准错误上报出锁了什么。企业策略文件读不了时进入受限模式（2026-12-13 审查整改）。
 * 进程怎么起、怎么保证出不了本机见 {@link CliProcessFixture}。模型是本机假服务（只听回路地址）。
 */
public class HeadlessEnterpriseLockProcessTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static MockResponse sse(String content) {
        String body = "data: {\"choices\":[{\"delta\":" + content + ",\"finish_reason\":\""
                + (content.contains("tool_calls") ? "tool_calls" : "stop") + "\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    /** 假模型：第一回让它调 Config 工具查 team.enabled，第二回把请求正文记下来（里面是工具结果）再收尾 */
    private static MockWebServer model(final List<String> requests) throws Exception {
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
        return server;
    }

    /** jar 目录（配置、model.json、用户层 settings 都在这里）+ 企业策略目录 */
    private static final class Install {
        final Path home, policy, work;
        Install(TemporaryFolder tmp, String url, String policyJson, String userSettings) throws Exception {
            home = home(tmp.newFolder("home").toPath());
            write(home.resolve("config.properties"), "model.thinking=false\n");
            writeModelJson(home, "进程", url, "test");
            if (userSettings != null) write(home.resolve(".minion").resolve("settings.json"), userSettings);
            policy = tmp.newFolder("programdata", "x").toPath().getParent();
            write(policy.resolve("minion").resolve("settings.json"), policyJson);
            work = tmp.newFolder("ws", "x").toPath().getParent();
        }
    }

    private Run run(Install install, Tripwire tripwire) throws Exception {
        Map<String, String> env = Collections.singletonMap("ProgramData", install.policy.toString());
        return CliProcessFixture.run(install.home, install.work, tmp.newFolder("logs", "x").toPath().getParent(), env, tripwire,
                "-p", "看一下 team.enabled 的配置", "--output-format", "json", "--permission-mode", "bypassPermissions",
                "--config", "team.enabled=true");
    }

    @Test public void aRealCliProcessHonoursTheEnterpriseLock() throws Exception {
        List<String> requests = new ArrayList<String>();
        MockWebServer server = model(requests);
        try (Tripwire tripwire = new Tripwire()) {
            Install install = new Install(tmp, server.url("/chat/completions").toString(),
                    "{\"management\":{\"lockedKeys\":[\"team.enabled\"]},\"team.enabled\":false}", null);
            // 子进程的环境里不带任何 MINION_* 映射：要证明的正是「没有环境变量映射时企业策略也生效」
            Run run = run(install, tripwire);
            String stderr = run.err;
            assertEquals("假模型没有收到请求：子进程没有用上临时目录里的 model.json（见标准错误）\n" + stderr,
                    2, requests.size());
            assertEquals("标准输出: " + run.out + "\n标准错误: " + stderr, 0, run.exit);
            assertEquals("子进程没有向任何外部地址发起连接", 0, tripwire.connections());

            // 没带 --settings、没有环境变量映射：企业策略照样生效，并说在标准错误上
            assertTrue(stderr, stderr.contains("[minion] 企业策略：已锁定 team.enabled=false"));
            // 进程里的 /config：值来自企业策略，--config 被点名忽略
            String toolResult = requests.get(1);
            assertTrue(toolResult, toolResult.contains("企业策略（已锁定）"));
            assertTrue(toolResult, toolResult.contains("[企业锁定；已忽略：--config]"));
            assertFalse(toolResult, toolResult.contains("运行期覆盖（--config）"));
        } finally {
            server.shutdown();
        }
    }

    /**
     * 企业策略文件在、却读不了（2026-12-13 审查整改）：以前不加任何锁定——策略一坏，用户层和 --config 就都能把团队打开。
     * 现在进入受限模式：能锁的键一律锁到安全默认，并在标准错误上大声说出来
     */
    @Test public void aRealCliProcessEnterRestrictedModeWhenThePolicyIsUnreadable() throws Exception {
        List<String> requests = new ArrayList<String>();
        MockWebServer server = model(requests);
        try (Tripwire tripwire = new Tripwire()) {
            Install install = new Install(tmp, server.url("/chat/completions").toString(), "not json",
                    "{\"team.enabled\":true}");     // 用户层想把团队打开
            Run run = run(install, tripwire);
            String stderr = run.err;
            assertEquals(2, requests.size());
            assertEquals("标准输出: " + run.out + "\n标准错误: " + stderr, 0, run.exit);
            assertEquals("子进程没有向任何外部地址发起连接", 0, tripwire.connections());

            assertTrue(stderr, stderr.contains("企业策略文件读不了") && stderr.contains("受限模式"));
            assertTrue(stderr, stderr.contains("已锁定 team.enabled=false（企业策略读不了，用安全默认）"));
            assertTrue("没有安全默认的键不猜，但要说明\n" + stderr, stderr.contains("trace.enabled 没有可猜的安全默认"));
            String toolResult = requests.get(1);
            assertTrue(toolResult, toolResult.contains("企业策略（已锁定）"));
            assertTrue("用户层的 team.enabled=true 也被点名忽略\n" + toolResult, toolResult.contains("用户")
                    && toolResult.contains("--config") && toolResult.contains("企业锁定"));
        } finally {
            server.shutdown();
        }
    }
}
