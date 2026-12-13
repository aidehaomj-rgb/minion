package com.minion.core.cli;

import com.minion.core.config.ModelManager;
import com.minion.core.security.SecretStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;
import static com.minion.core.cli.CliProcessFixture.*;

/**
 * 真实 CLI 进程（com.minion.Boot -p）下「不悄悄退回出厂公网地址」（2026-12-13 审查整改）。
 *
 * <p>无界面模式以前在下面几种情况下只警告一句、或者一声不响，就退回 config.properties；那里没写地址时取的是出厂的
 * {@code https://api.deepseek.com}：默认模型的密钥是解不开的 secret: 引用、model.json 读不了、根本没配置过模型。
 * 请求带着空密钥出本机（联网机器上 401），提示词也跟着出去了。现在这几种情况都在创建模型客户端之前报配置错误退出。</p>
 *
 * <p>这里 config.properties 故意不写地址——一旦回退，子进程的代理（绊线）就会记下一笔。
 * 进程怎么起、绊线怎么拦见 {@link CliProcessFixture}。「界面启动那一步」（明文密钥存进密钥库）在测试进程里完成，
 * 用的是本机 DPAPI；随后删掉密钥库文件。不连任何真实模型，不用真实密钥。</p>
 */
public class HeadlessCredentialProcessTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String KEY = "sk-vault-only-9f3a";
    private static final String NAME = "进程";
    private static final String STOPPED = "模型配置有误，按配置错误退出（未发起任何模型请求，退出码 2）";
    private static final String[] PROMPT = {"-p", "你好", "--output-format", "json", "--permission-mode", "bypassPermissions"};

    private Path folder(String name) throws Exception {
        return tmp.newFolder(name, "x").toPath().getParent();
    }

    /** 临时 jar 目录：config.properties 不写地址（退回 config.properties 就是出厂的公网地址）；withModel 为假时连 model.json 都没有 */
    private Path home(FakeModel model, boolean withModel, String apiKeyOnDisk) throws Exception {
        Path home = CliProcessFixture.home(tmp.newFolder("home").toPath());
        write(home.resolve("config.properties"), "model.thinking=false\n");
        if (withModel) writeModelJson(home, NAME, model.url(), apiKeyOnDisk);
        return home;
    }

    /** 界面启动之后的样子：密钥进了密钥库、model.json 里只剩引用；随后密钥库文件丢失 */
    private Path homeWithLostVaultKey(FakeModel model) throws Exception {
        Path home = home(model, true, KEY);
        ModelManager.load(home, SecretStore.shared(home, true), true);
        Path vault = home.resolve(".minion").resolve("secrets.json");
        assertTrue("夹具：密钥库文件应已生成", Files.isRegularFile(vault));
        assertFalse("夹具：model.json 里应只剩引用", read(home.resolve(ModelManager.FILE_NAME)).contains(KEY));
        Files.delete(vault);
        return home;
    }

    private String detail(Run run) {
        return "退出码 " + run.exit + "\n标准输出: " + run.out + "\n标准错误: " + run.err;
    }

    /** 配置错误的共同断言：退出码 2、假模型零请求、没连过任何非回路地址、没有输出事件、标准错误里说清楚了 */
    private void assertStopped(Run run, FakeModel model, Tripwire tripwire, String... reasons) {
        String detail = detail(run);
        assertEquals("一个模型请求都不该发\n" + detail, 0, model.authorization.size());
        assertEquals("出厂的公网地址不该被使用：子进程连过任何非回路地址都会记在绊线上\n" + detail, 0, tripwire.connections());
        assertEquals("配置错误与「跑了但失败」的退出码 1 区分开\n" + detail, 2, run.exit);
        assertTrue(detail, run.err.contains(STOPPED));
        for (String reason : reasons) assertTrue(reason + "\n" + detail, run.err.contains(reason));
        assertEquals("没有产生任何输出事件", "", run.out.trim());
    }

    @Test public void aRealCliProcessStopsBeforeAnyModelRequestWhenTheKeyCannotBeResolved() throws Exception {
        FakeModel model = new FakeModel();
        try (Tripwire tripwire = new Tripwire()) {
            Run run = run(homeWithLostVaultKey(model), folder("ws"), folder("logs"), null, tripwire, PROMPT);
            assertStopped(run, model, tripwire, "现在解不开", NAME, "cred.model.");
            assertFalse("标准错误里不出现密钥本身\n" + detail(run), run.err.contains(KEY));
        } finally {
            model.shutdown();
        }
    }

    @Test public void aRealCliProcessStopsInsteadOfUsingTheFactoryAddressWhenModelJsonIsUnreadable() throws Exception {
        // 2026-12-13 实际踩到：model.json 损坏时子进程把它当作不存在，带着合成提示词去连出厂公网地址
        FakeModel model = new FakeModel();
        try (Tripwire tripwire = new Tripwire()) {
            Path home = home(model, true, KEY);
            write(home.resolve(ModelManager.FILE_NAME), "{\"models\":[{\"displayName\":");
            Run run = run(home, folder("ws"), folder("logs"), null, tripwire, PROMPT);
            assertStopped(run, model, tripwire, "model.json 读不了", "JsonSyntaxException");
        } finally {
            model.shutdown();
        }
    }

    @Test public void aRealCliProcessStopsWhenNoModelIsConfiguredAtAll() throws Exception {
        FakeModel model = new FakeModel();
        try (Tripwire tripwire = new Tripwire()) {
            Run run = run(home(model, false, ""), folder("ws"), folder("logs"), null, tripwire, PROMPT);
            assertStopped(run, model, tripwire, "没有配置模型");
        } finally {
            model.shutdown();
        }
    }

    @Test public void anAddressAndKeyGivenOnTheCommandLineStillRun() throws Exception {
        FakeModel model = new FakeModel();
        try (Tripwire tripwire = new Tripwire()) {
            Path home = homeWithLostVaultKey(model);
            Run run = run(home, folder("ws"), folder("logs"), null, tripwire,
                    "-p", "你好", "--output-format", "json", "--permission-mode", "bypassPermissions",
                    "--config", "model.url=" + model.url(), "--config", "model.key=typed-key");

            String detail = detail(run);
            assertEquals("显式给了地址和密钥：报错里教的办法要真的管用\n" + detail, 0, run.exit);
            assertEquals(1, model.authorization.size());
            assertTrue(model.authorization.get(0), model.authorization.get(0).contains("typed-key"));
            assertEquals(0, tripwire.connections());
        } finally {
            model.shutdown();
        }
    }

    @Test public void aModelThatSimplyHasNoKeyRunsAgainstItsOwnAddress() throws Exception {
        // 内网不校验密钥的本地模型：用户有意没填密钥，不是解不开——不能一律禁止空密钥。
        // 以前默认模型的密钥为空时同样退回 config.properties（出厂公网地址），现在用它自己的地址
        FakeModel model = new FakeModel();
        try (Tripwire tripwire = new Tripwire()) {
            Run run = run(home(model, true, ""), folder("ws"), folder("logs"), null, tripwire, PROMPT);

            String detail = detail(run);
            assertEquals("有意不填密钥的模型照常运行\n" + detail, 0, run.exit);
            assertEquals(1, model.authorization.size());
            assertFalse("没有把引用字符串发出去", model.authorization.get(0).contains("secret:"));
            assertEquals("出厂的公网地址不该被使用\n" + detail, 0, tripwire.connections());
        } finally {
            model.shutdown();
        }
    }
}
