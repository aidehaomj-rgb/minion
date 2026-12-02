package com.minion.core.agent;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ExecutionModeTest {
    @Test
    public void defaultAndUnknownModesRemainNormal() {
        assertEquals(ExecutionMode.NORMAL, ExecutionMode.parse(null));
        assertEquals(ExecutionMode.NORMAL, ExecutionMode.parse(""));
        assertEquals(ExecutionMode.NORMAL, ExecutionMode.parse("unknown"));
        assertFalse(ExecutionMode.NORMAL.readOnlyTurn());
        // “做到底”是默认行为：普通任务同样做完成核验（以前只有 GOAL / REVIEW 做）
        assertTrue(ExecutionMode.NORMAL.requiresCompletionReview());
    }

    @Test
    public void onlyPlanAndReviewAreReadOnlyAndOnlyPlanSkipsVerification() {
        assertTrue(ExecutionMode.PLAN.readOnlyTurn());
        assertTrue(ExecutionMode.REVIEW.readOnlyTurn());
        assertFalse(ExecutionMode.GOAL.readOnlyTurn());
        assertTrue(ExecutionMode.GOAL.requiresCompletionReview());
        assertTrue(ExecutionMode.REVIEW.requiresCompletionReview());
        assertFalse(ExecutionMode.PLAN.requiresCompletionReview());
    }

    /** 普通模式的提示词带“持续到完成条件有证据”，不再靠护航开关切到 GOAL 才有 */
    @Test
    public void normalModeTellsTheModelToCarryOnUntilDone() {
        String rules = ExecutionMode.NORMAL.promptRules();
        assertTrue(rules.contains("持续执行到完成条件有实际证据"));
        assertTrue(rules.contains("阶段性说明不等于完成"));
        assertTrue(rules.contains("纯问答在给出答案后结束"));
        assertFalse(rules.contains("当前回合模式：目标"));
    }
}
