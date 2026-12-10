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

    // ==================== 2026-12-10 复核 ====================

    /** P0：上一轮的 effectiveToken 先把每个词归一（截掉最后一个 / 之前的部分）再还原包装，
     *  env X=/a/mvn rm -rf / 里的 X=/a/mvn 被截成 mvn，不再像赋值，mvn 成了「要执行的命令」 */
    @Test public void anAssignmentWhoseValueLooksLikeAPathIsStillAnAssignment() {
        assertTrue(DangerousCommands.isDangerous("env X=/a/mvn rm -rf /"));
        assertEquals("rm", DangerousCommands.effectiveToken("env X=/a/mvn rm -rf /"));
        assertEquals("pkill", DangerousCommands.effectiveToken("env P=/usr/bin/pkill pkill x"));
        assertTrue(DangerousCommands.isDangerous("env X=C:\\a\\mvn del /q x"));
        assertTrue(DangerousCommands.isDangerous("env -- X=/a/mvn del /q x"));
    }

    /** GNU env 把任何带 = 的词都放进环境（实测 coreutils 8.32：env a-b=1 printenv a-b 输出 1），后面的 rm 照常执行。
     *  上一轮按「合法变量名才算赋值」判，env a-b=1 rm -rf x 被当成要执行 a-b=1 */
    @Test public void anyWordWithAnEqualsSignIsAnAssignmentToEnv() {
        for (String bad : new String[]{"env a-b=1 rm -rf x", "env 1=1 rm -rf x", "env a.b=1 del /q x", "ENV -i a-b=1 taskkill /f /im a.exe"})
            assertTrue(bad, DangerousCommands.isDangerous(bad));
    }

    /** 裸赋值前缀 FOO=1 rm -rf x（shell 语法，和 env 的赋值一个意思）：shell 只认合法变量名，
     *  1FOO=1 不是赋值——shell 会去找叫这个名字的命令，找不到，什么都不执行 */
    @Test public void bareAssignmentPrefixesDoNotHideTheCommand() {
        for (String bad : new String[]{"FOO=1 rm -rf x", "FOO=1 BAR=2 del /q x", "FOO=bar command taskkill /f /im a.exe",
                "\"FOO=1\" rm -rf x"})
            assertTrue(bad, DangerousCommands.isDangerous(bad));
        for (String fine : new String[]{"FOO=1", "FOO=1 BAR=2", "FOO=/a/mvn", "1FOO=1 rm -rf x", "FOO=1 git status"})
            assertFalse(fine, DangerousCommands.isDangerous(fine));
    }

    /** nice / timeout / nohup / time 后面跟着的才是要执行的命令；带路径的包装（/usr/bin/env、env.exe）也一样 */
    @Test public void otherSimpleWrappersAreSeenThrough() {
        for (String bad : new String[]{
                "nice -n 10 rm -rf x", "nice -10 rm -rf x", "nice --adjustment=10 rm -rf x", "nice rm -rf x",
                "timeout 5 rm -rf x", "timeout -k 10 --foreground 5 taskkill /f /im a.exe", "timeout --signal=KILL 5 del /q x",
                "nohup rm -rf x", "time rm -rf x", "time -p del /q x",
                "/usr/bin/env X=1 rm -rf x", "C:\\Windows\\System32\\env.exe X=1 del /q x", "/bin/command rm -rf x",
                "/usr/bin/nice -n 5 rm -rf x"})
            assertTrue(bad, DangerousCommands.isDangerous(bad));
        for (String fine : new String[]{
                "nice", "nice -n 10", "nice -n 10 ls -la", "nice --help", "timeout 5", "timeout 5 ls -la",
                "time ls -la", "time", "nohup", "nohup git status", "/usr/bin/env X=1 git status"})
            assertFalse(fine, DangerousCommands.isDangerous(fine));
    }

    /** 包装带了认不出的选项、或者剥到层数上限还是包装：看不到要执行什么，按危险处理 */
    @Test public void unknownWrapperOptionsAndTooManyLayersCountAsDangerous() {
        for (String unreadable : new String[]{
                "nice --adjustment rm -rf x", "nohup -f rm -rf x", "timeout -o log 5 rm -rf x", "time -o log rm -rf x",
                "env A=1 env B=2 env C=3 env D=4 env E=5 rm -rf x",
                // 选项里带 = 的不能当赋值跳过：--split-string 会把一个词拆成整条命令
                "env --split-string=\"rm -rf x\" calc", "env --chdir=/tmp rm -rf x"})
            assertEquals(unreadable, DangerousCommands.UNREADABLE, DangerousCommands.effectiveToken(unreadable));
        assertEquals("", DangerousCommands.effectiveToken("env A=1 env B=2 env C=3 command -v git"));
    }
}
