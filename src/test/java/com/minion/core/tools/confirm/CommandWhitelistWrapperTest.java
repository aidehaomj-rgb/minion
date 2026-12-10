package com.minion.core.tools.confirm;

import com.minion.core.tools.DangerousCommands;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * 2026-12-09 审计修复（P0-1 核实时发现）：白名单与黑名单同口径——按真正要执行的命令匹配。
 * 规则 rm 同样覆盖 command rm …、env X=1 rm …；规则 env 不再把 env X=1 rm -rf / 放过去。
 */
public class CommandWhitelistWrapperTest {

    private static Set<String> rules(String... rule) {
        return new HashSet<String>(Arrays.asList(rule));
    }

    @Test public void aRuleForTheCommandCoversItsWrappedForms() {
        Set<String> rm = rules("rm");
        assertTrue(CommandWhitelist.matches("rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("command rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("env X=1 rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("env A=1 command rm -rf x", rm));
        // isDangerous 与白名单同口径：被包住的黑名单命令确实会走到白名单检查，并且能被规则 rm 接住
        assertTrue(DangerousCommands.isDangerous("env X=1 rm -rf x"));
    }

    @Test public void aRuleForTheWrapperNoLongerCoversTheWrappedCommand() {
        assertFalse(CommandWhitelist.matches("env X=1 rm -rf x", rules("env")));
        assertFalse(CommandWhitelist.matches("command rm -rf x", rules("command")));
        assertFalse(CommandWhitelist.matches("env -S \"rm -rf x\"", rules("rm")));
        assertFalse(CommandWhitelist.matches("env X=1 rm -rf x", Collections.<String>emptySet()));
        assertFalse(CommandWhitelist.matches("env X=1 rm -rf x", null));
    }

    /** 2026-12-10 复核 P0：env X=/a/mvn rm -rf / 在 isDangerous 里按 rm 算（会走到白名单检查），
     *  白名单却按 mvn 算——用户白名单里只要有 mvn 就零确认执行 rm -rf / */
    @Test public void aRuleForANameThatOnlyAppearsInAnAssignmentValueDoesNotMatch() {
        Set<String> mvn = rules("mvn");
        assertTrue(DangerousCommands.isDangerous("env X=/a/mvn rm -rf /"));
        assertFalse(CommandWhitelist.matches("env X=/a/mvn rm -rf /", mvn));
        assertFalse(CommandWhitelist.matches("env -- X=/a/mvn del /q x", mvn));
        assertFalse(CommandWhitelist.matches("FOO=/a/mvn rmdir /s x", mvn));
        assertFalse(CommandWhitelist.matches("env X=/a/mvn rm -rf /", rules("mvn clean")));
        // 规则写的是真正要执行的命令时照常命中
        Set<String> rm = rules("rm");
        assertTrue(CommandWhitelist.matches("env X=/a/mvn rm -rf /", rm));
        assertTrue(CommandWhitelist.matches("env a-b=1 rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("FOO=1 rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("nice -n 10 rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("timeout 5 rm -rf x", rm));
        assertTrue(CommandWhitelist.matches("env X=1 mvn clean", mvn));
        assertTrue(CommandWhitelist.matches("mvn clean package", mvn));
        // 没加引号的 Windows 路径（cmd 里是路径、bash 里不是）：字面量那一种认出的是黑名单命令，规则 rm 接得住
        assertTrue(CommandWhitelist.matches("C:\\Windows\\System32\\rm.exe -rf x", rm));
        // 但同一个道理不往别的名字上推广：foo\mvn 在 bash 里是另一个程序名
        assertFalse(CommandWhitelist.matches("foo\\mvn clean", mvn));
        // 剥到底还是包装：看不清，不匹配
        assertFalse(CommandWhitelist.matches("env A=1 env B=2 env C=3 env D=4 env E=5 rm -rf x", rules("env")));
    }
}
