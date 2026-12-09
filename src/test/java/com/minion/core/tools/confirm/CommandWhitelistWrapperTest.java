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
}
