package com.minion.core.tools.dev;

import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 组合 3 第二批：/doctor lsp 的只读发现。全程只做存在性检查——找到的程序一个都不运行 */
public class LspServerCatalogTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private Path dir(String name) throws Exception {
        Path dir = tmp.newFolder(name).toPath();
        Files.createDirectories(dir);
        return dir;
    }

    private Config config(String... settings) throws Exception {
        Config config = Config.load(dir("cfg-" + System.nanoTime()));
        for (int i = 0; i < settings.length; i += 2) config.set(settings[i], settings[i + 1]);
        return config;
    }

    @Test public void nothingItFindsIsEverRun() throws Exception {
        Path bin = dir("bin");
        Path marker = tmp.getRoot().toPath().resolve("was-run.txt");
        String selfWritten = "@echo ran> \"" + marker + "\"\r\n";
        Path[] planted = {bin.resolve("my-lsp.cmd"), bin.resolve("pylsp.bat"), bin.resolve("clangd.exe"),
                bin.resolve("pyright-langserver")};
        for (Path file : planted) Files.write(file, selfWritten.getBytes(StandardCharsets.UTF_8));
        List<Path> dirs = Collections.singletonList(bin);
        List<Path> roots = Arrays.asList(bin, tmp.getRoot().toPath());

        assertNotNull(LspServerCatalog.findOnPath("pylsp", dirs, windows()));
        assertNotNull(LspServerCatalog.locate(LspServerCatalog.executableOf("\"" + bin.resolve("my-lsp.cmd") + "\" --stdio"), dirs, windows()));
        java.util.Set<String> known = new java.util.HashSet<String>(Arrays.asList("jdtls", "pylsp", "clangd"));
        assertFalse(LspServerCatalog.scanCommonInstallDirs(roots, known, 4, 200).isEmpty());
        String report = LspServerCatalog.doctorReport(
                config("lsp.servers.python", "\"" + bin.resolve("my-lsp.cmd") + "\" --stdio"), dirs, roots);
        assertTrue(report, report.contains("my-lsp.cmd"));

        assertFalse("发现阶段不能执行找到的程序", Files.exists(marker));
    }

    @Test public void findOnPathChecksEveryWindowsExecutableSpellingWithoutRunningIt() throws Exception {
        Path bin = dir("variants");
        Files.write(bin.resolve("tool.cmd"), "exit /b 1".getBytes(StandardCharsets.UTF_8));
        Files.write(bin.resolve("other.exe"), new byte[0]);
        Files.write(bin.resolve("plain"), new byte[0]);
        Files.createDirectories(bin.resolve("dir-only.exe"));              // 同名目录不算可执行文件

        List<Path> dirs = Collections.singletonList(bin);
        assertEquals(bin.resolve("tool.cmd"), LspServerCatalog.findOnPath("tool", dirs, true));
        assertEquals(bin.resolve("other.exe"), LspServerCatalog.findOnPath("other", dirs, true));
        assertEquals(bin.resolve("plain"), LspServerCatalog.findOnPath("plain", dirs, false));
        assertNull(LspServerCatalog.findOnPath("missing", dirs, true));
        assertNull("同名目录不是程序", LspServerCatalog.findOnPath("dir-only", dirs, true));
        assertNull(LspServerCatalog.findOnPath("tool", Collections.<Path>emptyList(), true));
        assertNull(LspServerCatalog.findOnPath("  ", dirs, true));
    }

    @Test public void theFirstWordOfACommandFollowsTheSameQuotingRulesAsLspTool() {
        assertEquals("C:\\Program Files\\py lsp\\pylsp.cmd",
                LspServerCatalog.executableOf("\"C:\\Program Files\\py lsp\\pylsp.cmd\" --stdio --check-parent-process"));
        assertEquals("pylsp", LspServerCatalog.executableOf("  pylsp   --stdio "));
        assertEquals("", LspServerCatalog.executableOf("   "));
        assertEquals("", LspServerCatalog.executableOf(null));
    }

    @Test public void theDefaultReportSaysLspIsOffAndThatCandidatesWouldNotRun() throws Exception {
        String report = LspServerCatalog.doctorReport(config(),
                Collections.<Path>emptyList(), Collections.<Path>emptyList());

        assertTrue(report, report.contains("lsp.enabled = false（出厂默认 false）"));
        assertTrue(report, report.contains("lsp.editDiagnostics.enabled = true（出厂默认 true）"));
        assertTrue(report, report.contains("不会为了编辑诊断额外启动 server"));
        assertTrue(report, report.contains("已配置的语言服务器（lsp.servers.<语言>=<命令>）：0 个"));
        assertTrue(report, report.contains("未配置的不会自动运行"));
        assertTrue(report, report.contains("未发现：java、python、javascript、typescript、cpp"));
        assertTrue(report, report.contains("lsp.enabled=true"));
        assertTrue(report, report.contains("不会自动下载"));
        assertTrue(report, report.contains("没有启动任何语言服务器，也没有运行下面找到的任何程序"));
        assertTrue("报告要简短，实际 " + report.split("\n").length + " 行", report.split("\n").length <= 40);
    }

    @Test public void theReportListsConfiguredServersAndPathCandidatesReadably() throws Exception {
        Path bin = dir("path-bin");
        Files.write(bin.resolve("clangd.exe"), new byte[0]);
        Path tool = dir("Tools Dir").resolve("py lsp");
        Files.createDirectories(tool);
        Files.write(tool.resolve("pylsp.cmd"), new byte[0]);
        String quoted = "\"" + tool.resolve("pylsp.cmd") + "\" --stdio --token=abc123";
        StringBuilder longCommand = new StringBuilder("pylsp");
        for (int i = 0; i < 30; i++) longCommand.append(" --option").append(i);
        Config config = config("lsp.enabled", "true", "lsp.editDiagnostics.enabled", "false",
                "lsp.servers.python", quoted, "lsp.servers.zlang", longCommand.toString());

        String report = LspServerCatalog.doctorReport(config, Collections.singletonList(bin),
                Collections.<Path>emptyList());

        assertTrue(report, report.contains("lsp.enabled = true"));
        assertTrue(report, report.contains("lsp.editDiagnostics.enabled = false"));
        assertTrue(report, report.contains("：2 个"));
        assertTrue(report, report.contains("python -> " + quoted.replace("abc123", "***") + "   [首段可执行文件存在]"));
        assertFalse("参数里的令牌要打码", report.contains("abc123"));
        assertTrue(report, report.contains("zlang -> pylsp --option0 --option1"));
        assertTrue(report, report.contains("   [首段可执行文件未找到"));
        assertTrue(report, report.contains("[PATH] " + bin.resolve("clangd.exe")));
        assertTrue(report, report.contains("未发现：java、python、javascript、typescript"));
        assertTrue(report, report.contains("不会自动运行"));
    }

    @Test public void scanningAnInstallDirectoryStopsAtTheGivenDepthAndVisitBudget() throws Exception {
        Path root = dir("extensions");
        Path shallow = Files.createDirectories(root.resolve("a").resolve("b")).resolve("clangd.exe");
        Files.write(shallow, new byte[0]);
        Path deep = Files.createDirectories(root.resolve("c").resolve("d").resolve("e").resolve("f").resolve("g"))
                .resolve("jdtls.bat");
        Files.write(deep, new byte[0]);
        java.util.Set<String> names = new java.util.HashSet<String>(Arrays.asList("clangd", "jdtls"));

        assertEquals(Collections.singletonList(shallow),
                LspServerCatalog.scanCommonInstallDirs(Collections.singletonList(root), names, 2, 200));
        assertTrue("深度放宽后两层之下的也能找到",
                LspServerCatalog.scanCommonInstallDirs(Collections.singletonList(root), names, 5, 200).contains(deep));
        assertTrue("访问预算用完就停", LspServerCatalog.scanCommonInstallDirs(
                Collections.singletonList(root), names, 5, 0).isEmpty());
        assertTrue("目录不存在就当没有", LspServerCatalog.scanCommonInstallDirs(
                Collections.singletonList(Paths.get("no-such-dir-" + System.nanoTime())), names, 4, 200).isEmpty());
        assertTrue("没给根目录也不出错", LspServerCatalog.scanCommonInstallDirs(
                Collections.<Path>emptyList(), names, 4, 200).isEmpty());
    }

    @Test public void pathIsSplitIntoDirectoriesAndBlankEntriesAreDropped() {
        String separator = java.io.File.pathSeparator;
        List<Path> dirs = LspServerCatalog.pathDirs("C:\\tools" + separator + "  " + separator + "D:\\bin" + separator);

        assertEquals(Arrays.asList(Paths.get("C:\\tools"), Paths.get("D:\\bin")), dirs);
        assertTrue(LspServerCatalog.pathDirs(null).isEmpty());
        assertTrue(LspServerCatalog.pathDirs("   ").isEmpty());
    }
}
