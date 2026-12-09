package com.minion.core.tools;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 2026-12-09 审计修复（P0-1 核实时发现）：黑名单只看命令的第一个词，前面加个 env X=1 或 command 就绕过去
 * （env X=1 rm -rf x 不算危险命令）。现在按真正要执行的命令判。
 */
public class DangerousCommandsWrapperTest {

    @Test public void wrappedCommandsAreJudgedByWhatTheyRun() {
        for (String bad : new String[]{
                "env X=1 rm -rf x", "env rm -rf x", "env -i X=1 del /s /q x", "env -- X=1 C:\\Windows\\System32\\rm.exe -rf x",
                "env -u FOO X=1 shutdown /s", "command rm -rf x", "command -p taskkill /f /im a.exe", "\"command\" rm -rf x",
                "'env' X=1 rm -rf x", "env.exe X=1 rm -rf x", "ENV X=1 rm -rf x", "env A=1 command env B=2 rm -rf x",
                "/usr/bin/env X=1 rm -rf x"})
            assertTrue(bad, DangerousCommands.isDangerous(bad));
        assertEquals("rm", DangerousCommands.effectiveToken("env X=1 rm -rf x"));
        assertEquals("rm", DangerousCommands.effectiveToken("command C:\\Windows\\System32\\rm.exe -rf x"));
    }

    @Test public void commandsThatOnlyPrintOrLookThingsUpAreNotDangerous() {
        for (String fine : new String[]{
                "env", "env X=1", "env -i", "command -v rm", "command -V rm", "command -p -v rm", "printenv",
                "env X=1 git status", "command git status", "env X=1 ls -la", "ls -la", "git status", "mvn clean package"})
            assertFalse(fine, DangerousCommands.isDangerous(fine));
        assertEquals("", DangerousCommands.effectiveToken("command -v rm"));
    }

    /** 包装带了认不出的选项（env -S "rm -rf x" 整条命令在一个字符串里）：看不到要执行什么，按危险处理 */
    @Test public void wrappersWithUnrecognizedOptionsCountAsDangerous() {
        for (String unreadable : new String[]{
                "env -S \"rm -rf x\"", "env -S rm", "env -C /tmp rm -rf x", "env --debug rm -rf x", "command -- rm -rf x",
                "env -uX rm -rf x", "command -x rm"})
            assertTrue(unreadable, DangerousCommands.isDangerous(unreadable));
        assertEquals(DangerousCommands.UNREADABLE, DangerousCommands.effectiveToken("env -S \"rm -rf x\""));
    }

    @Test public void remoteJudgementSeesThroughTheSameWrappers() {
        assertTrue(DangerousCommands.isDangerousRemote("env X=1 sudo systemctl stop x"));
        assertTrue(DangerousCommands.isDangerousRemote("command rm -rf /"));
        assertTrue("systemctl 连 status 也要确认（远端口径本来就粗）", DangerousCommands.isDangerousRemote("env X=1 systemctl status"));
        assertFalse(DangerousCommands.isDangerousRemote("command -v systemctl"));
    }
}
