package com.minion.core.tools.system;

import com.minion.core.config.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/**
 * 命令行 doctor（minion doctor）里的上下文策略几行（能力补齐 WP7）。它与界面 /doctor、/config 用同一份判定
 * （ContextStrategy），所以措辞一致；这里核对的是命令行这一面确实把它带上了，并且假开启照实报。
 * report() 会去探测 Git / Chrome / PowerShell 等环境，这里只测单独出来的几行，不在测试里起那些进程。
 */
public class DiagnosticsToolContextStrategyTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();

    private Config config(String externalLines)throws Exception{
        Path dir=tmp.newFolder().toPath();
        Files.write(dir.resolve("config.properties"),externalLines.getBytes(StandardCharsets.UTF_8));
        return Config.load(dir);
    }

    @Test public void aMaskedBudgetIsReportedOnItsOwnWarningLine()throws Exception{
        String lines=DiagnosticsTool.contextStrategyLines(config("toolResults.budget.enabled=true\n"));
        assertTrue(lines,lines.startsWith("上下文策略: A 前缀稳定"));
        assertTrue(lines,lines.contains("toolResults.budget.enabled=true 但不生效"));
        String[] each=lines.split("\n");
        assertEquals("说明 + 假开启告警，两行",2,each.length);
        assertTrue(each[1],each[1].startsWith("[警告] 假开启"));
        assertTrue(each[1],each[1].contains("context.preservePrefixCache=false"));
        assertTrue(each[1],each[1].contains("不会替你切换"));
    }

    @Test public void aBoundedHistorySetupHasNoWarningAndMicrocompactAddsOneHint()throws Exception{
        String bounded=DiagnosticsTool.contextStrategyLines(config(
                "toolResults.budget.enabled=true\ncontext.preservePrefixCache=false\n"));
        assertTrue(bounded,bounded.startsWith("上下文策略: B 有界历史"));
        assertEquals("只有说明这一行",1,bounded.split("\n").length);
        String trimmed=DiagnosticsTool.contextStrategyLines(config("microcompact.enabled=true\nmicrocompact.idleMinutes=1\n"));
        assertTrue(trimmed,trimmed.startsWith("上下文策略: A 前缀稳定"));
        String[] each=trimmed.split("\n");
        assertEquals(2,each.length);
        assertTrue(each[1],each[1].startsWith("[提示] microcompact.enabled=true"));
        assertTrue(each[1],each[1].contains("不会恢复"));
    }

    /** report() 真的带上了这几行；Boot 的 doctor 子命令走的是 DiagnosticsTool（不是另起一套检查） */
    @Test public void theReportAndTheDoctorSubcommandActuallyCarryTheStrategyLines()throws Exception{
        String report=new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/minion/core/tools/system/DiagnosticsTool.java")),StandardCharsets.UTF_8);
        assertTrue(report,report.matches("(?s).*sb\\.append\\(contextStrategyLines\\(config\\)\\);.*"));
        String boot=new String(Files.readAllBytes(Paths.get("src/main/java/com/minion/Boot.java")),StandardCharsets.UTF_8);
        assertTrue(boot,boot.contains("\"doctor\".equals(parsed.prompt)"));
        assertTrue(boot,boot.contains("new com.minion.core.tools.system.DiagnosticsTool(config, workspace, python, jarDir)"));
        assertTrue("doctor 子命令打印的是诊断工具的输出",boot.contains("System.out.println(diagnostics.execute(request).output)"));
    }
}
