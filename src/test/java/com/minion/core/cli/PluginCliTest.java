package com.minion.core.cli;

import com.minion.core.plugins.PluginConfigStore;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginManifest;
import com.minion.core.plugins.PluginMarketplace;
import com.minion.core.plugins.PluginUserConfig;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16：无界面时管插件用户配置的子命令 {@code minion plugin config …}——清单只给元数据（敏感项只说有没有设置）；
 * 敏感项的值不接受写在命令行上，只从标准输入读；非敏感项先核对再存；不认识的插件 / 配置项 / 用法都是退出码 1 加一句说明。
 */
public class PluginCliTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String SCHEMA = "{\"apiKey\":{\"type\":\"string\",\"title\":\"访问令牌\",\"required\":true,\"sensitive\":true,"
            + "\"minLength\":8},\"baseUrl\":{\"type\":\"string\",\"title\":\"服务地址\",\"default\":\"http://default/\","
            + "\"pattern\":\"^https?://\"}}";

    private static final class Run {
        final int code;
        final String out, err;
        Run(int code, String out, String err) { this.code = code; this.out = out; this.err = err; }
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 一个程序目录：空的 config.properties + 从本地目录市场装上带用户配置的插件 demo */
    private Path home() throws Exception {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), new byte[0]);
        Path market = Files.createDirectories(home.resolve("market-src"));
        write(market.resolve("demo/.minion-plugin/plugin.json"),
                "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"d\",\"userConfig\":" + SCHEMA + "}");
        PluginMarketplace source = new PluginMarketplace(home);
        source.add("local", "directory", market.toString());
        assertTrue(new PluginInstaller(home, source).install("demo").startsWith("已安装 demo@1.0.0"));
        return home;
    }

    private static Run run(Path home, String stdin, String... args) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        InputStream oldIn = System.in;
        System.setIn(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
        try {
            int code = PluginCli.run(args, home, new PrintStream(out, true, "UTF-8"), new PrintStream(err, true, "UTF-8"), System.in);
            // println 用平台换行：统一成 \n 再比
            return new Run(code, out.toString("UTF-8").replace("\r\n", "\n"), err.toString("UTF-8").replace("\r\n", "\n"));
        } finally {
            System.setIn(oldIn);
        }
    }

    private static PluginUserConfig schema(Path home) throws Exception {
        return PluginManifest.load(new PluginInstaller(home, new PluginMarketplace(home)).installed().get(0).cacheDir)
                .userConfigSchema();
    }

    private static PluginConfigStore store(Path home) {
        return PluginConfigStore.create(home, true);
    }

    @Test public void theListingCarriesMetadataOnlyAndExitsNonZeroWhileARequiredItemIsMissing() throws Exception {
        Path home = home();
        Run listing = run(home, "", "config", "demo");
        assertEquals("缺必填项：退出码 1，脚本好判断", 1, listing.code);
        assertTrue(listing.out, listing.out.contains("apiKey  访问令牌：字符串，必填，敏感（值只存密钥库，不显示），至少 8 个字符；现在 未设置"));
        assertTrue(listing.out, listing.out.contains("baseUrl  服务地址：字符串，可选，须符合 ^https?://，默认值 http://default/；现在 默认值: http://default/"));
        assertTrue(listing.out, listing.out.contains("现在的状态：插件 demo 缺少必填配置: apiKey"));
        assertEquals("没有报错", "", listing.err);

        // 补上必填的敏感项之后：清单照旧不带值，退出码 0
        store(home).set("demo", schema(home), "apiKey", "from-stdin-value");
        Run complete = run(home, "", "config", "demo");
        assertEquals(0, complete.code);
        assertTrue(complete.out, complete.out.contains("现在 已设置"));
        assertFalse("清单里没有密钥的值", complete.out.contains("from-stdin-value"));
    }

    @Test public void aSensitiveValueIsRefusedOnTheCommandLineAndReadFromStandardInput() throws Exception {
        Path home = home();
        Run refused = run(home, "", "config", "set", "demo", "apiKey", "on-the-command-line");
        assertEquals(1, refused.code);
        assertTrue(refused.err, refused.err.contains("「apiKey」是敏感配置项，值不要写在命令行上"));
        assertTrue(refused.err, refused.err.contains("minion plugin config set demo apiKey < 文件"));
        assertTrue("没有存进去", store(home).stored("demo").secrets.isEmpty());
        assertFalse("密钥库里也没有", Files.exists(home.resolve(".minion/secrets.json")));

        Run saved = run(home, "from-stdin-value\n第二行不读\n", "config", "set", "demo", "apiKey");
        assertEquals(0, saved.code);
        assertEquals("已保存 demo 的 apiKey（敏感项的值不回显）\n", saved.out);
        assertEquals("", saved.err);
        assertEquals("只读了第一行", "from-stdin-value", store(home).resolve("demo", schema(home)).text("apiKey"));
        assertFalse(new String(Files.readAllBytes(store(home).file("demo")), StandardCharsets.UTF_8).contains("from-stdin-value"));

        // 标准输入是空的：报错，不存空值
        store(home).unset("demo", schema(home), "apiKey");
        Run empty = run(home, "", "config", "set", "demo", "apiKey");
        assertEquals(1, empty.code);
        assertTrue(empty.err, empty.err.contains("敏感项不能是空的"));
    }

    @Test public void nonSensitiveValuesAreValidatedAndUnknownNamesAreErrors() throws Exception {
        Path home = home();
        Run bad = run(home, "", "config", "set", "demo", "baseUrl", "ftp://x/");
        assertEquals(1, bad.code);
        assertTrue(bad.err, bad.err.contains("配置项 baseUrl 的值无效（须符合 ^https?://）"));
        assertFalse(Files.exists(store(home).file("demo")));

        Run good = run(home, "", "config", "set", "demo", "baseUrl", "http://intranet.example/");
        assertEquals(0, good.code);
        assertEquals("http://intranet.example/", store(home).stored("demo").values.get("baseUrl").getAsString());

        Run unknownKey = run(home, "", "config", "set", "demo", "nope", "x");
        assertEquals(1, unknownKey.code);
        assertTrue(unknownKey.err, unknownKey.err.contains("没有声明配置项 nope"));
        Run noValue = run(home, "", "config", "set", "demo", "baseUrl");
        assertEquals(1, noValue.code);
        assertTrue(noValue.err, noValue.err.contains("没有给 baseUrl 的值"));

        Run unset = run(home, "", "config", "unset", "demo", "baseUrl");
        assertEquals(0, unset.code);
        assertTrue(unset.out, unset.out.equals("已清除 demo 的 baseUrl\n"));
        assertEquals("回到默认值", "默认值: http://default/", store(home).status("demo", schema(home)).get("baseUrl"));
        Run again = run(home, "", "config", "unset", "demo", "baseUrl");
        assertEquals(0, again.code);
        assertTrue(again.out, again.out.contains("本来就没有存过值"));

        store(home).set("demo", schema(home), "apiKey", "from-stdin-value");
        Run purge = run(home, "", "config", "purge", "demo");
        assertEquals(0, purge.code);
        assertTrue(purge.out, purge.out.contains("密钥 1 条"));
        assertFalse(Files.exists(store(home).file("demo")));
        assertTrue(store(home).stored("demo").secrets.isEmpty());
    }

    @Test public void unknownPluginsAndBadUsageExitOne() throws Exception {
        Path home = home();
        Run ghost = run(home, "", "config", "ghost");
        assertEquals(1, ghost.code);
        assertTrue(ghost.err, ghost.err.contains("未安装: ghost"));
        for (String[] argv : new String[][]{new String[0], new String[]{"config"},
                new String[]{"install", "demo"}, new String[]{"config", "set", "demo"}}) {
            Run usage = run(home, "", argv);
            assertEquals("用法不对：退出码 1 (" + String.join(" ", argv) + ")", 1, usage.code);
            assertTrue(usage.out, usage.out.startsWith("用法: minion plugin config"));
        }
        assertTrue(MinionCli.isCliInvocation(new String[]{"plugin", "config", "demo"}));
    }
}
