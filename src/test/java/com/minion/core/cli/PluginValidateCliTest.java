package com.minion.core.cli;

import com.minion.core.plugins.GoldenPlugin;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 能力补齐 WP18：{@code minion plugin validate <目录|.zip>}——作者 / 管理员在无界面上给插件包做体检。
 * 体检通过退出码 0、不通过 1；不安装、不执行；用法不对 1。
 */
public class PluginValidateCliTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final class Run {
        final int code;
        final String out, err;
        Run(int code, String out, String err) { this.code = code; this.out = out; this.err = err; }
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private Path home() throws IOException {
        Path home = tmp.newFolder("home").toPath();
        Files.write(home.resolve("config.properties"), new byte[0]);
        return home;
    }

    private Run run(Path home, String... args) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        InputStream oldIn = System.in;
        System.setIn(new ByteArrayInputStream(new byte[0]));
        try {
            int code = PluginCli.run(args, home, new PrintStream(out, true, "UTF-8"), new PrintStream(err, true, "UTF-8"), System.in);
            return new Run(code, out.toString("UTF-8").replace("\r\n", "\n"), err.toString("UTF-8").replace("\r\n", "\n"));
        } finally {
            System.setIn(oldIn);
        }
    }

    @Test public void theGoldenPackagePassesWithExitZeroAndTheReportOnStdout() throws Exception {
        Path home = home();
        Path plugin = GoldenPlugin.sealed(tmp.newFolder("g").toPath().resolve(GoldenPlugin.NAME));
        Run run = run(home, "validate", plugin.toString());
        assertEquals(run.out + run.err, 0, run.code);
        assertEquals(run.err, "", run.err);
        assertTrue(run.out, run.out.startsWith("插件 golden-demo@1.0.0：体检通过\n"));
        assertTrue(run.out, run.out.contains("  提醒：没有数字签名：integrity 清单只证明包里的内容和清单一致，不证明是谁发布的"));
        assertTrue(run.out, run.out.contains("  空跑装载：装得上——技能 1、命令 1、子代理定义 1\n"));
        assertTrue("报告里有包级摘要（64 位十六进制）", run.out.matches("(?s).*  包级 SHA-256（装机后记进 plugins-lock.json 的那一个）: [0-9a-f]{64}\n.*"));
        assertFalse("体检不安装", Files.exists(home.resolve(".minion/plugins")));
    }

    @Test public void aBrokenPackageExitsOneWithEveryProblemListed() throws Exception {
        Path home = home();
        Path plugin = GoldenPlugin.copy(tmp.newFolder("g").toPath().resolve(GoldenPlugin.NAME));
        write(plugin.resolve("skills/greet/SKILL.md"), "---\nname: greet\n---\n正文\n");
        GoldenPlugin.withManifest(plugin, "version", "1.0");
        GoldenPlugin.seal(plugin);
        Run run = run(home, "validate", plugin.toString());
        assertEquals(run.out, 1, run.code);
        assertTrue(run.out, run.out.startsWith("插件 golden-demo@1.0：体检不通过（2 处不合格）\n"));
        assertTrue(run.out, run.out.contains("  不合格：版本号须是 X.Y.Z"));
        assertTrue(run.out, run.out.contains("  不合格：skills/greet/SKILL.md 的 frontmatter 缺少 description:"));
    }

    @Test public void aZipIsAcceptedToo() throws Exception {
        Path home = home();
        Path zip = GoldenPlugin.zip(GoldenPlugin.sealed(tmp.newFolder("g").toPath().resolve(GoldenPlugin.NAME)),
                tmp.getRoot().toPath().resolve("golden-demo-1.0.0.zip"));
        Run run = run(home, "validate", zip.toString());
        assertEquals(run.out + run.err, 0, run.code);
        assertTrue(run.out, run.out.contains("  离线包 golden-demo-1.0.0.zip（解压后"));
    }

    @Test public void aMissingPathIsReportedWithExitOne() throws Exception {
        Path home = home();
        Run run = run(home, "validate", home.resolve("no-such-plugin").toString());
        assertEquals(run.out, 1, run.code);
        assertTrue(run.out, run.out.contains("  不合格：找不到插件目录或离线包: "));
    }

    @Test public void usageMentionsValidateAndExitsOne() throws Exception {
        Path home = home();
        Run bare = run(home, "validate");
        assertEquals(bare.out, 1, bare.code);
        assertTrue(bare.out, bare.out.startsWith("用法: minion plugin config <插件名>"));
        assertTrue(bare.out, bare.out.contains("minion plugin validate <目录|.zip>（作者用的包体检"));
    }
}
