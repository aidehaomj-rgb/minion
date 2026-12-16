package com.minion.core.cli;

import com.google.gson.JsonObject;
import com.minion.core.agent.AgentLoop;
import com.minion.core.config.ModelManager;
import com.minion.core.security.SecretStore;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * 真实入口（HeadlessRunner）下的模型密钥收口（2026-12-13 WP3）：界面启动把 model.json 的密钥存进密钥库之后，
 * 无界面运行拿到的仍是真密钥；密钥库条目没了的时候直接报配置错误退出——一个模型请求都不发，
 * 也不把 secret: 引用字符串当密钥发出去（2026-12-13 审查整改：以前只警告一句就继续）。
 * 模型是本机假服务（只听回路地址），记下每次请求的 Authorization；用的是真实密钥库（同一套件里 SecretStoreV2Test 同样依赖本机 DPAPI）。
 * 真实子进程下的同一组断言见 {@link HeadlessCredentialProcessTest}
 */
public class HeadlessModelCredentialsTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String KEY = "sk-vault-only-9f3a";
    private static final String[] ARGV = {"-p", "你好", "--output-format", "json", "--permission-mode", "bypassPermissions"};

    private static MockResponse sse(String content) {
        String body = "data: {\"choices\":[{\"delta\":{\"content\":\"" + content + "\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    /** 本地假模型：记下 Authorization；ok 为 true 时正常答一句，否则 401 */
    private static MockWebServer model(List<String> authorization, boolean ok) throws IOException {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                authorization.add(String.valueOf(request.getHeader("Authorization")));
                return ok ? sse("完成。" + AgentLoop.TASK_COMPLETE_MARKER)
                        : new MockResponse().setResponseCode(401).setBody("{\"error\":{\"message\":\"unauthorized\"}}");
            }
        });
        server.start();
        return server;
    }

    /**
     * home 当 jar 目录：配置 + 指向假模型、密钥是明文的 model.json（旧版本落盘的样子）。
     * config.properties 里写了同一个假模型地址但不写密钥：万一运行退回 config.properties，请求会打到这同一个假模型上被记下来
     * （没写地址时那条路的出厂地址是公网网关——进程级的回归见 HeadlessCredentialProcessTest）
     */
    private Path home(MockWebServer server) throws IOException {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), ("model.thinking=false\nmodel.url=" + server.url("/chat/completions") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        CliProcessFixture.writeModelJson(home, "密钥库", server.url("/chat/completions").toString(), KEY);
        return home;
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /**
     * 跑一次无界面运行，返回 {退出码, 标准错误}。工作目录用临时目录：不给的话无界面运行用的是进程当前目录
     * （跑测试时是仓库根），会话、trace、检查点会落进仓库根的 .minion/（能力补齐 WP10）
     */
    private String[] run(Path home) throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream stderr = System.err;
        System.setErr(new PrintStream(err, true, "UTF-8"));
        int exit;
        try {
            MinionCli.Args args = MinionCli.parse(ARGV);
            args.sessionDir = tmp.newFolder("work").toPath().toString();
            exit = new HeadlessRunner(args, home,
                    new StreamJsonProtocol(new PrintStream(new ByteArrayOutputStream(), true, "UTF-8"), true)).run();
        } finally {
            System.setErr(stderr);
        }
        return new String[]{String.valueOf(exit), new String(err.toByteArray(), "UTF-8")};
    }

    @Test public void headlessRunSendsTheKeyTheGuiMovedIntoTheVault() throws Exception {
        List<String> authorization = new ArrayList<String>();
        MockWebServer server = model(authorization, true);
        try {
            Path home = home(server);
            // 界面启动这一步：接密钥库读 model.json（无界面解析模型用的是同一个共享密钥库实例）
            ModelManager.load(home, SecretStore.shared(home, true), true);
            String onDisk = read(home.resolve(ModelManager.FILE_NAME));
            assertFalse(onDisk, onDisk.contains(KEY));
            assertTrue(onDisk, onDisk.contains("secret:cred.model."));
            assertTrue("迁移前的明文留了备份", read(home.resolve(ModelManager.PRE_SECRETS_BACKUP)).contains(KEY));

            String[] result = run(home);
            assertEquals(result[1], "0", result[0]);
            assertEquals(1, authorization.size());
            assertTrue(authorization.get(0), authorization.get(0).contains(KEY));
            assertFalse("标准错误里不出现密钥", result[1].contains(KEY));
            assertFalse(result[1], result[1].contains("凭据无法解密"));
        } finally {
            server.shutdown();
        }
    }

    @Test public void anUnresolvableKeyStopsTheRunBeforeAnyModelRequest() throws Exception {
        // 假模型能正常回答：所以「零请求」只可能是运行在之前就停了，不是模型拒了
        List<String> authorization = new ArrayList<String>();
        MockWebServer server = model(authorization, true);
        try {
            Path home = home(server);
            ModelManager.load(home, SecretStore.shared(home, true), true);
            Files.delete(home.resolve(".minion").resolve("secrets.json"));   // 密钥库条目丢了

            String[] result = run(home);
            // 2026-12-13 审查整改：以前只警告一句就继续，默认模型密钥为空时退回 config.properties（出厂地址是公网网关）
            assertEquals(result[1], "2", result[0]);
            assertTrue(result[1], result[1].contains("模型配置有误，按配置错误退出") && result[1].contains("未发起任何模型请求"));
            assertTrue(result[1], result[1].contains("现在解不开"));
            assertTrue(result[1], result[1].contains("凭据无法解密") && result[1].contains("cred.model."));
            assertTrue("一个模型请求都不该发", authorization.isEmpty());
            assertFalse(result[1], result[1].contains(KEY));
        } finally {
            server.shutdown();
        }
    }
}
