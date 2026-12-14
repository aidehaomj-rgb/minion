package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class ConfigTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** 测试用纯净默认值资源：本机 src/resource/config.properties 含真实配置，直接 load 会漂移 */
    private static final String TEST_DEFAULTS = "/config-test.properties";

    /** 外部文件缺失时，从 classpath 加载默认值，并生成外部文件 */
    @Test
    public void load_createsExternalFileWithDefaults() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertFalse(c.confirmSkip());
        // 2026-12-02 用户决定毕业为默认开启：项目规则文件、工具按需加载、并行调度、读文件语义、记忆整理。
        // 省 token 的四项（microcompact / autocompact.formula / toolResults.budget / compact.sessionMemory）内网用不上，保持关闭
        assertTrue("instructions.enabled 默认开启",c.instructionsEnabled());
        assertTrue(c.toolSearchEnabled());
        assertTrue(c.toolsParallelMetadataDriven());
        assertTrue(c.readCcSemantics());
        assertTrue(c.memoryDreamEnabled());
        assertFalse("省 token 的优化在内网没必要，保持默认关闭",c.microcompactEnabled());
        assertFalse(c.autocompactFormula());
        assertFalse(c.toolResultsBudgetEnabled());
        assertFalse(c.compactSessionMemoryEnabled());
        assertEquals(100,c.childRoundLimit());
        assertEquals(2,c.childMaxEmptyRounds());
        assertTrue(c.episodeMemoryEnabled());
        assertEquals("./skills", c.skillsDir());
        Path external = c.externalFile();
        assertTrue(Files.exists(external));
        assertTrue(new String(Files.readAllBytes(external), StandardCharsets.UTF_8).contains("skills.dir"));
    }

    /** 外部文件覆盖默认值 */
    @Test
    public void load_externalOverridesDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Path ext = c1.externalFile();
        Files.write(ext, ("skills.dir=/my/skills\nconfirm.skip=true\n")
                        .getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertEquals("/my/skills", c2.skillsDir());
        assertTrue(c2.confirmSkip());
    }

    /** 并发 set 不丢键：界面线程连续写设置的同时工具线程在追加白名单。以前各改各的再整份写回，先写的键被后写的
     *  覆盖，内存里还在、重启后悄悄变回去；文件也是原地截断写，中途崩溃会留下半截配置 */
    @Test
    public void concurrentWritesDoNotLoseEachOthersKeys() throws Exception {
        Path root = tmp.newFolder("concurrent-config").toPath();
        final Config c = Config.load(root, TEST_DEFAULTS);
        final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<?>> jobs = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        for (int t = 0; t < 4; t++) {
            final int n = t;
            jobs.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < 25; i++) c.set("race.key" + n, "v" + i);
                c.appendWhitelist("confirm.whitelist.tools", "RaceTool" + n);
                return null;
            }));
        }
        go.countDown();
        for (java.util.concurrent.Future<?> job : jobs) job.get();
        pool.shutdownNow();
        Config reloaded = Config.load(root, TEST_DEFAULTS);
        String text = new String(Files.readAllBytes(c.externalFile()), StandardCharsets.UTF_8);
        for (int t = 0; t < 4; t++) {
            assertEquals("v24", reloaded.get("race.key" + t, null));
            assertTrue(text, text.contains("race.key" + t + "=v24"));
            assertTrue(text, reloaded.get("confirm.whitelist.tools", "").contains("racetool" + t));
        }
        // 原子写不留临时文件
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path p : ds) assertFalse(p.toString(), p.getFileName().toString().startsWith(".minion-write-"));
        }
    }

    /** 子 Agent 连续空转上限：默认 2，夹 1..6，非法值回落默认 */
    @Test
    public void childMaxEmptyRounds_defaultAndClamp() throws IOException {
        Config c = Config.load(tmp.newFolder("empty-rounds").toPath(), TEST_DEFAULTS);
        assertEquals(2, c.childMaxEmptyRounds());
        c.set("agent.child.maxEmptyRounds", "9");
        assertEquals(6, c.childMaxEmptyRounds());
        c.set("agent.child.maxEmptyRounds", "0");
        assertEquals(1, c.childMaxEmptyRounds());
        c.set("agent.child.maxEmptyRounds", "abc");
        assertEquals(2, c.childMaxEmptyRounds());
    }

    /** 2026-12-03（2.4.20）新增配置键：默认值、夹取与非法值回落 */
    @Test
    public void v2420Keys_defaultsAndClamp() throws IOException {
        Config c = Config.load(tmp.newFolder("v2420").toPath(), TEST_DEFAULTS);
        assertEquals("minion/0.1", c.toolsWebfetchUserAgent());
        c.set("tools.webfetch.userAgent", "  ");
        assertEquals("留空按默认", "minion/0.1", c.toolsWebfetchUserAgent());
        c.set("tools.webfetch.userAgent", " Mozilla/5.0 minion ");
        assertEquals("Mozilla/5.0 minion", c.toolsWebfetchUserAgent());

        assertEquals(5, c.autocompactResetAfterTurns());
        c.set("autocompact.resetAfterTurns", "999"); assertEquals(100, c.autocompactResetAfterTurns());
        c.set("autocompact.resetAfterTurns", "-3"); assertEquals(0, c.autocompactResetAfterTurns());
        c.set("autocompact.resetAfterTurns", "x"); assertEquals(5, c.autocompactResetAfterTurns());

        assertEquals(180000L, c.sidequeryRateLimitBudgetMs());
        c.set("sidequery.rateLimitBudgetMs", "0"); assertEquals(0L, c.sidequeryRateLimitBudgetMs());
        c.set("sidequery.rateLimitBudgetMs", "999999999"); assertEquals(30 * 60 * 1000L, c.sidequeryRateLimitBudgetMs());

        assertEquals(0L, c.childMaxTokensPerRun());
        c.set("agent.child.maxTokensPerRun", "500000"); assertEquals(500000L, c.childMaxTokensPerRun());

        assertEquals(2000L, c.childReadLockWaitMs());
        c.set("agent.child.readLockWaitMs", "-1"); assertEquals(0L, c.childReadLockWaitMs());

        assertTrue(c.agentAdmissionEnabled());
        c.set("agent.admission.enabled", "false"); assertFalse(c.agentAdmissionEnabled());

        assertEquals(120000L, c.worktreeTimeoutMs());
        c.set("agent.worktree.timeoutMs", "1"); assertEquals(5000L, c.worktreeTimeoutMs());

        assertEquals(300, c.checkpointMaxEntries());
        c.set("checkpoint.maxEntries", "0"); assertEquals(0, c.checkpointMaxEntries());
    }

    /** 共享知识库目录写入后，所有新旧会话使用同一配置，重启后仍保留。 */
    @Test
    public void sharedKnowledgeDir_persists() throws IOException {
        Path root = tmp.newFolder("shared-config").toPath();
        Config config = Config.load(root, TEST_DEFAULTS);
        config.set("knowledge.shared.dir", "D:\\zmj\\海关知识库");
        assertEquals("D:\\zmj\\海关知识库", config.sharedKnowledgeDir());
        assertEquals("D:\\zmj\\海关知识库", Config.load(root, TEST_DEFAULTS).sharedKnowledgeDir());
    }

    /** 白名单追加：去重、写入外部文件 */
    @Test
    public void appendWhitelist_deduplicatesAndPersists() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        c.appendWhitelist("confirm.whitelist.tools", "write");
        c.appendWhitelist("confirm.whitelist.tools", "write");
        c.appendWhitelist("confirm.whitelist.tools", "edit");
        assertTrue(c.whitelistTools().containsAll(new HashSet<String>(java.util.Arrays.asList("write", "edit"))));
        Config c2 = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertTrue(c2.whitelistTools().containsAll(new HashSet<String>(java.util.Arrays.asList("write", "edit"))));
    }

    /** T:paths.read.allowOutside 默认 false，外部文件可覆盖为 true */
    @Test
    public void readAllowOutside_defaultsFalseAndOverridable() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertFalse(c.readAllowOutside());

        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\npaths.read.allowOutside=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertTrue(c2.readAllowOutside());
    }

    /** 输入发送键：无键（空/旧配置）回落默认 true（Enter 发送） */
    @Test
    public void enterSends_defaultsTrueWhenKeyMissing() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertTrue(c.enterSends());
    }

    /** 旧配置没有外观字段时回落石墨暖铜；显式选择持久化后重启保持。 */
    @Test
    public void uiTheme_defaultsObsidianAndPersists() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c = Config.load(root, TEST_DEFAULTS);
        assertEquals("obsidian", c.uiTheme());
        c.set("ui.theme", "light");
        assertEquals("light", Config.load(root, TEST_DEFAULTS).uiTheme());
    }

    /** 工具空输出占位：无该配置（含旧配置）默认 false；外部文件可覆盖为 true */
    @Test
    public void emptyOutputPlaceholder_defaultsFalseAndOverridable() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertFalse(c.emptyOutputPlaceholder());

        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\nagent.emptyOutput.placeholder=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertTrue(c2.emptyOutputPlaceholder());
    }

    /** 输入发送键：外部文件显式 false 覆盖默认（用户选择优先，保护旧默认用户），重载后保持 */
    @Test
    public void enterSends_explicitFalseOverridesDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\ninput.enterSends=false\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertFalse(c2.enterSends());
    }

    /** 输入发送键：外部文件显式 true 覆盖默认，重载后保持 */
    @Test
    public void enterSends_explicitTrueOverridesDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\ninput.enterSends=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertTrue(c2.enterSends());
    }

    /** 需求 2/13：Config.set 更新内存并写回外部文件（设置窗基础设置页保存用） */
    @Test
    public void set_updatesMemoryAndPersists() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        c.set("confirm.skip", "true");
        assertTrue(c.confirmSkip());
        // 重载验证外部文件已写回
        Config c2 = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertTrue(c2.confirmSkip());
    }

    /** W16：空闲整理的自动核验与召回精排都默认关，外部文件可以打开 */
    @Test
    public void dreamAutoApproveAndLlmRecallAreOffByDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config defaults = Config.load(root, TEST_DEFAULTS);
        assertFalse(defaults.memoryAutoApproveVerified());
        assertFalse(defaults.memoryLlmRecallEnabled());
        Files.write(defaults.externalFile(), "memory.autoApproveVerified=true\nmemory.llmRecall.enabled=true\n"
                        .getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config on = Config.load(root, TEST_DEFAULTS);
        assertTrue(on.memoryAutoApproveVerified());
        assertTrue(on.memoryLlmRecallEnabled());
    }

    /** W16：出厂配置与离线预设里这两个键都明确写成关 */
    @Test
    public void shippedPropertiesKeepAutoApproveAndLlmRecallOff() throws Exception {
        for (String file : new String[]{"src/resource/config.properties", "src/resource/replica-offline.properties"}) {
            java.util.Properties props = new java.util.Properties();
            try (java.io.Reader in = new java.io.InputStreamReader(
                    Files.newInputStream(java.nio.file.Paths.get(file)), StandardCharsets.UTF_8)) {
                props.load(in);
            }
            assertEquals(file, "false", props.getProperty("memory.autoApproveVerified"));
            assertEquals(file, "false", props.getProperty("memory.llmRecall.enabled"));
        }
    }

    /** Phase 3 收口：开发说明 §7「新增配置键总表」里的开关都要在 /config 的开关目录里（W1～W16 的当时漏了），
     *  目录里的默认值要和出厂配置一致——否则 /config 里查不到来源，也说不清默认是开还是关 */
    @Test
    public void intranetUpgradeSwitchesAreListedInTheConfigCatalogWithShippedDefaults() throws IOException {
        String[][] expected = {
                {"llm.qwen.parallelToolCalls", "auto"}, {"context.preservePrefixCache", "true"}, {"tools.schemaRouter.enabled", "false"},
                {"plugins.requireSignature", "false"}, {"mcp.ssl.trustStore", ""}, {"agent.child.permissionBubble", "true"},
                {"memory.autoApproveVerified", "false"}, {"memory.llmRecall.enabled", "false"}, {"trace.enabled", "true"}};
        java.util.Properties shipped = new java.util.Properties();
        try (java.io.Reader in = new java.io.InputStreamReader(
                Files.newInputStream(java.nio.file.Paths.get("src/resource/config.properties")), StandardCharsets.UTF_8)) {
            shipped.load(in);
        }
        for (String[] row : expected) {
            FeatureFlags.Flag flag = null;
            for (FeatureFlags.Flag candidate : FeatureFlags.catalog()) if (candidate.key.equals(row[0])) flag = candidate;
            assertNotNull("开关目录里要有 " + row[0], flag);
            assertEquals(row[0], row[1], flag.legacyDefault);
            assertTrue("出厂配置里要有这个键: " + row[0], shipped.containsKey(row[0]));
            assertEquals("目录默认值要与出厂配置一致: " + row[0], row[1], shipped.getProperty(row[0], "").trim());
        }
    }

    /** 空间外写：默认 false，外部配置可覆盖为 true */
    @Test
    public void writeAllowOutside_defaultFalse_andExternalOverride() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertFalse(c.writeAllowOutside());
        Path ext = c.externalFile();
        Files.write(ext, "\npaths.write.allowOutside=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        assertTrue(Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS).writeAllowOutside());
    }

    /** 能力补齐 WP8：协调器模式只认 true。没有「auto」——按文件数或子目标数自动协调的规则没有做，也不该被别的写法悄悄打开 */
    @Test
    public void coordinatorModeAcceptsOnlyTrue_ThereIsNoAuto() throws IOException {
        Path root = tmp.newFolder("coordinator").toPath();
        Config factory = Config.load(root, TEST_DEFAULTS);
        assertFalse("出厂关", factory.agentCoordinatorMode());
        assertFalse("团队工具出厂不注册", factory.teamEnabled());
        for (String value : new String[]{"auto", "Auto", "1", "yes", "on", "always", ""}) {
            Files.write(root.resolve("config.properties"),
                    ("agent.coordinatorMode=" + value + "\n").getBytes(StandardCharsets.UTF_8));
            Config config = Config.load(root, TEST_DEFAULTS);
            assertFalse("不认「" + value + "」", config.agentCoordinatorMode());
        }
        Files.write(root.resolve("config.properties"), "agent.coordinatorMode=true\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(Config.load(root, TEST_DEFAULTS).agentCoordinatorMode());
    }
}
