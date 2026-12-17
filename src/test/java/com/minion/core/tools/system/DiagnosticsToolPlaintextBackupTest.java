package com.minion.core.tools.system;

import com.minion.core.config.ModelManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/**
 * 命令行 {@code minion doctor} 里「明文备份」一行（2026-12-17 审计）：model.json 迁移前的备份里是旧的明文密钥，
 * 备份在就提醒（不自动删），不在说无；提醒里不出现密钥。核对的是这一行本身和它在报告里的装配，不真的去探测环境
 */
public class DiagnosticsToolPlaintextBackupTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void theCommandLineDoctorPointsAtABackupThatStillExists() throws Exception {
        Path fresh = tmp.newFolder("fresh").toPath();
        assertEquals("明文备份: 无\n", DiagnosticsTool.plaintextBackupLine(fresh));
        assertNull(ModelManager.plaintextBackupWarning(null));

        Path jar = tmp.newFolder("jar").toPath();
        Path backup = jar.resolve(ModelManager.PRE_SECRETS_BACKUP);
        Files.write(backup, "{\"apiKey\":\"sk-must-not-appear\"}".getBytes(StandardCharsets.UTF_8));
        String line = DiagnosticsTool.plaintextBackupLine(jar);
        assertTrue(line, line.startsWith("明文备份: [提示] ") && line.endsWith("\n"));
        assertTrue(line, line.contains(ModelManager.PRE_SECRETS_BACKUP) && line.contains("手动删除"));
        assertFalse("提醒里不出现密钥", line.contains("sk-must-not-appear"));
        // 只有目录、不是文件：不算有备份
        Path odd = tmp.newFolder("odd").toPath();
        Files.createDirectories(odd.resolve(ModelManager.PRE_SECRETS_BACKUP));
        assertEquals("明文备份: 无\n", DiagnosticsTool.plaintextBackupLine(odd));
    }

    /** 报告里真的带这一行：report() 每次都调它，和界面 /doctor 的「明文备份」出自同一句提醒 */
    @Test public void theReportCarriesTheLineFromTheSameSentenceAsTheGuiDoctor() throws Exception {
        Path source = Paths.get("src/main/java/com/minion/core/tools/system/DiagnosticsTool.java");
        org.junit.Assume.assumeTrue("需要仓库里的源码", Files.isRegularFile(source));
        String text = new String(Files.readAllBytes(source), StandardCharsets.UTF_8);
        assertTrue(text, text.contains("sb.append(plaintextBackupLine(jarDir));"));
        assertTrue(text, text.contains("com.minion.core.config.ModelManager.plaintextBackupWarning(jarDir)"));
        String gui = new String(Files.readAllBytes(Paths.get("src/main/java/com/minion/gui/session/PluginCenter.java")), StandardCharsets.UTF_8);
        assertTrue(gui, gui.contains("check(out, \"明文备份\", () -> {"));
    }
}
