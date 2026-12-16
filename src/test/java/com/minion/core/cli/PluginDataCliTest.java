package com.minion.core.cli;

import com.minion.core.plugins.PluginDataStore;
import com.minion.core.plugins.PluginInstaller;
import com.minion.core.plugins.PluginMarketplace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP16 第 5 条：无界面时管插件数据目录的子命令 {@code minion plugin data [list|show|purge]}——
 * 清单 / show / purge 的文字和界面上的 /plugin data 出自同一份；退出码：成功 0，没有这个目录 / 用法不对 1；不安全的插件名拒绝。
 */
public class PluginDataCliTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class Run {
        final int code;
        final String out, err;
        Run(int code, String out, String err) { this.code = code; this.out = out; this.err = err; }
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 一个程序目录：空的 config.properties + 从本地目录市场装上插件 demo（pluginData = manifest 里的写法，null = 不写） */
    private Path home(String pluginData) throws Exception {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), new byte[0]);
        Path market = Files.createDirectories(home.resolve("market-src"));
        write(market.resolve("demo/.minion-plugin/plugin.json"), "{\"name\":\"demo\",\"version\":\"1.0.0\",\"description\":\"d\""
                + (pluginData == null ? "" : ",\"pluginData\":" + pluginData) + "}");
        PluginMarketplace source = new PluginMarketplace(home);
        source.add("local", "directory", market.toString());
        assertTrue(new PluginInstaller(home, source).install("demo").startsWith("已安装 demo@1.0.0"));
        return home;
    }

    private static Run run(Path home, String... args) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int code = PluginCli.run(args, home, new PrintStream(out, true, "UTF-8"), new PrintStream(err, true, "UTF-8"),
                new ByteArrayInputStream(new byte[0]));
        // println 用平台换行：统一成 \n 再比
        return new Run(code, out.toString("UTF-8").replace("\r\n", "\n"), err.toString("UTF-8").replace("\r\n", "\n"));
    }

    private static PluginDataStore store(Path home) {
        return new PluginInstaller(home, new PluginMarketplace(home)).dataStore();
    }

    @Test public void listingSaysWhenThereAreNoDataDirectories() throws Exception {
        Path home = home(null);
        Run run = run(home, "data");
        assertEquals(run.err, 0, run.code);
        assertTrue(run.out, run.out.contains(home.resolve(".minion/plugins/data").toAbsolutePath().normalize().toString()));
        assertTrue(run.out, run.out.contains("没有。插件在 manifest 里写 \"pluginData\": true 并装载之后才会有"));
    }

    @Test public void listingShowsEachPluginWithItsUsageAndWhetherItIsStillInstalled() throws Exception {
        Path home = home("true");
        Path data = store(home).provision("demo", "1.0.0");
        Files.write(data.resolve("state.bin"), new byte[2048]);
        store(home).provision("gone", "0.9.0");
        Run run = run(home, "data", "list");
        assertEquals(run.err, 0, run.code);
        assertTrue(run.out, run.out.matches("(?s).*\\bdemo\\s+已安装\\s+2\\.\\d KiB（2 个文件）；可用.*"));
        assertTrue(run.out, run.out.matches("(?s).*\\bgone\\s+未安装\\s+.*"));
    }

    @Test public void showDescribesOnePluginAndIsExitOneWhenThereIsNone() throws Exception {
        Path home = home("true");
        Run none = run(home, "data", "show", "demo");
        assertEquals(none.out, 1, none.code);
        assertTrue(none.out, none.out.contains("插件 demo 没有数据目录"));

        Path data = store(home).provision("demo", "1.0.0");
        Run shown = run(home, "data", "show", "demo");
        assertEquals(shown.out, 0, shown.code);
        assertTrue(shown.out, shown.out.contains(data.toAbsolutePath().normalize().toString()));
        assertTrue(shown.out, shown.out.contains("布局格式 1"));
        assertTrue(shown.out, shown.out.contains("用过的插件版本 1.0.0"));
        assertTrue(shown.out, shown.out.contains("MINION_PLUGIN_DATA"));
    }

    @Test public void purgeRemovesTheDirectoryAndSaysSoTheSecondTime() throws Exception {
        Path home = home("true");
        Path data = store(home).provision("demo", "1.0.0");
        Files.write(data.resolve("state.bin"), new byte[10]);
        Run first = run(home, "data", "purge", "demo");
        assertEquals(first.out + first.err, 0, first.code);
        assertTrue(first.out, first.out.contains("已清除插件 demo 的数据目录"));
        assertFalse("目录删掉了", Files.exists(data));

        Run again = run(home, "data", "purge", "demo");
        assertEquals(again.out, 1, again.code);
        assertTrue(again.out, again.out.contains("插件 demo 本来就没有数据目录"));
    }

    @Test public void unknownUsageIsExitOneWithTheUsageText() throws Exception {
        Path home = home(null);
        Run run = run(home, "data", "frobnicate");
        assertEquals(1, run.code);
        assertTrue(run.out, run.out.contains("用法: minion plugin config"));
        assertTrue(run.out, run.out.contains("minion plugin data purge <插件名>"));
    }

    @Test public void anUnsafeNameIsRefusedAndNothingIsCreated() throws Exception {
        Path home = home(null);
        Run run = run(home, "data", "purge", "..\\demo");
        assertEquals(1, run.code);
        assertTrue(run.err, run.err.contains("不能当数据目录的名字"));
        assertFalse("没有为它建任何东西", Files.exists(home.resolve(".minion/plugins/data")));
        assertTrue("已有的缓存原样在", Files.isDirectory(home.resolve(".minion/plugins/cache")));
    }
}
