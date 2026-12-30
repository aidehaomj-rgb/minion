package com.minion.core.llm;

import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.*;

/** 2.4.46 组合 1：任务级模型路由的判定规则（纯逻辑） */
public class ModelRoutingPolicyTest {
    private static final String WHITELIST = "backup-model, Third-Model";

    private static ModelRoutingPolicy.Decision evaluate(String entry, String resolved, String whitelist,
                                                        int switches, int max, ModelRoutingPolicy.Risk risk,
                                                        Set<String> tried) {
        return ModelRoutingPolicy.evaluate(entry, resolved, "main-model", whitelist, switches, max, risk, tried);
    }

    @Test public void candidatesOutsideTheWhitelistAreRejected() {
        ModelRoutingPolicy.Decision outside = evaluate("other", "other-model", WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null);
        assertFalse(outside.allowed);
        assertEquals("not_in_whitelist", outside.reason);
        assertNull(outside.candidate);
    }

    @Test public void matchingIsExactIgnoringCaseAndSurroundingWhitespace() {
        assertTrue(evaluate("backup-model", null, WHITELIST, 0, 3, ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertTrue("白名单里的项带首尾空白也命中", evaluate("third-model", null, " backup-model , third-model ", 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertTrue("链上的显示名不在白名单、它解析出的模型名在白名单：命中", evaluate("备用", "Backup-Model", WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertTrue("链上的显示名在白名单、解析出的模型名不在：命中", evaluate("third-model", "alias-target", WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertFalse("不做前缀匹配", evaluate("backup", null, WHITELIST, 0, 3, ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertFalse("不做后缀匹配", evaluate("model", null, WHITELIST, 0, 3, ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertFalse("不做通配匹配", evaluate("backup-model-2", null, WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        assertFalse("白名单里写通配符也不当通配符用", evaluate("anything", null, "*", 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null).allowed);
    }

    @Test public void anEmptyWhitelistNeverSwitchesEvenForTheCurrentChainEntry() {
        for (String empty : new String[]{null, "", "   ", ",,"}) {
            ModelRoutingPolicy.Decision decision = evaluate("backup-model", "backup-model", empty, 0, 3,
                    ModelRoutingPolicy.Risk.NORMAL, null);
            assertFalse("白名单 " + empty + " 时不自动切", decision.allowed);
            assertEquals("empty_whitelist", decision.reason);
        }
    }

    @Test public void theSwitchLimitStopsFurtherSwitches() {
        assertTrue(evaluate("backup-model", null, WHITELIST, 2, 3, ModelRoutingPolicy.Risk.NORMAL, null).allowed);
        ModelRoutingPolicy.Decision atLimit = evaluate("backup-model", null, WHITELIST, 3, 3,
                ModelRoutingPolicy.Risk.NORMAL, null);
        assertFalse("已切换次数到上限：不切", atLimit.allowed);
        assertEquals("max_switches", atLimit.reason);
        assertFalse(evaluate("backup-model", null, WHITELIST, 9, 3, ModelRoutingPolicy.Risk.NORMAL, null).allowed);
    }

    @Test public void theLimitIsClampedToOneToTwenty() {
        assertEquals(3, ModelRoutingPolicy.DEFAULT_MAX_SWITCHES);
        assertEquals(1, ModelRoutingPolicy.clampMaxSwitches(0));
        assertEquals(1, ModelRoutingPolicy.clampMaxSwitches(-5));
        assertEquals(20, ModelRoutingPolicy.clampMaxSwitches(999));
        assertEquals(7, ModelRoutingPolicy.clampMaxSwitches(7));
        assertEquals(3, ModelRoutingPolicy.parseMaxSwitches(null));
        assertEquals(3, ModelRoutingPolicy.parseMaxSwitches(" "));
        assertEquals(3, ModelRoutingPolicy.parseMaxSwitches("abc"));
        assertEquals(12, ModelRoutingPolicy.parseMaxSwitches(" 12 "));
    }

    @Test public void triedModelsAndTheCurrentModelAreNeverChosenAgain() {
        Set<String> tried = new LinkedHashSet<String>(Arrays.asList("backup-model", "third-model"));
        ModelRoutingPolicy.Decision triedDecision = evaluate("backup", "backup-model", WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, tried);
        assertFalse("解析出的模型已试过：不切", triedDecision.allowed);
        assertEquals("already_tried", triedDecision.reason);
        assertEquals("already_tried", evaluate("third-model", null, WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, tried).reason);
        assertEquals("already_tried", evaluate("THIRD-MODEL ", null, WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, tried).reason);
        ModelRoutingPolicy.Decision current = evaluate("main-alias", "MAIN-MODEL", WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null);
        assertFalse("候选就是当前模型：不切", current.allowed);
        assertEquals("current_model", current.reason);
    }

    @Test public void highStakesTasksNeverSwitchAutomatically() {
        ModelRoutingPolicy.Decision decision = evaluate("backup-model", null, WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.HIGH_STAKES, null);
        assertFalse(decision.allowed);
        assertEquals("high_stakes", decision.reason);
    }

    @Test public void anAllowedDecisionCarriesTheChainEntry() {
        ModelRoutingPolicy.Decision decision = evaluate("backup", "backup-model", WHITELIST, 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null);
        assertTrue(decision.allowed);
        assertEquals("backup", decision.candidate);
        assertEquals("allowed", decision.reason);
    }

    @Test public void everyArgumentIsNullSafe() {
        ModelRoutingPolicy.Decision allNull = ModelRoutingPolicy.evaluate(null, null, null, null, 0, 3, null, null);
        assertFalse(allNull.allowed);
        assertEquals("empty_candidate", allNull.reason);
        assertEquals("empty_candidate", ModelRoutingPolicy.evaluate("  ", "", null, null, 0, 3, null, null).reason);
        assertEquals("empty_whitelist", ModelRoutingPolicy.evaluate("backup-model", null, null, null, 0, 3, null, null).reason);
        assertEquals("empty_whitelist", ModelRoutingPolicy.evaluate("backup-model", null, "", "", 0, 3,
                ModelRoutingPolicy.Risk.NORMAL, null).reason);
        assertTrue("当前模型未知（null）时只看其余条件", ModelRoutingPolicy.evaluate("backup-model", null, null,
                "backup-model", 0, 3, null, null).allowed);
        assertTrue("没有已试集合也行", ModelRoutingPolicy.evaluate("backup-model", null, "main-model",
                "backup-model", 0, 3, null, null).allowed);
        assertTrue(ModelRoutingPolicy.parseWhitelist(null).isEmpty());
        assertEquals(Arrays.asList("a", "b"), new java.util.ArrayList<String>(ModelRoutingPolicy.parseWhitelist(" A, ,b,")));
    }

    @Test public void theChainIsWalkedInOrderSoTheFirstAllowedEntryWins() {
        String[] chain = {"third-model", "backup-model", "third-model"};
        Set<String> tried = new LinkedHashSet<String>();
        String picked = null;
        for (String entry : chain) {
            if (ModelRoutingPolicy.evaluate(entry, entry, "main-model", WHITELIST, 0, 3,
                    ModelRoutingPolicy.Risk.NORMAL, tried).allowed) { picked = entry; break; }
            tried.add(entry);
        }
        assertEquals("按链上的顺序取第一个通过的项，不按白名单的顺序", "third-model", picked);
    }
}
