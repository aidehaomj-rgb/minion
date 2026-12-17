package com.minion.core.plugins;

import com.google.gson.JsonObject;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.python.PythonRuntime;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.Assert.*;

/**
 * WP15 第 4 条：脚本的工作目录固定在批准的工作区里（2026-12-17 审计修复第四批）。
 * 会话的当前目录在工作区内就用它（和 Bash 一样跟着 cd）；不在里面就退回工作区根目录，不把脚本放到批准范围之外起。
 * 这是执行器这一层能强制的唯一一条路径约束——脚本以当前用户的全部权限运行，读写别的路径、联网这里拦不住（没有 OS 沙箱）。
 */
public class ScriptToolWorkingDirectoryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private ScriptToolDeclaration echo(Path pkg) throws IOException {
        Path file = pkg.resolve("tools").resolve("echo.json");
        Files.createDirectories(file.getParent());
        Files.createDirectories(pkg.resolve("scripts"));
        Files.write(pkg.resolve("scripts/echo cwd.cmd"), "@echo off\r\necho cwd=%CD%\r\n".getBytes(StandardCharsets.UTF_8));
        Files.write(file, ("{\"name\":\"echo\",\"description\":\"测试用的脚本工具\",\"runtime\":\"cmd\",\"entry\":\"scripts/echo cwd.cmd\","
                + "\"parameters\":{\"type\":\"object\",\"properties\":{}}}").getBytes(StandardCharsets.UTF_8));
        return ScriptToolDeclaration.parse(file, pkg, ScriptToolDeclaration.KIND_PLUGIN, "demo", "user");
    }

    /** 真起一次 cmd 脚本，看它报告的工作目录 */
    private String cwdOf(ScriptToolDeclaration d, Workspace workspace) throws Exception {
        ScriptToolRunner.Outcome o = new ScriptToolRunner(new PythonRuntime(""), BashTool::findGitBashPublic)
                .run(d, new JsonObject(), workspace, tmp.newFolder("会话临时目录").toPath());
        assertTrue(o.stderr, o.ok());
        String line = o.stdout.trim().toLowerCase(Locale.ROOT);
        assertTrue(line, line.startsWith("cwd="));
        return line.substring("cwd=".length()).trim();
    }

    /** 工作区里的当前目录照用（子目录也算）；工作区外面的退回工作区根目录 */
    @Test public void workingDirectoryIsTheSessionDirectoryInsideTheWorkspaceAndTheRootOtherwise() throws Exception {
        Path work = tmp.newFolder("工作区").toPath();
        Files.createDirectories(work.resolve("子目录"));
        Workspace workspace = new Workspace(work.toString());
        assertEquals(workspace.cwd(), ScriptToolRunner.workingDirectory(workspace));
        assertNotNull(workspace.cd("子目录"));
        assertEquals(workspace.cwd(), ScriptToolRunner.workingDirectory(workspace));
        final Path outside = tmp.newFolder("外面").toPath();
        Workspace broken = new Workspace(work.toString()) {
            @Override public Path cwd() { return outside; }
        };
        assertEquals("工作区外面的目录不拿来起脚本", work.toAbsolutePath().normalize(), ScriptToolRunner.workingDirectory(broken));
    }

    /** 真起脚本：会话 cd 进子目录，脚本跟着（子目录还在工作区里） */
    @Test public void theScriptFollowsTheSessionsCurrentDirectoryWhileItStaysInsideTheWorkspace() throws Exception {
        if (!windows()) return;
        Path work = tmp.newFolder("工作区").toPath();
        Files.createDirectories(work.resolve("子目录"));
        Workspace workspace = new Workspace(work.toString());
        assertNotNull(workspace.cd("子目录"));
        assertEquals(workspace.cwd().toString().toLowerCase(Locale.ROOT), cwdOf(echo(tmp.newFolder("pkg").toPath()), workspace));
    }

    /** 真起脚本：会话的当前目录在工作区外面，脚本在工作区根目录里起 */
    @Test public void aCurrentDirectoryOutsideTheWorkspaceFallsBackToTheWorkspaceRoot() throws Exception {
        if (!windows()) return;
        Path work = tmp.newFolder("工作区").toPath();
        final Path outside = tmp.newFolder("外面").toPath();
        Workspace workspace = new Workspace(work.toString()) {
            @Override public Path cwd() { return outside; }
        };
        assertEquals(work.toString().toLowerCase(Locale.ROOT), cwdOf(echo(tmp.newFolder("pkg").toPath()), workspace));
    }
}
