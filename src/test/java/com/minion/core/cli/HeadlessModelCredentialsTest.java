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
 * 无界面运行拿到的仍是真密钥；密钥库条目没了的时候不会把 secret: 引用字符串当密钥发出去，报错里说明是哪一条解不开。
 * 模型是本机假服务（只听回路地址），记下每次请求的 Authorization；用的是真实密钥库（同一套件里 SecretStoreV2Test 同样依赖本机 DPAPI）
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

    /** home 当 jar 目录：配置 + 指向假模型、密钥是明文的 model.json（旧版本落盘的样子） */
    private Path home(MockWebServer server) throws IOException {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), "model.thinking=false\n".getBytes(StandardCharsets.UTF_8));
        Files.write(home.resolve(ModelManager.FILE_NAME), ("{\"models\":[{\"displayName\":\"密钥库\",\"url\":\""
                + server.url("/chat/completions") + "\",\"apiKey\":\"" + KEY + "\",\"modelName\":\"m\",\"provider\":\"\","
                + "\"thinking\":false,\"reasoningEffort\":\"max\",\"maxOutputTokens\":4096,\"maxContextTokens\":65536,"
                + "\"compressThreshold\":0.8,\"stableContextTokens\":0,\"keepRecentMessages\":50}],"
                + "\"currentModelName\":\"密钥库\",\"defaultModelName\":\"密钥库\"}").getBytes(StandardCharsets.UTF_8));
        return home;
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 跑一次无界面运行，返回 {退出码, 标准错误} */
    private static String[] run(Path home) throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream stderr = System.err;
        System.setErr(new PrintStream(err, true, "UTF-8"));
        int exit;
        try {
            exit = new HeadlessRunner(MinionCli.parse(ARGV), home,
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

    @Test public void anUnresolvableKeyIsReportedInsteadOfTheReferenceBeingSentAsTheKey() throws Exception {
        List<String> authorization = new ArrayList<String>();
        MockWebServer server = model(authorization, false);
        try {
            Path home = home(server);
            ModelManager.load(home, SecretStore.shared(home, true), true);
            Files.delete(home.resolve(".minion").resolve("secrets.json"));   // 密钥库条目丢了

            String[] result = run(home);
            assertNotEquals(result[1], 0, Integer.parseInt(result[0]));
            assertTrue(result[1], result[1].contains("model.json") && result[1].contains("凭据无法解密"));
            assertTrue(result[1], result[1].contains("cred.model."));
            for (String header : authorization) assertFalse(header, header.contains("secret:"));
            assertFalse(result[1], result[1].contains(KEY));
        } finally {
            server.shutdown();
        }
    }
}
