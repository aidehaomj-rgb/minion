package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 配置读取顺序的事实矩阵（2026-12-13 配置事实表）：新安装、外部文件、settings 分层、环境变量、命令行 --config、
 * 显式 true/false 各自在哪一层生效，/config 报的来源对不对。
 *
 * <p>顺序（低 → 高）：代码回落 → 出厂模板（jar 里的 config.properties）→ 外部 config.properties（jar 同目录）
 * → 企业策略 → 用户 → 项目 → 本地 → CLI --settings → 环境变量 → 命令行 --config。
 * 注意企业策略在分层里是<b>最低</b>的一层：它只压得过外部 config.properties，压不过用户、项目、本地、CLI 和环境变量。
 */
public class ConfigPrecedenceMatrixTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String KEY = "team.enabled";

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    /** 没有企业策略目录的环境（ProgramData 指向空目录） */
    private Map<String, String> env() throws IOException {
        Map<String, String> out = new HashMap<String, String>();
        out.put("ProgramData", tmp.newFolder("policy").toString());
        return out;
    }

    private SettingsChain chain(Path jar, Path workspace, Path cli, Map<String, String> env) {
        return SettingsChain.load(jar, workspace, cli == null ? null : Collections.singletonList(cli), env);
    }

    /** 新安装：外部文件按出厂模板原样生成；模板里有的键读模板值，模板里没有的键由代码回落 / 开关目录给默认值 */
    @Test public void freshInstallReadsTheShippedTemplate() throws Exception {
        Path dir = tmp.newFolder().toPath();
        Config config = Config.load(dir);
        String template = new String(Files.readAllBytes(Paths.get("src/resource/config.properties")), StandardCharsets.UTF_8);
        assertEquals("首启生成的外部文件应与出厂模板一字不差",
                template.replace("\r", ""), new String(Files.readAllBytes(dir.resolve("config.properties")),
                StandardCharsets.UTF_8).replace("\r", ""));
        assertEquals("true", config.get("trace.enabled", null));
        assertEquals("86400000", config.get("agent.run.maxWallMillis", null));
        FeatureFlags flags = new FeatureFlags(config);
        assertEquals("默认值（legacy）", flags.source("trace.enabled"));
        // team.enabled 不在出厂模板里：Config 层面没有值，开关目录与取值器的代码回落都是 false
        assertNull(config.get(KEY, null));
        assertFalse(config.teamEnabled());
        assertFalse(flags.enabled(KEY));
        assertEquals("默认值（legacy）", flags.source(KEY));
    }

    /** 老安装的外部文件里没有后来新增的键：读到的仍是 jar 里模板的值，不是代码回落 */
    @Test public void anOldExternalFileWithoutNewKeysStillGetsTheShippedValue() throws Exception {
        Path dir = tmp.newFolder().toPath();
        write(dir.resolve("config.properties"), "ui.theme=light\n");
        Config config = Config.load(dir);
        assertEquals("light", config.get("ui.theme", null));
        assertEquals("86400000", config.get("agent.run.maxWallMillis", null));
        assertEquals(86_400_000L, config.runBudgetMaxWallMillis());
        // 代码回落只在模板里也没有这个键时才用得上
        assertEquals("Sentinel", config.get("no.such.key.anywhere", "Sentinel"));
    }

    /** 逐层覆盖与来源标注：外部文件 → 企业 → 用户 → 项目 → 本地 → CLI → 环境变量 → --config */
    @Test public void eachLayerOverridesTheOneBelowItAndTheSourceSaysWhich() throws Exception {
        Path jar = tmp.newFolder("jar").toPath(), ws = tmp.newFolder("ws").toPath();
        Path cli = tmp.newFolder("cli").toPath().resolve("settings.json");
        Map<String, String> env = env();

        // 外部 config.properties
        write(jar.resolve("config.properties"), KEY + "=true\n");
        Config config = Config.load(jar);
        assertEquals("true", config.get(KEY, null));
        FeatureFlags flags = new FeatureFlags(config);
        assertEquals("config.properties（显式）", flags.source(KEY));

        // 企业策略压过外部文件
        write(Paths.get(env.get("ProgramData"), "minion", "settings.json"), "{\"" + KEY + "\":\"false\"}");
        config.attachSettingsChain(chain(jar, ws, null, env));
        assertEquals("false", config.get(KEY, null));
        assertEquals("settings:企业策略", flags.source(KEY));

        // 用户层压过企业策略
        write(jar.resolve(".minion").resolve("settings.json"), "{\"" + KEY + "\":\"true\"}");
        config.attachSettingsChain(chain(jar, ws, null, env));
        assertEquals("true", config.get(KEY, null));
        assertEquals("settings:用户", flags.source(KEY));

        // 项目层：显式 false 是一个值，不当成没给
        write(ws.resolve(".minion").resolve("settings.json"), "{\"" + KEY + "\":\"false\"}");
        config.attachSettingsChain(chain(jar, ws, null, env));
        assertFalse(config.teamEnabled());
        assertEquals("settings:项目", flags.source(KEY));

        // 本地层
        write(ws.resolve(".minion").resolve("settings.local.json"), "{\"" + KEY + "\":\"true\"}");
        config.attachSettingsChain(chain(jar, ws, null, env));
        assertEquals("settings:本地", flags.source(KEY));

        // CLI --settings 压过本地；值为空的层被跳过，来源也不报它
        write(cli, "{\"" + KEY + "\":\"\"}");
        config.attachSettingsChain(chain(jar, ws, cli, env));
        assertTrue(config.teamEnabled());
        assertEquals("本地：CLI 层的空值不算命中", "settings:本地", flags.source(KEY));
        write(cli, "{\"" + KEY + "\":\"false\"}");
        config.attachSettingsChain(chain(jar, ws, cli, env));
        assertEquals("settings:CLI", flags.source(KEY));

        // 环境变量压过 CLI
        env.put("MINION_TEAM_ENABLED", "true");
        config.attachSettingsChain(chain(jar, ws, cli, env));
        assertTrue(config.teamEnabled());
        assertEquals("settings:环境变量", flags.source(KEY));

        // 命令行 --config 最高，且不写文件
        ConfigOverrides.apply(config, Arrays.asList(KEY + "=false"));
        assertFalse(config.teamEnabled());
        assertEquals("运行期覆盖（--config）", flags.source(KEY));
        assertFalse(new String(Files.readAllBytes(jar.resolve("config.properties")), StandardCharsets.UTF_8).contains("false"));
    }

    /** 会话内存覆盖（/config override）比 --config 还高 */
    @Test public void sessionMemoryOverrideBeatsEverything() throws Exception {
        Config config = Config.load(tmp.newFolder().toPath(), "/featureflags-test.properties");
        ConfigOverrides.apply(config, Arrays.asList(KEY + "=true"));
        FeatureFlags flags = new FeatureFlags(config);
        assertTrue(flags.enabled(KEY));
        flags.override(KEY, "false");
        assertFalse(flags.enabled(KEY));
        assertEquals("会话内存覆盖", flags.source(KEY));
    }

    /** 命令行入口：--config key=value 解析成覆盖项，HeadlessRunner 装配时写进运行期层；不是 key=value 的写法在装配时报错，不悄悄忽略 */
    @Test public void cliConfigFlagFeedsTheTransientLayer() throws IOException {
        com.minion.core.cli.MinionCli.Args args = com.minion.core.cli.MinionCli.parse(
                new String[]{"-p", "x", "--config", KEY + "=true", "--config", "trace.enabled=false"});
        assertEquals(Arrays.asList(KEY + "=true", "trace.enabled=false"), args.configOverrides);
        Config config = Config.load(tmp.newFolder().toPath(), "/featureflags-test.properties");
        ConfigOverrides.apply(config, args.configOverrides);
        assertTrue(config.teamEnabled());
        assertFalse(config.traceEnabled());
        try {
            ConfigOverrides.apply(config, Arrays.asList(KEY));
            fail("没有 = 的 --config 应当报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("key=value"));
        }
    }
}
